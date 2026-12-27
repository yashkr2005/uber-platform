// Package kafka streams accepted driver positions to the Kafka topic
// driver.location, for the services that need every position and not only
// the latest: surge pricing and the route check of the safety service.
//
// Kafka being slow or down never delays a driver. A position is put into a
// ring in memory and the driver's goroutine moves on; one goroutine sends
// from the ring, a batch at a time. Positions that Kafka does not take wait
// in the ring, not in the client library, so the ring's rule decides what is
// lost in a long outage: the oldest.
//
// Positions a driver sends through one pod reach consumers in order and once:
//   - the driver ID is the record key, so all of them are in one partition;
//   - one batch is in flight at a time;
//   - producing is idempotent (acks=all, the library's default): a retry
//     after a lost answer is recognized by the broker.
//
// Across pods there is no order: a driver who reconnects to another pod
// during an outage has positions waiting in both. seen_ms tells which is newer.
package kafka

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"sync/atomic"
	"time"

	"github.com/twmb/franz-go/pkg/kerr"
	"github.com/twmb/franz-go/pkg/kgo"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/location"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

// Topic is created by kafka-init with 12 partitions; it keeps positions 2 h.
const Topic = "driver.location"

const (
	// Capacity of the ring: 26 s of a full pod (20,000 drivers, a ping every
	// 4 s), longer than Kafka needs to move a partition to another broker.
	// About 14 MB, once it has been filled.
	Capacity = 1 << 17

	flushEvery = 250 * time.Millisecond // collects pings into batches that compress well
	batchMax   = 4096
	stallAfter = 5 * time.Second // a batch that took longer is logged
	logEvery   = 20 * time.Second

	// Results counted in Metrics.
	sent    = "sent"
	dropped = "dropped" // the ring was full
	failed  = "failed"  // Kafka refused it for good, or the pod stopped first
)

// Metrics counts positions by what became of them.
type Metrics interface {
	KafkaPositions(result string, n int)
}

// Options configures a Producer. Zero Topic and Capacity take the defaults.
type Options struct {
	Brokers  []string // host:port; one that answers is enough to find the others
	TLS      *tls.Config
	Log      *slog.Logger
	Metrics  Metrics
	Topic    string
	Capacity int
}

// Producer sends positions to Kafka.
type Producer struct {
	client  *kgo.Client
	topic   string
	ring    *ring
	log     *slog.Logger
	metrics Metrics

	start   time.Time
	sending atomic.Int64 // when the oldest position of the batch in flight was added; 0: none

	drops, failures *logging.Throttle
	lost            atomic.Int64 // failed positions, for the last log line

	stop, done chan struct{}
}

// New returns a running Producer. It does not need Kafka to be up: the
// client connects when there is something to send, and keeps trying. An
// error means the options are wrong.
func New(o Options) (*Producer, error) {
	if o.Topic == "" {
		o.Topic = Topic
	}
	if o.Capacity <= 0 {
		o.Capacity = Capacity
	}
	options := []kgo.Opt{
		kgo.SeedBrokers(o.Brokers...),
		kgo.ClientID("location-gateway"),
		// The broker stores LZ4 too (KAFKA_COMPRESSION_TYPE), so it can keep
		// each batch as it is.
		kgo.ProducerBatchCompression(kgo.Lz4Compression()),
		// Only so that a whole batch is buffered before the first request
		// leaves; ProduceSync ends the wait.
		kgo.ProducerLinger(50 * time.Millisecond),
		// A broker that vanished without a word is noticed after 10 s, not 20.
		kgo.DialTimeout(5 * time.Second),
		kgo.ProduceRequestTimeout(5 * time.Second),
		kgo.RequestTimeoutOverhead(5 * time.Second),
		kgo.WithLogger(&clientLog{log: o.Log, limit: logging.NewThrottle(logEvery)}),
	}
	if o.TLS != nil {
		options = append(options, kgo.DialTLSConfig(o.TLS)) // also the login: Kafka knows us by our certificate
	}
	client, err := kgo.NewClient(options...)
	if err != nil {
		return nil, fmt.Errorf("Kafka client: %w", err)
	}
	p := &Producer{client: client, topic: o.Topic, ring: newRing(o.Capacity), log: o.Log, metrics: o.Metrics,
		start: time.Now(), drops: logging.NewThrottle(logEvery), failures: logging.NewThrottle(logEvery),
		stop: make(chan struct{}), done: make(chan struct{})}
	go p.run()
	return p, nil
}

func (p *Producer) now() int64 { return int64(time.Since(p.start)) + 1 }

// Add queues a position. It never waits; when the ring is full, the oldest
// position is lost.
func (p *Producer) Add(pos location.Position) {
	if !p.ring.push(item{pos: pos, at: p.now()}) {
		return
	}
	p.metrics.KafkaPositions(dropped, 1)
	if ok, held := p.drops.Allow(); ok {
		p.log.Warn("kafka_buffer_full", "positions_lost", held+1)
	}
}

// Waiting returns how many positions wait in the ring.
func (p *Producer) Waiting() int { return p.ring.len() }

// Behind returns how long the oldest position that Kafka has not confirmed
// has been waiting: under a second normally, growing while Kafka is down.
func (p *Producer) Behind() time.Duration {
	at := p.sending.Load()
	if at == 0 {
		var ok bool
		if at, ok = p.ring.oldest(); !ok {
			return 0
		}
	}
	return time.Duration(p.now() - at)
}

