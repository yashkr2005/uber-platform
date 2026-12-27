package location

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"maps"
	"math"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/alicebob/miniredis/v2"
	"github.com/redis/go-redis/v9"
	"github.com/uber/h3-go/v4"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity/identitytest"
)

// Tests run against an in-memory Redis (miniredis), or against a real one
// when REDIS_TEST_ADDR is set (make gateway-it, on the stack's Redis).
// Each test uses a city of its own.

type env struct {
	*Store
	rdb  *redis.Client // the test's own view; the store has the gateway's login, with its few rights
	t    *testing.T
	mini *miniredis.Miniredis
	city string

	accepted []Position // what the store passed on
}

func setup(t *testing.T) *env {
	t.Helper()
	e := &env{t: t}
	gateway, admin, _, real := identitytest.Stack(t)
	if !real {
		e.mini = miniredis.RunT(t)
		gateway = identity.Redis{Addr: e.mini.Addr()}
		admin = gateway
	}
	e.rdb = client(admin)
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	e.city = "TEST_" + strings.ToUpper(hex.EncodeToString(b))
	e.Store = NewStore(client(gateway), nil, func(p Position) { e.accepted = append(e.accepted, p) })
	t.Cleanup(func() {
		if keys := e.keys(); len(keys) > 0 {
			e.rdb.Del(context.Background(), keys...)
		}
		e.rdb.Close()
		e.Store.rdb.Close()
	})
	return e
}

func client(login identity.Redis) *redis.Client {
	return redis.NewClient(&redis.Options{Addr: login.Addr, Username: login.User, Password: login.Password.Reveal(), TLSConfig: login.TLS})
}

func (e *env) keys() []string {
	var keys []string
	it := e.rdb.Scan(context.Background(), 0, "*{"+e.city+"}*", 1000).Iterator()
	for it.Next(context.Background()) {
		keys = append(keys, it.Val())
	}
	if it.Err() != nil {
		e.t.Fatal(it.Err())
	}
	return keys
}

// online does what core-platform does when a driver goes online.
func (e *env) online(driver string) {
	e.t.Helper()
	if err := e.rdb.Set(context.Background(), OnlineKey(e.city, driver), "MINI", time.Minute).Err(); err != nil {
		e.t.Fatal(err)
	}
}

// at sends a position of a driver who is online.
func (e *env) at(driver string, lat, lng float64) error {
	e.online(driver)
	return e.Publish(context.Background(), Ping{DriverID: driver, CityID: e.city, Lat: lat, Lng: lng})
}

func (e *env) accept(driver string, lat, lng float64) {
	e.t.Helper()
	if err := e.at(driver, lat, lng); err != nil {
		e.t.Fatalf("%v,%v refused: %v", lat, lng, err)
	}
}

func (e *env) refuse(driver string, lat, lng float64) ImpossibleMove {
	e.t.Helper()
	err := e.at(driver, lat, lng)
	var move ImpossibleMove
	if !errors.As(err, &move) {
		e.t.Fatalf("%v,%v: %v, want an ImpossibleMove", lat, lng, err)
	}
	return move
}

// later makes the driver's last accepted position d older, as if d passed.
func (e *env) later(driver string, d time.Duration) {
	e.t.Helper()
	key, ctx := lastKey(e.city, driver), context.Background()
	f := strings.Fields(e.rdb.Get(ctx, key).Val())
	if len(f) != 5 {
		e.t.Fatalf("%s: %q", key, f)
	}
	ms, _ := strconv.ParseInt(f[4], 10, 64)
	f[4] = strconv.FormatInt(ms-d.Milliseconds(), 10)
	if err := e.rdb.Set(ctx, key, strings.Join(f, " "), redis.KeepTTL).Err(); err != nil {
		e.t.Fatal(err)
	}
}

// wait really lets time pass (miniredis expires keys only when told).
func (e *env) wait(d time.Duration) {
	time.Sleep(d)
	if e.mini != nil {
		e.mini.FastForward(d)
	}
}

