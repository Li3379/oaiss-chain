#!/usr/bin/env bash
# ============================================================================
# Phase 22 / 22-01 六：真实 Fabric profile 下的「同一 reportID 两次链写入」验收
#                   （ROADMAP 判据 4 的唯一执行证据，W1）
#
# 为什么必须是这个路径 —— 一条容易写错的路径说明
# ----------------------------------------------------------------------------
# 能产生「同一 reportID 两次链写入」的路径**不是**「审核驳回 → 重提」：
#   `CarbonService.autoCommitToChain` 只存在于 `reviewReport` 的 **APPROVE** 分支，
#   REJECT 分支（`:490-493`）从不触链。因此一份被 `reviewReport` 驳回的报告
#   **从未上过链**，对它重提再通过只是一次链写入，旧链码本来就会成功。
#   那种脚本在 reject-on-exists 链码下也照样通过，是**假证据**。
#
# 唯一能写出两次的路径：
#   审核通过（链写入 #1）→ 认证驳回（`certifyReport` 只把 DB 侧 status=4 /
#   blockchainTxHash=null / onChainAt=null，**链上键不动**，见 `CarbonService:1187-1189`）
#   → 企业修改重提 → 再次审核通过（链写入 #2，同一个 reportID）。
#   `certifyReport` 的状态前置是 APPROVED || ON_CHAIN（`:1152`），正是这条路径的入口。
#
# 可证伪性（本脚本之所以是证据而不是自证）
# ----------------------------------------------------------------------------
#   `--negative-control` 模式把第 5–7 步的断言全部反转，用于在**部署覆盖写链码之前**
#   （链码仍是 reject-on-exists 的 1.2/seq1）运行。此时死锁应被真实复现，脚本应
#   **退出 0 并报告观察到的死锁**（status=3、txHash=null、1 个版本、命中 already exists）。
#   若脚本在该状态下仍然断言「成功上链」，说明它退回了不可证伪的形态。
#   正向模式若在部署前跑，**必须非零退出**。
#
# 用法：
#   bash scripts/api/phase22-resubmit-chain.sh                    # 正向（链码须已是覆盖写）
#   bash scripts/api/phase22-resubmit-chain.sh --negative-control  # 负向对照（链码须仍是旧行为）
#   bash scripts/api/phase22-resubmit-chain.sh --port 8083         # 换端口
#
# 退出码：
#    0  期望全部满足（负向模式下「死锁如期复现」也算 0）
#    2  依赖容器未运行 / 必要命令缺失
#    3  找不到可用端口（默认 8082；被占用时自动顺延，绝杀他人进程）
#    4  后端未在 180 秒内启动（或健康端点不可连通）
#    5  步 0a 准入证书前置失败
#    6  步 0b 密钥对前置失败
#    7  步 1 建报告 / 提交失败
#    8  步 2 首次审核通过（链写入 #1）失败
#    9  步 3 认证驳回失败
#   10  步 4 修改重提失败（或 reportNo 变化）
#   11  步 5 二次审核通过结果与期望不符（正向期望 status=5+新 txHash；负向期望 status=3+null）
#   12  步 6 链上版本数 / 快照读回断言失败
#   13  步 7 日志 grep 断言失败
# ============================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

MODE="positive"
PORT="8082"
CHANNEL="${FABRIC_CHANNEL_NAME:-mychannel}"
CC_NAME="${FABRIC_CHAINCODE_NAME:-carbon-chaincode}"
CLI_CONTAINER="${FABRIC_CLI_CONTAINER:-fabric-cli}"
MYSQL_CONTAINER="${MYSQL_CONTAINER:-oaiss-mysql}"
REDIS_CONTAINER="${REDIS_CONTAINER:-oaiss-redis}"
BACKEND_PID=""

while [ $# -gt 0 ]; do
    case "$1" in
        --negative-control) MODE="negative-control"; shift ;;
        --port)
            if [ $# -lt 2 ]; then echo "缺少 --port 的端口值" >&2; exit 2; fi
            PORT="$2"; shift 2 ;;
        -h|--help) sed -n '2,55p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "未知参数: $1（用 --help 查看用法）" >&2; exit 2 ;;
    esac
done

case "$PORT" in
    ''|*[!0-9]*) echo "--port 需要一个数字端口（收到 '$PORT'）。" >&2; exit 2 ;;
esac

LOG="${TMPDIR:-/tmp}/gsd-22-01-resubmit-chain-$PORT.log"
CHECKS=0
FAILURES=0

