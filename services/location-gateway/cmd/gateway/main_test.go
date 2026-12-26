package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"io"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/alicebob/miniredis/v2"
	"github.com/gobwas/ws"
	"github.com/gobwas/ws/wsutil"
	"github.com/golang-jwt/jwt/v5"
	"github.com/twmb/franz-go/pkg/kfake"
	"github.com/twmb/franz-go/pkg/kgo"
)

type syncBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *syncBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *syncBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

type startedLine struct {
	WS    string `json:"ws_addr"`
	Admin string `json:"admin_addr"`
}

// waitForStart reads the addresses from the gateway_started log line.
func waitForStart(t *testing.T, out *syncBuffer) startedLine {
	t.Helper()
	var started startedLine
	for deadline := time.Now().Add(5 * time.Second); started.Admin == ""; time.Sleep(10 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("never started: %s", out.String())
		}
		for _, line := range strings.Split(out.String(), "\n") {
			if strings.Contains(line, `"gateway_started"`) {
				_ = json.Unmarshal([]byte(line), &started)
			}
		}
	}
	return started
}

// local turns a listen address (":41234", "[::]:41234") into one to dial.
func local(addr string) string { return "127.0.0.1" + addr[strings.LastIndex(addr, ":"):] }

func statusOf(t *testing.T, addr, path string) int {
	t.Helper()
	resp, err := http.Get("http://" + local(addr) + path)
	if err != nil {
		return 0
	}
	resp.Body.Close()
	return resp.StatusCode
}

func bodyOf(t *testing.T, addr, path string) string {
	t.Helper()
	resp, err := http.Get("http://" + local(addr) + path)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return string(b)
}

func wantMetrics(t *testing.T, body string, lines ...string) {
	t.Helper()
	for _, line := range lines {
		if !strings.Contains(body, "\n"+line+"\n") {
			t.Errorf("/metrics has no line %q", line)
		}
	}
}

func TestABadConfigExitsWith2AndSaysWhyInJSON(t *testing.T) {
	var out syncBuffer
	code := run(context.Background(), func(key string) string {
		return map[string]string{"WS_PORT": "80800", "LOG_LEVEL": "loud"}[key]
	}, &out)

	if code != 2 {
		t.Fatalf("exit code %d, want 2", code)
	}
	var line map[string]any
	if err := json.Unmarshal([]byte(strings.TrimSpace(out.String())), &line); err != nil {
		t.Fatalf("not one JSON line: %q", out.String())
	}
	msg, _ := line["error"].(map[string]any)["message"].(string)
	if line["message"] != "config_invalid" || !strings.Contains(msg, "WS_PORT") || !strings.Contains(msg, "LOG_LEVEL") {
		t.Fatalf("line: %v", line)
	}
}

func TestStartsAndStopsCleanly(t *testing.T) {
	var out syncBuffer
	ctx, sigterm := context.WithCancel(context.Background())
	exit := make(chan int, 1)
	go func() {
		exit <- run(ctx, func(key string) string {
			return map[string]string{"WS_PORT": "0", "ADMIN_PORT": "0", "DRAIN_DELAY": "0s", "POD_NAME": "gw-test",
				"JWKS_URL":      "http://127.0.0.1:1/jwks", // nothing listens there: no keys, not ready
				"REDIS_ADDR":    "127.0.0.1:1",             // nor here: Redis being down must not stop the gateway
				"KAFKA_BROKERS": "127.0.0.1:1",             // nor Kafka
			}[key]
		}, &out)
	}()

	admin := waitForStart(t, &out).Admin
	// Alive, but out of the load balancer: without signing keys nobody could log in.
	if got := statusOf(t, admin, "/healthz"); got != 200 {
		t.Fatalf("healthz %d", got)
	}
	if got := statusOf(t, admin, "/readyz"); got != 503 {
		t.Fatalf("readyz %d without signing keys, want 503", got)
	}
	wantMetrics(t, bodyOf(t, admin, "/metrics"), "gateway_signing_keys_loaded 0")
	sigterm()
	select {
	case code := <-exit:
		if code != 0 {
			t.Fatalf("exit code %d: %s", code, out.String())
		}
	case <-time.After(5 * time.Second):
		t.Fatal("did not stop")
	}
	if !strings.Contains(out.String(), `"node":{"name":"gw-test"}`) {
		t.Fatalf("POD_NAME not in the logs: %s", out.String())
	}
}

