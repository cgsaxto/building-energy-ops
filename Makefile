.DEFAULT_GOAL := help
CORE := services/core-api
ANALYTICS := services/analytics
SIMULATOR := tools/simulator
DEMO := $(CURDIR)/.demo/brightwater

.PHONY: help up down clean ps logs smoke test test-core test-analytics test-simulator lint run-core token demo demo-data

help: ## Show available targets
	@grep -E '^[a-z-]+:.*## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*## "}; {printf "  \033[36m%-15s\033[0m %s\n", $$1, $$2}'

up: ## Build and start the whole stack, wait until healthy
	GIT_SHA=$$(git rev-parse --short HEAD) docker compose up -d --build --wait --wait-timeout 400

down: ## Stop the stack (keep data)
	docker compose down

clean: ## Stop the stack and delete volumes
	docker compose down -v

ps: ## Show service status
	docker compose ps

logs: ## Follow logs (SERVICE=core-api to filter)
	docker compose logs -f $(SERVICE)

smoke: ## End-to-end checks against the running stack
	./scripts/smoke.sh

test: test-core test-analytics test-simulator ## Run all tests

test-core: ## core-api unit + integration tests (needs Docker)
	cd $(CORE) && ./mvnw -B verify

test-analytics: ## analytics tests
	cd $(ANALYTICS) && uv run pytest

test-simulator: ## simulator tests
	cd $(SIMULATOR) && uv run pytest

lint: ## Static checks
	cd $(ANALYTICS) && uv run ruff check . && uv run ruff format --check .
	cd $(SIMULATOR) && uv run ruff check . && uv run ruff format --check .
	cd $(CORE) && ./mvnw -B -q -DskipTests compile

run-core: ## Run core-api on the host against the Compose infrastructure (profile "local")
	docker compose up -d --wait postgres keycloak s3 sqs mailpit
	cd $(CORE) && ./mvnw spring-boot:run -Dspring-boot.run.profiles=local

token: ## Print an access token (USER_NAME=fm.cork by default)
	@curl -s http://localhost:8180/realms/energyops/protocol/openid-connect/token \
	  -d grant_type=password -d client_id=energyops-console -d username=$(or $(USER_NAME),fm.cork) -d password=demo \
	  | python3 -c "import json,sys; print(json.load(sys.stdin)['access_token'])"

demo-data: ## Generate the demo scenario (docs/demo-scenario.md) into .demo/
	cd $(SIMULATOR) && uv run simulator generate --preset brightwater-oct-2026 --out $(DEMO)

demo: demo-data ## Replay the demo into the running stack (UNTIL=2026-10-23T05:00:00Z to stop early, INTERVAL=1 to slow down)
	cd $(SIMULATOR) && uv run simulator replay --from $(DEMO) $(if $(UNTIL),--until $(UNTIL)) $(if $(INTERVAL),--interval $(INTERVAL))
