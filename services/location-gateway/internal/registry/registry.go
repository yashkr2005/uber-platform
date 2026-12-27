// Package registry records, in Redis, which gateway pod holds each user's
// socket, so other services can reach a connected driver or rider:
// core-platform looks a driver up here and asks that pod, over gRPC, to push
// a ride offer down the socket.
//
//	ws:conn:{<user id>} = "<pod address> <connection id> <claimed at, unix ms>"
//	                      expires 60 s after the last renewal
//
// Readers need only the first field. One entry per user, not per
// connection: the question other services ask is "where is driver X?". The
// pod renews all its entries every 20 s, a batch per round trip, so a pod
// that crashes leaves nothing behind for more than a minute. An entry is a
// hint for that long: the pod it names confirms whether the socket is
// still there.
//
// One socket per user, and the newest claim wins. A claim and a renewal are
// the same Lua script: it extends the entry if it is ours, writes ours if
// the entry is missing or older, and leaves a newer one alone (the socket
// is then closed). Newest is decided by the claim time in the entry, not
// by which write reaches Redis first, so a write that failed, or arrived
// late, or an entry written back after a Redis restart, cannot make an old
// socket win. (Pod clocks are NTP-synced within milliseconds; a reconnect
// takes far longer.) On the same pod the older socket is closed at once; on
// another pod at that pod's next renewal (within 20 s).
//
// An entry is deleted only by the connection it names (compare and delete
// in one Lua script). When a user reconnects through another pod, the old
// socket's cleanup must not erase the new entry.
//
// The same script also looks whether the user's logins were ended since the
// token was issued: core-platform notes the generation that goes on in
// auth:gen:{<user id>}. The socket is then closed when it connects, or at the
// next renewal at the latest. Normally core-platform's call EndSession closes
// it at once; this is for the call that was lost.
//
// Redis being down never closes or refuses a socket. Sockets keep working,
// and the failure is logged at most once per renewal period, not once per
// socket. A Redis that restarted has forgotten everything, so each renewal
// begins with a marker (ws:renewed:<pod address>) and the pod looks for it
// every 2 s: when it is gone, or when the last renewal was not complete, all
// entries are written back at once. Waiting for the next renewal would leave
// drivers without offers for up to 20 s. The marker comes first, because a
// Redis that restarts during a renewal then forgets both. Written at the end,
// it would be the only thing that the new Redis knows.
package registry

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/redis/go-redis/v9"
	"github.com/redis/go-redis/v9/maintnotifications"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

const (
	// TTL is how long an entry outlives its last renewal.
	TTL = 60 * time.Second
	// RenewEvery fits three renewals into one TTL, so one or two failed
	// rounds drop nobody.
	RenewEvery = 20 * time.Second

	checksPerRenewal = 10 // how often Run looks whether Redis lost its memory: every 2 s

	callTimeout = 500 * time.Millisecond // one Redis call; a socket waits at most this long on a slow Redis
	batchSize   = 500                    // renewals per round trip
)

// Key is the Redis key of a user's socket. The braces make the user ID the
// Redis Cluster hash tag, so users spread over all shards.
func Key(userID string) string { return "ws:conn:{" + userID + "}" }

// generationKey is written by core-platform (auth/token/Sessions.java). The
// same hash tag as Key: one script reads both.
func generationKey(userID string) string { return "auth:gen:{" + userID + "}" }

// Pod returns the pod's address from the value of an entry.
func Pod(value string) string {
	pod, _, _ := strings.Cut(value, " ")
	return pod
}

// Results of claimScript.
const (
	newerHoldsIt = 0 // another socket claimed later: ours is replaced
	extended     = 1 // the entry is ours; its TTL starts again
	written      = 2 // there was no entry (new, Redis restarted, or expired in an outage)
	tookOver     = 3 // the entry named an older socket; it now names ours
	loginEnded   = 4 // the user was logged out everywhere since our token was issued
)

