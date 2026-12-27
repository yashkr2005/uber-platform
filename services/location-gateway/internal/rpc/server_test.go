package rpc

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"math"
	"net"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"go.opentelemetry.io/otel/sdk/trace/tracetest"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/grpclog"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
	"google.golang.org/grpc/test/bufconn"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"

	dispatchv1 "github.com/yashkr2005/uber-platform/services/location-gateway/gen/dispatch/v1"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/socket"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/tracing"
)

const (
	token   = "0123456789abcdef0123456789abcdef"
	offerID = "01a26b93-0000-7000-8000-000000000001"
	tripID  = "01a26b92-b0d0-7c3e-8b5d-41f0a9e6c218"
	driver  = "01a26b44-75b8-7a10-9f3e-2d5c8e1b4a07"
	rider   = "01a26b37-3958-7b55-8a21-6f0e93c7d2b4"
)

// fakeSockets records what was pushed and answers with err.
type fakeSockets struct {
	mu     sync.Mutex
	user   string
	offer  string
	text   string
	err    error
	onPush func(context.Context) error
}

func (f *fakeSockets) Offer(ctx context.Context, driverID, offerID string, text []byte) (time.Time, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.user, f.offer, f.text = driverID, offerID, string(text)
	if f.onPush != nil {
		return time.Time{}, f.onPush(ctx)
	}
	return time.UnixMilli(1798254935994), f.err
}

func (f *fakeSockets) Send(userID string, text []byte) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.user, f.text = userID, string(text)
	return f.err
}

func (f *fakeSockets) End(userID string, generation int64) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.user, f.text = userID, strconv.FormatInt(generation, 10)
	return f.err
}

type fakeTracking struct {
	call  string
	ended bool
	err   error
}

func (f *fakeTracking) Start(_ context.Context, trip, driver, rider string) (bool, error) {
	f.call = strings.Join([]string{"start", trip, driver, rider}, " ")
	return !f.ended && f.err == nil, f.err
}

func (f *fakeTracking) Stop(_ context.Context, trip, driver string) error {
	f.call = strings.Join([]string{"stop", trip, driver}, " ")
	return f.err
}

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

type env struct {
	srv      *Server
	client   dispatchv1.LocationGatewayServiceClient
	sockets  *fakeSockets
	tracking *fakeTracking
	logs     *syncBuffer
	spans    *tracetest.InMemoryExporter
	tracer   *tracing.Tracer
	served   chan error

	mu      sync.Mutex
	results []string
}

func (e *env) counted() string {
	e.mu.Lock()
	defer e.mu.Unlock()
	return strings.Join(e.results, " ")
}

func setup(t *testing.T, change ...func(*Options)) *env {
	t.Helper()
	e := &env{sockets: &fakeSockets{}, tracking: &fakeTracking{}, logs: &syncBuffer{}, spans: tracetest.NewInMemoryExporter(), served: make(chan error, 1)}
	e.tracer = tracing.To(e.spans, "gw", "gw-1")
	o := options(e)
	for _, c := range change {
		c(&o)
	}
	e.srv = New(o)
	ln := bufconn.Listen(1 << 20)
	go func() { e.served <- e.srv.Serve(ln) }()
	conn, err := grpc.NewClient("passthrough:///gw", grpc.WithTransportCredentials(insecure.NewCredentials()),
		grpc.WithContextDialer(func(ctx context.Context, _ string) (net.Conn, error) { return ln.DialContext(ctx) }))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close(); e.srv.grpc.Stop() })
	e.client = dispatchv1.NewLocationGatewayServiceClient(conn)
	return e
}

func authed(t *testing.T, d time.Duration) context.Context {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), d)
	t.Cleanup(cancel)
	return metadata.AppendToOutgoingContext(ctx, "authorization", "Bearer "+token)
}

func options(e *env) Options {
	return Options{Token: token, Pod: "gw-1", Log: logging.New(e.logs, "gw", "gw-1", slog.LevelDebug),
		Sockets: e.sockets, Tracking: e.tracking, Tracer: e.tracer, Count: func(method, result string) {
			e.mu.Lock()
			defer e.mu.Unlock()
			e.results = append(e.results, method+"="+result)
		}}
}

