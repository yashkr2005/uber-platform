package main

import (
	"fmt"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// stats collects what the phones notice. Until begin is called everything is only a warm-up:
// Java compiles its busiest code during the first ten thousand requests, and numbers from
// that time say nothing about the hours after it.
type stats struct {
	mu       sync.Mutex
	started  time.Time
	ended    bool
	times    map[string][]time.Duration
	counts   map[string]int
	seconds  []second // one entry per second since begin
	sockets  atomic.Int64
	ridesNow atomic.Int64
}

type second struct {
	Booked   int   `json:"booked"`
	Done     int   `json:"done"`
	Problems int   `json:"problems"`
	Sockets  int64 `json:"sockets"`
}

func newStats() *stats { return &stats{times: map[string][]time.Duration{}, counts: map[string]int{}} }

func (s *stats) begin() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.started, s.times, s.counts, s.seconds = time.Now(), map[string][]time.Duration{}, map[string]int{}, nil
}

// end: the last rides may still finish and count, but what never stops (positions) does not any more.
func (s *stats) end() { s.mu.Lock(); s.ended = true; s.mu.Unlock() }

func (s *stats) took(what string, d time.Duration) {
	s.mu.Lock()
	if !s.ended || !strings.HasPrefix(what, "position") {
		s.times[what] = append(s.times[what], d)
	}
	s.mu.Unlock()
}

func (s *stats) count(what string) {
	s.mu.Lock()
	s.counts[what]++
	s.mu.Unlock()
}

// answered notes the first answer to a request: how long it took if it was a good one, else what was wrong.
func (s *stats) answered(name string, a answer) {
	if a.ok() {
		s.took(name, a.took)
		return
	}
	s.mu.Lock()
	s.counts[name+": "+a.what()]++
	if a.status == 0 || a.status == 429 || a.status >= 500 {
		s.now().Problems++
	}
	s.mu.Unlock()
}

// now is the entry of this second; the caller holds the lock.
func (s *stats) now() *second {
	if s.started.IsZero() {
		return &second{}
	}
	for i := int(time.Since(s.started) / time.Second); len(s.seconds) <= i; {
		s.seconds = append(s.seconds, second{Sockets: s.sockets.Load()})
	}
	return &s.seconds[len(s.seconds)-1]
}

func (s *stats) booked() { s.mu.Lock(); s.now().Booked++; s.mu.Unlock() }
func (s *stats) done()   { s.mu.Lock(); s.now().Done++; s.mu.Unlock() }

type summary struct {
	Count int     `json:"count"`
	PerS  float64 `json:"per_second"`
	P50   float64 `json:"p50_ms"`
	P95   float64 `json:"p95_ms"`
	P99   float64 `json:"p99_ms"`
	Max   float64 `json:"max_ms"`
}

func (s *stats) report(measured time.Duration) (map[string]summary, map[string]int, []second) {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := map[string]summary{}
	for name, all := range s.times {
		slices.Sort(all)
		at := func(p float64) float64 { return float64(all[int(p*float64(len(all)-1))].Microseconds()) / 1000 }
		out[name] = summary{len(all), float64(len(all)) / measured.Seconds(), at(0.5), at(0.95), at(0.99), at(1)}
	}
	return out, s.counts, s.seconds
}

func (s *stats) print(measured time.Duration) {
	times, counts, _ := s.report(measured)
	fmt.Printf("\n%-34s %9s %8s %9s %9s %9s %9s\n", "", "count", "per s", "p50 ms", "p95 ms", "p99 ms", "max ms")
	for _, name := range sortedKeys(times) {
		t := times[name]
		fmt.Printf("%-34s %9d %8.1f %9.1f %9.1f %9.1f %9.1f\n", name, t.Count, t.PerS, t.P50, t.P95, t.P99, t.Max)
	}
	for _, name := range sortedKeys(counts) {
		fmt.Printf("%-60s %9d\n", name, counts[name])
	}
}

func sortedKeys[V any](m map[string]V) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	slices.Sort(keys)
	return keys
}
