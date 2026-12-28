#!/usr/bin/env python3
"""Attacks the running stack, and says what got through (make audit).

  outside   as somebody on the internet, through Envoy with HTTPS: no token, forged tokens,
            the wrong role, other people's trips, prices and roles the app may not choose
  inside    as somebody who has broken into one container: calls to the others without a
            certificate or with the wrong one, and what each login may do there
  traces    after all that: are phone numbers, passwords, tokens or our own keys in a log,
            in Kafka, in Redis, in the database or in an image?

Needs both services and the stand-ins: make prod-up STAND_INS=yes, or make up with make
core-run and make gateway-run. Makes four accounts and deletes them again. Safe to run
as often as you like, but never against people's real data: it signs up accounts.

The addresses come from the table in EveryEndpointIT, which fails when one is missing, so
a new one is attacked here too without a change. Python standard library only.
"""
import base64
import hashlib
import hmac
import json
import os
import pathlib
import re
import subprocess
import sys
import uuid

sys.dont_write_bytecode = True
ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "scripts/lib"), str(ROOT / "scripts/dev")]
import ride  # noqa: E402
from apps import ENV, STARTED, Person, both_services_run, check, edge, expect, failed, inspect, passed, psql, redis, run  # noqa: E402

TABLE = ROOT / "services/core-platform/src/test/java/com/uber/common/security/EveryEndpointIT.java"


# --- Outside: the way of the apps -------------------------------------------------------------

def endpoints():
    """(method, path, who may, whose the {id} is)"""
    table = TABLE.read_text().split('TABLE = """', 1)[1].split('"""', 1)[0]
    found = [line.split()[:4] for line in table.strip().splitlines()]
    assert len(found) > 50, "the table in EveryEndpointIT looks different now"
    return found


VALID = {"cancel": {"reason": "OTHER"}, "rating": {"stars": 1}, "ride-check": {"answer": "HELP"}, "start": {"pin": "0000"}}
MAY = {"SIGNED_IN": "RIDER DRIVER ADMIN", "RIDER_OR_DRIVER": "RIDER DRIVER", "RIDER": "RIDER", "DRIVER": "DRIVER", "ADMIN": "ADMIN"}


def call(method, path, token, ident):
    body = None if method in ("GET", "DELETE") else VALID.get(path.rsplit("/", 1)[1], {})
    return edge(method, path.replace("{id}", ident).replace("{day}", "2026-01-01"), token, body)


def b64(raw):
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def unb64(text):
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def public_key():
    """The public half of our signing key as a file. Everybody may have it."""
    return subprocess.run(["openssl", "pkey", "-inform", "DER", "-pubout"], input=base64.b64decode(ENV["AUTH_JWT_PRIVATE_KEY"]), capture_output=True, check=True).stdout


