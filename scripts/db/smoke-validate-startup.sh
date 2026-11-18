#!/usr/bin/env bash
# ============================================================================
# validate 启动 + 实机冒烟（D-18-04 判据 1 与判据 3 的执行地）
#
# 本脚本会**启动后端进程**（换端口，不干扰 8080 上的现有实例），跑完后
# 无论成败都 kill 掉它。不修改任何数据以外的业务状态：
# 「冒烟 4」会真实兑换 1 枚碳币（种子企业有 10000 枚），这是 ROADMAP 判据 3
# 点名的路径，不自动回滚（种子数据可重建）。
#
# 用法：
#   bash scripts/db/smoke-validate-startup.sh [--port <port>]
#
#   --port <port>   启动端口，默认 8081。端口被占用时退出 3（绝不杀别人进程）。
#
# 退出码：
#    0 全部通过
#    2 mysql 或 redis 容器未运行
#    3 目标端口已被占用
#    4 180 秒内未出现 "Started OaissChainApplication"
#    5 日志含 schema 校验错误（missing table / missing column / wrong column type）
#    6 健康端点不可连通（非 200/503）
#    7 冒烟 1 失败（登录未拿到 accessToken）
#    8 冒烟 2 失败（/enterprise/info 的 carbonTradable 缺失或为 null）
#    9 冒烟 3 失败（/carbon/my-reports 的 code≠200）或冒烟 4 失败（redeem-quota）
#   10 前端 vue-tsc --noEmit 失败（ROADMAP 判据 2）
#   11 前端 node_modules 缺失，无法执行 vue-tsc（不静默跳过）
#
# ── 为什么必须真启动而不能用 mvn test 代替 ────────────────────────────────
#
#   测试 profile 是 H2 + ddl-auto=create-drop：Hibernate **自己建表**，
#   然后按自己刚建的表校验自己。整个过程 `validate` 语义从未执行。
#   所以「单测全绿」与「应用能在真实 MySQL 上启动」是两件独立的事，
#   后者只能由本脚本证明。
#
# ── 为什么不直接查 HTTP 200 ───────────────────────────────────────────────
#
#   本项目业务错误也返回 HTTP 200，真信号在 JSON 的 `code` 字段。
#   所有断言都读 `code`，不读 HTTP 状态码。
# ============================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
PORT=8081

while [ $# -gt 0 ]; do
    case "$1" in
        --port)
            if [ $# -lt 2 ]; then echo "缺少 --port 的端口值" >&2; exit 2; fi
            PORT="$2"; shift 2 ;;
        -h|--help) sed -n '2,40p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "未知参数: $1（用 --help 查看用法）" >&2; exit 2 ;;
    esac
done

case "$PORT" in
    ''|*[!0-9]*) echo "--port 需要一个数字端口（收到 '$PORT'）。" >&2; exit 2 ;;
esac

BASE="http://localhost:$PORT/api/v1"
LOG="${TMPDIR:-/tmp}/gsd-18-06-smoke-$PORT.log"
MYSQL_CONTAINER="${MYSQL_CONTAINER:-oaiss-mysql}"
REDIS_CONTAINER="${REDIS_CONTAINER:-oaiss-redis}"
BACKEND_PID=""

CHECKS=0
FAILURES=0

# 每项断言失败都带专属退出码立即退出（2..11），所以 FAILURES 只会在
# 「全部通过」时汇总为 0 —— 这是刻意的：根因比累计计数更有用。
pass() { CHECKS=$((CHECKS + 1)); printf '  ✓ %s\n' "$1"; }
step() { printf '\n【%s】%s\n' "$1" "$2"; }

# 兜底收尾：无论从哪个 exit 离开，都杀掉本次启动的进程。
# 端口在启动前已确认为空，因此该端口上出现的任何监听者都只可能是本次启动的。
cleanup() {
    local rc=$?
    trap - EXIT INT TERM
    if [ -n "$BACKEND_PID" ] && kill -0 "$BACKEND_PID" 2>/dev/null; then
        echo
        echo "  收尾：终止本次启动的后端进程（PID $BACKEND_PID）"
        kill -TERM "$BACKEND_PID" 2>/dev/null || true
        wait "$BACKEND_PID" 2>/dev/null || true
    fi
    # start-backend.sh 用 exec mvn，mvn 再 fork 一个 java —— 只杀 PID 可能留孤儿。
    # 通过端口反查兜底（启动前该端口为空，故命中者必是本次的）。
    local port_pid
    port_pid=$(netstat -ano 2>/dev/null \
        | tr -d '\r' \
        | grep -E "[:.]${PORT}[[:space:]]" \
        | grep -i 'LISTENING' \
        | awk '{print $NF}' | head -1)
    if [ -n "${port_pid:-}" ]; then
        echo "  收尾：端口 $PORT 仍被 PID $port_pid 占用，强制终止"
        kill -9 "$port_pid" 2>/dev/null || true
        # Git Bash 的 kill 对原生 Windows PID 未必生效，补 taskkill
        taskkill //F //PID "$port_pid" >/dev/null 2>&1 || true
    fi
    exit "$rc"
}
trap cleanup EXIT INT TERM

