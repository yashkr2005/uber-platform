package httpx

import (
	"bufio"
	"crypto/rand"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"regexp"
	"runtime/debug"
	"time"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

// RequestIDHeader carries one ID through Envoy, the gateway and
// core-platform, so one search finds a request in every log.
const RequestIDHeader = "X-Request-Id"

// Same rule as Envoy's route and core-platform's CorrelationIdFilter. Envoy
// already refuses other IDs; checking again here protects the ports Envoy
// does not front (tests, the admin port) and costs nothing.
var safeRequestID = regexp.MustCompile(`^[A-Za-z0-9._:-]{1,64}$`)

// Middleware wraps every public request: it settles the request ID, recovers
// from a panic with a 500, and writes one access-log line per request.
func Middleware(log *slog.Logger, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		id := r.Header.Get(RequestIDHeader)
		if !safeRequestID.MatchString(id) {
			id = newUUID()
		}
		r = r.WithContext(logging.WithRequestID(r.Context(), id))
		w.Header().Set(RequestIDHeader, id)
		rec := &statusRecorder{ResponseWriter: w}

		defer func() {
			if p := recover(); p != nil {
				if p == http.ErrAbortHandler { // net/http's "drop this connection"
					panic(p)
				}
				// The panic value can hold anything: Mask (via the logger)
				// cleans it, and the caller gets no detail at all.
				logging.With(r.Context(), log).Error("http_request_panicked",
					slog.Group("error", "message", fmt.Sprint(p), "stack_trace", string(debug.Stack())))
				if !rec.wroteHeader && !rec.hijacked {
					WriteProblem(rec, r, http.StatusInternalServerError, "INTERNAL_ERROR",
						"Something went wrong on our side. Quote the request_id if you contact support.")
				}
				rec.status = http.StatusInternalServerError
			}
			// Path only: the query string can hold tokens (?token=...).
			logging.With(r.Context(), log).Info("http_request_completed",
				"http_method", r.Method,
				"http_path", r.URL.Path,
				"http_status", rec.statusCode(),
				"duration_ms", time.Since(start).Milliseconds(),
			)
		}()
		next.ServeHTTP(rec, r)
	})
}

// newUUID returns a random (version 4) UUID, the same shape Envoy and
// core-platform generate. crypto/rand: an ID must never repeat across pods,
// which a timestamp-based ID would within the same millisecond.
func newUUID() string {
	var b [16]byte
	_, _ = rand.Read(b[:]) // never fails on supported platforms (Go 1.24+)
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16])
}

// statusRecorder remembers the status code for the access log. It must keep
// every ability of the writer it wraps: the WebSocket upgrade takes over the
// connection with Hijack, so a wrapper without Hijack would break every
// socket. Unwrap lets http.ResponseController reach the others.
type statusRecorder struct {
	http.ResponseWriter
	status      int
	wroteHeader bool
	hijacked    bool
}

func (r *statusRecorder) WriteHeader(code int) {
	if !r.wroteHeader {
		r.status = code
		// 1xx responses are informational: the real status comes later.
		r.wroteHeader = code >= 200
	}
	r.ResponseWriter.WriteHeader(code)
}

func (r *statusRecorder) Write(b []byte) (int, error) {
	if !r.wroteHeader {
		r.status, r.wroteHeader = http.StatusOK, true
	}
	return r.ResponseWriter.Write(b)
}

// Hijack hands the raw connection to the WebSocket code. The access log then
// shows 101 (Switching Protocols): the handshake succeeded.
func (r *statusRecorder) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	conn, rw, err := http.NewResponseController(r.ResponseWriter).Hijack()
	if err == nil {
		r.hijacked, r.status = true, http.StatusSwitchingProtocols
	}
	return conn, rw, err
}

func (r *statusRecorder) Flush() {
	if !r.wroteHeader {
		r.status, r.wroteHeader = http.StatusOK, true
	}
	_ = http.NewResponseController(r.ResponseWriter).Flush()
}

func (r *statusRecorder) Unwrap() http.ResponseWriter { return r.ResponseWriter }

func (r *statusRecorder) statusCode() int {
	if r.status == 0 {
		return http.StatusOK // the handler wrote nothing: net/http sends 200
	}
	return r.status
}
