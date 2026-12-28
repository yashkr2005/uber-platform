# How it works

The long version: every part of the platform, what it does, why it is built that way, and what was
measured. The short version is the [README](../README.md).

- [Architecture](#architecture)
- [Data model highlights](#data-model-highlights)
- [Quick start](#quick-start)
- [Security](#security)
- [Secrets](#secrets)
- [core-platform (Spring Boot 4.2, Java 25)](#core-platform-spring-boot-42-java-25)
- [Accounts and tokens (`com.uber.auth`)](#accounts-and-tokens-comuberauth)
- [Messages (`com.uber.auth.message`)](#messages-comuberauthmessage)
- [Routes (`com.uber.routing`, OSRM)](#routes-comuberrouting-osrm)
- [Prices (`com.uber.pricing`)](#prices-comuberpricing)
- [Trips (`com.uber.trip`)](#trips-comubertrip)
- [Payments (`com.uber.payment`)](#payments-comuberpayment)
- [History, receipts, earnings (`com.uber.common.db.ReadReplica`)](#history-receipts-earnings-comubercommondbreadreplica)
- [Finding a driver (`com.uber.dispatch`)](#finding-a-driver-comuberdispatch)
- [Events (`com.uber.common.outbox`, `com.uber.common.kafka`)](#events-comubercommonoutbox-comubercommonkafka)
- [Safety (`com.uber.safety`)](#safety-comubersafety)
- [Tracing (`com.uber.common.tracing`, `internal/tracing`)](#tracing-comubercommontracing-internaltracing)
- [Service goals](#service-goals)
- [Drivers (`com.uber.driver`, `com.uber.admin`)](#drivers-comuberdriver-comuberadmin)
- [location-gateway (Go 1.27)](#location-gateway-go-127)
- [gRPC contracts (`api/proto`)](#grpc-contracts-apiproto)
- [Envoy (edge proxy)](#envoy-edge-proxy)
- [Backups (`infra/postgres/backup.sh`, `make backup`)](#backups-infrapostgresbackupsh-make-backup)
- [Database tests](#database-tests)
- [Checks on every push (`.github/workflows`)](#checks-on-every-push-githubworkflows)
- [Load, attacks, outages](#load-attacks-outages)
- [Monitoring (`infra/prometheus`, `infra/grafana`, `infra/alertmanager`)](#monitoring-infraprometheus-infragrafana-infraalertmanager)
- [Repository layout](#repository-layout)

## Architecture

```
 Rider / Driver apps
        │  HTTPS + WebSocket
        ▼
     Envoy (L7 gateway)
     ├──────────────────────────────┐
     ▼                              ▼
 core-platform (Spring Boot)    location-gateway (Go)
 auth · trips · pricing ·       driver GPS pings over WebSocket,
 dispatch · payments · safety   H3 geo index, nearby-driver search
     │          │                   │          │
     ▼          ▼                   ▼          ▼
 PgBouncer    Kafka ◄───────────────┘        Redis
     │        (trip.events, driver.location,  (live driver
     ▼         safety.alerts, trip.events.DLT) positions, socket registry,
                                               Bloom filters)
 PostgreSQL 16 ──► read replica                OSRM: roads of Bengaluru,
 (users, drivers,  (history, receipts,         asked by core-platform
  trips, payments,  earnings)
  ledger, outbox,                              Payment provider (here: a simulator):
  audit log)                                   called by core-platform, answers with
                                               signed webhooks through Envoy

 Jaeger collects traces from Envoy and both services (OTLP).
 Prometheus collects metrics from every box above; Grafana draws them and
 Alertmanager mails when something is wrong.
```

- **Envoy** is the only way in for the apps (HTTPS on :8443; on a laptop also :8000 without encryption): `/api/*` goes to core-platform, `/ws/*` to location-gateway, everything else gets 404. It sheds overload, ejects failing pods and cuts off hung requests before they reach the database (see [Envoy](#envoy-edge-proxy)).
- **PostgreSQL** is the source of truth. Schema changes are Flyway migrations (`V1__…`, `V2__…`), never hand-edited tables.
- **PgBouncer** (transaction pooling, SCRAM-SHA-256) sits in front of Postgres so thousands of app connections share a small pool. Flyway and admin tools connect to Postgres directly.
- **The read replica** is a second Postgres that follows the first within milliseconds. Long lists of the past are read there, so they never slow down a booking; without it the main database answers (see [History](#history-receipts-earnings-comubercommondbreadreplica)).
- **Kafka** carries events. Topics are created explicitly at startup; auto-create is off, so a typo in a topic name fails instead of creating a new topic.
- **Transactional outbox**: a trip update and its event are written in the same database transaction (`outbox_events`), then a relay publishes them to Kafka, so an event is never lost or sent for a rolled-back change.
- **Redis** holds fast-changing data that does not belong in Postgres: driver locations, sessions, and which gateway pod holds each user's socket. It keeps nothing on disk (`--save ""`): after a crash an old snapshot would bring back what was deleted since, such as a signed-out session or a suspended driver on the map. So after a Redis restart everyone signs in again; who is on duty, whose phone hangs on which pod, who sees which car, and the filter of known users come back by themselves within seconds.
- **gRPC** connects the two services: core-platform calls location-gateway to push ride offers and trip updates to phones connected to it. The contract is `api/proto/dispatch/v1/dispatch.proto`.

## Data model highlights

| Table | Purpose | Notable guardrails |
|---|---|---|
| `users` | Riders, drivers and admins | Phone and email stored as HMAC hash (lookup) + AES-GCM ciphertext (to write to them); unique only among non-deleted rows; `session_generation`: raising it ends every login of the user; optimistic locking via `version` |
| `drivers` | Driver profile, vehicle, KYC | Composite FK to `users(id, role)` so only a `DRIVER` user can have a driver row; cannot go online before KYC approval; a refusal needs a reason; a plate or licence belongs to one driver at a time, except refused ones |
| `admin_audit_log` | Every decision of an admin | Append-only: a trigger refuses UPDATE, DELETE and TRUNCATE; written in the same transaction as the change |
| `trips` | Trip lifecycle | Partitioned by month; per-status CHECKs (e.g. a completed trip must have a fare and timestamps); indexes for rider/driver history and active trips |
| `active_trips` | The trips that have not ended, and who is being asked | One row per rider, driver, trip and open offer (unique columns): two trips for one driver cannot be saved, whatever the code does. Small, because an ended trip leaves it; the search for drivers uses it as its to-do list |
| `booking_requests` | Which request created which trip | Unique per rider and `Idempotency-Key`, and per quote: a repeated request finds its trip, a price books only once. Kept 2 days |
| `tracking_stops` | Live positions that still have to be switched off | Written in the transaction that ends the trip, deleted when a gateway has confirmed |
| `leases` | Which pod does a job that only one may do | Runs out by itself when the pod dies |
| `payments` | What a trip costs its rider, and how it is shared | One per trip (unique column), whatever arrives twice; tax, platform fee and driver's share must add up to the amount; at most the amount can be refunded |
| `payment_orders` | What the payment provider has to do: charge, refund | At most one open charge per payment (unique index). Two can succeed when a "declined" one arrives after all: then the second goes back. The ID is calculated from the trip, so it is the same again after a restore |
| `payment_webhooks` | Which message of the provider did what | Unique per event ID; kept 90 days |
| `ledger_transactions` / `ledger_entries` | Money movement | Double-entry: every transaction must balance (deferred constraint trigger); rows are immutable; idempotency key prevents double charges |
| `reconciliations`, `reconciliation_differences`, `payment_statements` | The nightly comparison of trips, books and provider | One report per day; every difference with what was expected and what was found |
| `trip_ratings`, `rating_totals` | Stars after a ride | Each side once per trip; 1 to 5 |
| `safety_cases` | Rides somebody was asked about, and signs of fraud | One open case per ride and kind; where it happened is deleted 90 days after the case was closed |
| `outbox_events` | Events waiting to be published | Numbered in the order they were written (`seq`); partial index on pending rows only; `published_at` required exactly when published; kept 7 days |

IDs are UUIDv7 (time-ordered), which keeps B-tree inserts fast and lets a trip ID be used to find its partition.

## Quick start

Requirements: Docker Desktop and `make`. Java, Maven and Go are not needed on your machine: everything builds and runs inside the `maven:3.9.16-eclipse-temurin-25` and `golang:1.27.5-trixie` images. Each `make` command that builds core-platform has a build folder of its own (a Docker volume), so an editor that compiles at the same time cannot break it.

```bash
make osrm-map    # once, optional: builds the road map (546 MB download, about 7 minutes); without it routes are estimates
make up          # creates infra/.env with a random password, starts the stack, waits until healthy
make check       # verifies every service: logins, auth, topics, ports
make images      # builds the images of both services (small, no shell, no rights)
make prod-up     # the production profile: images, one open port, nothing that only pretends to work (STAND_INS=yes: with stand-ins)
make ride        # one whole ride with two phones through the running stack: sign-up, offer, live position, PIN, payment
make audit       # attacks the running stack, then looks for personal data and keys in what that left behind
make load-test   # hundreds of phones that book rides and drive them; RATE=10 bookings a second, RATE=60 OVERLOAD=yes, or SOCKETS=4000 phones
make attacks     # floods of logins and codes and made-up IDs, all at once, while people ride: they must not notice
make chaos       # kills and freezes one service after the other while people ride, then adds up the books; DRILL=redis: only that
make backup      # copies the database now and proves that the copy works (it does so by itself every day)
make backup-list # which copies there are, and which were proven
make backup-test # compares a restored copy with the database row by row, and damages copies: is it noticed?
make restore AT="2026-12-27 18:30"  # gives the database back as it was at that moment; without AT: at the last change
make certs-renew # new certificates for those with less than 30 days left, without cutting anybody off
make key-change KEY=jwt  # a new secret key in three steps, without logging anybody out (docs/KEYS.md)
make db-verify   # runs all migrations + guardrail tests in a transaction that is rolled back
make edge-verify # tests infra/envoy/envoy.yaml in a real Envoy against stub backends
make core-test   # builds core-platform, runs unit + integration tests (real Postgres, PgBouncer, Redis, Kafka, OSRM)
make core-run    # runs core-platform on the stack: API on :8080, health on :8081 (Ctrl+C stops it)
make dlt-replay TOPIC=trip.events   # sends the events nobody could process back, once their problem is fixed
make admin-create PHONE=+91... EMAIL=... NAME="Asha Rao" CITY=BLR  # creates an ops account; asks for its password
make admin-password PHONE=+91...  # gives an ops account a new password and ends all its logins
make replica-rebuild # copies the read replica anew (after it was stopped for too long)
make sms-code PHONE=+91...  # shows the last message the local app "texted" to that number; mails are at http://localhost:8025
make proto-lint      # checks the .proto contracts against Buf's style rules
make proto-breaking  # fails if a .proto change would break services still on the last commit
make proto-gen       # lint, then regenerate the Go code in services/location-gateway/gen
make gateway-test    # gofmt check, go vet, tests with the race detector for location-gateway
make gateway-it      # the gateway's Redis and Kafka tests against the stack's real Redis and Kafka
make monitoring-verify # tests every alert rule and checks the monitoring configuration
make docs-check      # every link in these documents leads somewhere
make grafana-password  # the password for the dashboards on http://localhost:3000 (user admin)
make secrets-scan    # Gitleaks: passwords, keys and tokens in all commits and new files
make vuln-scan       # Grype: known vulnerabilities in core-platform's libraries and in all images
make gateway-vuln    # govulncheck: known vulnerabilities in the gateway's Go version and modules
make gateway-run     # runs location-gateway on the stack: sockets at ws://localhost:8000/ws/connect, health on :8091
make gateway-call RPC=SyncTripTracking DATA='{"trip_id":"..."}'  # calls its gRPC server like core-platform does
make down        # stops everything (data is kept); `make reset` wipes it
make help        # lists all commands
```

Try it while `make core-run` is running:

```bash
# 1. prove you own the number: ask for a code (locally any CAPTCHA token passes: Cloudflare's test key)
#    With "email":"asha@example.com" next to the phone, the mailbox gets a code of its own (http://localhost:8025)
curl -s -X POST http://localhost:8000/api/v1/auth/otp/request -H 'Content-Type: application/json' \
  -H 'X-Captcha-Token: any' -d '{"phone":"+919876543210"}'
make sms-code PHONE=+919876543210        # "123456 is your verification code. ..." (no real SMS locally)
curl -s -X POST http://localhost:8000/api/v1/auth/otp/verify -H 'Content-Type: application/json' \
  -d '{"phone":"+919876543210","code":"123456"}'                       # -> {"verificationToken":"...","expiresIn":600}
# 2. sign up with that token, then log in; the answer holds an access token and a refresh token
curl -s -X POST http://localhost:8000/api/v1/auth/register -H 'Content-Type: application/json' \
  -d '{"phone":"+919876543210","fullName":"Asha Rao","password":"correct horse battery staple","cityId":"BLR","verificationToken":"<verificationToken>"}'
curl -s -X POST http://localhost:8000/api/v1/auth/login -H 'Content-Type: application/json' \
  -d '{"phone":"+919876543210","password":"correct horse battery staple"}'
curl -i http://localhost:8000/api/v1/users/<userId> -H 'Authorization: Bearer <accessToken>'   # 401 without a token
curl 'http://localhost:8000/api/v1/routes?fromLat=12.9716&fromLng=77.5946&toLat=13.1989&toLng=77.7066' \
  -H 'Authorization: Bearer <accessToken>'     # {"distanceMeters":34416,"durationSeconds":2207,"estimated":false}
# 3. ask what a trip costs: one price per kind of car (13200 = 132 rupees) and the token to book it with
curl -s -X POST http://localhost:8000/api/v1/quotes -H 'Authorization: Bearer <accessToken>' -H 'Content-Type: application/json' \
  -d '{"pickupLat":12.9788,"pickupLng":77.5996,"dropLat":12.9352,"dropLng":77.6245}'
# 4. book it. The key is new for each booking, and the same when you repeat a request: then the same trip comes back
curl -s -X POST http://localhost:8000/api/v1/trips -H 'Authorization: Bearer <accessToken>' -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: my-first-booking-1' -d '{"quoteToken":"<quoteToken>","vehicleTier":"MINI"}'
curl -s http://localhost:8000/api/v1/me/trip -H 'Authorization: Bearer <accessToken>'       # where it stands; CANCELLED after 3 minutes without a driver
curl http://localhost:8081/actuator/health                                # {"status":"UP", "components":{"db":..., "redis":...}}
docker logs uber-envoy 2>/dev/null | tail -1                              # Envoy's JSON line for the last request (written every 10 s)
```

All ports are bound to `127.0.0.1` only:

| Service | Port |
|---|---|
| PostgreSQL (Flyway/admin) | 5432 |
| PgBouncer (application) | 6432 |
| Redis | 6379 |
| Kafka | 9092 |
| Jaeger UI | 16686 |
| OTLP gRPC / HTTP | 4317 / 4318 |
| Envoy: entry point for the apps | 8443 (HTTPS), 8000 |
| Envoy admin (stats, clusters) | 9901 |
| core-platform API (direct, bypassing Envoy) | 8080 |
| core-platform health / probes | 8081 |
| location-gateway WebSockets (direct, bypassing Envoy) | 8090 |
| location-gateway health / probes | 8091 |
| location-gateway gRPC (core-platform's calls) | 9090, inside the Docker network only |
| OSRM (routes) | 5000, inside the Docker network only |
| Read replica (through PgBouncer as `uber_core_replica`) | 5432, inside the Docker network only |
| Payment simulator (needs its API key) | 8095 |
| Grafana (dashboards) | 3000 |
| Prometheus | 9090 |
| Alertmanager | 9093 |
| Mailpit (local mail inbox: alerts, codes) | 8025 |

## Security

One rule for all of it: what production needs is switched on here too, so that it is tested every day.

- **Encrypted, and everybody shows who they are.** Our own certificate authority (`infra/tls/issue.sh`, one container that runs at each start) gives every service a certificate with its name. All connections that carry personal data, passwords or decisions use TLS 1.3 and check that name: Envoy to both services, core-platform to the gateway and back, Postgres, its copy, PgBouncer, Redis and Kafka. core-platform's port answers Envoy only (and the gateway, for the public keys), so nobody goes past the token check and the limits; the gateway's calls answer core-platform only. A certificate of ours with another name is refused, counted, and an alert.
- **Certificates live 90 days** and are replaced in their last 30 while everything runs (`make certs-renew`). Both services and Envoy take the new files by themselves.
- **Every login may do only its own work.** core-platform logs in to Postgres as `uber_app`: it reads and writes rows, but cannot change a table, delete a user, or edit the ledger and the audit log, not even through a bug. Migrations run as the owner, in a step of their own. In Redis each service has its own commands and keys (`infra/redis/users.acl`), in Kafka its own topics (`infra/kafka/rights.txt`), known by its certificate. The integration tests run with exactly these rights.
- **What it costs,** measured on one hop (Redis, on the same machine): about 0.05 ms more per call on an open connection, and 2.4 instead of 0.1 ms to open one. So connections are opened once and kept.
- **Keys can be changed while people use the app:** tokens, prices, PINs, webhooks and the encryption of phone numbers each accept a second key for as long as a change takes. How, and the one key that cannot be changed: [docs/KEYS.md](KEYS.md). The first start writes down a fingerprint of the keys that belong to the data; a start with a wrong one is refused before it does harm.
- **Containers without rights:** no root, no capabilities, no way to get any, and read-only disks except for Kafka, PgBouncer and two short jobs that write certificates and topics at the start. The images of our two services hold the program and nothing else: no shell, no package manager.
- **The production profile** (`infra/docker-compose.prod.yml`) opens one port to the outside, Envoy's HTTPS. Databases, Redis, Kafka and metrics have none, each service sees only the networks it needs, and Grafana listens on the server itself (`ssh -L 3000:localhost:3000 SERVER`). It refuses to start with a CAPTCHA key for tests, a stand-in for SMS or payments, alerts that reach nobody, a database login with too many rights, or encryption switched off. Without a company and money for the real services, `STAND_INS=yes` starts it with free ones.
- **A new endpoint needs an answer to "who may do this?".** `EveryEndpointIT` holds a table of all of them: who may call it, whose the ID is, which fields it takes. One that is missing there fails the build. Each is called without a token, with bad ones, with the wrong role and with somebody else's IDs, which must look exactly like IDs that do not exist.
- **`make audit`** does it to the running stack: forged tokens (also without a signature, or signed with our public key), prices changed to one rupee, a sign-up as "ADMIN", calls from a container that somebody has broken into. In between, a rider and a driver take a whole ride (`make ride`): a door that is also closed to those who belong inside is a fault too. Then it searches all logs, Kafka, Redis, a copy of the database and our images for the numbers, passwords, codes and tokens it has just used, and for our keys; no log may say where somebody was.

Plain on purpose, inside the network: OSRM (public road data, asked with coordinates and no name), traces to Jaeger (they hold no personal data, see [Tracing](#tracing-comubercommontracing-internaltracing)), the metrics ports, and the counters of the rate limiter.

## Secrets

- Real credentials live only in `infra/.env`, which is git-ignored. `make env` creates it with a random database password and random auth secrets (phone-hash pepper, PII encryption key, RS256 signing key, the monitoring login's password, Grafana's admin password, the token core-platform presents to location-gateway, the key that signs prices, the key ride PINs are calculated from, the API key and the webhook secret of the payment provider, the password of the read replica), and adds any secret a later day introduces without changing existing ones. Nothing is printed.
- `infra/.env.example` documents the variables with a placeholder value. Those for real messages (`TELEGRAM_BOT_TOKEN`, `TELEGRAM_CHAT_ID`, `BREVO_SMTP_LOGIN`, `BREVO_SMTP_KEY`, `MAIL_FROM`) may stay empty: both services are free, and without them everything works on this machine alone. `SAFETY_OPS_MAIL` is who gets a mail when a ride needs a person.
- Every push is searched for secrets, in the files and in the whole history (see [CI](#checks-on-every-push-githubworkflows)).
- Docker Compose refuses to start if a required variable is missing.

## core-platform (Spring Boot 4.2, Java 25)

- **Startup:** Flyway applies `V1__…`, `V2__…` over a direct Postgres connection (:5432), because its migration lock does not survive PgBouncer's transaction pooling. Hibernate then only validates the schema (`ddl-auto: validate`); it never changes it.
- **Queries** go through PgBouncer (:6432) with a fixed pool of 20 connections per pod; PgBouncer has 40 real ones, enough for two pods (`infra/pgbouncer.ini` has the rule for more). Server-side prepared statements stay on: PgBouncer's `max_prepared_statements` makes them safe in transaction mode, and an integration test proves it. Every connection is tested before it is used: HikariCP normally skips that for one that worked half a second ago, and with a frozen database such a request hung for 10 s instead of getting a 503 after 2.
- **Virtual threads** serve every request, so slow I/O (DB, Redis, OSRM) parks a cheap thread instead of blocking one of a few hundred.
- **Logs** are one JSON object per line (Elastic Common Schema). Every request gets an `X-Request-Id` (reused from the caller if it is safe, otherwise generated). It is returned in the response and appears as `request_id` on every log line of that request, plus one `http_request_completed` summary line with method, path, status and `duration_ms`.
- **Health** is on a separate port (8081) that is never routed publicly. `/actuator/health/liveness` does not check the database, so a DB outage does not restart every pod; `/actuator/health/readiness` does, so traffic stops going to a pod that has lost its DB.
- **Metrics** for Prometheus are at `/actuator/prometheus` on the same port: request times per URL pattern (never the ID in it) as histogram buckets, so p95/p99 can be computed over all pods, the database pool, heap and garbage collection, stuck virtual threads, password hashing and the Redis circuit breaker.
- **Shutdown** is graceful: on SIGTERM it waits up to 30 s for in-flight requests.
- **A new pod warms up first:** before it reports ready it opens its connections to Redis, OSRM and Cloudflare, each with up to three tries, and rehearses one sign-up that is rolled back. The first call of a new JVM is slow (over 1.5 s to Cloudflare in one of two starts measured here), and the first sign-up took 3.4 s, which is longer than Envoy waits; now 0.7 s. To Kafka it sends one ticket for nobody, because the first encrypted connection can take longer than a request for a code may wait.
- **Partition upkeep:** at startup and daily at 00:05 UTC, `TripPartitionMaintenance` calls `ensure_monthly_partitions('trips')`, keeping 3 months of `trips` partitions ahead. The database function locks and is idempotent, so every pod may run it.
- **It starts without Redis, Kafka and OSRM.** Each feature that needs one says so when it is asked. Kafka needed help: Spring starts the listeners with the app, and a Kafka whose name cannot be found (a stopped container, a Kubernetes service without ready pods) then ends the whole start. `ListenerStarter` starts them in the background instead and tries again every 5 s.
- **Only what somebody was promised waits for the disk.** A commit normally waits until it is written there. How long that takes depends on the disk: 1 to 2 ms on most of GitHub's machines, but on some a request with a commit took 90 to 140 ms (median) and one without 10. At one ride a second there were 25 such waits per ride, but more than half were for notes that can simply be made again: who looks at this trip now, that an event has been sent, when to ask the payment provider next, who is on duty. Those are visible at once and on the disk within half a second (`Sql.WITHOUT_WAITING_FOR_THE_DISK`); a crash of Postgres in that moment repeats the work, which every one of them has to stand anyway. Now there are 11 per ride, five of them the background's own rhythm, for which nobody waits; with ten rides a second it is 7. Bookings, each step of a ride, payments and the ledger wait. In the integration tests a trigger on every table refuses the shortcut for anything else.
- **A pod may die at any moment.** Work that must not stop is written down in Postgres with a time at which it is due again, not kept in memory. After a crash (`kill -9`, tested under load) its searches for drivers go on after 10 s, its events after 15 s, and its share of Kafka after 10 s; the rides themselves do not stop.
- **In a rush it refuses early what it cannot answer in time** (`RequestLimit`): 503 `OVERLOADED` with `Retry-After`. Envoy waits 2.5 s for an answer and then gives up, but a service does not notice and goes on working on requests nobody waits for any more, while the phones send them again. In a load test that filled the memory within a minute, Java ended, started cold, and it began again. How much a pod can take depends on what is slow at the moment, so the limit finds itself: every answer within a second allows one more request at the same time, every later one takes a tenth away. **Whoever is on a ride comes first:** prices and bookings may take half of the places at most, and an eighth as soon as somebody on a ride has to wait or the search for drivers is 2 s late (`Rush`). A ride is a dozen requests, and one that is refused in the middle has wasted all before it. With twice as many bookings as the computer could handle, nearly everybody got a booking, and only one in four got to the end. Forty taps in the same moment are no overload: whoever finds no place waits a quarter of a second for one first. Logins have a limit of their own, so a flood of them takes no place from riders.
- **Nobody waits for the log** (`LogQueue`): lines go into a queue of 4,096, and one thread writes them. Before, every request wrote its own line through one lock, and in a rush 268 threads stood in that line. If the queue is full, lines below WARN are lost first; that is counted and has an alert.
- **Its memory is divided up:** heap, compiled code, network buffers and threads each have a limit, and together they fit into the container. Out of memory, Java ends and is started again instead of going on half dead.
- **Commands do not take work:** `uber.background-work: false` (`make admin-create`, `make dlt-replay`) starts the app without its background jobs and Kafka listeners. A program that lives for five seconds must not begin something it cannot finish.
- **Config** has no secrets: `DB_PASSWORD` and the auth secrets come from the environment (the app refuses to start without them). The `local` profile reads `infra/.env`.

## Accounts and tokens (`com.uber.auth`)

- **Codes** (`POST /api/v1/auth/otp/request`, then `/otp/verify`): sign-up needs proof that the caller owns the number, else 400 `PHONE_NOT_VERIFIED`; an email address is optional, but one that is given needs its proof too (`EMAIL_NOT_VERIFIED`). One request may name both, and each gets **a code of its own**: with one code for both, whoever reads one could claim the other. This also hides who has an account: only the owner can see that a number or address is taken. A code is 6 random digits, valid 5 minutes, 5 tries (then 429 `TOO_MANY_ATTEMPTS` and a new code is needed); Redis stores only an HMAC of it, and an encrypted copy for sending it again. A correct code returns a verification token (10 minutes, single use, only its SHA-256 stored).
- **Limits on codes:** every request needs a CAPTCHA token (503 `CAPTCHA_UNAVAILABLE` while Cloudflare does not answer: nobody passes unchecked), and texts cost money, so limits stop "SMS pumping" fraud: only Indian mobile numbers (else 400 `UNSUPPORTED_NUMBER`), 3 codes per number or mailbox per 10 minutes and 10 per day (429 `OTP_RATE_LIMITED`; `asha+1@…` and `asha+2@…` are one mailbox, but the mail goes to the address as it was typed; 12,730 domains that hand out mailboxes for ten minutes are refused, 400 `THROWAWAY_EMAIL`), and 300 a minute for all together (503 `OTP_UNAVAILABLE`); codes for admins have 30 a minute of their own, so bots cannot lock the admins out. Asking again within 30 s sends nothing; after that **the same code** goes out again, so it does not matter which of two messages is read. A request that fails uses nothing of the limits up. How a message is delivered: [Messages](#messages-comuberauthmessage).
- **Sign-up** (`POST /api/v1/auth/register`): the phone number is normalized (`+91 98765-43210` → `+919876543210`), stored as an HMAC-SHA256 with a secret pepper (`phone_hash`, for lookups) and as AES-256-GCM ciphertext bound to the user's ID (`phone_encrypted`, for later SMS/calls); never in plain text. Passwords are Argon2id (19 MiB, 2 passes, OWASP), on their own threads and on at most half the CPUs at a time (a login that waits over half a second for a turn gets 503 `AUTH_BUSY`), so a login flood can neither exhaust memory nor freeze the requests of users who are already logged in. This sign-up always creates a RIDER ([drivers](#drivers-comuberdriver-comuberadmin) have their own): request bodies are records, so extra fields such as `role` are ignored. The verification token is used up only at the end, so a 503 `AUTH_BUSY` costs nobody a second SMS.
- **Login** (`POST /api/v1/auth/login`): an unknown phone, a wrong password and a disabled account get the same 401 after the same Argon2id work, so neither the answer nor its timing reveals who has an account. After 3 failures for one phone (15 min), 10 from one client address (10 min) or 120 of everybody together (1 min), the next login needs a Cloudflare Turnstile token in `X-Captcha-Token` (403 `CAPTCHA_REQUIRED` otherwise); the check times out after 1.5 s and then answers 503 `CAPTCHA_UNAVAILABLE`. The third limit is for botnets with another phone and address for each try: a password check costs 50 ms of a CPU on purpose, and 40 a second from everywhere made riders wait on a small server. The client address is the one Envoy has seen (`x-envoy-external-address`, which it overwrites, whatever the client sends); Tomcat believes it only from private-network proxies.
- **Access tokens**: RS256 JWTs valid for 15 minutes (`iss`, `aud`, `sub`, `role`, `city_id`), signed with a key from the environment and named by `kid`. The public key is at `GET /.well-known/jwks.json`: Envoy and the gateway check tokens with it. Every other endpoint requires a valid token: right key, issuer, audience, not expired.
- **Refresh tokens** (`POST /api/v1/auth/refresh`, `/logout`): opaque, valid for 7 days of inactivity, swapped on every use. Redis keeps only a hash of the current token per session; presenting an older token of the session (a stolen copy) ends the whole session, thief included. The check-and-swap is one Lua script, so two refreshes at once cannot both swap. **Parallel refreshes:** an app waking up often refreshes two or three times at once with the same token. For a minute after a swap, the previous token gets the *same* new token instead of counting as theft; that also covers an answer that got lost in a tunnel. An older token, or the previous one after that minute, still ends the session. Redis keeps that new token only encrypted, with a key that only the previous token produces, so a copy of Redis is still useless. Apps should still refresh one at a time.
- **Ending every login at once** (`Sessions`): an access token is valid for 15 minutes without asking anybody, which is why a stolen one used to survive a new password or a ban. Each user now has a number, the generation of their logins; each token carries it (`gen`), and raising it in Postgres ends all of them. A refresh compares with Postgres. A request compares with a note in Redis (`auth:gen:{<user>}`) that exists only for users whose logins ended in the last 16 minutes. The socket is closed by the gateway at once ([4003](#websockets-internalsocket-get-wsconnect)). It happens after a new password, "log out everywhere", a suspension, a block and a deletion. After a restart of Redis the notes are written again from Postgres within seconds. While Redis is away, access tokens are not compared (better a banned user for some minutes than nobody at all), except those of admins, which are looked up in Postgres on every call.
- **Forgotten password** (`POST /api/v1/auth/password/forgot`, then `/password/reset`): a code to the phone and, if there is one, to the mailbox. The answer is the same whether or not the number has an account. All logins end, and the owner gets a notice on both ways.
- **My account** (`/api/v1/me`): see it (number and address masked), new password (`POST /me/password`, the answer holds new tokens for this phone), new address (`POST /me/email`, the notice goes to the **old** one), log out everywhere (`DELETE /me/sessions`), delete the account (`POST /me/deletion`). The password is asked again each time, with the same count of wrong tries as the login; a wrong one is 403 `WRONG_PASSWORD`, not 401, which apps take for "token expired".
- **A deleted account** keeps its row, because trips refer to it, but nothing about the person: name, number, address and password are overwritten, and number and address are free for a new account. Not during a trip (409 `TRIP_NOT_OVER`); a booking and a deletion at the same moment lock the same row, so one of them finds the other. A suspended driver's plate and licence stay reserved: leaving is no way around a suspension.
- **Admins need a second factor:** the right password answers 202 with a `challengeToken`, and `POST /api/v1/auth/login/code` swaps that and the code for tokens. A code from before a new password is worth nothing. Admins cannot reset their password with a code, because that code would be both factors at once (`make admin-password` on the server).
- **Cache-penetration shield** (`GET /api/v1/users/{id}`): a Bloom filter (in Redis) of live user IDs answers "no such user" for made-up IDs without touching the cache or PostgreSQL; a "NULL" marker (60 s) absorbs the filter's rare false positives. If Redis loses the filter, lookups go to PostgreSQL and the filter is rebuilt from it in the background (one pod at a time). Counted in the metric `user.profile.lookups`, not logged.
- **Errors** are `application/problem+json` with a stable `code` and the `request_id`; validation errors list the fields, never the rejected values.
- **Outages:** logins and refreshes need Redis (sessions, risk counters) and stop while it is down, with a 503 `DEPENDENCY_UNAVAILABLE` and `Retry-After: 5`. A **circuit breaker** (Resilience4j) wraps every Redis command: the first calls each wait for Redis' 500 ms command timeout, and once half of the calls of the last 5 s (at least 5 calls) failed it opens, so for the next 2 s every call fails in a few milliseconds without touching Redis, and request threads do not pile up waiting. Then 3 trial calls decide whether it closes again. Only connection failures and timeouts count, never a script or data error. Its state is logged (`redis_circuit_breaker_state_changed`) and exported as the metric `redis.circuit.state`. A refresh never answers 401 because of an outage, so apps keep their tokens: the user is read from Postgres before the token is swapped, so a database that is away uses no token up. A Redis that is full, or still loading, counts as away too. Requests with a valid access token keep working. The database down gives the same 503 within about 2 s, also when it is frozen and answers nothing at all; only requests that are in the middle of a query at that moment end in Envoy's 504. A bug gives a plain 500 `INTERNAL_ERROR` with no detail; the full stack trace is in the log under the same `request_id`.
- **No answer does not mean not done.** After 2.5 s Envoy answers 504, and core-platform may finish all the same. A booking has its idempotency key for that. After a sign-up without an answer the app logs in: that works if the account is there. After a deletion without an answer, a 401 and then a refused login mean that it is gone. The scripts do the same (`scripts/lib/apps.py`).
- **Logs** carry user IDs only: never phone numbers, addresses, codes, names, passwords or tokens (integration tests search the output, and all of Kafka and Redis, for them). Postgres answers with the whole row when it refuses one, so the driver (`logServerErrorDetail: false`) and the server (`log_error_verbosity=terse`) leave it out.
- **Development shortcuts cannot reach production:** Cloudflare's three public test CAPTCHA secrets, the dev SMS outbox, the Telegram chat, mail without TLS and the payment simulator stop the app at startup unless `uber.auth.dev-integrations-allowed` is true, which only the `local` profile and the tests set.

## Messages (`com.uber.auth.message`)

Nobody waits for a slow SMS or mail service: a request hands its message to Kafka and answers 202; workers deliver it.

```
 request ──► Redis  msg:{<id>}: the message, encrypted, gone when it is of no use any more
        └──► Kafka  auth.otp.dispatch: {"id","sentAt","expiresAt"}
                      ├─► worker for SMS   ──► Telegram bot, else the dev outbox (make sms-code)
                      └─► worker for mails ──► Brevo, else Mailpit (http://localhost:8025)
```

- **Kafka carries a random ID and two times, nothing else.** Whoever can read a topic would otherwise read codes, numbers and addresses. Records leave the topic after 5 to 7 minutes, also while new ones keep arriving: Kafka never deletes the file it is writing, so each file is closed after a minute.
- **Both ways are independent:** two consumer groups read the same record. If one way is down, the other delivers. Several providers per way are tried in order, three rounds with a pause; a provider without a login is left out. Each has 3 s to connect and for each answer.
- **People who are made up get no real message.** The scripts sign up with numbers that begin with +91 6000 and with addresses at `example.com`. Where there is a stand-in, it alone gets what is for them, also when the logins of Telegram and Brevo are set: otherwise `make ride` would wait here for a code that is in your chat, and Brevo would see mails to addresses that do not exist. The load tests and drills run without these logins at all.
- **At most a second copy, never a lost one:** a worker notes in Redis that it is at a message, and that it is done only after the provider said yes. If its pod dies in between, another one sends the message again after a minute: the same code twice is harmless, a claimed and never sent one is not.
- **A late code is not sent.** What is older than its life, or was taken back because its request failed, is dropped and counted.
- **Notices** ("your password was changed") are sent after the fact. If Kafka does not take one, nothing is undone; it is counted (`auth.notices.lost`).
- **The code is never in the subject** of a mail: subjects show on locked screens and in the logs of mail servers.
- **A real SMS service** goes in front of the list `uber.messages.sms`, as one class that implements `Provider`. In India it needs a registered sender and costs money, so there is none yet.

## Routes (`com.uber.routing`, OSRM)

`GET /api/v1/routes` answers with the road distance and the driving time between two points, for any logged-in user. [OSRM](https://project-osrm.org) knows the roads. Its map covers Bengaluru (longitude 77.30–77.90, latitude 12.70–13.35), cut from OpenStreetMap by `infra/osrm/setup-osrm.sh`.

- **Always an answer within 200 ms,** plus a few milliseconds of our own: at most 50 ms for a look into Redis and 150 ms for OSRM. One time limit covers the whole call: connecting, waiting, reading. (A read timeout starts again with every byte; against a server that sends one byte now and then, a limit of 200 ms became 18.8 s in our test.)
- **Without OSRM the answer is an estimate,** marked `"estimated": true`: a rider still gets a price. Distance = 1.3 × the straight line + 900 m (at most 1.8 ×), time = 90 s + that distance at 55 km/h. The numbers are fitted to about 7,400 real routes of this map.
- **Circuit breaker:** after half of the recent calls failed, OSRM is left alone for a while and estimates come at once. At most 64 calls wait at the same time; more get an estimate.
- **Cache** (`RouteCache`): 5 s in memory, then Redis for 5 minutes, less a random 0–15% so that entries do not expire together. Points are rounded to 4 decimals (about 11 m), so neighbours at one gate share an answer. However many ask for the same route at once, each pod asks OSRM once and the others wait for that answer; there is no lock across pods, because waiting for one costs more than the 12 ms it would save. Estimates are never kept: the next question tries the map again.
- **"There is no way" is not an outage.** A point more than 1 km from any road, or two points without a connection, is 422 `NO_ROUTE`; a point outside the map 422 `OUTSIDE_SERVICE_AREA`. Without the 1 km limit OSRM moves *any* point to its nearest road: Delhi to Bengaluru airport was "Ok, 46 km".
- **Times are for empty roads:** the map knows speed limits, not traffic.
- **Not reachable from outside:** OSRM has no published port and no login; it runs without root rights on a read-only file system.
- **Where people go is in no log,** only the results are counted (`route_lookups_seconds`). OSRM would write the start and end of every trip into its own log; that is switched off, and `make check` verifies it.
- **Measured** on this Mac: 1,074 routes/s, 12 ms (median) and 73 ms (p99), with 280 MB of memory.

## Prices (`com.uber.pricing`)

`POST /api/v1/quotes` tells a rider what a trip costs, for every kind of car at once. That price is what the rider pays, whatever happens afterwards.

```json
{"quoteToken": "v1.eyJ…", "expiresInSeconds": 180, "currency": "INR", "surge": 1.00,
 "options": [{"vehicleTier": "AUTO", "amount": 11400}, {"vehicleTier": "MINI", "amount": 13200}, …],
 "distanceMeters": 7059, "durationSeconds": 675, "estimated": false}
```

- **The quote is a signed token, not a row.** It holds rider, pickup, drop, city, hexagon, currency, all fares, surge, route and expiry, signed with HMAC-SHA256 (`QUOTE_SIGNING_KEY`, at least 32 random bytes, no default: the app does not start without it). A request can choose none of these: the rider comes from the access token, the city from the pickup, and extra fields change nothing. The token is signed, not encrypted: the app can read it, but not change it.
- **Used once, within 3 minutes.** `Quotes.check` is what a [booking](#trips-comubertrip) calls: 400 `QUOTE_INVALID` (changed, made up, or another rider's: the same answer), 409 `QUOTE_EXPIRED`, 400 `TIER_NOT_OFFERED`. That a quote is used once is decided by Postgres, in the transaction that creates the trip: its ID is a unique column (409 `QUOTE_ALREADY_USED`). A booking therefore works without Redis, and one that fails does not use up the price. Many refused quotes raise the alert `ManyInvalidQuotes`: somebody is trying things out.
- **Fares** (`application.yml`, per city and vehicle tier) are base + distance + time, times surge, at least the minimum, rounded to whole rupees. Integers only, in paise: a floating point number cannot hold 0.1 exactly.
- **Surge** is calculated per H3 hexagon (0.74 km²), every 30 s, by one pod for all:
  - *Demand:* different riders who asked for a price in the last 5 minutes. Asking ten times counts once.
  - *Supply:* drivers who are free in Postgres **and** sent a position in the last 2 minutes (Kafka topic `driver.location`).
  - *Both are counted around a hexagon,* not only in it: neighbours count 40%, the ring behind them 10%.
  - *Limits:* fewer than 8 riders change nothing; at most 0.2 up or down per round; neighbours differ by at most 0.3, so nobody walks across the street for a better price; at most 2.0x, the [legal limit in India](https://www.business-standard.com/india-news/cab-aggregators-surge-pricing-rapido-uber-ola-125070200228_1.html).
- **Missing data makes nothing expensive.** When positions stop arriving, it looks as if all drivers had gone home. So if fewer than 70% of the free drivers were heard, or the last round is over 2 minutes old, the price is the normal one, and the alert `SurgeOff` fires after 5 minutes.
- **A price needs neither Redis nor Kafka nor OSRM:** without them it is 1.0x and the route an estimate.

| Stopped or frozen | What the rider gets |
|---|---|
| OSRM | an estimated route, in 240 ms at most |
| Redis | the normal price, in 210 ms at most |
| Kafka | the surge from the last positions for up to 2 minutes, then the normal price |
| Postgres | a price as always (surge stops being calculated, then 1.0x) |

- **Where riders and drivers were is forgotten after 10 minutes.** Positions, tokens and names are in no log.
- **Measured** on this Mac, one pod with 512 MB, 64 callers, without Envoy: 10,200 prices/s for one trip everybody asks for (median 4.7 ms, p99 30 ms), 1,780/s when every trip is a new one (median 14 ms, p99 75 ms). Through Envoy a single price took 16–26 ms, a repeated one 7–10 ms.

## Trips (`com.uber.trip`)

```
REQUESTED ──► DRIVER_ASSIGNED ──► DRIVER_ARRIVED ──► IN_PROGRESS ──► COMPLETED
(searching)    (accepted)          (at the pickup)    (PIN was right)
    │               │                   │                  │
    ▼               ▼                   ▼                  ▼
CANCELLED by   by the rider,       by the rider,      by support only:
the rider, or  the driver or       the driver or      the rider sits
after 3 min.   support             support            in the car (support
without a driver                                      can complete it too)
```

| Who | Request | |
|---|---|---|
| rider | `POST /api/v1/trips` | `{"quoteToken": …, "vehicleTier": "MINI"}` and the header `Idempotency-Key`: books the trip for the price of the quote |
| rider | `POST /api/v1/trips/{id}/pin` | a new ride PIN |
| rider, driver | `GET /api/v1/me/trip` | everything an app needs after a tunnel or a restart: the running trip, or the offer the driver is looking at |
| rider, driver | `GET /api/v1/trips/{id}` | one trip |
| rider, driver | `POST /api/v1/trips/{id}/cancel` | `{"reason": "CHANGED_MIND"}`: one of a list, no free text, because reasons go through Kafka and people write phone numbers into text fields |
| driver | `POST /api/v1/driver/offers/{id}/accept`, `/decline` | answers an offer |
| driver | `POST /api/v1/trips/{id}/arrive`, `/start` (`{"pin": "0427"}`), `/complete` | the steps of the ride |
| rider, driver | `POST /api/v1/trips/{id}/rating` | `{"stars": 5}`: once per side, within a week, no free text for the same reason as above |
| admin | `POST /api/v1/admin/trips/{id}/end` | ends a trip that hangs, with a reason that goes into the audit log. `"outcome": "COMPLETED"`, only for a ride that has started: the rider has arrived, and pays as always. Without it: cancelled, and nobody pays |

- **One booking, however often it is sent.** A double tap, or a phone that lost the answer in a tunnel, sends the same `Idempotency-Key` again and gets the same trip (200 instead of 201). 100 identical requests at once create one trip. The same key with other content is 422 `IDEMPOTENCY_KEY_REUSED`. A rider has one running trip at a time (409 `TRIP_ALREADY_ACTIVE`).
- **Only legal steps.** One table (`TripStatus`) says who may lead a trip from where to where; everything else is 409 `INVALID_TRANSITION`, and a test goes through every combination. Changes of one trip wait for each other (row lock) and check its version. A step that is sent twice gets the same answer twice.
- **Somebody else's trip does not exist:** 404, the same as for an invented ID. Each access checks that the user from the token is the rider or the driver of this trip.
- **The ride PIN** proves that the right rider is in the car. Only the rider sees it; the driver has to type it to start. It is calculated from the trip's ID with a secret key (`RIDE_PIN_KEY`, HMAC-SHA256) and stored nowhere, so it can neither be lost nor be read in a database copy. Five wrong tries lock it (409 `PIN_LOCKED`) until the rider asks for a new one.
- **What the other side learns** is the first name, for the rider also the car, its plate and the driver's rating. Never a full name or a phone number. A day after the ride, the driver sees only the part of the town where it began and ended, and no longer the door.
- **The rider sees the car** on the map from "assigned" to the end. The end is written down in the same transaction as the trip's, and repeated until a gateway has confirmed it: otherwise a former passenger could follow a driver home. After a restart of Redis the position is switched on again within seconds.
- **News on the phone** (`TripPushes`): the other side hears of a change through the socket, about 0.1 s later. That is a convenience, never the only way: an app also asks `/api/v1/me/trip` when it reconnects and every few seconds during a ride. News older than two minutes is not shown. `/me/trip` also holds a safety question that is still open for a ride that is over.
- **Cancelling late costs a fee** (30 rupees in Bengaluru, `cancellation-fee` per city): when the rider cancels more than 3 minutes after a driver has accepted, or when the driver has waited 5 minutes at the pickup and nobody came. "I am here" only counts while the driver's phone is within 300 m of the pickup (`near-meters`), when they say it and when they give up; from farther away the ride goes on as always, but nobody will owe a fee for it. Never if the driver is over 5 minutes later than promised, and never if the driver or the system cancels for another reason. The app sees until when it is free (`freeCancellationUntil`). The fee is paid like a fare and goes to the driver, less tax and platform fee.
- **Ratings** are averages that start as if there were ten times five stars, so that one angry passenger does not ruin a new driver. Two ratings at the same moment both count: Postgres adds, not the app.
- **If the driver cancels after accepting, the trip ends** and the rider books again. Searching on by itself would hold the rider to a price and a waiting time they agreed to before.
- **Measured** on this Mac, one pod, 60 riders and 90 drivers riding all the time, without Envoy: booking 9 ms (median) and 0.28 s (p99), accepting 11 ms, and the rider knew the driver 0.13 s after the tap. The most this laptop does, with load generator, database and Kafka on it, is about 30 complete rides per second and pod; answers then take 0.15 s (median) and up to 2 s.

## Payments (`com.uber.payment`)

```
 trip.events: TripCompleted, or TripCancelled with a fee
      │  one transaction: payment + ledger + order to the provider
      ▼
 PENDING ──► provider ──► webhook, signed ──► PAID ──► refund by support
      ▲                          │
      └── rider pays again ◄── FAILED (declined; no new trip until it is paid) ──► WAIVED by support
```

| Who | Request | |
|---|---|---|
| rider, driver | `GET /api/v1/trips/{id}/receipt` | each sees their own side: how the rider pays is not the driver's business, and what the driver keeps is not the rider's |
| rider | `POST /api/v1/trips/{id}/pay` | tries a declined payment again (202); one that is paid already is 200. The answer holds the `status` |
| driver | `GET /api/v1/driver/earnings?from=…&to=…` | per day, at most 62 days |
| admin | `GET /api/v1/admin/trips/{id}/payment`, `POST …/refund` | `{"alreadyRefunded": 0, "amount": 5000, "driverPays": false, "note": "…"}`; the note goes into the audit log |
| admin | `POST …/refund/again` | `{"note": "…"}`: a refund that the bank refused ten times goes out once more, the same money |
| admin | `GET /api/v1/admin/reconciliations/{day}` | what the nightly comparison has found |
| provider | `POST /api/v1/webhooks/payments` | signed, without an access token |

- **One charge per trip, whatever happens.** A trip has at most one payment (a unique column). The order to the provider gets its ID *before* the first call and keeps it until the provider has decided. No answer means "nobody knows whether the money moved", so the same ID is asked again, never a new one. Tested by delivering every event and every webhook three times and out of order, and by killing the app while the provider was at work. The ID is calculated from the trip, so a database that was given back as it was an hour ago asks for the same order again, and the provider answers "paid already".
- **Webhooks prove who sent them:** `Payment-Signature: t=<seconds>,v1=<HMAC-SHA256>` over the bytes as they came, compared in constant time, at most 5 minutes old; else 401 `INVALID_SIGNATURE`. Each event ID counts once, in the same transaction as what it changes. A message that says another amount, currency or kind than we asked for changes nothing and raises an alert. "Declined" after "paid" is ignored; "paid" after "declined" is booked, because the money has arrived, and is sent back if the rider has paid with another order meanwhile.
- **No webhook is no problem:** after 30 s we ask the provider, then after 1, 2, 4 … 15 minutes. While the provider is down rides still end, and a circuit breaker lets only 3 trial calls through every 5 s; when it is back, everything that waited goes on by itself.
- **The books** are double-entry and only ever get new lines. A ride of 210.00: the rider owes 210.00; 10.00 of that is tax (5% inside the price), 40.00 the platform's fee (20% of the rest), 160.00 the driver's. The money itself arrives in a second transaction. So the driver has earned the ride even if the card is declined: that risk is the platform's. Integers in paise; what rounding leaves over goes to the driver, and many small refunds take back exactly what one large one would.
- **Whoever has not paid for a trip pays before the next one:** 402 `PAYMENT_DUE`. Not while a first payment is merely waiting for the provider; but a second try after "declined" has to arrive first, otherwise trying again would be enough to book. An account cannot be deleted either while a trip is unpaid (409 `PAYMENT_DUE`): the same number could sign up again and owe nothing.
- **A refund happens once:** the admin sends along what was already refunded on their screen. If a colleague was faster, the answer is 409 `ALREADY_REFUNDED` instead of a second refund. A refund that the bank refuses goes out again an hour later, up to ten times; then the alert `RefundsGivenUp` calls somebody. All tries belong to one debt (`refund_of`): before each new one the provider is asked about those before it, because a bank may say "failed" and pay after all.
- **Every night at 04:00** the day before is compared: trips, payments, ledger, and the provider's own list, with eleven kinds of differences, from "trip not charged" to "the provider knows a charge that we do not". After an outage of three days, all three are caught up. One difference is enough for the alert `BooksDoNotFit`. Each day is read in slices of an hour, so a big day does not run into the time limit of a query.
- **Every ten minutes** one pod looks for rides that have ended and have no payment, because their news was lost (`MissedTrips`): they are charged, and the alert `TripNewsMissed` says that something was lost.
- **No real money moves.** A real provider needs a registered business, so there is a simulator that behaves like one, and badly on request: late, twice, wrong amount, lost answer, no webhook, a change of mind. In production the app refuses to start with it. For the same reason there are no payouts to drivers and no saved cards. The percentages are examples, not tax advice.
- **Not in any log:** names, amounts per person, signatures and keys.
- **Tested under load:** 2,000 trips at once, every event three times and every webhook three times, in random order: 2,000 charges, 4,000 ledger transactions, sum zero.

## History, receipts, earnings (`com.uber.common.db.ReadReplica`)

`GET /api/v1/me/trips?limit=20&after=…` lists a rider's or driver's trips, newest first. The answer holds `next` for the following page: a position, not a page number, so a trip that is added meanwhile neither repeats nor hides one.

- **Read from the replica,** so that somebody who scrolls through three years does not slow down a booking.
- **Everybody sees their own latest change.** The replica is a few milliseconds behind. Whoever changes something leaves a note with the time in Redis; a read goes to the replica only if that has everything up to then. Each pod finds this out every second, by asking the main database how far its log is and the replica how far it has read. (The usual "time of the last change on the replica" cannot tell a broken replica from a quiet night.) A replica that has read less than a moment ago is not trusted until it has caught up: after a crash it can open before the point it had reached.
- **Without the replica, or if it is over 5 s behind,** the main database answers, at most 5 such reads at a time per pod; the rest get 503 `HISTORY_BUSY`. Otherwise the failure of a copy that protects bookings would bring the bookings down. Tested live: with the replica stopped, history took 0.8 s at most, and about half a minute after its start it was in use again.
- **The replica's login** may copy the database and nothing else, from inside the Docker network only.

## Finding a driver (`com.uber.dispatch`)

- **1. Who is near:** one Lua script reads the hexagons around the pickup in Redis, in rings of about 1.5, 2.5 and 4 km, wider only if too few are found. It keeps drivers who sent a position in the last 30 s, have the right kind of car, no rider and no open offer.
- **2. Who is really free:** Postgres is asked about the nearest, because Redis only holds copies.
- **3. Who is there first:** OSRM gives the driving time of the ten nearest in one request. The nearest in a straight line can be on the wrong side of a railway. Without OSRM the estimate for [routes](#routes-comuberrouting-osrm) decides.
- **4. One driver is asked,** for 15 s. An answer may come 2 s later, for a tap in the last moment. Declined, no answer, no connection: the next one. The same driver is not asked twice for one trip. Nobody near: again every 3 s, and after 3 minutes the trip ends with `NO_DRIVER_FOUND`.
- **Two guards against double booking.** A lock in Redis (`driver:lock:{BLR}:<driver id>`, only its owner can remove it) keeps two searches from asking one driver at the same moment. But a lock can run out or be lost with Redis. So the unique columns of `active_trips` decide: there is no way to save a second trip or a second open offer for a driver. The test lets 300 riders book at once around 40 drivers while Redis loses its memory four times.
- **After an outage no rush:** everything that waited is due at once. A pod starts with 4 searches at the same time, does more while they go well (up to 50) and halves the number when one fails (`Pace`). Before that, a restart under load ended in a circle: 50 searches together were too much for a cold Java, all timed out, the circuit breaker opened, and five seconds later the same 50 came again; riders waited two minutes. Found by the drills of `make chaos`.
- **The table is the to-do list.** `next_step_at` says when somebody has to look at a trip. A pod that takes one moves that time 10 s ahead (`FOR UPDATE SKIP LOCKED`, so several pods share the work); if the pod dies, the trip is due again by itself.
- **No connection to the database is held** while Redis, the map or a phone is asked.
- **Measured** as above: the driver's phone shows the offer 24 ms after the booking (median), 0.5 s (p99).

## Events (`com.uber.common.outbox`, `com.uber.common.kafka`)

Every change of a trip is an event in the Kafka topic `trip.events`. The news for the phones, the payments and the search for [signs of fraud](#safety-comubersafety) read it.

```
key 01a2b30e-…   {"type":"DriverAssigned","event_id":"…","trip_id":"01a2b30e-…","version":1,"status":"DRIVER_ASSIGNED","at_ms":1798300410578,
                  "city_id":"BLR","rider_id":"…","driver_id":"…"}
```

- **Never lost, never invented.** The event is a row in `outbox_events`, written in the same transaction as the change. Afterwards `OutboxRelay` sends it to Kafka and marks it. If the change is rolled back, there is no event; if a pod dies after sending and before marking, the event is sent again.
- **In order for each trip.** One pod sends at a time (a lease of 15 s), and of each trip only the oldest waiting event. An event that cannot be sent holds up its own trip and no other.
- **Kafka keeps them in its volume** (`KAFKA_LOG_DIRS`), so an update of Kafka loses nothing. From the first day until the last one it did not: the image's own place is `/tmp`, inside the container, and the volume beside it was empty. Killing Kafka did not show that, because a killed container comes back with its files. Giving it a new one during rides did: the topics were gone, and rides that had just ended were never paid. `make chaos` does that now, and `make check` looks into the volume.
- **After an outage of Kafka** both sides are back within seconds: every connection tries once a second, and a Kafka that crashed waits 3 s and not 9 until its old self counts as gone.
- **A Kafka that has lost its disk** needs one command: `make events-resend SINCE="…"` makes its topics again and sends every event since then once more; the database keeps them for 7 days. `make chaos` tries it while people ride. The first time, all events were back and still nobody paid. An empty Kafka first says "you may not read this", because nobody has told it yet who may, and every listener took that as final until the app was restarted. Now `ListenerStarter` looks every 5 s and replaces those that have ended. Letting the old ones try again looked simpler and was worse: after such an answer Kafka's own client never waits again ([KAFKA-20253](https://issues.apache.org/jira/browse/KAFKA-20253)), and two of them kept both CPUs of a small machine so busy that no request was answered. For the same reason each consumer has a real thread of its own and not a virtual one (`ListenerThreads`): whatever a library does there, the requests go on. The gateway had the same problem in another form: its library never takes a new topic for the old one, even with the same name, until it is told to forget the old one.
- **Repeated is normal.** Whoever reads must ignore an `event_id`, or a `version` of a trip, it has already seen.
- **No names, places or PINs** are in the events, only IDs, status, price and reason.
- **A record nobody can process does not stop the others.** It is tried again after 1, 2 and 4 s and then moved to `trip.events.DLT`, an unreadable one at once; the alert `DeadLetters` mails. Once the cause is fixed, `make dlt-replay TOPIC=trip.events` sends them back, and only to the reader that had failed: the header `only-for` names it, and the others skip the record. (Without that, each replay of a record that still fails for one reader would come back once for every reader.) During an outage of Postgres or Redis the reader waits instead: then no record works, and moving them all would only make a second queue.
- **Tested** by killing the relay again and again under load: every committed event arrives, in order.

| Stopped or killed during rides | What happens |
|---|---|
| a core-platform pod (`kill -9`) | rides go on; news by socket pauses for about 13 s, the apps ask instead |
| a gateway pod | its phones connect to another one; nothing is lost |
| Redis (restart) | about 10 s with few new offers, then as before |
| Kafka | rides go on, news only by asking; all events are sent when it is back |
| Postgres (restart) | nothing can be booked or changed until it is back (503), then everything goes on where it was |
| OSRM | drivers are chosen by estimated driving time |

In that drill, one after the other within three minutes, 40 riders and 30 drivers finished 815 rides. Afterwards no driver and no rider had been on two trips at once, no driver was left busy without a trip, and Kafka held all 4,195 events, in order.

## Safety (`com.uber.safety`)

Every position of a car with a passenger is looked at (Kafka topic `driver.location`, `RideWatch` and `RideMonitor`). When something is not as it should be, the rider's phone asks "Is everything all right?". If the rider does not say yes, a person looks.

| Noticed | When exactly | Rider has |
|---|---|---|
| Possible crash | an impact of 4 g while driving, felt by the driver's phone, and then the car stands for 45 s or the phone falls silent for 60 s | 30 s |
| Left the way | a minute away from the line on the map, and from where the car is now the way is much longer than before, and a minute later longer still | 2 min |
| Long stop | 5 minutes within 60 m, but not near the destination | 2 min |
| Driver's phone silent | nothing for 5 minutes during the ride | 2 min |

- **No alarm at first sight.** A red light, a traffic jam, a better way than the map's, a phone that falls down, a position that is wrong by a whole street: none of them is an emergency, and an alarm that cries wolf is switched off by the people who get it. Where a car stands is the average of several positions, and it has moved when three in a row say so.
- **The definition of done was a playback:** 480 normal rides (red lights, jams, detours, bad GPS, dropped phones) and 360 dangerous ones through the same code as live positions. No normal one was asked about, all dangerous ones were found. The first version missed or was late for 24 of 60 long stops, because one wrong position started the five minutes again; the playback showed it.
- **Answers:** `POST /api/v1/trips/{id}/ride-check` with `OK` or `HELP`. The button for help works at any time and for both sides, also right after a case was closed, and when the other side has called before: then both are in the case, and the people who look get a second mail. While a case about somebody is open, they cannot delete their account (409 `CASE_OPEN`). After "all is well" the same question is not asked again for 15 minutes.
- **For the people who look:** a mail without names (`SAFETY_OPS_MAIL`), an event in `safety.alerts`, the alert `UrgentCaseWaits` when nobody comes within 2 minutes. `GET /api/v1/admin/safety/cases` lists the waiting ones, urgent first. Names and numbers are a request of their own (`POST …/contacts`), and that is written to the audit log.
- **Signs of fraud** in finished trips (`TripSignals`): the same two people four times a day, a trip that did not move, one that ended far from its destination, one faster than a car. Honest people do all of this too, so each opens a case for a person and **nobody is blocked by a program**.
- **Works without its neighbours:** without OSRM only "left the way" is not checked. A pod that takes over the cars of another reads the last ten minutes of their positions again, so a stop that began before is not forgotten. If Kafka was away, nobody is asked because of our silence: Redis knows whether the phone has said something since.
- **Measured:** 2,000 rides at once with 300,000 positions, 40 of them in trouble: all 40 found, nobody else asked, although OSRM could not keep up. One pod read 7,600 positions a second, as many as 30,000 cars with a passenger send.
- **It forgets.** Positions stay in Kafka for 2 hours, and the place of a closed case is deleted after 90 days.

### Calls without real numbers (`com.uber.call`)

`POST /api/v1/trips/{id}/call` gives rider and driver a number to reach each other that shows neither real one, from the moment a driver has accepted until the ride is over. Services that connect such calls cost money, so a stand-in answers here. Its numbers begin with +91 0, which no phone in India has, and the app refuses to start with it unless development integrations are allowed.

## Tracing (`com.uber.common.tracing`, `internal/tracing`)

One ride is one trace in Jaeger (http://localhost:16686), from the tap to the payment, through Envoy, Java, gRPC, Go and Kafka:

```
      0 ms   33 ms  envoy-edge        POST booking
      5 ms   27 ms    core-platform     http post /api/v1/trips
     35 ms   91 ms      core-platform     look for a driver
     99 ms   27 ms        core-platform     dispatch.v1.LocationGatewayService/PushRideOffer
    121 ms    1 ms          location-gateway  PushRideOffer
    144 ms    4 ms      core-platform     trip DRIVER_ASSIGNED          the driver has said yes (link to that tap)
    193 ms   21 ms        core-platform     trip-push reads trip.events   from Kafka, and on to the rider's phone
    588 ms    4 ms      core-platform     trip COMPLETED
    664 ms   88 ms        core-platform     payments reads trip.events
   1531 ms   83 ms          core-platform     payment provider submit
   1984 ms   12 ms          core-platform     payment charge succeeded
```

A real one, shortened: it has 64 steps, and the driver was a program that answers at once.

- **How it holds together over minutes:** the booking saves its place in the trace (`traceparent`) with the trip. Each later step, each event in the outbox, each Kafka record and each order to the payment provider continues there, whichever pod does it. A tap of the driver has a trace of its own, with a link to it.
- **One place decides.** Envoy begins every trace and says whether it is recorded (`sampling_percentage` in `envoy.yaml`: all of them here, a few percent in production). Everything behind it follows. Trace headers an app sends are thrown away: otherwise it could switch recording on for a flood, or put strangers' requests into one trace.
- **No personal data:** a span holds the kind of step, its result, its times and the ID of the trip. No user IDs, names, numbers, places, PINs, addresses or URLs. Envoy and the libraries would write some of them by themselves; what they add is overwritten or cut, and tests look for it.
- **Logs and traces belong together:** the lines of both services have the same `trace_id`, and Envoy's span has the `request_id`.
- **Nothing waits for Jaeger.** If it is away, spans are lost and nothing else.

## Service goals

What people can count on, measured over 30 days. The rest is the error budget.

| Way through the app | Goal | Bad is |
|---|---|---|
| Login, sign-up, codes | 99.5 % | an error on our side, counted at Envoy, so also when nobody is there to answer |
| Booking | 99.5 % | an error on our side, or an answer after more than 1 s |
| Dispatch | 99 % | nobody looked for a driver within 1 s after it was due |
| Live position | 99.5 % | a position that was not taken or not passed on; a socket we could not open |
| Payment | 99 % | not decided (paid or declined) within a minute |

- **Alerts on how fast the budget is used up,** not on single errors: 2 % of it in an hour, or 5 % in six, wakes somebody (`ServiceGoalBurnsFast`); 10 % in three days is a mail without hurry (`ServiceGoalBurnsSlowly`). Each looks at a long and a short window together, so it ends soon after the trouble does, and at least 10 failures are needed, so that one failed test call at night is not "100 % of all bookings".
- Dashboard 11 shows how much of each budget the last 7 days have used (Prometheus keeps no more here).

## Drivers (`com.uber.driver`, `com.uber.admin`)

```
sign-up ─► PENDING ─► UNDER_REVIEW ─► APPROVED ─► online / offline
              ▲            │             │  ▲
   corrected  │            ▼     suspend ▼  │ reinstate
              └──────── REJECTED      SUSPENDED
```

| Who | Request | |
|---|---|---|
| anyone | `POST /api/v1/auth/register/driver` | as for riders, plus vehicle and licence number |
| driver | `GET /api/v1/driver` | own profile, with the reason of a refusal |
| driver | `PUT /api/v1/driver/application` | corrects an application that waits or was refused |
| driver | `PUT /api/v1/driver/availability` | `{"online": true}`: start or end of the shift |
| admin | `GET /api/v1/admin/drivers?city=BLR&status=PENDING` | the review queue, oldest first, page by page |
| admin | `GET /api/v1/admin/drivers/{id}` | one driver and every decision about them |
| admin | `POST /api/v1/admin/drivers/{id}/decisions` | `START_REVIEW`, `APPROVE`, `REJECT`, `SUSPEND`, `REINSTATE` |

- **Drivers act on themselves only:** no driver request contains a driver ID; it comes from the token.
- **The licence number is stored as an HMAC only.** To approve, the admin types the number from the document they looked at; it must match. Uploading the document itself is not built: it arrives outside this system.
- **A new car or a renewed licence:** an approved driver who is offline sends the application again and waits for a review like the first time. The plate is what a rider checks before getting in.
- **Decisions carry the `version` the admin saw.** If somebody else decided first, the answer is 409 `DRIVER_CHANGED`, not a silent overwrite. A driver with a rider in the car cannot be suspended (409 `DRIVER_ON_TRIP`).
- **Who is on duty** is decided in Postgres. Redis holds a copy for the gateway and the search for drivers: `driver:online:{BLR}:<driver id>` = vehicle tier while free, `BUSY` with a rider, valid 5 minutes, renewed every minute by one pod at a time, and within 2 s after Redis has lost its memory. After every change the copy is written and compared with Postgres again, so "online" and "suspended" at the same moment end with the suspension, whichever arrives last.
- **Without that key a position is not used:** the gateway answers `NOT_ONLINE`, and the driver is in no hexagon. Going offline and a suspension take the driver off the map before the request is answered, and an open offer goes to the next driver at once.
- **A silent phone ends the shift:** a free driver whose phone has sent no position for 15 minutes goes offline (`SilentDrivers`). When the phone is back, the gateway answers `NOT_ONLINE` and the app goes online again. Nobody is sent home while Redis has been up for less than those 15 minutes, or when more than ten drivers and over 30% of all free ones are silent at once: then the fault is ours.
- **A suspended driver is logged out at once,** tokens and socket included. After logging in again, the app shows the reason (`GET /api/v1/driver`); nothing else works.
- **Admins** are created only by a command on the server (`make admin-create`), never by a request, and log in with a [second factor](#accounts-and-tokens-comuberauth). Every admin request also looks the account up in the database, so a disabled admin is out at once, not when the token expires. Every decision is a row in `admin_audit_log`, written in the same transaction.
- **Blocking a user** (`POST /api/v1/admin/users/search` by phone number, then `/{id}/block` and `/unblock`, each with a reason): riders and other admins. Not in the middle of a trip, not yourself, and drivers are suspended instead.

## location-gateway (Go 1.27)

`services/location-gateway`, module `github.com/yashkr2005/uber-platform/services/location-gateway`. Holds the apps' WebSockets: drivers stream their GPS position up, and ride offers, trip updates and the driver's live position come down. Seven libraries besides Go's own: `golang-jwt/jwt` v5 (token checks), `gobwas/ws` (WebSocket frames), `redis/go-redis` v9 (socket registry, driver locations), `twmb/franz-go` (Kafka, pure Go), `uber/h3-go` v4 (hexagons; pure Go since 4.6, so no C compiler is needed), `google.golang.org/grpc` (calls from core-platform) and `prometheus/client_golang` (metrics); tests also use `alicebob/miniredis` and franz-go's `kfake`, a Redis and a Kafka that run inside the test.

- **Config** (`internal/config`) comes from environment variables only: `WS_PORT` (8090), `ADMIN_PORT` (8091), `LOG_LEVEL`, `POD_NAME`, `DRAIN_DELAY` (5 s), `SHUTDOWN_TIMEOUT` (30 s), `JWKS_URL` (core-platform's public keys), `JWT_ISSUER` (`uber-platform`), `JWT_AUDIENCE` (`uber-apps`), `WS_MAX_CONNECTIONS` (20,000 per pod; 4,000 in the production profile, whose container has 256 MB), `WS_RECONNECTS_PER_SECOND` (1,000: how fast a stopping pod sends its apps to other pods), `REDIS_ADDR` (`redis:6379`), `KAFKA_BROKERS` (`kafka:29092`, comma-separated), `GRPC_PORT` (9090), `GATEWAY_GRPC_TOKEN` (required, at least 32 characters: what core-platform must present), `GRPC_ADVERTISE_ADDR` (where other services reach this pod, written into the socket registry; in Kubernetes `$(POD_IP):9090`), `WS_REGISTRY_TTL` (60 s, from 3 s to 10 min). Every value is checked at startup, also whether a full pod can be emptied within `SHUTDOWN_TIMEOUT` and whether so many sockets fit into the container's memory (52 KB each and 48 MB for the gateway itself), and all mistakes are reported together; a bad value exits with code 2 and a JSON `config_invalid` line instead of silently using a default.
- **Logs** (`internal/logging`) are JSON lines in the same shape as core-platform's (Elastic Common Schema, nested: `log.level`, `service.name`, `service.node.name`, `error.message`), so one query covers both services. Secrets are kept out in two layers: the types `Secret`, `PhoneNumber` and `RidePIN` print as `[REDACTED…]` everywhere (slog, JSON, `fmt`), with `.Reveal()` as the only way to the value; and every string, error and struct written is scanned for JWTs, `Bearer` credentials, `token=` query parameters and phone numbers as a last line of defence.
- **Requests** (`internal/httpx`): the `X-Request-Id` from Envoy is kept if it follows the shared rule, otherwise replaced by a random UUID, and returned. One `http_request_completed` line per request (method, path without the query string, status, `duration_ms`). A panic becomes a detail-free 500 `INTERNAL_ERROR` with the stack trace in the log. Errors use core-platform's `application/problem+json` format. The response wrapper keeps `Hijack`, which the WebSocket upgrade needs.
- **Three ports**: the public port (8090) only serves the apps through Envoy; `/healthz` (liveness, never checks other services), `/readyz` and `/metrics` are on the admin port (8091), and core-platform's gRPC calls come in on 9090. Envoy never routes to the last two. The public server cuts off slow clients (5 s for headers, 10 s per request), caps headers at 32 KB, and keeps idle connections 75 s, longer than Envoy's 60 s, so Envoy always closes first.
- **Metrics** (`internal/metrics`) at `/metrics` on the admin port, for Prometheus: open sockets and the cap, handshakes, messages and closed sockets by result, rate-limited frames, sockets closed because a slow phone stopped reading (`BUFFER_FULL`), registry errors, how long storing a location takes, positions sent to Kafka and how far Kafka is behind, positions passed on to riders, core-platform's calls by method and result, whether signing keys are loaded, plus Go's and the process's own. Labels come from fixed lists only (an app's own close code counts as `other`), so no client can create new time series and no user ID ever becomes one; every counter starts at 0, so the first failure is already visible to an alert.
- **Shutdown** on SIGTERM: `/readyz` turns 503 at once, the pod keeps serving for `DRAIN_DELAY` while load balancers notice, then stops accepting and gives requests in flight up to `SHUTDOWN_TIMEOUT` before cutting them off. Meanwhile the apps move to other pods one after the other (see [A pod stops](#a-pod-stops)); new sockets get 503 `SHUTTING_DOWN`, and Envoy takes them to another pod. The gRPC port closes after the sockets, so core-platform hears `OFFLINE` for a user who just left instead of getting no answer. The admin port closes last, so the liveness probe passes until the end. Last of all, positions still waiting for Kafka get 3 s to leave. A second Ctrl+C stops at once.
- **Token check** (`internal/auth`): the gateway checks every access token itself, although Envoy already did: it must know who is on each socket (user ID and role come from the verified token, never from a header a client could fake), and a request that skips Envoy must not get in. Same rules as Envoy and core-platform: RS256 only (`none`, HS256 signed with the public key, RS512 and PS256 are refused), a known key ID, issuer, audience, expiry, a UUID user ID, a known role and a city code (it becomes part of Redis keys); tokens over 4 KB are refused unread. Keys come from `JWKS_URL` (only RSA signing keys of 2,048 to 8,192 bits are kept, the set may be at most 64 KB) and are refreshed every 5 minutes; a token signed with a new key triggers one refresh at once, so a key rotation works on first use. All fetches, including failed ones, are at least 30 s apart, so made-up key IDs cannot turn into a flood of requests to core-platform, and a check never waits for a fetch in progress. While a pod has no keys at all it asks every second, `/readyz` answers 503, and phones get 503 `DEPENDENCY_UNAVAILABLE` and not 401: nothing is wrong with their token, and an app that gets a 401 throws its login away. (Until Day 25 it asked only every 30 s and said 401. When core-platform was slow at the moment a gateway started, everybody was locked out for that long.)

### WebSockets (`internal/socket`, `GET /ws/connect`)

The app opens `wss://<host>/ws/connect` with `Authorization: Bearer <access token>`. Every refusal happens before the upgrade, as problem+json the app can act on: 405 `METHOD_NOT_ALLOWED`, 400 `TOKEN_IN_URL` (a `?token=` or `?access_token=` is refused, never used: URLs end up in logs), 401 `UNAUTHENTICATED`, 426 `WEBSOCKET_REQUIRED`, 503 `GATEWAY_FULL` above `WS_MAX_CONNECTIONS` and 503 `SHUTTING_DOWN` (both with `Retry-After: 1`, and Envoy sends the retry to a less busy pod), 503 `DEPENDENCY_UNAVAILABLE` while the pod has no keys to check tokens with. The 101 answer carries the `X-Request-Id`.

Messages are JSON text, one object per message; the gateway's answer repeats the app's `seq`:

```
app → gateway   {"type":"location","seq":7,"lat":12.9716,"lng":77.5946,"heading":90,"speed_mps":8.3,"accuracy_m":5}
gateway → app   {"type":"ack","seq":7}
gateway → app   {"type":"error","seq":7,"code":"INVALID_LOCATION","message":"lat must be between -90 and 90"}
gateway → app   {"type":"reconnect","in_ms":7300}
```

Only drivers send locations (a rider gets `FORBIDDEN`). A location must be a real place: latitude and longitude in range, not 0,0 (an unready GPS), heading 0–360, speed at most 90 m/s, accuracy at most 10 km; the gateway stamps the time it received it (phone clocks are not trusted). Other errors: `BAD_JSON`, `UNKNOWN_TYPE`, `RATE_LIMITED`, `IMPOSSIBLE_MOVE` (too far from the last position, see [Driver locations](#driver-locations-internallocation)), `NOT_ONLINE` (the shift has not started, or the driver was suspended: the app asks `PUT /api/v1/driver/availability` or shows the reason) and `UNAVAILABLE` (Redis did not confirm, send the next one). An `ack` means the position is stored. Positions and tokens never appear in the logs.

Rules on every socket, and the close code the app gets when it breaks one:

| Rule | Close code |
|---|---|
| The app closed the socket | its own code, echoed |
| Server restarting, 5 s after the app's turn to move | 1001: reconnect |
| Broken framing: unmasked frame, reserved bits, a control frame split or over 125 bytes, a continuation with no start, an invalid close code | 1002 |
| Binary message (only JSON text is spoken) | 1003 |
| Text that is not valid UTF-8 | 1007 |
| More than 5 frames at once, then 1 per second, for 10 frames in a row (the first one gets a `RATE_LIMITED` reply); more than 8 fragments in one message; the app stops reading and 16 messages pile up for it (reason `BUFFER_FULL`) | 1008 |
| A message over 4 KB, also when sent in small fragments | 1009 |
| A bug (panic) while handling this socket: only this socket closes | 1011 |
| The access token expired | 4001: reconnect with a fresh token (so a banned user stays out) |
| The same account opened a newer socket (another network, another phone) | 4002: do **not** reconnect automatically, or two phones would keep closing each other; tell the user the account is in use elsewhere |
| Every login of the user was ended: new password, "log out everywhere", suspension, block, deletion | 4003: log in again |
| 45 s without any frame from the app (the gateway pings every 15 s), or a frame that cannot be sent within 10 s | none: the connection is gone |

- **Split messages:** a message may arrive in up to 8 fragments; it is put back together with the 4 KB cap on the total, and pings between fragments are answered and count against the rate limit.
- **One writer per socket:** acks, pongs, pings and close frames are all written by one goroutine, from a queue of 16, each frame in one write, so frames never interleave and a slow phone never blocks the code that sends to it.
- **Clean close:** when the gateway closes because of the app's own frame, the app may still be sending. Closing the TCP connection over unread bytes makes the kernel reset it, and the app would see "connection reset" instead of the close code. So the gateway sends its close frame, stops sending (FIN), and drops what still arrives until the app hangs up, 2 s pass or 64 KB arrived.
- **Bytes sent with the handshake** (an app may send its first frame right behind the upgrade request) are kept, not lost when the connection is taken over from the HTTP server, and the HTTP server's 10 s timeouts do not apply to sockets.
- **One goroutine pair per socket, not an event loop (deliberate):** measured by `TestMemoryPerIdleSocket` with 2,000 sockets, an idle socket costs about 14 KB and exactly 2 goroutines. In the running system it is about 50 KB per phone, measured with 10,000 phones through Envoy, encryption to Envoy included. So 20,000 sockets need 1.1 GB. Before Day 25 the production profile gave the gateway 256 MB and let 20,000 in: at 5,000 Linux ended it, and with it every socket. Now the two numbers have to fit, or the gateway does not start; a full one says 503 `GATEWAY_FULL`, and the phone goes to another. Go already waits on all sockets with epoll (kqueue on macOS) inside its runtime; a goroutine blocked on a read is parked, not an OS thread. A hand-written epoll loop would save memory only at hundreds of thousands of sockets per pod, at the price of code that can never block and is much harder to get right. The gateway caps each pod instead and adds pods; Envoy sends each new socket to the less busy of two pods.

#### A pod stops

Closing every socket at once would make up to 20,000 apps reconnect in the same second, on pods that are busy with their own. So each app gets its own turn, 1,000 apps a second:

- `{"type":"reconnect","in_ms":7300}` means: in 7.3 s open a new socket, use this one until then. The old socket keeps working until the new one has replaced it, so no position, no ride offer and no car on the map is missed. The app closes the old one itself as soon as the new one is open. It is a duration, not a time of day: phone clocks are often wrong.
- Five seconds after its turn an app that did not move gets 1001 and reconnects then, spread out just the same.
- If the time left is too short for that speed, the turns come closer together. No socket is cut off without a word.
- **Measured:** one of two gateways with 3,000 sockets stopped, through the real Envoy: all 3,000 were back on the other pod within about 8 s, none refused, and every position sent on the way was acknowledged. Opening a new socket took 0.05 s (median); when everybody moved at once, 2.4 s. The 2,700 apps that knew the message always had a socket; 300 that did not were without one for at most 0.4 s.

**What an app must do when the connection is lost without a message** (tunnel, crashed pod): wait a random time between 0 and 1 s and try again; after each failure double the limit, up to 30 s. The randomness matters: without it all apps of a crashed pod come back in the same second, again and again. After `4001` get a new access token first; after `4002` do not reconnect. The same pauses are right for requests that the app makes by itself (go online, what is going on). Only while somebody has tapped and is waiting is the longest one 8 s. The 30 s matter: in a test with 10,000 phones, all of them asked again at least every 8 s, and a busy machine could not even refuse that many.

### Calls from core-platform (`internal/rpc`, gRPC on 9090)

core-platform decides, the gateway holds the phones. So core-platform looks up a user's pod in Redis (`ws:conn`) and calls it. The contract is [`dispatch.v1`](#grpc-contracts-apiproto); the caller is `GatewayClient`. A call may take 300 ms, the first one to a pod 1 s, because it has to connect. `make gateway-call` sends one by hand.

| Call | What the app gets | Answer |
|---|---|---|
| `PushRideOffer` | `{"type":"ride_offer","offer_id":…,"trip_id":…,"pickup":{"lat":…,"lng":…,"address":…},"drop":{…},"fare_minor_units":24500,"currency":"INR","pickup_eta_seconds":240,"expires_in_ms":14870}` | `DELIVERED` with the time, `OFFLINE`, `BUFFER_FULL` or `EXPIRED` |
| `PushTripEvent` | `{"type":"driver_assigned","event_id":…,"trip_id":…,…}`; also `driver_arrived`, `trip_started`, `trip_completed`, `trip_cancelled` (with the fee, if there is one), `payment_updated`, `ride_check` | the same, without `EXPIRED` |
| `SyncTripTracking` | the driver's position, see the next section | `acknowledged` |

- **Every call needs the shared token** (`authorization: Bearer …`, `GATEWAY_GRPC_TOKEN`), and the gateway does not start without one. Otherwise anything on the internal network could show drivers false offers or follow a driver around. The connection is encrypted, and both sides show their certificate (mTLS).
- **A driver never sees a dead offer.** `DELIVERED` means the offer was written to the socket, not that it waits in a queue. If `expires_at` or the caller's deadline comes first, for example behind a slow connection, the waiting offer is dropped: by then the next driver has it. An offer without `expires_at` is refused.
- **Repeated calls are safe:** a socket shows the same `offer_id` once, and the app can ignore a repeated `event_id`.
- **The countdown is a duration** (`expires_in_ms`), not a time of day: phone clocks are often wrong.
- **The ride PIN never goes to the driver.** It proves that the right rider is in the car, so a `driver_assigned` event addressed to that trip's driver is refused.
- **A bug costs one call, not the pod:** gRPC would let a panic end the process and with it up to 20,000 sockets; here it becomes `INTERNAL` and a stack trace in the log.
- **Logs** name the trip, the user and the result of every call, never an address, a name or the PIN.

### The driver's live position for the rider (`internal/tracking`)

From "driver assigned" until the end of the trip, the rider's app gets the driver's accepted positions, usually within 0.1 s:

```
gateway → app   {"type":"driver_location","trip_id":"01a26b92-…","lat":12.9716,"lng":77.5946,"heading":90,"seen_ms":1798254935994}
```

| Redis key | Content | Expires |
|---|---|---|
| `trip:live:{<driver id>}` | `<trip id> <rider id>`: who sees this driver now | when the trip is stopped; else 6 h after the last start |
| `trip:ended:{<driver id>}:<trip id>` | this trip was stopped | after 6 h |

- **After the trip the rider sees nothing, on every pod.** Who may see a driver is in Redis, not in a pod's memory, and is looked up for every position. A list per pod would leak: a driver changes pods during a trip, the stop reaches only the new pod, and the old one shows the driver to the last rider again as soon as the driver is back on it.
- **A stop is final.** core-platform repeats calls that got no answer, so a start can arrive after the stop; it is refused (`acknowledged: false`). A late stop of an old trip does not touch the next one. A stop that Redis did not save fails with `UNAVAILABLE` and must be repeated.
- **Any pod takes the call,** whoever holds the two sockets.
- **While Redis is down nobody sees a position.** After a Redis restart (it keeps nothing on disk) core-platform sends the start again within seconds.
- **Between pods:** each pod listens on one Redis channel, `ws:pod:<pod address>`, not on one per rider. The rider's `ws:conn` entry says which.
- **A driver never waits for a rider.** Positions are collected for 50 ms and passed on together. While Redis or a rider's phone is slow, a newer position replaces the older one, so nothing piles up, and trip updates always find room in the socket's queue.
- **The rider gets the place and the direction,** not the speed or the GPS accuracy. After a driver changed pods two positions can arrive in the wrong order: the app ignores one with an older `seen_ms`.
- **Measured** on this Mac with 5,000 positions/s, a full pod: with every driver on a trip and every rider on another pod, all 40,000 positions arrived, after 33 ms (median) and 64 ms (p99), for 9 µs of Redis time each; drivers without a trip cost 3 µs.

### Driver locations (`internal/location`)

"Which drivers are near this rider?" must not mean measuring the distance to every driver in the city. The map is divided into hexagons ([H3](https://h3geo.org), resolution 8: about 0.74 km², 0.5 km per edge), and Redis keeps a list of the drivers in each. A search then reads the rider's hexagon and its six neighbours.

| Redis key | Content | Expires |
|---|---|---|
| `driver:loc:{BLR}:<driver id>` | hash: `lat`, `lng`, `h3`, `seen_ms` and, when the phone knows them, `heading`, `speed_mps`, `accuracy_m` | 30 s after the last ping |
| `h3:drivers:{BLR}:<cell>` | sorted set of the drivers in one hexagon; score = when the entry expires (unix ms) | 30 s after the last ping in it |
| `driver:last:{BLR}:<driver id>` | last accepted position, for the speed check | 15 min after it |
| `driver:online:{BLR}:<driver id>` | vehicle tier, or `BUSY` with a rider; written by core-platform while the driver is on duty (see [Drivers](#drivers-comuberdriver-comuberadmin)); the gateway only looks whether it exists | 5 min, renewed every minute |

- **How to read it:** `ZRANGEBYSCORE h3:drivers:{BLR}:<cell> (<now in ms> +inf`. A driver whose phone died stays in the set until the next ping in that hexagon sweeps it out, so readers must ask for entries that have not expired. Read the seven hexagons in one `MULTI` or script; otherwise a driver who crosses a border between two reads is missed or found twice.
- **One Lua script per ping** checks that the driver is on duty (else `NOT_ONLINE`) and the speed, removes the driver from the old hexagon, adds them to the new one and stores the position. Redis runs a script without interruption, so at no moment is a driver in two hexagons or in none.
- **Speed check:** a driver may have moved as far as 200 km/h allows since the last accepted position, plus up to 500 m left over from earlier pings. The 500 m cover GPS jumps between tall buildings, and pings held back in a tunnel that arrive together. Waiting saves up nothing beyond them. Anything farther gets `IMPOSSIBLE_MOVE` and changes nothing in Redis; the socket stays open.
- **It cannot be reset by reconnecting:** the last position is in Redis, not in the socket's memory, so a new socket, another pod or two sockets at once are checked against the same one. All times come from Redis' clock. The phone's time is not used: a cheat could set it so that any jump looks slow.
- **After 15 minutes** without an accepted position any place is accepted. Otherwise a phone whose first fix was wrong would be locked out for hours, and nobody could take a plane. So this check makes a fake jump cost 15 minutes without rides; it does not catch a fake route driven at a normal speed.
- **`{BLR}`** is the city, from the verified token. The braces make it the Redis Cluster hash tag: all keys of one city are on one shard, which a script requires. The price is that one city cannot be spread over several shards.
- **Measured** (one Redis on this Mac): 19 µs of Redis time per ping, about 36,000 pings/s, so one shard has room for roughly 140,000 drivers of one city pinging every 4 s; about 0.6 KB of Redis memory per driver. With 3,000 moving drivers on one gateway: ack after 0.6 ms (median), 4.4 ms (p99), none lost.
- **When Redis is down** the app gets `UNAVAILABLE` within 0.5 s and the socket stays open. The gateway logs one line per 20 s, not one per driver, and `DriverLocationsNotStored` alerts after a minute.

### Positions for other services (`internal/kafka`)

Redis only knows where a driver is now. Surge pricing and the safety service's route check need every position, so each accepted one (never a refused one) also goes to the Kafka topic `driver.location`. The key is the driver ID and the value is JSON with the field names of the Redis hash:

```
key 0193f4b2-…   {"driver_id":"0193f4b2-…","city_id":"BLR","h3":"8860145b49fffff","lat":12.9716,"lng":77.5946,"seen_ms":1798254935994,"heading":90,"speed_mps":12,"accuracy_m":5}
```

`heading`, `speed_mps` and `accuracy_m` are missing when the phone does not know them. `seen_ms` (Redis' clock) is also the record's Kafka timestamp. After an outage old positions arrive too, so consumers must go by `seen_ms`, not by when they read.

- **Kafka never delays a driver.** The position goes into a ring in memory and the driver's goroutine moves on; one goroutine sends from the ring every 250 ms. The gateway also starts, and is ready, without Kafka.
- **When the ring is full, the oldest position is lost.** It holds 131,072 positions (14 MB): 26 s for a pod full of drivers, longer for a quieter one. Positions wait in the ring, not in the client library, because the library would drop the newest or give up on them after a time limit.
- **In order and once per driver:** same key, so same partition; one batch in flight at a time; idempotent producing (`acks=all`), so a retry after a lost answer is not stored twice. This holds per pod: a driver who moves to another pod during a Kafka outage has positions waiting in both, and they can arrive mixed. Consumers must ignore a position older than the last one they used (`seen_ms`).
- **A crash loses what is in memory,** normally less than 250 ms of positions.
- **On shutdown** everything that waits is sent, for at most 3 s. What is lost is counted and logged.
- **Personal data:** a driver ID with positions is a movement profile, although it holds no name or phone number. The topic keeps it for 2 h. Kafka only deletes whole files, never the one it is writing to, and starts a new one after 7 days by default. `segment.ms` = 30 min makes 2 h mean at most about 2.5 h.
- **Measured** on this Mac: LZ4 makes the positions of a full pod 63% smaller (241 → 90 bytes; 48% with 60 drivers, whose batches are small); one gateway delivers about 118,000 positions/s to the local broker, 20 times what a full pod produces. With `uber-kafka` frozen for 18 s, every ping was acknowledged within 18 ms, and all positions arrived afterwards, once and in order.
- **Alerts:** `PositionsNotReachingKafka` when Kafka is more than 10 s behind, which comes before any loss, and `PositionsLostForKafka`.

### Socket registry (`internal/registry`, Redis)

Other services must know which pod holds a user's socket: core-platform asks that pod, over gRPC, to push a ride offer down it, and another pod passes a driver's position on to it. Each pod records its sockets in Redis:

```
ws:conn:{<user id>} = "<pod address> <connection id> <claimed at, unix ms>"     expires after WS_REGISTRY_TTL (60 s)
```

- **Written when a socket opens, deleted when it closes,** and renewed every third of the TTL (20 s), 500 entries per round trip. A pod that crashes leaves its entries for at most 60 s, so an entry is a hint: the pod it names confirms. Readers need only the first field. The braces make the user ID the Redis Cluster hash tag, so users spread over all shards.
- **Ended logins:** core-platform calls `EndSession(user, generation)` on the pod in the entry, which closes the socket with **4003** at once. The scripts for a claim and a renewal also compare the token's generation with `auth:gen:{<user id>}`, so a phone that connects at that very moment, or a call that got lost, is caught at the latest 20 s later.
- **One socket per account, newest wins.** A newer socket (the phone moved from Wi-Fi to mobile data, or a second phone) closes the older one with **4002**: at once on the same pod, at that pod's next renewal on another. "Newest" is the claim time in the entry, not whichever write reached Redis first. A first write lost in a Redis blip, a slow write arriving late, or an old entry written back after a Redis restart can never make an old socket close a live one. A claim and a renewal are the same Lua script (extend the entry if it is ours, write ours if it is missing or older, back off if it is newer), and a delete is compare-and-delete, so an old socket's cleanup never removes a newer entry. Claim times on one pod always increase; across pods this relies on NTP-synced clocks (standard on Kubernetes nodes), since a reconnect takes far longer than their drift.
- **Redis down never costs a socket.** Every Redis call is capped at 500 ms and never retried by the client (the next renewal is the retry), so a Redis that stops answering delays a new socket's first reply by half a second at most. Sockets keep working, and their entries are written back within 2 s after Redis answers again: each renewal leaves a marker (`ws:renewed:<pod address>`), and a pod that no longer finds it knows that Redis has forgotten everything. (Waiting for the next renewal left drivers without offers for up to 20 s.) The marker is written before the entries, so a restart in the middle of a renewal is noticed too. Failures are logged once per 20 s with a count of the others (`ws_registry_write_failed`, `ws_registry_renew_failed`, `ws_registry_delete_failed`, and go-redis's own messages as `redis_client_message`), not once per socket. The gateway starts, and is ready, without Redis.
- **A connection that is dead already is no outage.** After a crash of Redis every open connection of the pod is dead, and with encryption the client cannot see that before it uses one. It took one every 2 s, failed and threw it away, and once in a drill nobody found a driver for a minute, although Redis had been back after one second. So a call whose connection had been closed before it is made again at once with the next one. A call that ran out of time is not: that Redis may be slow, and would only get more to do.
- **Races are handled, not hoped away:** a socket that ends while a renewal is running does not get its entry written back, a socket replaced during a renewal is closed once, and a socket that closes right after its handshake leaves nothing behind (its entry is written before its loops start). Tests place each race exactly with hooks.
- **On SIGTERM** every socket deletes its entry before it counts as closed, and shutdown waits for that, so dispatch stops picking a pod that is going away. Its `ws_closed` lines are all written before `ws_shutdown_complete`.
- Tested on an in-memory Redis (miniredis) by `make gateway-test`, and on the stack's real Redis by `make gateway-it`.

## gRPC contracts (`api/proto`)

One `.proto` file is the single source for both languages. location-gateway serves it (see [Calls from core-platform](#calls-from-core-platform-internalrpc-grpc-on-9090)):

- **Go:** `make proto-gen` (Buf) writes `services/location-gateway/gen/`, which is committed: `go build` does not run code generators, and a contract change then shows up in code review.
- **Java:** Maven generates the classes on every build into `target/` (never committed), using the protoc and gRPC versions Spring Boot manages.

Rules for changing a contract (`make proto-lint` and `make proto-breaking` enforce most of them):

- Never renumber or reuse a field number; a removed field's number and name go into `reserved`. Old and new pods run side by side during a deploy, and the wire format only carries numbers.
- Adding a field is safe: an older reader keeps the fields it knows and passes the new one on untouched.
- Every enum starts with `…_UNSPECIFIED = 0`, so a value nobody set is never mistaken for a real one (such as `DELIVERED`).
- Money is `int64` minor units plus an ISO 4217 currency (`24500` + `"INR"` = ₹245.00), never a float. Times are `google.protobuf.Timestamp`.
- Trip event payloads are a typed `oneof`, not a JSON string: a misspelled field fails to compile instead of failing in production.
- A change that cannot be compatible goes into a new package (`dispatch.v2`) served next to `v1`.
- Callers always set a deadline, so a slow gateway cannot pile up waiting threads in core-platform.
- `ride_pin` is marked `[debug_redact = true]`. Protobuf's own printing (`toString()`, Go `%v`) still shows it, so these messages must never be logged whole.

Contract tests run the generated code over a real in-memory gRPC connection in both languages (`internal/contract` in Go with bufconn, `LocationGatewayContractTest` in Java with the in-process transport): fields arrive unchanged, nanosecond timestamps survive, an expired deadline stops the call and the server's work, unset enums read as `UNSPECIFIED`, unknown fields survive, and `ride_pin` keeps its marker.

## Envoy (edge proxy)

`infra/envoy/envoy.yaml`, Envoy 1.40. Backends are found by name on the Docker network (`core-platform`, `location-gateway`), as a Kubernetes Service name would be; until they run, Envoy answers 503.

- **Routing:** `/api/*` → core-platform :8080 (REST), `/ws/*` → location-gateway :8090 (WebSockets only there). Anything else, including `/actuator`, gets 404 from Envoy itself.
- **Access tokens at the edge:** every `/api/*` and `/ws/*` request except `/api/v1/auth/*` and `/api/v1/webhooks/*` (whose senders sign their messages) needs a valid access token. Envoy checks the RS256 signature against core-platform's public key (fetched from `/.well-known/jwks.json` at startup and every 5 minutes), the issuer, the audience and expiry, and answers 401 itself for a missing, forged, expired or unsigned token, so nothing reaches the app. The token is read from the `Authorization: Bearer` header only; one in the URL (`?access_token=`) is ignored, because URLs end up in logs, browser history and proxies. The token is still forwarded and core-platform checks it again. Envoy adds no identity headers (a client could fake those); the verified claims stay in Envoy's request metadata.
- **Only complete requests go on:** headers and body must be there within 10 s, and Envoy keeps them until the last byte (64 KB at most, except WebSockets). A phone in a tunnel sends slowly, an attacker does so on purpose; passed on at once, 64 such requests held all places for logins.
- **Memory:** a phone with an open socket costs Envoy about 97 KB, because it is encrypted on both sides. At 93% of its container's memory Envoy takes no new connections, and whoever is in stays in. Without that Linux would end it, and with it every connection.
- **HTTP/2 to core-platform:** a few connections carry all requests side by side. With HTTP/1.1 a request that took too long ended by closing its connection, and the next one had to open an encrypted one, just when the service was slow already. In the same load test 17 connections did for 9,611 requests.
- **Local rate limit (per Envoy pod, per client address):** a token bucket of 200 requests refilled with 100 per second turns floods away first. Over it: 429 with `Retry-After: 1`. Generous on purpose, because many phones share one carrier address.
- **Global rate limits (all Envoy pods, counters in Redis):** the `envoyproxy/ratelimit` service (`infra/ratelimit/config/uber-edge.yaml`) counts 60 requests a minute per **user** (the verified token's subject, so changing addresses does not help), 30 sign-up/login calls a minute per **client address**, 600 refreshes and logouts per address (thousands of phones stand behind one address of a mobile network, and each comes every 15 minutes), and 6,000 webhooks a minute per address (a provider sends those about all trips from a few addresses). Over it: 429 with `x-ratelimit-limit/-remaining/-reset`. The counters live in their own Redis (`redis-ratelimit`: 64 MB, evicts the counters closest to expiry when full, no persistence), so a flood of counters can never push sessions out of the main Redis, and a rate-limit restart loses only a minute of counts. If the service or its Redis is down or slower than 100 ms, Envoy lets requests through (fails open): a Redis blip must not stop rides, and the local limit still applies.
- **Priority load shedding:** logged-in calls use the HIGH circuit-breaker pool (192 in flight), sign-up and login the DEFAULT pool (64). A login flood fills only its own pool and gets 503 there, while riders and drivers who are already logged in keep theirs; HIGH is only reachable with a verified token.
- **Errors Envoy writes itself** (401, 403, 429) use the same `application/problem+json` format and `code` as core-platform (`UNAUTHENTICATED`, `FORBIDDEN`, `RATE_LIMITED`). An Envoy that has just started and has not reached core-platform yet cannot check any token; then it says 503 `DEPENDENCY_UNAVAILABLE`, because a 401 would end good logins.
- **ID checks:** `/api/v1/trips/{id}`, `/api/v1/drivers/{id}`, `/api/v1/users/{id}` and `/api/v1/driver/offers/{id}` must carry a UUID; anything else (`abc123`, `1' OR 1=1`) gets 400 `INVALID_ID_FORMAT` from Envoy and never costs a cache or database lookup. Done by route matching (RE2 regex, linear time), not a script.
- **Load balancing:** `STRICT_DNS` makes every pod behind the name a backend; "least request, power of two choices" sends each request (or new WebSocket) to the less busy of two random pods.
- **Circuit breaker:** at most 256 requests in flight to core-platform (HIGH 192 + DEFAULT 64, see priorities); the rest get an immediate 503 (`UO`) instead of queueing until the 20-connection DB pool and PgBouncer drown. As many may wait for a new connection, which takes some milliseconds to open since it is encrypted.
- **Outlier detection:** a pod that cannot be reached (5 refused, reset or timed-out connections in a row) is ejected for 30 s, never more than half the pods. A pod that *answers* with errors is not: when Redis or the database is down, every pod answers 503 at once, and ejecting them would take the whole service down for 30 s after the dependency recovers. Whether a pod can serve is its readiness probe's job.
- **Timeouts:** REST requests are cut off after 2.5 s (504, `UT`); core-platform waits for the database for 2 s, 2.4 s in the worst case, so it answers first. Envoy closes idle backend connections after 60 s, before Tomcat and the Go gateway (75 s each), so a request never races a closing connection. WebSockets get 5 s for the handshake and are closed after 65 s of silence, never because they are long.
- **Many new sockets at once are opened one after the other:** 256 at a time, with 3 s for each, and whoever is too many gets a quick 503 and comes back later. With 4,096 at a time and 1 s, a busy gateway finished hardly any of them ([ten thousand phones](#ten-thousand-phones-make-load-test-sockets10000)).
- **WebSocket handshakes are retried** up to twice on other pods when a gateway pod is gone, full or stopping (503), so a deploy is not visible to an app. Safe, because an attempt that did not become a socket did nothing. With one of three pods stopping and one gone, half of the handshakes failed before; now none.
- **Retries of API calls:** once, on a different pod, and only when the request certainly never reached the app (connection refused). Never after a timeout or 5xx, so a booking cannot run twice. A retry budget caps retries in flight at 20% of requests in flight (at least 3), so retries cannot multiply the load during an outage.
- **Untrusted clients:** every client is treated as external: its `x-envoy-*` headers (e.g. a longer timeout) are stripped and a faked `X-Forwarded-For` is ignored. Paths are cleaned before routing (`/api/../actuator` → 404), header names with underscores are refused, headers must arrive within 10 s, and open connections are capped at 60,000.
- **Request IDs:** the app's `X-Request-Id` is kept if it is 1–64 letters, digits or `. _ : -` (the same rule as core-platform), refused with 400 otherwise, and created as a UUID when missing. It is returned on every answer, so Envoy's and core-platform's log lines always share one `request_id`.
- **Traces begin here,** see [Tracing](#tracing-comubercommontracing-internaltracing). By default Envoy would decide from the request ID whether to record a request and write that decision into the ID; both are switched off, because the ID comes from the app.
- **Access log:** one JSON line per request with the same field names as core-platform, plus `upstream_cluster`, `upstream_host`, `upstream_attempts`, `response_flags` (`RL` rate limited, `UO` overflow, `UT` timeout, `UH` no healthy backend, `NR` no route) and `edge_rejected` (which edge rule refused the request). Never the query string, headers or body.

`make edge-verify` (`scripts/edge/`) runs this exact file in a real Envoy, with three stub pods behind it (they can be slow, fail on purpose, refuse connections, and serve a test JWKS), the rate limit service with its own Redis, Jaeger, and two client addresses in front, and checks every rule above: forged trace headers; what a span may hold; tokens that are missing, forged, expired, for another audience or issuer, or unsigned; the per-user and per-address global limits; 300 simultaneous requests against the circuit breaker; a login flood that must not slow logged-in calls; fail-open with the rate limit service and Jaeger stopped; retries while a pod refuses connections, and that pod being ejected; a pod answering 500 that keeps its share; a token in the URL being refused; and a WebSocket kept silent for 20 s. `make check` also confirms the running Envoy is healthy and has these rules loaded.

## Backups (`infra/postgres/backup.sh`, `make backup`)

- **Every change is saved as it happens:** the service `postgres-backup` receives the database's change log like a second replica does, and confirms it. If the disk of the database breaks, the last moment is lost and not the last day.
- **Once a day a copy of everything,** and each copy is proven: it is restored into an empty database, brought up to the newest change, and the ledger is added up there. Only then it counts, and only then older ones are deleted. Seven are kept. A backup nobody has ever restored is only a hope.
- **Back to any second:** `make restore AT="2026-12-27 18:30"` gives the database back as it was then; without a time, as it was at the last change. The database it replaces is kept for 30 days. Everybody has to log in again afterwards: the database no longer knows whose logins were ended after that second. Tried on the running system: rides, payments and ratings deleted by hand came back row for row in 87 s, and after a crash with all files of the database gone nothing was missing after 93 s.
- **`make backup-test`** compares every row of every table of a restored copy with the running database, then damages copies on purpose: one changed byte, a byte that was already wrong before it was compressed, a missing file of changes, a copy that broke off. All of it must be noticed. It runs on every push.
- **Alerts:** no copy for 26 hours, a copy that could not be proven, the stream of changes stopped.
- **Its own login** (`uber_backup`) may copy the database and nothing else, only over an encrypted connection. Phone numbers and mail addresses in a copy are encrypted, and the key is not in it.
- **A disk that fills up** would stop the database, its copy, the backups and Kafka together. `DiskFillsUp` warns at 15 %, or three days before the end, `DiskNearlyFull` at 5 %.
- **Not covered:** the backups are on the same disk as the database. On a server the volume has to be copied to another place; that needs a second machine or paid storage.

## Database tests

`scripts/db/verify-migrations.sh` applies every migration into a temporary schema, runs the SQL tests in `services/core-platform/src/test/resources/db/verify/`, then rolls everything back. The tests check behavior, not just that the SQL parses:

- invalid rows are rejected (bad phone hash, rider used as driver, unbalanced ledger, …)
- query plans use the intended indexes (partition pruning, no extra sort, index-only scans)

## Checks on every push (`.github/workflows`)

GitHub runs these for every push to `main` and every pull request; the two scans also run once a week, because new holes are found in old code. Every step is a `make` command or `mvnw verify`, so all of it runs on your machine too.

| Job | What it proves |
|---|---|
| core-platform | unit and integration tests with real Postgres, PgBouncer, Redis, Kafka and OSRM in containers |
| location-gateway | format, `go vet`, tests with the race detector, tests against the real Redis and Kafka |
| Images, production profile, attacks | both images are built; production refuses to start with stand-ins; with them it starts and passes `make check`, `make audit` (with a whole ride in it), `make backup-test` and `make attacks`; the images have no known holes with a fix |
| Envoy, alerts, database, contracts | edge tests, alert rules, migrations and their guardrails, generated code is up to date, pods of the last version understand the new contracts; every link in the documents leads somewhere, and the scripts have no unknown names |
| Secrets | Gitleaks over all files and all commits |
| Known vulnerabilities | `govulncheck` for the gateway, [Grype](https://github.com/anchore/grype) for core-platform's libraries (fails on High and Critical) and all images (fails on Critical) |
| Publish the tested images | only on `main`, and only when all other jobs passed: exactly the images that were tested go to ghcr.io, under the commit's name. `make prod-up IMAGES=ghcr.io/yashkr2005/uber-platform VERSION=<commit>` starts them; an older commit is the way back |

**Drills** (`drills.yml`) take too long for every push, so they run every Monday and by hand: load, 10,000 open sockets, attacks, 15 outages, backups. The 16th, the road map, needs a map that GitHub does not have, so it runs with `make chaos` on a computer that does. What they found is in [Load, attacks, outages](#load-attacks-outages).

- **Only findings with a fix fail:** for the others there is nothing to do. Exceptions need a reason and are in `.grype.yaml`, tied to the exact version of a package, so the next version is looked at again.
- **Nobody else's code changes unnoticed:** every image, action and scanner is pinned to a checksum, and the scan fails if one is not. A tag can be moved to other code by whoever takes over the project; that has [happened to another scanner](https://github.com/aquasecurity/trivy/security/advisories/GHSA-69fq-xp46-6x23).
- **No secret is stored on GitHub.** Each job makes random ones with `make env`, and the token GitHub gives it can only read the code.
- **The same order everywhere:** the integration tests share one database, one Redis and one Kafka, so they run in alphabetical order here and on GitHub. `./mvnw verify -Dfailsafe.runOrder=reversealphabetical` finds a test that only passes because of the one before it.
- **Both languages speak of the same thing:** `api/testdata/` holds one position record and a list of points with their hexagons. The Go tests prove that the gateway writes exactly that, the Java tests that core-platform reads it.

## Load, attacks, outages

Four drills, each against the finished images in the production profile: everything encrypted, all limits on. They run on GitHub's machines (`.github/workflows/drills.yml`), because the laptop this was written on slows down when it is hot. Where nothing else is said, that is one CPU core shown as two threads and 8 GB of memory, with the load generator on the same machine. Public repositories get [twice as much](#twice-the-machine), and since 28 December 2026 this is one. GitHub has several kinds of processors, some half as fast again as others, so each result names its own. That is less than one small server, so the numbers show what one copy of each service does and where it ends. They do not show that anybody served a city.

Each drill uses a database of its own, and the payment simulator an order book of its own (`tests/testbed.py`). It ends with **the books**: eleven questions to the database, to Kafka and to the simulator, among them whether a trip has two drivers, whether a driver is on two trips, whether a payment is missing or was made twice, whether the ledger adds up, and whether every event arrived. A fast answer is worth nothing if it was the wrong one.

### How fast (`make load-test`)

Phones written in Go (`tests/load`) log in, hold a socket, send positions, get prices, book, drive and pay, all through Envoy. Bookings come at a fixed rate, whether the platform keeps up or not. Before anything is measured they ride for ten minutes with more and more bookings: a Java program that has just started spends almost half of its CPU time on compiling itself, about 150 s of it in all, and a server is not restarted before each customer.

Ten bookings a second for 45 s, 10.0 begun and 9.8 finished a second, and none of 2,739 requests refused (AMD EPYC 9V74):

| Milliseconds | Half within | 95 of 100 | 99 of 100 |
|---|---|---|---|
| **From the tap on "Book" to the driver's phone** (goal: 500) | 64 | 241 | **339** |
| Price | 10 | 46 | 81 |
| Book | 38 | 163 | 227 |
| Driver accepts | 49 | 204 | 290 |
| Driver starts the ride with the rider's PIN | 51 | 139 | 192 |
| Driver ends the ride | 43 | 201 | 287 |
| A position is confirmed to the driver's phone | 1 | 5 | 9 |
| A position is on the rider's phone | 28 | 50 | 54 |

- **The slowest one in a hundred is only four or five rides here,** so that number moves. After five minutes of warm-up instead of ten, four runs gave 423, 443, 492 and 619 ms; the last one misses the goal. Half of the riders waited 49 to 64 ms in all of them.
- **Twice as much is too much, and it stays in one piece.** With 20 bookings a second offered, 9 to 18 began and 9 to 16 ended in three runs, depending on the machine. A third of all requests was refused and came again, and half of the riders waited longer than 20 s for a driver to be asked. But whoever had begun a ride got to its end, and the books of 4,306 rides were right to the rupee.
- **The goal of 500 bookings a second is missed,** and it was clear that one core cannot reach it. A ride costs 116 to 128 ms of CPU in all services together (at least six requests, five events, the search for a driver, the payment, and the positions of both phones). Five hundred a second would keep 64 threads of this kind busy without a pause, so in practice it needs about 130. No part of the design forbids that many: core-platform and the gateway keep nothing that another copy could not take over. What would have to be split first is Postgres, by city.
- **What encryption costs:** 8 % of the time that core-platform computes for requests and jobs, measured with a profiler in a Java that has warmed up (`PROFILE=yes`). Connections stay open, so this is encrypting and hardly ever a new handshake. Our own code takes 6 %; the rest are the libraries for the web, gRPC, Kafka, the database and tokens.
- **What tracing costs:** about 5 %. A ride cost 123 ms of CPU with every request recorded and sent, and 116 and 118 ms without, measured one after the other on the same machine. In production Envoy would record a few percent of the requests.

### Ten thousand phones (`make load-test SOCKETS=10000`)

| Phones connected | location-gateway | Envoy | Redis | Positions per second | Confirmed: half / 99 of 100 | Cut off |
|---|---|---|---|---|---|---|
| 4,000 | 54 KB each | 96 KB each | 1 KB each | 498 | 1 ms / 7 ms | 0 |
| 10,000 | 54 KB each, 538 MB in all | 97 KB each, 963 MB in all | 1 KB each | 1,250 | 1 ms / 6 ms | 0 |

At 10,000 phones the gateway used a quarter of a CPU thread and Envoy a fifth. So memory is what an open app costs, not computing time, and it grows in a straight line.

**All of them at once are the harder part,** as after an outage of the phone network. With 300 new phones a second, one after the other on the same machine:

| | Phones connected | A position is confirmed, 99 of 100 |
|---|---|---|
| Before | 2,663 of 10,000 when the test gave up | 15.8 s |
| Phones wait longer before they try again | 8,505 | 12.9 s |
| ... and the platform finishes what it has begun | **all, after 1 min 48 s** | 5.5 ms |

What was wrong: Envoy opened up to 4,096 connections to the gateway at once and gave each one second. A busy gateway could not finish so many encrypted ones in that time, so most were given up half done, the phones came again, and the work for them was for nothing. Now Envoy opens 256 at once and gives them three seconds: a gateway that manages 85 a second finishes every one. Whoever is too many gets a quick 503, which costs almost nothing, and a phone waits up to 30 s before it tries again. And while there is not enough CPU for everybody, those go first who answer in microseconds and whom all others wait for: Envoy, the gateway, Redis and PgBouncer, then Postgres, then core-platform and Kafka, and last the copy of the database, Prometheus and Grafana (`cpu_shares` in `docker-compose.prod.yml`).

### Would it hold millions?

Not on one machine, and nobody has tried it on many. What can be calculated from the measurements:

- **Open apps:** about 152 KB per phone. A million need about 150 GB, for example 100 gateways with 540 MB and 100 Envoys with 1 GB each. The gateways do not know each other: Redis holds which phone is on which gateway, 1 KB each.
- **Rides:** a million a day are 12 a second on average, and several times that on a rainy evening. With 128 ms each, 60 a second keep 8 threads busy.
- **What comes first when it grows:** Postgres takes all writes of all cities. Trips, payments and events would be split by city; the hexagon of the pickup already travels with every trip and every event. Redis and Kafka would run as clusters. Their keys and partitions are chosen for that, but it has never been tried here.
- **Memory of Redis:** a login needs 214 bytes for a week, so 1.5 million people who opened the app in that week fill 321 MB of its 512. A finished ride leaves 128 bytes for six hours. With more people it needs more memory; `RedisMemoryHigh` warns at 85 %.
- **Two copies of each service** on one machine: `make prod-up COPIES=2`. Both are used, and one may stop.
- **What is ready:** no state in the services, limits that refuse early, partitions by driver and by trip, monthly tables, a copy of the database for reading.

### Twice the machine

The same drills on four threads and 16 GB:

| | Two threads | Four threads |
|---|---|---|
| Ten bookings a second: tap to the driver's phone, 99 of 100 | 339 ms | 76 ms (AMD EPYC 7763) |
| Twenty a second | too many | 42 ms (Intel Xeon 6975P-C) and 106 ms (AMD EPYC 9V45); no request refused |
| More than it can do | 20 offered, 9 to 18 begun, 9 to 16 ended | 60 offered, 34 begun, 36 ended (AMD EPYC 9V45) |
| 10,000 phones: a position is confirmed, 99 of 100 | 6 ms | 2 ms; the memory for each phone is the same |
| Four attacks at once: 95 of 100 bookings | 110 ms | 26 ms |
| core-platform is killed: the longest pause | 27 s | 17 s |

- **Twice the machine does at least twice the work.** Nothing in the platform had to be set differently for it: how much it accepts, it finds out by itself. The processors differ, too: a ride cost 77 ms of CPU on the fastest and 149 ms on the slowest.
- **Too much is still too much.** With 60 bookings a second offered, a third of 28,872 requests was refused, half of the riders waited longer than 15 s for a driver to be asked, and one in twenty longer than 107 s. But each of the 13,407 rides that had begun came to its end, and every finished one is paid once.
- **The test for that had become worthless without failing.** Twenty bookings a second were twice what two threads can do, and for four they are easy: nothing was refused, and it was green. Now the rate follows the number of threads, and the test fails if hardly anything was refused (`OVERLOAD=yes`).

### Under attack (`make attacks`)

People ride (two bookings a second), and in the middle of it four attacks begin at once, 40 requests a second each, from thousands of addresses: made-up IDs, a flood of logins, a flood of requests for codes, and everybody asking for a price at the same place at the same moment.

- **The attackers got nothing:** no trip, no hint whether one exists, no login, no account. All four got the answer they should get for at least 99.9 % of their requests, and never an error of ours. Of the 2,401 codes they asked for, 600 were accepted, 300 in each of the two minutes the attack touched. That limit is for everybody together, and it is what keeps the bill for text messages small.
- **The riders did not notice:** half of the bookings took 17 ms and 95 of 100 at most 110 ms, and at most one in 200 of their 1,008 requests had to be repeated (Intel Xeon Platinum 8573C). All 443 rides are in the books, and paid.
- **The first version failed here.** The logins of the botnet kept half of the machine busy with checking passwords, and half of the bookings took longer than 0.5 s. What helped was to ask for a CAPTCHA before a password is looked at, as soon as 120 logins of everybody together have failed within a minute, and to count the tries nobody had time for as well.

### When something breaks (`make chaos`)

People ride without a break, and one part after the other is killed (as if it had crashed) or frozen (it still accepts connections and says nothing, which is worse). Nobody helps, with one exception: a Kafka that has lost its disk needs one command. In the books of 744 rides on GitHub, and of 1,107 on the laptop with the road map, nothing was missing or made twice.

The longest pause, in seconds, in which nobody could do it (AMD EPYC 9V74). With two rides a second a pause of two seconds is normal:

| Killed | Book | Find a driver | Finish | Pay |
|---|---|---|---|---|
| core-platform | 25 | 27 | 23 | 21 |
| location-gateway | 3 | 3 | 1 | 3 |
| Envoy | 2 | 3 | 3 | 4 |
| Postgres | 15 | 16 | 16 | 16 |
| PgBouncer | 3 | 3 | 3 | 2 |
| Redis, with everything it knew | 2 | 1 | 2 | 3 |
| Kafka | 2 | 2 | 10 | 16 |
| Kafka, and it comes back as a new container | 2 | 2 | 9 | 16 |
| Kafka, and its disk is lost (`make events-resend`; AMD EPYC 7763) | 3 | 3 | 10 | 67 |

core-platform needs half a minute to start on this machine. With two copies the other one goes on meanwhile; here there is one. Postgres itself needs 2 to 4 s to read its change log again. The other ten were PgBouncer: after a failed login at the database it waits 15 s by default before it tries again. Now it tries every second, and the first answer comes 5 to 6 s after the crash (measured by hand on the laptop, not yet on the machine of this table).

What still worked while a part was frozen, in percent of what should have happened, and the longest pause afterwards. Bookings do not come evenly, so a part of a minute can have more than its share:

| Frozen | Book | Find a driver | Pay | Longest pause afterwards |
|---|---|---|---|---|
| Postgres, 15 s | 0 % | 0 % | 0 % | 2 s |
| Copy of the database, 20 s | 100 % | 97 % | 144 % | 2 s |
| Redis, 15 s | 138 % | 0 % | 15 % | 7 s until the next payment, 2 s for the rest |
| Kafka, 20 s | 111 % | 106 % | 0 % | 7 s until the next payment, 2 s for the rest |
| Payment provider, 20 s | 131 % | 125 % | 0 % | 3 s |
| location-gateway, 15 s | 65 % | 0 % | 8 % | 4 s |
| Road map (OSRM), 20 s, on the laptop | 122 % | 125 % | 122 % | 2 s; meanwhile distances are estimated |

Payments wait for Kafka on purpose: the ride is over for both, and the money follows when Kafka is back.

### What the drills found

Each was fixed, and a test now fails if it comes back:

- **Overload fed itself.** The service went on working for people whose phones had long given up and asked again, until its memory was full. Now each pod finds its own limit ([core-platform](#core-platform-spring-boot-42-java-25), `RequestLimit`).
- **More rides began than could end.** With twice the load the machine can take, 12.5 rides a second began and 2.7 ended. Now new rides wait as soon as running ones have to (`Rush`), and as many end as begin.
- **A minute without drivers after a crash of Redis,** although Redis itself was back after one second. Three causes lay on top of each other. The gateway kept dead connections and noticed one of them every 2 s, because an encrypted connection does not show that it is dead. core-platform's Redis client doubled its pause after every failed try, up to 30 s. And its circuit breaker tried only every 5 s. The drill had allowed 90 s, so it had been green all the time; its limits now come from measurements, and it measures the longest pause and not the first success.
- **A Kafka with an empty disk would have stopped payments for good.** Three things had to be fixed. Spring stops a listener for ever when Kafka says "you may not read this", which a new Kafka says until it knows the rights again. The gateway went on sending positions to the topic that was gone. And nobody sent the old events again, although the database keeps them for a week.
- **Then the cure was worse than the illness, on small machines only.** Spring can tell a refused listener to try again. But Kafka's client never waits for anything after that ([KAFKA-20253](https://issues.apache.org/jira/browse/KAFKA-20253)), and the listeners ran on virtual threads, which share as many real ones as there are CPUs. On the laptop with eight nobody noticed. On GitHub's machine with two, the whole service answered nobody any more, for as long as anybody watched. Now a refused listener is replaced by a new one, each consumer has a real thread of its own, and every drill ends with the question whether core-platform is at rest.
- **Two drills were green and wrong.** The first two with an empty disk had passed because Compose hands the old disk on to the new container. Now the drill first asks the new Kafka whether it really knows nothing. And a step that never worked again was counted as if it had always worked, because only pauses between two successes were measured; now the end counts, too.
- **An update of Kafka would have lost rides that were not paid yet.** Its data was in the container and not in the volume beside it, since the first day. A crash did not show it, a new container did. Now that is a drill of its own.
- **A ride waited 25 times for the disk.** More than half of that was for notes that can simply be made again, and those no longer wait (`Sql.WITHOUT_WAITING_FOR_THE_DISK`). Now it is 11 times with one ride a second, five of them the rhythm of the background jobs, and 7 times with ten.
- **Everybody waited for the log.** 268 threads stood in line to write one line each to the console. Now one thread writes them (`LogQueue`).
- **An outage made the next one.** Everything that had waited began at once and failed together. Now the search for drivers begins with a few and doubles while it goes well (`Pace`).
- **A pause of our own looked like a broken Redis,** because the circuit breakers counted calls and not time (`CircuitBreakers`).
- **A botnet got past the limits for logins** with a new phone and address for each try. Now all failures together count (`LoginRisk`).
- **"You are not logged in" was wrong** when only the signing keys had not been fetched yet. Phones would have thrown a good login away. Now Envoy and the gateway say "try again".
- **64 requests that never end took every place there is for logins.** Now Envoy waits for the whole request first, 10 s at most.
- **Envoy would have run out of memory** before it reached its limit of connections. Now it takes no new ones when memory runs short.

## Monitoring (`infra/prometheus`, `infra/grafana`, `infra/alertmanager`)

`make up` starts it with the rest. Everything is free, runs on this machine and stays under fixed memory limits (about 0.6 GB in use, over half of it Grafana).

```
 core-platform :8081   location-gateway :8091   Envoy :9902
 Postgres, PgBouncer, 2x Redis, Kafka (through exporters)
        │  every 15 s
        ▼
   Prometheus ──► Grafana   (13 dashboards, http://localhost:3000)
        │  a rule is true for long enough
        ▼
   Alertmanager ──► Mailpit (mail inbox, http://localhost:8025)
```

- **Dashboards:** 1 Overview, 2 Edge (Envoy), 3 core-platform, 4 location-gateway, 5 PostgreSQL/PgBouncer/Redis, 6 Kafka, 7 Prices and surge, 8 Trips and dispatch, 9 Accounts and codes, 10 Payments and history, 11 Service goals, 12 Safety, 13 Security. They are generated from `scripts/monitoring/dashboards.py`, which holds one short entry per panel; run `make dashboards` after a change. Edits in the browser are not saved.
- **Alerts:** 69 rules in `infra/prometheus/alerts.yml`, e.g. a component down, requests waiting for a database connection, Redis almost full (its writes would then fail), over 5% of requests failing, the rate limiter off, the gateway without signing keys, driver locations not stored, positions not reaching Kafka or the rider, internal calls without the token, routes estimated because OSRM does not answer, drivers about to fall off the map, surge switched off for lack of positions, events that wait for Kafka, records nobody could process, trips nobody looks after, riders who find no driver, codes that do not arrive or are guessed, a flood of wrong logins, database connections nobody gives back, books that do not fit, payments that hang, a provider that disagrees, trips nobody charged, a read replica that is not used, a safety case nobody looks at, rides nobody watches over, no table for the trips of the next months, and the two for the [service goals](#service-goals). Each says what to do first, and its mail links to its chapter in [docs/RUNBOOKS.md](RUNBOOKS.md): what it means, where to look, what to do. `make monitoring-verify` fails when an alert has no chapter, or when a chapter names a log message, command or API path that does not exist; `make check` tries every query in it. core-platform and location-gateway are started by hand, so they only alert if they were running within the last hour and stopped.
- **Every rule is tested** by `make monitoring-verify` with made-up measurements: a case in which it must fire, with the exact text, and one in which it must stay quiet.
- **Typos do not become empty graphs:** `make check` runs every dashboard and alert query against the real Prometheus and fails if a metric name does not exist. (Our two services' metrics are checked while they run; four metrics only appear after their first event and are listed in `scripts/monitoring/check-live.py`.)
- **Least privilege:** the exporters log in as `uber_monitor`, a role that reads statistics but no table, holds at most 5 connections and cannot pause PgBouncer. It is created by the one-shot container `db-roles`, not by Flyway, because roles belong to the whole server and a migration must not contain a password.
- **Not public:** all metrics are on internal ports Envoy never routes to, and the web pages are bound to 127.0.0.1. Prometheus, Alertmanager and Jaeger have no login, so in the production profile they have no port either: Grafana, which has one, shows what they know.
- **Alert mail stays here** by default: Mailpit catches mail and delivers none. With `ALERT_MAIL_TO` and the free login of Brevo in `infra/.env` it goes to a real mailbox; production does not start without.

## Repository layout

```
.github/workflows/         tests and scans on every push; exceptions, with reasons, in .gitleaks.toml and .grype.yaml
docs/DESIGN.md             this document
docs/ROADMAP.md            what was built on which day, and what "done" means
docs/KEYS.md               every key and password: what it protects, and how to change it
docs/RUNBOOKS.md           what to do when an alert arrives; how to give the database back, how to go back a version
infra/                     docker-compose stack and its production profile, certificates (tls/), logins and rights (postgres/, redis/, kafka/), PgBouncer,
                           read replica, Envoy, global rate limit rules (ratelimit/), Prometheus
                           (rules and their tests), Alertmanager, Grafana dashboards, OSRM
scripts/db/                migration + guardrail test runner
scripts/dev/               stack health checks, a whole ride with two phones, restart of containers whose configuration changed
scripts/lib/               what the ride and the attacks share: accounts and phones that go through Envoy
scripts/monitoring/        dashboard generator, checks for monitoring configuration and queries
scripts/edge/              Envoy tests: stub backends and checks (Go, standard library)
scripts/ops/               change a key, renew certificates, restore the database, publish the tested images
scripts/security/          attacks on the running stack, scan for known vulnerabilities
tests/                     tests of the whole system: load (Go client with thousands of phones), attacks (k6), outages, backups;
                           testbed.py gives them a database of their own and checks the books afterwards
services/core-platform/    Spring Boot service; Flyway migrations in src/main/resources/db/migration,
                           config in src/main/resources/application*.yml
services/location-gateway/ Go service for driver locations: cmd/gateway (main), internal/ (config, logging,
                           identity, httpx, server, auth, socket, registry, location, kafka, tracking, rpc, tracing, metrics), gen/ holds the generated gRPC code
api/proto/                 gRPC contracts between services (buf.yaml, buf.gen.yaml at the root)
api/testdata/              examples both services are tested with: a driver position, points and their hexagons
```
