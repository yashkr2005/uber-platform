package identity_test

import (
	"bytes"
	"context"
	"crypto/tls"
	"io"
	"log/slog"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/identity/identitytest"
)

type logs struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (l *logs) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buf.Write(p)
}

func (l *logs) String() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buf.String()
}

// talk opens a connection to a server and lets both sides send a word.
func talk(t *testing.T, server, client *tls.Config) (*x, error) {
	t.Helper()
	ln, err := tls.Listen("tcp", "127.0.0.1:0", server)
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	served := make(chan error, 1)
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			served <- err
			return
		}
		defer conn.Close()
		_, err = io.WriteString(conn, "hello")
		served <- err
	}()
	client = client.Clone()
	conn, err := tls.DialWithDialer(&net.Dialer{Timeout: 5 * time.Second}, "tcp", ln.Addr().String(), client)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	// With TLS 1.3 a client learns only from the first answer that it was refused.
	if _, err := io.ReadFull(conn, make([]byte, 5)); err != nil {
		return nil, err
	}
	state := conn.ConnectionState()
	return &x{state}, <-served
}

type x struct{ tls.ConnectionState }

func TestBothSidesHaveToBeWhoTheySay(t *testing.T) {
	ours, theirs := identitytest.NewAuthority(t), identitytest.NewAuthority(t)
	gateway := ours.Identity("location-gateway")
	server := gateway.Server("envoy")

	state, err := talk(t, server, ours.Identity("envoy").Client())
	if err != nil || state.Version != tls.VersionTLS13 {
		t.Fatalf("Envoy: %v %v", state, err)
	}
	roots := ours.Identity("envoy").Client().RootCAs
	forged := theirs.Identity("envoy").Client()
	forged.RootCAs = roots
	old := ours.Identity("envoy").Client()
	old.MinVersion, old.MaxVersion = tls.VersionTLS12, tls.VersionTLS12
	wrongHost := ours.Identity("envoy").Client()
	wrongHost.ServerName = "core-platform"
	for name, client := range map[string]*tls.Config{
		"another service of ours":         ours.Identity("kafka").Client(),
		"the name, but another authority": forged,
		"no certificate":                  {RootCAs: roots},
		"TLS 1.2":                         old,
		"a server that is somebody else":  wrongHost,
		"a client that trusts others":     theirs.Identity("envoy").Client(),
	} {
		if _, err := talk(t, server, client); err == nil {
			t.Errorf("%s: connected", name)
		}
	}
	// The others never get as far as to say who they are.
	if n := gateway.Strangers(); n != 1 {
		t.Errorf("%d strangers counted, want 1: another service of ours", n)
	}
}

// A second connection may skip the exchange of certificates (a resumed session). It must
// not skip the question who it is.
func TestAResumedSessionIsCheckedToo(t *testing.T) {
	ours := identitytest.NewAuthority(t)
	gateway := ours.Identity("location-gateway")
	server := gateway.Server("envoy")
	client := ours.Identity("envoy").Client()
	client.ServerName = "location-gateway"
	client.ClientSessionCache = tls.NewLRUClientSessionCache(1)
	if _, err := talk(t, server, client); err != nil {
		t.Fatal(err)
	}
	state, err := talk(t, server, client)
	if err != nil || !state.DidResume {
		t.Fatalf("not resumed: %v", err)
	}
	server.VerifyConnection = gateway.Server("core-platform").VerifyConnection // the same tickets, other names
	if _, err := talk(t, server, client); err == nil {
		t.Fatal("a ticket was enough")
	}
}

func TestARenewedCertificateIsTakenWhileRunning(t *testing.T) {
	ours := identitytest.NewAuthority(t)
	dir := ours.Dir("location-gateway")
	log := &logs{}
	i, err := identity.Load(dir, slog.New(slog.NewTextHandler(log, nil)))
	if err != nil {
		t.Fatal(err)
	}
	server, client := i.Server("envoy"), ours.Identity("envoy").Client()
	ctx, cancel := context.WithCancel(context.Background())
	stopped := make(chan struct{})
	go func() { i.Watch(ctx, 5*time.Millisecond); close(stopped) }()
	defer func() { cancel(); <-stopped }()
	waitFor := func(text string) {
		t.Helper()
		for deadline := time.Now().Add(5 * time.Second); !strings.Contains(log.String(), text); time.Sleep(5 * time.Millisecond) {
			if time.Now().After(deadline) {
				t.Fatalf("no %q in the log: %s", text, log.String())
			}
		}
	}

	first := i.Expires()
	ours.Write(dir, "location-gateway", 9*time.Hour)
	waitFor("certificate_renewed")
	state, err := talk(t, server, client)
	if err != nil || !i.Expires().After(first) || !state.PeerCertificates[0].NotAfter.Equal(i.Expires()) {
		t.Fatalf("still the old one: %v %v", i.Expires(), err)
	}

	// Broken files, or those of another authority: the good one goes on.
	good := i.Expires()
	if err := os.WriteFile(filepath.Join(dir, "tls.crt"), []byte("half a file"), 0o600); err != nil {
		t.Fatal(err)
	}
	waitFor("certificate_not_usable")
	identitytest.NewAuthority(t).Write(dir, "location-gateway", 20*time.Hour)
	waitFor("unknown authority")
	if _, err := talk(t, server, client); err != nil || !i.Expires().Equal(good) {
		t.Fatalf("lost the good one: %v %v", i.Expires(), err)
	}
}

func TestWithoutUsableFilesThereIsNoIdentity(t *testing.T) {
	ours := identitytest.NewAuthority(t)
	for name, spoil := range map[string]func(dir string){
		"no authority":       func(dir string) { _ = os.Remove(filepath.Join(dir, "ca.crt")) },
		"an empty authority": func(dir string) { _ = os.WriteFile(filepath.Join(dir, "ca.crt"), nil, 0o600) },
		"no certificate":     func(dir string) { _ = os.Remove(filepath.Join(dir, "tls.crt")) },
		"no key":             func(dir string) { _ = os.Remove(filepath.Join(dir, "tls.key")) },
		"the key of another": func(dir string) {
			key, _ := os.ReadFile(filepath.Join(ours.Dir("redis"), "tls.key"))
			_ = os.WriteFile(filepath.Join(dir, "tls.key"), key, 0o600)
		},
		"an expired one": func(dir string) { ours.Write(dir, "location-gateway", -time.Minute) },
		"one of another authority": func(dir string) {
			ca, _ := os.ReadFile(filepath.Join(dir, "ca.crt"))
			identitytest.NewAuthority(t).Write(dir, "location-gateway", time.Hour)
			_ = os.WriteFile(filepath.Join(dir, "ca.crt"), ca, 0o600)
		},
	} {
		dir := ours.Dir("location-gateway")
		spoil(dir)
		if _, err := identity.Load(dir, slog.New(slog.DiscardHandler)); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}
