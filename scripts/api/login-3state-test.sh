#!/usr/bin/env bash
# ============================================================================
# Phase 10 / 「登录三态」真实链路验收
#
# 证明三件事在**真实链路**上成立（真验证码 + 真 Redis + 真 MySQL + 真 HTTP）：
#   ① 密码错 1–4 次：401 + code 2001 + data.remainingAttempts = 4/3/2/1
#   ② 第 5 次：429 + code 2018 + data.retryAfterMinutes ∈ [14,15]；
#      锁定期内再试仍 2018，且计数不累加、TTL 不续期
#   ③ 登出后旧 access token：401 + code 2019（data 键不存在）
#   ④ 防枚举：不存在的用户名与真实账号「同一次尝试」逐字段一致
#   ⑤ 期满解锁：5 次失败 → 2018 → 产品自己写的 TTL 在场 → 键到期 → 同账号 200
#      → 计数从 1 重新起算（证明「锁」真的只靠那个会过期的键，而不是永久标记）
#
# 为什么自起实例（而不是打 8080）：
#   - 验证码必须**开着**才叫真实链路，而 8080 按 DEV-GUIDE:162-164 的惯例是 captcha-off；
#   - 隔离靠 Redis 库号：本脚本实例写 DB 15（SPRING_DATA_REDIS_DATABASE=15，
#     环境变量优先级高于 application.yml:63 的硬编码 database: 0），
#     与 8080 的 DB 0 物理隔离；收尾 FLUSHDB 15 即完全恢复。
#
# 三条会制造假红/假绿的坑（本脚本逐一规避）：
#   1. 验证码一次性消费（CaptchaService 先 delete 再比对）→ 每次尝试必须取新码；
#   2. 登录限流 10/60s（按 ip+用户名 分桶）→ 本脚本 A/B 桶各 ≤8 次，故意不用 login_user
#      （那个 helper 遇 1010 会 sleep 60 重试，会把 1010 静默吞掉）；
#   3. login_fail: 残留会让「第 1 次失败」直接变锁定 → 开跑前 FLUSHDB 并断言 DBSIZE=0。
#
# 用法：
#   bash scripts/api/login-3state-test.sh            # 全跑（约 1–3 分钟，含冷启动）
#   bash scripts/api/login-3state-test.sh --port 8090
#   bash scripts/api/login-3state-test.sh --keep      # 失败时保留实例便于排查
#
# 退出码：
#   0  全部断言通过
#   2  依赖缺失（docker / curl / jq / 容器未起 / 读不到 REDIS_PASSWORD）
#   3  端口不可用
#   4  后端未在 180 秒内启动
#   5  AC-0 闸门探针失败（验证码或限流不在场 —— 此时后面所有结论都不可信）
#   6  AC-2 三态断言失败
#   7  AC-5 期满解锁断言失败
#  99  脚本内部错误
# ============================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

PORT=8082
KEEP=false
while [[ $# -gt 0 ]]; do
    case "$1" in
        --port) PORT="${2:-}"; [[ -n "$PORT" ]] || { echo "--port 需要数值" >&2; exit 2; }; shift 2 ;;
        --port=*) PORT="${1#--port=}"; shift ;;
        --keep) KEEP=true; shift ;;
        -h|--help) sed -n '2,40p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

# ---- 被测对象与探针（三个独立桶，互不影响）----
REDIS_DB=15
ACCOUNT="enterprise003"          # A 桶：真实账号，只做 1 次成功登录 + 5 次失败
B_ACCOUNT="enterprise002"        # B 桶：期满解锁专用（独立限流桶，V2__seed_data.sql:67）
WRONG_PASSWORD="wrongpass"       # ≥6 字符，满足 LoginRequest.password @Size(min=6)
PROBE_CAPTCHA="__probe_captcha__"  # 探针 1：验证码闸
PROBE_RL="__probe_rl__"            # 探针 2：限流闸
PROBE_ENUM="__probe_enum__"        # 防枚举对照组

source "$PROJECT_ROOT/scripts/common/test-helpers.sh"
set +e
source "$PROJECT_ROOT/scripts/common/redis-cli.sh"

CHECK=0
FAIL=0
pass() { CHECK=$((CHECK + 1)); printf '  [PASS] %s\n' "$1"; }
bad()  { CHECK=$((CHECK + 1)); FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }
step() { printf '\n【%s】%s\n' "$1" "$2"; }
die()  { local c="$1"; shift; printf '\n[FATAL] %s\n' "$*" >&2; exit "$c"; }