def outside():
    print("Outside: signing up two riders and two drivers, one of them an admin afterwards")
    # A role or a state is nothing an app can ask for.
    asha = Person("Audit Asha", role="ADMIN", userId=str(uuid.uuid4()), kycStatus="APPROVED", tokenGeneration=99)
    check("whoever signs up as \"ADMIN\" is a rider", "" if (me := edge("GET", "/api/v1/me", asha.token)).json.get("role") == "RIDER" else me)
    thief = Person("Audit Mallory")
    ravi = Person("Audit Ravi", driver=True, kycStatus="APPROVED", currentStatus="AVAILABLE", averageRating=5)
    me = edge("GET", "/api/v1/driver", ravi.token)
    check("whoever applies as \"APPROVED\" waits for a decision", "" if "APPROVED" not in me.text and me.status == 200 else me)
    check("... and cannot go online", expect(edge("PUT", "/api/v1/driver/availability", ravi.token, {"online": True, "kycStatus": "APPROVED"}), 403, 409))
    admin = Person("Audit Admin").made_admin()

    print("No token, or one that is not ours")
    table = endpoints()
    protected = [e for e in table if e[2] != "ANYBODY"]
    some_id = str(uuid.uuid4())
    check(f"all {len(protected)} protected addresses refuse without a token (401)",
          "; ".join(f"{m} {p}: {a}" for m, p, _, _ in protected if (a := call(m, p, None, some_id)).status != 401))
    head, payload, signature = asha.token.split(".")
    claims = json.loads(unb64(payload))
    as_admin = b64(json.dumps({**claims, "sub": admin.id, "role": "ADMIN"}).encode())
    none, hs = b64(b'{"alg":"none","typ":"JWT"}'), b64(json.dumps({**json.loads(unb64(head)), "alg": "HS256"}).encode())
    forged = {
        "changed to be an admin": f"{head}.{as_admin}.{signature}",
        "without a signature": f"{none}.{as_admin}.",
        "with our signature cut off": f"{head}.{payload}.",
        "signed with our public key as if it were a password": f"{hs}.{as_admin}." + b64(hmac.new(public_key(), f"{hs}.{as_admin}".encode(), hashlib.sha256).digest()),
        "that is a refresh token": asha.refresh,
    }
    for what, token in forged.items():
        check(f"a token {what} opens nothing", expect(edge("GET", "/api/v1/admin/drivers", token), 401))
    check("a token in the address opens nothing", expect(edge("GET", "/api/v1/me?access_token=" + asha.token), 401))
    check("a phone's socket needs a token too", expect(edge("GET", "/ws/connect", None, None, {
        "Connection": "Upgrade", "Upgrade": "websocket", "Sec-WebSocket-Version": "13", "Sec-WebSocket-Key": b64(os.urandom(16)) + "=="}), 401))

    print("The wrong role")
    for person, role in ((thief, "RIDER"), (ravi, "DRIVER"), (admin, "ADMIN")):
        closed = [e for e in protected if role not in MAY[e[2]].split()]
        check(f"somebody with the role {role} gets 403 at all {len(closed)} addresses of others",
              "; ".join(f"{m} {p}: {a}" for m, p, _, _ in closed if (a := call(m, p, person.token, some_id)).status != 403))

    print("Prices and other people's trips")
    place = {"pickupLat": 12.9716, "pickupLng": 77.5946, "dropLat": 12.9352, "dropLng": 77.6245}
    quote = edge("POST", "/api/v1/quotes", asha.token, place).json
    price = next(o["amount"] for o in quote["options"] if o["vehicleTier"] == "MINI")
    prefix, content, signed = quote["quoteToken"].split(".")
    cheaper = {**json.loads(unb64(content)), "amounts": {tier: 100 for tier in ("AUTO", "MINI", "SEDAN", "XL", "PREMIER")}}
    book = lambda who, token, **more: edge("POST", "/api/v1/trips", who.token, {"quoteToken": token, "vehicleTier": "MINI", **more}, {"Idempotency-Key": str(uuid.uuid4())})
    check("a price changed to 1 rupee is refused", expect(book(asha, f"{prefix}.{b64(json.dumps(cheaper).encode())}.{signed}"), 400))
    check("a price without a signature is refused", expect(book(asha, f"{prefix}.{content}."), 400))
    check("the price for somebody else is refused", expect(book(thief, quote["quoteToken"]), 400, 403, 404))
    booked = book(asha, quote["quoteToken"], fare=100, amount=100, riderId=thief.id, status="COMPLETED", driverId=ravi.id, surge=0)
    trip = booked.json.get("tripId") or booked.json.get("trip", {}).get("tripId")
    if not trip:
        check("a trip can be booked", booked)
    else:
        seen = edge("GET", f"/api/v1/trips/{trip}", asha.token)
        check("extra fields in a booking change nothing", "" if (seen.json.get("fare"), seen.json.get("status")) == (price, "REQUESTED") else f"price {price}, but {seen}")
        before = psql(f"SELECT status, version, fare_amount, rider_id FROM trips WHERE trip_id = '{trip}'")[1]
        without_ids = lambda a: re.sub(r'"(request_id|instance)":"[^"]*",?', "", a.text)
        wrong = []
        for method, path, who, whose in table:
            for person, role in ((thief, "RIDER"), (ravi, "DRIVER")):
                if whose == "TRIP" and role in MAY[who].split():
                    foreign, unknown = call(method, path, person.token, trip), call(method, path, person.token, str(uuid.uuid4()))
                    if foreign.status != 404 or without_ids(foreign) != without_ids(unknown):
                        wrong.append(f"{method} {path} as {role}: {foreign}, unknown ID: {unknown}")
        check("somebody else's trip looks exactly like one that does not exist", "; ".join(wrong))
        check("... and nothing about it has changed", "" if psql(f"SELECT status, version, fare_amount, rider_id FROM trips WHERE trip_id = '{trip}'")[1] == before else "the row is different")
        check("the rider sees no PIN of a trip without a driver, and no driver", "" if "ridePin" not in seen.text and "driver" not in seen.json else seen)
        check("the rider can cancel it", expect(edge("POST", f"/api/v1/trips/{trip}/cancel", asha.token, {"reason": "OTHER"}), 200, 204))

    places = ride.ride(asha, ravi, admin)

    print("What our answers say")
    for what, answer in (("a good one", edge("GET", "/api/v1/me", asha.token)), ("one of Envoy's own", edge("GET", "/nothing")), ("an error", edge("POST", "/api/v1/quotes", asha.token, {}))):
        h = answer.headers
        missing = [n for n, v in {"strict-transport-security": "max-age=", "x-content-type-options": "nosniff", "content-security-policy": "default-src 'none'",
                                  "referrer-policy": "no-referrer", "x-request-id": ""}.items() if v not in h.get(n, "\0") and n in h or n not in h]
        told = [n for n in ("server", "x-powered-by", "x-envoy-upstream-service-time", "access-control-allow-origin") if n in h]
        check(f"{what} has the security headers and does not say which software we use", f"missing {missing}, too much {told}" if missing or told else "")
    check("personal answers are not kept by a cache on the way", "" if "no-store" in edge("GET", "/api/v1/me", asha.token).headers.get("cache-control", "") else "no Cache-Control: no-store")
    odd = edge("POST", "/api/v1/quotes", asha.token, {"pickupLat": "x' OR 1=1 --"})
    check("an error does not show how we are built", "" if odd.status == 400 and not re.search(r"java|spring|jackson|sql|exception|\bat com\.", odd.text, re.I) else odd)
    open_paths = []
    for path in ("/.well-known/jwks.json", "/actuator/health", "/actuator/env", "/api/../actuator/prometheus", "/metrics", "/stats", "/v3/api-docs", "/.env", "/.git/config"):
        if (a := edge("GET", path, asha.token)).status != 404:
            open_paths.append(f"{path}: {a}")
    check("health, metrics and the tools are not reachable", "; ".join(open_paths))

    print("Limits")
    stolen = thief.refresh
    for _ in range(2):   # the one before the last may come again for a minute: an app that has just woken up, or a lost answer
        thief.refresh = edge("POST", "/api/v1/auth/refresh", body={"refreshToken": thief.refresh}).json.get("refreshToken", "")
        thief.tokens.append(thief.refresh)
    check("a refresh token that was used before is refused", expect(edge("POST", "/api/v1/auth/refresh", body={"refreshToken": stolen}), 401))
    check("... and ends the whole login: one of the two is a thief", expect(edge("POST", "/api/v1/auth/refresh", body={"refreshToken": thief.refresh}), 401))
    tries = [edge.once("POST", "/api/v1/auth/login", body={}).status for _ in range(70)]   # 30 a minute; two of them can meet a new minute
    check("nobody can ask for a login as often as they like (429)", "" if 429 in tries else tries)
    return places


