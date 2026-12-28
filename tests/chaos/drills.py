#!/usr/bin/env python3
"""make chaos: what happens to people when something breaks while they ride?

Riders book without a break, and one service after the other is killed or frozen. Frozen is
the worse of the two: a dead service says "no" at once, a frozen one lets everybody wait. The
system must recover by itself; nobody here helps it. At the end the books are checked: no trip
given to two drivers, no event lost, no payment missing or made twice.

  make chaos                    all drills, about 15 minutes
  make chaos DRILL="redis"      only those with this word in their name

It uses a database of its own (tests/testbed.py), and the production profile must be running.
Python standard library only.
"""
import argparse
import pathlib
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from testbed import ALPINE, DB, MONITORING, ROOT, Pace, Testbed, Usage, sql  # noqa: E402
from apps import check, failed, inspect, run  # noqa: E402

STEPS = {   # what people do -> the moment it is done, in the database
    "book": "SELECT created_at AS at FROM trips",
    "find a driver": "SELECT assigned_at AS at FROM trips WHERE assigned_at IS NOT NULL",
    "finish the ride": "SELECT completed_at AS at FROM trips WHERE completed_at IS NOT NULL",
    "pay": "SELECT paid_at AS at FROM payments WHERE paid_at IS NOT NULL",
}


def kill(name):
    """As if the program had crashed, or Linux had ended it for want of memory. Docker starts it
    again, as Kubernetes would. (docker kill would count as "somebody wants it to be off".)
    @return the moment it died, and whether somebody has started it again. The order to kill takes a second or more
    by itself. When that was counted too, people seemed to be served again after 0.6 s: it was not dead yet."""
    pid, starts = (inspect(f"uber-{name}", what) for what in ("{{.State.Pid}}", "{{.RestartCount}}"))
    code, text = run("docker", "run", "--rm", "--privileged", "--pid=host", ALPINE, "kill", "-9", pid)
    assert code == 0, text
    until = time.time() + 60   # Docker waits a little longer before each start
    while time.time() < until:
        if inspect(f"uber-{name}", "{{.RestartCount}}") != starts:
            return inspect(f"uber-{name}", "{{.State.FinishedAt}}"), True
        time.sleep(0.1)
    return moment(), False


def freeze(name):
    assert run("docker", "pause", f"uber-{name}")[0] == 0


def thaw(name):
    run("docker", "unpause", f"uber-{name}")


RIDE = 75   # seconds a newcomer may need from the booking to the payment, on a slow computer

