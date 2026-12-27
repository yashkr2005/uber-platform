package socket

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"runtime/debug"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gobwas/ws"
	"github.com/gobwas/ws/wsutil"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/auth"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/location"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
)

// conn is one open socket.
type conn struct {
	id     string // random, also in the Registry entry and every log line
	hub    *Hub
	raw    net.Conn
	src    io.Reader
	claims auth.Claims
	log    *slog.Logger
	opened time.Time

	out        chan message  // messages for the app, written by writeLoop only
	live       chan []byte   // the newest position of the rider's driver (replaced while it waits)
	pong       chan []byte   // pong payloads to send (newest wins when full)
	stop       chan struct{} // closed by close(): the writer sends the close frame and ends
	readerDone chan struct{}

	stopOnce    sync.Once
	closeCode   ws.StatusCode // 0: the peer is gone, send no close frame
	closeReason string

	// Used by the reader goroutine only (gotClose is read by the writer
	// after readerDone is closed).
	bucket    tokenBucket
	strikes   int
	fragments int
	gotClose  bool // the app sent its close frame

	impossible *logging.Throttle // refused moves in the log; nil until the first

	shown [shownOffers]shownOffer // the last offers written; used by the writer goroutine only

	received atomic.Int64
	sent     atomic.Int64
}

// reasonBufferFull ends a socket whose app stopped reading. It shares close
// code 1008 with misbehaving apps but has its own metric: a spike means bad
// mobile networks, not an attack.
const reasonBufferFull = "BUFFER_FULL: the app is not reading its messages"

var errTooManyFragments = errors.New("too many fragments in one message")

// peerClosed is the app's close frame, to be echoed.
type peerClosed struct {
	code   ws.StatusCode
	reason string
}

func (p peerClosed) Error() string { return fmt.Sprintf("closed by the app (%d)", p.code) }

func newConn(h *Hub, raw net.Conn, src io.Reader, claims auth.Claims, log *slog.Logger) *conn {
	now := time.Now()
	return &conn{
		hub: h, raw: raw, src: src, claims: claims, log: log, opened: now,
		out:        make(chan message, sendQueueSize),
		live:       make(chan []byte, 1),
		pong:       make(chan []byte, 1),
		stop:       make(chan struct{}),
		readerDone: make(chan struct{}),
		bucket:     newTokenBucket(h.opt.RateBurst, h.opt.RatePerSec, now),
	}
}

// close asks the writer to send a close frame with code (none for 0) and
// end the socket. Safe from any goroutine; only the first call counts.
func (c *conn) close(code ws.StatusCode, reason string) {
	c.stopOnce.Do(func() {
		c.closeCode, c.closeReason = code, reason
		close(c.stop)
	})
}

// moveIn tells the app to open a new socket after the given time, and ends
// this one MoveOverlap later. Without a wait it ends at once.
func (c *conn) moveIn(wait time.Duration) {
	const reason = "server restarting; reconnect"
	if wait <= 0 {
		c.close(ws.StatusGoingAway, reason)
		return
	}
	c.send(reconnectMessage(wait))
	time.AfterFunc(wait+c.hub.opt.MoveOverlap, func() { c.close(ws.StatusGoingAway, reason) })
}

// message is one text frame waiting for the writer.
type message struct {
	text  []byte
	offer *offer // set for a ride offer: see push.go
}

// send queues a message for the app.
func (c *conn) send(text []byte) bool { return c.queue(message{text: text}) == nil }

// queue hands m to the writer. A full queue means the app stopped reading (a
// dead radio, a 2G link, a deliberately slow client): it is disconnected with
// BUFFER_FULL rather than letting messages pile up in the pod's memory. The
// close frame bypasses the full queue.
func (c *conn) queue(m message) error {
	if c.stopped() {
		return ErrOffline // the queue is not read any more
	}
	select {
	case c.out <- m:
		return nil
	default:
		c.close(ws.StatusPolicyViolation, reasonBufferFull)
		return ErrBufferFull
	}
}

func (c *conn) stopped() bool {
	select {
	case <-c.stop:
		return true
	default:
		return false
	}
}

// --- writer --------------------------------------------------------------------