TS="$(date +%Y%m%d-%H%M%S)"
REPORT="$PROJECT_ROOT/.reports/login-3state-$TS.txt"
LOG="$PROJECT_ROOT/.reports/login-3state-backend-$TS.log"
mkdir -p "$PROJECT_ROOT/.reports"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/l3s-XXXXXX")"
BACKEND_PID=""
BODY="$TMP/body.json"

cleanup() {
    local rc=$?
    trap - EXIT INT TERM
    if [[ "$KEEP" == true && $rc -ne 0 ]]; then
        printf '\n[keep] 实例保留在端口 %s（PID %s），日志 %s\n' "$PORT" "$BACKEND_PID" "$LOG" >&2
    else
        if [[ -n "$BACKEND_PID" ]] && kill -0 "$BACKEND_PID" 2>/dev/null; then
            kill "$BACKEND_PID" 2>/dev/null || true
            sleep 2
            kill -9 "$BACKEND_PID" 2>/dev/null || true
        fi
        local_port_pid=$(netstat -ano 2>/dev/null | tr -d '\r' | grep -E "[:.]${PORT}[[:space:]]" | grep -i LISTENING | awk '{print $5}' | head -1)
        [[ -n "${local_port_pid:-}" ]] && MSYS_NO_PATHCONV=1 taskkill //T //F //PID "$local_port_pid" >/dev/null 2>&1
        # 本脚本独占 DB 15：清空即"完全恢复"（锁定状态全在 Redis）
        redis_cli "$REDIS_DB" FLUSHDB >/dev/null 2>&1 || true
    fi
    rm -rf "$TMP" 2>/dev/null || true
    exit "$rc"
}
trap cleanup EXIT INT TERM

echo "=========================================="
echo " Phase 10 登录三态真实验收"
echo " 端口: $PORT   Redis DB: $REDIS_DB"
echo " 留档: $REPORT"
echo "=========================================="

# ══════════════════════════════════════════════════════════════════════════
step "0" "前置检查"
# ══════════════════════════════════════════════════════════════════════════
for c in docker curl jq; do command -v "$c" >/dev/null 2>&1 || die 2 "缺少命令: $c"; done
RUNNING="$(docker ps --format '{{.Names}}' 2>/dev/null | tr -d '\r')"
for c in oaiss-mysql oaiss-redis peer0.org1.example.com orderer.example.com fabric-cli; do
    printf '%s\n' "$RUNNING" | grep -qx "$c" || die 2 "容器未运行: $c"
done
pass "依赖容器均在运行"
oaiss_redis_password >/dev/null || die 2 "读不到 REDIS_PASSWORD（.env）"
pass "已读到 REDIS_PASSWORD"

CHOSEN_PORT="$(pick_port "$PORT")"
[[ "$CHOSEN_PORT" == "$PORT" ]] || { echo "  端口 $PORT 被占用，改用 $CHOSEN_PORT"; PORT="$CHOSEN_PORT"; }
BASE_URL="http://localhost:$PORT/api/v1"
pass "端口 $PORT 空闲"

# DB15 独占自证：若已有别的客户端连在 db=15，FLUSHDB 会连带清掉它。
# 注意必须排除「自己」——`CLIENT LIST` 这条命令本身就是一个连在 db=15 的客户端，
# 它在输出里表现为 `cmd=client|list`。不排除的话，独占检查永远失败（恒为 1）。
OTHER15=$(redis_cli 15 CLIENT LIST | grep 'db=15' | grep -vF 'cmd=client|list' | grep -c '' || true)
[[ "${OTHER15:-0}" == "0" ]] || die 2 "DB 15 上已有其它客户端（$OTHER15 个），本脚本约定 DB15 独占；换库或先关掉那个实例"
pass "DB 15 无其它客户端（独占成立）"

# ══════════════════════════════════════════════════════════════════════════
step "1" "启动独立实例（captcha=on，Redis DB 15）"
# ══════════════════════════════════════════════════════════════════════════
: > "$LOG"
(
    cd "$PROJECT_ROOT" || exit 1
    # 必须显式置 true：start-backend.sh 会继承调用方环境，
    # 而 DEV-GUIDE:162-164 教人 export SECURITY_CAPTCHA_ENABLED=false 跑脚本。
    export SECURITY_CAPTCHA_ENABLED=true
    export SPRING_DATA_REDIS_DATABASE="$REDIS_DB"
    export QUOTA_ALLOCATION_ENABLED=false
    exec bash scripts/start-backend.sh --with-fabric --port "$PORT"
) > "$LOG" 2>&1 &
BACKEND_PID=$!

STARTED=false
for i in $(seq 1 36); do
    if grep -q "Started OaissChainApplication" "$LOG" 2>/dev/null; then STARTED=true; echo "  （第 $i 轮命中启动日志，约 $((i * 5)) 秒）"; break; fi
    if ! kill -0 "$BACKEND_PID" 2>/dev/null; then
        echo "  启动进程已退出，日志尾部：" >&2; tail -40 "$LOG" >&2; exit 4
    fi
    sleep 5