# (name, how it breaks, seconds it stays broken, what still works meanwhile, seconds nobody can do one of the steps at most)
# The last number is two to three times what a slow computer needed. It was 60 to 120 for all, and so nothing complained
# when nobody found a driver for a minute after Redis had been killed, although Redis itself was back after one second.
DRILLS = [
    ("core-platform is killed", "core-platform", 0, [], 75),
    ("location-gateway is killed", "location-gateway", 0, ["book"], 15),
    ("Envoy is killed", "envoy", 0, [], 15),
    ("Postgres is killed", "postgres", 0, [], 35),
    ("PgBouncer is killed", "pgbouncer", 0, [], 15),
    ("Redis is killed, and with it everything it knew", "redis", 0, [], 15),
    ("Kafka is killed", "kafka", 0, ["book"], 35),   # payments wait until it has started; there is only one here
    ("Kafka gets a new container", "kafka", 0, ["book"], 45),   # an update does that; what is not in a volume is gone then
    ("Postgres is frozen", "postgres", 15, [], 15),
    ("the copy of the database is frozen", "postgres-replica", 20, ["book", "find a driver", "finish the ride", "pay"], 10),
    ("Redis is frozen", "redis", 15, [], 15),
    ("Kafka is frozen", "kafka", 20, ["book"], 15),
    ("the road map (OSRM) is frozen", "osrm", 20, ["book", "find a driver", "finish the ride", "pay"], 10),
    ("the payment provider is frozen", "payment-simulator", 20, ["book", "find a driver", "finish the ride"], 15),
    ("location-gateway is frozen", "location-gateway", 15, ["book"], 15),
    ("Kafka loses its disk (make events-resend)", "kafka", 0, ["book"], 120),   # the last one: from here on another Kafka holds the events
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
                if done:
                    done[-1].append(broken)
                again = True
                if seconds:
                    freeze(service)
                    time.sleep(seconds)
                    thaw(service)
                    repaired = moment()
                elif name.endswith("gets a new container"):
                    bed.compose("up", "-d", "--wait", "--no-deps", "--force-recreate", service)
                    repaired = broken
                elif "loses its disk" in name:   # the only drill that needs somebody: a runbook says what to do
                    bed.lose_kafka()
                    since = time.strftime("%Y-%m-%d %H:%M", time.localtime(time.time() - 7200))
                    code, text = run(str(ROOT / "scripts/ops/events-resend.sh"), env={"SINCE": since, "EVENTS_DB": DB}, seconds=240)
                    check(f"{name}: the database sends its events again", "" if code == 0 else text[-600:])
                    print("  " + " ".join(line for line in text.split("\n") if "The topics are" in line or "Sent again" in line or "All of them" in line))
                    repaired = broken
                else:
                    broken, again = kill(service)
                    repaired = broken
                if service == "envoy":   # the way to the phones is a part of the test, and it was in Envoy's network
                    while bed.router(*bed.way)[0]:
                        time.sleep(0.2)
                well = works_again(repaired, limit + RIDE)
                check(f"{name}{f' for {seconds} s' if seconds else ''}: it recovers by itself", "" if well and again else f"not within {limit + RIDE} s" if again else "nobody has started it again")
                done.append([name, seconds, meanwhile, limit, broken, repaired])
            time.sleep(6)
            done[-1].append(moment())
        finally:
            for service in {d[1] for d in drills if d[2]}:
                thaw(service)
        (pathlib.Path(bed.folder.name) / "enough").touch()
        results = bed.results()

        print("\nWhat people noticed")
        print(f"  {'':50} {'meanwhile':>22}   {'then nobody could do it for so long':>38}")
        print(f"  {'':50} {'book / find / pay':>22}   {'book':>8} {'find':>8} {'finish':>8} {'pay':>8}")
        for name, seconds, meanwhile, limit, broken, repaired, end in done:   # at 2 rides a second, a pause of 2 s is normal
            counts, pause = {}, {}
            for step, query in STEPS.items():
                # The first two seconds do not count: what was on its way still arrives.
                # And afterwards the longest pause counts, not the first success: that may have been on its way, too.
                # The end counts like a success: else a step that never works again would look like one that always worked.
                many, longest = sql(f"""WITH x AS (SELECT at, true AS real FROM ({query}) q WHERE at <= '{end}' UNION ALL SELECT '{end}', false),
                                             y AS (SELECT at, real, greatest(lag(at) OVER (ORDER BY at), '{repaired}') AS before FROM x)
                                        SELECT count(*) FILTER (WHERE real AND at > '{broken}'::timestamptz + interval '2 s' AND at <= '{repaired}'),
                                               round(extract(epoch FROM max(at - before) FILTER (WHERE at > '{repaired}')), 1) FROM y""").split("|")
                counts[step], pause[step] = int(many), longest
            expected = o.rate * (seconds - 2)
            share = " / ".join(f"{100 * counts[s] / expected:.0f} %" for s in ("book", "find a driver", "pay")) if seconds else "-"
            print(f"  {name[:50]:50} {share:>22}   " + " ".join(f"{pause[s]:>6} s" for s in STEPS))
            late = [f"{step} for {pause[step] or 'ever'} s" for step in STEPS if not pause[step] or float(pause[step]) > limit]
            check(f"{name}: no step fails for more than {limit} s", f"nobody could {', '.join(late)}" if late else "")
            for step in meanwhile if seconds else ():
                check(f"{name}: meanwhile people can {step}", "" if counts[step] >= 0.4 * expected else f"{counts[step]} in {seconds} s instead of about {expected:.0f}")
        print()
        if bed.empty:
            many = sum(bed.offsets("driver.location").values())
            check(f"the new Kafka gets positions of drivers, too ({many})", "" if many else "none: location-gateway has not noticed that it is another one")
        bed.books(results, waiting=180)
        # A library that has lost its way asks again and again without a pause. With many CPUs nobody notices; with two,
        # nobody got an answer any more.
        usage = Usage("core-platform").start()
        time.sleep(10)
        cpus = usage.stop()["core-platform"][0]
        check(f"core-platform rests now that nobody rides ({cpus:.2f} CPUs)", "" if cpus < 0.5 else "something in it runs in circles: docker kill -s QUIT uber-core-platform writes what into its log")
        print(f"\n{pace.computer()}. It kept {100 * pace.share():.0f} % of its speed" + ("; on a rested one the times above are shorter" if pace.share() < 0.7 else ""))
        for what, n in sorted(results["counts"].items(), key=lambda x: -x[1])[:25]:
            print(f"  {n:6} {what}")
    print(f"\n\033[31m{len(failed)} problems.\033[0m" if failed else "\n\033[32mWhatever broke, nobody lost a ride or a rupee.\033[0m")
    sys.exit(bool(failed))


if __name__ == "__main__":
    main()