# peer 日志只统计**本次运行之后**的行：否则上一次跑的命中会被算进这一次，
# 正向模式会因历史遗留行而假红，负向模式会因历史遗留行而假绿（更危险）。
# docker logs --since 接受 RFC3339 / 相对时间；这里统一用 RFC3339（UTC）。
PEER_LOG_SINCE=$(date -u +"%Y-%m-%dT%H:%M:%SZ")

pass()  { CHECKS=$((CHECKS + 1)); printf '  [PASS] %s\n' "$1"; }
bad()   { CHECKS=$((CHECKS + 1)); FAILURES=$((FAILURES + 1)); printf '  [FAIL] %s\n' "$1"; }
step()  { printf '\n【%s】%s\n' "$1" "$2"; }
die()   { local code="$1"; shift; printf '\n[FATAL] %s\n' "$*" >&2; exit "$code"; }
dump()  { printf '%s\n' "$1" | head -c 1600; printf '\n'; }

# port_free / pick_port 已上移到 scripts/common/test-helpers.sh（2026-11-27 去重）。
# 因此必须在 step 0 之前 source：本脚本在 :163 就要 pick_port，
# 而 source 原本在后段（原 :222），删掉本地副本会 command not found。
# helper 内部 `set -euo pipefail`，source 后立刻 `set +e` 恢复本脚本原本的 `-uo pipefail`。
# shellcheck source=../common/test-helpers.sh
source "$PROJECT_ROOT/scripts/common/test-helpers.sh"
set +e

# 兜底收尾：杀本次启动的后端。端口在启动前已确认为空，该端口上的监听者只可能是本次的。
cleanup() {
    local rc=$?
    trap - EXIT INT TERM
    if [ -n "$BACKEND_PID" ] && kill -0 "$BACKEND_PID" 2>/dev/null; then
        echo
        echo "  收尾：终止本次启动的后端进程（PID $BACKEND_PID）"
        kill -TERM "$BACKEND_PID" 2>/dev/null || true
        wait "$BACKEND_PID" 2>/dev/null || true
    fi
    local port_pid
    port_pid=$(netstat -ano 2>/dev/null \
        | tr -d '\r' \
        | grep -E "[:.]${PORT}[[:space:]]" \
        | grep -i 'LISTENING' \
        | awk '{print $NF}' | head -1)
    if [ -n "${port_pid:-}" ]; then
        echo "  收尾：端口 $PORT 仍被 PID $port_pid 占用，强制终止"
        kill -9 "$port_pid" 2>/dev/null || true
        taskkill //F //PID "$port_pid" >/dev/null 2>&1 || true
    fi
    # cleanup_body_dir 定义在第 0 步之后（那里才 mktemp）。若脚本在它定义之前就退出
    # （例如后端启动失败走 exit 4），直接调用会打印「command not found」——
    # 那条噪声会被误读成第二个故障，所以先确认函数存在。
    if declare -F cleanup_body_dir >/dev/null 2>&1; then
        cleanup_body_dir
    fi
    exit "$rc"
}
trap cleanup EXIT INT TERM

echo "=========================================="
echo " Phase 22 同一 reportID 双写验收"
echo " 模式: $MODE"
echo " 端口: $PORT"
echo " 日志: $LOG"
echo "=========================================="

if [ "$MODE" = "negative-control" ]; then
    echo "  说明：本模式期望**死锁如期复现**（链码仍为 reject-on-exists 的 1.2/seq1）。"
    echo "        退出 0 = 脚本对旧行为有感知；这不是「判据 4 达成」。"
fi

# ══════════════════════════════════════════════════════════════════════════
step "0" "前置检查 + 启动独立端口的 fabric-profile 后端"
# ══════════════════════════════════════════════════════════════════════════

command -v docker >/dev/null 2>&1 || die 2 "未找到 docker 命令"
command -v curl   >/dev/null 2>&1 || die 2 "未找到 curl 命令"

RUNNING=$(docker ps --format '{{.Names}}' 2>/dev/null | tr -d '\r')
MISSING=""
for c in "$MYSQL_CONTAINER" "$REDIS_CONTAINER" peer0.org1.example.com orderer.example.com "$CLI_CONTAINER"; do
    printf '%s\n' "$RUNNING" | grep -qx "$c" || MISSING="$MISSING $c"
done
[ -z "$MISSING" ] || die 2 "容器未运行:$MISSING"
pass "依赖容器均在运行（mysql / redis / peer0 / orderer / fabric-cli）"

CHOSEN_PORT=$(pick_port "$PORT") || die 3 "在 $PORT..$((PORT + 12)) 区间未找到空闲端口"
if [ "$CHOSEN_PORT" != "$PORT" ]; then
    echo "  提示：原端口 $PORT 不可用，本次改用 $CHOSEN_PORT"
    PORT="$CHOSEN_PORT"
    LOG="${TMPDIR:-/tmp}/gsd-22-01-resubmit-chain-$PORT.log"
