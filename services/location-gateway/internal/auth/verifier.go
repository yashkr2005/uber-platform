// Package auth checks core-platform's access tokens: RS256 JWTs signed with
// a key published at /.well-known/jwks.json.
//
// Envoy already checks every token on /ws/*. The gateway checks again
// because it must know who is on each socket (the user ID and role come
// from the verified token, never from a header a client could fake), and
// because a request that skips Envoy (a misrouted pod, a debug port) must
// not get in.
//
// The rules are the same as Envoy's and core-platform's: algorithm RS256
// only, a known key ID, issuer uber-platform, audience uber-apps, an expiry,
// a user ID that is a UUID and a known role.
package auth

import (
	"context"
	"crypto/rsa"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math/big"
	"net/http"
	"regexp"
	"sync"
	"sync/atomic"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

// Claims is what the gateway knows about the user on a socket.
type Claims struct {
	UserID string
	Role   string // RIDER, DRIVER or ADMIN
	CityID string
	// Generation of the user's logins the token belongs to. Raised when all of
	// them are ended (a ban, a new password): older tokens are then worthless.
	Generation int64
	ExpiresAt  time.Time
}

// Config names the key source and the values tokens must carry.
type Config struct {
	JWKSURL  string
	TLS      *tls.Config // for the connection to JWKSURL
	Issuer   string
	Audience string
	// RefreshEvery: keys are fetched again this often (Envoy: 5 minutes).
	RefreshEvery time.Duration
	// MinFetchGap: at most one fetch per gap, whatever triggers it: a token
	// with an unknown key ID, a failed fetch, a retry. Without it, a flood of
	// tokens with made-up key IDs would turn into a flood of requests to
	// core-platform. A pod without any key asks more often: see gap.
	MinFetchGap time.Duration
}

const (
	maxTokenBytes = 4096     // core-platform's tokens are ~650 bytes
	maxJWKSBytes  = 64 << 10 // a key set is ~1 KB per key
	minKeyBits    = 2048     // NIST: RSA keys under 2048 bits are no longer acceptable
	maxKeyBits    = 8192     // bigger keys only cost CPU on every check
	fetchTimeout  = 3 * time.Second
	clockLeeway   = 30 * time.Second
	firstKeysGap  = time.Second // between two tries while there are no keys at all
)

var (
	uuidPattern = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)
	cityPattern = regexp.MustCompile(`^[A-Z][A-Z0-9_]{1,31}$`) // the database's rule; the city is part of Redis keys
	knownRoles  = map[string]bool{"RIDER": true, "DRIVER": true, "ADMIN": true}

	// ErrInvalidToken is returned for every refused token. The reason is in
	// the wrapped error, for logs; callers answer a plain 401.
	ErrInvalidToken = errors.New("invalid access token")

	// ErrNoKeys: no token can be checked yet, because core-platform has not sent its
	// keys. That says nothing about the token. An app that got a 401 for it would
	// throw its good login away.
	ErrNoKeys = errors.New("no keys to check tokens with yet")
)

// Verifier checks tokens. Verify never waits for the network when it knows
// the token's key: the key set is swapped in atomically by the refresher.
type Verifier struct {
	cfg    Config
	log    *slog.Logger
	client *http.Client
	parser *jwt.Parser

	keys atomic.Pointer[map[string]*rsa.PublicKey]

	fetchMu   sync.Mutex   // one fetch at a time; never held by Verify for a known key
	born      time.Time    // fetch times are measured from here, on the monotonic clock
	lastFetch atomic.Int64 // last attempt (successful or not), ns after born; 0: none yet
	fetches   atomic.Int64 // attempts, for tests and logs
}

// transport is Go's own with our certificates.
func transport(config *tls.Config) *http.Transport {
	t := http.DefaultTransport.(*http.Transport).Clone()
	t.TLSClientConfig = config
	return t
}

