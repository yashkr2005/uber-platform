package logging

import (
	"testing"
	"time"
)

func TestThrottleLetsOneThroughPerPeriodAndCountsTheRest(t *testing.T) {
	th := NewThrottle(200 * time.Millisecond)
	if ok, held := th.Allow(); !ok || held != 0 {
		t.Fatalf("the first event: %v, %d", ok, held)
	}
	for range 5 {
		if ok, _ := th.Allow(); ok {
			t.Fatal("a second event within the period")
		}
	}
	time.Sleep(250 * time.Millisecond)
	if ok, held := th.Allow(); !ok || held != 5 {
		t.Fatalf("after the period: %v with %d held back, want true with 5", ok, held)
	}
}