fi
BASE="http://localhost:$PORT/api/v1"
pass "端口 $PORT 空闲（BASE=$BASE）"

: > "$LOG"
(
    cd "$PROJECT_ROOT" || exit 1
    # captcha 默认 true（application.yml:155），不关则第 1 步登录直接返回验证码错误，
    # 整片红但根因与判据 4 无关。smoke-validate-startup.sh:153 正是为此显式关掉它。
    export SECURITY_CAPTCHA_ENABLED=false
    # 显式关配额：让脚本确定性地跳过 validatePrerequisites / assertBenchmarkAvailable，
    # 否则一旦宿主 .env 打开该开关，审核会因缺基准值失败（失败原因与判据 4 无关）。
    export QUOTA_ALLOCATION_ENABLED=false
    exec bash scripts/start-backend.sh --with-fabric --port "$PORT"
) > "$LOG" 2>&1 &
BACKEND_PID=$!
pass "已提交启动（PID $BACKEND_PID）"

STARTED=false
for i in $(seq 1 36); do
    if grep -q "Started OaissChainApplication" "$LOG" 2>/dev/null; then
        STARTED=true
        echo "  （第 $i 轮命中启动日志，约 $((i * 5)) 秒）"
        break
    fi
    if ! kill -0 "$BACKEND_PID" 2>/dev/null; then
        echo "  启动进程已退出，未出现 Started OaissChainApplication。日志尾部：" >&2
        tail -60 "$LOG" >&2
        exit 4
    fi
    sleep 5
done
[ "$STARTED" = true ] || { echo "  180 秒内未启动，日志尾部：" >&2; tail -60 "$LOG" >&2; exit 4; }
pass "后端已启动"

HEALTH_CODE=""
for i in $(seq 1 12); do
    HEALTH_CODE=$(curl -s -o /dev/null -w "%{http_code}" --connect-timeout 3 --max-time 10 \
        "$BASE/actuator/health" 2>/dev/null || echo "000")
    case "$HEALTH_CODE" in 200|503) break ;; esac
    sleep 5
done
case "$HEALTH_CODE" in
    200) pass "健康端点 HTTP 200" ;;
    503) pass "健康端点 HTTP 503（MinIO 健康指示器 DOWN，非启动失败）" ;;
    *)   echo "  健康端点返回 $HEALTH_CODE" >&2; exit 4 ;;
esac

# helper 已在 step 0 之前 source（见 :92-98），这里只把 BASE_URL 指向本次实例。
BASE_URL="$BASE"

have_jq() { command -v jq >/dev/null 2>&1; }
# 注意：Windows 上 jq 输出带 CRLF，未剥离会让 "$RID" 带尾随 \r，
# 拼出的 JSON 变成 {"reportId":2\r,...} —— 后端回 1001「请求体格式错误」，
# 而根因看起来像接口问题。所有取值一律 tr -d '\r'。
body_code() {
    if have_jq; then printf '%s' "$1" | jq -r '.code // empty' 2>/dev/null | tr -d '\r'
    else extract_field "$1" "code" | tr -d '\r'; fi
}
data_of() {
    if have_jq; then printf '%s' "$1" | jq -r ".data.$2 // empty" 2>/dev/null | tr -d '\r'
    else extract_data_field "$1" "$2" | tr -d '\r'; fi
}
# 读取可能为 null 的字段：返回字符串 "null" 表示 JSON null 或字段缺失
data_or_null() {
    if have_jq; then printf '%s' "$1" | jq -r ".data.$2 // \"null\"" 2>/dev/null | tr -d '\r'
    else local v; v=$(extract_data_field "$1" "$2" | tr -d '\r'); printf '%s' "${v:-null}"; fi
}

# 请求体一律经由临时文件传递。
#
# 为什么不能直接 `-d "$body"`：Git Bash 在把参数交给原生 curl.exe 时按本机 ANSI
# 代码页（GBK）转码，中文批注会变成 GBK 字节，后端 Jackson 报
# `JSON parse error: Invalid UTF-8 middle byte 0xd7`，返回 1001「请求体格式错误」。
# 看起来像接口问题，实际是 shell 传参的编码问题。文件是字节直传，不受此影响。
TMP_BODY_DIR=$(mktemp -d "${TMPDIR:-/tmp}/p22-body-XXXXXX")
cleanup_body_dir() { rm -rf "$TMP_BODY_DIR" 2>/dev/null || true; }

