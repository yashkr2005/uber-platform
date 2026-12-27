package main

import (
	"context"
	"encoding/json"
	"fmt"
	"math"
	mrand "math/rand/v2"
	"os"
	"sync"
	"sync/atomic"
	"time"
)

// city is a part of Bengaluru, about 12 km wide, in which everybody drives and rides.
const (
	south, north = 12.92, 13.03
	west, east   = 77.54, 77.65
)

// home: driver i always waits at the same place. A second test on the same system would otherwise
// find each of them kilometres away from where they just were, and the gateway refuses such jumps.
func home(i int) (float64, float64) {
	r := mrand.New(mrand.NewPCG(uint64(i), 25))
	return south + r.Float64()*(north-south), west + r.Float64()*(east-west)
}

func round6(v float64) float64 { return math.Round(v*1e6) / 1e6 }

// ride is one booking, as the phones of both sides know it.
type ride struct {
	mu      sync.Mutex
	tapped  time.Time     // the rider tapped "Book"
	offered time.Time     // the first phone rang
	found   chan struct{} // the rider knows the driver; closed once
	over    chan struct{} // the rider knows that it has ended; closed once
	pin     chan string   // from the rider's phone to the driver's: people talk to each other
	status  string        // as the rider saw it last
}

type market struct {
	edge   *edge
	stats  *stats
	sign   *signer
	valid  time.Duration // of the tokens: longer than the test
	think  time.Duration // a driver looks at an offer
	drive  time.Duration // from the start of the ride to its end
	tier   string
	mu     sync.Mutex
	rides  map[string]*ride
	taxis  map[string]*driver
	free   chan *rider
	active sync.WaitGroup // riders with a booking
}

func (m *market) ride(id string) *ride {
	m.mu.Lock()
	defer m.mu.Unlock()
	r := m.rides[id]
	if r == nil {
		r = &ride{found: make(chan struct{}), over: make(chan struct{}), pin: make(chan string, 1)}
		m.rides[id] = r
	}
	return r
}

// noteOffer: from the tap on "Book" to the first phone that rings. Both ends may come first here.
func (m *market) noteOffer(r *ride, tapped, offered time.Time) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.tapped.IsZero() {
		r.tapped = tapped
	}
	if r.offered.IsZero() {
		r.offered = offered
	} else if !offered.IsZero() {
		return // the second driver who is asked
	}
	if !r.tapped.IsZero() && !r.offered.IsZero() {
		m.stats.took("tap to offer on driver's phone", r.offered.Sub(r.tapped))
	}
}

func (r *ride) close(c chan struct{}) {
	r.mu.Lock()
	defer r.mu.Unlock()
	select {
	case <-c:
	default:
		close(c)
	}
}

type tripView struct {
	TripID string `json:"tripId"`
	Status string `json:"status"`
	PIN    string `json:"ridePin"`
}

type current struct {
	Trip  *tripView `json:"trip"`
	Offer *struct {
		OfferID string `json:"offerId"`
		TripID  string `json:"tripId"`
	} `json:"offer"`
}

// ---------------------------------------------------------------------------
// Drivers
// ---------------------------------------------------------------------------

type driver struct {
	phone
	m        *market
	lat, lng float64
	busy     atomic.Bool
	sentMu   sync.Mutex
	sent     map[int64]time.Time // positions without an ack
	places   [4]struct {         // the last positions said, to recognise them on the rider's phone
		lat, lng float64
		at       time.Time
	}
}

// online opens the socket, starts the shift and then says every 4 s where the car is.
func (d *driver) online(ctx context.Context, ready *atomic.Int64) {
	d.sent = map[int64]time.Time{}
	d.heard = func(msg message) { d.hear(ctx, msg) }
	d.connected = func() { d.comeBack(ctx) }
	if !d.goOnline(ctx) {
		return
	}
	go d.keepSocket(ctx)
	first := true
	for sleep(ctx, mrand.N(400*time.Millisecond)) {
		lat, lng := round6(d.lat+mrand.Float64()*0.0002), round6(d.lng+mrand.Float64()*0.0002)
		now := time.Now()
		if seq, ok := d.say(lat, lng); ok {
			d.sentMu.Lock()
			d.sent[seq] = now
			d.places[seq%4].lat, d.places[seq%4].lng, d.places[seq%4].at = lat, lng, now
			d.sentMu.Unlock()
			if first {
				first = false
				ready.Add(1)
			}
		}
		if !sleep(ctx, 3800*time.Millisecond) {
			return
		}
	}
}