var (
	// claim: KEYS[1] the entry. ARGV[1] our value, ARGV[2] TTL in ms, ARGV[3] our
	// claim time, ARGV[4] our generation, ARGV[5] the key with the generation of
	// logins that goes on. That one is not among the KEYS: Redis takes it that a
	// script writes all of those, and our login may only read this one. Both have
	// the same hash tag. An entry not in the three-field form counts as older.
	claimScript = redis.NewScript(`
local current = redis.call('GET', KEYS[1])
local generation = tonumber(redis.call('GET', ARGV[5]) or '0')
if generation and generation > tonumber(ARGV[4]) then
  if current == ARGV[1] then
    redis.call('DEL', KEYS[1])
  end
  return 4
end
if current == ARGV[1] then
  redis.call('PEXPIRE', KEYS[1], ARGV[2])
  return 1
end
if current then
  local stamp = string.match(current, '^%S+ %S+ (%d+)$')
  local theirs, ours = tonumber(stamp), tonumber(ARGV[3])
  if theirs and (theirs > ours or (theirs == ours and current > ARGV[1])) then
    return 0
  end
end
redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
if current then
  return 3
end
return 2`)

	// release deletes our entry, never another connection's.
	releaseScript = redis.NewScript(`
if redis.call('GET', KEYS[1]) == ARGV[1] then
  return redis.call('DEL', KEYS[1])
end
return 0`)
)

// NewClient returns a Redis client tuned for the socket path: short
// timeouts and no automatic retries (the next renewal is the retry), so a
// slow Redis costs a socket at most callTimeout. A connection that was closed
// meanwhile is no answer of Redis, so the call goes on with the next one (reuse).
func NewClient(login identity.Redis) *redis.Client {
	rdb := redis.NewClient(&redis.Options{
		Addr:                  login.Addr,
		Username:              login.User,
		Password:              login.Password.Reveal(),
		TLSConfig:             login.TLS,
		DialTimeout:           time.Second,
		ReadTimeout:           callTimeout,
		WriteTimeout:          callTimeout,
		ContextTimeoutEnabled: true,
		MaxRetries:            -1,
		DialerRetries:         1, // one attempt per dial, also in the background
		PoolSize:              32,
		MinIdleConns:          spare,
		ConnMaxIdleTime:       30 * time.Second, // what a rush of new sockets has opened does not lie around until it is dead
		// A Redis Enterprise/Cloud feature; plain Redis would only answer
		// the extra handshake command with an error.
		MaintNotificationsConfig: &maintnotifications.Config{Mode: maintnotifications.ModeDisabled},
	})
	rdb.AddHook(reuse{rdb})
	return rdb
}

// spare connections are opened in the background, before anybody needs them.
const spare = 2

// reuse repeats a call that got a connection which Redis had closed before.
//
// When Redis crashes, every connection in the pool is dead. go-redis notices
// that before it uses one, but not when it is encrypted: then the call fails.
// Position updates used the dead ones up within a second. The registry asks
// Redis only every 2 s, and each time it got the next dead one. With thirty in
// the pool, no driver got an offer for a minute after Redis was back.
//
// No storm of retries when Redis is down: only for as many connections as are
// in the pool or on their way into it, never after a timeout, and not when a
// new connection cannot be opened (notReached).
type reuse struct{ rdb *redis.Client }

// notReached is the error of a new connection, not of one that Redis had closed before.
type notReached struct{ error }

func (e notReached) Unwrap() error { return e.error }

func (reuse) DialHook(next redis.DialHook) redis.DialHook {
	return func(ctx context.Context, network, addr string) (net.Conn, error) {
		conn, err := next(ctx, network, addr)
		if err != nil {
			return nil, notReached{err}
		}
		return conn, nil
	}
}

func (h reuse) ProcessHook(next redis.ProcessHook) redis.ProcessHook {
	return func(ctx context.Context, cmd redis.Cmder) error {
		return h.again(ctx, func() error { return next(ctx, cmd) })
	}
}

