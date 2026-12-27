// Package identitytest makes certificates for tests, from an authority of their own.
package identitytest

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"log/slog"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

// Authority signs certificates, like infra/tls/issue.sh.
type Authority struct {
	t    testing.TB
	cert *x509.Certificate
	key  *ecdsa.PrivateKey
}

func NewAuthority(t testing.TB) *Authority {
	t.Helper()
	a := &Authority{t: t, key: newKey(t)}
	template := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "test authority"}, IsCA: true, BasicConstraintsValid: true,
		KeyUsage: x509.KeyUsageCertSign, NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour)}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &a.key.PublicKey, a.key)
	if err != nil {
		t.Fatal(err)
	}
	a.cert, _ = x509.ParseCertificate(der)
	return a
}

// Write puts a certificate for name, valid for so long, into dir.
func (a *Authority) Write(dir, name string, validFor time.Duration) {
	a.t.Helper()
	key := newKey(a.t)
	serial, _ := rand.Int(rand.Reader, big.NewInt(1<<62))
	der, err := x509.CreateCertificate(rand.Reader, &x509.Certificate{SerialNumber: serial, Subject: pkix.Name{CommonName: name},
		DNSNames: []string{name, "localhost"}, IPAddresses: []net.IP{net.IPv4(127, 0, 0, 1)}, KeyUsage: x509.KeyUsageDigitalSignature,
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth},
		NotBefore:   time.Now().Add(-time.Hour), NotAfter: time.Now().Add(validFor)}, a.cert, &key.PublicKey, a.key)
	if err != nil {
		a.t.Fatal(err)
	}
	private, _ := x509.MarshalPKCS8PrivateKey(key)
	for file, block := range map[string]*pem.Block{
		"tls.key": {Type: "PRIVATE KEY", Bytes: private},
		"tls.crt": {Type: "CERTIFICATE", Bytes: der},
		"ca.crt":  {Type: "CERTIFICATE", Bytes: a.cert.Raw},
	} {
		if err := os.WriteFile(filepath.Join(dir, file), pem.EncodeToMemory(block), 0o600); err != nil {
			a.t.Fatal(err)
		}
	}
}

// Dir is a new folder with a certificate for name.
func (a *Authority) Dir(name string) string {
	a.t.Helper()
	dir := a.t.TempDir()
	a.Write(dir, name, time.Hour)
	return dir
}

// Identity is that of a service called name.
func (a *Authority) Identity(name string) *identity.Identity {
	a.t.Helper()
	i, err := identity.Load(a.Dir(name), slog.New(slog.DiscardHandler))
	if err != nil {
		a.t.Fatal(err)
	}
	return i
}

// Kafka is how a test logs in to the stack's Kafka: as somebody who may create topics.
// Without one it is nil, for the fake Kafka.
func Kafka(t testing.TB) *tls.Config {
	t.Helper()
	if os.Getenv("KAFKA_TEST_BROKERS") == "" {
		return nil
	}
	i, err := identity.Load(os.Getenv("KAFKA_TEST_TLS_DIR"), slog.New(slog.DiscardHandler))
	if err != nil {
		t.Fatal(err)
	}
	return i.Client()
}

func newKey(t testing.TB) *ecdsa.PrivateKey {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return key
}

// Stack is the real Redis and Kafka of the stack (make gateway-it), or not there: then
// ok is false and tests use what they have in memory. The gateway's login has only the
// rights of infra/redis/users.acl; admin is for what a test does in place of others.
func Stack(t testing.TB) (gateway, admin identity.Redis, i *identity.Identity, ok bool) {
	t.Helper()
	addr := os.Getenv("REDIS_TEST_ADDR")
	if addr == "" {
		return gateway, admin, nil, false
	}
	i, err := identity.Load(os.Getenv("TLS_TEST_DIR"), slog.New(slog.DiscardHandler))
	if err != nil {
		t.Fatal(err)
	}
	login := func(user, password string) identity.Redis {
		return identity.Redis{Addr: addr, User: user, Password: logging.Secret(os.Getenv(password)), TLS: i.Client()}
	}
	return login("gateway", "REDIS_PASSWORD_GATEWAY"), login("admin", "REDIS_PASSWORD_ADMIN"), i, true
}
