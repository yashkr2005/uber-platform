// Package rpc is the gateway's internal gRPC server (GRPC_PORT, 9090):
// core-platform calls it to push ride offers and trip updates down a user's
// socket, to start and stop live tracking, and to close the socket of a user who
// was logged out. The contract is
// api/proto/dispatch/v1/dispatch.proto.
//
// It is not for the apps: Envoy never routes to it, and every call needs the
// services' shared token. Without it, anyone on the internal network could
// show a driver a false offer or follow a driver around.
package rpc

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"path"
	"runtime/debug"
	"strings"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/grpclog"
	"google.golang.org/grpc/keepalive"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/peer"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/types/known/timestamppb"

	dispatchv1 "github.com/yashkr2005/uber-platform/services/location-gateway/gen/dispatch/v1"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/socket"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/tracing"
)

const (
	maxCall         = 5 * time.Second // for a caller that forgot its deadline
	maxRequestBytes = 16 << 10        // an offer is about 300 bytes
	refusedLogEvery = 20 * time.Second
)

// Sockets are the users' sockets on this pod (socket.Hub).
type Sockets interface {
	Offer(ctx context.Context, driverID, offerID string, text []byte) (time.Time, error)
	Send(userID string, text []byte) error
	End(userID string, generation int64) error
}

// Tracking decides who sees a driver's live position (tracking.Tracker).
type Tracking interface {
	Start(ctx context.Context, tripID, driverID, riderID string) (bool, error)
	Stop(ctx context.Context, tripID, driverID string) error
}

// Options configures a Server. All fields are required.
type Options struct {
	Token    logging.Secret // what callers must present
	Before   logging.Secret // accepted too while the token is being changed; may be empty
	TLS      *tls.Config    // who may call at all: core-platform, by its certificate
	Pod      string         // name of this pod, in every answer
	Log      *slog.Logger
	Sockets  Sockets
	Tracking Tracking
	Tracer   *tracing.Tracer
	Count    func(method, result string)
}

// Server answers core-platform's calls.
type Server struct {
	dispatchv1.UnimplementedLocationGatewayServiceServer
	opt     Options
	tokens  [][sha256.Size]byte
	refused *logging.Throttle
	grpc    *grpc.Server
}

// New returns a Server; call Serve.
func New(o Options) *Server {
	s := &Server{opt: o, refused: logging.NewThrottle(refusedLogEvery)}
	for _, token := range []logging.Secret{o.Token, o.Before} {
		if token != "" {
			s.tokens = append(s.tokens, sha256.Sum256([]byte(token.Reveal())))
		}
	}
	options := []grpc.ServerOption{
		grpc.UnaryInterceptor(s.around),
		grpc.MaxRecvMsgSize(maxRequestBytes),
		grpc.MaxConcurrentStreams(1000),
		grpc.ConnectionTimeout(5 * time.Second), // for the HTTP/2 handshake
		// Notice a caller that vanished without closing its connection ...
		grpc.KeepaliveParams(keepalive.ServerParameters{Time: 30 * time.Second, Timeout: 10 * time.Second}),
		// ... and let callers check on us too. By default gRPC treats a ping
		// more often than every 5 minutes as an attack and hangs up.
		grpc.KeepaliveEnforcementPolicy(keepalive.EnforcementPolicy{MinTime: 10 * time.Second, PermitWithoutStream: true}),
	}
	if o.TLS != nil {
		options = append(options, grpc.Creds(credentials.NewTLS(o.TLS)))
	}
	s.grpc = grpc.NewServer(options...)
	dispatchv1.RegisterLocationGatewayServiceServer(s.grpc, s)
	return s
}

// UseLogger sends gRPC's own errors to the gateway's JSON log instead of plain
// text on stderr.
func UseLogger(log *slog.Logger) {
	errs := slog.NewLogLogger(log.Handler(), slog.LevelError).Writer()
	grpclog.SetLoggerV2(grpclog.NewLoggerV2(io.Discard, io.Discard, errs))
}

// Serve answers calls on ln until Shutdown.
func (s *Server) Serve(ln net.Listener) error { return s.grpc.Serve(ln) }

// Shutdown refuses new calls and lets the running ones finish until ctx ends.
func (s *Server) Shutdown(ctx context.Context) error {
	done := make(chan struct{})
	go func() {
		s.grpc.GracefulStop()
		close(done)
	}()
	select {
	case <-done:
		return nil
	case <-ctx.Done():
		s.grpc.Stop() // also ends GracefulStop
		<-done
		return ctx.Err()
	}
}

