package rpc

import (
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"strings"
	"time"

	dispatchv1 "github.com/yashkr2005/uber-platform/services/location-gateway/gen/dispatch/v1"
)

// The checks on what core-platform sends, and the JSON the apps get for it.
// Error texts name the field, never its value.

// uuid is the form core-platform writes. An ID is part of Redis keys and must
// match the one in the user's access token letter for letter.
var (
	uuid     = regexp.MustCompile(`^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$`)
	currency = regexp.MustCompile(`^[A-Z]{3}$`)
)

func checkIDs(namesAndIDs ...string) error {
	for i := 0; i < len(namesAndIDs); i += 2 {
		if !uuid.MatchString(namesAndIDs[i+1]) {
			return fmt.Errorf("%s must be a lower-case UUID", namesAndIDs[i])
		}
	}
	return nil
}

func checkOffer(r *dispatchv1.PushRideOfferRequest) error {
	if err := checkIDs("offer_id", r.GetOfferId(), "trip_id", r.GetTripId(), "driver_id", r.GetDriverId()); err != nil {
		return err
	}
	switch {
	case r.GetExpiresAt() == nil || r.GetExpiresAt().CheckValid() != nil:
		return errors.New("expires_at is required") // else the offer would stay on the screen for good
	case !onEarth(r.GetPickupLat(), r.GetPickupLng()) || !onEarth(r.GetDropLat(), r.GetDropLng()):
		return errors.New("pickup and drop must be real positions")
	case r.GetEstimatedFareMinorUnits() < 0 || !currency.MatchString(r.GetCurrency()):
		return errors.New("the fare needs an amount of at least 0 and an ISO 4217 currency")
	}
	return nil
}

// onEarth also refuses NaN, which JSON cannot carry, and an unset 0,0.
func onEarth(lat, lng float64) bool {
	return lat >= -90 && lat <= 90 && lng >= -180 && lng <= 180 && (lat != 0 || lng != 0)
}

func checkTracking(r *dispatchv1.SyncTripTrackingRequest) error {
	if err := checkIDs("trip_id", r.GetTripId(), "driver_id", r.GetDriverId()); err != nil || !r.GetActive() {
		return err // a stop needs no rider
	}
	if r.GetRiderId() == r.GetDriverId() {
		return errors.New("rider_id and driver_id must differ")
	}
	return checkIDs("rider_id", r.GetRiderId())
}

type place struct {
	Lat     float64 `json:"lat"`
	Lng     float64 `json:"lng"`
	Address string  `json:"address,omitempty"`
}

type rideOffer struct {
	Type             string `json:"type"`
	OfferID          string `json:"offer_id"`
	TripID           string `json:"trip_id"`
	Pickup           place  `json:"pickup"`
	Drop             place  `json:"drop"`
	FareMinorUnits   int64  `json:"fare_minor_units"`
	Currency         string `json:"currency"`
	PickupETASeconds int32  `json:"pickup_eta_seconds"`
	// How long the offer is still open, not until what time: phone clocks are
	// often wrong, and the countdown must not be.
	ExpiresInMs int64 `json:"expires_in_ms"`
}

func offerFrame(r *dispatchv1.PushRideOfferRequest, left time.Duration) []byte {
	return mustJSON(rideOffer{Type: "ride_offer", OfferID: r.GetOfferId(), TripID: r.GetTripId(),
		Pickup:         place{r.GetPickupLat(), r.GetPickupLng(), r.GetPickupAddress()},
		Drop:           place{r.GetDropLat(), r.GetDropLng(), r.GetDropAddress()},
		FareMinorUnits: r.GetEstimatedFareMinorUnits(), Currency: r.GetCurrency(),
		PickupETASeconds: r.GetPickupEtaSeconds(), ExpiresInMs: left.Milliseconds()})
}

