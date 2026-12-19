package logging

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"strings"
	"testing"
	"time"
)

// A real-looking token (header.payload.signature) and phone number.
const (
	jwt   = "eyJhbGciOiJSUzI1NiIsImtpZCI6ImsxIn0.eyJzdWIiOiJ1MSIsInJvbGUiOiJEUklWRVIifQ.c2lnbmF0dXJlLWJ5dGVz"
	phone = "+919876543210"
)

// logLine writes one line through a fresh logger and returns it, parsed and raw.
func logLine(t *testing.T, write func(*slog.Logger)) (map[string]any, string) {
	t.Helper()
	var buf bytes.Buffer
	write(New(&buf, "location-gateway", "gw-7f9c", slog.LevelDebug))
	raw := strings.TrimSpace(buf.String())
	if strings.Count(raw, "\n") != 0 {
		t.Fatalf("expected one line, got:\n%s", raw)
	}
	var line map[string]any
	if err := json.Unmarshal([]byte(raw), &line); err != nil {
		t.Fatalf("not valid JSON: %v\n%s", err, raw)
	}
	return line, raw
}

func field(line map[string]any, path string) any {
	var v any = line
	for _, key := range strings.Split(path, ".") {
		m, ok := v.(map[string]any)
		if !ok {
			return nil
		}
		v = m[key]
	}
	return v
}

func TestLinesHaveTheSameShapeAsCorePlatform(t *testing.T) {
	line, _ := logLine(t, func(l *slog.Logger) { l.Info("gateway_started", "ws_addr", ":8090") })

	for path, want := range map[string]any{
		"log.level":         "INFO",
		"message":           "gateway_started",
		"service.name":      "location-gateway",
		"service.node.name": "gw-7f9c",
		"ecs.version":       "8.11",
		"ws_addr":           ":8090",
	} {
		if got := field(line, path); got != want {
			t.Errorf("%s = %v, want %v", path, got, want)
		}
	}
	for _, slogDefault := range []string{"time", "level", "msg"} {
		if _, ok := line[slogDefault]; ok {
			t.Errorf("slog's own key %q is still there", slogDefault)
		}
	}
	stamp, _ := line["@timestamp"].(string)
	at, err := time.Parse(time.RFC3339Nano, stamp)
	if err != nil || !strings.HasSuffix(stamp, "Z") || time.Since(at) > time.Minute {
		t.Errorf("@timestamp %q is not a current UTC time", stamp)
	}
}

func TestErrorsAreObjectsLikeCorePlatform(t *testing.T) {
	line, _ := logLine(t, func(l *slog.Logger) {
		l.Error("listen_failed", "error", errors.New("address already in use"))
	})
	if got := field(line, "error.message"); got != "address already in use" {
		t.Fatalf("error.message = %v", got)
	}
	line, _ = logLine(t, func(l *slog.Logger) { l.Error("x", "error", "a plain string") })
	if got := field(line, "error.message"); got != "a plain string" {
		t.Fatalf("a string under \"error\" must become an object too, got %v", line["error"])
	}
}

func TestTheLevelFilters(t *testing.T) {
	var buf bytes.Buffer
	New(&buf, "s", "p", slog.LevelWarn).Info("hidden")
	if buf.Len() != 0 {
		t.Fatalf("INFO was written at level WARN: %s", buf.String())
	}
}

// --- Redaction types ----------------------------------------------------------

func TestSecretTypesNeverPrintTheirValue(t *testing.T) {
	secret, number, pin := Secret(jwt), PhoneNumber(phone), RidePIN("4821")

	type trip struct { // logged whole, e.g. by a careless debug line
		Token Secret
		Rider PhoneNumber
		PIN   RidePIN
		Note  string
	}
	value := trip{secret, number, pin, "ok"}

	_, raw := logLine(t, func(l *slog.Logger) {
		l.Info("trip", "token", secret, "rider", number, "pin", pin, "trip", value,
			"as_any", any(secret), slog.Group("nested", "token", secret))
	})
	printed := []string{
		raw,
		fmt.Sprint(secret, number, pin), fmt.Sprintf("%v %s %q %x %#v", secret, secret, secret, secret, secret),
		fmt.Sprintf("%v %+v %#v", value, value, value),
		fmt.Sprintf("%#v %#v", number, pin),
	}
	if b, err := json.Marshal(value); err != nil {
		t.Fatal(err)
	} else {
		printed = append(printed, string(b))
	}
	for _, out := range printed {
		for _, leaked := range []string{jwt, "9876543210", "4821"} {
			if strings.Contains(out, leaked) {
				t.Errorf("%q leaked in: %s", leaked, out)
			}
		}
	}
	if !strings.Contains(raw, `"pin":"[REDACTED_PIN]"`) || !strings.Contains(raw, `"rider":"[REDACTED_PHONE]"`) {
		t.Errorf("expected the redaction markers: %s", raw)
	}
	if secret.Reveal() != jwt || number.Reveal() != phone || pin.Reveal() != "4821" {
		t.Error("Reveal must return the real value")
	}
}

