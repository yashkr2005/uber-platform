// Command check tests an Envoy that runs the real infra/envoy/envoy.yaml, with
// stub backends behind it (started by scripts/edge/verify-envoy.sh).
//
//	check -make-keys DIR   writes the test signing key and its JWKS into DIR
//	check                  requests through http://envoy:8000, plus the admin API
//	check -phase ratelimit-down
//	                       with the global rate limit service and Jaeger stopped:
//	                       fail-open and priority load shedding
//	check -admin-door      runs inside Envoy's network: lets the checks above reach the
//	                       admin page, which Envoy keeps to its own container
//	check -access-log      checks Envoy's access log, read from stdin
package main

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"crypto/sha1"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	edge  = "http://envoy:8000"
	admin = "http://envoy:9903"
	// What the apps use: the same rules behind HTTPS.
	edgeTLS = "https://envoy:8443"
	// Jaeger's search API: the spans Envoy has sent.
	jaeger = "http://jaeger:16686"
	// The same Envoy reached over a second Docker network, so these requests
	// come from another client address (a second user, for the rate limit).
	edgeB = "http://envoy-b:8000"
	uuid7 = "01a26b92-b0d0-7c3e-8b5d-41f0a9e6c218"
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
	adminDoor := flag.Bool("admin-door", false, "pass :9903 on to Envoy's admin page")
	accessLog := flag.Bool("access-log", false, "check the access log on stdin")
	makeKeysIn := flag.String("make-keys", "", "write a test signing key and its JWKS into this directory")
	phase := flag.String("phase", "", "ratelimit-down: with the rate limit service stopped; no-keys: an Envoy that cannot reach core-platform")
	flag.Parse()
	switch {
	case *makeKeysIn != "":
		if err := makeKeys(*makeKeysIn); err != nil {
			fmt.Println("make-keys:", err)
			os.Exit(1)
		}
		return
	case *adminDoor:
		fmt.Println(http.ListenAndServe(":9903", httputil.NewSingleHostReverseProxy(&url.URL{Scheme: "http", Host: "127.0.0.1:9901"})))
		os.Exit(1)
	case *accessLog:
		checkAccessLog(os.Stdin)
	case *phase == "ratelimit-down":
		checkWithoutRateLimitService()
	case *phase == "no-keys":
		checkWithoutKeys()
	default:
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
	expect(waitForBackends(30*time.Second), "Envoy is LIVE and sees 3 core-platform pods and 3 gateway pods",
		"admin /clusters never showed them: %.300s", get(admin+"/clusters", nil).body)
	if failed > 0 {
		return // everything else would only wait for its time limits
	}

	fmt.Println("HTTPS, and what is open")
	checkHTTPS()
	checkPorts()

	fmt.Println("Routing and load balancing")
	served := map[string]int{}
	for range 30 {
		r := get(edge+"/api/v1/echo", nil)
		if r.status == 200 && r.header.Get("X-Stub-Port") == "8080" {
			served[r.header.Get("X-Stub-Instance")]++
		}
	}
	expect(served["a"]+served["b"]+served["c"] == 30, "/api/* reaches core-platform (:8080)", "served: %v", served)
	expect(served["a"] > 0 && served["b"] > 0 && served["c"] > 0, "requests are spread over all three pods (STRICT_DNS)",
		"served: %v", served)

	fmt.Println("Outlier detection")
	// Pod b answers 500 to every /api/flaky call, pods a and c never do. A pod
	// that answers is alive: a 5xx is also how every pod reports a shared
	// outage (Redis or the database down), and ejecting pods for that would
	// crowd the traffic that still works onto fewer pods. So b stays in
	// rotation; pods that refuse connections are ejected (see Retries).
	var codes []int
	errors := 0
	for i := 0; i < 120 && errors < 10; i++ {
		code := get(edge+"/api/flaky", nil).status
		codes = append(codes, code)
		if code == 500 {
			errors++
			if errors == 5 {
				// Envoy decides ejections on its main thread, then tells the
				// workers; give that a moment, as if it were going to eject.
				time.Sleep(200 * time.Millisecond)
			}
		}
	}
	expect(errors == 10, "a pod that answers 500 keeps its share of traffic after 5 errors in a row (10 errors from b)",
		"status codes: %v", codes)
	expect(stat("cluster.core_platform.outlier_detection.ejections_detected_consecutive_5xx") >= 1 &&
		stat("cluster.core_platform.outlier_detection.ejections_enforced_total") == 0,
		"Envoy notices the 5xx run but does not eject a pod that answers", "detected %d, enforced %d",
		stat("cluster.core_platform.outlier_detection.ejections_detected_consecutive_5xx"),
		stat("cluster.core_platform.outlier_detection.ejections_enforced_total"))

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
	for name, id := range map[string]string{
		"spaces":          "bad id",
		"65 characters":   strings.Repeat("a", 65),
		"a JSON log line": `{"level":"ERROR"}`,
	} {
		r = get(edge+"/api/v1/echo", http.Header{"X-Request-Id": {id}})
		expect(r.status == 400 && r.header.Get("X-Edge-Rejected") == "invalid-request-id" && !r.fromStub(),
			"an X-Request-Id with "+name+" is refused (400) and never reaches a backend", "status %d", r.status)
	}
	r = get(edge+"/api/v1/echo", http.Header{"X-Request-Id": {strings.Repeat("a", 64)}})
	expect(r.status == 200 && r.upstream("X-Request-Id") == strings.Repeat("a", 64),
		"an X-Request-Id of exactly 64 safe characters is kept", "status %d", r.status)

	checkTracing()

	// The service goals (infra/prometheus/alerts.yml) are measured with these.
	fmt.Println("Counters of single routes")
	answers := func(route, class string) int {
		return max(stat("vhost.uber_platform.route."+route+".upstream_rq_"+class), 0)
	}
	booked, slow := answers("booking", "2xx"), answers("login", "5xx")
	post(edge+"/api/v1/trips", nil)
	get(edge+"/api/v1/trips", nil)
	post(edge+"/api/v1/trips/"+uuid7+"/cancel", nil)
	get(edgeB+"/api/v1/auth/slow?ms=4000", nil) // from B: it counts as a login, and A's are counted further down
	expect(answers("booking", "2xx") == booked+1, "a booking is counted, other calls about trips are not", "%d -> %d", booked, answers("booking", "2xx"))
	expect(answers("login", "5xx") == slow+1, "a login that got no answer in time counts as an error", "%d -> %d", slow, answers("login", "5xx"))

	fmt.Println("IDs in paths")
	for _, path := range []string{
		"/api/v1/trips/" + uuid7,
		"/api/v1/trips/" + strings.ToUpper(uuid7),
		"/api/v1/trips/" + uuid7 + "/cancel",
		"/api/v1/driver/offers/" + uuid7 + "/accept",
		"/api/v1/drivers/" + uuid7 + "?expand=vehicle",
		"/api/v1/users/" + uuid7,
		"/api/v1/trips",
	} {
		r := get(edge+path, nil)
		expect(r.status == 200 && r.fromStub(), "GET "+path+" reaches core-platform", "status %d", r.status)
	}
	for _, path := range []string{
		"/api/v1/trips/not-a-uuid",
		"/api/v1/driver/offers/not-a-uuid/accept",
		"/api/v1/trips/1%27%20OR%201=1",
		"/api/v1/drivers/abc123",
		"/api/v1/users/42",
		"/api/v1/trips/" + uuid7 + "x",
	} {
		r := get(edge+path, nil)
		var body struct{ Error string }
		_ = json.Unmarshal(r.body, &body)
		expect(r.status == 400 && body.Error == "INVALID_ID_FORMAT" && r.header.Get("Content-Type") == "application/json" &&
			r.header.Get("X-Edge-Rejected") == "invalid-id" && !r.fromStub(),
			"GET "+path+" gets 400 INVALID_ID_FORMAT from Envoy", "status %d, body %.80s", r.status, r.body)
	}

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
		"X-Envoy-External-Address":       {"1.2.3.4"},   // core-platform counts failed logins by this one
	})
	expect(r.upstream("X-Envoy-Internal") == "" && r.upstream("X-Envoy-Expected-Rq-Timeout-Ms") == "2500",
		"the client is treated as external: its x-envoy-* headers are ignored", "backend saw internal=%q timeout=%q",
		r.upstream("X-Envoy-Internal"), r.upstream("X-Envoy-Expected-Rq-Timeout-Ms"))
	ext := r.upstream("X-Envoy-External-Address")
	expect(ext != "" && ext != "1.2.3.4", "a faked X-Forwarded-For or X-Envoy-External-Address does not change the client address",
		"backend saw external address %q", ext)
	r = get(edge+"/api/slow?ms=3500", http.Header{"X-Envoy-Upstream-Rq-Timeout-Ms": {"10000"}})
	expect(r.status == 504, "a client cannot raise its own timeout", "status %d after %v", r.status, r.elapsed)

	fmt.Println("Access tokens at the edge")
	checkAccessTokens()

	fmt.Println("Timeouts")
	r = get(edge+"/api/slow?ms=3500", nil)
	expect(r.status == 504 && r.elapsed > 2400*time.Millisecond && r.elapsed < 3200*time.Millisecond,
		"a hung request is cut off after 2.5 s with 504", "status %d after %v", r.status, r.elapsed)
	r = get(edge+"/api/slow?ms=1500", nil)
	expect(r.status == 200, "a 1.5 s request still succeeds (no hidden shorter limit)", "status %d after %v", r.status, r.elapsed)
	r = get(edge+"/api/v1/trips/"+uuid7+"?ms=3500", nil)
	expect(r.status == 504 && r.elapsed < 3200*time.Millisecond, "the trips/{uuid} route has the same 2.5 s limit",
		"status %d after %v", r.status, r.elapsed)

	fmt.Println("Circuit breaker")
	checkCircuitBreaker()

	fmt.Println("Rate limiting (local, per client address)")
	checkRateLimit()

	fmt.Println("Global rate limits (all Envoy pods, counters in Redis)")
	checkGlobalRateLimits()

	fmt.Println("WebSockets")
	r = get(edge+"/ws/driver", http.Header{"Authorization": {""}, "Connection": {"Upgrade"}, "Upgrade": {"websocket"},
		"Sec-Websocket-Version": {"13"}, "Sec-Websocket-Key": {"dGhlIHNhbXBsZSBub25jZQ=="}})
	expect(r.status == 401 && !r.fromStub(), "a WebSocket without an access token is refused (401)", "status %d", r.status)
	checkWebSocket()
	r = get(edge+"/api/v1/echo", http.Header{
		"Connection": {"Upgrade"}, "Upgrade": {"websocket"},
		"Sec-Websocket-Version": {"13"}, "Sec-Websocket-Key": {"dGhlIHNhbXBsZSBub25jZQ=="},
	})
	expect(r.status == 403 && !r.fromStub() && r.code() == "FORBIDDEN", "a WebSocket upgrade on /api/ is refused (403 FORBIDDEN)",
		"status %d", r.status)

	fmt.Println("Retries")
	checkRetries()

	fmt.Println("A gateway deploy")
	checkGatewayDeploy()

	fmt.Println("Security headers, on every answer to all of these checks")
	checkSecurityHeaders(101, 200, 400, 401, 403, 404, 429, 500, 503, 504)
}

