// Command stub stands in for core-platform (:8080) and location-gateway (:8090)
// in the edge tests. It reports what Envoy forwarded to it, can be slow or fail
// on purpose, and accepts WebSocket upgrades.
//
//	STUB_INSTANCE  name returned in every answer (which backend served it)
//	STUB_FLAKY     "true": /api/flaky answers 500 (a broken pod)
//
// Any request with ?ms=N waits N milliseconds before answering. On :9999,
// GET /refuse closes :8080, so from then on connections to it are refused
// (a crashed pod that is still in DNS).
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
	"time"
)

// websocketGUID is fixed by RFC 6455 for computing Sec-WebSocket-Accept.
const websocketGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

func main() {
	instance := os.Getenv("STUB_INSTANCE")
	flaky := os.Getenv("STUB_FLAKY") == "true"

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
		mux.HandleFunc("/ws/", websocketEcho)
		mux.HandleFunc("/", echo)

		server := &http.Server{Addr: ":" + port, Handler: stamp(instance, port, delay(mux)), ReadHeaderTimeout: 5 * time.Second}
		servers[port] = server
		go func() {
			if err := server.ListenAndServe(); err != http.ErrServerClosed {
				log.Fatal(err)
			}
		}()
	}

	control := http.NewServeMux()
	control.HandleFunc("/refuse", func(w http.ResponseWriter, _ *http.Request) {
		_ = servers["8080"].Close() // closes the listener and every open connection
		fmt.Fprintf(w, "stub %s now refuses connections on :8080\n", instance)
	})
	go func() { log.Fatal(http.ListenAndServe(":9999", control)) }()

	log.Printf("stub %s listening on :8080 and :8090", instance)
	select {}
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
	port := w.Header().Get("X-Stub-Port") // set by stamp; a hijacked answer is written by hand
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
		"Sec-WebSocket-Accept: %s\r\nX-Stub-Port: %s\r\n\r\n", base64.StdEncoding.EncodeToString(sum[:]), port)
	if rw.Flush() != nil {
		return
	}
	_, _ = io.Copy(conn, rw.Reader)
}
