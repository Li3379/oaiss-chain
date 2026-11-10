package com.oaiss.chain.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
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
}