// checkRateLimit drains client A's bucket (200 tokens, refilled with 100 every
// second) with 400 quick requests, 16 at a time. Client B, at another address,
// must not notice, and A must recover once its bucket refills.
func checkRateLimit() {
	time.Sleep(2 * time.Second) // the circuit breaker test spent A's tokens: start from a full bucket
	const n, workers = 400, 16
	var mu sync.Mutex
	ok, limited, other := 0, 0, 0
	var sample response
	// Signed before the clock starts: a slow computer needed so long for 400 signatures that
	// the bucket was never empty.
	jobs := make(chan http.Header, n)
	for range n {
		jobs <- http.Header{"Authorization": {"Bearer " + tokenFor(newUser())}}
	}
	close(jobs)
	start := time.Now()
	var wg sync.WaitGroup
	for range workers {
		wg.Go(func() {
			for token := range jobs {
				r := get(edge+"/api/v1/echo", token)
				mu.Lock()
				switch r.status {
				case 200:
					ok++
				case 429:
					limited++
					if sample.status == 0 {
						sample = r
					}
				default:
					other++
				}
				mu.Unlock()
			}
		})
	}
	wg.Wait()
	took := time.Since(start)
	budget := 200 + 100*(int(took/time.Second)+1) // the bucket is filled up once a second
	expect(limited > 0 && ok >= 200 && ok <= budget && other == 0, "a client over its budget gets 429 (bursts of 200, then 100/s)",
		"200: %d (at most %d), 429: %d, other: %d, in %s", ok, budget, limited, other, took)
	h := sample.header
	expect(h.Get("Retry-After") == "1" && h.Get("X-Edge-Rejected") == "rate-limited" && sample.code() == "RATE_LIMITED" &&
		h.Get("Content-Type") == "application/problem+json" && !sample.fromStub(),
		"a 429 says when to try again (Retry-After: 1), in the API's error format, and never reaches a backend",
		"headers: %v, body %.120s", h, sample.body)

	bOK := 0
	for range 5 {
		if get(edgeB+"/api/v1/echo", nil).status == 200 {
			bOK++
		}
	}
	expect(bOK == 5, "right after client A is limited, client B at another address is not", "%d of 5 requests from B succeeded", bOK)

	time.Sleep(1100 * time.Millisecond)
	r := get(edge+"/api/v1/echo", nil)
	expect(r.status == 200, "client A can continue once its bucket refills (1 s)", "status %d", r.status)
	time.Sleep(2 * time.Second) // let A's bucket fill up again for the tests that follow
}

