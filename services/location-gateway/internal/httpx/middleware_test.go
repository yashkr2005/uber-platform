package httpx

import (
	"bufio"
	"bytes"
	"encoding/json"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

var uuidV4 = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`)

// syncBuffer: the access log is written from the server's goroutine.
type syncBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *syncBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *syncBuffer) lines(t *testing.T) []map[string]any {
	t.Helper()
	b.mu.Lock()
	defer b.mu.Unlock()
	var out []map[string]any
	for _, raw := range strings.Split(strings.TrimSpace(b.buf.String()), "\n") {
		if raw == "" {
			continue
		}
		var line map[string]any
		if err := json.Unmarshal([]byte(raw), &line); err != nil {
			t.Fatalf("log line is not JSON: %s", raw)
		}
		out = append(out, line)
	}
	return out
}

func (b *syncBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func serve(t *testing.T, h http.Handler) (*httptest.Server, *syncBuffer) {
	t.Helper()
	logs := &syncBuffer{}
	srv := httptest.NewServer(Middleware(logging.New(logs, "gw", "pod", slog.LevelInfo), h))
	t.Cleanup(srv.Close)
	return srv, logs
}

func get(t *testing.T, url string, header map[string]string) *http.Response {
	t.Helper()
	req, _ := http.NewRequest(http.MethodGet, url, nil)
	for k, v := range header {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { resp.Body.Close() })
	return resp
}

func TestASafeRequestIDIsKeptAndReturned(t *testing.T) {
	var seen string
	srv, logs := serve(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seen = logging.RequestID(r.Context())
	}))
	resp := get(t, srv.URL+"/x", map[string]string{RequestIDHeader: "app-7f3c:retry.2"})

	if got := resp.Header.Get(RequestIDHeader); got != "app-7f3c:retry.2" || seen != got {
		t.Fatalf("header %q, handler saw %q", got, seen)
	}
	if line := logs.lines(t)[0]; line["request_id"] != "app-7f3c:retry.2" {
		t.Fatalf("access log request_id = %v", line["request_id"])
	}
}

func TestAnUnsafeRequestIDIsReplacedByARandomUUID(t *testing.T) {
	srv, _ := serve(t, http.NotFoundHandler())
	ids := map[string]bool{}
	for _, bad := range []string{"", strings.Repeat("a", 65), "id with spaces", `x"},"admin":true`, "ünicode"} {
		id := get(t, srv.URL, map[string]string{RequestIDHeader: bad}).Header.Get(RequestIDHeader)
		if !uuidV4.MatchString(id) {
			t.Errorf("%q was replaced by %q, not a UUIDv4", bad, id)
		}
		ids[id] = true
	}
	if len(ids) != 5 {
		t.Errorf("generated IDs repeat: %v", ids)
	}
}

func TestOneAccessLogLinePerRequestWithoutTheQuery(t *testing.T) {
	srv, logs := serve(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusTeapot)
	}))
	get(t, srv.URL+"/ws/connect?token=s3cr3t-value&x=1", nil)

	lines := logs.lines(t)
	if len(lines) != 1 {
		t.Fatalf("want 1 line, got %d", len(lines))
	}
	line := lines[0]
	if line["message"] != "http_request_completed" || line["http_method"] != "GET" ||
		line["http_path"] != "/ws/connect" || line["http_status"] != float64(418) {
		t.Fatalf("unexpected line: %v", line)
	}
	if _, ok := line["duration_ms"].(float64); !ok {
		t.Fatalf("duration_ms missing: %v", line)
	}
	if strings.Contains(logs.String(), "s3cr3t") {
		t.Fatal("the query string reached the log")
	}
}

func TestStatusIs200WhenTheHandlerOnlyWritesABody(t *testing.T) {
	srv, logs := serve(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "hi")
	}))
	get(t, srv.URL, nil)
	if got := logs.lines(t)[0]["http_status"]; got != float64(200) {
		t.Fatalf("http_status = %v", got)
	}
}