// tripEvent is every trip update; type says which fields are there.
type tripEvent struct {
	Type    string `json:"type"`
	EventID string `json:"event_id"`
	TripID  string `json:"trip_id"`

	// driver_assigned
	DriverID         string `json:"driver_id,omitempty"`
	DriverName       string `json:"driver_name,omitempty"`
	VehiclePlate     string `json:"vehicle_plate,omitempty"`
	VehicleModel     string `json:"vehicle_model,omitempty"`
	PickupETASeconds *int32 `json:"pickup_eta_seconds,omitempty"`
	RidePIN          string `json:"ride_pin,omitempty"`
	// driver_arrived, trip_started
	AtMs int64 `json:"at_ms,omitempty"`
	// trip_completed, and trip_cancelled if that costs the rider something
	FareMinorUnits *int64 `json:"fare_minor_units,omitempty"`
	Currency       string `json:"currency,omitempty"`
	// trip_cancelled (reason also for ride_check)
	CancelledBy string `json:"cancelled_by,omitempty"`
	Reason      string `json:"reason,omitempty"`
	// payment_updated: PAID or DECLINED, with fare_minor_units and currency
	Payment string `json:"payment,omitempty"`
}

func eventFrame(r *dispatchv1.PushTripEventRequest) ([]byte, error) {
	if err := checkIDs("event_id", r.GetEventId(), "trip_id", r.GetTripId(), "target_user_id", r.GetTargetUserId()); err != nil {
		return nil, err
	}
	e := tripEvent{EventID: r.GetEventId(), TripID: r.GetTripId()}
	switch {
	case r.GetDriverAssigned() != nil:
		d := r.GetDriverAssigned()
		if d.GetDriverId() == r.GetTargetUserId() {
			// The PIN proves that the right rider is in the car. A driver who
			// knew it could start the ride without them.
			return nil, errors.New("driver_assigned holds the ride PIN and must not go to the driver")
		}
		eta := d.GetPickupEtaSeconds()
		e.Type, e.DriverID, e.DriverName, e.VehiclePlate = "driver_assigned", d.GetDriverId(), d.GetDriverName(), d.GetVehiclePlate()
		e.VehicleModel, e.PickupETASeconds, e.RidePIN = d.GetVehicleModel(), &eta, d.GetRidePin()
	case r.GetDriverArrived() != nil:
		e.Type, e.AtMs = "driver_arrived", r.GetDriverArrived().GetArrivedAt().AsTime().UnixMilli()
	case r.GetTripStarted() != nil:
		e.Type, e.AtMs = "trip_started", r.GetTripStarted().GetStartedAt().AsTime().UnixMilli()
	case r.GetTripCompleted() != nil:
		fare := r.GetTripCompleted().GetFinalFareMinorUnits()
		e.Type, e.FareMinorUnits, e.Currency = "trip_completed", &fare, r.GetTripCompleted().GetCurrency()
	case r.GetTripCancelled() != nil:
		c := r.GetTripCancelled()
		e.Type, e.CancelledBy, e.Reason = "trip_cancelled", enumName(c.GetCancelledBy(), "CANCELLED_BY_"), c.GetReason()
		if fee := c.GetFeeMinorUnits(); fee > 0 {
			e.FareMinorUnits, e.Currency = &fee, c.GetCurrency()
		}
	case r.GetPaymentUpdated() != nil:
		p := r.GetPaymentUpdated()
		amount := p.GetAmountMinorUnits()
		e.Type, e.Payment, e.FareMinorUnits, e.Currency = "payment_updated", "DECLINED", &amount, p.GetCurrency()
		if p.GetPaid() {
			e.Payment = "PAID"
		}
	case r.GetRideCheckAlert() != nil:
		e.Type, e.Reason = "ride_check", enumName(r.GetRideCheckAlert().GetReason(), "RIDE_CHECK_REASON_")
	default: // also an event added to the contract after this gateway was built
		return nil, errors.New("no event, or one this gateway does not know")
	}
	return mustJSON(e), nil
}

// enumName turns CANCELLED_BY_RIDER into RIDER, and a value this gateway does
// not know (a newer core-platform) into UNKNOWN: the user must still hear that
// the trip was cancelled.
func enumName(value fmt.Stringer, prefix string) string {
	name, known := strings.CutPrefix(value.String(), prefix)
	if !known || name == "UNSPECIFIED" {
		return "UNKNOWN"
	}
	return name
}

// mustJSON encodes structs of strings and checked numbers, which cannot fail.
func mustJSON(v any) []byte {
	b, err := json.Marshal(v)
	if err != nil {
		panic(err)
	}
	return b
}
