package registry

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/tls"
	"encoding/hex"
	"io"
	"log/slog"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/alicebob/miniredis/v2"
	"github.com/redis/go-redis/v9"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity/identitytest"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

// Tests run against an in-memory Redis (miniredis), or against a real one
// when REDIS_TEST_ADDR is set (make gateway-it, on the stack's Redis).

type env struct {
	t     *testing.T
	login identity.Redis // the gateway's own, with its few rights
	mini  *miniredis.Miniredis
	rdb   *redis.Client // the test's own view of Redis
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
	e.rdb = NewClient(admin)
	t.Cleanup(func() { e.rdb.Close() })
	return e
}

// registry returns a Registry for one "pod", with a short TTL so tests can
// watch entries expire.
func (e *env) registry(pod string, login identity.Redis, ttl time.Duration) *Registry {
	rdb := NewClient(login)
	e.t.Cleanup(func() { rdb.Close() })
	log := slog.New(slog.NewJSONHandler(e.logs, nil))
	return New(rdb, Options{Pod: pod, Log: log, TTL: ttl, RenewEvery: ttl / 3})
}

// at is the same login at another address: a proxy in front of Redis.
func (e *env) at(addr string) identity.Redis {
	login := e.login
	login.Addr = addr
	return login
}

// user returns a fresh user ID; on a real Redis its key is deleted afterwards.
func (e *env) user() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	id := hex.EncodeToString(b)
	e.t.Cleanup(func() { e.rdb.Del(context.Background(), Key(id)) })
	return id
}

// owner is the entry without its claim time: "<pod> <connection id>".
func (e *env) owner(userID string) string {
	v := e.get(userID)
	if i := strings.LastIndexByte(v, ' '); i > 0 {
		return v[:i]
	}
	return v
}

func (e *env) get(userID string) string {
	v, err := e.rdb.Get(context.Background(), Key(userID)).Result()
	if err == redis.Nil {
		return ""
	}
	if err != nil {
		e.t.Fatal(err)
	}
	return v
}

// advance lets time pass for key expiry.
func (e *env) advance(d time.Duration) {
	if e.mini != nil {
		e.mini.FastForward(d)
	} else {
		time.Sleep(d)
	}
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

func never(Loss) {}

// --- the entry ------------------------------------------------------------------

func TestAClaimNamesThePodAndTheConnectionAndExpires(t *testing.T) {
	e := newEnv(t)
	if Key("u1") != "ws:conn:{u1}" {
		t.Fatalf("key %q: the user ID must be the Redis Cluster hash tag", Key("u1"))
	}
	r := e.registry("10.0.4.18:9090", e.login, 600*time.Millisecond)
	u := e.user()
	before := time.Now().UnixMilli()
	r.Claim(u, "c1", 0, never)

	f := strings.Fields(e.get(u))
	if len(f) != 3 || f[0] != "10.0.4.18:9090" || f[1] != "c1" {
		t.Fatalf("entry %q, want \"<pod> <connection id> <claim time>\"", e.get(u))
	}
	if at, err := strconv.ParseInt(f[2], 10, 64); err != nil || at < before || at > time.Now().UnixMilli() {
		t.Fatalf("claim time %q, want unix milliseconds of the claim", f[2])
	}
	ttl := e.rdb.PTTL(context.Background(), Key(u)).Val()
	if ttl <= 0 || ttl > 600*time.Millisecond {
		t.Fatalf("TTL %s, want at most 600ms", ttl)
	}
	e.advance(700 * time.Millisecond) // nobody renews it: a crashed pod
	if got := e.get(u); got != "" {
		t.Fatalf("entry outlived its TTL: %q", got)
	}
}

func TestRenewalKeepsEntriesAlive(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, 600*time.Millisecond)
	u := e.user()
	r.Claim(u, "c1", 0, never)
	for i := 0; i < 3; i++ { // 3 x 400 ms: twice the TTL
		e.advance(400 * time.Millisecond)
		r.RenewAll(context.Background())
		// Each renewal restarts the TTL. Writing the entry back only after it
		// expired would leave the driver offline for up to a renewal period.
		if ttl := e.rdb.PTTL(context.Background(), Key(u)).Val(); ttl < 500*time.Millisecond {
			t.Fatalf("TTL %v right after renewal %d, want it restarted (600ms)", ttl, i+1)
		}
	}
	if got := e.owner(u); got != "pod-a:9090 c1" {
		t.Fatalf("renewed entry lost: %q", got)
	}
}

