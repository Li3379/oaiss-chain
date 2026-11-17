package com.oaiss.chain.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * 审核轮次表（`report_review_history`，REQ-D3-01）。
 *
 * <p><b>本表是审核历史的真值源。</b>{@code carbon_report} 上的
 * {@code reviewer_id / review_comment / reviewed_at} 三列只是「最近一次审核」的
 * <b>快照</b>（D-17-05）：删掉其中任何一轮的历史不影响快照，反过来快照被覆盖也不影响历史。
 * 两者的一致性策略由后续计划落地，不在此处耦合。
 *
 * <p><b>{@code uk_report_round(report_id, round)} 是硬约束</b>：同一报告的同一轮次
 * 只能有一条记录。它把「第 2 轮审核」从一句口头约定变成数据库拒绝的非法状态，
 * 重投递 / 重复回调不会静默覆盖前一条判定。
 *
 * <p>{@code decision} 的列类型必须显式声明为 {@code TINYINT}。V1 建的是
 * {@code TINYINT}，不声明时 Hibernate 按 {@code Integer} 推断期望 {@code INTEGER}，
 * {@code ddl-auto: validate} 会因实际列是 TINYINT 而拒绝启动。本仓库已有
 * {@code carbon_coin_transaction.tx_type} 与 {@code transaction.audit_status}
 * 两起因漏声明而 validate 失败的先例（后者见 {@code TradeAudit} 的注释）。
 *
 * @author OAISS Team
 */
@Entity
@Table(name = "report_review_history", uniqueConstraints =
        @UniqueConstraint(name = "uk_report_round", columnNames = {"report_id", "round"}))
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ReportReviewHistory extends BaseEntity {

    /**
     * 碳报告ID
     */
    @Column(name = "report_id", nullable = false)
    private Long reportId;

    /**
     * 第几轮审核，从 1 起
     *
     * <p>列名 {@code round} 在 SQL 中是保留字，但 V1 建表时用反引号标识，
     * 实体侧不需要转义。若运行时报语法错误，再改为 {@code name = "`round`"}。
     */
    @Column(name = "round", nullable = false)
    private Integer round;

    /**
     * 审核员ID
     *
     * <p><b>快照列，刻意不加外键</b>：删审核员后历史轮次仍须保留审核人ID。
     * 与 {@code carbon_report.reviewer_id} 的处理方式一致（V1 第 790-796 行的说明）。
     */
    @Column(name = "reviewer_id", nullable = false)
    private Long reviewerId;

    /**
     * 判定结果：1=通过 2=驳回 3=认证
     */
    @Column(name = "decision", nullable = false, columnDefinition = "TINYINT")
    private Integer decision;

    /**
     * 审核意见
     */
    @Column(name = "comment", columnDefinition = "TEXT")
    private String comment;

    /**
     * 审核时间
     */
    @Column(name = "reviewed_at", nullable = false)
    private LocalDateTime reviewedAt;
}