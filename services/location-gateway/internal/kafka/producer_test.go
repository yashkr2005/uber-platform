package kafka

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log/slog"
	"net"
	"os"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/twmb/franz-go/pkg/kfake"
	"github.com/twmb/franz-go/pkg/kgo"
	"github.com/twmb/franz-go/pkg/kmsg"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity/identitytest"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/location"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging/logtest"
)

// Tests run against a fake Kafka inside the test (kfake), or against a real
// one when KAFKA_TEST_BROKERS is set (make gateway-it), on a topic of their
// own that is deleted afterwards. Tests that break Kafka need the fake.

type env struct {
	t       *testing.T
	fake    *kfake.Cluster
	brokers []string
	topic   string
	logs    *syncBuffer
	counts  *counts
}

func setup(t *testing.T) *env {
	t.Helper()
	b := make([]byte, 6)
	_, _ = rand.Read(b)
	e := &env{t: t, topic: "test.location." + hex.EncodeToString(b), logs: &syncBuffer{}, counts: &counts{n: map[string]int{}}}
	if real := os.Getenv("KAFKA_TEST_BROKERS"); real != "" {
		e.brokers = strings.Split(real, ",")
		e.realTopic()
		return e
	}
	e.startFake()
	return e
}

func (e *env) startFake(opts ...kfake.Opt) {
	e.t.Helper()
	c, err := kfake.NewCluster(append([]kfake.Opt{kfake.NumBrokers(1), kfake.SeedTopics(12, e.topic)}, opts...)...)
	if err != nil {
		e.t.Fatal(err)
	}
	e.t.Cleanup(c.Close)
	e.fake, e.brokers = c, c.ListenAddrs()
}

func (e *env) realTopic() {
	e.t.Helper()
	cl, err := kgo.NewClient(kgo.SeedBrokers(e.brokers...), kgo.DialTLSConfig(identitytest.Kafka(e.t)))
	if err != nil {
		e.t.Fatal(err)
	}
	req := kmsg.NewPtrCreateTopicsRequest()
	topic := kmsg.NewCreateTopicsRequestTopic()
	topic.Topic, topic.NumPartitions, topic.ReplicationFactor = e.topic, 12, 1
	req.Topics = append(req.Topics, topic)
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	resp, err := req.RequestWith(ctx, cl)
	if err != nil || len(resp.Topics) != 1 || resp.Topics[0].ErrorCode != 0 {
		e.t.Fatalf("create topic: %+v %v", resp, err)
	}
	e.t.Cleanup(func() {
		defer cl.Close()
		del := kmsg.NewPtrDeleteTopicsRequest()
		del.TopicNames = []string{e.topic}
		named := kmsg.NewDeleteTopicsRequestTopic()
		named.Topic = kmsg.StringPtr(e.topic)
		del.Topics = append(del.Topics, named)
		if resp, err := del.RequestWith(context.Background(), cl); err != nil || resp.Topics[0].ErrorCode != 0 {
			e.t.Errorf("topic %s not deleted: %+v %v", e.topic, resp, err)
		}
	})
}

// madeAgain deletes the topic and makes a new one with the same name.
func (e *env) madeAgain() {
	e.t.Helper()
	options := []kgo.Opt{kgo.SeedBrokers(e.brokers...)}
	if config := identitytest.Kafka(e.t); config != nil {
		options = append(options, kgo.DialTLSConfig(config))
	}
	cl, err := kgo.NewClient(options...)
	if err != nil {
		e.t.Fatal(err)
	}
	defer cl.Close()
	del := kmsg.NewPtrDeleteTopicsRequest()
	del.TopicNames = []string{e.topic}
	old := kmsg.NewDeleteTopicsRequestTopic()
	old.Topic = kmsg.StringPtr(e.topic)
	del.Topics = append(del.Topics, old)
	if resp, err := del.RequestWith(context.Background(), cl); err != nil || resp.Topics[0].ErrorCode != 0 {
		e.t.Fatalf("not deleted: %+v %v", resp, err)
	}
	create := kmsg.NewPtrCreateTopicsRequest()
	topic := kmsg.NewCreateTopicsRequestTopic()
	topic.Topic, topic.NumPartitions, topic.ReplicationFactor = e.topic, 12, 1
	create.Topics = append(create.Topics, topic)
	waitFor(e.t, "the new topic", func() bool {
		resp, err := create.RequestWith(context.Background(), cl)
		return err == nil && resp.Topics[0].ErrorCode == 0
	})
}

