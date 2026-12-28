"""What the scripts that use the running stack share: people with phones, who go through Envoy
like the apps do, and a look at what they leave inside. Used by scripts/dev/ride.py and
scripts/security/audit.py. Python standard library only.
"""
import base64
import http.client
import json
import os
import pathlib
import random
import re
import secrets
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time

ROOT = pathlib.Path(__file__).resolve().parents[2]
PATH = os.environ["PATH"] + os.pathsep + str(pathlib.Path.home() / ".docker/bin")   # Docker Desktop's place on macOS
ENV = dict(re.findall(r"^([A-Z0-9_]+)=(.+)$", (ROOT / "infra/.env").read_text(), re.M))
STARTED = int(time.time())
passed, failed = [], []


def check(what, problem):
    """problem: empty when all is well, else what went wrong."""
    if problem:
        failed.append(what)
        print(f"  \033[31mFAIL\033[0m  {what}\n        {str(problem)[:600]}", flush=True)
    else:
        passed.append(what)
        print(f"  \033[32mPASS\033[0m  {what}", flush=True)


def run(*command, stdin="", env=None, seconds=60):
    """(exit code, what it has written); the code is 124 for a command that did not end in time, as with `timeout`"""
    try:
        done = subprocess.run(command, input=stdin, capture_output=True, text=True, errors="replace", timeout=seconds, env={**os.environ, "PATH": PATH, **(env or {})})
    except subprocess.TimeoutExpired as e:   # bytes, even with text=True
        return 124, "".join((part or b"").decode(errors="replace") for part in (e.stdout, e.stderr)) + f"\n{' '.join(command[:2])}: no end after {seconds} s"
    return done.returncode, done.stdout + done.stderr


def inspect(container, what):
    return run("docker", "inspect", "-f", what, container)[1].strip()


def both_services_run():
    for service, start in (("core-platform", "core-run"), ("location-gateway", "gateway-run")):
        if inspect(f"uber-{service}", "{{.State.Running}}") != "true":
            sys.exit(f"{service} is not running: make {start}, or make prod-up STAND_INS=yes")


class Edge:
    """HTTPS to Envoy, over one connection."""

    def __init__(self):
        code, ports = run("docker", "port", "uber-envoy", "8443")
        if code:
            sys.exit("Envoy is not running: make up (or make prod-up STAND_INS=yes)")
        self.port = int(ports.split()[0].rsplit(":", 1)[1])
        with tempfile.NamedTemporaryFile("w", suffix=".crt") as ca:
            ca.write(run("docker", "exec", "uber-envoy", "cat", "/tls/ca.crt")[1])
            ca.flush()
            self.trust = ssl.create_default_context(cafile=ca.name)
        self.connection = None

    def once(self, method, path, token=None, body=None, headers=None):
        if self.connection is None:
            self.connection = http.client.HTTPSConnection("localhost", self.port, timeout=15, context=self.trust)
        send = {"X-Captcha-Token": "XXXX.DUMMY.TOKEN.XXXX", **(headers or {})}
        if token:
            send["Authorization"] = "Bearer " + token
        if body is not None:
            send["Content-Type"], body = "application/json", json.dumps(body)
        try:
            self.connection.request(method, path, body, send)
            answer = self.connection.getresponse()
            return Answer(answer.status, {k.lower(): v for k, v in answer.getheaders()}, answer.read().decode(errors="replace"))
        except (http.client.HTTPException, OSError):
            self.connection.close()
            self.connection = None
            raise

    def __call__(self, method, path, token=None, body=None, headers=None):
        """Waits when a limit is reached or somebody is overloaded: neither is what is looked at here."""
        for attempt in range(8):
            try:
                answer = self.once(method, path, token, body, headers)
            except (http.client.HTTPException, OSError):
                if attempt == 7:
                    raise
                continue   # an idle connection was closed
            if answer.status not in (429, 502, 503, 504):   # 503 also when Cloudflare is slow: nobody passes unchecked
                return answer
            time.sleep(min(61, max(5, float(answer.headers.get("retry-after", 10)))))   # 7 times 5 s: a short gap in the network is no finding
        return answer


