package com.oaiss.chain.dto;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 年度缺口规划响应。
 *
 * <p>口径声明（见 CONTEXT D-05 / D-06）：</p>
 * <ul>
 *   <li><b>年化</b>：{@code predictedEmission = 目标年窗口和 × 365 / coverageDays}。
 *       ML 起点是最后一份历史报告的 createdAt、horizon ≤ 365，目标年覆盖不满，
 *       直接把窗口和当全年会系统性高估盈余，因此必须年化。</li>
 *   <li><b>配额基准年</b>：目标年无任何非空 {@code quotaAllocatedAmount} 时，
 *       回退到 periodYear 最大的已结算年份，并显式返回 {@code baselineYear} /
 *       {@code baselineIsTarget}。</li>
 *   <li><b>不编造</b>：{@code source = insufficient_data} 时
 *       {@code predictedEmission / allocatedQuota / gap} 一律为 null，绝不填 0。</li>
 * </ul>
 *
 * @author OAISS Team
 */
@Data
@Builder
public class EmissionGapPlanResponse {

    private Long enterpriseId;

    /** 目标年份 = 当前自然年 + 1（D-01） */
    private Integer forecastYear;

    /** 目标年内实际被 ML 日度序列覆盖的天数 */
    private Integer coverageDays;

    /** 目标年的自然日数（365 或 366，按闰年自动取值） */
    private Integer windowDays;

    /** coverageDays < windowDays 时为 true（部分覆盖，D-05） */
    private Boolean annualized;

    /** 年化后的年度预计排放（tCO2e）；insufficient 时为 null */
    private BigDecimal predictedEmission;

    /** 实际使用的配额基准年（D-06）；无可作基准的年份时为 null */
    private Integer baselineYear;

    /** 基准年是否等于目标年 */
    private Boolean baselineIsTarget;

    /** 基准年内的已发配额总和；insufficient 时为 null */
    private BigDecimal allocatedQuota;

    /** 缺口 = predictedEmission − allocatedQuota；负值表示盈余；insufficient 时为 null */
    private BigDecimal gap;

    private Boolean hasShortfall;

    /** 基准年内的已结算报告数（quotaAllocatedAmount 非空条目） */
    private Integer settledReportCount;

    /** 因 quotaAllocatedAmount 为空而被跳过的报告数 */
    private Integer skippedUnsettledReports;

    /** 只能是 model 或 insufficient_data */
    private String source;

    /** 仅在数据不足时非空 */
    private String insufficientDataReason;

    private String modelVersion;

    private Double confidence;

    private LocalDateTime generatedAt;
}