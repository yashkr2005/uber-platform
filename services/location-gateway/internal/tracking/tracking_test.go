package tracking

import (
	"bytes"
	"context"
	"crypto/rand"
	"fmt"
	"log/slog"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/alicebob/miniredis/v2"
	"github.com/redis/go-redis/v9"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity/identitytest"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/location"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging/logtest"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/registry"
)

// Tests run against an in-memory Redis (miniredis), or against a real one when
// REDIS_TEST_ADDR is set (make gateway-it).
type env struct {
	t     *testing.T
	mini  *miniredis.Miniredis
	login identity.Redis // the gateway's own, with its few rights
	rdb   *redis.Client
	logs  *syncBuffer
}

func newEnv(t *testing.T) *env {
	t.Helper()
	e := &env{t: t, logs: &syncBuffer{}}
	gateway, admin, _, real := identitytest.Stack(t)
	if !real {
		e.mini = miniredis.RunT(t)
		gateway = identity.Redis{Addr: e.mini.Addr()}
		admin = gateway
	}
	e.login = gateway
	e.rdb = registry.NewClient(admin)
	t.Cleanup(func() { e.rdb.Close() })
	return e
}

// id returns a fresh UUID; on a real Redis its keys are deleted afterwards.
func (e *env) id() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	id := fmt.Sprintf("%x-%x-%x-%x-%x", b[:4], b[4:6], b[6:8], b[8:10], b[10:])
	e.t.Cleanup(func() {
		ctx := context.Background()
		keys, _ := e.rdb.Keys(ctx, "trip:*{"+id+"}*").Result()
		e.rdb.Del(ctx, append(keys, registry.Key(id))...)
	})
	return id
}

// pod is one gateway: a Tracker and the riders whose sockets it holds.
type pod struct {
	*Tracker
	addr   string
	env    *env
	mu     sync.Mutex
	riders map[string][]string // frames by rider; a missing key means no socket here
	counts map[string]int
}

func (e *env) pod(name string) *pod {
	e.t.Helper()
	p := &pod{addr: name + "-" + e.id() + ":9090", env: e, riders: map[string][]string{}, counts: map[string]int{}}
	rdb := registry.NewClient(e.login)
	p.Tracker = New(Options{Redis: rdb, Pod: p.addr, Log: slog.New(slog.NewJSONHandler(e.logs, nil)),
		Deliver: func(riderID string, frame []byte) bool {
			p.mu.Lock()
			defer p.mu.Unlock()
			if _, here := p.riders[riderID]; !here {
				return false
			}
			p.riders[riderID] = append(p.riders[riderID], string(frame))
			return true
		},
		Count: func(result string, n int) {
			p.mu.Lock()
			defer p.mu.Unlock()
			p.counts[result] += n
		}})
	ctx, cancel := context.WithCancel(context.Background())
	ended := make(chan struct{})
	go func() { p.Run(ctx); close(ended) }()
	e.t.Cleanup(func() { cancel(); <-ended; rdb.Close() })
	e.waitFor("the pod to listen", func() bool { return p.listeners() == 1 })
	return p
}

func (p *pod) listeners() int64 {
	return p.env.rdb.PubSubNumSub(context.Background(), channel(p.addr)).Val()[channel(p.addr)]
}

// connect puts the rider's socket on this pod, as the registry records it.
func (p *pod) connect(riderID string) {
	p.mu.Lock()
	p.riders[riderID] = nil
	p.mu.Unlock()
	p.env.rdb.Set(context.Background(), registry.Key(riderID), p.addr+" 00f1e2d3c4b5a697 1798254935994", time.Minute)
}

func (p *pod) frames(riderID string) []string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return append([]string(nil), p.riders[riderID]...)
}

func (p *pod) count(result string) int {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.counts[result]
}

func (e *env) waitFor(what string, cond func() bool) {
	e.t.Helper()
	for deadline := time.Now().Add(10 * time.Second); !cond(); time.Sleep(5 * time.Millisecond) {
		if time.Now().After(deadline) {
			e.t.Fatalf("timed out waiting for %s", what)
		}
	}
}

// settle waits until this pod has handled every position added so far: one for
// a driver and rider of its own comes out last.
func (p *pod) settle() {
	p.env.t.Helper()
	trip, driver, rider := p.env.id(), p.env.id(), p.env.id()
	p.mu.Lock()
	p.riders[rider] = nil
	p.mu.Unlock()
	must(p.env.t, p.Tracker, trip, driver, rider)
	for range 2 { // the first may share a round with the positions before it
		n := len(p.frames(rider))
		p.Add(at(driver, 1))
		p.env.waitFor("the last position", func() bool { return len(p.frames(rider)) > n })
	}
	time.Sleep(20 * time.Millisecond) // and through Redis to another pod
}