// NewVerifier returns a Verifier with no keys yet: run Run (or Refresh) to load them.
func NewVerifier(cfg Config, log *slog.Logger) *Verifier {
	if cfg.RefreshEvery <= 0 {
		cfg.RefreshEvery = 5 * time.Minute
	}
	if cfg.MinFetchGap <= 0 {
		cfg.MinFetchGap = 30 * time.Second
	}
	return &Verifier{
		cfg:    cfg,
		log:    log,
		born:   time.Now(),
		client: &http.Client{Timeout: fetchTimeout, Transport: transport(cfg.TLS)},
		parser: jwt.NewParser(
			jwt.WithValidMethods([]string{"RS256"}), // no "none", no HS256 with the public key
			jwt.WithIssuer(cfg.Issuer),
			jwt.WithAudience(cfg.Audience),
			jwt.WithExpirationRequired(),
			jwt.WithIssuedAt(),
			jwt.WithLeeway(clockLeeway),
		),
	}
}

// Ready reports whether keys are loaded. Until then the pod is not ready:
// it could not let anyone in.
func (v *Verifier) Ready() bool {
	keys := v.keys.Load()
	return keys != nil && len(*keys) > 0
}

// Fetches returns how many times the key set was requested.
func (v *Verifier) Fetches() int64 { return v.fetches.Load() }

// Run loads the keys, retrying every second (gap) until it works, then
// refreshes them every RefreshEvery until ctx ends. A failed refresh keeps
// the keys already loaded.
//
// The wait depends on having keys, not on Refresh's result: Refresh returns
// nil without fetching when another fetch (a token with an unknown key ID)
// just ran, and a pod without keys must not then wait RefreshEvery.
func (v *Verifier) Run(ctx context.Context) {
	for ctx.Err() == nil {
		_ = v.Refresh(ctx) // failures are logged by Refresh
		wait := v.cfg.RefreshEvery
		if !v.Ready() {
			wait = v.gap()
		}
		select {
		case <-ctx.Done():
		case <-time.After(wait):
		}
	}
}

// gap is the shortest time between two fetches. While there are no keys nobody can
// come in, so waiting 30 s for the next try would lock out everybody for that long:
// it happened whenever core-platform was slow at the moment a pod started.
func (v *Verifier) gap() time.Duration {
	if !v.Ready() {
		return min(v.cfg.MinFetchGap, firstKeysGap)
	}
	return v.cfg.MinFetchGap
}

// Refresh fetches the key set now, unless a fetch happened a moment ago (gap).
func (v *Verifier) Refresh(ctx context.Context) error {
	v.fetchMu.Lock()
	defer v.fetchMu.Unlock()
	return v.refreshLocked(ctx)
}

// refreshForUnknownKey is Refresh for Verify: if a fetch is already running
// it returns at once instead of queueing, so a flood of tokens with made-up
// key IDs cannot pile up waiting requests.
func (v *Verifier) refreshForUnknownKey(ctx context.Context) {
	if v.fetchMu.TryLock() {
		defer v.fetchMu.Unlock()
		_ = v.refreshLocked(ctx)
	}
}

func (v *Verifier) refreshLocked(ctx context.Context) error {
	// Monotonic: a wall-clock step (an NTP correction) must neither allow a
	// burst of fetches nor block them.
	now := int64(time.Since(v.born)) + 1 // never 0
	if last := v.lastFetch.Load(); last != 0 && time.Duration(now-last) < v.gap() {
		return nil // someone just fetched (or tried): use that result
	}
	v.lastFetch.Store(now)
	v.fetches.Add(1)

	keys, err := v.fetch(ctx)
	if err != nil {
		v.log.Warn("jwks_refresh_failed", "error", err, "keys_kept", v.Ready())
		return err
	}
	v.keys.Store(&keys)
	kids := make([]string, 0, len(keys))
	for kid := range keys {
		kids = append(kids, kid)
	}
	v.log.Info("jwks_refreshed", "key_count", len(keys), "key_ids", kids)
	return nil
}

