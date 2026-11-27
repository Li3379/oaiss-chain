#!/usr/bin/env bash
# ============================================================================
# 拍卖记账历史数据修复（默认 dry-run）
#
# 背景：Phase 9D 修好了写侧（驳回回退 matched_quantity、待审不再谎称 SETTLED、
# 差价按本笔而非整单）。但修复只对「今后」生效——如果某个库里已经存在
# D1/D2 留下的脏行，读侧怎么算都对不平。本脚本负责把这些行按【可证明的事实】重算：
#
#   依据（不猜测、不编造）：
#     有效撮合 = 关联交易 status IN (PROCESSING=1, COMPLETED=2)
#     挂单已匹配量 应等于 该单有效撮合吨数之和
#     挂单状态     应由「已匹配量 / 总量」推出（已取消的保持已取消）
#     撮合状态     应由关联交易状态推出（COMPLETED→已结算，PROCESSING→待结算，其余→失败）
#
#   刻意不做的事：
#     · 不碰金额：若某账户的冻结与单据不符（G3），只输出「待人工裁定」清单。
#       多退的钱不能静默扣回——那是拿走用户资产，必须走业务授权。
#     · 不重写历史流水：流水是审计证据，改它等于毁证。
#     · 不重算「审计起点」之前的冻结快照：历史无 frozen 列，重算即伪造。
#
# 幂等：只更新与目标值不一致的行；反复执行，第二次起改动数为 0。
# 审计：每次运行把计划/结果写入 .reports/auction-reconcile-<时间戳>.txt；
#       --apply 时额外在 operation_log 落一条汇总记录（module=DB-REPAIR）。
#
# 用法：
#   bash scripts/db/repair-auction-reconcile.sh                    # dry-run，只打印计划
#   bash scripts/db/repair-auction-reconcile.sh --apply            # 真实写入
#   bash scripts/db/repair-auction-reconcile.sh --db <name> --apply
#
# 退出码：
#   0 成功（dry-run 也返回 0；差异数见输出）
#   2 数据库不可达 / SQL 失败
# ============================================================================
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
# shellcheck source=../common/db-config.sh
. "$SCRIPT_DIR/../common/db-config.sh"

QTY_EPS=0.000001
APPLY=0
DB_OVERRIDE=""

while [ $# -gt 0 ]; do
    case "$1" in
        --apply) APPLY=1; shift ;;
        --db) DB_OVERRIDE="$2"; shift 2 ;;
        -h|--help) sed -n '2,40p' "$0"; exit 0 ;;
        *) echo "未知参数: $1" >&2; exit 2 ;;
    esac
done
[ -n "$DB_OVERRIDE" ] && DB_NAME="$DB_OVERRIDE"

run_sql() {
    local sql="$1" outf errf rc
    outf="$(mktemp)"; errf="$(mktemp)"
    if mysql_container_running >/dev/null 2>&1; then
        "$DOCKER_BIN" exec -i "$MYSQL_CONTAINER" \
            sh -c 'mysql -u"$0" -p"$1" -N -B "$2" -e "$3"' \
            "$DB_USERNAME" "$DB_PASSWORD" "$DB_NAME" "$sql" >"$outf" 2>"$errf"
    elif mysql_cli_available; then
        "$MYSQL_BIN" "${MYSQL_ARGS[@]}" -N -B "$DB_NAME" -e "$sql" >"$outf" 2>"$errf"
    else
        rm -f "$outf" "$errf"
        echo "ERROR: 数据库不可达" >&2
        return 127
    fi
    rc=$?
    Q_RC=$rc
    Q_DATA="$(tr -d '\r' <"$outf")"
    Q_ERR="$(grep -v 'Using a password on the command line interface' "$errf" | sed '/^[[:space:]]*$/d' || true)"
    rm -f "$outf" "$errf"
    return $rc
}

if ! check_mysql_health >/dev/null 2>&1; then
    echo "ERROR: 数据库不可达（$DB_NAME）" >&2
    exit 2
fi

STAMP="$(date +%Y%m%d-%H%M%S)"
mkdir -p "$REPO_ROOT/.reports"
PLAN_FILE="$REPO_ROOT/.reports/auction-reconcile-$STAMP.txt"

MODE_TEXT="DRY-RUN（未写入）"
[ "$APPLY" -eq 1 ] && MODE_TEXT="APPLY（真实写入）"