post_json() {  # post_json <path> <token> <body>
    local f="$TMP_BODY_DIR/post-$$-$RANDOM.json"
    printf '%s' "$3" > "$f"
    if have_jq; then
        jq -e . "$f" >/dev/null 2>&1 || die 7 "内部错误：POST $1 的请求体不是合法 JSON：$3"
    fi
    curl -s $CURL_OPTS -X POST "$BASE$1" \
        -H "Authorization: Bearer $2" -H "Content-Type: application/json; charset=UTF-8" \
        --data-binary "@$f" 2>/dev/null
}
put_json() {
    local f="$TMP_BODY_DIR/put-$$-$RANDOM.json"
    printf '%s' "$3" > "$f"
    if have_jq; then
        jq -e . "$f" >/dev/null 2>&1 || die 10 "内部错误：PUT $1 的请求体不是合法 JSON：$3"
    fi
    curl -s $CURL_OPTS -X PUT "$BASE$1" \
        -H "Authorization: Bearer $2" -H "Content-Type: application/json; charset=UTF-8" \
        --data-binary "@$f" 2>/dev/null
}
get_json() {
    curl -s $CURL_OPTS "$BASE$1" -H "Authorization: Bearer $2" 2>/dev/null
}

# ══════════════════════════════════════════════════════════════════════════
step "0a" "准入证书前置（企业 1）：0 行才签发，已有则跳过"
# ══════════════════════════════════════════════════════════════════════════

ADMIN_LOGIN=$(login_user "admin")
[ "$(body_code "$ADMIN_LOGIN")" = "200" ] \
    || die 5 "admin 登录失败（code=$(body_code "$ADMIN_LOGIN")）。若为验证码错误，检查 SECURITY_CAPTCHA_ENABLED 是否生效。原响应：$(dump "$ADMIN_LOGIN")"
TOKEN_ADMIN=$(data_of "$ADMIN_LOGIN" "accessToken")
[ -n "$TOKEN_ADMIN" ] || die 5 "admin 登录无 accessToken：$(dump "$ADMIN_LOGIN")"
pass "admin 登录 code=200"

QUAL_COUNT=$(run_mysql "SELECT COUNT(*) FROM enterprise_qualification WHERE enterprise_id=1 AND status=1 AND (expiry_date IS NULL OR expiry_date >= CURDATE())" 2>/dev/null | tr -d '\r' | head -1)
case "$QUAL_COUNT" in ''|*[!0-9]*)
    die 5 "读不到 enterprise_qualification 计数（实际 '$QUAL_COUNT'）" ;;
esac

if [ "$QUAL_COUNT" -gt 0 ]; then
    pass "企业 1 已有有效准入证书（$QUAL_COUNT 行），跳过签发"
else
    echo "  企业 1 无有效准入证书，调用签发接口..."
    ISSUE=$(post_json "/admin/enterprise-admission/1/issue" "$TOKEN_ADMIN" '{}')
    echo "  原始响应："; dump "$ISSUE"
    [ "$(body_code "$ISSUE")" = "200" ] || die 5 "签发准入证书失败：code=$(body_code "$ISSUE")"
    CERT_NO=$(data_of "$ISSUE" "certificateNo")
    [ -n "$CERT_NO" ] || die 5 "签发响应无 certificateNo"
    QUAL_AFTER=$(run_mysql "SELECT COUNT(*) FROM enterprise_qualification WHERE enterprise_id=1 AND status=1 AND (expiry_date IS NULL OR expiry_date >= CURDATE())" 2>/dev/null | tr -d '\r' | head -1)
    [ "${QUAL_AFTER:-0}" -ge 1 ] || die 5 "签发后复查计数仍为 ${QUAL_AFTER:-0}"
    pass "已签发准入证书 certificateNo=$CERT_NO，复查计数=$QUAL_AFTER"
fi

# ══════════════════════════════════════════════════════════════════════════
step "0b" "RSA 密钥对前置（enterprise001）：每次生成（对已有密钥是撤销+新建）"
# ══════════════════════════════════════════════════════════════════════════

E1_LOGIN=$(login_user "enterprise001")
[ "$(body_code "$E1_LOGIN")" = "200" ] || die 6 "enterprise001 登录失败（code=$(body_code "$E1_LOGIN")）：$(dump "$E1_LOGIN")"
TOKEN_E1=$(data_of "$E1_LOGIN" "accessToken")
[ -n "$TOKEN_E1" ] || die 6 "enterprise001 登录无 accessToken"
pass "enterprise001 登录 code=200"

KP=$(post_json "/signature/keypair/generate" "$TOKEN_E1" '{}')
echo "  原始响应（仅首 400 字符）："; printf '%s\n' "$KP" | head -c 400; echo
[ "$(body_code "$KP")" = "200" ] || die 6 "生成密钥对失败：code=$(body_code "$KP")"
PUBKEY=$(data_of "$KP" "publicKey")
[ -n "$PUBKEY" ] || die 6 "密钥对响应无 publicKey"
pass "密钥对就绪（publicKey 长度 ${#PUBKEY}）"

