#!/usr/bin/env bash
# ============================================================================
# 「V1 ∪ V3 的业务表 ↔ Hibernate 实体集合」对账（只读）
#
# 本脚本**只读**：仅执行 SELECT，不含任何会执行的 DDL/DML，
# 可安全在任何环境反复运行（沿用 verify-db-baseline.sh 的只读约定）。
#
# 用法：
#   bash scripts/db/verify-entity-table-parity.sh [--db <name>]
#
#   --db <name>   要检查的库，默认 oaiss_chain。
#
# 退出码：
#   0 四组断言全部通过
#   1 存在失败项（数量即汇总里的 failures）
#   2 未找到客户端 / 连接失败
#
# ── 为什么必须有这个脚本（D-18-06 验收要求的落地点）─────────────────────
#
#   `ddl-auto: validate` 只校验「实体 → 表」这一个方向：
#   实体里有字段但表里没列 → 启动失败（响亮的红灯）。
#   反过来「表存在但没有任何实体映射」→ **完全静默**：
#   启动通过、单测通过，但那张表永远没人能读写。
#
#   Phase 17 删了 4 列、加了 3 张表；Phase 18 删了 Certificate、
#   把 EnterpriseAdmission 改名为 EnterpriseQualification；
#   Phase 22 用 V3 重建了 report_review_history（28 张表 / 28 个实体）。
#   这条静默缺口是最容易复发的地方，所以这里用真实库做双向核对。
#
# ── 实体清单与 EntityTableMappingGuardTest 的关系 ────────────────────────
#
#   组 4 硬编码的 28 个实体类名与
#   oaiss-chain-backend/src/test/java/com/oaiss/chain/config/EntityTableMappingGuardTest.java
#   的 ENTITY_CLASS_NAMES 逐字一致。两处刻意重复而非共享：
#   测试读的是 classpath 里的 V1/V3 文本（不连库），本脚本读的是真实库
#   （不连 Java）。共享一份清单需要额外构建步骤，而重复的代价只是
#   改一处时两处都要改 —— 漏改的那一侧会立刻红，正是想要的信号。
# ============================================================================
set -uo pipefail

MYSQL_CONTAINER="${MYSQL_CONTAINER:-oaiss-mysql}"
DB_NAME="${DB_NAME:-oaiss_chain}"

while [ $# -gt 0 ]; do
    case "$1" in
        --db) DB_NAME="${2:-}"; shift 2 ;;
        -h|--help) sed -n '2,32p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "未知参数: $1（用 --help 查看用法）" >&2; exit 2 ;;
    esac
done

if [ -z "$DB_NAME" ]; then
    echo "--db 需要一个库名。" >&2
    exit 2
fi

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

# q <sql> —— 返回制表符分隔的裸结果；连接/查询失败返回非零
q() {
    local sql="$1"
    if [ "$CLIENT_MODE" = "docker" ]; then
        "$DOCKER_BIN" exec -i "$MYSQL_CONTAINER" \
            sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B "$@"' sh -e "$sql" 2>/dev/null
    else
        "$MYSQL_BIN" -h"$DB_HOST" -P"$DB_PORT" -u"$DB_USERNAME" -p"$DB_PASSWORD" \
            -N -B -e "$sql" 2>/dev/null
    fi
}

# ── 连接自检（失败必须退出 2，绝不静默成功）───────────────────────────────
if ! PROBE=$(q "SELECT 1"); then
    echo "连接失败：无法通过 $CLIENT_MODE 客户端访问 MySQL。" >&2
    exit 2
fi
if [ "$(printf '%s' "$PROBE" | tr -d '[:space:]')" != "1" ]; then
    echo "连接自检失败：SELECT 1 未返回 1（实际: '$PROBE'）。" >&2
    exit 2
fi

# ── 断言框架 ───────────────────────────────────────────────────────────────
FAILURES=0
CHECKS=0

check_eq() {
    local desc="$1" expected="$2" actual="$3" criterion="$4"
    CHECKS=$((CHECKS + 1))
    actual=$(printf '%s' "$actual" | tr -d '\r' | head -1)
    if [ "$actual" = "$expected" ]; then
        printf '  ✓ %s\n' "$desc"
    else
        FAILURES=$((FAILURES + 1))
        printf '  ✗ %s\n' "$desc"
        printf '      实际值: %s\n' "${actual:-<空>}"
        printf '      期望值: %s\n' "$expected"
        printf '      对应判据: %s\n' "$criterion"
    fi
}

check_table_exists() {
    local table="$1" criterion="$2" actual
    actual=$(q "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME' AND table_name='$table'")
    check_eq "表 $table 存在" "1" "$actual" "$criterion"
}

check_table_absent() {
    local table="$1" criterion="$2" actual
    actual=$(q "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME' AND table_name='$table'")
    check_eq "表 $table 不存在" "0" "$actual" "$criterion"
}

check_column_absent() {
    local table="$1" column="$2" criterion="$3" actual
    actual=$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='$table' AND column_name='$column'")
    check_eq "列 $table.$column 不存在" "0" "$actual" "$criterion"
}

# ── 清单：V1 的 30 张业务表（顺序与 V1__init_schema.sql 一致）──────────────
BUSINESS_TABLES=(
    account_permission_list
    auction_order
    carbon_coin_account
    carbon_coin_transaction
    carbon_neutral_project
    carbon_report
    credit_event
    credit_score
    emission_rating
    enterprise
    enterprise_qualification
    industry_benchmark
    matching_result
    notification
    operation_log
    outbox_message
    quota_account
    quota_transaction
    regulatory_finding
    report_chain_record
    report_review_history
    reviewer
    reviewer_qualification
    rsa_key_pair
    third_party_org
    trade_audit
    transaction
    user
)

