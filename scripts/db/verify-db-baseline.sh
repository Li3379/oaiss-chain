#!/usr/bin/env bash
# ============================================================================
# 数据库基线断言（只读）：按 Phase 17 成功判据 1-5 逐条检查并汇总
#
# 本脚本**只读**：不含任何会执行的 DDL/DML，可安全在任何环境反复运行。
#
# 用法：
#   bash scripts/db/verify-db-baseline.sh [--db <name>] [--require-flyway-history] [--sql "<SELECT>"]
#
#   --db <name>                 要检查的库，默认 oaiss_chain。
#   --require-flyway-history    要求 flyway_schema_history 表必须存在（缺失计为失败）。
#   --sql "<SELECT|SHOW>"       透传模式：只执行该查询并打印结果，不做任何断言，
#                               不改退出码语义（查询失败退出 2）。
#
# ── flyway_schema_history 断言的前提（务必读懂，这是本脚本唯一的模式差异）──
#
#   默认（不带 --require-flyway-history）：history 表**不存在**时打印 [SKIP] 并
#   不计入失败。因为默认场景是 17-02 的临时库——那些库由裸 mysql 客户端灌 SQL，
#   本来就不会产生 history 记录，此时用 history 断言去判失败是误伤。
#
#   带 --require-flyway-history：history 表不存在即计为失败。17-03 在真实
#   oaiss_chain 上调用时必须带这个开关——否则「裸 SQL 灌出来的库」和「Flyway
#   建的库」在本脚本眼里没有区别，判据 1 就退化成空转。
#
# 退出码：
#   0 全部通过（或透传查询成功）
#   1 存在失败项（数量即汇总里的 failures）
#   2 未找到客户端 / 连接失败 / 透传查询失败
#   4 --sql 传入了非只读语句
# ============================================================================
set -uo pipefail

MYSQL_CONTAINER="${MYSQL_CONTAINER:-oaiss-mysql}"
DB_NAME="${DB_NAME:-oaiss_chain}"
REQUIRE_FLYWAY_HISTORY=false
PASSTHROUGH_SQL=""

while [ $# -gt 0 ]; do
    case "$1" in
        --db) DB_NAME="${2:-}"; shift 2 ;;
        --require-flyway-history) REQUIRE_FLYWAY_HISTORY=true; shift ;;
        --sql) PASSTHROUGH_SQL="${2:-}"; shift 2 ;;
        -h|--help) sed -n '2,32p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "未知参数: $1（用 --help 查看用法）" >&2; exit 2 ;;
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

assert_readonly_sql() {
    local normalized
    normalized=$(printf '%s' "$1" | sed 's/^[[:space:]]*//' | tr '[:lower:]' '[:upper:]')
    case "$normalized" in
        SELECT*|SHOW*) return 0 ;;
        *) return 1 ;;
    esac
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

if [ -n "$PASSTHROUGH_SQL" ]; then
    if ! assert_readonly_sql "$PASSTHROUGH_SQL"; then
        echo "拒绝执行：--sql 只接受 SELECT/SHOW 开头的只读语句。" >&2
        exit 4
    fi
    if ! q "$PASSTHROUGH_SQL"; then
        echo "查询失败。" >&2
        exit 2
    fi
    exit 0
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

skip_note() {
    printf '  - [SKIP] %s\n' "$1"
}

# check_index_prefix <table> <col1,col2,...> <desc> <criterion>
# 判定「存在一个索引，其最左列序列等于给定的列序列」——与索引名无关，
# 因此索引改名不会误报。
check_index_prefix() {
    local table="$1" cols="$2" desc="$3" criterion="$4" actual
    actual=$(q "SELECT COUNT(*) FROM (SELECT index_name, GROUP_CONCAT(column_name ORDER BY seq_in_index) AS cols FROM information_schema.statistics WHERE table_schema='$DB_NAME' AND table_name='$table' GROUP BY index_name) x WHERE cols='$cols' OR cols LIKE '$cols,%'")
    check_eq "$desc" "1" "$actual" "$criterion"
}

