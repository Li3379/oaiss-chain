-- =============================================================================
-- V3: 审核事件表 report_review_history（Phase 22 / D-22-01 / REQ-S6-03）
--
-- ── 为什么重建这张表 ────────────────────────────────────────────────────────
--   本表最初随 V1 之前的迁移引入，Phase 17/18 期间被并行会话按「全仓零读写」
--   （迁移零命中、实体零命中、Java 引用零命中、生产库恒 0 行）判定为死表删除。
--   重建依据是 REQ-S6-03：审核通过率不能靠 carbon_report.status 反推——
--   一份报告被驳回后重提并通过，在「按当前状态计数」的口径下只算「通过」，
--   「驳回」凭空消失，通过率恒虚高，勤勉审核员与橡皮图章无法区分。
--
-- ── 形态：一事件一行，轮次号在写入时落列 ────────────────────────────────────
--   round_no 由 reviewReport 事务内 MAX(round_no)+1 计算并落库，而不是查询时
--   按 reviewed_at 现算。理由有三：
--     ① 通过率重算与列表页轮次读同一个数，两处各算一遍必然漂移（本项目已有
--        先例：Reviewer.completedReviews 生涯计数器与实存报告 156 vs 17 的口径错位）；
--     ② 落列后可以加 (report_id, round_no) 唯一键，把「并发撞号」变成数据库层
--        拒绝，而不是静默产生两行 round_no=2；
--     ③ 现算需要每次查询 ORDER BY reviewed_at，而该字段在秒级并发下可能相同，
--        排序不稳定。
--
-- ── 唯一键刻意不含 is_deleted ───────────────────────────────────────────────
--   审核事件是**只增记录**：驳回理由篡改、轮次重排都不该发生。任何「软删后复用
--   轮次号」的诉求都应先新开一份契约（改语义比改索引更该被讨论），因此这里不留
--   那个口子。与 carbon_report 的 uk_report_period（含 is_deleted，因为报告确实
--   会被软删以释放周期名额）语义不同，不要照抄。
--
-- ── 外键 ────────────────────────────────────────────────────────────────────
--   fk_rrh_report 指向 carbon_report(id) ON DELETE CASCADE：删报告时它的审核
--   历史随之消失。这与 V1 文件头对外键行为的口径一致（从属记录随主记录消失），
--   也正是 assert-fk-behavior.sh 断言 1 的可执行判据。
--   注意：本表补回的是「V1 注释里写的第 25 条外键」——V1 的注释编号仍写「外键
--   25/25」，而文件里实际只有 24 条，差的正是删表时一并消失的这一条。
--   **不要**回头去改 V1 的注释（V1 是终态基线，不允许回头改）。
--
-- ── reviewer_id 刻意不加外键 ────────────────────────────────────────────────
--   该列存 user.id（审核人），不是 reviewer.id。审阅者资格可能被吊销/过期，
--   但审核事件必须留存——加外键（尤其 SET NULL）会让「谁审的」在用户被删后
--   永久丢失，与 report_chain_record.marked_by 的取舍理由相反（那里宁可置空
--   也要保留记录，这里连记录主体都不该依赖用户表存在）。
-- =============================================================================

SET NAMES utf8mb4;

CREATE TABLE `report_review_history` (
    `id`             BIGINT      NOT NULL AUTO_INCREMENT,
    `created_at`     DATETIME    NOT NULL,
    `updated_at`     DATETIME    NOT NULL,
    `is_deleted`     TINYINT(1)  NOT NULL DEFAULT 0,
    `report_id`      BIGINT      NOT NULL,
    `round_no`       INT         NOT NULL COMMENT '送审轮次，写入时落列（D-22-01）',
    `reviewer_id`    BIGINT      NULL COMMENT '审核人 user.id；刻意不加外键',
    `decision`       INT         NOT NULL COMMENT '3=通过 4=驳回，取自 ReportStatusEnum',
    `review_comment` TEXT        NULL,
    `reviewed_at`    DATETIME    NOT NULL,
    PRIMARY KEY (`id`),
    -- 同报告同轮次只能有一行：并发撞号由数据库拒绝，而不是静默产生两行
    UNIQUE KEY `uk_rrh_report_round` (`report_id`, `round_no`),
    -- 详情页按报告读事件流（ORDER BY reviewed_at）
    INDEX `idx_rrh_report` (`report_id`, `reviewed_at`),
    -- 通过率按 (reviewer, decision) 聚合
    INDEX `idx_rrh_reviewer_decision` (`reviewer_id`, `decision`, `is_deleted`),
    CONSTRAINT `fk_rrh_report` FOREIGN KEY (`report_id`) REFERENCES `carbon_report` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