func (d *driver) goOnline(ctx context.Context) bool {
	return d.insist(ctx, "go online", "PUT", "/api/v1/driver/availability", map[string]bool{"online": true}).ok()
}

func (d *driver) hear(ctx context.Context, msg message) {
	switch msg.Type {
	case "ack":
		d.sentMu.Lock()
		at, known := d.sent[msg.Seq]
		clear(d.sent)
		d.sentMu.Unlock()
		if known {
			d.stats.took("position to ack", time.Since(at))
		}
	case "error":
		d.stats.count("position refused: " + msg.Code)
		if msg.Code == "NOT_ONLINE" && !d.busy.Load() {
			go d.goOnline(ctx) // Redis has forgotten, or we were away for too long
		}
	case "ride_offer":
		d.m.noteOffer(d.m.ride(msg.TripID), time.Time{}, time.Now())
		go d.take(ctx, msg.OfferID, msg.TripID)
	}
}

// comeBack asks after every new socket what was missed, like the app.
func (d *driver) comeBack(ctx context.Context) {
	if d.busy.Load() {
		return
	}
	a := d.insist(ctx, "what is going on", "GET", "/api/v1/me/trip", nil)
	var now current
	if !a.ok() || json.Unmarshal(a.body, &now) != nil {
		return
	}
	if now.Trip != nil {
		d.ride(ctx, now.Trip.TripID, now.Trip.Status)
	} else if now.Offer != nil {
		d.take(ctx, now.Offer.OfferID, now.Offer.TripID)
	}
}

func (d *driver) take(ctx context.Context, offer, trip string) {
	if d.busy.Load() || !sleep(ctx, d.m.think/2+mrand.N(d.m.think)) {
		return
	}
	a := d.insist(ctx, "accept", "POST", "/api/v1/driver/offers/"+offer+"/accept", nil)
	if a.ok() {
		d.ride(ctx, trip, "DRIVER_ASSIGNED")
	}
}

// ride takes the trip from its present state to its end, whatever happens in between.
func (d *driver) ride(ctx context.Context, trip, status string) {
	if !d.busy.CompareAndSwap(false, true) {
		return
	}
	defer d.busy.Store(false)
	path := "/api/v1/trips/" + trip
	for {
		var a answer
		switch status {
		case "DRIVER_ASSIGNED":
			a = d.insist(ctx, "arrive", "POST", path+"/arrive", nil)
		case "DRIVER_ARRIVED":
			r := d.m.ride(trip)
			var pin string
			select {
			case pin = <-r.pin:
				r.pin <- pin // for a second try
			case <-time.After(15 * time.Second):
				d.stats.count("no PIN from the rider for 15 s")
				continue
			case <-ctx.Done():
				return
			}
			a = d.insist(ctx, "start", "POST", path+"/start", map[string]string{"pin": pin})
		case "IN_PROGRESS":
			if !sleep(ctx, d.m.drive/2+mrand.N(d.m.drive)) {
				return
			}
			a = d.insist(ctx, "complete", "POST", path+"/complete", nil)
		default:
			return
		}
		if ctx.Err() != nil {
			return
		}
		if !a.ok() { // cancelled meanwhile, or a step was done by a request without an answer
			a = d.insist(ctx, "look at trip", "GET", path, nil)
		}
		var view tripView
		if !a.ok() || json.Unmarshal(a.body, &view) != nil {
			return
		}
		status = view.Status
	}
}

// saidAt: when this driver was at that place.
func (d *driver) saidAt(lat, lng float64) (time.Time, bool) {
	d.sentMu.Lock()
	defer d.sentMu.Unlock()
	for _, p := range d.places {
		if p.lat == lat && p.lng == lng {
			return p.at, true
		}
	}
	return time.Time{}, false
}

// ---------------------------------------------------------------------------
// Riders
// ---------------------------------------------------------------------------

