package socket

import (
	"context"
	"errors"
	"time"
)

// What other services send down a user's socket: ride offers and trip updates
// (internal/rpc), and the driver's live position for the rider
// (internal/tracking).

var (
	// ErrOffline: this pod does not hold the user's socket, or it is closing.
	ErrOffline = errors.New("no socket for this user on this pod")
	// ErrBufferFull: the app does not read its messages. Its socket is closed.
	ErrBufferFull = errors.New("the user's send queue is full")
	// ErrNotADriver: the user's socket was not opened with a driver's token.
	ErrNotADriver = errors.New("the user is not signed in as a driver")
)

// offer is a ride offer on its way to a driver, with somebody waiting to hear
// that it was written.
type offer struct {
	id string
	// Done when nobody waits any more: the offer expired, or the caller gave
	// up and asks the next driver. The writer then drops it.
	ctx     context.Context
	written chan time.Time // buffered, so the writer never waits
}

// shownOffers is how many offers a socket remembers, to show a repeated one
// only once. A driver has one offer at a time.
const shownOffers = 4

type shownOffer struct {
	id string
	at time.Time
}

// find returns the user's socket on this pod, or nil. The registry decides
// which of two sockets of one user counts.
func (h *Hub) find(userID string) *conn {
	if h.opt.Registry == nil {
		return nil
	}
	id, ok := h.opt.Registry.Local(userID)
	if !ok {
		return nil
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.conns[id]
}

// Send queues a message for the user.
func (h *Hub) Send(userID string, text []byte) error {
	c := h.find(userID)
	if c == nil {
		return ErrOffline
	}
	return c.queue(message{text: text})
}

// End closes the user's socket if its token belongs to a login of an older
// generation: the user was logged out everywhere. A socket opened after that
// stays, however late the message arrives.
func (h *Hub) End(userID string, generation int64) error {
	c := h.find(userID)
	if c == nil || c.claims.Generation >= generation {
		return ErrOffline
	}
	c.close(CodeLoginEnded, loginEndedReason)
	return nil
}

// Offer shows a ride offer to a driver and returns when it was written to the
// socket. When ctx ends first, the offer is not written any more, however long
// it has been waiting behind a slow connection: a driver must not see an offer
// that has expired or that went to somebody else.
func (h *Hub) Offer(ctx context.Context, driverID, offerID string, text []byte) (time.Time, error) {
	c := h.find(driverID)
	if c == nil {
		return time.Time{}, ErrOffline
	}
	if c.claims.Role != "DRIVER" {
		return time.Time{}, ErrNotADriver
	}
	o := &offer{id: offerID, ctx: ctx, written: make(chan time.Time, 1)}
	if err := c.queue(message{text: text, offer: o}); err != nil {
		return time.Time{}, err
	}
	select {
	case at := <-o.written:
		return at, nil
	case <-c.stop:
	case <-ctx.Done():
	}
	select { // written in the same moment?
	case at := <-o.written:
		return at, nil
	default:
	}
	if ctx.Err() != nil {
		return time.Time{}, ctx.Err()
	}
	return time.Time{}, ErrOffline
}

// writeOffer writes an offer somebody still waits for, unless this socket has
// shown it already. Only writeLoop calls it, so two retries at the same time
// cannot both be shown.
func (c *conn) writeOffer(m message) error {
	if m.offer.ctx.Err() != nil || c.stopped() {
		return nil
	}
	for _, s := range c.shown {
		if s.id == m.offer.id {
			m.offer.written <- s.at
			return nil
		}
	}
	if err := c.writeText(m.text); err != nil {
		return err
	}
	at := time.Now()
	copy(c.shown[1:], c.shown[:])
	c.shown[0] = shownOffer{id: m.offer.id, at: at}
	m.offer.written <- at
	return nil
}

// SendLive gives the user the newest position of their driver, and reports
// whether the user's socket is on this pod. It takes the place of one still
// waiting: a rider in a tunnel gets the newest position afterwards, not a
// backlog, and positions never fill the queue that trip updates need.
func (h *Hub) SendLive(userID string, text []byte) bool {
	c := h.find(userID)
	if c == nil || c.stopped() {
		return false
	}
	for {
		select {
		case c.live <- text:
			return true
		default:
		}
		select {
		case <-c.live:
		default:
		}
	}
}
