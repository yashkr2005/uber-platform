package socket

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gobwas/ws"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/auth"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/registry"
)

func offerText(id string) []byte {
	return []byte(`{"type":"ride_offer","offer_id":"` + id + `"}`)
}

func within(t *testing.T, d time.Duration) context.Context {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), d)
	t.Cleanup(cancel)
	return ctx
}

func TestAnOfferReachesTheDriverOncePerSocket(t *testing.T) {
	e := setup(t, func(o *Options) { withRegistry(t, o) })
	c := e.dial(t, "driver-token")
	acked(t, c)

	before := time.Now()
	at, err := e.hub.Offer(within(t, 3*time.Second), driverID, "o1", offerText("o1"))
	if err != nil || at.Before(before) || at.After(time.Now()) {
		t.Fatalf("written at %v: %v", at, err)
	}
	if r := c.reply(); r["type"] != "ride_offer" || r["offer_id"] != "o1" {
		t.Fatalf("got %v", r)
	}
	// core-platform got no answer and asks again, twice at the same time.
	var wg sync.WaitGroup
	for range 2 {
		wg.Go(func() {
			if again, err := e.hub.Offer(within(t, 3*time.Second), driverID, "o1", offerText("o1")); err != nil || !again.Equal(at) {
				t.Errorf("repeated offer: %v %v, want the first time %v", again, err, at)
			}
		})
	}
	wg.Wait()
	if _, err := e.hub.Offer(within(t, 3*time.Second), driverID, "o2", offerText("o2")); err != nil {
		t.Fatal(err)
	}
	if r := c.reply(); r["offer_id"] != "o2" {
		t.Fatalf("the repeated offer was shown again: %v", r)
	}

	// A new socket: the app may have lost the offer with the old one.
	c.conn.Close()
	waitFor(t, "the old socket to end", func() bool { return e.hub.Count() == 0 })
	c = e.dial(t, "driver-token")
	acked(t, c)
	if _, err := e.hub.Offer(within(t, 3*time.Second), driverID, "o2", offerText("o2")); err != nil {
		t.Fatal(err)
	}
	if r := c.reply(); r["offer_id"] != "o2" {
		t.Fatalf("got %v", r)
	}
}

func TestPushesOnlyReachTheRightSocket(t *testing.T) {
	e := setup(t, func(o *Options) { withRegistry(t, o) })
	ctx := within(t, 3*time.Second)
	if _, err := e.hub.Offer(ctx, driverID, "o1", offerText("o1")); !errors.Is(err, ErrOffline) {
		t.Fatalf("no socket: %v", err)
	}
	if err := e.hub.Send(driverID, []byte("{}")); !errors.Is(err, ErrOffline) {
		t.Fatalf("no socket: %v", err)
	}
	if e.hub.SendLive(driverID, []byte("{}")) {
		t.Fatal("no socket, but delivered")
	}

	rider := e.dial(t, "rider-token")
	rider.text(`{"type":"x"}`)
	rider.reply()
	// An offer holds another rider's address.
	if _, err := e.hub.Offer(ctx, riderID, "o1", offerText("o1")); !errors.Is(err, ErrNotADriver) {
		t.Fatalf("an offer for a rider: %v", err)
	}
	if err := e.hub.Send(riderID, []byte(`{"type":"trip_started"}`)); err != nil {
		t.Fatal(err)
	}
	if r := rider.reply(); r["type"] != "trip_started" {
		t.Fatalf("got %v", r)
	}

	// Two sockets of one user: the newer one gets it.
	older := e.dial(t, "driver-token")
	acked(t, older)
	newer := e.dial(t, "driver-token")
	acked(t, newer)
	if !e.hub.SendLive(driverID, []byte(`{"type":"live"}`)) {
		t.Fatal("not delivered")
	}
	if r := newer.reply(); r["type"] != "live" {
		t.Fatalf("got %v", r)
	}
	if got := older.closed(); got != CodeReplaced {
		t.Fatalf("older socket got close code %d", got)
	}
}

