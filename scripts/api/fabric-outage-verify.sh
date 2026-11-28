#!/usr/bin/env bash
# ============================================================================
# scripts/api/fabric-outage-verify.sh —— Fabric 停机时「后端运行期行为」的实机取证
#
# 观察项 O-07：`scripts/api` 下一直没有 fabric/outage 脚本，于是「链不可用时后端怎么表现」
# 只有口头结论。而这里的失败模式有两种、处置完全相反：
#
#   ① 启动期 fail-closed —— 链不可达时后端根本起不来（SecurityStartupValidator）；
#   ② 运行期降级       —— 已启动的后端在链中断时，接口必须给出**明确的不可用**，
#                        而不是回一个 200 + 空 data（那就是把「读不到」伪装成「没有」）。
#
# 本脚本只验证 ②：前提是「后端已经起来了」。若后端没起来，脚本以 exit 2 报
# 「fail-closed 发生在启动期」，**不计为通过**——那是 ① 的地盘，由
# `SecurityStartupValidator` 的单测与启动 smoke 覆盖。
#
# 用法：bash scripts/api/fabric-outage-verify.sh [--report-id N] [--keep-peer-stopped]
# 退出码：
#   0  全部断言通过（停机→明确不可用→恢复可读）
#   2  前提不成立（docker 不可用 / 网络本就没跑 / 后端未起 / 链当前就不可用）
#   3  后端实例与 target/classes 不是同一份构建（test-helpers 的新鲜度守卫）
#   6  取证环境准备失败（验证码 / 登录 / 报告不存在）
#   7  断言失败
# ============================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

PEER_CONTAINER="${FABRIC_PEER_CONTAINER:-peer0.org1.example.com}"
REPORT_ID=1
KEEP_STOPPED=0
while [[ $# -gt 0 ]]; do
    case "$1" in
        --report-id) REPORT_ID="$2"; shift 2 ;;
        --keep-peer-stopped) KEEP_STOPPED=1; shift ;;
        -h|--help) sed -n '2,26p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) echo "未知参数：$1" >&2; exit 2 ;;
    esac
done

PASS=0; FAIL=0
pass() { PASS=$((PASS+1)); printf '  \033[0;32m[PASS]\033[0m %s\n' "$*"; }
bad()  { FAIL=$((FAIL+1)); printf '  \033[0;31m[FAIL]\033[0m %s\n' "$*"; }
info_() { printf '  [..] %s\n' "$*"; }
die()  { local code="$1"; shift; printf '\n\033[0;31m[ABORT %s]\033[0m %s\n' "$code" "$*" >&2; exit "$code"; }

TMPDIR_="$(mktemp -d 2>/dev/null || echo "${TMPDIR:-/tmp}/oaiss-outage-$$")"
mkdir -p "$TMPDIR_"
BODY="$TMPDIR_/body.json"
REPORT="$TMPDIR_/report.txt"
: > "$REPORT"

peer_was_stopped=0
restore_peer() {
    if [[ "$peer_was_stopped" == "1" ]]; then
        echo "  [restore] 重新启动 $PEER_CONTAINER ..." | tee -a "$REPORT"
        docker start "$PEER_CONTAINER" >/dev/null 2>&1 || true
        peer_was_stopped=0
    fi
}
trap 'restore_peer' EXIT
trap 'restore_peer; exit 130' INT TERM

echo "=== Fabric 停机 · 后端运行期行为取证（O-07）==="
echo "  peer 容器: $PEER_CONTAINER   报告 ID: $REPORT_ID"

# ---------- 前置：docker 与 peer ----------
command -v docker >/dev/null 2>&1 || die 2 "docker 不存在——本脚本无法制造停机"
docker inspect -f '{{.State.Running}}' "$PEER_CONTAINER" >/dev/null 2>&1 \
    || die 2 "容器 $PEER_CONTAINER 不存在——Fabric 网络未部署"
[[ "$(docker inspect -f '{{.State.Running}}' "$PEER_CONTAINER")" == "true" ]] \
    || die 2 "$PEER_CONTAINER 本来就没在跑——前置条件不成立，本次不能证明「停机→恢复」"
