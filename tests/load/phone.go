package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	mrand "math/rand/v2"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Accounts are written into the test database by tests/load/run.py, numbered from 1. Nobody
// signs up here: a sign-up costs 40 ms of CPU on purpose (Argon2id), and 10,000 of them
// would be a test of that alone.
func riderID(n int) string  { return fmt.Sprintf("0197a000-0000-7000-8000-%012x", n) }
func driverID(n int) string { return fmt.Sprintf("0197a000-0000-7000-9000-%012x", n) }

// signer makes access tokens like core-platform's (AccessTokens.java), with its key. Only
// whoever has the server's key can do that; the script reads it from infra/.env.
type signer struct {
	key    *rsa.PrivateKey
	header string
}

func newSigner(base64Key string) (*signer, error) {
	der, err := base64.StdEncoding.DecodeString(base64Key)
	if err != nil {
		return nil, errors.New("AUTH_JWT_PRIVATE_KEY is not base64")
	}
	parsed, err := x509.ParsePKCS8PrivateKey(der)
	if err != nil {
		return nil, errors.New("AUTH_JWT_PRIVATE_KEY is not a PKCS#8 key")
	}
	key, ok := parsed.(*rsa.PrivateKey)
	if !ok {
		return nil, errors.New("AUTH_JWT_PRIVATE_KEY is not an RSA key")
	}
	b64 := base64.RawURLEncoding.EncodeToString
	// The key's name is its RFC 7638 thumbprint, as published in the JWKS.
	print := sha256.Sum256(fmt.Appendf(nil, `{"e":"%s","kty":"RSA","n":"%s"}`, b64(big.NewInt(int64(key.E)).Bytes()), b64(key.N.Bytes())))
	return &signer{key, b64(fmt.Appendf(nil, `{"alg":"RS256","kid":"%s"}`, b64(print[:])))}, nil
}

func (s *signer) token(id, role string, valid time.Duration) string {
	now := time.Now().Unix()
	claims := fmt.Appendf(nil, `{"iss":"uber-platform","aud":["uber-apps"],"sub":"%s","iat":%d,"exp":%d,"role":"%s","city_id":"BLR","gen":0}`,
		id, now, now+int64(valid.Seconds()), role)
	text := s.header + "." + base64.RawURLEncoding.EncodeToString(claims)
	sum := sha256.Sum256([]byte(text))
	signature, err := rsa.SignPKCS1v15(rand.Reader, s.key, crypto.SHA256, sum[:])
	if err != nil {
		panic(err)
	}
	return text + "." + base64.RawURLEncoding.EncodeToString(signature)
}

// edge is Envoy, as all phones see it.
type edge struct {
	addr string
	tls  *tls.Config
}

func newEdge(addr, caFile string) (*edge, error) {
	ca, err := os.ReadFile(caFile)
	if err != nil {
		return nil, err
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(ca) {
		return nil, fmt.Errorf("no certificate in %s", caFile)
	}
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, err
	}
	return &edge{addr, &tls.Config{RootCAs: pool, ServerName: host}}, nil
}

// phone is one account on one phone: an address of its own, one connection for requests and
// one for the socket, both encrypted. Without its own address all phones together would hit
// the limits that Envoy sets for one address, and rightly so.
type phone struct {
	edge  *edge
	id    string
	token string
	addr  netip.Addr
	stats *stats

	mu   sync.Mutex // one request at a time
	conn net.Conn
	in   *bufio.Reader

	heard     func(message) // every message on the socket
	connected func()        // the socket is open (again)
	socketMu  sync.Mutex
	socket    net.Conn
	seq       atomic.Int64
}

func (e *edge) dial(ctx context.Context, from netip.Addr) (net.Conn, error) {
	d := net.Dialer{Timeout: 10 * time.Second}
	if from.IsValid() {
		d.LocalAddr = &net.TCPAddr{IP: from.AsSlice()}
	}
	raw, err := d.DialContext(ctx, "tcp", e.addr)
	if err != nil {
		return nil, err
	}
	conn := tls.Client(raw, e.tls)
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	if err := conn.HandshakeContext(ctx); err != nil {
		raw.Close()
		return nil, err
	}
	return conn, nil
}

type answer struct {
	status int // 0: no answer at all
	body   []byte
	took   time.Duration
	later  time.Duration // Retry-After: do not come back before
	err    error
	maybe  bool // no answer from the platform itself to this try or one before it: it may have been done all the same
}

func (a answer) ok() bool { return a.status >= 200 && a.status < 300 }

// what is the short name of an answer in the statistics.
func (a answer) what() string {
	if a.status == 0 {
		return "no answer"
	}
	if a.ok() {
		return "ok"
	}
	var problem struct{ Code string }
	json.Unmarshal(a.body, &problem)
	return strings.TrimSpace(fmt.Sprintf("%d %s", a.status, problem.Code))
}

