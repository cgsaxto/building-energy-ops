.DEFAULT_GOAL := help
CORE := services/core-api
ANALYTICS := services/analytics
IOT := services/iot-bridge
SIMULATOR := tools/simulator
EVALUATION := evaluation/benchmark
DEMO := $(CURDIR)/.demo/brightwater
BENCHMARK := $(CURDIR)/.benchmark

.PHONY: help up down clean ps logs smoke test test-core test-analytics test-iot test-simulator test-evaluation test-web test-terraform lint lint-terraform web-dev dashboards run-core token demo demo-data demo-weather demo-check iot-demo benchmark-data evaluate tune evaluate-verification calibrate challenger tune-creep evaluate-test security-dev security-test security-report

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

test: test-core test-analytics test-iot test-simulator test-evaluation test-web ## Run all tests

test-core: ## core-api unit + integration tests (needs Docker)
	cd $(CORE) && ./mvnw -B verify

test-analytics: ## analytics tests
	cd $(ANALYTICS) && uv run pytest

test-iot: ## iot-bridge unit + Mosquitto mTLS security tests
	cd $(IOT) && uv run pytest

test-simulator: ## simulator tests
	cd $(SIMULATOR) && uv run pytest

test-evaluation: ## Phase 6 evaluation harness tests
	cd $(EVALUATION) && uv run pytest

test-web: ## Staff console tests (Vitest)
	cd web && npm ci --no-audit --no-fund && npm test

lint-terraform: ## Zero-spend Terraform fmt, isolation, validate, TFLint, and Trivy scan
	terraform -chdir=infra/terraform fmt -check -recursive
	./infra/terraform/scripts/check-state-isolation.sh
	tflint --init --config "$(CURDIR)/infra/terraform/.tflint.hcl"
	for stack in persistent demo; do \
	  terraform -chdir=infra/terraform/$$stack init -backend=false && \
	  terraform -chdir=infra/terraform/$$stack validate && \
	  tflint --config "$(CURDIR)/infra/terraform/.tflint.hcl" --chdir "infra/terraform/$$stack" || exit 1; \
	done
	./infra/terraform/scripts/run-trivy.sh

test-terraform: lint-terraform ## Zero-spend Terraform lint, mock tests, IAM evaluator, and ADOT config check
	for stack in persistent demo; do \
	  terraform -chdir=infra/terraform/$$stack test || exit 1; \
	done
	python3 ./infra/terraform/scripts/test_iam_policy_semantics.py
	./infra/terraform/scripts/validate-otel-configs.sh

lint: lint-terraform ## Static checks
	for d in $(ANALYTICS) $(IOT) $(SIMULATOR) $(EVALUATION); do (cd $$d && uv lock --check) || exit 1; done   # evaluation locks analytics' dependencies too
	cd $(ANALYTICS) && uv run ruff check . && uv run ruff format --check .
	cd $(IOT) && uv run ruff check . && uv run ruff format --check .
	cd $(SIMULATOR) && uv run ruff check . && uv run ruff format --check .
	cd $(EVALUATION) && uv run ruff check . && uv run ruff format --check .
	cd $(CORE) && ./mvnw -B -q -DskipTests compile
	cd web && npm run typecheck

run-core: ## Run core-api on the host against the Compose infrastructure (profile "local")
	docker compose up -d --wait postgres keycloak s3 sqs mailpit
	cd $(CORE) && ./mvnw spring-boot:run -Dspring-boot.run.profiles=local

dashboards: ## Regenerate the Grafana dashboards' JSON from infra/compose/grafana/dashboards.py
	python3 infra/compose/grafana/dashboards.py

web-dev: ## Console dev server on :5173 against the running core-api (the Compose console is on :3000)
	cd web && npm run dev

API_URL ?= http://localhost:8080
KEYCLOAK_URL ?= http://localhost:8180
KEYCLOAK_REALM ?= energyops
TOKEN_URL ?=
DEMO_CLIENT_ID ?= energyops-console
DEMO_CLIENT_SECRET ?=
DEMO_PASSWORD ?= demo
INGESTION_CLIENT_ID ?= meter-ingestion
INGESTION_CLIENT_SECRET ?= meter-ingestion-dev-secret

# $(call token_for,<demo user>) prints an access token for that user. Reads credentials from the environment
# (or the local defaults above) so secrets never appear in command arguments or get mangled by shell quoting.
token_for = DEMO_USER="$(1)" python3 -c \
	'import json,os,urllib.parse,urllib.request; \
	kc=os.environ.get("KEYCLOAK_URL","http://localhost:8180").rstrip("/"); \
	realm=os.environ.get("KEYCLOAK_REALM","energyops"); \
	url=os.environ.get("TOKEN_URL") or f"{kc}/realms/{realm}/protocol/openid-connect/token"; \
	form={"grant_type":"password","client_id":os.environ.get("DEMO_CLIENT_ID","energyops-console"),"username":os.environ["DEMO_USER"],"password":os.environ.get("DEMO_PASSWORD","demo")}; \
	secret=os.environ.get("DEMO_CLIENT_SECRET"); \
	secret and form.update(client_secret=secret); \
	req=urllib.request.Request(url,data=urllib.parse.urlencode(form).encode()); \
	print(json.load(urllib.request.urlopen(req,timeout=30))["access_token"])'

token: ## Print an access token (USER_NAME=fm.cork by default)
	@$(call token_for,$(or $(USER_NAME),fm.cork))