done
[[ "$STARTED" == true ]] || { echo "  180 秒内未启动，日志尾部：" >&2; tail -40 "$LOG" >&2; exit 4; }
HEALTH=""
for i in $(seq 1 12); do
    HEALTH=$(curl -s -o /dev/null -w '%{http_code}' --connect-timeout 3 --max-time 10 "$BASE_URL/actuator/health" 2>/dev/null || echo 000)
    case "$HEALTH" in 200|503) break ;; esac
    sleep 5
done
case "$HEALTH" in 200) pass "健康端点 200" ;; 503) pass "健康端点 503（MinIO 指示器 DOWN，非启动失败）" ;; *) die 4 "健康端点 $HEALTH" ;; esac

# 隔离自证：本实例的键必须落在 DB 15
redis_cli "$REDIS_DB" FLUSHDB >/dev/null
DBSIZE=$(redis_cli "$REDIS_DB" DBSIZE)
[[ "$DBSIZE" == "0" ]] && pass "DB15 已清空（DBSIZE=0，锁定计数无残留）" || bad "DB15 DBSIZE=$DBSIZE（期望 0）"

# ══════════════════════════════════════════════════════════════════════════
step "2" "AC-0 闸门在场（证明验证码与限流真的在跑）"
# ══════════════════════════════════════════════════════════════════════════
# 探针 1：缺 captcha 字段 → AuthService:69-70 抛 2006，GlobalExceptionHandler:100-102 映射 HTTP 401。
#（不是 400：LoginRequest 的 captcha 字段没有 @NotBlank，请求会穿过 @Valid）
HTTP=$(curl -s -o "$BODY" -w '%{http_code}' --max-time 20 -X POST "$BASE_URL/auth/login" \
    -H "Content-Type: application/json" \
    --data-binary "{\"username\":\"$PROBE_CAPTCHA\",\"password\":\"$WRONG_PASSWORD\"}")
CODE=$(jq -r '.code // "-"' "$BODY" 2>/dev/null)
[[ "$CODE" == "2006" ]] && pass "探针1：缺验证码 → code=2006（验证码闸在场）" || bad "探针1：缺验证码 → code=$CODE（期望 2006；若 2001 说明验证码没校验）"
[[ "$HTTP" == "401" ]] && pass "探针1：HTTP=401（与 GlobalExceptionHandler 兜底一致）" || bad "探针1：HTTP=$HTTP（期望 401）"

# 探针 2：形状合法（password≥6 才能过 @Valid，否则切面不计数）→ 前 10 次 2006，第 11 次 1010
RL_FIRST10=0
RL_ELEVENTH=""
RL_SEQ=""
for i in $(seq 1 11); do
    curl -s -o "$BODY" --max-time 20 -X POST "$BASE_URL/auth/login" -H "Content-Type: application/json" \
        --data-binary "{\"username\":\"$PROBE_RL\",\"password\":\"$WRONG_PASSWORD\"}" >/dev/null
    rc_code=$(jq -r '.code // "-"' "$BODY" 2>/dev/null)
    RL_SEQ="$RL_SEQ$rc_code "
    if [[ $i -le 10 ]]; then
        [[ "$rc_code" == "2006" ]] && RL_FIRST10=$((RL_FIRST10 + 1))
    else
        RL_ELEVENTH="$rc_code"
    fi
done
[[ "$RL_FIRST10" == "10" ]] && pass "探针2：前 10 次均为 2006（限流计数在累加，但未超限）" || bad "探针2：前 10 次 code 序列异常：$RL_SEQ"
[[ "$RL_ELEVENTH" == "1010" ]] && pass "探针2：第 11 次 code=1010（限流闸在场）" || bad "探针2：第 11 次 code=$RL_ELEVENTH（期望 1010；说明限流未生效或阈值不对）"

if [[ "$FAIL" -gt 0 ]]; then
    die 5 "AC-0 闸门探针未全过：验证码/限流不在场时，后面的 2001/2018 结论不可信"
fi