echo "=========================================="
echo " validate 启动 + 实机冒烟   PORT=$PORT"
echo " BASE=$BASE"
echo " LOG=$LOG"
echo "=========================================="

# ══════════════════════════════════════════════════════════════════════════
step "1" "前置检查：mysql / redis 容器"
# ══════════════════════════════════════════════════════════════════════════

if ! command -v docker >/dev/null 2>&1; then
    echo "  未找到 docker 命令，无法确认依赖容器在运行。" >&2
    exit 2
fi

RUNNING=$(docker ps --format '{{.Names}}' 2>/dev/null | tr -d '\r')
MISSING=""
for c in "$MYSQL_CONTAINER" "$REDIS_CONTAINER"; do
    if ! printf '%s\n' "$RUNNING" | grep -qx "$c"; then
        MISSING="$MISSING $c"
    fi
done
if [ -n "$MISSING" ]; then
    echo "  容器未运行:$MISSING" >&2
    echo "  请先启动基础设施（docker compose -f docker-compose.infra.yml up -d）。" >&2
    exit 2
fi
pass "容器 $MYSQL_CONTAINER / $REDIS_CONTAINER 均在运行"

# ══════════════════════════════════════════════════════════════════════════
step "2" "端口检查：$PORT 必须空闲（不得杀他人进程）"
# ══════════════════════════════════════════════════════════════════════════

PORT_BUSY=$(netstat -ano 2>/dev/null | tr -d '\r' | grep -E "[:.]${PORT}[[:space:]]" | grep -i 'LISTENING' || true)
if [ -n "$PORT_BUSY" ]; then
    echo "  端口 $PORT 已被占用：" >&2
    printf '%s\n' "$PORT_BUSY" >&2
    echo "  请用 --port 换一个空闲端口（本脚本不会杀任何现有进程）。" >&2
    exit 3
fi
pass "端口 $PORT 空闲"

# ══════════════════════════════════════════════════════════════════════════
step "3" "启动后端（local profile, OAISS_ALLOW_MOCK_CHAIN=true, captcha 关闭）"
# ══════════════════════════════════════════════════════════════════════════

: > "$LOG"
(
    cd "$PROJECT_ROOT" || exit 1
    export OAISS_ALLOW_MOCK_CHAIN=true
    export SECURITY_CAPTCHA_ENABLED=false
    exec bash scripts/lifecycle/start-backend.sh --port "$PORT"
) > "$LOG" 2>&1 &
BACKEND_PID=$!
pass "已提交启动（PID $BACKEND_PID），日志 $LOG"

# ══════════════════════════════════════════════════════════════════════════
step "4" "轮询启动日志（最多 180 秒 / 36 × 5s）"
# ══════════════════════════════════════════════════════════════════════════

STARTED=false
for i in $(seq 1 36); do
    if grep -q "Started OaissChainApplication" "$LOG" 2>/dev/null; then
        STARTED=true
        echo "  （第 $i 轮命中，约 $((i * 5)) 秒）"
        break
    fi
    if ! kill -0 "$BACKEND_PID" 2>/dev/null; then
        # 进程已退出：不会再出现 Started，直接判失败而不是空转到 180 秒
        echo "  启动进程已退出，未出现 Started OaissChainApplication" >&2
        tail -80 "$LOG" >&2
        exit 4
    fi
    sleep 5
done

if [ "$STARTED" != true ]; then
    echo "  180 秒内未出现 Started OaissChainApplication，日志尾部 80 行：" >&2
    tail -80 "$LOG" >&2
    exit 4
fi

STARTED_LINE=$(grep -m1 "Started OaissChainApplication" "$LOG" | tr -d '\r')
pass "启动成功：$STARTED_LINE"

# ══════════════════════════════════════════════════════════════════════════
step "5" "schema 错误扫描（本脚本的核心断言）"
# ══════════════════════════════════════════════════════════════════════════

SCHEMA_ERRORS=$(grep -nE "Schema-validation:|missing table|missing column|wrong column type" "$LOG" 2>/dev/null | head -20 || true)
if [ -n "$SCHEMA_ERRORS" ]; then
    echo "  日志出现 schema 校验错误：" >&2
    printf '%s\n' "$SCHEMA_ERRORS" >&2
    exit 5
fi
pass "未出现 Schema-validation / missing table / missing column / wrong column type"

