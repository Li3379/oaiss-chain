-- =============================================
-- 双碳链动系统种子数据
-- OAISS Chain Seed Data
-- MySQL 8.0+
--
-- 本文件对应 V1__init_schema.sql 的 30 表基线。列清单必须与 V1 逐列对齐：
-- V1 已删除的列不得再出现在任何 INSERT 里，否则空库上 Flyway 会以
-- Unknown column 失败，应用无法启动。
--
-- 插入顺序由外键决定（父表先于子表）：
--   user -> user_type_list / account_permission_list / entry_permission
--        -> enterprise -> quota_account
--        -> reviewer -> reviewer_qualification
--        -> third_party_org
--        -> credit_score -> carbon_coin_account -> industry_benchmark
--
-- 本文件不写入任何审核轮次或链上存证事实：这两类记录由业务产生，
-- 种子不得伪造（伪造会让审计与对账在新库上从第一天就失真）。
-- =============================================

SET NAMES utf8mb4;

-- =============================================
-- 1. 初始管理员账户
-- 密码: admin123 (BCrypt加密)
-- =============================================

INSERT INTO `user` (`id`, `username`, `password`, `email`, `phone`, `real_name`, `user_type`, `status`, `created_at`, `updated_at`)
VALUES (1, 'admin', '$2a$10$hBOIu5glgwd4b8ohK/K/mOCFTZmHnDBskNnzr9ngA5J6jFCH57Vva', 'admin@oaiss.com', '13800138000', '系统管理员', 4, 1, NOW(), NOW());

-- =============================================
-- 2. 用户类型列表（4角色体系）
-- =============================================

INSERT INTO `user_type_list` (`id`, `type_name`, `type_code`, `description`, `default_role`, `created_at`, `updated_at`)
VALUES
(1, '企业用户', 'ENTERPRISE', '碳排放企业用户', 'ROLE_ENTERPRISE', NOW(), NOW()),
(2, '审核员', 'REVIEWER', '碳报告审核员', 'ROLE_REVIEWER', NOW(), NOW()),
(3, '第三方机构', 'THIRD_PARTY', '第三方监管机构', 'ROLE_THIRD_PARTY', NOW(), NOW()),
(4, '管理员', 'ADMIN', '系统管理员', 'ROLE_ADMIN', NOW(), NOW());

-- =============================================
-- 3. API权限
-- V1 已从 entry_permission 删除「是否允许」这一布尔列（PermissionAspect
-- 只读 user_type / api_path / http_method，该列全仓零读取），因此本段
-- 列清单只保留真正被读取的四列 + 时间戳。
-- =============================================

INSERT INTO `entry_permission` (`id`, `user_type`, `api_path`, `http_method`, `created_at`, `updated_at`)
VALUES
(1, 4, '/api/v1/admin/**', 'GET', NOW(), NOW()),
(2, 4, '/api/v1/admin/**', 'POST', NOW(), NOW()),
(3, 4, '/api/v1/admin/**', 'PUT', NOW(), NOW()),
(4, 4, '/api/v1/admin/**', 'DELETE', NOW(), NOW()),
(5, 1, '/api/v1/enterprise/**', 'GET', NOW(), NOW()),
(6, 1, '/api/v1/enterprise/**', 'POST', NOW(), NOW()),
(7, 1, '/api/v1/enterprise/**', 'PUT', NOW(), NOW()),
(8, 2, '/api/v1/reviewer/**', 'GET', NOW(), NOW()),
(9, 2, '/api/v1/reviewer/**', 'POST', NOW(), NOW()),
(10, 3, '/api/v1/third-party/**', 'GET', NOW(), NOW()),
(11, 3, '/api/v1/third-party/**', 'POST', NOW(), NOW());

-- =============================================
-- 4. 账户权限定义
-- =============================================

