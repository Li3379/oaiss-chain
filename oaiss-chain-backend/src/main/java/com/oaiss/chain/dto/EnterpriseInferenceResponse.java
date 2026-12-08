package com.oaiss.chain.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * Enterprise inference response DTO
 *
 * @author OAISS Team
 */
@Data
@Builder
@SuppressFBWarnings(
        value = {"EI_EXPOSE_REP", "EI_EXPOSE_REP2"},
        justification = "响应 DTO：内部列表只用于一次 JSON 序列化返回，避免每次推断多复制列表。")
public class EnterpriseInferenceResponse {

    @JsonAlias("enterprise_id")
    private Long enterpriseId;

    @JsonAlias("compliance_status")
    private String complianceStatus;

    /**
     * 唯一权威结论，取值见 {@link com.oaiss.chain.util.InferenceVerdict}
     * （compliant / anomalous / at_risk / non_compliant / unknown）。
     *
     * <p>{@code complianceStatus} 与 {@code isAnomaly} 是模型原始事实（可追溯），
     * 二者冲突时以本字段为准。无值（null）表示服务端尚未填充。</p>
     */
    private String verdict;

    private Double confidence;

    @JsonAlias("anomaly_score")
    private Double anomalyScore;

    @JsonAlias("is_anomaly")
    private Boolean isAnomaly;

    @JsonAlias("risk_factors")
    @Builder.Default
    private List<String> riskFactors = List.of();

    @JsonAlias("model_version")
    @Builder.Default
    private String modelVersion = "1.0.0";

    /**
     * 推断输入的数据完整度，取值见 {@link com.oaiss.chain.util.InferenceDataQuality}
     * （{@code complete} / {@code partial}）。
     *
     * <p><b>为什么必须回传（结果真实性）：</b>信誉分 / 排放评级 / 距上次报告三个关键特征
     * 缺失时，服务层会填默认值（50 / 3.0 / 365 天）。若不多带一个标记，
     * 「几乎没有数据的企业」算出的结论与真实数据算出的结论在前端完全同形，
     * 看起来一样可信。{@code partial} 时 {@code verdict} 已被收口为 {@code unknown}
     * （无法判定），前端必须照此渲染，不得把 {@code complianceStatus} 当成结论展示。</p>
     *
     * <p>旧后端不返回该字段 → 为 {@code null}，前端按 {@code complete} 处理（不改变既有行为）。</p>
     */
    private String dataCompleteness;

    /**
     * 本次推断中取默认值的关键特征名（与 ML 请求体字段名一致，
     * 如 {@code credit_score}）。空列表表示全部为真实取值。
     *
     * <p>与 {@link #dataCompleteness} 同时回传：只给结论「不完整」而不说哪几项，
     * 监管无法判断该去补哪份数据。</p>
     */
    @JsonAlias("defaulted_features")
    @Builder.Default
    private List<String> defaultedFeatures = List.of();

    /**
     * 由本次推断自动生成的监管线索主键（G-12-2 / REQ-R3-06）。
     *
     * <p><b>可空，且仅 ADMIN 触发时可能非空：</b>ADMIN 调用
     * {@code GET /predict/enterprise/{id}/inference} 且该推断命中风险时，
     * 控制器会幂等落一条 {@code AI_COMPLIANCE_RISK} 线索并回填其 id；
     * 未命中风险、降级推断、以及 THIRD_PARTY 只读调用恒为 {@code null}。</p>
     *
     * <p>ML 服务从不返回该字段——它由后端编排填充，不来自模型。</p>
     */
    private Long findingId;

    /**
     * 本次推断的产出时刻（服务端时钟）。
     *
     * <p><b>为什么必须有（监管闭环凭证）：</b>THIRD_PARTY 不能写线索
     * （写权限仅 ADMIN，D-02），它的闭环出口是把这一屏作为「向管理员提请处置」
     * 的凭证。凭证必须可追溯到具体时刻——企业名称、结论、置信度、命中理由、
     * 模型版本之外，「什么时候跑的这次推断」是审计追问的第一项。
     * 由前端取 {@code new Date()} 代替是不诚实的：那是渲染时刻，不是推断时刻。</p>
     *
     * <p>由 {@code EnterpriseInferenceService} 在返回前填充（不来自 ML 服务）。</p>
     */
    private java.time.LocalDateTime inferredAt;
}