func (c *conn) writeLoop() {
	defer c.finish()
	defer c.recoverPanic("ws_writer_panicked")

	ping := time.NewTicker(c.hub.opt.PingInterval)
	defer ping.Stop()
	expiry := time.NewTimer(time.Until(c.claims.ExpiresAt))
	defer expiry.Stop()

	for {
		var err error
		select {
		case <-c.stop:
			c.sayGoodbye()
			return
		case m := <-c.out:
			if m.offer != nil {
				err = c.writeOffer(m)
			} else {
				err = c.writeText(m.text)
			}
		case text := <-c.live:
			err = c.writeText(text)
		case payload := <-c.pong:
			err = c.write(ws.OpPong, payload)
		case <-ping.C:
			err = c.write(ws.OpPing, nil)
		case <-expiry.C:
			c.close(CodeTokenExpired, "access token expired; reconnect with a fresh one")
		}
		if err != nil { // the app is gone or stopped reading for WriteTimeout
			c.close(0, "write failed: "+err.Error())
			return
		}
	}
}

// sayGoodbye sends the close frame and gives the app CloseGrace to answer
// with its own (the reader then ends), as RFC 6455 asks.
//
// When the reader ended for another reason (the gateway closed because of
// the app's own frame), the app may still be sending. Closing the
// connection over bytes nobody read makes the kernel reset it: the app's
// next write fails with "connection reset", and some phone network stacks
// then drop the close frame with its code. So the gateway stops sending
// (FIN: the app reads the close frame, then a clean end of stream) and
// drops what still arrives until the app hangs up, CloseGrace ends, or
// maxLingerBytes arrived (a client still pushing that much gets the reset).
func (c *conn) sayGoodbye() {
	if c.closeCode == 0 {
		return // the connection is gone: nobody to say goodbye to
	}
	if c.write(ws.OpClose, ws.NewCloseFrameBody(c.closeCode, c.closeReason)) != nil {
		return
	}
	grace := time.NewTimer(c.hub.opt.CloseGrace)
	defer grace.Stop()
	select {
	case <-c.readerDone:
	case <-grace.C:
		return // the app never answered
	}
	if c.gotClose {
		return // the app answered our close: nothing more will come
	}
	if half, ok := c.raw.(interface{ CloseWrite() error }); ok {
		_ = half.CloseWrite()
	}
	_ = c.raw.SetReadDeadline(time.Now().Add(c.hub.opt.CloseGrace))
	_, _ = io.Copy(io.Discard, io.LimitReader(c.src, maxLingerBytes)) // the reader has ended: src is ours
}

func (c *conn) writeText(text []byte) error {
	err := c.write(ws.OpText, text)
	if err == nil {
		c.sent.Add(1)
	}
	return err
}

var framePool = sync.Pool{New: func() any { b := make([]byte, 0, 512); return &b }}

// write sends one whole frame in one write call (header and payload
// together), within WriteTimeout. Only writeLoop calls it.
func (c *conn) write(op ws.OpCode, payload []byte) error {
	bp := framePool.Get().(*[]byte)
	buf := bytes.NewBuffer((*bp)[:0])
	_ = ws.WriteHeader(buf, ws.Header{Fin: true, OpCode: op, Length: int64(len(payload))})
	buf.Write(payload)
	_ = c.raw.SetWriteDeadline(time.Now().Add(c.hub.opt.WriteTimeout))
	_, err := c.raw.Write(buf.Bytes())
	*bp = buf.Bytes()[:0]
	framePool.Put(bp)
	return err
}

func (c *conn) finish() {
	_ = c.raw.Close()
	// Both before remove, which Hub.Shutdown waits for: a pod that stops has
	// deleted its entries (other services stop pushing to it) and logged
	// every ws_closed before ws_shutdown_complete.
	if reg := c.hub.opt.Registry; reg != nil {
		reg.Release(c.claims.UserID, c.id)
	}
	code := "none"
	if c.closeCode != 0 {
		code = strconv.Itoa(int(c.closeCode))
	}
	c.hub.opt.Metrics.Closed(code)
	if c.closeReason == reasonBufferFull {
		c.hub.opt.Metrics.BufferFull()
	}
	c.log.Info("ws_closed",
		"ws_close_code", int(c.closeCode), "ws_close_reason", c.closeReason,
		"duration_ms", time.Since(c.opened).Milliseconds(),
		"messages_in", c.received.Load(), "messages_out", c.sent.Load())
	c.hub.remove(c)
}