// stuck is a socket whose phone reads nothing until the test does: every write
// blocks (net.Pipe has no buffer).
func stuck(t *testing.T) (*Hub, *conn, *client) {
	t.Helper()
	var reg Registry
	log := logging.New(io.Discard, "gw", "pod", slog.LevelInfo)
	o := Options{Verifier: fakeVerifier{}, Log: log, PingInterval: time.Hour}
	withRegistry(t, &o)
	reg = o.Registry
	h := NewHub(o)
	server, peer := net.Pipe()
	t.Cleanup(func() { peer.Close() })
	c := newConn(h, server, server, auth.Claims{UserID: driverID, Role: "DRIVER", ExpiresAt: time.Now().Add(time.Hour)}, h.log)
	c.id = "c1"
	h.conns[c.id] = c
	h.active.Add(1)
	reg.Claim(driverID, c.id, 0, func(registry.Loss) {})
	go c.writeLoop()
	return h, c, &client{t: t, conn: peer, r: peer}
}

// An offer stuck behind a slow connection must not appear after the caller
// gave up: by then another driver has it.
func TestAnOfferNobodyWaitsForIsNeverShown(t *testing.T) {
	h, c, phone := stuck(t)
	c.send([]byte(`{"type":"first"}`)) // the writer now hangs on this one
	_, err := h.Offer(within(t, 100*time.Millisecond), driverID, "o1", offerText("o1"))
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("got %v, want the caller's deadline", err)
	}
	c.send([]byte(`{"type":"last"}`))
	if r := phone.reply(); r["type"] != "first" {
		t.Fatalf("got %v", r)
	}
	if r := phone.reply(); r["type"] != "last" {
		t.Fatalf("the phone shows %v after the caller gave up", r)
	}
}

func TestAnOfferToAClosingSocketIsOffline(t *testing.T) {
	h, c, _ := stuck(t)
	c.send([]byte(`{"type":"first"}`))
	go func() {
		time.Sleep(50 * time.Millisecond)
		c.close(ws.StatusGoingAway, "restart")
	}()
	began := time.Now()
	if _, err := h.Offer(within(t, 5*time.Second), driverID, "o1", offerText("o1")); !errors.Is(err, ErrOffline) {
		t.Fatalf("got %v", err)
	}
	if took := time.Since(began); took > 2*time.Second {
		t.Fatalf("the caller waited %v for a socket that is gone", took)
	}
	if err := h.Send(driverID, []byte("{}")); !errors.Is(err, ErrOffline) {
		t.Fatalf("a message for a closing socket: %v", err)
	}
}

func TestAFullQueueRefusesPushesAndClosesTheSocket(t *testing.T) {
	h, c, _ := stuck(t)
	var err error
	sent := 0
	for ; err == nil && sent < 100; sent++ {
		err = h.Send(driverID, []byte("{}"))
	}
	// The writer took the first message off the queue, or not yet.
	if !errors.Is(err, ErrBufferFull) || sent < sendQueueSize+1 || sent > sendQueueSize+2 {
		t.Fatalf("message %d: %v", sent, err)
	}
	if !c.stopped() || c.closeReason != reasonBufferFull {
		t.Fatalf("close reason %q", c.closeReason)
	}
}

// A rider in a tunnel gets the newest position afterwards, not all of them in
// turn; the trip updates that came meanwhile are all there.
func TestLivePositionsNeverPileUp(t *testing.T) {
	h, c, phone := stuck(t)
	c.send([]byte(`{"type":"first"}`))
	waitFor(t, "the writer to hang", func() bool { return len(c.out) == 0 })
	for n := 1; n <= 500; n++ {
		if !h.SendLive(driverID, fmt.Appendf(nil, `{"type":"live","seen_ms":%d}`, n)) {
			t.Fatal("refused")
		}
	}
	for n := range 3 {
		if err := h.Send(driverID, fmt.Appendf(nil, `{"type":"event","n":%d}`, n)); err != nil {
			t.Fatalf("no room for a trip update: %v", err)
		}
	}
	var got []string
	for range 5 {
		r := phone.reply()
		got = append(got, fmt.Sprint(r["type"], r["seen_ms"], r["n"]))
	}
	all := strings.Join(got, " ")
	for _, want := range []string{"first", "live500<nil>", "event<nil>0", "event<nil>1", "event<nil>2"} {
		if !strings.Contains(strings.ReplaceAll(all, " ", ""), want) {
			t.Fatalf("%q is missing in %v", want, got)
		}
	}
}
