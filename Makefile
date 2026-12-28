# Developer commands for the local stack. Run `make` to list them.
COMPOSE_FILE_ONLY := docker compose -f infra/docker-compose.yml
# OSRM starts only once its map exists (make osrm-map).
OSRM := $(if $(wildcard infra/osrm/data/map.osrm.properties),--profile osrm)
COMPOSE := $(COMPOSE_FILE_ONLY) $(OSRM)
# The production profile (infra/docker-compose.prod.yml). STAND_INS=yes adds a payment
# provider that moves no money, a list instead of SMS, and an inbox on this machine.
# COPIES=2 starts each of our two services twice.
PROD := STAND_INS=$(if $(filter yes,$(STAND_INS)),yes,no) $(COMPOSE_FILE_ONLY) -f infra/docker-compose.prod.yml $(if $(filter 2,$(COPIES)),-f infra/docker-compose.two.yml) $(OSRM) $(if $(filter yes,$(STAND_INS)),--profile stand-ins)
# Whatever runs, in either profile.
ANY := STAND_INS=yes $(COMPOSE_FILE_ONLY) -f infra/docker-compose.prod.yml -f infra/docker-compose.two.yml --profile osrm --profile stand-ins
export PATH := $(PATH):$(HOME)/.docker/bin

# Load POSTGRES_USER / POSTGRES_DB for the psql target (file is optional).
-include infra/.env

.DEFAULT_GOAL := help
.PHONY: help env up images prod-up prod-refuses certs-renew key-change ide-certs osrm-map admin-create admin-password down ps logs check ride db-verify replica-rebuild backup backup-list backup-test restore events-resend load-test chaos attacks psql redis-cli sms-code telegram-chat reset core-test core-run dlt-replay proto-lint proto-breaking proto-gen gateway-test gateway-it gateway-vuln gateway-run gateway-call edge-verify monitoring-verify docs-check scripts-check audit dashboards grafana-password secrets-scan vuln-scan

# core-platform is built and run inside the official Maven image (Maven 3.9.16
# on Java 25, the same versions ./mvnw pins), so only Docker is needed on this
# machine. Dependencies are cached in the uber-m2 volume between runs. Every command
# builds in a folder (volume) of its own, not in services/core-platform/target: an
# editor with a Java extension compiles into that one at the same time, and two
# builds in one folder leave half-written classes behind.
MAVEN_IMAGE := $(shell sed -n 's/^FROM \(maven:[^ ]*\).*/\1/p' services/core-platform/Dockerfile)
CORE_DIR  := services/core-platform
STACK_NET := uber-platform_uber-net
MVN_RUN    = docker run --rm -v "$(CURDIR)":/repo -w /repo/$(CORE_DIR) -v uber-m2:/root/.m2 -v uber-target-$@:/repo/$(CORE_DIR)/target

# Protobuf contracts and location-gateway (Go) run inside the official Go image.
# Buf and the Go code generators are installed at pinned versions; downloads
# and build results are cached in the uber-go volume between runs.
GO_IMAGE   := $(shell sed -n 's/^FROM \(golang:[^ ]*\).*/\1/p' services/location-gateway/Dockerfile)
BUF        := github.com/bufbuild/buf/cmd/buf@v1.76.0
GEN_GO     := google.golang.org/protobuf/cmd/protoc-gen-go@v1.36.12
GEN_GO_GRPC:= google.golang.org/grpc/cmd/protoc-gen-go-grpc@v1.6.2
GOVULNCHECK:= golang.org/x/vuln/cmd/govulncheck@v1.11.0
RUFF       := ghcr.io/astral-sh/ruff:0.14.10-alpine@sha256:32dc2ec54b84613805e48195cda8affb8d945df03990478bd3df767ae332888b
SHELLCHECK := koalaman/shellcheck:v0.11.0@sha256:61862eba1fcf09a484ebcc6feea46f1782532571a34ed51fedf90dd25f925a8d
GITLEAKS   := zricethezav/gitleaks:v8.30.1@sha256:c00b6bd0aeb3071cbcb79009cb16a60dd9e0a7c60e2be9ab65d25e6bc8abbb7f
GITLEAKS_ENV := -e GIT_CONFIG_COUNT=1 -e GIT_CONFIG_KEY_0=safe.directory -e GIT_CONFIG_VALUE_0=/repo
GRPCURL    := fullstorydev/grpcurl:v1.9.3
GO_DOCKER  := docker run --rm -v "$(CURDIR)":/repo -w /repo -v uber-go:/go -e GOCACHE=/go/.cache/go-build \
                -e GIT_CONFIG_COUNT=1 -e GIT_CONFIG_KEY_0=safe.directory -e GIT_CONFIG_VALUE_0=/repo
