package com.oaiss.chain.controller;

import com.oaiss.chain.annotation.AuditLog;
import com.oaiss.chain.annotation.RateLimit;
import com.oaiss.chain.dto.ApiResponse;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.CopilotContextResponse;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.CopilotContextService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Map;

/**
 * ==============================================================================
 * 【业务模块】：23. AI 双碳智囊 Copilot 后端统一代理 (AI Copilot BFF Proxy)
 * 【服务角色】：按能力分派——政策问答四角色通用；报告诊断企业/审核员/管理员；
 *               采购建议企业/管理员；上下文校验四角色（授权来源见方法级注解）
 * 【对应前端页面与路由】：
 *   - 国标公式计算器右侧智囊: views/enterprise/CarbonFormulaCalculator.vue (/enterprise/carbon-formula)
 *   - 碳报告 AI 诊断: views/enterprise/CarbonUpload.vue (/enterprise/carbon/upload)
 *   - 市场 AI 采购顾问: views/enterprise/TradingMarket.vue (/enterprise/trading/market)
 * 【调用前端 API 模块】：src/api/carbonFormula.ts / carbon.ts / auction.ts
 * ==============================================================================
 *
 * 设计说明（安全边界）：
 * 浏览器不再直连 ML 服务（原路径 /copilot/* 经 Vite 代理绕过认证），
 * 由本 Controller 统一携带 X-ML-Service-Secret 转发，ML 服务密钥不进入浏览器产物。
 *
 * 角色已下沉到方法级：五个能力的受众不同（政策问答四角色皆可用，采购建议仅企业/管理员），
 * 类级单一注解无法表达。方法级注解的角色集合逐项取自
 * {@link com.oaiss.chain.constant.AiCapabilityMatrix}，由
 * {@code AiCapabilityAnnotationConsistencyTest} 反射锁定一致。
 * 类级注解不得再出现——它与方法级并存会让读者误判授权来源。
 */
@Slf4j
@RestController
@RequestMapping("/copilot")
@RequiredArgsConstructor
@Tag(name = "23. AI 双碳智囊 Copilot", description = "政策法规问答、碳报告诊断、履约采购策略（后端代理 ML 服务）")
public class CopilotController {

    private final WebClient mlWebClient;
    private final CopilotContextService copilotContextService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.oaiss.chain.config.MlServiceConfig mlServiceConfig;

    /**
     * 【业务功能】：双碳政策法规与国标核算依据 AI 智能问答
     * 【对应前端页面】：CarbonFormulaCalculator.vue
     * 【后端对应端点】：POST /copilot/policy-qa
     */
    @AuditLog(module = "AI智囊", action = "POLICY_QA", description = "AI智囊 政策法规问答")
    @PostMapping("/policy-qa")
    @PreAuthorize("hasAnyRole('ENTERPRISE', 'REVIEWER', 'THIRD_PARTY', 'ADMIN')")
    @RateLimit(key = "copilot_policy_qa", limit = 20, period = 60, limitType = RateLimit.LimitType.USER)
    @Operation(summary = "政策法规问答", description = "透传至 ML 服务 /copilot/policy-qa")
    public ApiResponse<Map<String, Object>> policyQa(@RequestBody Map<String, Object> payload) {
        return ApiResponse.success(forward("/copilot/policy-qa", payload, "policy-qa"));
    }

    /**
     * 【业务功能】：碳报告排放明细 AI 综合诊断与减排建议推演
     * 【对应前端页面】：CarbonUpload.vue
     * 【后端对应端点】：POST /copilot/report-analysis
     *
     * <p><b>信任边界（T-11-05 / D-09）：</b>载荷由浏览器完全控制。带 {@code report_id} 时
     * 先做归属校验（复用 {@link CopilotContextService#resolveReport}），
     * 再用<b>服务端</b>查到的报告字段覆盖浏览器上报的排放数值——
     * 否则绕过前端校验就能让 AI 对伪造数据背书。不带 {@code report_id} 的旧调用形态
     * 保持原样转发（载荷形状向后兼容）。</p>
     */
    @AuditLog(module = "AI智囊", action = "REPORT_ANALYSIS", description = "AI智囊 碳报告诊断")
    @PostMapping("/report-analysis")
    @PreAuthorize("hasAnyRole('ENTERPRISE', 'REVIEWER', 'ADMIN')")
    @RateLimit(key = "copilot_report_analysis", limit = 20, period = 60, limitType = RateLimit.LimitType.USER)
    @Operation(summary = "碳报告智能诊断", description = "带 report_id 时以服务端报告数据为准，再透传至 ML 服务")
    public ApiResponse<Map<String, Object>> reportAnalysis(@RequestBody Map<String, Object> payload,
                                                          @AuthenticationPrincipal JwtUserDetails currentUser) {
        Map<String, Object> sanitized = sanitizeReportAnalysis(payload, currentUser);
        return ApiResponse.success(forward("/copilot/report-analysis", sanitized, "report-analysis"));
    }