# check_unique_key <table> <col1,col2,...> <desc> <criterion>
# 判定「存在一个 UNIQUE 索引，其列集合恰为给定集合」。
check_unique_key() {
    local table="$1" cols="$2" desc="$3" criterion="$4" actual
    actual=$(q "SELECT COUNT(*) FROM (SELECT index_name, GROUP_CONCAT(column_name ORDER BY seq_in_index) AS cols, MIN(non_unique) AS nu FROM information_schema.statistics WHERE table_schema='$DB_NAME' AND table_name='$table' GROUP BY index_name) x WHERE nu=0 AND cols='$cols'")
    check_eq "$desc" "1" "$actual" "$criterion"
}

# check_column_absent <table> <column> <desc> <criterion>
check_column_absent() {
    local table="$1" column="$2" desc="$3" criterion="$4" actual
    actual=$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='$table' AND column_name='$column'")
    check_eq "$desc" "0" "$actual" "$criterion"
}

# check_table_absent <table> <desc> <criterion>
check_table_absent() {
    local table="$1" desc="$2" criterion="$3" actual
    actual=$(q "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME' AND table_name='$table'")
    check_eq "$desc" "0" "$actual" "$criterion"
}

# check_table_present <table> <desc> <criterion>
check_table_present() {
    local table="$1" desc="$2" criterion="$3" actual
    actual=$(q "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME' AND table_name='$table'")
    check_eq "$desc" "1" "$actual" "$criterion"
}

echo "=========================================="
echo " 数据库基线断言（只读）"
echo "  客户端模式: $CLIENT_MODE"
echo "  目标库:     $DB_NAME"
echo "  要求 history 表存在: $REQUIRE_FLYWAY_HISTORY"
echo "=========================================="

# ══════════════════════════════════════════════════════════════════════════
echo
echo "【组 1】表与 Flyway 历史（判据 1）"
# ══════════════════════════════════════════════════════════════════════════

check_eq "业务表数量（排除 flyway_schema_history）" "30" \
    "$(q "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME' AND table_type='BASE TABLE' AND table_name <> 'flyway_schema_history'")" \
    "判据 1（30 张业务表）"

HISTORY_EXISTS=$(q "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME' AND table_name='flyway_schema_history'")

if [ "$HISTORY_EXISTS" = "1" ]; then
    check_eq "flyway_schema_history 行数" "2" \
        "$(q "SELECT COUNT(*) FROM flyway_schema_history")" \
        "判据 1（只跑 V1、V2）"
    check_eq "flyway_schema_history 的 version 集合" "1,2" \
        "$(q "SELECT GROUP_CONCAT(version ORDER BY CAST(version AS DECIMAL(10,2))) FROM flyway_schema_history")" \
        "判据 1（版本集合恰为 {1,2}）"
    check_eq "无 BASELINE 行（version IS NULL）" "0" \
        "$(q "SELECT COUNT(*) FROM flyway_schema_history WHERE version IS NULL")" \
        "判据 1（不得出现 BASELINE 行）"
    check_eq "无失败迁移（success=0）" "0" \
        "$(q "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 0")" \
        "判据 1（迁移必须全部成功）"
else
    if [ "$REQUIRE_FLYWAY_HISTORY" = true ]; then
        FAILURES=$((FAILURES + 1))
        CHECKS=$((CHECKS + 1))
        printf '  ✗ flyway_schema_history 必须存在（--require-flyway-history）\n'
        printf '      实际值: 表不存在\n'
        printf '      期望值: 表必须存在，且含 V1、V2 两行\n'
        printf '      对应判据: 判据 1（Flyway 只跑 V1、V2，无 BASELINE 行）\n'
    else
        skip_note "flyway_schema_history 不存在：本库由裸客户端灌入，不产生 history（判据 1 的 history 断言由 17-03 在真实库上验；如需硬要求请加 --require-flyway-history）"
    fi
fi

# ══════════════════════════════════════════════════════════════════════════
echo
echo "【组 2】外键（判据 2）"
# ══════════════════════════════════════════════════════════════════════════

check_eq "外键总数" "25" \
    "$(q "SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='$DB_NAME' AND constraint_type='FOREIGN KEY'")" \
    "判据 2（外键数 = 25）"

check_eq "DELETE_RULE=CASCADE 的数量" "16" \
    "$(q "SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema='$DB_NAME' AND delete_rule='CASCADE'")" \
    "判据 2（CASCADE = 16）"