// checkAccessTokens: Envoy refuses every bad token with 401 before anything
// reaches a backend, lets a valid one through (and forwards it, so
// core-platform can check it again), and leaves the login endpoints open.
func checkAccessTokens() {
	signing, stranger := keys()
	valid := validClaims("edge-user-1")
	past := time.Now().Add(-2 * time.Minute).Unix()
	target := edge + "/api/v1/users/" + uuid7
	for _, c := range []struct{ name, auth string }{
		{"no token", ""},
		{"a token that is not a JWT", "Bearer not.a.jwt"},
		{"a token signed by an unknown key", "Bearer " + sign(stranger, valid)},
		{"an expired token", "Bearer " + sign(signing, valid.with("exp", past))},
		{"a token from another issuer", "Bearer " + sign(signing, valid.with("iss", "evil"))},
		{"an unsigned token (alg none)", "Bearer " + unsigned(valid)},
		{"a token that names a key we do not have", "Bearer " + withHeader("RS256", "stranger", valid)},
		{"a token signed with a password instead of a key (HS256)", "Bearer " + withHeader("HS256", "stranger", valid)},
	} {
		r := get(target, http.Header{"Authorization": {c.auth}})
		expect(r.status == 401 && !r.fromStub() && r.code() == "UNAUTHENTICATED" &&
			r.header.Get("Content-Type") == "application/problem+json" && strings.HasPrefix(r.header.Get("Www-Authenticate"), "Bearer"),
			"with "+c.name+": 401 UNAUTHENTICATED from Envoy, never reaches a backend",
			"status %d, from stub %v, body %.100s", r.status, r.fromStub(), r.body)
	}
	// Genuine, but issued for another service: Envoy answers 403 (refreshing the
	// token would not help, unlike for a 401).
	r := get(target, http.Header{"Authorization": {"Bearer " + sign(signing, valid.with("aud", []string{"someone-else"}))}})
	expect(r.status == 403 && !r.fromStub() && r.code() == "FORBIDDEN" && r.header.Get("Content-Type") == "application/problem+json",
		"with a token for another audience: 403 FORBIDDEN from Envoy, never reaches a backend",
		"status %d, from stub %v, body %.100s", r.status, r.fromStub(), r.body)

	token := tokenFor("edge-user-1")
	r = get(target+"?access_token="+token, http.Header{"Authorization": {""}})
	expect(r.status == 401 && !r.fromStub(), "a valid token in the URL (?access_token=) is refused: only the Authorization header counts",
		"status %d, from stub %v", r.status, r.fromStub())
	r = get(target, http.Header{"Authorization": {"Bearer " + token}})
	expect(r.status == 200 && r.fromStub(), "a valid token gets through", "status %d", r.status)
	expect(r.upstream("Authorization") == "Bearer "+token, "the token is forwarded, so core-platform can check it again",
		"backend saw %.40q", r.upstream("Authorization"))
	// From address B: address A's 30 logins a minute are counted exactly below.
	r = post(edgeB+"/api/v1/auth/login", nil)
	expect(r.status == 200 && r.fromStub(), "login needs no token (/api/v1/auth/* is public)", "status %d", r.status)
	r = post(edgeB+"/api/v1/webhooks/payments", http.Header{"Payment-Signature": {"t=1,v1=ab"}})
	expect(r.status == 200 && r.fromStub() && r.upstream("Payment-Signature") == "t=1,v1=ab",
		"the payment provider needs no token, and its signature arrives unchanged", "status %d, backend saw %q", r.status, r.upstream("Payment-Signature"))
	r = post(edgeB+"/api/v1/webhooks/../me", http.Header{"Authorization": {""}})
	expect(r.status == 401 && !r.fromStub(), "that path is no way around the token check (/api/v1/webhooks/../me)", "status %d", r.status)
}

// checkWithoutKeys: an Envoy that has never reached core-platform cannot check any token. A
// good one must not get the answer that ends a login in the app.
func checkWithoutKeys() {
	const early = "http://envoy-early:8000"
	token := http.Header{"Authorization": {"Bearer " + tokenFor("edge-user-1")}}
	r := get(early+"/api/v1/users/"+uuid7, token)
	for until := time.Now().Add(20 * time.Second); r.status == 0 && time.Now().Before(until); { // it is still being started
		time.Sleep(200 * time.Millisecond)
		r = get(early+"/api/v1/users/"+uuid7, token)
	}
	expect(r.status == 503 && r.code() == "DEPENDENCY_UNAVAILABLE" && r.header.Get("Retry-After") != "",
		"before Envoy has the keys, a good token gets 503 and 'retry in a moment', not 401", "status %d, body %.200s", r.status, r.body)
	r = get(early+"/ws/connect", token)
	expect(r.status == 503 && r.code() == "DEPENDENCY_UNAVAILABLE", "the same for a WebSocket", "status %d, body %.200s", r.status, r.body)
	r = get(early+"/api/v1/users/"+uuid7, http.Header{"Authorization": {""}})
	expect(r.status == 401 && r.code() == "UNAUTHENTICATED", "whoever has no token still gets 401", "status %d, body %.200s", r.status, r.body)
}

