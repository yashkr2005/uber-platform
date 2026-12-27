package location

import (
	"context"
	"errors"
	"fmt"
	"strconv"
	"time"

	"github.com/redis/go-redis/v9"
)

// Three kinds of keys, all written by one Lua script, which does nothing for
// a driver without the fourth:
//
//	driver:loc:{BLR}:<driver id>    hash: lat, lng, h3, seen_ms and, when the phone knows them,
//	                                heading, speed_mps, accuracy_m. Gone 30 s after the last ping.
//	h3:drivers:{BLR}:<cell>         sorted set of the drivers in one hexagon; the score is when the
//	                                entry expires (unix ms). Readers ask for scores above now, and
//	                                read neighbouring cells in one MULTI: a driver may cross a
//	                                border between two separate reads.
//	driver:last:{BLR}:<driver id>   "<lat> <lng> <cell> <spare metres> <unix ms>", for the speed
//	                                check only. Gone 15 min after the last accepted ping.
//	driver:online:{BLR}:<driver id> written by core-platform (com.uber.driver) while the driver is
//	                                online: approved, not suspended, on duty. A token alone does not
//	                                put anybody on the map. Its value is for the search for a driver
//	                                (vehicle tier, or BUSY with a rider); here only its existence counts.
//
// The braces make the city the Redis Cluster hash tag: all keys of one city
// are on one shard. A script may only touch one shard, and it needs the old
// cell's key, which it learns from Redis.

const (
	// TTL is how long a driver stays findable without a new ping.
	TTL = 30 * time.Second

	// The speed check. A driver may have moved as far as MaxSpeedKmh allows
	// since the last accepted ping, plus what earlier pings left unused, at
	// most SpareMetres. The spare covers GPS jumps between tall buildings
	// and pings that waited on the phone (a tunnel) and arrive together.
	MaxSpeedKmh = 200
	SpareMetres = 500
	// Memory is how long the last accepted position counts. After it, any
	// position is accepted: a phone whose GPS was wrong is not locked out
	// for hours, and a driver may take a plane. So a cheat costs 15 minutes
	// without rides.
	Memory = 15 * time.Minute

	callTimeout = 500 * time.Millisecond
)

// ErrNotOnline: core-platform has not put this driver online. Nothing was stored.
var ErrNotOnline = errors.New("the driver is not online")

// ImpossibleMove is the error for a position a car cannot have reached
// since the last accepted one. Nothing was stored.
type ImpossibleMove struct{ Metres, AllowedMetres int64 }

func (e ImpossibleMove) Error() string {
	return fmt.Sprintf("moved %d m where at most %d m are possible", e.Metres, e.AllowedMetres)
}

// moveScript checks the speed and moves the driver, or does nothing. Redis
// runs a script without interruption, so a driver is never in two cells or
// in none, and the check holds across reconnects and across pods: the last
// position is in Redis, not in the socket's memory. The clock is Redis' own,
// the same for all pods.
//
//	KEYS  1 driver:loc   2 driver:last   3 the new cell
//	ARGV  1 driver ID    2 lat   3 lng   4 new cell   5 prefix of cell keys
//	      6 TTL (ms)     7 memory (ms)   8 max speed (m/s)   9 most spare metres
//	      10 driver:online   11... more fields for driver:loc: name, value, name, value
//
// driver:online is not among the KEYS: Redis takes it that a script writes all of those,
// and our login may only read this one. Its hash tag puts it into the slot of the others.
//
// Returns {1, time of storing in unix ms} when stored, {0, metres, allowed metres} when impossible,
// {2} when the driver is not online.
var moveScript = redis.NewScript(`
if redis.call('EXISTS', ARGV[10]) == 0 then
  return {2}
end
local time = redis.call('TIME')
local now = time[1] * 1000 + math.floor(time[2] / 1000)
local spare = tonumber(ARGV[9])

local oldCell
local last = redis.call('GET', KEYS[2])
if last then
  local lat0, lng0, cell, unused, at = string.match(last, '^(%S+) (%S+) (%S+) (%S+) (%S+)$')
  if at then
    local rad = math.pi / 180
    local lat1, lat2 = lat0 * rad, ARGV[2] * rad
    local dLat, dLng = lat2 - lat1, (ARGV[3] - lng0) * rad
    local h = math.sin(dLat / 2) ^ 2 + math.cos(lat1) * math.cos(lat2) * math.sin(dLng / 2) ^ 2
    local metres = 2 * 6371008.8 * math.asin(math.min(1, math.sqrt(h)))
    local allowed = unused + ARGV[8] * math.max(0, now - at) / 1000
    if metres > allowed then
      return {0, math.floor(metres), math.floor(allowed)}
    end
    spare = math.min(spare, allowed - metres)
    oldCell = cell
  end
end

if oldCell and oldCell ~= ARGV[4] then
  redis.call('ZREM', ARGV[5] .. oldCell, ARGV[1])
end

redis.call('DEL', KEYS[1])
redis.call('HSET', KEYS[1], 'lat', ARGV[2], 'lng', ARGV[3], 'h3', ARGV[4],
  'seen_ms', string.format('%.0f', now), unpack(ARGV, 11))
redis.call('PEXPIRE', KEYS[1], ARGV[6])

redis.call('ZREMRANGEBYSCORE', KEYS[3], '-inf', string.format('%.0f', now))
redis.call('ZADD', KEYS[3], string.format('%.0f', now + ARGV[6]), ARGV[1])
redis.call('PEXPIRE', KEYS[3], ARGV[6])

redis.call('SET', KEYS[2], string.format('%s %s %s %.1f %.0f', ARGV[2], ARGV[3], ARGV[4], spare, now), 'PX', ARGV[7])
return {1, now}`)

