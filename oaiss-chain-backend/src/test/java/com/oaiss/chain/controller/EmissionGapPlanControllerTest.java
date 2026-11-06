package com.oaiss.chain.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.EmissionGapPlanRequest;
import com.oaiss.chain.dto.EmissionGapPlanResponse;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.security.JwtTokenProvider;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.CarbonPredictionService;
import com.oaiss.chain.service.EmissionGapPlanService;
import com.oaiss.chain.service.EmissionRatingService;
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
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /emission/gap-plan} 控制器测试。
 *
 * <p>归属边界（T-12-01）：端点不接受 enterpriseId，企业主键恒由 JWT 解析；
 * 请求体即使塞入 enterpriseId 也只是被反序列化忽略的多余字段。</p>
 *
 * <p>注意：本类是 {@code @WebMvcTest + addFilters=false} 切片，不加载方法级安全，
 * 因此 {@code @PreAuthorize} 只以反射断言其「声明存在」；
 * 真正的拒绝行为由 {@code EndpointAuthorizationTest} 在启用 Method Security 的上下文中断言。</p>
 */
@WebMvcTest(controllers = EmissionController.class)
@AutoConfigureMockMvc(addFilters = false)
class EmissionGapPlanControllerTest {

    private static final long TOKEN_USER_ID = 7L;
    private static final long RESOLVED_ENTERPRISE_ID = 42L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private EmissionRatingService ratingService;

    @MockBean
    private CarbonPredictionService predictionService;

    @MockBean
    private EmissionGapPlanService gapPlanService;

    @MockBean
    private EnterpriseRepository enterpriseRepository;

    @MockBean
    private JwtTokenProvider jwtTokenProvider;

    private JwtUserDetails authenticateEnterprise(long userId) {
        JwtUserDetails user = JwtUserDetails.builder()
                .userId(userId)
                .username("enterprise_user")
                .userType(1)
                .roles(List.of("ENTERPRISE"))
                .enterpriseId(RESOLVED_ENTERPRISE_ID)
                .enabled(true)
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null,
                        List.of(new SimpleGrantedAuthority("ROLE_ENTERPRISE"))));
        return user;
    }

    private Enterprise enterprise(long id) {
        Enterprise enterprise = new Enterprise();
        enterprise.setId(id);
        return enterprise;
    }

    private EmissionGapPlanResponse sampleResponse(int forecastYear) {
        return EmissionGapPlanResponse.builder()
                .enterpriseId(RESOLVED_ENTERPRISE_ID)
                .forecastYear(forecastYear)
                .coverageDays(164)
                .windowDays(365)
                .annualized(true)
                .source("model")
                .hasShortfall(true)
                .build();
    }

    @Test
    @DisplayName("POST /emission/gap-plan 透传 service 的 source 与 forecastYear")
    void gapPlan_passesThroughServiceResult() throws Exception {
        authenticateEnterprise(TOKEN_USER_ID);
        int forecastYear = LocalDate.now().getYear() + 1;
        when(enterpriseRepository.findByUserIdAndDeletedFalse(TOKEN_USER_ID))
                .thenReturn(Optional.of(enterprise(RESOLVED_ENTERPRISE_ID)));
        when(gapPlanService.plan(eq(RESOLVED_ENTERPRISE_ID), any()))
                .thenReturn(sampleResponse(forecastYear));

        EmissionGapPlanRequest request = new EmissionGapPlanRequest();
        request.setPredictMonths(12);

        mockMvc.perform(post("/emission/gap-plan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.source").value("model"))
                .andExpect(jsonPath("$.data.forecastYear").value(forecastYear));

        verify(gapPlanService).plan(eq(RESOLVED_ENTERPRISE_ID), eq(12));
    }

    @Test
    @DisplayName("企业身份解析不到企业记录 → 4004，不是 500")
    void gapPlan_unknownEnterprise_returns4004() throws Exception {
        authenticateEnterprise(TOKEN_USER_ID);
        when(enterpriseRepository.findByUserIdAndDeletedFalse(TOKEN_USER_ID))
                .thenReturn(Optional.empty());

        mockMvc.perform(post("/emission/gap-plan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"predictMonths\":12}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(4004));

        verify(gapPlanService, never()).plan(any(), any());
    }

    @Test
    @DisplayName("请求体里的 enterpriseId 被忽略：service 收到的是 token 解析出的企业主键")
    void gapPlan_ignoresEnterpriseIdInRequestBody() throws Exception {
        authenticateEnterprise(TOKEN_USER_ID);
        when(enterpriseRepository.findByUserIdAndDeletedFalse(TOKEN_USER_ID))
                .thenReturn(Optional.of(enterprise(RESOLVED_ENTERPRISE_ID)));
        when(gapPlanService.plan(any(), any()))
                .thenReturn(sampleResponse(LocalDate.now().getYear() + 1));

        // 尝试越权指定他人企业
        mockMvc.perform(post("/emission/gap-plan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"predictMonths\":12,\"enterpriseId\":9999}"))
                .andExpect(status().isOk());

        verify(gapPlanService).plan(eq(RESOLVED_ENTERPRISE_ID), eq(12));
        verify(gapPlanService, never()).plan(eq(9999L), any());
    }

    @Test
    @DisplayName("gapPlan 有且只有一个 @PreAuthorize，角色含 ENTERPRISE 与 ADMIN")
    void gapPlan_declaresExplicitAuthorization() throws Exception {
        java.lang.reflect.Method method = EmissionController.class.getMethod(
                "gapPlan", EmissionGapPlanRequest.class, JwtUserDetails.class);

        org.springframework.security.access.prepost.PreAuthorize[] annotations =
                method.getAnnotationsByType(org.springframework.security.access.prepost.PreAuthorize.class);

        assertEquals(1, annotations.length, "gapPlan 必须且只能有一个 @PreAuthorize");
        String value = annotations[0].value();
        assertNotNull(value);
        assertEquals(true, value.contains("ENTERPRISE") && value.contains("ADMIN"),
                "角色应含 ENTERPRISE 与 ADMIN，实际: " + value);
    }
}