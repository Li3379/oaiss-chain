package com.oaiss.chain.controller;

import com.oaiss.chain.dto.EnterpriseInfoResponse;
import com.oaiss.chain.entity.EnterpriseQualification;
import com.oaiss.chain.entity.QuotaTransaction;
import com.oaiss.chain.repository.QuotaTransactionRepository;
import com.oaiss.chain.security.JwtTokenProvider;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.EnterpriseQualificationService;
import com.oaiss.chain.service.EnterpriseService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(EnterpriseController.class)
@AutoConfigureMockMvc(addFilters = false)
@DisplayName("EnterpriseController unit tests")
class EnterpriseControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private EnterpriseService enterpriseService;

    @MockBean
    private EnterpriseQualificationService enterpriseQualificationService;

    /**
     * 新端点注入了 QuotaTransactionRepository。@WebMvcTest 切片只装 Controller 与其依赖，
     * 漏这个 bean 时是整个上下文起不来（不是某条用例失败），因此必须显式 mock。
     */
    @MockBean
    private QuotaTransactionRepository quotaTransactionRepository;

    @MockBean
    private JwtTokenProvider jwtTokenProvider;

    private void setAuthentication() {
        JwtUserDetails user = JwtUserDetails.builder()
                .userId(1L)
                .username("enterprise")
                .enterpriseId(88L)
                .roles(List.of("ENTERPRISE"))
                .enabled(true)
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities())
        );
    }

    @Test
    @DisplayName("GET /enterprise/admission/my should throw when enterpriseId is null")
    void getMyAdmission_shouldThrowWhenEnterpriseIdIsNull() throws Exception {
        JwtUserDetails userNoEnterprise = JwtUserDetails.builder()
                .userId(2L)
                .username("enterprise_no_id")
                .enterpriseId(null)
                .roles(List.of("ENTERPRISE"))
                .enabled(true)
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userNoEnterprise, null, userNoEnterprise.getAuthorities())
        );

        mockMvc.perform(get("/enterprise/admission/my")
                        .principal(() -> "enterprise_no_id"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001));
    }

    @Test
    @DisplayName("GET /enterprise/admission/my should return admissions")
    void getMyAdmission_shouldReturnAdmissions() throws Exception {
        setAuthentication();
        EnterpriseQualification admission = EnterpriseQualification.builder()
                .enterpriseId(88L)
                .certificateNo("EA-001")
                .build();
        when(enterpriseQualificationService.getMyCertificate(88L)).thenReturn(List.of(admission));

        mockMvc.perform(get("/enterprise/admission/my")
                        .principal(() -> "enterprise"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].certificateNo").value("EA-001"));
    }

    @Test
    @DisplayName("GET /enterprise/info should return current enterprise info")
    void getEnterpriseInfo_shouldReturnEnterpriseInfo() throws Exception {
        setAuthentication();
        EnterpriseInfoResponse enterprise = EnterpriseInfoResponse.builder()
                .enterpriseName("测试企业")
                .carbonTradable(new java.math.BigDecimal("74.50"))
                .build();
        when(enterpriseService.getEnterpriseInfo(1L)).thenReturn(enterprise);

        mockMvc.perform(get("/enterprise/info")
                        .principal(() -> "enterprise"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enterpriseName").value("测试企业"))
                .andExpect(jsonPath("$.data.carbonTradable").value(74.50));
    }

    @Test
    @DisplayName("GET /enterprise/quota should return quota info")
    void getQuotaInfo_shouldReturnQuotaInfo() throws Exception {
        setAuthentication();
        when(enterpriseService.getQuotaInfo(1L)).thenReturn(Map.of("totalQuota", 1000, "availableQuota", 600));

        mockMvc.perform(get("/enterprise/quota")
                        .principal(() -> "enterprise"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalQuota").value(1000))
                .andExpect(jsonPath("$.data.availableQuota").value(600));
    }

    @Test
    @DisplayName("PUT /enterprise/contact should delegate update")
    void updateContact_shouldDelegateUpdate() throws Exception {
        setAuthentication();
        mockMvc.perform(put("/enterprise/contact")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contactPerson\":\"张三\",\"contactPhone\":\"13800138000\"}")
                        .principal(() -> "enterprise"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("联系方式更新成功"));

        verify(enterpriseService).updateContact(eq(1L), eq("张三"), eq("13800138000"));
    }

    @Test
    @DisplayName("GET /enterprise/{id} should return public enterprise info")
    void getEnterpriseById_shouldReturnEnterprise() throws Exception {
        EnterpriseInfoResponse enterprise = EnterpriseInfoResponse.builder()
                .enterpriseName("公开企业")
                .build();
        when(enterpriseService.getEnterpriseById(5L)).thenReturn(enterprise);

        mockMvc.perform(get("/enterprise/5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enterpriseName").value("公开企业"));
    }

    // ==================== 配额流水（只读对账端点） ====================

    @Test
    @DisplayName("GET /enterprise/quota/transactions 用 JWT 的 enterpriseId 查询本企业流水")
    void getQuotaTransactions_usesEnterpriseIdFromJwt() throws Exception {
        setAuthentication();
        QuotaTransaction row = QuotaTransaction.builder()
                .txNo("QT202611030001")
                .enterpriseId(88L)
                .changeType("INCREASE")
                .amount(new BigDecimal("50.0000"))
                .tradableBefore(new BigDecimal("10.0000"))
                .tradableAfter(new BigDecimal("60.0000"))
                .build();
        when(quotaTransactionRepository.findByEnterpriseIdAndDeletedFalseOrderByCreatedAtDesc(
                eq(88L), any(PageRequest.class)))
                .thenReturn(new PageImpl<>(List.of(row), PageRequest.of(0, 20), 1));

        mockMvc.perform(get("/enterprise/quota/transactions")
                        .principal(() -> "enterprise"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].txNo").value("QT202611030001"))
                .andExpect(jsonPath("$.data.content[0].tradableBefore").value(10.0))
                .andExpect(jsonPath("$.data.content[0].tradableAfter").value(60.0));

        // 端点不接受 enterpriseId 入参，身份只能来自 JWT——结构上无法读他企业账本
        verify(quotaTransactionRepository)
                .findByEnterpriseIdAndDeletedFalseOrderByCreatedAtDesc(eq(88L), any(PageRequest.class));
    }

    @Test
    @DisplayName("GET /enterprise/quota/transactions 把 size 夹到 100，避免一次拉全表")
    void getQuotaTransactions_clampsPageSize() throws Exception {
        setAuthentication();
        when(quotaTransactionRepository.findByEnterpriseIdAndDeletedFalseOrderByCreatedAtDesc(
                eq(88L), any(PageRequest.class)))
                .thenReturn(new PageImpl<>(List.of()));

        mockMvc.perform(get("/enterprise/quota/transactions")
                        .param("page", "1")
                        .param("size", "5000")
                        .principal(() -> "enterprise"))
                .andExpect(status().isOk());

        verify(quotaTransactionRepository)
                .findByEnterpriseIdAndDeletedFalseOrderByCreatedAtDesc(eq(88L), eq(PageRequest.of(0, 100)));
    }

    @Test
    @DisplayName("GET /enterprise/quota/transactions 在 enterpriseId 为空时返回 400，不触达 Repository")
    void getQuotaTransactions_rejectsNonEnterprisePrincipal() throws Exception {
        JwtUserDetails userNoEnterprise = JwtUserDetails.builder()
                .userId(2L)
                .username("enterprise_no_id")
                .enterpriseId(null)
                .roles(List.of("ENTERPRISE"))
                .enabled(true)
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userNoEnterprise, null, userNoEnterprise.getAuthorities())
        );

        mockMvc.perform(get("/enterprise/quota/transactions")
                        .principal(() -> "enterprise_no_id"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001));

        verify(quotaTransactionRepository, never())
                .findByEnterpriseIdAndDeletedFalseOrderByCreatedAtDesc(any(), any());
    }
}
