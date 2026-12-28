"""The place where the load tests and the outages happen: the production profile with a
database of its own, thousands of accounts in it, and a program full of phones (tests/load).

Afterwards the books are checked: what every phone was told, what the database holds and what
went through Kafka must be one and the same story. Python standard library only.
"""
import http.client
import json
import os
import pathlib
import re
import socket
import subprocess
import sys
import tempfile
import threading
import time

sys.dont_write_bytecode = True
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "scripts/lib"))
import cpu_profile  # noqa: E402
from apps import ENV, PATH, ROOT, check, inspect, run  # noqa: E402

DB = "uber_load"
GO = re.search(r"^FROM (golang:\S+)", (ROOT / "services/location-gateway/Dockerfile").read_text(), re.M)[1]
ALPINE = "alpine:3.22@sha256:49340b346798875b5592e5d420241f2f9cfba5f47e62ebb1446a1b34734e898f"
MONITORING = ["grafana", "prometheus", "alertmanager", "jaeger", "postgres-exporter", "pgbouncer-exporter", "redis-exporter",
              "redis-ratelimit-exporter", "kafka-exporter"]


def docker(*words, seconds=120, stdin="", env=None):
    code, text = run("docker", *words, seconds=seconds, stdin=stdin, env=env)
    if code:
        raise RuntimeError(f"docker {' '.join(words[:4])} ...: {text.strip()[-1500:]}")
    return text.strip()


def sql(query, db=DB):
    return docker("exec", "-i", "uber-postgres", "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-U", ENV["POSTGRES_USER"], "-d", db, stdin=query)


