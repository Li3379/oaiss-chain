package com.oaiss.chain.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.EnterpriseInferenceResponse;
import com.oaiss.chain.entity.RegulatoryFinding;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.security.JwtTokenProvider;
import com.oaiss.chain.service.RegulatoryFindingService;
import com.oaiss.chain.service.ml.EnterpriseInferenceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * POST /regulatory/findings/from-inference 切片测试。
 *
 * <p>切片带 {@code addFilters = false}，不创建方法级安全代理——
 * 因此这里断言的是**注解契约**（第 5 条）与**编排/错误码透传**行为；
 * 真正的拒绝/放行行为由 {@code EndpointAuthorizationTest} 在启用
 * {@code @EnableMethodSecurity} 的上下文中验证。</p>
 *
 * <p>错误码口径（T-12-25）：企业不存在 4001、推断数据不足 3004 都必须**原样透出**。
 * 若控制器在这里 catch 并重包，前端按码分流会遇到两个码来回跳。</p>
 */
@WebMvcTest(controllers = RegulatoryFindingController.class)
@AutoConfigureMockMvc(addFilters = false)
@DisplayName("RegulatoryFindingController Unit Tests")
class RegulatoryFindingControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private RegulatoryFindingService findingService;

    /** 控制器新增构造依赖：缺失整个 @WebMvcTest 切片上下文起不来。 */
    @MockBean
    private EnterpriseInferenceService enterpriseInferenceService;

    @MockBean
    private JwtTokenProvider jwtTokenProvider;

    private EnterpriseInferenceResponse atRisk() {
        return EnterpriseInferenceResponse.builder()
                .enterpriseId(1L)
                .complianceStatus("at_risk")
                .isAnomaly(false)
                .riskFactors(List.of("credit_score_low"))
                .modelVersion("1.0.0")
                .build();
    }

    private RegulatoryFinding finding() {
        return RegulatoryFinding.builder()
                .enterpriseId(1L)
                .ruleCode(RegulatoryFinding.RULE_AI_COMPLIANCE_RISK)
                .severity(RegulatoryFinding.SEVERITY_HIGH)
                .evidence("[AI_INFERENCE period=2026] complianceStatus=at_risk")
                .resolved(false)
                .build();
    }

    private String body(Long enterpriseId) throws Exception {
        return objectMapper.writeValueAsString(Map.of("enterpriseId", enterpriseId));
    }

    @BeforeEach
    void setUp() {
        when(findingService.recordFromInference(any(), any(), anyInt()))
                .thenReturn(Optional.empty());
    }

    @Test
    @DisplayName("命中风险：200，data.ruleCode=AI_COMPLIANCE_RISK")
    void createFromInference_hit_returnsFinding() throws Exception {
        when(enterpriseInferenceService.inferEnterprise(eq(1L), any())).thenReturn(atRisk());
        when(findingService.recordFromInference(eq(1L), any(), anyInt()))
                .thenReturn(Optional.of(finding()));

        mockMvc.perform(post("/regulatory/findings/from-inference")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.ruleCode").value("AI_COMPLIANCE_RISK"))
                .andExpect(jsonPath("$.data.severity").value("HIGH"));

        // 周期口径：当前自然年，不是「下一年度」（D-01 的缺口年份才是 +1）
        verify(findingService).recordFromInference(eq(1L), any(), eq(LocalDate.now().getYear()));
    }

    @Test
    @DisplayName("未命中风险：400 + PARAM_ERROR(1001)，message 含「未命中风险」")
    void createFromInference_noHit_returnsParamError() throws Exception {
        when(enterpriseInferenceService.inferEnterprise(eq(1L), any())).thenReturn(
                EnterpriseInferenceResponse.builder()
                        .enterpriseId(1L).complianceStatus("compliant").isAnomaly(false)
                        .riskFactors(List.of()).modelVersion("1.0.0").build());
        when(findingService.recordFromInference(eq(1L), any(), anyInt()))
                .thenReturn(Optional.empty());

        mockMvc.perform(post("/regulatory/findings/from-inference")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(1L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("未命中风险")));
    }

    @Test
    @DisplayName("企业不存在：推断服务抛 4001，控制器原样透出（不改写、不降级成 500）")
    void createFromInference_enterpriseNotFound_passesThrough4001() throws Exception {
        when(enterpriseInferenceService.inferEnterprise(eq(99L), any()))
                .thenThrow(new BusinessException(4001, "Enterprise not found: 99"));

        mockMvc.perform(post("/regulatory/findings/from-inference")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(99L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(4001))
                .andExpect(jsonPath("$.message").value("Enterprise not found: 99"));

        verifyNoInteractions(findingService);
    }

    @Test
    @DisplayName("推断数据不足：3004 原样透出")
    void createFromInference_insufficientData_passesThrough3004() throws Exception {
        when(enterpriseInferenceService.inferEnterprise(eq(5L), any()))
                .thenThrow(new BusinessException(3004, "该企业暂无已审核通过的碳排放报告"));

        mockMvc.perform(post("/regulatory/findings/from-inference")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(5L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(3004));
    }

    @Test
    @DisplayName("方法上有且只有一个 @PreAuthorize，值为 hasRole('ADMIN')（不含 THIRD_PARTY）")
    void createFromInference_authorizationIsAdminOnly() throws Exception {
        java.lang.reflect.Method method = RegulatoryFindingController.class.getMethod(
                "createFromInference",
                RegulatoryFindingController.CreateFromInferenceRequest.class,
                com.oaiss.chain.security.JwtUserDetails.class);

        PreAuthorize[] annotations = method.getAnnotationsByType(PreAuthorize.class);
        assertEquals(1, annotations.length, "方法上必须有且只有一个 @PreAuthorize");

        String value = annotations[0].value();
        assertTrue(value.contains("hasRole('ADMIN')"), "授权应为 hasRole('ADMIN')，实际: " + value);
        assertTrue(!value.contains("THIRD_PARTY"),
                "D-02：监管只读，绝不能持有生成线索的写权限，实际: " + value);
    }

    @Test
    @DisplayName("控制器把 currentUser 原样传给 EnterpriseInferenceService（不构造新 principal）")
    void createFromInference_passesCurrentUserThrough() throws Exception {
        com.oaiss.chain.security.JwtUserDetails principal =
                com.oaiss.chain.security.JwtUserDetails.builder()
                        .userId(7L).username("admin").userType(4)
                        .roles(List.of("ADMIN")).enabled(true).build();
        when(enterpriseInferenceService.inferEnterprise(eq(1L), eq(principal))).thenReturn(atRisk());
        when(findingService.recordFromInference(eq(1L), any(), anyInt()))
                .thenReturn(Optional.of(finding()));

        // 直接调用控制器方法：切片不解析 @AuthenticationPrincipal，只有直接调用能锁住透传契约
        RegulatoryFindingController controller =
                new RegulatoryFindingController(findingService, enterpriseInferenceService);
        controller.createFromInference(
                new RegulatoryFindingController.CreateFromInferenceRequest(1L), principal);

        verify(enterpriseInferenceService).inferEnterprise(1L, principal);
    }

    @Test
    @DisplayName("请求体只有 enterpriseId：缺失时 400，不会默认放行")
    void createFromInference_missingEnterpriseId_rejected() throws Exception {
        mockMvc.perform(post("/regulatory/findings/from-inference")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(enterpriseInferenceService);
    }
}