// around runs every call: token, time limit, panics, metrics, one log line.
func (s *Server) around(ctx context.Context, req any, info *grpc.UnaryServerInfo, handler grpc.UnaryHandler) (resp any, err error) {
	start, method := time.Now(), path.Base(info.FullMethod)
	traced := func(string, string, bool) {} // not for a caller without our token
	defer func() {
		if p := recover(); p != nil { // gRPC would let it end the process, and with it every socket
			s.opt.Log.Error("grpc_panicked", "method", method,
				slog.Group("error", "message", fmt.Sprint(p), "stack_trace", string(debug.Stack())))
			resp, err = nil, status.Error(codes.Internal, "internal error")
		}
		result := resultOf(resp, err)
		s.opt.Count(method, result)
		traced(result, tripOf(req), err != nil)
		if status.Code(err) != codes.Unauthenticated {
			fields := append(idsOf(req), "method", method, "result", result, "duration_ms", time.Since(start).Milliseconds())
			if id := tracing.ID(ctx); id != "" {
				fields = append(fields, "trace_id", id)
			}
			s.opt.Log.Info("grpc_call_completed", fields...)
		}
	}()
	if !s.authorized(ctx) {
		if ok, held := s.refused.Allow(); ok {
			from := "unknown"
			if p, ok := peer.FromContext(ctx); ok {
				from = p.Addr.String()
			}
			s.opt.Log.Warn("grpc_token_rejected", "method", method, "caller", from, "similar_calls_not_logged", held)
		}
		return nil, status.Error(codes.Unauthenticated, "a valid service token is required")
	}
	ctx, traced = s.opt.Tracer.Call(ctx, method)
	limited, cancel := context.WithTimeout(ctx, maxCall)
	defer cancel()
	return handler(limited, req)
}

// authorized compares hashes, so the time it takes tells a caller neither the
// token's length nor how much of a guess was right.
func (s *Server) authorized(ctx context.Context) bool {
	md, _ := metadata.FromIncomingContext(ctx)
	values := md.Get("authorization")
	if len(values) != 1 {
		return false
	}
	token, ok := strings.CutPrefix(values[0], "Bearer ")
	got := sha256.Sum256([]byte(token))
	known := 0
	for _, token := range s.tokens {
		known |= subtle.ConstantTimeCompare(got[:], token[:])
	}
	return ok && known == 1
}

// PushRideOffer shows an offer card to a driver.
func (s *Server) PushRideOffer(ctx context.Context, req *dispatchv1.PushRideOfferRequest) (*dispatchv1.PushRideOfferResponse, error) {
	if err := checkOffer(req); err != nil {
		return nil, status.Error(codes.InvalidArgument, err.Error())
	}
	expiresAt := req.GetExpiresAt().AsTime()
	answer := func(st dispatchv1.DeliveryStatus) (*dispatchv1.PushRideOfferResponse, error) {
		return &dispatchv1.PushRideOfferResponse{Status: st, PodId: s.opt.Pod}, nil
	}
	left := time.Until(expiresAt)
	if left <= 0 {
		return answer(dispatchv1.DeliveryStatus_DELIVERY_STATUS_EXPIRED)
	}
	offerCtx, cancel := context.WithDeadline(ctx, expiresAt)
	defer cancel()
	at, err := s.opt.Sockets.Offer(offerCtx, req.GetDriverId(), req.GetOfferId(), offerFrame(req, left))
	switch {
	case err == nil:
		return &dispatchv1.PushRideOfferResponse{Status: dispatchv1.DeliveryStatus_DELIVERY_STATUS_DELIVERED, PodId: s.opt.Pod,
			DeliveredAt: timestamppb.New(at)}, nil
	case errors.Is(err, socket.ErrOffline):
		return answer(dispatchv1.DeliveryStatus_DELIVERY_STATUS_OFFLINE)
	case errors.Is(err, socket.ErrBufferFull):
		return answer(dispatchv1.DeliveryStatus_DELIVERY_STATUS_BUFFER_FULL)
	case errors.Is(err, socket.ErrNotADriver):
		return nil, status.Error(codes.FailedPrecondition, err.Error())
	case ctx.Err() == nil && offerCtx.Err() != nil: // waited behind a slow connection until it expired
		return answer(dispatchv1.DeliveryStatus_DELIVERY_STATUS_EXPIRED)
	}
	return nil, status.FromContextError(err).Err() // the caller gave up
}

