package com.oaiss.chain.controller;

import com.oaiss.chain.annotation.RateLimit;
import com.oaiss.chain.annotation.AuditLog;
import com.oaiss.chain.dto.ApiResponse;
import com.oaiss.chain.dto.EnterpriseInferenceResponse;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.ml.EnterpriseInferenceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * ==============================================================================
 * 【业务模块】：20. AI 企业排碳合规推断与异常偏离诊断 (Enterprise Inference ML Service)
 * 【服务角色】：第三方监管 (THIRD_PARTY)、系统管理员 (ADMIN)——监管侧能力（REQ-R3-08）
 * 【对应前端页面与路由】：暂无前端消费者，能力入口见 /third-party/ai-assistant
 * 【调用前端 API 模块】：src/api/enterpriseInference.ts
 * ==============================================================================
 *
 * <p>角色收窄说明（REQ-R3-08 / D-05 / D-06）：本端点读取的是任意企业的完整排放画像，
 * 企业用户不应能遍历同行的合规评分，审核员也不承担监管画像职责。
 * 收窄前后端注解与 {@code AiCapabilityMatrix.rolesOf(ENTERPRISE_INFERENCE)} 逐项一致，
 * 由 {@code AiCapabilityAnnotationConsistencyTest} 反射锁定；
 * 服务层另有一道同口径断言，注解被误删时不会静默放开。</p>
 */
@RestController
@RequestMapping("/predict/enterprise")
@RequiredArgsConstructor
@Tag(name = "20. AI企业推断", description = "企业碳排放趋势推断、合规风险评估、异常检测")
public class EnterpriseInferenceController {

    private final EnterpriseInferenceService enterpriseInferenceService;

    /**
     * 【业务功能】：基于机器学习孤立森林模型诊断企业历史排放偏离度、合规概率与节能诊断画像
     * 【对应前端页面】：暂无前端消费者，能力入口见 /third-party/ai-assistant
     * 【对应前端API】：api/enterpriseInference.ts -> getEnterpriseInference()
     * 【可见UI操作】：监管选择企业后拉取多维合规评分、风险等级与建议卡片
     */
    @AuditLog(module = "AI智能", action = "INFERENTERPRISE", description = "AI智能 INFERENTERPRISE")
    @GetMapping("/{enterpriseId}/inference")
    @Operation(
            summary = "Enterprise compliance inference",
            description = "Generate enterprise compliance risk assessment "
                    + "using IsolationForest anomaly detection and XGBoost classification.",
            security = @io.swagger.v3.oas.annotations.security.SecurityRequirement(name = "Bearer Authentication")
    )
    @PreAuthorize("hasAnyRole('THIRD_PARTY', 'ADMIN')")
    @RateLimit(key = "enterprise-inference", limit = 10, period = 60)
    public ApiResponse<EnterpriseInferenceResponse> inferEnterprise(
            @Parameter(description = "Enterprise 表主键（不是用户主键）", required = true, example = "1")
            @PathVariable Long enterpriseId,
            @AuthenticationPrincipal JwtUserDetails currentUser) {
        return ApiResponse.success(
                enterpriseInferenceService.inferEnterprise(enterpriseId, currentUser));
    }
}