// checkGlobalRateLimits: 60 requests a minute per user and 30 logins a minute
// per address, counted in Redis for all Envoy pods (windows are calendar
// minutes, so the test waits for a fresh one if the current one is nearly over).
func checkGlobalRateLimits() {
	if s := time.Now().Second(); s > 40 {
		time.Sleep(time.Duration(61-s) * time.Second)
	}
	heavy := "edge-test-heavy-user"
	ok := 0
	for range 60 {
		if get(edge+"/api/v1/echo", bearer(heavy)).status == 200 {
			ok++
		}
	}
	expect(ok == 60, "a user's first 60 requests in a minute pass", "%d of 60 passed", ok)
	r := get(edge+"/api/v1/echo", bearer(heavy))
	expect(r.status == 429 && !r.fromStub() && r.code() == "RATE_LIMITED" && r.header.Get("X-Envoy-Ratelimited") == "true" &&
		strings.HasPrefix(r.header.Get("X-Ratelimit-Limit"), "60"),
		"request 61 gets 429 RATE_LIMITED with x-ratelimit-limit 60", "status %d, headers %v", r.status, r.header)
	r = get(edgeB+"/api/v1/echo", bearer(heavy))
	expect(r.status == 429, "the same user from another address is still limited: the limit follows the user", "status %d", r.status)
	spoofed := bearer(heavy)
	spoofed.Set("X-User-Id", "someone-else")
	r = get(edge+"/api/v1/echo", spoofed)
	expect(r.status == 429, "a client-sent X-User-Id header does not change whose limit counts (it is the verified token's)",
		"status %d", r.status)
	r = get(edge+"/api/v1/echo", bearer("edge-test-light-user"))
	expect(r.status == 200, "another user from the same address is not limited", "status %d", r.status)

	ok = 0
	for range 30 {
		if post(edge+"/api/v1/auth/login", nil).status == 200 {
			ok++
		}
	}
	r = post(edge+"/api/v1/auth/login", nil)
	expect(ok == 30 && r.status == 429 && r.code() == "RATE_LIMITED",
		"30 logins a minute per address pass, the 31st gets 429", "%d of 30 passed, then %d", ok, r.status)
	r = post(edgeB+"/api/v1/auth/login", nil)
	expect(r.status == 200, "logins from another address are not affected", "status %d", r.status)
	r = post(edge+"/api/v1/auth/refresh", nil)
	expect(r.status == 200 && strings.HasPrefix(r.header.Get("X-Ratelimit-Limit"), "600,"),
		"who is already logged in at that address stays so: a refresh has a limit of its own, 600", "status %d, limit %q", r.status, r.header.Get("X-Ratelimit-Limit"))
	r = post(edge+"/api/v1/webhooks/payments", nil)
	expect(r.status == 200 && strings.HasPrefix(r.header.Get("X-Ratelimit-Limit"), "6000"),
		"the payment provider has a limit of its own, 6,000 a minute per address", "status %d, limit %q", r.status, r.header.Get("X-Ratelimit-Limit"))
}

// checkTracing: every trace starts in Envoy, an app has no say in it, and a span
// says nothing about a person.
func checkTracing() {
	fmt.Println("Traces")
	const forged = "4bf92f3577b34da6a3ce929d0e0e4736"
	parent := regexp.MustCompile(`^00-([0-9a-f]{32})-[0-9a-f]{16}-01$`)
	private := []string{"edge-secret-phone", uuid7, "edge-test-agent"}

	r := get(edge+"/api/v1/users/"+uuid7+"?phone="+private[0], http.Header{
		"X-Request-Id":        {uuid7},
		"User-Agent":          {private[2]},
		"Traceparent":         {"00-" + forged + "-00f067aa0ba902b7-01"},
		"Tracestate":          {"edge=forged"},
		"Baggage":             {"user=forged"},
		"X-Client-Trace-Id":   {"forged"},
		"X-Envoy-Force-Trace": {"true"},
	})
	sent := parent.FindStringSubmatch(r.upstream("Traceparent"))
	expect(r.status == 200 && sent != nil && sent[1] != forged, "the backend gets a trace of Envoy's own, not the one the app made up",
		"status %d, traceparent %q", r.status, r.upstream("Traceparent"))
	expect(r.upstream("Tracestate") == "" && r.upstream("Baggage") == "" && r.upstream("X-Client-Trace-Id") == "",
		"an app's tracestate, baggage and trace ID do not get through", "backend saw %.400s", r.body)
	expect(r.upstream("X-Request-Id") == uuid7 && r.header.Get("X-Request-Id") == uuid7,
		"tracing does not change a UUID the app sent as X-Request-Id", "backend saw %q, response had %q",
		r.upstream("X-Request-Id"), r.header.Get("X-Request-Id"))
	if sent == nil {
		return
	}
	span, raw := edgeSpan(sent[1])
	expect(span["name"] == "GET api-with-id" && span["guid:x-request-id"] == uuid7 && span["http.status_code"] == "200",
		"Jaeger gets the span: which route, the result and the request ID", "span: %v", span)
	raw = strings.Replace(raw, uuid7, "", 1) // the request ID; a second one would be the user ID of the path
	leaked := span["http.url"] != "-" || span["peer.address"] != "-" || span["user_agent"] != "-"
	for _, text := range private {
		leaked = leaked || strings.Contains(raw, text)
	}
	expect(raw != "" && !leaked, "no address, user agent, URL or query string in it", "span: %v", span)

	// The trace of a refused request is known to nobody, so look for its name.
	get(edge+"/api/v1/echo", http.Header{"X-Request-Id": {strings.Repeat("too-long-", 500)}})
	var refused map[string]string
	for range 24 {
		for _, s := range spans("query.service_name=envoy-edge&query.num_traces=1000&query.start_time_min=" +
			time.Now().Add(-time.Minute).UTC().Format(time.RFC3339) + "&query.start_time_max=" + time.Now().Add(time.Minute).UTC().Format(time.RFC3339)) {
			if strings.HasPrefix(s["guid:x-request-id"], "too-long-") {
				refused = s
			}
		}
		if refused != nil {
			break
		}
		time.Sleep(500 * time.Millisecond)
	}
	expect(refused["name"] == "GET invalid-request-id" && len(refused["guid:x-request-id"]) == 64,
		"a refused request ID is cut to 64 characters in its span", "span: %.300v", refused)
}

