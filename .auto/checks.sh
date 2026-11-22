#!/usr/bin/env bash
# FROZEN CORRECTNESS GATE — do not modify.
# Exits non-zero if any check regresses. Baseline drift is tolerated (repo is already red).
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
ROOT="$PWD"
FAIL=0
note() { printf '%s\n' "$*"; }

# ---- frontend typecheck (fast, catches dead-import removal errors) ----
if [ -d "$ROOT/oaiss-chain-frontend/node_modules" ]; then
  ( cd "$ROOT/oaiss-chain-frontend" && npx vue-tsc --noEmit >/tmp/vt.log 2>&1 )
  rc=$?
  if [ $rc -ne 0 ]; then note "FAIL vue-tsc (exit $rc)"; tail -25 /tmp/vt.log; FAIL=1
  else note "PASS vue-tsc"; fi
else
  note "SKIP vue-tsc (no node_modules)"
fi

# ---- i18n gate must stay green ----
node "$ROOT/scripts/gates/i18n-verify.mjs" >/tmp/i18n.log 2>&1
rc=$?
if [ $rc -ne 0 ]; then note "FAIL i18n-verify (exit $rc)"; tail -20 /tmp/i18n.log; FAIL=1
else note "PASS i18n-verify"; fi

# ---- gate drift must not INCREASE (baseline: doc=8 drift, workflow=1 failure) ----
node "$ROOT/scripts/gates/doc-verify.mjs" >/tmp/doc.log 2>&1
doc_drift=$(grep -oE '[0-9]+ 项漂移' /tmp/doc.log | grep -oE '^[0-9]+' || echo 0)
if [ "${doc_drift:-0}" -gt 8 ]; then note "FAIL doc-verify drift ${doc_drift} > 8 baseline"; grep '✗' /tmp/doc.log; FAIL=1
else note "PASS doc-verify drift=${doc_drift:-0} (<=8 baseline)"; fi

node "$ROOT/scripts/gates/workflow-verify.mjs" >/tmp/wf.log 2>&1
wf_fail=$(grep -oE '[0-9]+ 个工作流文件结构损坏' /tmp/wf.log | grep -oE '^[0-9]+' || echo 0)
if [ "${wf_fail:-0}" -gt 1 ]; then note "FAIL workflow-verify failures ${wf_fail} > 1 baseline"; FAIL=1
else note "PASS workflow-verify failures=${wf_fail:-0} (<=1 baseline)"; fi

# ---- backend compiles ----
if command -v mvn >/dev/null 2>&1; then
  ( cd "$ROOT/oaiss-chain-backend" && mvn -q -o compile -DskipTests >/tmp/mvn.log 2>&1 )
  rc=$?
  if [ $rc -ne 0 ]; then
    ( cd "$ROOT/oaiss-chain-backend" && mvn -q compile -DskipTests >/tmp/mvn.log 2>&1 )
    rc=$?
  fi
  if [ $rc -ne 0 ]; then note "FAIL mvn compile (exit $rc)"; grep -E "ERROR|错误" /tmp/mvn.log | head -25; FAIL=1
  else note "PASS mvn compile"; fi
else
  note "SKIP mvn compile (mvn not on PATH)"
fi

# ---- frontend unit tests ----
if [ -d "$ROOT/oaiss-chain-frontend/node_modules" ]; then
  ( cd "$ROOT/oaiss-chain-frontend" && npx vitest run >/tmp/vitest.log 2>&1 )
  rc=$?
  if [ $rc -ne 0 ]; then note "FAIL vitest (exit $rc)"; grep -E "FAIL|✗|failed" /tmp/vitest.log | head -20; FAIL=1
  else note "PASS vitest"; fi
else
  note "SKIP vitest (no node_modules)"
fi

exit $FAIL