// Defaults: entries live 60 s and are renewed every 20 s; a TTL alone gets
// renewed every third of it, so one or two failed rounds drop nobody.
func TestRenewalRunsThreeTimesPerTTL(t *testing.T) {
	for _, c := range []struct{ ttl, wantTTL, wantEvery time.Duration }{
		{0, time.Minute, 20 * time.Second},
		{3 * time.Second, 3 * time.Second, time.Second},
	} {
		r := New(nil, Options{TTL: c.ttl})
		if r.ttl != c.wantTTL || r.every != c.wantEvery {
			t.Errorf("TTL %v: got TTL %v renewed every %v, want %v every %v", c.ttl, r.ttl, r.every, c.wantTTL, c.wantEvery)
		}
	}
}

// Run renews on its own, every third of the TTL, and stops with its context.
func TestRunRenewsUntilStopped(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, 600*time.Millisecond) // renews every 200 ms
	u := e.user()
	r.Claim(u, "c1", 0, never)
	ctx, cancel := context.WithCancel(context.Background())
	stopped := make(chan struct{})
	go func() { r.Run(ctx); close(stopped) }()

	for i := 0; i < 6; i++ { // 1.5 s: more than twice the TTL
		e.advance(250 * time.Millisecond)
		if e.mini != nil {
			time.Sleep(250 * time.Millisecond) // miniredis's clock moved; give the ticker real time too
		}
		if e.get(u) == "" {
			t.Fatalf("entry expired after %d x 250 ms although Run was renewing it", i+1)
		}
	}
	cancel()
	select {
	case <-stopped:
	case <-time.After(time.Second):
		t.Fatal("Run did not stop with its context")
	}
	e.advance(700 * time.Millisecond)
	if got := e.get(u); got != "" {
		t.Fatalf("still renewed after Run stopped: %q", got)
	}
}

// Redis restarted, or the entry expired while Redis was unreachable.
func TestALostEntryIsWrittenBackAtTheNextRenewal(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, time.Minute)
	u := e.user()
	r.Claim(u, "c1", 0, never)
	e.rdb.Del(context.Background(), Key(u))
	r.RenewAll(context.Background())
	if got := e.owner(u); got != "pod-a:9090 c1" {
		t.Fatalf("entry not written back: %q", got)
	}
}

// Found with a real restart of Redis: until the next renewal, up to 20 s
// later, no offer reached a driver.
func TestARestartOfRedisIsNoticedLongBeforeTheNextRenewal(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, 30*time.Second) // renews every 10 s, looks every second
	u := e.user()
	r.Claim(u, "c1", 0, never)
	r.RenewAll(context.Background())
	if r.forgotten(context.Background()) {
		t.Fatal("renewed a moment ago, yet it counts as forgotten")
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go r.Run(ctx)

	e.rdb.Del(context.Background(), Key(u), r.marker()) // all that Redis knew about this pod
	for deadline := time.Now().Add(4 * time.Second); e.get(u) == ""; time.Sleep(50 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("the entry did not come back")
		}
	}
	if got := e.owner(u); got != "pod-a:9090 c1" {
		t.Fatalf("written back as %q", got)
	}
}

// Redis restarts at the end of a renewal: the entries were still written to the
// old one. The new one must not be told that this pod's entries are there.
func TestARestartDuringARenewalIsNoticedToo(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, time.Minute)
	u := e.user()
	r.Claim(u, "c1", 0, never)
	r.rdb.AddHook(afterEntries(func() { e.rdb.Del(context.Background(), Key(u), r.marker()) }))
	r.RenewAll(context.Background())
	if e.get(u) != "" {
		t.Fatal("the test did not take the entry away")
	}
	if !r.forgotten(context.Background()) {
		t.Fatal("the entry is gone, and nobody has noticed")
	}
}

