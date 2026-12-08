#!/usr/bin/env bash
# ============================================================================
# 数据库基线断言（只读）：按 Phase 17 成功判据 1-5 逐条检查并汇总
#
# 本脚本**只读**：不含任何会执行的 DDL/DML，可安全在任何环境反复运行。
#
# ── 当前基线（Phase 22 更新）──────────────────────────────────────────────
#   业务表 28 = V1 的 27 张 + V3 重建的 report_review_history（REQ-S6-03）
#   外键 25   = V1 的 24 条 + V3 的 fk_rrh_report
#   CASCADE 16 / RESTRICT 5 / SET NULL 4
#   Flyway  V1–V5（V3 由 Phase 22 依据 REQ-S6-03 重建 report_review_history；
#           V4 由 AC-1 加 signature_key_id；V5 由 A4 加 trade_audit 唯一键）
#   2026-11-19 死重切除删掉了 user_type_list / report_review_history / entry_permission
#   三张表；其中只有 report_review_history 是活结构，Phase 22 用 V3 把它建了回来，
#   另两张仍属死表（见 verify-entity-table-parity.sh 的组 2）。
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
#
# ── 索引断言口径（组 3）──────────────────────────────────────────────────
#   禁用索引 19 条（§9.1 权威口径：A 组 13 前缀覆盖 + B 组 2 列完全相同 + C 组 4 零查询入口）
#   前缀冗余 2 条（本计划口径：idx_cs_enterprise_deleted、idx_notif_user_read_del，
#                  不计入 19，但同样断言缺席）
#   => 实际清理 21 条，一条都不建
#   必需索引 N 条（按列前缀判，不按名字判，避免改名误报）
#   另含 5 对「删除项缺席 ↔ 覆盖者在场」成对断言（Blocker 1/2 的长期守护）
#
# ── 幂等性负向确认（人工确认一次，不写成断言）────────────────────────────
#   V1__init_schema.sql 不含任何存在性守卫子句（如 IF NOT EXISTS）——
#   这一点无法用 information_schema 断言（它依赖 SQL 文本，不是库状态），
#   但可以用行为确认：对已灌过 V1 的库再灌一次，必须报
#   `ERROR 1050 (42S01) ... Table 'user' already exists`。
#   若加了 IF NOT EXISTS，重复执行会静默成功，「重建漏了一步」将永远不报错，
#   这是同类静默失败的典型形态。17-02 执行时已人工确认该行为。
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

# ── 索引清单（一行一个元素，便于 grep -c 直接计数）─────────────────────────
#
# 禁用索引名清单（19 条，§9.1 权威口径）：
#   A 组 13 条 —— 被同表复合索引最左前缀完全覆盖
#   B 组  2 条 —— 与唯一键/同名索引列完全相同
#   C 组  4 条 —— 全仓零查询入口
# 合计 13 + 2 + 4 = 19。不得混入 uk_credit_score_enterprise_id、
# idx_matching_result_buy_order_id、idx_matching_result_sell_order_id（这三条必须保留）。
FORBIDDEN_INDEXES=(
    idx_auction_order_user_id
    idx_carbon_coin_transaction_user_id
    idx_coin_report
    idx_carbon_neutral_project_owner_id
    idx_carbon_neutral_project_verifier_id
    idx_carbon_report_enterprise_id
    idx_carbon_report_reviewer_id
    idx_credit_event_enterprise_id
    idx_credit_event_triggered_by
    idx_matching_result_buyer_id
    idx_matching_result_seller_id
    idx_transaction_buyer_id
    idx_transaction_seller_id
    idx_auction_direction_status
    idx_tx_trade_no
    idx_carbon_coin_transaction_counterpart_id
    idx_emission_rating_rated_by
    idx_notif_type
    idx_carbon_neutral_project_reviewer_id
)

# 前缀冗余遗漏项（2 条，本计划口径，不计入上面的 19）：
# 按同一最左前缀原则属冗余，但不在 §9.1 的 19 条枚举内。
# 混进 19 会让「19」这个数字与 ROADMAP 判据 3 对不上；不单独守护则「不建」这件事无人看管。
PREFIX_COVERED_OMISSIONS=(
    idx_cs_enterprise_deleted
    idx_notif_user_read_del
)

# 实际清理条数 = 禁用 19 + 前缀冗余 2 = 21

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

# check_index_absent <index_name> <desc> <criterion>
# 按索引**名**判定缺席。判据必须查 information_schema，不能 grep V1 文件——
# 否则改名即可绕过（文件里的 `INDEX \`x\`` 与库里实际名字是两件事）。
check_index_absent() {
    local name="$1" desc="$2" criterion="$3" actual
    actual=$(q "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='$DB_NAME' AND index_name='$name'")
    check_eq "$desc" "0" "$actual" "$criterion"
}

