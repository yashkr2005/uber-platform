# Roadmap: Days 17–25

All 25 days are done (see [Progress](#progress)). The rest was planned up to Day 47 and was moved into Days 17 to 25. Nothing was dropped to get there: related topics share a day, and [the table below](#where-every-topic-of-the-47-day-plan-went) shows where each one went.

## Progress

| Day | Topic | Status |
|---|---|---|
| 1 | Repository scaffold and local infrastructure | Done |
| 2 | Users and drivers schema (V1) | Done |
| 3 | Trips, ledger and outbox schema (V2) | Done |
| 4 | Spring Boot bootstrap: Flyway on startup, PgBouncer pool, virtual threads, JSON logs, health probes | Done |
| 5 | gRPC contracts: dispatch.v1 proto, Buf lint and breaking checks, generated Go and Java code, contract tests | Done |
| 6 | Envoy edge proxy: routing, load balancing, circuit breaker, outlier detection, timeouts, JSON access log, edge tests | Done |
| 7 | Envoy: per-client rate limiting, 20% retry budget, UUID and request-ID checks at the edge | Done |
| 8 | Accounts and tokens: Argon2id, RS256 JWT + rotating refresh tokens, encrypted phone numbers, step-up CAPTCHA, RedisBloom shield | Done |
| 9 | Envoy checks access tokens (jwt_authn + JWKS), global per-user/per-address rate limits (envoyproxy/ratelimit + Redis), priority load shedding | Done |
| 10 | Go location gateway skeleton: validated config, ECS JSON logs with secret redaction, request IDs, problem+json, admin probes, graceful drain on SIGTERM | Done |
| 11 | WebSockets: token check in Go (JWKS, rotation, flood-proof refresh), driver locations with validation, rate limit, heartbeat, token expiry, connection cap, close codes, graceful 1001 on shutdown | Done |
| 12 | Socket registry in Redis: one socket per account (newest claim wins, close 4002), batched renewals, works through Redis outages; `BUFFER_FULL` close reason | Done |
| 13 | Monitoring: Prometheus, Grafana (6 dashboards) and Alertmanager (19 tested rules, mail to a local inbox) with exporters for Postgres, PgBouncer, Redis and Kafka, plus Envoy and both services | Done |
| 14 | Driver locations: H3 hexagons in Redis, one Lua script per ping that moves the driver and refuses impossible moves (also after a reconnect), two alerts | Done |
| 15 | Driver positions to Kafka: a ring in memory that loses only the oldest, in order and once per driver, LZ4, unharmed by Kafka outages; positions kept 2 h; two alerts | Done |
| 16 | gRPC server for core-platform (ride offers, trip updates; shared token) and live tracking: the rider sees the driver from any pod, only during the trip; three alerts | Done |
| 17 | Clean deploys, maps, drivers: apps move one after the other from a stopping pod, OSRM with circuit breaker and fallback, driver sign-up, KYC, going online, suspension, admins, audit log; two alerts | Done |
| 18 | Prices, surge, caches, CI: signed quotes used once, demand and supply per hexagon, one route lookup however many ask, all tests and scans on every push, newer images without known critical holes; one alert | Done |
| 19 | Booking, trips, events: one trip however often a booking is sent, every step checked, nobody sees another's trip, events to Kafka that are neither lost nor out of order, dead-letter topics with a replay command; four alerts | Done |
| 20 | Dispatch: nearest drivers by driving time, one offer at a time, two guards against double booking, ride PIN, live position, trip state after a reconnect, silent drivers, support; repairs within seconds after a restart of Redis; four alerts | Done |
| 21 | Codes by SMS and email over Kafka without their content in it, two free channels with spare providers; forgotten password, my account, deletion, every login ended at once, second factor for admins, blocking users; six alerts | Done |
| 22 | Payments: one charge per trip whatever is repeated, signed webhooks, ledger with tax and platform fee, refunds, cancellation fees, nightly reconciliation, a simulated provider; trip history, receipts and earnings from a read replica, ratings; nine alerts | Done |
| 23 | Safety: crashes, long stops, wrong ways and silent phones noticed from the driver's positions, the rider asked, then a person; signs of fraud; calls without real numbers; one ride is one trace through Envoy, Java, Go and Kafka; service goals; five alerts | Done |
| 24 | Hardening: images, mTLS and TLS, least rights for every login, keys changed without logging anybody out, a production profile that refuses development shortcuts, access tests for every endpoint, attacks on the running stack; five alerts | Done |
| 25 | Load, attacks, chaos: its own limit found by each pod, running rides first, botnets turned away before a password is checked, 16 outages with nothing lost; backups restored every day; a runbook for each of 69 alerts; tested images published; six alerts | Done |
| after | Repairs from an audit of the finished platform: calls for help that were dropped, debts that a new account wiped out, refunds and restores that could pay twice, logins lost in an outage, a disk that fills up unseen; five alerts, a second copy of each service, 29 tests ([what proves it](PROOF.md#repairs-of-december-2026)) | Done |

## The order, and why

| Day | Topic | Needs |
|---|---|---|
| [17](#day-17-clean-deploys-maps-drivers) | Clean deploys, maps, drivers (done) | – |
| [18](#day-18-prices-surge-caches-ci) | Prices, surge, caches, CI (done) | routes and online drivers (17) |
| [19](#day-19-booking-trips-events) | Booking, trips, events (done) | quotes (18) |
| [20](#day-20-dispatch-ride-pin-reconnect-state) | Dispatch, ride PIN, reconnect state (done) | trips (19), drivers and routes (17) |
| [21](#day-21-codes-by-sms-and-email-account-security) | Codes by SMS and email, account security (done) | – |
| [22](#day-22-payments-ledger-history) | Payments, ledger, history (done) | trip events (19) |
| [23](#day-23-safety-tracing-service-goals) | Safety, tracing, service goals (done) | the whole trip (19–22) |
| [24](#day-24-hardening-and-security-tests) | Hardening and security tests (done) | every endpoint (17–23) |
| [25](#day-25-load-attacks-chaos-release) | Load, attacks, chaos, release (done) | the hardened system (24) |

Hardening comes before the load tests on purpose: encryption between services costs time, so numbers measured without it would describe a system that is never deployed.

## What "done" means, every day

A day is finished only when all of this is true. If something does not fit, it is reported that day, not quietly cut.

1. Unit and integration tests pass against the real Postgres, Redis and Kafka, not only against fakes.
2. Each protection is broken on purpose once, and a test notices.
3. The feature was used live through Envoy with real accounts, and measured under load on its own.
4. Its dependencies were stopped one by one, and it failed the way this page says.
5. New metrics have a dashboard panel, and new alerts have a test in which they fire and one in which they stay quiet.
6. Every new endpoint: another user's ID gives 404, unknown JSON fields change nothing, no secret or personal data is in the logs.
7. No secret is in the files or the history. README and data-flow page are up to date.

## Day 17: Clean deploys, maps, drivers

**Done** on 26 December 2026. How it works is in the design notes: [a pod stops](DESIGN.md#a-pod-stops), [routes](DESIGN.md#routes-comuberrouting-osrm), [drivers](DESIGN.md#drivers-comuberdriver-comuberadmin).

**Built**
- **Staggered reconnects:** when a gateway pod stops, it gives each app its own turn to move, 1,000 a second, or faster when the shutdown time is short. The old socket stays open until the new one is. Apps that lose the connection without a message wait with growing, random delays.
- **OSRM** with a map of Bengaluru, cut from a pinned OpenStreetMap extract (algorithm MLD), reachable only inside the Docker network. The port published today goes away.
- **Route client** in core-platform: 150 ms limit, circuit breaker, a cap on calls at the same time. Without OSRM it answers with the straight line times a detour factor, marked as an estimate.
- **Drivers:** driver sign-up with vehicle and licence, KYC queue and decisions for ops, going online and offline, suspension.
- **Ops access:** admin endpoints only for the role ADMIN; the first admin is created by a command on the server, never through the API. Every decision of an admin goes into an append-only audit log.

**Protects against:** all apps reconnecting in the same second; a slow map service holding up requests; an unapproved or suspended driver getting rides; admin actions nobody can trace.

**Done when**
- One of two gateway pods with 3,000 sockets is stopped: every app is back on the other pod, spread over the planned time, none refused.
- With OSRM frozen, a route answers within 250 ms.
- A suspended driver is offline and in no hexagon before the admin gets the answer, and cannot go online again. (Its token and socket lived on until Day 21, which ends both at once for every kind of ban.)

## Day 18: Prices, surge, caches, CI

**Done** on 26 December 2026. How it works is in the design notes: [prices](DESIGN.md#prices-comuberpricing), [routes](DESIGN.md#routes-comuberrouting-osrm), [checks on every push](DESIGN.md#checks-on-every-push-githubworkflows).

**Built**
- **Fares** per city and vehicle tier: base, distance, time, minimum. Whole paise, never floating point.
- **Quote tokens**, signed with HMAC-SHA256, valid for 3 minutes, usable once (since Day 19 decided by Postgres, in the booking itself). They bind rider, pickup, drop, city, **vehicle tier**, currency, surge and fare.
- **Surge** per hexagon: supply is the free drivers seen in `driver.location`, demand the number of different riders asking for a price, both over a few minutes, smoothed over neighbouring hexagons, capped, changing in small steps. 1.0x when the data is missing or old.
- **Cache** for routes, the slow part of a price: 5 s in memory, then Redis; one computation per key and pod however many ask; expiry times spread by up to 15%. A finished price is not cached: it belongs to one rider and takes well under a millisecond once the route is known.
- **CI** on GitHub for every push: all test suites, secret scan, scan of dependencies and images for known vulnerabilities.

**Protects against:** changed fares; a cheap tier's quote used for an expensive car; a quote used twice; one rider or a few fake drivers moving the surge; a stadium full of people asking for the same hexagon.

**Done when**
- Every single changed field of a quote is refused.
- 1,000 requests at once for one cold key lead to one computation.
- With Redis, Kafka or OSRM down, a price still comes, at 1.0x or with an estimated route.

## Day 19: Booking, trips, events

**Done** on 26 December 2026, in one piece with Day 20: a booking without a search for a driver leads nowhere, and an offer without a trip has nothing to offer. How it works is in the design notes: [trips](DESIGN.md#trips-comubertrip), [events](DESIGN.md#events-comubercommonoutbox-comubercommonkafka).

**Built**
- **Booking** with a quote and an idempotency key; one active trip per rider.
- **Trip state machine:** requested, assigned, arrived, in progress, completed, cancelled. Only legal steps, each with a version check. Cancelling by rider, driver or system with a reason; a trip nobody accepts ends by itself.
- **Access:** every request is checked against the rider and the driver of the trip; for anybody else it does not exist (404).
- **Transactional outbox:** trip change and event in one database transaction. The relay sends to Kafka in order per trip, on one pod at a time, with retries and growing waits. (Several at once would be faster, but could swap two events of one trip.)
- **Consumers** that ignore a repeated event, and dead-letter topics for the ones that can never work, with a command to replay them.

**Protects against:** double taps and retried requests; two people changing one trip at once; events lost or invented when a pod dies; one bad message blocking a queue; reading other people's trips.

**Done when**
- 100 identical bookings at once create one trip.
- The relay is killed again and again under load: every committed event arrives, in order per trip.
- Every illegal state change is refused, tested as a complete table.

## Day 20: Dispatch, ride PIN, reconnect state

**Done** on 26 December 2026. How it works is in the design notes: [finding a driver](DESIGN.md#finding-a-driver-comuberdispatch), [trips](DESIGN.md#trips-comubertrip), [drivers](DESIGN.md#drivers-comuberdriver-comuberadmin).

**Built**
- **Search:** the rider's hexagon and its neighbours in one atomic read, only drivers who are online, approved, free, of the right tier and seen in the last 30 s.
- **Ranking** of the ten best by driving time from OSRM.
- **Offers** one driver at a time over gRPC: lock for 15 s, released only by its owner. Declined, timed out or offline: the next driver. Nobody left: a wider search, then a clear "no driver found".
- **Two guards against double booking:** the lock in Redis and, because a lock can expire or be lost, unique columns in Postgres: one open offer and one running trip per driver. The second one decides.
- **Ride PIN:** 4 digits, calculated from the trip with a secret key and stored nowhere, so nothing can lose or leak it. 5 attempts, then the rider asks for a new one. Shown to the rider only.
- **Live tracking** (Day 16) is switched on at assignment and off at the end; the stop is repeated until it is acknowledged, and running trips are started again after a Redis restart.
- **Silent drivers:** a driver whose phone has sent nothing for 15 minutes goes offline by itself. The rule must first check that Redis has been up all that time: otherwise a Redis restart would send every driver home.
- **Reconnect state:** an app that comes back gets its current trip and status in one answer, so nothing missed on the way matters.

**Protects against:** one driver on two trips; two drivers for one rider; offers to phones that are gone; the wrong passenger; PIN guessing; an app showing an old state after a tunnel.

**Done when**
- Hundreds of riders book at once around a few drivers: no driver and no trip is assigned twice, also when Redis is restarted in between.
- A whole ride runs live through two gateway pods, from quote to completion.

**Added because the drills asked for it:** after a restart of Redis, drivers on duty, sockets and live positions are restored within seconds instead of up to a minute; after a crash of a core-platform pod, news to the phones goes on after about 13 s instead of 45; support can end a trip that hangs.

## Day 21: Codes by SMS and email, account security

**Done** on 27 December 2026. How it works is in the design notes: [accounts and tokens](DESIGN.md#accounts-and-tokens-comuberauth), [messages](DESIGN.md#messages-comuberauthmessage).

**Built**
- **Codes over Kafka:** the request answers 202 at once; one worker per channel sends. Kafka carries only a request ID and the expiry; code and address stay encrypted in Redis.
- **Two channels, both free:** email through Mailpit locally and Brevo for real inboxes; a Telegram bot in place of SMS. A paid SMS service can be added behind the same interface. If a provider fails, the next one is tried.
- **Email addresses** stored like phone numbers: HMAC for lookup, encrypted for sending. Phone and email are each proven with their own code.
- **Rules:** a repeated request sends the same code after 30 s, late requests are dropped, each code is sent once per channel, only real mobile numbers are accepted, a failed request does not use up the user's quota.
- **Accounts:** forgotten password, deleting the account, "log out everywhere", immediate end of tokens and sockets on suspension or password change, a second factor for admins.

**Protects against:** a slow provider holding up sign-up; codes readable in Kafka or in logs; codes used twice; SMS fraud; a stolen token that still works after a ban; a stolen admin password.

**Done when**
- One request puts a code in the Mailpit inbox and in Telegram; with one channel down the other still arrives.
- Kafka, Redis and the logs are searched after a test run: no code, phone number or address in readable form.
- Old records really leave the topic after its short retention, also while new ones keep arriving.

**Found on the way:** every look at a driver's history lost one database connection for good (Day 18, unnoticed because no test looked 20 times). Fixed; every integration test now checks that all connections are back, and an alert watches for it. Rows that Postgres refuses are no longer written into the logs with names in them.

**Open, because it needs the user:** the Telegram bot and Brevo are tested against stand-ins only until their free logins are in `infra/.env`. Everything else works without them.

## Day 22: Payments, ledger, history

**Done** on 27 December 2026. How it works is in the design notes: [payments](DESIGN.md#payments-comuberpayment), [history](DESIGN.md#history-receipts-earnings-comubercommondbreadreplica).

**Built**
- **Payments** started by the trip's event: one charge per trip, whatever is repeated. A simulated payment provider that answers late, twice, wrongly or not at all.
- **Webhooks:** signature checked on the raw body, older than 5 minutes refused, each one processed once.
- **Ledger:** charge, platform fee, tax and driver earnings as balanced entries in one transaction; refunds and cancellation fees as new entries, never as edits.
- **Reconciliation:** a daily job compares trips, provider and ledger and reports every difference.
- **History:** trips, receipts and earnings, page by page. **Ratings** after the trip.
- **Read replica** for history, with a rule that a user always sees their own latest change; if the replica is down or far behind, the main database answers.

**Protects against:** charging twice; forged or replayed webhooks; money that appears or disappears; rounding errors; heavy history queries slowing down bookings.

**Done when**
- Every message and every webhook delivered three times and out of order: one charge, and all accounts add up to zero.
- With the replica stopped, history still works.

**Shown by**
- `PaymentsIT` and a load test with 2,000 trips, every event and every webhook three times in random order: 2,000 charges, sum of all accounts zero.
- The app killed while the provider worked, the provider stopped, Postgres and Kafka frozen, the replica stopped: each trip paid once, history kept working.

**Found on the way**
- After an outage of the provider that lasted longer than a few seconds, no payment would have been sent again until a restart: the worker looked at the state of the circuit breaker, which only changes when somebody asks for permission. The load test showed it; there is a test for it now.
- With a second reader of `trip.events`, each replay of the dead letters would have doubled those that still fail. A replayed record now names the reader it is for.
- The first rate limit for webhooks (600 a minute) refused most of them in the load test; now 6,000.

**Left out, because it needs a real provider and a registered business:** payouts to drivers, saved cards.

## Day 23: Safety, tracing, service goals

**Done** on 27 December 2026. How it works is in the design notes: [safety](DESIGN.md#safety-comubersafety), [tracing](DESIGN.md#tracing-comubercommontracing-internaltracing), [service goals](DESIGN.md#service-goals).

**Built**
- **RideCheck:** leaving the route, a long stop, a possible crash. Each must last a moment before it counts, so a traffic light is no emergency. The rider is asked, ops gets an alert.
- **Fraud signals:** the same rider and driver again and again, trips that do not move, routes that do not fit the map. They flag a case for a person and block nobody by themselves.
- **Masked calls:** an interface with a local stand-in, since real number masking costs money.
- **Tracing** with OpenTelemetry through Envoy, Go, Java, gRPC and Kafka: one ride is one trace in Jaeger, without personal data.
- **Service goals** (SLOs) for booking, dispatch, live position, payment and login, with alerts on how fast the error budget is used up. Alerts for the partition runway, relay delay and dead letters.

**Protects against:** nobody noticing a rider in trouble; fake rides for bonuses; long searches for the slow step; alarms that cry wolf.

**Done when**
- Recorded rides, normal and dangerous, are played back: all dangerous ones are found, no normal one is flagged.
- One trace shows a ride from the tap to the payment.

**Shown by**
- `RidePlaybackIT`: 480 normal rides (red lights, traffic jams, detours, bad GPS, dropped phones), nobody asked; 360 dangerous ones, all found.
- A load test with 2,000 rides at once and 300,000 positions: exactly the 40 rides in trouble were found.
- `RideTraceIT`, and a real ride through Envoy: one trace over three programs and Kafka, without a name, number, place or user ID in it.
- Jaeger, OSRM and the app stopped, Postgres and Kafka frozen, during rides and at the moment of a crash: no case lost, no ride disturbed.

**Found on the way**
- One wrong position started the five minutes of a long stop again: 24 of 60 such rides were found late or never. Now a car has moved when three positions in a row say so.
- A pothole just before a deploy or an outage of Kafka looked like a crash, because nothing came after it. Now Redis is asked whether the phone has said something since.
- Envoy would have written addresses of clients, their programs and whole URLs into the traces, and an app could have decided what is recorded by sending a trace header. Both are stopped at the edge and tested.
- A driver whose ride ended while everybody's state was being renewed (once a minute) was written down as busy again, and got no ride until the next minute. Found by running all integration tests in reverse order; built on Day 17.
- The search for a driver was measured only from the moment it began. How late it began, the part a rider notices when pods are missing, was not in any number.

**Left out, because it needs a paid service:** real masked calls. The stand-in connects nobody and does not start in production.

## Day 24: Hardening and security tests

**Done** on 27 December 2026. How it works is in the design notes: [security](DESIGN.md#security), [secrets](DESIGN.md#secrets), [checks on every push](DESIGN.md#checks-on-every-push-githubworkflows); and in [KEYS.md](KEYS.md).

**Built**
- **Images** for both services: small, not running as root, read-only file system, no shell where possible, scanned.
- **Encryption and identity inside the network:** mTLS between core-platform and gateway, TLS for Postgres and PgBouncer, users with passwords and only the rights they need for Redis and Kafka, a database user for the app that can neither change the schema nor edit the ledger.
- **Keys:** token signing keys and encryption keys can be changed without logging anyone out.
- **Closed doors:** only Envoy is reachable; admin tools have logins; security headers; a production profile that refuses to start with any development shortcut.
- **Security test suite**, run in CI: every endpoint with another user's IDs, with extra fields, with changed quotes, PINs and tokens, without a token, with the wrong role; logs, Kafka and Redis searched for secrets and personal data.

**Protects against:** someone who already got into the network; one leaked password opening everything; a development shortcut in production.

**Done when**
- The whole stack starts with the production profile, and every test of Days 1–23 passes against it.
- A new endpoint without an access test fails the build.

**Shown by**
- 493 Java tests, in the usual order and in reverse, against Postgres, PgBouncer, Redis and Kafka with certificates and the rights of production; all Go tests with the race detector, and again against the real Redis and Kafka.
- The production profile started with its stand-ins, here and on GitHub: 98 checks of the services (94 there, without a road map), and `make audit`: 82 attacks and searches, none got through. A whole ride with two phones is part of it. On the laptop's setup 109 and 79.
- `EveryEndpointIT`: an endpoint taken out of its table fails the build, and so does one that lets in too many.
- The keys for tokens, personal data and prices of the running system were changed: whoever was logged in stayed logged in, and every phone number was written again with the new key.
- About fifty protections were taken out one at a time (Java, Go, Envoy, alert rules, rights in the running stack): a test or the audit noticed each. Four needed a better test first.
- Fourteen drills, stopping or freezing one part after the other: with Redis away people stay logged in, without Postgres the answer is an error after about 2 s, and everything came back by itself.

**Found on the way**
- All CAPTCHA checks shared one connection (HTTP/2). When it hung, every later check waited for an answer that could not come, for minutes, and nobody could sign up. Now a hanging connection costs one call. The same went for messages, payments and routes.
- A deleted account could not be written again with a new key, because nothing is left in it to read. The old key could never have been removed, and an alert would have asked for a lost one. No test had a deleted account in it; changing the keys of the running system showed it.
- The first request for a code after a start had to open an encrypted connection to Kafka first and could end in an error. Now each pod sends one ticket for nobody when it starts.
- A client that Spring makes for itself, for questions about Kafka, still spoke without encryption. It took the first bytes of the answer for a length and asked for more memory than there was.
- The gateway's new login for Redis may only read whether a driver is on duty. Redis takes it that a script writes every key it is given, and refused: no position was stored and no socket registered. The tests in memory know no rights, and every service said it was well. The gateway's tests against the real Redis showed it. Now `make ride` takes a whole ride with two phones, also as a part of `make audit` and in CI, and says when Redis refuses something.
- With encryption a connection takes longer to open, and Envoy lets only so many requests wait for one. A sudden burst was refused while most places were free. GitHub's smaller machine showed it; now `ENVOY_CPUS=0.5` makes a small machine of any.
- PgBouncer took the usual stop signal for "wait until the last client has gone", the rate limiter's Redis never heard it, and Kafka had 10 s to write 60 partitions to disk. All of them could be killed in the middle.

**Not encrypted, on purpose:** OSRM (public road data, asked without a name), traces, metrics and the counters of the rate limiter. None of them holds personal data, and in the production profile only the services that need them share a network with them.

**Left out, because it needs a domain:** a public certificate for the edge. Envoy shows a self-made one until then. There is also no list of revoked certificates: they live 90 days, and [KEYS.md](KEYS.md#certificates) says what to do about a stolen one.

## Day 25: Load, attacks, chaos, release

**Done** on 28 December 2026. All numbers, also the missed ones, are in the design notes: [load, attacks, outages](DESIGN.md#load-attacks-outages), [backups](DESIGN.md#backups-infrapostgresbackupsh-make-backup). What to do when an alert comes: [RUNBOOKS.md](RUNBOOKS.md). Which test proves what: [PROOF.md](PROOF.md).

**Built**
- **Load tests** in the repository (`make load-test`): phones of our own, written in Go, that log in, hold a socket, book, drive and pay; up to 10,000 sockets. k6 was planned for the API; it makes the attacks now, because a ride needs two phones that listen to each other. Goal: 500 bookings a second and an offer to the driver within 500 ms (p99).
- **Attacks** (`make attacks`): random IDs, login flood, code flood, one key hit by everyone, all at once while people ride. Logged-in riders must not notice.
- **Chaos** (`make chaos`): core-platform, gateway, Envoy, Postgres, PgBouncer, Redis and Kafka killed during rides; Kafka replaced by a new container, and by one with an empty disk; Postgres, its copy, Redis, Kafka, OSRM, the payment provider and the gateway frozen, one after the other.
- **Backups** of Postgres: every change as it happens and a copy each day that only counts after it was restored; `make restore` to any second.
- **Runbooks** for all alerts (74 by now): what it means, what to check, what to do. `make monitoring-verify` fails if one is missing.
- **On GitHub:** backups and attacks with every push, all drills every Monday, the tested images published.

**Protects against:** more people than the platform can serve; a flood that costs riders their places; a broken disk; an alert at night that nobody understands.

**Done when**
- After every drill: no trip assigned twice, no event lost, no money missing, and the system recovers by itself.
- A backup is restored into an empty database and the ledger still adds up.
- Every measured number is in the design notes, including those that miss the goal.

**Shown by**
- Load: with ten bookings a second a driver's phone knows of the ride after 64 ms for half of the riders and 339 ms for 99 of 100, and no request was refused (after a shorter warm-up 423 to 619 ms in four runs). With twenty, as many rides end as begin. 10,000 phones held a socket at once, also when all of them came within 40 seconds.
- Attacks: 9,600 requests from thousands of addresses in a minute, and 95 of 100 bookings still took at most 110 ms. No attacker had a login, a trip or an account afterwards.
- Outages: 16 cases while people ride. 15 recover by themselves; a Kafka that has lost its disk needs `make events-resend`. In the books no ride has two drivers, no event is missing, and every rupee is there.
- Backups: on every push a copy is restored into an empty database, every row of every table is compared, and four kinds of damage are noticed. The running system was given back as it was a minute before rides were deleted (87 s), and after all files of the database were gone (93 s).
- 561 Java and 202 Go tests, and the 100 checks and 82 attacks of `make check` and `make audit`, on every push. Each protection of this day was taken out once; a test noticed each.

**Found on the way** (the drills found more than all tests before them)
- **Overload fed itself.** Envoy gave up after 2.5 s, the service went on working for nobody, the phones asked again, the memory was full after a minute, Java ended and started cold. Now each pod finds out how much it can answer in time and refuses the rest at once.
- **Then nearly everybody got a booking and one ride in four got to its end,** because the later requests of a ride were refused as often as new bookings. Now whoever is on a ride comes first.
- **Everybody waited for the log.** 268 threads stood in line to write one line each to the console, some for two minutes. Now one thread writes, and nobody waits.
- **After an outage everything that had waited came at once,** failed together and came again together; riders waited two minutes for a search that takes 40 ms. Now it begins with a few and doubles while that goes well.
- **Circuit breakers counted calls, not time.** At a thousand calls a second, a pause of half a second in our own program looked like a broken Redis.
- **A login flood with a new address and phone for every try** never reached the limits per phone and per address, and kept the CPU busy with checking passwords. Now all failures together count too, and so do the tries nobody had time for.
- **When the signing keys could not be fetched, phones were told "you are not logged in".** They would have thrown a good login away. Now the answer is "try again in a moment", in Envoy and in the gateway, and a gateway without any key asks again after 1 s instead of 30.
- **Requests that never end:** 64 of them, sent slowly, took every place there is for logins. Now Envoy waits for the whole request first, for 10 s at most.
- **After a crash of Redis nobody found a driver for a minute,** and the drill was green, because it allowed 90 s. The gateway found its dead connections one at a time, core-platform's Redis client waited longer after each failed try, and the circuit breaker tried only every 5 s. Now the drill measures the longest pause and allows two to three times what was measured.
- **An update of Kafka would have lost events and with them payments.** Since the first day its data was in the container, and the volume beside it was empty. Killing Kafka did not show it, because a killed container comes back with its files. Now a drill gives it a new container while people ride, and `make check` looks into the volume.
- **A ride waited 25 times for the disk.** More than half of it was for notes like "I am looking at this trip now". Now only what somebody was promised waits: bookings, the steps of a ride, money.
- **Memory:** an open phone costs Envoy about 97 KB, so its container was full long before its limit of connections; Linux would have ended it, and every connection with it. Now it takes no new ones when memory runs short. And no container that answers people may be moved to disk: Java looked through its memory there, and everybody waited 12 s.
- **The test for damaged backups proved less than it said:** the packing program noticed the damage first, so Postgres' own checksums were never tried. Taking them out went unnoticed. Now a copy is also damaged before it is packed.
- **Ten thousand phones at once were never all connected.** Envoy began 4,096 encrypted connections at a time and gave each one second; a busy gateway finished hardly any of them, and the phones came again. Now it begins 256 and gives them three, and phones wait longer before they try again.
- **A Kafka with an empty disk would have stopped payments for good:** the listeners ended for ever at the first "you may not", and the gateway sent positions to a topic that was gone. The first two drills were green and wrong, because the new container had got the old disk.
- **And the first cure stopped the whole service, but only on a machine with two CPUs.** Spring lets a refused listener try again, but Kafka's own client never waits for anything after that. Two such listeners on virtual threads took both CPUs away from all requests. The laptop has eight, so only GitHub's machine showed it. Now a refused listener is replaced by a new one, each has a real thread of its own, and every drill ends with the question whether core-platform is at rest.

**Missed:** 500 bookings a second, on one CPU core. What it would take is [calculated from the measurements](DESIGN.md#would-it-hold-millions).

## Where every topic of the 47-day plan went

| Topic | Was | Now |
|---|---|---|
| OTP over Kafka, SMS and email | 17 | 21 |
| Staggered reconnects | 18 | 17 |
| Spare day | 19 | gone |
| OSRM; circuit breaker for it | 20–21 | 17 |
| Quote tokens | 22 | 18 |
| Surge and smoothing | 23–24 | 18 |
| Two-level cache, one computation per key | 25 | 18 |
| Dispatch: search, ranking, locks | 26–28 | 20 |
| Trip state machine, access checks | 29 | 19 |
| Outbox relay | 30 | 19 |
| Ride PIN | 31 | 20 |
| Dead-letter topics | 32 | 19 |
| Payments, webhooks, ledger | 33–34 | 22 |
| Read replica | 35 | 22 |
| Safety, collusion, masked calls | 36–37 | 23 |
| Tracing; service goals and alerts | 38–39 | 23 |
| Load and attack tests, chaos | 40–45 | 25 |
| Reconnect state | 43 | 20 |
| Security and log audit, hardening, mTLS | 46–47 | 24 |
| Runbooks | 47 | 25 |

Needed, but without a day in any earlier plan; now scheduled:

| Topic | Day |
|---|---|
| Driver sign-up, KYC decisions, going online, suspension, audit log | 17 |
| CI with secret and vulnerability scans | 18 |
| Cancelling, and ending trips nobody accepts | 19 |
| Forgotten password, account deletion, ending tokens at once, second factor for admins | 21 |
| Refunds, reconciliation, history, ratings | 22 |
| Restricted database user, Redis and Kafka logins, key rotation | 24 |
| Backups with a tested restore | 25 |

Comments in the migrations `V1` and `V2` still name days of the old plan. They stay: Flyway compares a checksum of the file, so editing an applied migration would stop core-platform from starting.

## What this project cannot prove

- **Real SMS** costs money and in India needs a registered sender (DLT). Telegram stands in.
- **Real payments and masked calls** need a business account. Both are simulated behind an interface.
- **Large numbers:** everything runs on one computer, load generator included. The results show what one copy of each service can do, not that millions of users were served. [What that would take](DESIGN.md#would-it-hold-millions).
- **Failover of the data stores:** Redis and Kafka run as one node each. The tests show how the services behave without them, not how a cluster changes its leader.
- **An independent audit:** the security tests are our own. Before real users, someone else must try to break in.
