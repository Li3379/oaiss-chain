# Autoresearch charter — OAISS CHAIN 死重切除

## Goal
Reduce the project's **dead weight** (unreferenced code, dead tables/columns, tautological tests, orphan artifacts)
without changing any user-visible behaviour. This is a pure subtraction mission: **no feature additions**.

## Metric (frozen, printed by measure.sh)
`METRIC deadweight=<n>` — a composite score where **higher reduction = lower score**.
Primary numbers, summed: (see measure.sh for exact formula)
- `dead_modules`   : count of verified-dead source files still present
- `dead_tables`    : dead DB tables still present
- `dead_columns`   : dead columns still present in entity+V1
- `tautological`   : tautological test files still present
- `orphan_artifacts`: tracked files matching known-orphan paths
- `disk_debris_mb` : local ignored build/scan output still on disk (target, graphify-out, logs, ...)

**Lower is better.** Baseline is recorded by the first `run_experiment`.

## Scope (allowed to change)
- `oaiss-chain-backend/src/main/java` (dead classes/methods/columns)
- `oaiss-chain-backend/src/test/java` (tautological + dead-target tests)
- `oaiss-chain-backend/src/main/resources/db/migration/V1__init_schema.sql`, `V2__seed_data.sql`
- `oaiss-chain-frontend/src` (dead modules/composables/utils/components/i18n keys)
- `oaiss-chain-frontend/tests` (unreachable e2e)
- `oaiss-chain-frontend/pencli` (orphan design artifacts)
- `scripts/` (one-off executed repair scripts, unreferenced qa scripts)
- `tests/` root (chaos + system-suite)
- `docs/` (unreferenced stale artifacts only — NOT the thesis/presentation/taskbook)
- `backups/`, root scratch dirs, `graphify-out/`, build outputs (local disk)

## Off Limits (never touch)
- `docs/软件学院2026届学生毕业设计成果_OAISS_CHAIN双碳链动系统(企软方向).docx` (thesis deliverable, closure-audit requires it)
- `docs/软件学院2026届学生毕业设计成果展示_*.docx` (presentation deliverable)
- `docs/软件学院2026届学生毕业设计任务书_*.docx`
- `oaiss-chain-chaincode/vendor/` (Go 1.21 auto-vendor makes `peer lifecycle chaincode package` deterministic)
- `oaiss-chain-chaincode/chaincode.go`, `chaincode_test.go`, `go.mod`, `go.sum`
- `industry_benchmark` table + its 12 seed rows (load-bearing for quota allocation)
- `operation_log` writes (live audit trail)
- `MinioService` / `FileController` (fully live)
- `tests/load/` (CI-wired via load-tests.yml)
- `SecurityStartupValidator`, `MockBlockchainService`, `FabricBlockchainService` (trust-critical, profile-selected)
- Any `@PreAuthorize` / authorization logic
- `.gitignore`, `.env*`, `docker-compose.yml`, `deploy/compose/`
- Frontend: `pen-theme.css`, the two legacy redirect routes + their contract tests
- Backend guards that must be edited in lockstep, never silently deleted:
  `EntityTableMappingGuardTest`, `FlywayBaselineContractTest`, `DtoAllClassesTest`,
  `scripts/gates/jpa-schema-verify.mjs`, `scripts/db/verify-entity-table-parity.sh`,
  `scripts/db/verify-db-baseline.sh`, `scripts/gates/doc-verify.mjs`

## Correctness gate (checks.sh)
Every experiment must pass ALL of:
1. `node scripts/gates/doc-verify.mjs` — must not get **worse** than baseline drift set (baseline is already red: 8 drifts). Compare drift COUNT.
2. `node scripts/gates/i18n-verify.mjs` — exit 0
3. `node scripts/gates/workflow-verify.mjs` — must not get worse than its baseline (already red: 4 mode bits)
4. `node scripts/gates/jpa-schema-verify.mjs` — exit 0
5. `cd oaiss-chain-frontend && npx vue-tsc --noEmit` — exit 0
6. `cd oaiss-chain-frontend && npx vitest run` — exit 0
7. Backend compile: `cd oaiss-chain-backend && mvn -q -o compile` — exit 0
   (full `mvn test` is ~31 min; run it only on batch-accept, not per experiment)

## What's Been Tried
(empty — session start 2026-11-19)