GO_RUN     := $(GO_DOCKER) $(GO_IMAGE)
GATEWAY_DIR:= services/location-gateway
GO_TOOLS   := go install $(BUF) && go install $(GEN_GO) && go install $(GEN_GO_GRPC)

help: ## List the commands
	@grep -E '^[a-z-]+:.*## ' Makefile | awk 'BEGIN {FS = ":.*## "} {printf "  make %-17s %s\n", $$1, $$2}'

env: ## Create infra/.env, or add secrets it is missing (never changes existing ones)
	@scripts/dev/ensure-env.sh

up: env ## Start everything and wait until it is healthy
	$(COMPOSE) up -d --wait
	@# Compose does not restart a container when a file mounted into it changed;
	@# without this, new alert rules would wait for the next restart.
	@docker kill --signal HUP uber-prometheus >/dev/null
	@scripts/dev/restart-changed.sh
	@test "$$(docker wait uber-kafka-init)" = 0 || { $(COMPOSE) logs kafka-init; echo "kafka-init failed"; exit 1; }
	@echo "Stack is up. Kafka topics:"; docker logs uber-kafka-init 2>&1 | awk '/^Kafka topics:/ {t = ""; next} !/^WARNING/ {t = t "  " $$0 "\n"} END {printf "%s", t}'
	@echo "Dashboards: http://localhost:3000 (user admin, make grafana-password)   Alerts and mail: http://localhost:8025"

images: ## Build the images of core-platform and location-gateway, or get published ones: IMAGES=ghcr.io/... VERSION=...
	@# Without the attestations (when and where it was built) the same content is the same image, and
	@# prod-up restarts only what has changed. A variable, because older Compose has no setting for it.
	@# BUILT=yes: they are here already (.github/workflows/drills.yml).
	$(if $(VERSION),$(PROD) pull -q core-migrate location-gateway,$(if $(BUILT),docker image inspect uber/core-platform:local uber/location-gateway:local >/dev/null,BUILDX_NO_DEFAULT_ATTESTATIONS=1 $(PROD) build))

prod-up: env images ## Start everything as in production: images, one open port, no shortcuts (STAND_INS=yes: with stand-ins; COPIES=2: our services twice)
	@# The services started from source (make core-run, make gateway-run) have the same names.
	@for c in uber-core-platform uber-location-gateway; do \
	  case "$$(docker inspect -f '{{.Config.Image}}' $$c 2>/dev/null)" in maven:*|golang:*) docker stop $$c >/dev/null;; esac; done
	$(PROD) up -d --wait --remove-orphans
	@docker kill --signal HUP uber-prometheus >/dev/null
	@scripts/dev/restart-changed.sh
	@echo "Production profile is up: https://localhost:$(or $(PUBLIC_PORT),8443)   Dashboards: http://localhost:3000 (user admin, make grafana-password)"

prod-refuses: env images ## Prove that production does not start with what only pretends to work
	@scripts/security/prod-refuses.sh

