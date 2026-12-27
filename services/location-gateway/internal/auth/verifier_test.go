package auth

import (
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

const userID = "0193f4b2-7c1e-7d3a-9f00-4b5e6a7c8d9e"

var (
	keyOnce sync.Once
	key1    *rsa.PrivateKey
	key2    *rsa.PrivateKey
)

func keys(t *testing.T) (*rsa.PrivateKey, *rsa.PrivateKey) {
	t.Helper()
	keyOnce.Do(func() {
		key1, _ = rsa.GenerateKey(rand.Reader, 2048)
		key2, _ = rsa.GenerateKey(rand.Reader, 2048)
	})
	return key1, key2
}

func jwkOf(kid string, pub *rsa.PublicKey) map[string]string {
	return map[string]string{"kty": "RSA", "kid": kid, "use": "sig", "alg": "RS256",
		"n": base64.RawURLEncoding.EncodeToString(pub.N.Bytes()),
		"e": base64.RawURLEncoding.EncodeToString(big.NewInt(int64(pub.E)).Bytes())}
}

// keyServer serves a key set that tests can swap, break or slow down.
type keyServer struct {
	*httptest.Server
	mu    sync.Mutex
	body  []byte
	code  int
	delay time.Duration
	hits  atomic.Int64
}

func newKeyServer(t *testing.T, jwks ...map[string]string) *keyServer {
	ks := &keyServer{code: 200}
	ks.set(jwks...)
	ks.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ks.hits.Add(1)
		ks.mu.Lock()
		body, code, delay := ks.body, ks.code, ks.delay
		ks.mu.Unlock()
		select {
		case <-time.After(delay):
		case <-r.Context().Done():
			return
		}
		w.WriteHeader(code)
		_, _ = w.Write(body)
	}))
	t.Cleanup(ks.Close)
	return ks
}

func (ks *keyServer) set(jwks ...map[string]string) {
	b, _ := json.Marshal(map[string]any{"keys": jwks})
	ks.mu.Lock()
	ks.body = b
	ks.mu.Unlock()
}

func (ks *keyServer) fail(code int) { ks.mu.Lock(); ks.code = code; ks.mu.Unlock() }
func (ks *keyServer) slow(d time.Duration) {
	ks.mu.Lock()
	ks.delay = d
	ks.mu.Unlock()
}

func newVerifier(t *testing.T, ks *keyServer, gap time.Duration) *Verifier {
	t.Helper()
	v := NewVerifier(Config{JWKSURL: ks.URL, Issuer: "uber-platform", Audience: "uber-apps",
		RefreshEvery: time.Hour, MinFetchGap: gap}, slog.New(slog.NewTextHandler(io.Discard, nil)))
	if err := v.Refresh(context.Background()); err != nil {
		t.Fatalf("first fetch: %v", err)
	}
	return v
}

type claimsEdit func(jwt.MapClaims)

