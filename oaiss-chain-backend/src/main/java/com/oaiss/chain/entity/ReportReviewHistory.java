package com.oaiss.chain.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * 审核事件表（{@code report_review_history}，Phase 22 / D-22-01 / REQ-S6-03）。
 *
 * <p><b>本表是新的事实源：一事件一行。</b>每次「审核通过」或「审核驳回」写一条，
 * 记录轮次、审核人、时间、决定与原因。此前全仓没有任何审核事件表
 * （Phase 17/18 按「零读写」删除），于是审核通过率只能靠
 * {@code carbon_report.status} 反推——一份报告被驳回后重提并通过，在「按当前状态
 * 计数」的口径下只算「通过」，「驳回」凭空消失，通过率恒虚高。</p>
 *
 * <p><b>与 {@code carbon_report.reviewer_*} 三字段的关系（D-22-02）：</b>
 * 那三列（{@code reviewer_id} / {@code review_comment} / {@code reviewed_at}）是
 * <b>最近一次审核的快照</b>，本表是<b>全部事件的流水</b>。两者语义不同，
 * <b>不做双向同步</b>——快照答「现在是谁审的、意见是什么」，
 * 本表答「历史上被审过几次、每次结论如何」。反向回填会让「改一次快照」
 * 变成「改一段历史」，破坏审计语义。</p>
 *
 * <p><b>为什么 {@code round_no} 落列而不是查询时现算：</b>通过率重算与列表页轮次
 * 必须读同一个数（两处各算一遍必然漂移，本项目已有先例）；落列后
 * {@code (report_id, round_no)} 唯一键能把并发撞号变成数据库层拒绝；
 * 现算则要 {@code ORDER BY reviewed_at}，而该字段在秒级并发下可能相同、排序不稳定。</p>
 *
 * <p><b>{@code reviewerId} 不加外键：</b>它存 {@code user.id}（审核人），不是
 * {@code reviewer.id}。审核事件必须留存，不能因为用户被删/资格被吊销而丢失
 * 「谁审的」这条事实。</p>
 *
 * @author OAISS Team
 */
@Entity
@Table(name = "report_review_history", uniqueConstraints =
        @UniqueConstraint(name = "uk_rrh_report_round", columnNames = {"report_id", "round_no"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ReportReviewHistory extends BaseEntity {

    /**
     * 被审核的报告 ID（外键 {@code fk_rrh_report} → {@code carbon_report.id}，ON DELETE CASCADE）
     */
    @Column(name = "report_id", nullable = false)
    private Long reportId;

    /**
     * 送审轮次，从 1 开始。
     *
     * <p>由 {@code CarbonService.reviewReport} 在该事务内以 {@code MAX(round_no)+1}
     * 计算并落列，与 {@code report:review:*} 分布式锁共同保证
     * {@code (report_id, round_no)} 唯一键不被并发撞破。</p>
     */
    @Column(name = "round_no", nullable = false)
    private Integer roundNo;

    /**
     * 审核人 {@code user.id}。
     *
     * <p><b>刻意不加外键</b>：审核事件是审计依据，不得因用户被删除而消失。</p>
     */
    @Column(name = "reviewer_id")
    private Long reviewerId;

    /**
     * 审核决定：3=通过 4=驳回（取自 {@code ReportStatusEnum}）。
     *
     * <p>取值来源是「审核员的决定」，不是报告写入后的 status——通过分支里 status
     * 可能是 3（上链失败停在 APPROVED）或 5（上链成功），两者都是「通过」。
     * 若直取 status，同一次通过事件会因链端抖动落成 5，与「决定只有 3/4」的
     * 事件语义脱钩，按 decision 聚合就会漏掉这些行。</p>
     */
    @Column(name = "decision", nullable = false)
    private Integer decision;

    /**
     * 审核意见。
     *
     * <p>{@code columnDefinition = "TEXT"} 必须显式声明：{@code ddl-auto: validate}
     * 会拿实体的列类型去比数据库的 TEXT，缺了它会被当成 varchar 而报类型不符
     * （与 {@code CarbonReport.reviewComment} 同一写法）。</p>
     */
    @Column(name = "review_comment", columnDefinition = "TEXT")
    private String reviewComment;

    /**
     * 审核时间
     */
    @Column(name = "reviewed_at", nullable = false)
    private LocalDateTime reviewedAt;
}
