#!/usr/bin/env bash
# ============================================================================
# 真实库真空重建：备份结构 -> DROP -> CREATE（表由应用启动时的 Flyway 创建）
#
# 这是 D-17-09 指定的唯一可行路径。三条替代路径全部实测失败：
#   - flyway repair()  -> 只改 checksum，executed=0，新表从未创建（最坏的静默失败）
#   - 只删 flyway_schema_history -> 42S01 Table already exists
#   - 删业务表保留 history -> Validate failed
#
# 用法：
#   bash scripts/db/rebuild-baseline.sh            # dry-run：只打印将要做的事，退出 0
#   bash scripts/db/rebuild-baseline.sh --yes      # 真正执行
#
# 护栏（T-17-01，critical）：
#   1. 无 --yes 时一律 dry-run，绝不触碰数据库。
#   2. 有 --yes 时，DROP 之前必须先成功完成 mysqldump --no-data 备份；
#      备份失败即中止，不允许在无备份的情况下 DROP。
#   3. 脚本不提供 --force 之类的绕过开关。
#
# 本脚本**不**自己灌 SQL：表必须由 Flyway 建，否则 flyway_schema_history 里没有
# 记录，就无法证明「Flyway 只跑 V1–V4」这条判据。
#
# 退出码：0 成功 / dry-run；2 未找到客户端、连接失败或备份失败
# ============================================================================
set -euo pipefail

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
MYSQL_CONTAINER="${MYSQL_CONTAINER:-oaiss-mysql}"
DB_NAME="${DB_NAME:-oaiss_chain}"
BACKUP_DIR="$REPO_ROOT/backups"
APPLY=false

while [ $# -gt 0 ]; do
    case "$1" in
        --yes|-y) APPLY=true; shift ;;
        -h|--help) sed -n '2,30p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "未知参数: $1（用 --help 查看用法）" >&2; exit 1 ;;
    esac
done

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
MYSQLDUMP_BIN="$(find_command_bin mysqldump 2>/dev/null || true)"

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
    if [ -z "$MYSQLDUMP_BIN" ]; then
        echo "本机客户端模式需要 mysqldump 命令（备份是 DROP 的前置条件，不可跳过）。" >&2
        exit 2
    fi
fi

TIMESTAMP=$(date +%Y%m%d_%H%M%S)
BACKUP_FILE="$BACKUP_DIR/schema_${TIMESTAMP}.sql"

echo "=========================================="
echo " 真实库真空重建"
echo "  客户端模式: $CLIENT_MODE"
echo "  目标库:     $DB_NAME"
echo "  备份文件:   $BACKUP_FILE"
echo "  模式:       $([ "$APPLY" = true ] && echo '实际执行（--yes）' || echo 'dry-run（未带 --yes，不会改动任何数据）')"
echo "=========================================="

if [ "$APPLY" != true ]; then
    echo
    echo "将要执行的步骤（dry-run，未改动数据库）："
    echo
    echo "  [1/4] 备份结构（不含数据）："
    if [ "$CLIENT_MODE" = "docker" ]; then
        echo "        docker exec $MYSQL_CONTAINER sh -c 'mysqldump -uroot -p\"\$MYSQL_ROOT_PASSWORD\" --no-data --skip-add-drop-table $DB_NAME' > $BACKUP_FILE"
    else
        echo "        mysqldump -h$DB_HOST -P$DB_PORT -u$DB_USERNAME -p****** --no-data --skip-add-drop-table $DB_NAME > $BACKUP_FILE"
    fi
    echo
    echo "  [2/4] DROP DATABASE IF EXISTS $DB_NAME;"
    echo
    echo "  [3/4] CREATE DATABASE $DB_NAME DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
    echo
    echo "  [4/4] 打印下一步提示（表由 Flyway 在应用启动时创建，本脚本不灌 SQL）"
    echo
    echo "确认无误后重新执行并附加 --yes："
    echo "  bash scripts/db/rebuild-baseline.sh --yes"
    exit 0
fi

# ── 实际执行 ───────────────────────────────────────────────────────────────
mkdir -p "$BACKUP_DIR"

echo
echo "[1/4] 备份结构到 $BACKUP_FILE ..."
if [ "$CLIENT_MODE" = "docker" ]; then
    if ! "$DOCKER_BIN" exec "$MYSQL_CONTAINER" \
            sh -c 'mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" --no-data --skip-add-drop-table "$@"' sh "$DB_NAME" > "$BACKUP_FILE" 2>/dev/null; then
        echo "备份失败：已中止，数据库未被修改（不允许在无备份的情况下 DROP）。" >&2
        rm -f "$BACKUP_FILE"
        exit 2
    fi
else
    if ! "$MYSQLDUMP_BIN" -h"$DB_HOST" -P"$DB_PORT" -u"$DB_USERNAME" -p"$DB_PASSWORD" \
            --no-data --skip-add-drop-table "$DB_NAME" > "$BACKUP_FILE" 2>/dev/null; then
        echo "备份失败：已中止，数据库未被修改（不允许在无备份的情况下 DROP）。" >&2
        rm -f "$BACKUP_FILE"
        exit 2
    fi
fi

if [ ! -s "$BACKUP_FILE" ]; then
    echo "备份文件为空：已中止，数据库未被修改。" >&2
    exit 2
fi
echo "      备份完成（$(wc -c < "$BACKUP_FILE" | tr -d ' ') 字节）"

echo "[2/4] DROP DATABASE IF EXISTS $DB_NAME ..."
if [ "$CLIENT_MODE" = "docker" ]; then
    "$DOCKER_BIN" exec "$MYSQL_CONTAINER" \
        sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -e "$@"' sh "DROP DATABASE IF EXISTS \`$DB_NAME\`" 2>/dev/null
else
    "$MYSQL_BIN" -h"$DB_HOST" -P"$DB_PORT" -u"$DB_USERNAME" -p"$DB_PASSWORD" \
        -e "DROP DATABASE IF EXISTS \`$DB_NAME\`" 2>/dev/null
fi

echo "[3/4] CREATE DATABASE $DB_NAME DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci ..."
if [ "$CLIENT_MODE" = "docker" ]; then
    "$DOCKER_BIN" exec "$MYSQL_CONTAINER" \
        sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -e "$@"' sh \
        "CREATE DATABASE \`$DB_NAME\` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci" 2>/dev/null
else
    "$MYSQL_BIN" -h"$DB_HOST" -P"$DB_PORT" -u"$DB_USERNAME" -p"$DB_PASSWORD" \
        -e "CREATE DATABASE \`$DB_NAME\` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci" 2>/dev/null
fi

echo "[4/4] 完成。"
echo
echo "库已清空，表由应用启动时的 Flyway 创建；下一步用 local profile 启动后端："
echo "  SPRING_PROFILES_ACTIVE=local,fabric mvn -o spring-boot:run"
echo
echo "启动后用以下命令核对判据 1-5："
echo "  bash scripts/db/verify-db-baseline.sh --db $DB_NAME --require-flyway-history"