INSERT INTO `account_permission_list` (`id`, `permission_name`, `permission_code`, `description`, `module`, `sort_order`, `created_at`, `updated_at`)
VALUES
(1, '碳报告管理', 'CARBON_REPORT', '碳报告的创建、编辑、提交', 'carbon', 1, NOW(), NOW()),
(2, '碳报告审核', 'CARBON_REVIEW', '审核企业提交的碳报告', 'carbon', 2, NOW(), NOW()),
(3, '碳交易管理', 'CARBON_TRADE', '碳配额交易操作', 'trade', 3, NOW(), NOW()),
(4, '拍卖管理', 'AUCTION_MANAGE', '拍卖订单管理', 'trade', 4, NOW(), NOW()),
(5, '信誉评分管理', 'CREDIT_MANAGE', '用户信誉评分管理', 'credit', 5, NOW(), NOW()),
(6, '第三方监管', 'THIRD_PARTY_MONITOR', '第三方监管权限', 'monitor', 6, NOW(), NOW()),
(7, '系统管理', 'SYSTEM_ADMIN', '系统管理权限', 'admin', 7, NOW(), NOW()),
(8, '数据查询', 'DATA_QUERY', '数据查询与统计', 'data', 8, NOW(), NOW()),
(9, '区块链存证', 'BLOCKCHAIN_NOTARY', '区块链存证操作', 'blockchain', 9, NOW(), NOW()),
(10, '碳币管理', 'CARBON_COIN', '碳币账户管理', 'carbon_coin', 10, NOW(), NOW());

-- =============================================
-- 5. 示例企业用户与企业主体
--
-- 关于 region_code 与 enterprise_category 的取值依据（不是编造）：
--   * region_code = '110000' —— 三家企业注册地址均在北京（海淀 / 朝阳 / 丰台），
--     '110000' 是 GB/T 2260 中华人民共和国行政区划代码中的北京市省级码。
--     该列语义是「电网排放因子区域代码」，V1 允许为 NULL（存量企业待 Phase 18 回填）。
--   * enterprise_category —— 只有「绿色能源科技（新能源）」与「清洁能源发展
--     （清洁能源）」的业务形态落在发电 / 电网两类，分别取 POWER_GRID / POWER_GEN；
--     「低碳制造（制造业）」不属于这两类，故取 NULL 表示「不适用」。
--     v3.0 的 REQ-S2 只对发电 / 电网上两数表单，为制造业编一个类别反而会制造
--     一张看似有效、实际无意义的申报表。
-- =============================================

INSERT INTO `user` (`id`, `username`, `password`, `email`, `phone`, `real_name`, `user_type`, `status`, `created_at`, `updated_at`)
VALUES
(2, 'enterprise001', '$2a$10$hBOIu5glgwd4b8ohK/K/mOCFTZmHnDBskNnzr9ngA5J6jFCH57Vva', 'enterprise001@example.com', '13800138001', '张三', 1, 1, NOW(), NOW()),
(3, 'enterprise002', '$2a$10$hBOIu5glgwd4b8ohK/K/mOCFTZmHnDBskNnzr9ngA5J6jFCH57Vva', 'enterprise002@example.com', '13800138002', '李四', 1, 1, NOW(), NOW()),
(7, 'enterprise003', '$2a$10$hBOIu5glgwd4b8ohK/K/mOCFTZmHnDBskNnzr9ngA5J6jFCH57Vva', 'enterprise003@example.com', '13800138006', '孙六', 1, 1, NOW(), NOW());

-- 企业表已不再承载任何配额余额列（余额唯一继承者是 quota_account），
-- 故本段列清单只有企业档案字段 + region_code + enterprise_category。
INSERT INTO `enterprise` (`id`, `user_id`, `enterprise_name`, `credit_code`, `address`, `industry`, `scale`, `contact_person`, `contact_phone`, `cert_status`, `region_code`, `enterprise_category`, `created_at`, `updated_at`)
VALUES
(1, 2, '绿色能源科技有限公司', '91110000MA001AABCD', '北京市海淀区中关村大街1号', '新能源', '中型', '张三', '13800138001', 2, '110000', 'POWER_GRID', NOW(), NOW()),
(2, 3, '低碳制造股份有限公司', '91110000MA002AABCD', '北京市朝阳区建国路100号', '制造业', '大型', '李四', '13800138002', 2, '110000', NULL, NOW(), NOW()),
(3, 7, '清洁能源发展有限公司', '91110000MA003AABCD', '北京市丰台区科技园南路8号', '清洁能源', '中型', '孙六', '13800138006', 2, '110000', 'POWER_GEN', NOW(), NOW());

