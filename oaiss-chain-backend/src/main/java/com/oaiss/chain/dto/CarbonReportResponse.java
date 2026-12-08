package com.oaiss.chain.dto;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 碳报告响应DTO
 * 
 * @author OAISS Team
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@SuppressFBWarnings(
        value = {"EI_EXPOSE_REP", "EI_EXPOSE_REP2"},
        justification = "响应 DTO：内部集合与嵌套 DTO 仅供单次 JSON 序列化，不做防御拷贝以避免额外分配。")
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
     *
     * <p><b>false 不必然等于「被篡改」：</b>密钥缺失（用户已无钥）与验签过程异常
     * 同样落 false（fail-closed，审核闸门依赖它）。要区分两者，读
     * {@link #signatureVerificationReason}，不要只看这个布尔。</p>
     */
    private Boolean signatureValid;

    /**
     * 本次验签命中的密钥行 ID（{@code rsa_key_pair.id}，AC-1）。
     *
     * <p><b>它来自验签结果，不是直接读列：</b>{@code carbon_report.signature_key_id}
     * 是「签名归属」的持久记录兼快路径提示，可能为 NULL（未回填）或过时；
     * 这个字段回答的是「这次验签实际是哪把钥验过的」。两者正常时一致，
     * 不一致即说明列写错了——这正是要把它暴露出来的原因。</p>
     *
     * <p>只读字段：不参与请求反序列化，也不落库。</p>
     */
    private Long signatureKeyId;

    /** 命中钥的版本（同一用户内唯一，用于「密钥 v13」这类人话文案）；未命中为 null。 */
    private Integer signatureKeyVersion;

    /** 命中钥的状态：0=revoked（历史钥）/1=active/2=expired；未命中为 null。 */
    private Integer signatureKeyStatus;

    /**
     * 验签判定理由，取值见 {@code DigitalSignatureService.VerificationReason}：
     * {@code MATCHED / NO_SIGNATURE / NO_KEY_FOR_USER / NO_KEY_MATCH_ALL / KEY_UNUSABLE / VERIFICATION_ERROR}。
     *
     * <p><b>为什么必须有它：</b>没有这一项，前端只能把 {@code signatureValid=false}
     * 一律渲染成「验签失败（防篡改异常）」——当钥已被删除时那是对用户的假指控。
     * 它是 UI 第三态的唯一依据。</p>
     */
    private String signatureVerificationReason;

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

    // ==================== 审核一屏的只读事实（Phase 22 / REQ-S3-01..04）====================
    //
    // 数据源分工与 intensity* 同构：只有 getReport（单条详情）与 reviewReport（审核返回）
    // 会填这一组；列表路径 toResponse 不填（列表页不需要来源声明，每行都解析一遍载荷
    // 只会拖慢翻页）。
    //
    // 原则：「服务端无法证实就不放行」。以下字段全部由服务端从载荷解析后下发，
    // 前端不得自行解析 emissionData，也不得回退到 systemPresets 里的常量——
    // 否则审核员看到的是前端的说法，不是数据的说法（D-22-07 / D-22-10）。

    /**
     * 数据来源声明；未声明为 null。
     *
     * <p>判据是 {@code type} 为空即未声明，<b>不是</b> {@code voucherNo} 为空
     * （D-22-08：已声明但没填凭证号是合法状态，必须与未声明区分开）。</p>
     */
    private DataSourceDeclarationDto dataSource;

    /** 后端确认的电网排放因子年度；载荷未带该键时为 null（不得回退到前端常量） */
    private Integer gridFactorYear;

    /** 因子权威出处字符串；载荷未带该键时为 null */
    private String gridFactorSource;

    /** 本期净购入电量（MWh）；载荷未带该键时为 null */
    private BigDecimal purchasedElectricity;

    /** 本期实际应用的电网排放因子；载荷未带该键时为 null */
    private BigDecimal electricityEmissionFactor;

    /** 该企业上一期非驳回报告的同一组排放项；无上期为 null（不得补 0） */
    private PriorEmissionDto priorEmission;

    /**
     * 审核轮次 = {@code MAX(report_review_history.round_no)}；无审核历史为 null。
     *
     * <p><b>不得写 0：</b>null 表示「尚无审核事件」，与「第 0 轮」在业务上不是一回事。
     * 前端按 {@code 0} 兜底计算显示轮次（{@code lastReviewRound + 1}），但那是显示层的
     * 取法，不是本字段的语义。</p>
     */
    private Integer lastReviewRound;

    /**
     * 链上全部版本（「上链履历」），**仅在 {@code includeChainHistory=true} 时填充**。
     *
     * <p>三种取值语义不同，前端必须区分（T-22-16）：</p>
     * <ul>
     *   <li><b>null</b>：未请求（未展开折叠区）或请求失败（链码不可用）。前端一律走
     *       error 态并给刷新按钮，不得渲染成「无版本」。</li>
     *   <li><b>空列表</b>：请求成功且链上确实没有该报告的版本。</li>
     *   <li><b>非空</b>：按「最新在前」排列的全部版本。</li>
     * </ul>
     *
     * <p>用「字段缺失与 null 同义」的既有约定：前端按 {@code chainVersions == null}
     * 统一处理，既覆盖「键不存在」也覆盖「键为 null」。</p>
     */
    private List<ChainReportVersionDto> chainVersions;
}