# ══════════════════════════════════════════════════════════════════════════
step "3" "AC-2 三态（A 桶：成功登录 → 5 次失败 → 锁定复查 → 登出 → 2019）"
# ══════════════════════════════════════════════════════════════════════════
# 取码 + 登录（每次尝试都必须取新码：验证码一次性消费）
fetch_captcha() {
    local key
    key=$(curl -s --max-time 10 -X POST "$BASE_URL/auth/captcha" -H "Content-Type: application/json" | jq -r '.data.captchaKey // ""')
    [[ -n "$key" ]] || return 1
    bash "$PROJECT_ROOT/scripts/common/captcha-code.sh" --db "$REDIS_DB" "$key"
}
login_http() {  # login_http <user> <pass> [captchaKey captcha]
    local u="$1" p="$2" k="${3:-}" c="${4:-}" body
    if [[ -z "$k" ]]; then body="{\"username\":\"$u\",\"password\":\"$p\"}"
    else body="{\"username\":\"$u\",\"password\":\"$p\",\"captchaKey\":\"$k\",\"captcha\":\"$c\"}"; fi
    curl -s -o "$BODY" -w '%{http_code}' --max-time 25 -X POST "$BASE_URL/auth/login" \
        -H "Content-Type: application/json" --data-binary "$body"
}

# 3.1 成功登录（必须最先：第 5 次后账号已锁，锁定期内任何登录都是 2018）
K=$(curl -s --max-time 10 -X POST "$BASE_URL/auth/captcha" -H "Content-Type: application/json" | jq -r '.data.captchaKey')
C=$(bash "$PROJECT_ROOT/scripts/common/captcha-code.sh" --db "$REDIS_DB" "$K") || die 6 "取码失败（成功登录那一步）"
HTTP=$(login_http "$ACCOUNT" "$TEST_PASSWORD" "$K" "$C")
TOKEN=$(jq -r '.data.accessToken // ""' "$BODY" 2>/dev/null)
CODE=$(jq -r '.code // "-"' "$BODY" 2>/dev/null)
[[ "$CODE" == "200" && -n "$TOKEN" ]] && pass "3.1 账号 $ACCOUNT 成功登录（拿到 token，用于 2019）" || bad "3.1 成功登录失败：code=$CODE（$TEST_PASSWORD 是否是种子密码？）"
# 成功登录应清零计数：这是「第 1 次失败从 4 起算」的前提
[[ "$(redis_cli "$REDIS_DB" EXISTS "login_fail:$ACCOUNT")" == "0" ]] && pass "3.1 成功登录已清空 login_fail:$ACCOUNT" || bad "3.1 成功登录后 login_fail:$ACCOUNT 仍存在"

# 3.2 五次错密码
EXPECT=(4 3 2 1)
FIRST_FAIL_BODY=""
TTL_1=""
TTL_2=""
for i in 1 2 3 4; do
    K=$(curl -s --max-time 10 -X POST "$BASE_URL/auth/captcha" -H "Content-Type: application/json" | jq -r '.data.captchaKey')
    C=$(bash "$PROJECT_ROOT/scripts/common/captcha-code.sh" --db "$REDIS_DB" "$K") || die 6 "第 $i 次取码失败"
    HTTP=$(login_http "$ACCOUNT" "$WRONG_PASSWORD" "$K" "$C")
    CODE=$(jq -r '.code // "-"' "$BODY" 2>/dev/null)
    REM=$(jq -r '.data.remainingAttempts // "-"' "$BODY" 2>/dev/null)
    [[ $i -eq 1 ]] && FIRST_FAIL_BODY="$(cat "$BODY")"
    if [[ "$HTTP" == "401" && "$CODE" == "2001" && "$REM" == "${EXPECT[$((i-1))]}" ]]; then
        pass "3.2 第 $i 次失败：401 + 2001 + remainingAttempts=${EXPECT[$((i-1))]}"
    else
        bad "3.2 第 $i 次失败：http=$HTTP code=$CODE remaining=$REM（期望 401/2001/${EXPECT[$((i-1))]}）"
    fi
    # 变异守卫取样：TTL 必须在第 1 次就已存在，且第 2 次不重置
    [[ $i -eq 1 ]] && TTL_1=$(redis_ttl "$REDIS_DB" "login_fail:$ACCOUNT")
    [[ $i -eq 2 ]] && TTL_2=$(redis_ttl "$REDIS_DB" "login_fail:$ACCOUNT")
done

# 3.2b 变异守卫：expire 必须写在 count==1 之后。
#
# 为什么单列这两条：3.4 只证明「第 6 次没续期」，它区分不了「expire 在 count==1」与
# 「expire 在 count==MAX」。把 LoginAttemptService 的 expire 挪到 count==5 时，
# 前 4 次失败的键永不过期 → 跨天累计 5 次即永久锁死，而 3.4 与 step 6 仍全绿。
# 这两条钉死那个变异：第 1 次失败后 TTL 必须已存在。
if [[ "$TTL_1" =~ ^[0-9]+$ ]] && (( TTL_1 > 0 )); then
    pass "3.2b 第 1 次失败后 TTL=${TTL_1}s 已写入（expire 在 count==1）"