func anOffer(expires time.Time) *dispatchv1.PushRideOfferRequest {
	return &dispatchv1.PushRideOfferRequest{OfferId: offerID, TripId: tripID, DriverId: driver,
		PickupLat: 12.9716, PickupLng: 77.5946, PickupAddress: "MG Road Metro", DropLat: 13.1986, DropLng: 77.7066, DropAddress: "Airport T2",
		EstimatedFareMinorUnits: 24500, Currency: "INR", PickupEtaSeconds: 240, ExpiresAt: timestamppb.New(expires)}
}

// --- who may call ----------------------------------------------------------------

func TestEveryCallNeedsTheToken(t *testing.T) {
	e := setup(t)
	for name, values := range map[string][]string{
		"none":              nil,
		"wrong":             {"Bearer 0123456789abcdef0123456789abcdeX"},
		"empty":             {"Bearer "},
		"start of it":       {"Bearer " + token[:31]},
		"without Bearer":    {token},
		"another scheme":    {"Basic " + token},
		"right among wrong": {"Bearer guess", "Bearer " + token},
	} {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		for _, v := range values {
			ctx = metadata.AppendToOutgoingContext(ctx, "authorization", v)
		}
		_, err1 := e.client.PushRideOffer(ctx, anOffer(time.Now().Add(time.Minute)))
		_, err2 := e.client.PushTripEvent(ctx, &dispatchv1.PushTripEventRequest{})
		_, err3 := e.client.SyncTripTracking(ctx, &dispatchv1.SyncTripTrackingRequest{TripId: tripID, DriverId: driver, RiderId: rider, Active: true})
		_, err4 := e.client.EndSession(ctx, &dispatchv1.EndSessionRequest{UserId: driver, Generation: 1})
		cancel()
		for _, err := range []error{err1, err2, err3, err4} {
			if status.Code(err) != codes.Unauthenticated {
				t.Errorf("token %s: %v", name, err)
			}
		}
	}
	if e.sockets.user != "" || e.tracking.call != "" {
		t.Fatal("a call without the token did something")
	}
	if n := strings.Count(e.logs.String(), "grpc_token_rejected"); n != 1 {
		t.Fatalf("%d log lines for 28 refused calls, want 1", n)
	}
	if strings.Contains(e.logs.String(), token[:16]) {
		t.Fatal("a token reached the logs")
	}
	if got := e.counted(); strings.Count(got, "=UNAUTHENTICATED") != 28 {
		t.Fatalf("counted %s", got)
	}
}

// core-platform names the trace of the ride; our part of the work goes into it.
func TestACallIsAPartOfTheRidesTrace(t *testing.T) {
	e := setup(t)
	const traceID = "0af7651916cd43dd8448eb211c80319c"
	traced := func(ctx context.Context) context.Context {
		return metadata.AppendToOutgoingContext(ctx, "traceparent", "00-"+traceID+"-b7ad6b7169203331-01")
	}
	if _, err := e.client.PushRideOffer(traced(authed(t, 5*time.Second)), anOffer(time.Now().Add(15*time.Second))); err != nil {
		t.Fatal(err)
	}
	if _, err := e.client.PushRideOffer(traced(authed(t, 5*time.Second)), &dispatchv1.PushRideOfferRequest{TripId: "+919876543210"}); err == nil {
		t.Fatal("an offer without anything was taken")
	}
	if _, err := e.client.PushRideOffer(traced(context.Background()), anOffer(time.Now().Add(15*time.Second))); err == nil {
		t.Fatal("no token")
	}
	if _, err := e.client.PushRideOffer(authed(t, 5*time.Second), anOffer(time.Now().Add(15*time.Second))); err != nil {
		t.Fatal(err)
	}
	if n := strings.Count(e.logs.String(), `"trace_id":"`+traceID+`"`); n != 2 {
		t.Errorf("trace_id in %d log lines: %s", n, e.logs.String())
	}
	if err := e.tracer.ForceFlush(context.Background()); err != nil {
		t.Fatal(err)
	}
	var got []string
	for _, s := range e.spans.GetSpans() {
		line := s.Name + " " + s.SpanContext.TraceID().String()
		for _, a := range s.Attributes {
			line += " " + string(a.Key) + "=" + a.Value.AsString()
		}
		got = append(got, line)
	}
	want := []string{"PushRideOffer " + traceID + " result=DELIVERED trip_id=" + tripID, "PushRideOffer " + traceID + " result=INVALID_ARGUMENT"}
	if !slices.Equal(got, want) {
		t.Errorf("spans\n%q, want (nothing for a caller without the token, and no number)\n%q", got, want)
	}
}