// The whole gateway, wired as in production: real RS256 token, real key
// set over HTTP, a socket through /ws/connect, its entry and the driver's
// position in Redis, then SIGTERM (which deletes the entry).
func TestEndToEndSocketWithARealTokenAndAGracefulStop(t *testing.T) {
	key, _ := rsa.GenerateKey(rand.Reader, 2048)
	jwks := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]string{{
			"kty": "RSA", "kid": "k1", "use": "sig", "alg": "RS256",
			"n": base64.RawURLEncoding.EncodeToString(key.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(key.E)).Bytes()),
		}}})
	}))
	defer jwks.Close()
	token := jwt.NewWithClaims(jwt.SigningMethodRS256, jwt.MapClaims{"iss": "uber-platform", "aud": []string{"uber-apps"},
		"sub": "0193f4b2-7c1e-7d3a-9f00-4b5e6a7c8d9e", "role": "DRIVER", "city_id": "BLR",
		"iat": time.Now().Unix(), "exp": time.Now().Add(15 * time.Minute).Unix()})
	token.Header["kid"] = "k1"
	signed, _ := token.SignedString(key)

	redis := miniredis.RunT(t)
	broker, err := kfake.NewCluster(kfake.NumBrokers(1), kfake.SeedTopics(12, "driver.location"))
	if err != nil {
		t.Fatal(err)
	}
	defer broker.Close()
	const entryKey = "ws:conn:{0193f4b2-7c1e-7d3a-9f00-4b5e6a7c8d9e}"

	var out syncBuffer
	ctx, sigterm := context.WithCancel(context.Background())
	exit := make(chan int, 1)
	go func() {
		exit <- run(ctx, func(k string) string {
			return map[string]string{"WS_PORT": "0", "ADMIN_PORT": "0", "DRAIN_DELAY": "0s", "JWKS_URL": jwks.URL,
				"REDIS_ADDR": redis.Addr(), "KAFKA_BROKERS": strings.Join(broker.ListenAddrs(), ","),
				"GRPC_ADVERTISE_ADDR": "10.0.4.18:9090", "WS_REGISTRY_TTL": "3s"}[k]
		}, &out)
	}()
	started := waitForStart(t, &out)
	for deadline := time.Now().Add(5 * time.Second); statusOf(t, started.Admin, "/readyz") != 200; time.Sleep(20 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("never ready although the key set is served")
		}
	}

	d := ws.Dialer{Header: ws.HandshakeHeaderHTTP(http.Header{"Authorization": {"Bearer " + signed}})}
	conn, br, _, err := d.Dial(context.Background(), "ws://"+local(started.WS)+"/ws/connect")
	if err != nil {
		t.Fatalf("socket: %v", err)
	}
	defer conn.Close()
	r := io.Reader(conn)
	if br != nil {
		r = io.MultiReader(br, conn)
	}
	_ = wsutil.WriteClientText(conn, []byte(`{"type":"location","seq":1,"lat":12.97,"lng":77.59}`))
	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	if f, err := ws.ReadFrame(r); err != nil || !strings.Contains(string(f.Payload), `"ack"`) {
		t.Fatalf("ack: %q %v", f.Payload, err)
	}
	// Acknowledged means stored: the position, and the driver in its hexagon.
	const driver = "0193f4b2-7c1e-7d3a-9f00-4b5e6a7c8d9e"
	cell := redis.HGet("driver:loc:{BLR}:"+driver, "h3")
	if in, err := redis.ZMembers("h3:drivers:{BLR}:" + cell); err != nil || len(in) != 1 || in[0] != driver {
		t.Fatalf("drivers in cell %q: %v %v", cell, in, err)
	}
	wantMetrics(t, bodyOf(t, started.Admin, "/metrics"), "gateway_location_store_seconds_count 1")
	if got, _ := redis.Get(entryKey); !strings.HasPrefix(got, "10.0.4.18:9090 ") {
		t.Fatalf("Redis entry %q, want this pod's advertised address", got)
	}
	if ttl := redis.TTL(entryKey); ttl <= 0 || ttl > 3*time.Second {
		t.Fatalf("entry TTL %v, want WS_REGISTRY_TTL (3s) at most", ttl)
	}
	// The renewal loop runs (every second here): the entry's TTL starts again.
	redis.FastForward(2500 * time.Millisecond)
	for deadline := time.Now().Add(3 * time.Second); redis.TTL(entryKey) <= 2*time.Second; time.Sleep(50 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("entry not renewed (TTL %v): the renewal loop is not running", redis.TTL(entryKey))
		}
	}

	// Prometheus' view of the above, on the admin port only.
	if got := statusOf(t, started.WS, "/metrics"); got != 404 {
		t.Fatalf("/metrics on the public port: %d, want 404", got)
	}
	body := bodyOf(t, started.Admin, "/metrics")
	wantMetrics(t, body, "gateway_ws_connections 1", "gateway_ws_connections_max 20000", "gateway_signing_keys_loaded 1",
		"gateway_kafka_waiting 0", "gateway_kafka_behind_seconds 0", `gateway_kafka_positions_total{result="sent"} 1`,
		`gateway_kafka_positions_total{result="dropped"} 0`,
		`gateway_ws_handshakes_total{result="accepted"} 1`, `gateway_ws_messages_total{result="ack"} 1`)
	if strings.Contains(body, "0193f4b2") {
		t.Fatal("a user ID is in the metrics")
	}
	// Redis fails: the registry's errors are counted (the renewal runs every second).
	redis.SetError("LOADING")
	for deadline := time.Now().Add(4 * time.Second); strings.Contains(bodyOf(t, started.Admin, "/metrics"),
		`gateway_registry_errors_total{operation="renew"} 0`); time.Sleep(50 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("a failing Redis is not counted")
		}
	}
	redis.SetError("")

	// One more position in the very last moment: it must reach Kafka too.
	_ = wsutil.WriteClientText(conn, []byte(`{"type":"location","seq":2,"lat":12.97,"lng":77.59}`))
	if f, err := ws.ReadFrame(r); err != nil || !strings.Contains(string(f.Payload), `"ack"`) {
		t.Fatalf("ack: %q %v", f.Payload, err)
	}
	sigterm()
	f, err := ws.ReadFrame(r)
	if code, _ := ws.ParseCloseFrameData(f.Payload); err != nil || f.Header.OpCode != ws.OpClose || code != ws.StatusGoingAway {
		t.Fatalf("expected close 1001 on SIGTERM, got %v %d %v", f.Header.OpCode, code, err)
	}
	_ = ws.WriteFrame(conn, ws.MaskFrame(ws.NewCloseFrame(ws.NewCloseFrameBody(ws.StatusGoingAway, ""))))
	select {
	case code := <-exit:
		if code != 0 {
			t.Fatalf("exit code %d: %s", code, out.String())
		}
	case <-time.After(5 * time.Second):
		t.Fatal("did not stop")
	}
	if redis.Exists(entryKey) {
		t.Fatal("the entry outlived the gateway: dispatch would send offers to a stopped pod")
	}
	if !strings.Contains(out.String(), `"message":"kafka_producer_stopped"`) || !strings.Contains(out.String(), `"positions_lost":0`) {
		t.Fatalf("the gateway did not wait for the last positions: %s", out.String())
	}
	reader, err := kgo.NewClient(kgo.SeedBrokers(broker.ListenAddrs()...), kgo.ConsumeTopics("driver.location"),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()))
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	readCtx, cancelRead := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancelRead()
	for n := 0; n < 2; {
		records := reader.PollFetches(readCtx).Records()
		if len(records) == 0 {
			t.Fatalf("%d positions in Kafka after the stop, want 2: %s", n, out.String())
		}
		for _, rec := range records {
			n++
			if string(rec.Key) != driver || !strings.Contains(string(rec.Value), `"h3":"`+cell+`"`) {
				t.Fatalf("record %s: %s", rec.Key, rec.Value)
			}
		}
	}
	if strings.Contains(out.String(), signed) {
		t.Fatal("the token reached the logs")
	}
}