// call sends one request. A connection that turns out to be closed is replaced once, as every
// HTTP library does.
func (p *phone) call(method, path string, body any, headers ...string) answer {
	p.mu.Lock()
	defer p.mu.Unlock()
	var content []byte
	if body != nil {
		content, _ = json.Marshal(body)
	}
	start := time.Now()
	old := p.conn != nil
	a := p.once(method, path, content, headers)
	if a.err != nil && old && time.Since(start) < time.Second {
		a = p.once(method, path, content, headers)
	}
	a.took = time.Since(start)
	return a
}

func (p *phone) once(method, path string, content []byte, headers []string) answer {
	if p.conn == nil {
		conn, err := p.edge.dial(context.Background(), p.addr)
		if err != nil {
			return answer{err: err}
		}
		p.conn, p.in = conn, bufio.NewReaderSize(conn, 2048)
	}
	req, _ := http.NewRequest(method, "https://"+p.edge.addr+path, bytes.NewReader(content))
	req.Header.Set("Authorization", "Bearer "+p.token)
	if content != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	for i := 0; i+1 < len(headers); i += 2 {
		req.Header.Set(headers[i], headers[i+1])
	}
	p.conn.SetDeadline(time.Now().Add(10 * time.Second)) // longer than Envoy ever waits
	resp, err := (*http.Response)(nil), req.Write(p.conn)
	if err == nil {
		resp, err = http.ReadResponse(p.in, req)
	}
	var answered []byte
	if err == nil {
		answered, err = io.ReadAll(resp.Body)
		resp.Body.Close()
	}
	if err != nil {
		p.conn.Close()
		p.conn = nil
		return answer{err: err}
	}
	if resp.Close {
		p.conn.Close()
		p.conn = nil
	}
	later, _ := strconv.Atoi(resp.Header.Get("Retry-After"))
	return answer{status: resp.StatusCode, body: answered, later: time.Duration(later) * time.Second}
}

// insist repeats a request like an app does while a tunnel, a restart or an overload lasts:
// after no answer, 429, 502, 503 and 504, with longer and longer pauses, and never before the
// server wants to be asked again. Every request of
// this test may be sent twice; that is part of what is tested. The first answer goes into the
// statistics, the repetitions are counted on their own.
//
// The longest pause is 8 s for somebody who has tapped and waits, and 30 s for what the app does by
// itself, as docs/DESIGN.md says. With 8 s for everything, thousands of phones without an answer were
// more than the computer could even refuse, and they kept it from ever getting better.
func (p *phone) insist(ctx context.Context, name, method, path string, body any, headers ...string) answer {
	pause, longest, maybe := 500*time.Millisecond, 8*time.Second, false
	if name == "go online" || name == "what is going on" {
		longest = longestPause
	}
	for try := 0; ; try++ {
		a := p.call(method, path, body, headers...)
		switch a.what() {
		case "no answer", "502", "503", "504": // Envoy says so; core-platform's own refusals have a code
			maybe = true
		}
		a.maybe = maybe
		if try == 0 {
			p.stats.answered(name, a)
		} else {
			p.stats.count("repeated " + name)
		}
		switch a.status {
		case 0, 429, 502, 503, 504:
		default:
			return a
		}
		if !sleep(ctx, max(pause/2, a.later)+mrand.N(pause)) { // not all at the same moment
			return a
		}
		pause = min(2*pause, longest)
	}
}

func (p *phone) hangUp() {
	p.mu.Lock()
	if p.conn != nil {
		p.conn.Close()
		p.conn = nil
	}
	p.mu.Unlock()
	p.socketMu.Lock()
	if p.socket != nil {
		p.frame(p.socket, 8, []byte{3, 232}) // 1000: goodbye
		p.socket.Close()
		p.socket = nil
	}
	p.socketMu.Unlock()
}

// sleep is false when the test is over.
func sleep(ctx context.Context, d time.Duration) bool {
	select {
	case <-ctx.Done():
		return false
	case <-time.After(d):
		return true
	}
}

// message holds the fields of all messages of the gateway that matter here (location-gateway,
// internal/rpc/frames.go).
type message struct {
	Type    string  `json:"type"`
	Seq     int64   `json:"seq"`
	Code    string  `json:"code"`
	InMs    int64   `json:"in_ms"`
	OfferID string  `json:"offer_id"`
	TripID  string  `json:"trip_id"`
	Driver  string  `json:"driver_id"`
	PIN     string  `json:"ride_pin"`
	Payment string  `json:"payment"`
	Lat     float64 `json:"lat"`
	Lng     float64 `json:"lng"`
}

// Between two tries to open a socket the app waits a random time: up to 1 s, then up to twice as
// long after each failure, and in the end up to this (docs/DESIGN.md, "A pod stops").
const longestPause = 30 * time.Second