// --- ride offers -------------------------------------------------------------------

func TestAnOfferReachesTheDriversApp(t *testing.T) {
	e := setup(t)
	resp, err := e.client.PushRideOffer(authed(t, 5*time.Second), anOffer(time.Now().Add(15*time.Second)))
	if err != nil {
		t.Fatal(err)
	}
	if resp.GetStatus() != dispatchv1.DeliveryStatus_DELIVERY_STATUS_DELIVERED || resp.GetPodId() != "gw-1" ||
		resp.GetDeliveredAt().AsTime().UnixMilli() != 1798254935994 {
		t.Fatalf("got %v", resp)
	}
	if e.sockets.user != driver || e.sockets.offer != offerID {
		t.Fatalf("offer %s for %s", e.sockets.offer, e.sockets.user)
	}
	var got rideOffer
	if err := json.Unmarshal([]byte(e.sockets.text), &got); err != nil {
		t.Fatal(err)
	}
	if got.ExpiresInMs < 14_000 || got.ExpiresInMs > 15_000 {
		t.Fatalf("the countdown starts at %d ms, want just under 15,000", got.ExpiresInMs)
	}
	want := `{"type":"ride_offer","offer_id":"` + offerID + `","trip_id":"` + tripID + `","pickup":{"lat":12.9716,"lng":77.5946,"address":"MG Road Metro"},` +
		`"drop":{"lat":13.1986,"lng":77.7066,"address":"Airport T2"},"fare_minor_units":24500,"currency":"INR","pickup_eta_seconds":240,"expires_in_ms":`
	if !strings.HasPrefix(e.sockets.text, want) {
		t.Fatalf("got  %s\nwant %s...", e.sockets.text, want)
	}
	// The log says which offer went where, not whose address it was.
	logs := e.logs.String()
	if !strings.Contains(logs, `"grpc_call_completed"`) || !strings.Contains(logs, tripID) || !strings.Contains(logs, driver) ||
		!strings.Contains(logs, `"result":"DELIVERED"`) {
		t.Fatalf("log: %s", logs)
	}
	if strings.Contains(logs, "MG Road") || strings.Contains(logs, "12.9716") {
		t.Fatal("the rider's address reached the logs")
	}
}

func TestWhatBecomesOfAnOffer(t *testing.T) {
	const (
		offline = dispatchv1.DeliveryStatus_DELIVERY_STATUS_OFFLINE
		full    = dispatchv1.DeliveryStatus_DELIVERY_STATUS_BUFFER_FULL
		expired = dispatchv1.DeliveryStatus_DELIVERY_STATUS_EXPIRED
	)
	waits := func(ctx context.Context) error { <-ctx.Done(); return ctx.Err() } // a slow connection
	for _, tc := range []struct {
		name     string
		err      error
		onPush   func(context.Context) error
		expires  time.Duration
		deadline time.Duration
		want     dispatchv1.DeliveryStatus
		code     codes.Code
		counted  string
	}{
		{"not on this pod", socket.ErrOffline, nil, time.Minute, 5 * time.Second, offline, codes.OK, "OFFLINE"},
		{"phone does not read", socket.ErrBufferFull, nil, time.Minute, 5 * time.Second, full, codes.OK, "BUFFER_FULL"},
		{"late", nil, nil, -time.Millisecond, 5 * time.Second, expired, codes.OK, "EXPIRED"},
		{"expires behind a slow connection", nil, waits, 100 * time.Millisecond, 5 * time.Second, expired, codes.OK, "EXPIRED"},
		{"caller gives up", nil, waits, time.Minute, 100 * time.Millisecond, 0, codes.DeadlineExceeded, ""},
		{"a rider", socket.ErrNotADriver, nil, time.Minute, 5 * time.Second, 0, codes.FailedPrecondition, "FAILED_PRECONDITION"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			e := setup(t)
			e.sockets.err, e.sockets.onPush = tc.err, tc.onPush
			resp, err := e.client.PushRideOffer(authed(t, tc.deadline), anOffer(time.Now().Add(tc.expires)))
			if status.Code(err) != tc.code || resp.GetStatus() != tc.want {
				t.Fatalf("got %v %v, want %v %v", resp.GetStatus(), err, tc.want, tc.code)
			}
			if resp.GetDeliveredAt() != nil {
				t.Fatal("delivered_at is set although nothing was delivered")
			}
			if tc.expires < 0 && e.sockets.user != "" {
				t.Fatal("an expired offer went to the driver's socket")
			}
			if tc.counted != "" && e.counted() != "PushRideOffer="+tc.counted {
				t.Fatalf("counted %s", e.counted())
			}
		})
	}
}

