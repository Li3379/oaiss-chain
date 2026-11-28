#!/usr/bin/env bash
# ============================================================================
# Flyway 历史表诊断（**只读**）
#
# 用途：当后端启动报
#     Validate failed: Migrations have failed validation
#     Migration checksum mismatch for migration version N
# 时，用它看清「版本 N 到底应用过没有、effect 在不在、历史表里记了什么」，
# 再决定怎么处置。**本脚本不修改任何数据。**
#
# 为什么刻意只读（2026-11-28 修订）：
#   上一版带 `--apply <version>`，直接执行
#       DELETE FROM flyway_schema_history WHERE version='…'
#   —— 无备份、无二次确认、不断言影响行数。那是一条不可逆入口：
#   删错行会让 Flyway 重新 apply 一个已应用过的迁移（幂等的还好，不幂等的直接炸库）。
#   实测它只用过一次（删 V4 让 Flyway 重新记录 checksum），属于极低频操作，
#   人肉执行一条 SQL 完全可接受；留个入口就留一次误跑机会。
#
# 处置路径（人工执行，按顺序）：
#   ① 迁移**已应用且 effect 在**、只是文件被改过 → 删掉该行让它重新 apply（要求该迁移幂等）：
#        DELETE FROM flyway_schema_history WHERE version='4';
#      然后重启后端，Flyway 会重新执行 V4 并记录新 checksum。
#   ② 迁移**未应用**、effect 不在 → 不要删行，直接修好文件再启动。
#   ③ 迁移已应用但 effect 错（列类型不对等） → 走新的 V5 迁移纠正，不要改历史。
#
# 用法：
#   bash scripts/db/flyway-repair.sh               # 打印历史表 + 每个版本的关键 effect 探测
# ============================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

while [[ $# -gt 0 ]]; do
    case "$1" in
        -h|--help) sed -n '2,30p' "${BASH_SOURCE[0]}"; exit 0 ;;
        --apply|--apply=*)
            echo "本脚本已改为只读：不提供 --apply。" >&2
            echo "需要删历史行时请人工执行，见脚本头部『处置路径』。" >&2
            exit 2 ;;
        *) echo "未知参数: $1（本脚本只读，无参数）" >&2; exit 2 ;;
    esac
done

# 从 .env 读 DB 凭据（不 source，避免执行文件内容并污染调用方环境）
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

echo "=== flyway_schema_history（installed_rank / version / description / checksum / success）==="
printf 'SELECT installed_rank, version, description, checksum, success FROM flyway_schema_history ORDER BY installed_rank;\n' | run_sql

echo
echo "=== 各版本的关键 effect 探测（只读，用于判断『应用过』是否等于『effect 在』）==="
printf "SELECT 'V4 signature_key_id' AS probe, COUNT(*) AS present FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='carbon_report' AND COLUMN_NAME='signature_key_id';\n" | run_sql
printf "SELECT 'V3 report_review_history' AS probe, COUNT(*) AS present FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='report_review_history';\n" | run_sql

echo
echo "=== 结论提示 ==="
echo "  · 若某版本 success=1 且 effect 探测 present=1，但报 checksum mismatch → 该迁移文件在应用后被改过。"
echo "    处置：人工 DELETE 该版本行 + 重启（要求该迁移幂等），见脚本头部路径 ①。"
echo "  · 本脚本不做任何写入；需要改动请按头部『处置路径』人工执行并留记录。"