// afterEntries runs right after a batch of entries was written.
type afterEntries func()

func (afterEntries) DialHook(next redis.DialHook) redis.DialHook          { return next }
func (afterEntries) ProcessHook(next redis.ProcessHook) redis.ProcessHook { return next }
func (f afterEntries) ProcessPipelineHook(next redis.ProcessPipelineHook) redis.ProcessPipelineHook {
	return func(ctx context.Context, cmds []redis.Cmder) error {
		defer f()
		return next(ctx, cmds)
	}
}

func TestARenewalThatFailedInPartIsRepeatedSoon(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, time.Minute)
	u := e.user()
	r.Claim(u, "c1", 0, never)
	r.RenewAll(context.Background())
	ended, cancel := context.WithCancel(context.Background())
	r.afterSnapshot = cancel // nothing reaches Redis any more
	r.RenewAll(ended)
	r.afterSnapshot = nil
	if !r.forgotten(context.Background()) {
		t.Fatal("the marker of the renewal before counts for the one that failed")
	}
	r.RenewAll(context.Background())
	if r.forgotten(context.Background()) {
		t.Fatal("complete, yet it is repeated")
	}
}

// Redis crashes and is back at once, but every connection in the pool is dead.
// Encrypted, as in the stack: go-redis notices the others by itself.
func TestDeadConnectionsAreNoOutage(t *testing.T) {
	e := newEnv(t)
	login, p := e.encrypted()
	r := e.registry("pod-a:9090", login, time.Minute)
	u := e.user()
	fill := func() {
		t.Helper()
		var open []*redis.Conn
		for tries := 0; len(open) < 20; tries++ { // each has a connection of its own until it is closed; then it is in the pool
			c := r.rdb.Conn()
			if err := c.Ping(context.Background()).Err(); err == nil {
				open = append(open, c)
			} else if c.Close(); tries > 30 { // a few may still be from before the crash
				t.Fatal(err)
			}
		}
		for _, c := range open {
			c.Close()
		}
		if n := r.rdb.PoolStats().IdleConns; n < 20 {
			t.Fatalf("only %d connections in the pool", n)
		}
	}
	fill()
	p.cut()
	p.restore()
	r.Claim(u, "c1", 0, never) // one call
	if got := e.owner(u); got != "pod-a:9090 c1" {
		t.Fatalf("the first call after the crash wrote %q", got)
	}
	fill()
	p.cut()
	p.restore()
	e.rdb.Del(context.Background(), Key(u), r.marker())
	if !r.forgotten(context.Background()) {
		t.Fatal("the first look after the crash did not notice it")
	}
	r.RenewAll(context.Background())
	if got := e.owner(u); got != "pod-a:9090 c1" {
		t.Fatalf("the first renewal after the crash wrote %q", got)
	}

	// Redis stays away: the dead ones are used up, and then it is over.
	fill()
	p.cut()
	before := p.accepted.Load()
	r.Claim(e.user(), "c2", 0, never)
	if n := p.accepted.Load() - before; n > 5 {
		t.Fatalf("%d new connections for one call to a Redis that is down", n)
	}
}

// --- one socket per user ------------------------------------------------------------

// The user reconnected through pod B (a new network, a new phone) while the
// old socket on pod A was not yet closed.
func TestANewerSocketOnAnotherPodClosesTheOlderAtTheNextRenewal(t *testing.T) {
	e := newEnv(t)
	podA := e.registry("pod-a:9090", e.login, time.Minute)
	podB := e.registry("pod-b:9090", e.login, time.Minute)
	u := e.user()
	var replaced atomic.Int32
	podA.Claim(u, "old", 0, func(Loss) { replaced.Add(1) })
	podB.Claim(u, "new", 0, never)

	podA.Release(u, "nothing") // an unrelated release changes nothing
	podA.RenewAll(context.Background())
	if replaced.Load() != 1 || podA.Count() != 0 {
		t.Fatalf("old socket: replaced %d times, pod A still holds %d", replaced.Load(), podA.Count())
	}
	if got := e.owner(u); got != "pod-b:9090 new" {
		t.Fatalf("pod A's renewal overwrote the newer entry: %q", got)
	}

	podA.Release(u, "old") // the old socket's cleanup ...
	if got := e.owner(u); got != "pod-b:9090 new" {
		t.Fatalf("... deleted the newer entry: %q", got)
	}
	podB.Release(u, "new")
	if got := e.get(u); got != "" {
		t.Fatalf("own entry not deleted: %q", got)
	}
}

