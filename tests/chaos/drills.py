#!/usr/bin/env python3
"""make chaos: what happens to people when something breaks while they ride?

Riders book without a break, and one service after the other is killed or frozen. Frozen is
the worse of the two: a dead service says "no" at once, a frozen one lets everybody wait. The
system must recover by itself; nobody here helps it. At the end the books are checked: no trip
given to two drivers, no event lost, no payment missing or made twice.

  make chaos                    all drills, about 12 minutes
  make chaos DRILL="redis"      only those with this word in their name

It uses a database of its own (tests/testbed.py), and the production profile must be running.
Python standard library only.
"""
import argparse
import pathlib
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from testbed import ALPINE, MONITORING, Pace, Testbed, sql  # noqa: E402
from apps import check, failed, inspect, run  # noqa: E402

STEPS = {   # what people do -> the moment it is done, in the database
    "book": "SELECT created_at AS at FROM trips",
    "find a driver": "SELECT assigned_at AS at FROM trips WHERE assigned_at IS NOT NULL",
    "finish the ride": "SELECT completed_at AS at FROM trips WHERE completed_at IS NOT NULL",
    "pay": "SELECT paid_at AS at FROM payments WHERE paid_at IS NOT NULL",
}


def kill(name):
    """As if the program had crashed, or Linux had ended it for want of memory. Docker starts it
    again, as Kubernetes would. (docker kill would count as "somebody wants it to be off".)"""
    pid = inspect(f"uber-{name}", "{{.State.Pid}}")
    code, text = run("docker", "run", "--rm", "--privileged", "--pid=host", ALPINE, "kill", "-9", pid)
    assert code == 0, text


def freeze(name):
    assert run("docker", "pause", f"uber-{name}")[0] == 0


def thaw(name):
    run("docker", "unpause", f"uber-{name}")


# (name, how it breaks, seconds it stays broken, what still works meanwhile, seconds until everything works again)
DRILLS = [
    ("core-platform is killed", "core-platform", 0, [], 90),
    ("location-gateway is killed", "location-gateway", 0, ["book"], 60),
    ("Envoy is killed", "envoy", 0, [], 60),
    ("Postgres is killed", "postgres", 0, [], 90),
    ("PgBouncer is killed", "pgbouncer", 0, [], 60),
    ("Redis is killed, and with it everything it knew", "redis", 0, [], 90),
    ("Kafka is killed", "kafka", 0, ["book"], 120),
    ("Postgres is frozen", "postgres", 15, [], 60),
    ("the copy of the database is frozen", "postgres-replica", 20, ["book", "find a driver", "finish the ride", "pay"], 10),
    ("Redis is frozen", "redis", 15, [], 60),
    ("Kafka is frozen", "kafka", 20, ["book"], 60),
    ("the road map (OSRM) is frozen", "osrm", 20, ["book", "find a driver", "finish the ride", "pay"], 10),
    ("the payment provider is frozen", "payment-simulator", 20, ["book", "find a driver", "finish the ride"], 90),
    ("location-gateway is frozen", "location-gateway", 15, ["book"], 60),
]


def moment():
    return time.strftime("%Y-%m-%d %H:%M:%S", time.gmtime()) + f".{int(time.time() % 1 * 1000):03d}+00"


def works_again(since, limit):
    """Somebody who booked after that moment has paid, and nobody from before it still waits for a driver.
    (The second half was missing at first. Newcomers rode, and two hundred others waited for two minutes.)"""
    until = time.time() + limit
    while time.time() < until:
        try:
            if sql(f"""SELECT 1 FROM trips t JOIN payments p USING (trip_id) WHERE t.created_at > '{since}' AND p.paid_at IS NOT NULL
                       AND NOT EXISTS (SELECT 1 FROM active_trips WHERE driver_id IS NULL AND trip_created_at <= '{since}'::timestamptz) LIMIT 1"""):
                return True
        except RuntimeError:   # the database is what is broken
            pass
        time.sleep(1)
    return False


