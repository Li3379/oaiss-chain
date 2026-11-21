package com.oaiss.chain.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 碳报告响应DTO
 * 
 * @author OAISS Team
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CarbonReportResponse {

    private Long id;
    private String reportNo;
    private Long enterpriseId;
    private String enterpriseName;
    private String accountingPeriod;
    private String title;
    private Integer reportType;
    private String emissionData;
    private BigDecimal totalEmission;
    private BigDecimal scope1Emission;
    private BigDecimal scope2Emission;
    private BigDecimal scope3Emission;
    private String calculationMethod;
    private Integer status;
    private String statusText;
    private Long reviewerId;
    private String reviewerName;
    private String reviewComment;
    private LocalDateTime reviewedAt;
    private String signatureData;
    /**
     * 签名验证结果：true=有效, false=无效(可能被篡改), null=无签名或未验证
     */
    private Boolean signatureValid;
    private String blockchainTxHash;
    private LocalDateTime onChainAt;

    /**
     * 本次审核是否已成功上链（Phase 22 / D-22-04 的连带要求）。
     *
     * <p><b>只在「审核」响应里被赋值</b>，其它读取路径保持 null——它回答的是
     * 「刚才这次操作的结果」，不是报告的一个持久属性（持久属性看
     * {@link #blockchainTxHash} 与 {@link #status}）。</p>
     *
     * <p>为什么需要它：上链失败时 {@code autoCommitToChain} 会把报告留在
     * APPROVED 并清空哈希，但旧实现只写一条后端日志，审核员在界面上只看到
     * 「审核完成」，无法知道这份报告尚未形成链上存证。</p>
     */
    private Boolean chainCommitted;

    /**
     * 上链失败的可读原因；{@link #chainCommitted} 为 true 时为 null。
     *
     * <p>文案已在服务端组装成「报告已审核通过，但上链未成功……原因：X」，
     * 前端直接展示即可，不需要再拼。截断与脱敏都在服务端完成
     * （Fabric 异常常带整段 endorsement 详情）。</p>
     */
    private String chainFailureReason;

    /**
     * 链上存证标记：NULL-正常，HISTORICAL_MOCK-历史 Mock 假哈希（链上不存在，已确认）
     *
     * <p>必须透出给前端：否则企业会看到「已上链」却不知道这条存证在链上并不存在。</p>
     */
    private String chainMark;

    /** 标记原因 */
    private String chainMarkReason;

    /** 标记时间 */
    private LocalDateTime chainMarkedAt;
    private String attachments;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    // ==================== 配额发放结果（组件 1，只读）====================
    //
    // 全部只读：配额只能由审核流程写入，任何请求体里的同名字段都不会被采纳
    // （CarbonReportRequest 没有这些字段）。前端凭这三个值回答审核员和企业的
    // 两个问题：「这份报告发了多少吨」「我的排放是超了还是有盈余可卖」。

    /** 本报告发放的配额量（吨）；未发放为 null */
    private BigDecimal quotaAllocatedAmount;

    /** 发放状态机：NONE / ALLOCATED / REVOKED / PENDING_RETRY / REVOKE_FAILED；未发放过为 null */
    private String allocationState;

    /**
     * 盈余（正）或缺口（负），单位吨；{@link #quotaJudgement} 为 UNDETERMINED 时为 null。
     *
     * <p>为 null 而不是 0 是刻意的：0 表示「配额刚好等于排放」，
     * 与「无法判定」在业务上是两件事，用同一个值表达会让前端无法区分。
     */
    private BigDecimal quotaSurplusOrGap;

    /** 判定结论：SURPLUS / SHORTFALL / UNDETERMINED；未发放为 null */
    private String quotaJudgement;

    // ==================== 排放强度合理性提示（判据 6 第二半 / REQ-P-09）====================
    //
    // 数据源分工是硬约束：只有 getReport（单条详情）会填 intensity* 四字段；
    // toResponse（列表路径）不查 IndustryBenchmark，一律 intensityAssessable=false
    // + INTENSITY_NO_BENCHMARK。列表页每行查一次基准值就是 N+1。

    /** 报告产量/发电量（MWh）；配额开关关闭时通常为 null */
    private BigDecimal outputQuantity;

    /** 产量单位，本轮固定 MWh */
    private String outputUnit;

    /** 机组类别 I/II/III/IV，决定查哪一行基准值 */
    private String unitType;

    /** 核算年份（基准值按该年度查） */
    private Integer periodYear;

    /** 核算季度 1-4；年度报告为 null */
    private Integer periodQuarter;

    /** 强度是否可评估；false 表示缺产量或缺基准值，前端不渲染任何提示 */
    private Boolean intensityAssessable;

    /** 强度 tCO2/MWh（排放量 ÷ 产量，6 位小数）；不可评估时为 null */
    private BigDecimal intensityTco2PerMwh;

    /**
     * 强度结论码：
     * INTENSITY_NORMAL / INTENSITY_OUT_OF_RANGE / INTENSITY_UNAVAILABLE / INTENSITY_NO_BENCHMARK。
     * 只有 INTENSITY_OUT_OF_RANGE 会让前端渲染提示块。
     */
    private String intensityCode;

    /** 给审核员看的可解释文案；仅 INTENSITY_OUT_OF_RANGE 时非空 */
    private String intensityDetail;
}
