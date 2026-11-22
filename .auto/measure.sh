#!/usr/bin/env bash
# FROZEN BENCHMARK — do not modify.
# Prints METRIC deadweight=<n>  (lower is better)
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
ROOT="$PWD"

BE="$ROOT/oaiss-chain-backend/src/main/java/com/oaiss/chain"
FE="$ROOT/oaiss-chain-frontend"

# ---- 1. known-dead backend source files still present (0.5 pt each) ----
dead_modules=0
dead_files=(
  "$BE/aop/PermissionAspect.java"
  "$BE/annotation/RequirePermission.java"
  "$BE/entity/EntryPermission.java"
  "$BE/repository/EntryPermissionRepository.java"
  "$BE/annotation/ApiVersion.java"
  "$BE/interceptor/ApiVersionInterceptor.java"
  "$BE/service/WebSocketNotificationService.java"
  "$BE/config/WebSocketConfig.java"
  "$BE/config/WebSocketAuthConfig.java"
  "$BE/service/CachePreloadService.java"
  "$BE/util/JwtCookieUtil.java"
  "$BE/controller/WebVitalsController.java"
  "$BE/config/HibernateStatsLogger.java"
  "$BE/filter/CspNonceFilter.java"
  "$BE/entity/UserTypeList.java"
  "$BE/repository/UserTypeListRepository.java"
  "$BE/entity/ReportReviewHistory.java"
  "$BE/repository/ReportReviewHistoryRepository.java"
  "$FE/src/store/cacheStore.ts"
  "$FE/src/components/PageContainer.vue"
  "$FE/src/composables/usePerformance.ts"
  "$FE/src/utils/webVitals.ts"
  "$FE/src/utils/requestDedup.ts"
  "$FE/src/utils/prefetch.ts"
  "$FE/src/utils/routePerf.ts"
  "$FE/src/registerSW.ts"
  "$FE/public/sw.js"
)
for f in "${dead_files[@]}"; do [ -e "$f" ] && dead_modules=$((dead_modules+1)); done

# ---- 2. dead DB tables still declared in V1 (2 pt each) ----
dead_tables=0
for t in user_type_list report_review_history entry_permission; do
  grep -q "^CREATE TABLE .*\`$t\`" "$ROOT/oaiss-chain-backend/src/main/resources/db/migration/V1__init_schema.sql" \
    && dead_tables=$((dead_tables+1))
done

# ---- 3. dead columns still declared in entity (0.25 pt each) ----
dead_columns=0
dead_cols=(
  "entity/Enterprise.java:regionCode"
  "entity/Enterprise.java:enterpriseCategory"
  "entity/EmissionRating.java:reductionRatio"
  "entity/ReportChainRecord.java:blockNumber"
  "entity/ThirdPartyOrg.java:orgCode"
  "entity/ThirdPartyOrg.java:orgType"
  "entity/ThirdPartyOrg.java:supervisionScope"
  "entity/Reviewer.java:qualificationNo"
  "entity/Reviewer.java:reviewableIndustries"
  "entity/TradeAudit.java:fallbackDecided"
)
for spec in "${dead_cols[@]}"; do
  f="${spec%%:*}"; c="${spec##*:}"
  grep -q "private [A-Za-z<>]* $c;" "$BE/$f" && dead_columns=$((dead_columns+1))
done

# ---- 4. tautological test files still present (0.5 pt each) ----
tautological=0
taut_files=(
  "$ROOT/oaiss-chain-backend/src/test/java/com/oaiss/chain/dto/DtoAllClassesTest.java"
  "$ROOT/oaiss-chain-backend/src/test/java/com/oaiss/chain/entity/EntityCoverageTest.java"
  "$ROOT/oaiss-chain-backend/src/test/java/com/oaiss/chain/config/ConfigCoverageTest.java"
  "$ROOT/oaiss-chain-backend/src/test/java/com/oaiss/chain/security/SecurityCoverageTest.java"
  "$ROOT/oaiss-chain-backend/src/test/java/com/oaiss/chain/aop/PermissionAspectTest.java"
  "$ROOT/oaiss-chain-backend/src/test/java/com/oaiss/chain/config/ApiVersionTest.java"
  "$ROOT/oaiss-chain-backend/src/test/java/com/oaiss/chain/config/ApiVersionIntegrationTest.java"
  "$ROOT/oaiss-chain-backend/src/test/java/com/oaiss/chain/service/WebSocketNotificationServiceTest.java"
  "$ROOT/oaiss-chain-backend/src/test/java/com/oaiss/chain/controller/WebVitalsControllerTest.java"
  "$ROOT/oaiss-chain-backend/src/test/java/com/oaiss/chain/OaissChainApplicationTests.java"
  "$FE/src/perf/http-cache.test.ts"
  "$FE/src/perf/lazy-loading.test.ts"
  "$FE/src/perf/performance-budget.test.ts"
)
for f in "${taut_files[@]}"; do [ -e "$f" ] && tautological=$((tautological+1)); done
tautological=$(( tautological + $(find "$FE/src/api/__tests__" -name "*.test.ts" 2>/dev/null | wc -l) ))

