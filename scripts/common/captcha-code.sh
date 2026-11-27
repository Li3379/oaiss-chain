#!/usr/bin/env bash
# ============================================================================
# 取验证码明文 —— 唯一实现
#
# 用法：captcha-code.sh [--db N] <captchaKey>
#   例：captcha-code.sh --db 15 CAP_1795782073210_5502
#       captcha-code.sh --db 0  CAP_...        # 浏览器层打 8080 时用 DB 0
#
# 为什么必须从 Redis 取而不是"关掉验证码跑测试"：
#   - 验证码是「一次性消费」：CaptchaService 先 delete 再比对，错一次即作废；
#   - 所以「连续 5 次失败」本质是「5 个新码 + 5 次登录」，关掉验证码就等于把
#     被测的那道闸拆了，测出来的 2001/2018 不能代表真实链路。
#
# 谁在用这份实现（不允许出现第二份）：
#   - scripts/api/login-3state-test.sh（bash，DB 15，隔离实例）
#   - scripts/browser-qa/login-lockout-verify.mjs（Node，DB 0，真实 8080）
#
# 退出码：
#   0  取到 4 位码并已校验形状
#   2  参数错误
#   3  取不到（键不存在 / 已过期 / 已被消费 / 落在进程内降级表）
#   4  redis 不可达或认证失败
# ============================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

DB=15
KEY=""

usage() {
    cat >&2 <<'EOF'
用法: captcha-code.sh [--db N] <captchaKey>
  --db N     Redis 库号（默认 15；浏览器层打 8080 时用 0）
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --db)   DB="${2:-}"; [[ -n "$DB" ]] || { usage; exit 2; }; shift 2 ;;
        --db=*) DB="${1#--db=}"; shift ;;
        -h|--help) usage; exit 0 ;;
        -*)     echo "未知参数: $1" >&2; usage; exit 2 ;;
        *)      KEY="$1"; shift ;;
    esac
done

[[ -n "$KEY" ]] || { usage; exit 2; }
[[ "$DB" =~ ^[0-9]+$ ]] || { echo "--db 必须是数字: $DB" >&2; exit 2; }

# 从 .env 取 REDIS_PASSWORD（不 source：避免执行 .env 里的任意内容，也避免覆盖调用方环境）
REDIS_PASSWORD="${REDIS_PASSWORD:-}"
if [[ -z "$REDIS_PASSWORD" && -f "$PROJECT_ROOT/.env" ]]; then
    while IFS= read -r line || [[ -n "$line" ]]; do
        line="${line%$'\r'}"
        if [[ "$line" =~ ^REDIS_PASSWORD=(.*)$ ]]; then
            REDIS_PASSWORD="${BASH_REMATCH[1]}"
            REDIS_PASSWORD="${REDIS_PASSWORD%\"}"; REDIS_PASSWORD="${REDIS_PASSWORD#\"}"
            REDIS_PASSWORD="${REDIS_PASSWORD%\'}"; REDIS_PASSWORD="${REDIS_PASSWORD#\'}"
        fi
    done < "$PROJECT_ROOT/.env"
fi
[[ -n "$REDIS_PASSWORD" ]] || { echo "未读到 REDIS_PASSWORD（.env 缺失或无该键）" >&2; exit 4; }

CONTAINER="${REDIS_CONTAINER:-oaiss-redis}"
# MSYS_NO_PATHCONV=1：Git Bash 会把 key 里的 `:` 当成路径分隔符改写，导致命令变形
CODE_ERR="$(mktemp "${TMPDIR:-/tmp}/captcha-code-XXXXXX.err")"
CODE="$(MSYS_NO_PATHCONV=1 docker exec "$CONTAINER" redis-cli \
        -n "$DB" -a "$REDIS_PASSWORD" --no-auth-warning \
        GET "captcha:$KEY" 2>"$CODE_ERR" | tr -d '\r\n')"
RC=$?
ERR_TEXT="$(tr -d '\r' < "$CODE_ERR" 2>/dev/null | grep -v 'Using a password on the command line interface' | head -3)"
rm -f "$CODE_ERR" 2>/dev/null || true

if [[ $RC -ne 0 || -n "$ERR_TEXT" ]]; then
    echo "redis-cli 调用失败（db=$DB container=$CONTAINER）：${ERR_TEXT:-rc=$RC}" >&2
    exit 4
fi

if [[ -z "$CODE" || "$CODE" == "(nil)" ]]; then
    echo "验证码键不存在或已被消费：captcha:$KEY（db=$DB）。" >&2
    echo "可能原因：已过期（TTL 300s）、已被上一次校验先删后比消费、或命中进程内降级表（Redis 抖动 30s 窗口）。" >&2
    exit 3
fi

# 形状校验：CaptchaService.CHARS = ABCDEFGHJKLMNPQRSTUVWXYZ23456789，长度 4。
# 不校验形状的话，NOAUTH/错误串会被当成"验证码"提交，症状变成 2006 而不是 2001/2018。
if [[ ! "$CODE" =~ ^[A-Z0-9]{4}$ ]]; then
    echo "取到的值不是 4 位验证码：'$CODE'（db=$DB key=$KEY）" >&2
    exit 3
fi

printf '%s\n' "$CODE"
