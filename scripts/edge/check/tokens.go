package main

// Access tokens for the edge tests. verify-envoy.sh first runs `check
// -make-keys /keys`: a fresh RSA key per run, whose public half the stubs serve
// as JWKS (as core-platform serves its own) and Envoy fetches. The checker then
// signs RS256 JWTs here with any claims it needs: valid, expired, signed by an
// unknown key, ... Standard library only.

import (
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"math/big"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"time"
)

const keyID = "edge-test-key"

var (
	loadOnce   sync.Once
	signingKey *rsa.PrivateKey
	strangerKy *rsa.PrivateKey // a key Envoy has never seen
)

// makeKeys writes signing.pem (private, for the checker) and jwks.json (public,
// for the stubs) into dir.
func makeKeys(dir string) error {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		return err
	}
	block := pem.EncodeToMemory(&pem.Block{Type: "RSA PRIVATE KEY", Bytes: x509.MarshalPKCS1PrivateKey(key)})
	if err := os.WriteFile(filepath.Join(dir, "signing.pem"), block, 0o644); err != nil {
		return err
	}
	b64 := base64.RawURLEncoding.EncodeToString
	jwks := map[string]any{"keys": []any{map[string]any{
		"kty": "RSA", "alg": "RS256", "use": "sig", "kid": keyID,
		"n": b64(key.N.Bytes()), "e": b64(big.NewInt(int64(key.E)).Bytes()),
	}}}
	data, err := json.Marshal(jwks)
	if err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(dir, "jwks.json"), data, 0o644)
}

func keys() (*rsa.PrivateKey, *rsa.PrivateKey) {
	loadOnce.Do(func() {
		data, err := os.ReadFile(filepath.Join(envOr("KEYS_DIR", "/keys"), "signing.pem"))
		if err != nil {
			panic(fmt.Sprintf("no test signing key: %v", err))
		}
		block, _ := pem.Decode(data)
		if signingKey, err = x509.ParsePKCS1PrivateKey(block.Bytes); err != nil {
			panic(err)
		}
		if strangerKy, err = rsa.GenerateKey(rand.Reader, 2048); err != nil {
			panic(err)
		}
	})
	return signingKey, strangerKy
}

type claims map[string]any

// validClaims are what core-platform issues: our issuer and audience, 5 minutes left.
func validClaims(subject string) claims {
	now := time.Now().Unix()
	return claims{"iss": "uber-platform", "aud": []string{"uber-apps"}, "sub": subject,
		"role": "RIDER", "iat": now, "exp": now + 300}
}

func (c claims) with(name string, value any) claims {
	copied := claims{}
	for k, v := range c {
		copied[k] = v
	}
	copied[name] = value
	return copied
}

func sign(key *rsa.PrivateKey, c claims) string {
	header, _ := json.Marshal(map[string]any{"alg": "RS256", "typ": "JWT", "kid": keyID})
	payload, _ := json.Marshal(c)
	input := base64.RawURLEncoding.EncodeToString(header) + "." + base64.RawURLEncoding.EncodeToString(payload)
	digest := sha256.Sum256([]byte(input))
	signature, err := rsa.SignPKCS1v15(rand.Reader, key, crypto.SHA256, digest[:])
	if err != nil {
		panic(err)
	}
	return input + "." + base64.RawURLEncoding.EncodeToString(signature)
}

// unsigned is a token with "alg": "none" and no signature: it must never pass.
func unsigned(c claims) string {
	header, _ := json.Marshal(map[string]any{"alg": "none", "typ": "JWT"})
	payload, _ := json.Marshal(c)
	return base64.RawURLEncoding.EncodeToString(header) + "." + base64.RawURLEncoding.EncodeToString(payload) + "."
}

// withHeader is a token with a header of an attacker's choice; the signature cannot fit.
func withHeader(alg, kid string, c claims) string {
	header, _ := json.Marshal(map[string]any{"alg": alg, "kid": kid, "typ": "JWT"})
	payload, _ := json.Marshal(c)
	return base64.RawURLEncoding.EncodeToString(header) + "." + base64.RawURLEncoding.EncodeToString(payload) + "." + base64.RawURLEncoding.EncodeToString(payload)
}

func tokenFor(subject string) string {
	key, _ := keys()
	return sign(key, validClaims(subject))
}

func bearer(subject string) http.Header {
	return http.Header{"Authorization": {"Bearer " + tokenFor(subject)}}
}

// newUser is a random user ID, so the per-user global limit (60 a minute)
// never interferes with tests about something else.
func newUser() string {
	id := make([]byte, 16)
	_, _ = rand.Read(id)
	return hex.EncodeToString(id)
}

func envOr(name, fallback string) string {
	if value := os.Getenv(name); value != "" {
		return value
	}
	return fallback
}