// keepSocket holds the phone's socket open until the test ends, and opens it again whenever
// it is lost, as the app does.
func (p *phone) keepSocket(ctx context.Context) {
	pause := time.Second
	for ctx.Err() == nil {
		start := time.Now()
		conn, in, err := p.open(ctx)
		if err != nil {
			p.stats.answered("open socket", answer{err: err, status: refusal(err)})
			if !sleep(ctx, mrand.N(pause)) {
				return
			}
			pause = min(2*pause, longestPause)
			continue
		}
		p.stats.took("open socket", time.Since(start))
		p.stats.sockets.Add(1)
		pause = time.Second
		p.socketMu.Lock()
		p.socket = conn
		p.socketMu.Unlock()
		if p.connected != nil {
			go p.connected()
		}
		why, wait := p.listen(conn, in)
		p.stats.sockets.Add(-1)
		conn.Close()
		if ctx.Err() == nil {
			p.stats.count("socket lost: " + why)
			sleep(ctx, wait+mrand.N(time.Second))
		}
	}
}

type refused int

func (r refused) Error() string { return fmt.Sprintf("refused with %d", int(r)) }

func refusal(err error) int {
	var r refused
	if errors.As(err, &r) {
		return int(r)
	}
	return 0
}

func (p *phone) open(ctx context.Context) (net.Conn, *bufio.Reader, error) {
	conn, err := p.edge.dial(ctx, p.addr)
	if err != nil {
		return nil, nil, err
	}
	conn.SetDeadline(time.Now().Add(10 * time.Second))
	key := make([]byte, 16)
	rand.Read(key)
	fmt.Fprintf(conn, "GET /ws/connect HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"+
		"Sec-WebSocket-Key: %s\r\nAuthorization: Bearer %s\r\n\r\n", p.edge.addr, base64.StdEncoding.EncodeToString(key), p.token)
	in := bufio.NewReaderSize(conn, 1024)
	resp, err := http.ReadResponse(in, nil)
	if err == nil && resp.StatusCode != http.StatusSwitchingProtocols {
		err = refused(resp.StatusCode)
	}
	if err != nil {
		conn.Close()
		return nil, nil, err
	}
	conn.SetDeadline(time.Time{})
	return conn, in, nil
}

// listen reads until the socket closes. It returns why, and how long to wait before the next one.
func (p *phone) listen(conn net.Conn, in *bufio.Reader) (string, time.Duration) {
	move := time.Duration(0)
	var content [8192]byte
	for {
		conn.SetReadDeadline(time.Now().Add(60 * time.Second)) // the gateway pings every 15 s
		var head [2]byte
		if _, err := io.ReadFull(in, head[:]); err != nil {
			return "cut off", 0
		}
		size := int(head[1] & 127)
		if size == 126 {
			var long [2]byte
			if _, err := io.ReadFull(in, long[:]); err != nil {
				return "cut off", 0
			}
			size = int(binary.BigEndian.Uint16(long[:]))
		}
		if size > len(content) {
			return "a frame too long", 0
		}
		if _, err := io.ReadFull(in, content[:size]); err != nil {
			return "cut off", 0
		}
		switch head[0] & 15 {
		case 9:
			p.write(10, content[:size])
		case 8:
			if size >= 2 {
				return fmt.Sprintf("closed with %d", binary.BigEndian.Uint16(content[:2])), 0
			}
			return "closed", 0
		case 1:
			var m message
			if json.Unmarshal(content[:size], &m) != nil {
				p.stats.count("unreadable message")
				continue
			}
			if m.Type == "reconnect" { // the pod stops: every phone gets a moment of its own to move
				move = time.Duration(m.InMs) * time.Millisecond
				time.AfterFunc(move, func() { conn.Close() })
				continue
			}
			p.heard(m)
		}
	}
}

func (p *phone) write(kind byte, content []byte) bool {
	p.socketMu.Lock()
	defer p.socketMu.Unlock()
	return p.socket != nil && p.frame(p.socket, kind, content) == nil
}

func (p *phone) frame(conn net.Conn, kind byte, content []byte) error {
	frame := make([]byte, 0, len(content)+8)
	frame = append(frame, 0x80|kind)
	if len(content) < 126 {
		frame = append(frame, 0x80|byte(len(content)))
	} else {
		frame = append(frame, 0x80|126, byte(len(content)>>8), byte(len(content)))
	}
	mask := [4]byte{}
	binary.BigEndian.PutUint32(mask[:], mrand.Uint32())
	frame = append(frame, mask[:]...)
	for i, b := range content {
		frame = append(frame, b^mask[i&3])
	}
	conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	_, err := conn.Write(frame)
	return err
}

// say sends a position, and returns its number.
func (p *phone) say(lat, lng float64) (int64, bool) {
	seq := p.seq.Add(1)
	return seq, p.write(1, fmt.Appendf(nil, `{"type":"location","seq":%d,"lat":%.6f,"lng":%.6f,"heading":90,"speed_mps":8,"accuracy_m":5}`, seq, lat, lng))
}