# --- Inside: from a container somebody has broken into ----------------------------------------

def says(port, host, certificate, request="GET /api/v1/admin/drivers HTTP/1.1\\r\\nHost: x\\r\\nConnection: close\\r\\n\\r\\n"):
    """What host answers to a call from the Kafka container (it has openssl), with its own certificate or none."""
    # Refused means: a TLS alert about the certificate. Nobody there at all would prove nothing.
    show = "-cert /tls/tls.pem -key /tls/tls.pem" if certificate else ""
    return run("docker", "exec", "uber-kafka", "sh", "-c", f"(printf '{request}'; sleep 2) | timeout 6 openssl s_client -quiet -CAfile /tls/ca.crt -verify_return_error -connect {host}:{port} {show} 2>&1")[1]


def refused(answer):
    return "" if re.search("alert (certificate required|bad certificate)", answer) else answer or "no answer at all"


def inside():
    print("Inside the network, with the certificate of another service (Kafka's)")
    answer = says(8080, "core-platform", True)
    check("core-platform answers only Envoy, so nobody goes past the token check and the limits", "" if "HTTP/1.1 403" in answer else answer or "no answer")
    check("... and whoever has no certificate gets no answer at all", refused(says(8080, "core-platform", False)))
    for port, what in ((8090, "the sockets"), (9090, "the calls that send offers to drivers")):
        check(f"location-gateway: {what} are closed for it", refused(says(port, "location-gateway", True)))
        check("... and without a certificate", refused(says(port, "location-gateway", False)))

    print("Logins that may do only their own work")
    def denied(role, sql):
        code, out = psql(f"BEGIN; SET LOCAL ROLE {role}; {sql}; ROLLBACK;", "-v", "ON_ERROR_STOP=1")
        return "" if code and re.search("permission denied|must be owner", out) else f"{sql}: {out.strip() or 'accepted'}"
    check("the app cannot edit the books, the audit log or the schema, delete a user, or read files", "; ".join(filter(None, (denied("uber_app", s) for s in (
        "UPDATE ledger_entries SET entry_id = entry_id", "DELETE FROM ledger_entries", "UPDATE admin_audit_log SET action = 'x'", "DELETE FROM users", "TRUNCATE trips", "DROP TABLE payments",
        "ALTER TABLE ledger_entries DISABLE TRIGGER ALL", "CREATE TABLE x (y int)", "SELECT pg_read_file('/etc/passwd')", "COPY users TO PROGRAM 'cat'", "CREATE ROLE x")))))
    check("the login of the monitoring reads no rows", "; ".join(filter(None, (denied("uber_monitor", f"SELECT * FROM {t} LIMIT 1") for t in ("users", "trips", "payments", "safety_cases")))))
    roles = psql("SELECT rolname FROM pg_roles WHERE rolsuper AND rolcanlogin")[1].split()
    check("only the owner of the database is almighty", "" if roles == [ENV["POSTGRES_USER"]] else roles)
    code, out = run("docker", "exec", "-e", "PGPASSWORD=" + ENV["APP_DB_PASSWORD"], "uber-postgres", "psql", f"host=postgres-replica dbname={ENV['POSTGRES_DB']} user=uber_app sslmode=disable", "-c", "SELECT 1")
    check("Postgres accepts no connection without encryption", "" if code and "no encryption" in out else out)

    acl = lambda user, *command: redis("ACL", "DRYRUN", user, *command)
    allowed = [f"{user} {' '.join(c)}" for user, commands in {
        "core": (("FLUSHALL",), ("KEYS", "*"), ("CONFIG", "SET", "x", "y"), ("MONITOR",), ("SET", "ws:conn:{1}", "x"), ("PUBLISH", "ws:pod:1", "x")),
        "gateway": (("GET", "otp:code:1"), ("GET", "dev:sms:1"), ("SET", "auth:gen:{1}", "9"), ("SET", "driver:online:1", "x"), ("FLUSHALL",), ("SCAN", "0")),
        "monitor": (("GET", "auth:session:1"), ("SCAN", "0"), ("CONFIG", "SET", "x", "y"), ("FLUSHALL",))}.items() for c in commands if acl(user, *c) == "OK"]
    check("in Redis each service has its own keys, and none can empty it", allowed)
    out = run("docker", "exec", "uber-redis", "redis-cli", "--tls", "--cacert", "/tls/ca.crt", "GET", "x")[1]
    check("Redis tells nothing to who has not logged in", "" if "NOPERM" in out or "NOAUTH" in out else out)

    kafka = lambda tool, *more: run("docker", "exec", "uber-kafka", f"/opt/kafka/bin/{tool}.sh", "--bootstrap-server", "localhost:9092", "--command-config", "/client.properties", *more)[1]
    rights = {tuple(line.split()) for line in re.sub("#.*", "", (ROOT / "infra/kafka/rights.txt").read_text()).splitlines() if line.strip()}
    now, resource = set(), None
    for line in kafka("kafka-acls", "--list").splitlines():
        if m := re.search(r"resourceType=(\w+), name=([^,]+)", line):
            resource = m.groups()
        elif m := re.search(r"principal=User:([^,]+), host=\*, operation=(\w+), permissionType=ALLOW", line):
            now.add((m[1], m[2].replace("_", "").lower(), resource[0].lower(), resource[1]))
    wanted = {(who, right.lower(), kind.lower(), name) for who, right, kind, name in rights}
    check("Kafka's rights are those of infra/kafka/rights.txt, no more and no less", "" if now == wanted else f"too many: {now - wanted}, missing: {wanted - now}")
    check("Kafka does not talk to who has no certificate", refused(says(29092, "kafka", False)))


