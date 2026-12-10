# ADR-0027: EU smart-grid ingestion portability (Spain Datadis CUPS) and dual-region AWS support (`eu-west-1` / `eu-south-2`)

**Status:** Accepted · **Date:** 2026-12-10 · **Extends:** [ADR-0009](0009-idempotent-daily-batch-ingestion.md) (daily batch ingestion), [ADR-0011](0011-aws-eu-west-1-terraform.md) (AWS region and Terraform), [ADR-0019](0019-hdf-parsing-rules.md) (HDF parsing & DST rules), [ADR-0026](0026-aws-network-without-nat.md) (zero-NAT VPC topology)

## Context
Phases 0–7 and Milestones 1–2 empirically validated *Building Energy Ops* on an **Irish reference deployment**: ESB Networks 30-minute HDF CSV exports (11-digit MPRN, `Europe/Dublin`, verified against both historical household kW samples and ESB Networks Customer Care's 7 December 2026 kWh confirmation in [`docs/hdf-sample-check.md`](../hdf-sample-check.md)), Met Éireann + Open-Meteo weather feeds, the Irish working-day calendar, and AWS `eu-west-1` (Ireland).

Rewriting the existing Irish-coupled code, 26 accepted ADRs, Flyway migrations `V001`–`V031`, or the 50-building Phase 6 / M1 benchmark datasets to replace Ireland with another country would break empirical traceability and churn over 200 files for no engineering gain.

At the same time, porting the platform to a second EU electricity market — specifically **Spain**, whose unified national smart-meter portal is **Datadis** (operated jointly by Spanish DSOs under CNMC regulation, e.g. i-DE `0021`, UFD `0022`, e-distribución `0031`) and whose AWS region is **`eu-south-2` (Spain / Aragon)** — requires resolving two concrete coupling boundaries:

1. **National meter format and DST semantics:**
   - **Meter identifier:** Ireland's 11-digit `MPRN` vs Spain's 20- or 22-character **CUPS** (*Código Universal de Punto de Suministro*: `ES` + 4-digit DSO code + 12-digit supply-point number + 2 modulo-529 control letters over the official 23-letter Spanish alphabet `TRWAGMYFPDXBNJZSQVHLCKE` + optional 2-character border/point suffix).
   - **CSV layout and interval cadence:** ESB HDF is comma-delimited 30-minute data in `Europe/Dublin` (`DD-MM-YYYY HH:MM`, dot decimal, 46/48/50 rows per day, 4 repeated `01:00`/`01:30` autumn wall times). Spain's Datadis export is semicolon-delimited hourly data (`CUPS;Fecha;Hora;Consumo_kWh;Metodo_obtencion`) in `Europe/Madrid` (CET/CEST), using `yyyy/MM/dd`, `Hora=01:00..24:00` (`24:00` = `00:00` of the next day), Spanish decimal commas (or dots), `Real`/`Estimada` measurement flags, and 23/24/25 rows per day with 2 repeated `02:00` autumn wall times.
2. **AWS region lock-in in Terraform:**
   - Both `infra/terraform/persistent` and `infra/terraform/demo` previously validated `var.aws_region == "eu-west-1"`, hardcoded default AZs (`eu-west-1a`/`eu-west-1b`), hardcoded `eu-west-1` in `kms_key_arn` regexes, `ses_smtp_host`, `rds_ca_bundle_path`, and ADOT collector endpoint configs.

## Decision

### 1. Keep Ireland as the empirically validated Reference Dataset
Existing Irish-coupled domain types (`Mprn`, `MeterFileParser`, `ImportService`), Flyway migrations `V001`–`V031`, accepted ADRs 0001–0026, the Brightwater demo scenario, and the Phase 6 / M1 50-building benchmark remain untouched. EU portability is implemented strictly as an incremental extension layer.

### 2. Add a pluggable EU smart-meter CSV parser port (`ingestion.domain`)
Inside `services/core-api/.../ingestion/domain` (zero Spring, JPA, Flyway, or Modulith boundary changes):

- **Port & registry:** Introduce `EuMeterCsvParser`, `EuMeterReading`, `EuParseResult`, and `EuMeterParserRegistry` (`withDefaults()` registers `EsbHdfAdapterParser` alongside `DatadisCupsCsvParser` and auto-detects the market format from the CSV header using each parser's delimiter).
- **Ireland adapter (`EsbHdfAdapterParser`):** Delegates directly to the untouched `MeterFileParser` (`ESB_HDF` / `GENERIC`, `Europe/Dublin`, country code `"IE"`).
- **Spain Datadis adapter (`Cups` + `DatadisCupsCsvParser`):**
  - `Cups` enforces the canonical 20/22-character format and official CNMC Mod-529 control-letter check (`R = digits16 % 529`, letters `R / 23` and `R % 23` over `TRWAGMYFPDXBNJZSQVHLCKE`).
  - `DatadisCupsCsvParser` parses semicolon-delimited `CUPS;Fecha;Hora;Consumo_kWh;Metodo_obtencion` in `Europe/Madrid`, supporting Spanish decimal comma or dot, `Hora=01:00..24:00`, `Real` → `ACTUAL` and `Estimada` → `ESTIMATED`, and a `2000 kWh/h` sanity cap (2 MW average, matching `MeterFileParser`'s `1000 kWh / 30 min`).
  - **DST handling (aligned with ADR-0019):** Resolves the interval end timestamp first and subtracts 1 elapsed hour. Optional explicit UTC offsets on `Hora` (e.g. `02:00+02:00` / `02:00+01:00`) disambiguate the repeated autumn hour cleanly. Without an explicit offset, spring-gap `02:00` is rejected as `NONEXISTENT_LOCAL_TIME`, and repeated autumn `02:00` is rejected as `AMBIGUOUS_LOCAL_TIME` with a bounded per-CUPS-day threshold exemption of **2 rows** (`1` repeated hourly wall time × `2` occurrences) so single-day autumn files do not trigger ADR-0009's 5 % rejection cap.
- **Documented production cutover path (deferred until a live Spanish tenant is onboarded):**
  1. **Schema (`Flyway V032+`):** Add `market_code` (`IE` / `ES`) and `interval_minutes` (`30` / `60`) to `meter` / `meter_reading`, and generalise `meter.mprn` into a market-typed `meter_point_id VARCHAR(22)` (with `MPRN` vs `CUPS` check constraints). Downstream `analytics` already runs on hourly totals ([ADR-0021](0021-analysis-extract-format.md)), so Spanish 60-minute intervals map 1:1 without half-hour aggregation.
  2. **Ingestion & DQ wiring:** Inject `EuMeterParserRegistry` into `ImportService`, read per-building `ZoneId` (`Europe/Dublin` vs `Europe/Madrid`) from `building`, and adjust `DataQualityChecker`'s expected daily interval count (`23/24/25` for hourly markets vs `46/48/50` for half-hourly markets).
  3. **Calendar & weather adapters:** Add a pluggable `HolidayCalendarProvider` in `shared.calendar` (Spanish national + *comunidad autónoma* holidays alongside Irish bank holidays) and an AEMET OpenData weather adapter alongside Met Éireann (keeping Open-Meteo as the shared pan-EU daily fallback).

### 3. Support dual EU AWS regions in Terraform (`eu-west-1` + `eu-south-2`)
Across `infra/terraform/persistent`, `infra/terraform/demo`, and all four child modules (`network`, `data`, `services`, `observability`):

- **Explicit two-region EU allowlist:** Expand `var.aws_region` validation to `contains(["eu-west-1", "eu-south-2"], var.aws_region)` while keeping `"eu-west-1"` as the default.
- **Cross-variable region consistency:** Derive default `availability_zones` from `var.aws_region` (`["${var.aws_region}a", "${var.aws_region}b"]`) and validate both `availability_zones` (`^${var.aws_region}[a-z]$`) and `kms_key_arn` (`^arn:aws:kms:${var.aws_region}:[0-9]{12}:key/.+$`) against `var.aws_region` so cross-region misconfigurations fail fast at plan time.
- **Region-parameterised services and telemetry:** Derive `ses_smtp_host` (`email-smtp.${var.aws_region}.amazonaws.com`), `rds_ca_bundle_path` (`/etc/ssl/certs/aws-rds-${var.aws_region}-bundle.pem`, overridable), S3 Gateway VPC endpoint service name, OIDC `kms:ViaService`, and ADOT collector endpoints (`replace(..., "eu-west-1", var.aws_region)`) automatically. `eu-west-1` plans remain byte-for-byte identical and `infra/aws/otel/*.yaml` stays single-sourced.
- **Live `eu-south-2` deployment prerequisites (🧪):** Before running a live `apply` in `eu-south-2`, download the official AWS RDS `eu-south-2` CA certificate bundle into `infra/aws/certs/rds-eu-south-2-bundle.pem` (and bake it into `core-api`, `keycloak`, and `db-init` images, or supply AWS's global RDS CA bundle via `rds_ca_bundle_path`), verify Amazon SES sender/domain setup in `eu-south-2`, and run `spike-step6-telemetry.sh` against `eu-south-2` CloudWatch OTLP / X-Ray Transaction Search endpoints (falling back to `awsemf` if needed, as documented in [`infra/aws/otel/README.md`](../../infra/aws/otel/README.md)).

## Consequences
- **Zero regressions:** All 167 `core-api` unit/Modulith tests, M1 AI security evaluations, M2 IoT mTLS security tests, and 115 offline Terraform IAM semantics checks remain green without modifying any Irish reference behaviour or accepted ADR.
- **Automated US$0 verification of Spain portability:** Every PR touching `core-api` or Terraform validates Spanish CUPS Mod-529 check letters, `Europe/Madrid` CET/CEST transitions, `EuMeterParserRegistry` dispatch (`CupsTests`, `DatadisCupsCsvParserTests`, `EuMeterParserRegistryTests`), and both positive `eu-south-2` and negative cross-region mismatch `terraform test` suites (`persistent`: 10/10; `demo`: 35/35).
- **Honest scope boundary:** The Datadis parser is intentionally a verified domain port rather than a half-wired multi-country database schema, and live `eu-south-2` AWS execution remains marked **🧪** alongside `eu-west-1` under the US$0 budget posture.

## Alternatives considered
- **Rewrite the entire repository from Ireland to Spain:** Destroys provenance of 26 accepted ADRs, Phase 6 & M1 50-building benchmark reports, and ESB Networks HDF sample verification while introducing high regression risk.
- **Ship Flyway `V032` multi-country persistence changes immediately:** Adds schema and UI complexity without a live Spanish weather/holiday feed or real Datadis sample file; implementing the clean `ingestion.domain` port now and documenting the exact Flyway cutover avoids speculative persistence debt.
- **Allow arbitrary `eu-*` AWS regions via regex (`^eu-`):** Weakens the explicit data-residency allowlist; enumerating `["eu-west-1", "eu-south-2"]` restricts deployments strictly to regions covered by automated tests.
- **Duplicate `infra/aws/otel/*.yaml` per region:** Introduces config drift between regions; substituting `var.aws_region` inside `modules/services/task_definitions.tf` preserves one canonical ADOT config source checked by `validate-otel-configs.sh`.