func (e *env) needsFake() {
	e.t.Helper()
	if e.fake == nil {
		e.t.Skip("breaks Kafka: only with the fake one")
	}
}

func (e *env) producer(tune func(*Options)) *Producer {
	e.t.Helper()
	o := Options{Brokers: e.brokers, TLS: identitytest.Kafka(e.t), Topic: e.topic, Metrics: e.counts, Log: slog.New(slog.NewJSONHandler(e.logs, nil))}
	if tune != nil {
		tune(&o)
	}
	p, err := New(o)
	if err != nil {
		e.t.Fatal(err)
	}
	return p
}

// freeze makes Kafka take requests and not answer, until the returned
// function is called.
func (e *env) freeze() (thaw func()) {
	released := make(chan struct{})
	var once sync.Once
	thaw = func() { once.Do(func() { close(released) }) }
	e.t.Cleanup(thaw)
	e.fake.ControlKey(int16(kmsg.Produce), func(kmsg.Request) (kmsg.Response, error, bool) {
		e.fake.KeepControl()
		e.fake.SleepControl(func() { <-released })
		return nil, nil, false
	})
	return thaw
}

// read returns the first n records in the topic, or what is there after 10 s.
func (e *env) read(n int) []*kgo.Record {
	e.t.Helper()
	options := []kgo.Opt{kgo.SeedBrokers(e.brokers...), kgo.ConsumeTopics(e.topic), kgo.ConsumeResetOffset(kgo.NewOffset().AtStart())}
	if config := identitytest.Kafka(e.t); config != nil {
		options = append(options, kgo.DialTLSConfig(config))
	}
	cl, err := kgo.NewClient(options...)
	if err != nil {
		e.t.Fatal(err)
	}
	defer cl.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	var out []*kgo.Record
	for len(out) < n && ctx.Err() == nil {
		out = append(out, cl.PollFetches(ctx).Records()...)
	}
	return out
}

func closeWithin(p *Producer, d time.Duration) time.Duration {
	ctx, cancel := context.WithTimeout(context.Background(), d)
	defer cancel()
	start := time.Now()
	p.Close(ctx)
	return time.Since(start)
}

type counts struct {
	mu sync.Mutex
	n  map[string]int
}

func (c *counts) KafkaPositions(result string, n int) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.n[result] += n
}

func (c *counts) get(result string) int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.n[result]
}

type syncBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *syncBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *syncBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	for deadline := time.Now().Add(30 * time.Second); !cond(); time.Sleep(5 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
	}
}

func ptr(f float64) *float64 { return &f }

func at(driver string, seenMs int64) location.Position {
	return location.Position{Ping: location.Ping{DriverID: driver, CityID: "BLR", Lat: 12.9716, Lng: 77.5946,
		Heading: ptr(90), SpeedMps: ptr(8.3), AccuracyM: ptr(5), ImpactG: ptr(6.2)}, Cell: "8860145b49fffff", SeenMs: seenMs}
}

// --- what consumers get -----------------------------------------------------------

