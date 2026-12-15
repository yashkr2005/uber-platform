// Command check tests an Envoy that runs the real infra/envoy/envoy.yaml, with
// stub backends behind it (started by scripts/edge/verify-envoy.sh).
//
//	check              requests through http://envoy:8000, plus the admin API
//	check -access-log  checks Envoy's access log, read from stdin
package main

import (
	"bufio"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	edge  = "http://envoy:8000"
	admin = "http://envoy:9901"
)

var passed, failed int

func expect(ok bool, name, detail string, args ...any) {
	if ok {
		passed++
		fmt.Printf("  \033[32mPASS\033[0m  %s\n", name)
		return
	}
	failed++
	fmt.Printf("  \033[31mFAIL\033[0m  %s\n        %s\n", name, fmt.Sprintf(detail, args...))
}

func main() {
	accessLog := flag.Bool("access-log", false, "check the access log on stdin")
	flag.Parse()
	if *accessLog {
		checkAccessLog(os.Stdin)
	} else {
		checkTraffic()
	}
	fmt.Println()
	if failed > 0 {
		fmt.Printf("\033[31m%d failed\033[0m, %d passed.\n", failed, passed)
		os.Exit(1)
	}
	fmt.Printf("\033[32mAll %d checks passed.\033[0m\n", passed)
}

