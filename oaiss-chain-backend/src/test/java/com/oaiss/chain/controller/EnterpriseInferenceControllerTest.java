package com.oaiss.chain.controller;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import com.oaiss.chain.dto.EnterpriseInferenceResponse;
import com.oaiss.chain.entity.RegulatoryFinding;
import com.oaiss.chain.security.JwtTokenProvider;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.RegulatoryFindingService;
import com.oaiss.chain.service.ml.EnterpriseInferenceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * EnterpriseInferenceController 切片测试。
 *
 * <p>切片带 {@code addFilters = false}，不创建方法级安全代理；
 * 这里的角色断言只证明「注解存在时 MVC 能走通」，真正的拒绝/放行由
 * {@code EndpointAuthorizationTest} 与 {@code AiCapabilityAnnotationConsistencyTest} 承担。</p>
 *
 * <p><b>为什么新增用例不用 {@code @WithMockUser}（12-10）：</b>
 * {@code @WithMockUser} 装入的 principal 是 Spring 的 {@code User}，而本端点声明的是
 * {@code @AuthenticationPrincipal JwtUserDetails currentUser}。类型不匹配且
 * {@code errorOnInvalidType=false} 时解析器**静默返回 null**，
 * {@code currentUser.hasRole("ADMIN")} 永远为 false，ADMIN 自动落线索分支根本不执行。
 * 所以新增的四条一律用 {@link #authenticateAs(String)} 把真实 {@code JwtUserDetails}
 * 写入 {@code SecurityContextHolder}（与 CopilotControllerTest / EmissionControllerTest 同法）。
 * 既有三条 {@code @WithMockUser} 用例保持不变（它们不涉及 principal 角色分支）。</p>
 */
@WebMvcTest(EnterpriseInferenceController.class)
@AutoConfigureMockMvc(addFilters = false)
@DisplayName("EnterpriseInferenceController Unit Tests")
class EnterpriseInferenceControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private EnterpriseInferenceService enterpriseInferenceService;

    @MockBean
    private JwtTokenProvider jwtTokenProvider;

    /**
     * 控制器 12-10 新增构造依赖：缺失会导致整个 {@code @WebMvcTest} 切片上下文起不来
     * （既有 3 条用例全红）。这不是可选项。
     */
    @MockBean
    private RegulatoryFindingService findingService;

    /**
     * 用例之间的 SecurityContext 必须隔离：上一条 ADMIN 用例的认证会污染下一条
     * THIRD_PARTY 用例，让「零写入」断言变成假绿（本类的技术前提）。
     */
    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 装入真实 {@code JwtUserDetails}，而不是 {@code @WithMockUser} 的 Spring {@code User}。
     * 只有这样 {@code @AuthenticationPrincipal JwtUserDetails} 才能解析出非空主体，
     * 方法体内的 {@code hasRole(...)} 分支才会真正执行（见类注释）。
     */
    private void authenticateAs(String role) {
        JwtUserDetails principal = JwtUserDetails.builder()
                .userId(1L)
                .username(role.toLowerCase() + "_user")
                .userType(role.equals("ENTERPRISE") ? 1 : 4)
                .roles(List.of(role))
                .enabled(true)
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null,
                        List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    /** at_risk 命中风险的推断响应（模型原始事实与 verdict 一致）。 */
    private EnterpriseInferenceResponse atRisk(Long enterpriseId) {
        return EnterpriseInferenceResponse.builder()
                .enterpriseId(enterpriseId)
                .complianceStatus("at_risk")
                .verdict("at_risk")
                .confidence(0.65)
                .anomalyScore(-0.3)
                .isAnomaly(true)
                .riskFactors(Collections.singletonList("credit_score_low"))
                .modelVersion("1.0.0")
                .build();
    }

    /**
     * {@code id} 在 {@code BaseEntity} 上，而 {@code RegulatoryFinding} 用的是 {@code @Builder}
     * 而非 {@code @SuperBuilder}——父类字段不进 builder，**不能**链式 {@code .id(7L)}。
     * 只能先 {@code build()} 再 {@code setId(7L)}。
     */
    private RegulatoryFinding findingWithId(long id) {
        RegulatoryFinding finding = RegulatoryFinding.builder()
                .enterpriseId(1L)
                .ruleCode(RegulatoryFinding.RULE_AI_COMPLIANCE_RISK)
                .severity(RegulatoryFinding.SEVERITY_HIGH)
                .evidence("[AI_INFERENCE period=" + LocalDate.now().getYear() + "] complianceStatus=at_risk")
                .resolved(false)
                .build();
        finding.setId(id);
        return finding;
    }

    private EnterpriseInferenceResponse compliant(Long enterpriseId) {
        return EnterpriseInferenceResponse.builder()
                .enterpriseId(enterpriseId)
                .complianceStatus("compliant")
                .confidence(0.92)
                .anomalyScore(0.15)
                .isAnomaly(false)
                .riskFactors(Collections.emptyList())
                .modelVersion("1.0.0")
                .build();
    }

    @Test
    @DisplayName("GET /predict/enterprise/{id}/inference - THIRD_PARTY 放行")
    @WithMockUser(roles = "THIRD_PARTY")
    void inferEnterprise_thirdParty_success() throws Exception {
        when(enterpriseInferenceService.inferEnterprise(eq(1L), any())).thenReturn(compliant(1L));

        mockMvc.perform(get("/predict/enterprise/1/inference")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.complianceStatus").value("compliant"))
                .andExpect(jsonPath("$.data.confidence").value(0.92))
                .andExpect(jsonPath("$.data.enterpriseId").value(1));

        verify(enterpriseInferenceService).inferEnterprise(eq(1L), any());
    }

    /**
     * 回归（监管闭环凭证）：`inferredAt` 必须作为**字符串**出现在响应体里。
     *
     * <p><b>为什么单独锁一次序列化</b>：{@code inferredAt} 是 {@code LocalDateTime}。
     * 只要 MVC 侧少了 JavaTimeModule（或有人把它关掉），Jackson 会把它序列化成
     * 数字数组 {@code [2026,12,1,10,0,0]}，前端 {@code formatDateTime} 会把它当字符串
     * 截断成一片乱码——凭证上的「推断时间」直接失效，而 {@code @WebMvcTest} 的
     * 其它断言（complianceStatus / confidence）全都照样通过，缺陷会被漏掉。</p>
     */
    @Test
    @DisplayName("GET /predict/enterprise/{id}/inference - inferredAt 以字符串回传（监管凭证可追溯）")
    @WithMockUser(roles = "THIRD_PARTY")
    void inferEnterprise_inferredAtSerializedAsString() throws Exception {
        EnterpriseInferenceResponse withTime = compliant(1L);
        withTime.setInferredAt(java.time.LocalDateTime.of(2026, 12, 1, 10, 0, 0));
        when(enterpriseInferenceService.inferEnterprise(eq(1L), any())).thenReturn(withTime);

        mockMvc.perform(get("/predict/enterprise/1/inference")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inferredAt").isString())
                .andExpect(jsonPath("$.data.inferredAt").value("2026-12-01T10:00:00"));
    }

    @Test
    @DisplayName("GET /predict/enterprise/{id}/inference - ADMIN 放行")
    @WithMockUser(roles = "ADMIN")
    void inferEnterprise_adminRole_allowed() throws Exception {
        when(enterpriseInferenceService.inferEnterprise(eq(2L), any()))
                .thenReturn(EnterpriseInferenceResponse.builder()
                        .enterpriseId(2L)
                        .complianceStatus("at_risk")
                        .confidence(0.65)
                        .anomalyScore(-0.3)
                        .isAnomaly(true)
                        .riskFactors(Collections.singletonList("Low credit score"))
                        .modelVersion("1.0.0")
                        .build());

        mockMvc.perform(get("/predict/enterprise/2/inference")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.complianceStatus").value("at_risk"));
    }

    @Test
    @DisplayName("GET /predict/enterprise/{id}/inference - 路径变量原样透传为 Enterprise.id")
    @WithMockUser(roles = "THIRD_PARTY")
    void inferEnterprise_pathVariableIsEnterpriseId() throws Exception {
        when(enterpriseInferenceService.inferEnterprise(eq(42L), any())).thenReturn(compliant(42L));

        mockMvc.perform(get("/predict/enterprise/42/inference")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enterpriseId").value(42));

        verify(enterpriseInferenceService).inferEnterprise(eq(42L), any());
    }

    // ==================== 12-10：ADMIN 推断即落线索（G-12-2） ====================

    /**
     * 本用例是整套编排的**阳性对照**：若 {@code @AuthenticationPrincipal} 解析失败
     * （principal 为 null），{@code hasRole("ADMIN")} 为 false → 不落库 →
     * {@code findingId} 不出现 → 断言与 {@code verify} 双双失败。
     * 因此它「红到编排落地」同时证明 ADMIN 分支真的被执行过。
     */
    @Test
    @DisplayName("GET /predict/enterprise/{id}/inference - ADMIN 命中风险自动落线索并回填 findingId")
    void inferEnterprise_adminRiskHit_recordsFinding() throws Exception {
        authenticateAs("ADMIN");
        when(enterpriseInferenceService.inferEnterprise(eq(1L), any())).thenReturn(atRisk(1L));
        when(findingService.recordFromInference(eq(1L), any(), eq(LocalDate.now().getYear())))
                .thenReturn(Optional.of(findingWithId(7L)));

        mockMvc.perform(get("/predict/enterprise/1/inference")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.findingId").value(7));

        verify(findingService).recordFromInference(eq(1L), any(), eq(LocalDate.now().getYear()));
    }

    /**
     * 防 false-green：只断言「没有写入」在 principal 解析失败时也成立，那就什么都没证明。
     * 因此这里必须同时断言控制器**确实拿到了**带 THIRD_PARTY 角色的 {@code JwtUserDetails}。
     * 只有「主体已正确解析 + 仍未写入」才等于只读边界成立（T-12-39）。
     *
     * <p>{@code EnterpriseInferenceResponse} 没有 {@code @JsonInclude(NON_NULL)}
     * （只有外层 {@code ApiResponse} 有），因此 {@code findingId=null} 会被**序列化出来**，
     * 必须用 {@code value(nullValue())} 而不是 {@code doesNotExist()}。</p>
     */
    @Test
    @DisplayName("GET /predict/enterprise/{id}/inference - THIRD_PARTY 命中风险但零写入（只读）")
    void inferEnterprise_thirdParty_noFindingRecorded() throws Exception {
        authenticateAs("THIRD_PARTY");
        when(enterpriseInferenceService.inferEnterprise(eq(1L), any())).thenReturn(atRisk(1L));

        mockMvc.perform(get("/predict/enterprise/1/inference")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.complianceStatus").value("at_risk"))
                .andExpect(jsonPath("$.data.findingId").value(nullValue()));

        // 阳性断言：主体确实解析成了 THIRD_PARTY，否则「零写入」是空转假绿
        verify(enterpriseInferenceService).inferEnterprise(eq(1L),
                argThat(u -> u != null && u.hasRole("THIRD_PARTY")));
        verifyNoInteractions(findingService);
    }

    /**
     * 合规企业看推断必须仍是 200：落线索是附加动作，未命中由 service 裁决，
     * 控制器不得把 {@code Optional.empty()} 变成 4xx（T-12-41）。
     * 同时 {@code verify} 证明 ADMIN 分支**真的进入过** service，未命中不是「编排被跳过」。
     */
    @Test
    @DisplayName("GET /predict/enterprise/{id}/inference - ADMIN 合规企业返回 200 且无线索")
    void inferEnterprise_adminCompliant_noFindingNoError() throws Exception {
        authenticateAs("ADMIN");
        when(enterpriseInferenceService.inferEnterprise(eq(1L), any())).thenReturn(compliant(1L));
        when(findingService.recordFromInference(eq(1L), any(), anyInt()))
                .thenReturn(Optional.empty());

        mockMvc.perform(get("/predict/enterprise/1/inference")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.complianceStatus").value("compliant"))
                .andExpect(jsonPath("$.data.findingId").value(nullValue()));

        verify(findingService).recordFromInference(eq(1L), any(), anyInt());
    }

    /**
     * 降级推断不得生成线索（T-12-10）：modelVersion=fallback 时 service 返回
     * {@code Optional.empty()}，控制器只能放过，且响应仍为 200。
     * {@code verify} 同样证明 ADMIN 分支被执行过。
     */
    @Test
    @DisplayName("GET /predict/enterprise/{id}/inference - ADMIN 降级推断不产生线索且不报错")
    void inferEnterprise_adminDegraded_noFinding() throws Exception {
        authenticateAs("ADMIN");
        when(enterpriseInferenceService.inferEnterprise(eq(1L), any()))
                .thenReturn(EnterpriseInferenceResponse.builder()
                        .enterpriseId(1L)
                        .complianceStatus("unknown")
                        .verdict("unknown")
                        .confidence(0.0)
                        .anomalyScore(0.0)
                        .isAnomaly(false)
                        .riskFactors(List.of())
                        .modelVersion("fallback")
                        .build());
        when(findingService.recordFromInference(eq(1L), any(), anyInt()))
                .thenReturn(Optional.empty());

        mockMvc.perform(get("/predict/enterprise/1/inference")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.findingId").value(nullValue()));

        verify(findingService).recordFromInference(eq(1L), any(), anyInt());
    }

    /** 回填的是线索 id，不是 enterpriseId；这条锁住 {@code setFindingId(f.getId())} 的语义。 */
    @Test
    @DisplayName("GET /predict/enterprise/{id}/inference - findingId 回填线索主键而非企业 id")
    void inferEnterprise_adminRiskHit_findingIdIsFindingPk() throws Exception {
        authenticateAs("ADMIN");
        when(enterpriseInferenceService.inferEnterprise(eq(1L), any())).thenReturn(atRisk(1L));
        when(findingService.recordFromInference(eq(1L), any(), anyInt()))
                .thenReturn(Optional.of(findingWithId(99L)));

        String body = mockMvc.perform(get("/predict/enterprise/1/inference")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertEquals(true, body.contains("\"findingId\":99"),
                "findingId 应为线索主键 99，实际响应: " + body);
    }
}
