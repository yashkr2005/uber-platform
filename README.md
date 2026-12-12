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

Requirements: Docker Desktop and `make`.

```bash
make up          # creates infra/.env with a random password, starts the stack, waits until healthy
make check       # verifies every service: logins, auth, topics, ports
make db-verify   # runs all migrations + guardrail tests in a transaction that is rolled back
make down        # stops everything (data is kept); `make reset` wipes it
make help        # lists all commands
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

## Secrets

- Real credentials live only in `infra/.env`, which is git-ignored. `make env` generates it with a random password.
- `infra/.env.example` documents the variables with a placeholder value.
- Docker Compose refuses to start if a required variable is missing.

## Database tests

`scripts/db/verify-migrations.sh` applies every migration into a temporary schema, runs the SQL tests in `services/core-platform/src/test/resources/db/verify/`, then rolls everything back. The tests check behavior, not just that the SQL parses:

- invalid rows are rejected (bad phone hash, rider used as driver, unbalanced ledger, …)
- query plans use the intended indexes (partition pruning, no extra sort, index-only scans)

## Repository layout

```
infra/                     docker-compose stack, PgBouncer, pg_hba, Envoy, Prometheus, OSRM
scripts/db/                migration + guardrail test runner
scripts/dev/               stack health checks
services/core-platform/    Spring Boot service; Flyway migrations in src/main/resources/db/migration
services/location-gateway/ Go service for driver locations
api/proto/                 gRPC contracts between services
```

## Progress

| Day | Topic | Status |
|---|---|---|
| 1 | Repository scaffold and local infrastructure | Done |
| 2 | Users and drivers schema (V1) | Done |
| 3 | Trips, ledger and outbox schema (V2) | Done |
| 4+ | Spring Boot + Flyway wiring, services, dispatch, payments, observability | Planned |
