# uber-platform

A ride-hailing backend built step by step as a learning project: riders request trips, nearby drivers are matched, fares are charged through a double-entry ledger, and every state change is published as an event.

> Personal learning project. Not affiliated with, endorsed by, or connected to Uber Technologies, Inc.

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
     ▼         safety.alerts, trip.events.DLT) positions, Bloom filters)
 PostgreSQL 16
 (users, drivers, trips, ledger, outbox)

 Jaeger collects traces from both services (OTLP).
```

- **PostgreSQL** is the source of truth. Schema changes are Flyway migrations (`V1__…`, `V2__…`), never hand-edited tables.
- **PgBouncer** (transaction pooling, SCRAM-SHA-256) sits in front of Postgres so thousands of app connections share a small pool. Flyway and admin tools connect to Postgres directly.
- **Kafka** carries events. Topics are created explicitly at startup; auto-create is off, so a typo in a topic name fails instead of creating a new topic.
- **Transactional outbox**: a trip update and its event are written in the same database transaction (`outbox_events`), then a relay publishes them to Kafka, so an event is never lost or sent for a rolled-back change.
- **Redis** holds fast-changing data (driver locations) that does not belong in Postgres.

## Data model highlights

| Table | Purpose | Notable guardrails |
|---|---|---|
| `users` | Riders, drivers and admins | Phone stored as HMAC hash (lookup) + AES-GCM ciphertext (display); unique only among non-deleted rows; optimistic locking via `version` |
| `drivers` | Driver profile, vehicle, KYC | Composite FK to `users(id, role)` so only a `DRIVER` user can have a driver row; cannot go online before KYC approval |
| `trips` | Trip lifecycle | Partitioned by month; per-status CHECKs (e.g. a completed trip must have a fare and timestamps); indexes for rider/driver history and active trips |
| `ledger_transactions` / `ledger_entries` | Money movement | Double-entry: every transaction must balance (deferred constraint trigger); rows are immutable; idempotency key prevents double charges |
| `outbox_events` | Events waiting to be published | Partial index on pending rows only; `published_at` required exactly when published |

IDs are UUIDv7 (time-ordered), which keeps B-tree inserts fast and lets a trip ID be used to find its partition.

## Quick start

Requirements: Docker Desktop and `make`. Java and Maven are not needed on your machine: the service builds and runs inside the `maven:3.9.16-eclipse-temurin-25` image.

```bash
make up          # creates infra/.env with a random password, starts the stack, waits until healthy
make check       # verifies every service: logins, auth, topics, ports
make db-verify   # runs all migrations + guardrail tests in a transaction that is rolled back
make core-test   # builds core-platform, runs unit tests + integration tests (real Postgres + PgBouncer)
make core-run    # runs core-platform on the stack: API on :8080, health on :8081 (Ctrl+C stops it)
make down        # stops everything (data is kept); `make reset` wipes it
make help        # lists all commands
```

Try it while `make core-run` is running:

```bash
curl -i -H 'X-Request-Id: my-test-1' http://localhost:8080/api/v1/ping   # 404 for now; the ID comes back in X-Request-Id
curl http://localhost:8081/actuator/health                                # {"status":"UP", "components":{"db":{"status":"UP"}, ...}}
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
| core-platform API | 8080 |
| core-platform health / probes | 8081 |

## Secrets

- Real credentials live only in `infra/.env`, which is git-ignored. `make env` generates it with a random password.
- `infra/.env.example` documents the variables with a placeholder value.
- Docker Compose refuses to start if a required variable is missing.

## core-platform (Spring Boot 4.2, Java 25)

- **Startup:** Flyway applies `V1__…`, `V2__…` over a direct Postgres connection (:5432), because its migration lock does not survive PgBouncer's transaction pooling. Hibernate then only validates the schema (`ddl-auto: validate`); it never changes it.
- **Queries** go through PgBouncer (:6432) with a fixed pool of 20 connections. Server-side prepared statements stay on: PgBouncer's `max_prepared_statements` makes them safe in transaction mode, and an integration test proves it.
- **Virtual threads** serve every request, so slow I/O (DB, Redis, OSRM) parks a cheap thread instead of blocking one of a few hundred.
- **Logs** are one JSON object per line (Elastic Common Schema). Every request gets an `X-Request-Id` (reused from the caller if it is safe, otherwise generated). It is returned in the response and appears as `request_id` on every log line of that request, plus one `http_request_completed` summary line with method, path, status and `duration_ms`.
- **Health** is on a separate port (8081) that is never routed publicly. `/actuator/health/liveness` does not check the database, so a DB outage does not restart every pod; `/actuator/health/readiness` does, so traffic stops going to a pod that has lost its DB.
- **Shutdown** is graceful: on SIGTERM it waits up to 30 s for in-flight requests.
- **Partition upkeep:** at startup and daily at 00:05 UTC, `TripPartitionMaintenance` calls `ensure_monthly_partitions('trips')`, keeping 3 months of `trips` partitions ahead. The database function locks and is idempotent, so every pod may run it.
- **Config** has no secrets: `DB_PASSWORD` comes from the environment (the app refuses to start without it). The `local` profile reads `infra/.env`.

## Database tests

`scripts/db/verify-migrations.sh` applies every migration into a temporary schema, runs the SQL tests in `services/core-platform/src/test/resources/db/verify/`, then rolls everything back. The tests check behavior, not just that the SQL parses:

- invalid rows are rejected (bad phone hash, rider used as driver, unbalanced ledger, …)
- query plans use the intended indexes (partition pruning, no extra sort, index-only scans)

## Repository layout

```
infra/                     docker-compose stack, PgBouncer, pg_hba, Envoy, Prometheus, OSRM
scripts/db/                migration + guardrail test runner
scripts/dev/               stack health checks
services/core-platform/    Spring Boot service; Flyway migrations in src/main/resources/db/migration,
                           config in src/main/resources/application*.yml
services/location-gateway/ Go service for driver locations
api/proto/                 gRPC contracts between services
```

## Progress

| Day | Topic | Status |
|---|---|---|
| 1 | Repository scaffold and local infrastructure | Done |
| 2 | Users and drivers schema (V1) | Done |
| 3 | Trips, ledger and outbox schema (V2) | Done |
| 4 | Spring Boot bootstrap: Flyway on startup, PgBouncer pool, virtual threads, JSON logs, health probes | Done |
| 5+ | gRPC contracts, services, dispatch, payments, observability | Planned |
