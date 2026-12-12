# Developer commands for the local stack. Run `make` to list them.
COMPOSE := docker compose -f infra/docker-compose.yml
export PATH := $(PATH):$(HOME)/.docker/bin

# Load POSTGRES_USER / POSTGRES_DB for the psql target (file is optional).
-include infra/.env

.DEFAULT_GOAL := help
.PHONY: help env up down ps logs check db-verify psql redis-cli reset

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

reset: ## DELETE all local Postgres and Kafka data, then start fresh
	@read -p "Delete ALL local Postgres and Kafka data? [y/N] " a; [ "$$a" = y ] || { echo "Cancelled."; exit 1; }
	$(COMPOSE) down -v
	$(MAKE) up
