package com.oaiss.chain.util;

import com.oaiss.chain.dto.EnterpriseInferenceResponse;
import com.oaiss.chain.entity.RegulatoryFinding;

import java.util.Locale;
import java.util.Set;

/**
 * 企业境况推断的<b>单一权威结论</b>（G-12-3 / REQ-R3-06）。
 *
 * <h2>为什么需要这个类</h2>
 *
 * <p>推断响应里有两个独立字段：{@code complianceStatus}（XGBoost 三分类）与
 * {@code isAnomaly}（IsolationForest 异常分数阈值）。二者来自不同模型、互不约束，
 * 于是会出现 UAT 实测到的形态：{@code complianceStatus="compliant"} 而
 * {@code isAnomaly=true}，还带两条 {@code riskFactors}。用户看到「合规」和「⚠」
 * 同时出现，无法判断这家企业到底合不合规——这不是显示 bug，而是系统缺少
 * 「两字段 → 一个结论」的收口。</p>
 *
 * <p>本类把两者合成一个可判读的状态，且是「是否构成风险」与「线索严重级」的
 * <b>唯一来源</b>。此前该判据散落在三处（{@code RegulatoryFindingService} 的风险判定、
 * 同一服务的降级集合、前端 {@code utils/aiRisk.ts}），只改一处必然漂移。</p>
 *
 * <h2>口径表</h2>
 *
 * <table border="1">
 *   <caption>优先级自上而下，不可调换</caption>
 *   <tr><th>verdict</th><th>判据</th><th>风险</th><th>严重级</th></tr>
 *   <tr><td>{@code unknown}</td><td>dataCompleteness = partial（关键特征多数取默认值）</td><td>否</td><td>—</td></tr>
 *   <tr><td>{@code unknown}</td><td>modelVersion ∈ {fallback, unknown, n/a, 空}</td><td>否</td><td>—</td></tr>
 *   <tr><td>{@code non_compliant}</td><td>status = non_compliant</td><td>是</td><td>CRITICAL</td></tr>
 *   <tr><td>{@code at_risk}</td><td>status = at_risk</td><td>是</td><td>HIGH</td></tr>
 *   <tr><td>{@code anomalous}</td><td>isAnomaly = true（status 为 compliant 或无法识别）</td><td>是</td><td>MEDIUM</td></tr>
 *   <tr><td>{@code compliant}</td><td>status = compliant 且 isAnomaly ≠ true</td><td>否</td><td>—</td></tr>
 *   <tr><td>{@code unknown}</td><td>status 为空/非法 且 isAnomaly ≠ true</td><td>否</td><td>—</td></tr>
 * </table>
 *
 * <h2>四条不可调换的顺序约束</h2>
 *
 * <ol>
 *   <li><b>数据不全最先</b>：关键特征（信誉分 / 排放评级 / 距上次报告）多数取默认值时，
 *       模型输出是常量推出来的。此时任何 {@code at_risk} / {@code non_compliant}
 *       都不能采信，否则「几乎没有数据的企业」会拿到与真实数据同形的结论甚至
 *       CRITICAL 级线索。</li>
 *   <li><b>降级其次</b>：熔断响应（{@code modelVersion=fallback}）必须压过一切，
 *       否则熔断时会把所有企业判成风险（T-12-38）。</li>
 *   <li><b>异常判定先于「非法 status → unknown」兜底</b>：既有实现的风险判据是
 *       {@code risky = anomaly || at_risk || non_compliant}，因此
 *       {@code (status="", isAnomaly=true)} 本就命中。若先判空再判异常，
 *       这条独立的异常证据会被静默丢掉——那就不再是重构而是行为变更。</li>
 *   <li><b>严重级高者优先</b>：{@code non_compliant} / {@code at_risk} 先于异常判定。</li>
 * </ol>
 *
 * <p>{@code anomalous} 不是矛盾，而是一个真实可解释的状态：
 * 「分类器判为合规（或分类结果不可用），但排放模式异常」。</p>
 *
 * @author OAISS Team
 */
public final class InferenceVerdict {

    /** 分类合规且排放模式无异常：唯一可以判「没问题」的状态 */
    public static final String COMPLIANT = "compliant";

    /** 分类合规（或分类结果不可用），但异常检测报警：G-12-3 缺的那一档 */
    public static final String ANOMALOUS = "anomalous";

    /** 分类判为存在风险 */
    public static final String AT_RISK = "at_risk";

    /** 分类判为不合规 */
    public static final String NON_COMPLIANT = "non_compliant";

    /** 降级或既无有效分类也无异常信号：不给结论 */
    public static final String UNKNOWN = "unknown";