// How the token is changed without a refused call: the gateways first take both, then
// core-platform uses the new one, then the old one goes.
func TestWhileTheTokenIsChangedBothAreAccepted(t *testing.T) {
	const next = "fedcba9876543210fedcba9876543210"
	call := func(e *env, token string) codes.Code {
		ctx := metadata.AppendToOutgoingContext(context.Background(), "authorization", "Bearer "+token)
		_, err := e.client.EndSession(ctx, &dispatchv1.EndSessionRequest{UserId: driver, Generation: 1})
		return status.Code(err)
	}
	during := setup(t, func(o *Options) { o.Token, o.Before = next, token })
	after := setup(t, func(o *Options) { o.Token = next })
	if a, b := call(during, token), call(during, next); a != codes.OK || b != codes.OK {
		t.Errorf("during the change: old %v, new %v", a, b)
	}
	if a, b := call(after, token), call(after, next); a != codes.Unauthenticated || b != codes.OK {
		t.Errorf("after it: old %v, new %v", a, b)
	}
	// "No second token" must not mean "an empty one".
	if got := call(after, ""); got != codes.Unauthenticated {
		t.Errorf("an empty token: %v", got)
	}
}

// A caller that forgot its deadline does not hold a call open for as long as
// the offer lasts.
func TestACallHasATimeLimit(t *testing.T) {
	e := setup(t)
	var limit time.Duration
	e.sockets.onPush = func(ctx context.Context) error {
		d, _ := ctx.Deadline()
		limit = time.Until(d)
		return socket.ErrOffline
	}
	ctx := metadata.AppendToOutgoingContext(context.Background(), "authorization", "Bearer "+token)
	if _, err := e.client.PushRideOffer(ctx, anOffer(time.Now().Add(time.Hour))); err != nil {
		t.Fatal(err)
	}
	if limit <= 0 || limit > maxCall {
		t.Fatalf("limit %v, want at most %v", limit, maxCall)
	}
}

func TestBadOffersAreRefused(t *testing.T) {
	e := setup(t)
	for field, spoil := range map[string]func(*dispatchv1.PushRideOfferRequest){
		"offer_id":   func(r *dispatchv1.PushRideOfferRequest) { r.OfferId = "" },
		"trip_id":    func(r *dispatchv1.PushRideOfferRequest) { r.TripId = "42" },
		"driver_id":  func(r *dispatchv1.PushRideOfferRequest) { r.DriverId = strings.ToUpper(driver) },
		"expires_at": func(r *dispatchv1.PushRideOfferRequest) { r.ExpiresAt = nil },
		"pickup":     func(r *dispatchv1.PushRideOfferRequest) { r.PickupLat = math.NaN() },
		"drop":       func(r *dispatchv1.PushRideOfferRequest) { r.DropLat, r.DropLng = 0, 0 },
		"fare":       func(r *dispatchv1.PushRideOfferRequest) { r.EstimatedFareMinorUnits = -1 },
		"currency":   func(r *dispatchv1.PushRideOfferRequest) { r.Currency = "₹" },
	} {
		r := anOffer(time.Now().Add(time.Minute))
		spoil(r)
		_, err := e.client.PushRideOffer(authed(t, 5*time.Second), r)
		if status.Code(err) != codes.InvalidArgument || !strings.Contains(err.Error(), field) {
			t.Errorf("%s: %v", field, err)
		}
	}
	if e.sockets.user != "" {
		t.Fatal("a bad offer went to the driver's socket")
	}
}