func (p *Producer) run() {
	defer close(p.done)
	tick := time.NewTicker(flushEvery)
	defer tick.Stop()
	for stopping := false; !stopping; {
		select {
		case <-tick.C:
		case <-p.stop:
			stopping = true // and once more, for what is still waiting
		}
		p.flush()
	}
}

// flush sends everything that waits.
func (p *Producer) flush() {
	batch := make([]item, 0, min(batchMax, p.ring.len()))
	for {
		at, ok := p.ring.oldest()
		if !ok {
			return
		}
		p.sending.Store(at)
		batch = p.ring.pop(batch[:0], batchMax)
		p.send(batch)
		p.sending.Store(0)
	}
}

// record is what consumers read: JSON, with the field names of the Redis
// hash driver:loc, and impact_g, which is only here. A driver ID with positions is personal data: nothing else
// about the driver belongs in here.
type record struct {
	DriverID  string   `json:"driver_id"`
	CityID    string   `json:"city_id"`
	H3        string   `json:"h3"`
	Lat       float64  `json:"lat"`
	Lng       float64  `json:"lng"`
	SeenMs    int64    `json:"seen_ms"`
	Heading   *float64 `json:"heading,omitempty"`
	SpeedMps  *float64 `json:"speed_mps,omitempty"`
	AccuracyM *float64 `json:"accuracy_m,omitempty"`
	ImpactG   *float64 `json:"impact_g,omitempty"`
}

// send hands one batch to Kafka and waits for its answer, as long as Kafka
// needs: the client retries until the broker is back or Close gives up.
func (p *Producer) send(batch []item) {
	records := make([]*kgo.Record, len(batch))
	for i := range batch {
		pos := &batch[i].pos
		value, _ := json.Marshal(record{DriverID: pos.DriverID, CityID: pos.CityID, H3: pos.Cell,
			Lat: pos.Lat, Lng: pos.Lng, SeenMs: pos.SeenMs,
			Heading: pos.Heading, SpeedMps: pos.SpeedMps, AccuracyM: pos.AccuracyM, ImpactG: pos.ImpactG}) // finite numbers only: cannot fail
		records[i] = &kgo.Record{Topic: p.topic, Key: []byte(pos.DriverID), Value: value,
			Timestamp: time.UnixMilli(pos.SeenMs)}
	}
	start := time.Now()
	results := p.client.ProduceSync(context.Background(), records...)
	// The topic has been made again: Kafka has lost its disk, or somebody has deleted it. The library never
	// takes a new topic for the old one, not even under the same name, until it is told to forget the old one.
	// (Without this, no position reached Kafka any more until the gateway was restarted.)
	if again := ofAnotherTopic(results); len(again) > 0 {
		p.log.Warn("kafka_topic_made_again", "topic", p.topic, "positions_sent_again", len(again))
		p.client.PurgeTopicsFromClient(p.topic)
		results = append(slices.DeleteFunc(results, isOfAnotherTopic), p.client.ProduceSync(context.Background(), again...)...)
	}
	took := time.Since(start)

	var bad int
	var reason error
	for _, r := range results {
		if r.Err != nil {
			bad++
			reason = r.Err
		}
	}
	p.metrics.KafkaPositions(sent, len(batch)-bad)
	p.metrics.KafkaPositions(failed, bad)
	if bad > 0 {
		p.lost.Add(int64(bad))
		if ok, held := p.failures.Allow(); ok {
			p.log.Warn("kafka_positions_failed", "error", reason, "positions", bad, "similar_failures_not_logged", held)
		}
	} else if took > stallAfter {
		p.log.Info("kafka_delivery_resumed", "stalled_ms", took.Milliseconds(), "waiting", p.ring.len())
	}
}

func isOfAnotherTopic(r kgo.ProduceResult) bool { return errors.Is(r.Err, kerr.UnknownTopicID) }

// ofAnotherTopic returns the records that were meant for a topic that is gone, in their order.
func ofAnotherTopic(results kgo.ProduceResults) (again []*kgo.Record) {
	for _, r := range results {
		if isOfAnotherTopic(r) {
			again = append(again, r.Record)
		}
	}
	return again
}

// Close sends what still waits and stops. When ctx ends first (Kafka is
// down), the rest is lost and counted as failed. No Add may follow.
func (p *Producer) Close(ctx context.Context) {
	before := p.lost.Load()
	close(p.stop)
	select {
	case <-p.done:
	case <-ctx.Done():
	}
	p.client.Close() // fails what is in flight, so run ends
	<-p.done
	p.log.Info("kafka_producer_stopped", "positions_lost", p.lost.Load()-before)
}

// clientLog passes the library's warnings (a broker that does not answer)
// to the gateway's JSON log, at most one per logEvery.
type clientLog struct {
	log   *slog.Logger
	limit *logging.Throttle
}

func (*clientLog) Level() kgo.LogLevel { return kgo.LogLevelWarn }

func (l *clientLog) Log(_ kgo.LogLevel, msg string, keyvals ...any) {
	if ok, held := l.limit.Allow(); ok {
		for i := 0; i+1 < len(keyvals); i += 2 {
			msg += fmt.Sprintf(" %v=%v", keyvals[i], keyvals[i+1])
		}
		l.log.Warn("kafka_client_message", "detail", msg, "similar_messages_not_logged", held)
	}
}
