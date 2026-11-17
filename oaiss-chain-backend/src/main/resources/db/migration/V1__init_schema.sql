-- =============================================
-- 双碳链动系统数据库基线（唯一基线）
-- OAISS Chain Database Baseline
--
-- 本文件是**唯一基线**：从空库一条建到 30 张业务表。
-- 不含 ALTER、不含 DROP、不依赖任何其它迁移文件；
-- 不含任何存在性守卫子句 —— 重复执行必须报 Table already exists，
-- 否则「重建漏了一步」将永远不报错。
--
-- 后续任何结构变更追加 V3+，禁止回头改本文件。
-- 历史迁移见兄弟目录 db/archive-flyway/（不在 Flyway locations 内，零执行）。
--
-- ── 变更须知（修改本文件前必读）────────────────────────────────────────────
--   * 业务表数 = 30
--   * 物理外键 = 25，删除策略分组 CASCADE 16 / RESTRICT 5 / SET NULL 4
--     三条策略各有一条可执行 DELETE 断言，见 scripts/db/assert-fk-behavior.sh
--   * operation_log.user_id **刻意不加外键**：该列在实体侧是 nullable=false，
--     而 ON DELETE SET NULL 要求列可空；MySQL 8.0 在建表阶段直接拒绝
--     （ERROR 1830: Column 'user_id' cannot be NOT NULL: needed in a foreign key
--     constraint ... SET NULL）。需求「日志不得阻止删用户」由「无外键」达成。
--     SET NULL 策略的可执行断言由第 25 条 report_chain_record.marked_by 承担。
--   * 冗余索引权威计数 = 19（13 前缀覆盖 + 2 列完全相同 + 4 零查询入口）。
--     另有 2 条同属前缀冗余但不计入 19（credit_score 与 notification 各一条），
--     实际清理 21 条，同样一条都不建。
--   * 每个被删索引的前缀覆盖者必须在同一份文件里显式存在；
--     25 个外键列每一条都有**显式命名**的索引（不得依赖 MySQL 自动生成的
--     `<table>_ibfk_N`）。
--   * 不建任何已废弃的认证机构表、一次性备份表或历史遗留死表。
-- =============================================

SET NAMES utf8mb4;

-- ============================================================================
-- 第 1 批：字典表（无外键，7 张）
-- ============================================================================