    /**
     * 带 {@code report_id} 时：先授权，再用服务端字段覆盖可被伪造的排放数值。
     * 授权发生在任何外呼之前——否则等于先把请求发给 ML 再拒绝（越权路径不允许外呼）。
     */
    private Map<String, Object> sanitizeReportAnalysis(Map<String, Object> payload,
                                                       JwtUserDetails currentUser) {
        if (payload == null) {
            return Map.of();
        }
        Object rawReportId = payload.get("report_id");
        Long reportId = parseReportId(rawReportId);
        if (reportId == null && rawReportId != null) {
            // 只接受「完全没有 report_id」的旧调用形态。带了 report_id 却不是数字
            // （例如 "RPT-2024-0001"）必须拒绝——否则绕过归属校验与全部数值覆盖：
            // ML 侧 report_id 声明为 Any，会把这类字符串原样吃下。
            throw new BusinessException(ErrorCode.PARAM_ERROR, "report_id 必须是数字报告 ID");
        }
        if (reportId == null) {
            // 旧调用形态：不新增必填字段，原样转发
            return payload;
        }
        // 越权在这里抛出 2004，ML 尚未被调用
        Map<String, Object> summary =
                copilotContextService.resolveReport(reportId, currentUser).getSummary();

        Map<String, Object> sanitized = new java.util.LinkedHashMap<>(payload);
        overrideOrRemove(sanitized, "total_emission", summary.get("totalEmission"));
        overrideOrRemove(sanitized, "scope1_emission", summary.get("scope1Emission"));
        overrideOrRemove(sanitized, "scope2_emission", summary.get("scope2Emission"));
        // 脱硫排放存在 emissionData JSON 的 "desulf" 键里，不是实体字段，
        // 但 ML 会把它直接写进诊断叙述。漏掉即等于允许浏览器伪造该口径。
        overrideOrRemove(sanitized, "desulf_emission", summary.get("desulfEmission"));
        overrideOrRemove(sanitized, "enterprise_name", summary.get("enterpriseName"));
        overrideOrRemove(sanitized, "accounting_period", summary.get("accountingPeriod"));
        // emission_details 是明细数组，服务端不下发同构结构；带 report_id 时一律摘除，
        // 防止浏览器用自造明细污染诊断（数值口径已由上面四项覆盖）。
        sanitized.remove("emission_details");
        return sanitized;
    }

    /** 服务端有值则覆盖；服务端缺该键时删除浏览器上报的同名键，而不是保留脏值 */
    private void overrideOrRemove(Map<String, Object> target, String key, Object serverValue) {
        if (serverValue == null) {
            target.remove(key);
        } else {
            target.put(key, serverValue);
        }
    }

    /** report_id 兼容数字与数字字符串两种形态；非数字一律视为未提供 */
    private Long parseReportId(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return null;
    }

    /**
     * 【业务功能】：企业履约缺口诊断与采购策略建议
     * 【对应前端页面】：TradingMarket.vue
     * 【后端对应端点】：POST /copilot/procurement-advice
     */
    @AuditLog(module = "AI智囊", action = "PROCUREMENT_ADVICE", description = "AI智囊 采购策略建议")
    @PostMapping("/procurement-advice")
    @PreAuthorize("hasAnyRole('ENTERPRISE', 'ADMIN')")
    @RateLimit(key = "copilot_procurement_advice", limit = 20, period = 60, limitType = RateLimit.LimitType.USER)
    @Operation(summary = "采购策略建议", description = "透传至 ML 服务 /copilot/procurement-advice")
    public ApiResponse<Map<String, Object>> procurementAdvice(@RequestBody Map<String, Object> payload) {
        return ApiResponse.success(forward("/copilot/procurement-advice", payload, "procurement-advice"));
    }