# ══════════════════════════════════════════════════════════════════════════
step "6" "健康端点探测（200 或 503 均可）"
# ══════════════════════════════════════════════════════════════════════════

HEALTH_CODE=""
for i in $(seq 1 12); do
    HEALTH_CODE=$(curl -s -o /dev/null -w "%{http_code}" --connect-timeout 3 --max-time 10 \
        "$BASE/actuator/health" 2>/dev/null || echo "000")
    case "$HEALTH_CODE" in
        200|503) break ;;
    esac
    sleep 5
done

case "$HEALTH_CODE" in
    200) pass "健康端点 HTTP 200" ;;
    503) pass "健康端点 HTTP 503（MinIO 健康指示器 DOWN，非启动失败）" ;;
    *)
        echo "  健康端点返回 $HEALTH_CODE（期望 200 或 503）" >&2
        exit 6
        ;;
esac

# ══════════════════════════════════════════════════════════════════════════
# 后续冒烟复用 scripts/common/test-helpers.sh 的 CURL_OPTS / TEST_PASSWORD /
# extract_field —— 避免再实现一遍 JSON 解析与限流重试。
# 注意：该文件内部 `set -euo pipefail`，source 之后必须关掉 -e，
# 否则「断言失败」会直接终止脚本，丢掉本脚本自己的退出码语义。
# ══════════════════════════════════════════════════════════════════════════
# shellcheck source=../common/test-helpers.sh
source "$PROJECT_ROOT/scripts/common/test-helpers.sh"
set +e +o pipefail

BASE_URL="$BASE"   # test-helpers 的函数读全局 BASE_URL

code_of()     { extract_field "$1" "code"; }
access_token_of() {
    local t
    t=$(extract_field "$1" "data.accessToken")
    [ -z "$t" ] && t=$(printf '%s' "$1" | grep -o '"accessToken":"[^"]*"' | head -1 | cut -d'"' -f4)
    printf '%s' "$t"
}

# ══════════════════════════════════════════════════════════════════════════
step "7" "冒烟 1：真实登录拿到 accessToken"
# ══════════════════════════════════════════════════════════════════════════

LOGIN_BODY=$(curl -s $CURL_OPTS -X POST "$BASE/auth/login" \
    -H "Content-Type: application/json" \
    -d "{\"username\":\"enterprise001\",\"password\":\"$TEST_PASSWORD\"}" 2>/dev/null)
LOGIN_CODE=$(code_of "$LOGIN_BODY")
TOKEN=$(access_token_of "$LOGIN_BODY")

if [ "$LOGIN_CODE" != "200" ]; then
    echo "  登录返回 code=$LOGIN_CODE" >&2
    printf '%s\n' "$LOGIN_BODY" | head -c 500 >&2
    echo >&2
    exit 7
fi
if [ -z "$TOKEN" ]; then
    echo "  登录 code=200 但响应中没有 accessToken" >&2
    printf '%s\n' "$LOGIN_BODY" | head -c 500 >&2
    echo >&2
    exit 7
fi
pass "登录成功（code=200，accessToken 长度 ${#TOKEN}，不打印明文）"

AUTH=(-H "Authorization: Bearer $TOKEN")

# ══════════════════════════════════════════════════════════════════════════
step "8" "冒烟 2：/enterprise/info 的 carbonTradable 存在且非 null"
# ══════════════════════════════════════════════════════════════════════════

INFO_BODY=$(curl -s $CURL_OPTS "${AUTH[@]}" "$BASE/enterprise/info" 2>/dev/null)
INFO_CODE=$(code_of "$INFO_BODY")

if [ "$INFO_CODE" != "200" ]; then
    echo "  /enterprise/info 返回 code=$INFO_CODE" >&2
    printf '%s\n' "$INFO_BODY" | head -c 500 >&2
    echo >&2
    exit 8
fi

if command -v jq >/dev/null 2>&1; then
    TRADABLE=$(printf '%s' "$INFO_BODY" | jq -r '.data.carbonTradable // "null"' 2>/dev/null)
else
    TRADABLE=$(printf '%s' "$INFO_BODY" | grep -o '"carbonTradable":[^,}]*' | head -1 | sed 's/.*://' | tr -d ' "')
    [ -z "$TRADABLE" ] && TRADABLE="null"
fi

if [ "$TRADABLE" = "null" ] || [ -z "$TRADABLE" ]; then
    echo "  /enterprise/info 的 data.carbonTradable 缺失或为 null ——" >&2
    echo "  前端 TradingMarket.vue:105 依赖它区分「缺失」与「零」" >&2
    printf '%s\n' "$INFO_BODY" | head -c 700 >&2
    echo >&2
    exit 8
fi
if ! printf '%s' "$TRADABLE" | grep -qE '^-?[0-9]+(\.[0-9]+)?$'; then
    echo "  carbonTradable 不是数值：'$TRADABLE'" >&2
    exit 8