# ══════════════════════════════════════════════════════════════════════════
step "1" "建报告 + 提交（不传 periodYear/periodQuarter，保证可反复重跑）"
# ══════════════════════════════════════════════════════════════════════════

TS=$(date +%s)
EMISSION_DATA='{"scope1":[{"name":"gas","activity_data":1000,"emission_factor":2.0}],"scope2":[{"name":"electricity","activity_data":5000,"emission_factor":0.6}],"scope3":[{"name":"travel","activity_data":200,"emission_factor":0.15}]}'
EMISSION_ESCAPED=$(printf '%s' "$EMISSION_DATA" | sed 's/"/\\"/g')
TITLE="P22-RESUBMIT-$TS"
PERIOD="2026-Q3"

REQ_BODY="{\"title\":\"$TITLE\",\"accountingPeriod\":\"$PERIOD\",\"reportType\":1,\"emissionData\":\"$EMISSION_ESCAPED\",\"calculationMethod\":\"manual\",\"attachments\":null}"

CREATE=$(post_json "/carbon/reports" "$TOKEN_E1" "$REQ_BODY")
echo "  建报告原始响应："; dump "$CREATE"
[ "$(body_code "$CREATE")" = "200" ] || die 7 "建报告失败：code=$(body_code "$CREATE")"
RID=$(data_of "$CREATE" "id")
RNO=$(data_of "$CREATE" "reportNo")
[ -n "$RID" ] && [ -n "$RNO" ] || die 7 "建报告响应缺 id/reportNo"
pass "报告已建 id=$RID reportNo=$RNO"

SUBMIT=$(post_json "/carbon/reports/$RID/submit" "$TOKEN_E1" '{}')
echo "  提交原始响应："; dump "$SUBMIT"
[ "$(body_code "$SUBMIT")" = "200" ] || die 7 "提交失败：code=$(body_code "$SUBMIT")"
S1=$(data_of "$SUBMIT" "status")
[ "$S1" = "1" ] || die 7 "提交后 status=$S1（期望 1=SUBMITTED）"
pass "已提交 status=1"

# ══════════════════════════════════════════════════════════════════════════
step "2" "审核通过（链写入 #1）"
# ══════════════════════════════════════════════════════════════════════════

RV_LOGIN=$(login_user "reviewer001")
[ "$(body_code "$RV_LOGIN")" = "200" ] || die 8 "reviewer001 登录失败：$(dump "$RV_LOGIN")"
TOKEN_RV=$(data_of "$RV_LOGIN" "accessToken")
[ -n "$TOKEN_RV" ] || die 8 "reviewer001 登录无 accessToken"

REVIEW1=$(post_json "/carbon/review" "$TOKEN_RV" "{\"reportId\":$RID,\"reviewResult\":3,\"reviewComment\":\"Phase22 首审通过（链写入 #1）\"}")
echo "  首审原始响应："; dump "$REVIEW1"
if [ "$(body_code "$REVIEW1")" != "200" ]; then
    echo "  --- 后端日志中 Auto on-chain failed 行 ---"
    grep -n "Auto on-chain failed" "$LOG" 2>/dev/null | tail -5
    die 8 "首审失败：code=$(body_code "$REVIEW1")"
fi
S2=$(data_of "$REVIEW1" "status")
TX1=$(data_or_null "$REVIEW1" "blockchainTxHash")
[ "$S2" = "5" ] || die 8 "首审后 status=$S2（期望 5=ON_CHAIN）。响应：$(dump "$REVIEW1")"
[ "$TX1" != "null" ] && [ -n "$TX1" ] || die 8 "首审后 blockchainTxHash 为空：$(dump "$REVIEW1")"
pass "首审通过 status=5，TX1=$TX1（同一 reportID 的链写入 #1）"

# ══════════════════════════════════════════════════════════════════════════
step "3" "认证驳回同一 RID（只清 DB 侧快照，链上键保留）"
# ══════════════════════════════════════════════════════════════════════════

