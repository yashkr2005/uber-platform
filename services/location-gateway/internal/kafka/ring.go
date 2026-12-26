package kafka

import (
	"sync"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/location"
)

// item is a position and when it was added (nanoseconds on the producer's
// clock, never 0).
type item struct {
	pos location.Position
	at  int64
}

// ring holds the positions that wait for Kafka: first in, first out, in a
// fixed amount of memory. When it is full, a new position takes the place of
// the oldest one: where a driver is now matters more than where they were.
type ring struct {
	mu   sync.Mutex
	buf  []item
	head int // the oldest
	n    int // how many are waiting
}

func newRing(capacity int) *ring { return &ring{buf: make([]item, capacity)} }

// push adds an item and reports whether the oldest one was lost for it.
func (r *ring) push(it item) (lost bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.buf[(r.head+r.n)%len(r.buf)] = it // when full, this is the oldest one's place
	if r.n == len(r.buf) {
		r.head = (r.head + 1) % len(r.buf)
		return true
	}
	r.n++
	return false
}

// pop moves up to limit items, oldest first, to the end of dst.
func (r *ring) pop(dst []item, limit int) []item {
	r.mu.Lock()
	defer r.mu.Unlock()
	for range min(limit, r.n) {
		dst = append(dst, r.buf[r.head])
		r.buf[r.head] = item{} // lets go of the driver's data
		r.head = (r.head + 1) % len(r.buf)
		r.n--
	}
	return dst
}

// oldest returns when the oldest waiting item was added.
func (r *ring) oldest() (at int64, ok bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.n == 0 {
		return 0, false
	}
	return r.buf[r.head].at, true
}

func (r *ring) len() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.n
}
