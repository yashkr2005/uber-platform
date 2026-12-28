# Runbooks

What to do when an alert arrives. Each alert has a chapter with its name, and the mail links
to it. For somebody who did not build the platform and has just been woken up.

- [The first three minutes](#the-first-three-minutes)
- [What happens by itself](#what-happens-by-itself)
- [Tools](#tools)
- Alerts: [availability](#availability), [Postgres](#postgres-and-pgbouncer), [Redis and Kafka](#redis-and-kafka), [Envoy](#envoy), [core-platform](#core-platform), [trips](#trips), [accounts and codes](#accounts-and-codes), [payments](#payments), [disk](#disk), [backups](#backups), [location-gateway](#location-gateway), [safety](#safety), [security](#security), [service goals](#service-goals)
- Procedures: [give the database back](#give-the-database-back), [after a restore](#after-a-restore), [Kafka has lost its data](#kafka-has-lost-its-data), [go back to the version before](#go-back-to-the-version-before)

## The first three minutes

1. **Is a person in danger?** `UrgentCaseWaits` and `RidesNotWatched` come before everything else.
2. **Several alerts at once usually have one cause.** Take the lowest one in this list, because the ones above follow from it:
   Postgres → Redis → Kafka → core-platform → location-gateway → Envoy.
3. `docker ps -a --filter name=uber-` shows what is not running or not healthy.
4. `make check` asks every service about 100 questions, and names what is broken. It changes nothing.
5. Dashboard [Overview](http://localhost:3000/d/overview) shows since when.
6. Did it begin with a new version? Then [go back](#go-back-to-the-version-before) first and look for the reason afterwards.

**critical**: people are affected now. **warning**: they soon will be; it can wait until you are awake, but not until next week.

Restarting is safe for every service here: whatever was promised to somebody is in Postgres, and what was
interrupted goes on. It also removes the evidence, so save the log first: `docker logs uber-<service> > /tmp/<service>.log 2>&1`.

## What happens by itself

Before you repair something: most things come back on their own once the cause is gone.
`make chaos` tries it out: it kills and freezes all of these while people ride, and checks the
books afterwards.

| Away | Still works | Does not | Comes back by itself |
|---|---|---|---|
| Postgres | open sockets, positions on the map | bookings, logins, ends of rides | yes: waiting events, payments and searches go on |
| Postgres replica | everything; history comes from the main database | nothing | yes, unless it was away for too long: [ReplicaNotUsed](#replicanotused) |
| Redis | rides that are going on, bookings, payments | logins, finding drivers, positions on the map | yes. It keeps nothing on disk: people whose session is lost log in again |
| Redis of the rate limits | everything | global limits (the local ones still hold) | yes |
| Kafka | bookings, offers, rides | codes, news on phones, payments, surge | yes: events wait in the table `outbox_events`, positions in memory for a while |
| location-gateway | bookings | offers and positions. Phones connect again by themselves | yes |
| OSRM | everything, with estimated distances | "left the way" of the safety check | yes |
| Payment provider | rides; payments wait | paying | yes: orders are repeated with the same ID, nobody pays twice |
| Jaeger, Prometheus, Grafana | everything | seeing it | yes |

## Tools

| | |
|---|---|
| `make check` | asks every service whether it works |
| `make ride` | takes a whole ride with two phones that exist only for it: does it work for users? |
| `docker logs --since 15m uber-core-platform \| grep NAME` | one event of a log; every line is JSON with a `trace_id` |
| Jaeger, `http://localhost:16686` (development profile) | one request through all services |
| `make psql`, `make redis-cli` | the databases, as administrator. Read first, write last |
| `docker inspect -f '{{.State.OOMKilled}} {{.RestartCount}}' uber-<service>` | was it killed because of its memory? |
| `make backup-list` | to which moments the database can go back |

Requests of operations staff (`/api/v1/admin/…`) need the login of an admin: `make admin-create`.

---

## Availability

### ComponentDown

**Means:** a store, Envoy or a part of the monitoring does not answer Prometheus. Which one is in `job`.
**Look:** `docker ps -a --filter name=uber-<job>`, then the last lines of its log. `Restarting` with exit code 137: too little memory.
**Do:** `docker restart uber-<job>`: `start` does nothing with one that still runs and does not answer. Its data is in a volume and survives. If it does not start, the log says why; a full disk is the most common reason: [DiskNearlyFull](#disknearlyfull).

### ServiceDown

**Means:** core-platform or location-gateway was running and has stopped. Without core-platform nobody can book; without the gateway no phone gets an offer.
**Look:** `docker logs --tail 50 uber-core-platform`. Exit code 2 and `config_invalid`: a setting is wrong, and the line names it. `OOMKilled`: see [memory](#corerefusingrequests).
**Do:** `docker restart uber-core-platform`. It starts in half a minute and continues every ride where it was. If it stops again, [go back to the version before](#go-back-to-the-version-before).

### DatastoreUnreachable

**Means:** the exporter works, but the database behind it does not let it in: it is down, full, or refuses the password.
**Look:** `make check`; the chapter of that database tells whether logins work.
**Do:** start it. If only the login fails, `docker start -a uber-db-roles` gives all database logins the passwords of `infra/.env` again.

---

## Postgres and PgBouncer

### PostgresConnectionsHigh

**Means:** over 80 % of the 200 connections are used. At 100 % nobody gets in, not even you.
**Look:** `SELECT usename, application_name, state, count(*) FROM pg_stat_activity GROUP BY 1, 2, 3 ORDER BY 4 DESC;` The app comes through PgBouncer and can use 45 at most (and 10 of its copy), so somebody else has them.
**Do:** end the ones that do not belong there: `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '…' AND state = 'idle';`

### PostgresDeadlocks

**Means:** two transactions waited for each other, and Postgres broke one off. The user got a 503 and tried again; nothing is half done.
**Look:** `docker logs uber-postgres | grep -A4 'deadlock detected'` names both statements.
**Do:** nothing tonight if it stays at a few. In the code, both must lock their rows in the same order.

### PostgresLongTransaction

**Means:** something has been open for over a minute. It holds locks and one of the few connections, and stops Postgres from tidying up.
**Look:** `SELECT pid, usename, state, now() - xact_start AS since, left(query, 100) FROM pg_stat_activity WHERE xact_start < now() - interval '1 minute' ORDER BY xact_start;`
**Do:** `SELECT pg_cancel_backend(<pid>);` for a query, `pg_terminate_backend` for `idle in transaction`. A daily copy (`uber_backup`) may take longer: leave it alone.

### TripPartitionsEnd

**Means:** trips are kept in a table for each month, and the ones for the coming months are missing. On the first day without one, nobody can book. A job makes three months ahead every night, so it has failed for weeks.
**Look:** `trip_partitions_ensure_failed` in core-platform's log.
**Do:** `make psql`, then `SELECT ensure_monthly_partitions('trips');` That solves it for three months; then find out why the job fails.

### PgBouncerClientsWaiting

**Means:** all connections to the database are busy, and requests queue for one. After 2 s they get a 503.
**Look:** what are the connections doing? `SELECT state, wait_event_type, left(query, 80), count(*) FROM pg_stat_activity WHERE usename = 'uber_app' GROUP BY 1, 2, 3 ORDER BY 4 DESC;` `Lock` in the second column: many wait for one.
**Do:** end the one that blocks: `SELECT pg_blocking_pids(pid), pid, left(query, 80) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid)) > 0;` A larger pool only moves the queue into the database.

### ReplicaNotUsed

**Means:** the copy of the database is away or more than 5 s behind. History, receipts and earnings are read from the main database, a few at a time. Nobody notices, but there is no spare.
**Look:** `docker logs --tail 20 uber-postgres-replica`.
**Do:** `docker restart uber-postgres-replica`. If the log says `requested WAL segment has already been removed`, it was away for too long: `make replica-rebuild` copies everything anew.

---

## Redis and Kafka

### RedisMemoryHigh

**Means:** at 100 % every write fails: no logins, no positions. Nothing is thrown away silently, on purpose: a lost lock would be worse.
**Look:** `make redis-cli`, then `MEMORY STATS`; `docker exec` with `redis-cli --bigkeys` finds what grew. Usual suspects: positions of one city, sessions after an attack on the logins.
**Do:** raise `maxmemory` for now (`CONFIG SET maxmemory 800mb`, and the container's limit with it), then find out which key has no end. `FLUSHALL` ends all logins and takes all drivers off the map until they reconnect: only as the last resort.

### KafkaConsumerLagHigh

**Means:** a reader is over 10,000 messages behind. What depends on it comes late: `payments`, `trip-push` (news on phones), `safety`, `surge`.
**Look:** dashboard Kafka: is the line flat (the reader stands still) or falling (it catches up)? core-platform's log for the name of the group.
**Do:** falling: wait. Standing still: restart core-platform. Rising although it works: more pods, up to 12, one for each partition.

### KafkaUnderReplicated

**Means:** a partition has fewer copies than it should. If the broker that has the last one is lost, so are its messages.
**Look:** `docker ps` for the broker, its log for a full disk.
**Do:** start the missing broker. It catches up by itself.

### DeadLetters

**Means:** a message could not be processed after several attempts and was put aside, so that the ones behind it can go on. Something for somebody has not happened yet: a payment, a code, a piece of news.
**Look:** `record_moved_to_dead_letter_topic` in core-platform's log has the reason and the place.
**Do:** remove the reason, then `make dlt-replay TOPIC=trip.events` (the name without `.DLT`). Every reader recognises what it has already done, so doing it twice does no harm.

---

## Envoy

### EdgeErrorRateHigh

**Means:** more than 5 % of all requests end with an error of ours. People see it.
**Look:** `docker logs --since 5m uber-envoy | grep '"http_status":5'`. `response_flags` says who failed: `UF`, `UH` no backend, `UT` too slow, `UO` too many at once, `UPE` the backend and Envoy do not understand each other; `-` the service itself answered so.
**Do:** `UF`, `UH`: is the service in `upstream_cluster` running? `UT`: [CoreLatencyHigh](#corelatencyhigh). `UO`: [EdgeSheddingLoad](#edgesheddingload). `UPE`: a change in `infra/envoy/envoy.yaml` or in Tomcat's settings; go back.

### EdgeSheddingLoad

**Means:** more requests are in flight than the circuit breaker allows (192 for rides, 64 for logins), and Envoy refuses the rest. That protects the ones that are being worked on. For `location_gateway`: more than 256 phones wait for a new connection at the same moment, as after an outage of the phone network.
**Look:** dashboard core-platform: is it slow, or are there simply many more requests? Dashboard Edge: from few addresses (an attack) or from many?
**Do:** slow: see [CoreLatencyHigh](#corelatencyhigh). Many: more pods. Do not raise the limit alone; it only lets the queue grow behind it. Phones that come back at once: wait. They try again by themselves, and "Open WebSockets" must rise; 10,000 took 1 min 48 s.

### RateLimitNotEnforced

**Means:** the service that counts requests per user does not answer within 100 ms, so requests pass uncounted. The local limit of each address still holds.
**Look:** `docker logs --tail 20 uber-ratelimit`, `docker ps` for `uber-redis-ratelimit`.
**Do:** start the one that is missing. While it is away, watch the logins: guessing passwords is easier now, though every account still locks itself.

---

## core-platform

### CoreLatencyHigh

**Means:** the slowest 1 % take longer than a second; at 2.5 s Envoy gives up.
**Look:** dashboard core-platform from the top: database pool full, Redis breaker open, pauses for tidying up memory (GC), CPU? Then Jaeger: the slowest request shows the step that takes the time.
**Do:** the step decides. Database: [PgBouncerClientsWaiting](#pgbouncerclientswaiting). Redis: [CoreRedisBreakerOpen](#coreredisbreakeropen). CPU: more pods.

### CoreRefusingRequests

**Means:** core-platform answers later than 1 s and therefore takes fewer requests at a time; the rest get a 503 `OVERLOADED` with "try again in 1 s" (3 to 10 s for new rides). Without that it would take on more than it can finish, and fall over. The app is protecting itself, so do not switch it off.
**Look:** `kind`: `new_rides` (prices and bookings) are refused first, so that rides that are going on get to their end. That also happens when the search for drivers is more than 2 s late (`dispatch_overdue_seconds`, dashboard trips); then look at [the search](#dispatchoverdue) first. `rides` as well: it is serious. `logins` have separate places, so an attack on them does not stop rides. Then as in [CoreLatencyHigh](#corelatencyhigh). Memory: `docker stats --no-stream uber-core-platform`.
**Do:** remove what is slow. If nothing is: more pods. The limit rises again by itself.

### LogLinesLost

**Means:** more log lines were written than could be saved, and the least important ones were dropped. Requests do not wait for the log.
**Look:** which message repeats itself? `docker logs --since 5m uber-core-platform | grep -o '"message":"[^"]*"' | sort | uniq -c | sort -rn | head`
**Do:** stop its cause. If the machine is out of CPU, that is the real problem.

### CoreDatabasePoolExhausted

**Means:** requests wait for a database connection inside core-platform (it has 20).
**Look:** the same query as for [PgBouncerClientsWaiting](#pgbouncerclientswaiting). If Postgres has little to do, the app holds connections while it waits for something else.
**Do:** as there. If Postgres is idle, restart core-platform and tell the developers which requests were running (Jaeger).

### CoreDatabaseConnectionsLost

**Means:** connections are taken and never given back. When all 20 are gone, the pod stands still.
**Look:** does the number on the dashboard rise step by step over hours?
**Do:** restart core-platform; that buys hours. `SPRING_DATASOURCE_HIKARI_LEAK_DETECTION_THRESHOLD=10000` makes the log name the code that took them.

### CoreRedisBreakerOpen

**Means:** Redis fails or is too slow, and core-platform has stopped asking it for a moment. Nobody can log in, no driver is found. Rides that are going on continue.
**Look:** `docker ps` for `uber-redis`; its memory ([RedisMemoryHigh](#redismemoryhigh)); `make redis-cli`, then `SLOWLOG GET 5`.
**Do:** `docker restart uber-redis`. The breaker closes within seconds. Redis starts empty: people log in again, drivers are back on the map with their next position.

### RoutesEstimated

**Means:** the road map does not answer. Prices and arrival times come from the straight line: still fair, less exact.
**Look:** `result`: `timeout`, `error` or `busy`. `docker logs --tail 20 uber-osrm`.
**Do:** `docker restart uber-osrm`. If the map files are damaged: `make osrm-map` (about 7 minutes).

### DriversAboutToDisappear

**Means:** drivers count as "on duty" for 5 minutes, and a job renews that. It has not run for 3. In 2 minutes nobody can be found.
**Look:** `redis_round_failed_will_retry` in core-platform's log.
**Do:** it needs Postgres and Redis; repair the one the log names. If both are fine, restart core-platform.

### SurgeOff

**Means:** prices do not follow the demand; every price is the normal one. Riders like it. In busy places cars become scarce.
**Look:** `surge_supply_unknown`: no positions arrive; see [PositionsNotReachingKafka](#positionsnotreachingkafka). `surge_round_failed`: Postgres or Redis.
**Do:** repair that. Surge begins again carefully, 0.2 every half minute.

---

## Trips

### OutboxStuck

**Means:** events of trips wait in the database and do not reach Kafka: news on phones, payments and mails are late. Nothing is lost.
**Look:** `SELECT status, count(*), min(created_at), max(last_error) FROM outbox_events GROUP BY 1;`
**Do:** start Kafka. The rest goes on by itself, in the right order. It runs, and `last_error` says `TimeoutException`? Then the topics are missing: [Kafka has lost its data](#kafka-has-lost-its-data).

### DispatchOverdue

**Means:** somebody has booked, and for over 30 s nobody has looked for a driver.
**Look:** `dispatch_round_failed`, `dispatch_step_failed` in core-platform's log.
**Do:** Postgres or Redis, if the log names one: dashboard Trips, panel "Searches", then shows that only 4 searches at once are allowed instead of 50, and it rises by itself as soon as they succeed. If the log is quiet, all workers are busy: more pods. A restart is safe: the search is in the database and goes on.

### NobodyFindsADriver

**Means:** most bookings end without a driver.
**Look:** dashboard Trips: are offers made? None: no drivers online (dashboard Prices), or the gateway does not reach them ([GatewayNotReachable](#gatewaynotreachable)). Made but `expired` or `not_reached`: phones do not show them. `declined`: the price is too low for drivers.
**Do:** as above. At four in the morning it can simply be true.

### TripNeverEnds

**Means:** a ride has been going on for over six hours. The rider cannot book another, the driver gets no offers.
**Look:** `SELECT t.trip_id, t.rider_id, t.driver_id, t.status, t.created_at FROM active_trips a JOIN trips t USING (trip_id) WHERE a.trip_created_at < now() - interval '6 hours';`
**Do:** call the driver. Then support ends it: `POST /api/v1/admin/trips/{id}/end`. Never change the row by hand: the payment and the audit entry would be missing.

### GatewayNotReachable

**Means:** core-platform cannot give offers and news to location-gateway, so they do not reach phones. Drivers do not hear about rides.
**Look:** `gateway_call_failed` in core-platform's log has address and code.
**Do:** `UNAVAILABLE`: start the gateway. `DEADLINE_EXCEEDED`: it is overloaded. `UNAUTHENTICATED`: the two have different `GATEWAY_GRPC_TOKEN`; restart both with the same `infra/.env`.

### TripNewsLate

**Means:** "your driver is here" arrives late. The app shows the right state as soon as it is opened.
**Look:** is core-platform's reader `trip-push` running (dashboard Kafka)?
**Do:** it waits while Postgres or Redis is away. If both are there, restart core-platform.

### ManyInvalidQuotes

**Means:** somebody books with prices we have not signed.
**Look:** did it start with a release or with a change of `QUOTE_SIGNING_KEY`? Then pods have different keys. Otherwise: from one user or address?
**Do:** different keys: start all pods with the same settings. An attack: nothing is lost, every such booking is refused; block the account (`POST /api/v1/admin/users/{id}/block`).

---

## Accounts and codes

### CodesNotArriving

**Means:** codes by SMS or by mail are not sent. Who has only this way cannot sign up or log in with a new phone.
**Look:** `message_provider_failed` in core-platform's log names provider and reason.
**Do:** `401`: the login in `infra/.env` is wrong or expired. `429`: the quota is used up. The other way still works, so tell support to point people to it.

### MessageProviderFailing

**Means:** one provider refuses messages. If there is a second one, it has taken over, and nobody notices.
**Look:** as above. Brevo: 300 mails a day. Telegram: one message a second to a chat.
**Do:** wait for the next day, or use another account. Never put a new key into the chat or a ticket; it belongs in `infra/.env`.

### CodesWaiting

**Means:** more than 20 codes queue. A code lives for 5 minutes, so soon they arrive too late.
**Look:** dashboard Accounts and codes: how long does the provider take for one message?
**Do:** a slow provider: take it out (remove its login, restart), and the next one is used. core-platform down: [ServiceDown](#servicedown).

### CodeRequestsRefused

**Means:** requests for a code are refused before anything is sent.
**Look:** `queue_down`: Kafka. `budget_empty`: more codes in a minute than all users together may ask for.
**Do:** Kafka: start it. The budget: compare with sign-ups. Many requests and few sign-ups are an attack on our bill; leave the budget as it is. Real growth: raise `uber.auth.otp.sends-per-minute`.

### CaptchaCannotBeChecked

**Means:** Cloudflare does not tell us whether a person or a program is asking, so nobody can sign up. Logins work.
**Look:** www.cloudflarestatus.com. Then our own way out: `docker logs --since 5m uber-core-platform | grep -i captcha`.
**Do:** wait, or repair the network. Do not switch the CAPTCHA off: every code costs money, and the attack comes within the hour.

### LoginsUnderAttack

**Means:** more than 120 logins failed within a minute, all users together. Since then every login needs a CAPTCHA, before the password is even looked at. People who are logged in notice nothing.
**Look:** dashboard Accounts and codes, panel "Logins". `wrong` keeps rising although CAPTCHAs are asked for: the bots solve them. Did our own app start to send a wrong password after a release?
**Do:** usually nothing: the protection is on, and it ends by itself a minute after the attack. Bots that solve CAPTCHAs: lower the limit of `/api/v1/auth/` in `infra/ratelimit/config/uber-edge.yaml`, and block their networks at the provider. A real rush of logins, for example after everybody was logged out: raise `uber.auth.captcha.all-fail-threshold`.

### SomebodyGuessesCodes

**Means:** more wrong codes than right ones. Each code allows five tries, so nobody gets far.
**Look:** a new app release since then? It may send the wrong field.
**Do:** no release: lower the limit of `/api/v1/auth/` in `infra/ratelimit/config/uber-edge.yaml` until it stops.

---

## Payments

First rule: **never create a payment by hand, never delete one.** Every order has an ID, and repeating it is safe. A new one is a second payment.

### BooksDoNotFit

**Means:** last night's comparison of trips, our books and the provider found differences. Somebody has paid too much, too little, or not at all.
**Look:** `GET /api/v1/admin/reconciliations/{day}` lists each with its kind and trip; `GET /api/v1/admin/trips/{id}/payment` shows one.
**Do:** decide each case. `TRIP_NOT_CHARGED`: `make events-resend`, the ride's payment begins by itself. `REFUND_DIFFERS`: [RefundPaidTwice](#refundpaidtwice). Too much: `POST /api/v1/admin/trips/{id}/refund`. The books are never changed, only added to. Then have the day compared again: `make psql`, `DELETE FROM reconciliations WHERE day >= '2026-12-27';` deletes only the reports. That day is compared within five minutes, and each later one five minutes after it. After [a restore](#after-a-restore) differences are expected.

### BooksNotCompared

**Means:** the nightly comparison has not run. Nobody knows whether the books fit.
**Look:** `reconciliation_failed_will_retry` in core-platform's log.
**Do:** remove the reason (usually the provider's list is not there). Missed days are done one after the other.

### PaymentsStuck

**Means:** an order has been open for 15 minutes. The rider sees "payment pending", the driver sees no money.
**Look:** `payment_provider_gave_no_answer` in core-platform's log; the provider's status page.
**Do:** wait for the provider. We ask again by ourselves, less and less often, and at the latest every 15 minutes.

### PaymentProviderFailing

**Means:** calls to the provider fail. Rides go on, payments wait.
**Look:** the HTTP status in the log. `401`: our key. `5xx` or a timeout: the provider.
**Do:** the key: `PAYMENT_API_KEY` in `infra/.env`. The provider: wait.

### ManyPaymentsDeclined

**Means:** cards are refused more often than usual.
**Look:** `SELECT failure_code, count(*) FROM payments WHERE status = 'FAILED' AND created_at > now() - interval '1 hour' GROUP BY 1 ORDER BY 2 DESC;`
**Do:** the same code for all: a setting at the provider; ask them. New accounts with many different cards: fraud; block them.

### PaymentProviderDisagrees

**Means:** the provider reports another amount or result for an order than we have. That must not happen even once.
**Look:** `payment_provider_disagrees` in core-platform's log has the order. Compare it with the provider's own page.
**Do:** change nothing before you know who is right. If `PAYMENT_WEBHOOK_SECRET` could be known to somebody: `make key-change KEY=webhook` ([KEYS.md](KEYS.md)).

### PaymentMessagesRefused

**Means:** messages to our payment address have a wrong signature, are too old, or cannot be read. Payments still arrive, half a minute later: we ask by ourselves.
**Look:** `forged`: a changed secret, or an attack. `too_old`: does `date -u` in the container show the right time? `unreadable`: the provider has a new format.
**Do:** put the right secret in, or correct the clock.

### RefundsGivenUp

**Means:** the bank refused a refund ten times. It is not sent any more, and somebody waits for their money.
**Look:** `SELECT p.trip_id, o.amount, o.currency, o.failure_code, o.ended_at FROM payment_orders o JOIN payments p USING (payment_id) WHERE o.status = 'FAILED' AND o.kind <> 'CHARGE' ORDER BY o.ended_at DESC LIMIT 20;` The reason is usually a card that no longer exists.
**Do:** solve it with the provider, or pay the person in another way. When the reason is gone: `POST /api/v1/admin/trips/{id}/refund/again` with a `note` sends the same money once more. It cannot pay anybody twice.

### RefundPaidTwice

**Means:** the bank said that a refund had failed, another one went out, and then the first one arrived after all. Somebody has more money back than they paid.
**Look:** `refund_paid_twice` in core-platform's log has the payment. `GET /api/v1/admin/trips/{id}/payment` shows both.
**Do:** ask the provider to take one back; write to the person before their bank account changes. Tomorrow's comparison lists it too ([BooksDoNotFit](#booksdonotfit)).

### TripNewsMissed

**Means:** a ride had ended ten minutes ago, and the payments had not heard of it. core-platform looks for such rides every ten minutes and has charged this one. But others read the same news: the phones, the safety team, the reports.
**Look:** [TripsNotCharged](#tripsnotcharged) at the same time? Then the news is only late. Otherwise Kafka has lost it: did the machine crash, was the database [given back](#after-a-restore)?
**Do:** late: nothing here. Lost: `make events-resend`, see [Kafka has lost its data](#kafka-has-lost-its-data). It is always safe: whoever has seen an event ignores it.

### TripsNotCharged

**Means:** finished rides wait to be paid; the reader `payments` is behind.
**Look:** dashboard Kafka, group `payments`.
**Do:** it waits while Postgres is away. Otherwise restart core-platform. Kafka keeps the events for 7 days, so nothing is lost before that.

---

## Disk

### DiskFillsUp

**Means:** less than 15 % is free, or it will be full within three days if it goes on like today. Postgres, its copy, the backups and Kafka share it, and stop together.
**Look:** `docker system df -v`: images, build cache, or a volume? `SELECT relname, pg_size_pretty(pg_total_relation_size(oid)) FROM pg_class WHERE relkind IN ('r', 'p') ORDER BY pg_total_relation_size(oid) DESC LIMIT 10;` for the database.
**Do:** `docker builder prune` and `docker image prune -a` give back what can be made or fetched again. The volume `pg_backups`: what a [restore](#give-the-database-back) has replaced goes after 30 days; `BACKUP_KEEP=3` in `infra/.env` keeps fewer copies. Otherwise a larger disk: `trips`, `payments` and the ledger only grow.

### DiskNearlyFull

**Means:** 5 % is left. When it is full, Postgres stops, and cannot even repair itself at the next start, because that needs room as well.
**Look:** what has grown since yesterday, as above.
**Do:** 1. `docker builder prune -f`, `docker image prune -af`. 2. Not enough? The oldest replaced database: `docker exec uber-postgres-backup ls -t /var/lib/postgresql/data` shows `before-restore-…` and `…-until-…`. They are only there for a restore with the wrong second; delete the oldest. 3. Never delete anything in `pg_data`, `pg_wal` least of all.

---

## Backups

### BackupTooOld

**Means:** the daily copy of the database has not been made. The changes may still be saved ([BackupStreamStopped](#backupstreamstopped) would say if not), but a restore takes longer with every day.
**Look:** `docker logs --tail 30 uber-postgres-backup`; `docker system df` for a full disk.
**Do:** remove the reason, then `make backup`.

### BackupNotProven

**Means:** copies are made, but the last ones could not be restored into an empty database, or their books did not add up. Treat it as "there is no backup".
**Look:** `backup_is_worthless` in the log, and the lines before it: a wrong checksum (the disk), a file of changes that is missing, or a movement of money that is not balanced (then the database itself has a problem).
**Do:** `make backup`; `make backup-test` compares every row. If the disk damages files, copy the volume `pg_backups` to another machine now.

### BackupStreamStopped

**Means:** nobody is saving the changes. If the disk of the database broke now, everything since the last copy would be gone.
**Look:** `docker ps -a --filter name=uber-postgres-backup`, its log.
**Do:** `docker restart uber-postgres-backup`. The database keeps 2 GB of changes for it, so nothing is missing if it comes back in time; if not, it notices and makes a new copy by itself.

---

## location-gateway

### GatewayNearlyFull

**Means:** one pod holds over 85 % of the phones it has memory for. A full one refuses new ones, and Envoy tries another.
**Look:** dashboard location-gateway: all pods, or one? Many phones after an outage come back at once and spread out again.
**Do:** more pods. Or more memory for this one, together with its limit: `GATEWAY_MEMORY` and `GATEWAY_SOCKETS` (52 KB for each phone and 48 MB for itself; it does not start with more than fits).

### GatewayNoSigningKeys

**Means:** the gateway has no public keys to check logins with, so no phone can connect. Those that are connected stay.
**Look:** is core-platform up? It hands them out.
**Do:** start core-platform. The gateway asks again every 30 s.

### GatewayRegistryFailing

**Means:** the gateway cannot write into Redis which phone is connected where. After 60 s other services think that drivers are offline.
**Look:** [CoreRedisBreakerOpen](#coreredisbreakeropen); it is the same Redis.
**Do:** repair Redis. The gateway writes everything again within 2 s.

### DriverLocationsNotStored

**Means:** positions of drivers are not saved. These drivers are no longer found for rides.
**Look:** `location_not_stored` in the gateway's log; Redis' memory.
**Do:** as [CoreRedisBreakerOpen](#coreredisbreakeropen).

### PositionsNotReachingKafka

**Means:** positions wait in the gateway's memory. Surge and the safety check have no new ones; drivers and riders notice nothing.
**Look:** is `uber-kafka` up? `docker logs --tail 20 uber-kafka`.
**Do:** start Kafka. [PositionsLostForKafka](#positionslostforkafka) comes when the memory is full.

### PositionsLostForKafka

**Means:** some positions are gone for good. For surge that does not matter; the safety check may ask a rider "are you all right?" without a reason.
**Look:** `dropped`: Kafka was away longer than the buffer lasts. `failed`: `kafka_positions_failed` in the gateway's log.
**Do:** Kafka as above. A topic that is missing: `docker start -a uber-kafka-init`.

### LiveTrackingFailing

**Means:** riders do not see their car move. The ride itself is fine.
**Look:** `live_tracking_failed` in the gateway's log.
**Do:** Redis. It goes on by itself with the next position.

### GatewayCallsFailing

**Means:** the gateway answers core-platform with errors.
**Look:** `UNAVAILABLE`: Redis. `INTERNAL`: a mistake in the program, `grpc_panicked` in its log.
**Do:** Redis, or [go back to the version before](#go-back-to-the-version-before).

### GatewayCallsWithoutToken

**Means:** somebody calls the gateway's inner port without the secret. That needs a certificate of ours too, so it is one of our services, or somebody who has broken into one.
**Look:** `grpc_token_rejected` in the gateway's log has `caller`.
**Do:** after a change of the token: restart both services. Otherwise as [StrangerInTheNetwork](#strangerinthenetwork).

### ManyImpossibleMoves

**Means:** many positions are refused because no car is that fast.
**Look:** `location_impossible_move` in the gateway's log: one `user_id` or many?
**Do:** one: a program that fakes positions; block the account. Many: a new app release that sends old or swapped coordinates.

---

## Safety

### UrgentCaseWaits

**Means:** a rider has pressed the button, or a car has stopped as in an accident, and for over two minutes no person has looked. **Before everything else.**
**Look:** `GET /api/v1/admin/safety/cases`: the urgent ones come first; the case has the ride, both people and the last position.
**Do:** call the rider. No answer: the driver. No answer from either: the police, with the position (in India 112). Write what you did into the case (`POST …/contacts`) and close it with a reason.

### RidesNotWatched

**Means:** no positions of cars with passengers arrive, so an accident would not be noticed. The button still works.
**Look:** do positions arrive at all? [PositionsNotReachingKafka](#positionsnotreachingkafka), then the reader `safety` on dashboard Kafka, then `rides_not_read` in core-platform's log.
**Do:** repair the first of these that is broken. The last ten minutes are read again, so nothing that began meanwhile is forgotten.

---

## Security

### CertificateExpiresSoon

**Means:** in less than 14 days a service can no longer prove who it is, and the others stop talking to it.
**Look:** `make certs-renew` should run once a week: is it in the crontab?
**Do:** `make certs-renew`. Nobody is cut off.

### StrangerInTheNetwork

**Means:** one of our services knocks at a port where it has no business. After a release that is a mistake; without one, treat that service as broken into.
**Look:** `unknown_caller_refused` or "may not call this port" in the log says who.
**Do:** not a release: stop that container and keep it (`docker stop`, not `rm`), change what it knew ([KEYS.md](KEYS.md)), make a new authority for the certificates, and only then start a fresh one.

### RedisRefusesALogin

**Means:** a service wanted something in Redis that its login does not allow.
**Look:** `make redis-cli`, then `ACL LOG`: who, which command, which key.
**Do:** a new release needs a new right: `infra/redis/users.acl`. No release: as [StrangerInTheNetwork](#strangerinthenetwork).

### PersonalDataUnreadable

**Means:** phone numbers of some users fit none of our keys. They get no codes and cannot be called.
**Look:** was a key changed in the last days?
**Do:** put the old key back into `AUTH_PII_OTHER_KEYS` ([KEYS.md](KEYS.md)) and restart. After a restore of an old database the old key is needed as well.

### KeyChangeStuck

**Means:** the personal data is being written again with a new key, and that does not go on.
**Look:** `pii_reencryption_failed_will_retry` in core-platform's log.
**Do:** remove the reason. Keep the old key until the number is 0.

---

## Service goals

The goals are in the [design notes](DESIGN.md#service-goals). These two alerts look at what users feel, whatever the reason.

### ServiceGoalBurnsFast

**Means:** logins, bookings, the search for drivers, positions or payments fail so often that a month's worth of allowed errors is gone in a day or two.
**Look:** which other alert came at the same time? It is probably the reason. If there is none: Jaeger, `error=true`.
**Do:** its chapter. No reason found within ten minutes and there was a release today: [go back](#go-back-to-the-version-before).

### ServiceGoalBurnsSlowly

**Means:** no outage, but for days a little more goes wrong than allowed.
**Look:** the most frequent error of the last days in the log; what was released before that?
**Do:** put it at the top of the list for tomorrow.

---

## Give the database back

After somebody has deleted what they should not have, or when its disk is gone.

1. **When was everything still right?** Look for the moment in the audit log or in Jaeger. Take a second before it.
2. `make backup-list` shows from when on there are copies.
3. `make restore AT="2026-12-27 18:30:00"` (your time). Without `AT`: everything up to the newest change; that is right for a broken disk.
4. It asks once, stops the app, builds the old state **next to** the present one, checks its books, and only then exchanges them. If something is wrong, it says so and changes nothing. Tried with a small database: about 90 seconds.
5. `make check`, then `make ride`.

The wrong second? The database it replaced is still there (`before-restore-…` in `make backup-list`), and so are the older copies:
`BACKUP_FOLDER=/var/lib/postgresql/data/<…>-until-<…> make restore AT="…"`

The computer itself is gone? Then this only works if the volume `pg_backups` was copied to another place, and `infra/.env` too. Without `AUTH_PII_KEY` names and numbers in it cannot be read by anybody, us included.

### After a restore

What was written after that second never happened for our database, but it did for people:

- **Payments:** the provider still has them. A ride that ends again is not charged again: its order has the same number as the first time, and the provider answers "paid already". What nobody ends again is listed by tonight's comparison ([BooksDoNotFit](#booksdonotfit)).
- **Rides:** who was in one at that second is in one again. `SELECT * FROM active_trips;` and end those that are over: `POST /api/v1/admin/trips/{id}/end` with `"outcome": "COMPLETED"` if the rider was brought there (fare and driver's share as always), without it if not (nobody pays).
- **Logins:** everybody has to log in again. A thief whose login was ended after that second would be back otherwise, and we no longer know who that was. Tokens that were made just before still work for up to 15 minutes.
- **Passwords, blocked accounts:** a password that was changed afterwards is the old one again, and somebody who was blocked is not. The table `admin_audit_log` of the database that was replaced knows the second kind; the log `sessions_ended` with `why` both.
- **Accounts** that were made afterwards do not exist: these people have to sign up again. Deleted ones are back, and must be deleted again: that is their right. The mail provider's list of sent mails ("Your account was deleted") says who.
- **Phones** show old news until the app is opened again.
- **Events** of rides that Kafka had not handed on: `make events-resend` with a time ten minutes before that second.
- A new copy is made by itself. What was replaced is kept for 30 days, then it is deleted: it has names and numbers in it, and takes room.

## Kafka has lost its data

Its disk is broken, or somebody has deleted the volume `kafka_data`. Rides go on. What it had not handed on yet is missing: rides that are over and not paid, news on phones.

1. **Since when?** The first errors in core-platform's log, or the start of the new container: `docker inspect -f '{{.Created}}' uber-kafka`. Take ten minutes before it. Earlier is always right, it only takes longer: whoever has seen an event ignores it, so nobody pays twice and no phone shows old news.
2. Kafka runs again, with an empty disk? Then `make events-resend SINCE="2026-12-28 10:00"` (your time). It makes the topics, and sends every event of a ride since then once more. The database keeps them for 7 days.
3. Are all rides paid? `SELECT count(*) FROM trips t WHERE status = 'COMPLETED' AND NOT EXISTS (SELECT 1 FROM payments p WHERE p.trip_id = t.trip_id);` is 0 after a minute. If not, take an earlier moment.

Gone for good, and nobody misses it: positions of the last two hours, and codes that somebody had just asked for (they ask again). Cases for the safety team are in the database, not only in `safety.alerts`.

## Go back to the version before

Every migration only adds to the database, so the version before still works with it.

```
git log --format='%H %s' -5     # which one was good?
make prod-up IMAGES=ghcr.io/yashkr2005/uber-platform VERSION=<commit>   # the images that were tested then
make check && make ride
```

The last five versions from `main` are there (`docker login ghcr.io` first, they are private). For an
older one, or if its configuration was different too: `git checkout <commit>`, then `make prod-up`
without a version builds it. Both exchange only what is different.

Never undo a migration by hand. If a new column is the problem, the old version simply does not look at it.