certs-renew: ## Replace certificates with less than 30 days left, without cutting anybody off
	@scripts/ops/renew-certificates.sh

key-change: ## Change a secret key without logging anybody out, in three steps, e.g. KEY=jwt (docs/KEYS.md)
	@scripts/ops/change-key.sh "$$KEY"

ide-certs: ## Certificates for a service started in an IDE; prints what to set
	@scripts/dev/ide-certs.sh

osrm-map: ## Build the road map of Bengaluru for OSRM, once (546 MB download, about 7 minutes)
	@infra/osrm/setup-osrm.sh

down: ## Stop everything (Postgres and Kafka data is kept)
	@# rm -v also deletes the throwaway volumes the Kafka/Redis images declare,
	@# which a plain `down` would leave behind on every restart.
	$(ANY) rm -fsv
	$(ANY) down

ps: ## Show containers and their health
	$(ANY) ps -a

logs: ## Follow logs, e.g. `make logs s=postgres`
	$(ANY) logs -f --tail=100 $(s)

check: ## Prove every service works (logins, auth, topics, ports)
	@scripts/dev/check-stack.sh

ride: ## Take one whole ride with two phones through the running stack: sign-up, offer, live position, PIN, payment
	@scripts/dev/ride.py

db-verify: ## Run all migrations + guardrail tests in a rolled-back transaction
	@scripts/db/verify-migrations.sh

edge-verify: ## Test envoy.yaml in a real Envoy against stub backends
	@scripts/edge/verify-envoy.sh

monitoring-verify: ## Test the alert rules and check the monitoring configuration
	@scripts/monitoring/verify.sh

docs-check: ## Look whether every link in the documents leads somewhere
	@scripts/dev/check-links.py

