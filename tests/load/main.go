// Command load is a city full of phones: drivers and riders with an account, an address and
// encrypted connections of their own, all of them through Envoy like real ones. It is started
// by tests/load/run.py (`make load-test`) and tests/chaos/drills.py (`make chaos`).
//
//	load rides    riders book at a fixed rate, drivers accept and drive
//	load sockets  as many drivers as possible, connected and moving
//	load tokens   access tokens for k6, one per line
//	load captcha  a CAPTCHA service that believes everybody (captcha.go)
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"net/netip"
	"os"
	"os/signal"
	"syscall"
	"time"
)

type addrOf = netip.Addr

type options struct {
	drivers, riders, open  int
	rate                   float64
	warm, length, patience time.Duration
	think, drive           time.Duration
	until                  string
}

func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, "load:", err)
		os.Exit(1)
	}
}

func run() error {
	if len(os.Args) < 2 {
		return fmt.Errorf("which test? rides, sockets, tokens or captcha")
	}
	if os.Args[1] == "captcha" {
		return captcha()
	}
	var o options
	flags := flag.NewFlagSet(os.Args[1], flag.ContinueOnError)
	at := flags.String("edge", "envoy:8443", "Envoy")
	ca := flags.String("ca", "/tls/ca.crt", "certificate of our authority")
	addresses := flags.String("addresses", "", "range of addresses that belong to this machine, one for each phone")
	out := flags.String("out", "", "file for the results (JSON)")
	flags.IntVar(&o.drivers, "drivers", 100, "")
	flags.IntVar(&o.riders, "riders", 100, "")
	flags.IntVar(&o.open, "open", 200, "phones that connect per second")
	flags.Float64Var(&o.rate, "rate", 5, "bookings per second")
	flags.DurationVar(&o.warm, "warm", 20*time.Second, "")
	flags.DurationVar(&o.length, "for", 30*time.Second, "")
	flags.DurationVar(&o.patience, "patience", 3*time.Minute, "for the rides that still go on at the end")
	flags.DurationVar(&o.think, "think", 500*time.Millisecond, "until a driver has answered an offer")
	flags.StringVar(&o.until, "until", "", "nobody books any more once this file exists, even if -for is not over")
	flags.DurationVar(&o.drive, "drive", 3*time.Second, "length of a ride")
	if err := flags.Parse(os.Args[2:]); err != nil {
		return err
	}
	sign, err := newSigner(os.Getenv("AUTH_JWT_PRIVATE_KEY"))
	if err != nil {
		return err
	}
	if os.Args[1] == "tokens" {
		for i := o.drivers + 1; i <= o.drivers+o.riders; i++ { // -drivers: how many riders to leave out
			fmt.Println(sign.token(riderID(i), "RIDER", 2*time.Hour))
		}
		return nil
	}
	door, err := newEdge(*at, *ca)
	if err != nil {
		return err
	}
	address, err := addressRange(*addresses)
	if err != nil {
		return err
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	m := &market{edge: door, stats: newStats(), sign: sign, valid: 2 * time.Hour, think: o.think, drive: o.drive, tier: "MINI",
		rides: map[string]*ride{}, taxis: map[string]*driver{}, free: make(chan *rider, o.riders)}
	switch os.Args[1] {
	case "rides":
		err = m.run(ctx, o, address)
	case "sockets":
		err = m.connect(ctx, o, address)
	default:
		return fmt.Errorf("no test is called %q", os.Args[1])
	}
	m.stats.print(o.length)
	if *out != "" && err == nil {
		err = m.save(*out, o)
	}
	return err
}

// addressRange gives phone n an address of its own out of a range that is routed to this container.
func addressRange(cidr string) (func(int) addrOf, error) {
	if cidr == "" {
		return func(int) addrOf { return addrOf{} }, nil
	}
	prefix, err := netip.ParsePrefix(cidr)
	if err != nil || !prefix.Addr().Is4() {
		return nil, fmt.Errorf("-addresses %q is not an IPv4 range", cidr)
	}
	base, size := prefix.Masked().Addr().As4(), 1<<(32-prefix.Bits())
	return func(n int) addrOf {
		v := uint32(base[0])<<24 | uint32(base[1])<<16 | uint32(base[2])<<8 | uint32(base[3])
		v += uint32(1 + n%(size-2))
		return netip.AddrFrom4([4]byte{byte(v >> 24), byte(v >> 16), byte(v >> 8), byte(v)})
	}, nil
}

// save writes the results, and what each rider believes about their trips: the script compares
// that with the database.
func (m *market) save(file string, o options) error {
	times, counts, seconds := m.stats.report(o.length)
	trips := map[string]string{}
	m.mu.Lock()
	for id, r := range m.rides {
		r.mu.Lock()
		if !r.tapped.IsZero() {
			trips[id] = r.status
		}
		r.mu.Unlock()
	}
	m.mu.Unlock()
	text, err := json.Marshal(map[string]any{"times": times, "counts": counts, "seconds": seconds, "trips": trips})
	if err != nil {
		return err
	}
	return os.WriteFile(file, text, 0o644)
}