// --- trip updates ------------------------------------------------------------------

var timestamps = regexp.MustCompile(`"@timestamp":"[^"]*"`)

func TestEveryTripEventReachesTheApp(t *testing.T) {
	at := timestamppb.New(time.UnixMilli(1798254935994))
	head := `,"event_id":"` + offerID + `","trip_id":"` + tripID + `"`
	for _, tc := range []struct {
		req  *dispatchv1.PushTripEventRequest
		want string
	}{
		{&dispatchv1.PushTripEventRequest{Event: &dispatchv1.PushTripEventRequest_DriverAssigned{DriverAssigned: &dispatchv1.DriverAssigned{
			DriverId: driver, DriverName: "Ravi Kumar", VehiclePlate: "KA01AB1234", VehicleModel: "Swift", RidePin: "4821"}}},
			`{"type":"driver_assigned"` + head + `,"driver_id":"` + driver + `","driver_name":"Ravi Kumar","vehicle_plate":"KA01AB1234","vehicle_model":"Swift","pickup_eta_seconds":0,"ride_pin":"4821"}`},
		{&dispatchv1.PushTripEventRequest{Event: &dispatchv1.PushTripEventRequest_DriverArrived{DriverArrived: &dispatchv1.DriverArrived{ArrivedAt: at}}},
			`{"type":"driver_arrived"` + head + `,"at_ms":1798254935994}`},
		{&dispatchv1.PushTripEventRequest{Event: &dispatchv1.PushTripEventRequest_TripStarted{TripStarted: &dispatchv1.TripStarted{StartedAt: at}}},
			`{"type":"trip_started"` + head + `,"at_ms":1798254935994}`},
		{&dispatchv1.PushTripEventRequest{Event: &dispatchv1.PushTripEventRequest_TripCompleted{TripCompleted: &dispatchv1.TripCompleted{Currency: "INR"}}},
			`{"type":"trip_completed"` + head + `,"fare_minor_units":0,"currency":"INR"}`}, // a free ride still shows its price
		{&dispatchv1.PushTripEventRequest{Event: &dispatchv1.PushTripEventRequest_TripCancelled{TripCancelled: &dispatchv1.TripCancelled{
			CancelledBy: dispatchv1.CancelledBy_CANCELLED_BY_DRIVER, Reason: "FLAT_TYRE"}}},
			`{"type":"trip_cancelled"` + head + `,"cancelled_by":"DRIVER","reason":"FLAT_TYRE"}`},
		{&dispatchv1.PushTripEventRequest{Event: &dispatchv1.PushTripEventRequest_TripCancelled{TripCancelled: &dispatchv1.TripCancelled{
			CancelledBy: dispatchv1.CancelledBy_CANCELLED_BY_DRIVER, Reason: "RIDER_NOT_THERE", FeeMinorUnits: 3000, Currency: "INR"}}},
			`{"type":"trip_cancelled"` + head + `,"fare_minor_units":3000,"currency":"INR","cancelled_by":"DRIVER","reason":"RIDER_NOT_THERE"}`},
		{&dispatchv1.PushTripEventRequest{Event: &dispatchv1.PushTripEventRequest_PaymentUpdated{PaymentUpdated: &dispatchv1.PaymentUpdated{
			Paid: true, AmountMinorUnits: 24500, Currency: "INR"}}},
			`{"type":"payment_updated"` + head + `,"fare_minor_units":24500,"currency":"INR","payment":"PAID"}`},
		{&dispatchv1.PushTripEventRequest{Event: &dispatchv1.PushTripEventRequest_PaymentUpdated{PaymentUpdated: &dispatchv1.PaymentUpdated{
			AmountMinorUnits: 24500, Currency: "INR"}}},
			`{"type":"payment_updated"` + head + `,"fare_minor_units":24500,"currency":"INR","payment":"DECLINED"}`},
		{&dispatchv1.PushTripEventRequest{Event: &dispatchv1.PushTripEventRequest_TripCancelled{TripCancelled: &dispatchv1.TripCancelled{
			CancelledBy: 77}}}, // a value only a newer core-platform knows
			`{"type":"trip_cancelled"` + head + `,"cancelled_by":"UNKNOWN"}`},
		{&dispatchv1.PushTripEventRequest{Event: &dispatchv1.PushTripEventRequest_RideCheckAlert{RideCheckAlert: &dispatchv1.RideCheckAlert{
			Reason: dispatchv1.RideCheckReason_RIDE_CHECK_REASON_LONG_STOP}}},
			`{"type":"ride_check"` + head + `,"reason":"LONG_STOP"}`},
	} {
		e := setup(t)
		tc.req.EventId, tc.req.TripId, tc.req.TargetUserId = offerID, tripID, rider
		resp, err := e.client.PushTripEvent(authed(t, 5*time.Second), tc.req)
		if err != nil || resp.GetStatus() != dispatchv1.DeliveryStatus_DELIVERY_STATUS_DELIVERED || resp.GetPodId() != "gw-1" {
			t.Fatalf("got %v %v", resp, err)
		}
		if e.sockets.user != rider || e.sockets.text != tc.want {
			t.Errorf("for %s:\ngot  %s\nwant %s", e.sockets.user, e.sockets.text, tc.want)
		}
		// Without the timestamps: one in a thousand has "4821" among its nanoseconds.
		if logs := timestamps.ReplaceAllString(e.logs.String(), ""); strings.Contains(logs, "4821") || strings.Contains(logs, "Ravi") {
			t.Fatal("the PIN or the driver's name reached the logs")
		}
	}
	// A new event in the contract must be added to eventFrame.
	if n := (&dispatchv1.PushTripEventRequest{}).ProtoReflect().Descriptor().Oneofs().ByName("event").Fields().Len(); n != 7 {
		t.Fatalf("the contract has %d events, this test covers 7", n)
	}
}