scripts-check: ## Look for unknown names and other mistakes in the shell and Python scripts, without running them
	@# A drill of 40 minutes once failed in its last line, because of an import that was missing.
	docker run --rm --network none -v "$(CURDIR)":/repo:ro -w /repo $(RUFF) ruff check --no-cache --quiet --select F,E9,B --target-version py39 scripts tests
	docker run --rm --network none -v "$(CURDIR)":/repo:ro -w /repo $(SHELLCHECK) --severity=warning $$(git ls-files '*.sh')
	@# Without "shell: bash" GitHub leaves pipefail out, and a step that failed before "| tee" is green.
	@for f in .github/workflows/*.yml; do grep -q '^    shell: bash' $$f || { echo "$$f: 'defaults: run: shell: bash' is missing"; exit 1; }; done
	@echo "The scripts have no mistake that can be seen without running them."

dashboards: ## Regenerate the Grafana dashboards from scripts/monitoring/dashboards.py
	@scripts/monitoring/dashboards.py

grafana-password: ## Show the password of user "admin" on http://localhost:3000
	@sed -n 's/^GRAFANA_ADMIN_PASSWORD=//p' infra/.env

replica-rebuild: ## Copy the read replica anew, e.g. after it was away for too long to catch up
	docker stop uber-postgres-replica
	docker run --rm --user postgres -v uber-platform_pg_replica_data:/copy postgres:16.16-alpine find /copy -mindepth 1 -delete
	docker start uber-postgres-replica
	@until [ "$$(docker inspect -f '{{.State.Health.Status}}' uber-postgres-replica)" = healthy ]; do sleep 1; done; echo "The copy is complete and follows the main database."

backup: ## Copy the database now (it also happens every day), and restore the copy to see that it works
	docker exec uber-postgres-backup bash /backup.sh take
	docker exec uber-postgres-backup bash /backup.sh prove

backup-list: ## Show from which moments on the database can be given back
	@docker exec uber-postgres-backup bash /backup.sh list
	@docker exec uber-postgres-backup sh -c 'cd /var/lib/postgresql/data && ls -d *-until-* before-restore-* 2>/dev/null' || true

backup-test: ## Prove that a restored backup has every row of the running database, and that damage is noticed
	@tests/backups.py

restore: ## Give the database back as it was, e.g. AT="2026-12-27 18:30" (your time), or up to the newest change
	@scripts/ops/restore.sh

events-resend: ## Kafka has lost its disk: send the events of the rides again, e.g. SINCE="2026-12-28 10:00" (your time)
	@SINCE="$(SINCE)" scripts/ops/events-resend.sh

load-test: ## Measure rides with hundreds of phones, e.g. RATE=10 WARM=600, or SOCKETS=4000 (make prod-up STAND_INS=yes first)
	@tests/load/run.py $(if $(SOCKETS),--sockets $(SOCKETS),$(if $(RATE),--rate $(RATE)) $(if $(DRIVERS),--drivers $(DRIVERS)) $(if $(RIDERS),--riders $(RIDERS)) $(if $(WARM),--warm $(WARM)) $(if $(OVERLOAD),--overload) $(if $(TRACES),--traces))

chaos: ## Kill and freeze one service after the other while people ride; afterwards the books must add up. One of them: DRILL=redis
	@tests/chaos/drills.py --only "$(DRILL)"

attacks: ## Made-up IDs, floods of logins and codes, everybody at one place, all at once: the riders must not notice
	@tests/attacks.py

psql: ## Open psql inside the Postgres container
	docker exec -it uber-postgres psql -U $(POSTGRES_USER) -d $(POSTGRES_DB)

redis-cli: ## Open redis-cli inside the Redis container
	@scripts/dev/redis.sh

sms-code: ## Show the last SMS the local app "sent" to PHONE (dev outbox), e.g. PHONE=+919876543210
	@# PHONE comes from the command line, which make exports to this shell:
	@# read as $$PHONE (never pasted into the command) and checked first.
	@printf '%s' "$$PHONE" | grep -Eq '^\+[1-9][0-9]{7,14}$$' || { echo "Usage: make sms-code PHONE=+919876543210 (E.164, no spaces)"; exit 1; }
	@msg=$$(scripts/dev/redis.sh --raw GET "dev:sms:$$PHONE" </dev/null); \
	  [ -n "$$msg" ] && echo "$$msg" || echo "No SMS for $$PHONE: none was requested, it expired (5 min), or the Telegram bot has sent it."

telegram-chat: ## Find your chat with the bot of TELEGRAM_BOT_TOKEN and write it into infra/.env (send the bot "hi" first)
	@python3 scripts/dev/telegram-chat.py

core-test: ## Build core-platform and run its unit + integration tests
	@# Integration tests start their own Postgres + PgBouncer through the Docker socket.
	$(MVN_RUN) -v /var/run/docker.sock:/var/run/docker.sock \
	  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal \
	  $(MAVEN_IMAGE) mvn -B -ntp verify

core-run: ## Run core-platform on the local stack (API :8080, health :8081)
	@# --network-alias: Envoy finds the app by this name, like a Kubernetes Service.
	@# Its certificate comes from the volume that only core-platform gets (infra/tls).
	$(MVN_RUN) -i $$([ -t 0 ] && echo -t) --name uber-core-platform --network $(STACK_NET) --network-alias core-platform \
	  -v uber-platform_tls_core_platform:/tls:ro \
	  -p 127.0.0.1:8080:8080 -p 127.0.0.1:8081:8081 \
	  -e SPRING_PROFILES_ACTIVE=local \
	  -e REDIS_HOST=redis \
	  -e OSRM_BASE_URL=http://osrm:5000 \
	  -e KAFKA_BROKERS=kafka:29092 \
	  -e GATEWAY_GRPC_ADDR=location-gateway:9090 \
	  -e MAILPIT_HOST=mailpit \
	  -e DB_URL=jdbc:postgresql://pgbouncer:5432/uber_core \
	  -e FLYWAY_URL=jdbc:postgresql://postgres:5432/uber_core \
	  -e DB_REPLICA_URL=jdbc:postgresql://pgbouncer:5432/uber_core_replica \
	  -e PAYMENT_PROVIDER_URL=http://payment-simulator:8095 \
	  -e OTLP_TRACES_URL=http://jaeger:4318/v1/traces \
	  $(MAVEN_IMAGE) mvn -B -ntp spring-boot:run

# Asks for a password without showing it, into UBER_CREATEADMIN_PASSWORD.
ASK_PASSWORD = if [ -t 0 ]; then printf 'Password (12 characters or more, not shown): '; stty -echo; fi; \
	  read -r UBER_CREATEADMIN_PASSWORD; if [ -t 0 ]; then stty echo; echo; fi

admin-create: ## Create an ops account: PHONE=+919876543210 EMAIL=asha@example.com NAME="Asha Rao" CITY=BLR (asks for a password)
	@# There is no request that creates an admin; this runs on the server only.
	@# The password reaches the program through its environment, never a command line.
	@# EMAIL may be left out: the code of each login then goes to the phone only.
	@printf '%s' "$$PHONE" | grep -Eq '^\+[1-9][0-9]{7,14}$$' && [ -n "$$NAME" ] && [ -n "$$CITY" ] || \
	  { echo 'Usage: make admin-create PHONE=+919876543210 EMAIL=asha@example.com NAME="Asha Rao" CITY=BLR'; exit 1; }
	@$(ASK_PASSWORD); \
	  export UBER_CREATEADMIN_PASSWORD UBER_CREATEADMIN_PHONE="$$PHONE" UBER_CREATEADMIN_EMAIL="$$EMAIL" UBER_CREATEADMIN_NAME="$$NAME" UBER_CREATEADMIN_CITY="$$CITY"; \
	  out=$$(scripts/dev/core-once.sh UBER_CREATEADMIN_PASSWORD UBER_CREATEADMIN_PHONE UBER_CREATEADMIN_EMAIL UBER_CREATEADMIN_NAME UBER_CREATEADMIN_CITY 2>&1 | sed -nE -e '/^(Admin created|No admin created)/p' \
	    -e '/"level":"ERROR"/s/.*Caused by: ([^\\]*).*/No admin created, core-platform did not start: \1/p'); \
	  printf '%s\n' "$${out:-No admin created: core-platform did not start (is the stack up?)}"; \
	  case "$$out" in "Admin created"*) ;; *) exit 1;; esac

