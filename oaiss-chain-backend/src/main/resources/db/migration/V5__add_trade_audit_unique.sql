-- =============================================================================
-- V5: trade_audit 增加 (trade_id, audit_status) 唯一键（A4）
--
-- ── 为什么需要这道库层闸门 ──────────────────────────────────────────────────
--   工单是结算的凭据：每张待审工单被「通过」都会走一次完整的 DVP 结算。
--   同一笔交易产生两张待审工单 ⇒ 两次通过 ⇒ 两次扣款/划转，钱凭空多出来。
--   业务层的状态机（confirmTrade 只允许 PENDING 确认）能挡住常规重复点击，
--   但漏判一处就重现；唯一索引是库层最后一道闸，不依赖任何应用代码路径。
--
-- ── 为什么唯一键是 (trade_id, audit_status) 而不是 trade_id 单列 ────────────
--   一笔交易在生命周期里本来就会有多条工单：1 条 PENDING + 1 条裁决行
--   （通过或驳回）。单列唯一键会把「裁决过」也算成冲突，正常流程立刻失败。
--   实测现网 14 行工单里，trade 19/20/23/24/25/26 各有 2 行（待审 + 裁决），
--   按 (trade_id, audit_status) 分组则全部为 1 —— 这正是要锁住的不变量：
--   「同一笔交易在同一审核态下至多一条工单」。
--
-- ── 为什么唯一键包含 is_deleted ─────────────────────────────────────────────
--   软删除后键值随 is_deleted 0→1 变化，位置自然释放，历史行不必物理删除。
--   与 V27 的 uk_report_period 同一手法（那里的注释写得更细）。
--
-- ── 幂等写法（与 V4 / V24 / V27 一致）─────────────────────────────────────
--   若目标环境已手工加过同名唯一键，直接 ALTER 会报 Duplicate key name，
--   Flyway 失败、应用起不来。故先查 information_schema 判存，再 PREPARE/EXECUTE。
--   这也是本仓库 2026-11-28 之后新迁移的统一写法（见 V4__add_signature_key_id.sql）。
--
-- ── 为什么不删 idx_trade_audit_trade ───────────────────────────────────────
--   新唯一键的最左列是 trade_id，按最左前缀原则已覆盖该索引的全部检索能力。
--   但 `scripts/db/verify-db-baseline.sh:566` 把 idx_trade_audit_trade 作为
--   「FK20 的显式命名索引」逐名断言在场（T-17-19：外键列索引必须显式建，
--   不得依赖 MySQL 自动生成的 <table>_ibfk_N）。保留它既满足该断言，
--   也让外键 fk_ta_trade 的列索引来源保持显式可读；代价是一次写放大，
--   对这张低频写入的审核表不构成问题。
-- =============================================================================

-- 幂等保护：同名唯一键已存在则跳过
SET @uk_trade_audit_exists = (SELECT COUNT(*) FROM information_schema.STATISTICS
                              WHERE TABLE_SCHEMA = DATABASE()
                                AND TABLE_NAME = 'trade_audit'
                                AND INDEX_NAME = 'uk_trade_audit_trade_status');
SET @uk_trade_audit_ddl = IF(@uk_trade_audit_exists > 0,
    'SELECT 1',
    'ALTER TABLE `trade_audit` ADD UNIQUE KEY `uk_trade_audit_trade_status`
         (`trade_id`, `audit_status`, `is_deleted`)');
PREPARE uk_trade_audit_stmt FROM @uk_trade_audit_ddl;
EXECUTE uk_trade_audit_stmt;
DEALLOCATE PREPARE uk_trade_audit_stmt;