func (v *Verifier) fetch(ctx context.Context) (map[string]*rsa.PublicKey, error) {
	ctx, cancel := context.WithTimeout(ctx, fetchTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, v.cfg.JWKSURL, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	resp, err := v.client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("key set answered HTTP %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxJWKSBytes+1))
	if err != nil {
		return nil, err
	}
	if len(body) > maxJWKSBytes {
		return nil, fmt.Errorf("key set larger than %d bytes", maxJWKSBytes)
	}
	return parseKeySet(body)
}

type jwk struct {
	Kty string `json:"kty"`
	Kid string `json:"kid"`
	Use string `json:"use"`
	Alg string `json:"alg"`
	N   string `json:"n"`
	E   string `json:"e"`
}

// parseKeySet keeps only RSA signing keys usable for RS256, of a safe size.
// Anything else is skipped, so one odd key cannot block the others.
func parseKeySet(body []byte) (map[string]*rsa.PublicKey, error) {
	var set struct {
		Keys []jwk `json:"keys"`
	}
	if err := json.Unmarshal(body, &set); err != nil {
		return nil, fmt.Errorf("key set is not JSON: %w", err)
	}
	keys := make(map[string]*rsa.PublicKey)
	for _, k := range set.Keys {
		if k.Kty != "RSA" || k.Kid == "" || (k.Use != "" && k.Use != "sig") || (k.Alg != "" && k.Alg != "RS256") {
			continue
		}
		n, errN := base64.RawURLEncoding.DecodeString(k.N)
		e, errE := base64.RawURLEncoding.DecodeString(k.E)
		if errN != nil || errE != nil || len(e) == 0 || len(e) > 4 {
			continue
		}
		modulus := new(big.Int).SetBytes(n)
		exponent := int(new(big.Int).SetBytes(e).Int64())
		if bits := modulus.BitLen(); bits < minKeyBits || bits > maxKeyBits || exponent < 3 || exponent%2 == 0 {
			continue
		}
		keys[k.Kid] = &rsa.PublicKey{N: modulus, E: exponent}
	}
	if len(keys) == 0 {
		return nil, errors.New("key set has no usable RS256 key")
	}
	return keys, nil
}

type accessClaims struct {
	jwt.RegisteredClaims
	Role       string `json:"role"`
	CityID     string `json:"city_id"`
	Generation int64  `json:"gen"` // missing in tokens from before it existed: 0
}

// Verify checks a token and returns its claims. The error wraps ErrNoKeys when no token can
// be checked, else ErrInvalidToken; the reason in it is for logs only.
func (v *Verifier) Verify(ctx context.Context, token string) (Claims, error) {
	if len(token) > maxTokenBytes {
		return Claims{}, fmt.Errorf("%w: longer than %d bytes", ErrInvalidToken, maxTokenBytes)
	}
	var claims accessClaims
	_, err := v.parser.ParseWithClaims(token, &claims, func(t *jwt.Token) (any, error) {
		kid, _ := t.Header["kid"].(string)
		if kid == "" {
			return nil, errors.New("no key ID (kid)")
		}
		if key := v.key(kid); key != nil {
			return key, nil
		}
		// Maybe core-platform rotated its key: fetch once (rate-limited).
		v.refreshForUnknownKey(ctx)
		if key := v.key(kid); key != nil {
			return key, nil
		}
		return nil, fmt.Errorf("unknown key ID %q", kid)
	})
	if err != nil {
		if !v.Ready() {
			return Claims{}, ErrNoKeys
		}
		return Claims{}, fmt.Errorf("%w: %w", ErrInvalidToken, err)
	}
	if !uuidPattern.MatchString(claims.Subject) {
		return Claims{}, fmt.Errorf("%w: subject is not a user ID", ErrInvalidToken)
	}
	if !knownRoles[claims.Role] {
		return Claims{}, fmt.Errorf("%w: unknown role %q", ErrInvalidToken, claims.Role)
	}
	if !cityPattern.MatchString(claims.CityID) {
		return Claims{}, fmt.Errorf("%w: no valid city", ErrInvalidToken)
	}
	return Claims{
		UserID:     claims.Subject,
		Role:       claims.Role,
		CityID:     claims.CityID,
		Generation: claims.Generation,
		ExpiresAt:  claims.ExpiresAt.Time,
	}, nil
}

func (v *Verifier) key(kid string) *rsa.PublicKey {
	if keys := v.keys.Load(); keys != nil {
		return (*keys)[kid]
	}
	return nil
}