func TestAPositionArrivesAsDocumented(t *testing.T) {
	e := setup(t)
	p := e.producer(nil)
	seen := time.Now().UnixMilli()
	// The sample that core-platform's tests of surge pricing and of the safety check read.
	sample, err := os.ReadFile("../../../../api/testdata/driver-location.json")
	if err != nil {
		t.Fatal(err)
	}
	const d1 = "0198c0de-0000-7000-8000-000000000001"
	p.Add(at(d1, seen))
	bare := at("d2", seen+1)
	bare.Heading, bare.SpeedMps, bare.AccuracyM, bare.ImpactG = nil, nil, nil, nil // the phone does not know them
	p.Add(bare)
	closeWithin(p, 10*time.Second)

	got := map[string]*kgo.Record{}
	for _, r := range e.read(2) {
		got[string(r.Key)] = r
	}
	if len(got) != 2 {
		t.Fatalf("records with keys %v, want d1 and d2", got)
	}
	want := strings.Replace(strings.TrimSpace(string(sample)), "1798300000000", strconv.FormatInt(seen, 10), 1)
	if v := string(got[d1].Value); v != want {
		t.Errorf("d1: %s\nwant %s", v, want)
	}
	want = fmt.Sprintf(`{"driver_id":"d2","city_id":"BLR","h3":"8860145b49fffff","lat":12.9716,"lng":77.5946,"seen_ms":%d}`, seen+1)
	if v := string(got["d2"].Value); v != want {
		t.Errorf("d2: %s\nwant %s", v, want)
	}
	if ts := got[d1].Timestamp.UnixMilli(); ts != seen {
		t.Errorf("record time %d, want seen_ms %d", ts, seen)
	}
	if e.counts.get(sent) != 2 || e.counts.get(failed) != 0 || e.counts.get(dropped) != 0 {
		t.Errorf("counted %v", e.counts.n)
	}
	if p.Waiting() != 0 || p.Behind() != 0 {
		t.Errorf("%d waiting, %v behind after everything was sent", p.Waiting(), p.Behind())
	}
}

// Order per driver, no gaps and no duplicates, over many batches.
func TestEachDriversPositionsStayInOrder(t *testing.T) {
	e := setup(t)
	p := e.producer(nil)
	const drivers, each = 100, 150 // 15,000: four batches
	base := time.Now().UnixMilli()
	for n := range int64(each) {
		for d := range drivers {
			p.Add(at(fmt.Sprintf("driver-%d", d), base+n))
		}
	}
	closeWithin(p, 10*time.Second)

	next, partition, used := map[string]int64{}, map[string]int32{}, map[int32]bool{}
	compressed := 0
	records := e.read(drivers * each)
	for _, r := range records {
		var v record
		if err := json.Unmarshal(r.Value, &v); err != nil {
			t.Fatal(err)
		}
		if v.SeenMs != base+next[v.DriverID] {
			t.Fatalf("%s: position %d, want %d", v.DriverID, v.SeenMs-base, next[v.DriverID])
		}
		if n := next[v.DriverID]; n > 0 && partition[v.DriverID] != r.Partition {
			t.Fatalf("%s moved from partition %d to %d", v.DriverID, partition[v.DriverID], r.Partition)
		}
		next[v.DriverID]++
		partition[v.DriverID], used[r.Partition] = r.Partition, true
		switch c := r.Attrs.CompressionType(); c {
		case 3:
			compressed++
		case 0: // a batch of a few records, sent as it is because LZ4 would make it bigger
		default:
			t.Fatalf("compression %d, want 3 (LZ4)", c)
		}
	}
	if compressed < len(records)/2 {
		t.Fatalf("only %d of %d records are compressed", compressed, len(records))
	}
	if len(records) != drivers*each || len(used) != 12 {
		t.Fatalf("%d records in %d partitions, want %d in 12", len(records), len(used), drivers*each)
	}
}

// --- Kafka in trouble ---------------------------------------------------------------

