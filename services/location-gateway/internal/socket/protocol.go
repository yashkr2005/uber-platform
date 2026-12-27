package socket

import (
	"context"
	"encoding/json"
	"fmt"
	"math"
	"time"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/location"
)

// Messages are JSON text frames. Every message from the app has a "type"
// and may carry a "seq" number, which the answer repeats so the app can
// match them:
//
//	app → gateway   {"type":"location","seq":7,"lat":12.9716,"lng":77.5946,"heading":90,"speed_mps":8.3,"accuracy_m":5,"impact_g":6.2}
//	gateway → app   {"type":"ack","seq":7}
//	gateway → app   {"type":"error","seq":7,"code":"INVALID_LOCATION","message":"lat must be between -90 and 90"}
//	gateway → app   {"type":"reconnect","in_ms":7300}   this pod stops: see Hub.Shutdown
//
// impact_g is only sent after a hard one: the hardest the phone has felt since the last
// position that was acknowledged, in multiples of gravity. core-platform decides whether
// it was a crash or a pothole.
type inbound struct {
	Type      string   `json:"type"`
	Seq       uint64   `json:"seq"`
	Lat       *float64 `json:"lat"`
	Lng       *float64 `json:"lng"`
	Heading   *float64 `json:"heading"`
	SpeedMps  *float64 `json:"speed_mps"`
	AccuracyM *float64 `json:"accuracy_m"`
	ImpactG   *float64 `json:"impact_g"`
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

// reconnectMessage names a duration, not a time of day: phone clocks are often wrong.
func reconnectMessage(wait time.Duration) []byte {
	return fmt.Appendf(nil, `{"type":"reconnect","in_ms":%d}`, wait.Milliseconds())
}

func encode(r reply) []byte {
	b, _ := json.Marshal(r) // a struct of strings and numbers cannot fail
	return b
}

// LocationSink receives every location that passed checkLocation. The app
// gets its ack once Publish returns nil; a location.ImpossibleMove error is
// answered IMPOSSIBLE_MOVE, location.ErrNotOnline NOT_ONLINE, any other
// UNAVAILABLE.
type LocationSink interface {
	Publish(ctx context.Context, p location.Ping) error
}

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
	case m.ImpactG != nil && (!finite(*m.ImpactG) || *m.ImpactG < 0 || *m.ImpactG > 1000):
		return "impact_g must be between 0 and 1000"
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