class Answer:
    def __init__(self, status, headers, text):
        self.status, self.headers, self.text = status, headers, text

    @property
    def json(self):
        try:
            return json.loads(self.text)
        except ValueError:
            return {}

    def __str__(self):
        return f"{self.status} {self.text[:200]}"


edge = Edge()


def expect(answer, *status):
    return "" if answer.status in status else str(answer)


def redis(*words):
    return run(str(ROOT / "scripts/dev/redis.sh"), "--raw", *words)[1].strip()


def psql(sql, *more):
    return run("docker", "exec", "-i", "uber-postgres", "psql", "-XAt", "-U", ENV["POSTGRES_USER"], "-d", ENV["POSTGRES_DB"], *more, stdin=sql)


class Person:
    """An account made the way the app makes it, with the code from the stand-in for SMS."""

    everybody = []

    def __init__(self, name, driver=False, **extra):
        self.name = name
        self.phone = "+916000" + "".join(random.choices("0123456789", k=6))   # only for stand-ins, never for a real service (Providers.java)
        self.mail = f"audit-{secrets.token_hex(6)}@example.com"
        self.password = "Audit-" + secrets.token_urlsafe(12)
        self.codes, self.tokens = [], []
        verified = {"phone": self.verified("phone", self.phone)}
        body = {"phone": self.phone, "fullName": name, "password": self.password, "cityId": "BLR", "verificationToken": verified["phone"], **extra}
        if driver:
            body.update(vehicleTier="MINI", vehiclePlate="KA01Z" + str(random.randint(100000, 999999)), vehicleModel="WagonR",
                        licenseNumber="KA01" + "".join(random.choices("0123456789", k=11)))
            self.license = body["licenseNumber"]
        answer = edge("POST", "/api/v1/auth/register" + ("/driver" if driver else ""), body=body)
        if answer.json.get("code") == "PHONE_NOT_VERIFIED":
            # The proof counts once. On a slow computer the first try was done, and only its answer came too late (504):
            # then the account is there, and one simply logs in, as an app does.
            late = edge("POST", "/api/v1/auth/login", body={"phone": self.phone, "password": self.password})
            answer = late if late.status == 200 else answer
        if answer.status not in (200, 201):
            sys.exit(f"Nobody can sign up, so nothing can be tried: {answer}")
        self.id = answer.json["userId"]
        self.keep(answer)
        self.everybody.append(self)

    def keep(self, answer):
        self.token, self.refresh = answer.json["accessToken"], answer.json["refreshToken"]
        self.tokens += [self.token, self.refresh]

    def code(self):
        for _ in range(50):
            text = redis("GET", "dev:sms:" + self.phone)
            if re.match(r"\d{6}\b", text):
                redis("DEL", "dev:sms:" + self.phone)
                self.codes.append(text[:6])
                return text[:6]
            time.sleep(0.2)
        sys.exit("No code arrives: this needs the stand-ins (make prod-up STAND_INS=yes, or make core-run)")

    def verified(self, what, value):
        answer = edge("POST", "/api/v1/auth/otp/request", body={what: value})
        if answer.status != 202:
            sys.exit(f"No code can be asked for: {answer}")
        return edge("POST", "/api/v1/auth/otp/verify", body={what: value, "code": self.code()}).json.get("verificationToken")

    def login(self):
        answer = edge("POST", "/api/v1/auth/login", body={"phone": self.phone, "password": self.password})
        if answer.status == 202:
            answer = edge("POST", "/api/v1/auth/login/code", body={"challengeToken": answer.json["challengeToken"], "code": self.code()})
        if answer.status != 200:
            sys.exit(f"{self.name} cannot log in: {answer}")
        self.keep(answer)
        return self

    def made_admin(self):
        """No request makes an admin; `make admin-create` does it on the server. This one is only for now."""
        psql("UPDATE users SET role = 'ADMIN' WHERE id = :'id'", "-v", f"id={self.id}")
        return self.login()

    def without_role(self):
        psql("UPDATE users SET role = 'RIDER' WHERE id = :'id' AND role = 'ADMIN'", "-v", f"id={self.id}")
        return self

    def delete_account(self):
        """The way the app does it. Returns what went wrong, or nothing."""
        answer = edge("POST", "/api/v1/me/deletion", self.token, {"password": self.password})
        if answer.status == 401:
            # Has the token run out? Or was a try before this one done, and only its answer came too late (504)?
            # Then there is no such account any more, and its password, which is right, opens nothing.
            if edge("POST", "/api/v1/auth/login", body={"phone": self.phone, "password": self.password}).status == 401:
                return ""
            self.login()
            answer = edge("POST", "/api/v1/me/deletion", self.token, {"password": self.password})
        # The last ride is still being paid: some seconds, or a minute when the first try failed.
        until = time.time() + 90
        while answer.status == 409 and answer.json.get("code") == "PAYMENT_DUE" and time.time() < until:
            time.sleep(2)
            answer = edge("POST", "/api/v1/me/deletion", self.token, {"password": self.password})
        return "" if answer.status in (200, 202, 204) else f"{self.name}: {answer}"