def main():
    options = argparse.ArgumentParser()
    options.add_argument("--only", default="")
    options.add_argument("--rate", type=float, default=2)
    o = options.parse_args()
    drills = [d for d in DRILLS if o.only.lower() in d[0].lower()]
    if not drills:
        sys.exit(f"No drill has {o.only!r} in its name: " + ", ".join(d[0] for d in DRILLS))
    for drill in [d for d in drills if inspect(f"uber-{d[1]}", "{{.State.Running}}") != "true"]:   # GitHub has no road map
        print(f"  left out: {drill[0]} (it does not run here)")
        drills.remove(drill)
    drivers, riders = int(o.rate * 60), int(o.rate * 120)
    done = []
    with Testbed(drivers, riders, stop=MONITORING) as bed, Pace() as pace:
        bed.start("rides", "-drivers", str(drivers), "-riders", str(riders), "-open", "20", "-rate", str(o.rate), "-warm", "20s", "-for", "1h",
                  "-until", "/out/enough", "-patience", "3m", log=lambda line: None)
        begin = moment()
        assert works_again(begin, 180), "no ride works, even before anything is broken"
        try:
            for name, service, seconds, meanwhile, limit in drills:
                time.sleep(6)   # everything is as always
                broken = moment()
                restarts = inspect(f"uber-{service}", "{{.RestartCount}}")
                if seconds:
                    freeze(service)
                    time.sleep(seconds)
                    thaw(service)
                else:
                    kill(service)
                if service == "envoy":   # the way to the phones is a part of the test, and it was in Envoy's network
                    while bed.router(*bed.way)[0]:
                        time.sleep(0.2)
                repaired = moment() if seconds else broken
                well = works_again(repaired, limit)
                again = seconds or inspect(f"uber-{service}", "{{.RestartCount}}") != restarts
                check(f"{name}{f' for {seconds} s' if seconds else ''}: it recovers by itself", "" if well and again else f"not within {limit} s" if again else "nobody has started it again")
                done.append((name, seconds, meanwhile, broken, repaired))
        finally:
            for service in {d[1] for d in drills if d[2]}:
                thaw(service)
        (pathlib.Path(bed.folder.name) / "enough").touch()
        results = bed.results()

        print("\nWhat people noticed")
        print(f"  {'':50} {'meanwhile':>22}   {'after it, the first one can ...':>40}")
        print(f"  {'':50} {'book / find / pay':>22}   {'book':>8} {'find':>8} {'finish':>8} {'pay':>8}")
        for name, seconds, meanwhile, broken, repaired in done:
            counts, first = {}, {}
            for step, query in STEPS.items():
                # The first two seconds do not count: what was on its way still arrives.
                many, after = sql(f"""WITH x AS ({query}) SELECT count(*) FILTER (WHERE at > '{broken}'::timestamptz + interval '2 s' AND at <= '{repaired}'),
                                      round(extract(epoch FROM min(at) FILTER (WHERE at > '{repaired}'::timestamptz + interval '{0 if seconds else 0.5} s') - '{repaired}'::timestamptz), 1) FROM x""").split("|")
                counts[step], first[step] = int(many), after
            expected = o.rate * (seconds - 2)
            share = " / ".join(f"{100 * counts[s] / expected:.0f} %" for s in ("book", "find a driver", "pay")) if seconds else "-"
            print(f"  {name[:50]:50} {share:>22}   " + " ".join(f"{first[s]:>6} s" for s in STEPS))
            for step in meanwhile if seconds else ():
                check(f"{name}: meanwhile people can {step}", "" if counts[step] >= 0.4 * expected else f"{counts[step]} in {seconds} s instead of about {expected:.0f}")
        print()
        bed.books(results, waiting=180)
        print(f"\n{pace.computer()}. It kept {100 * pace.share():.0f} % of its speed" + ("; on a rested one the times above are shorter" if pace.share() < 0.7 else ""))
        for what, n in sorted(results["counts"].items(), key=lambda x: -x[1])[:25]:
            print(f"  {n:6} {what}")
    print(f"\n\033[31m{len(failed)} problems.\033[0m" if failed else "\n\033[32mWhatever broke, nobody lost a ride or a rupee.\033[0m")
    sys.exit(bool(failed))


if __name__ == "__main__":
    main()