func TestAFrozenKafkaDelaysNobodyAndLosesOnlyTheOldest(t *testing.T) {
	e := setup(t)
	e.needsFake()
	p := e.producer(func(o *Options) { o.Capacity = 1000 })
	thaw := e.freeze()

	base := time.Now().UnixMilli()
	p.Add(at("d1", base)) // this one is taken from the ring and hangs in flight
	waitFor(t, "a batch in flight", func() bool { return p.Waiting() == 0 })
	time.Sleep(100 * time.Millisecond)
	if b := p.Behind(); b < 100*time.Millisecond { // the ring is empty: only the batch in flight is late
		t.Errorf("behind %v although Kafka has not confirmed the first position", b)
	}
	slowest, started := time.Duration(0), time.Now()
	for n := int64(1); n <= 3000; n++ {
		one := time.Now()
		p.Add(at("d1", base+n))
		slowest = max(slowest, time.Since(one))
	}
	if took := time.Since(started); took > time.Second {
		t.Errorf("3,000 positions took %v (slowest %v) while Kafka was frozen", took, slowest)
	}
	if p.Waiting() != 1000 || e.counts.get(dropped) != 2000 {
		t.Fatalf("%d waiting and %d dropped, want 1000 and 2000", p.Waiting(), e.counts.get(dropped))
	}
	time.Sleep(300 * time.Millisecond)
	if b := p.Behind(); b < 300*time.Millisecond || b > 5*time.Second {
		t.Errorf("behind %v", b)
	}

	thaw()
	waitFor(t, "Kafka to catch up", func() bool { return e.counts.get(sent) == 1001 })
	if b := p.Behind(); b != 0 {
		t.Errorf("still %v behind", b)
	}
	closeWithin(p, 5*time.Second)
	records := e.read(1001)
	if len(records) != 1001 {
		t.Fatalf("%d records, want 1001", len(records))
	}
	for i, r := range records {
		want := base
		if i > 0 {
			want = base + 2000 + int64(i) // the newest 1,000, in order
		}
		if r.Timestamp.UnixMilli() != want {
			t.Fatalf("record %d is position %d, want %d", i, r.Timestamp.UnixMilli()-base, want-base)
		}
	}
	if n := strings.Count(e.logs.String(), "kafka_buffer_full"); n != 1 {
		t.Errorf("%d log lines for 2,000 lost positions, want 1", n)
	}
}

func TestKafkaMayStartLater(t *testing.T) {
	if os.Getenv("KAFKA_TEST_BROKERS") != "" {
		t.Skip("needs a Kafka that is down")
	}
	l, err := net.Listen("tcp", "127.0.0.1:0") // a free port
	if err != nil {
		t.Fatal(err)
	}
	port := l.Addr().(*net.TCPAddr).Port
	l.Close()
	e := &env{t: t, topic: "later", logs: &syncBuffer{}, counts: &counts{n: map[string]int{}},
		brokers: []string{fmt.Sprintf("127.0.0.1:%d", port)}}
	p := e.producer(nil)
	defer closeWithin(p, time.Second)
	for n := range int64(50) {
		p.Add(at("d1", 1000+n))
	}
	waitFor(t, "a warning in the log", func() bool { return strings.Contains(e.logs.String(), "kafka_client_message") })
	if e.counts.get(failed) != 0 {
		t.Fatalf("%d positions given up", e.counts.get(failed))
	}
	e.startFake(kfake.Ports(port))
	waitFor(t, "the positions to arrive", func() bool { return e.counts.get(sent) == 50 })
	if !strings.Contains(e.logs.String(), fmt.Sprintf(" addr=127.0.0.1:%d ", port)) {
		t.Errorf("the log does not name the broker: %s", e.logs.String())
	}
	if n := strings.Count(e.logs.String(), "kafka_client_message"); n > 2 {
		t.Errorf("%d warnings within seconds, want one per 20 s", n)
	}
}