func must(t *testing.T, tr *Tracker, trip, driver, rider string) {
	t.Helper()
	if ok, err := tr.Start(context.Background(), trip, driver, rider); err != nil || !ok {
		t.Fatalf("start: %v %v", ok, err)
	}
}

func stop(t *testing.T, tr *Tracker, trip, driver string) {
	t.Helper()
	if err := tr.Stop(context.Background(), trip, driver); err != nil {
		t.Fatal(err)
	}
}

func at(driver string, n int64) location.Position {
	heading, speed, accuracy := 90.0, 12.0, 5.0
	return location.Position{Ping: location.Ping{DriverID: driver, CityID: "BLR", Lat: 12.9716, Lng: 77.5946,
		Heading: &heading, SpeedMps: &speed, AccuracyM: &accuracy}, Cell: "8860145b49fffff", SeenMs: n}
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

// --- who sees the driver -------------------------------------------------------

func TestTheRiderFollowsTheDriverOnTheSameAndOnAnotherPod(t *testing.T) {
	e := newEnv(t)
	a, b := e.pod("a"), e.pod("b")
	trip1, driver1, near := e.id(), e.id(), e.id()
	trip2, driver2, far := e.id(), e.id(), e.id()
	a.connect(near)
	b.connect(far)
	must(t, a.Tracker, trip1, driver1, near)
	must(t, a.Tracker, trip2, driver2, far)
	a.Add(at(driver1, 1798254935994))
	a.Add(at(driver2, 1798254935994))

	e.waitFor("both riders", func() bool { return len(a.frames(near)) == 1 && len(b.frames(far)) == 1 })
	// Exactly this: no speed, no accuracy, nothing else about the driver.
	want := `{"type":"driver_location","trip_id":"` + trip2 + `","lat":12.9716,"lng":77.5946,"heading":90,"seen_ms":1798254935994}`
	if got := b.frames(far)[0]; got != want {
		t.Fatalf("got  %s\nwant %s", got, want)
	}
	if got := a.frames(near)[0]; got != strings.Replace(want, trip2, trip1, 1) {
		t.Fatalf("got %s", got)
	}
	e.waitFor("the counters", func() bool { return a.count(SamePod) == 1 && a.count(OtherPod) == 1 })
}

func TestADriverWithoutATripIsSeenByNobody(t *testing.T) {
	e := newEnv(t)
	a := e.pod("a")
	rider, driver := e.id(), e.id()
	a.connect(rider)
	a.Add(at(driver, 1))
	a.settle()
	if got := a.frames(rider); len(got) != 0 {
		t.Fatalf("rider got %v", got)
	}
	if n := a.count(RiderOffline) + a.count(OtherPod) + a.count(Failed); n != 0 {
		t.Fatalf("%d positions of idle drivers counted", n)
	}
}

// The driver changes pods during the trip and the stop reaches only one pod.
// With the list of trips in each pod's memory the rider would lose the car
// after the change, and see it again after the trip, once the driver is back
// on the first pod.
func TestAStopCountsForAllPodsAndAChangeOfPodsLosesNothing(t *testing.T) {
	e := newEnv(t)
	a, b := e.pod("a"), e.pod("b")
	trip, driver, rider := e.id(), e.id(), e.id()
	b.connect(rider)
	must(t, a.Tracker, trip, driver, rider)
	a.Add(at(driver, 1))
	e.waitFor("the first position", func() bool { return len(b.frames(rider)) == 1 })
	b.Add(at(driver, 2)) // the driver is on pod b now
	e.waitFor("the position from the new pod", func() bool { return len(b.frames(rider)) == 2 })

	stop(t, b.Tracker, trip, driver)
	a.Add(at(driver, 3)) // back on pod a, which nobody told
	b.Add(at(driver, 4))
	a.settle()
	b.settle()
	if got := b.frames(rider); len(got) != 2 {
		t.Fatalf("the rider still sees the driver after the trip: %v", got[2:])
	}
}

// core-platform repeats a call it got no answer for, so a start can arrive
// after the stop. It must not switch the tracking on for good.
func TestAStartAfterTheStopIsRefused(t *testing.T) {
	e := newEnv(t)
	a := e.pod("a")
	trip, driver, rider := e.id(), e.id(), e.id()
	a.connect(rider)
	stop(t, a.Tracker, trip, driver)
	if ok, err := a.Start(context.Background(), trip, driver, rider); err != nil || ok {
		t.Fatalf("a start after the stop: %v %v, want refused", ok, err)
	}
	a.Add(at(driver, 1))
	a.settle()
	if got := a.frames(rider); len(got) != 0 {
		t.Fatalf("rider got %v", got)
	}

	next := e.id() // the driver's next trip is not affected
	must(t, a.Tracker, next, driver, rider)
	stop(t, a.Tracker, trip, driver) // nor is it by another late stop of the old one
	a.Add(at(driver, 2))
	e.waitFor("the next trip", func() bool { return len(a.frames(rider)) == 1 })
	if !strings.Contains(a.frames(rider)[0], next) {
		t.Fatalf("got %v", a.frames(rider))
	}
}

func TestTheNextRiderTakesThePlaceOfTheLast(t *testing.T) {
	e := newEnv(t)
	a := e.pod("a")
	trip1, trip2, driver, rider1, rider2 := e.id(), e.id(), e.id(), e.id(), e.id()
	a.connect(rider1)
	a.connect(rider2)
	must(t, a.Tracker, trip1, driver, rider1)
	must(t, a.Tracker, trip2, driver, rider2) // the stop of trip 1 got lost
	a.Add(at(driver, 1))
	e.waitFor("the second rider", func() bool { return len(a.frames(rider2)) == 1 })
	if got := a.frames(rider1); len(got) != 0 {
		t.Fatalf("the first rider still sees the driver: %v", got)
	}
}

// A trip nobody stops (core-platform crashed) ends by itself. Every start
// begins the time again; positions do not, or it would never end.
func TestAForgottenTripEndsByItself(t *testing.T) {
	e := newEnv(t)
	a := e.pod("a")
	trip, driver, rider := e.id(), e.id(), e.id()
	a.connect(rider)
	must(t, a.Tracker, trip, driver, rider)
	ctx := context.Background()
	left := func(key string) time.Duration { return e.rdb.PTTL(ctx, key).Val() }
	if got := left(liveKey(driver)); got > TTL || got < TTL-time.Minute {
		t.Fatalf("time limit %v, want %v", got, TTL)
	}
	e.rdb.PExpire(ctx, liveKey(driver), time.Minute)
	a.Add(at(driver, 1))
	e.waitFor("the position", func() bool { return len(a.frames(rider)) == 1 })
	if got := left(liveKey(driver)); got > time.Minute {
		t.Fatalf("a position extended the time limit to %v", got)
	}
	must(t, a.Tracker, trip, driver, rider)
	if got := left(liveKey(driver)); got < TTL-time.Minute {
		t.Fatalf("a repeated start left %v", got)
	}
	stop(t, a.Tracker, trip, driver)
	if got := left(endedKey(driver, trip)); got > TTL || got < TTL-time.Minute {
		t.Fatalf("a stopped trip is remembered for %v, want %v: as long as a start could be outstanding", got, TTL)
	}
}

// --- the driver never waits ------------------------------------------------------

func TestOnlyTheNewestPositionIsPassedOn(t *testing.T) {
	e := newEnv(t)
	a := e.pod("a")
	trip, driver, rider := e.id(), e.id(), e.id()
	a.connect(rider)
	must(t, a.Tracker, trip, driver, rider)
	for n := int64(1); n <= 1000; n++ { // held back in a tunnel, arriving together
		a.Add(at(driver, n))
	}
	a.settle()
	got := a.frames(rider)
	if len(got) == 0 || len(got) > 10 || !strings.Contains(got[len(got)-1], `"seen_ms":1000}`) {
		t.Fatalf("%d frames, last %v", len(got), got[max(0, len(got)-1):])
	}
}

func TestMoreDriversThanOneRoundTripCarries(t *testing.T) {
	e := newEnv(t)
	a, b := e.pod("a"), e.pod("b")
	const n = 2*batchSize + 1
	type pair struct{ trip, driver, rider string }
	pairs := make([]pair, n)
	pipe := e.rdb.Pipeline()
	for i := range pairs {
		p := pair{fmt.Sprintf("trip-%d", i), fmt.Sprintf("%s-%d", a.addr, i), fmt.Sprintf("%s-%d", b.addr, i)}
		pairs[i] = p
		b.mu.Lock()
		b.riders[p.rider] = nil
		b.mu.Unlock()
		pipe.Set(context.Background(), liveKey(p.driver), p.trip+" "+p.rider, time.Minute)
		pipe.Set(context.Background(), registry.Key(p.rider), b.addr+" c 1", time.Minute)
	}
	if _, err := pipe.Exec(context.Background()); err != nil {
		t.Fatal(err)
	}
	for _, p := range pairs {
		a.Add(at(p.driver, 1))
	}
	e.waitFor("every rider", func() bool {
		for _, p := range pairs {
			if len(b.frames(p.rider)) != 1 {
				return false
			}
		}
		return true
	})
}

// --- when something is missing ---------------------------------------------------

func TestARiderWithoutASocketIsNotAFailure(t *testing.T) {
	e := newEnv(t)
	a := e.pod("a")
	trip, driver, rider := e.id(), e.id(), e.id()
	must(t, a.Tracker, trip, driver, rider)
	a.Add(at(driver, 1))
	e.waitFor("the count", func() bool { return a.count(RiderOffline) == 1 })
	// An entry that names this very pod, although the socket is gone.
	e.rdb.Set(context.Background(), registry.Key(rider), a.addr+" c 1", time.Minute)
	a.Add(at(driver, 2))
	e.waitFor("the count", func() bool { return a.count(RiderOffline) == 2 })
	if a.count(Failed) != 0 {
		t.Fatal("counted as failed")
	}
}

func TestAPodThatDoesNotListenIsCountedAndLoggedOnce(t *testing.T) {
	e := newEnv(t)
	a := e.pod("a")
	trip, driver, rider := e.id(), e.id(), e.id()
	e.rdb.Set(context.Background(), registry.Key(rider), "10.9.9.9:9090 c 1", time.Minute)
	must(t, a.Tracker, trip, driver, rider)
	for n := 1; n <= 3; n++ {
		a.Add(at(driver, int64(n)))
		e.waitFor("the count", func() bool { return a.count(Failed) == n })
	}
	if n := strings.Count(e.logs.String(), "live_tracking_failed"); n != 1 {
		t.Fatalf("%d log lines for 3 failures, want 1", n)
	}
	if logs := logtest.WithoutTimes(e.logs.String()); strings.Contains(logs, "12.9716") || strings.Contains(logs, "77.5946") {
		t.Fatal("a position reached the logs")
	}
}

// Redis down: start and stop say so, the driver's Add returns at once, and
// nobody sees a position. When Redis is back everything goes on, the
// subscription of the other pod included.
func TestRedisGoneAndBack(t *testing.T) {
	e := newEnv(t)
	if e.mini == nil {
		t.Skip("stops Redis")
	}
	a, b := e.pod("a"), e.pod("b")
	trip, driver, rider := e.id(), e.id(), e.id()
	b.connect(rider)
	must(t, a.Tracker, trip, driver, rider)
	saved, entry := e.rdb.Get(context.Background(), liveKey(driver)).Val(), e.rdb.Get(context.Background(), registry.Key(rider)).Val()

	e.mini.Close()
	if _, err := a.Start(context.Background(), trip, driver, rider); err == nil {
		t.Fatal("a start that was not saved must fail")
	}
	if err := a.Stop(context.Background(), trip, driver); err == nil {
		t.Fatal("a stop that was not saved must fail, or core-platform would not repeat it")
	}
	began := time.Now()
	for n := int64(1); n <= 10_000; n++ {
		a.Add(at(driver, n))
	}
	if took := time.Since(began); took > time.Second {
		t.Fatalf("10,000 positions took %v with Redis down", took)
	}
	e.waitFor("the failure", func() bool { return a.count(Failed) > 0 })
	if len(b.frames(rider)) != 0 {
		t.Fatal("a position was passed on without asking Redis")
	}

	if err := e.mini.Restart(); err != nil {
		t.Fatal(err)
	}
	e.waitFor("pod b to listen again", func() bool { return b.listeners() == 1 })
	e.mini.Set(liveKey(driver), saved)
	e.mini.Set(registry.Key(rider), entry)
	a.Add(at(driver, 20_000))
	// Positions of the outage that were still waiting may come first; the app ignores older ones.
	e.waitFor("the position after the outage", func() bool {
		return strings.Contains(strings.Join(b.frames(rider), ""), `"seen_ms":20000}`)
	})
}
