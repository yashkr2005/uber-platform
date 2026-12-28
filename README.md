# uber-platform

[![CI](https://github.com/yashkr2005/uber-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/yashkr2005/uber-platform/actions/workflows/ci.yml)

The backend of a ride-hailing app, from the sign-up to the driver's payout: riders book, the nearest drivers are asked one after the other, both see each other move on the map, and the money ends up in a double-entry ledger. Java and Go, Postgres, Redis and Kafka behind Envoy.

It was built to answer one question: **what does it take until a system like this can be trusted?** So most of the work is not in the features. It is in what happens when a request arrives twice, a database freezes in the middle of a ride, a botnet turns up, or a disk is gone, and in tests that prove it.

> A personal learning project. Not affiliated with Uber Technologies, Inc. Payments, SMS and maps of a real city run without paid services: the payment provider is a simulator.

```mermaid
flowchart LR
    apps["Rider and driver apps"] -- "HTTPS, WebSocket" --> envoy["Envoy<br/>TLS, tokens, rate limits"]
    envoy --> core["core-platform<br/>Java 25, Spring Boot 4.2<br/>accounts, prices, trips, dispatch,<br/>payments, safety"]
    envoy --> gateway["location-gateway<br/>Go 1.27<br/>sockets, live positions,<br/>H3 map of drivers"]
    core <-- "gRPC, mTLS" --> gateway
    core --> pg[("Postgres 16<br/>+ read replica")]
    core --> redis[("Redis")]
    gateway --> redis
    core -- "outbox" --> kafka[["Kafka"]]
    gateway -- "positions" --> kafka
    core --> osrm["OSRM<br/>roads of Bengaluru"]
    core <-- "signed webhooks" --> pay["Payment provider<br/>(simulator)"]
```

## What is worth a look

| Problem | How it is solved |
|---|---|
| A driver must never get two rides, a rider never pay twice | The database refuses it, not only the code: unique rows for whoever is on a ride, idempotency keys for bookings, one open charge per payment. [Trips](docs/DESIGN.md#trips-comubertrip), [payments](docs/DESIGN.md#payments-comuberpayment) |
| An event is lost when the app dies between the database and Kafka | A transactional outbox: the event is saved with the change, and sent until Kafka has it, in order for each ride. [Events](docs/DESIGN.md#events-comubercommonoutbox-comubercommonkafka) |
| Thousands of open sockets on several pods | Go gateway with a registry in Redis: one socket per account, a pod that stops moves its phones over one after the other. [Sockets](docs/DESIGN.md#websockets-internalsocket-get-wsconnect) |
| Who is near? | Drivers live in H3 hexagons in Redis. A Lua script moves them, and refuses cars that jump. [Finding a driver](docs/DESIGN.md#finding-a-driver-comuberdispatch) |
| Too much load makes a system slower and slower until it falls over | Each pod finds out by itself how much it can take, refuses the rest at once, and lets people on a ride go first. [core-platform](docs/DESIGN.md#core-platform-spring-boot-42-java-25) |
| Stolen data must be worth nothing | Phone numbers and mail addresses are encrypted, tokens are only kept as hashes, every connection that carries personal data is encrypted, the services prove to each other who they are, and every login may do only its own job. [Security](docs/DESIGN.md#security) |
| Keys have to be changed some day | `make key-change` replaces each one in three steps, without logging anybody out. [Keys](docs/KEYS.md) |
| A backup that nobody has ever restored is only a hope | Every daily copy is restored into an empty database, and the ledger is added up there. [Backups](docs/DESIGN.md#backups-infrapostgresbackupsh-make-backup) |
| An alert at night helps only if somebody knows what to do | 69 tested alerts, each with a chapter in the [runbooks](docs/RUNBOOKS.md); goals with error budgets; one ride is one trace through Envoy, Java, Go and Kafka |

## Measured

On one CPU core (two threads) and 8 GB of memory, with everything encrypted and the simulated phones on the same machine:

| | |
|---|---|
| Ten rides beginning every second | from the tap on "Book" to the driver's phone in 64 ms for half of the riders and 339 ms for 99 of 100 (goal: 500 ms; one of five runs missed it with 619 ms); no request refused |
| Twenty every second, on twice the machine | 42 and 106 ms for 99 of 100, in two runs; no request refused |
| 10,000 phones connected at once | none cut off; 99 of 100 positions are confirmed within 6 ms; about 150 KB of memory per phone in Envoy and the gateway together |
| Those 10,000 all arrive at the same time | every one is connected after 1 min 48 s |
| Twice as many bookings as the machine can do | whoever has begun a ride gets to its end; the others are told to come back in a few seconds |
| Four attacks at once (160 requests a second) while people ride | 95 of 100 bookings take at most 110 ms; the attackers got no login, no trip, no account |
| Each part killed or frozen while people ride, 16 cases | 15 recover by themselves, a Kafka with an empty disk needs one command; no ride given twice, no event and no rupee missing |
| The database deleted | back after 93 s, nothing missing |
| The goal of 500 bookings a second | **missed:** a ride costs about 128 ms of CPU, so it would keep 64 threads like these busy without a pause |

How this was measured, and what the drills found: [load, attacks, outages](docs/DESIGN.md#load-attacks-outages).

## Try it

Docker, `make` and Python 3 (without packages) are enough; Java and Go run in containers. About 4 GB of memory for Docker.

```bash
git clone https://github.com/yashkr2005/uber-platform.git && cd uber-platform
make env images                # random passwords and keys (never in Git), and both images
make prod-up STAND_INS=yes     # everything, with stand-ins for the payment provider and SMS
make ride                      # two phones: sign-up, booking, offer, live position, PIN, payment, receipt
make audit                     # attacks what is running now, then looks for secrets in what that left behind
make chaos DRILL=redis         # what happens to the rides when Redis dies?
make help                      # the rest
```

## How it is tested

- **561 Java and 202 Go tests,** the important ones against real Postgres, Redis, Kafka and Envoy in containers, not against fakes.
- **Every protection was broken once on purpose.** If no test noticed, the test was missing, and was written.
- **The whole system under stress:** load, attacks and outages run while simulated people ride. Afterwards the books are checked: every ride has ended, is paid exactly once, nobody had two at a time, and every event is in Kafka.
- **Every push** builds both images, starts the production profile, attacks it, restores a backup, and looks for secrets and known vulnerabilities. Only images that passed all of it are published.

## Read on

- [How it works](docs/DESIGN.md): every part, why it is built that way, and what was measured
- [Proof](docs/PROOF.md): every promise, and the test that would fail if it were no longer true
- [Roadmap](docs/ROADMAP.md): 25 days, and what "done" means for each
- [Runbooks](docs/RUNBOOKS.md): what to do when an alert arrives
- [Keys](docs/KEYS.md): every secret, what it protects, how to change it

**What is missing for real riders:** a contract with a payment and an SMS provider, more than one machine (one Kafka and one main database here), backups in a second place, and the apps.
