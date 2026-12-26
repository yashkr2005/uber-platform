// Command stub stands in for core-platform (:8080) and location-gateway (:8090)
// in the edge tests. It reports what Envoy forwarded to it, can be slow or fail
// on purpose, and accepts WebSocket upgrades.
//
//	STUB_INSTANCE  name returned in every answer (which backend served it)
//	STUB_FLAKY     "true": /api/flaky answers 500 (a broken pod)
//	STUB_JWKS      file served at /.well-known/jwks.json (the public key Envoy
//	               checks access tokens with, like core-platform's)
//
// Any request with ?ms=N waits N milliseconds before answering. On :9999,
// GET /refuse?port=8080 closes that port, so from then on connections to it are
// refused (a pod that is gone but still in DNS), and GET /accept?port=8080 opens
// it again. After GET /leave the stub answers WebSocket handshakes with 503,
// like a gateway pod that is stopping or full, until GET /stay.
package main

import (
	"crypto/sha1"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// websocketGUID is fixed by RFC 6455 for computing Sec-WebSocket-Accept.
const websocketGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

func main() {
	instance := os.Getenv("STUB_INSTANCE")
	flaky := os.Getenv("STUB_FLAKY") == "true"
	jwksFile := os.Getenv("STUB_JWKS")

	var leaving atomic.Bool
	servers := map[string]*http.Server{}
	for _, port := range []string{"8080", "8090"} {
		mux := http.NewServeMux()
		mux.HandleFunc("/api/flaky", func(w http.ResponseWriter, r *http.Request) {
			if flaky {
				http.Error(w, "broken on purpose", http.StatusInternalServerError)
				return
			}
			echo(w, r)
		})
		mux.HandleFunc("/.well-known/jwks.json", func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			http.ServeFile(w, r, jwksFile)
		})
		mux.HandleFunc("/ws/", func(w http.ResponseWriter, r *http.Request) {
			if leaving.Load() {
				http.Error(w, `{"code":"SHUTTING_DOWN"}`, http.StatusServiceUnavailable)
				return
			}
			websocketEcho(w, r)
		})
		mux.HandleFunc("/", echo)

		servers[port] = listen(port, stamp(instance, port, delay(mux)))
	}

	control := http.NewServeMux()
	var mu sync.Mutex
	onPort := func(do func(port string)) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			mu.Lock()
			defer mu.Unlock()
			port := r.URL.Query().Get("port")
			if servers[port] == nil {
				http.Error(w, "port must be 8080 or 8090", http.StatusBadRequest)
				return
			}
			do(port)
		}
	}
	// Close ends the listener and every open connection.
	control.HandleFunc("/refuse", onPort(func(port string) { _ = servers[port].Close() }))
	control.HandleFunc("/accept", onPort(func(port string) { servers[port] = listen(port, servers[port].Handler) }))
	control.HandleFunc("/leave", func(http.ResponseWriter, *http.Request) { leaving.Store(true) })
	control.HandleFunc("/stay", func(http.ResponseWriter, *http.Request) { leaving.Store(false) })
	go func() { log.Fatal(http.ListenAndServe(":9999", control)) }()

	log.Printf("stub %s listening on :8080 and :8090", instance)
	select {}
}

func listen(port string, handler http.Handler) *http.Server {
	server := &http.Server{Addr: ":" + port, Handler: handler, ReadHeaderTimeout: 5 * time.Second}
	go func() {
		if err := server.ListenAndServe(); err != http.ErrServerClosed {
			log.Fatal(err)
		}
	}()
	return server
}

// stamp marks every answer with the instance and port that produced it.
func stamp(instance, port string, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Stub-Instance", instance)
		w.Header().Set("X-Stub-Port", port)
		next.ServeHTTP(w, r)
	})
}

// echo answers with the path and headers exactly as Envoy forwarded them.
func echo(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"path":    r.URL.Path,
		"query":   r.URL.RawQuery,
		"headers": r.Header,
	})
}

// delay makes a request with ?ms=N wait N milliseconds before it is answered,
// or stops early if Envoy gives up on it.
func delay(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if ms, err := strconv.Atoi(r.URL.Query().Get("ms")); err == nil {
			select {
			case <-time.After(time.Duration(ms) * time.Millisecond):
			case <-r.Context().Done():
				return
			}
		}
		next.ServeHTTP(w, r)
	})
}

// websocketEcho accepts a WebSocket upgrade, then sends back every byte it
// receives. Envoy only relays bytes after the upgrade, so no WebSocket framing
// is needed to prove the tunnel works.
func websocketEcho(w http.ResponseWriter, r *http.Request) {
	port, instance := w.Header().Get("X-Stub-Port"), w.Header().Get("X-Stub-Instance") // set by stamp; a hijacked answer is written by hand
	key := r.Header.Get("Sec-WebSocket-Key")
	if !strings.EqualFold(r.Header.Get("Upgrade"), "websocket") || key == "" {
		echo(w, r)
		return
	}
	conn, rw, err := http.NewResponseController(w).Hijack()
	if err != nil {
		return
	}
	defer conn.Close()
	sum := sha1.Sum([]byte(key + websocketGUID))
	fmt.Fprintf(rw, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"+
		"Sec-WebSocket-Accept: %s\r\nX-Stub-Port: %s\r\nX-Stub-Instance: %s\r\n\r\n", base64.StdEncoding.EncodeToString(sum[:]), port, instance)
	if rw.Flush() != nil {
		return
	}
	_, _ = io.Copy(conn, rw.Reader)
}