check_eq "DELETE_RULE=RESTRICT 的数量" "5" \
    "$(q "SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema='$DB_NAME' AND delete_rule='RESTRICT'")" \
    "判据 2（RESTRICT = 5）"

check_eq "DELETE_RULE=SET NULL 的数量" "4" \
    "$(q "SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema='$DB_NAME' AND delete_rule='SET NULL'")" \
    "判据 2（SET NULL = 4）"

check_eq "operation_log 上无外键（实体 nullable=false 与 SET NULL 不可共存，故刻意不加）" "0" \
    "$(q "SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema='$DB_NAME' AND table_name='operation_log' AND constraint_type='FOREIGN KEY'")" \
    "判据 2（按 17-02 裁决，operation_log 不加外键）"

# ══════════════════════════════════════════════════════════════════════════
echo
echo "【组 3】索引对齐真实查询（判据 3）"
# ══════════════════════════════════════════════════════════════════════════

echo "  -- 3.1 外键列索引与自动索引 --"
check_eq "25 个外键列逐一有前导索引（缺一条即失败）" "0" \
    "$(q "SELECT COUNT(*) FROM information_schema.key_column_usage k WHERE k.table_schema='$DB_NAME' AND k.referenced_table_name IS NOT NULL AND NOT EXISTS (SELECT 1 FROM information_schema.statistics s WHERE s.table_schema=k.table_schema AND s.table_name=k.table_name AND s.column_name=k.column_name AND s.seq_in_index=1)")" \
    "判据 3（外键列必须有索引）"

check_eq "不存在 MySQL 自动补的外键索引（名字含 ibfk）" "0" \
    "$(q "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='$DB_NAME' AND index_name LIKE '%ibfk%'")" \
    "判据 3（外键列索引必须是显式建的，不能靠 MySQL 自动补）"

check_eq "matching_result.buy_order_id 有索引（外键列索引，不是冗余）" "1" \
    "$(q "SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics WHERE table_schema='$DB_NAME' AND table_name='matching_result' AND column_name='buy_order_id'")" \
    "判据 3（matching_result 两个外键列索引保留）"

check_eq "matching_result.sell_order_id 有索引（外键列索引，不是冗余）" "1" \
    "$(q "SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics WHERE table_schema='$DB_NAME' AND table_name='matching_result' AND column_name='sell_order_id'")" \
    "判据 3（matching_result 两个外键列索引保留）"

echo "  -- 3.2 §9.2 的 20 条查询映射 --"
# 1
check_unique_key "carbon_report" "report_no" \
    "映射 1: findByReportNo → carbon_report(report_no) UNIQUE" "判据 3（§9.2 映射 1）"
# 2
check_unique_key "carbon_report" "enterprise_id,period_year,period_quarter,is_deleted" \
    "映射 2: findByEnterpriseIdAndPeriodYearAndPeriodQuarterAndDeletedFalse → 四列 UNIQUE" "判据 3（§9.2 映射 2）"
# 3
check_index_prefix "carbon_report" "enterprise_id,is_deleted" \
    "映射 3: findByEnterpriseIdAndDeletedFalse → (enterprise_id,is_deleted)" "判据 3（§9.2 映射 3）"
# 4
check_index_prefix "carbon_report" "status,is_deleted" \
    "映射 4: findByStatusAndDeletedFalse → (status,is_deleted)" "判据 3（§9.2 映射 4）"
# 5
check_index_prefix "carbon_report" "blockchain_tx_hash" \
    "映射 5: findByBlockchainTxHashIsNotNullAndDeletedFalse → (blockchain_tx_hash)" "判据 3（§9.2 映射 5）"
# 6 — 同一条索引承担前缀 LIKE，断言同一前缀
check_index_prefix "carbon_report" "blockchain_tx_hash" \
    "映射 6: findByBlockchainTxHashLikeAndDeletedFalse（前缀 LIKE）→ 同一索引" "判据 3（§9.2 映射 6）"
# 7
check_index_prefix "carbon_report" "reviewer_id,is_deleted" \
    "映射 7: findByReviewerIdAndDeletedFalse → (reviewer_id,is_deleted)" "判据 3（§9.2 映射 7）"
