#!/usr/bin/env bash
# ============================================================================
# 外键删除行为断言（可执行 DELETE，非「约束已写在脚本里」）
#
# 为什么必须是独立脚本：verify-db-baseline.sh 的不变量是「只读，可安全在任何
# 环境反复跑」，而 Phase 17 判据 2 原文要求「三条可执行 SQL 断言，不是『约束已
# 写在脚本里』」——必须真的 DELETE 一行、看它是否级联/被拒/置空。
# 只读断言归 verify-db-baseline.sh，破坏性行为断言归本脚本，后者自带完整生命周期。
#
# 用法：
#   bash scripts/db/assert-fk-behavior.sh [--db <name>]
#
#   --db <name>  临时库名，默认 oaiss_phase17_fk。
#                **永不允许指向真实库**（oaiss_chain 或 $DB_NAME），命中即退出 3。
#
# 生命周期：DROP DATABASE IF EXISTS → CREATE DATABASE →
#          灌 V1（`--to-version 1`）+ V3（report_review_history，由本脚本补灌）→
#          插入最小数据集 → 三条断言（顺序固定 2 → 1 → 3）→
#          **无论成败都 DROP DATABASE（trap ... EXIT）** → 汇总并退出。
#
#         为什么补灌 V3 而不是把 --to-version 改成 3：V2 的种子与探针的固定 ID
#         冲突（详见调用处的说明），本脚本只需「V1 + V3」这一组合。
#
# 退出码：0 全部通过   1 存在失败断言   2 未找到客户端/连接失败   3 指向真实库
#
# ── 断言执行顺序固定为 2 → 1 → 3（打乱会踩出一串假失败）─────────────────
#   删 user(1) 会级联删掉 enterprise(1)（enterprise.user_id CASCADE）
#   与 reviewer(1)（reviewer.user_id CASCADE）。而 enterprise(1) 上有
#   carbon_report.enterprise_id 的 RESTRICT —— 只要 carbon_report(1) 还在，
#   删 enterprise(1) 就会被拒，于是删 user(1) 也会因级联链被拒，
#   断言 3 就变成「删不掉」而非「置空」，看起来像 SET NULL 没生效。
#   所以必须先跑断言 2（carbon_report 在，验证 RESTRICT 拦下），
#   再跑断言 1（删掉 carbon_report，验证 report_review_history 被级联清空），
#   最后跑断言 3（enterprise 已无引用，删 user 能走通，marked_by 真的被置空）。
# ============================================================================
set -euo pipefail

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
MYSQL_CONTAINER="${MYSQL_CONTAINER:-oaiss-mysql}"
REAL_DB="${DB_NAME:-oaiss_chain}"
DB_NAME="oaiss_phase17_fk"

while [ $# -gt 0 ]; do
    case "$1" in
        --db) DB_NAME="${2:-}"; shift 2 ;;
        -h|--help) sed -n '2,33p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) echo "未知参数: $1（用 --help 查看用法）" >&2; exit 2 ;;
    esac
done

# ── 安全护栏：拒绝在真实库上跑破坏性断言 ───────────────────────────────────
if [ "$DB_NAME" = "oaiss_chain" ] || [ "$DB_NAME" = "$REAL_DB" ]; then
    echo "拒绝执行：'$DB_NAME' 是真实库。本脚本会 DELETE 行，只允许在临时库上跑。" >&2
    exit 3
fi

# ── 客户端发现（与 apply-baseline-scratch.sh 同一套逻辑）───────────────────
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

# mysql_run <db|-> <sql>  —— 打印裸结果（-N -B）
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

# mysql_run_capture <db> <sql> —— 同时捕获 stdout+stderr 与退出码
# 用于 RESTRICT 断言：必须同时证明「语句失败」与「失败原因是 1451」。
# 只用退出码不够（任何 SQL 错误都非零）；只用 mysql --force 也不行
# （--force 会继续执行后续语句，退出码可能为 0，反而丢掉「确实失败」这一半证据）。
mysql_run_capture() {
    local db="$1" sql="$2"
    if [ "$CLIENT_MODE" = "docker" ]; then
        "$DOCKER_BIN" exec -i "$MYSQL_CONTAINER" \
            sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$@"' sh "$db" -e "$sql" 2>&1
    else
        "$MYSQL_BIN" -h"$DB_HOST" -P"$DB_PORT" -u"$DB_USERNAME" -p"$DB_PASSWORD" \
            "$db" -e "$sql" 2>&1
    fi
}

