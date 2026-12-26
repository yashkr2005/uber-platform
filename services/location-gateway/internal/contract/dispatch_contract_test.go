// Package contract checks that the Go code generated from
// api/proto/dispatch/v1/dispatch.proto works over a real gRPC connection. The
// gateway's own server is tested in internal/rpc. The connection is in memory
// (bufconn): same HTTP/2 and protobuf code path as the network, no port needed.
package contract

import (
	"context"
	"net"
	"testing"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/status"
	"google.golang.org/grpc/test/bufconn"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/descriptorpb"
	"google.golang.org/protobuf/types/known/timestamppb"

	dispatchv1 "github.com/yashkr2005/uber-platform/services/location-gateway/gen/dispatch/v1"
)

// fakeGateway stands in for the real gateway: it records what it received.
// Embedding Unimplemented... makes any RPC we do not override return
// "Unimplemented" instead of failing to compile when the contract grows.
type fakeGateway struct {
	dispatchv1.UnimplementedLocationGatewayServiceServer

	gotOffer      *dispatchv1.PushRideOfferRequest
	gotEvent      *dispatchv1.PushTripEventRequest
	sawDeadline   bool
	offerHandling time.Duration // how long PushRideOffer "takes"
}

func (f *fakeGateway) PushRideOffer(ctx context.Context, req *dispatchv1.PushRideOfferRequest) (*dispatchv1.PushRideOfferResponse, error) {
	f.gotOffer = req
	_, f.sawDeadline = ctx.Deadline()
	select {
	case <-time.After(f.offerHandling):
	case <-ctx.Done(): // the caller gave up: stop working at once
		return nil, ctx.Err()
	}
	return &dispatchv1.PushRideOfferResponse{
		Status:      dispatchv1.DeliveryStatus_DELIVERY_STATUS_DELIVERED,
		PodId:       "gateway-test-0",
		DeliveredAt: timestamppb.Now(),
	}, nil
}

func (f *fakeGateway) PushTripEvent(_ context.Context, req *dispatchv1.PushTripEventRequest) (*dispatchv1.PushTripEventResponse, error) {
	f.gotEvent = req
	return &dispatchv1.PushTripEventResponse{Status: dispatchv1.DeliveryStatus_DELIVERY_STATUS_DELIVERED}, nil
}