func TestBadTripEventsAreRefused(t *testing.T) {
	arrived := &dispatchv1.PushTripEventRequest_DriverArrived{DriverArrived: &dispatchv1.DriverArrived{}}
	for name, r := range map[string]*dispatchv1.PushTripEventRequest{
		"no event":  {EventId: offerID, TripId: tripID, TargetUserId: rider},
		"no target": {EventId: offerID, TripId: tripID, Event: arrived},
		"no trip":   {EventId: offerID, TargetUserId: rider, Event: arrived},
		"no ID":     {TripId: tripID, TargetUserId: rider, Event: arrived},
		// The driver must hear the PIN from the rider in the car.
		"PIN for the driver": {EventId: offerID, TripId: tripID, TargetUserId: driver, Event: &dispatchv1.PushTripEventRequest_DriverAssigned{
			DriverAssigned: &dispatchv1.DriverAssigned{DriverId: driver, RidePin: "4821"}}},
	} {
		e := setup(t)
		_, err := e.client.PushTripEvent(authed(t, 5*time.Second), r)
		if status.Code(err) != codes.InvalidArgument || e.sockets.user != "" {
			t.Errorf("%s: %v, pushed to %q", name, err, e.sockets.user)
		}
		if err != nil && strings.Contains(err.Error(), "4821") {
			t.Fatal("the PIN is in the error")
		}
	}
	for want, cause := range map[dispatchv1.DeliveryStatus]error{
		dispatchv1.DeliveryStatus_DELIVERY_STATUS_OFFLINE:     socket.ErrOffline,
		dispatchv1.DeliveryStatus_DELIVERY_STATUS_BUFFER_FULL: socket.ErrBufferFull,
	} {
		e := setup(t)
		e.sockets.err = cause
		resp, err := e.client.PushTripEvent(authed(t, 5*time.Second), &dispatchv1.PushTripEventRequest{EventId: offerID, TripId: tripID, TargetUserId: rider, Event: arrived})
		if err != nil || resp.GetStatus() != want {
			t.Errorf("%v: got %v %v", cause, resp, err)
		}
	}
}