# mysql_run_file <db> <file> —— 把 SQL 文件通过 stdin 灌入（不在命令行里拼 SQL 正文）
#
# 与 apply-baseline-scratch.sh 的同名 helper 逐字同源（那边第 114-124 行）。
# 本文件此前只有 mysql_run / mysql_run_capture，故此处照抄 8 行，而不是给共享脚本
# 加参数：本脚本只需要「V1 + V3」这一个组合，为一个探针的需求去扩大被多个门禁
# 共用的 apply-baseline-scratch.sh 的参数面，收益不抵风险。
mysql_run_file() {
    local db="$1" file="$2"
    if [ "$CLIENT_MODE" = "docker" ]; then
        "$DOCKER_BIN" exec -i "$MYSQL_CONTAINER" \
            sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$@"' sh "$db" < "$file"
    else
        "$MYSQL_BIN" -h"$DB_HOST" -P"$DB_PORT" -u"$DB_USERNAME" -p"$DB_PASSWORD" "$db" < "$file"
    fi
}

FAILURES=0
CHECKS=0

pass() {
    CHECKS=$((CHECKS + 1))
    printf '  ✓ %s\n' "$1"
}

fail() {
    CHECKS=$((CHECKS + 1))
    FAILURES=$((FAILURES + 1))
    printf '  ✗ %s\n' "$1"
}

check_eq() {
    local desc="$1" expected="$2" actual="$3"
    actual=$(printf '%s' "$actual" | tr -d '\r' | head -1)
    if [ "$actual" = "$expected" ]; then
        pass "$desc (actual=$actual expected=$expected)"
    else
        fail "$desc (actual=${actual:-<空>} expected=$expected)"
    fi
}

# ── 连接自检（失败必须退出 2，绝不静默成功）───────────────────────────────
if ! PROBE=$(mysql_run "-" "SELECT 1"); then
    echo "连接失败：无法通过 $CLIENT_MODE 客户端访问 MySQL。" >&2
    exit 2
fi
if [ "$(printf '%s' "$PROBE" | tr -d '[:space:]')" != "1" ]; then
    echo "连接自检失败：SELECT 1 未返回 1（实际: '$PROBE'）。" >&2
    exit 2
fi

# ── 生命周期：无论成败都清理临时库 ─────────────────────────────────────────
cleanup() {
    local rc=$?
    mysql_run "-" "DROP DATABASE IF EXISTS \`$DB_NAME\`" >/dev/null 2>&1 || true
    exit "$rc"
}
trap cleanup EXIT INT TERM

echo "=========================================="
echo " 外键删除行为断言（破坏性，仅临时库）"
echo "  客户端模式: $CLIENT_MODE"
echo "  临时库:     $DB_NAME"
echo "=========================================="

# ── 1. 建库并灌入 V1（只灌 V1：旧 V2 仍引用已删列，属预期失败）─────────────
if ! mysql_run "-" "DROP DATABASE IF EXISTS \`$DB_NAME\`"; then
    echo "DROP DATABASE 失败（库名 $DB_NAME）。" >&2
    exit 2
fi
if ! mysql_run "-" "CREATE DATABASE \`$DB_NAME\` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"; then
    echo "CREATE DATABASE 失败（库名 $DB_NAME）。" >&2
    exit 2
fi

# 复用 apply-baseline-scratch.sh 的 --to-version 1（它会自己 DROP+CREATE，无害）
#
# 只灌 V1，**不改 --to-version 3**：V2 的种子会插入 user(1) / enterprise(1) /
# reviewer(1) 等固定 ID 行（V2__seed_data.sql:29,74,109），而下面探针自己的最小数据集
# 也用 user(1) / user(4) / enterprise(1) / reviewer(1)，两批固定 ID 直接主键冲突，
# 种子阶段就会 Duplicate entry 退出 2。也就是说「改 3」只是把一个失败换成另一个失败。
if ! bash "$REPO_ROOT/scripts/db/apply-baseline-scratch.sh" --db "$DB_NAME" --to-version 1 >/dev/null; then
    echo "V1 灌入失败（apply-baseline-scratch.sh 非零退出）。" >&2
    exit 2
fi
echo "  ✓ V1 已灌入临时库"