// cells returns every cell the driver is listed in, dead entries included.
func (e *env) cells(driver string) []string {
	e.t.Helper()
	var in []string
	for _, key := range e.keys() {
		if cell, ok := strings.CutPrefix(key, cellPrefix(e.city)); ok {
			if err := e.rdb.ZScore(context.Background(), key, driver).Err(); err == nil {
				in = append(in, cell)
			} else if err != redis.Nil {
				e.t.Fatal(err)
			}
		}
	}
	return in
}

func (e *env) loc(driver string) map[string]string {
	return e.rdb.HGetAll(context.Background(), locKey(e.city, driver)).Val()
}

func cellOf(t *testing.T, lat, lng float64) string {
	t.Helper()
	c, err := Cell(lat, lng)
	if err != nil {
		t.Fatal(err)
	}
	return c
}

func ptr(f float64) *float64 { return &f }

// MG Road, Bengaluru, and a metre in degrees of latitude.
const (
	lat0, lng0 = 12.9716, 77.5946
	metre      = 1 / 111195.08
)

// --- the hexagons --------------------------------------------------------------

func TestCell(t *testing.T) {
	// The example of H3's own documentation (its resolution 9 cell
	// 8928308280fffff lies in this one).
	if got := cellOf(t, 37.775938728915946, -122.41795063018799); got != "8828308281fffff" {
		t.Errorf("San Francisco: %s", got)
	}
	if got := cellOf(t, lat0, lng0); got != "8860145b49fffff" { // as Uber's C library 4.5 says
		t.Errorf("Bengaluru: %s", got)
	}
	if got, err := Cell(math.NaN(), 0); err == nil {
		t.Errorf("NaN is in cell %s", got)
	}
}

// --- what is stored -------------------------------------------------------------

func TestAPingStoresThePositionAndTheCell(t *testing.T) {
	e, ctx := setup(t), context.Background()
	before := time.Now().Add(-time.Second)
	e.online("d1")
	err := e.Publish(ctx, Ping{DriverID: "d1", CityID: e.city, Lat: 12.97160049, Lng: lng0,
		Heading: ptr(90), SpeedMps: ptr(8.33), AccuracyM: ptr(5), ImpactG: ptr(6.24)}) // the impact is not for Redis
	if err != nil {
		t.Fatal(err)
	}

	cell := cellOf(t, lat0, lng0)
	got := e.loc("d1")
	seen, _ := strconv.ParseInt(got["seen_ms"], 10, 64)
	if at := time.UnixMilli(seen); at.Before(before) || at.After(time.Now().Add(time.Second)) {
		t.Errorf("seen_ms %q", got["seen_ms"])
	}
	delete(got, "seen_ms")
	want := map[string]string{"lat": "12.971600", "lng": "77.594600", "h3": cell,
		"heading": "90.0", "speed_mps": "8.3", "accuracy_m": "5.0"}
	if !maps.Equal(got, want) {
		t.Errorf("position %v, want %v", got, want)
	}
	if score := e.rdb.ZScore(ctx, cellPrefix(e.city)+cell, "d1").Val(); int64(score) != seen+TTL.Milliseconds() {
		t.Errorf("the cell entry expires at %.0f, want 30 s after %d", score, seen)
	}
	for key, max := range map[string]time.Duration{locKey(e.city, "d1"): TTL, cellPrefix(e.city) + cell: TTL, lastKey(e.city, "d1"): Memory} {
		if ttl := e.rdb.PTTL(ctx, key).Val(); ttl <= max-5*time.Second || ttl > max {
			t.Errorf("%s lives %v, want %v", key, ttl, max)
		}
	}
	if n := len(e.keys()); n != 4 { // with driver:online, which core-platform writes
		t.Errorf("%d keys, want 4: %v", n, e.keys())
	}
}