// The old socket on pod A ends (its TCP finally times out) before pod A's
// renewal noticed the newer socket on pod B: its cleanup must leave B's entry.
func TestTheOlderSocketEndingDoesNotDeleteTheNewerEntry(t *testing.T) {
	e := newEnv(t)
	podA := e.registry("pod-a:9090", e.login, time.Minute)
	podB := e.registry("pod-b:9090", e.login, time.Minute)
	u := e.user()
	podA.Claim(u, "old", 0, never)
	podB.Claim(u, "new", 0, never)
	podA.Release(u, "old")
	if got := e.owner(u); got != "pod-b:9090 new" {
		t.Fatalf("the old socket's cleanup deleted the newer entry: %q", got)
	}
}

// Two handshakes of one user on one pod in the same millisecond: the later
// claim gets the later claim time, so it wins and exactly one socket stays.
func TestClaimTimesOnOnePodAlwaysIncrease(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, time.Minute)
	at := time.Now()
	r.now = func() time.Time { return at } // the clock does not move between the two
	u := e.user()
	var replacedB, replacedA atomic.Int32
	r.Claim(u, "b", 0, func(Loss) { replacedB.Add(1) }) // names chosen so a tie would favour the older
	r.Claim(u, "a", 0, func(Loss) { replacedA.Add(1) })
	if got := e.owner(u); got != "pod-a:9090 a" || replacedB.Load() != 1 || replacedA.Load() != 0 || r.Count() != 1 {
		t.Fatalf("entry %q; b replaced %d times, a %d times; %d held", got, replacedB.Load(), replacedA.Load(), r.Count())
	}
}

func TestANewerSocketOnThisPodClosesTheOlderAtOnce(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, time.Minute)
	u := e.user()
	var replaced atomic.Int32
	r.Claim(u, "c1", 0, func(Loss) { replaced.Add(1) })
	r.Claim(u, "c2", 0, never)
	if replaced.Load() != 1 {
		t.Fatalf("older socket replaced %d times, want 1", replaced.Load())
	}
	r.Release(u, "c1") // the older socket closes and cleans up
	if got := e.owner(u); got != "pod-a:9090 c2" || r.Count() != 1 {
		t.Fatalf("entry %q, %d claimed", got, r.Count())
	}
}

// Newest claim wins, whatever order the writes reach Redis in.

// The user moved to pod B, but B's first write failed (a Redis blip). The
// old entry (pod A, whose socket is dead) must not make B close the live
// socket at its renewal: B takes the entry over, and A closes its socket.
func TestANewerSocketWhoseFirstWriteFailedStillWins(t *testing.T) {
	e := newEnv(t)
	p := newProxy(t, e.login.Addr)
	podA := e.registry("pod-a:9090", e.login, time.Minute)
	podB := e.registry("pod-b:9090", e.at(p.addr()), time.Minute)
	u := e.user()
	var oldReplaced, newReplaced atomic.Int32
	podA.Claim(u, "old", 0, func(Loss) { oldReplaced.Add(1) })
	p.cut()
	podB.Claim(u, "new", 0, func(Loss) { newReplaced.Add(1) })
	p.restore()

	podA.RenewAll(context.Background()) // A renews first: its entry is still there
	// B's first try may still meet a connection that was cut; the next renewal comes 20 s later, here at once.
	for i := 0; i < 5 && e.owner(u) != "pod-b:9090 new"; i++ {
		podB.RenewAll(context.Background())
	}
	if got := e.owner(u); got != "pod-b:9090 new" {
		t.Fatalf("entry %q after B's renewal, want B's socket", got)
	}
	podA.RenewAll(context.Background())
	if newReplaced.Load() != 0 || oldReplaced.Load() != 1 || podA.Count() != 0 || podB.Count() != 1 {
		t.Fatalf("new replaced %d times, old %d times; pod A holds %d, pod B %d",
			newReplaced.Load(), oldReplaced.Load(), podA.Count(), podB.Count())
	}
}