func TestAPanicBecomesA500ProblemAndALogLine(t *testing.T) {
	srv, logs := serve(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		panic("lookup failed for +919876543210 at db-primary.internal")
	}))
	resp := get(t, srv.URL+"/boom", nil)

	if resp.StatusCode != 500 || resp.Header.Get("Content-Type") != "application/problem+json" {
		t.Fatalf("got %d %s", resp.StatusCode, resp.Header.Get("Content-Type"))
	}
	var body Problem
	_ = json.NewDecoder(resp.Body).Decode(&body)
	if body.Code != "INTERNAL_ERROR" || body.RequestID == "" || strings.Contains(body.Detail, "db-primary") {
		t.Fatalf("body %+v", body)
	}
	lines := logs.lines(t)
	if len(lines) != 2 || lines[0]["message"] != "http_request_panicked" || lines[1]["http_status"] != float64(500) {
		t.Fatalf("lines: %v", lines)
	}
	errObj, _ := lines[0]["error"].(map[string]any)
	if !strings.Contains(errObj["message"].(string), "db-primary") || errObj["stack_trace"] == nil {
		t.Fatalf("the log keeps the detail and the stack: %v", errObj)
	}
	if strings.Contains(logs.String(), "9876543210") {
		t.Fatal("the phone number in the panic reached the log")
	}
}

func TestErrAbortHandlerStillAbortsTheConnection(t *testing.T) {
	srv, logs := serve(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		panic(http.ErrAbortHandler)
	}))
	if _, err := http.Get(srv.URL); err == nil {
		t.Fatal("expected the connection to be dropped")
	}
	if strings.Contains(logs.String(), "http_request_panicked") {
		t.Fatal("an intended abort is not an error")
	}
}

// The WebSocket upgrade takes over the connection; the wrapper must allow it.
func TestHijackWorksThroughTheMiddleware(t *testing.T) {
	srv, logs := serve(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, rw, err := http.NewResponseController(w).Hijack()
		if err != nil {
			t.Errorf("hijack: %v", err)
			return
		}
		defer conn.Close()
		_, _ = rw.WriteString("HTTP/1.1 101 Switching Protocols\r\nUpgrade: test\r\nConnection: Upgrade\r\n\r\nhello")
		_ = rw.Flush()
	}))
	conn, err := net.Dial("tcp", strings.TrimPrefix(srv.URL, "http://"))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_, _ = io.WriteString(conn, "GET /ws HTTP/1.1\r\nHost: x\r\nConnection: Upgrade\r\nUpgrade: test\r\n\r\n")
	resp, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err != nil || resp.StatusCode != 101 {
		t.Fatalf("got %v, %v", resp, err)
	}
	// The line is written when the handler returns, just after the client
	// has read the 101: wait for it.
	for deadline := time.Now().Add(2 * time.Second); len(logs.lines(t)) == 0; time.Sleep(5 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("no access log line")
		}
	}
	if got := logs.lines(t)[0]["http_status"]; got != float64(101) {
		t.Fatalf("access log http_status = %v, want 101", got)
	}
	// Direct type assertion, as gobwas/ws does it.
	var _ http.Hijacker = &statusRecorder{}
}

func TestFlushAndUnwrapReachTheRealWriter(t *testing.T) {
	rec := httptest.NewRecorder()
	sr := &statusRecorder{ResponseWriter: rec}
	sr.Flush()
	if !rec.Flushed || sr.statusCode() != 200 {
		t.Fatalf("flushed=%v status=%d", rec.Flushed, sr.statusCode())
	}
	if sr.Unwrap() != rec {
		t.Fatal("Unwrap must return the wrapped writer")
	}
}

func TestProblemFormatMatchesCorePlatform(t *testing.T) {
	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodGet, "/nope", nil)
	req = req.WithContext(logging.WithRequestID(req.Context(), "req-9"))
	NotFound(rec, req)

	if rec.Code != 404 || rec.Header().Get("Content-Type") != "application/problem+json" ||
		rec.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("got %d %v", rec.Code, rec.Header())
	}
	var body map[string]any
	_ = json.Unmarshal(rec.Body.Bytes(), &body)
	want := map[string]any{"type": "about:blank", "title": "Not Found", "status": float64(404),
		"detail": "No such endpoint.", "code": "NOT_FOUND", "request_id": "req-9"}
	for k, v := range want {
		if body[k] != v {
			t.Errorf("%s = %v, want %v", k, body[k], v)
		}
	}
}