CERT=$(post_json "/carbon/certify" "$TOKEN_RV" "{\"reportId\":$RID,\"reviewResult\":4,\"reviewComment\":\"Phase22 认证驳回，用于验证重提\"}")
echo "  认证驳回原始响应："; dump "$CERT"
[ "$(body_code "$CERT")" = "200" ] || die 9 "认证驳回失败：code=$(body_code "$CERT")"
S3=$(data_of "$CERT" "status")
TX3=$(data_or_null "$CERT" "blockchainTxHash")
OC3=$(data_or_null "$CERT" "onChainAt")
[ "$S3" = "4" ] || die 9 "认证驳回后 status=$S3（期望 4=REJECTED）"
[ "$TX3" = "null" ] || die 9 "认证驳回后 blockchainTxHash 未清空（实际 '$TX3'）"
[ "$OC3" = "null" ] || die 9 "认证驳回后 onChainAt 未清空（实际 '$OC3'）"
pass "认证驳回 status=4、txHash=null、onChainAt=null（链上键未动，死锁前提成立）"

# ══════════════════════════════════════════════════════════════════════════
step "4" "企业修改（完整请求体）+ 重提，reportNo 必须不变"
# ══════════════════════════════════════════════════════════════════════════

EMISSION_DATA2='{"scope1":[{"name":"gas","activity_data":1200,"emission_factor":2.0}],"scope2":[{"name":"electricity","activity_data":5000,"emission_factor":0.6}],"scope3":[{"name":"travel","activity_data":200,"emission_factor":0.15}]}'
EMISSION_ESCAPED2=$(printf '%s' "$EMISSION_DATA2" | sed 's/"/\\"/g')
# PUT 必须送完整请求体：accountingPeriod/title/reportType/emissionData 均 @NotBlank/@NotNull，
# 只送 emissionData 会先被 @Valid 拦成 400，根本到不了 signReportStrict。
UPDATE_BODY="{\"title\":\"$TITLE\",\"accountingPeriod\":\"$PERIOD\",\"reportType\":1,\"emissionData\":\"$EMISSION_ESCAPED2\",\"calculationMethod\":\"manual\",\"attachments\":null}"

UPDATE=$(put_json "/carbon/reports/$RID" "$TOKEN_E1" "$UPDATE_BODY")
echo "  修改原始响应："; dump "$UPDATE"
[ "$(body_code "$UPDATE")" = "200" ] || die 10 "修改失败：code=$(body_code "$UPDATE")（若为签名相关，检查 0b 的密钥对）"

SUBMIT2=$(post_json "/carbon/reports/$RID/submit" "$TOKEN_E1" '{}')
echo "  重提原始响应："; dump "$SUBMIT2"
[ "$(body_code "$SUBMIT2")" = "200" ] || die 10 "重提失败：code=$(body_code "$SUBMIT2")"
S4=$(data_of "$SUBMIT2" "status")
RNO2=$(data_of "$SUBMIT2" "reportNo")
[ "$S4" = "1" ] || die 10 "重提后 status=$S4（期望 1=SUBMITTED）"
[ "$RNO2" = "$RNO" ] || die 10 "重提后 reportNo 改变：'$RNO' -> '$RNO2'（REQ-S4-03 要求不变）"
pass "已重提 status=1，reportNo 逐字不变（$RNO）"

# ══════════════════════════════════════════════════════════════════════════
step "5" "再次审核通过（链写入 #2，同一个 reportID）"
# ══════════════════════════════════════════════════════════════════════════

REVIEW2=$(post_json "/carbon/review" "$TOKEN_RV" "{\"reportId\":$RID,\"reviewResult\":3,\"reviewComment\":\"Phase22 重提后复审通过（链写入 #2）\"}")
echo "  复审原始响应："; dump "$REVIEW2"
if [ "$(body_code "$REVIEW2")" != "200" ]; then
    echo "  --- 后端日志中 Auto on-chain failed 行 ---"
    grep -n "Auto on-chain failed" "$LOG" 2>/dev/null | tail -5
    die 11 "复审请求失败：code=$(body_code "$REVIEW2")"
fi
S5=$(data_of "$REVIEW2" "status")
TX2=$(data_or_null "$REVIEW2" "blockchainTxHash")

if [ "$MODE" = "negative-control" ]; then
    [ "$S5" = "3" ] || bad "负向：复审后 status=$S5（期望 3=APPROVED，上链被拒后停留）"
    [ "$TX2" = "null" ] || bad "负向：复审后 blockchainTxHash='$TX2'（期望 null）"
    [ "$S5" = "3" ] && [ "$TX2" = "null" ] \
        && pass "负向：复审后 status=3 且 txHash=null —— 旧链码的 reject-on-exists 被真实复现"
    echo "  --- 后端日志中 Auto on-chain failed 行（死锁实证）---"
    grep -n "Auto on-chain failed" "$LOG" 2>/dev/null | tail -3
    echo "  --- 复审响应体（未上链）---"
    printf '%s\n' "$REVIEW2" | head -c 900; echo
