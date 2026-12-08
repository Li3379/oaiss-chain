package com.oaiss.chain.controller;

import com.oaiss.chain.annotation.RateLimit;
import com.oaiss.chain.annotation.AuditLog;
import com.oaiss.chain.dto.ApiResponse;
import com.oaiss.chain.dto.EnterpriseInferenceResponse;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.RegulatoryFindingService;
import com.oaiss.chain.service.ml.EnterpriseInferenceService;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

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
 *
 * <p><b>刻意的幂等副作用（G-12-2 / T-12-39 / T-12-40）：</b>本端点在 <b>ADMIN</b> 调用且推断
 * 命中风险时，会自动落一条监管线索并把 id 回填到响应的 {@code findingId}（REQ-R3-06
 * 「命中风险条件，系统生成一条 RegulatoryFinding」的主语是推断动作本身）。严格 HTTP 语义
 * 要求 GET 无副作用，这里刻意接受，理由与约束：
 * <ul>
 *   <li>写权限仍只归 ADMIN（D-02）；{@code @PreAuthorize} 未放宽，THIRD_PARTY 分支短路为零写入；</li>
 *   <li>同企业同观察周期幂等——重复查看返回同一条线索，调用次数增长而线索不增长；</li>
 *   <li>未命中/降级推断只放过，绝不把 {@code Optional.empty()} 变成 4xx；</li>
 *   <li>调用本身已被 {@code @AuditLog(action="INFERENTERPRISE")} 留痕（T-12-43）。</li>
 * </ul>
 * 若把落库只放在独立的 POST 按钮上，R3-06 的生产路径仍需一次人工点击。</p>
 */
@RestController
@RequestMapping("/predict/enterprise")
@RequiredArgsConstructor
@Tag(name = "20. AI企业推断", description = "企业碳排放趋势推断、合规风险评估、异常检测")
@SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "构造器注入的是 Spring 单例服务 Bean，Lombok 持有引用是框架约定。")
public class EnterpriseInferenceController {

    private final EnterpriseInferenceService enterpriseInferenceService;

    /**
     * ADMIN 推断自动落线索的编排依赖（G-12-2）。
     *
     * <p>只在本方法的 ADMIN 分支内被调用；THIRD_PARTY 分支不触碰它，
     * 由切片用例 {@code verifyNoInteractions} 与 {@code EndpointAuthorizationTest} 双重锁定。</p>
     */
    private final RegulatoryFindingService regulatoryFindingService;

    /**
     * 【业务功能】：基于机器学习孤立森林模型诊断企业历史排放偏离度、合规概率与节能诊断画像
     * 【对应前端页面】：暂无前端消费者，能力入口见 /third-party/ai-assistant
     * 【对应前端API】：api/enterpriseInference.ts -> getEnterpriseInference()
     * 【可见UI操作】：监管选择企业后拉取多维合规评分、风险等级与建议卡片
     *
     * <p><b>ADMIN 自动落线索：</b>推断返回后若调用者具备 ADMIN 角色，则按同一份推断结果
     * 幂等生成一条监管线索并回填 {@code findingId}（同企业同周期不重复）。
     * THIRD_PARTY 只读，不产生任何写入。这是刻意的幂等副作用，见类注释。</p>
     */
    @AuditLog(module = "AI智能", action = "INFERENTERPRISE", description = "AI智能 INFERENTERPRISE")
    @GetMapping("/{enterpriseId}/inference")
    @Operation(
            summary = "Enterprise compliance inference",
            description = "Generate enterprise compliance risk assessment "
                    + "using IsolationForest anomaly detection and XGBoost classification. "
                    + "ADMIN callers additionally get an idempotent regulatory finding "
                    + "(same enterprise + same period is deduplicated, returned via findingId); "
                    + "THIRD_PARTY callers are strictly read-only.",
            security = @io.swagger.v3.oas.annotations.security.SecurityRequirement(name = "Bearer Authentication")
    )
    @PreAuthorize("hasAnyRole('THIRD_PARTY', 'ADMIN')")
    // 限流必须按用户，不能落到默认的全局限流：默认 LimitType.DEFAULT 拼出的 key 是
    // rate_limit:enterprise-inference:global，不含 userId/IP，一处用满即全平台 1010
    // （实测：预置该 key 为 10 后，ADMIN 的本会话第一次请求也直接被拒）。
    // 配额与同族 AI 端点（CopilotController 的 policy-qa / report-analysis /
    // procurement-advice，均 20 次/60 秒、limitType = USER）保持一致。
    @RateLimit(key = "enterprise-inference", limit = 20, period = 60,
            limitType = RateLimit.LimitType.USER)
    public ApiResponse<EnterpriseInferenceResponse> inferEnterprise(
            @Parameter(description = "Enterprise 表主键（不是用户主键）", required = true, example = "1")
            @PathVariable Long enterpriseId,
            @AuthenticationPrincipal JwtUserDetails currentUser) {

        EnterpriseInferenceResponse inference =
                enterpriseInferenceService.inferEnterprise(enterpriseId, currentUser);

        // ADMIN-only：正向判定，不用 !hasRole("THIRD_PARTY") 反向判定（T-12-39）。
        // 未命中/降级时 recordFromInference 返回 empty → 不 set、不抛：
        // 合规企业看推断必须仍是 200，不得把 empty 变成 4xx（T-12-41）。
        if (currentUser != null && currentUser.hasRole("ADMIN")) {
            int periodYear = LocalDate.now().getYear();
            regulatoryFindingService.recordFromInference(enterpriseId, inference, periodYear)
                    .ifPresent(finding -> inference.setFindingId(finding.getId()));
        }

        return ApiResponse.success(inference);
    }
}