// Redis lost its data (restart without persistence) and the old pod's
// renewal came first: it writes the old entry back, the new pod takes over.
func TestAnOldSocketWrittenBackAfterARedisRestartDoesNotWin(t *testing.T) {
	e := newEnv(t)
	podA := e.registry("pod-a:9090", e.login, time.Minute)
	podB := e.registry("pod-b:9090", e.login, time.Minute)
	u := e.user()
	var oldReplaced, newReplaced atomic.Int32
	podA.Claim(u, "old", 0, func(Loss) { oldReplaced.Add(1) })
	podB.Claim(u, "new", 0, func(Loss) { newReplaced.Add(1) })
	e.rdb.Del(context.Background(), Key(u))

	podA.RenewAll(context.Background())
	podB.RenewAll(context.Background())
	podA.RenewAll(context.Background())
	if got := e.owner(u); got != "pod-b:9090 new" || newReplaced.Load() != 0 || oldReplaced.Load() != 1 {
		t.Fatalf("entry %q; new replaced %d times, old %d times", got, newReplaced.Load(), oldReplaced.Load())
	}
}

// A handshake that started earlier but whose write arrives later (pod A's
// Redis call was slow) must not overwrite the newer socket: it is closed.
func TestALateWriteOfAnOlderClaimLosesAtOnce(t *testing.T) {
	e := newEnv(t)
	podA := e.registry("pod-a:9090", e.login, time.Minute)
	podB := e.registry("pod-b:9090", e.login, time.Minute)
	podA.now = func() time.Time { return time.Now().Add(-2 * time.Second) }
	u := e.user()
	var oldReplaced atomic.Int32
	podB.Claim(u, "new", 0, never)
	podA.Claim(u, "old", 0, func(Loss) { oldReplaced.Add(1) })
	if got := e.owner(u); got != "pod-b:9090 new" || oldReplaced.Load() != 1 || podA.Count() != 0 {
		t.Fatalf("entry %q; old replaced %d times, pod A holds %d", got, oldReplaced.Load(), podA.Count())
	}
}

// Two claims with the same claim time (two pods, one millisecond): both
// pods agree on the winner, so exactly one socket survives.
func TestEqualClaimTimesHaveOneWinner(t *testing.T) {
	e := newEnv(t)
	at := time.Now()
	podA := e.registry("pod-a:9090", e.login, time.Minute)
	podB := e.registry("pod-b:9090", e.login, time.Minute)
	podA.now = func() time.Time { return at }
	podB.now = func() time.Time { return at }
	u := e.user()
	var replacedA, replacedB atomic.Int32
	podA.Claim(u, "a", 0, func(Loss) { replacedA.Add(1) })
	podB.Claim(u, "b", 0, func(Loss) { replacedB.Add(1) })
	podA.RenewAll(context.Background())
	podB.RenewAll(context.Background())
	if replacedA.Load()+replacedB.Load() != 1 || podA.Count()+podB.Count() != 1 {
		t.Fatalf("replaced: A %d, B %d; held: A %d, B %d (want exactly one winner)",
			replacedA.Load(), replacedB.Load(), podA.Count(), podB.Count())
	}
}

// An entry in another form (not three fields) counts as older.
func TestAnEntryInAnotherFormIsTakenOver(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, time.Minute)
	u := e.user()
	e.rdb.Set(context.Background(), Key(u), "pod-z:9090 9999999999999999", time.Minute)
	r.Claim(u, "c1", 0, never)
	if got := e.owner(u); got != "pod-a:9090 c1" {
		t.Fatalf("entry %q", got)
	}
}