admin-password: ## Give an ops account a new password and end all its logins: PHONE=+919876543210 (asks for the password)
	@# "Forgotten password" with a code is for riders and drivers. For an admin that code would
	@# be both factors at once, so an admin's password is replaced here, by whoever has the server.
	@printf '%s' "$$PHONE" | grep -Eq '^\+[1-9][0-9]{7,14}$$' || { echo 'Usage: make admin-password PHONE=+919876543210'; exit 1; }
	@$(ASK_PASSWORD); \
	  export UBER_CREATEADMIN_PASSWORD UBER_CREATEADMIN_PHONE="$$PHONE"; \
	  out=$$(UBER_CREATEADMIN_ONLYPASSWORD=true scripts/dev/core-once.sh UBER_CREATEADMIN_PASSWORD UBER_CREATEADMIN_PHONE UBER_CREATEADMIN_ONLYPASSWORD 2>&1 | sed -nE -e '/^(New password set|No password set)/p' \
	    -e '/"level":"ERROR"/s/.*Caused by: ([^\\]*).*/No password set, core-platform did not start: \1/p'); \
	  printf '%s\n' "$${out:-No password set: core-platform did not start (is the stack up?)}"; \
	  case "$$out" in "New password set"*) ;; *) exit 1;; esac

dlt-replay: ## Send the records of a dead-letter topic back, once their problem is fixed: TOPIC=trip.events
	@printf '%s' "$$TOPIC" | grep -Eq '^[a-z]+([.][a-z]+)*$$' || { echo "Usage: make dlt-replay TOPIC=trip.events"; exit 1; }
	@export UBER_REPLAYDEADLETTERS="$$TOPIC"; \
	  out=$$(scripts/dev/core-once.sh UBER_REPLAYDEADLETTERS 2>&1 | grep -E '^(Sent|Not finished)'); \
	  echo "$${out:-Nothing sent: core-platform did not start (is the stack up?)}"; \
	  case "$$out" in Sent*) ;; *) exit 1;; esac