else
    bad "3.2b 第 1 次失败后 TTL=$TTL_1（期望 >0；-1 说明 expire 被挪到 count==MAX，前 4 次永不过期）"
fi
if [[ "$TTL_2" =~ ^[0-9]+$ && "$TTL_1" =~ ^[0-9]+$ ]] && (( TTL_2 <= TTL_1 )); then
    pass "3.2b 第 2 次失败后 TTL 未被重置（${TTL_1}s → ${TTL_2}s）"
else
    bad "3.2b 第 2 次失败后 TTL 被重置（${TTL_1}s → ${TTL_2}s）"
fi

# 3.3 第 5 次 → 2018
K=$(curl -s --max-time 10 -X POST "$BASE_URL/auth/captcha" -H "Content-Type: application/json" | jq -r '.data.captchaKey')
C=$(bash "$PROJECT_ROOT/scripts/common/captcha-code.sh" --db "$REDIS_DB" "$K") || die 6 "第 5 次取码失败"
HTTP=$(login_http "$ACCOUNT" "$WRONG_PASSWORD" "$K" "$C")
CODE=$(jq -r '.code // "-"' "$BODY" 2>/dev/null)
RETRY=$(jq -r '.data.retryAfterMinutes // "-"' "$BODY" 2>/dev/null)
[[ "$HTTP" == "429" && "$CODE" == "2018" ]] && pass "3.3 第 5 次失败：429 + 2018（锁定态独立出码）" || bad "3.3 第 5 次失败：http=$HTTP code=$CODE（期望 429/2018）"
if [[ "$RETRY" =~ ^[0-9]+$ ]] && (( RETRY >= 14 && RETRY <= 15 )); then
    pass "3.3 retryAfterMinutes=$RETRY ∈ [14,15]"
else
    bad "3.3 retryAfterMinutes=$RETRY（期望 14..15）"
fi
jq -e '.data | has("username") | not' "$BODY" >/dev/null 2>&1 && pass "3.3 2018 载荷不含身份字段" || bad "3.3 2018 载荷暴露了身份字段"

# 3.4 锁定期内第 6 次：仍 2018，计数不累加、TTL 不续期
COUNT_BEFORE=$(redis_cli "$REDIS_DB" GET "login_fail:$ACCOUNT")
TTL_BEFORE=$(redis_ttl "$REDIS_DB" "login_fail:$ACCOUNT")
K=$(curl -s --max-time 10 -X POST "$BASE_URL/auth/captcha" -H "Content-Type: application/json" | jq -r '.data.captchaKey')
C=$(bash "$PROJECT_ROOT/scripts/common/captcha-code.sh" --db "$REDIS_DB" "$K") || die 6 "锁定复查取码失败"
HTTP=$(login_http "$ACCOUNT" "$WRONG_PASSWORD" "$K" "$C")
CODE=$(jq -r '.code // "-"' "$BODY" 2>/dev/null)
COUNT_AFTER=$(redis_cli "$REDIS_DB" GET "login_fail:$ACCOUNT")
TTL_AFTER=$(redis_ttl "$REDIS_DB" "login_fail:$ACCOUNT")
[[ "$HTTP" == "429" && "$CODE" == "2018" ]] && pass "3.4 锁定期内再试仍 429 + 2018" || bad "3.4 锁定期内再试：http=$HTTP code=$CODE（期望 429/2018）"
[[ "$COUNT_BEFORE" == "5" && "$COUNT_AFTER" == "5" ]] && pass "3.4 计数未累加（前后均=5）" || bad "3.4 计数变化：$COUNT_BEFORE → $COUNT_AFTER（期望 5→5）"
if [[ "$TTL_AFTER" =~ ^[0-9]+$ && "$TTL_BEFORE" =~ ^[0-9]+$ ]] && (( TTL_AFTER <= TTL_BEFORE )); then
    pass "3.4 TTL 未续期（${TTL_BEFORE}s → ${TTL_AFTER}s，<= 成立）"
else
    bad "3.4 TTL 疑似续期或被重置：${TTL_BEFORE}s → ${TTL_AFTER}s"
fi

# 3.5 登出 → 旧 token 打受保护端点 → 2019
if [[ -n "$TOKEN" ]]; then
    curl -s -o /dev/null --max-time 20 -X POST "$BASE_URL/auth/logout" -H "Authorization: Bearer $TOKEN"
    HTTP=$(curl -s -o "$BODY" -w '%{http_code}' --max-time 20 "$BASE_URL/auth/me" -H "Authorization: Bearer $TOKEN")
    CODE=$(jq -r '.code // "-"' "$BODY" 2>/dev/null)
    HAS_DATA=$(jq -r 'has("data")' "$BODY" 2>/dev/null)
    [[ "$HTTP" == "401" && "$CODE" == "2019" ]] && pass "3.5 登出后旧 token：401 + 2019" || bad "3.5 登出后旧 token：http=$HTTP code=$CODE（期望 401/2019）"
    [[ "$HAS_DATA" == "false" ]] && pass "3.5 2019 响应不含 data 键（不泄露吊销原因）" || bad "3.5 2019 响应含 data 键"