// --- renewals racing with sockets that end or are replaced -------------------------

// A socket ended while a renewal ran: the renewal must not leave its entry
// behind (dispatch would see the driver online for a whole TTL).
func TestARenewalDoesNotBringBackASocketThatEndedMeanwhile(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, time.Minute)
	u := e.user()
	r.Claim(u, "c1", 0, never)
	r.afterSnapshot = func() { r.Release(u, "c1") } // ends between snapshot and write
	r.RenewAll(context.Background())
	if got := e.get(u); got != "" {
		t.Fatalf("the ended socket's entry is back: %q", got)
	}
}

// A socket replaced on this pod while a renewal ran: replaced is called
// once (by the newer Claim), not again by the renewal, and the newer entry stays.
func TestARenewalDoesNotReplaceASocketTwice(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, time.Minute)
	u := e.user()
	var replaced atomic.Int32
	r.Claim(u, "c1", 0, func(Loss) { replaced.Add(1) })
	r.afterSnapshot = func() { r.Claim(u, "c2", 0, never) }
	r.RenewAll(context.Background())
	if got := e.owner(u); got != "pod-a:9090 c2" || replaced.Load() != 1 || r.Count() != 1 {
		t.Fatalf("entry %q; c1 replaced %d times; %d held", got, replaced.Load(), r.Count())
	}
}

// --- Redis trouble ------------------------------------------------------------------

// A Redis that accepts connections but never answers (overloaded, a
// network black hole) must not hold up the socket for long.
func TestASlowRedisCostsASocketAtMostHalfASecond(t *testing.T) {
	e := newEnv(t)
	hole := blackHole(t)
	r := e.registry("pod-a:9090", e.at(hole), time.Minute)

	u := e.user()
	for _, op := range []struct {
		name string
		run  func()
	}{
		{"claim", func() { r.Claim(u, "c1", 0, never) }},
		{"renewal", func() { r.RenewAll(context.Background()) }},
		{"release", func() { r.Release(u, "c1") }},
	} {
		started := time.Now()
		done := make(chan struct{})
		go func() { op.run(); close(done) }()
		select {
		case <-done:
		case <-time.After(3 * time.Second): // the black hole's cleanup frees it
			t.Fatalf("%s still waiting after 3 s with Redis not answering: no timeout", op.name)
		}
		if took := time.Since(started); took > 900*time.Millisecond {
			t.Errorf("%s took %s with Redis not answering", op.name, took)
		}
	}
	// Three failures in one renewal period: one log line, not one per socket.
	if n := strings.Count(e.logs.String(), `"level":"WARN"`); n != 1 {
		t.Fatalf("%d warnings logged, want 1:\n%s", n, e.logs.String())
	}
}

func TestEntriesComeBackWhenRedisDoes(t *testing.T) {
	e := newEnv(t)
	p := newProxy(t, e.login.Addr)
	r := e.registry("pod-a:9090", e.at(p.addr()), time.Minute)

	p.cut() // Redis unreachable: sockets still open, entries are not written
	users := []string{e.user(), e.user(), e.user()}
	for i, u := range users {
		r.Claim(u, "c"+string(rune('1'+i)), 0, never)
	}
	if got := e.get(users[0]); got != "" {
		t.Fatalf("written through a cut connection: %q", got)
	}
	if r.Count() != 3 {
		t.Fatalf("the pod must still know its sockets: %d", r.Count())
	}

	p.restore()
	r.RenewAll(context.Background())
	for i, u := range users {
		if got, want := e.owner(u), "pod-a:9090 c"+string(rune('1'+i)); got != want {
			t.Fatalf("after Redis returned: %q, want %q", got, want)
		}
	}
}