demo-data: ## Generate the demo scenario (docs/demo-scenario.md) into .demo/
	cd $(SIMULATOR) && uv run simulator generate --preset brightwater-oct-2026 --out $(DEMO)

demo-weather: ## Import Met Éireann station data into the running stack (needs internet; unchanged files are skipped)
	@token=$$($(call token_for,energy.manager)) && curl -sSf -X POST --max-time 600 -H "Authorization: Bearer $$token" \
	  $(patsubst %/,%,$(API_URL))/api/v1/weather/imports/met-eireann | python3 -m json.tool

# Weather first: each detection job snapshots temperatures into its extract when the job is created.
demo: demo-data demo-weather ## Replay the demo into the running stack (UNTIL=2026-10-23T05:00:00Z to stop early, INTERVAL=1 to slow down)
	cd $(SIMULATOR) && uv run simulator replay --from $(DEMO) $(if $(UNTIL),--until $(UNTIL)) $(if $(INTERVAL),--interval $(INTERVAL))

STORY ?= brightwater-oct-2026

# A story needs a fresh stack (make clean && make up): its case numbers assume no earlier cases.
demo-check: demo-weather ## Play a demo story end to end and check every outcome (STORY=brightwater-oct-2026 | brightwater-oct-2026-not-fixed | gwy-sep-2026)
	cd $(SIMULATOR) && uv run simulator generate --preset $(STORY) --out $(CURDIR)/.demo/$(STORY)
	cd $(SIMULATOR) && uv run simulator play-story --from $(CURDIR)/.demo/$(STORY) --story $(STORY)

iot-demo: ## Publish signed 30-min telemetry frames from Cork meter over MQTT TLS 1.3 mTLS into the running stack
	docker compose run --rm --no-deps iot-edge-sim --device-id meter-10000000201 --interval-start 2026-01-05T10:30:00Z --kwh 2.25 --count 4 --seq auto

benchmark-data: ## Generate the Phase 6 benchmark (50 buildings, 2025, labelled faults) into .benchmark/
	cd $(SIMULATOR) && uv run simulator benchmark --out $(BENCHMARK)

# docs/analytics.md §5: tune on SPLIT=dev only; SPLIT=test is scored once, at the end of Phase 6.
evaluate: benchmark-data ## Walk-forward detection and baseline error on a split (SPLIT=dev by default)
	cd $(EVALUATION) && uv run evaluation run --data $(BENCHMARK) --split $(or $(SPLIT),dev) --out $(CURDIR)/evaluation/artifacts

tune: benchmark-data ## Phase 6b-2: both TOWT variants over the threshold grid, development split only (~50 min)
	cd $(EVALUATION) && uv run evaluation tune --data $(BENCHMARK) --out $(CURDIR)/evaluation/artifacts

evaluate-verification: benchmark-data ## Phase 6c: every case's verification against the truth, both TOWT variants (SPLIT=dev)
	cd $(EVALUATION) && uv run evaluation verify --data $(BENCHMARK) --split $(or $(SPLIT),dev) --out $(CURDIR)/evaluation/artifacts

calibrate: ## Phase 6c-2: split-conformal ci_scale from the development verifications (after evaluate-verification)
	cd $(EVALUATION) && uv run evaluation calibrate --verification $(CURDIR)/evaluation/artifacts/verification-dev.json --out $(CURDIR)/evaluation/artifacts

challenger: benchmark-data ## Phase 6d: LightGBM challenger vs TOWT on the development split (hyperparameters, then comparison)
	cd $(EVALUATION) && uv run evaluation challenger-hyperparameters --data $(BENCHMARK) --out $(CURDIR)/evaluation/artifacts
	cd $(EVALUATION) && uv run evaluation challenger --data $(BENCHMARK) --out $(CURDIR)/evaluation/artifacts

tune-creep: benchmark-data ## Phase 6e-1: AFTER_HOURS_BASELOAD_CREEP thresholds on the development split
	cd $(EVALUATION) && uv run evaluation tune-creep --data $(BENCHMARK) --out $(CURDIR)/evaluation/artifacts

# docs/analytics.md §5: once, at the end of Phase 6, with everything chosen on the development split.
evaluate-test: benchmark-data ## Phase 6f: the test split, scored once (refuses to overwrite earlier results)
	cd $(EVALUATION) && uv run evaluation final --data $(BENCHMARK) --out $(CURDIR)/evaluation/artifacts

# M1 AI security benchmark: tune & freeze strictly on dev, then score test once.
security-dev: benchmark-data ## M1: adversarial FDIA benchmark and defense calibration on dev split only
	cd $(EVALUATION) && OPENBLAS_NUM_THREADS=1 VECLIB_MAXIMUM_THREADS=1 OMP_NUM_THREADS=1 uv run evaluation security-dev --data $(BENCHMARK) --out $(CURDIR)/evaluation/artifacts

security-test: benchmark-data ## M1: adversarial FDIA benchmark on held-out test split, scored once
	cd $(EVALUATION) && OPENBLAS_NUM_THREADS=1 VECLIB_MAXIMUM_THREADS=1 OMP_NUM_THREADS=1 uv run evaluation security-test --data $(BENCHMARK) --out $(CURDIR)/evaluation/artifacts

security-report: ## M1: render static figures for docs/ai-security-evaluation.md from scored artifacts
	cd $(EVALUATION) && uv run evaluation security-report --artifacts $(CURDIR)/evaluation/artifacts --out $(CURDIR)/docs/img/security --split $(or $(SPLIT),test)
