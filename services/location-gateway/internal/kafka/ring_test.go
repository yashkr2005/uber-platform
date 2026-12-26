package kafka

import (
	"sync"
	"testing"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/location"
)

func numbered(n int64) item { return item{pos: location.Position{SeenMs: n}, at: n} }

func numbers(items []item) []int64 {
	out := []int64{}
	for _, it := range items {
		out = append(out, it.pos.SeenMs)
	}
	return out
}

func wantNumbers(t *testing.T, got []item, want ...int64) {
	t.Helper()
	g := numbers(got)
	if len(g) != len(want) {
		t.Fatalf("got %v, want %v", g, want)
	}
	for i := range want {
		if g[i] != want[i] {
			t.Fatalf("got %v, want %v", g, want)
		}
	}
}

func TestRingIsFirstInFirstOut(t *testing.T) {
	r := newRing(4)
	if _, ok := r.oldest(); ok || len(r.pop(nil, 9)) != 0 {
		t.Fatal("an empty ring gave something")
	}
	next, out := int64(1), []item(nil)
	for range 5 { // goes round the end several times
		for range 3 {
			if r.push(numbered(next)) {
				t.Fatal("lost one although there was room")
			}
			next++
		}
		if at, ok := r.oldest(); !ok || at != next-3 {
			t.Fatalf("oldest %d, want %d", at, next-3)
		}
		out = r.pop(out, 2)
		out = r.pop(out, 9)
	}
	wantNumbers(t, out, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15)
}

func TestAFullRingLosesTheOldest(t *testing.T) {
	r := newRing(3)
	lost := 0
	for n := int64(1); n <= 8; n++ {
		if r.push(numbered(n)) {
			lost++
		}
	}
	if lost != 5 || r.len() != 3 {
		t.Fatalf("lost %d with %d left, want 5 and 3", lost, r.len())
	}
	wantNumbers(t, r.pop(nil, 9), 6, 7, 8)
}

func TestAPoppedSlotKeepsNothingOfTheDriver(t *testing.T) {
	r := newRing(2)
	r.push(item{pos: location.Position{Ping: location.Ping{DriverID: "d"}}, at: 1})
	r.pop(nil, 1)
	if r.buf[0] != (item{}) {
		t.Fatalf("left in memory: %+v", r.buf[0])
	}
}

// Every item is popped once or counted as lost, whatever the timing.
func TestRingCountsAddUpWithManyWriters(t *testing.T) {
	r := newRing(64)
	const writers, each = 8, 5000
	var wg sync.WaitGroup
	var mu sync.Mutex
	lost := 0
	for range writers {
		wg.Go(func() {
			mine := 0
			for n := range int64(each) {
				if r.push(numbered(n + 1)) {
					mine++
				}
			}
			mu.Lock()
			lost += mine
			mu.Unlock()
		})
	}
	finished := make(chan struct{})
	go func() { wg.Wait(); close(finished) }()
	popped := 0
	for running := true; running; {
		select {
		case <-finished:
			running = false
		default:
		}
		popped += len(r.pop(nil, 10))
	}
	popped += len(r.pop(nil, 100))
	if popped+lost != writers*each {
		t.Fatalf("%d popped + %d lost, want %d", popped, lost, writers*each)
	}
}

func BenchmarkAdd(b *testing.B) {
	r := newRing(Capacity)
	it := numbered(1)
	b.RunParallel(func(pb *testing.PB) {
		for pb.Next() {
			r.push(it)
		}
	})
}