type rider struct {
	phone
	m      *market
	driver atomic.Pointer[driver] // of the present ride
	trip   atomic.Pointer[string]
}

func (r *rider) hear(msg message) {
	switch msg.Type {
	case "driver_assigned":
		ride := r.m.ride(msg.TripID)
		r.m.mu.Lock()
		taxi := r.m.taxis[msg.Driver]
		r.m.mu.Unlock()
		r.driver.Store(taxi)
		ride.know(msg.PIN)
		ride.close(ride.found)
	case "driver_location":
		if taxi := r.driver.Load(); taxi != nil {
			if at, known := taxi.saidAt(msg.Lat, msg.Lng); known {
				r.stats.took("position to rider's phone", time.Since(at))
			}
		}
	case "trip_completed", "trip_cancelled":
		ride := r.m.ride(msg.TripID)
		ride.mu.Lock()
		if ride.status == "" {
			ride.status = map[string]string{"trip_completed": "COMPLETED", "trip_cancelled": "CANCELLED"}[msg.Type]
		}
		ride.mu.Unlock()
		ride.close(ride.over)
	case "payment_updated":
		r.stats.count("payment " + msg.Payment)
	}
}

func (r *ride) know(pin string) {
	if pin != "" {
		select {
		case r.pin <- pin:
		default:
		}
	}
}

// book is one ride from the price to the end.
func (r *rider) book(ctx context.Context) {
	lat, lng := south+mrand.Float64()*(north-south), west+mrand.Float64()*(east-west)
	turn := mrand.Float64() * 2 * math.Pi // 900 m away
	where := map[string]float64{"pickupLat": round6(lat), "pickupLng": round6(lng),
		"dropLat": round6(lat + 0.0081*math.Sin(turn)), "dropLng": round6(lng + 0.0083*math.Cos(turn))}
	a := r.insist(ctx, "price", "POST", "/api/v1/quotes", where)
	var quote struct{ QuoteToken string }
	if !a.ok() || json.Unmarshal(a.body, &quote) != nil {
		return
	}
	key := fmt.Sprintf("load-%016x%016x", mrand.Uint64(), mrand.Uint64())
	tapped := time.Now()
	a = r.insist(ctx, "book", "POST", "/api/v1/trips", map[string]string{"quoteToken": quote.QuoteToken, "vehicleTier": r.m.tier}, "Idempotency-Key", key)
	var view tripView
	if !a.ok() || json.Unmarshal(a.body, &view) != nil {
		if a.maybe {
			r.stats.count("nobody told the rider in the end whether there is a ride")
		} else {
			r.stats.count("not booked in the end: " + a.what())
		}
		return
	}
	r.stats.booked()
	r.m.noteOffer(r.m.ride(view.TripID), tapped, time.Time{})
	r.follow(ctx, view.TripID, tapped)
}

// openApp asks first whether a ride is going on, like the real app: the phone may have been off.
func (r *rider) openApp(ctx context.Context) {
	go r.keepSocket(ctx)
	a := r.insist(ctx, "what is going on", "GET", "/api/v1/me/trip", nil)
	var now current
	if a.ok() && json.Unmarshal(a.body, &now) == nil && now.Trip != nil {
		r.m.ride(now.Trip.TripID).know(now.Trip.PIN)
		r.follow(ctx, now.Trip.TripID, time.Time{})
	}
	r.m.free <- r
}

// follow is the ride as the rider sees it, from the booking to the end.
func (r *rider) follow(ctx context.Context, trip string, tapped time.Time) {
	r.stats.ridesNow.Add(1)
	defer r.stats.ridesNow.Add(-1)
	ride := r.m.ride(trip)
	// News comes through the socket. An app that hears nothing asks.
	found := ride.found
	for {
		select {
		case <-found:
			if !tapped.IsZero() {
				r.stats.took("tap to driver on rider's phone", time.Since(tapped))
			}
			found = nil
		case <-ride.over:
			r.ended(ride)
			return
		case <-ctx.Done():
			return
		case <-time.After(10 * time.Second):
			a := r.insist(ctx, "look at trip", "GET", "/api/v1/trips/"+trip, nil)
			var now tripView
			if !a.ok() || json.Unmarshal(a.body, &now) != nil {
				continue
			}
			ride.know(now.PIN)
			if now.Status == "COMPLETED" || now.Status == "CANCELLED" {
				ride.mu.Lock()
				ride.status = now.Status
				ride.mu.Unlock()
				ride.close(ride.over)
			}
		}
	}
}