class Phone:
    """The app in front: a WebSocket through Envoy. Keeps every message with the time it came."""

    def __init__(self, person):
        self.heard, self.sent = [], 0
        self.news = threading.Condition()
        raw = socket.create_connection(("localhost", edge.port), timeout=15)
        self.line = edge.trust.wrap_socket(raw, server_hostname="localhost")
        self.line.sendall((f"GET /ws/connect HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                           f"Sec-WebSocket-Key: {base64.b64encode(os.urandom(16)).decode()}\r\nAuthorization: Bearer {person.token}\r\n\r\n").encode())
        self.input = self.line.makefile("rb")
        answer = self.input.readline().decode().strip()
        if " 101 " not in answer + " ":
            raise ConnectionError(f"the socket of {person.name} was refused: {answer}")
        while self.input.readline() != b"\r\n":
            pass
        self.line.settimeout(90)   # the gateway pings more often
        threading.Thread(target=self.listen, daemon=True).start()

    def frame(self, kind, content):
        mask, size = os.urandom(4), len(content)
        head = bytes([0x80 | kind]) + (bytes([0x80 | size]) if size < 126 else bytes([0x80 | 126]) + struct.pack(">H", size))
        self.line.sendall(head + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(content)))

    def listen(self):
        try:
            while True:
                kind, size = self.input.read(2)
                size = struct.unpack(">H", self.input.read(2))[0] if size & 127 == 126 else size & 127
                content = self.input.read(size)
                if kind & 15 == 9:
                    self.frame(10, content)
                elif kind & 15 == 8:
                    raise ConnectionError(f"closed: {content[2:].decode(errors='replace')}")
                elif kind & 15 == 1:
                    self.keep(json.loads(content))
        except (OSError, ValueError) as e:
            self.keep({"type": "closed", "why": str(e)})

    def keep(self, message):
        with self.news:
            self.heard.append((time.time(), message))
            self.news.notify_all()

    def position(self, lat, lng):
        self.sent += 1
        self.frame(1, json.dumps({"type": "location", "seq": self.sent, "lat": lat, "lng": lng, "heading": 90, "speed_mps": 8, "accuracy_m": 5}).encode())

    def wait(self, kind, seconds, fits=lambda message: True, since=0):
        """(when it came, the message), or (None, what came instead)."""
        until, seen = time.time() + seconds, 0
        with self.news:
            while True:
                for at, message in self.heard[seen:]:
                    if message.get("type") == kind and at >= since and fits(message):
                        return at, message
                seen = len(self.heard)
                if (left := until - time.time()) <= 0:
                    return None, f"no {kind} within {seconds} s, only {[m for _, m in self.heard[-5:]]}"
                self.news.wait(left)

    def hang_up(self):
        try:
            self.frame(8, struct.pack(">H", 1000))
            self.line.close()
        except OSError:
            pass