func checkTraffic() {
	fmt.Println("Startup")
	expect(waitForBackends(30*time.Second), "Envoy is LIVE and sees 2 core-platform pods and 1 gateway pod",
		"admin /clusters never showed them: %.300s", get(admin+"/clusters", nil).body)

	fmt.Println("Routing and load balancing")
	served := map[string]int{}
	for range 20 {
		r := get(edge+"/api/v1/echo", nil)
		if r.status == 200 && r.header.Get("X-Stub-Port") == "8080" {
			served[r.header.Get("X-Stub-Instance")]++
		}
	}
	expect(served["a"]+served["b"] == 20, "/api/* reaches core-platform (:8080)", "served: %v", served)
	expect(served["a"] > 0 && served["b"] > 0, "requests are spread over both pods (STRICT_DNS)", "served: %v", served)

	fmt.Println("Outlier detection")
	// Pod b fails every /api/flaky call, pod a never does. Which pod answers is
	// random, so keep calling until b has failed 5 times, then 10 more calls.
	var codes []int
	errors, afterEjection := 0, 0
	for i := 0; i < 60 && afterEjection < 10; i++ {
		code := get(edge+"/api/flaky", nil).status
		codes = append(codes, code)
		switch {
		case errors == 5 && code == 200:
			afterEjection++
		case code == 500:
			errors++
		}
	}
	expect(errors == 5 && afterEjection == 10, "a pod is ejected after exactly 5 errors in a row; then only the good pod answers",
		"status codes: %v", codes)
	expect(stat("cluster.core_platform.outlier_detection.ejections_enforced_consecutive_5xx") == 1,
		"Envoy counted 1 ejection for consecutive 5xx", "stat = %d",
		stat("cluster.core_platform.outlier_detection.ejections_enforced_consecutive_5xx"))

	fmt.Println("Request IDs")
	r := get(edge+"/api/v1/echo?token=edge-secret-123", http.Header{"X-Request-Id": {"edge-test-log-1"}})
	expect(r.upstream("X-Request-Id") == "edge-test-log-1" && r.header.Get("X-Request-Id") == "edge-test-log-1",
		"the app's X-Request-Id reaches the backend and comes back", "backend saw %q, response had %q",
		r.upstream("X-Request-Id"), r.header.Get("X-Request-Id"))
	r = get(edge+"/api/v1/echo", nil)
	uuid := regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
	expect(uuid.MatchString(r.upstream("X-Request-Id")) && r.header.Get("X-Request-Id") == r.upstream("X-Request-Id"),
		"without one, Envoy creates a UUID, sends it on and returns it", "backend saw %q, response had %q",
		r.upstream("X-Request-Id"), r.header.Get("X-Request-Id"))
	r = get(edge+"/no-such-route", nil)
	expect(r.status == 404 && uuid.MatchString(r.header.Get("X-Request-Id")),
		"Envoy's own error answers carry an X-Request-Id too", "status %d, id %q", r.status, r.header.Get("X-Request-Id"))

	fmt.Println("Only /api/ and /ws/ are reachable")
	for _, path := range []string{"/", "/actuator/health", "/api/../actuator/health", "/api"} {
		r := get(edge+path, nil)
		expect(r.status == 404 && !r.fromStub(), "GET "+path+" gets 404 from Envoy and never reaches a backend",
			"status %d, from stub %v", r.status, r.fromStub())
	}
	r = get(edge+"/api//v1//echo", nil)
	expect(r.echoPath() == "/api/v1/echo", "double slashes are merged before routing", "backend saw path %q", r.echoPath())
	r = get(edge+"/api/v1%2Fecho", nil)
	expect(r.status == 307 && r.header.Get("Location") == "/api/v1/echo" && !r.fromStub(),
		"an encoded slash (%2F) is decoded with a redirect, not forwarded", "status %d, location %q", r.status, r.header.Get("Location"))

	fmt.Println("Untrusted client headers")
	r = get(edge+"/api/v1/echo", http.Header{"X_request_id": {"x"}})
	expect(r.status == 400 && !r.fromStub(), "a header name with an underscore is refused (400)", "status %d", r.status)
	r = get(edge+"/api/v1/echo", http.Header{
		"X-Envoy-Retry-On":               {"5xx"},
		"X-Envoy-Upstream-Rq-Timeout-Ms": {"9000"},
		"X-Forwarded-For":                {"1.2.3.4"},
	})
	expect(r.upstream("X-Envoy-Internal") == "" && r.upstream("X-Envoy-Expected-Rq-Timeout-Ms") == "2500",
		"the client is treated as external: its x-envoy-* headers are ignored", "backend saw internal=%q timeout=%q",
		r.upstream("X-Envoy-Internal"), r.upstream("X-Envoy-Expected-Rq-Timeout-Ms"))
	ext := r.upstream("X-Envoy-External-Address")
	expect(ext != "" && ext != "1.2.3.4", "a faked X-Forwarded-For does not change the client address",
		"backend saw external address %q", ext)
	r = get(edge+"/api/slow?ms=3500", http.Header{"X-Envoy-Upstream-Rq-Timeout-Ms": {"10000"}})
	expect(r.status == 504, "a client cannot raise its own timeout", "status %d after %v", r.status, r.elapsed)

	fmt.Println("Timeouts")
	r = get(edge+"/api/slow?ms=3500", nil)
	expect(r.status == 504 && r.elapsed > 2400*time.Millisecond && r.elapsed < 3200*time.Millisecond,
		"a hung request is cut off after 2.5 s with 504", "status %d after %v", r.status, r.elapsed)
	r = get(edge+"/api/slow?ms=1500", nil)
	expect(r.status == 200, "a 1.5 s request still succeeds (no hidden shorter limit)", "status %d after %v", r.status, r.elapsed)

	fmt.Println("Circuit breaker")
	checkCircuitBreaker()

	fmt.Println("WebSockets")
	checkWebSocket()
	r = get(edge+"/api/v1/echo", http.Header{
		"Connection": {"Upgrade"}, "Upgrade": {"websocket"},
		"Sec-Websocket-Version": {"13"}, "Sec-Websocket-Key": {"dGhlIHNhbXBsZSBub25jZQ=="},
	})
	expect(r.status == 403 && !r.fromStub(), "a WebSocket upgrade on /api/ is refused (403)", "status %d", r.status)
}