proto-lint: ## Check the .proto contracts against Buf's style rules
	$(GO_RUN) sh -c '$(GO_TOOLS) && buf lint'

proto-breaking: ## Fail if .proto changes would break pods running the last commit
	@# On Linux the files belong to you, not to the container's root, and git then
	@# refuses to read them. Buf's own git takes this from the file only.
	$(GO_RUN) sh -c 'git config --global --add safe.directory /repo/.git && $(GO_TOOLS) && buf breaking --against ".git#ref=$(or $(AGAINST),HEAD),subdir=api/proto"'

proto-gen: proto-lint ## Regenerate Go code from .proto (Java is generated by Maven)
	$(GO_RUN) sh -c '$(GO_TOOLS) && buf generate'

gateway-test: ## Format check, vet and test location-gateway (Go), with the race detector
	$(GO_RUN) sh -c 'cd $(GATEWAY_DIR) && unformatted=$$(gofmt -l cmd internal) && \
	  { [ -z "$$unformatted" ] || { echo "Not gofmt-formatted (run gofmt -w): $$unformatted"; exit 1; }; } && \
	  go vet ./... && go test -race ./...'

gateway-it: ## Test location-gateway against the stack's real Redis and Kafka (make up first)
	@# With the gateway's certificate and login, so with its rights only. The broker's own
	@# certificate is for what a test does in place of others: making a topic, reading positions.
	REDIS_PASSWORD_GATEWAY="$$(sed -n 's/^REDIS_PASSWORD_GATEWAY=//p' infra/.env)" REDIS_PASSWORD_ADMIN="$$(sed -n 's/^REDIS_PASSWORD_ADMIN=//p' infra/.env)" \
	  $(GO_DOCKER) --network $(STACK_NET) -e REDIS_TEST_ADDR=redis:6379 -e KAFKA_TEST_BROKERS=kafka:29092 -e REDIS_PASSWORD_GATEWAY -e REDIS_PASSWORD_ADMIN \
	  -v uber-platform_tls_location_gateway:/tls/gateway:ro -e TLS_TEST_DIR=/tls/gateway -v uber-platform_tls_kafka:/tls/kafka:ro -e KAFKA_TEST_TLS_DIR=/tls/kafka $(GO_IMAGE) \
	  sh -c 'cd $(GATEWAY_DIR) && go test -race -count=1 ./internal/registry/ ./internal/location/ ./internal/kafka/ ./internal/tracking/'

gateway-vuln: ## Check location-gateway's dependencies and Go version for known vulnerabilities
	$(GO_RUN) sh -c 'cd $(GATEWAY_DIR) && go run $(GOVULNCHECK) ./...'