-- 1. 用户表（删除 last_login_time：全仓零写入；保留 last_login_ip：有写入）
CREATE TABLE `user` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT,
    `created_at`    DATETIME     NOT NULL,
    `updated_at`    DATETIME     NOT NULL,
    `is_deleted`    TINYINT(1)   NOT NULL DEFAULT 0,
    `username`      VARCHAR(50)  NOT NULL,
    `password`      VARCHAR(255) NOT NULL,
    `phone`         VARCHAR(20)  NULL,
    `email`         VARCHAR(100) NULL,
    `real_name`     VARCHAR(50)  NULL,
    `user_type`     INT          NOT NULL,
    `status`        INT          NOT NULL DEFAULT 1,
    `allowed_ips`   TEXT         NULL,
    `last_login_ip` VARCHAR(50)  NULL,
    `avatar`        VARCHAR(500) NULL,
    `company`       VARCHAR(200) NULL,
    `address`       VARCHAR(500) NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_username` (`username`),
    UNIQUE KEY `uk_user_phone` (`phone`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 2. 用户类型表（AdminController 与权限体系的活数据源，不可删）
CREATE TABLE `user_type_list` (
    `id`           BIGINT       NOT NULL AUTO_INCREMENT,
    `created_at`   DATETIME     NOT NULL,
    `updated_at`   DATETIME     NOT NULL,
    `is_deleted`   TINYINT(1)   NOT NULL DEFAULT 0,
    `type_code`    VARCHAR(50)  NOT NULL,
    `type_name`    VARCHAR(50)  NOT NULL,
    `description`  VARCHAR(200) NULL,
    `default_role` VARCHAR(50)  NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_type_list_type_code` (`type_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 3. 账户权限定义表（AdminController 权限清单的活数据源，不可删）
CREATE TABLE `account_permission_list` (
    `id`              BIGINT       NOT NULL AUTO_INCREMENT,
    `created_at`      DATETIME     NOT NULL,
    `updated_at`      DATETIME     NOT NULL,
    `is_deleted`      TINYINT(1)   NOT NULL DEFAULT 0,
    `permission_name` VARCHAR(100) NOT NULL,
    `permission_code` VARCHAR(100) NOT NULL,
    `description`     VARCHAR(500) NULL,
    `module`          VARCHAR(50)  NULL,
    `sort_order`      INT          NULL DEFAULT 0,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_account_permission_list_permission_code` (`permission_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 4. API 权限表（PermissionAspect:121-125 方法级鉴权实时查库）
--    删除 is_allowed：全仓零读取，PermissionAspect 只读 user_type/api_path/http_method。
--    注意：V2__seed_data.sql 的 INSERT 列清单必须同步（由 17-03 处理）。
CREATE TABLE `entry_permission` (
    `id`          BIGINT       NOT NULL AUTO_INCREMENT,
    `created_at`  DATETIME     NOT NULL,
    `updated_at`  DATETIME     NOT NULL,
    `is_deleted`  TINYINT(1)   NOT NULL DEFAULT 0,
    `user_type`   INT          NOT NULL,
    `api_path`    VARCHAR(255) NOT NULL,
    `http_method` VARCHAR(10)  NOT NULL,
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 5. 审核员表
CREATE TABLE `reviewer` (
    `id`                    BIGINT       NOT NULL AUTO_INCREMENT,
    `created_at`            DATETIME     NOT NULL,
    `updated_at`            DATETIME     NOT NULL,
    `is_deleted`            TINYINT(1)   NOT NULL DEFAULT 0,
    `user_id`               BIGINT       NOT NULL,
    `qualification_no`      VARCHAR(50)  NOT NULL,
    `level`                 INT          NOT NULL DEFAULT 1,
    `organization`          VARCHAR(200) NULL,
    `reviewable_industries` TEXT         NULL,
    `completed_reviews`     INT          NOT NULL DEFAULT 0,
    `status`                INT          NOT NULL DEFAULT 1,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_reviewer_user_id` (`user_id`),
    UNIQUE KEY `uk_reviewer_qualification_no` (`qualification_no`),
    -- ===== 外键 1/25 =====
    CONSTRAINT `fk_reviewer_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 6. 第三方机构表
CREATE TABLE `third_party_org` (
    `id`                BIGINT       NOT NULL AUTO_INCREMENT,
    `created_at`        DATETIME     NOT NULL,
    `updated_at`        DATETIME     NOT NULL,
    `is_deleted`        TINYINT(1)   NOT NULL DEFAULT 0,
    `user_id`           BIGINT       NOT NULL,
    `org_name`          VARCHAR(200) NOT NULL,
    `org_code`          VARCHAR(50)  NOT NULL,
    `org_type`          INT          NOT NULL,
    `supervision_scope` TEXT         NULL,
    `contact_person`    VARCHAR(50)  NULL,
    `contact_phone`     VARCHAR(20)  NULL,
    `address`           VARCHAR(500) NULL,
    `access_level`      INT          NOT NULL DEFAULT 1,
    `status`            INT          NOT NULL DEFAULT 1,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_third_party_org_user_id` (`user_id`),
    UNIQUE KEY `uk_third_party_org_org_code` (`org_code`),
    -- ===== 外键 2/25 =====
    CONSTRAINT `fk_tpo_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 7. 行业基准值表（V25 定义 bake；不建任何已废弃的认证机构表）
CREATE TABLE `industry_benchmark` (
    `id`              BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`      DATETIME      NOT NULL,
    `updated_at`      DATETIME      NOT NULL,
    `is_deleted`      TINYINT(1)    NOT NULL DEFAULT 0,
    `industry_code`   VARCHAR(32)   NOT NULL COMMENT '行业代码，本轮固定 POWER',
    `unit_type`       VARCHAR(32)   NOT NULL DEFAULT 'NA' COMMENT '机组类别 I/II/III/IV；非发电行业为 NA',
    `benchmark_year`  INT           NOT NULL COMMENT '基准年度',
    `benchmark_kind`  VARCHAR(32)   NOT NULL COMMENT '类别：GENERATION_BENCHMARK',
    `benchmark_value` DECIMAL(15,6) NOT NULL COMMENT '基准值',
    `benchmark_unit`  VARCHAR(20)   NOT NULL COMMENT '单位：tCO2/MWh',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_benchmark` (`industry_code`, `unit_type`, `benchmark_year`, `benchmark_kind`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='行业碳排放基准值';

-- ============================================================================
-- 第 2 批：一级业务主体（依赖第 1 批，5 张）
-- ============================================================================

-- 8. 企业表
--    删除 carbon_quota/carbon_used/carbon_tradable/carbon_frozen 四列 —— 余额唯一继承者
--    是 quota_account；新增 region_code（电网排放因子区域代码）与 enterprise_category。
--    region_code 必须可空：存量企业无此值，回填在 Phase 18。
CREATE TABLE `enterprise` (
    `id`                  BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`          DATETIME      NOT NULL,
    `updated_at`          DATETIME      NOT NULL,
    `is_deleted`          TINYINT(1)    NOT NULL DEFAULT 0,
    `user_id`             BIGINT        NOT NULL,
    `enterprise_name`     VARCHAR(200)  NOT NULL,
    `credit_code`         VARCHAR(18)   NOT NULL,
    `address`             VARCHAR(500)  NULL,
    `contact_person`      VARCHAR(50)   NULL,
    `contact_phone`       VARCHAR(20)   NULL,
    `industry`            VARCHAR(100)  NULL,
    `scale`               VARCHAR(50)   NULL,
    `license_url`         VARCHAR(500)  NULL,
    `cert_status`         INT           NOT NULL DEFAULT 0,
    `version`             BIGINT        NOT NULL DEFAULT 0 COMMENT '乐观锁（V5 终态）',
    `region_code`         VARCHAR(16)   NULL COMMENT '电网排放因子区域代码（GB/T 2260 省级区划）',
    `enterprise_category` VARCHAR(32)   NULL COMMENT '企业类别：POWER_GEN-发电 / POWER_GRID-电网',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_enterprise_user_id` (`user_id`),
    UNIQUE KEY `uk_enterprise_credit_code` (`credit_code`),
    -- ===== 外键 3/25 =====
    CONSTRAINT `fk_enterprise_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 9. 碳币账户表（含 V5 version / V12 frozen_balance / V28 total_issued 终态）
CREATE TABLE `carbon_coin_account` (
    `id`              BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`      DATETIME      NOT NULL,
    `updated_at`      DATETIME      NOT NULL,
    `is_deleted`      TINYINT(1)    NOT NULL DEFAULT 0,
    `user_id`         BIGINT        NOT NULL,
    `balance`         DECIMAL(15,2) NOT NULL DEFAULT 0,
    `total_recharged` DECIMAL(15,2) NULL DEFAULT 0,
    `total_spent`     DECIMAL(15,2) NULL DEFAULT 0,
    `status`          INT           NOT NULL DEFAULT 1,
    `version`         BIGINT        NOT NULL DEFAULT 0 COMMENT '乐观锁（V5）',
    `frozen_balance`  DECIMAL(15,2) NOT NULL DEFAULT 0 COMMENT '冻结碳币金额（买单挂单中，V12）',
    `total_issued`    DECIMAL(15,2) NOT NULL DEFAULT 0 COMMENT '历史累计发放量（回收不减少，V28）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_carbon_coin_account_user_id` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 10. RSA 密钥对表（含 V7 encrypted）
CREATE TABLE `rsa_key_pair` (
    `id`          BIGINT       NOT NULL AUTO_INCREMENT,
    `created_at`  DATETIME     NOT NULL,
    `updated_at`  DATETIME     NOT NULL,
    `is_deleted`  TINYINT(1)   NOT NULL DEFAULT 0,
    `user_id`     BIGINT       NOT NULL,
    `public_key`  TEXT         NOT NULL,
    `private_key` TEXT         NOT NULL,
    `key_status`  INT          NOT NULL DEFAULT 1,
    `expires_at`  DATETIME     NULL,
    `key_version` INT          NULL DEFAULT 1,
    `key_usage`   INT          NOT NULL DEFAULT 3,
    `remark`      VARCHAR(500) NULL,
    `encrypted`   TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '私钥是否为 AES-256-GCM 加密（V7）',
    PRIMARY KEY (`id`),
    -- 外键 4 的列索引：必须显式建。该表 user_id 上没有唯一键，
    -- 不显式建就会退化为 MySQL 自动生成的 ibfk 索引（不可参与逐名断言）。
    INDEX `idx_rsa_key_pair_user_id` (`user_id`),
    -- ===== 外键 4/25 =====
    CONSTRAINT `fk_rsa_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 11. 企业资格档案表（原 enterprise_admission 改名，D-17-06）
--     **删除规则为 CASCADE，不是历史 V4 的 RESTRICT。**
--     理由：改名后语义从「可独立存续的准入记录」变成「企业的资格档案」，属强归属级；
--     企业不存在时资格记录没有主体可归属。且 RESTRICT 语义已由权威清单第 17 条
--     carbon_report.enterprise_id 承担（企业仍有报告时删企业被拒）。若此处也用
--     RESTRICT，分组会变成 CASCADE 15 / RESTRICT 6，与本基线的 16/5/4 冲突，
--     且一条归档的资格记录会永久阻止清理测试企业。
CREATE TABLE `enterprise_qualification` (
    `id`             BIGINT       NOT NULL AUTO_INCREMENT,
    `created_at`     DATETIME     NOT NULL,
    `updated_at`     DATETIME     NOT NULL,
    `is_deleted`     TINYINT(1)   NOT NULL DEFAULT 0,
    `enterprise_id`  BIGINT       NOT NULL,
    `certificate_no` VARCHAR(50)  NOT NULL,
    `issued_date`    DATE         NULL,
    `expiry_date`    DATE         NULL,
    `status`         INT          NOT NULL DEFAULT 1,
    `revoked_at`     DATETIME     NULL COMMENT '吊销时间（V19）',
    `revoke_reason`  VARCHAR(200) NULL COMMENT '吊销原因（V19）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_enterprise_qualification_certificate_no` (`certificate_no`),
    -- 外键 5 的列索引：必须显式建
    INDEX `idx_enterprise_qualification_enterprise_id` (`enterprise_id`),
    -- ===== 外键 5/25 =====
    CONSTRAINT `fk_eq_enterprise` FOREIGN KEY (`enterprise_id`) REFERENCES `enterprise` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 12. 审核员资质表（含 V4 唯一键与 V19 吊销留痕）
CREATE TABLE `reviewer_qualification` (
    `id`                 BIGINT       NOT NULL AUTO_INCREMENT,
    `created_at`         DATETIME     NOT NULL,
    `updated_at`         DATETIME     NOT NULL,
    `is_deleted`         TINYINT(1)   NOT NULL DEFAULT 0,
    `reviewer_id`        BIGINT       NOT NULL,
    `qualification_type` VARCHAR(100) NOT NULL,
    `certificate_no`     VARCHAR(50)  NOT NULL,
    `issuing_authority`  VARCHAR(200) NULL,
    `issued_date`        DATE         NULL,
    `expiry_date`        DATE         NULL,
    `status`             INT          NOT NULL DEFAULT 1,
    `revoked_at`         DATETIME     NULL COMMENT '吊销时间（V19）',
    `revoke_reason`      VARCHAR(200) NULL COMMENT '吊销原因（V19）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_reviewer_qualification_certificate_no` (`certificate_no`),
    -- 外键 6 的列索引：必须显式建（服务 4 个 findByReviewerId*）
    INDEX `idx_reviewer_qualification_reviewer_id` (`reviewer_id`),
    -- ===== 外键 6/25 =====
    CONSTRAINT `fk_rq_reviewer` FOREIGN KEY (`reviewer_id`) REFERENCES `reviewer` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ============================================================================
-- 第 3 批：核心业务（依赖第 2 批，11 张）
-- ============================================================================

-- 13. 碳报告表 —— 终态恰为 38 列（D-17-04：全部保留，不瘦身）
--     24 列原始 + V20 四列 + V25 九列 + V29 一列 = 38。
--     索引恰为 10 条，见下方逐条枚举；A 组第 6/7 条（enterprise_id / reviewer_id
--     单列索引）由前缀覆盖者替代，故不建。
CREATE TABLE `carbon_report` (
    `id`                     BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`             DATETIME      NOT NULL,
    `updated_at`             DATETIME      NOT NULL,
    `is_deleted`             TINYINT(1)    NOT NULL DEFAULT 0,
    `report_no`              VARCHAR(50)   NOT NULL,
    `enterprise_id`          BIGINT        NOT NULL,
    `submitter_id`           BIGINT        NOT NULL,
    `accounting_period`      VARCHAR(20)   NOT NULL,
    `title`                  VARCHAR(200)  NOT NULL,
    `report_type`            INT           NOT NULL,
    `emission_data`          TEXT          NOT NULL,
    `total_emission`         DECIMAL(15,4) NULL,
    `scope1_emission`        DECIMAL(15,4) NULL,
    `scope2_emission`        DECIMAL(15,4) NULL,
    `scope3_emission`        DECIMAL(15,4) NULL,
    `calculation_method`     VARCHAR(100)  NULL,
    `status`                 INT           NOT NULL DEFAULT 0,
    `reviewer_id`            BIGINT        NULL,
    `review_comment`         TEXT          NULL,
    `reviewed_at`            DATETIME      NULL,
    `signature_data`         TEXT          NULL,
    `blockchain_tx_hash`     VARCHAR(255)  NULL,
    `on_chain_at`            DATETIME      NULL,
    `attachments`            TEXT          NULL,
    `chain_mark`             VARCHAR(32)   NULL COMMENT '链上存证标记：NULL-正常 HISTORICAL_MOCK-历史Mock假哈希（V20）',
    `chain_mark_reason`      VARCHAR(200)  NULL COMMENT '标记原因（V20）',
    `chain_marked_at`        DATETIME      NULL COMMENT '标记时间（V20）',
    `chain_marked_by`        BIGINT        NULL COMMENT '标记操作人用户ID（V20）',
    `output_quantity`        DECIMAL(15,4) NULL COMMENT '产量（发电量，MWh，V25）',
    `output_unit`            VARCHAR(20)   NULL COMMENT '产量单位，本轮固定 MWh（V25）',
    `unit_type`              VARCHAR(32)   NULL COMMENT '机组类别 I/II/III/IV（V25）',
    `period_year`            INT           NULL COMMENT '核算年份；软删时置 NULL 以释放唯一键位（V25）',
    `period_quarter`         INT           NULL COMMENT '核算季度 1-4；年度报告为 NULL（V25）',
    `quota_allocated_amount` DECIMAL(15,4) NULL COMMENT '已发放配额量（V25）',
    `quota_used_snapshot`    DECIMAL(15,4) NULL COMMENT '发放时的 carbon_used 快照（V25）',
    `allocation_state`       VARCHAR(16)   NULL COMMENT 'NONE/ALLOCATED/REVOKED/PENDING_RETRY/REVOKE_FAILED（V25）',
    `allocation_seq`         INT           NULL COMMENT '配额发放序号，从1开始（V25）',
    `shortfall_offset`       DECIMAL(15,4) NOT NULL DEFAULT 0 COMMENT '已用碳信用抵扣的超排缺口（V29）',
    PRIMARY KEY (`id`),
    -- 1) 报告编号唯一
    UNIQUE KEY `uk_carbon_report_report_no` (`report_no`),
    -- 2) 同企业同核算周期唯一（V27 终态，是唯一键而非普通索引）
    UNIQUE KEY `uk_report_period` (`enterprise_id`, `period_year`, `period_quarter`, `is_deleted`),
    -- 3) A 组第 6 条的覆盖者
    INDEX `idx_cr_enterprise_deleted` (`enterprise_id`, `is_deleted`),
    -- 4) 现库手工索引，服务 findByEnterpriseIdAndStatusAndDeletedFalse
    INDEX `idx_cr_enterprise_status_deleted` (`enterprise_id`, `status`, `is_deleted`),
    -- 5) A 组第 7 条的覆盖者
    INDEX `idx_cr_reviewer_deleted` (`reviewer_id`, `is_deleted`),
    -- 6) 设计稿原缺，本轮补齐：findByStatusAndDeletedFalse
    INDEX `idx_cr_status_deleted` (`status`, `is_deleted`),
    -- 7) 设计稿原缺，本轮补齐：findByReviewerIdAndStatusInAndDeletedFalse
    INDEX `idx_cr_reviewer_status_deleted` (`reviewer_id`, `status`, `is_deleted`),
    -- 8) REQ-D1-05 / R-17-01：现有迁移里从未存在过，必须在本轮建立。
    --    findByBlockchainTxHashIsNotNullAndDeletedFalse 与
    --    findByBlockchainTxHashLikeAndDeletedFalse（前缀 LIKE）都靠它。
    INDEX `idx_cr_blockchain_tx_hash` (`blockchain_tx_hash`),
    -- 9) V20 索引，保留
    INDEX `idx_carbon_report_chain_mark` (`chain_mark`),
    -- 10) 现库既有、无覆盖者、非外键列，保留
    INDEX `idx_carbon_report_submitter_id` (`submitter_id`),
    -- ===== 外键 7/25 =====
    CONSTRAINT `fk_cr_enterprise` FOREIGN KEY (`enterprise_id`) REFERENCES `enterprise` (`id`) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 14. 碳中和项目表
--     索引恰为 5 条。不建三个单列索引：owner_id / verifier_id（A 组第 4/5 条，
--     前缀覆盖者已建）、reviewer_id（C 组第 19 条，CarbonNeutralProjectRepository
--     无 reviewer 查询）。
CREATE TABLE `carbon_neutral_project` (
    `id`                   BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`           DATETIME      NOT NULL,
    `updated_at`           DATETIME      NOT NULL,
    `is_deleted`           TINYINT(1)    NOT NULL DEFAULT 0,
    `project_no`           VARCHAR(50)   NOT NULL,
    `project_name`         VARCHAR(200)  NOT NULL,
    `project_type`         INT           NOT NULL,
    `owner_id`             BIGINT        NOT NULL,
    `description`          VARCHAR(2000) NULL,
    `location`             VARCHAR(200)  NULL,
    `expected_reduction`   DECIMAL(15,4) NULL,
    `actual_reduction`     DECIMAL(15,4) NULL,
    `investment_amount`    DECIMAL(15,2) NULL,
    `start_date`           DATE          NULL,
    `end_date`             DATE          NULL,
    `status`               INT           NOT NULL DEFAULT 0,
    `cert_status`          INT           NOT NULL DEFAULT 0,
    `cert_org`             VARCHAR(200)  NULL,
    `cert_date`            DATE          NULL,
    `cert_no`              VARCHAR(100)  NULL,
    `methodology`          VARCHAR(200)  NULL,
    `accounting_period`    INT           NULL,
    `issued_credits`       DECIMAL(15,4) NULL DEFAULT 0,
    `used_credits`         DECIMAL(15,4) NULL DEFAULT 0,
    `application_data`     TEXT          NULL,
    `verification_report`  TEXT          NULL,
    `attachments`          TEXT          NULL,
    `review_comment`       VARCHAR(1000) NULL,
    `reviewer_id`          BIGINT        NULL,
    `reviewed_at`          DATETIME      NULL,
    `monitoring_data`      TEXT          NULL,
    `last_monitoring_date` DATE          NULL,
    `verifier_id`          BIGINT        NULL,
    `verification_status`  INT           NULL DEFAULT 0,
    PRIMARY KEY (`id`),
    -- ROADMAP scope note 点名要 bake 进 V1（V30 加的）
    UNIQUE KEY `uk_cnp_cert_no` (`cert_no`),
    UNIQUE KEY `uk_carbon_neutral_project_project_no` (`project_no`),
    -- A 组第 4 条的覆盖者
    INDEX `idx_cnp_owner_deleted` (`owner_id`, `is_deleted`),
    -- 服务 findByVerificationStatusAndDeletedFalse
    INDEX `idx_cnp_status_deleted` (`status`, `is_deleted`),
    -- A 组第 5 条的覆盖者
    INDEX `idx_cnp_verifier_deleted` (`verifier_id`, `is_deleted`),
    -- ===== 外键 8/25 =====
    CONSTRAINT `fk_cnp_owner` FOREIGN KEY (`owner_id`) REFERENCES `enterprise` (`id`) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 15. 配额账户表（REQ-D3-03，enterprise 四个余额列的唯一继承者）
--     列名 total/used/tradable/frozen 必须与 Phase 18 的实体字段对齐。
CREATE TABLE `quota_account` (
    `id`            BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`    DATETIME      NOT NULL,
    `updated_at`    DATETIME      NOT NULL,
    `is_deleted`    TINYINT(1)    NOT NULL DEFAULT 0,
    `enterprise_id` BIGINT        NOT NULL,
    `total`         DECIMAL(15,4) NOT NULL DEFAULT 0 COMMENT '累计发放',
    `used`          DECIMAL(15,4) NOT NULL DEFAULT 0 COMMENT '已履约使用',
    `tradable`      DECIMAL(15,4) NOT NULL DEFAULT 0 COMMENT '可交易',
    `frozen`        DECIMAL(15,4) NOT NULL DEFAULT 0 COMMENT '冻结中',
    `version`       BIGINT        NOT NULL DEFAULT 0 COMMENT '乐观锁',
    PRIMARY KEY (`id`),
    -- 唯一键即外键 9 的列索引
    UNIQUE KEY `uk_enterprise` (`enterprise_id`),
    -- ===== 外键 9/25 =====
    CONSTRAINT `fk_qa_enterprise` FOREIGN KEY (`enterprise_id`) REFERENCES `enterprise` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 16. 信誉评分表
--     uk_credit_score_enterprise_id 是**业务约束**（一企业一分），不是索引冗余：
--     它本身就是 enterprise_id 上的索引，满足外键 10 的列索引要求。
--     不建 idx_cs_enterprise_deleted —— 被该唯一键前缀覆盖（见文件头「实际清理 21 条」）。
CREATE TABLE `credit_score` (
    `id`                BIGINT      NOT NULL AUTO_INCREMENT,
    `created_at`        DATETIME    NOT NULL,
    `updated_at`        DATETIME    NOT NULL,
    `is_deleted`        TINYINT(1)  NOT NULL DEFAULT 0,
    `enterprise_id`     BIGINT      NOT NULL,
    `score`             INT         NOT NULL DEFAULT 100,
    `level`             VARCHAR(20) NULL DEFAULT 'EXCELLENT',
    `trade_restricted`  TINYINT(1)  NOT NULL DEFAULT 0,
    `account_frozen`    TINYINT(1)  NOT NULL DEFAULT 0,
    `last_evaluated_at` DATETIME    NULL,
    `delisted`          TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '下市处罚（V24，与信誉阈值自动启停解耦）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_credit_score_enterprise_id` (`enterprise_id`),
    INDEX `idx_cs_level_deleted` (`level`, `is_deleted`),
    -- ===== 外键 10/25 =====
    CONSTRAINT `fk_cs_enterprise` FOREIGN KEY (`enterprise_id`) REFERENCES `enterprise` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 17. 信誉事件表
--     idx_credit_event_enterprise_event 是 A 组第 8 条的**覆盖者**，必须显式建：
--     不建则 enterprise_id 既无单列索引也无复合前缀，REQ-D1-03 直接失守。
--     idx_ce_user_del 是 A 组第 9 条的覆盖者。
CREATE TABLE `credit_event` (
    `id`                BIGINT   NOT NULL AUTO_INCREMENT,
    `created_at`        DATETIME NOT NULL,
    `updated_at`        DATETIME NOT NULL,
    `is_deleted`        TINYINT(1) NOT NULL DEFAULT 0,
    `enterprise_id`     BIGINT   NOT NULL,
    `event_type`        INT      NOT NULL,
    `event_description` TEXT     NULL,
    `points_changed`    INT      NOT NULL,
    `score_before`      INT      NOT NULL,
    `score_after`       INT      NOT NULL,
    `related_report_id` BIGINT   NULL,
    `related_trade_id`  BIGINT   NULL,
    `triggered_by`      BIGINT   NULL,
    `triggered_at`      DATETIME NOT NULL,
    PRIMARY KEY (`id`),
    INDEX `idx_credit_event_enterprise_event` (`enterprise_id`, `event_type`),
    INDEX `idx_ce_user_del` (`triggered_by`, `is_deleted`),
    INDEX `idx_credit_event_related_report_id` (`related_report_id`),
    INDEX `idx_credit_event_related_trade_id` (`related_trade_id`),
    -- ===== 外键 11/25 =====
    CONSTRAINT `fk_ce_enterprise` FOREIGN KEY (`enterprise_id`) REFERENCES `enterprise` (`id`) ON DELETE CASCADE,
    -- ===== 外键 12/25 =====
    CONSTRAINT `fk_ce_report` FOREIGN KEY (`related_report_id`) REFERENCES `carbon_report` (`id`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 18. 排放评级表（含 V15 source_report_count）
--     外键 13 的列索引必须显式建（服务 3 个 findByEnterpriseId*）。
--     不建 idx_emission_rating_rated_by（C 组第 17 条：只有 setter，无 finder）。
CREATE TABLE `emission_rating` (
    `id`                  BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`          DATETIME      NOT NULL,
    `updated_at`          DATETIME      NOT NULL,
    `is_deleted`          TINYINT(1)    NOT NULL DEFAULT 0,
    `enterprise_id`       BIGINT        NOT NULL,
    `rating_year`         VARCHAR(4)    NOT NULL,
    `total_emission`      DECIMAL(15,4) NOT NULL,
    `emission_intensity`  DECIMAL(15,4) NULL,
    `rating_level`        VARCHAR(1)    NOT NULL,
    `rating_score`        INT           NOT NULL,
    `source_report_count` INT           NULL COMMENT '本次评级汇总所依据的权威报告份数（NULL=旧数据，来源未知，V15）',
    `percentile_rank`     INT           NULL,
    `reduction_ratio`     DECIMAL(5,2)  NULL,
    `rated_by`            BIGINT        NULL,
    `remark`              VARCHAR(1000) NULL,
    PRIMARY KEY (`id`),
    INDEX `idx_emission_rating_enterprise_id` (`enterprise_id`),
    -- ===== 外键 13/25 =====
    CONSTRAINT `fk_er_enterprise` FOREIGN KEY (`enterprise_id`) REFERENCES `enterprise` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 19. 监管线索表（V18 定义，V21 把 deleted 改名为 is_deleted）
CREATE TABLE `regulatory_finding` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT,
    `created_at`    DATETIME     NOT NULL,
    `updated_at`    DATETIME     NOT NULL,
    `is_deleted`    TINYINT(1)   NOT NULL DEFAULT 0,
    `enterprise_id` BIGINT       NOT NULL,
    `rule_code`     VARCHAR(32)  NOT NULL COMMENT 'REPEATED_REJECTION/QUOTA_OVERDRAFT/CREDIT_PLUNGE/WASH_TRADING_BLOCKED',
    `severity`      VARCHAR(16)  NOT NULL COMMENT 'LOW/MEDIUM/HIGH/CRITICAL',
    `evidence`      TEXT         NULL,
    `resolved`      TINYINT(1)   NOT NULL DEFAULT 0,
    `resolved_by`   BIGINT       NULL,
    `resolved_at`   DATETIME     NULL,
    `resolve_note`  VARCHAR(500) NULL,
    PRIMARY KEY (`id`),
    INDEX `idx_finding_enterprise` (`enterprise_id`, `resolved`),
    INDEX `idx_finding_unresolved` (`resolved`, `severity`, `created_at`),
    -- ===== 外键 14/25 =====
    CONSTRAINT `fk_rf_enterprise` FOREIGN KEY (`enterprise_id`) REFERENCES `enterprise` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 20. 碳配额变动流水表 —— 终态恰为 21 列（V16 建表 16 列 + V25 五列；V21 改名不改列数）
--     idx_quota_enterprise 复用 V16 的既有索引名，不另建 idx_quota_enterprise_created。
CREATE TABLE `quota_transaction` (
    `id`                BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`        DATETIME      NOT NULL,
    `updated_at`        DATETIME      NOT NULL,
    `is_deleted`        TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '软删除标记（V21 改名）',
    `tx_no`             VARCHAR(50)   NOT NULL,
    `enterprise_id`     BIGINT        NOT NULL,
    `change_type`       VARCHAR(20)   NOT NULL COMMENT 'FREEZE/UNFREEZE/TRANSFER/INCREASE/ROLLBACK',
    `amount`            DECIMAL(15,4) NOT NULL,
    `tradable_before`   DECIMAL(15,4) NOT NULL,
    `tradable_after`    DECIMAL(15,4) NOT NULL,
    `frozen_before`     DECIMAL(15,4) NOT NULL,
    `frozen_after`      DECIMAL(15,4) NOT NULL,
    `source`            VARCHAR(20)   NULL COMMENT 'AUCTION/P2P/AUDIT/MANUAL',
    `related_trade_id`  BIGINT        NULL,
    `operator_id`       BIGINT        NULL,
    `remark`            VARCHAR(255)  NULL,
    `related_report_id` BIGINT        NULL COMMENT '关联碳报告ID（配额发放/冲正，V25）',
    `used_before`       DECIMAL(15,4) NULL COMMENT '变动前 carbon_used（V25）',
    `used_after`        DECIMAL(15,4) NULL COMMENT '变动后 carbon_used（V25）',
    `allocation_key`    VARCHAR(64)   NULL COMMENT '发放幂等键 reportId#seq；冲正行留 NULL（V25）',
    `allocation_seq`    INT           NULL COMMENT '该报告的发放序号（V25）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_quota_tx_no` (`tx_no`),
    UNIQUE KEY `uk_quota_allocation` (`allocation_key`),
    INDEX `idx_quota_enterprise` (`enterprise_id`, `created_at`),
    INDEX `idx_quota_report` (`related_report_id`),
    INDEX `idx_quota_trade` (`related_trade_id`),
    INDEX `idx_quota_type` (`change_type`),
    -- ===== 外键 15/25 =====
    CONSTRAINT `fk_qt_enterprise` FOREIGN KEY (`enterprise_id`) REFERENCES `enterprise` (`id`) ON DELETE CASCADE,
    -- ===== 外键 16/25 =====
    CONSTRAINT `fk_qt_report` FOREIGN KEY (`related_report_id`) REFERENCES `carbon_report` (`id`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 21. 碳币交易记录表（tx_type 为 TINYINT —— V17 终态，不是 INT）
--     不建 idx_carbon_coin_transaction_user_id / idx_coin_report /
--     idx_carbon_coin_transaction_counterpart_id（A 组第 2/3 条 + C 组第 16 条）。
CREATE TABLE `carbon_coin_transaction` (
    `id`                BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`        DATETIME      NOT NULL,
    `updated_at`        DATETIME      NOT NULL,
    `is_deleted`        TINYINT(1)    NOT NULL DEFAULT 0,
    `tx_no`             VARCHAR(50)   NOT NULL,
    `user_id`           BIGINT        NOT NULL,
    `tx_type`           TINYINT       NOT NULL COMMENT '交易类型：1-充值 2-购买配额 3-出售配额 4-历史转账（已下线）',
    `amount`            DECIMAL(15,2) NOT NULL,
    `balance_before`    DECIMAL(15,2) NOT NULL,
    `balance_after`     DECIMAL(15,2) NOT NULL,
    `related_quota`     DECIMAL(15,4) NULL,
    `related_trade_id`  BIGINT        NULL,
    `counterpart_id`    BIGINT        NULL,
    `remark`            VARCHAR(500)  NULL,
    `related_report_id` BIGINT        NULL COMMENT '关联碳报告ID（发放/回收，V28）',
    `related_seq`       INT           NULL COMMENT '该报告的发放序号，从1开始；回收行为 NULL（V28）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_carbon_coin_transaction_tx_no` (`tx_no`),
    UNIQUE KEY `uk_coin_issue` (`related_report_id`, `related_seq`),
    INDEX `idx_cct_user_deleted` (`user_id`, `is_deleted`),
    INDEX `idx_cct_user_type_deleted` (`user_id`, `tx_type`, `is_deleted`),
    INDEX `idx_carbon_coin_transaction_related_trade_id` (`related_trade_id`),
    -- ===== 外键 17/25 =====
    CONSTRAINT `fk_cct_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 22. 站内通知表（按 V9 列清单，但索引逐条裁定）
--     索引恰为三条。**不建 idx_notif_type**（C 组第 18 条：NotificationRepository
--     无按类型查询；V9:17 的内联声明照抄就会创建一条被自己断言禁止的索引）。
--     也不建 idx_notif_user_read_del（被 idx_notif_user_read 的 (user_id,is_read) 前缀覆盖）。
CREATE TABLE `notification` (
    `id`                  BIGINT       NOT NULL AUTO_INCREMENT,
    `created_at`          DATETIME     NOT NULL,
    `updated_at`          DATETIME     NOT NULL,
    `is_deleted`          TINYINT(1)   NOT NULL DEFAULT 0,
    `user_id`             BIGINT       NOT NULL,
    `title`               VARCHAR(200) NOT NULL,
    `content`             TEXT         NULL,
    `notification_type`   VARCHAR(50)  NOT NULL COMMENT 'TRADE/CARBON/CERT/SYSTEM',
    `related_entity_id`   BIGINT       NULL COMMENT '关联业务ID（多态，不加外键）',
    `related_entity_type` VARCHAR(50)  NULL COMMENT '关联业务类型（多态）',
    `is_read`             TINYINT(1)   NOT NULL DEFAULT 0,
    PRIMARY KEY (`id`),
    INDEX `idx_notif_user_read` (`user_id`, `is_read`, `created_at`),
    INDEX `idx_notif_user_del` (`user_id`, `is_deleted`),
    INDEX `idx_notif_entity` (`related_entity_id`, `related_entity_type`),
    -- ===== 外键 18/25 =====
    CONSTRAINT `fk_notif_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 23. 操作日志表 —— 19 列（information_schema 实测；写成 17 会静默丢
--     execution_time 与 user_agent，且 V1 阶段不报错，要等 Phase 18 的
--     ddl-auto: validate 才炸）。
--     user_id **刻意不加外键**：见文件头「变更须知」。三条索引必须保留 ——
--     它们服务 OperationLogRepository 的六个方法，且 user_id 无外键自动索引兜底。
CREATE TABLE `operation_log` (
    `id`              BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`      DATETIME      NOT NULL,
    `updated_at`      DATETIME      NOT NULL,
    `is_deleted`      TINYINT(1)    NOT NULL DEFAULT 0,
    `user_id`         BIGINT        NOT NULL COMMENT '刻意不加外键：实体 nullable=false 与 ON DELETE SET NULL 不可同时成立（MySQL ERROR 1830）',
    `username`        VARCHAR(50)   NULL,
    `user_type`       INT           NOT NULL,
    `module`          VARCHAR(50)   NOT NULL,
    `action`          VARCHAR(50)   NOT NULL,
    `description`     VARCHAR(500)  NULL,
    `http_method`     VARCHAR(10)   NULL,
    `request_url`     VARCHAR(255)  NULL,
    `request_ip`      VARCHAR(50)   NULL,
    `request_params`  TEXT          NULL,
    `response_result` TEXT          NULL,
    `status`          INT           NOT NULL,
    `error_msg`       VARCHAR(1000) NULL,
    `execution_time`  BIGINT        NULL,
    `user_agent`      VARCHAR(500)  NULL,
    PRIMARY KEY (`id`),
    INDEX `idx_operation_log_user_id` (`user_id`),
    INDEX `idx_operation_log_created_at` (`created_at`),
    INDEX `idx_operation_log_module` (`module`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ============================================================================
-- 第 4 批：交易域（依赖第 3 批，4 张）
-- ============================================================================

-- 24. 拍卖订单表（含 V5 version / V12 frozen_amount）
--     索引恰为 4 条。不建 idx_auction_order_user_id（A 组第 1 条）、
--     不建 idx_auction_direction_status（B 组第 14 条，与 idx_ao_direction_status
--     同列同序的手工重复项）。idx_ao_direction_status 是 AuctionOrderRepository
--     全部 8 个 direction+status 查询的唯一支撑，且 auction_order.user_id
--     不在 25 条外键内（无自动索引兜底），删了只剩 PK 全表扫。
CREATE TABLE `auction_order` (
    `id`               BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`       DATETIME      NOT NULL,
    `updated_at`       DATETIME      NOT NULL,
    `is_deleted`       TINYINT(1)    NOT NULL DEFAULT 0,
    `order_no`         VARCHAR(50)   NOT NULL,
    `user_id`          BIGINT        NOT NULL,
    `direction`        INT           NOT NULL,
    `quantity`         DECIMAL(15,4) NOT NULL,
    `price`            DECIMAL(15,2) NOT NULL,
    `matched_quantity` DECIMAL(15,4) NULL DEFAULT 0,
    `status`           INT           NOT NULL DEFAULT 0,
    `settlement_price` DECIMAL(15,2) NULL,
    `matched_at`       DATETIME      NULL,
    `version`          BIGINT        NOT NULL DEFAULT 0 COMMENT '乐观锁（V5）',
    `frozen_amount`    DECIMAL(15,2) NOT NULL DEFAULT 0 COMMENT '挂单冻结资产额（V12）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_auction_order_order_no` (`order_no`),
    INDEX `idx_auction_user_id` (`user_id`, `is_deleted`),
    INDEX `idx_ao_direction_status` (`direction`, `status`, `is_deleted`),
    INDEX `idx_auction_created_at` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 25. 交易记录表
--     索引恰为 9 条。idx_tx_status_del / idx_tx_trade_type_del 的唯一来源是
--     V11:3 / V11:11 —— 归档后不在此重建即永久丢失，且无任何断言会变红。
--     不建 idx_transaction_buyer_id / idx_transaction_seller_id（A 组第 12/13 条）、
--     不建 idx_tx_trade_no（B 组第 15 条，与 uk_transaction_trade_no 同列）。
CREATE TABLE `transaction` (
    `id`                 BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`         DATETIME      NOT NULL,
    `updated_at`         DATETIME      NOT NULL,
    `is_deleted`         TINYINT(1)    NOT NULL DEFAULT 0,
    `trade_no`           VARCHAR(50)   NOT NULL,
    `trade_type`         INT           NOT NULL,
    `seller_id`          BIGINT        NOT NULL,
    `buyer_id`           BIGINT        NOT NULL,
    `quantity`           DECIMAL(15,4) NOT NULL,
    `unit_price`         DECIMAL(15,2) NOT NULL COMMENT '单价（碳币/吨；2026-11-01 前的历史记录为旧口径，见 DEV-GUIDE 口径分界说明）',
    `total_amount`       DECIMAL(15,2) NOT NULL,
    `report_id`          BIGINT        NULL,
    `status`             INT           NOT NULL DEFAULT 0,
    `remark`             TEXT          NULL,
    `blockchain_tx_hash` VARCHAR(255)  NULL,
    `completed_at`       DATETIME      NULL,
    `audit_status`       TINYINT       NOT NULL DEFAULT 0 COMMENT '成交审核态：0-无需审核 1-待审核 2-已通过 3-已驳回（V17）',
    `audit_remark`       VARCHAR(500)  NULL COMMENT '审核意见摘要（V17）',
    `chain_mark`         VARCHAR(32)   NULL COMMENT '链上存证标记（V20）',
    `chain_mark_reason`  VARCHAR(200)  NULL COMMENT '标记原因（V20）',
    `chain_marked_at`    DATETIME      NULL COMMENT '标记时间（V20）',
    `chain_marked_by`    BIGINT        NULL COMMENT '标记操作人用户ID（V20）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_transaction_trade_no` (`trade_no`),
    INDEX `idx_tx_buyer_del` (`buyer_id`, `is_deleted`),
    INDEX `idx_tx_seller_del` (`seller_id`, `is_deleted`),
    INDEX `idx_tx_status_del` (`status`, `is_deleted`),
    INDEX `idx_tx_trade_type_del` (`trade_type`, `is_deleted`),
    INDEX `idx_transaction_report_id` (`report_id`),
    INDEX `idx_tx_created_at` (`created_at`),
    INDEX `idx_transaction_audit_status` (`audit_status`),
    INDEX `idx_transaction_chain_mark` (`chain_mark`),
    -- ===== 外键 19/25 =====
    CONSTRAINT `fk_tx_report` FOREIGN KEY (`report_id`) REFERENCES `carbon_report` (`id`) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 26. 成交审核记录表（V17 定义，V21 把 deleted 改名为 is_deleted）
CREATE TABLE `trade_audit` (
    `id`               BIGINT      NOT NULL AUTO_INCREMENT,
    `created_at`       DATETIME    NOT NULL,
    `updated_at`       DATETIME    NOT NULL,
    `is_deleted`       TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '软删除标记（V21 改名）',
    `trade_id`         BIGINT      NOT NULL,
    `audit_status`     TINYINT     NOT NULL DEFAULT 0 COMMENT '0-无需 1-待审 2-通过 3-驳回',
    `risk_reasons`     TEXT        NULL,
    `decision_reason`  VARCHAR(32) NULL COMMENT 'LARGE_AMOUNT/PRICE_DEVIATION/LOW_CREDIT/WASH_TRADING/OTHER',
    `audit_remark`     TEXT        NULL,
    `auditor_id`       BIGINT      NULL,
    `audited_at`       DATETIME    NULL,
    `fallback_decided` TINYINT(1)  NOT NULL DEFAULT 0,
    PRIMARY KEY (`id`),
    INDEX `idx_trade_audit_trade` (`trade_id`),
    INDEX `idx_trade_audit_status` (`audit_status`, `created_at`),
    -- ===== 外键 20/25 =====
    CONSTRAINT `fk_ta_trade` FOREIGN KEY (`trade_id`) REFERENCES `transaction` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 27. 撮合结果表
--     索引恰为 7 条。buy_order_id / sell_order_id 两条**必须保留**：
--     它们是外键 21/22 的列索引，删掉外键创建失败（T-17-10）。
--     不建 idx_matching_result_buyer_id / idx_matching_result_seller_id（A 组第 10/11 条）。
CREATE TABLE `matching_result` (
    `id`               BIGINT        NOT NULL AUTO_INCREMENT,
    `created_at`       DATETIME      NOT NULL,
    `updated_at`       DATETIME      NOT NULL,
    `is_deleted`       TINYINT(1)    NOT NULL DEFAULT 0,
    `match_no`         VARCHAR(50)   NOT NULL,
    `buy_order_id`     BIGINT        NOT NULL,
    `sell_order_id`    BIGINT        NOT NULL,
    `buyer_id`         BIGINT        NOT NULL,
    `seller_id`        BIGINT        NOT NULL,
    `matched_quantity` DECIMAL(15,4) NOT NULL,
    `settlement_price` DECIMAL(15,2) NOT NULL,
    `total_amount`     DECIMAL(15,2) NOT NULL,
    `status`           INT           NOT NULL DEFAULT 0,
    `transaction_id`   BIGINT        NULL COMMENT '撮合后才有交易，可空 —— 与 SET NULL 语义相容',
    `settled_at`       DATETIME      NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_matching_result_match_no` (`match_no`),
    INDEX `idx_matching_result_buy_order_id` (`buy_order_id`),
    INDEX `idx_matching_result_sell_order_id` (`sell_order_id`),
    INDEX `idx_matching_result_transaction_id` (`transaction_id`),
    INDEX `idx_mr_buyer_del` (`buyer_id`, `is_deleted`),
    INDEX `idx_mr_seller_del` (`seller_id`, `is_deleted`),
    INDEX `idx_mr_created_at` (`created_at`),
    -- ===== 外键 21/25 =====
    CONSTRAINT `fk_mr_buy_order` FOREIGN KEY (`buy_order_id`) REFERENCES `auction_order` (`id`) ON DELETE RESTRICT,
    -- ===== 外键 22/25 =====
    CONSTRAINT `fk_mr_sell_order` FOREIGN KEY (`sell_order_id`) REFERENCES `auction_order` (`id`) ON DELETE RESTRICT,
    -- ===== 外键 23/25 =====
    CONSTRAINT `fk_mr_transaction` FOREIGN KEY (`transaction_id`) REFERENCES `transaction` (`id`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ============================================================================
-- 第 5 批：历史与外围（依赖第 3/4 批，3 张）
-- ============================================================================

-- 28. 审核轮次表（REQ-D3-01）
--     外键**只加一条**：fk_rrh_report（权威清单第 16 条）。
--     设计稿 §3.1 的 DDL 还写了 reviewer_id 上的 RESTRICT 外键，本基线**不加** ——
--     它不在权威 25 条清单内，加了会让外键数变 26、分组变 16/6/4，与判据 2 冲突。
--     reviewer_id 上仍有单列索引，查询性能不受影响；代价是删审核员时该列会留
--     悬垂引用，与 carbon_report.reviewer_id 的处理方式一致（两者都是
--     「历史真值 + 快照」模型下的快照列）。
CREATE TABLE `report_review_history` (
    `id`          BIGINT      NOT NULL AUTO_INCREMENT,
    `created_at`  DATETIME(6) NOT NULL,
    `updated_at`  DATETIME(6) NOT NULL,
    `is_deleted`  TINYINT(1)  NOT NULL DEFAULT 0,
    `report_id`   BIGINT      NOT NULL,
    `round`       INT         NOT NULL COMMENT '第几轮审核，从 1 起',
    `reviewer_id` BIGINT      NOT NULL COMMENT '快照列，刻意不加外键（见上方说明）',
    `decision`    TINYINT     NOT NULL COMMENT '1=通过 2=驳回 3=认证',
    `comment`     TEXT        NULL,
    `reviewed_at` DATETIME(6) NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_report_round` (`report_id`, `round`),
    INDEX `idx_report_review_history_reviewer` (`reviewer_id`),
    -- ===== 外键 24/25 =====
    CONSTRAINT `fk_rrh_report` FOREIGN KEY (`report_id`) REFERENCES `carbon_report` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 29. 链上存证记录表（REQ-D3-02，多态）
--     entity_id **绝对不加外键**：多态列一旦加外键，本表立刻只能服务一张表。
--     uk_entity 保证「一个实体一条链上记录」。
CREATE TABLE `report_chain_record` (
    `id`                BIGINT      NOT NULL AUTO_INCREMENT,
    `created_at`        DATETIME(6) NOT NULL,
    `updated_at`        DATETIME(6) NOT NULL,
    `is_deleted`        TINYINT(1)  NOT NULL DEFAULT 0,
    `entity_type`       VARCHAR(32) NOT NULL COMMENT 'REPORT / TRADE / PROJECT',
    `entity_id`         BIGINT      NOT NULL COMMENT '多态列，刻意不加外键',
    `tx_hash`           VARCHAR(128) NULL,
    `block_number`      BIGINT      NULL,
    `chain_mark`        VARCHAR(32) NULL COMMENT 'CONFIRMED / HISTORICAL_MOCK',
    `chain_mark_reason` VARCHAR(255) NULL,
    `marked_at`         DATETIME(6) NULL,
    `marked_by`         BIGINT      NULL COMMENT '可空 —— SET NULL 语义的前提',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_entity` (`entity_type`, `entity_id`),
    INDEX `idx_report_chain_record_tx_hash` (`tx_hash`),
    INDEX `idx_report_chain_record_marked_by` (`marked_by`),
    -- ===== 外键 25/25 =====
    CONSTRAINT `fk_rcr_marked_by` FOREIGN KEY (`marked_by`) REFERENCES `user` (`id`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 30. 区块链事务发件箱表（V13 定义）
--     aggregate_id 是多态引用，不加外键。
CREATE TABLE `outbox_message` (
    `id`             BIGINT      NOT NULL AUTO_INCREMENT,
    `created_at`     DATETIME    NOT NULL,
    `updated_at`     DATETIME    NOT NULL,
    `is_deleted`     TINYINT(1)  NOT NULL DEFAULT 0,
    `message_id`     VARCHAR(64) NOT NULL,
    `aggregate_type` VARCHAR(32) NOT NULL COMMENT '业务聚合类型（REPORT, TRADE）',
    `aggregate_id`   BIGINT      NOT NULL COMMENT '业务聚合实体ID（多态，不加外键）',
    `topic`          VARCHAR(64) NOT NULL,
    `payload`        TEXT        NOT NULL,
    `status`         VARCHAR(20) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/SENT/FAILED/DEAD',
    `retry_count`    INT         NOT NULL DEFAULT 0,
    `next_retry_at`  DATETIME    NULL,
    `error_message`  TEXT        NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_outbox_message_id` (`message_id`),
    INDEX `idx_outbox_status_retry` (`status`, `next_retry_at`),
    INDEX `idx_outbox_aggregate` (`aggregate_type`, `aggregate_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