# ── 清单：28 个实体类名（与 EntityTableMappingGuardTest 逐字一致）──────────
ENTITY_CLASSES=(
    AccountPermissionList
    AuctionOrder
    CarbonCoinAccount
    CarbonCoinTransaction
    CarbonNeutralProject
    CarbonReport
    CreditEvent
    CreditScore
    EmissionRating
    Enterprise
    EnterpriseQualification
    IndustryBenchmark
    MatchingResult
    Notification
    OperationLog
    OutboxMessage
    QuotaAccount
    QuotaTransaction
    RegulatoryFinding
    ReportChainRecord
    ReportReviewHistory
    Reviewer
    ReviewerQualification
    RsaKeyPair
    ThirdPartyOrg
    TradeAudit
    Transaction
    User
)

EXPECTED_TABLE_COUNT=28
EXPECTED_ENTITY_COUNT=28

# 实体类名 → 表名。规则：驼峰转下划线小写。
# User 的 @Table 写作 "`user`"（反引号），去引号后即 user，规则无需特例。
entity_to_table() {
    printf '%s' "$1" \
        | sed -E 's/([a-z0-9])([A-Z])/\1_\2/g; s/([A-Z])([A-Z][a-z])/\1_\2/g' \
        | tr '[:upper:]' '[:lower:]'
}

echo "=========================================="
echo " 实体 ↔ 表 对账（只读）  DB=$DB_NAME  客户端=$CLIENT_MODE"
echo "=========================================="

# ══════════════════════════════════════════════════════════════════════════
echo
echo "【组 1】业务表集合恰为 $EXPECTED_TABLE_COUNT 张"
# ══════════════════════════════════════════════════════════════════════════

check_eq "业务表总数（排除 flyway_schema_history）" "$EXPECTED_TABLE_COUNT" \
    "$(q "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME' AND table_name <> 'flyway_schema_history'")" \
    "D-18-06 / V1 基线"

for table in "${BUSINESS_TABLES[@]}"; do
    check_table_exists "$table" "D-18-06 / V1 基线 + V3（Phase 22）"
done

# 棘轮记录（D-22-01 / REQ-S6-03）：
#   原判据：report_review_history 必须不存在（2026-11-19 按「全仓零读写」切除）。
#   新判据：report_review_history 必须存在，且仅由 V3 创建（V1 里不得出现）。
#   为何更强：原判据只证明「死结构消失」；新判据同时证明「审核事件事实源回来了」
#            +「它按版本引入而非回填基线」——后一半由 EntityTableMappingGuardTest 的
#            tableNamesFromV1() 不包含它来交叉锁定。
#
# 这条断言在 BUSINESS_TABLES 已含该表的前提下是**冗余**的，但刻意保留：
# 它让这张表的失败直接点名自己，而不是淹没在循环里的一行「表 X 不存在」。
check_table_exists "report_review_history" "Phase 22 / V3 重建（REQ-S6-03）"

# ══════════════════════════════════════════════════════════════════════════
echo
echo "【组 2】死表缺席"
# ══════════════════════════════════════════════════════════════════════════
# 注：user_type_list 与 entry_permission 仍属死表；report_review_history 已按 V3
# 重建，不再属于本组，见上方组 1 的显式断言。

check_table_absent "user_type_list" "2026-11-19 死重切除"
check_table_absent "entry_permission" "2026-11-19 死重切除"
check_table_absent "certificate" "D-18-03（Certificate 实体已删）"
check_table_absent "enterprise_admission" "D-18-02（改名为 enterprise_qualification）"
check_table_absent "carbon_report_title_bak_20260910" "Phase 17 判据 5"
check_table_absent "authenticator" "Phase 17 判据 5"

# ══════════════════════════════════════════════════════════════════════════
echo
echo "【组 3】死列缺席"
# ══════════════════════════════════════════════════════════════════════════

check_eq "enterprise 的 carbon_quota/carbon_used/carbon_tradable/carbon_frozen 合计列数" "0" \
    "$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='enterprise' AND column_name IN ('carbon_quota','carbon_used','carbon_tradable','carbon_frozen')")" \
    "D-18-01（余额迁至 quota_account）"

check_column_absent "user" "last_login_time" "Phase 17 判据 5"

# ══════════════════════════════════════════════════════════════════════════
echo
echo "【组 4】实体 → 表 对照表（双向核对的「实体→表」方向）"
# ══════════════════════════════════════════════════════════════════════════

check_eq "实体清单条数" "$EXPECTED_ENTITY_COUNT" "${#ENTITY_CLASSES[@]}" "D-18-06 / EntityTableMappingGuardTest 清单"

for entity in "${ENTITY_CLASSES[@]}"; do
    table="$(entity_to_table "$entity")"
    actual=$(q "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME' AND table_name='$table'")
    actual=$(printf '%s' "$actual" | tr -d '\r' | head -1)
    CHECKS=$((CHECKS + 1))
    if [ "$actual" = "1" ]; then
        printf '  %-28s -> %-30s OK\n' "$entity" "$table"
    else
        FAILURES=$((FAILURES + 1))
        printf '  %-28s -> %-30s MISSING\n' "$entity" "$table"
    fi
done

printf '  [NOTE] flyway_schema_history: 唯一无实体表（Flyway 自建，不属业务表）\n'

# ══════════════════════════════════════════════════════════════════════════
echo
echo "=========================================="
printf ' 检查项: %s    failures: %s\n' "$CHECKS" "$FAILURES"
echo "=========================================="

if [ "$FAILURES" -gt 0 ]; then
    exit 1
fi
exit 0