// go-redis's own messages (one per failed dial) become JSON lines, one per
// period, with a count of those held back.
func TestGoRedisMessagesAreJSONAndThrottled(t *testing.T) {
	var out syncBuffer
	l := &redisLog{log: slog.New(slog.NewJSONHandler(&out, nil)), limit: logging.NewThrottle(300 * time.Millisecond)}
	for i := 0; i < 3; i++ {
		l.Printf(context.Background(), "redis: connection pool: failed to dial after %d attempts: %s", 1, "refused")
	}
	time.Sleep(350 * time.Millisecond)
	l.Printf(context.Background(), "redis: connection pool: failed to dial after %d attempts: %s", 1, "refused")

	lines := strings.Split(strings.TrimSpace(out.String()), "\n")
	if len(lines) != 2 {
		t.Fatalf("%d lines, want 2 (one per period):\n%s", len(lines), out.String())
	}
	if !strings.Contains(lines[0], `"msg":"redis_client_message"`) || !strings.Contains(lines[0], "failed to dial after 1 attempts: refused") {
		t.Fatalf("line %s", lines[0])
	}
	if !strings.Contains(lines[1], `"similar_messages_not_logged":2`) {
		t.Fatalf("the held-back count is missing: %s", lines[1])
	}
}

// Renewals go in batches, one per round trip; every entry must be renewed,
// also across batch boundaries. (Small batches: 500 scripts in miniredis take
// longer than the time limit when the machine is busy.)
func TestRenewalCoversEveryEntryAcrossBatches(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a:9090", e.login, time.Minute)
	r.batch = 50
	users := make([]string, 121)
	for i := range users {
		users[i] = e.user()
		r.Claim(users[i], "c", 0, never)
	}
	keys := make([]string, len(users))
	for i, u := range users {
		keys[i] = Key(u)
	}
	for start := 0; start < len(keys); start += 100 { // one DEL per key: also valid on Redis Cluster
		for _, k := range keys[start:min(start+100, len(keys))] {
			e.rdb.Del(context.Background(), k)
		}
	}
	r.RenewAll(context.Background())
	for _, u := range users {
		if e.owner(u) != "pod-a:9090 c" {
			t.Fatalf("entry of %s not written back", u)
		}
	}
}

// The client is tuned for the socket path; each setting has a reason a
// timing test cannot show on its own:
//   - no command retries: the next renewal is the retry, and a struggling
//     Redis must not get every failed write three more times (a retry storm);
//   - one dial attempt, also in the background, for the same reason;
//   - 500 ms read/write timeouts besides the context deadline: either alone
//     bounds a call, so a slip in one does not hang sockets.
func TestTheClientIsTunedForTheSocketPath(t *testing.T) {
	rdb := NewClient(identity.Redis{Addr: "127.0.0.1:1"})
	defer rdb.Close()
	o := rdb.Options()
	if o.MaxRetries != 0 || o.DialerRetries != 1 || o.ReadTimeout != callTimeout || o.WriteTimeout != callTimeout ||
		!o.ContextTimeoutEnabled || o.PoolSize != 32 || o.ConnMaxIdleTime != 30*time.Second {
		t.Fatalf("MaxRetries %d (want 0: none), DialerRetries %d, timeouts %v/%v, context timeouts %v, pool %d, idle for %v",
			o.MaxRetries, o.DialerRetries, o.ReadTimeout, o.WriteTimeout, o.ContextTimeoutEnabled, o.PoolSize, o.ConnMaxIdleTime)
	}
}

// --- test plumbing --------------------------------------------------------------

// blackHole accepts connections and never answers.
func blackHole(t *testing.T) string {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var mu sync.Mutex
	var held []net.Conn
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			mu.Lock()
			held = append(held, c)
			mu.Unlock()
		}
	}()
	t.Cleanup(func() {
		ln.Close()
		mu.Lock()
		for _, c := range held {
			c.Close()
		}
		mu.Unlock()
	})
	return ln.Addr().String()
}

// proxy forwards to Redis and can cut every connection, like a network
// failure between the pod and Redis.
type proxy struct {
	ln       net.Listener
	target   string
	accepted atomic.Int64
	mu       sync.Mutex
	down     bool
	open     []net.Conn
}

func newProxy(t *testing.T, target string) *proxy {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	return serve(t, ln, target)
}

