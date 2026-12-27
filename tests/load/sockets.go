package main

import (
	"context"
	"fmt"
	"sync/atomic"
	"time"
)

// connect opens a socket for everybody: drivers, who then say every 4 s where they are, and
// riders, who only have the app open. What does one gateway hold, and what does each phone cost?
func (m *market) connect(ctx context.Context, o options, address func(int) addrOf) error {
	people, stop := context.WithCancel(ctx)
	defer stop()
	var ready atomic.Int64
	begin := time.Now()
	for i := 1; i <= o.drivers; i++ {
		id := driverID(i)
		d := &driver{m: m, phone: phone{edge: m.edge, id: id, token: m.sign.token(id, "DRIVER", m.valid), addr: address(i), stats: m.stats}}
		d.lat, d.lng = home(i)
		m.taxis[id] = d
		go d.online(people, &ready)
		if !sleep(ctx, time.Until(begin.Add(time.Duration(i)*time.Second/time.Duration(o.open)))) {
			return ctx.Err()
		}
		if i%1000 == 0 {
			fmt.Printf("%6d phones after %s, %d sockets open\n", i, time.Since(begin).Round(time.Second), m.stats.sockets.Load())
		}
	}
	for until := time.Now().Add(time.Minute); int(ready.Load()) < o.drivers && time.Now().Before(until); {
		sleep(ctx, 200*time.Millisecond)
	}
	fmt.Printf("%d of %d drivers are online\n", ready.Load(), o.drivers)
	everybody := int64(o.drivers + o.riders)
	begin = time.Now()
	for i := 1; i <= o.riders; i++ {
		id := riderID(i)
		r := &rider{m: m, phone: phone{edge: m.edge, id: id, token: m.sign.token(id, "RIDER", m.valid), addr: address(o.drivers + i), stats: m.stats}}
		r.heard = r.hear
		go r.keepSocket(people)
		if !sleep(ctx, time.Until(begin.Add(time.Duration(i)*time.Second/time.Duration(o.open)))) {
			return ctx.Err()
		}
		if i%1000 == 0 {
			fmt.Printf("%6d riders after %s, %d sockets open\n", i, time.Since(begin).Round(time.Second), m.stats.sockets.Load())
		}
	}
	for until := time.Now().Add(3 * time.Minute); m.stats.sockets.Load() < everybody && time.Now().Before(until); {
		sleep(ctx, 200*time.Millisecond)
	}
	fmt.Printf("%d of %d sockets are open after %s\n", m.stats.sockets.Load(), everybody, time.Since(begin).Round(time.Second))
	sleep(ctx, o.warm)
	if open := m.stats.sockets.Load(); open < everybody {
		return fmt.Errorf("only %d of %d sockets are open, nothing was measured", open, everybody)
	}
	m.stats.begin()
	fmt.Println("measuring") // run.py now looks at the containers, and again at "enough"
	sleep(ctx, o.length)
	fmt.Println("enough")
	if open := m.stats.sockets.Load(); open < everybody {
		return fmt.Errorf("only %d of %d sockets are open at the end", open, everybody)
	}
	return nil
}