func TestAMissingTopicIsCountedAndLoggedOnce(t *testing.T) {
	e := setup(t)
	e.needsFake()
	p := e.producer(func(o *Options) { o.Topic = "no.such.topic" })
	for n := range int64(100) {
		p.Add(at("secret-driver", n+1))
	}
	waitFor(t, "Kafka's refusal", func() bool { return e.counts.get(failed) == 100 })
	closeWithin(p, time.Second)
	logs := logtest.WithoutTimes(e.logs.String())
	if n := strings.Count(logs, "kafka_positions_failed"); n != 1 || !strings.Contains(logs, "UNKNOWN_TOPIC") {
		t.Fatalf("%d log lines, want 1 with the reason: %s", n, logs)
	}
	if strings.Contains(logs, "secret-driver") || strings.Contains(logs, "12.97") {
		t.Fatalf("a driver or a position reached the logs: %s", logs)
	}
}

// Kafka has lost its disk, and the topic has been made again: same name, another topic. That must not
// need a restart of the gateway, and what was on its way must not be lost.
func TestATopicThatIsMadeAgainGetsThePositionsToo(t *testing.T) {
	e := setup(t)
	p := e.producer(nil)
	defer closeWithin(p, 5*time.Second)
	for round := range 3 {
		if round > 0 {
			e.madeAgain()
		}
		for n := range int64(200) {
			p.Add(at(fmt.Sprintf("d%d", n%7), n+1))
		}
		waitFor(t, "Kafka's answer", func() bool { return e.counts.get(sent)+e.counts.get(failed) == 200*(round+1) })
		if n := e.counts.get(failed); n != 0 {
			t.Fatalf("round %d: %d positions lost: %s", round, n, e.logs.String())
		}
		last := map[string]int64{}
		records := e.read(200)
		if len(records) != 200 {
			t.Fatalf("round %d: %d positions in the topic", round, len(records))
		}
		for _, r := range records {
			if now := r.Timestamp.UnixMilli(); now <= last[string(r.Key)] {
				t.Fatalf("round %d: position %d of %s after %d", round, now, r.Key, last[string(r.Key)])
			} else {
				last[string(r.Key)] = now
			}
		}
	}
	if n := strings.Count(e.logs.String(), "kafka_topic_made_again"); n != 2 {
		t.Errorf("%d lines about the new topic, want 2: %s", n, e.logs.String())
	}
}

// --- stopping ---------------------------------------------------------------------

func TestCloseSendsEverythingThatWaits(t *testing.T) {
	e := setup(t)
	p := e.producer(nil)
	const n = 3*batchMax + 7
	for i := range int64(n) {
		p.Add(at(fmt.Sprint("d", i%50), i+1))
	}
	closeWithin(p, 10*time.Second)
	if e.counts.get(sent) != n || p.Waiting() != 0 {
		t.Fatalf("%d of %d sent, %d waiting", e.counts.get(sent), n, p.Waiting())
	}
	if !strings.Contains(e.logs.String(), `"positions_lost":0`) {
		t.Fatalf("no clean stop in the log: %s", e.logs.String())
	}
}

// A pod must stop although Kafka hangs, and say what it lost.
func TestCloseGivesUpOnAFrozenKafka(t *testing.T) {
	e := setup(t)
	e.needsFake()
	p := e.producer(nil)
	defer e.freeze()()
	const n = batchMax + 100
	for i := range int64(n) {
		p.Add(at("d1", i+1))
	}
	waitFor(t, "a batch in flight", func() bool { return p.Waiting() < n })
	if took := closeWithin(p, 500*time.Millisecond); took < 400*time.Millisecond || took > 2*time.Second {
		t.Fatalf("Close took %v, want about the 500 ms it was given", took)
	}
	if e.counts.get(failed) != n {
		t.Fatalf("%d counted as failed, want %d", e.counts.get(failed), n)
	}
	if !strings.Contains(e.logs.String(), fmt.Sprintf(`"positions_lost":%d`, n)) {
		t.Fatalf("the loss is not in the log: %s", e.logs.String())
	}
}