// encrypted is a way to Redis through a proxy, with TLS up to there at least.
func (e *env) encrypted() (identity.Redis, *proxy) {
	if e.mini == nil { // the stack's Redis has its own
		p := newProxy(e.t, e.login.Addr)
		return e.at(p.addr()), p
	}
	authority := identitytest.NewAuthority(e.t)
	ln, err := tls.Listen("tcp", "127.0.0.1:0", authority.Identity("redis").Server("location-gateway"))
	if err != nil {
		e.t.Fatal(err)
	}
	p := serve(e.t, ln, e.login.Addr)
	login := e.at(p.addr())
	login.TLS = authority.Identity("location-gateway").Client()
	return login, p
}

func serve(t *testing.T, ln net.Listener, target string) *proxy {
	p := &proxy{ln: ln, target: target}
	go p.serve()
	t.Cleanup(func() { ln.Close(); p.cut() })
	return p
}

func (p *proxy) addr() string { return p.ln.Addr().String() }

func (p *proxy) serve() {
	for {
		c, err := p.ln.Accept()
		if err != nil {
			return
		}
		p.accepted.Add(1)
		upstream, err := net.Dial("tcp", p.target)
		if err != nil {
			c.Close()
			continue
		}
		p.mu.Lock() // checked and recorded together: a cut cannot slip in between
		down := p.down
		if !down {
			p.open = append(p.open, c, upstream)
		}
		p.mu.Unlock()
		if down {
			c.Close()
			upstream.Close()
			continue
		}
		go func() { _, _ = io.Copy(upstream, c); upstream.Close() }()
		go func() { _, _ = io.Copy(c, upstream); c.Close() }()
	}
}

func (p *proxy) cut() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.down = true
	for _, c := range p.open {
		c.Close()
	}
	p.open = nil
}

func (p *proxy) restore() {
	p.mu.Lock()
	p.down = false
	p.mu.Unlock()
}

// core-platform raises a user's generation when all their logins end. A socket
// opened with an older token closes, at the latest at the next renewal; one of a
// newer login stays.
func TestASocketOfAnEndedLoginIsClosed(t *testing.T) {
	e := newEnv(t)
	r := e.registry("pod-a", e.login, time.Minute)
	ctx := context.Background()
	u, other := e.user(), e.user()
	t.Cleanup(func() { e.rdb.Del(ctx, generationKey(u), generationKey(other)) })
	var lost []Loss
	note := func(why Loss) { lost = append(lost, why) }
	r.Claim(u, "old", 6, note)
	r.Claim(other, "o", 0, never)
	r.RenewAll(ctx)
	if len(lost) != 0 {
		t.Fatalf("closed for no reason: %v", lost)
	}

	e.rdb.Set(ctx, generationKey(u), 7, time.Minute)
	r.RenewAll(ctx)
	if len(lost) != 1 || lost[0] != LoginEnded {
		t.Fatalf("lost %v, want LoginEnded once", lost)
	}
	if n := e.rdb.Exists(ctx, Key(u)).Val(); n != 0 {
		t.Fatal("the entry must go too: core-platform would push offers to a closed socket")
	}
	if _, ok := r.Local(u); ok {
		t.Fatal("the socket is still the user's socket")
	}

	// The same token again: refused at once, and it leaves no entry.
	r.Claim(u, "again", 6, note)
	if len(lost) != 2 || lost[1] != LoginEnded || e.rdb.Exists(ctx, Key(u)).Val() != 0 {
		t.Fatalf("a reconnect with the old token: lost %v", lost)
	}

	r.Claim(u, "new", 7, never)
	r.RenewAll(ctx)
	if id, ok := r.Local(u); !ok || id != "new" {
		t.Fatalf("the new login's socket is gone (%q, %v)", id, ok)
	}

	// An old socket must not end the entry of a newer one on another pod.
	e.registry("pod-b", e.login, time.Minute).Claim(u, "late", 6, func(Loss) {})
	if got := e.rdb.Get(ctx, Key(u)).Val(); !strings.HasPrefix(got, "pod-a new ") {
		t.Fatalf("entry %q, want the new login's", got)
	}
}
