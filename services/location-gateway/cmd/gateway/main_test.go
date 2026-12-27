package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/rsa"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"fmt"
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
	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/metadata"
	"google.golang.org/protobuf/types/known/timestamppb"

	dispatchv1 "github.com/yashkr2005/uber-platform/services/location-gateway/gen/dispatch/v1"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity/identitytest"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging/logtest"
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
	GRPC  string `json:"grpc_addr"`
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

// network is everybody around the gateway, each with a certificate, as in the stack:
// core-platform, Redis and Kafka let only the gateway in, and it only Envoy and
// core-platform.
type network struct {
	*identitytest.Authority
	dir string // the gateway's own files
}

func newNetwork(t *testing.T) *network {
	a := identitytest.NewAuthority(t)
	return &network{Authority: a, dir: a.Dir("location-gateway")}
}

func (n *network) redis(t *testing.T) *miniredis.Miniredis {
	t.Helper()
	r, err := miniredis.RunTLS(n.Identity("redis").Server("location-gateway"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(r.Close)
	r.RequireUserAuth("gateway", serviceToken)
	return r
}

func (n *network) as(name string) *tls.Config { return n.Identity(name).Client() }

func TestStartsAndStopsCleanly(t *testing.T) {
	var out syncBuffer
	dir := newNetwork(t).dir
	ctx, sigterm := context.WithCancel(context.Background())
	exit := make(chan int, 1)
	go func() {
		exit <- run(ctx, func(key string) string {
			return map[string]string{"WS_PORT": "0", "ADMIN_PORT": "0", "GRPC_PORT": "0", "DRAIN_DELAY": "0s", "POD_NAME": "gw-test",
				"GATEWAY_GRPC_TOKEN": serviceToken, "REDIS_PASSWORD": serviceToken, "TLS_DIR": dir,
				"JWKS_URL":      "https://127.0.0.1:1/jwks", // nothing listens there: no keys, not ready
				"REDIS_ADDR":    "127.0.0.1:1",              // nor here: Redis being down must not stop the gateway
				"KAFKA_BROKERS": "127.0.0.1:1",              // nor Kafka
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

const serviceToken = "0123456789abcdef0123456789abcdef"

// tokens stands in for core-platform: it returns the URL of a key set and a
// function that signs access tokens with that key.
func (n *network) tokens(t *testing.T) (jwksURL string, sign func(userID, role string) string) {
	t.Helper()
	key, _ := rsa.GenerateKey(rand.Reader, 2048)
	jwks := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]string{{
			"kty": "RSA", "kid": "k1", "use": "sig", "alg": "RS256",
			"n": base64.RawURLEncoding.EncodeToString(key.N.Bytes()),
			"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(key.E)).Bytes()),
		}}})
	}))
	// Not StartTLS: it shows a certificate of its own to whoever calls an IP address.
	jwks.Listener = tls.NewListener(jwks.Listener, n.Identity("core-platform").Server("location-gateway"))
	jwks.Start()
	t.Cleanup(jwks.Close)
	return strings.Replace(jwks.URL, "http://", "https://", 1), func(userID, role string) string {
		token := jwt.NewWithClaims(jwt.SigningMethodRS256, jwt.MapClaims{"iss": "uber-platform", "aud": []string{"uber-apps"},
			"sub": userID, "role": role, "city_id": "BLR",
			"iat": time.Now().Unix(), "exp": time.Now().Add(15 * time.Minute).Unix()})
		token.Header["kid"] = "k1"
		signed, _ := token.SignedString(key)
		return signed
	}
}

// The whole gateway, wired as in production: a certificate for everybody, real
// RS256 token, real key set over HTTPS, a socket through /ws/connect, its entry and the driver's
// position in Redis, then SIGTERM (which deletes the entry).
func TestEndToEndSocketWithARealTokenAndAGracefulStop(t *testing.T) {
	net := newNetwork(t)
	jwksURL, sign := net.tokens(t)
	signed := sign("0193f4b2-7c1e-7d3a-9f00-4b5e6a7c8d9e", "DRIVER")

	redis := net.redis(t)
	broker, err := kfake.NewCluster(kfake.NumBrokers(1), kfake.TLS(net.Identity("kafka").Server("location-gateway")), kfake.SeedTopics(12, "driver.location"))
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
			return map[string]string{"WS_PORT": "0", "ADMIN_PORT": "0", "GRPC_PORT": "0", "DRAIN_DELAY": "0s", "JWKS_URL": jwksURL,
				"GATEWAY_GRPC_TOKEN": serviceToken, "REDIS_PASSWORD": serviceToken, "TLS_DIR": net.dir,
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

	goOnline(redis, "0193f4b2-7c1e-7d3a-9f00-4b5e6a7c8d9e")
	d := ws.Dialer{TLSConfig: net.as("envoy"), Header: ws.HandshakeHeaderHTTP(http.Header{"Authorization": {"Bearer " + signed}})}
	conn, br, _, err := d.Dial(context.Background(), "wss://"+local(started.WS)+"/ws/connect")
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
	goOnline(redis, driver)
	for deadline := time.Now().Add(3 * time.Second); redis.TTL(entryKey) <= 2*time.Second; time.Sleep(50 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("entry not renewed (TTL %v): the renewal loop is not running", redis.TTL(entryKey))
		}
	}

	// Prometheus' view of the above, on the admin port only.
	envoy := &http.Client{Transport: &http.Transport{TLSClientConfig: net.as("envoy")}}
	if resp, err := envoy.Get("https://" + local(started.WS) + "/metrics"); err != nil || resp.StatusCode != 404 {
		t.Fatalf("/metrics on the public port: %v %v, want 404", resp, err)
	}
	const sent = `gateway_kafka_positions_total{result="sent"} 1`
	for deadline := time.Now().Add(5 * time.Second); !strings.Contains(bodyOf(t, started.Admin, "/metrics"), sent) && time.Now().Before(deadline); {
		time.Sleep(50 * time.Millisecond) // Kafka gets positions a moment after the app got its ack
	}
	body := bodyOf(t, started.Admin, "/metrics")
	wantMetrics(t, body, "gateway_ws_connections 1", "gateway_ws_connections_max 20000", "gateway_signing_keys_loaded 1",
		"gateway_kafka_waiting 0", "gateway_kafka_behind_seconds 0", sent,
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
	_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second)) // the overlap is 5 s
	sigterm()
	if f, err := ws.ReadFrame(r); err != nil || string(f.Payload) != `{"type":"reconnect","in_ms":1}` {
		t.Fatalf("on SIGTERM: %q %v, want the turn to reconnect", f.Payload, err)
	}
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
	reader, err := kgo.NewClient(kgo.SeedBrokers(broker.ListenAddrs()...), kgo.DialTLSConfig(net.as("location-gateway")), kgo.ConsumeTopics("driver.location"),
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

// goOnline does what core-platform does when a driver goes online.
func goOnline(redis *miniredis.Miniredis, driver string) {
	_ = redis.Set("driver:online:{BLR}:"+driver, "MINI")
}

// gateway is one running pod.
type gateway struct {
	startedLine
	net  *network
	out  *syncBuffer
	grpc dispatchv1.LocationGatewayServiceClient
}

func (n *network) startGateway(t *testing.T, name, jwksURL, redisAddr string) *gateway {
	t.Helper()
	g := &gateway{net: n, out: &syncBuffer{}}
	ctx, sigterm := context.WithCancel(context.Background())
	exit := make(chan int, 1)
	go func() {
		exit <- run(ctx, func(k string) string {
			return map[string]string{"POD_NAME": name, "WS_PORT": "0", "ADMIN_PORT": "0", "GRPC_PORT": "0", "DRAIN_DELAY": "0s",
				"SHUTDOWN_TIMEOUT": "10s", "WS_MAX_CONNECTIONS": "1000", "JWKS_URL": jwksURL, "REDIS_ADDR": redisAddr, "KAFKA_BROKERS": "127.0.0.1:1",
				"GRPC_ADVERTISE_ADDR": name + ":9090", "GATEWAY_GRPC_TOKEN": serviceToken, "REDIS_PASSWORD": serviceToken, "TLS_DIR": n.dir}[k]
		}, g.out)
	}()
	t.Cleanup(func() { sigterm(); <-exit })
	g.startedLine = waitForStart(t, g.out)
	for deadline := time.Now().Add(5 * time.Second); statusOf(t, g.Admin, "/readyz") != 200; time.Sleep(20 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("%s is never ready", name)
		}
	}
	conn, err := grpc.NewClient(local(g.GRPC), grpc.WithTransportCredentials(credentials.NewTLS(n.as("core-platform"))))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	g.grpc = dispatchv1.NewLocationGatewayServiceClient(conn)
	return g
}

// app is one phone.
type app struct {
	t    *testing.T
	conn io.ReadWriteCloser
	r    io.Reader
}

func (g *gateway) connect(t *testing.T, token string) *app {
	t.Helper()
	conn, br, _, err := ws.Dialer{TLSConfig: g.net.as("envoy"), Header: ws.HandshakeHeaderHTTP(http.Header{"Authorization": {"Bearer " + token}})}.
		Dial(context.Background(), "wss://"+local(g.WS)+"/ws/connect")
	if err != nil {
		t.Fatalf("socket: %v", err)
	}
	t.Cleanup(func() { conn.Close() })
	_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
	a := &app{t: t, conn: conn, r: conn}
	if br != nil {
		a.r = io.MultiReader(br, conn)
	}
	a.say(`{"type":"hello"}`) // answered once the registry knows the socket
	a.hear("UNKNOWN_TYPE")
	return a
}

func (a *app) say(text string) { _ = wsutil.WriteClientText(a.conn, []byte(text)) }

// hear returns the next message, which must contain want.
func (a *app) hear(want string) string {
	a.t.Helper()
	f, err := ws.ReadFrame(a.r)
	if err != nil || !strings.Contains(string(f.Payload), want) {
		a.t.Fatalf("got %v %q %v, want %s", f.Header.OpCode, f.Payload, err, want)
	}
	return string(f.Payload)
}

// Whoever is inside the network and has no certificate, or one with another name, gets
// neither to the sockets nor to core-platform's calls, whatever token they bring.
func TestOnlyEnvoyAndCorePlatformMayTalkToTheGateway(t *testing.T) {
	net := newNetwork(t)
	jwksURL, sign := net.tokens(t)
	pod := net.startGateway(t, "gw-1", jwksURL, net.redis(t).Addr())
	signed := sign("0193f4b2-7c1e-7d3a-9f00-4b5e6a7c8d9e", "DRIVER")
	nobody := &tls.Config{RootCAs: net.as("envoy").RootCAs}
	stranger := newNetwork(t).as("envoy") // the right name, from another authority
	stranger.RootCAs = nobody.RootCAs

	socket := func(as *tls.Config) error {
		conn, _, _, err := ws.Dialer{TLSConfig: as, Header: ws.HandshakeHeaderHTTP(http.Header{"Authorization": {"Bearer " + signed}})}.
			Dial(context.Background(), "wss://"+local(pod.WS)+"/ws/connect")
		if err == nil {
			conn.Close()
		}
		return err
	}
	call := func(as *tls.Config) error {
		conn, err := grpc.NewClient(local(pod.GRPC), grpc.WithTransportCredentials(credentials.NewTLS(as)))
		if err != nil {
			return err
		}
		defer conn.Close()
		ctx, cancel := context.WithTimeout(metadata.AppendToOutgoingContext(context.Background(), "authorization", "Bearer "+serviceToken), 5*time.Second)
		defer cancel()
		_, err = dispatchv1.NewLocationGatewayServiceClient(conn).EndSession(ctx, &dispatchv1.EndSessionRequest{UserId: "0193f4b2-7c1e-7d3a-9f00-4b5e6a7c8d9e", Generation: 1})
		return err
	}
	if err := socket(net.as("envoy")); err != nil {
		t.Fatalf("Envoy: %v", err)
	}
	if err := call(net.as("core-platform")); err != nil {
		t.Fatalf("core-platform: %v", err)
	}
	for who, as := range map[string]*tls.Config{"no certificate": nobody, "another authority": stranger,
		"another service of ours": net.as("redis")} {
		if socket(as) == nil {
			t.Errorf("%s: got a socket", who)
		}
		if call(as) == nil {
			t.Errorf("%s: could call", who)
		}
	}
	if socket(net.as("core-platform")) == nil || call(net.as("envoy")) == nil {
		t.Error("each port is for one caller only")
	}
	if conn, _, _, err := (ws.Dialer{}).Dial(context.Background(), "ws://"+local(pod.WS)+"/ws/connect"); err == nil {
		conn.Close()
		t.Error("a socket without encryption")
	}
}

// And the other way round: a Redis or a core-platform that is not ours gets no password
// and cannot give us keys.
func TestTheGatewayTalksOnlyToOurOwn(t *testing.T) {
	net := newNetwork(t)
	impostor := newNetwork(t)
	jwksURL, _ := impostor.tokens(t)
	redis := impostor.redis(t)
	out := &syncBuffer{}
	ctx, sigterm := context.WithCancel(context.Background())
	exit := make(chan int, 1)
	go func() {
		exit <- run(ctx, func(k string) string {
			return map[string]string{"WS_PORT": "0", "ADMIN_PORT": "0", "GRPC_PORT": "0", "DRAIN_DELAY": "0s", "JWKS_URL": jwksURL, "TLS_DIR": net.dir,
				"REDIS_ADDR": redis.Addr(), "REDIS_PASSWORD": serviceToken, "KAFKA_BROKERS": "127.0.0.1:1", "GATEWAY_GRPC_TOKEN": serviceToken}[k]
		}, out)
	}()
	defer func() { sigterm(); <-exit }()
	started := waitForStart(t, out)
	for deadline := time.Now().Add(5 * time.Second); !strings.Contains(out.String(), "certificate signed by unknown authority"); time.Sleep(20 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("not refused: %s", out.String())
		}
	}
	if got := statusOf(t, started.Admin, "/readyz"); got != 503 {
		t.Fatalf("ready (%d) with keys of a stranger", got)
	}
	if n := redis.TotalConnectionCount(); n != 0 && redis.CommandCount() != 0 {
		t.Fatalf("%d commands reached a Redis that is not ours", redis.CommandCount())
	}
}