else
    [ "$S5" = "5" ] || { echo "  复审响应：$(dump "$REVIEW2")"; grep -n "Auto on-chain failed" "$LOG" 2>/dev/null | tail -5; die 11 "复审后 status=$S5（期望 5=ON_CHAIN）"; }
    [ "$TX2" != "null" ] && [ -n "$TX2" ] || die 11 "复审后 blockchainTxHash 为空：$(dump "$REVIEW2")"
    [ "$TX2" != "$TX1" ] || die 11 "TX2 与 TX1 相同（$TX2）——第二次上链没有产生新交易"
    pass "复审通过 status=5，TX2=$TX2，TX2 != TX1（同一 reportID 的链写入 #2）"
fi

# ══════════════════════════════════════════════════════════════════════════
step "6" "链上版本数 + 快照读回"
# ══════════════════════════════════════════════════════════════════════════
#
# 读哪个键：$RNO（API 建报告响应里的 reportNo），不是 $RID。
#   写侧自 Phase 22 起用 reportNo 做链上 state key，按 $RID 查会读到空历史，
#   版本数恒为 0，本步骤对「覆盖写产生了 2 个版本」这一事实失去鉴别力。
# 为什么这不算放宽判据：
#   · 三条判据（版本数、去重 txHash 数、快照是否含 TX2）字面未改，阈值未改；
#   · $RNO 仍是**API 响应**给出的值（step 1 建报告响应 + step 4 断言重提后逐字不变），
#     本步骤不读后端内部状态、不从 DB 推导，故它仍是绕过服务端的独立证人；
#   · 链上版本由链码直接返回，仍独立于后端的读路径——本步骤证明「链上有几版」，
#     下面 GET /blockchain/report/$RID 才证明「后端读回的是最新一版」。
# 快照读回仍按 $RID：那是 API 的寻址键，也是本修复要覆盖的对外契约。

HISTORY_JSON=$(MSYS_NO_PATHCONV=1 docker exec \
    -e CORE_PEER_LOCALMSPID=Org1MSP \
    -e CORE_PEER_MSPCONFIGPATH=/var/hyperledger/organizations/peerOrganizations/org1.example.com/users/Admin@org1.example.com/msp \
    -e CORE_PEER_ADDRESS=peer0.org1.example.com:7051 \
    -e CORE_PEER_TLS_ROOTCERT_FILE=/var/hyperledger/peer/tls/ca.crt \
    "$CLI_CONTAINER" peer chaincode query -C "$CHANNEL" -n "$CC_NAME" \
    -c "{\"function\":\"QueryReportHistory\",\"Args\":[\"$RNO\"]}" 2>/dev/null | tr -d '\r')
echo "  QueryReportHistory 原始返回："
printf '%s\n' "$HISTORY_JSON" | head -c 2000; echo

if have_jq; then
    VERSION_COUNT=$(printf '%s' "$HISTORY_JSON" | jq -r --arg rno "$RNO" '[.[] | select((.reportNo|tostring) == $rno)] | length' 2>/dev/null)
    DISTINCT_TX=$(printf '%s' "$HISTORY_JSON" | jq -r '[.[] | .txHash // empty] | unique | length' 2>/dev/null)
else
    VERSION_COUNT=$(printf '%s' "$HISTORY_JSON" | grep -o "\"reportNo\":\"$RNO\"" | wc -l | tr -d ' ')
    DISTINCT_TX=$(printf '%s' "$HISTORY_JSON" | grep -o '"txHash":"[^"]*"' | sort -u | wc -l | tr -d ' ')
fi
echo "  版本数（reportNo=$RNO）：${VERSION_COUNT:-?}；去重 txHash 数：${DISTINCT_TX:-?}"

if [ "$MODE" = "negative-control" ]; then
    [ "${VERSION_COUNT:-0}" = "1" ] || bad "负向：链上版本数=${VERSION_COUNT:-?}（期望 1，第二次写入被拒）"
    [ "${VERSION_COUNT:-0}" = "1" ] && pass "负向：链上只有 1 个版本（第二次写入确实没发生）"
else
    [ "${VERSION_COUNT:-0}" -ge 2 ] 2>/dev/null && pass "链上版本数 ${VERSION_COUNT} ≥ 2（ROADMAP 判据 4「键历史返回多个版本」）" \
        || bad "链上版本数 ${VERSION_COUNT:-?}（期望 ≥2）"
    [ "${DISTINCT_TX:-0}" -ge 2 ] 2>/dev/null && pass "去重 txHash 数 ${DISTINCT_TX} ≥ 2（每个版本有独立交易）" \
        || bad "去重 txHash 数 ${DISTINCT_TX:-?}（期望 ≥2）"
fi