// connect starts an in-memory gRPC server with impl and returns a client for it.
func connect(t *testing.T, impl dispatchv1.LocationGatewayServiceServer) dispatchv1.LocationGatewayServiceClient {
	t.Helper()
	listener := bufconn.Listen(1 << 20)
	server := grpc.NewServer()
	dispatchv1.RegisterLocationGatewayServiceServer(server, impl)
	go func() { _ = server.Serve(listener) }()
	t.Cleanup(server.Stop)

	conn, err := grpc.NewClient("passthrough:///in-memory",
		grpc.WithContextDialer(func(ctx context.Context, _ string) (net.Conn, error) { return listener.DialContext(ctx) }),
		grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	return dispatchv1.NewLocationGatewayServiceClient(conn)
}

func TestPushRideOfferArrivesExactlyAsSent(t *testing.T) {
	fake := &fakeGateway{}
	client := connect(t, fake)
	expiresAt := time.Date(2026, 12, 12, 18, 47, 15, 123_456_789, time.UTC)
	sent := &dispatchv1.PushRideOfferRequest{
		OfferId:                 "01a26b93-0000-7000-8000-000000000001",
		TripId:                  "01a26b92-b0d0-7c3e-8b5d-41f0a9e6c218",
		DriverId:                "01a26b44-75b8-7a10-9f3e-2d5c8e1b4a07",
		PickupLat:               12.9716,
		PickupLng:               77.5946,
		PickupAddress:           "MG Road Metro, Bengaluru",
		DropLat:                 13.1986,
		DropLng:                 77.7066,
		DropAddress:             "Kempegowda Airport T2",
		EstimatedFareMinorUnits: 24500, // ₹245.00
		Currency:                "INR",
		PickupEtaSeconds:        240,
		ExpiresAt:               timestamppb.New(expiresAt),
	}

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	resp, err := client.PushRideOffer(ctx, sent)
	if err != nil {
		t.Fatalf("PushRideOffer: %v", err)
	}

	if !proto.Equal(fake.gotOffer, sent) {
		t.Errorf("gateway received %v, want %v", fake.gotOffer, sent)
	}
	if got := fake.gotOffer.GetExpiresAt().AsTime(); !got.Equal(expiresAt) {
		t.Errorf("expires_at = %v, want %v (nanoseconds must survive)", got, expiresAt)
	}
	if !fake.sawDeadline {
		t.Error("the caller's deadline did not reach the gateway")
	}
	if resp.GetStatus() != dispatchv1.DeliveryStatus_DELIVERY_STATUS_DELIVERED || resp.GetPodId() == "" {
		t.Errorf("unexpected response %v", resp)
	}
}

func TestDeadlineCutsOffASlowGateway(t *testing.T) {
	client := connect(t, &fakeGateway{offerHandling: 2 * time.Second})

	ctx, cancel := context.WithTimeout(context.Background(), 150*time.Millisecond)
	defer cancel()
	start := time.Now()
	_, err := client.PushRideOffer(ctx, &dispatchv1.PushRideOfferRequest{OfferId: "slow"})
	elapsed := time.Since(start)

	if status.Code(err) != codes.DeadlineExceeded {
		t.Fatalf("got %v, want DeadlineExceeded", err)
	}
	if elapsed > time.Second {
		t.Errorf("caller waited %v; it should give up after about 150ms", elapsed)
	}
}

func TestTripEventPayloadIsTyped(t *testing.T) {
	fake := &fakeGateway{}
	client := connect(t, fake)

	_, err := client.PushTripEvent(context.Background(), &dispatchv1.PushTripEventRequest{
		EventId:      "01a26b94-0000-7000-8000-000000000002",
		TripId:       "01a26b92-b0d0-7c3e-8b5d-41f0a9e6c218",
		TargetUserId: "01a26b37-3958-7b55-8a21-6f0e93c7d2b4",
		Event: &dispatchv1.PushTripEventRequest_DriverAssigned{DriverAssigned: &dispatchv1.DriverAssigned{
			DriverName:   "Ravi Kumar",
			VehiclePlate: "KA01AB1234",
			RidePin:      "4821",
		}},
	})
	if err != nil {
		t.Fatalf("PushTripEvent: %v", err)
	}

	// The gateway learns what happened from the oneof's type, not from a string.
	assigned, ok := fake.gotEvent.GetEvent().(*dispatchv1.PushTripEventRequest_DriverAssigned)
	if !ok {
		t.Fatalf("event is %T, want DriverAssigned", fake.gotEvent.GetEvent())
	}
	if assigned.DriverAssigned.GetRidePin() != "4821" || fake.gotEvent.GetTripCompleted() != nil {
		t.Errorf("unexpected payload %v", fake.gotEvent)
	}
}

func TestUnsetStatusIsUnspecifiedNotDelivered(t *testing.T) {
	var resp dispatchv1.PushRideOfferResponse // a response where nobody set status
	if resp.GetStatus() != dispatchv1.DeliveryStatus_DELIVERY_STATUS_UNSPECIFIED {
		t.Errorf("zero value = %v, want UNSPECIFIED", resp.GetStatus())
	}
}

// A newer Core may send a field this gateway build has never heard of. The old
// reader must keep every field it knows, and pass the new one on untouched.
func TestOldReaderSurvivesANewField(t *testing.T) {
	known := &dispatchv1.PushRideOfferRequest{OfferId: "offer-1", EstimatedFareMinorUnits: 24500, Currency: "INR"}
	wire, err := proto.Marshal(known)
	if err != nil {
		t.Fatal(err)
	}
	// Append field 99 (a string), as a future version of the contract would.
	wire = protowire.AppendTag(wire, 99, protowire.BytesType)
	wire = protowire.AppendString(wire, "from the future")

	var got dispatchv1.PushRideOfferRequest
	if err := proto.Unmarshal(wire, &got); err != nil {
		t.Fatalf("old reader rejected a message with a new field: %v", err)
	}
	if got.GetOfferId() != "offer-1" || got.GetEstimatedFareMinorUnits() != 24500 || got.GetCurrency() != "INR" {
		t.Errorf("known fields changed: %v", &got)
	}
	again, err := proto.Marshal(&got)
	if err != nil {
		t.Fatal(err)
	}
	if string(again) != string(wire) {
		t.Error("the unknown field was dropped when the message was sent on")
	}
}

// ride_pin must carry the "sensitive" marker. Protobuf's own printing does not
// hide it (Go prints ride_pin:"4821"), so this marker is what a log helper
// checks; losing it in an edit would leak PINs into logs without any error.
func TestRidePinIsMarkedSensitive(t *testing.T) {
	field := (&dispatchv1.DriverAssigned{}).ProtoReflect().Descriptor().Fields().ByName("ride_pin")
	if field == nil {
		t.Fatal("DriverAssigned has no ride_pin field")
	}
	opts, _ := field.Options().(*descriptorpb.FieldOptions)
	if !opts.GetDebugRedact() {
		t.Error("ride_pin lost [debug_redact = true]")
	}
}