-- =============================================
-- 5b. 配额账户（REQ-D1-06 的核心）
--
-- 这三行的数值取自旧 enterprise 表的三个余额列（配额总量 / 已用 / 可交易，
-- 该三列已随 V1 删除），原样搬运而非新造；冻结额旧值未显式写入、默认为 0。
--
-- 迁移自查式：total = used + tradable + frozen 在三行上都必须成立。
--   企业 1：50000 = 12000 + 38000 + 0
--   企业 2：80000 = 25000 + 55000 + 0
--   企业 3：50000 =     0 + 50000 + 0
-- 任何一行不成立即说明搬运过程中丢了值。
--
-- 必须排在 enterprise 之后：quota_account.enterprise_id 是指向 enterprise(id)
-- 的 CASCADE 外键，父行不存在则插入报 errno 1452。
-- =============================================

INSERT INTO `quota_account` (`enterprise_id`, `total`, `used`, `tradable`, `frozen`, `version`, `created_at`, `updated_at`)
VALUES
(1, 50000, 12000, 38000, 0, 0, NOW(), NOW()),
(2, 80000, 25000, 55000, 0, 0, NOW(), NOW()),
(3, 50000,     0, 50000, 0, 0, NOW(), NOW());

-- =============================================
-- 6. 示例审核员
-- =============================================

INSERT INTO `user` (`id`, `username`, `password`, `email`, `phone`, `real_name`, `user_type`, `status`, `created_at`, `updated_at`)
VALUES (4, 'reviewer001', '$2a$10$hBOIu5glgwd4b8ohK/K/mOCFTZmHnDBskNnzr9ngA5J6jFCH57Vva', 'reviewer001@example.com', '13800138003', '王审核', 2, 1, NOW(), NOW());

INSERT INTO `reviewer` (`id`, `user_id`, `qualification_no`, `level`, `organization`, `reviewable_industries`, `completed_reviews`, `status`, `created_at`, `updated_at`)
VALUES (1, 4, 'REV20260001', 3, '碳核算审核中心', '["新能源","制造业","化工"]', 156, 1, NOW(), NOW());

INSERT INTO `reviewer_qualification` (`id`, `reviewer_id`, `qualification_type`, `certificate_no`, `issuing_authority`, `issued_date`, `expiry_date`, `status`, `created_at`, `updated_at`)
VALUES (1, 1, '碳核算审核员', 'CERT-2026-001', '中国碳排放权交易协会', '2024-01-15', '2027-01-15', 1, NOW(), NOW());

-- =============================================
-- 7. 示例第三方机构
-- =============================================

INSERT INTO `user` (`id`, `username`, `password`, `email`, `phone`, `real_name`, `user_type`, `status`, `created_at`, `updated_at`)
VALUES (5, 'thirdparty001', '$2a$10$hBOIu5glgwd4b8ohK/K/mOCFTZmHnDBskNnzr9ngA5J6jFCH57Vva', 'thirdparty001@example.com', '13800138004', '赵监管', 3, 1, NOW(), NOW());

INSERT INTO `third_party_org` (`id`, `user_id`, `org_name`, `org_code`, `org_type`, `supervision_scope`, `contact_person`, `contact_phone`, `address`, `access_level`, `status`, `created_at`, `updated_at`)
VALUES (1, 5, '中国碳排放权注册登记机构', 'ORG001', 1, '["全部行业"]', '赵监管', '13800138004', '北京市西城区金融大街15号', 3, 1, NOW(), NOW());

-- =============================================
-- 8. 初始信誉评分
-- =============================================

INSERT INTO `credit_score` (`id`, `enterprise_id`, `score`, `level`, `trade_restricted`, `account_frozen`, `created_at`, `updated_at`)
VALUES
(1, 1, 100, 'EXCELLENT', 0, 0, NOW(), NOW()),
(2, 2, 100, 'EXCELLENT', 0, 0, NOW(), NOW()),
(3, 3, 100, 'EXCELLENT', 0, 0, NOW(), NOW());

-- =============================================
-- 9. 初始碳币账户
-- V1 新增的累计发放量、冻结余额、乐观锁版本三列均有 NOT NULL DEFAULT 0，
-- 种子不显式写入——没有真实发行事实，就不该编一个发行量。
-- =============================================

INSERT INTO `carbon_coin_account` (`user_id`, `balance`, `total_recharged`, `total_spent`, `status`, `created_at`, `updated_at`)
VALUES
(2, 10000, 10000, 0, 1, NOW(), NOW()),
(3, 10000, 10000, 0, 1, NOW(), NOW()),
(7, 10000, 10000, 0, 1, NOW(), NOW());

