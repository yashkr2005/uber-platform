// Package tracking shows a rider where their driver is, live, during the trip
// and not a moment longer.
//
//	trip:live:{<driver id>}             "<trip id> <rider id>": who sees this driver now
//	trip:ended:{<driver id>}:<trip id>  this trip was stopped; it cannot start again
//
// Both are in Redis, not in a pod's memory. A driver changes pods during a
// trip (a tunnel, a deploy). If each pod kept its own list, the new pod would
// not know the rider, and the old one, never told that the trip ended, would
// show the driver's position again when they came back to it.
//
// Every accepted position is looked up again before it is passed on, so a
// stop counts for all pods from the next lookup on, and while Redis does not
// answer nothing is passed on at all.
//
// The rider may be on another pod. Each pod listens on one Redis channel,
// ws:pod:<pod address>, named by the rider's registry entry (ws:conn), not on
// one channel per rider.
//
// Drivers never wait for any of this. Add keeps only the newest position per
// driver, and one goroutine passes them on, many per round trip.
package tracking

import (
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"strings"
	"sync"
	"time"

	"github.com/redis/go-redis/v9"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/location"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/registry"
)

const (
	// TTL ends the tracking of a trip whose stop never came. It counts from
	// the last start.
	TTL = 6 * time.Hour

	gather      = 50 * time.Millisecond // positions that arrive together share a round trip
	batchSize   = 500                   // positions per round trip
	callTimeout = 500 * time.Millisecond
	logEvery    = 20 * time.Second
	fromOthers  = 1000 // positions from other pods waiting for this one
)

// Results for the metrics.
const (
	SamePod      = "same_pod"      // given to the rider's socket here
	OtherPod     = "other_pod"     // sent to the pod that holds the rider's socket
	RiderOffline = "rider_offline" // the rider has no socket
	Failed       = "failed"        // Redis did not answer, or nobody listens at the other pod
)

func liveKey(driverID string) string          { return "trip:live:{" + driverID + "}" }
func endedKey(driverID, tripID string) string { return "trip:ended:{" + driverID + "}:" + tripID }
func channel(pod string) string               { return "ws:pod:" + pod }

var (
	// KEYS trip:live, trip:ended   ARGV "<trip> <rider>", TTL (ms)
	startScript = redis.NewScript(`
if redis.call('EXISTS', KEYS[2]) == 1 then
  return 0
end
redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
return 1`)

	// KEYS trip:live, trip:ended   ARGV trip, TTL (ms)
	stopScript = redis.NewScript(`
redis.call('SET', KEYS[2], '1', 'PX', ARGV[2])
local live = redis.call('GET', KEYS[1])
if live and string.sub(live, 1, #ARGV[1] + 1) == ARGV[1] .. ' ' then
  redis.call('DEL', KEYS[1])
end
return 1`)
)

// Options configures a Tracker.
type Options struct {
	// Redis runs the commands and holds the subscription.
	Redis *redis.Client
	// Pod is this pod's address in the registry (GRPC_ADVERTISE_ADDR).
	Pod string
	Log *slog.Logger
	// Deliver gives a frame to a rider whose socket is on this pod and
	// reports whether it is. It must not wait.
	Deliver func(riderID string, frame []byte) bool
	// Count counts n positions of drivers with a rider under one of the
	// results above (nil: not counted).
	Count func(result string, n int)
}

// Tracker passes drivers' positions on to their riders.
type Tracker struct {
	opt      Options
	failures *logging.Throttle

	mu      sync.Mutex
	newest  map[string]location.Position // by driver: accepted, not yet passed on
	arrived chan struct{}                // buffered: 1; newest is not empty
}

// New returns a Tracker; call Run.
func New(o Options) *Tracker {
	if o.Count == nil {
		o.Count = func(string, int) {}
	}
	return &Tracker{opt: o, failures: logging.NewThrottle(logEvery), newest: make(map[string]location.Position),
		arrived: make(chan struct{}, 1)}
}

// Start lets the rider follow the driver until Stop, for at most TTL. It
// returns false if the trip was stopped before: a start that was sent again
// and overtaken by the stop must not switch the tracking on for good. A new
// trip takes the place of the driver's last one.
func (t *Tracker) Start(ctx context.Context, tripID, driverID, riderID string) (bool, error) {
	ctx, cancel := context.WithTimeout(ctx, callTimeout)
	defer cancel()
	n, err := startScript.Run(ctx, t.opt.Redis, []string{liveKey(driverID), endedKey(driverID, tripID)},
		tripID+" "+riderID, TTL.Milliseconds()).Int()
	if err != nil {
		return false, fmt.Errorf("start tracking: %w", err)
	}
	return n == 1, nil
}

// Stop ends the tracking of this trip for good. Another trip of the driver
// goes on. nil means that no position accepted from now on reaches the rider.
func (t *Tracker) Stop(ctx context.Context, tripID, driverID string) error {
	ctx, cancel := context.WithTimeout(ctx, callTimeout)
	defer cancel()
	if err := stopScript.Run(ctx, t.opt.Redis, []string{liveKey(driverID), endedKey(driverID, tripID)},
		tripID, TTL.Milliseconds()).Err(); err != nil {
		return fmt.Errorf("stop tracking: %w", err)
	}
	return nil
}

// Add takes an accepted position. It never waits: while Redis is slow, a
// driver's newer position replaces the older one, so memory is bounded by the
// number of drivers on this pod.
func (t *Tracker) Add(p location.Position) {
	t.mu.Lock()
	t.newest[p.DriverID] = p
	t.mu.Unlock()
	select {
	case t.arrived <- struct{}{}:
	default:
	}
}