class Testbed:
    """with Testbed(drivers=500, riders=1000) as bed: ..."""

    def __init__(self, drivers, riders, stop=(), java="", captcha=False, sockets=None, **memory):
        """captcha: with a stand-in for Cloudflare (tests/load/captcha.go);
        PROFILE=yes in the environment: afterwards a list of what core-platform's CPU time was used for;
        sockets: how many one gateway takes, if not what production allows;
        memory: core, gateway, envoy, e.g. gateway="1g"; without it, what production has"""
        self.drivers, self.riders, self.stopped = drivers, riders, [f"uber-{name}" for name in stop]
        self.folder = tempfile.TemporaryDirectory(prefix="uber-testbed-")
        self.env = {"STAND_INS": "yes", "TESTBED": self.folder.name, "TESTBED_JAVA": java, **{f"{name.upper()}_MEMORY": size for name, size in memory.items()}}
        self.phones, self.captcha, self.profile = None, captcha, os.environ.get("PROFILE") == "yes"
        self.empty = False   # Kafka runs on an empty disk (lose_kafka)
        if sockets:
            self.env["GATEWAY_SOCKETS"] = str(max(sockets, 4000))
        if captcha:
            self.env["TESTBED_CAPTCHA"] = "http://uber-load-captcha:8096/"

    @staticmethod
    def keys():
        return {"AUTH_JWT_PRIVATE_KEY": ENV["AUTH_JWT_PRIVATE_KEY"]}   # by environment only: a command line is visible to everybody

    def compose(self, *words, ours=True, seconds=240):
        files = ["infra/docker-compose.yml", "infra/docker-compose.prod.yml"] + (["tests/testbed.yml"] if ours else [])
        if ours and "uber-jaeger" in self.stopped:   # nobody listens: collecting traces would only cost time
            files.append(pathlib.Path(self.folder.name) / "quiet.yml")
            files[-1].write_text("services:\n  core-platform:\n    environment:\n      MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT: !reset null\n"
                                 "  location-gateway:\n    environment:\n      OTLP_TRACES_ADDR: !reset null\n")
        if ours and self.profile:
            files.append(pathlib.Path(self.folder.name) / "profile.yml")
            # As arguments, not in JAVA_TOOL_OPTIONS:
            # the health check is a Java program too, and wrote its own recording over this one.
            files[-1].write_text(f'services:\n  core-platform:\n    volumes: ["{self.folder.name}:/out"]\n    command: ["-XX:StartFlightRecording=delay=5s,settings=profile,dumponexit=true,filename=/out/core.jfr", '
                                 '"-XX:FlightRecorderOptions=repository=/out,stackdepth=200", "com.uber.CorePlatformApplication"]\n')
        profiles = ["stand-ins"] + (["osrm"] if (ROOT / "infra/osrm/data/map.osrm.properties").exists() else [])
        return docker("compose", *(w for f in files for w in ("-f", str(ROOT / f))), *(w for p in profiles for w in ("--profile", p)), *words,
                      seconds=seconds, env=self.env if ours else {"STAND_INS": "yes"})

    def __enter__(self):
        if inspect("uber-core-platform", "{{.State.Running}} {{.Config.Image}}")[:9] != "true uber" or inspect("uber-envoy", "{{.State.Running}}") != "true":
            sys.exit("This needs the production profile: make prod-up STAND_INS=yes")
        print("a database of its own", flush=True)
        try:
            settings = (ROOT / "infra/pgbouncer.ini").read_text()
            place = pathlib.Path(self.folder.name) / "pgbouncer.ini"
            place.write_text(settings.replace("dbname=uber_core", f"dbname={DB}"))
            place.chmod(0o644)
            os.chmod(self.folder.name, 0o777 if self.profile else 0o755)   # Java writes its recording there
            for name in self.stopped:
                run("docker", "stop", "-t", "10", name)
            docker("stop", "uber-core-platform", "uber-pgbouncer")
            sql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)", ENV["POSTGRES_DB"])
            sql(f"CREATE DATABASE {DB}", ENV["POSTGRES_DB"])
            self.compose("run", "--rm", "--no-deps", "-T", "core-migrate")
            self.people()
            self.services()
            self.build()
            if self.captcha:
                docker("run", "-d", "--rm", "--name", "uber-load-captcha", "--network", "uber-platform_edge", "-v", "uber-go:/go:ro", ALPINE, "/go/load", "captcha")
            self.started = self.offsets("trip.events")
            self.dead = self.offsets("trip.events.DLT")
        except BaseException:
            self.__exit__()
            raise
        return self

    def __exit__(self, *_):
        print("back to the real database", flush=True)
        if self.phones and self.phones.poll() is None:
            run("docker", "stop", "-t", "3", "uber-load-phones")
        for name in ("uber-load-captcha", "uber-load-bots") if self.captcha else ():
            run("docker", "stop", "-t", "1", name)
        if self.captcha:
            run("docker", "rm", "uber-load-bots")
        run("docker", "stop", "uber-core-platform", "uber-pgbouncer", seconds=120)
        if self.profile and (pathlib.Path(self.folder.name) / "core.jfr").exists():
            cpu_profile.show(pathlib.Path(self.folder.name) / "core.jfr")
        if self.empty:
            self.compose("up", "-d", "--wait", "--no-deps", "kafka", ours=False)   # its real disk again
        self.services(ours=False)
        sql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)", ENV["POSTGRES_DB"])
        for name in self.stopped:
            run("docker", "start", name)
        try:
            self.folder.cleanup()
        except OSError:   # on Linux, files of the containers belong to root (and macOS' Python 3.9 has no ignore_cleanup_errors)
            pass

    def services(self, ours=True):
        self.compose("up", "-d", "--wait", "--no-deps", "pgbouncer", "payment-simulator", "core-platform", ours=ours)
        self.compose("up", "-d", "--wait", "--no-deps", "location-gateway", "envoy", ours=ours)   # they need core-platform's public keys
        docker_env = {**os.environ, "PATH": PATH}
        subprocess.run([ROOT / "scripts/dev/restart-changed.sh"], env=docker_env, check=True, timeout=240)   # what is tested is what the files say now

    def people(self):
        """Nobody can log in to these accounts: phone number, password and licence are only filler."""
        sql(f"""
            INSERT INTO users (id, role, phone_hash, phone_encrypted, full_name, password_hash, city_id)
            SELECT ('0197a000-0000-7000-' || kind.part || lpad(to_hex(n), 12, '0'))::uuid, kind.role, encode(sha256((kind.role || n)::bytea), 'hex'),
                   decode(repeat('00', 40), 'hex'), 'Load ' || initcap(kind.role), 'none', 'BLR'
            FROM (VALUES ('RIDER', '8000-', {self.riders}), ('DRIVER', '9000-', {self.drivers})) AS kind(role, part, many), generate_series(1, kind.many) n;
            INSERT INTO drivers (driver_id, city_id, kyc_status, vehicle_tier, vehicle_plate, vehicle_model, license_number_hash)
            SELECT id, 'BLR', 'APPROVED', 'MINI', 'LOAD' || right(id::text, 10), 'WagonR', phone_hash FROM users WHERE role = 'DRIVER';
            ANALYZE;""".replace("right(id::text, 10)", "upper(right(id::text, 10))"))

    @staticmethod
    def build():
        docker("run", "--rm", "--network", "none", "-v", f"{ROOT}:/repo:ro", "-w", "/repo/tests/load", "-v", "uber-go:/go", "-e", "GOCACHE=/go/.cache/go-build",
               "-e", "CGO_ENABLED=0", GO, "go", "build", "-buildvcs=false", "-o", "/go/load", ".")

    def addresses(self):
        """Half of the network Envoy listens on: nobody else uses it, and every phone gets its own address."""
        net = json.loads(docker("network", "inspect", "uber-platform_public"))[0]["IPAM"]["Config"][0]["Subnet"]
        a, b = net.split(".")[:2]
        assert net.endswith("/16"), f"{net} is smaller than expected"
        return f"{a}.{b}.128.0/17"

    def router(self, *words):
        """Tells Envoy that all phones are behind one address, like those behind a router. If it saw each
        of them as a neighbour, Linux would need an entry for each in a table of 1,024 for all containers
        together. Once that is full, no container finds any other: the whole platform stood still, and it
        looked as if the platform was to blame."""
        return run("docker", "run", "--rm", "--network", "container:uber-envoy", "--user", "0", "--cap-add", "NET_ADMIN", ALPINE, "ip", "route", *words)

    def start(self, test, *options, log=lambda line: print(line, flush=True)):
        """Starts the phones. Returns when they do; log gets every line they say."""
        where, ready = self.addresses(), pathlib.Path(self.folder.name) / "go"
        ready.unlink(missing_ok=True)
        command = ["docker", "run", "--rm", "--name", "uber-load-phones", "--network", "uber-platform_public", "--cap-add", "NET_ADMIN", "--sysctl", "net.ipv4.ip_nonlocal_bind=1",
                   "--sysctl", "net.ipv4.conf.all.arp_announce=2",   # asks for Envoy with its own address, not with that of a phone
                   "--cpu-shares", "8192",   # real phones do not share a computer with the platform
                   "--ulimit", "nofile=100000:100000", "-e", "AUTH_JWT_PRIVATE_KEY", "-v", "uber-go:/go:ro", "-v", "uber-platform_tls_public:/tls:ro", "-v", f"{self.folder.name}:/out",
                   ALPINE, "sh", "-c", f'ip route add local {where} dev lo && until [ -f /out/go ]; do sleep 0.1; done; exec /go/load {test} -addresses {where} -out /out/results.json "$@"', "load", *options]
        self.phones = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                                       env={**os.environ, "PATH": PATH, **self.keys()})

        def read():
            for line in self.phones.stdout:
                log(line.rstrip())
        self.reader = threading.Thread(target=read, daemon=True)
        self.reader.start()
        for _ in range(100):
            code, phones = run("docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", "uber-load-phones")
            if code == 0 and phones[:1].isdigit():   # "invalid IP" while it is still being started
                break
            time.sleep(0.1)
        self.way = ("replace", where, "via", phones.strip())
        code, text = self.router(*self.way)
        assert code == 0, text
        ready.touch()

    def results(self):
        code = self.phones.wait()
        self.reader.join()
        self.router("del", self.addresses())
        if code:
            raise RuntimeError(f"the phones stopped with {code}")
        return json.loads((pathlib.Path(self.folder.name) / "results.json").read_text())

    # -----------------------------------------------------------------------
    # The books
    # -----------------------------------------------------------------------

    def kafka(self, tool, *words, seconds=60):
        return docker("exec", "uber-kafka", f"/opt/kafka/bin/{tool}.sh", "--bootstrap-server", "kafka:29092", "--command-config", "/client.properties", *words, seconds=seconds)

    def lose_kafka(self):
        """A new Kafka with an empty disk. The real one with all it holds is only put aside until this test ends.
        (Another folder, not another volume: Compose hands the volume of the old container on to the new one, even
        when its file says something else. The first two runs of this drill passed with a disk that was as full as ever.)"""
        place = pathlib.Path(self.folder.name) / "empty.yml"
        place.write_text("services:\n  kafka:\n    environment: {KAFKA_LOG_DIRS: /tmp/empty}\n")
        self.empty = True
        self.compose("-f", str(place), "up", "-d", "--wait", "--no-deps", "--force-recreate", "kafka")
        check("the new Kafka knows nothing", [t for t in self.kafka("kafka-topics", "--list").split("\n") if t and t[:2] != "__"])
        self.started, self.dead = ({p: 0 for p in offsets} for offsets in (self.started, self.dead))

    def offsets(self, topic):
        lines = self.kafka("kafka-get-offsets", "--topic", topic).split("\n")
        return {int(p): int(o) for line in lines if line.startswith(topic + ":") for _, p, o in [line.split(":")]}

    def settle(self, seconds=90):
        """Waits until everything that was begun has ended. Returns what did not."""
        until, left = time.time() + seconds, None
        while time.time() < until:
            left = dict(zip(("rides without an end", "events not in Kafka", "payments not finished"), map(int, sql("""
                SELECT (SELECT count(*) FROM active_trips), (SELECT count(*) FROM outbox_events WHERE status <> 'PUBLISHED'),
                       (SELECT count(*) FROM payment_orders WHERE status = 'OPEN')
                     + (SELECT count(*) FROM trips t WHERE status = 'COMPLETED' AND NOT EXISTS (SELECT 1 FROM payments p WHERE p.trip_id = t.trip_id))""").split("|"))))
            if not any(left.values()):
                return ""
            time.sleep(1)
        return ", ".join(f"{n} {what}" for what, n in left.items() if n)

    def books(self, results, waiting=90):
        """Proves that nothing was lost, doubled or mixed up. Every line here is a promise to a rider or a driver."""
        left = self.settle(waiting)
        check("everything that was begun has ended", left)
        rides = {k: v for k, v in (line.split("|") for line in sql("SELECT trip_id, status FROM trips").split("\n") if line)}
        check(f"no driver had two rides at once ({len(rides)} rides)", sql("""
            SELECT driver_id, trip_id FROM (SELECT driver_id, trip_id, assigned_at, lag(coalesce(completed_at, cancelled_at, 'infinity')) OVER (PARTITION BY driver_id ORDER BY assigned_at) AS before
                                            FROM trips WHERE driver_id IS NOT NULL) x WHERE assigned_at < before LIMIT 5"""))
        check("no rider had two rides at once", sql("""
            SELECT rider_id, trip_id FROM (SELECT rider_id, trip_id, created_at, lag(coalesce(completed_at, cancelled_at, 'infinity')) OVER (PARTITION BY rider_id ORDER BY created_at) AS before
                                           FROM trips) x WHERE created_at < before LIMIT 5"""))
        check("no driver is kept busy by a ride that is over", sql("""
            SELECT driver_id FROM drivers d WHERE current_status = 'ON_TRIP' AND NOT EXISTS (SELECT 1 FROM active_trips a WHERE a.driver_id = d.driver_id) LIMIT 5"""))
        told = {k: v for k, v in results["trips"].items() if v}
        check(f"every rider was told the truth ({len(told)} rides)", {k: (v, rides.get(k)) for k, v in told.items() if rides.get(k) != v} or {k: "not in the database" for k in results["trips"] if k not in rides})
        # Whoever got no answer asks again with the same key, and gets the ride. Only those whose phone was cut off before that do not know.
        unknown, silent = [k for k in rides if k not in results["trips"]], results["counts"].get("nobody told the rider in the end whether there is a ride", 0)
        check("no ride exists that no rider knows of", len(unknown) > silent and f"{len(unknown)}, e.g. {unknown[:3]}")
        check("every finished ride was paid once, with its own price", sql("""
            SELECT t.trip_id, t.final_fare, p.amount, p.status, (SELECT count(*) FROM payment_orders o WHERE o.payment_id = p.payment_id AND o.status = 'SUCCEEDED')
            FROM trips t LEFT JOIN payments p ON p.trip_id = t.trip_id WHERE t.status = 'COMPLETED'
              AND (p.payment_id IS NULL OR p.status <> 'PAID' OR p.amount <> t.final_fare
                   OR (SELECT count(*) FROM payment_orders o WHERE o.payment_id = p.payment_id AND o.status = 'SUCCEEDED') <> 1) LIMIT 5"""))
        total, unbalanced, moved = sql("""
            SELECT coalesce(sum(s), 0), count(*) FILTER (WHERE s <> 0), coalesce(sum(d), 0) FROM (
              SELECT sum(CASE direction WHEN 'DEBIT' THEN amount_minor_units ELSE -amount_minor_units END) AS s,
                     sum(CASE direction WHEN 'DEBIT' THEN amount_minor_units ELSE -amount_minor_units END) FILTER (WHERE account_type = 'PAYMENT_GATEWAY_CLEARING') AS d FROM ledger_entries GROUP BY transaction_id) x""").split("|")
        fares = sql("SELECT coalesce(sum(amount), 0) FROM payments WHERE status = 'PAID'")
        check(f"the ledger adds up to zero, and holds every rupee that was paid ({int(fares) / 100:,.0f} rupees)", "" if total == unbalanced == "0" and moved == fares else f"sum {total}, {unbalanced} unbalanced, {moved} booked of {fares} paid")
        self.provider()
        self.events()
        check("no event ended among the dead letters", "" if self.offsets("trip.events.DLT") == self.dead else "look at trip.events.DLT")

    def provider(self):
        """Our books could be right and the rider's card charged twice all the same. So this asks the other
        side: what the provider has in its own order book must be what the database holds, order by order."""
        theirs = {}
        for line in docker("exec", "uber-payment-simulator", "cat", "/orders/orders.jsonl").split("\n"):
            order = json.loads(line)   # one line for each step, the last one counts
            theirs[order["id"]] = f'{order["kind"]} {order["status"]} {order["amount"]}'
        ours = dict(line.split("|") for line in sql("SELECT order_id, lower(kind || ' ' || status || ' ' || amount) FROM payment_orders").split("\n") if line)
        wrong = {k: (theirs.get(k, "nothing"), ours.get(k, "nothing")) for k in theirs.keys() | ours.keys() if theirs.get(k) != ours.get(k)}
        check(f"the payment provider has the same {len(theirs)} orders in its books", f"{len(wrong)} differ, theirs and ours: {dict(list(wrong.items())[:3])}" if wrong else "")

    def events(self):
        """What the database says it has published, compared with what is in Kafka a moment later."""
        want = {tuple(line.split("|")) for line in sql("SELECT aggregate_id, payload->>'type', payload->>'version' FROM outbox_events WHERE topic = 'trip.events' AND status = 'PUBLISHED'").split("\n") if line}
        seen = self.seen()
        lost = want - set(seen)
        twice = sum(n - 1 for n in seen.values())
        check(f"no event is lost: all {len(want)} are in Kafka" + (f" ({twice} came twice, which is allowed)" if twice else ""), f"{len(lost)} are missing, e.g. {sorted(lost)[:3]}" if lost else "")

    def seen(self):
        """How often each event is in Kafka: one reader for all partitions, which begins where this test began
        and stops when it has reached the present end of each. (Not after a number of events: while rides
        still end, new ones of one partition would be counted instead of old ones of another.)"""
        ends = {p: end for p, end in self.offsets("trip.events").items() if end > self.started.get(p, 0)}
        seen = {}
        if ends:
            place = pathlib.Path(self.folder.name) / "offsets.csv"
            place.write_text("".join(f"trip.events,{p},{o}\n" for p, o in self.started.items()))
            docker("cp", str(place), "uber-kafka:/tmp/offsets.csv")
            self.kafka("kafka-consumer-groups", "--group", "load-test-books", "--reset-offsets", "--from-file", "/tmp/offsets.csv", "--execute")
            reader = subprocess.Popen(["docker", "exec", "uber-kafka", "/opt/kafka/bin/kafka-console-consumer.sh", "--bootstrap-server", "kafka:29092", "--command-config", "/client.properties",
                                       "--group", "load-test-books", "--topic", "trip.events", "--timeout-ms", "30000",
                                       "--formatter-property", "print.partition=true", "--formatter-property", "print.offset=true"],
                                      stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, env={**os.environ, "PATH": PATH})
            for line in reader.stdout:
                if not line.startswith("Partition:"):
                    continue
                partition, offset, event = line.split("\t", 2)
                partition, offset, event = int(partition[10:]), int(offset[7:]), json.loads(event)
                key = (event["trip_id"], event["type"], str(event["version"]))
                seen[key] = seen.get(key, 0) + 1
                if partition in ends and offset >= ends[partition] - 1:
                    del ends[partition]
                    if not ends:
                        break
            reader.terminate()
            reader.stdout.close()   # nobody listens any more: then the reader in the container ends too
            reader.wait()
            check("Kafka's topic was read to its end", {p: f"not up to {end}" for p, end in ends.items()})
        return seen