func (h reuse) ProcessPipelineHook(next redis.ProcessPipelineHook) redis.ProcessPipelineHook {
	return func(ctx context.Context, cmds []redis.Cmder) error {
		return h.again(ctx, func() error { return next(ctx, cmds) })
	}
}

func (h reuse) again(ctx context.Context, call func() error) error {
	err := call()
	if !closedBefore(err) {
		return err
	}
	for left := h.rdb.PoolStats().IdleConns + spare + 1; left > 0 && closedBefore(err) && ctx.Err() == nil; left-- {
		err = call()
	}
	return err
}

func closedBefore(err error) bool {
	if errors.As(err, new(notReached)) {
		return false
	}
	return errors.Is(err, io.EOF) || errors.Is(err, syscall.ECONNRESET) || errors.Is(err, syscall.EPIPE) || errors.Is(err, net.ErrClosed)
}

// UseLogger sends go-redis's own messages (failed dials and the like) to
// the gateway's JSON log instead of plain text on stderr, at most one per
// RenewEvery: during an outage it would otherwise write one per dial.
func UseLogger(log *slog.Logger) {
	redis.SetLogger(&redisLog{log: log, limit: logging.NewThrottle(RenewEvery)})
}

type redisLog struct {
	log   *slog.Logger
	limit *logging.Throttle
}

func (l *redisLog) Printf(_ context.Context, format string, v ...any) {
	if ok, held := l.limit.Allow(); ok {
		l.log.Warn("redis_client_message", "detail", fmt.Sprintf(format, v...), "similar_messages_not_logged", held)
	}
}

// Options configures a Registry.
type Options struct {
	// Pod is the address other services use to reach this pod (host:port).
	Pod string
	Log *slog.Logger
	// OnError counts a failed Redis operation: "write", "renew" or "delete"
	// (nil: not counted). Unlike the log, it is called for every failure.
	OnError func(operation string)
	// TTL: zero takes the default above. RenewEvery: zero is a third of TTL.
	TTL, RenewEvery time.Duration
}

// Registry keeps this pod's entries in Redis.
type Registry struct {
	rdb   *redis.Client
	pod   string
	log   *slog.Logger
	ttl   time.Duration
	every time.Duration
	batch int // batchSize; smaller in tests

	mu        sync.Mutex
	local     map[string]entry // user ID -> this pod's socket for that user
	lastStamp int64            // claim times only grow on this pod, even within one millisecond

	unfinished bool // the last renewal did not reach every entry; only for the goroutine that renews

	onError func(operation string)
	warns   *logging.Throttle // Redis failures: one log line per renewal period

	// Test seams: the clock for claim times, and a hook run right after a
	// renewal took its snapshot (to place a race exactly there).
	now           func() time.Time
	afterSnapshot func()
}

type entry struct {
	connID     string
	stamp      int64 // claim time, unix ms
	generation int64 // of the login the socket belongs to
	lost       func(Loss)
}

// Loss is why a socket is no longer its user's socket.
type Loss int

const (
	// Replaced: the user opened a newer socket.
	Replaced Loss = iota
	// LoginEnded: the user was logged out everywhere.
	LoginEnded
)

// New returns a Registry; call Run to renew its entries.
func New(rdb *redis.Client, o Options) *Registry {
	if o.TTL <= 0 {
		o.TTL = TTL
	}
	if o.RenewEvery <= 0 {
		o.RenewEvery = o.TTL / 3
	}
	if o.OnError == nil {
		o.OnError = func(string) {}
	}
	return &Registry{rdb: rdb, onError: o.OnError, pod: o.Pod, log: o.Log, ttl: o.TTL, every: o.RenewEvery, batch: batchSize,
		local: make(map[string]entry), warns: logging.NewThrottle(o.RenewEvery), now: time.Now}
}

func (r *Registry) value(e entry) string { return fmt.Sprintf("%s %s %d", r.pod, e.connID, e.stamp) }