func (r *rider) ended(ride *ride) {
	ride.mu.Lock()
	status := ride.status
	ride.mu.Unlock()
	r.stats.count("rides " + status)
	if status == "COMPLETED" {
		r.stats.done()
	}
	r.driver.Store(nil)
}

// rides: drivers wait all over the city, and riders come at a fixed rate whether the system
// keeps up or not. (Riders who wait for the last answer before they come would be patient
// with a slow system, and hide how slow it is.)
func (m *market) run(ctx context.Context, o options, address func(int) addrOf) error {
	var ready atomic.Int64
	people, stop := context.WithCancel(ctx)
	defer stop()
	fmt.Printf("%d drivers start their shift, %d riders open the app\n", o.drivers, o.riders)
	for i := 1; i <= o.drivers; i++ {
		id := driverID(i)
		d := &driver{m: m, phone: phone{edge: m.edge, id: id, token: m.sign.token(id, "DRIVER", m.valid), addr: address(i), stats: m.stats}}
		d.lat, d.lng = home(i)
		m.taxis[id] = d
		go d.online(people, &ready)
		sleep(ctx, time.Second/time.Duration(o.open))
	}
	for i := 1; i <= o.riders; i++ {
		id := riderID(i)
		r := &rider{m: m, phone: phone{edge: m.edge, id: id, token: m.sign.token(id, "RIDER", m.valid), addr: address(o.drivers + i), stats: m.stats}}
		r.heard = r.hear
		go r.openApp(people)
		sleep(ctx, time.Second/time.Duration(o.open))
	}
	for until := time.Now().Add(time.Minute); int(ready.Load()) < o.drivers; {
		if time.Now().After(until) {
			m.stats.print(time.Minute)
			return fmt.Errorf("only %d of %d drivers are online after a minute", ready.Load(), o.drivers)
		}
		sleep(ctx, 200*time.Millisecond)
	}
	fmt.Printf("warm-up: %s\n", o.warm)
	for step := range 4 { // a few at first: a crowd that meets a program that has just started is another test (chaos)
		m.arrive(ctx, people, o.rate*float64(step+1)/5, o.warm/8)
	}
	m.arrive(ctx, people, o.rate, o.warm/2)
	enough, over := context.WithCancel(ctx)
	defer over()
	go func() {
		for o.until != "" && sleep(enough, 200*time.Millisecond) {
			if _, err := os.Stat(o.until); err == nil {
				over()
			}
		}
	}()
	m.stats.begin()
	fmt.Printf("measuring: %.0f bookings a second for %s\n", o.rate, o.length)
	m.arrive(enough, people, o.rate, o.length)
	m.stats.end()
	fmt.Println("enough")
	// Nobody books any more; the rides that are going on may end.
	finished := make(chan struct{})
	go func() { m.active.Wait(); close(finished) }()
	select {
	case <-finished:
	case <-time.After(o.patience):
		fmt.Printf("%d rides have not ended after %s\n", m.stats.ridesNow.Load(), o.patience)
		stop() // whoever still waits for an answer notes that nobody gave one: once waits 10 s at most
		select {
		case <-finished:
		case <-time.After(12 * time.Second):
		}
	case <-ctx.Done():
	}
	return nil
}

// arrive lets riders come at random moments, on average rate per second, until ctx is over.
// Whoever has come takes their ride to its end.
func (m *market) arrive(ctx, people context.Context, rate float64, length time.Duration) {
	begin := time.Now()
	for next := begin; ; {
		next = next.Add(time.Duration(mrand.ExpFloat64() / rate * float64(time.Second)))
		if next.Sub(begin) > length || !sleep(ctx, time.Until(next)) {
			return
		}
		m.stats.took("(generator is late by)", max(0, time.Since(next)))
		select {
		case r := <-m.free:
			m.active.Go(func() {
				r.book(people)
				m.free <- r
			})
		default:
			m.stats.count("no rider left: start with more")
		}
	}
}