// edgeSpan waits for Envoy's own span of a trace (sent every 5 seconds) and
// returns it with the trace as Jaeger answers it.
func edgeSpan(trace string) (map[string]string, string) {
	for range 24 {
		r := get(jaeger+"/api/v3/traces/"+trace, nil)
		for _, s := range parseSpans(r.body) {
			if s["parent"] == "" {
				return s, string(r.body)
			}
		}
		time.Sleep(500 * time.Millisecond)
	}
	return nil, ""
}

func spans(query string) []map[string]string {
	return parseSpans(get(jaeger+"/api/v3/traces?"+query, nil).body)
}

// parseSpans returns each span as its attributes, plus "name" and "parent".
func parseSpans(body []byte) []map[string]string {
	var answer struct {
		Result struct {
			ResourceSpans []struct {
				ScopeSpans []struct {
					Spans []struct {
						Name, ParentSpanID string
						Attributes         []struct {
							Key   string
							Value struct{ StringValue string }
						}
					}
				}
			}
		}
	}
	_ = json.Unmarshal(body, &answer)
	var all []map[string]string
	for _, resource := range answer.Result.ResourceSpans {
		for _, scope := range resource.ScopeSpans {
			for _, s := range scope.Spans {
				span := map[string]string{"name": s.Name, "parent": s.ParentSpanID}
				for _, a := range s.Attributes {
					span[a.Key] = a.Value.StringValue
				}
				all = append(all, span)
			}
		}
	}
	return all
}

// checkWithoutRateLimitService runs after verify-envoy.sh stopped the global
// rate limit service.
func checkWithoutRateLimitService() {
	fmt.Println("Global rate limit service down")
	before := stat("cluster.core_platform.ratelimit.failure_mode_allowed")
	codes := map[int]int{}
	for range 5 {
		codes[get(edge+"/api/v1/echo", bearer("edge-test-heavy-user")).status]++
	}
	expect(codes[200] == 5, "requests still go through: the edge fails open, rides do not stop", "status codes: %v", codes)
	expect(stat("cluster.core_platform.ratelimit.failure_mode_allowed") >= before+5, "Envoy counted each fail-open",
		"failure_mode_allowed %d -> %d", before, stat("cluster.core_platform.ratelimit.failure_mode_allowed"))

	fmt.Println("Jaeger down")
	slowest := time.Duration(0)
	codes = map[int]int{}
	for range 20 {
		r := get(edge+"/api/v1/echo", nil)
		codes[r.status]++
		slowest = max(slowest, r.elapsed)
	}
	expect(codes[200] == 20 && slowest < time.Second, "requests do not notice it", "status codes: %v, slowest %v", codes, slowest)

	fmt.Println("Priority load shedding")
	checkPriorities()

	fmt.Println("Slow uploads")
	checkSlowUploads()

	fmt.Println("Certificates")
	served, file := servedCertificate(), ownCertificate()
	expect(served != nil && file != nil && served.Equal(file), "Envoy has taken its renewed certificate without a restart",
		"it still shows %v", served)
	checkImpostors()
	checkSecurityHeaders(http.StatusServiceUnavailable)
}

// ours trusts our authority, as the apps trust the public one of the real certificate.
func ours() *x509.CertPool {
	pool := x509.NewCertPool()
	pem, _ := os.ReadFile("/tls/ours/envoy/ca.crt")
	pool.AppendCertsFromPEM(pem)
	return pool
}

func ownCertificate() *x509.Certificate {
	text, _ := os.ReadFile("/tls/ours/envoy/tls.crt")
	block, _ := pem.Decode(text)
	if block == nil {
		return nil
	}
	cert, _ := x509.ParseCertificate(block.Bytes)
	return cert
}

func servedCertificate() *x509.Certificate {
	conn, err := tls.Dial("tcp", "envoy:8443", &tls.Config{RootCAs: ours()})
	if err != nil {
		return nil
	}
	defer conn.Close()
	return conn.ConnectionState().PeerCertificates[0]
}

// checkHTTPS: the listener for the apps. Its rules are the same YAML node as those of
// :8000, which all other checks use; here is only what is different.
func checkHTTPS() {
	dial := func(c *tls.Config) (tls.ConnectionState, error) {
		c.RootCAs = ours()
		conn, err := tls.Dial("tcp", "envoy:8443", c)
		if err != nil {
			return tls.ConnectionState{}, err
		}
		defer conn.Close()
		return conn.ConnectionState(), nil
	}
	state, err := dial(&tls.Config{NextProtos: []string{"h2", "http/1.1"}})
	expect(err == nil && state.Version == tls.VersionTLS13 && state.NegotiatedProtocol == "h2",
		":8443 speaks TLS 1.3 and HTTP/2 with a certificate for its name", "%v, version %x, protocol %q", err, state.Version, state.NegotiatedProtocol)
	_, twelve := dial(&tls.Config{MaxVersion: tls.VersionTLS12})
	_, eleven := dial(&tls.Config{MinVersion: tls.VersionTLS10, MaxVersion: tls.VersionTLS11})
	expect(twelve == nil && eleven != nil, "TLS 1.2 still works (older phones), 1.1 does not", "1.2: %v, 1.1: %v", twelve, eleven)

	r := get(edgeTLS+"/api/v1/echo", nil)
	expect(r.status == 200 && r.fromStub() && r.upstream("X-Forwarded-Proto") == "https", "a request over HTTPS reaches the backend",
		"status %d, X-Forwarded-Proto %q", r.status, r.upstream("X-Forwarded-Proto"))
	r = get(edgeTLS+"/api/v1/echo", http.Header{"Authorization": {""}})
	expect(r.status == 401 && !r.fromStub(), "the token is checked there too", "status %d", r.status)
	r = get(edgeTLS+"/ws/driver", http.Header{"Authorization": {"Bearer " + tokenFor(newUser())}, "Connection": {"Upgrade"},
		"Upgrade": {"websocket"}, "Sec-Websocket-Version": {"13"}, "Sec-Websocket-Key": {"dGhlIHNhbXBsZSBub25jZQ=="}})
	expect(r.status == 101 && r.header.Get("X-Stub-Port") == "8090", "a WebSocket opens over HTTPS (wss)", "status %d", r.status)
	r = get("http://envoy:8443/api/v1/echo", nil)
	expect(r.status == 0, "without encryption :8443 gives no answer", "status %d", r.status)
}

