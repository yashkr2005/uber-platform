// Package identity is who the gateway is to the services around it, and how it
// knows that they are who they say: its certificate, and our own authority that
// has signed those of all the others (infra/tls).
//
// Every connection inside the network is TLS 1.3. Callers of the gateway (Envoy,
// core-platform) must show a certificate with the right name: a certificate of
// ours alone is not enough, or whoever breaks into any service could send ride
// offers to drivers.
package identity

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync/atomic"
	"time"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

// Identity is the gateway's certificate. It is replaced while the gateway runs:
// they are only valid for 90 days, and a pod may run longer than what is left.
type Identity struct {
	dir   string
	log   *slog.Logger
	roots *x509.CertPool
	own   atomic.Pointer[own]
	// Callers with a certificate of ours, but not one of the services named for the port.
	strangers atomic.Uint64
}

type own struct {
	cert tls.Certificate
	pem  []byte
}

// Load reads tls.crt, tls.key and ca.crt from dir. Without them the gateway does
// not start: there is no switch to do without encryption.
func Load(dir string, log *slog.Logger) (*Identity, error) {
	i := &Identity{dir: dir, log: log, roots: x509.NewCertPool()}
	ca, err := os.ReadFile(filepath.Join(dir, "ca.crt"))
	if err != nil {
		return nil, fmt.Errorf("the authority's certificate: %w", err)
	}
	if !i.roots.AppendCertsFromPEM(ca) {
		return nil, errors.New("ca.crt holds no certificate")
	}
	if _, err := i.reload(); err != nil {
		return nil, err
	}
	return i, nil
}

// reload takes the files if they are new and belong together.
func (i *Identity) reload() (bool, error) {
	crt, err := os.ReadFile(filepath.Join(i.dir, "tls.crt"))
	if err != nil {
		return false, fmt.Errorf("the certificate: %w", err)
	}
	if now := i.own.Load(); now != nil && bytes.Equal(now.pem, crt) {
		return false, nil
	}
	key, err := os.ReadFile(filepath.Join(i.dir, "tls.key"))
	if err != nil {
		return false, fmt.Errorf("the key: %w", err)
	}
	cert, err := tls.X509KeyPair(crt, key) // also: the key belongs to the certificate
	if err != nil {
		return false, fmt.Errorf("certificate and key: %w", err)
	}
	if _, err := cert.Leaf.Verify(x509.VerifyOptions{Roots: i.roots, KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageAny}}); err != nil {
		return false, fmt.Errorf("the certificate: %w", err)
	}
	i.own.Store(&own{cert: cert, pem: crt})
	return true, nil
}

// Watch looks for a renewed certificate until ctx ends. One that cannot be used
// is reported and not taken; the old one goes on.
func (i *Identity) Watch(ctx context.Context, every time.Duration) {
	tick := time.NewTicker(every)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
			if renewed, err := i.reload(); err != nil {
				i.log.Error("certificate_not_usable", "error", err, "expires", i.Expires())
			} else if renewed {
				i.log.Info("certificate_renewed", "expires", i.Expires())
			}
		}
	}
}

// Expires is when the certificate in use ends.
func (i *Identity) Expires() time.Time { return i.own.Load().cert.Leaf.NotAfter }

// Strangers is how many calls were refused because one of our own services has no
// business on that port. None of them does that by itself: somebody else has its key.
func (i *Identity) Strangers() uint64 { return i.strangers.Load() }

// Server is for a port that only the named services may use.
func (i *Identity) Server(clients ...string) *tls.Config {
	return &tls.Config{
		MinVersion:     tls.VersionTLS13,
		GetCertificate: func(*tls.ClientHelloInfo) (*tls.Certificate, error) { return &i.own.Load().cert, nil },
		ClientAuth:     tls.RequireAndVerifyClientCert,
		ClientCAs:      i.roots,
		// Also for a resumed session, which VerifyPeerCertificate would miss.
		VerifyConnection: func(c tls.ConnectionState) error {
			for _, name := range c.PeerCertificates[0].DNSNames {
				if slices.Contains(clients, name) {
					return nil
				}
			}
			i.strangers.Add(1)
			return fmt.Errorf("%q may not call this port", strings.Join(c.PeerCertificates[0].DNSNames, ","))
		},
	}
}

// Client is for connections to another service. Its certificate must carry the host
// name that is dialled.
func (i *Identity) Client() *tls.Config {
	return &tls.Config{
		MinVersion:           tls.VersionTLS13,
		RootCAs:              i.roots,
		GetClientCertificate: func(*tls.CertificateRequestInfo) (*tls.Certificate, error) { return &i.own.Load().cert, nil },
	}
}

// Redis is a login to Redis. What it may do there: infra/redis/users.acl.
type Redis struct {
	Addr     string
	User     string
	Password logging.Secret
	TLS      *tls.Config
}
