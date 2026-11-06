package com.oaiss.chain.controller;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.Collections;

import com.oaiss.chain.dto.EnterpriseInferenceResponse;
import com.oaiss.chain.security.JwtTokenProvider;
import com.oaiss.chain.service.ml.EnterpriseInferenceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

/**
 * EnterpriseInferenceController 切片测试。
 *
 * <p>切片带 {@code addFilters = false}，不创建方法级安全代理；
 * 这里的角色断言只证明「注解存在时 MVC 能走通」，真正的拒绝/放行由
 * {@code EndpointAuthorizationTest} 与 {@code AiCapabilityAnnotationConsistencyTest} 承担。</p>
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
}