func TestWithoutACertificateItDoesNotStart(t *testing.T) {
	var out syncBuffer
	code := run(context.Background(), func(k string) string {
		return map[string]string{"GATEWAY_GRPC_TOKEN": serviceToken, "REDIS_PASSWORD": serviceToken, "TLS_DIR": t.TempDir()}[k]
	}, &out)
	if code != 2 || !strings.Contains(out.String(), "no_certificate") {
		t.Fatalf("exit code %d: %s", code, out.String())
	}
}

func TestTheHealthcheckSeesWhetherItIsReady(t *testing.T) {
	status := http.StatusOK
	admin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/readyz" {
			w.WriteHeader(status)
		}
	}))
	port := func(string) string { return admin.URL[strings.LastIndex(admin.URL, ":")+1:] }
	if code := healthcheck(port); code != 0 {
		t.Errorf("ready: %d", code)
	}
	status = http.StatusServiceUnavailable
	if code := healthcheck(port); code != 1 {
		t.Errorf("not ready: %d", code)
	}
	admin.Close()
	if code := healthcheck(port); code != 1 {
		t.Errorf("gone: %d", code)
	}
}

// A trip on two pods: core-platform offers it to the driver on pod 1 and tells
// the rider on pod 2, who then follows the driver until the trip ends.
func TestATripAcrossTwoPods(t *testing.T) {
	const (
		driver = "0193f4b2-7c1e-7d3a-9f00-4b5e6a7c8d9e"
		rider  = "0193f4b2-7c1e-7d3a-9f00-000000000001"
		trip   = "0193f4b2-7c1e-7d3a-9f00-0000000000aa"
		event  = "0193f4b2-7c1e-7d3a-9f00-0000000000bb"
	)
	net := newNetwork(t)
	jwksURL, sign := net.tokens(t)
	redis := net.redis(t)
	pod1, pod2 := net.startGateway(t, "gw-1", jwksURL, redis.Addr()), net.startGateway(t, "gw-2", jwksURL, redis.Addr())
	driverApp, riderApp := pod1.connect(t, sign(driver, "DRIVER")), pod2.connect(t, sign(rider, "RIDER"))
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	ctx = metadata.AppendToOutgoingContext(ctx, "authorization", "Bearer "+serviceToken)

	offer := &dispatchv1.PushRideOfferRequest{OfferId: event, TripId: trip, DriverId: driver, PickupLat: 12.97, PickupLng: 77.59,
		DropLat: 13.19, DropLng: 77.7, EstimatedFareMinorUnits: 24500, Currency: "INR", ExpiresAt: timestamppb.New(time.Now().Add(15 * time.Second))}
	if resp, err := pod2.grpc.PushRideOffer(ctx, offer); err != nil || resp.GetStatus() != dispatchv1.DeliveryStatus_DELIVERY_STATUS_OFFLINE {
		t.Fatalf("the pod without the driver: %v %v", resp, err)
	}
	if resp, err := pod1.grpc.PushRideOffer(ctx, offer); err != nil || resp.GetStatus() != dispatchv1.DeliveryStatus_DELIVERY_STATUS_DELIVERED {
		t.Fatalf("offer: %v %v", resp, err)
	}
	driverApp.hear(`"type":"ride_offer"`)
	if resp, err := pod2.grpc.PushTripEvent(ctx, &dispatchv1.PushTripEventRequest{EventId: event, TripId: trip, TargetUserId: rider,
		Event: &dispatchv1.PushTripEventRequest_DriverAssigned{DriverAssigned: &dispatchv1.DriverAssigned{DriverId: driver, RidePin: "4821"}}}); err != nil ||
		resp.GetStatus() != dispatchv1.DeliveryStatus_DELIVERY_STATUS_DELIVERED {
		t.Fatalf("event: %v %v", resp, err)
	}
	riderApp.hear(`"ride_pin":"4821"`)
	goOnline(redis, driver)

	ping := func(seq int) {
		driverApp.say(fmt.Sprintf(`{"type":"location","seq":%d,"lat":12.97,"lng":77.59}`, seq))
		driverApp.hear(fmt.Sprintf(`{"type":"ack","seq":%d}`, seq))
	}
	sync := &dispatchv1.SyncTripTrackingRequest{TripId: trip, DriverId: driver, RiderId: rider, Active: true}
	if resp, err := pod2.grpc.SyncTripTracking(ctx, sync); err != nil || !resp.GetAcknowledged() { // not the driver's pod
		t.Fatalf("start: %v %v", resp, err)
	}
	ping(1)
	riderApp.hear(`{"type":"driver_location","trip_id":"` + trip + `","lat":12.97,"lng":77.59,`)

	sync.Active = false
	if resp, err := pod2.grpc.SyncTripTracking(ctx, sync); err != nil || !resp.GetAcknowledged() {
		t.Fatalf("stop: %v %v", resp, err)
	}
	ping(2)
	time.Sleep(300 * time.Millisecond) // longer than a position takes to the rider
	riderApp.say(`{"type":"hello","seq":9}`)
	riderApp.hear(`"seq":9`) // the next message is this answer, not a position

	wantMetrics(t, bodyOf(t, pod1.Admin, "/metrics"), `gateway_tracking_positions_total{result="other_pod"} 1`,
		`gateway_grpc_calls_total{method="PushRideOffer",result="DELIVERED"} 1`)
	wantMetrics(t, bodyOf(t, pod2.Admin, "/metrics"), `gateway_grpc_calls_total{method="SyncTripTracking",result="OK"} 2`)
	for _, g := range []*gateway{pod1, pod2} {
		for _, secret := range []string{"4821", "12.97", serviceToken} {
			if logs := logtest.WithoutTimes(g.out.String()); strings.Contains(logs, secret) {
				t.Fatalf("%q reached the logs: %s", secret, logs)
			}
		}
	}
}