pass "前提 1：$PEER_CONTAINER 运行中"

# ---------- 前置：后端必须是「起得来」且「与 target/classes 同一份构建」 ----------
# source test-helpers 会自带新鲜度守卫（繁体 TARGET_REBUILT_UNDER_RUNNING_JVM → exit 3），
# 并给出 BASE_URL；这里不再重复实现端口探测。
source "$SCRIPT_DIR/test-helpers.sh" 2>/dev/null || true
HEALTH_CODE="$(curl -s -m 5 -o /dev/null -w '%{http_code}' "$BASE_URL/actuator/health" 2>/dev/null || echo 000)"
if [[ "$HEALTH_CODE" != "200" ]]; then
    die 2 "后端在 $BASE_URL 不可用（health=$HEALTH_CODE）。若链在启动时就断了，fail-closed 发生在**启动期**——本脚本只验证运行期降级，不计为通过"
fi
pass "前提 2：后端已启动且健康（health=200，说明它没有在启动期 fail-closed）"

# ---------- 前置：登录拿 token（真实验证码链路，不关验证码） ----------
CAP_JSON="$(curl -s -m 15 -X POST "$BASE_URL/auth/captcha" 2>/dev/null || true)"
KEY="$(printf '%s' "$CAP_JSON" | sed -n 's/.*"captchaKey":"\([^"]*\)".*/\1/p')"
[[ -n "$KEY" ]] || die 6 "取验证码 captchaKey 失败：$CAP_JSON"
CODE="$(bash "$PROJECT_ROOT/scripts/common/captcha-code.sh" --db 0 "$KEY" 2>/dev/null)" \
    || die 6 "从 Redis 读验证码明文失败（key=$KEY）"
LOGIN_BODY="$(curl -s -m 20 -X POST "$BASE_URL/auth/login" -H 'Content-Type: application/json' \
    -d "{\"username\":\"${TEST_USER:-admin}\",\"password\":\"${TEST_PASSWORD:-admin123}\",\"captchaKey\":\"$KEY\",\"captcha\":\"$CODE\"}" 2>/dev/null || true)"
TOKEN="$(printf '%s' "$LOGIN_BODY" | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')"
[[ -n "$TOKEN" ]] || die 6 "登录失败（未拿到 accessToken）：$LOGIN_BODY"

chain_get() {  # chain_get → 打印 "HTTP CODE"（body 落在 $BODY）
    local http
    http="$(curl -s -m 20 -o "$BODY" -w '%{http_code}' -H "Authorization: Bearer $TOKEN" \
        "$BASE_URL/blockchain/report/$REPORT_ID" 2>/dev/null || echo 000)"
    local code
    code="$(sed -n 's/.*"code":\([0-9-]*\).*/\1/p' "$BODY" | head -1)"
    printf '%s %s' "$http" "${code:--}"
}

# ---------- 第 1 步：链正常时可读 ----------
read -r HTTP CODE <<< "$(chain_get)"
echo "  [$(date -Iseconds)] 链正常：http=$HTTP code=$CODE" >> "$REPORT"
if [[ "$HTTP" == "200" && ( "$CODE" == "200" || "$CODE" == "-" ) ]]; then
    pass "步骤 1：链正常时 GET /blockchain/report/$REPORT_ID → 200（可读）"
else
    die 2 "链当前就不可读（http=$HTTP code=$CODE）——前提不成立，无法做停机对照"
fi

# ---------- 第 2 步：停 peer，后端必须给出「明确不可用」而不是 200 + 空 ----------
echo "  [$(date -Iseconds)] 停止 $PEER_CONTAINER" >> "$REPORT"
docker stop "$PEER_CONTAINER" >/dev/null 2>&1 || die 2 "停止 $PEER_CONTAINER 失败"
peer_was_stopped=1
info_ "已停止 $PEER_CONTAINER，等待后端察觉（最多 90s）..."

OUTAGE_HTTP=""; OUTAGE_CODE=""
for _ in $(seq 1 30); do
    read -r OUTAGE_HTTP OUTAGE_CODE <<< "$(chain_get)"
    [[ "$OUTAGE_HTTP" == "200" && "$OUTAGE_CODE" == "200" ]] || break
    sleep 3
done
echo "  [$(date -Iseconds)] 停机后：http=$OUTAGE_HTTP code=$OUTAGE_CODE body=$(head -c 300 "$BODY" | tr '\n' ' ')" >> "$REPORT"

if [[ "$OUTAGE_HTTP" == "200" && "$OUTAGE_CODE" == "200" ]]; then
    bad "步骤 2：停掉 peer 后接口仍返回 200/200——链不可用被伪装成了「读到空/读到旧值」"
elif [[ "$OUTAGE_HTTP" == "200" && "$OUTAGE_CODE" != "200" ]]; then
    bad "步骤 2：停掉 peer 后 HTTP 200 但业务码 $OUTAGE_CODE——不可用应以非 200 或明确业务码表达，且不得是空 data 伪装"
elif [[ "$OUTAGE_CODE" == "5001" ]]; then
    pass "步骤 2：停掉 peer 后 → HTTP $OUTAGE_HTTP + 业务码 5001（链不可用，明确失败而非空数据）"
else
    bad "步骤 2：停掉 peer 后 http=$OUTAGE_HTTP code=$OUTAGE_CODE，期望明确不可用（5001）"
fi

# ---------- 第 3 步：恢复 peer，接口必须恢复可读 ----------
if [[ "$KEEP_STOPPED" == "1" ]]; then
    info_ "--keep-peer-stopped：跳过恢复步骤（peer 保持停止）"
else
    info_ "重新启动 $PEER_CONTAINER ..."
    docker start "$PEER_CONTAINER" >/dev/null 2>&1 || true
    peer_was_stopped=0
    RECOVER_HTTP=""; RECOVER_CODE=""
    for _ in $(seq 1 40); do
        read -r RECOVER_HTTP RECOVER_CODE <<< "$(chain_get)"
        [[ "$RECOVER_HTTP" == "200" && ( "$RECOVER_CODE" == "200" || "$RECOVER_CODE" == "-" ) ]] && break
        sleep 3
    done
    echo "  [$(date -Iseconds)] 恢复后：http=$RECOVER_HTTP code=$RECOVER_CODE" >> "$REPORT"
    if [[ "$RECOVER_HTTP" == "200" && ( "$RECOVER_CODE" == "200" || "$RECOVER_CODE" == "-" ) ]]; then
        pass "步骤 3：peer 恢复后 GET 重新可读（http=200 code=$RECOVER_CODE）——没有粘滞的降级状态"
    else
        bad "步骤 3：peer 已恢复但接口仍不可读（http=$RECOVER_HTTP code=$RECOVER_CODE）"
    fi
fi

# ---------- 收尾：证据清单（清单 + 本次时间线日志都进版本控制）----------
TOTAL=$((PASS+FAIL))
EXIT_CODE=0; [[ "$FAIL" -gt 0 ]] && EXIT_CODE=7
TS="$(date +%Y%m%d-%H%M%S)"
LOG_REL="docs/证据归档/manifests/fabric-outage-${TS}.log"
{
    echo "# fabric-outage-verify 时间线（$(date -Iseconds)）"
    echo "# peer=$PEER_CONTAINER report=$REPORT_ID base=$BASE_URL"
    cat "$REPORT"
    echo "# 结果：$PASS/$TOTAL 通过，$FAIL 失败"
} > "$PROJECT_ROOT/$LOG_REL"
source "$PROJECT_ROOT/scripts/common/evidence-manifest.sh"
(cd "$PROJECT_ROOT" && write_evidence_manifest "fabric-outage" "$EXIT_CODE" "$TOTAL" "$FAIL" \
    "$(printf '{"peerContainer":"%s","reportId":%s,"outageHttp":%s,"outageCode":"%s","exitAssertions":"%s/%s"}' \
        "$PEER_CONTAINER" "$REPORT_ID" "${OUTAGE_HTTP:-0}" "${OUTAGE_CODE:--}" "$PASS" "$TOTAL")" \
    "$LOG_REL") || true

echo
echo "=== 结果：$PASS/$TOTAL 通过，$FAIL 失败 ==="
exit "$EXIT_CODE"
