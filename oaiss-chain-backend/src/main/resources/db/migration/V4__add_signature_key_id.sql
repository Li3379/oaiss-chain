-- =============================================================================
-- V4: carbon_report 增加 signature_key_id（AC-1 验签信任链）
--
-- 为什么是 V4：规格钉死 Flyway V4（.omc/specs/deep-interview-all-debts-closure.md）。
--   注意 db/archive-flyway/ 里已有一个 V4__enterprise_admission.sql，那是历史归档；
--   spring.flyway.locations 只指向 classpath:db/migration，archive 是同级目录、
--   不参与扫描，所以两个 V4 可以共存。但**绝不能**把归档那个挪进 db/migration：
--   Flyway 会因版本 4 重复直接拒绝启动（FlywayBaselineContractTest 锁死 archive
--   不是 migration 的子目录）。
--
-- 为什么可空：回填前存量报告必须是 NULL；回填只补能被密码学证明的行，
--   证不出来的留 NULL。验签对 NULL 的语义是「退回遍历该用户全部历史公钥」，
--   所以 NULL 不是缺陷，是 fail-safe 的入口。
--
-- 为什么存 rsa_key_pair.id 而不是 key_version：key_version 只在用户内唯一。
--   实测 user 2 的 v1..v14 对应 id 1..8,10,11,13..16（id 9/12 分别被 user 3/user 7
--   占用），按 version 取钥必须同时带 userId；id 是全局主键，findById 一次命中。
--
-- 为什么没有 FK、没有索引：
--   1) rsa_key_pair 走 is_deleted 软删，但 V1 的 fk_rsa_user 是 ON DELETE CASCADE
--      ——用户被物理删除时钥会被级联删掉。加 FK 只会让「钥已不存在」从
--      「查询返回空 → 退回遍历」变成「插入/更新直接失败」，而验签侧本来就必须
--      处理「声明的钥查不到」（见 DigitalSignatureService.verifyAgainstKeyHistory）。
--   2) 查询模式是「按报告 id 读出该列」，不是「按 key id 反查报告」，
--      加索引只增写放大。
--
-- 为什么**不**顺手把验签结论落库：CarbonReport.signatureValid 是 @Transient。
--   把结论持久化会让它随载荷规则演进而永久腐坏（一次 D-19 规则变更即全库错），
--   而且会让 jpa 列数、carbon_report 列数两条门禁同时漂移。结论只按需计算。
--
-- 幂等：MySQL 8 不支持 ALTER TABLE ... ADD COLUMN IF NOT EXISTS（那是 MariaDB 语法），
--   所以用 information_schema 判存 + 动态 SQL。Flyway 自身保证执行一次，这段是
--   第二道保险：被手工执行过两次、或在已手工加列的环境上补历史，都不会报
--   1060 Duplicate column。它只保证「不存在则加」，不负责纠正已存在的错误类型
--   ——类型由 FlywayV3MigrationOnCleanDatabaseTest 的列断言与 jpa-schema-verify 兜住。
--
-- 本文件不含 DELIMITER、不建存储过程，语句之间只有分号：这样
--   FlywayV3MigrationOnCleanDatabaseTest#v4ScriptCanRunTwice 才能按分号切分后
--   在同一个 Connection 上逐条重放（SET @ddl / PREPARE / EXECUTE 必须是同一会话，
--   否则 @ddl 为 NULL，PREPARE 会报空语句）。
-- =============================================================================

SET @ddl := (
    SELECT IF(COUNT(*) = 0,
              'ALTER TABLE `carbon_report` ADD COLUMN `signature_key_id` BIGINT NULL COMMENT ''签名所依据的 rsa_key_pair.id，NULL=未回填或未命中''',
              'DO 0')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'carbon_report'
      AND COLUMN_NAME = 'signature_key_id'
);

PREPARE v4_add_signature_key_id FROM @ddl;
EXECUTE v4_add_signature_key_id;
DEALLOCATE PREPARE v4_add_signature_key_id;