{
echo "=== 拍卖记账历史修复 ==="
echo "时间: $STAMP   库: $DB_NAME   模式: $MODE_TEXT"
echo
} | tee "$PLAN_FILE"

# ── 计划：G2 挂单侧 ──────────────────────────────────────────────────────────
run_sql "
SELECT o.id, o.status, o.quantity, o.matched_quantity,
       COALESCE(SUM(CASE WHEN t.status IN (1,2) THEN m.matched_quantity ELSE 0 END), 0) AS valid_sum
FROM auction_order o
LEFT JOIN matching_result m
       ON m.is_deleted = 0 AND (m.buy_order_id = o.id OR m.sell_order_id = o.id)
LEFT JOIN transaction t ON t.id = m.transaction_id
WHERE o.is_deleted = 0
GROUP BY o.id, o.status, o.quantity, o.matched_quantity
HAVING ABS(o.matched_quantity
           - COALESCE(SUM(CASE WHEN t.status IN (1,2) THEN m.matched_quantity ELSE 0 END), 0)) > $QTY_EPS;"
[ "${Q_RC:-1}" -ne 0 ] && { echo "SQL 失败: $Q_ERR" | tee -a "$PLAN_FILE" >&2; exit 2; }
ORDERS_PLAN="$Q_DATA"
ORDERS_COUNT=0
[ -n "$ORDERS_PLAN" ] && ORDERS_COUNT="$(printf '%s\n' "$ORDERS_PLAN" | wc -l | tr -d ' ')"

# ── 计划：G1 撮合侧 ──────────────────────────────────────────────────────────
run_sql "
SELECT m.id, m.status, t.status
FROM matching_result m
JOIN transaction t ON t.id = m.transaction_id
WHERE m.is_deleted = 0
  AND m.status <> CASE WHEN t.status = 2 THEN 1 WHEN t.status = 1 THEN 0 ELSE 2 END;"
[ "${Q_RC:-1}" -ne 0 ] && { echo "SQL 失败: $Q_ERR" | tee -a "$PLAN_FILE" >&2; exit 2; }
MATCHES_PLAN="$Q_DATA"
MATCHES_COUNT=0
[ -n "$MATCHES_PLAN" ] && MATCHES_COUNT="$(printf '%s\n' "$MATCHES_PLAN" | wc -l | tr -d ' ')"

# ── 计划：G3 金额侧（只报告，不修）───────────────────────────────────────────
run_sql "
WITH locked AS (
    SELECT o.user_id,
           SUM(o.frozen_amount * (o.quantity - o.matched_quantity) / NULLIF(o.quantity, 0)) AS amt
    FROM auction_order o
    WHERE o.is_deleted = 0 AND o.direction = 1 AND o.status IN (0, 1)
    GROUP BY o.user_id
), pending AS (
    SELECT ob.user_id, SUM(ob.price * m.matched_quantity) AS amt
    FROM matching_result m
    JOIN transaction t ON t.id = m.transaction_id
    JOIN auction_order ob ON ob.id = m.buy_order_id AND ob.is_deleted = 0
    WHERE m.is_deleted = 0 AND t.is_deleted = 0 AND t.trade_type = 1 AND t.status = 1
    GROUP BY ob.user_id
)
SELECT a.user_id, COALESCE(a.frozen_balance,0), COALESCE(l.amt,0), COALESCE(p.amt,0),
       COALESCE(a.frozen_balance,0) - (COALESCE(l.amt,0) + COALESCE(p.amt,0))
FROM carbon_coin_account a
LEFT JOIN locked  l ON l.user_id = a.user_id
LEFT JOIN pending p ON p.user_id = a.user_id
WHERE a.is_deleted = 0
  AND ABS(COALESCE(a.frozen_balance,0) - (COALESCE(l.amt,0) + COALESCE(p.amt,0))) > 0.01;"
[ "${Q_RC:-1}" -ne 0 ] && { echo "SQL 失败: $Q_ERR" | tee -a "$PLAN_FILE" >&2; exit 2; }
MONEY_PLAN="$Q_DATA"