func sign(t *testing.T, key *rsa.PrivateKey, kid string, edits ...claimsEdit) string {
	t.Helper()
	now := time.Now()
	claims := jwt.MapClaims{"iss": "uber-platform", "aud": []string{"uber-apps"}, "sub": userID,
		"role": "DRIVER", "city_id": "BLR", "iat": now.Unix(), "exp": now.Add(15 * time.Minute).Unix()}
	for _, edit := range edits {
		edit(claims)
	}
	tok := jwt.NewWithClaims(jwt.SigningMethodRS256, claims)
	if kid != "" {
		tok.Header["kid"] = kid
	}
	s, err := tok.SignedString(key)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func TestAValidTokenGivesItsClaims(t *testing.T) {
	k1, _ := keys(t)
	v := newVerifier(t, newKeyServer(t, jwkOf("k1", &k1.PublicKey)), time.Minute)
	if !v.Ready() {
		t.Fatal("keys loaded but not ready")
	}
	c, err := v.Verify(context.Background(), sign(t, k1, "k1"))
	if err != nil {
		t.Fatal(err)
	}
	if c.UserID != userID || c.Role != "DRIVER" || c.CityID != "BLR" || time.Until(c.ExpiresAt) < 14*time.Minute {
		t.Fatalf("claims %+v", c)
	}
	if c.Generation != 0 {
		t.Fatalf("generation %d of a token that has none, want 0", c.Generation)
	}
	c, err = v.Verify(context.Background(), sign(t, k1, "k1", func(m jwt.MapClaims) { m["gen"] = 7 }))
	if err != nil || c.Generation != 7 {
		t.Fatalf("generation %d (%v), want 7", c.Generation, err)
	}
}

func TestEveryBadTokenIsRefused(t *testing.T) {
	k1, k2 := keys(t)
	v := newVerifier(t, newKeyServer(t, jwkOf("k1", &k1.PublicKey)), time.Hour)
	set := func(k string, val any) claimsEdit { return func(c jwt.MapClaims) { c[k] = val } }
	drop := func(k string) claimsEdit { return func(c jwt.MapClaims) { delete(c, k) } }
	past := time.Now().Add(-time.Hour).Unix()

	cases := map[string]string{
		"expired":                     sign(t, k1, "k1", set("exp", past)),
		"no expiry":                   sign(t, k1, "k1", drop("exp")),
		"issued in the future":        sign(t, k1, "k1", set("iat", time.Now().Add(time.Hour).Unix())),
		"not valid yet":               sign(t, k1, "k1", set("nbf", time.Now().Add(time.Hour).Unix())),
		"other issuer":                sign(t, k1, "k1", set("iss", "someone-else")),
		"other audience":              sign(t, k1, "k1", set("aud", []string{"admin-console"})),
		"no audience":                 sign(t, k1, "k1", drop("aud")),
		"subject is not a user ID":    sign(t, k1, "k1", set("sub", "admin")),
		"unknown role":                sign(t, k1, "k1", set("role", "SUPERUSER")),
		"no city":                     sign(t, k1, "k1", drop("city_id")),
		"city that is not a code":     sign(t, k1, "k1", set("city_id", "BLR}:x")),
		"signed by another key":       sign(t, k2, "k1"),
		"no key ID":                   sign(t, k1, ""),
		"unknown key ID":              sign(t, k1, "k9"),
		"not a token":                 "hello",
		"longer than 4 KB":            sign(t, k1, "k1", set("pad", strings.Repeat("x", 5000))),
		"alg none":                    unsigned(t),
		"HS256 keyed with public key": hs256WithPublicKey(t, &k1.PublicKey),
		// Right key, other RSA algorithm: refused like Envoy and core-platform do.
		"RS512 with the right key": signWith(t, jwt.SigningMethodRS512, k1),
		"PS256 with the right key": signWith(t, jwt.SigningMethodPS256, k1),
	}
	for name, token := range cases {
		if _, err := v.Verify(context.Background(), token); !errors.Is(err, ErrInvalidToken) {
			t.Errorf("%s: accepted (err=%v)", name, err)
		}
	}
}

func signWith(t *testing.T, method jwt.SigningMethod, key *rsa.PrivateKey) string {
	t.Helper()
	tok := jwt.NewWithClaims(method, jwt.MapClaims{"iss": "uber-platform", "aud": []string{"uber-apps"},
		"sub": userID, "role": "DRIVER", "city_id": "BLR", "iat": time.Now().Unix(), "exp": time.Now().Add(time.Hour).Unix()})
	tok.Header["kid"] = "k1"
	s, err := tok.SignedString(key)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

func unsigned(t *testing.T) string {
	tok := jwt.NewWithClaims(jwt.SigningMethodNone, jwt.MapClaims{"iss": "uber-platform", "aud": "uber-apps",
		"sub": userID, "role": "ADMIN", "city_id": "BLR", "exp": time.Now().Add(time.Hour).Unix()})
	tok.Header["kid"] = "k1"
	s, err := tok.SignedString(jwt.UnsafeAllowNoneSignatureType)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// The classic algorithm-confusion attack: sign with HMAC, using the
// public key (which anyone can download) as the HMAC secret.
func hs256WithPublicKey(t *testing.T, pub *rsa.PublicKey) string {
	der, _ := x509.MarshalPKIXPublicKey(pub)
	enc := base64.RawURLEncoding
	header := enc.EncodeToString([]byte(`{"alg":"HS256","typ":"JWT","kid":"k1"}`))
	payload, _ := json.Marshal(map[string]any{"iss": "uber-platform", "aud": "uber-apps", "sub": userID,
		"role": "ADMIN", "city_id": "BLR", "iat": time.Now().Unix(), "exp": time.Now().Add(time.Hour).Unix()})
	unsignedPart := header + "." + enc.EncodeToString(payload)
	mac := hmac.New(sha256.New, der)
	mac.Write([]byte(unsignedPart))
	return unsignedPart + "." + enc.EncodeToString(mac.Sum(nil))
}

func TestARotatedKeyIsPickedUpOnFirstUse(t *testing.T) {
	k1, k2 := keys(t)
	ks := newKeyServer(t, jwkOf("k1", &k1.PublicKey))
	v := newVerifier(t, ks, 0)
	v.cfg.MinFetchGap = time.Nanosecond // allow the refetch right away

	ks.set(jwkOf("k1", &k1.PublicKey), jwkOf("k2", &k2.PublicKey)) // core-platform adds a new key
	if _, err := v.Verify(context.Background(), sign(t, k2, "k2")); err != nil {
		t.Fatalf("token with the new key: %v", err)
	}
	ks.set(jwkOf("k2", &k2.PublicKey)) // the old key is retired
	_ = v.Refresh(context.Background())
	if _, err := v.Verify(context.Background(), sign(t, k1, "k1")); err == nil {
		t.Fatal("a retired key must stop working once the key set drops it")
	}
}

// Made-up key IDs must not turn into requests to core-platform.
func TestAFloodOfUnknownKeyIDsCausesAtMostOneFetch(t *testing.T) {
	k1, _ := keys(t)
	ks := newKeyServer(t, jwkOf("k1", &k1.PublicKey))
	v := newVerifier(t, ks, time.Minute)
	before := ks.hits.Load()

	var wg sync.WaitGroup
	for i := 0; i < 200; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			_, _ = v.Verify(context.Background(), sign(t, k1, "made-up-"+string(rune('a'+i%26))))
		}(i)
	}
	wg.Wait()
	if extra := ks.hits.Load() - before; extra > 0 {
		t.Fatalf("%d fetches for made-up key IDs within the minimum gap", extra)
	}
}

func TestAFailedFetchKeepsTheOldKeysAndIsNotRetriedAtOnce(t *testing.T) {
	k1, _ := keys(t)
	ks := newKeyServer(t, jwkOf("k1", &k1.PublicKey))
	v := newVerifier(t, ks, time.Nanosecond) // the next fetch is allowed right away
	ks.fail(http.StatusInternalServerError)
	if err := v.Refresh(context.Background()); err == nil {
		t.Fatal("a 500 must fail the refresh")
	}
	if _, err := v.Verify(context.Background(), sign(t, k1, "k1")); err != nil {
		t.Fatalf("old keys must keep working: %v", err)
	}

	// The failed attempt starts the gap too, or every request with an
	// unknown key ID would hit core-platform while it is failing.
	v.cfg.MinFetchGap = time.Minute // longer than the rest of this test, however busy the machine is
	unknown := sign(t, k1, "unknown")
	hits := ks.hits.Load()
	for i := 0; i < 50; i++ {
		_, _ = v.Verify(context.Background(), unknown)
	}
	if ks.hits.Load() != hits {
		t.Fatal("a failed fetch was retried within the gap")
	}
}

func TestUnusableKeySetsAreRefused(t *testing.T) {
	small, _ := rsa.GenerateKey(rand.Reader, 1024)
	k1, _ := keys(t)
	ec := map[string]string{"kty": "EC", "kid": "e1", "crv": "P-256"}
	enc := jwkOf("k1", &k1.PublicKey)
	enc["use"] = "enc"
	for name, body := range map[string][]byte{
		"not JSON":            []byte("<html>"),
		"1024-bit RSA key":    mustJSON(map[string]any{"keys": []any{jwkOf("s1", &small.PublicKey)}}),
		"EC key only":         mustJSON(map[string]any{"keys": []any{ec}}),
		"encryption key only": mustJSON(map[string]any{"keys": []any{enc}}),
		"larger than 64 KB":   []byte(`{"keys":[],"pad":"` + strings.Repeat("x", 70<<10) + `"}`),
	} {
		if _, err := parseKeySet(body); err == nil && name != "larger than 64 KB" {
			t.Errorf("%s: accepted", name)
		}
	}

	ks := newKeyServer(t, jwkOf("k1", &k1.PublicKey))
	ks.mu.Lock()
	ks.body = []byte(`{"keys":[],"pad":"` + strings.Repeat("x", 70<<10) + `"}`)
	ks.mu.Unlock()
	v := NewVerifier(Config{JWKSURL: ks.URL, Issuer: "uber-platform", Audience: "uber-apps"},
		slog.New(slog.NewTextHandler(io.Discard, nil)))
	if err := v.Refresh(context.Background()); err == nil || !strings.Contains(err.Error(), "larger than") {
		t.Fatalf("a 70 KB key set must be refused, got %v", err)
	}
	if v.Ready() {
		t.Fatal("not ready without keys")
	}
}

func mustJSON(v any) []byte { b, _ := json.Marshal(v); return b }

// A slow key server must not slow down tokens with a known key.
func TestVerifyNeverWaitsForAFetchInProgress(t *testing.T) {
	k1, _ := keys(t)
	ks := newKeyServer(t, jwkOf("k1", &k1.PublicKey))
	v := newVerifier(t, ks, 0)
	v.cfg.MinFetchGap = time.Nanosecond
	ks.slow(2 * time.Second)
	go func() { _ = v.Refresh(context.Background()) }() // holds the fetch lock for 2 s
	time.Sleep(50 * time.Millisecond)

	started := time.Now()
	if _, err := v.Verify(context.Background(), sign(t, k1, "k1")); err != nil {
		t.Fatal(err)
	}
	if _, err := v.Verify(context.Background(), sign(t, k1, "rotating")); err == nil {
		t.Fatal("unknown key accepted")
	}
	if took := time.Since(started); took > 500*time.Millisecond {
		t.Fatalf("Verify waited %s for the running fetch", took)
	}
}

// Fetches by others (tokens with unknown key IDs) keep making Run's own
// retries no-ops. While it has no keys, Run must still retry every
// MinFetchGap, not sleep RefreshEvery: the pod would stay not ready long
// after core-platform recovered.
func TestRunKeepsRetryingWhileOtherFetchesRun(t *testing.T) {
	k1, _ := keys(t)
	ks := newKeyServer(t, jwkOf("k1", &k1.PublicKey))
	ks.fail(http.StatusServiceUnavailable)
	v := NewVerifier(Config{JWKSURL: ks.URL, Issuer: "uber-platform", Audience: "uber-apps",
		MinFetchGap: 100 * time.Millisecond, RefreshEvery: time.Hour}, slog.New(slog.NewTextHandler(io.Discard, nil)))
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go v.Run(ctx)

	for end := time.Now().Add(600 * time.Millisecond); time.Now().Before(end); time.Sleep(5 * time.Millisecond) {
		_ = v.Refresh(ctx) // the flood: it fetches first whenever the gap allows
	}
	ks.fail(http.StatusOK) // core-platform is back; nobody else fetches now
	for deadline := time.Now().Add(time.Second); !v.Ready(); time.Sleep(20 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("not ready a second after the key server recovered: Run stopped retrying")
		}
	}
}