// A panic in one socket must not take down the other 20,000 on the pod.
func (c *conn) recoverPanic(event string) {
	if p := recover(); p != nil {
		c.log.Error(event, slog.Group("error", "message", fmt.Sprint(p), "stack_trace", string(debug.Stack())))
		c.close(ws.StatusInternalServerError, "internal error")
	}
}

// --- reader --------------------------------------------------------------------

var messagePool = sync.Pool{New: func() any { return new(bytes.Buffer) }}

func (c *conn) readLoop() {
	defer close(c.readerDone)
	defer c.recoverPanic("ws_reader_panicked")

	rd := &wsutil.Reader{
		Source:         c.src,
		State:          ws.StateServerSide, // checks RSV bits, client masking, control frame rules
		CheckUTF8:      true,
		MaxFrameSize:   MaxMessageBytes,
		MaxMessageSize: MaxMessageBytes, // the total of all fragments
		OnContinuation: func(ws.Header, io.Reader) error {
			if c.fragments++; c.fragments > maxFragments {
				return errTooManyFragments
			}
			return nil
		},
		// Control frames between fragments count against the rate limit too.
		OnIntermediate: func(h ws.Header, r io.Reader) error {
			if !c.allowFrame() {
				return c.overLimit()
			}
			return c.control(h, r)
		},
	}
	for {
		_ = c.raw.SetReadDeadline(time.Now().Add(c.hub.opt.PongWait))
		hdr, err := rd.NextFrame()
		if err != nil {
			c.close(closeFor(err))
			return
		}
		allowed := c.allowFrame()
		if hdr.OpCode.IsControl() {
			if allowed {
				err = c.control(hdr, rd) // reads the whole payload
			} else if err = rd.Discard(); err == nil {
				err = c.overLimit()
			}
			if err != nil {
				c.close(closeFor(err))
				return
			}
			continue
		}
		c.fragments = 0
		if hdr.OpCode == ws.OpBinary {
			c.close(ws.StatusUnsupportedData, "binary messages are not supported; send JSON text")
			return
		}
		if !allowed {
			if err := rd.Discard(); err != nil {
				c.close(closeFor(err))
				return
			}
			if err := c.overLimit(); err != nil {
				c.close(closeFor(err))
				return
			}
			continue
		}
		buf := messagePool.Get().(*bytes.Buffer)
		buf.Reset()
		if _, err := buf.ReadFrom(rd); err != nil { // across fragments, at most MaxMessageBytes
			messagePool.Put(buf)
			c.close(closeFor(err))
			return
		}
		c.received.Add(1)
		c.handle(buf.Bytes())
		messagePool.Put(buf)
	}
}

func (c *conn) allowFrame() bool {
	if c.bucket.allow(time.Now()) {
		c.strikes = 0
		return true
	}
	return false
}

var errRateLimited = errors.New("over the rate limit for too long")

// overLimit counts a refused frame; the first of a run gets an error reply.
func (c *conn) overLimit() error {
	c.strikes++
	c.hub.opt.Metrics.RateLimited()
	if c.strikes == 1 {
		c.send(errorReply(0, "RATE_LIMITED", "Too many messages: at most 1 per second."))
	}
	if c.strikes >= maxStrikes {
		return errRateLimited
	}
	return nil
}

// control handles ping, pong and close frames from the app.
func (c *conn) control(h ws.Header, payload io.Reader) error {
	body, err := io.ReadAll(io.LimitReader(payload, ws.MaxControlFramePayloadSize))
	if err != nil {
		return err
	}
	switch h.OpCode {
	case ws.OpPing:
		select { // only the newest ping needs an answer (RFC 6455 5.5.3)
		case c.pong <- body:
		default:
		}
	case ws.OpClose:
		code, reason := ws.ParseCloseFrameData(body)
		if len(body) > 0 {
			if err := ws.CheckCloseFrameData(code, reason); err != nil {
				return err // bad code or reason: protocol error
			}
		}
		if code == 0 {
			code = ws.StatusNormalClosure
		}
		c.gotClose = true
		return peerClosed{code: code, reason: reason}
	}
	return nil // a pong: the read deadline was already extended
}