// --- tracking ----------------------------------------------------------------------

func TestTrackingStartsAndStops(t *testing.T) {
	e := setup(t)
	call := func(r *dispatchv1.SyncTripTrackingRequest) (*dispatchv1.SyncTripTrackingResponse, error) {
		return e.client.SyncTripTracking(authed(t, 5*time.Second), r)
	}
	start := &dispatchv1.SyncTripTrackingRequest{TripId: tripID, DriverId: driver, RiderId: rider, Active: true}
	if resp, err := call(start); err != nil || !resp.GetAcknowledged() || resp.GetPodId() != "gw-1" ||
		e.tracking.call != "start "+tripID+" "+driver+" "+rider {
		t.Fatalf("start: %v %v, called %q", resp, err, e.tracking.call)
	}
	// A stop needs no rider: nothing may stand in its way.
	if resp, err := call(&dispatchv1.SyncTripTrackingRequest{TripId: tripID, DriverId: driver}); err != nil || !resp.GetAcknowledged() ||
		e.tracking.call != "stop "+tripID+" "+driver {
		t.Fatalf("stop: %v %v, called %q", resp, err, e.tracking.call)
	}
	e.tracking.ended = true
	if resp, err := call(start); err != nil || resp.GetAcknowledged() {
		t.Fatalf("a start after the stop: %v %v, want acknowledged = false", resp, err)
	}
	// Not saved must never look like stopped.
	e.tracking.err = errors.New("redis: connection refused")
	if _, err := call(&dispatchv1.SyncTripTrackingRequest{TripId: tripID, DriverId: driver}); status.Code(err) != codes.Unavailable ||
		strings.Contains(err.Error(), "redis") {
		t.Fatalf("a stop that was not saved: %v", err)
	}
	if got := e.counted(); got != "SyncTripTracking=OK SyncTripTracking=OK SyncTripTracking=REFUSED SyncTripTracking=UNAVAILABLE" {
		t.Fatalf("counted %s", got)
	}

	e.tracking.call = ""
	for name, r := range map[string]*dispatchv1.SyncTripTrackingRequest{
		"no trip":            {DriverId: driver, RiderId: rider, Active: true},
		"no trip, stop":      {DriverId: driver},
		"no driver":          {TripId: tripID, RiderId: rider, Active: true},
		"no rider":           {TripId: tripID, DriverId: driver, Active: true},
		"driver as rider":    {TripId: tripID, DriverId: driver, RiderId: driver, Active: true},
		"space in the rider": {TripId: tripID, DriverId: driver, RiderId: rider + " x", Active: true},
	} {
		if _, err := call(r); status.Code(err) != codes.InvalidArgument || e.tracking.call != "" {
			t.Errorf("%s: %v, called %q", name, err, e.tracking.call)
		}
	}
}

// --- ended logins --------------------------------------------------------------------

func TestAnEndedLogin(t *testing.T) {
	e := setup(t)
	resp, err := e.client.EndSession(authed(t, 5*time.Second), &dispatchv1.EndSessionRequest{UserId: driver, Generation: 7})
	if err != nil || resp.GetStatus() != dispatchv1.DeliveryStatus_DELIVERY_STATUS_DELIVERED || resp.GetPodId() != "gw-1" ||
		e.sockets.user != driver || e.sockets.text != "7" {
		t.Fatalf("%v %v, called with %q %q", resp, err, e.sockets.user, e.sockets.text)
	}
	e.sockets.err = socket.ErrOffline
	resp, err = e.client.EndSession(authed(t, 5*time.Second), &dispatchv1.EndSessionRequest{UserId: driver, Generation: 7})
	if err != nil || resp.GetStatus() != dispatchv1.DeliveryStatus_DELIVERY_STATUS_OFFLINE {
		t.Fatalf("no socket here: %v %v", resp, err)
	}
	e.sockets.user = ""
	for name, r := range map[string]*dispatchv1.EndSessionRequest{
		"no user": {Generation: 7}, "no UUID": {UserId: "x} y", Generation: 7}, "no generation": {UserId: driver},
	} {
		if _, err := e.client.EndSession(authed(t, 5*time.Second), r); status.Code(err) != codes.InvalidArgument || e.sockets.user != "" {
			t.Errorf("%s: %v", name, err)
		}
	}
	if !strings.Contains(e.logs.String(), `"user_id":"`+driver+`"`) {
		t.Error("the log must say whose socket it was")
	}
}