// --- The last-chance filter -----------------------------------------------------

func TestMaskHidesTokensAndNumbersInPlainText(t *testing.T) {
	for in, want := range map[string]string{
		"token " + jwt + " rejected":                  "token [REDACTED_JWT] rejected",
		"Authorization: Bearer abc.DEF-123_456~xyz":   "Authorization: Bearer [REDACTED]",
		"authorization: bearer abcdefgh12345678":      "authorization: Bearer [REDACTED]",
		"GET /ws/connect?token=abc123&v=2":            "GET /ws/connect?token=[REDACTED]&v=2",
		"url=/x?ACCESS_TOKEN=s3cr3t":                  "url=/x?ACCESS_TOKEN=[REDACTED]",
		"refresh_token=r1 id_token=i2":                "refresh_token=[REDACTED] id_token=[REDACTED]",
		"call " + phone + " now":                      "call [REDACTED_PHONE] now",
		"call +91 98765 43210 or +91-98765-43210":     "call [REDACTED_PHONE] or [REDACTED_PHONE]",
		"nothing to hide: driver 42 at 12.97,77.59":   "nothing to hide: driver 42 at 12.97,77.59",
		"time 2026-12-18T16:45:00+05:30 stays intact": "time 2026-12-18T16:45:00+05:30 stays intact",
		"a bearer of good news":                       "a bearer of good news",
	} {
		if got := Mask(in); got != want {
			t.Errorf("Mask(%q)\n got  %q\n want %q", in, got, want)
		}
	}
}

func TestEveryKindOfValueIsFiltered(t *testing.T) {
	type request struct {
		URL     string            `json:"url"`
		Headers map[string]string `json:"headers"`
	}
	line, raw := logLine(t, func(l *slog.Logger) {
		l.Warn("upgrade failed for "+phone,
			"url", "/ws/connect?token="+jwt,
			"error", fmt.Errorf("bad token %s", jwt),
			"request", request{URL: "/ws?access_token=abc", Headers: map[string]string{"Authorization": "Bearer " + jwt}},
			"tags", []string{"rider " + phone},
			slog.Group("http", "authorization", "Bearer "+jwt),
		)
	})
	for _, leaked := range []string{jwt, "9876543210", "access_token=abc"} {
		if strings.Contains(raw, leaked) {
			t.Errorf("%q leaked: %s", leaked, raw)
		}
	}
	// Masking a struct's JSON keeps it a struct.
	if got := field(line, "request.url"); got != "/ws?access_token=[REDACTED]" {
		t.Errorf("request.url = %v", got)
	}
}

// A quote inside a masked value must not break the JSON line.
func TestMaskingKeepsTheLineValidJSON(t *testing.T) {
	_, _ = logLine(t, func(l *slog.Logger) {
		l.Info("x", "data", map[string]string{"q": `token=ab"cd\ef`, "p": `+919876543210"`})
	})
}

func TestRequestIDTravelsInTheContext(t *testing.T) {
	ctx := WithRequestID(context.Background(), "req-1")
	if RequestID(ctx) != "req-1" || RequestID(context.Background()) != "" {
		t.Fatal("RequestID does not round-trip")
	}
	line, _ := logLine(t, func(l *slog.Logger) { With(ctx, l).Info("x") })
	if line["request_id"] != "req-1" {
		t.Fatalf("request_id = %v", line["request_id"])
	}
	line, _ = logLine(t, func(l *slog.Logger) { With(context.Background(), l).Info("x") })
	if _, ok := line["request_id"]; ok {
		t.Fatal("no request_id expected without one in the context")
	}
}

func BenchmarkMaskWithNothingToHide(b *testing.B) {
	s := "http_request_completed GET /ws/connect 101 duration 3 ms driver 42"
	for b.Loop() {
		_ = Mask(s)
	}
}