# Phase 22（REQ-S6-03）：单独补灌 V3，把 report_review_history 建出来。
# V1 → V3 的顺序满足外键前置（V3 的 fk_rrh_report 指向 V1 已建的 carbon_report），
# 且 V3 不依赖 V2 的任何数据。
if ! mysql_run_file "$DB_NAME" "$REPO_ROOT/oaiss-chain-backend/src/main/resources/db/migration/V3__report_review_history.sql"; then
    echo "V3 灌入失败（report_review_history 缺失会导致种子插入失败）。" >&2
    exit 2
fi
echo "  ✓ V1 + V3 已灌入临时库"

# ── 2. 最小数据集（只需满足外键可插入，不需要业务完整性）───────────────────
# 每条 INSERT 用显式列清单，不用 SELECT *。
# user(1) 是断言 3 的删除目标；user(4) 挂在 reviewer(1) 上，与 user(1) 是两行，
# 因此断言 3 删 user(1) 不会因 reviewer 的级联删除而产生额外干扰。
SEED_SQL="
INSERT INTO \`user\` (\`id\`,\`created_at\`,\`updated_at\`,\`is_deleted\`,\`username\`,\`password\`,\`user_type\`,\`status\`)
VALUES (1, NOW(), NOW(), 0, 'fk_probe_owner', 'x', 1, 1),
       (4, NOW(), NOW(), 0, 'fk_probe_reviewer', 'x', 2, 1);

INSERT INTO \`enterprise\` (\`id\`,\`created_at\`,\`updated_at\`,\`is_deleted\`,\`user_id\`,\`enterprise_name\`,\`credit_code\`,\`cert_status\`,\`version\`)
VALUES (1, NOW(), NOW(), 0, 1, 'FK Probe Enterprise', 'FKPROBE0000000001', 0, 0);

-- 2026-11-20：reviewer.qualification_no 已随「10 个死列」清理删除（并行会话）。
-- 只保留当前 schema 里真实存在的列，避免种子数据因缺列而整段失败。
INSERT INTO \`reviewer\` (\`id\`,\`created_at\`,\`updated_at\`,\`is_deleted\`,\`user_id\`,\`level\`,\`status\`)
VALUES (1, NOW(), NOW(), 0, 4, 1, 1);

INSERT INTO \`carbon_report\`
    (\`id\`,\`created_at\`,\`updated_at\`,\`is_deleted\`,\`report_no\`,\`enterprise_id\`,\`submitter_id\`,
     \`accounting_period\`,\`title\`,\`report_type\`,\`emission_data\`,\`status\`,\`period_year\`,\`period_quarter\`,\`shortfall_offset\`)
VALUES (1, NOW(), NOW(), 0, 'FK-PROBE-RPT-001', 1, 1,
        '2024-Q1', 'FK Probe Report', 1, '{}', 0, 2024, 1, 0);

-- 2026-11-20：report_review_history 曾随三张死表一并删除；Phase 22 依据 REQ-S6-03
-- 由 V3 重建。CASCADE 判据恢复为「删报告 → 历史归零」，同时保留 enterprise_qualification
-- 一条（fk_eq_enterprise 同为 ON DELETE CASCADE，两条一起才覆盖「两条不同的 CASCADE 外键」）。
INSERT INTO \`enterprise_qualification\`
    (\`id\`,\`created_at\`,\`updated_at\`,\`is_deleted\`,\`enterprise_id\`,\`certificate_no\`,\`status\`)
VALUES (1, NOW(6), NOW(6), 0, 1, 'FK-PROBE-CERT-001', 1);

-- created_at / updated_at 必须显式给值：与 V1 所有业务表一致，这两列是
-- DATETIME NOT NULL 且**无默认值**，省略即触发 1364（strict mode 下
-- Field 'created_at' doesn't have a default value）。
-- reviewer_id=4 是探针自己的 user(4)（reviewer(1) 挂在其上），不是 reviewer.id——
-- 该列不加外键（V3 只加 report_id 一条），填 user.id 是本表语义（审核人），
-- 与 carbon_report.reviewer_id 的口径一致。
INSERT INTO \`report_review_history\`
    (\`id\`,\`created_at\`,\`updated_at\`,\`is_deleted\`,\`report_id\`,\`round_no\`,\`reviewer_id\`,\`decision\`,\`review_comment\`,\`reviewed_at\`)
VALUES (1, NOW(), NOW(), 0, 1, 1, 4, 3, 'FK probe approve', NOW());

INSERT INTO \`report_chain_record\`
    (\`id\`,\`created_at\`,\`updated_at\`,\`is_deleted\`,\`entity_type\`,\`entity_id\`,\`tx_hash\`,\`marked_by\`)
VALUES (1, NOW(6), NOW(6), 0, 'REPORT', 1, 'mockhash', 1);
"
if ! mysql_run "$DB_NAME" "$SEED_SQL"; then
    echo "最小数据集插入失败。" >&2
    exit 2
fi
echo "  ✓ 最小数据集已插入"

echo
echo "【断言 2】RESTRICT：企业仍有报告时删企业必须被拒（错误码 1451）"
# 必须先跑（见文件头顺序说明）。同时捕获退出码与 stderr：
# 只判「语句失败」不够——任何 SQL 错误都会非零，会把「RESTRICT 没建成但恰好
# 因别的原因失败」误判为通过。禁用 mysql --force：它会让退出码可能为 0，
# 反而丢掉「语句确实失败」这一半证据。
set +e
RESTRICT_OUT=$(mysql_run_capture "$DB_NAME" "DELETE FROM \`enterprise\` WHERE id=1" 2>&1)
RESTRICT_RC=$?
set -e

if [ "$RESTRICT_RC" -ne 0 ] && printf '%s' "$RESTRICT_OUT" | grep -q '1451'; then
    pass "[RESTRICT] 删企业被拒且错误码为 1451（rc=$RESTRICT_RC）"
else
    fail "[RESTRICT] 期望 DELETE enterprise 失败且 stderr 含 1451（rc=$RESTRICT_RC, out=$(printf '%s' "$RESTRICT_OUT" | head -1)）"
fi

echo
echo "【断言 1】CASCADE：删报告 → report_review_history 行消失；删企业 → enterprise_qualification 行消失"
# 双判据 + 一条防真空断言。
#
# 为什么需要「先断言 carbon_report(1) 确实已被删掉」：
# 「删报告静默失败 + 历史还在」与「删报告成功 + 历史级联消失」两种状态
# 都会让下面的 history 计数断言得到同一个 **0**（前者若历史本来就没有行也一样是 0），
# 只有后者才是要证明的。先钉死「父行已消失」，history=0 才能被解释为级联生效。
#
# 顺序仍是 2 → 1 → 3（见文件头论证）：先删 carbon_report(1) 解除 RESTRICT，
# 再删 enterprise(1) 让 CASCADE 生效；打乱会踩出一串假失败。
mysql_run "$DB_NAME" "DELETE FROM \`carbon_report\` WHERE id=1" >/dev/null 2>&1 || true
check_eq "[CASCADE] 删报告后 carbon_report 行数（父行必须已消失，否则下面的 0 不成立）" "0" \
    "$(mysql_run "$DB_NAME" "SELECT COUNT(*) FROM carbon_report WHERE id=1")"
check_eq "[CASCADE] 删报告后 report_review_history 行数（fk_rrh_report CASCADE）" "0" \
    "$(mysql_run "$DB_NAME" "SELECT COUNT(*) FROM report_review_history WHERE report_id=1")"

mysql_run "$DB_NAME" "DELETE FROM \`enterprise\` WHERE id=1" >/dev/null 2>&1 || true
check_eq "[CASCADE] 删企业后 enterprise_qualification 行数" "0" \
    "$(mysql_run "$DB_NAME" "SELECT COUNT(*) FROM enterprise_qualification WHERE enterprise_id=1")"

echo
echo "【断言 3】SET NULL：删用户 → report_chain_record.marked_by 置 NULL 而记录保留"
# 此时 carbon_report(1) 与 enterprise(1) 均已删，删 user(1) 的级联链能走通。
mysql_run "$DB_NAME" "DELETE FROM \`user\` WHERE id=1" >/dev/null 2>&1 || true
check_eq "[SET NULL] 删用户后 report_chain_record 行数（记录必须保留）" "1" \
    "$(mysql_run "$DB_NAME" "SELECT COUNT(*) FROM report_chain_record WHERE id=1")"
check_eq "[SET NULL] 删用户后 report_chain_record.marked_by 为 NULL" "1" \
    "$(mysql_run "$DB_NAME" "SELECT COUNT(*) FROM report_chain_record WHERE id=1 AND marked_by IS NULL")"

echo
echo "=========================================="
printf ' 检查项: %s    failures: %s\n' "$CHECKS" "$FAILURES"
echo "=========================================="

# 清理由 trap 负责（含失败路径），此处只决定退出码。
if [ "$FAILURES" -gt 0 ]; then
    exit 1
fi
exit 0