SNAPSHOT=$(get_json "/blockchain/report/$RID" "$TOKEN_RV")
echo "  GET /blockchain/report/$RID 原始响应："; dump "$SNAPSHOT"
if [ "$MODE" = "negative-control" ]; then
    if printf '%s' "$SNAPSHOT" | grep -qF "$TX1"; then
        pass "负向：快照读回的是 TX1（#1 那版），未被第二次写入覆盖"
    else
        bad "负向：快照读回不含 TX1"
    fi
else
    [ "$(body_code "$SNAPSHOT")" = "200" ] || bad "GET /blockchain/report/$RID 返回 code=$(body_code "$SNAPSHOT")（期望 200）"
    if printf '%s' "$SNAPSHOT" | grep -qF "$TX2"; then
        pass "快照读回含 TX2（读路径取到最新一版）"
    else
        bad "快照读回不含 TX2"
    fi
fi

# ══════════════════════════════════════════════════════════════════════════
step "7" "日志断言：already exists 的出现次数"
# ══════════════════════════════════════════════════════════════════════════
#
# 必须同时看 peer 日志，不能只看后端日志（这是实测出来的，不是保守起见）：
#   FabricBlockchainService 把 endorser 的 500 包成
#   `io.grpc.StatusRuntimeException: ABORTED: failed to endorse transaction`，
#   链码返回的原文 `report <id> already exists` **不会**冒泡到后端日志。
#   原文只出现在 peer 的 gateway 行：
#     error="chaincode response 500, report 4 already exists"
#   只 grep 后端日志会让「负向对照」永远判零命中，看起来像环境不是旧链码，
#   实际是去看错了日志。两处都查才算真的回答了「判据 4 点名的错误串有没有出现」。

peer_already_exists_hits() {
    docker logs --since "$PEER_LOG_SINCE" peer0.org1.example.com 2>&1 \
        | grep -c "already exists" 2>/dev/null \
        | tr -d '\r' || true
}

BACKEND_HITS=$(grep -c "already exists" "$LOG" 2>/dev/null || true)
BACKEND_HITS=$(printf '%s' "${BACKEND_HITS:-0}" | tr -d '\r')
case "$BACKEND_HITS" in ''|*[!0-9]*) BACKEND_HITS=0 ;; esac

PEER_HITS=$(peer_already_exists_hits)
case "$PEER_HITS" in ''|*[!0-9]*) PEER_HITS=0 ;; esac

TOTAL_HITS=$((BACKEND_HITS + PEER_HITS))
echo "  后端日志命中: $BACKEND_HITS；peer 日志命中: $PEER_HITS"

if [ "$MODE" = "negative-control" ]; then
    if [ "$TOTAL_HITS" -ge 1 ]; then
        pass "负向：already exists 共命中 $TOTAL_HITS 次（旧链码确实拒绝了同一键的第二次写入）"
        [ "$PEER_HITS" -ge 1 ] && { echo "  --- peer 日志命中行 ---"; docker logs --since "$PEER_LOG_SINCE" peer0.org1.example.com 2>&1 | grep "already exists" | tail -3; }
    else
        bad "负向：两处日志均零命中 already exists——本环境当前不是 reject-on-exists 链码，负向对照不成立"
    fi
else
    if [ "$TOTAL_HITS" -eq 0 ]; then
        pass "后端与 peer 日志均零命中 already exists（判据 4 点名的错误串未出现）"
    else
        bad "already exists 共命中 $TOTAL_HITS 次（后端 $BACKEND_HITS / peer $PEER_HITS）"
        [ "$BACKEND_HITS" -gt 0 ] && { echo "  --- 后端命中行及上下文 ---"; grep -n -B 2 -A 5 "already exists" "$LOG" | head -40; }
        [ "$PEER_HITS" -gt 0 ] && { echo "  --- peer 命中行 ---"; docker logs --since "$PEER_LOG_SINCE" peer0.org1.example.com 2>&1 | grep "already exists" | tail -5; }
    fi
fi

# ══════════════════════════════════════════════════════════════════════════
echo
echo "=========================================="
printf ' 模式: %s   检查项: %s   失败: %s\n' "$MODE" "$CHECKS" "$FAILURES"
echo " reportID: $RID   reportNo: $RNO"
echo " TX1: ${TX1:-<none>}"
echo " TX2: ${TX2:-<none>}"
echo " 后端日志: $LOG"
echo "=========================================="

if [ "$FAILURES" -gt 0 ]; then
    exit 1
fi
if [ "$MODE" = "negative-control" ]; then
    echo "  结论（负向对照）：死锁已如期复现 —— 脚本对旧行为有感知，因此在部署后它才有资格证明修复。"
else
    echo "  结论（正向）：同一 reportID 两次链写入均成功，历史保留 ≥2 个版本，无 already exists。"
fi
exit 0
