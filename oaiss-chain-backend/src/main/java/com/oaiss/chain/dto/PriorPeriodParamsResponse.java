package com.oaiss.chain.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 沿用上期的稳定参数与来源（REQ-P-04 / REQ-P-05）。
 *
 * <h2>为什么 params 的键要与持久化口径显式区分</h2>
 *
 * {@code emissionData.nationalStandardInputs} 里存的是国标原始口径：
 * {@code *Cc} 是单位热值含碳量 tC/TJ（如 27.84），{@code *Ncv} 是低位发热量 kJ/kg。
 * 而界面上「元素碳含量」是百分数（58.2）、「低位发热量」也是 kJ/kg 但语义是化验单值。
 * 若沿用返回体直接复用 {@code *Cc} / {@code *Ncv} 作键名，后续维护者会把两套量纲
 * 当成一套（27.84 与 58.2 都是「碳含量」，差 100 倍时会静默算错）。
 * 因此这里用 {@code *CarbonPercent}（百分数）与 {@code *NcvKjPerKg}（kJ/kg）。
 *
 * <h2>为什么这里没有消耗量</h2>
 *
 * D-15-04：消耗量（{@code *Fc}）、净购入电量、发电量是**本期实测值**，沿用上期等于
 * 「忘改旧值就提交」。断言的不只是「前端不读」，而是返回体里根本没有这些键——
 * 前端没有字段可写，物理上不可能预填（T-15-03）。
 *
 * <h2>关于「修改人」的登记偏差</h2>
 *
 * D-15-06 原话要求浮层展示「修改人」，但 {@code CarbonReport} 无 {@code updatedBy} 列、
 * 全仓无 {@code AuditorAware} 实现，无法回答「谁最后改了它」。
 * 本 DTO 以 {@code submitterName}（提交人）如实替代，{@link #updatedAt} 是实体真实列，
 * 标签写「最后更新时间」。不编造字段以满足字面要求。
 *
 * @author OAISS Team
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PriorPeriodParamsResponse {

    /** 是否找到可沿用的上期报告 */
    private Boolean found;

    /**
     * 未找到时的原因码（可直接给前端展示）：
     * 「无上期报告」/「无可用上期参数」/「上期参数格式不可解析」/「上期报告被驳回，无可用参数」。
     * 找到时为 null。
     */
    private String reason;

    /** 上期报告主键；前端「查看上期报告」据此新标签页打开详情路由 */
    private Long priorReportId;

    /** 上期报告编号 */
    private String priorReportNo;

    /** 上期核算年度 */
    private Integer periodYear;

    /** 上期核算季度 1-4；年度报告为 null */
    private Integer periodQuarter;

    /** 上期报告状态码（取自 {@code ReportStatusEnum}，不写字面量） */
    private Integer status;

    /** 上期报告状态描述（取自 {@code ReportStatusEnum.getDescription()}） */
    private String statusText;

    /** 上期报告最后更新时间（实体真实列 {@code updated_at}） */
    private LocalDateTime updatedAt;

    /**
     * 提交人姓名（{@code submitterId → User.realName}）。
     *
     * <p><b>这是「提交人」而不是「修改人」</b>：实体无 {@code updatedBy} 列，
     * 查不到「谁最后改的」。查不到姓名时留 null，不编造。</p>
     */
    private String submitterName;

    /** 上期报告使用的模板类型（{@code POWGEN_25} / {@code POWERGRID_9}）；缺失为 null */
    private String templateType;

    /**
     * 稳定参数。键集由测试逐字锁定（13 个）：
     * <ul>
     *   <li>五个煤种各两项：{@code {prefix}CarbonPercent}（百分数）/ {@code {prefix}NcvKjPerKg}（kJ/kg）</li>
     *   <li>{@code desulfEmissionFactor} / {@code desulfConversionRate} / {@code gridEmissionFactor}</li>
     * </ul>
     * 绝不含 {@code *Fc} 消耗量、净购入电量、发电量。
     */
    private Map<String, BigDecimal> params;

    /** 由其他量反算而非原样留存的键（当前为五个 {@code *CarbonPercent}） */
    private List<String> derivedKeys;

    /** 被跳过的「已驳回」期次，形如 {@code ["2025-Q4"]}；无跳过时为空列表 */
    private List<String> skippedRejectedPeriods;
}