else
    bad "3.5 无 token，跳过 2019 断言（上游成功登录失败）"
fi

# ══════════════════════════════════════════════════════════════════════════
step "4" "AC-2 防枚举（同一次尝试序号比对）"
# ══════════════════════════════════════════════════════════════════════════
K=$(curl -s --max-time 10 -X POST "$BASE_URL/auth/captcha" -H "Content-Type: application/json" | jq -r '.data.captchaKey')
C=$(bash "$PROJECT_ROOT/scripts/common/captcha-code.sh" --db "$REDIS_DB" "$K") || die 6 "防枚举取码失败"
HTTP_ENUM=$(login_http "$PROBE_ENUM" "$WRONG_PASSWORD" "$K" "$C")
ENUM_BODY="$(cat "$BODY")"
CODE_ENUM=$(jq -r '.code // "-"' "$BODY" 2>/dev/null)
REM_ENUM=$(jq -r '.data.remainingAttempts // "-"' "$BODY" 2>/dev/null)
CODE_REAL=$(printf '%s' "$FIRST_FAIL_BODY" | jq -r '.code // "-"')
REM_REAL=$(printf '%s' "$FIRST_FAIL_BODY" | jq -r '.data.remainingAttempts // "-"')
KEYS_ENUM=$(printf '%s' "$ENUM_BODY" | jq -r '(.data // {}) | keys | sort | join(",")')
KEYS_REAL=$(printf '%s' "$FIRST_FAIL_BODY" | jq -r '(.data // {}) | keys | sort | join(",")')
[[ "$HTTP_ENUM" == "401" && "$CODE_ENUM" == "$CODE_REAL" && "$REM_ENUM" == "$REM_REAL" ]] \
    && pass "4 不存在账号与真实账号「第 1 次失败」一致：401 / $CODE_ENUM / remaining=$REM_ENUM" \
    || bad "4 不一致：enum(http=$HTTP_ENUM code=$CODE_ENUM rem=$REM_ENUM) vs real(code=$CODE_REAL rem=$REM_REAL)"
[[ "$KEYS_ENUM" == "$KEYS_REAL" ]] && pass "4 data 键集合一致（$KEYS_ENUM）" || bad "4 data 键集合不同：enum=[$KEYS_ENUM] real=[$KEYS_REAL]"

# ══════════════════════════════════════════════════════════════════════════
step "6" "AC-5 期满解锁（B 桶：$B_ACCOUNT，独立限流桶）"
# ══════════════════════════════════════════════════════════════════════════
# 本步只回答一个问题：**被锁的用户等锁窗过去之后，能不能真的回来**。
#
# 为什么不能直接「删键 → 登录成功」：
#   那证明的只是「键没了能登录」，而「键为什么会没」完全没被证明。
#   删掉 LoginAttemptService:131 的 expire(...) 后那种写法的脚本依然全绿——
#   因为 TTL 是脚本自己造的。所以顺序必须是：
#     ① 5 次失败（产品自己把键写成 5 / 900s）
#     ② 先断言 TTL 是产品写的（此刻唯一能证明 expire() 生效的断言）——这一步是守卫
#     ③ 才由测试侧把 TTL 压到 1s（压缩的是数据侧时间，不是产品代码的锁定时长）
#     ④ 轮询到键消失（-2）
#     ⑤ 正确密码 → 200（从 2018 转 200）
#     ⑥ 再错一次 → 计数从 1 重新起算（remaining=4），证明锁不是永久残留
#
# 限流预算：本步共 7 次登录（5 失败 + 1 成功 + 1 失败）< 10/60s；B_ACCOUNT 是独立桶，
# 不会与 A 桶互相拖累。**本步不得再加请求**，否则会撞 1010，表现为与解锁无关的红。
KEY_B="login_fail:$B_ACCOUNT"
FAIL_BEFORE_6=$FAIL
redis_cli "$REDIS_DB" DEL "$KEY_B" >/dev/null
[[ "$(redis_cli "$REDIS_DB" EXISTS "$KEY_B")" == "0" ]] && pass "6.0 起点干净：$KEY_B 不存在" || bad "6.0 起点残留 $KEY_B（解锁结论不可信）"

