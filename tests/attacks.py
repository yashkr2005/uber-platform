#!/usr/bin/env python3
"""make attacks: does anybody who rides notice that the platform is being attacked?

Riders book and drivers drive (tests/load), and in the middle of it four attacks begin at once
(tests/k6/attacks.js): made-up IDs, a flood of logins, a flood of requests for codes, and
everybody at the same place at the same moment. The attackers must get nothing. The riders must
get what they always get.

The same attack comes once before, while the platform warms up. It is not judged: a Java program
that has just started is busy compiling what refuses attackers, and how long that takes says
something about the first minutes after a release, not about attacks.

Python standard library only; k6 runs in a container.
"""
import argparse
import json
import pathlib
import sys
import time

sys.dont_write_bytecode = True
from testbed import ALPINE, MONITORING, ROOT, Pace, Testbed, Usage, docker, run, sql  # noqa: E402
from apps import check, failed  # noqa: E402

K6 = "grafana/k6:2.4.0@sha256:3d8e5c7f1d53ec59408c2ffbd9943602a0985ffcbd4a2430ec00f3ffca89796e"
BOTS = 60   # accounts of attackers
REHEARSAL, CALM = 80, 70   # seconds. Alarms about floods look at the last minute: the second attack must find everything calm
SERVICES = ("core-platform", "envoy", "location-gateway", "postgres", "pgbouncer", "redis", "kafka", "ratelimit", "load-phones", "load-bots")


def attackers(bed, seconds, rate):
    """k6 with an address of its own for every connection, out of a range that nobody else has."""
    net = bed.addresses().rsplit(".", 2)[0]
    where = f"{net}.64.0/18"
    for old in ("attacks.json", "bots"):   # of the rehearsal
        (pathlib.Path(bed.folder.name) / old).unlink(missing_ok=True)
    begin = time.time()
    code, text = run("docker", "run", "-d", "--name", "uber-load-bots", "--network", "uber-platform_public", "--user", "0", "--cap-add", "NET_ADMIN",
                     "--sysctl", "net.ipv4.ip_nonlocal_bind=1", "--sysctl", "net.ipv4.conf.all.arp_announce=2", "--ulimit", "nofile=50000:50000",
                     "-e", "SSL_CERT_FILE=/tls/ca.crt", "-e", "EDGE=https://envoy:8443", "-e", f"RATE={rate}", "-e", f"LENGTH={seconds}s", "-e", "K6_NO_USAGE_REPORT=true",
                     "-v", "uber-platform_tls_public:/tls:ro", "-v", f"{ROOT}/tests/k6:/k6:ro", "-v", f"{bed.folder.name}:/out", "--entrypoint", "sh", K6,
                     "-c", f"ip route add local {where} dev lo && until [ -f /out/bots ]; do sleep 0.1; done; exec k6 run --quiet --no-color --local-ips={where} /k6/attacks.js")
    assert code == 0, text
    address = docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", "uber-load-bots")
    code, text = bed.router("replace", where, "via", address)
    assert code == 0, text
    usage = Usage(*SERVICES).start()
    (pathlib.Path(bed.folder.name) / "bots").touch()
    time.sleep(seconds)
    used = usage.stop()
    code, text = run("docker", "wait", "uber-load-bots", seconds=120)
    log = run("docker", "logs", "uber-load-bots")[1]
    run("docker", "rm", "uber-load-bots")
    bed.router("del", where)
    return used, log, time.time() - begin