    /**
     * 【业务功能】：AI 智囊上下文校验——按当前页面实体解析服务端摘要，并判断是否越权
     * 【对应前端页面】：跨页面智囊浮层（按 page / entityType / entityId 唤起）
     * 【后端对应端点】：GET /copilot/context
     *
     * <p>{@code page} 仅回填到响应，不参与授权判定；授权只认 entityType + entityId（D-04）。</p>
     */
    @AuditLog(module = "AI智囊", action = "AI_CONTEXT", description = "AI智囊 上下文校验")
    @GetMapping("/context")
    @PreAuthorize("hasAnyRole('ENTERPRISE', 'REVIEWER', 'THIRD_PARTY', 'ADMIN')")
    @RateLimit(key = "copilot_context", limit = 60, period = 60, limitType = RateLimit.LimitType.USER)
    @Operation(summary = "上下文校验", description = "按实体类型与主键校验归属，返回服务端摘要")
    public ApiResponse<CopilotContextResponse> context(
            @Parameter(description = "唤起页面标识（仅回填）") @RequestParam(required = false) String page,
            @Parameter(description = "实体类型", required = true) @RequestParam String entityType,
            @Parameter(description = "实体主键", required = true) @RequestParam Long entityId,
            @AuthenticationPrincipal JwtUserDetails currentUser) {
        return ApiResponse.success(copilotContextService.resolve(page, entityType, entityId, currentUser));
    }

    /**
     * 【业务功能】：查询 AI Copilot 大模型与规则引擎运行状态
     * 【对应前端页面】：系统配置与智囊浮窗模型状态展示
     * 【后端对应端点】：GET /copilot/status
     */
    @GetMapping("/status")
    @PreAuthorize("hasAnyRole('ENTERPRISE', 'REVIEWER', 'THIRD_PARTY', 'ADMIN')")
    @Operation(summary = "模型就绪状态", description = "查询当前启用的模型类型（外部计费大模型/本地大模型/规则引擎）")
    @SuppressWarnings("unchecked")
    public ApiResponse<Map<String, Object>> status() {
        try {
            Map<String, Object> result = mlWebClient.get()
                    .uri("/copilot/status")
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block(Duration.ofSeconds(5));
            return ApiResponse.success(result != null ? result : Map.of("primary_backend", "rule_engine"));
        } catch (Exception e) {
            log.warn("Failed to retrieve copilot status from ML service: {}", e.getMessage());
            Map<String, Object> fallback = new java.util.HashMap<>();
            fallback.put("llm_configured", false);
            fallback.put("primary_backend", "rule_engine");
            fallback.put("error", "ML service status call unreachable: " + e.getMessage());
            return ApiResponse.success(fallback);
        }
    }

    /**
     * 统一转发：mlWebClient 已由 MlServiceConfig 注入 X-ML-Service-Secret 默认头。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> forward(String uri, Map<String, Object> payload, String endpoint) {
        try {
            Duration timeout = (mlServiceConfig != null && mlServiceConfig.getReadTimeout() != null)
                    ? mlServiceConfig.getReadTimeout()
                    : Duration.ofSeconds(60);
            Map<String, Object> result = mlWebClient.post()
                    .uri(uri)
                    .bodyValue(payload)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block(timeout);
            if (result == null) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI 智囊服务返回空响应");
            }
            return result;
        } catch (WebClientResponseException e) {
            log.warn("AI copilot {} upstream failed: status={}, body={}",
                    endpoint, e.getStatusCode(), e.getResponseBodyAsString());
            if (e.getStatusCode().value() == 401) {
                // ML 侧密钥不匹配属于服务端配置问题，不应暴露给终端用户为登录失效
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "AI 智囊服务鉴权配置异常，请联系管理员检查 ML_SERVICE_SECRET");
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI 智囊服务暂时不可用");
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            log.error("AI copilot {} call failed", endpoint, e);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "AI 智囊服务暂时不可用");
        }
    }
}
