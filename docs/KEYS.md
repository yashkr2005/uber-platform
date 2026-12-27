# Keys and passwords

Every secret of the platform, what it protects, and how to change it. All of them are in
`infra/.env`, which `make env` fills with random values and git ignores. On a server they
come from its secret store, under the same names.

## Changing a key while people use the app

```
make key-change KEY=jwt      # three times, and start the services again after each time
```

| Step | What changes | Why it is a step of its own |
|---|---|---|
| 1 | a new key is made; it is accepted, but not used | the first pod that uses it must find that all others already know it |
| 2 | the new key is used; the old one is still accepted | what was made with the old one a minute ago must go on working |
| 3 | the old key is removed | from here on, whoever has stolen it can do nothing with it |

The script knows which step is next, refuses one that comes too early or before the services
were started again, and never prints a key. All waiting counts from that start. (Step 2 for
`jwt` waits 7 minutes: Envoy asks core-platform for the public keys every 5.)

| `KEY=` | Setting | What it protects | Whoever has it can | Step 3 is possible |
|---|---|---|---|---|
| `jwt` | `AUTH_JWT_PRIVATE_KEY` | logins (access tokens) | be anybody, admins too | after 20 minutes: tokens live 15 |
| `pii` | `AUTH_PII_KEY` | phone numbers and mail addresses in the database | read them, together with a copy of the database | when all users are written again |
| `quote` | `QUOTE_SIGNING_KEY` | prices between the quote and the booking | book at any price | after 5 minutes: quotes live 3 |
| `pin` | `RIDE_PIN_KEY` | the PIN a rider tells the driver | start a ride without the rider | after 2 hours |
| `webhook` | `PAYMENT_WEBHOOK_SECRET` | messages of the payment provider | say that a trip is paid | after 15 minutes. The provider needs the new one between steps 1 and 2 |
| `gateway` | `GATEWAY_GRPC_TOKEN` | calls from core-platform to location-gateway | send ride offers, but only with a certificate of ours too | at once. Has two steps: only the gateway checks it |

Has somebody seen a key? Then step 3 is what counts, and it should not wait: for `jwt`, put
nothing into `AUTH_JWT_OTHER_KEYS` and all access tokens end at once. Nobody has to log in
again: the apps get new ones with their refresh tokens, which are not signed but looked up.

### Personal data (`pii`)

The new key also gets a new number (`AUTH_PII_KEY_VERSION`), which is saved with each user.
From step 2 on, core-platform writes the data of all users again with the new key, some
thousands a minute, while everything goes on. Dashboard 13 shows how many are left, and step
3 is refused until it is none. The first start with a key saves its fingerprint in the
database: a later start with another key under the same number is refused, before a single
row is written that nobody could read.

Backups from before still need the old key: a backup of Tuesday holds the rows as they were
on Tuesday. Keep the old key until the last backup made with it is gone (seven days), in the
secret store and never next to the backups. Someone who takes a backup without the keys gets
trips, prices and names, but no phone number, no mail address and no password.

### The one that cannot be changed: `AUTH_PHONE_PEPPER`

A number is found by a hash calculated with this key, because the number itself is encrypted
differently each time. With another pepper nobody would be found: all logins would fail, and
everybody could sign up a second time. The same fingerprint check refuses such a start.

If it is ever lost or seen by somebody, all hashes have to be calculated again from the
encrypted numbers (which the `pii` key opens), in one step and with logins switched off for
as long as it takes. There is no tool for that. Alone, the pepper opens nothing: it tells
somebody who also has a copy of the database whether a certain number has an account.

## Passwords between our services

These are only used inside, so they are changed with a short restart: delete the line in
`infra/.env`, then `make up` makes a new one, gives it to the server, and starts what uses it.

| Setting | Login | May |
|---|---|---|
| `APP_DB_PASSWORD` | `uber_app` in Postgres, through PgBouncer | read and write rows. Not: change tables, delete users, edit the ledger or the audit log |
| `MONITOR_DB_PASSWORD` | `uber_monitor` | read statistics, no rows of ours |
| `REPLICATION_PASSWORD` | `uber_replica` | copy the database |
| `BACKUP_DB_PASSWORD` | `uber_backup` | copy the database, for the backups. Whoever has it can read every row, so it is as valuable as the database itself |
| `REDIS_PASSWORD_CORE`, `_GATEWAY`, `_MONITOR`, `_LIMITS` | one for each service | only the commands and keys in [users.acl](../infra/redis/users.acl) |
| `REDIS_PASSWORD_ADMIN` | people, through `make redis-cli` | everything |
| `GRAFANA_ADMIN_PASSWORD` | people | the dashboards. Grafana keeps it in its own database: `docker exec uber-grafana grafana cli admin reset-admin-password` |

`POSTGRES_PASSWORD` is the owner of all tables. Only the migrations use it (`core-migrate`),
never a running service. Postgres reads it from the environment only when its data folder is
new, so change it with `ALTER ROLE` in `make psql` and in `infra/.env` together.

## Certificates

Every service has a certificate of its own (90 days), signed by our own authority, whose key
is in the volume `tls_authority` and in no service. `make certs-renew` replaces those with less
than 30 days left without cutting anybody off; run it once a week. Kafka and Redis know who
is calling by them, so there is no password for Kafka at all. An alert comes when one is valid
for less than 14 days.

`CERT_RENEW_DAYS=91 make certs-renew` replaces all of them now. Old ones stay valid until
they end: there is no list of revoked ones. If the key of a service was stolen, make a new
authority: `make down`, `docker volume rm uber-platform_tls_authority`, `make up`.

The certificate that browsers and apps see (Envoy, port 8443) is a self-made one, because
there is no domain yet. With a domain it comes from Let's Encrypt, for nothing.