// --- the server itself ---------------------------------------------------------------

// Without the recovery one bug here would end the process and with it 20,000
// sockets.
func TestAPanicEndsOnlyThatCall(t *testing.T) {
	e := setup(t)
	e.sockets.onPush = func(context.Context) error { panic("bug near MG Road") }
	_, err := e.client.PushRideOffer(authed(t, 5*time.Second), anOffer(time.Now().Add(time.Minute)))
	if status.Code(err) != codes.Internal || strings.Contains(err.Error(), "bug") {
		t.Fatalf("got %v", err)
	}
	if !strings.Contains(e.logs.String(), "stack_trace") || e.counted() != "PushRideOffer=INTERNAL" {
		t.Fatalf("counted %s, log %s", e.counted(), e.logs.String())
	}
	e.sockets.onPush = nil
	if _, err := e.client.PushRideOffer(authed(t, 5*time.Second), anOffer(time.Now().Add(time.Minute))); err != nil {
		t.Fatalf("after a panic: %v", err)
	}
}

func TestAHugeRequestIsRefused(t *testing.T) {
	e := setup(t)
	r := anOffer(time.Now().Add(time.Minute))
	r.PickupAddress = strings.Repeat("x", maxRequestBytes)
	if _, err := e.client.PushRideOffer(authed(t, 5*time.Second), r); status.Code(err) != codes.ResourceExhausted {
		t.Fatalf("%d bytes: %v", proto.Size(r), err)
	}
}

func TestShutdownFinishesRunningCallsWithinItsTime(t *testing.T) {
	for _, tc := range []struct {
		name       string
		callTakes  time.Duration
		limit      time.Duration
		wantAnswer bool
	}{{"enough time", 200 * time.Millisecond, 5 * time.Second, true}, {"too little", 4 * time.Second, 200 * time.Millisecond, false}} {
		t.Run(tc.name, func(t *testing.T) {
			e := setup(t)
			running := make(chan struct{})
			e.sockets.onPush = func(ctx context.Context) error {
				close(running)
				select {
				case <-time.After(tc.callTakes):
				case <-ctx.Done():
				}
				return socket.ErrOffline
			}
			answer := make(chan error, 1)
			go func() {
				_, err := e.client.PushRideOffer(authed(t, 10*time.Second), anOffer(time.Now().Add(time.Minute)))
				answer <- err
			}()
			<-running
			ctx, cancel := context.WithTimeout(context.Background(), tc.limit)
			defer cancel()
			began := time.Now()
			err := e.srv.Shutdown(ctx)
			if took := time.Since(began); took > 3*time.Second {
				t.Fatalf("shutdown took %v", took)
			}
			if (err == nil) != tc.wantAnswer || (<-answer == nil) != tc.wantAnswer {
				t.Fatalf("shutdown: %v", err)
			}
			if err := <-e.served; err != nil {
				t.Fatalf("Serve after a shutdown: %v", err)
			}
		})
	}
}

func TestGRPCsOwnErrorsAreJSON(t *testing.T) {
	logs := &syncBuffer{}
	UseLogger(slog.New(slog.NewJSONHandler(logs, nil)))
	t.Cleanup(func() { UseLogger(slog.New(slog.DiscardHandler)) })
	grpclog.Error("something broke")
	grpclog.Info("not worth a line")
	var line map[string]any
	if err := json.Unmarshal([]byte(strings.TrimSpace(logs.String())), &line); err != nil || !strings.Contains(line["msg"].(string), "something broke") {
		t.Fatalf("not one JSON line: %q", logs.String())
	}
}
