package socket

import (
	"context"
	"encoding/json"
	"fmt"
	"math"
	"time"
)

// Messages are JSON text frames. Every message from the app has a "type"
// and may carry a "seq" number, which the answer repeats so the app can
// match them:
//
//	app → gateway   {"type":"location","seq":7,"lat":12.9716,"lng":77.5946,"heading":90,"speed_mps":8.3,"accuracy_m":5}
//	gateway → app   {"type":"ack","seq":7}
//	gateway → app   {"type":"error","seq":7,"code":"INVALID_LOCATION","message":"lat must be between -90 and 90"}
type inbound struct {
	Type      string   `json:"type"`
	Seq       uint64   `json:"seq"`
	Lat       *float64 `json:"lat"`
	Lng       *float64 `json:"lng"`
	Heading   *float64 `json:"heading"`
	SpeedMps  *float64 `json:"speed_mps"`
	AccuracyM *float64 `json:"accuracy_m"`
}

type reply struct {
	Type    string `json:"type"`
	Seq     uint64 `json:"seq,omitempty"`
	Code    string `json:"code,omitempty"`
	Message string `json:"message,omitempty"`
}

func ack(seq uint64) []byte { return encode(reply{Type: "ack", Seq: seq}) }

func errorReply(seq uint64, code, message string) []byte {
	return encode(reply{Type: "error", Seq: seq, Code: code, Message: message})
}

func encode(r reply) []byte {
	b, _ := json.Marshal(r) // a struct of strings and numbers cannot fail
	return b
}

// Location is one GPS ping from a driver, checked and stamped with the time
// the gateway received it (phone clocks are not trusted).
type Location struct {
	DriverID   string
	Lat, Lng   float64
	Heading    *float64 // degrees from north, when the phone knows it
	SpeedMps   *float64
	AccuracyM  *float64
	ReceivedAt time.Time
}

// LocationSink receives every accepted location. Until Day 15 stores them in
// Redis (H3 cells, one Lua script per move) for nearby-driver search,
// DiscardSink is used.
type LocationSink interface {
	Publish(ctx context.Context, loc Location) error
}

// DiscardSink accepts locations and keeps nothing.
type DiscardSink struct{}

func (DiscardSink) Publish(context.Context, Location) error { return nil }

// Speed above this (about 324 km/h) is a broken GPS fix, not a car.
const maxSpeedMps = 90

// checkLocation returns a reason when a location cannot be real.
func checkLocation(m inbound) string {
	switch {
	case m.Lat == nil || m.Lng == nil:
		return "lat and lng are required"
	case !finite(*m.Lat) || *m.Lat < -90 || *m.Lat > 90:
		return "lat must be between -90 and 90"
	case !finite(*m.Lng) || *m.Lng < -180 || *m.Lng > 180:
		return "lng must be between -180 and 180"
	case *m.Lat == 0 && *m.Lng == 0:
		return "0,0 is not a real position (GPS not ready)"
	case m.Heading != nil && (!finite(*m.Heading) || *m.Heading < 0 || *m.Heading >= 360):
		return "heading must be at least 0 and below 360"
	case m.SpeedMps != nil && (!finite(*m.SpeedMps) || *m.SpeedMps < 0 || *m.SpeedMps > maxSpeedMps):
		return fmt.Sprintf("speed_mps must be between 0 and %d", maxSpeedMps)
	case m.AccuracyM != nil && (!finite(*m.AccuracyM) || *m.AccuracyM < 0 || *m.AccuracyM > 10_000):
		return "accuracy_m must be between 0 and 10000"
	}
	return ""
}

func finite(f float64) bool { return !math.IsNaN(f) && !math.IsInf(f, 0) }

// tokenBucket allows bursts of `burst` frames, refilled at `rate` per
// second. Only the socket's reader uses it, so it needs no lock.
type tokenBucket struct {
	tokens float64
	burst  float64
	rate   float64
	last   time.Time
}

func newTokenBucket(burst int, perSecond float64, now time.Time) tokenBucket {
	return tokenBucket{tokens: float64(burst), burst: float64(burst), rate: perSecond, last: now}
}

func (b *tokenBucket) allow(now time.Time) bool {
	b.tokens = math.Min(b.burst, b.tokens+now.Sub(b.last).Seconds()*b.rate)
	b.last = now
	if b.tokens < 1 {
		return false
	}
	b.tokens--
	return true
}