func (r *Registry) claimArgs(userID string, e entry) []any {
	return []any{r.value(e), r.ttl.Milliseconds(), e.stamp, e.generation, generationKey(userID)}
}

// Claim records connID on this pod as the user's socket, opened with a token
// of this generation. lost is called (once, from any goroutine) when a newer
// socket of the same user takes over: at once when it is on this pod, at the
// next renewal when it is on another. Also when the login was ended.
func (r *Registry) Claim(userID, connID string, generation int64, lost func(Loss)) {
	r.mu.Lock()
	r.lastStamp = max(r.now().UnixMilli(), r.lastStamp+1)
	mine := entry{connID: connID, stamp: r.lastStamp, generation: generation, lost: lost}
	old, had := r.local[userID]
	r.local[userID] = mine
	r.mu.Unlock()
	if had && old.connID != connID {
		old.lost(Replaced)
	}

	ctx, cancel := context.WithTimeout(context.Background(), callTimeout)
	defer cancel()
	n, err := claimScript.Run(ctx, r.rdb, []string{Key(userID)}, r.claimArgs(userID, mine)...).Int()
	switch {
	case err != nil:
		r.warn("write", err) // written at the next renewal
	case n == newerHoldsIt: // the user connected again elsewhere while this handshake ran
		r.drop(userID, mine, Replaced)
	case n == loginEnded:
		r.drop(userID, mine, LoginEnded)
	}
}

// drop forgets e and closes its socket, unless it already ended or was
// replaced on this pod (its lost has then been called).
func (r *Registry) drop(userID string, e entry, why Loss) {
	r.mu.Lock()
	current, ok := r.local[userID]
	ours := ok && current.connID == e.connID
	if ours {
		delete(r.local, userID)
	}
	r.mu.Unlock()
	if ours {
		e.lost(why)
	}
}

// Release forgets connID. The Redis entry is deleted only if it still names
// connID; if Redis cannot be reached, the entry expires within TTL.
func (r *Registry) Release(userID, connID string) {
	r.mu.Lock()
	e, ok := r.local[userID]
	if !ok || e.connID != connID {
		r.mu.Unlock()
		return // replaced on this pod: the newer socket owns the entry
	}
	delete(r.local, userID)
	r.mu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), callTimeout)
	defer cancel()
	if err := releaseScript.Run(ctx, r.rdb, []string{Key(userID)}, r.value(e)).Err(); err != nil {
		r.warn("delete", err)
	}
}

// Local returns the connection that is the user's socket, if it is on this
// pod. Of two sockets it is the one that won the claim.
func (r *Registry) Local(userID string) (connID string, ok bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	e, ok := r.local[userID]
	return e.connID, ok
}

// Count returns the sockets this pod has claimed.
func (r *Registry) Count() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return len(r.local)
}

// Run renews every entry each RenewEvery until ctx ends, and at once when
// Redis has lost its memory.
func (r *Registry) Run(ctx context.Context) {
	tick := time.NewTicker(r.every)
	defer tick.Stop()
	check := time.NewTicker(r.every / checksPerRenewal)
	defer check.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
			r.RenewAll(ctx)
		case <-check.C:
			if r.forgotten(ctx) {
				r.RenewAll(ctx)
			}
		}
	}
}

func (r *Registry) marker() string { return "ws:renewed:" + r.pod }

// forgotten reports whether Redis answers but does not know the last
// renewal, or not all of it. No answer means nothing: the renewals report an outage.
func (r *Registry) forgotten(ctx context.Context) bool {
	if r.Count() == 0 {
		return false
	}
	ctx, cancel := context.WithTimeout(ctx, callTimeout)
	defer cancel()
	n, err := r.rdb.Exists(ctx, r.marker()).Result()
	return err == nil && (n == 0 || r.unfinished)
}

type claim struct {
	userID string
	entry
}