class Pace:
    """How fast is this computer while we measure? A laptop slows down when it is hot or its battery
    is empty: a MacBook Air did the same work ten times slower after an hour of tests, and for three
    hours that looked like a slow platform. Numbers from such a time are worth nothing."""

    def __init__(self):
        self.seen, self.going = [], True
        # Two "CPUs" of a cloud server are often one core with two threads: as soon as both work, each is
        # only half as fast. That is no sign of heat, so the measure is a moment in which all of them work.
        others = [subprocess.Popen([sys.executable, "-c", "while True: pass"]) for _ in range((os.cpu_count() or 2) - 1)]
        time.sleep(0.5)
        self.best = max(self.once() for _ in range(20))
        for other in others:
            other.kill()
            other.wait()
        self.thread = threading.Thread(target=self.watch, daemon=True)

    @staticmethod
    def once():
        """Steps per second of CPU time: how busy the computer is does not matter, only how fast."""
        start, n = time.thread_time(), 0
        for n in range(1, 100_000):  # noqa: B007  # counting is the work
            pass
        return n / (time.thread_time() - start)

    def watch(self):
        while self.going:
            self.seen.append(max(self.once() for _ in range(5)))   # the best of five: some land on a slow core
            time.sleep(1)

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *_):
        self.going = False
        self.thread.join()

    def computer(self):
        """Times mean little without it: GitHub's machines are not all the same, and the slower ones need half as long again."""
        try:
            name = next(line.split(":")[1].strip() for line in open("/proc/cpuinfo") if line.startswith("model name"))
        except (OSError, StopIteration):
            name = run("sysctl", "-n", "machdep.cpu.brand_string")[1].strip() or "unknown"
        return f"{os.cpu_count()} CPUs ({name}), each {self.best / 1e6:.0f} million steps a second while all of them work"

    def share(self):
        """1.0: as fast all the time as it can be with all CPUs at work; the slowest tenth of the time counts"""
        # Half of the best moment: a laptop that was already hot at the beginning, and cooled down.
        return min(1, sorted(self.seen)[len(self.seen) // 10] / max(self.best, max(self.seen) / 2))


class DockerApi(http.client.HTTPConnection):
    """What a container has used so far: exact, and without starting a program for each question."""

    def __init__(self):
        super().__init__("docker", timeout=15)
        self.place = os.environ.get("DOCKER_HOST") or run("docker", "context", "inspect", "-f", "{{.Endpoints.docker.Host}}")[1].strip()

    def connect(self):
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(self.timeout)
        self.sock.connect(self.place.removeprefix("unix://"))

    def used(self, name):
        """(seconds of CPU, bytes of memory)"""
        self.request("GET", f"/containers/{name}/stats?stream=false&one-shot=true")
        s = json.loads(self.getresponse().read())
        memory = s["memory_stats"]
        return s["cpu_stats"]["cpu_usage"]["total_usage"] / 1e9, memory.get("usage", 0) - memory.get("stats", {}).get("inactive_file", 0)


class Usage:
    """CPU and memory of the containers between start() and stop()."""

    def __init__(self, *names):
        self.names, self.api = [f"uber-{n}" for n in names], DockerApi()

    def start(self):
        self.at, self.before = time.time(), {n: self.api.used(n) for n in self.names}
        return self

    def stop(self):
        """{name: (CPUs in use, bytes of memory at the end)}"""
        after, took = {n: self.api.used(n) for n in self.names}, time.time() - self.at
        return {n[5:]: ((after[n][0] - self.before[n][0]) / took, after[n][1]) for n in self.names}
