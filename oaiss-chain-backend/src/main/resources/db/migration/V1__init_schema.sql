-- =============================================
-- 双碳链动系统数据库基线（唯一基线）
-- OAISS Chain Database Baseline
--
-- 本文件是**唯一基线**：从空库一条建到 30 张业务表。
-- 不含 ALTER、不含 DROP、不依赖任何其它迁移文件；
-- 不含 IF NOT EXISTS —— 重复执行必须报 Table already exists，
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
--     而 ON DELETE SET NULL 要求列可空；MySQL 8.0 在 CREATE TABLE 阶段直接拒绝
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
