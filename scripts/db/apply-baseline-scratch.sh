#!/usr/bin/env bash
# ============================================================================
# 在「临时库」里试跑 Flyway 基线迁移，绝不碰真实库
#
# 用途：验证 db/migration/ 下的 SQL 能不能从零建出目标结构，而不用 DROP 真实库。
#       重建真实库请用 scripts/db/rebuild-baseline.sh。
#
# 用法：
#   bash scripts/db/apply-baseline-scratch.sh [--db <name>] [--to-version <N>] [--sql "<SELECT>"]
#
#   --db <name>        临时库名，默认 oaiss_chain_scratch。
#                      传 oaiss_chain（或 $DB_NAME）会被拒绝（退出码 3）——
#                      本脚本只用于临时库。
#   --to-version <N>   只灌入版本号 <= N 的迁移文件，默认「全部」（即最大版本）。
#                      例：--to-version 1 只灌 V1，不灌 V2。
#                      理由见下。
#   --sql "<SELECT>"   灌完后立刻执行该只读查询并打印结果（仅 SELECT/SHOW，
#                      否则退出码 4）。凭据由脚本内部发现，命令里不出现口令。
#
# 退出码：
#   0 成功          2 未找到客户端 / 连接失败
#   3 拒绝在真实库上运行
#   4 --sql 传入了非只读语句
#   5 --to-version 范围内没有任何迁移文件（静默灌 0 个文件等于验证空转）
#
# 为什么需要 --to-version：
#   17-02 只重写 V1__init_schema.sql，此时 V2__seed_data.sql 还是旧版（含已删列的
#   写入）。若验证门灌 V2，必然得到 Unknown column 一类错误并以非零退出——
#   那不是 V1 写错了，是验证门跑到了尚未同步的下游迁移。
#   --to-version 1 让 17-02 的验证门只证明「V1 本身能建出目标结构」。
# ============================================================================
set -euo pipefail

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
MIGRATION_DIR="$REPO_ROOT/oaiss-chain-backend/src/main/resources/db/migration"
MYSQL_CONTAINER="${MYSQL_CONTAINER:-oaiss-mysql}"
DEFAULT_DB="oaiss_chain_scratch"
REAL_DB="${DB_NAME:-oaiss_chain}"

DB_NAME="$DEFAULT_DB"
TO_VERSION=""
PASSTHROUGH_SQL=""

while [ $# -gt 0 ]; do
    case "$1" in
        --db) DB_NAME="${2:-}"; shift 2 ;;
        --to-version) TO_VERSION="${2:-}"; shift 2 ;;
        --sql) PASSTHROUGH_SQL="${2:-}"; shift 2 ;;
        -h|--help) sed -n '2,40p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "未知参数: $1（用 --help 查看用法）" >&2; exit 1 ;;
    esac
done

# ── 客户端发现：优先容器内客户端（口令来自容器环境），回退本机客户端 ──────────
find_command_bin() {
    local name="$1" candidate
    for candidate in "$name" "$name.exe"; do
        if command -v "$candidate" >/dev/null 2>&1; then
            command -v "$candidate"
            return 0
        fi
    done
    return 1
}

DOCKER_BIN="$(find_command_bin docker 2>/dev/null || true)"
MYSQL_BIN="$(find_command_bin mysql 2>/dev/null || true)"

container_running() {
    [ -n "$DOCKER_BIN" ] || return 1
    "$DOCKER_BIN" ps --format '{{.Names}}' 2>/dev/null | tr -d '\r' | grep -qx "$MYSQL_CONTAINER"
}

if container_running; then
    CLIENT_MODE="docker"
elif [ -n "$MYSQL_BIN" ]; then
    CLIENT_MODE="local"
else
    echo "未找到 mysql 客户端：docker 容器 '$MYSQL_CONTAINER' 未运行，且本机没有 mysql 命令。" >&2
    exit 2
fi

if [ "$CLIENT_MODE" = "local" ]; then
    DB_HOST="${DB_HOST:-localhost}"
    DB_PORT="${DB_PORT:-3306}"
    DB_USERNAME="${DB_USERNAME:-root}"
    if [ -z "${DB_PASSWORD:-}" ]; then
        echo "本机客户端模式需要 DB_PASSWORD 环境变量（脚本内不保存任何口令字面量）。" >&2
        exit 2
    fi
fi

# mysql_run <db|-> <sql>  —— 打印结果（-N -B 制表符输出）
mysql_run() {
    local db="$1" sql="$2"
    if [ "$CLIENT_MODE" = "docker" ]; then
        if [ "$db" = "-" ]; then
            "$DOCKER_BIN" exec -i "$MYSQL_CONTAINER" \
                sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B "$@"' sh -e "$sql" 2>/dev/null
        else
            "$DOCKER_BIN" exec -i "$MYSQL_CONTAINER" \
                sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B "$@"' sh "$db" -e "$sql" 2>/dev/null
        fi
    else
        if [ "$db" = "-" ]; then
            "$MYSQL_BIN" -h"$DB_HOST" -P"$DB_PORT" -u"$DB_USERNAME" -p"$DB_PASSWORD" \
                -N -B -e "$sql" 2>/dev/null
        else
            "$MYSQL_BIN" -h"$DB_HOST" -P"$DB_PORT" -u"$DB_USERNAME" -p"$DB_PASSWORD" \
                -N -B "$db" -e "$sql" 2>/dev/null
        fi
    fi
}