    /**
     * 降级模型版本标记（小写比较）。
     *
     * <p>熔断/降级时 ML 服务返回 {@code modelVersion=fallback} 且
     * {@code complianceStatus=unknown}。把这种响应当成风险会对所有企业弹按钮，
     * 当成合规又会掩盖真实风险——唯一正确的处理是<b>不产生任何结论</b>。</p>
     *
     * <p>这是该集合的<b>唯一</b>后端定义点；服务层不得再复制一份。</p>
     */
    private static final Set<String> DEGRADED_MODEL_VERSIONS =
            Set.of("fallback", "unknown", "n/a", "");

    private InferenceVerdict() {
    }

    /**
     * 由模型原始字段推导唯一结论。
     *
     * @param modelVersion     模型版本（降级标记优先判定）
     * @param complianceStatus 分类结果，大小写与空白会被归一
     * @param isAnomaly        异常检测结果，{@code Boolean.TRUE} 才算异常
     * @return 五个状态之一，永不为 null
     */
    public static String of(String modelVersion, String complianceStatus, Boolean isAnomaly) {
        return of(modelVersion, complianceStatus, isAnomaly, null);
    }

    /**
     * 由模型原始字段 + 输入数据完整度推导唯一结论。
     *
     * <p><b>为什么数据不全必须压过模型输出（结果真实性）：</b>信誉分 / 排放评级 /
     * 距上次报告三个关键特征多数缺失时，服务层会填默认值喂给模型。模型仍然会给出
     * {@code compliant} / {@code at_risk}——那是**常量推出来的**结论，与真实数据算出的
     * 结论同形。若照原样展示，监管会以为这家企业被评估过。唯一诚实的处理是
     * 判 {@code unknown}（无法判定），同时在响应上保留 {@code dataCompleteness=partial}
     * 与取默认值的特征名，让人知道该去补哪份数据。</p>
     *
     * @param modelVersion     模型版本（降级标记优先判定）
     * @param complianceStatus 分类结果，大小写与空白会被归一
     * @param isAnomaly        异常检测结果，{@code Boolean.TRUE} 才算异常
     * @param dataCompleteness {@link InferenceDataQuality} 的完整度标记；null 视为完整
     * @return 五个状态之一，永不为 null
     */
    public static String of(String modelVersion, String complianceStatus, Boolean isAnomaly,
                            String dataCompleteness) {
        // 0) 数据不全最先：结论由默认值推出，不能给它任何等级
        if (InferenceDataQuality.isPartial(dataCompleteness)) {
            return UNKNOWN;
        }

        // 1) 降级最先：熔断不得产出任何结论
        String version = modelVersion == null
                ? "" : modelVersion.trim().toLowerCase(Locale.ROOT);
        if (DEGRADED_MODEL_VERSIONS.contains(version)) {
            return UNKNOWN;
        }

        String status = complianceStatus == null
                ? "" : complianceStatus.trim().toLowerCase(Locale.ROOT);

        // 2) 严重级更高的明确分类先判
        if ("non_compliant".equals(status)) {
            return NON_COMPLIANT;
        }
        if ("at_risk".equals(status)) {
            return AT_RISK;
        }

        // 3) 异常信号：对 compliant 与任何未识别 status 均成立。
        //    刻意不做「status 为空 → UNKNOWN」的提前返回：既有实现
        //    risky = anomaly || ... 对 (status="", isAnomaly=true) 本就命中。
        if (Boolean.TRUE.equals(isAnomaly)) {
            return ANOMALOUS;
        }

        // 4) 真正合规
        if ("compliant".equals(status)) {
            return COMPLIANT;
        }

        // 5) 既无有效分类、也无异常信号：不给结论
        return UNKNOWN;
    }

    /**
     * 由完整响应推导唯一结论（服务层与线索层共用，避免两处各自取字段）。
     *
     * @param inference 推断响应；null 视为无结论
     */
    public static String of(EnterpriseInferenceResponse inference) {
        if (inference == null) {
            return UNKNOWN;
        }
        return of(inference.getModelVersion(), inference.getComplianceStatus(), inference.getIsAnomaly(),
                inference.getDataCompleteness());
    }

    /**
     * 该结论是否构成风险（决定是否生成监管线索）。
     *
     * <p>与既有实现 {@code anomaly || at_risk || non_compliant} 在整个输入域上等价。</p>
     */
    public static boolean isRisk(String verdict) {
        return ANOMALOUS.equals(verdict)
                || AT_RISK.equals(verdict)
                || NON_COMPLIANT.equals(verdict);
    }

    /**
     * 该结论对应的线索严重级。
     *
     * @return CRITICAL / HIGH / MEDIUM；非风险结论返回 null
     */
    public static String severity(String verdict) {
        if (NON_COMPLIANT.equals(verdict)) {
            return RegulatoryFinding.SEVERITY_CRITICAL;
        }
        if (AT_RISK.equals(verdict)) {
            return RegulatoryFinding.SEVERITY_HIGH;
        }
        if (ANOMALOUS.equals(verdict)) {
            return RegulatoryFinding.SEVERITY_MEDIUM;
        }
        return null;
    }
}