func TestAFieldThePhoneNoLongerKnowsIsRemoved(t *testing.T) {
	e := setup(t)
	e.online("d1")
	if err := e.Publish(context.Background(), Ping{DriverID: "d1", CityID: e.city, Lat: lat0, Lng: lng0, Heading: ptr(90)}); err != nil {
		t.Fatal(err)
	}
	e.accept("d1", lat0, lng0)
	if h, ok := e.loc("d1")["heading"]; ok {
		t.Fatalf("still the heading of the previous ping: %s", h)
	}
}

func TestCrossingABorderMovesTheDriverToTheNewCell(t *testing.T) {
	e := setup(t)
	e.accept("other", lat0, lng0)
	lat, last, crossed := lat0, cellOf(t, lat0, lng0), 0
	e.accept("d1", lat, lng0)
	for range 40 { // 100 m every 4 s: 90 km/h, 4 km in all
		lat += 100 * metre
		e.later("d1", 4*time.Second)
		e.accept("d1", lat, lng0)
		cell := cellOf(t, lat, lng0)
		if cell != last {
			crossed++
		}
		last = cell
		if in := e.cells("d1"); len(in) != 1 || in[0] != cell {
			t.Fatalf("at %f the driver is in %v, want only %s", lat, in, cell)
		}
		if got := e.loc("d1")["h3"]; got != cell {
			t.Fatalf("position says %s, want %s", got, cell)
		}
	}
	if crossed < 3 {
		t.Fatalf("only %d borders crossed: the test proves little", crossed)
	}
	if in := e.cells("other"); len(in) != 1 {
		t.Fatalf("the other driver is in %v", in)
	}
}

// Readers compute the cell from the stored position; right on a border the
// rounding to 6 decimals must not put it in another cell than the one stored.
func TestOnABorderTheStoredPositionAndCellAgree(t *testing.T) {
	e := setup(t)
	in, out := lat0, lat0+1500*metre // bisect to the border between two cells
	for home := cellOf(t, in, lng0); out-in > 1e-9; {
		if mid := (in + out) / 2; cellOf(t, mid, lng0) == home {
			in = mid
		} else {
			out = mid
		}
	}
	for i := range 40 {
		e.accept("d1", in+float64(i-20)*1e-7, lng0)
		got := e.loc("d1")
		lat, _ := strconv.ParseFloat(got["lat"], 64)
		if want := cellOf(t, lat, lng0); got["h3"] != want {
			t.Fatalf("stored at %s in cell %s, but that position is in %s", got["lat"], got["h3"], want)
		}
	}
}