# mysql_run_file <db> <file>  —— 把 SQL 文件通过 stdin 灌入（不在命令行里拼 SQL 正文）
mysql_run_file() {
    local db="$1" file="$2"
    if [ "$CLIENT_MODE" = "docker" ]; then
        "$DOCKER_BIN" exec -i "$MYSQL_CONTAINER" \
            sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$@"' sh "$db" < "$file"
    else
        "$MYSQL_BIN" -h"$DB_HOST" -P"$DB_PORT" -u"$DB_USERNAME" -p"$DB_PASSWORD" "$db" < "$file"
    fi
}

assert_readonly_sql() {
    local normalized
    normalized=$(printf '%s' "$1" | sed 's/^[[:space:]]*//' | tr '[:lower:]' '[:upper:]')
    case "$normalized" in
        SELECT*|SHOW*) return 0 ;;
        *) return 1 ;;
    esac
}

# ── 安全护栏：拒绝在真实库上试跑 ───────────────────────────────────────────
if [ "$DB_NAME" = "oaiss_chain" ] || [ "$DB_NAME" = "$REAL_DB" ]; then
    echo "拒绝执行：'$DB_NAME' 是真实库。本脚本只用于临时库；重建真实库请用 rebuild-baseline.sh。" >&2
    exit 3
fi

if [ -n "$PASSTHROUGH_SQL" ] && ! assert_readonly_sql "$PASSTHROUGH_SQL"; then
    echo "拒绝执行：--sql 只接受 SELECT/SHOW 开头的只读语句（本脚本的透传模式不写库）。" >&2
    exit 4
fi

# ── 版本解析与筛选 ─────────────────────────────────────────────────────────
file_version() {
    local base v
    base=$(basename "$1")
    v="${base#V}"
    v="${v%%__*}"
    v="${v/_/.}"
    printf '%s' "$v"
}

if [ ! -d "$MIGRATION_DIR" ]; then
    echo "迁移目录不存在: $MIGRATION_DIR" >&2
    exit 2
fi

VERSIONED_LIST=""
while IFS= read -r file; do
    [ -n "$file" ] || continue
    v=$(file_version "$file")
    if [ -n "$TO_VERSION" ]; then
        if ! awk -v v="$v" -v max="$TO_VERSION" 'BEGIN { exit !(v + 0 <= max + 0) }'; then
            continue
        fi
    fi
    VERSIONED_LIST+="${v}"$'\t'"${file}"$'\n'
done < <(find "$MIGRATION_DIR" -maxdepth 1 -type f -name '*.sql' | sort)

SELECTED_FILES=()
while IFS= read -r line; do
    [ -n "$line" ] || continue
    SELECTED_FILES+=("${line#*$'\t'}")
done < <(printf '%s' "$VERSIONED_LIST" | sort -n -k1,1)

RANGE_LABEL="${TO_VERSION:-全部}"

if [ "${#SELECTED_FILES[@]}" -eq 0 ]; then
    echo "版本范围内无迁移文件（--to-version $RANGE_LABEL）：静默灌 0 个文件等于验证空转。" >&2
    exit 5
fi

# ── 重建临时库并逐条灌入 ───────────────────────────────────────────────────
echo "=========================================="
echo " 临时库基线试跑"
echo "  客户端模式: $CLIENT_MODE"
echo "  目标库: $DB_NAME"
echo "  版本范围: <= $RANGE_LABEL（${#SELECTED_FILES[@]} 个文件）"
echo "=========================================="

if ! mysql_run "-" "DROP DATABASE IF EXISTS \`$DB_NAME\`"; then
    echo "连接失败或 DROP DATABASE 失败（库名 $DB_NAME）。" >&2
    exit 2
fi
if ! mysql_run "-" "CREATE DATABASE \`$DB_NAME\` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"; then
    echo "CREATE DATABASE 失败（库名 $DB_NAME）。" >&2
    exit 2
fi

APPLIED=0
for file in "${SELECTED_FILES[@]}"; do
    name=$(basename "$file")
    if mysql_run_file "$DB_NAME" "$file"; then
        APPLIED=$((APPLIED + 1))
        echo "  ✓ $name"
    else
        echo "  ✗ $name —— 灌入失败，中止。" >&2
        exit 2
    fi
done

echo "已灌入 $APPLIED 个文件（版本范围 <= $RANGE_LABEL，库 $DB_NAME）"

if [ -n "$PASSTHROUGH_SQL" ]; then
    echo "--- 查询结果 ---"
    if ! mysql_run "$DB_NAME" "$PASSTHROUGH_SQL"; then
        echo "查询失败。" >&2
        exit 2
    fi
fi