LOCK_CODE=""
LOCK_HTTP=""
for i in 1 2 3 4 5; do
    K=$(curl -s --max-time 10 -X POST "$BASE_URL/auth/captcha" -H "Content-Type: application/json" | jq -r '.data.captchaKey')
    C=$(bash "$PROJECT_ROOT/scripts/common/captcha-code.sh" --db "$REDIS_DB" "$K") || die 7 "6.1 第 $i 次取码失败"
    HTTP=$(login_http "$B_ACCOUNT" "$WRONG_PASSWORD" "$K" "$C")
    CODE=$(jq -r '.code // "-"' "$BODY" 2>/dev/null)
    REM=$(jq -r '.data.remainingAttempts // "-"' "$BODY" 2>/dev/null)
    if [[ $i -lt 5 ]]; then
        [[ "$HTTP" == "401" && "$CODE" == "2001" && "$REM" == "$((5-i))" ]] \
            && pass "6.1 第 $i 次失败：401 + 2001 + remainingAttempts=$((5-i))" \
            || bad "6.1 第 $i 次失败：http=$HTTP code=$CODE remaining=$REM（期望 401/2001/$((5-i))）"
    else
        LOCK_HTTP="$HTTP"; LOCK_CODE="$CODE"
        [[ "$HTTP" == "429" && "$CODE" == "2018" ]] \
            && pass "6.1 第 5 次失败：429 + 2018（已锁定）" \
            || bad "6.1 第 5 次失败：http=$HTTP code=$CODE（期望 429/2018）"
    fi
done

# ② 产品的 TTL 必须在场（删掉 LoginAttemptService 的 expire 这一行，这里就红）
[[ "$(redis_cli "$REDIS_DB" GET "$KEY_B")" == "5" ]] && pass "6.2 计数=5" || bad "6.2 计数=$(redis_cli "$REDIS_DB" GET "$KEY_B")（期望 5）"
TTL_PRODUCT=$(redis_ttl "$REDIS_DB" "$KEY_B")
if [[ "$TTL_PRODUCT" =~ ^[0-9]+$ ]] && (( TTL_PRODUCT > 0 && TTL_PRODUCT <= 900 )); then
    pass "6.2 产品自己写过 TTL=${TTL_PRODUCT}s（∈(0,900]，expire() 生效）"
else
    bad "6.2 $KEY_B 的 TTL=$TTL_PRODUCT（期望 (0,900]；-1 表示无过期 → 锁永久化，-2 表示键已成不存在）"
fi
# 量级守卫：与 15 分钟窗口同量级（≥600s），排除「秒级误配」；
# 上限用 900 而不是 [890,900]：取码/登录往返在慢机器上会吃掉十秒级，卡死区间会造与解锁无关的假红。
if [[ "$TTL_PRODUCT" =~ ^[0-9]+$ ]] && (( TTL_PRODUCT >= 600 )); then
    pass "6.2 TTL 量级正确（${TTL_PRODUCT}s ≥ 600s，15 分钟窗口）"
else
    bad "6.2 TTL 量级异常：${TTL_PRODUCT}s（期望 ≥600s）"
fi

# ③ 压缩数据侧时间：只改这个键的 TTL，产品代码的 LOCK_DURATION_MINUTES 一行不动
EXPIRE_RC=$(redis_cli "$REDIS_DB" EXPIRE "$KEY_B" 1)
[[ "$EXPIRE_RC" == "1" ]] && pass "6.3 EXPIRE 返回 1（键存在且 TTL 已设为 1s）" || bad "6.3 EXPIRE 返回 $EXPIRE_RC（期望 1）"

# ④ 轮询到期（上限 10s，打印实际等待秒数，便于区分「真到期」与「脚本睡过去」）
WAITED=0
while (( WAITED < 10 )); do
    [[ "$(redis_ttl "$REDIS_DB" "$KEY_B")" == "-2" ]] && break
    sleep 1
    WAITED=$((WAITED + 1))
done
TTL_NOW=$(redis_ttl "$REDIS_DB" "$KEY_B")
[[ "$TTL_NOW" == "-2" ]] && pass "6.4 键已自然到期（等待 ${WAITED}s，TTL=-2）" || bad "6.4 键未到期：等待 ${WAITED}s 后 TTL=$TTL_NOW（期望 -2）"
[[ "$(redis_cli "$REDIS_DB" EXISTS "$KEY_B")" == "0" ]] && pass "6.4 EXISTS=0" || bad "6.4 键仍存在（EXISTS=1）"

