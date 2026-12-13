# Developer commands for the local stack. Run `make` to list them.
COMPOSE := docker compose -f infra/docker-compose.yml
export PATH := $(PATH):$(HOME)/.docker/bin

# Load POSTGRES_USER / POSTGRES_DB for the psql target (file is optional).
-include infra/.env

.DEFAULT_GOAL := help
.PHONY: help env up down ps logs check db-verify psql redis-cli reset core-test core-run

# core-platform is built and run inside the official Maven image (Maven 3.9.16
# on Java 25, the same versions ./mvnw pins), so only Docker is needed on this
# machine. Dependencies are cached in the uber-m2 volume between runs.
MAVEN_IMAGE := maven:3.9.16-eclipse-temurin-25
CORE_DIR  := services/core-platform
STACK_NET := uber-platform_uber-net
MVN_RUN   := docker run --rm -v "$(CURDIR)":/repo -w /repo/$(CORE_DIR) -v uber-m2:/root/.m2

help: ## List the commands
	@grep -E '^[a-z-]+:.*## ' Makefile | awk 'BEGIN {FS = ":.*## "} {printf "  make %-10s %s\n", $$1, $$2}'

env: ## Create infra/.env with a random password (only if missing)
	@test -f infra/.env || { sed "s/change-me/$$(openssl rand -hex 16)/" infra/.env.example > infra/.env && chmod 600 infra/.env && echo "Created infra/.env"; }

up: env ## Start everything and wait until it is healthy
	$(COMPOSE) up -d --wait
	@test "$$(docker wait uber-kafka-init)" = 0 || { $(COMPOSE) logs kafka-init; echo "kafka-init failed"; exit 1; }
	@echo "Stack is up. Kafka topics:"; docker logs uber-kafka-init 2>&1 | sed -n '/^Kafka topics:/,$$p' | tail -n +2 | sed 's/^/  /'

down: ## Stop everything (Postgres and Kafka data is kept)
	@# rm -v also deletes the throwaway volumes the Kafka/Redis images declare,
	@# which a plain `down` would leave behind on every restart.
	$(COMPOSE) rm -fsv
	$(COMPOSE) down

ps: ## Show containers and their health
	$(COMPOSE) ps -a

logs: ## Follow logs, e.g. `make logs s=postgres`
	$(COMPOSE) logs -f --tail=100 $(s)

check: ## Prove every service works (logins, auth, topics, ports)
	@scripts/dev/check-stack.sh

db-verify: ## Run all migrations + guardrail tests in a rolled-back transaction
	@scripts/db/verify-migrations.sh

psql: ## Open psql inside the Postgres container
	docker exec -it uber-postgres psql -U $(POSTGRES_USER) -d $(POSTGRES_DB)

redis-cli: ## Open redis-cli inside the Redis container
	docker exec -it uber-redis redis-cli

core-test: ## Build core-platform and run its unit + integration tests
	@# Integration tests start their own Postgres + PgBouncer through the Docker socket.
	$(MVN_RUN) -v /var/run/docker.sock:/var/run/docker.sock \
	  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal \
	  $(MAVEN_IMAGE) mvn -B -ntp verify

core-run: ## Run core-platform on the local stack (API :8080, health :8081)
	$(MVN_RUN) -i $$([ -t 0 ] && echo -t) --name uber-core-platform --network $(STACK_NET) \
	  -p 127.0.0.1:8080:8080 -p 127.0.0.1:8081:8081 \
	  -e SPRING_PROFILES_ACTIVE=local \
	  -e DB_URL=jdbc:postgresql://pgbouncer:5432/uber_core \
	  -e FLYWAY_URL=jdbc:postgresql://postgres:5432/uber_core \
	  $(MAVEN_IMAGE) mvn -B -ntp spring-boot:run

reset: ## DELETE all local Postgres and Kafka data, then start fresh
	@read -p "Delete ALL local Postgres and Kafka data? [y/N] " a; [ "$$a" = y ] || { echo "Cancelled."; exit 1; }
	$(COMPOSE) down -v
	$(MAKE) up
