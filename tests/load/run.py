#!/usr/bin/env python3
"""make load-test: how fast is the platform, and how much does it hold?

  make load-test                               5 bookings a second with 200 drivers and 400 riders
  make load-test RATE=20 DRIVERS=600 RIDERS=1200
  make load-test RATE=60 OVERLOAD=yes          more than the computer can do: rides that have begun must still end
  make load-test RATE=10 WARM=600              ten minutes of rides before measuring: a program that has been running for a while
  make load-test SOCKETS=4000                  so many phones are connected; what does each one cost?
  make load-test PROFILE=yes                   what does core-platform use its CPU time for?
  make load-test TRACES=yes                    with a trace of every request sent to Jaeger: what does that cost?

Hundreds of phones (tests/load) come in through Envoy with TLS and a WebSocket each. Riders come
at a fixed rate, whether the platform keeps up or not. Afterwards the books are checked: a fast
answer is worth nothing if it was the wrong one.

It uses a database of its own (tests/testbed.py), and the production profile must be running.
Goals are only judged on a computer that kept its speed. Python standard library only.
"""
import argparse
import json
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from testbed import MONITORING, Pace, Testbed, Usage, sql  # noqa: E402
from apps import check, failed, inspect  # noqa: E402

SERVICES = ["core-platform", "location-gateway", "envoy", "postgres", "pgbouncer", "redis", "kafka", "osrm", "ratelimit", "payment-simulator", "load-phones"]
WISHED = 500   # bookings a second: the goal of docs/ROADMAP.md for the whole platform, on real servers
OFFER = 500    # ms from the tap on "Book" to the driver's phone, for 99 of 100
STEPS = ("price", "book", "accept", "arrive", "start", "complete")


def disk():
    """How often Postgres has waited until something was on the disk, and for how many milliseconds in all."""
    syncs, ms = sql("SELECT wal_sync, wal_sync_time FROM pg_stat_wal").split("|")
    return int(syncs), float(ms)


def measured(bed, names, test, *options):
    """Runs the phones, and looks at the containers and the disk while they measure (not while they warm up)."""
    usage, used, waits = Usage(*names), {}, []

    def hear(line):
        print("  " + line, flush=True)
        if line.startswith("measuring"):
            usage.start()
            waits.append(disk())
        elif line == "enough" and hasattr(usage, "at"):
            used.update(usage.stop())
            waits.append(disk())
    bed.start(test, *options, log=hear)
    return bed.results(), used, waits


def table(used):
    print(f"\n  {'':20} {'CPUs in use':>12} {'memory':>10}")
    for name, (cpus, memory) in sorted(used.items(), key=lambda x: -x[1][0]):
        print(f"  {name:20} {cpus:12.2f} {memory / 2**20:7.0f} MB")


def room(phones):
    """More phones than production allows for one gateway: it and Envoy get the memory for them."""
    return {} if phones <= 4000 else {"sockets": phones, "gateway": f"{(48 + phones * 52 // 1024) * 5 // 4}m", "envoy": f"{(200 + phones * 100 // 1024) * 5 // 4}m"}