gateway-run: env ## Run location-gateway on the local stack (WebSockets :8090 via Envoy, health :8091)
	@# Built, then exec'd, so the gateway itself receives Ctrl+C / docker stop
	@# (under `go run` the go tool would). --stop-timeout 45 covers its
	@# DRAIN_DELAY (5 s) + SHUTDOWN_TIMEOUT (30 s) + the last send to Kafka (3 s). --network-alias: Envoy
	@# finds it by this name, like a Kubernetes Service. GRPC_ADVERTISE_ADDR is
	@# what its ws:conn entries in Redis name (a pod IP in Kubernetes). The
	@# gRPC port is not published: only containers on the stack's network reach
	@# it. Of infra/.env the gateway gets its own two secrets only, and of the certificates its own.
	GATEWAY_GRPC_TOKEN="$$(sed -n 's/^GATEWAY_GRPC_TOKEN=//p' infra/.env)" GATEWAY_GRPC_TOKEN_BEFORE="$$(sed -n 's/^GATEWAY_GRPC_TOKEN_BEFORE=//p' infra/.env)" \
	  REDIS_PASSWORD="$$(sed -n 's/^REDIS_PASSWORD_GATEWAY=//p' infra/.env)" \
	  $(GO_DOCKER) -e GATEWAY_GRPC_TOKEN -e GATEWAY_GRPC_TOKEN_BEFORE -e REDIS_PASSWORD -v uber-platform_tls_location_gateway:/tls:ro \
	  -i $$([ -t 0 ] && echo -t) --name uber-location-gateway --network $(STACK_NET) --network-alias location-gateway \
	  -p 127.0.0.1:8090:8090 -p 127.0.0.1:8091:8091 --stop-timeout 45 -e GRPC_ADVERTISE_ADDR=location-gateway:9090 \
	  -e OTLP_TRACES_ADDR=jaeger:4317 \
	  $(GO_IMAGE) sh -c 'cd $(GATEWAY_DIR) && go build -o /tmp/gateway ./cmd/gateway && exec /tmp/gateway'

gateway-call: ## Call the gateway like core-platform does: RPC=SyncTripTracking DATA='{"trip_id":"..."}'
	@# RPC and DATA reach the shell as variables (make exports them), so quotes
	@# in the JSON are safe. grpcurl reads the token from its environment, and shows
	@# core-platform's certificate: the gateway answers nobody else.
	@GATEWAY_GRPC_TOKEN="$$(sed -n 's/^GATEWAY_GRPC_TOKEN=//p' infra/.env)" docker run --rm --network $(STACK_NET) \
	  -e GATEWAY_GRPC_TOKEN -v "$(CURDIR)/api/proto":/proto:ro -v uber-platform_tls_core_platform:/tls:ro --user 65532 $(GRPCURL) \
	  -cacert /tls/ca.crt -cert /tls/tls.crt -key /tls/tls.key -max-time 3 -expand-headers \
	  -H 'authorization: Bearer $${GATEWAY_GRPC_TOKEN}' -import-path /proto -proto dispatch/v1/dispatch.proto \
	  -d "$$DATA" location-gateway:9090 "dispatch.v1.LocationGatewayService/$$RPC"

audit: ## Attack the running stack: tokens, roles, foreign trips, logins, containers; then look for secrets in what it left behind
	@scripts/security/audit.py

secrets-scan: ## Look for passwords, keys and tokens in all commits and in new files
	@# The second scan sees what is not committed yet, but nothing Git ignores (infra/.env).
	docker run --rm $(GITLEAKS_ENV) -v "$(CURDIR)":/repo:ro $(GITLEAKS) git /repo --config /repo/.gitleaks.toml --redact --no-banner --verbose
	@git ls-files -z --cached --others --exclude-standard | tar --null -T - -cf - 2>/dev/null | \
	  docker run --rm -i --entrypoint sh $(GITLEAKS) -c 'mkdir /tmp/files && tar -xf - -C /tmp/files && \
	  gitleaks dir /tmp/files --config /tmp/files/.gitleaks.toml --redact --no-banner --verbose'

vuln-scan: ## Look for known vulnerabilities in core-platform's libraries and in all images
	@scripts/security/vuln-scan.sh

reset: ## DELETE all local data (Postgres and its backups, Kafka, certificates), then start fresh
	@read -p "Delete ALL local data: Postgres AND its backups, Kafka, certificates? [y/N] " a; [ "$$a" = y ] || { echo "Cancelled."; exit 1; }
	$(ANY) down -v
	$(MAKE) up
