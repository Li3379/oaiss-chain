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
}