-- =============================================
-- 10. 发电行业碳排放基准值（2024 / 2025 / 2026）
--
-- 本段由归档迁移 V26__seed_power_benchmarks.sql 并入：V26 属「种子而非结构」，
-- 归档后若不在 V2 里重建这 12 行，配额发放引擎（IndustryBenchmarkService）
-- 在新库上查不到任何基准值，配额发放从第一天起就是错的。
--
-- 数据来源（三源交叉验证，逐位一致）：
--   1) 生态环境部《全国碳排放权交易市场2025、2026年度发电行业以及
--      2026年度钢铁、水泥、铝冶炼行业配额总量和分配方案》表 1
--      mee.gov.cn/xxgk2018/xxgk/xxgk03/202609/W020260903551498752549.pdf
--   2) 生态环境部《2023、2024年度全国碳排放权交易发电行业配额总量和分配方案》附 2
--      gov.cn/zhengce/zhengceku/202410/P020241022275017526919.pdf
--   3) 交叉验证：ICAP 整理表 + IGES《Progress of China's national ETS》
--      （含 2019-2024 完整序列）
--
-- 单位：tCO2/MWh（发电基准值）
--
-- 四类机组判定（官方原文）：
--   I   300MW 等级以上常规燃煤机组
--   II  300MW 等级及以下常规燃煤机组
--   III 燃煤矸石、煤泥、水煤浆等非常规燃煤机组（含燃煤循环流化床机组）
--   IV  燃气机组
--
-- 注：供热基准值（tCO2/GJ）本轮不入库——项目无供热量字段、无消费方。
--     官方 2026 值为燃煤 0.1021 / 燃气 0.0533。
--
-- 12 行数值必须逐位一致，一个数字都不许改：uk_benchmark 的四列组合
-- （行业代码 + 机组类别 + 年度 + 类别）两两不同，12 行恰好 12 个唯一组合。
-- 本表无外键依赖，故置于文件末尾。
-- =============================================

INSERT INTO `industry_benchmark`
    (`created_at`, `updated_at`, `is_deleted`, `industry_code`, `unit_type`,
     `benchmark_year`, `benchmark_kind`, `benchmark_value`, `benchmark_unit`)
VALUES
    -- 2024 年度
    (NOW(), NOW(), 0, 'POWER', 'I',   2024, 'GENERATION_BENCHMARK', 0.7910, 'tCO2/MWh'),
    (NOW(), NOW(), 0, 'POWER', 'II',  2024, 'GENERATION_BENCHMARK', 0.8049, 'tCO2/MWh'),
    (NOW(), NOW(), 0, 'POWER', 'III', 2024, 'GENERATION_BENCHMARK', 0.8244, 'tCO2/MWh'),
    (NOW(), NOW(), 0, 'POWER', 'IV',  2024, 'GENERATION_BENCHMARK', 0.3288, 'tCO2/MWh'),
    -- 2025 年度
    (NOW(), NOW(), 0, 'POWER', 'I',   2025, 'GENERATION_BENCHMARK', 0.7902, 'tCO2/MWh'),
    (NOW(), NOW(), 0, 'POWER', 'II',  2025, 'GENERATION_BENCHMARK', 0.8017, 'tCO2/MWh'),
    (NOW(), NOW(), 0, 'POWER', 'III', 2025, 'GENERATION_BENCHMARK', 0.8162, 'tCO2/MWh'),
    (NOW(), NOW(), 0, 'POWER', 'IV',  2025, 'GENERATION_BENCHMARK', 0.3288, 'tCO2/MWh'),
    -- 2026 年度
    (NOW(), NOW(), 0, 'POWER', 'I',   2026, 'GENERATION_BENCHMARK', 0.7894, 'tCO2/MWh'),
    (NOW(), NOW(), 0, 'POWER', 'II',  2026, 'GENERATION_BENCHMARK', 0.7985, 'tCO2/MWh'),
    (NOW(), NOW(), 0, 'POWER', 'III', 2026, 'GENERATION_BENCHMARK', 0.8080, 'tCO2/MWh'),
    (NOW(), NOW(), 0, 'POWER', 'IV',  2026, 'GENERATION_BENCHMARK', 0.3288, 'tCO2/MWh');