// RenewAll renews every entry now and closes sockets that a newer socket
// of the same user replaced on another pod, or whose login was ended. Run calls it; it is exported
// for tests.
func (r *Registry) RenewAll(ctx context.Context) {
	r.mu.Lock()
	all := make([]claim, 0, len(r.local))
	for userID, e := range r.local {
		all = append(all, claim{userID, e})
	}
	r.mu.Unlock()
	if len(all) == 0 {
		return
	}
	if r.afterSnapshot != nil {
		r.afterSnapshot()
	}

	r.unfinished = true
	loadCtx, cancel := context.WithTimeout(ctx, callTimeout)
	err := r.rdb.Set(loadCtx, r.marker(), 1, r.ttl).Err()
	if err == nil {
		err = claimScript.Load(loadCtx, r.rdb).Err() // EVALSHA below needs it; cheap when already loaded
	}
	cancel()
	if err != nil {
		r.warn("renew", err)
		return
	}

	counts := map[int]int{}
	var failed int
	var replaced, ended, wrote []claim
	for start := 0; start < len(all); start += r.batch {
		batch := all[start:min(start+r.batch, len(all))]
		batchCtx, cancel := context.WithTimeout(ctx, 4*callTimeout)
		cmds, _ := r.rdb.Pipelined(batchCtx, func(p redis.Pipeliner) error {
			for _, c := range batch {
				claimScript.EvalSha(batchCtx, p, []string{Key(c.userID)}, r.claimArgs(c.userID, c.entry)...)
			}
			return nil
		})
		cancel()
		for i, c := range batch {
			if i >= len(cmds) {
				failed++
				continue
			}
			n, err := cmds[i].(*redis.Cmd).Int()
			switch {
			case err != nil:
				failed++
			case n == newerHoldsIt:
				replaced = append(replaced, c)
			case n == loginEnded:
				ended = append(ended, c)
			case n == written || n == tookOver:
				wrote = append(wrote, c)
			}
			if err == nil {
				counts[int(n)]++
			}
		}
	}

	for _, c := range replaced {
		r.drop(c.userID, c.entry, Replaced)
	}
	for _, c := range ended {
		r.drop(c.userID, c.entry, LoginEnded)
	}
	r.undoStale(ctx, wrote)
	r.unfinished = failed > 0
	if failed > 0 {
		r.warn("renew", fmt.Errorf("%d of %d entries not renewed", failed, len(all)))
	}
	r.log.Debug("ws_registry_renewed", "extended", counts[extended], "written", counts[written],
		"took_over", counts[tookOver], "replaced", counts[newerHoldsIt], "login_ended", counts[loginEnded], "failed", failed)
}

// undoStale deletes entries this renewal wrote for sockets that ended
// while it ran: their Release came before the write, and the entry would
// otherwise name a closed socket for a whole TTL.
func (r *Registry) undoStale(ctx context.Context, wrote []claim) {
	var stale []claim
	r.mu.Lock()
	for _, c := range wrote {
		if e, ok := r.local[c.userID]; !ok || e.connID != c.connID {
			stale = append(stale, c)
		}
	}
	r.mu.Unlock()
	if len(stale) == 0 {
		return
	}
	undoCtx, cancel := context.WithTimeout(ctx, 4*callTimeout)
	defer cancel()
	_, err := r.rdb.Pipelined(undoCtx, func(p redis.Pipeliner) error {
		for _, c := range stale {
			releaseScript.Eval(undoCtx, p, []string{Key(c.userID)}, r.value(c.entry))
		}
		return nil
	})
	if err != nil {
		r.warn("delete", err)
	}
}

// warn counts a Redis failure and logs it at most once per renewal period: during an
// outage every socket would otherwise log its own line.
func (r *Registry) warn(operation string, err error) {
	r.onError(operation)
	if ok, held := r.warns.Allow(); ok {
		r.log.Warn("ws_registry_"+operation+"_failed", "error", err, "similar_failures_not_logged", held, "next_retry_ms", r.every.Milliseconds())
	}
}
