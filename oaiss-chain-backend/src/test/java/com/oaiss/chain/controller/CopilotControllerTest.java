package com.oaiss.chain.controller;

import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.repository.AuctionOrderRepository;
import com.oaiss.chain.repository.CarbonNeutralProjectRepository;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.TradeAuditRepository;
import com.oaiss.chain.repository.TransactionRepository;
import com.oaiss.chain.security.JwtTokenProvider;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.CopilotContextService;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CopilotController 切片测试。
 *
 * <p>本测试装配<b>真实</b>的 {@link CopilotContextService}（{@code @Import}），
 * 一次请求会真正穿过 controller → service → repository（mock）→ JSON，
 * 而不是只断言 mock 被调用。归属规则若写错，这里会直接红。</p>
 *
 * <p>切片带 {@code addFilters = false}，不会创建方法级安全代理——
 * 「注解真的生效」由 {@code EndpointAuthorizationTest} 承担。</p>
 */
@WebMvcTest(CopilotController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(CopilotContextService.class)
@DisplayName("CopilotController unit tests")
class CopilotControllerTest {

    private static final String CONTEXT_URL = "/copilot/context";

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private WebClient mlWebClient;

    /** WebClient 链式调用各环节的 mock；@BeforeEach 串起来后既可用于打桩也可用于 verify */
    private WebClient.RequestBodyUriSpec uriSpec;
    private WebClient.RequestBodySpec bodySpec;
    private WebClient.RequestHeadersSpec<?> headersSpec;
    private WebClient.ResponseSpec responseSpec;

    @MockBean
    private JwtTokenProvider jwtTokenProvider;

    @MockBean
    private CarbonReportRepository carbonReportRepository;

    @MockBean
    private EnterpriseRepository enterpriseRepository;

    @MockBean
    private TransactionRepository transactionRepository;

    @MockBean
    private AuctionOrderRepository auctionOrderRepository;

    @MockBean
    private CarbonNeutralProjectRepository carbonNeutralProjectRepository;

    @MockBean
    private TradeAuditRepository tradeAuditRepository;

    private JwtUserDetails enterpriseUser;
    private JwtUserDetails reviewer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // 手动串起 WebClient 的链式调用：Mockito 的深桩每次调用都会新建子 mock，
        // 无法在 verify 阶段还原出实际传入的载荷。
        uriSpec = mock(WebClient.RequestBodyUriSpec.class);
        bodySpec = mock(WebClient.RequestBodySpec.class);
        headersSpec = mock(WebClient.RequestHeadersSpec.class);
        responseSpec = mock(WebClient.ResponseSpec.class);
        when(mlWebClient.post()).thenReturn(uriSpec);
        when(uriSpec.uri(anyString())).thenReturn(bodySpec);
        when(bodySpec.bodyValue(any())).thenReturn((WebClient.RequestHeadersSpec) headersSpec);
        when(headersSpec.retrieve()).thenReturn(responseSpec);

        enterpriseUser = JwtUserDetails.builder()
                .userId(10L)
                .username("enterprise001")
                .userType(1)
                .roles(List.of("ENTERPRISE"))
                .enterpriseId(1L)
                .enabled(true)
                .build();
        reviewer = JwtUserDetails.builder()
                .userId(20L)
                .username("reviewer001")
                .userType(2)
                .roles(List.of("REVIEWER"))
                .enabled(true)
                .build();
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    /**
     * 注入带 JwtUserDetails 主体的认证。
     *
     * <p>必须在请求前直接写入 {@link SecurityContextHolder}：切片带
     * {@code addFilters = false}，没有 JWT 过滤器把 token 解析成主体，
     * {@code @AuthenticationPrincipal} 只会从当前 SecurityContext 取。</p>
     */
    private void authenticateAs(JwtUserDetails user) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null,
                        user.getRoles().stream()
                                .map(r -> new SimpleGrantedAuthority("ROLE_" + r))
                                .toList()));
    }

    private Enterprise enterprise(Long id, Long userId, String name) {
        return Enterprise.builder()
                .userId(userId)
                .enterpriseName(name)
                .creditCode("91310000TEST" + id)
                .build();
    }

    private CarbonReport report(Long id, Long enterpriseId, int status, String reportNo) {
        CarbonReport report = CarbonReport.builder()
                .reportNo(reportNo)
                .enterpriseId(enterpriseId)
                .submitterId(10L)
                .accountingPeriod("2024")
                .title("2024 年度碳排放报告")
                .reportType(2)
                .emissionData("{}")
                .totalEmission(new BigDecimal("1234.5678"))
                .scope1Emission(new BigDecimal("800.0000"))
                .scope2Emission(new BigDecimal("434.5678"))
                .status(status)
                .build();
        report.setId(id);
        return report;
    }

    @Test
    @DisplayName("GET /copilot/context REPORT - 企业读本企业报告返回服务端摘要")
    void context_report_ownEnterpriseReturnsServerSummary() throws Exception {
        Enterprise owner = enterprise(1L, 10L, "示例碳业");
        owner.setId(1L);
        CarbonReport own = report(100L, 1L, 3, "RPT-2024-0001");

        when(enterpriseRepository.findByUserId(10L)).thenReturn(Optional.of(owner));
        when(carbonReportRepository.findByIdAndDeletedFalse(100L)).thenReturn(Optional.of(own));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(owner));
        authenticateAs(enterpriseUser);

        mockMvc.perform(get(CONTEXT_URL)
                        .param("page", "carbon-report-detail")
                        .param("entityType", "REPORT")
                        .param("entityId", "100")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.page").value("carbon-report-detail"))
                .andExpect(jsonPath("$.data.entityType").value("REPORT"))
                .andExpect(jsonPath("$.data.entityId").value(100))
                .andExpect(jsonPath("$.data.label").value("2024 年度碳排放报告"))
                .andExpect(jsonPath("$.data.statusCode").value(3))
                .andExpect(jsonPath("$.data.statusText").value("审核通过"))
                .andExpect(jsonPath("$.data.capabilities").isArray())
                .andExpect(jsonPath("$.data.capabilities", hasSize(4)))
                .andExpect(jsonPath("$.data.summary.reportNo").value("RPT-2024-0001"))
                .andExpect(jsonPath("$.data.summary.totalEmission").value(1234.5678))
                .andExpect(jsonPath("$.data.summary.enterpriseName").value("示例碳业"));
    }

    @Test
    @DisplayName("GET /copilot/context REPORT - 企业读他人报告 403/2004 且不泄露实体内容")
    void context_report_otherEnterpriseIsDenied() throws Exception {
        Enterprise mine = enterprise(1L, 10L, "示例碳业");
        mine.setId(1L);
        CarbonReport others = report(200L, 99L, 3, "RPT-SECRET-9999");

        when(enterpriseRepository.findByUserId(10L)).thenReturn(Optional.of(mine));
        when(carbonReportRepository.findByIdAndDeletedFalse(200L)).thenReturn(Optional.of(others));
        authenticateAs(enterpriseUser);

        mockMvc.perform(get(CONTEXT_URL)
                        .param("entityType", "REPORT")
                        .param("entityId", "200")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(2004))
                .andExpect(content().string(not(containsString("RPT-SECRET-9999"))))
                .andExpect(content().string(not(containsString("1234.5678"))));
    }

    // ==================== report-analysis：服务端取数 + 归属校验（T-11-05 / D-09） ====================

    private void stubMlForward(String answer) {
        when(responseSpec.bodyToMono(Map.class))
                .thenReturn(Mono.just(Map.of("answer", answer)));
    }

    @Test
    @DisplayName("report-analysis 带 report_id：用服务端排放数值覆盖浏览器上报值")
    @SuppressWarnings("unchecked")
    void reportAnalysis_withReportId_overridesBrowserSuppliedNumbers() throws Exception {
        Enterprise owner = enterprise(1L, 10L, "示例碳业");
        owner.setId(1L);
        CarbonReport own = report(100L, 1L, 3, "RPT-2024-0001");
        own.setAccountingPeriod("2024-Q1");

        when(enterpriseRepository.findByUserId(10L)).thenReturn(Optional.of(owner));
        when(carbonReportRepository.findByIdAndDeletedFalse(100L)).thenReturn(Optional.of(own));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(owner));
        stubMlForward("ok");
        authenticateAs(enterpriseUser);

        String body = """
                {"report_id":100,"total_emission":999999,"scope1_emission":1,
                 "scope2_emission":2,"enterprise_name":"伪造企业",
                 "accounting_period":"1999","emission_details":[{"forged":true}]}
                """;

        mockMvc.perform(post("/copilot/report-analysis")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(uriSpec).uri("/copilot/report-analysis");
        verify(bodySpec).bodyValue(captor.capture());
        Map<String, Object> forwarded = captor.getValue();

        assertThat(forwarded.get("total_emission"))
                .as("浏览器上报的排放总量必须被服务端值覆盖")
                .isEqualTo(new BigDecimal("1234.5678"));
        assertThat(forwarded.get("scope1_emission")).isEqualTo(new BigDecimal("800.0000"));
        assertThat(forwarded.get("scope2_emission")).isEqualTo(new BigDecimal("434.5678"));
        assertThat(forwarded.get("enterprise_name")).isEqualTo("示例碳业");
        assertThat(forwarded.get("accounting_period")).isEqualTo("2024-Q1");
        // CR-02：带 report_id 时明细一律摘除——服务端不下发同构结构，
        // 留着就等于允许浏览器用自造明细污染诊断叙述。
        assertThat(forwarded).doesNotContainKey("emission_details");
        assertThat(forwarded.get("report_id")).isEqualTo(100);
    }

    @Test
    @DisplayName("report-analysis 带他人 report_id：403/2004 且 ML 零调用")
    void reportAnalysis_otherReport_isDeniedBeforeCallingMl() throws Exception {
        Enterprise mine = enterprise(1L, 10L, "示例碳业");
        mine.setId(1L);
        when(enterpriseRepository.findByUserId(10L)).thenReturn(Optional.of(mine));
        when(carbonReportRepository.findByIdAndDeletedFalse(200L))
                .thenReturn(Optional.of(report(200L, 99L, 3, "RPT-SECRET-9999")));
        authenticateAs(enterpriseUser);

        mockMvc.perform(post("/copilot/report-analysis")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"report_id\":\"200\",\"total_emission\":1}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(2004))
                .andExpect(content().string(not(containsString("RPT-SECRET-9999"))));

        verify(mlWebClient, never()).post();
    }

    @Test
    @DisplayName("report-analysis 带非数字 report_id：拒绝且 ML 零调用（CR-01 绕过路径）")
    void reportAnalysis_nonNumericReportId_isRejectedBeforeCallingMl() throws Exception {
        stubMlForward("ok");
        authenticateAs(enterpriseUser);

        // ML 侧 report_id 声明为 Any，若不在这里拒绝，字符串形式会跳过
        // 归属校验与全部数值覆盖，直接把伪造的 total_emission 送到 ML。
        String body = "{\"report_id\":\"RPT-2024-0001\",\"total_emission\":999999}";

        mockMvc.perform(post("/copilot/report-analysis")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001));

        verify(mlWebClient, never()).post();
        verifyNoInteractions(carbonReportRepository);
    }

    @Test
    @DisplayName("report-analysis 带 report_id：desulf_emission 由服务端 emissionData 覆盖（CR-02）")
    @SuppressWarnings("unchecked")
    void reportAnalysis_overridesDesulfEmissionFromServerData() throws Exception {
        Enterprise owner = enterprise(1L, 10L, "示例碳业");
        owner.setId(1L);
        CarbonReport own = report(101L, 1L, 3, "RPT-2024-0001");
        own.setTotalEmission(new BigDecimal("100.0000"));
        own.setScope1Emission(new BigDecimal("60.0000"));
        own.setScope2Emission(new BigDecimal("40.0000"));
        own.setEmissionData("{\"desulf\":12.3456,\"transmissionLoss\":1,\"sf6\":0}");
        own.setAccountingPeriod("2024-Q1");

        when(enterpriseRepository.findByUserId(10L)).thenReturn(Optional.of(owner));
        when(carbonReportRepository.findByIdAndDeletedFalse(101L)).thenReturn(Optional.of(own));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(owner));
        stubMlForward("ok");
        authenticateAs(enterpriseUser);

        String body = "{\"report_id\":101,\"total_emission\":1,\"desulf_emission\":987654}";

        mockMvc.perform(post("/copilot/report-analysis")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(bodySpec).bodyValue(captor.capture());
        assertThat(captor.getValue().get("desulf_emission"))
                .as("脱硫排放必须取服务端 emissionData.desulf，而非浏览器上报值")
                .isEqualTo(new BigDecimal("12.3456"));
    }

    @Test
    @DisplayName("report-analysis 不带 report_id：原载荷原样转发（向后兼容）")
    @SuppressWarnings("unchecked")
    void reportAnalysis_withoutReportId_forwardsPayloadUnchanged() throws Exception {
        stubMlForward("ok");
        authenticateAs(enterpriseUser);

        String body = "{\"total_emission\":42,\"scope1_emission\":7,\"emission_details\":[]}";

        mockMvc.perform(post("/copilot/report-analysis")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(uriSpec).uri("/copilot/report-analysis");
        verify(bodySpec).bodyValue(captor.capture());
        assertThat(captor.getValue()).containsEntry("total_emission", 42)
                .containsEntry("scope1_emission", 7);
        verifyNoInteractions(carbonReportRepository);
    }

    @Test
    @DisplayName("GET /copilot/context REPORT - 审核员读队列外状态(3) 403/2004")
    void context_report_reviewerOutOfQueueIsDenied() throws Exception {
        CarbonReport approved = report(300L, 1L, 3, "RPT-2024-0003");
        when(carbonReportRepository.findByIdAndDeletedFalse(300L)).thenReturn(Optional.of(approved));
        authenticateAs(reviewer);

        mockMvc.perform(get(CONTEXT_URL)
                        .param("entityType", "REPORT")
                        .param("entityId", "300")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(2004));
    }

    @Test
    @DisplayName("GET /copilot/status - 透传 ML 服务状态返回")
    @SuppressWarnings("unchecked")
    void status_returnsMlStatus() throws Exception {
        WebClient.RequestHeadersUriSpec getUriSpec = mock(WebClient.RequestHeadersUriSpec.class);
        WebClient.RequestHeadersSpec getHeadersSpec = mock(WebClient.RequestHeadersSpec.class);
        WebClient.ResponseSpec getResponseSpec = mock(WebClient.ResponseSpec.class);

        when(mlWebClient.get()).thenReturn(getUriSpec);
        when(getUriSpec.uri("/copilot/status")).thenReturn(getHeadersSpec);
        when(getHeadersSpec.retrieve()).thenReturn(getResponseSpec);
        when(getResponseSpec.bodyToMono(Map.class)).thenReturn(Mono.just(Map.of(
                "external_llm_configured", true,
                "provider", "external_billing_llm",
                "active_model", "qwen-plus"
        )));

        authenticateAs(enterpriseUser);

        mockMvc.perform(get("/copilot/status")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.provider").value("external_billing_llm"))
                .andExpect(jsonPath("$.data.active_model").value("qwen-plus"));
    }

    @Test
    @DisplayName("GET /copilot/status - ML 服务不可达时返回优雅降级状态")
    @SuppressWarnings("unchecked")
    void status_whenMlUnreachable_returnsFallback() throws Exception {
        WebClient.RequestHeadersUriSpec getUriSpec = mock(WebClient.RequestHeadersUriSpec.class);
        WebClient.RequestHeadersSpec getHeadersSpec = mock(WebClient.RequestHeadersSpec.class);
        WebClient.ResponseSpec getResponseSpec = mock(WebClient.ResponseSpec.class);

        when(mlWebClient.get()).thenReturn(getUriSpec);
        when(getUriSpec.uri("/copilot/status")).thenReturn(getHeadersSpec);
        when(getHeadersSpec.retrieve()).thenReturn(getResponseSpec);
        when(getResponseSpec.bodyToMono(Map.class)).thenReturn(Mono.error(new RuntimeException("Connection refused")));

        authenticateAs(enterpriseUser);

        mockMvc.perform(get("/copilot/status")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.llm_configured").value(false))
                .andExpect(jsonPath("$.data.primary_backend").value("rule_engine"));
    }

    @Test
    @DisplayName("POST /copilot/procurement-advice - ML 401 时回 502/6000，而不是 500/1000 的「系统故障」")
    void procurementAdvice_whenMlRejectsSecret_returns6000NotSystemError() throws Exception {
        // ML 侧密钥不匹配：forward 把 401 翻成 502 ResponseStatusException。
        // 全局处理器若没有 ResponseStatusException 分支，这条异常会落进兜底 500 + 1000，
        // 交易页自动触发的非阻塞 AI 建议失败就被说成整页系统故障（E1）。
        when(responseSpec.bodyToMono(Map.class)).thenReturn(Mono.error(
                WebClientResponseException.create(
                        401, "Unauthorized", null, null, null)));
        authenticateAs(enterpriseUser);

        mockMvc.perform(post("/copilot/procurement-advice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"current_emission\":4000,\"current_quota\":3500}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value(6000))
                // 部署细节（ML_SERVICE_SECRET）只进日志，不得回给终端用户
                .andExpect(content().string(not(containsString("ML_SERVICE_SECRET"))));
    }
}

