#!/usr/bin/env bash
# ============================================================================
# 拍卖记账一致性断言（只读）
#
# 存在理由：Phase 9 的对账轮次证明，页面「冻结对不上」不是前端算错，
# 而是「撮合」与「挂单」两个粒度的账曾经没对齐过：
#   D1 驳回不回退 auction_order.matched_quantity
#   D2 待审撮合在审核分支之前就被写成 SETTLED
#   D3/D4 退差价误用整单 frozen_amount
# 写侧已在 Phase 9D 修复。本脚本负责把「历史是否还脏」变成一条可重复运行的断言，
# 而不是一句口头保证。
#
# 三组断言（口径与修复后代码一致）：
#   G1 撮合状态 ↔ 交易状态一致
#      交易 COMPLETED(2)          → 撮合必须 SETTLED(1)
#      交易 PROCESSING(1)（待审） → 撮合必须 PENDING_SETTLEMENT(0)
#      交易 PENDING(0)/CANCELLED(3) → 撮合必须 FAILED(2)
#   G2 挂单已匹配量 == 该单「有效撮合」之和（有效 = 关联交易 status IN (1,2)）
#   G3 每个用户的碳币冻结 == 活跃买单剩余锁定 + 待审未结算
#      剩余锁定   = Σ(frozen_amount × (quantity − matched_quantity) / quantity)，只算未终结买单
#      待审未结算 = Σ(买单挂单价 × 撮合吨数)，只算 trade_type=1 且交易 status=1
#      待审按「挂单价」而不是成交额：成交价便宜下来的差价要等审核通过才退，
#      这段时间它仍然占着冻结。
#
# 本脚本**只读**：不含任何 DDL/DML，可安全在任何环境反复运行。
#
# 用法：
#   bash scripts/db/verify-auction-reconcile.sh [--db <name>]
#
# 退出码：
#   0 全部通过（空库不算违规）
#   1 存在不一致（数量即汇总里的 failures）
#   2 数据库不可达 / 查询失败
# ============================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../common/db-config.sh
. "$SCRIPT_DIR/../common/db-config.sh"

COIN_EPS=0.01
QTY_EPS=0.000001

DB_OVERRIDE=""
while [ $# -gt 0 ]; do
    case "$1" in
        --db) DB_OVERRIDE="$2"; shift 2 ;;
        -h|--help) sed -n '2,42p' "$0"; exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done
[ -n "$DB_OVERRIDE" ] && DB_NAME="$DB_OVERRIDE"

# SQL 执行：数据走 stdout（写入临时文件后读回），错误走 stderr 单独收集。
#
# 为什么不用 `$(mysql ... 2>&1)`：mysql 客户端会把
#   mysql: [Warning] Using a password on the command line interface can be insecure.
# 打到 stderr，合并后会被当成一行数据，导致断言把「警告」误判成「脏数据」。
# 这里的写法保持数据与诊断分离：成功只读 Q_DATA，失败打印 Q_ERR 并退出 2。
run_sql() {
    local sql="$1" outf errf
    outf="$(mktemp)"; errf="$(mktemp)"
    if mysql_container_running >/dev/null 2>&1; then
        "$DOCKER_BIN" exec -i "$MYSQL_CONTAINER" \
            sh -c 'mysql -u"$0" -p"$1" -N -B "$2" -e "$3"' \
            "$DB_USERNAME" "$DB_PASSWORD" "$DB_NAME" "$sql" >"$outf" 2>"$errf"
    elif mysql_cli_available; then
        "$MYSQL_BIN" "${MYSQL_ARGS[@]}" -N -B "$DB_NAME" -e "$sql" >"$outf" 2>"$errf"
    else
        rm -f "$outf" "$errf"
        echo "ERROR: 数据库不可达（容器 $MYSQL_CONTAINER 未运行，且本机无 mysql 客户端）" >&2
        return 127
    fi
    Q_RC=$?
    Q_DATA="$(tr -d '\r' <"$outf")"
    # 过滤掉密码提示这类无害警告；真正的 SQL 错误会保留在 Q_ERR 里。
    Q_ERR="$(grep -v 'Using a password on the command line interface' "$errf" | sed '/^[[:space:]]*$/d' || true)"
    rm -f "$outf" "$errf"
    return $Q_RC
}

if ! check_mysql_health >/dev/null 2>&1; then
    echo "ERROR: 数据库不可达（$DB_NAME）" >&2
    exit 2
fi

failures=0
pass() { printf '  [PASS] %s\n' "$1"; }
fail() { printf '  [FAIL] %s\n' "$1"; failures=$((failures + 1)); }
abort_on_error() {
    if [ "${Q_RC:-1}" -ne 0 ]; then
        echo "  [ERROR] SQL 执行失败（退出码 $Q_RC）:" >&2
        printf '%s\n' "${Q_ERR:-<无 stderr>}" >&2
        exit 2
    fi
}