// How dispatch will search: the rider's cell and its neighbours, live
// entries only, all seven cells in one MULTI.
func TestASearchOfSevenCellsFindsTheDriverNextDoor(t *testing.T) {
	e, ctx := setup(t), context.Background()
	e.accept("near", lat0+600*metre, lng0)
	e.accept("far", lat0+5000*metre, lng0)
	center, _ := h3.LatLngToCell(h3.NewLatLng(lat0, lng0), Resolution)
	ring, err := center.GridDisk(1)
	if err != nil || len(ring) != 7 {
		t.Fatal(ring, err)
	}
	cmds, err := e.rdb.TxPipelined(ctx, func(p redis.Pipeliner) error {
		for _, c := range ring {
			p.ZRangeByScore(ctx, cellPrefix(e.city)+c.String(),
				&redis.ZRangeBy{Min: fmt.Sprintf("(%d", time.Now().UnixMilli()), Max: "+inf"})
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	var found []string
	for _, cmd := range cmds {
		found = append(found, cmd.(*redis.StringSliceCmd).Val()...)
	}
	if len(found) != 1 || found[0] != "near" {
		t.Fatalf("found %v", found)
	}
}

func TestASilentDriverDisappears(t *testing.T) {
	e := setup(t)
	e.ttl = 400 * time.Millisecond
	e.accept("dead", lat0, lng0)
	e.wait(250 * time.Millisecond)
	e.accept("alive", lat0, lng0) // keeps the cell's key itself alive
	e.wait(250 * time.Millisecond)
	if loc := e.loc("dead"); len(loc) != 0 {
		t.Errorf("position still there: %v", loc)
	}
	e.accept("alive", lat0, lng0) // any ping in a cell sweeps out its dead entries
	if in := e.cells("dead"); len(in) != 0 {
		t.Errorf("still listed in %v", in)
	}
	if in := e.cells("alive"); len(in) != 1 {
		t.Errorf("the other driver is in %v", in)
	}
	e.wait(450 * time.Millisecond)
	for _, key := range e.keys() {
		if !strings.HasPrefix(key, "driver:last:") && !strings.HasPrefix(key, "driver:online:") {
			t.Errorf("%s is left behind by drivers who are gone", key)
		}
	}
}

// Kafka gets what Redis stored: the same rounding, cell and time, and
// nothing that was refused.
func TestOnlyAcceptedPositionsArePassedOnAsStored(t *testing.T) {
	e := setup(t)
	heading := 90.04
	e.online("d1")
	if err := e.Publish(context.Background(), Ping{DriverID: "d1", CityID: e.city, Lat: 12.97160049, Lng: lng0, Heading: &heading}); err != nil {
		t.Fatal(err)
	}
	stored := e.loc("d1")
	e.refuse("d1", 19.0760, 72.8777)
	_ = e.Publish(context.Background(), Ping{DriverID: "d1", Lat: lat0, Lng: lng0}) // no city

	if len(e.accepted) != 1 {
		t.Fatalf("%d positions passed on, want 1", len(e.accepted))
	}
	p := e.accepted[0]
	if p.DriverID != "d1" || p.CityID != e.city || p.Lat != 12.9716 || p.Lng != lng0 || p.Cell != stored["h3"] ||
		strconv.FormatInt(p.SeenMs, 10) != stored["seen_ms"] || *p.Heading != 90 || p.SpeedMps != nil || p.AccuracyM != nil {
		t.Fatalf("passed on %+v, stored %v", p, stored)
	}
	if heading != 90.04 {
		t.Fatal("the caller's value was changed")
	}
}

func TestACityIsRequired(t *testing.T) {
	e := setup(t)
	if err := e.Publish(context.Background(), Ping{DriverID: "d1", Lat: lat0, Lng: lng0}); err == nil {
		t.Fatal("stored without a city")
	}
}

// --- the speed check ------------------------------------------------------------

func TestATeleportIsRefusedAndChangesNothing(t *testing.T) {
	e, ctx := setup(t), context.Background()
	e.accept("d1", lat0, lng0)
	e.later("d1", 4*time.Second)
	pos, last := e.loc("d1"), e.rdb.Get(ctx, lastKey(e.city, "d1")).Val()

	m := e.refuse("d1", 19.0760, 72.8777) // Mumbai
	if m.Metres < 840_000 || m.Metres > 850_000 || m.AllowedMetres < 722 || m.AllowedMetres > 900 {
		t.Errorf("%+v, want about 845 km against 722 m (4 s at 200 km/h + 500 m)", m)
	}
	if now := e.loc("d1"); !maps.Equal(now, pos) {
		t.Errorf("position changed: %v", now)
	}
	if now := e.rdb.Get(ctx, lastKey(e.city, "d1")).Val(); now != last {
		t.Errorf("last position changed: %s", now)
	}
	if in := e.cells("d1"); len(in) != 1 || in[0] != cellOf(t, lat0, lng0) {
		t.Errorf("listed in %v", in)
	}
	e.accept("d1", lat0, lng0) // the honest position still works
}

// The last position is in Redis: neither a new socket nor another pod
// (another Store) starts from nothing.
func TestReconnectingDoesNotResetTheCheck(t *testing.T) {
	e := setup(t)
	e.accept("d1", lat0, lng0)
	otherPod := &env{Store: NewStore(redis.NewClient(e.Store.rdb.Options()), nil, nil), rdb: e.rdb, t: t, city: e.city}
	defer otherPod.Store.rdb.Close()
	otherPod.refuse("d1", 19.0760, 72.8777)
}

func TestAfterAWhileAnyPositionIsAccepted(t *testing.T) {
	e := setup(t)
	e.memory = 300 * time.Millisecond
	e.accept("d1", lat0, lng0)
	e.refuse("d1", 19.0760, 72.8777)
	e.wait(350 * time.Millisecond)
	e.accept("d1", 19.0760, 72.8777)
}

// drive sends n pings 4 s apart at a steady speed and returns how many were
// accepted before the first refusal.
func (e *env) drive(driver string, kmh float64, n int) int {
	lat := lat0
	e.accept(driver, lat, lng0)
	for i := range n {
		lat += kmh / 3.6 * 4 * metre
		e.later(driver, 4*time.Second)
		if err := e.at(driver, lat, lng0); err != nil {
			return i
		}
	}
	return n
}

func TestFastButPossibleDrivingIsNeverRefused(t *testing.T) {
	e := setup(t)
	for _, kmh := range []float64{0, 30, 120, 180, 199} {
		if got := e.drive(fmt.Sprint(kmh), kmh, 60); got != 60 {
			t.Errorf("%v km/h: refused after %d pings", kmh, got)
		}
	}
	// 300 km/h uses up the spare 500 m at 111 m per ping.
	if got := e.drive("jet", 300, 200); got < 4 || got > 6 {
		t.Errorf("300 km/h: refused after %d pings, want about 5", got)
	}
}

func TestGPSJumpsBetweenTallBuildingsAreAccepted(t *testing.T) {
	e := setup(t)
	e.accept("d1", lat0, lng0)
	for i := range 50 { // 200 m away and back, every ping
		e.later("d1", 4*time.Second)
		e.accept("d1", lat0+float64(i%2)*200*metre, lng0)
	}
}

// The phone was in a tunnel for a minute at 90 km/h, then sends the pings it
// kept, the newest five of them, at once.
func TestPingsHeldBackInATunnelAreAccepted(t *testing.T) {
	e := setup(t)
	e.accept("d1", lat0, lng0)
	e.later("d1", time.Minute)
	for s := 44; s <= 60; s += 4 {
		e.accept("d1", lat0+float64(s)*25*metre, lng0)
	}
}

// Waiting at the airport saves up nothing: the unused distance
// is capped, or it would pay for a jump across the city.
func TestStandingStillDoesNotSaveUpAJump(t *testing.T) {
	e := setup(t)
	e.accept("d1", lat0, lng0)
	for range 100 {
		e.later("d1", 4*time.Second)
		e.accept("d1", lat0, lng0)
	}
	e.later("d1", 4*time.Second)
	if m := e.refuse("d1", lat0+5000*metre, lng0); m.AllowedMetres > 900 {
		t.Fatalf("saved up %d m", m.AllowedMetres)
	}
	// Two minutes without a signal are another matter: 5 km is 150 km/h.
	e.later("d1", 2*time.Minute)
	e.accept("d1", lat0+5000*metre, lng0)
}

func TestDistancesAcrossTheDateLineAreShort(t *testing.T) {
	e := setup(t)
	e.accept("d1", -16.8, 179.9999) // Fiji
	e.accept("d1", -16.8, -179.9999)
}

func TestAnUnreadableLastPositionCountsAsNone(t *testing.T) {
	e := setup(t)
	if err := e.rdb.Set(context.Background(), lastKey(e.city, "d1"), "garbage", 0).Err(); err != nil {
		t.Fatal(err)
	}
	e.accept("d1", lat0, lng0)
}

// After a failover the new Redis' clock may be a little behind.
func TestAClockThatStepsBackAllowsNoLessThanTheSpare(t *testing.T) {
	e := setup(t)
	e.accept("d1", lat0, lng0)
	e.later("d1", -time.Minute) // accepted "in a minute"
	e.accept("d1", lat0+100*metre, lng0)
}

// --- several writers, and no Redis -----------------------------------------------

func TestTwoSocketsAtOnceLeaveTheDriverInOneCell(t *testing.T) {
	e := setup(t)
	a, b := lat0, lat0+900*metre // two cells, close enough for the speed check
	if cellOf(t, a, lng0) == cellOf(t, b, lng0) {
		t.Fatal("same cell: the test proves nothing")
	}
	e.Store.accepted = func(Position) {} // called by both at once
	e.accept("d1", a+450*metre, lng0)
	var wg sync.WaitGroup
	for _, lat := range []float64{a, b} {
		wg.Go(func() {
			for range 200 {
				var move ImpossibleMove
				if err := e.at("d1", lat, lng0); err != nil && !errors.As(err, &move) {
					t.Error(err)
				}
			}
		})
	}
	wg.Wait()
	if in := e.cells("d1"); len(in) != 1 || in[0] != e.loc("d1")["h3"] {
		t.Fatalf("listed in %v, position says %s", in, e.loc("d1")["h3"])
	}
}

// A token of the role DRIVER is not enough to be on the map: somebody who has
// just signed up, was suspended or finished the shift has one too.
func TestOnlyDriversWhoAreOnlineAreOnTheMap(t *testing.T) {
	e := setup(t)
	send := func() error {
		return e.Publish(context.Background(), Ping{DriverID: "d", CityID: e.city, Lat: lat0, Lng: lng0})
	}
	e.online("somebody-else")
	e.rdb.Set(context.Background(), OnlineKey(e.city+"X", "d"), "MINI", time.Minute) // another city
	t.Cleanup(func() { e.rdb.Del(context.Background(), OnlineKey(e.city+"X", "d")) })
	if err := send(); !errors.Is(err, ErrNotOnline) {
		t.Fatalf("a driver who is not online: %v, want ErrNotOnline", err)
	}
	if got := e.cells("d"); len(got) != 0 || len(e.loc("d")) != 0 || len(e.accepted) != 0 {
		t.Fatalf("something was stored or passed on: cells %v, position %v, %d passed on", got, e.loc("d"), len(e.accepted))
	}

	e.accept("d", lat0, lng0)
	before := e.loc("d")["seen_ms"]
	e.rdb.Del(context.Background(), OnlineKey(e.city, "d"))
	time.Sleep(5 * time.Millisecond)
	if err := send(); !errors.Is(err, ErrNotOnline) {
		t.Fatalf("after going offline: %v, want ErrNotOnline", err)
	}
	if e.loc("d")["seen_ms"] != before || len(e.accepted) != 1 {
		t.Fatal("a refused position kept the driver on the map or was passed on")
	}
}

func TestRedisDownIsAnErrorNotAnImpossibleMove(t *testing.T) {
	var timed []time.Duration
	s := NewStore(redis.NewClient(&redis.Options{Addr: "127.0.0.1:1", MaxRetries: -1, DialerRetries: 1}),
		func(d time.Duration) { timed = append(timed, d) }, func(Position) { t.Error("passed on although Redis did not store it") })
	defer s.rdb.Close()
	start := time.Now()
	err := s.Publish(context.Background(), Ping{DriverID: "d1", CityID: "BLR", Lat: lat0, Lng: lng0})
	var move ImpossibleMove
	if err == nil || errors.As(err, &move) {
		t.Fatalf("got %v", err)
	}
	if took := time.Since(start); took > callTimeout+300*time.Millisecond {
		t.Fatalf("took %v", took)
	}
	if len(timed) != 1 {
		t.Fatalf("the failed write was timed %d times, want once", len(timed))
	}
}

func BenchmarkCell(b *testing.B) {
	for b.Loop() {
		_, _ = Cell(lat0, lng0)
	}
}