# ---- 5. orphan tracked artifacts still present (1 pt each) ----
orphan_artifacts=0
orphans=(
  "oaiss-chain-frontend/pencli"
  "oaiss-chain-frontend/pencli/.work"
  "backups"
  "tests/chaos"
  "tests/system-suite"
  "graphify-out"
  "oaiss-chain-backend/graphify-out"
  "oaiss-chain-frontend/graphify-out"
  "docs/OAISS_CHAIN_技术架构与使用说明书.pdf"
  "config.json"
  ".tmp-qa2"
  "oaiss-chain-frontend/env.d.ts"
  "oaiss-chain-frontend/.ep-colors.json"
  "oaiss-chain-frontend/src/assets/hero.png"
  "oaiss-chain-frontend/src/assets/vite.svg"
  "oaiss-chain-frontend/src/assets/vue.svg"
  "oaiss-chain-frontend/public/icons.svg"
)
for o in "${orphans[@]}"; do [ -e "$ROOT/$o" ] && orphan_artifacts=$((orphan_artifacts+1)); done

# one-off executed db repair scripts (0.25 pt each)
db_oneoffs=$(ls "$ROOT"/scripts/db/w1-*.sh "$ROOT"/scripts/db/w4-*.sh \
                "$ROOT"/scripts/db/cleanup-carbon-report-title-mojibake.sql 2>/dev/null | wc -l)

# ---- 6. unreachable e2e specs (0.05 pt each) ----
unreachable_e2e=$(ls "$ROOT"/oaiss-chain-frontend/tests/e2e/d*.spec.js 2>/dev/null | wc -l)
unreachable_e2e=$(( unreachable_e2e + $(ls "$ROOT"/oaiss-chain-frontend/tests/e2e/smoke/*-probe.spec.ts 2>/dev/null | wc -l) ))

# ---- 7. local disk debris, MB (0.02 pt per MB) ----
debris_mb=0
for d in oaiss-chain-backend/target oaiss-chain-backend/logs oaiss-chain-frontend/dist \
         oaiss-chain-frontend/test-results oaiss-chain-frontend/playwright-report \
         oaiss-chain-frontend/.pen-audit oaiss-chain-chaincode/chaincode scripts/node_modules; do
  if [ -e "$ROOT/$d" ]; then
    m=$(du -sm "$ROOT/$d" 2>/dev/null | cut -f1)
    [ -n "${m:-}" ] && debris_mb=$((debris_mb+m))
  fi
done

# ---- composite ----
# use awk for float math, then round
deadweight=$(awk -v a="$dead_modules" -v b="$dead_tables" -v c="$dead_columns" \
                 -v d="$tautological" -v e="$orphan_artifacts" -v f="$db_oneoffs" \
                 -v g="$unreachable_e2e" -v h="$debris_mb" \
  'BEGIN{printf "%.1f", a*0.5 + b*2 + c*0.25 + d*0.5 + e*1 + f*0.25 + g*0.05 + h*0.02}')

echo "dead_modules=$dead_modules dead_tables=$dead_tables dead_columns=$dead_columns"
echo "tautological=$tautological orphan_artifacts=$orphan_artifacts db_oneoffs=$db_oneoffs"
echo "unreachable_e2e=$unreachable_e2e debris_mb=$debris_mb"
echo "METRIC deadweight=$deadweight"