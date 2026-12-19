// Package logging writes one JSON object per line in the same shape as
// core-platform (Elastic Common Schema, nested objects), so one query in
// Loki or Kibana covers both services:
//
//	{"@timestamp":"2026-12-18T16:45:00.123456789Z","log":{"level":"INFO"},
//	 "message":"http_request_completed","service":{"name":"location-gateway",
//	 "node":{"name":"gw-7f9c"}},"ecs":{"version":"8.11"},"request_id":"...",...}
//
// Errors are always written as objects, {"error":{"message":"..."}}, as
// core-platform writes them: ECS defines "error" as an object, and one plain
// "error":"..." string would make Elasticsearch reject every later line that
// has the object (or the other way round). So log.Error("x", "error", err)
// just works.
//
// It also keeps secrets out of the logs, in two layers:
//
//  1. Types: Secret, PhoneNumber and RidePIN print as [REDACTED...] in every
//     form: slog attributes, JSON (also as a field of a logged struct) and
//     fmt (%v, %s, %q, %#v). Their value is only reachable through Reveal().
//  2. A last-chance filter on everything written: text that looks like a
//     JWT, a "Bearer ..." credential, a token=... query parameter or a phone
//     number is masked, for the day someone logs a plain string by mistake
//     (or a URL, or an error that quotes its input).
package logging

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"regexp"
	"strings"
)

// New returns a JSON logger writing to w, stamped with the service and pod.
func New(w io.Writer, service, pod string, level slog.Leveler) *slog.Logger {
	handler := slog.NewJSONHandler(w, &slog.HandlerOptions{Level: level, ReplaceAttr: replace})
	return slog.New(handler).With(
		slog.Group("service", slog.String("name", service), slog.Group("node", slog.String("name", pod))),
		slog.Group("ecs", slog.String("version", "8.11")),
	)
}

// replace renames slog's built-in keys to ECS and masks secrets. slog has
// already resolved LogValuer types (Secret & co.) when this runs.
func replace(groups []string, a slog.Attr) slog.Attr {
	// slog's own attributes are told apart from a caller's "time" or "level"
	// by their value's type. (This also stops the "level" inside the "log"
	// group returned below from being rewritten again, forever.)
	if len(groups) == 0 {
		switch a.Key {
		case slog.TimeKey:
			if a.Value.Kind() == slog.KindTime {
				return slog.String("@timestamp", a.Value.Time().UTC().Format("2006-01-02T15:04:05.000000000Z07:00"))
			}
		case slog.LevelKey:
			if level, ok := a.Value.Any().(slog.Level); ok {
				return slog.Group("log", slog.String("level", level.String()))
			}
		case slog.MessageKey:
			return slog.String("message", Mask(a.Value.String()))
		}
	}
	switch a.Value.Kind() {
	case slog.KindString:
		if a.Key == "error" && len(groups) == 0 {
			return errorObject(a.Key, a.Value.String())
		}
		return slog.String(a.Key, Mask(a.Value.String()))
	case slog.KindAny:
		v := a.Value.Any()
		// Same order as slog's JSON handler: an error is written as its text
		// unless it has its own JSON form.
		if err, ok := v.(error); ok {
			if _, custom := v.(json.Marshaler); !custom {
				return errorObject(a.Key, err.Error())
			}
		}
		// Structs, maps and slices: mask the JSON text, so a plain string
		// field holding a token is caught too. The patterns never match a
		// quote or a backslash, so the result is still valid JSON.
		var buf bytes.Buffer
		enc := json.NewEncoder(&buf)
		enc.SetEscapeHTML(false) // as slog does: keep & < > readable
		if err := enc.Encode(v); err == nil {
			raw := bytes.TrimSuffix(buf.Bytes(), []byte("\n"))
			return slog.Any(a.Key, json.RawMessage(Mask(string(raw))))
		}
	}
	return a
}

func errorObject(key, message string) slog.Attr {
	return slog.Group(key, slog.String("message", Mask(message)))
}

var (
	jwtPattern    = regexp.MustCompile(`eyJ[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]*`)
	bearerPattern = regexp.MustCompile(`(?i)\bbearer\s+[A-Za-z0-9._~+/=-]{8,}`)
	// ?token=..., &access_token=... in a logged URL (the WebSocket
	// handshake must never carry a token in the URL, but an old app might).
	queryTokenPattern = regexp.MustCompile(`(?i)\b((?:access_|refresh_|id_)?token)=[^&\s"'\\]+`)
	// E.164 (+919876543210), also written with spaces or dashes.
	phonePattern = regexp.MustCompile(`\+[1-9](?:[ -]?[0-9]){7,14}`)
)

// Mask hides anything in s that looks like a JWT, a bearer credential, a
// token query parameter or a phone number. A string with none of their
// markers ("eyJ", "bearer", "token=", "+") costs no regular expression.
func Mask(s string) string {
	if strings.Contains(s, "eyJ") {
		s = jwtPattern.ReplaceAllString(s, "[REDACTED_JWT]")
	}
	if containsFold(s, "bearer") {
		s = bearerPattern.ReplaceAllString(s, "Bearer [REDACTED]")
	}
	if containsFold(s, "token=") {
		s = queryTokenPattern.ReplaceAllString(s, "$1=[REDACTED]")
	}
	if strings.Contains(s, "+") {
		s = phonePattern.ReplaceAllString(s, "[REDACTED_PHONE]")
	}
	return s
}

// containsFold reports whether s contains the lower-case ASCII word, in any
// letter case, without allocating a lower-cased copy of s.
func containsFold(s, word string) bool {
	for i := 0; i+len(word) <= len(s); i++ {
		if strings.EqualFold(s[i:i+len(word)], word) {
			return true
		}
	}
	return false
}

// --- Request IDs in the context ----------------------------------------------

type requestIDKey struct{}

// WithRequestID returns ctx carrying the request ID.
func WithRequestID(ctx context.Context, id string) context.Context {
	return context.WithValue(ctx, requestIDKey{}, id)
}

// RequestID returns the request ID in ctx, or "" if there is none.
func RequestID(ctx context.Context) string {
	id, _ := ctx.Value(requestIDKey{}).(string)
	return id
}

// With returns base with the request_id of ctx added, when there is one, so
// every line a request writes can be found with one search.
func With(ctx context.Context, base *slog.Logger) *slog.Logger {
	if id := RequestID(ctx); id != "" {
		return base.With(slog.String("request_id", id))
	}
	return base
}