def main():
    options = argparse.ArgumentParser()
    options.add_argument("--rate", type=float, default=2, help="bookings a second")
    options.add_argument("--attack", type=int, default=40, help="requests a second, of each kind")
    options.add_argument("--seconds", type=int, default=60)
    o = options.parse_args()
    drivers, riders = int(o.rate * 40), int(o.rate * 60)
    with Testbed(drivers, riders + BOTS, stop=MONITORING, captcha=True) as bed, Pace() as pace:
        tokens = docker("run", "--rm", "--network", "none", "-e", "AUTH_JWT_PRIVATE_KEY", "-v", "uber-go:/go:ro", ALPINE, "/go/load", "tokens",
                        "-drivers", str(riders), "-riders", str(BOTS), env=bed.keys())
        (pathlib.Path(bed.folder.name) / "tokens").write_text(tokens)
        started, summary = [], pathlib.Path(bed.folder.name) / "attacks.json"

        def wait_for(what):
            while not any(line.startswith(what) for line in started):
                assert bed.phones.poll() is None, started
                time.sleep(0.5)
        bed.start("rides", "-drivers", str(drivers), "-riders", str(riders), "-open", "20", "-rate", str(o.rate), "-warm", f"{REHEARSAL + CALM + 30}s", "-for", f"{o.seconds + 20}s",
                  log=lambda line: started.append(line))
        wait_for("warm-up")
        accounts = sql("SELECT count(*) FROM users")
        attackers(bed, REHEARSAL, o.attack)
        before, ended = json.loads(summary.read_text()), time.time()
        wait_for("measuring")
        time.sleep(max(5, ended + CALM - time.time()))
        used, log, took = attackers(bed, o.seconds, o.attack)
        riders_saw = bed.results()

        shares = [f"{100 * before.get(f'answered_right{{attack:{name}}}', {}).get('rate', 0):.1f} %" for name in ("random_ids", "login_flood", "code_flood", "same_place")]
        print(f"\nThe rehearsal, right after the start: {', '.join(shares)} of the four kinds answered as they should be (not judged)")
        found = json.loads(summary.read_text())
        print(f"\nThe attackers ({4 * o.attack} requests a second for {o.seconds} s, each connection from another address)")
        for name, what in (("random_ids", "made-up IDs of trips: no trip, and no hint whether one exists"), ("login_flood", "guessed passwords: nobody gets in"),
                           ("code_flood", "requests for codes: accepted or refused, never a mistake of ours"), ("same_place", "everybody at the same place: a price or 'too many', never a mistake of ours")):
            sent, good = found.get(f"answers{{attack:{name}}}", {}), found.get(f"answered_right{{attack:{name}}}", {})
            check(f"{what} ({sent.get('count', 0):.0f} requests)", "" if sent.get("ok") and good.get("ok") else f"only {100 * good.get('rate', 0):.2f} % answered as they should be\n" + log[-900:])
        accepted = found.get("codes_accepted", {}).get("count", 0)
        check(f"the budget for codes holds: {accepted:.0f} accepted", "" if 0 < accepted <= 300 * (took / 60 + 1) else f"{accepted:.0f} in {took:.0f} s, more than 300 a minute")
        check("nobody has a new account", sql("SELECT count(*) FROM users") != accounts and "somebody has")

        print("\nThe riders meanwhile")
        times, counts = riders_saw["times"], riders_saw["counts"]
        asked = sum(t["count"] for name, t in times.items() if name in ("price", "book", "accept", "arrive", "start", "complete"))
        bad = {k: n for k, n in counts.items() if ": " in k and not k.startswith("position") and k.split(": ")[0] in ("price", "book", "accept", "arrive", "start", "complete")}
        check(f"at most one in 200 of their {asked} requests had to be repeated", "" if sum(bad.values()) <= asked / 200 else bad)
        check(f"a booking takes {times['book']['p50_ms']:.0f} ms, 95 of 100 at most {times['book']['p95_ms']:.0f} ms (goal: under a second)", "" if times["book"]["p95_ms"] < 1000 else "too slow")
        bed.books(riders_saw)
        print("\nCPUs in use during the attack: " + ", ".join(f"{name} {cpus:.2f}" for name, (cpus, _) in sorted(used.items(), key=lambda x: -x[1][0])))
        print(f"The attackers' program runs on the same computer: {pace.computer()}. It kept {100 * pace.share():.0f} % of its speed")
    print(f"\n\033[31m{len(failed)} problems.\033[0m" if failed else "\n\033[32mThe attackers got nothing, and nobody who rides noticed them.\033[0m")
    sys.exit(bool(failed))


if __name__ == "__main__":
    main()