# ⑤ 从 2018 转 200：同一账号、正确密码、新验证码
K=$(curl -s --max-time 10 -X POST "$BASE_URL/auth/captcha" -H "Content-Type: application/json" | jq -r '.data.captchaKey')
C=$(bash "$PROJECT_ROOT/scripts/common/captcha-code.sh" --db "$REDIS_DB" "$K") || die 7 "6.5 期满后取码失败"
HTTP=$(login_http "$B_ACCOUNT" "$TEST_PASSWORD" "$K" "$C")
CODE=$(jq -r '.code // "-"' "$BODY" 2>/dev/null)
TOKEN_B=$(jq -r '.data.accessToken // ""' "$BODY" 2>/dev/null)
if [[ "$LOCK_HTTP" == "429" && "$LOCK_CODE" == "2018" && "$HTTP" == "200" && "$CODE" == "200" && -n "$TOKEN_B" ]]; then
    pass "6.5 期满解锁：2018/429 → 200/200（拿到 token）"
else
    bad "6.5 期满解锁失败：锁定态($LOCK_HTTP/$LOCK_CODE) → 解锁后($HTTP/$CODE)，token=${TOKEN_B:+有}${TOKEN_B:-无}"
fi
[[ "$(redis_cli "$REDIS_DB" EXISTS "$KEY_B")" == "0" ]] && pass "6.5 登录后 $KEY_B 不存在（成功路径清空了计数）" || bad "6.5 登录后 $KEY_B 仍存在"

# ⑥ 计数从 1 重新起算（不是沿用旧的 5）：再错一次应为 401/2001/remaining=4
K=$(curl -s --max-time 10 -X POST "$BASE_URL/auth/captcha" -H "Content-Type: application/json" | jq -r '.data.captchaKey')
C=$(bash "$PROJECT_ROOT/scripts/common/captcha-code.sh" --db "$REDIS_DB" "$K") || die 7 "6.6 复算取码失败"
HTTP=$(login_http "$B_ACCOUNT" "$WRONG_PASSWORD" "$K" "$C")
CODE=$(jq -r '.code // "-"' "$BODY" 2>/dev/null)
REM=$(jq -r '.data.remainingAttempts // "-"' "$BODY" 2>/dev/null)
[[ "$HTTP" == "401" && "$CODE" == "2001" && "$REM" == "4" ]] \
    && pass "6.6 解锁后重新计数：401 + 2001 + remaining=4（从 1 起算）" \
    || bad "6.6 解锁后复算异常：http=$HTTP code=$CODE remaining=$REM（期望 401/2001/4）"

# 收尾：清掉 B 桶的残留，避免影响重复运行
redis_cli "$REDIS_DB" DEL "$KEY_B" >/dev/null
[[ "$(redis_cli "$REDIS_DB" EXISTS "$KEY_B")" == "0" ]] && pass "6.7 收尾清理：$KEY_B 已删除" || bad "6.7 收尾清理失败"

# ══════════════════════════════════════════════════════════════════════════
step "9" "汇总"
# ══════════════════════════════════════════════════════════════════════════
TOTAL=$((CHECK))
printf '\n  断言 %s 条 / 失败 %s 条\n' "$TOTAL" "$FAIL"
{
    echo "Phase 10 登录三态真实验收 —— $TS"
    echo "端口 $PORT / Redis DB $REDIS_DB / 账号 $ACCOUNT + $B_ACCOUNT（期满解锁）"
    echo "断言 $TOTAL 条 / 失败 $FAIL 条"
    echo "实例日志：$LOG"
} > "$REPORT"
printf '  留档：%s\n' "$REPORT"

# 证据清单（受跟踪）：截图不可 diff、两次运行 sha 相同，所以"跑过且通过"以这份 JSON 为准。
# 见 docs/证据归档/manifests/README.md
source "$PROJECT_ROOT/scripts/common/evidence-manifest.sh"
write_evidence_manifest "login-3state" "$([[ "$FAIL" -gt 0 ]] && echo 6 || echo 0)" "$TOTAL" "$FAIL" \
    "$(printf '{"redisDb":%s,"account":"%s","unlockAccount":"%s","assertions":%s,"failed":%s}' \
        "$REDIS_DB" "$ACCOUNT" "$B_ACCOUNT" "$TOTAL" "$FAIL")"

if [[ "$FAIL" -gt 0 ]]; then
    echo "  结论：FAIL（$FAIL 条断言未通过，见上）" >&2
    # 退出码按「失败的断言落在哪一段」区分，便于 CI 一眼看出是三态坏了还是解锁坏了
    if (( FAIL > FAIL_BEFORE_6 )); then
        echo "  退出码：7（AC-5 期满解锁段有失败）" >&2
        exit 7
    fi
    echo "  退出码：6（AC-2 三态段有失败）" >&2
    exit 6
fi
echo "  结论：PASS"
exit 0