# check_index_present_by_name <index_name> <desc> <criterion>
check_index_present_by_name() {
    local name="$1" desc="$2" criterion="$3" actual
    actual=$(q "SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics WHERE table_schema='$DB_NAME' AND index_name='$name'")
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

check_eq "业务表数量（排除 flyway_schema_history）" "28" \
    "$(q "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME' AND table_type='BASE TABLE' AND table_name <> 'flyway_schema_history'")" \
    "判据 1（28 张业务表 = V1 的 27 张 + V3 重建的 report_review_history）"

HISTORY_EXISTS=$(q "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='$DB_NAME' AND table_name='flyway_schema_history'")

if [ "$HISTORY_EXISTS" = "1" ]; then
    # 必须带库名限定：docker 容器内的 mysql 客户端不带默认库，
    # 未限定的表名会直接报 "No database selected"，q() 吞掉 stderr 后
    # 得到空串——四条断言会全部以「实际值: <空>」失败，看起来像库有问题。
    check_eq "flyway_schema_history 行数" "5" \
        "$(q "SELECT COUNT(*) FROM \`$DB_NAME\`.flyway_schema_history")" \
        "判据 1（V1、V2、V3、V4、V5 五条）"
    check_eq "flyway_schema_history 的 version 集合" "1,2,3,4,5" \
        "$(q "SELECT GROUP_CONCAT(version ORDER BY CAST(version AS DECIMAL(10,2))) FROM \`$DB_NAME\`.flyway_schema_history")" \
        "判据 1（版本集合恰为 {1,2,3,4,5}）"
    check_eq "无 BASELINE 行（version IS NULL）" "0" \
        "$(q "SELECT COUNT(*) FROM \`$DB_NAME\`.flyway_schema_history WHERE version IS NULL")" \
        "判据 1（不得出现 BASELINE 行）"
    check_eq "无失败迁移（success=0）" "0" \
        "$(q "SELECT COUNT(*) FROM \`$DB_NAME\`.flyway_schema_history WHERE success = 0")" \
        "判据 1（迁移必须全部成功）"
else
    if [ "$REQUIRE_FLYWAY_HISTORY" = true ]; then
        FAILURES=$((FAILURES + 1))
        CHECKS=$((CHECKS + 1))
        printf '  ✗ flyway_schema_history 必须存在（--require-flyway-history）\n'
        printf '      实际值: 表不存在\n'
        printf '      期望值: 表必须存在，且含 V1–V5 五行\n'
        printf '      对应判据: 判据 1（Flyway 只跑 V1–V5，无 BASELINE 行）\n'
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
    "判据 2（外键数 = 25 = V1 的 24 条 + V3 的 fk_rrh_report）"

check_eq "DELETE_RULE=CASCADE 的数量" "16" \
    "$(q "SELECT COUNT(*) FROM information_schema.referential_constraints WHERE constraint_schema='$DB_NAME' AND delete_rule='CASCADE'")" \
    "判据 2（CASCADE = 16 = V1 的 15 条 + fk_rrh_report）"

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

echo "  -- 3.2b Phase 22 重建的审核事件表（V3，REQ-S6-03） --"
# (report_id, round_no) 唯一键是「并发撞号变成数据库拒绝」这条设计的落点：
# 没有它，两位审核员同时处理同一份报告会静默产生两行 round_no=2，
# 而通过率与「第 N 次审核」从此两个口径各说各话。
check_unique_key "report_review_history" "report_id,round_no" \
    "report_review_history(report_id, round_no) UNIQUE —— 并发撞号由数据库拒绝" "判据 3（D-22-01）"
check_index_prefix "report_review_history" "report_id,reviewed_at" \
    "report_review_history(report_id, reviewed_at) —— 详情页事件流按时间读" "判据 3（D-22-01）"
check_index_prefix "report_review_history" "reviewer_id,decision,is_deleted" \
    "report_review_history(reviewer_id, decision, is_deleted) —— 通过率按事件聚合" "判据 3（D-22-03）"
# 列数断言：漏掉任何一列（典型是 review_comment 的 TEXT）会让实体侧 validate 在
# 启动时报「wrong column type」，但那时才发现的代价是一次启动失败 + 一轮排查。
check_eq "report_review_history 列数（id/created_at/updated_at/is_deleted/report_id/round_no/reviewer_id/decision/review_comment/reviewed_at）" "10" \
    "$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='report_review_history'")" \
    "判据 3（V3 的 10 列必须全部落库）"
check_eq "report_review_history.review_comment 类型为 text（实体侧 columnDefinition=TEXT）" "text" \
    "$(q "SELECT DATA_TYPE FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='report_review_history' AND column_name='review_comment'")" \
    "判据 3（TEXT 必须显式声明，否则 validate 拿 varchar 比 TEXT 会失败）"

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

echo "  -- 3.4 冗余索引缺席（19 条 §9.1 口径 + 2 条前缀冗余 = 实际清理 21 条）--"
for idx in "${FORBIDDEN_INDEXES[@]}"; do
    check_index_absent "$idx" "禁用索引缺席: $idx（该索引应已随冗余清理消失）" "判据 3（19 条冗余逐条不存在）"
done
for idx in "${PREFIX_COVERED_OMISSIONS[@]}"; do
    check_index_absent "$idx" "前缀冗余缺席: $idx（不在 19 条口径内，但同样不建）" "判据 3（前缀冗余 2 条不建）"
done

echo "  -- 3.5 成对断言：删除项缺席 且 覆盖者在场（Blocker 1/2 的长期守护）--"
# 每对必须同时判两件事：被删的名字不在了，替代它的名字/列前缀确实存在。
# 只判「删除项缺席」会让「删了但覆盖者也一起消失」静默通过——
# 那正是「有索引」退回「全表扫」且无断言变红的路径。

# 对 1：transaction 的 (status,is_deleted) —— 无删除项，纯新增守护（V11 归档后必须重建）
check_index_present_by_name "idx_tx_status_del" \
    "对 1a: transaction.idx_tx_status_del 在场（V11:3 唯一来源，归档后必须重建）" "判据 3（Blocker 1）"
check_index_prefix "transaction" "status,is_deleted" \
    "对 1b: transaction 上存在 (status,is_deleted) 前导索引" "判据 3（Blocker 1）"

# 对 2：transaction 的 (trade_type,is_deleted) —— 同上
check_index_present_by_name "idx_tx_trade_type_del" \
    "对 2a: transaction.idx_tx_trade_type_del 在场（V11:11 唯一来源，归档后必须重建）" "判据 3（Blocker 1）"
check_index_prefix "transaction" "trade_type,is_deleted" \
    "对 2b: transaction 上存在 (trade_type,is_deleted) 前导索引" "判据 3（Blocker 1）"

# 对 3：auction_order.idx_auction_direction_status 缺席 且 (direction,status,is_deleted) 前缀在场
check_index_absent "idx_auction_direction_status" \
    "对 3a: auction_order.idx_auction_direction_status 缺席（B 组第 14 条重复项）" "判据 3（Blocker 2）"
check_index_present_by_name "idx_ao_direction_status" \
    "对 3b: auction_order.idx_ao_direction_status 在场（8 个 direction+status 查询的唯一支撑）" "判据 3（Blocker 2）"
check_index_prefix "auction_order" "direction,status,is_deleted" \
    "对 3c: auction_order 上存在 (direction,status,is_deleted) 前导索引" "判据 3（Blocker 2）"

# 对 4：credit_event.idx_credit_event_enterprise_id 缺席 且 (enterprise_id,event_type) 在场
check_index_absent "idx_credit_event_enterprise_id" \
    "对 4a: credit_event.idx_credit_event_enterprise_id 缺席（A 组第 8 条）" "判据 3（A 组第 8 条）"
check_index_prefix "credit_event" "enterprise_id,event_type" \
    "对 4b: credit_event 上存在 (enterprise_id,event_type) 前导索引（覆盖者）" "判据 3（A 组第 8 条）"

# 对 5：auction_order.idx_auction_order_user_id 缺席 且 (user_id,is_deleted) 在场
check_index_absent "idx_auction_order_user_id" \
    "对 5a: auction_order.idx_auction_order_user_id 缺席（A 组第 1 条）" "判据 3（A 组第 1 条）"
check_index_prefix "auction_order" "user_id,is_deleted" \
    "对 5b: auction_order 上存在 (user_id,is_deleted) 前导索引（覆盖者）" "判据 3（A 组第 1 条）"

echo "  -- 3.6 必需索引与列数（静默丢失面）--"
# 按列前缀判（不按名字），避免改名误报
check_index_prefix "matching_result" "buy_order_id" \
    "matching_result 有以 buy_order_id 打头的索引（外键 21 列索引）" "判据 3（T-17-10）"
check_index_prefix "matching_result" "sell_order_id" \
    "matching_result 有以 sell_order_id 打头的索引（外键 22 列索引）" "判据 3（T-17-10）"
check_index_prefix "carbon_report" "status,is_deleted" \
    "carbon_report 有 (status,is_deleted) 前导索引（设计稿原缺，本轮补齐）" "判据 3（REQ-D1-05）"
check_index_prefix "carbon_report" "reviewer_id,status,is_deleted" \
    "carbon_report 有 (reviewer_id,status,is_deleted) 前导索引（设计稿原缺）" "判据 3（REQ-D1-05）"
check_index_prefix "carbon_report" "blockchain_tx_hash" \
    "carbon_report 有 (blockchain_tx_hash) 索引（REQ-D1-05 / R-17-01）" "判据 3（REQ-D1-05）"
check_index_prefix "quota_transaction" "enterprise_id,created_at" \
    "quota_transaction 有 (enterprise_id,created_at) 前导索引" "判据 3（REQ-D1-05）"
check_index_prefix "operation_log" "user_id" \
    "operation_log 有 (user_id) 索引（V1 内联索引，静默丢失面）" "判据 3（operation_log 三条）"
check_index_prefix "operation_log" "module" \
    "operation_log 有 (module) 索引（V1 内联索引）" "判据 3（operation_log 三条）"
check_index_prefix "operation_log" "created_at" \
    "operation_log 有 (created_at) 索引（V1 内联索引）" "判据 3（operation_log 三条）"

check_eq "carbon_report 列数" "39" \
    "$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='carbon_report'")" \
    "判据 3（39 列 = 上述 38 + V4 的 signature_key_id）"
check_eq "operation_log 列数" "19" \
    "$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='operation_log'")" \
    "判据 3（19 列，含 execution_time/user_agent）"
check_eq "quota_transaction 列数" "21" \
    "$(q "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='$DB_NAME' AND table_name='quota_transaction'")" \
    "判据 3（21 列 = V16 十六 + V25 五）"
check_unique_key "carbon_neutral_project" "cert_no" \
    "carbon_neutral_project 有 UNIQUE(cert_no)（uk_cnp_cert_no）" "判据 3（ROADMAP scope note）"

check_eq "不存在 MySQL 自动补的外键索引（名字含 ibfk）" "0" \
    "$(q "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema='$DB_NAME' AND index_name LIKE '%ibfk%'")" \
    "判据 3（T-17-19：外键列索引必须显式建）"

echo "  -- 3.7 四条曾被漏掉的显式命名单列索引（FK4/FK9/FK10/FK14）--"
# 这四条列上 MySQL 会自动补索引，所以「外键建成」不等于「索引按设计存在」。
# 必须按名字断言，否则自动索引会让不变量假性成立。
check_index_present_by_name "idx_rsa_key_pair_user_id" \
    "rsa_key_pair.idx_rsa_key_pair_user_id 显式存在（FK4）" "判据 3（T-17-19）"
check_index_present_by_name "idx_emission_rating_enterprise_id" \
    "emission_rating.idx_emission_rating_enterprise_id 显式存在（FK13）" "判据 3（T-17-19）"
check_index_present_by_name "idx_finding_enterprise" \
    "regulatory_finding.idx_finding_enterprise 显式存在（FK14）" "判据 3（T-17-19）"
check_index_present_by_name "idx_reviewer_qualification_reviewer_id" \
    "reviewer_qualification.idx_reviewer_qualification_reviewer_id 显式存在（FK6）" "判据 3（T-17-19）"
check_index_present_by_name "idx_enterprise_qualification_enterprise_id" \
    "enterprise_qualification.idx_enterprise_qualification_enterprise_id 显式存在（FK5）" "判据 3（T-17-19）"
check_index_present_by_name "idx_report_chain_record_marked_by" \
    "report_chain_record.idx_report_chain_record_marked_by 显式存在（FK25）" "判据 3（T-17-19）"
check_index_present_by_name "idx_transaction_report_id" \
    "transaction.idx_transaction_report_id 显式存在（FK19）" "判据 3（T-17-19）"
check_index_present_by_name "idx_trade_audit_trade" \
    "trade_audit.idx_trade_audit_trade 显式存在（FK20）" "判据 3（T-17-19）"

# ══════════════════════════════════════════════════════════════════════════
echo
echo "【组 4】新表的唯一键形态（判据 4）"
# ══════════════════════════════════════════════════════════════════════════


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

# trade_audit 唯一键（V5 / A4）：工单是结算凭据，同一笔交易同一审核态至多一条。
# 只判「存在唯一索引」不够——单列 (trade_id) 唯一键会让「1 条待审 + 1 条裁决」
# 这个正常生命周期直接失败。必须判列集合精确等于三元组。
check_table_present "trade_audit" "trade_audit 存在" "判据 4"
check_unique_key "trade_audit" "trade_id,audit_status,is_deleted" \
    "trade_audit 唯一键列集合 = (trade_id,audit_status,is_deleted)——重复建单由数据库拒绝" \
    "判据 4（uk_trade_audit_trade_status / A4）"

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