// PushTripEvent sends one trip update to a rider or driver.
func (s *Server) PushTripEvent(_ context.Context, req *dispatchv1.PushTripEventRequest) (*dispatchv1.PushTripEventResponse, error) {
	text, err := eventFrame(req)
	if err != nil {
		return nil, status.Error(codes.InvalidArgument, err.Error())
	}
	st := dispatchv1.DeliveryStatus_DELIVERY_STATUS_DELIVERED
	switch err := s.opt.Sockets.Send(req.GetTargetUserId(), text); {
	case errors.Is(err, socket.ErrBufferFull):
		st = dispatchv1.DeliveryStatus_DELIVERY_STATUS_BUFFER_FULL
	case err != nil:
		st = dispatchv1.DeliveryStatus_DELIVERY_STATUS_OFFLINE
	}
	return &dispatchv1.PushTripEventResponse{Status: st, PodId: s.opt.Pod}, nil
}

// SyncTripTracking starts or stops showing a driver's position to the rider.
func (s *Server) SyncTripTracking(ctx context.Context, req *dispatchv1.SyncTripTrackingRequest) (*dispatchv1.SyncTripTrackingResponse, error) {
	if err := checkTracking(req); err != nil {
		return nil, status.Error(codes.InvalidArgument, err.Error())
	}
	done, err := true, error(nil)
	if req.GetActive() {
		done, err = s.opt.Tracking.Start(ctx, req.GetTripId(), req.GetDriverId(), req.GetRiderId())
	} else {
		err = s.opt.Tracking.Stop(ctx, req.GetTripId(), req.GetDriverId())
	}
	if err != nil {
		s.opt.Log.Warn("tracking_not_saved", "error", err, "trip_id", req.GetTripId(), "active", req.GetActive())
		return nil, status.Error(codes.Unavailable, "not saved; call again")
	}
	return &dispatchv1.SyncTripTrackingResponse{Acknowledged: done, PodId: s.opt.Pod}, nil
}

// EndSession closes a user's socket if it belongs to a login that was ended.
func (s *Server) EndSession(_ context.Context, req *dispatchv1.EndSessionRequest) (*dispatchv1.EndSessionResponse, error) {
	if !uuid.MatchString(req.GetUserId()) || req.GetGeneration() < 1 {
		return nil, status.Error(codes.InvalidArgument, "user_id must be a UUID and generation at least 1")
	}
	st := dispatchv1.DeliveryStatus_DELIVERY_STATUS_DELIVERED
	if err := s.opt.Sockets.End(req.GetUserId(), req.GetGeneration()); err != nil {
		st = dispatchv1.DeliveryStatus_DELIVERY_STATUS_OFFLINE
	}
	return &dispatchv1.EndSessionResponse{Status: st, PodId: s.opt.Pod}, nil
}

// resultOf names a call's outcome for metrics and logs: the delivery status,
// OK or REFUSED for tracking, else the gRPC error.
func resultOf(resp any, err error) string {
	if err != nil {
		if name, ok := errorNames[status.Code(err)]; ok {
			return name
		}
		return status.Code(err).String()
	}
	switch r := resp.(type) {
	case interface {
		GetStatus() dispatchv1.DeliveryStatus
	}:
		return strings.TrimPrefix(r.GetStatus().String(), "DELIVERY_STATUS_")
	case *dispatchv1.SyncTripTrackingResponse:
		if !r.GetAcknowledged() {
			return "REFUSED"
		}
	}
	return "OK"
}

var errorNames = map[codes.Code]string{
	codes.Unauthenticated: "UNAUTHENTICATED", codes.InvalidArgument: "INVALID_ARGUMENT",
	codes.FailedPrecondition: "FAILED_PRECONDITION", codes.DeadlineExceeded: "DEADLINE_EXCEEDED",
	codes.Canceled: "CANCELLED", codes.Unavailable: "UNAVAILABLE", codes.Internal: "INTERNAL",
}

// tripOf is for the trace. Like in the log, only what has the form of an ID.
func tripOf(req any) string {
	if r, ok := req.(interface{ GetTripId() string }); ok && uuid.MatchString(r.GetTripId()) {
		return r.GetTripId()
	}
	return ""
}

// idsOf returns the log attributes that say which trip and user a call was
// about. Everything else in a request (addresses, names, the PIN) stays out of
// the log.
func idsOf(req any) []any {
	var ids []any
	add := func(name, id string) {
		if uuid.MatchString(id) {
			ids = append(ids, name, id)
		}
	}
	if r, ok := req.(interface{ GetTripId() string }); ok {
		add("trip_id", r.GetTripId())
	}
	switch r := req.(type) {
	case *dispatchv1.PushTripEventRequest:
		add("user_id", r.GetTargetUserId())
	case *dispatchv1.EndSessionRequest:
		add("user_id", r.GetUserId())
	case interface{ GetDriverId() string }:
		add("user_id", r.GetDriverId())
	}
	return ids
}