def containers():
    print("Containers")
    names = [n for n in run("docker", "ps", "--filter", "name=uber-", "--format", "{{.Names}}")[1].split()
             if "golang:" not in inspect(n, "{{.Config.Image}}") and "maven:" not in inspect(n, "{{.Config.Image}}")]   # started from source on a laptop
    settings = {n: json.loads(inspect(n, "{{json .}}")) for n in names}
    check("none has more rights than a normal program (no capabilities, no way to get any)",
          [n for n, s in settings.items() if s["HostConfig"]["Privileged"] or "ALL" not in (s["HostConfig"]["CapDrop"] or []) or not any("no-new-privileges" in o for o in s["HostConfig"]["SecurityOpt"] or [])])
    check("none runs as root", [n for n, s in settings.items() if run("docker", "top", n, "-eo", "uid")[1].split()[1:] and "0" in run("docker", "top", n, "-eo", "uid")[1].split()[1:]])
    check("none can start other containers", [n for n, s in settings.items() if "docker.sock" in json.dumps(s["Mounts"])])
    ours = {n: s for n, s in settings.items() if re.search(r"/(core-platform|location-gateway):", s["Config"]["Image"])}
    if ours:
        check("our own images cannot be written to while they run", [n for n, s in ours.items() if not s["HostConfig"]["ReadonlyRootfs"]])
        check("... and have no shell", [n for n in ours if any(run("docker", "exec", n, shell, "-c", "true")[0] == 0 for shell in ("sh", "bash", "/busybox/sh"))])
    else:
        print("  \033[33mSKIP\033[0m  our own images: both services were started from source (make prod-up uses the images)")
    return ours