// Run passes positions on, to other pods and from them, until ctx ends.
func (t *Tracker) Run(ctx context.Context) {
	var listener sync.WaitGroup
	listener.Go(func() { t.listen(ctx) })
	defer listener.Wait()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.arrived:
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(gather):
		}
		t.mu.Lock()
		todo := t.newest
		t.newest = make(map[string]location.Position, len(todo))
		t.mu.Unlock()
		batch := make([]location.Position, 0, min(len(todo), batchSize))
		for _, p := range todo {
			if batch = append(batch, p); len(batch) == batchSize {
				t.forward(ctx, batch)
				batch = batch[:0]
			}
		}
		t.forward(ctx, batch)
	}
}

// frame is what the rider's app gets. Speed and accuracy are not for the
// rider. After a driver changed pods, two positions can arrive in the wrong
// order: the app ignores one with an older seen_ms.
type frame struct {
	Type    string   `json:"type"`
	TripID  string   `json:"trip_id"`
	Lat     float64  `json:"lat"`
	Lng     float64  `json:"lng"`
	Heading *float64 `json:"heading,omitempty"`
	SeenMs  int64    `json:"seen_ms"`
}

type delivery struct {
	riderID string
	frame   []byte
}

// forward passes on the positions of drivers who have a rider: straight to
// the socket when the rider is on this pod, else through Redis.
func (t *Tracker) forward(ctx context.Context, batch []location.Position) {
	if len(batch) == 0 {
		return
	}
	trips, err := t.ask(ctx, len(batch), func(p redis.Pipeliner, i int) redis.Cmder { return p.Get(ctx, liveKey(batch[i].DriverID)) })
	if err != nil {
		t.failed(len(batch), err)
		return
	}
	var elsewhere []delivery
	here := 0
	for i, p := range batch {
		tripID, riderID, tracked := strings.Cut(trips[i], " ")
		if !tracked {
			continue
		}
		text, err := json.Marshal(frame{Type: "driver_location", TripID: tripID, Lat: p.Lat, Lng: p.Lng, Heading: p.Heading, SeenMs: p.SeenMs})
		if err != nil { // impossible: the position was checked
			continue
		}
		if t.opt.Deliver(riderID, text) {
			here++
		} else {
			elsewhere = append(elsewhere, delivery{riderID, text})
		}
	}
	t.opt.Count(SamePod, here)
	if len(elsewhere) == 0 {
		return
	}

	entries, err := t.ask(ctx, len(elsewhere), func(p redis.Pipeliner, i int) redis.Cmder {
		return p.Get(ctx, registry.Key(elsewhere[i].riderID))
	})
	if err != nil {
		t.failed(len(elsewhere), err)
		return
	}
	var reachable []delivery
	var pods []string
	for i, d := range elsewhere {
		// An entry naming this pod is left over: the socket was just not found.
		if pod := registry.Pod(entries[i]); pod != "" && pod != t.opt.Pod {
			reachable, pods = append(reachable, d), append(pods, pod)
		}
	}
	t.opt.Count(RiderOffline, len(elsewhere)-len(reachable))
	if len(reachable) == 0 {
		return
	}

	receivers, err := t.ask(ctx, len(reachable), func(p redis.Pipeliner, i int) redis.Cmder {
		d := reachable[i]
		return p.Publish(ctx, channel(pods[i]), append([]byte(d.riderID+" "), d.frame...))
	})
	if err != nil {
		t.failed(len(reachable), err)
		return
	}
	heard := 0
	for _, n := range receivers {
		if n != "0" {
			heard++
		}
	}
	t.opt.Count(OtherPod, heard)
	if deaf := len(reachable) - heard; deaf > 0 {
		t.failed(deaf, fmt.Errorf("no pod listens where the registry says the rider is"))
	}
}

// ask runs n commands in one round trip. A missing key is an empty answer.
func (t *Tracker) ask(ctx context.Context, n int, command func(redis.Pipeliner, int) redis.Cmder) ([]string, error) {
	ctx, cancel := context.WithTimeout(ctx, 2*callTimeout)
	defer cancel()
	pipe := t.opt.Redis.Pipeline()
	for i := range n {
		command(pipe, i)
	}
	cmds, err := pipe.Exec(ctx)
	if len(cmds) < n {
		return nil, fmt.Errorf("no answer from Redis: %w", err)
	}
	answers := make([]string, n)
	for i, cmd := range cmds {
		if err := cmd.Err(); err != nil && err != redis.Nil {
			return nil, err
		}
		switch c := cmd.(type) {
		case *redis.StringCmd:
			answers[i] = c.Val()
		case *redis.IntCmd:
			answers[i] = fmt.Sprint(c.Val())
		}
	}
	return answers, nil
}

func (t *Tracker) failed(n int, err error) {
	t.opt.Count(Failed, n)
	if ok, held := t.failures.Allow(); ok {
		t.opt.Log.Warn("live_tracking_failed", "error", err, "positions", n, "similar_failures_not_logged", held)
	}
}

// listen delivers what other pods send to this one. The client library
// subscribes again by itself after a lost connection.
func (t *Tracker) listen(ctx context.Context) {
	sub := t.opt.Redis.Subscribe(ctx, channel(t.opt.Pod))
	defer sub.Close()
	messages := sub.Channel(redis.WithChannelSize(fromOthers))
	for {
		select {
		case <-ctx.Done():
			return
		case m, ok := <-messages:
			if !ok {
				return
			}
			if riderID, text, ok := strings.Cut(m.Payload, " "); ok {
				t.opt.Deliver(riderID, []byte(text)) // gone meanwhile: the next position finds the rider's new pod
			}
		}
	}
}