// core-platform was slow at the moment this pod started. With the usual gap of 30 s
// everybody was locked out for that long, and was told that their token was wrong.
func TestWithoutKeysItAsksEverySecondAndBlamesNoToken(t *testing.T) {
	k1, _ := keys(t)
	ks := newKeyServer(t, jwkOf("k1", &k1.PublicKey))
	ks.fail(http.StatusServiceUnavailable)
	v := NewVerifier(Config{JWKSURL: ks.URL, Issuer: "uber-platform", Audience: "uber-apps"}, slog.New(slog.NewTextHandler(io.Discard, nil)))
	good := sign(t, k1, "k1")
	if _, err := v.Verify(context.Background(), good); !errors.Is(err, ErrNoKeys) || errors.Is(err, ErrInvalidToken) {
		t.Fatalf("a good token before the keys are there: %v", err)
	}
	for i := 0; i < 50; i++ { // a crowd at the door asks core-platform once, not fifty times
		_, _ = v.Verify(context.Background(), good)
	}
	if n := ks.hits.Load(); n != 1 {
		t.Fatalf("%d fetches within the first moment", n)
	}
	ks.fail(http.StatusOK)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go v.Run(ctx)
	for deadline := time.Now().Add(5 * time.Second); !v.Ready(); time.Sleep(20 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("no keys five seconds after core-platform was back")
		}
	}
	if _, err := v.Verify(context.Background(), good); err != nil {
		t.Fatalf("with the keys: %v", err)
	}
	if _, err := v.Verify(context.Background(), sign(t, k1, "unknown")); !errors.Is(err, ErrInvalidToken) {
		t.Fatalf("an unknown key ID once the keys are there: %v", err)
	}
}

func TestRunRetriesUntilTheKeysLoad(t *testing.T) {
	k1, _ := keys(t)
	ks := newKeyServer(t, jwkOf("k1", &k1.PublicKey))
	ks.fail(http.StatusServiceUnavailable) // core-platform still starting
	v := NewVerifier(Config{JWKSURL: ks.URL, Issuer: "uber-platform", Audience: "uber-apps",
		MinFetchGap: 50 * time.Millisecond, RefreshEvery: time.Hour}, slog.New(slog.NewTextHandler(io.Discard, nil)))
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go v.Run(ctx)

	time.Sleep(150 * time.Millisecond)
	if v.Ready() {
		t.Fatal("ready without keys")
	}
	ks.fail(http.StatusOK)
	for deadline := time.Now().Add(3 * time.Second); !v.Ready(); time.Sleep(20 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatal("keys never loaded after the key server recovered")
		}
	}
}