# --- Traces -------------------------------------------------------------------------------------

def traces(people, places, ours):
    print("Traces of all this")
    personal = {}
    for p in people:
        personal.update({f"the number of {p.name}": re.escape(p.phone[1:]), f"the mail address of {p.name}": re.escape(p.mail), f"the password of {p.name}": re.escape(p.password)})
        personal.update({f"token {i} of {p.name}": re.escape(t) for i, t in enumerate(p.tokens) if t})
        if hasattr(p, "license"):
            personal[f"the driving licence of {p.name}"] = p.license
    names = {f"the name of {p.name}": re.escape(p.name) for p in people}
    codes = {f"a code of {p.name}": rf"(?<![\w.-]){c}(?![\w.-])" for p in people for c in p.codes}
    ourselves = {f"{k} from infra/.env": re.escape(v) for k, v in ENV.items() if len(v) >= 16 and not k.startswith(("MAIL_", "KEY_CHANGE", "TURNSTILE"))}

    def found(text, *what):
        return [name for group in what for name, pattern in group.items() if re.search(pattern, text)]

    everything = {n: run("docker", "logs", "--since", str(STARTED - 5), n)[1] for n in run("docker", "ps", "-a", "--filter", "name=uber-", "--format", "{{.Names}}")[1].split() if n != "uber-mailpit"}
    core = everything.get("uber-core-platform", "")
    check("core-platform has written a log while we were here (else the next line proves nothing)", "" if core.count("http_request_completed") > 50 else f"{core.count('http_request_completed')} requests")
    check(f"no log of {len(everything)} containers has a number, address, name, password, code, token or key",
          {n: f for n, text in everything.items() if (f := found(text, personal, names, ourselves, codes if n in ("uber-core-platform", "uber-location-gateway", "uber-envoy") else {}))})
    check("... and none says where somebody was", {n: f for n, text in everything.items() if (f := [p for p in places if p in text])})
    whole = "\n".join(run("docker", "logs", n)[1] for n in everything)
    check("... and none of our keys was ever in one", found(whole, ourselves))

    messages = run("docker", "exec", "uber-kafka", "/opt/kafka/bin/kafka-console-consumer.sh", "--bootstrap-server", "localhost:9092", "--consumer.config", "/client.properties",
                   "--include", "auth[.]otp[.]dispatch|trip[.]events.*|safety[.]alerts|driver[.]location", "--from-beginning", "--timeout-ms", "8000")[1]
    check("Kafka has messages of us", "" if "TripRequested" in messages or "trip_id" in messages else messages[-300:])
    check("... and none of them can be read by who should not: no number, name, code or token", found(messages, personal, names, codes, ourselves))

    dump = redis("EVAL", """
        local out, cursor = {}, '0'
        repeat
            local page = redis.call('SCAN', cursor, 'COUNT', 500)
            cursor = page[1]
            for _, key in ipairs(page[2]) do
                local kind, value = redis.call('TYPE', key).ok, ''
                if kind == 'string' then value = redis.call('GET', key)
                elseif kind == 'hash' then value = table.concat(redis.call('HGETALL', key), ' ')
                elseif kind == 'zset' then value = table.concat(redis.call('ZRANGE', key, 0, 200), ' ')
                elseif kind == 'set' then value = table.concat(redis.call('SRANDMEMBER', key, 200), ' ')
                elseif kind == 'list' then value = table.concat(redis.call('LRANGE', key, 0, 200), ' ') end
                out[#out + 1] = key .. ' ' .. value
            end
        until cursor == '0'
        return out""", "0")
    lines = [line for line in dump.splitlines() if not line.startswith("dev:sms:")]   # the stand-in for SMS is there to be read
    check("Redis has something of us", "" if len(lines) > 5 else dump[-300:])
    check("... and no number, address, password, code or token in it", found("\n".join(lines), personal, codes, ourselves))

    code, tables = run("docker", "exec", "uber-postgres", "pg_dump", "-U", ENV["POSTGRES_USER"], "-d", ENV["POSTGRES_DB"], "--data-only", seconds=180)
    check("a copy of the database can be made", tables[-300:] if code else "")
    check("... and whoever steals it finds no number, address, password, token or key", found(tables, personal, ourselves))

    if ours:
        images = "\n".join(run("docker", "history", "--no-trunc", s["Config"]["Image"])[1] + run("docker", "image", "inspect", s["Config"]["Image"])[1] for s in ours.values())
        check("our images carry no key", found(images, ourselves))


def tidy_up(people):
    if not people:
        return
    print("Tidying up")
    left = [problem for p in people if (problem := p.without_role().delete_account())]
    check("the accounts are deleted, by themselves", "; ".join(left))
    ids = ",".join(f"'{p.id}'" for p in people)
    check("... and what is left of them says nothing about them", "" if psql(f"SELECT count(*) FROM users WHERE id IN ({ids}) AND (full_name LIKE 'Audit%' OR deleted_at IS NULL)")[1].strip() == "0" else "a name is still there")


def main():
    both_services_run()
    people = Person.everybody
    try:
        places = outside()
        inside()
        traces(people, places, containers())
    finally:
        tidy_up(people)
    print()
    if failed:
        sys.exit(f"\033[31m{len(failed)} got through\033[0m, {len(passed)} did not.")
    print(f"\033[32mNothing got through: all {len(passed)} attempts were stopped or found nothing.\033[0m")


if __name__ == "__main__":
    main()