def rides(o):
    drivers, riders = o.drivers or round(o.rate * 40), o.riders or round(o.rate * 80)
    services = [s for s in SERVICES if s == "load-phones" or inspect(f"uber-{s}", "{{.State.Running}}") == "true"]   # GitHub has no road map
    with Testbed(drivers, riders, stop=[m for m in MONITORING if not (o.traces and m == "jaeger")], **room(drivers + riders)) as bed, Pace() as pace:
        results, used, waits = measured(bed, services, "rides", "-drivers", str(drivers), "-riders", str(riders), "-open", str(min(200, drivers)),
                                 "-rate", str(o.rate), "-warm", f"{o.warm}s", "-for", f"{o.seconds}s")
        table(used)
        times, counts = results["times"], results["counts"]
        asked = sum(times[s]["count"] for s in STEPS if s in times)
        bad = {k: n for k, n in counts.items() if k.split(": ")[0] in STEPS and ": " in k}
        booked, done = (sum(s[what] for s in results["seconds"][:o.seconds]) / o.seconds for what in ("booked", "done"))
        offer = times["tap to offer on driver's phone"]
        syncs, waited = (after - before for before, after in zip(*waits))
        ours = sum(c for n, (c, _) in used.items() if n != "load-phones")
        print(f"\n  {booked:.1f} bookings and {done:.1f} finished rides a second; {sum(bad.values())} of {asked + sum(bad.values())} requests of riders and drivers refused or without an answer"
              f"\n  tap to the driver's phone: half within {offer['p50_ms']:.0f} ms, 99 of 100 within {offer['p99_ms']:.0f} ms"
              f"\n  one ride costs {1000 * ours / booked:.0f} ms of CPU in all services together, and Postgres waits {syncs / booked / o.seconds:.0f} times for the disk, {waited / max(1, syncs):.1f} ms each time")
        share, goals = pace.share(), {
            f"99 of 100 offers arrive within {OFFER} ms": offer["p99_ms"] <= OFFER,
            "at most one in 1,000 requests had to be repeated": sum(bad.values()) <= asked / 1000,
            "nearly as many rides end as begin": done >= 0.8 * min(booked, o.rate),
            f"{WISHED} bookings a second": booked >= WISHED,
        }
        print(f"\n  {pace.computer()}. It kept {100 * share:.0f} % of its speed." + ("" if valid(share) else " Its times say something about the computer, not about the platform: the goals are not judged."))
        for goal, met in goals.items() if valid(share) else ():
            print(f"  {'reached' if met else 'MISSED ':8} {goal}")
        print()
        if o.overload:   # on a bigger computer the same rate is no overload any more, and the test would be green for nothing
            check(f"{o.rate:g} bookings a second really were too many for this computer", "" if sum(bad.values()) > asked / 100 else "hardly anything was refused: take a higher RATE")
            check("as many rides end as begin, nearly", "" if done >= 0.7 * booked else f"{booked:.1f} begun and {done:.1f} ended a second")
        bed.books(results)
        return {"kind": "rides", "rate": o.rate, "drivers": drivers, "riders": riders, "speed_kept": share, "booked": booked, "done": done, "times": times, "problems": bad, "goals": goals, "disk_waits": syncs, "disk_wait_ms": waited / max(1, syncs),
                "cpus": {n: c for n, (c, _) in used.items()}, "memory_mb": {n: m / 2**20 for n, (_, m) in used.items()}}


def sockets(o):
    """Half are drivers, who say every 4 seconds where they are; the others only have the app open."""
    many = o.sockets
    names = ["location-gateway", "envoy", "redis"]
    with Testbed(many // 2, many - many // 2, stop=MONITORING, **room(many)) as bed, Pace() as pace:
        empty = Usage(*names).start().stop()
        results, used, _ = measured(bed, [*names, "load-phones"], "sockets", "-drivers", str(many // 2), "-riders", str(many - many // 2),
                                 "-open", str(o.open), "-warm", "10s", "-for", f"{o.seconds}s")
        table(used)
        each = {n: (used[n][1] - empty[n][1]) / many / 1024 for n in names}
        print("\n  one more phone costs " + ", ".join(f"{kb:.0f} KB in {n}" for n, kb in each.items()))
        lost = sum(n for k, n in results["counts"].items() if k.startswith("socket"))
        check(f"{many} phones were connected all the time, and none was cut off", "" if not lost else {k: n for k, n in results["counts"].items() if k.startswith("socket")})
        ack = results["times"]["position to ack"]
        print(f"  {ack['per_second']:.0f} positions a second; half were confirmed within {ack['p50_ms']:.0f} ms, 99 of 100 within {ack['p99_ms']:.0f} ms"
              f"\n  {pace.computer()}. It kept {100 * pace.share():.0f} % of its speed." + ("" if valid(pace.share()) else " The times are not valid, the memory is."))
        return {"kind": "sockets", "sockets": many, "speed_kept": pace.share(), "times": results["times"], "problems": results["counts"], "kb_per_phone": each,
                "cpus": {n: c for n, (c, _) in used.items()}, "memory_mb": {n: m / 2**20 for n, (_, m) in used.items()}}


def valid(share):
    return share >= 0.7


def main():
    options = argparse.ArgumentParser()
    options.add_argument("--rate", type=float, default=5, help="bookings a second")
    options.add_argument("--drivers", type=int)
    options.add_argument("--riders", type=int)
    options.add_argument("--sockets", type=int, help="only connect so many phones, and look at the memory")
    options.add_argument("--open", type=int, default=100, help="phones that connect per second, with --sockets")
    options.add_argument("--warm", type=int, default=240, help="seconds before measuring, with more and more bookings: a Java program that has just started spends almost half of its CPU time on compiling itself")
    options.add_argument("--seconds", type=int, default=45)
    options.add_argument("--overload", action="store_true", help="the rate is meant to be too much; fails if it was not")
    options.add_argument("--traces", action="store_true", help="Jaeger stays on")
    options.add_argument("--json", help="file for the numbers")
    o = options.parse_args()
    numbers = sockets(o) if o.sockets else rides(o)
    if o.json:
        pathlib.Path(o.json).write_text(json.dumps(numbers, indent=1))
    sys.exit(bool(failed))


if __name__ == "__main__":
    main()