# 8
check_index_prefix "carbon_report" "reviewer_id,status,is_deleted" \
    "映射 8: findByReviewerIdAndStatusInAndDeletedFalse → (reviewer_id,status,is_deleted)" "判据 3（§9.2 映射 8）"
# 9
check_index_prefix "carbon_report" "enterprise_id,status,is_deleted" \
    "映射 9: findByEnterpriseIdAndStatusAndDeletedFalse → (enterprise_id,status,is_deleted)" "判据 3（§9.2 映射 9）"
# 10
check_index_prefix "transaction" "buyer_id,is_deleted" \
    "映射 10a: countByUserIdRelated（buyer OR seller）→ transaction(buyer_id,is_deleted)" "判据 3（§9.2 映射 10）"
check_index_prefix "transaction" "seller_id,is_deleted" \
    "映射 10b: countByUserIdRelated（buyer OR seller）→ transaction(seller_id,is_deleted)" "判据 3（§9.2 映射 10）"
# 11
check_index_prefix "transaction" "buyer_id,is_deleted" \
    "映射 11a: findByBuyerIdAndDeletedFalse → transaction(buyer_id,is_deleted)" "判据 3（§9.2 映射 11）"
check_index_prefix "transaction" "seller_id,is_deleted" \
    "映射 11b: findBySellerIdAndDeletedFalse → transaction(seller_id,is_deleted)" "判据 3（§9.2 映射 11）"
# 12
check_index_prefix "transaction" "status,is_deleted" \
    "映射 12: findByStatusAndDeletedFalse(transaction) → (status,is_deleted)" "判据 3（§9.2 映射 12）"
# 13
check_index_prefix "transaction" "trade_type,is_deleted" \
    "映射 13: findByTradeTypeAndDeletedFalse → (trade_type,is_deleted)" "判据 3（§9.2 映射 13）"
# 14
check_index_prefix "quota_transaction" "enterprise_id,created_at" \
    "映射 14: findLatestByEnterpriseId(ORDER BY created_at DESC) → (enterprise_id,created_at)" "判据 3（§9.2 映射 14）"
# 15
check_index_prefix "quota_transaction" "related_report_id" \
    "映射 15: countByRelatedReportIdAndAllocationSeqIsNotNull → (related_report_id)" "判据 3（§9.2 映射 15）"
# 16
check_index_prefix "notification" "user_id,is_read,created_at" \
    "映射 16: NotificationRepository → (user_id,is_read,created_at)" "判据 3（§9.2 映射 16）"
# 17
check_index_prefix "outbox_message" "status,next_retry_at" \
    "映射 17: OutboxMessageRepository → (status,next_retry_at)" "判据 3（§9.2 映射 17）"
# 18
check_unique_key "carbon_neutral_project" "cert_no" \
    "映射 18: findTopByCertNoStartingWith... → carbon_neutral_project(cert_no) UNIQUE" "判据 3（§9.2 映射 18）"
# 19
check_index_prefix "carbon_neutral_project" "owner_id,is_deleted" \
    "映射 19: findByOwnerIdAndDeletedFalse → (owner_id,is_deleted)" "判据 3（§9.2 映射 19）"
# 20
check_index_prefix "carbon_neutral_project" "verifier_id,is_deleted" \
    "映射 20a: findByVerifierIdInAndVerificationStatusAndDeletedFalse → (verifier_id,is_deleted)" "判据 3（§9.2 映射 20）"
check_index_prefix "carbon_neutral_project" "status,is_deleted" \
    "映射 20b: findByVerificationStatusAndDeletedFalse → (status,is_deleted)" "判据 3（§9.2 映射 20）"

echo "  -- 3.3 其余结构索引 --"
check_index_prefix "auction_order" "direction,status,is_deleted" \
    "auction_order(direction,status,is_deleted) —— AuctionOrderRepository 8 个 direction+status 查询的唯一支撑" "判据 3（B 组第 14 条覆盖者）"
check_index_prefix "operation_log" "user_id" \
    "operation_log(user_id)" "判据 3（operation_log 三条索引）"
check_index_prefix "operation_log" "module" \
    "operation_log(module)" "判据 3（operation_log 三条索引）"