// checkPorts: whoever is in the network reads numbers, and nothing that controls Envoy.
func checkPorts() {
	conn, err := net.DialTimeout("tcp", "envoy:9901", 2*time.Second)
	if err == nil {
		conn.Close()
	}
	expect(err != nil, "the admin page cannot be reached from the network", "a connection to :9901 was accepted")
	r := get("http://envoy:9902/stats/prometheus", nil)
	expect(r.status == 200 && strings.Contains(string(r.body), "envoy_cluster_upstream_cx_total"), "Prometheus gets its numbers on :9902",
		"status %d", r.status)
	for _, call := range []string{"POST /quitquitquit", "POST /drain_listeners", "POST /logging?level=trace", "GET /config_dump", "GET /certs", "GET /",
		"GET /stats/prometheus/../../config_dump"} {
		method, path, _ := strings.Cut(call, " ")
		if r := send(method, "http://envoy:9902"+path, nil); r.status != 404 {
			expect(false, call+" on :9902", "status %d", r.status)
			return
		}
	}
	expect(true, "nothing else of the admin page is there (stop, drain, configuration, certificates: 404)", "")
}

// checkImpostors: something else answers under the name of a backend. Envoy must not
// send it a single request: they carry passwords and tokens.
func checkImpostors() {
	become := func(port, who string) {
		for _, pod := range []string{"a", "b", "c"} {
			if r := get("http://stub-"+pod+":9999/become?port="+port+"&who="+who, nil); r.status != 200 {
				expect(false, "stub-"+pod+" becomes "+who, "status %d", r.status)
			}
		}
	}
	received := func() (n int) {
		for _, pod := range []string{"a", "b", "c"} {
			c, _ := strconv.Atoi(string(get("http://stub-"+pod+":9999/count", nil).body))
			n += c
		}
		return n
	}
	for _, c := range []struct{ port, who, path, cluster, stat, name string }{
		{"8080", "strangers/core-platform", "/api/v1/echo", "core_platform", "fail_verify_error", "a core-platform with a certificate of another authority gets nothing"},
		{"8080", "ours/location-gateway", "/api/v1/echo", "core_platform", "fail_verify_san", "nor does another service of ours that poses as core-platform"},
		{"8090", "strangers/location-gateway", "/ws/driver", "location_gateway", "fail_verify_error", "a gateway with a certificate of another authority gets nothing"},
		{"8090", "ours/core-platform", "/ws/driver", "location_gateway", "fail_verify_san", "nor does another service of ours that poses as the gateway"},
	} {
		become(c.port, c.who)
		time.Sleep(200 * time.Millisecond)
		before, refused := received(), stat("cluster."+c.cluster+".ssl."+c.stat)
		codes := map[int]int{}
		for range 10 {
			codes[get(edge+c.path, bearer(newUser())).status]++
		}
		refused = stat("cluster."+c.cluster+".ssl."+c.stat) - refused
		expect(codes[503] == 10 && received() == before && refused > 0, c.name, "status codes %v, %d requests arrived, %d certificates refused",
			codes, received()-before, refused)
	}
}

// bareAnswers are those of Envoy without one of the security headers, or with one that
// says too much. Every answer that send gets from the edge is looked at.
var (
	bareAnswers = map[string]int{}
	seenStatus  = map[int]int{}
	bareLock    sync.Mutex
)

func lookAtHeaders(r response) {
	bareLock.Lock()
	defer bareLock.Unlock()
	seenStatus[r.status]++
	for name, want := range map[string]string{"Strict-Transport-Security": "max-age=31536000; includeSubDomains", "X-Content-Type-Options": "nosniff",
		"Content-Security-Policy": "default-src 'none'; frame-ancestors 'none'", "Referrer-Policy": "no-referrer", "Cross-Origin-Resource-Policy": "same-origin",
		"Server": "", "X-Powered-By": "", "X-Envoy-Upstream-Service-Time": ""} {
		if got := r.header.Values(name); strings.Join(got, "|") != want {
			bareAnswers[fmt.Sprintf("%d %s=%q", r.status, name, got)]++
		}
	}
}

func checkSecurityHeaders(statuses ...int) {
	for _, status := range statuses {
		expect(seenStatus[status] > 0, fmt.Sprintf("the answers looked at include %ds", status), "seen: %v", seenStatus)
	}
	expect(len(bareAnswers) == 0, "every answer carries the security headers, and none says which software it is from", "%v", bareAnswers)
}

// checkPriorities floods logins (DEFAULT pool, 64 in flight) while logged-in
// calls run (HIGH pool): the flood is shed with 503, logged-in calls are not.
// The global limit (30 logins a minute) is down in this phase, which is what
// lets 160 logins through to the circuit breaker at all.
func checkPriorities() {
	type result struct {
		high       bool
		status     int
		overloaded bool
	}
	var mu sync.Mutex
	var results []result
	var wg sync.WaitGroup
	for i := range 200 {
		wg.Go(func() {
			target := edge
			if i%2 == 1 {
				target = edgeB
			}
			high := i%5 == 0 // 40 logged-in calls among 160 logins
			var r response
			if high {
				r = get(target+"/api/slow?ms=600", nil)
			} else {
				r = post(target+"/api/v1/auth/login?ms=1000", nil)
			}
			mu.Lock()
			results = append(results, result{high, r.status, r.header.Get("X-Envoy-Overloaded") == "true"})
			mu.Unlock()
		})
	}
	wg.Wait()
	highOK, lowOK, lowShed, lowOther, highOther := 0, 0, 0, map[int]int{}, map[int]int{}
	for _, r := range results {
		switch {
		case r.high && r.status == 200:
			highOK++
		case r.high:
			highOther[r.status]++
		case !r.high && r.status == 200:
			lowOK++
		case !r.high && r.status == 503 && r.overloaded:
			lowShed++
		case !r.high:
			lowOther[r.status]++
		}
	}
	expect(highOK == 40, "all 40 logged-in calls succeed during a login flood", "%d of 40 succeeded, others %v", highOK, highOther)
	// 200 requests is less than the 256 the two pools hold together: logins are
	// held to their own pool even though the HIGH pool has room to spare. (A few
	// more than 64 may pass: Envoy's threads count at the same moment.)
	expect(lowShed > 0 && lowOK >= 64 && lowOK <= 96 && len(lowOther) == 0,
		"logins get no more than their own pool (64 in flight); the rest get 503 at once",
		"logins: %d ok, %d shed, other %v", lowOK, lowShed, lowOther)
}