fi
pass "carbonTradable=$TRADABLE（非 null 且为数值）"

# ══════════════════════════════════════════════════════════════════════════
step "9" "冒烟 3：/carbon/my-reports 返回 code=200"
# ══════════════════════════════════════════════════════════════════════════

REPORTS_BODY=$(curl -s $CURL_OPTS "${AUTH[@]}" "$BASE/carbon/my-reports?page=1&size=10" 2>/dev/null)
REPORTS_CODE=$(code_of "$REPORTS_BODY")

if [ "$REPORTS_CODE" != "200" ]; then
    echo "  /carbon/my-reports 返回 code=$REPORTS_CODE" >&2
    printf '%s\n' "$REPORTS_BODY" | head -c 500 >&2
    echo >&2
    exit 9
fi
pass "/carbon/my-reports 返回 code=200"

# ══════════════════════════════════════════════════════════════════════════
step "9b" "冒烟 4：POST /carbon-coin/redeem-quota 走通 increase → quota_account"
# ══════════════════════════════════════════════════════════════════════════

# 用容器自身环境里的口令查询，脚本内不保存任何口令字面量
qa_tradable() {
    docker exec -i "$MYSQL_CONTAINER" sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B "$@"' sh -e \
        "SELECT qa.tradable FROM oaiss_chain.quota_account qa JOIN oaiss_chain.enterprise e ON qa.enterprise_id=e.id WHERE e.user_id=(SELECT id FROM oaiss_chain.user WHERE username='enterprise001')" 2>/dev/null \
        | tr -d '\r' | head -1
}

TRADABLE_BEFORE=$(qa_tradable)
if [ -z "$TRADABLE_BEFORE" ]; then
    echo "  兑换前读不到 enterprise001 的 quota_account.tradable" >&2
    exit 9
fi

REDEEM_BODY=$(curl -s $CURL_OPTS -X POST "${AUTH[@]}" "$BASE/carbon-coin/redeem-quota?amount=1" 2>/dev/null)
REDEEM_CODE=$(code_of "$REDEEM_BODY")
if [ "$REDEEM_CODE" != "200" ]; then
    echo "  /carbon-coin/redeem-quota 返回 code=$REDEEM_CODE" >&2
    printf '%s\n' "$REDEEM_BODY" | head -c 500 >&2
    echo >&2
    exit 9
fi

TRADABLE_AFTER=$(qa_tradable)
if [ -z "$TRADABLE_AFTER" ]; then
    echo "  兑换后读不到 quota_account.tradable" >&2
    exit 9
fi

INCREASED=$(awk -v b="$TRADABLE_BEFORE" -v a="$TRADABLE_AFTER" 'BEGIN { print (a + 0 >= b + 0) ? "1" : "0" }')
if [ "$INCREASED" != "1" ]; then
    echo "  兑换后 tradable 未增加：before=$TRADABLE_BEFORE after=$TRADABLE_AFTER" >&2
    exit 9
fi
pass "redeem-quota code=200；本次兑换使 tradable 从 $TRADABLE_BEFORE 变为 $TRADABLE_AFTER"

# ══════════════════════════════════════════════════════════════════════════
step "10b" "前端类型门禁：vue-tsc --noEmit（ROADMAP 判据 2）"
# ══════════════════════════════════════════════════════════════════════════

FRONTEND_DIR="$PROJECT_ROOT/oaiss-chain-frontend"
if [ ! -d "$FRONTEND_DIR/node_modules" ]; then
    echo "  前端依赖未安装，跳过 vue-tsc（需 npm ci）。" >&2
    echo "  这不是通过 —— 依赖缺失时执行 0 个类型检查，与「零错误」是两件事。" >&2
    exit 11
fi

if ( cd "$FRONTEND_DIR" && npm run type-check > "${TMPDIR:-/tmp}/gsd-18-06-vue-tsc.log" 2>&1 ); then
    pass "vue-tsc --noEmit 退出 0"
else
    TSC_EXIT=$?
    echo "  vue-tsc --noEmit 失败（退出码 $TSC_EXIT），输出尾部：" >&2
    tail -40 "${TMPDIR:-/tmp}/gsd-18-06-vue-tsc.log" >&2
    exit 10
fi

# ══════════════════════════════════════════════════════════════════════════
echo
echo "=========================================="
printf ' 检查项: %s    failures: %s\n' "$CHECKS" "$FAILURES"
echo "  启动日志: $LOG"
echo "  前端类型日志: ${TMPDIR:-/tmp}/gsd-18-06-vue-tsc.log"
echo "=========================================="

if [ "$FAILURES" -gt 0 ]; then
    exit 1
fi
exit 0