// closeFor maps a read error to the close code the app gets.
func closeFor(err error) (ws.StatusCode, string) {
	var peer peerClosed
	var netErr net.Error
	var protocol ws.ProtocolError
	switch {
	case errors.As(err, &peer):
		return peer.code, ""
	case errors.Is(err, errRateLimited), errors.Is(err, errTooManyFragments):
		return ws.StatusPolicyViolation, err.Error()
	case errors.Is(err, wsutil.ErrFrameTooLarge), errors.Is(err, wsutil.ErrMessageTooLarge):
		return ws.StatusMessageTooBig, fmt.Sprintf("messages are limited to %d bytes", MaxMessageBytes)
	case errors.Is(err, wsutil.ErrInvalidUTF8):
		return ws.StatusInvalidFramePayloadData, "text is not valid UTF-8"
	case errors.As(err, &netErr) && netErr.Timeout():
		return 0, "no frame within the heartbeat window"
	case errors.Is(err, io.EOF), errors.Is(err, io.ErrUnexpectedEOF), errors.Is(err, net.ErrClosed), errors.As(err, &netErr):
		return 0, "connection lost"
	case errors.As(err, &protocol):
		return ws.StatusProtocolError, protocol.Error()
	default: // malformed header and similar
		return ws.StatusProtocolError, err.Error()
	}
}

// answer counts a message under its result and queues the reply.
func (c *conn) answer(result string, reply []byte) {
	c.hub.opt.Metrics.Message(result)
	c.send(reply)
}

// handle runs one message from the app.
func (c *conn) handle(msg []byte) {
	var m inbound
	if err := json.Unmarshal(msg, &m); err != nil {
		c.answer("BAD_JSON", errorReply(0, "BAD_JSON", "Each message must be one JSON object."))
		return
	}
	switch m.Type {
	case "location":
		if c.claims.Role != "DRIVER" {
			c.answer("FORBIDDEN", errorReply(m.Seq, "FORBIDDEN", "Only drivers send locations."))
			return
		}
		if reason := checkLocation(m); reason != "" {
			c.answer("INVALID_LOCATION", errorReply(m.Seq, "INVALID_LOCATION", reason))
			return
		}
		c.store(m)
	default:
		c.answer("UNKNOWN_TYPE", errorReply(m.Seq, "UNKNOWN_TYPE", "Unknown message type."))
	}
}

// store passes a checked location on and tells the app how it went. The
// position itself is never logged.
func (c *conn) store(m inbound) {
	err := c.hub.opt.Sink.Publish(c.hub.ctx, location.Ping{DriverID: c.claims.UserID, CityID: c.claims.CityID,
		Lat: *m.Lat, Lng: *m.Lng, Heading: m.Heading, SpeedMps: m.SpeedMps, AccuracyM: m.AccuracyM, ImpactG: m.ImpactG})
	var impossible location.ImpossibleMove
	switch {
	case err == nil:
		c.answer("ack", ack(m.Seq))
	case errors.Is(err, location.ErrNotOnline):
		c.answer("NOT_ONLINE", errorReply(m.Seq, "NOT_ONLINE", "You are not online; positions are not used. Go online first."))
	case errors.As(err, &impossible):
		if c.impossible == nil {
			c.impossible = logging.NewThrottle(time.Minute)
		}
		if ok, held := c.impossible.Allow(); ok {
			c.log.Warn("location_impossible_move", "moved_m", impossible.Metres,
				"allowed_m", impossible.AllowedMetres, "similar_moves_not_logged", held)
		}
		// No accusation: a bad GPS fix looks the same as a fake one.
		c.answer("IMPOSSIBLE_MOVE", errorReply(m.Seq, "IMPOSSIBLE_MOVE",
			"Too far from your last position to be real. Check your GPS; keep sending."))
	default:
		if ok, held := c.hub.notStored.Allow(); ok { // one line per period for the pod, not one per driver
			c.log.Warn("location_not_stored", "error", err, "similar_failures_not_logged", held)
		}
		c.answer("UNAVAILABLE", errorReply(m.Seq, "UNAVAILABLE", "Location not saved; send the next one."))
	}
}