// checkSlowUploads: 80 logins whose body never arrives. If Envoy passed them on, each would
// hold one of the 64 places for logins, and nobody else could log in.
func checkSlowUploads() {
	time.Sleep(time.Second) // the limit per address has room again
	var slow []net.Conn
	for i := range 80 {
		conn, err := net.DialTimeout("tcp", []string{"envoy:8000", "envoy-b:8000"}[i%2], 2*time.Second)
		if err != nil {
			expect(false, "80 slow logins", "connection %d: %v", i, err)
			return
		}
		defer conn.Close()
		fmt.Fprint(conn, "POST /api/v1/auth/login HTTP/1.1\r\nHost: envoy\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n{")
		slow = append(slow, conn)
	}
	time.Sleep(500 * time.Millisecond)
	waiting := stat("cluster.core_platform.upstream_rq_active")
	r := post(edge+"/api/v1/auth/login", nil)
	expect(r.status == 200 && waiting == 0, "80 logins that do not finish sending hold no place at the service: others can log in",
		"status %d, %d requests held", r.status, waiting)
	line := make([]byte, 12)
	slow[0].SetReadDeadline(time.Now().Add(12 * time.Second))
	_, err := io.ReadFull(slow[0], line)
	expect(string(line) == "HTTP/1.1 408", "after 10 s they are sent away with 408", "got %q, %v", line, err)

	large, err := plain.Post(edge+"/api/v1/auth/login", "application/json", bytes.NewReader(make([]byte, 70_000)))
	if err == nil {
		large.Body.Close()
	}
	expect(err == nil && large.StatusCode == http.StatusRequestEntityTooLarge, "more than 64 KB is refused with 413", "%v, %v", large, err)
}

// checkRetries makes pod c refuse connections, like a crashed pod that is still
// listed in DNS. A refused connection is safe to retry (the request never
// reached the app), so Envoy sends it to another pod and the client sees no error.
func checkRetries() {
	// No pod may be ejected yet (b answers 500 but is alive). Envoy never ejects
	// more than half the pods, so an earlier ejection would hide whether the
	// dead pod c gets ejected.
	for deadline := time.Now().Add(40 * time.Second); time.Now().Before(deadline) &&
		stat("cluster.core_platform.outlier_detection.ejections_active") != 0; {
		time.Sleep(500 * time.Millisecond)
	}
	if r := get("http://stub-c:9999/refuse?port=8080", nil); r.status != 200 {
		expect(false, "pod c can be made to refuse connections", "status %d", r.status)
		return
	}
	// Give Envoy a moment to see pod c close its open connections. A request
	// sent down such a connection in that instant is reset, not refused, and is
	// not retried (it may have reached the app); that is a different case.
	time.Sleep(500 * time.Millisecond)
	before := stat("cluster.core_platform.upstream_rq_retry")
	ejected := func() int {
		return stat("cluster.core_platform.outlier_detection.ejections_enforced_consecutive_local_origin_failure")
	}
	codes, why, sent := map[int]int{}, map[string]int{}, 0
	// At least 30 requests, and on until c has been tried (and refused) 5 times
	// in a row and ejected: which pod Envoy tries first is random.
	for ; sent < 30 || (ejected() == 0 && sent < 150); sent++ {
		r := get(edge+"/api/v1/echo", nil)
		codes[r.status]++
		if r.status != 200 {
			why[strings.TrimSpace(string(r.body))]++
		}
	}
	expect(codes[200] == sent, "while a pod refuses connections, Envoy retries elsewhere: the client sees only 200s",
		"status codes: %v, failures: %v", codes, why)
	after := stat("cluster.core_platform.upstream_rq_retry")
	expect(after > before, "Envoy counted the retries", "upstream_rq_retry %d -> %d", before, after)
	expect(ejected() == 1, "a pod that refuses connections 5 times in a row is ejected", "local-origin ejections %d after %d requests",
		ejected(), sent)

	// Bring pod c back, so later tests (phase 2) start with three healthy pods.
	if r := get("http://stub-c:9999/accept?port=8080", nil); r.status != 200 {
		expect(false, "pod c accepts connections again", "status %d", r.status)
	}
}

