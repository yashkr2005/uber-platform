// Command stub stands in for core-platform (:8080) and location-gateway (:8090)
// in the edge tests. It reports what Envoy forwarded to it, can be slow or fail
// on purpose, and accepts WebSocket upgrades. Like the real ones it speaks only TLS and
// lets only Envoy in.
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
// like a gateway pod that is stopping or full, until GET /stay. GET /become?port=8080&who=
// strangers/core-platform opens the port with another certificate (a folder of /tls), and
// GET /count says how many requests have come in.
package main

import (
	"crypto/sha1"
	"crypto/tls"
	"crypto/x509"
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
	var count atomic.Int64
	servers := map[string]*http.Server{}
	for port, name := range map[string]string{"8080": "ours/core-platform", "8090": "ours/location-gateway"} {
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

		counted := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { count.Add(1); mux.ServeHTTP(w, r) })
		servers[port] = listen(port, name, stamp(instance, port, delay(counted)))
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
	control.HandleFunc("/accept", onPort(func(port string) {
		servers[port] = open(port, servers[port].TLSConfig, servers[port].Handler)
	}))
	control.HandleFunc("/become", func(w http.ResponseWriter, r *http.Request) {
		onPort(func(port string) {
			_ = servers[port].Close()
			servers[port] = listen(port, r.URL.Query().Get("who"), servers[port].Handler)
		})(w, r)
	})
	control.HandleFunc("/count", func(w http.ResponseWriter, _ *http.Request) { fmt.Fprint(w, count.Load()) })
	control.HandleFunc("/leave", func(http.ResponseWriter, *http.Request) { leaving.Store(true) })
	control.HandleFunc("/stay", func(http.ResponseWriter, *http.Request) { leaving.Store(false) })
	go func() { log.Fatal(http.ListenAndServe(":9999", control)) }()

	log.Printf("stub %s listening on :8080 and :8090", instance)
	select {}
}

// listen opens a port with the certificate in /tls/who. Only Envoy may connect.
func listen(port, who string, handler http.Handler) *http.Server {
	cert, err := tls.LoadX509KeyPair("/tls/"+who+"/tls.crt", "/tls/"+who+"/tls.key")
	if err != nil {
		log.Fatal(err)
	}
	ours, err := os.ReadFile("/tls/ours/core-platform/ca.crt")
	if err != nil {
		log.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AppendCertsFromPEM(ours)
	return open(port, &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{cert}, ClientCAs: roots,
		ClientAuth: tls.RequireAndVerifyClientCert, VerifyConnection: func(c tls.ConnectionState) error {
			return c.PeerCertificates[0].VerifyHostname("envoy")
		}}, handler)
}

func open(port string, config *tls.Config, handler http.Handler) *http.Server {
	server := &http.Server{Addr: ":" + port, Handler: handler, TLSConfig: config, ReadHeaderTimeout: 5 * time.Second}
	go func() {
		if err := server.ListenAndServeTLS("", ""); err != http.ErrServerClosed {
			log.Fatal(err)
		}
	}()
	return server
}

// stamp marks every answer with the instance and port that produced it, and boasts of
// its software, which Envoy must not pass on.
func stamp(instance, port string, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Stub-Instance", instance)
		w.Header().Set("X-Stub-Port", port)
		w.Header().Set("Server", "stub/1.0")
		w.Header().Set("X-Powered-By", "stub/1.0")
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