// checkCircuitBreaker sends 500 requests of 0.6 s at once. core_platform allows
// 256 in flight; the rest must be refused at once rather than queue. (A request
// that briefly waits for a new connection still ends far inside 2.5 s.)
func checkCircuitBreaker() {
	type result struct {
		status     int
		overloaded bool
		elapsed    time.Duration
	}
	const n = 500
	results := make([]result, n)
	client := &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{MaxIdleConnsPerHost: n}}
	var wg sync.WaitGroup
	for i := range n {
		wg.Go(func() {
			start := time.Now()
			resp, err := client.Get(edge + "/api/slow?ms=600")
			if err != nil {
				return
			}
			_, _ = io.Copy(io.Discard, resp.Body)
			resp.Body.Close()
			results[i] = result{resp.StatusCode, resp.Header.Get("X-Envoy-Overloaded") == "true", time.Since(start)}
		})
	}
	wg.Wait()

	ok, shed, other, slowShed := 0, 0, 0, 0
	others := map[string]int{}
	for _, r := range results {
		switch {
		case r.status == 200:
			ok++
		case r.status == 503 && r.overloaded:
			shed++
			if r.elapsed > 500*time.Millisecond {
				slowShed++
			}
		default:
			other++
			others[fmt.Sprintf("%d after %v", r.status, r.elapsed.Round(100*time.Millisecond))]++
		}
	}
	expect(shed > 0 && ok >= 256 && other == 0, "over the limit, extra requests get 503 and the rest succeed",
		"200: %d, 503 overloaded: %d, other: %d %v", ok, shed, other, others)
	expect(shed > 0 && slowShed == 0, "refused requests are answered at once, not after waiting",
		"%d of %d refusals took over 500 ms", slowShed, shed)
	// max_requests refusals are counted as active overflow, a full waiting queue
	// as pending overflow; together they must match the 503s the client saw.
	active := stat("cluster.core_platform.upstream_rq_active_overflow")
	pending := stat("cluster.core_platform.upstream_rq_pending_overflow")
	expect(active+pending == shed, "Envoy's overflow counters match the refused requests",
		"active overflow %d + pending overflow %d, refused %d", active, pending, shed)
}

