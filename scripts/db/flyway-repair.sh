#!/usr/bin/env bash
# ============================================================================
# Flyway 历史表修复（仅针对「迁移已应用、之后文件被修改」导致的
# validate failed: Migration checksum mismatch）
#
# 做法：删掉该版本的 flyway_schema_history 记录，让 Flyway 在下次启动时
# **重新应用**该迁移文件。
#   成立的前提：该迁移是幂等的（V4 用 information_schema 判存 + 动态 DDL，
#   列已存在时执行 'DO 0'，重复 apply 是 no-op）。
#   比手工把 checksum 改成本地值更可控：让 Flyway 自己重算并重新记录，
#   同时顺带验证文件真的能跑。
#
# 不做什么：
#   - 不改任何业务数据、不 drop/alter 业务列；
#   - 不动 1/2/3 的历史记录；
#   - 不在应用后删列（那是另一件事，需要单独审批）。
#
# 用法：
#   bash scripts/db/flyway-repair.sh            # 只读：打印历史表 + 列是否存在
#   bash scripts/db/flyway-repair.sh --apply 4  # 删除 version=4 的历史记录
# ============================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$PROJECT_ROOT/scripts/common/redis-cli.sh" 2>/dev/null || true

APPLY=false
VERSION=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --apply) APPLY=true; VERSION="${2:-}"; [[ -n "$VERSION" ]] || { echo "--apply 需要版本号" >&2; exit 2; }; shift 2 ;;
        -h|--help) sed -n '2,25p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done

# 从 .env 读 DB 凭据（不 source，避免执行文件内容）
read_env() {
    local key="$1" line val=""
    [[ -f "$PROJECT_ROOT/.env" ]] || return 1
    while IFS= read -r line || [[ -n "$line" ]]; do
        line="${line%$'\r'}"
        if [[ "$line" =~ ^${key}=(.*)$ ]]; then
            val="${BASH_REMATCH[1]}"
            val="${val%\"}"; val="${val#\"}"
            printf '%s\n' "$val"
            return 0
        fi
    done < "$PROJECT_ROOT/.env"
    return 1
}

DB_NAME="${DB_NAME:-$(read_env DB_NAME || echo oaiss_chain)}"
DB_USER="${DB_USER:-$(read_env DB_USER || echo root)}"
DB_PASS="${DB_PASS:-$(read_env DB_PASSWORD || read_env DB_ROOT_PASSWORD || true)}"
MYSQL_CONTAINER="${MYSQL_CONTAINER:-oaiss-mysql}"

[[ -n "$DB_PASS" ]] || { echo "读不到数据库密码（.env 的 DB_PASSWORD/DB_ROOT_PASSWORD）" >&2; exit 2; }

run_sql() {
    MSYS_NO_PATHCONV=1 docker exec -i "$MYSQL_CONTAINER" \
        mysql -u"$DB_USER" -p"$DB_PASS" -N -B "$DB_NAME" 2>/dev/null
}

echo "=== flyway_schema_history ==="
printf 'SELECT installed_rank, version, description, checksum, success FROM flyway_schema_history ORDER BY installed_rank;\n' | run_sql

echo
echo "=== carbon_report.signature_key_id 是否存在 ==="
printf "SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='carbon_report' AND COLUMN_NAME='signature_key_id';\n" | run_sql

if [[ "$APPLY" != true ]]; then
    echo
    echo "（只读模式。确认上面 V${VERSION:-<版本>} 已 success=1 且列确实存在后，再执行 --apply <版本>）"
    exit 0
fi

echo
echo "=== 删除 version=$VERSION 的历史记录（让 Flyway 重新 apply） ==="
printf "DELETE FROM flyway_schema_history WHERE version='%s';\n" "$VERSION" | run_sql
printf "SELECT installed_rank, version, description, success FROM flyway_schema_history ORDER BY installed_rank;\n" | run_sql
echo
echo "已删除。重启后端时 Flyway 会重新 apply V$VERSION（该迁移幂等，列已存在时执行 DO 0）。"