check_index_prefix "operation_log" "created_at" \
    "operation_log(created_at)" "判据 3（operation_log 三条索引）"
check_index_prefix "credit_event" "enterprise_id,event_type" \
    "credit_event(enterprise_id,event_type)" "判据 3（按企业+事件类型统计）"

printf '  - [KNOWN-LIMIT] EnterpriseRepository.searchForCounterparty / TransactionRepository.search* 的 LOWER(col) LIKE '"'"'%%kw%%'"'"' 无法走索引（左通配 + 函数包裹双重失效），本轮不建索引、不断言。\n'

# ══════════════════════════════════════════════════════════════════════════
echo
echo "【组 4】三张新表的唯一键形态（判据 4）"
# ══════════════════════════════════════════════════════════════════════════

check_table_present "report_review_history" "report_review_history 存在" "判据 4"
check_unique_key "report_review_history" "report_id,round" \
    "report_review_history 唯一键列集合 = (report_id,round)" "判据 4（uk_report_round）"

check_table_present "report_chain_record" "report_chain_record 存在" "判据 4"
check_unique_key "report_chain_record" "entity_type,entity_id" \
    "report_chain_record 唯一键列集合 = (entity_type,entity_id)" "判据 4（uk_entity）"
check_eq "report_chain_record.entity_id 上没有外键（多态列不得加外键）" "0" \
    "$(q "SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema='$DB_NAME' AND table_name='report_chain_record' AND column_name='entity_id' AND referenced_table_name IS NOT NULL")" \
    "判据 4（entity_id 无外键）"

check_table_present "quota_account" "quota_account 存在" "判据 4"
check_unique_key "quota_account" "enterprise_id" \
    "quota_account 唯一键列集合 = (enterprise_id)" "判据 4（uk_enterprise）"
check_eq "quota_account 存在 version 列（乐观锁）" "1" \
    "$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='quota_account' AND column_name='version'")" \
    "判据 4（version 列）"

# ══════════════════════════════════════════════════════════════════════════
echo
echo "【组 5】死结构缺席（判据 5）"
# ══════════════════════════════════════════════════════════════════════════

check_table_absent "certificate" "certificate 表不存在（零业务调用，已删除）" "判据 5"
check_table_absent "carbon_report_title_bak_20260910" "carbon_report_title_bak_20260910 备份表不存在" "判据 5"
check_table_absent "authenticator" "authenticator 表不存在（不再「建了再 DROP」）" "判据 5"

check_column_absent "enterprise" "carbon_quota" "enterprise 无 carbon_quota 列（余额迁至 quota_account）" "判据 5"
check_column_absent "enterprise" "carbon_used" "enterprise 无 carbon_used 列" "判据 5"
check_column_absent "enterprise" "carbon_tradable" "enterprise 无 carbon_tradable 列" "判据 5"
check_column_absent "enterprise" "carbon_frozen" "enterprise 无 carbon_frozen 列" "判据 5"
check_column_absent "entry_permission" "is_allowed" "entry_permission 无 is_allowed 列" "判据 5"
check_column_absent "user" "last_login_time" "user 无 last_login_time 列" "判据 5"

check_table_present "enterprise_qualification" "enterprise_qualification 存在（enterprise_admission 改名）" "判据 5"
check_eq "enterprise_qualification 含 certificate_no" "1" \
    "$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='enterprise_qualification' AND column_name='certificate_no'")" \
    "判据 5"
check_eq "enterprise_qualification 含 issued_date" "1" \
    "$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='enterprise_qualification' AND column_name='issued_date'")" \
    "判据 5"
check_eq "enterprise_qualification 含 expiry_date" "1" \
    "$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='enterprise_qualification' AND column_name='expiry_date'")" \
    "判据 5"
check_table_absent "enterprise_admission" "enterprise_admission 已改名为 enterprise_qualification（旧名不存在）" "判据 5"

# ══════════════════════════════════════════════════════════════════════════
echo
echo "=========================================="
printf ' 检查项: %s    failures: %s\n' "$CHECKS" "$FAILURES"
echo "=========================================="

if [ "$FAILURES" -gt 0 ]; then
    exit 1
fi
exit 0
