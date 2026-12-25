package logging

import (
	"sync/atomic"
	"time"
)

// Throttle lets one event through per period and counts the others, so an
// outage writes one log line per period instead of one per socket. It
// measures on the monotonic clock: a wall-clock step (an NTP correction)
// neither floods nor silences the log. Safe from any goroutine.
type Throttle struct {
	every      time.Duration
	start      time.Time
	last       atomic.Int64 // when the last event went through, in ns after start; 0: none yet
	suppressed atomic.Int64
}

// NewThrottle returns a Throttle whose first event goes through.
func NewThrottle(every time.Duration) *Throttle { return &Throttle{every: every, start: time.Now()} }

// Allow reports whether to log now and how many events were held back since
// the last one that was logged.
func (t *Throttle) Allow() (bool, int64) {
	now := int64(time.Since(t.start)) + 1 // never 0
	last := t.last.Load()
	if last != 0 && time.Duration(now-last) < t.every || !t.last.CompareAndSwap(last, now) {
		t.suppressed.Add(1)
		return false, 0
	}
	return true, t.suppressed.Swap(0)
}