{
echo "--- G2 挂单已匹配量（待修复 $ORDERS_COUNT 行）---"
if [ -z "$ORDERS_PLAN" ]; then echo "  无"; else printf '%s\n' "$ORDERS_PLAN" | sed 's/^/  order_id\t/'; fi
echo
echo "--- G1 撮合状态（待修复 $MATCHES_COUNT 行）---"
if [ -z "$MATCHES_PLAN" ]; then echo "  无"; else printf '%s\n' "$MATCHES_PLAN" | sed 's/^/  match_id\t/'; fi
echo
echo "--- G3 金额差异（不自动修复，需人工裁定）---"
if [ -z "$MONEY_PLAN" ]; then
    echo "  无"
else
    printf '%s\n' "$MONEY_PLAN" | while IFS=$'\t' read -r uid frozen locked pending diff; do
        echo "  user_id=$uid  frozen=$frozen  locked=$locked  pending=$pending  diff=$diff"
        if awk -v d="$diff" 'BEGIN{exit !(d>0)}'; then
            echo "    → 账户冻结多出 $diff：可能是历史漏解冻/漏扣划，需核对流水后决定是否追回"
        else
            echo "    → 账户冻结少 $diff：可能是多退差价或重复解冻，需核对后决定是否补记"
        fi
    done
fi
echo
} | tee -a "$PLAN_FILE" >/dev/null
cat "$PLAN_FILE" | sed -n '/--- G2/,$p'

if [ "$APPLY" -eq 0 ]; then
    echo "DRY-RUN 结束：未写入任何数据。确认无误后加 --apply 执行。"
    echo "计划已保存: $PLAN_FILE"
    exit 0
fi

if [ "$ORDERS_COUNT" -eq 0 ] && [ "$MATCHES_COUNT" -eq 0 ]; then
    echo "无需修复：G1/G2 均无不一致行，未写入任何数据。"
    echo "计划已保存: $PLAN_FILE"
    exit 0
fi

# ── 真实写入（单事务）─────────────────────────────────────────────────────────
run_sql "
START TRANSACTION;

UPDATE auction_order o
JOIN (
    SELECT oo.id AS id,
           COALESCE(SUM(CASE WHEN t.status IN (1,2) THEN m.matched_quantity ELSE 0 END), 0) AS valid_sum
    FROM auction_order oo
    LEFT JOIN matching_result m
           ON m.is_deleted = 0 AND (m.buy_order_id = oo.id OR m.sell_order_id = oo.id)
    LEFT JOIN transaction t ON t.id = m.transaction_id
    WHERE oo.is_deleted = 0
    GROUP BY oo.id
) v ON v.id = o.id
SET o.matched_quantity = v.valid_sum,
    o.status = CASE
                 WHEN o.status = 3 THEN 3
                 WHEN v.valid_sum <= 0 THEN 0
                 WHEN v.valid_sum < o.quantity THEN 1
                 ELSE 2
               END,
    o.updated_at = NOW()
WHERE o.is_deleted = 0
  AND ABS(o.matched_quantity - v.valid_sum) > $QTY_EPS;

UPDATE matching_result m
JOIN transaction t ON t.id = m.transaction_id
SET m.status = CASE WHEN t.status = 2 THEN 1 WHEN t.status = 1 THEN 0 ELSE 2 END,
    m.settled_at = CASE WHEN t.status = 2 THEN COALESCE(m.settled_at, NOW()) ELSE NULL END,
    m.updated_at = NOW()
WHERE m.is_deleted = 0
  AND m.status <> CASE WHEN t.status = 2 THEN 1 WHEN t.status = 1 THEN 0 ELSE 2 END;

INSERT INTO operation_log
    (created_at, updated_at, is_deleted, user_id, username, user_type,
     module, action, description, status)
VALUES
    (NOW(), NOW(), 0, 0, 'system-repair', 4,
     'DB-REPAIR', 'AUCTION_RECONCILE',
     CONCAT('拍卖记账历史修复: orders=', $ORDERS_COUNT, ', matches=', $MATCHES_COUNT,
            ', 金额差异未处理(需人工裁定)'), 1);

COMMIT;"
[ "${Q_RC:-1}" -ne 0 ] && { echo "写入失败（已回滚）: $Q_ERR" | tee -a "$PLAN_FILE" >&2; exit 2; }

echo "已写入：orders=$ORDERS_COUNT, matches=$MATCHES_COUNT（operation_log 已留痕）"
echo "建议立即复跑断言：bash scripts/db/verify-auction-reconcile.sh"
echo "计划与结果: $PLAN_FILE"
exit 0
