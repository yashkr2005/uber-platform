// Package httpx holds the HTTP plumbing every gateway endpoint shares: one
// error format, request IDs, the access log and panic recovery.
package httpx

import (
	"encoding/json"
	"net/http"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

// Problem is core-platform's error format (RFC 9457 application/problem+json
// plus a stable "code" and the "request_id"), so the apps parse one shape
// whichever service answered.
type Problem struct {
	Type      string `json:"type"`
	Title     string `json:"title"`
	Status    int    `json:"status"`
	Detail    string `json:"detail"`
	Code      string `json:"code"`
	RequestID string `json:"request_id,omitempty"`
}

// WriteProblem answers with a problem+json error. detail is shown to the
// caller: never put internal details (addresses, errors) in it.
func WriteProblem(w http.ResponseWriter, r *http.Request, status int, code, detail string) {
	body, _ := json.Marshal(Problem{
		Type:      "about:blank",
		Title:     http.StatusText(status),
		Status:    status,
		Detail:    detail,
		Code:      code,
		RequestID: logging.RequestID(r.Context()),
	})
	h := w.Header()
	h.Set("Content-Type", "application/problem+json")
	h.Set("Cache-Control", "no-store")
	h.Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(status)
	_, _ = w.Write(body)
}

// NotFound is the answer for every path the gateway does not serve.
func NotFound(w http.ResponseWriter, r *http.Request) {
	WriteProblem(w, r, http.StatusNotFound, "NOT_FOUND", "No such endpoint.")
}