// Store writes positions to Redis.
type Store struct {
	rdb      *redis.Client
	observe  func(time.Duration)
	accepted func(Position)

	ttl, memory time.Duration // shorter in tests
}

// NewStore returns a Store. observe gets the duration of every write, failed
// ones included. accepted gets every position Redis stored, on the goroutine
// that called Publish, so it must not wait for anything. Both may be nil.
func NewStore(rdb *redis.Client, observe func(time.Duration), accepted func(Position)) *Store {
	if observe == nil {
		observe = func(time.Duration) {}
	}
	if accepted == nil {
		accepted = func(Position) {}
	}
	return &Store{rdb: rdb, observe: observe, accepted: accepted, ttl: TTL, memory: Memory}
}

func locKey(cityID, driverID string) string  { return "driver:loc:{" + cityID + "}:" + driverID }
func lastKey(cityID, driverID string) string { return "driver:last:{" + cityID + "}:" + driverID }
func cellPrefix(cityID string) string        { return "h3:drivers:{" + cityID + "}:" }

// OnlineKey is set by core-platform while a driver is online.
func OnlineKey(cityID, driverID string) string { return "driver:online:{" + cityID + "}:" + driverID }

// Publish makes p the driver's position, in one round trip. The error is an
// ImpossibleMove when a car cannot have got there and ErrNotOnline when the
// driver is not on duty; any other error means Redis did not confirm the write.
func (s *Store) Publish(ctx context.Context, p Ping) error {
	if p.CityID == "" || p.DriverID == "" { // "{}" is no hash tag: the keys would land on different shards
		return errors.New("a position needs a driver and a city")
	}
	p.Lat, p.Lng = round6(p.Lat), round6(p.Lng)
	p.Heading, p.SpeedMps, p.AccuracyM, p.ImpactG = round1(p.Heading), round1(p.SpeedMps), round1(p.AccuracyM), round1(p.ImpactG)
	cell, err := Cell(p.Lat, p.Lng)
	if err != nil {
		return err
	}
	prefix := cellPrefix(p.CityID)
	args := make([]any, 0, 16)
	args = append(args, p.DriverID, decimal(p.Lat, 6), decimal(p.Lng, 6), cell, prefix,
		s.ttl.Milliseconds(), s.memory.Milliseconds(), decimal(MaxSpeedKmh/3.6, 3), SpareMetres, OnlineKey(p.CityID, p.DriverID))
	for _, f := range [...]struct {
		name  string
		value *float64
	}{{"heading", p.Heading}, {"speed_mps", p.SpeedMps}, {"accuracy_m", p.AccuracyM}} {
		if f.value != nil {
			args = append(args, f.name, decimal(*f.value, 1))
		}
	}

	ctx, cancel := context.WithTimeout(ctx, callTimeout)
	defer cancel()
	start := time.Now()
	res, err := moveScript.Run(ctx, s.rdb,
		[]string{locKey(p.CityID, p.DriverID), lastKey(p.CityID, p.DriverID), prefix + cell},
		args...).Int64Slice()
	s.observe(time.Since(start))
	switch {
	case err != nil:
		return fmt.Errorf("store position: %w", err)
	case len(res) == 2 && res[0] == 1:
		s.accepted(Position{Ping: p, Cell: cell, SeenMs: res[1]})
		return nil
	case len(res) == 1 && res[0] == 2:
		return ErrNotOnline
	case len(res) == 3 && res[0] == 0:
		return ImpossibleMove{Metres: res[1], AllowedMetres: res[2]}
	}
	return fmt.Errorf("store position: unexpected answer %v", res)
}

func decimal(v float64, digits int) string { return strconv.FormatFloat(v, 'f', digits, 64) }