echo "=== 拍卖记账一致性断言（库: $DB_NAME）==="
echo

# ── G1 撮合状态 ↔ 交易状态 ───────────────────────────────────────────────────
echo "G1 撮合状态 ↔ 交易状态"
run_sql "
SELECT m.id, m.status, t.status
FROM matching_result m
JOIN transaction t ON t.id = m.transaction_id
WHERE m.is_deleted = 0
  AND (
        (t.status = 2 AND m.status <> 1)
     OR (t.status = 1 AND m.status <> 0)
     OR (t.status IN (0,3) AND m.status <> 2)
  );"
abort_on_error
if [ -z "$Q_DATA" ]; then
    pass "所有撮合状态与交易状态一致"
else
    printf '%s\n' "$Q_DATA" | while IFS=$'\t' read -r mid ms ts; do
        echo "         match_id=$mid match_status=$ms tx_status=$ts"
    done
    fail "存在撮合状态与交易状态不一致的行（见上）"
fi

# ── G2 挂单已匹配量 == 有效撮合之和 ──────────────────────────────────────────
echo
echo "G2 挂单已匹配量 == 有效撮合之和"
run_sql "
SELECT o.id, o.matched_quantity,
       COALESCE(SUM(CASE WHEN t.status IN (1,2) THEN m.matched_quantity ELSE 0 END), 0) AS valid_sum
FROM auction_order o
LEFT JOIN matching_result m
       ON m.is_deleted = 0 AND (m.buy_order_id = o.id OR m.sell_order_id = o.id)
LEFT JOIN transaction t ON t.id = m.transaction_id
WHERE o.is_deleted = 0
GROUP BY o.id, o.matched_quantity
HAVING ABS(o.matched_quantity
           - COALESCE(SUM(CASE WHEN t.status IN (1,2) THEN m.matched_quantity ELSE 0 END), 0)) > $QTY_EPS;"
abort_on_error
if [ -z "$Q_DATA" ]; then
    pass "所有挂单的已匹配量与有效撮合一致"
else
    printf '%s\n' "$Q_DATA" | while IFS=$'\t' read -r oid mq valid; do
        echo "         order_id=$oid matched=$mq valid_sum=$valid"
    done
    fail "存在已匹配量虚高/虚低的挂单（见上）"
fi

# ── G3 账户冻结 == 剩余锁定 + 待审未结算 ─────────────────────────────────────
echo
echo "G3 账户冻结 == 活跃买单剩余锁定 + 待审未结算"
run_sql "
WITH locked AS (
    SELECT o.user_id,
           SUM(o.frozen_amount * (o.quantity - o.matched_quantity) / NULLIF(o.quantity, 0)) AS amt
    FROM auction_order o
    WHERE o.is_deleted = 0 AND o.direction = 1 AND o.status IN (0, 1)
    GROUP BY o.user_id
), pending AS (
    SELECT ob.user_id,
           SUM(ob.price * m.matched_quantity) AS amt
    FROM matching_result m
    JOIN transaction t ON t.id = m.transaction_id
    JOIN auction_order ob ON ob.id = m.buy_order_id AND ob.is_deleted = 0
    WHERE m.is_deleted = 0 AND t.is_deleted = 0 AND t.trade_type = 1 AND t.status = 1
    GROUP BY ob.user_id
)
SELECT a.user_id,
       COALESCE(a.frozen_balance, 0) AS frozen,
       COALESCE(l.amt, 0) AS locked,
       COALESCE(p.amt, 0) AS pending,
       COALESCE(a.frozen_balance, 0) - (COALESCE(l.amt, 0) + COALESCE(p.amt, 0)) AS diff
FROM carbon_coin_account a
LEFT JOIN locked  l ON l.user_id = a.user_id
LEFT JOIN pending p ON p.user_id = a.user_id
WHERE a.is_deleted = 0
  AND ABS(COALESCE(a.frozen_balance, 0) - (COALESCE(l.amt, 0) + COALESCE(p.amt, 0))) > $COIN_EPS;"
abort_on_error
if [ -z "$Q_DATA" ]; then
    pass "每个用户的冻结均可由单据解释"
else
    printf '%s\n' "$Q_DATA" | while IFS=$'\t' read -r uid frozen locked pend diff; do
        echo "         user_id=$uid frozen=$frozen locked=$locked pending=$pend diff=$diff"
    done
    fail "存在冻结与单据不符的用户（见上；金额不自动扣划，需人工裁定）"
fi

echo
if [ "$failures" -eq 0 ]; then
    echo "✅ 全部通过 — 拍卖记账与碳币冻结可被单据解释"
    exit 0
fi
echo "❌ 失败项: $failures"
echo "   修复路径: bash scripts/db/repair-auction-reconcile.sh         # 默认 dry-run，只打印计划"
echo "             bash scripts/db/repair-auction-reconcile.sh --apply # 真实写入（含审计留痕）"
exit 1