// checkCircuitBreaker sends 300 logged-in requests of 0.6 s at once, half from
// each client address (each address may burst 200, so the local rate limit
// stays out of the way; every request is a new user, so the per-user limit
// does too). The HIGH pool allows 192 in flight; the rest must be refused at
// once rather than queue. (A request that briefly waits for a new connection
// still ends far inside 2.5 s.)
func checkCircuitBreaker() {
	type result struct {
		status     int
		overloaded bool
		elapsed    time.Duration
	}
	const n = 300
	results := make([]result, n)
	client := &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{MaxIdleConnsPerHost: n}}
	// Signed before the clock starts: 300 RSA signatures at once keep a small
	// machine busy for longer than Envoy takes to refuse a request.
	requests := make([]*http.Request, n)
	for i := range n {
		target := edge
		if i%2 == 1 {
			target = edgeB
		}
		requests[i], _ = http.NewRequest(http.MethodGet, target+"/api/slow?ms=600", nil)
		requests[i].Header.Set("Authorization", "Bearer "+tokenFor(newUser()))
	}
	var wg sync.WaitGroup
	for i, req := range requests {
		wg.Go(func() {
			start := time.Now()
			resp, err := client.Do(req)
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
	expect(shed > 0 && ok >= 192 && other == 0, "over the HIGH pool's 192, extra requests get 503 and the rest succeed",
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
		"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: %s\r\nAuthorization: Bearer %s\r\n\r\n", key, tokenFor(newUser()))

	reader := bufio.NewReader(conn)
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	resp, err := http.ReadResponse(reader, nil)
	if err != nil {
		expect(false, "WebSocket upgrade on /ws/", "reading the answer: %v", err)
		return
	}
	sum := sha1.Sum([]byte(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
	expect(resp.StatusCode == 101 && resp.Header.Get("Sec-Websocket-Accept") == base64.StdEncoding.EncodeToString(sum[:]),
		"/ws/* with a valid token upgrades to a WebSocket", "status %d", resp.StatusCode)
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

// checkGatewayDeploy: two of the three gateway pods are going away while apps
// reconnect. b still accepts connections but answers 503 (stopping, or full); c
// is gone but still in DNS. Every handshake must end up on a.
func checkGatewayDeploy() {
	control := func(calls ...string) {
		for _, c := range calls {
			if r := get("http://"+c, nil); r.status != 200 {
				expect(false, c, "status %d", r.status)
			}
		}
	}
	handshake := func() response {
		return get(edge+"/ws/driver", http.Header{"Authorization": {"Bearer " + tokenFor(newUser())}, "Connection": {"Upgrade"},
			"Upgrade": {"websocket"}, "Sec-Websocket-Version": {"13"}, "Sec-Websocket-Key": {"dGhlIHNhbXBsZSBub25jZQ=="}})
	}
	control("stub-b:9999/leave", "stub-c:9999/refuse?port=8090")
	retries := stat("cluster.location_gateway.upstream_rq_retry")
	refused := stat("cluster.location_gateway.upstream_cx_connect_fail")
	codes, by := map[int]int{}, map[string]int{}
	for range 60 {
		r := handshake()
		codes[r.status]++
		by[r.header.Get("X-Stub-Instance")]++
	}
	expect(codes[101] == 60 && by["a"] == 60, "with one gateway pod stopping and one gone, all 60 handshakes reach the third",
		"status codes %v, answered by %v", codes, by)
	retries = stat("cluster.location_gateway.upstream_rq_retry") - retries
	refused = stat("cluster.location_gateway.upstream_cx_connect_fail") - refused
	expect(refused > 0 && retries > refused, "Envoy tried both leaving pods first: some handshakes were refused, some got 503",
		"%d retries, %d refused connections", retries, refused)

	control("stub-a:9999/leave")
	r := handshake()
	expect(r.status == 503, "with no pod left the app gets the 503", "status %d", r.status)
	control("stub-a:9999/stay", "stub-b:9999/stay", "stub-c:9999/accept?port=8090")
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
	Transport:     &http.Transport{TLSClientConfig: &tls.Config{RootCAs: ours()}, MaxIdleConns: 100, IdleConnTimeout: 90 * time.Second},
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

func get(url string, h http.Header) response {
	return send(http.MethodGet, url, h)
}

func post(url string, h http.Header) response {
	return send(http.MethodPost, url, h)
}

// send sends the path exactly as written (no cleaning by Go), e.g. /api/../x.
// Calls to /api/ (except the public /api/v1/auth/ and /api/v1/webhooks/) carry a valid access token
// for a new random user, unless the test sets Authorization itself; an empty
// Authorization value means "send no token".
func send(method, url string, h http.Header) response {
	scheme, rest, _ := strings.Cut(url, "://")
	base, path, _ := strings.Cut(rest, "/")
	req, err := http.NewRequest(method, scheme+"://"+base+"/", nil)
	if err != nil {
		return response{}
	}
	req.URL.Opaque = "/" + path
	protected := strings.HasPrefix("/"+path, "/api/") && !strings.HasPrefix("/"+path, "/api/v1/auth/") && !strings.HasPrefix("/"+path, "/api/v1/webhooks/")
	if _, set := h["Authorization"]; !set && protected {
		req.Header.Set("Authorization", "Bearer "+tokenFor(newUser()))
	}
	for k, v := range h {
		if k == "Authorization" && len(v) == 1 && v[0] == "" {
			continue
		}
		req.Header[k] = v
	}
	start := time.Now()
	resp, err := plain.Do(req)
	if err != nil {
		return response{elapsed: time.Since(start)}
	}
	defer resp.Body.Close()
	r := response{status: resp.StatusCode, header: resp.Header}
	if resp.StatusCode != http.StatusSwitchingProtocols { // there the body would be the open socket
		r.body, _ = io.ReadAll(resp.Body)
	}
	r.elapsed = time.Since(start)
	if strings.HasPrefix(url, edge) || strings.HasPrefix(url, edgeB) || strings.HasPrefix(url, edgeTLS) {
		lookAtHeaders(r)
	}
	return r
}

func (r response) fromStub() bool { return r.header.Get("X-Stub-Instance") != "" }

// code is the "code" field of a problem+json error body.
func (r response) code() string {
	var problem struct{ Code string }
	_ = json.Unmarshal(r.body, &problem)
	return problem.Code
}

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
			countHosts(clusters, "core_platform", ":8080") == 3 && countHosts(clusters, "location_gateway", ":8090") == 3 {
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
	expect(len(lines) > 700 && bad == 0, "every request is one JSON line", "%d JSON lines, %d other lines", len(lines), bad)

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
	flags, rejected := map[string]bool{}, map[string]bool{}
	longest, retried := 0, false
	for _, e := range lines {
		if e["request_id"] == "edge-test-log-1" {
			marked = e
		}
		flags[fmt.Sprint(e["response_flags"])] = true
		rejected[fmt.Sprint(e["edge_rejected"])] = true
		if id, ok := e["request_id"].(string); ok {
			longest = max(longest, len(id))
		}
		if e["upstream_attempts"] == float64(2) && e["http_status"] == float64(200) {
			retried = true
		}
	}
	expect(longest <= 64, "no request_id in the log is longer than 64 characters", "longest: %d", longest)
	for _, reason := range []string{"rate-limited", "invalid-request-id", "invalid-id", "unauthenticated", "forbidden"} {
		expect(rejected[reason], "edge_rejected records "+reason, "values seen: %v", rejected)
	}
	expect(retried, "a retried request is logged with upstream_attempts 2", "no such line")
	tokenRefusals, reachedUpstream := 0, 0
	for _, e := range lines {
		if details, _ := e["response_code_details"].(string); strings.HasPrefix(details, "jwt_authn_access_denied") {
			tokenRefusals++
			if e["upstream_host"] != nil {
				reachedUpstream++
			}
		}
	}
	expect(tokenRefusals >= 8 && reachedUpstream == 0, "token refusals are logged as jwt_authn_access_denied and never reached a backend",
		"%d refusals, %d with an upstream host", tokenRefusals, reachedUpstream)
	expect(marked != nil && marked["http_path"] == "/api/v1/echo" && marked["upstream_cluster"] == "core_platform" &&
		marked["http_status"] == float64(200),
		"a request is logged with its request_id, path, cluster and status", "line: %v", marked)
	expect(!strings.Contains(raw.String(), "edge-secret-123"), "query strings are never logged (they can hold tokens)",
		"the secret query value appears in the log")
	for flag, meaning := range map[string]string{"UT": "upstream timeout", "UO": "circuit breaker overflow", "NR": "no route", "RL": "rate limited"} {
		expect(flags[flag], fmt.Sprintf("response_flags records %s (%s)", flag, meaning), "flags seen: %v", flags)
	}
}