// checkWebSocket opens a WebSocket through Envoy, sends bytes, stays silent
// for 20 s (longer than Envoy's default 15 s route timeout), then sends again.
func checkWebSocket() {
	conn, err := net.DialTimeout("tcp", "envoy:8000", 5*time.Second)
	if err != nil {
		expect(false, "WebSocket upgrade on /ws/", "dial: %v", err)
		return
	}
	defer conn.Close()
	keyBytes := make([]byte, 16)
	_, _ = rand.Read(keyBytes)
	key := base64.StdEncoding.EncodeToString(keyBytes)
	fmt.Fprintf(conn, "GET /ws/driver HTTP/1.1\r\nHost: envoy\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n"+
		"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: %s\r\n\r\n", key)

	reader := bufio.NewReader(conn)
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	resp, err := http.ReadResponse(reader, nil)
	if err != nil {
		expect(false, "WebSocket upgrade on /ws/", "reading the answer: %v", err)
		return
	}
	sum := sha1.Sum([]byte(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
	expect(resp.StatusCode == 101 && resp.Header.Get("Sec-Websocket-Accept") == base64.StdEncoding.EncodeToString(sum[:]),
		"/ws/* upgrades to a WebSocket", "status %d", resp.StatusCode)
	expect(resp.Header.Get("X-Stub-Port") == "8090", "/ws/* reaches location-gateway (:8090)", "port %q", resp.Header.Get("X-Stub-Port"))

	roundTrip := func(msg string) bool {
		_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
		if _, err := conn.Write([]byte(msg)); err != nil {
			return false
		}
		got := make([]byte, len(msg))
		_, err := io.ReadFull(reader, got)
		return err == nil && string(got) == msg
	}
	expect(roundTrip("ping-1"), "bytes travel both ways through the tunnel", "no echo")
	time.Sleep(20 * time.Second)
	expect(roundTrip("ping-2"), "the socket is still open after 20 s of silence", "connection was closed")
}

// --- helpers -----------------------------------------------------------------

type response struct {
	status  int
	header  http.Header
	body    []byte
	elapsed time.Duration
}

var plain = &http.Client{
	Timeout:       10 * time.Second,
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

// get sends the path exactly as written (no cleaning by Go), e.g. /api/../x.
func get(url string, h http.Header) response {
	base, path, _ := strings.Cut(strings.TrimPrefix(url, "http://"), "/")
	req, err := http.NewRequest(http.MethodGet, "http://"+base+"/", nil)
	if err != nil {
		return response{}
	}
	req.URL.Opaque = "/" + path
	for k, v := range h {
		req.Header[k] = v
	}
	start := time.Now()
	resp, err := plain.Do(req)
	if err != nil {
		return response{elapsed: time.Since(start)}
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	return response{resp.StatusCode, resp.Header, body, time.Since(start)}
}

func (r response) fromStub() bool { return r.header.Get("X-Stub-Instance") != "" }

// upstream returns a header as the backend received it (from the stub's echo).
func (r response) upstream(name string) string {
	var echo struct{ Headers http.Header }
	_ = json.Unmarshal(r.body, &echo)
	return echo.Headers.Get(name)
}

func (r response) echoPath() string {
	var echo struct{ Path string }
	_ = json.Unmarshal(r.body, &echo)
	return echo.Path
}

// stat reads one counter from Envoy's admin API.
func stat(name string) int {
	for line := range strings.Lines(string(get(admin+"/stats?filter=^"+regexp.QuoteMeta(name)+"$", nil).body)) {
		if v, ok := strings.CutPrefix(strings.TrimSpace(line), name+": "); ok {
			n, _ := strconv.Atoi(v)
			return n
		}
	}
	return -1
}

func waitForBackends(limit time.Duration) bool {
	for deadline := time.Now().Add(limit); time.Now().Before(deadline); time.Sleep(500 * time.Millisecond) {
		clusters := string(get(admin+"/clusters", nil).body)
		if strings.TrimSpace(string(get(admin+"/ready", nil).body)) == "LIVE" &&
			strings.Count(clusters, "core_platform::") > 0 &&
			countHosts(clusters, "core_platform", ":8080") == 2 && countHosts(clusters, "location_gateway", ":8090") == 1 {
			return true
		}
	}
	return false
}

func countHosts(clusters, cluster, port string) int {
	return len(regexp.MustCompile(`(?m)^`+cluster+`::[0-9.]+`+port+`::health_flags::healthy$`).FindAllString(clusters, -1))
}

// --- access log ----------------------------------------------------------------

func checkAccessLog(in io.Reader) {
	fmt.Println("Access log")
	var lines []map[string]any
	var raw strings.Builder
	bad := 0
	scanner := bufio.NewScanner(in)
	for scanner.Scan() {
		raw.WriteString(scanner.Text() + "\n")
		var entry map[string]any
		if json.Unmarshal(scanner.Bytes(), &entry) != nil {
			bad++
			continue
		}
		lines = append(lines, entry)
	}
	expect(len(lines) > 500 && bad == 0, "every request is one JSON line", "%d JSON lines, %d other lines", len(lines), bad)

	missing, example := 0, map[string]any(nil)
	for _, e := range lines {
		_, isNumber := e["http_status"].(float64)
		_, durationIsNumber := e["duration_ms"].(float64)
		// Answered before routing, so no request ID exists yet: refused while
		// parsing (DPE, e.g. an underscore header) or redirected by path cleaning.
		if (e["response_flags"] == "DPE" || e["response_code_details"] == "path_normalization_failed") && isNumber && durationIsNumber {
			continue
		}
		if e["request_id"] == nil || e["http_path"] == nil || e["response_flags"] == nil || !isNumber || !durationIsNumber {
			missing++
			example = e
		}
	}
	expect(missing == 0, "every line has request_id, http_path, response_flags and numeric http_status / duration_ms",
		"%d lines are incomplete, e.g. %v", missing, example)

	var marked map[string]any
	flags := map[string]bool{}
	for _, e := range lines {
		if e["request_id"] == "edge-test-log-1" {
			marked = e
		}
		flags[fmt.Sprint(e["response_flags"])] = true
	}
	expect(marked != nil && marked["http_path"] == "/api/v1/echo" && marked["upstream_cluster"] == "core_platform" &&
		marked["http_status"] == float64(200),
		"a request is logged with its request_id, path, cluster and status", "line: %v", marked)
	expect(!strings.Contains(raw.String(), "edge-secret-123"), "query strings are never logged (they can hold tokens)",
		"the secret query value appears in the log")
	for flag, meaning := range map[string]string{"UT": "upstream timeout", "UO": "circuit breaker overflow", "NR": "no route"} {
		expect(flags[flag], fmt.Sprintf("response_flags records %s (%s)", flag, meaning), "flags seen: %v", flags)
	}
}
