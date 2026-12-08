package com.oaiss.chain.security;

import com.oaiss.chain.controller.CarbonController;
import com.oaiss.chain.controller.CopilotController;
import com.oaiss.chain.controller.EmissionController;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.ApiResponse;
import com.oaiss.chain.dto.CarbonPredictionRequest;
import com.oaiss.chain.dto.CarbonPredictionResponse;
import com.oaiss.chain.dto.CopilotContextResponse;
import com.oaiss.chain.dto.EmissionGapPlanRequest;
import com.oaiss.chain.dto.EmissionGapPlanResponse;
import com.oaiss.chain.dto.EmissionRatingRequest;
import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.dto.PowerGridCalculationRequest;
import com.oaiss.chain.dto.TemplatePreviewResponse;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.service.CarbonPredictionService;
import com.oaiss.chain.service.CarbonService;
import com.oaiss.chain.service.CarbonTemplateService;
import com.oaiss.chain.service.CopilotContextService;
import com.oaiss.chain.service.EmissionGapPlanService;
import com.oaiss.chain.service.EmissionRatingService;
import com.oaiss.chain.service.PowerGenerationFormulaService;
import com.oaiss.chain.service.PowerGridFormulaService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

/**
 * 端点级方法安全（@PreAuthorize）真实生效性测试。
 *
 * <p>存在理由（2026-10-31 补）：全仓所有 {@code @WebMvcTest} 控制器测试均带
 * {@code @AutoConfigureMockMvc(addFilters = false)}，该切片不会创建方法级安全代理，
 * 因此 {@code @PreAuthorize} 在任何既有控制器测试里都不会被执行——
 * 「给端点加了注解」与「注解真的会拒绝越权调用」是两件不同的事，
 * 而此前只有前者被测过（如 SearchControllerTest 的反射断言）。
 *
 * <p>这里不使用 MockMvc（切片环境下 AOP 代理不稳定），而是直接构建一个
 * 极小的 {@link AnnotationConfigApplicationContext}，仅注册受测控制器与
 * {@code @EnableMethodSecurity}，然后以不同身份调用同一方法，
 * 断言越权调用抛 {@link AccessDeniedException}、授权角色放行。
 */
class EndpointAuthorizationTest {

    @Configuration
    @EnableMethodSecurity
    static class MinimalConfig {
        @Bean
        EmissionRatingService emissionRatingService() {
            return Mockito.mock(EmissionRatingService.class);
        }

        @Bean
        CarbonPredictionService carbonPredictionService() {
            return Mockito.mock(CarbonPredictionService.class);
        }

        @Bean
        EmissionGapPlanService emissionGapPlanService() {
            return Mockito.mock(EmissionGapPlanService.class);
        }

        @Bean
        com.oaiss.chain.repository.EnterpriseRepository enterpriseRepository() {
            return Mockito.mock(com.oaiss.chain.repository.EnterpriseRepository.class);
        }

        @Bean
        EmissionController emissionController(EmissionRatingService ratingService,
                                              CarbonPredictionService predictionService,
                                              EmissionGapPlanService gapPlanService,
                                              com.oaiss.chain.repository.EnterpriseRepository enterpriseRepository) {
            return new EmissionController(ratingService, predictionService, gapPlanService, enterpriseRepository);
        }

        @Bean
        CarbonService carbonService() {
            return Mockito.mock(CarbonService.class);
        }

        @Bean
        PowerGridFormulaService powerGridFormulaService() {
            return Mockito.mock(PowerGridFormulaService.class);
        }

        @Bean
        PowerGenerationFormulaService powerGenerationFormulaService() {
            return Mockito.mock(PowerGenerationFormulaService.class);
        }

        @Bean
        CarbonTemplateService carbonTemplateService() {
            return Mockito.mock(CarbonTemplateService.class);
        }

        /** 企业填报侧基准值只读端点（REQ-P-02）的构造依赖 */
        @Bean
        com.oaiss.chain.service.IndustryBenchmarkService industryBenchmarkService() {
            return Mockito.mock(com.oaiss.chain.service.IndustryBenchmarkService.class);
        }

        @Bean
        CarbonController carbonController(CarbonService carbonService,
                                          PowerGridFormulaService powerGridFormulaService,
                                          PowerGenerationFormulaService powerGenerationFormulaService,
                                          CarbonTemplateService carbonTemplateService,
                                          com.oaiss.chain.service.IndustryBenchmarkService industryBenchmarkService) {
            return new CarbonController(carbonService, powerGridFormulaService,
                    powerGenerationFormulaService, carbonTemplateService, industryBenchmarkService);
        }

        @Bean
        CopilotContextService copilotContextService() {
            return Mockito.mock(CopilotContextService.class);
        }

        @Bean
        org.springframework.web.reactive.function.client.WebClient mlWebClient() {
            return Mockito.mock(org.springframework.web.reactive.function.client.WebClient.class,
                    Mockito.RETURNS_DEEP_STUBS);
        }

        @Bean
        CopilotController copilotController(
                org.springframework.web.reactive.function.client.WebClient mlWebClient,
                CopilotContextService copilotContextService) {
            return new CopilotController(mlWebClient, copilotContextService);
        }

        // ========== 12-03 追加：RegulatoryFindingController（不改动 12-01 的既有 Bean） ==========

        @Bean
        com.oaiss.chain.service.RegulatoryFindingService regulatoryFindingService() {
            return Mockito.mock(com.oaiss.chain.service.RegulatoryFindingService.class);
        }

        @Bean
        com.oaiss.chain.service.ml.EnterpriseInferenceService enterpriseInferenceService() {
            return Mockito.mock(com.oaiss.chain.service.ml.EnterpriseInferenceService.class);
        }

        @Bean
        com.oaiss.chain.controller.RegulatoryFindingController regulatoryFindingController(
                com.oaiss.chain.service.RegulatoryFindingService regulatoryFindingService,
                com.oaiss.chain.service.ml.EnterpriseInferenceService enterpriseInferenceService) {
            return new com.oaiss.chain.controller.RegulatoryFindingController(
                    regulatoryFindingService, enterpriseInferenceService);
        }

        // ========== 13-02 追加：DoubleAuctionController（不改动 12-01/12-03 的既有 Bean） ==========

        @Bean
        com.oaiss.chain.service.DoubleAuctionService doubleAuctionService() {
            return Mockito.mock(com.oaiss.chain.service.DoubleAuctionService.class);
        }

        @Bean
        com.oaiss.chain.service.AuctionMatchingScheduler auctionMatchingScheduler() {
            return Mockito.mock(com.oaiss.chain.service.AuctionMatchingScheduler.class);
        }

        /** 构造参数按字段顺序：DoubleAuctionService, AuctionMatchingScheduler（@RequiredArgsConstructor） */
        @Bean
        com.oaiss.chain.controller.DoubleAuctionController doubleAuctionController(
                com.oaiss.chain.service.DoubleAuctionService doubleAuctionService,
                com.oaiss.chain.service.AuctionMatchingScheduler auctionMatchingScheduler) {
            return new com.oaiss.chain.controller.DoubleAuctionController(
                    doubleAuctionService, auctionMatchingScheduler);
        }

        // ========== 12-10 追加：EnterpriseInferenceController（不改动既有 Bean） ==========

        /**
         * 12-10 追加：企业推断自动落线索的编排依赖，不改动既有 Bean。
         * {@code RegulatoryFindingService} / {@code EnterpriseInferenceService} 的 mock
         * 12-03 已声明，这里直接复用、不重复声明（重复会导致同类型双 Bean）。
         */
        @Bean
        com.oaiss.chain.controller.EnterpriseInferenceController enterpriseInferenceController(
                com.oaiss.chain.service.ml.EnterpriseInferenceService enterpriseInferenceService,
                com.oaiss.chain.service.RegulatoryFindingService regulatoryFindingService) {
            return new com.oaiss.chain.controller.EnterpriseInferenceController(
                    enterpriseInferenceService, regulatoryFindingService);
        }
    }

    private AnnotationConfigApplicationContext newContext() {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.register(MinimalConfig.class);
        ctx.refresh();
        return ctx;
    }

    private void authenticateAs(String role) {
        JwtUserDetails principal = JwtUserDetails.builder()
                .userId(1L)
                .username(role.toLowerCase() + "_user")
                .userType(role.equals("ENTERPRISE") ? 1 : 4)
                .roles(List.of(role))
                .enterpriseId(1L)
                .enabled(true)
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null,
                        List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    private EmissionRatingRequest ratingRequest() {
        EmissionRatingRequest request = new EmissionRatingRequest();
        request.setEnterpriseId(1L);
        request.setYear("2024");
        request.setTotalEmission(new BigDecimal("10000.00"));
        request.setRevenue(new BigDecimal("1000000.00"));
        request.setRatedBy(1L);
        return request;
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("生成评级-企业角色被方法级安全拒绝")
    void createRating_enterpriseRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            EmissionController controller = ctx.getBean(EmissionController.class);
            authenticateAs("ENTERPRISE");

            assertThrows(AccessDeniedException.class,
                    () -> controller.createRating(ratingRequest()),
                    "企业角色不应能写入任意企业的年度评级");
        }
    }

    @Test
    @DisplayName("生成评级-第三方监管角色被方法级安全拒绝")
    void createRating_thirdPartyRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            EmissionController controller = ctx.getBean(EmissionController.class);
            authenticateAs("THIRD_PARTY");

            assertThrows(AccessDeniedException.class,
                    () -> controller.createRating(ratingRequest()),
                    "第三方监管为只读核查角色，不应能写入企业评级");
        }
    }

    @Test
    @DisplayName("生成评级-管理员角色放行")
    void createRating_adminRole_isAllowed() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            EmissionController controller = ctx.getBean(EmissionController.class);
            authenticateAs("ADMIN");

            ApiResponse<?> response = controller.createRating(ratingRequest());
            assertNotNull(response, "管理员调用应正常返回");
        }
    }

    // ==================== Carbon template endpoints ====================

    @Test
    @DisplayName("下载模板-核查员角色被方法级安全拒绝")
    void downloadTemplate_reviewerRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);
            authenticateAs("REVIEWER");

            assertThrows(AccessDeniedException.class,
                    () -> controller.downloadTemplate("POWGEN_25"),
                    "核查员不应能下载企业填报模板");
        }
    }

    @Test
    @DisplayName("下载模板-第三方监管角色被方法级安全拒绝")
    void downloadTemplate_thirdPartyRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);
            authenticateAs("THIRD_PARTY");

            assertThrows(AccessDeniedException.class,
                    () -> controller.downloadTemplate("POWGEN_25"),
                    "第三方监管为只读核查角色，不应能下载企业填报模板");
        }
    }

    @Test
    @DisplayName("下载模板-企业角色放行")
    void downloadTemplate_enterpriseRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);
            authenticateAs("ENTERPRISE");

            // v3.0：企业主路径改为「两数填报」，模板下载退回管理员运维通道。
            // 这是语义反转——原断言「企业可下载模板」对应的是 25 参填报时代。
            assertThrows(AccessDeniedException.class,
                    () -> controller.downloadTemplate("POWGEN_25"),
                    "企业不再填报模板，模板下载应仅限管理员");
        }
    }

    // ==================== 碳核算公式端点（v3.0 退回内部核算工具） ====================

    @Test
    @DisplayName("发电公式-企业角色被方法级安全拒绝（v3.0 企业不再走 25 参路径）")
    void powerGenerationFormula_enterpriseRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);
            authenticateAs("ENTERPRISE");

            assertThrows(AccessDeniedException.class,
                    () -> controller.calculatePowerGeneration(new PowerGenerationCalculationRequest()),
                    "企业不再能调用 25 参核算端点，该端点已退回审核/管理内部工具");
        }
    }

    @Test
    @DisplayName("电网公式-企业角色被方法级安全拒绝")
    void powerGridFormula_enterpriseRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);
            authenticateAs("ENTERPRISE");

            assertThrows(AccessDeniedException.class,
                    () -> controller.calculatePowerGrid(new PowerGridCalculationRequest()),
                    "企业不再能调用电网核算端点");
        }
    }

    /**
     * 这条用例是 e2e `blockchain-formula-flow.spec.ts` 的对照锚点。
     *
     * <p>2026-12-08 排查 CI 时发现：e2e 一直用**企业账号**调
     * {@code /carbon/calculate/*}，而端点已加 {@code @PreAuthorize("hasAnyRole('ADMIN','REVIEWER')")}，
     * 于是 4 个正例稳定 403 失败——测试过期而非产品缺陷。当时没有任何单测
     * 锁定这条授权规则，所以「测试用错角色」不会被本地任何测试发现。
     * 这里把「审核员放行」钉死，e2e 再改回企业账号会与单测语义冲突。</p>
     */
    @Test
    @DisplayName("发电/电网公式-审核员与管理员放行（e2e 应使用这两个角色）")
    void formulaEndpoints_reviewerAndAdmin_areAllowed() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);

            authenticateAs("REVIEWER");
            assertNotNull(controller.calculatePowerGeneration(new PowerGenerationCalculationRequest()));
            assertNotNull(controller.calculatePowerGrid(new PowerGridCalculationRequest()));

            authenticateAs("ADMIN");
            assertNotNull(controller.calculatePowerGeneration(new PowerGenerationCalculationRequest()));
            assertNotNull(controller.calculatePowerGrid(new PowerGridCalculationRequest()));
        }
    }

    @Test
    @DisplayName("导入模板-核查员仍被拒（审核员不应有企业业务写权）")
    void importTemplate_reviewerRole_isDeniedByDesign() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {

            CarbonController controller = ctx.getBean(CarbonController.class);
            authenticateAs("REVIEWER");

            // v3.0 把该端点从 ENTERPRISE 改为 ADMIN。审核员依旧拒绝：
            // 它会产出草稿数据，审核员不应能替企业写业务数据。
            assertThrows(AccessDeniedException.class,
                    () -> controller.importTemplate(xlsxFile()),
                    "审核员不应能导入模板写入企业草稿");
        }
    }

    @Test
    @DisplayName("导入模板-第三方监管角色被拒绝（只读监督，不参与填报）")
    void importTemplate_thirdPartyRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);
            authenticateAs("THIRD_PARTY");

            assertThrows(AccessDeniedException.class,
                    () -> controller.importTemplate(xlsxFile()),
                    "第三方监管为只读角色，不应能导入企业填报模板");
        }
    }

    @Test
    @DisplayName("下载模板-管理员放行（v3.0 起为管理员运维通道）")
    void downloadTemplate_adminRole_isAllowed() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonTemplateService templateService = ctx.getBean(CarbonTemplateService.class);
            byte[] bytes = {0x50, 0x4B, 0x03, 0x04};
            when(templateService.generateTemplate("POWGEN_25")).thenReturn(bytes);

            CarbonController controller = ctx.getBean(CarbonController.class);
            authenticateAs("ADMIN");

            ResponseEntity<byte[]> response = controller.downloadTemplate("POWGEN_25");
            assertNotNull(response, "管理员取模板应正常返回");
            assertArrayEquals(bytes, response.getBody(), "模板字节流应原样返回");
        }
    }

    @Test
    @DisplayName("导入模板-管理员放行（v3.0 起为管理员运维通道）")
    void importTemplate_adminRole_isAllowed() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonTemplateService templateService = ctx.getBean(CarbonTemplateService.class);
            when(templateService.importAndPreview(any())).thenReturn(
                    TemplatePreviewResponse.builder()
                            .valid(true)
                            .templateType("POWGEN_25")
                            .rowCount(0)
                            .build());

            CarbonController controller = ctx.getBean(CarbonController.class);
            authenticateAs("ADMIN");

            ApiResponse<TemplatePreviewResponse> response = controller.importTemplate(xlsxFile());
            assertNotNull(response, "管理员调用应正常返回");
            assertTrue(response.getData().isValid(), "预览应原样返回");
        }
    }

    @Test
    @DisplayName("导入模板-企业角色被拒（v3.0 起企业不再走模板填报）")
    void importTemplate_enterpriseRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);
            authenticateAs("ENTERPRISE");

            assertThrows(AccessDeniedException.class,
                    () -> controller.importTemplate(xlsxFile()),
                    "企业主路径已改两数填报，模板导入应仅限管理员");
        }
    }

    @Test
    @DisplayName("导出报告Excel-四种授权角色均放行，未授权角色拒绝")
    void exportReportExcel_roleAuthorization() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonTemplateService templateService = ctx.getBean(CarbonTemplateService.class);
            when(templateService.exportReportExcel(any(), anyLong())).thenReturn(new byte[]{1, 2, 3});

            CarbonController controller = ctx.getBean(CarbonController.class);

            // 四种授权角色放行
            for (String role : List.of("ENTERPRISE", "REVIEWER", "ADMIN", "THIRD_PARTY")) {
                authenticateAs(role);
                ResponseEntity<byte[]> response = controller.exportReportExcel(null, 1L);
                assertNotNull(response, role + " 角色应被允许导出报告");
                assertEquals(200, response.getStatusCode().value());
            }

            // 未授权角色拒绝
            authenticateAs("USER");
            assertThrows(AccessDeniedException.class,
                    () -> controller.exportReportExcel(null, 1L),
                    "USER 角色不应能导出报告");
        }
    }

    // ==================== Copilot endpoints（方法级授权真实生效） ====================

    @Test
    @DisplayName("政策问答-审核员与第三方监管均可调用（四角色能力）")
    void policyQa_reviewerAndThirdParty_areAllowed() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CopilotController controller = ctx.getBean(CopilotController.class);
            org.springframework.web.reactive.function.client.WebClient mlWebClient =
                    ctx.getBean(org.springframework.web.reactive.function.client.WebClient.class);
            Mockito.when(mlWebClient.post().uri(Mockito.anyString())
                            .bodyValue(Mockito.any())
                            .retrieve()
                            .bodyToMono(Mockito.any(Class.class)))
                    .thenReturn(reactor.core.publisher.Mono.just(java.util.Map.of("answer", "ok")));

            for (String role : List.of("REVIEWER", "THIRD_PARTY")) {
                authenticateAs(role);
                ApiResponse<java.util.Map<String, Object>> response =
                        controller.policyQa(java.util.Map.of("question", "碳配额怎么算"));
                assertNotNull(response, role + " 应可调用只读政策问答");
            }
        }
    }

    @Test
    @DisplayName("报告诊断-第三方监管被方法级安全拒绝")
    void reportAnalysis_thirdParty_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CopilotController controller = ctx.getBean(CopilotController.class);
            authenticateAs("THIRD_PARTY");

            assertThrows(AccessDeniedException.class,
                    () -> controller.reportAnalysis(java.util.Map.of("report_id", 1), currentPrincipal()),
                    "第三方监管为只读核查角色，不应能触发报告诊断");
        }
    }

    @Test
    @DisplayName("采购建议-审核员被方法级安全拒绝")
    void procurementAdvice_reviewer_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CopilotController controller = ctx.getBean(CopilotController.class);
            authenticateAs("REVIEWER");

            assertThrows(AccessDeniedException.class,
                    () -> controller.procurementAdvice(java.util.Map.of("gap", 100)),
                    "采购策略建议仅对企业与管理员开放");
        }
    }

    @Test
    @DisplayName("上下文校验-四角色均可调用服务层")
    void context_allFourRoles_areAllowed() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CopilotController controller = ctx.getBean(CopilotController.class);
            CopilotContextService contextService = ctx.getBean(CopilotContextService.class);
            CopilotContextResponse stub = CopilotContextResponse.builder()
                    .entityType("REPORT")
                    .entityId(1L)
                    .build();
            Mockito.when(contextService.resolve(Mockito.any(), Mockito.anyString(), Mockito.anyLong(), Mockito.any()))
                    .thenReturn(stub);

            for (String role : List.of("ENTERPRISE", "REVIEWER", "THIRD_PARTY", "ADMIN")) {
                authenticateAs(role);
                ApiResponse<CopilotContextResponse> response =
                        controller.context("carbon-report-detail", "REPORT", 1L,
                                (JwtUserDetails) SecurityContextHolder.getContext()
                                        .getAuthentication().getPrincipal());
                assertNotNull(response, role + " 应可调用上下文校验");
            }
        }
    }

    /** 取当前 SecurityContext 中的主体，供需要 @AuthenticationPrincipal 的控制器方法直接调用 */
    // ==================== POST /emission/gap-plan 方法安全 ====================

    private EmissionGapPlanRequest gapPlanRequest() {
        EmissionGapPlanRequest request = new EmissionGapPlanRequest();
        request.setPredictMonths(12);
        return request;
    }

    /** 从 SecurityContextHolder 取出当前 principal——直接调用方法时 @AuthenticationPrincipal 不会自动解析。 */
    private JwtUserDetails currentPrincipal() {
        return (JwtUserDetails) SecurityContextHolder.getContext()
                .getAuthentication().getPrincipal();
    }

    private MockMultipartFile xlsxFile() {
        return new MockMultipartFile("file", "t.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                new byte[]{0x50, 0x4B, 0x03, 0x04});
    }

    // ==================== prior-params（D-20-02：ADMIN / REVIEWER / ENTERPRISE） ====================

    @Test
    @DisplayName("沿用上期参数-企业角色放行，且 enterpriseId 不被下传给服务层（T-20-01）")
    void priorParams_enterpriseRole_isAllowedButIgnoresEnterpriseId() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);
            CarbonService carbonService = ctx.getBean(CarbonService.class);
            authenticateAs("ENTERPRISE");

            // 不抛异常即「授权放行」。参数被忽略的事实由服务层测试证明
            // （CarbonServiceTest#testGetPriorPeriodParamsUsesDerivedEnterpriseId）。
            controller.getPriorPeriodParams(currentPrincipal(), 999L, 2026, 1);

            // 控制器这一层就已经把企业角色的 enterpriseId 抹成 null——双层防线的第一层
            Mockito.verify(carbonService, Mockito.times(1))
                    .getPriorPeriodParams(Mockito.any(), Mockito.isNull(), Mockito.eq(2026), Mockito.eq(1));
        }
    }

    @Test
    @DisplayName("沿用上期参数-审核员带 enterpriseId 放行（D-20-02 放开读取）")
    void priorParams_reviewerRole_isAllowedWithEnterpriseId() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);
            CarbonService carbonService = ctx.getBean(CarbonService.class);
            authenticateAs("REVIEWER");

            controller.getPriorPeriodParams(currentPrincipal(), 1L, 2026, 1);

            Mockito.verify(carbonService, Mockito.times(1))
                    .getPriorPeriodParams(Mockito.any(), Mockito.eq(1L), Mockito.eq(2026), Mockito.eq(1));
        }
    }

    @Test
    @DisplayName("沿用上期参数-审核员不带 enterpriseId 由服务层拒绝（控制器不做兜底）")
    void priorParams_reviewerRoleWithoutEnterpriseId_isDeniedByService() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);
            CarbonService carbonService = ctx.getBean(CarbonService.class);
            authenticateAs("REVIEWER");

            // MinimalConfig 把 CarbonService 注册为 Mockito.mock：不打桩会返回 null，
            // 控制器会正常返回 200，assertThrows 必然失败。所以桩必须真的抛。
            when(carbonService.getPriorPeriodParams(any(), Mockito.isNull(), any(), any()))
                    .thenThrow(BusinessException.of(ErrorCode.PARAM_ERROR, "error.prior.enterpriseRequired"));

            assertThrows(BusinessException.class,
                    () -> controller.getPriorPeriodParams(currentPrincipal(), null, 2026, 1),
                    "错误必须来自服务层，而不是控制器靠授权注解兜底");
        }
    }

    @Test
    @DisplayName("模板导入-Phase 20 回归锚点：D-20-02 未改动此授权（仅 ADMIN）")
    void importTemplate_adminOnly_regression() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            CarbonController controller = ctx.getBean(CarbonController.class);

            authenticateAs("ENTERPRISE");
            assertThrows(AccessDeniedException.class,
                    () -> controller.importTemplate(xlsxFile()),
                    "企业不应能导入模板（本轮未改动该授权）");

            authenticateAs("REVIEWER");
            assertThrows(AccessDeniedException.class,
                    () -> controller.importTemplate(xlsxFile()),
                    "审核员不应能替企业写草稿数据（本轮未改动该授权）");

            CarbonTemplateService templateService = ctx.getBean(CarbonTemplateService.class);
            when(templateService.importAndPreview(any())).thenReturn(
                    TemplatePreviewResponse.builder().valid(true).templateType("POWGEN_25").rowCount(0).build());
            authenticateAs("ADMIN");
            assertNotNull(controller.importTemplate(xlsxFile()), "管理员仍应放行");
        }
    }

    @Test
    @DisplayName("年度缺口规划-企业角色放行")
    void gapPlan_enterpriseRole_isAllowed() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            EmissionController controller = ctx.getBean(EmissionController.class);
            EnterpriseRepository enterpriseRepository = ctx.getBean(EnterpriseRepository.class);
            EmissionGapPlanService gapPlanService = ctx.getBean(EmissionGapPlanService.class);

            Enterprise enterprise = new Enterprise();
            enterprise.setId(99L);
            org.mockito.Mockito.when(enterpriseRepository.findByUserIdAndDeletedFalse(1L))
                    .thenReturn(java.util.Optional.of(enterprise));
            org.mockito.Mockito.when(gapPlanService.plan(99L, 12))
                    .thenReturn(EmissionGapPlanResponse.builder()
                            .enterpriseId(99L).forecastYear(2099).source("model").build());

            authenticateAs("ENTERPRISE");

            ApiResponse<EmissionGapPlanResponse> response =
                    controller.gapPlan(gapPlanRequest(), currentPrincipal());

            assertNotNull(response, "企业角色调用年度缺口规划应放行");
            org.mockito.Mockito.verify(gapPlanService).plan(99L, 12);
        }
    }

    @Test
    @DisplayName("年度缺口规划-审核员角色被方法级安全拒绝")
    void gapPlan_reviewerRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            EmissionController controller = ctx.getBean(EmissionController.class);
            authenticateAs("REVIEWER");

            assertThrows(AccessDeniedException.class,
                    () -> controller.gapPlan(gapPlanRequest(), currentPrincipal()),
                    "审核员不应能调用企业年度缺口规划");
        }
    }

    @Test
    @DisplayName("年度缺口规划-第三方监管角色被方法级安全拒绝")
    void gapPlan_thirdPartyRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            EmissionController controller = ctx.getBean(EmissionController.class);
            authenticateAs("THIRD_PARTY");

            assertThrows(AccessDeniedException.class,
                    () -> controller.gapPlan(gapPlanRequest(), currentPrincipal()),
                    "第三方监管为只读核查角色，不应能调用企业年度缺口规划");
        }
    }

    // ==================== POST /emission/predict 方法安全（T-12-17） ====================

    private CarbonPredictionRequest predictionRequest() {
        CarbonPredictionRequest request = new CarbonPredictionRequest();
        request.setEnterpriseId(1L);
        request.setPredictMonths(3);
        return request;
    }

    @Test
    @DisplayName("AI碳排放预测-第三方监管角色被方法级安全拒绝")
    void predict_thirdPartyRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            EmissionController controller = ctx.getBean(EmissionController.class);
            authenticateAs("THIRD_PARTY");

            assertThrows(AccessDeniedException.class,
                    () -> controller.predict(predictionRequest(), currentPrincipal()),
                    "第三方监管为只读核查角色，不应能调用企业排放预测");
        }
    }

    @Test
    @DisplayName("AI碳排放预测-审核员角色被方法级安全拒绝")
    void predict_reviewerRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            EmissionController controller = ctx.getBean(EmissionController.class);
            authenticateAs("REVIEWER");

            assertThrows(AccessDeniedException.class,
                    () -> controller.predict(predictionRequest(), currentPrincipal()),
                    "审核员不应能调用企业排放预测");
        }
    }

    /**
     * 放行用例必须走通真实方法体：predict 的归属解析会查企业，
     * 因此这里 mock findByUserIdAndDeletedFalse，并断言 service 收到的是
     * token 关联企业（1L）而非请求体值。
     */
    @Test
    @DisplayName("AI碳排放预测-企业角色放行并使用 token 企业")
    void predict_enterpriseRole_isAllowed() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            EmissionController controller = ctx.getBean(EmissionController.class);
            EnterpriseRepository enterpriseRepository = ctx.getBean(EnterpriseRepository.class);
            CarbonPredictionService predictionService = ctx.getBean(CarbonPredictionService.class);

            Enterprise enterprise = new Enterprise();
            enterprise.setId(1L);
            Mockito.when(enterpriseRepository.findByUserIdAndDeletedFalse(1L))
                    .thenReturn(java.util.Optional.of(enterprise));
            Mockito.when(predictionService.predict(Mockito.any()))
                    .thenReturn(CarbonPredictionResponse.builder()
                            .enterpriseId(1L).confidence(0.85).build());

            authenticateAs("ENTERPRISE");

            ApiResponse<CarbonPredictionResponse> response =
                    controller.predict(predictionRequest(), currentPrincipal());

            assertNotNull(response, "企业角色调用排放预测应放行");
            Mockito.verify(predictionService).predict(Mockito.argThat(r ->
                    r.getEnterpriseId().equals(1L) && Integer.valueOf(3).equals(r.getPredictMonths())));
        }
    }

    // ==================== POST /regulatory/findings/from-inference（D-02：仅 ADMIN 可写） ====================

    private com.oaiss.chain.controller.RegulatoryFindingController.CreateFromInferenceRequest
            fromInferenceRequest() {
        return new com.oaiss.chain.controller.RegulatoryFindingController
                .CreateFromInferenceRequest(1L);
    }

    /**
     * 门禁盲区说明：该方法级路径是 {@code /findings/from-inference}，
     * 而 role-matrix-verify.mjs 的子串白名单含 {@code '/findings'}——
     * 门禁**不会**把这个端点报成「THIRD_PARTY 持有业务写权限」。
     * 因此「监管不能生成线索」只能靠这里的方法级安全用例守住（T-12-08）。
     */
    @Test
    @DisplayName("生成监管线索-第三方监管角色被方法级安全拒绝（D-02）")
    void createFromInference_thirdPartyRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.RegulatoryFindingController controller =
                    ctx.getBean(com.oaiss.chain.controller.RegulatoryFindingController.class);
            authenticateAs("THIRD_PARTY");

            assertThrows(AccessDeniedException.class,
                    () -> controller.createFromInference(fromInferenceRequest(), currentPrincipal()),
                    "第三方监管为只读核查角色，不应能生成监管线索");
        }
    }

    @Test
    @DisplayName("生成监管线索-企业角色被方法级安全拒绝")
    void createFromInference_enterpriseRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.RegulatoryFindingController controller =
                    ctx.getBean(com.oaiss.chain.controller.RegulatoryFindingController.class);
            authenticateAs("ENTERPRISE");

            assertThrows(AccessDeniedException.class,
                    () -> controller.createFromInference(fromInferenceRequest(), currentPrincipal()),
                    "企业角色不应能生成监管线索");
        }
    }

    @Test
    @DisplayName("生成监管线索-管理员角色放行")
    void createFromInference_adminRole_isAllowed() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.RegulatoryFindingController controller =
                    ctx.getBean(com.oaiss.chain.controller.RegulatoryFindingController.class);
            com.oaiss.chain.service.ml.EnterpriseInferenceService inferenceService =
                    ctx.getBean(com.oaiss.chain.service.ml.EnterpriseInferenceService.class);
            com.oaiss.chain.service.RegulatoryFindingService findingService =
                    ctx.getBean(com.oaiss.chain.service.RegulatoryFindingService.class);

            com.oaiss.chain.dto.EnterpriseInferenceResponse atRisk =
                    com.oaiss.chain.dto.EnterpriseInferenceResponse.builder()
                            .enterpriseId(1L).complianceStatus("at_risk").isAnomaly(false)
                            .riskFactors(List.of()).modelVersion("1.0.0").build();
            Mockito.when(inferenceService.inferEnterprise(Mockito.eq(1L), Mockito.any()))
                    .thenReturn(atRisk);
            Mockito.when(findingService.recordFromInference(
                            Mockito.eq(1L), Mockito.any(), Mockito.anyInt()))
                    .thenReturn(java.util.Optional.of(com.oaiss.chain.entity.RegulatoryFinding.builder()
                            .enterpriseId(1L)
                            .ruleCode(com.oaiss.chain.entity.RegulatoryFinding.RULE_AI_COMPLIANCE_RISK)
                            .severity(com.oaiss.chain.entity.RegulatoryFinding.SEVERITY_HIGH)
                            .evidence("[AI_INFERENCE period=2026]")
                            .resolved(false)
                            .build()));

            authenticateAs("ADMIN");

            ApiResponse<?> response = controller.createFromInference(
                    fromInferenceRequest(), currentPrincipal());
            assertNotNull(response, "管理员调用应正常返回");
            Mockito.verify(inferenceService).inferEnterprise(Mockito.eq(1L), Mockito.any());
        }
    }

    // ==================== GET /predict/enterprise/{id}/inference（G-12-2：ADMIN 自动落线索、THIRD_PARTY 只读） ====================

    /** at_risk 推断：既让 ADMIN 分支有机会落线索，也让「零写入」断言在命中风险时仍有意义。 */
    private com.oaiss.chain.dto.EnterpriseInferenceResponse atRiskInference() {
        return com.oaiss.chain.dto.EnterpriseInferenceResponse.builder()
                .enterpriseId(1L)
                .complianceStatus("at_risk")
                .verdict("at_risk")
                .confidence(0.65)
                .anomalyScore(-0.3)
                .isAnomaly(true)
                .riskFactors(List.of("credit_score_low"))
                .modelVersion("1.0.0")
                .build();
    }

    /**
     * 只读边界（T-12-39）：THIRD_PARTY 调用推断端点放行（注解读作 THIRD_PARTY+ADMIN），
     * 但绝不产生任何业务写入。断言分两层：
     * <ol>
     *   <li>推断确实被调用，且控制器收到的主体带 THIRD_PARTY 角色——
     *       这排除了「主体未解析/为 null 导致谁都不写」的假绿；</li>
     *   <li>{@code verifyNoInteractions(findingService)} 证明该分支确实没触碰写服务。</li>
     * </ol>
     */
    @Test
    @DisplayName("企业推断-第三方监管放行但零写入（只读边界，D-02 / T-12-39）")
    void inferEnterprise_thirdParty_allowedButWritesNothing() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.EnterpriseInferenceController controller =
                    ctx.getBean(com.oaiss.chain.controller.EnterpriseInferenceController.class);
            com.oaiss.chain.service.ml.EnterpriseInferenceService inferenceService =
                    ctx.getBean(com.oaiss.chain.service.ml.EnterpriseInferenceService.class);
            com.oaiss.chain.service.RegulatoryFindingService findingService =
                    ctx.getBean(com.oaiss.chain.service.RegulatoryFindingService.class);

            Mockito.when(inferenceService.inferEnterprise(Mockito.eq(1L), Mockito.any()))
                    .thenReturn(atRiskInference());

            authenticateAs("THIRD_PARTY");

            ApiResponse<com.oaiss.chain.dto.EnterpriseInferenceResponse> response =
                    controller.inferEnterprise(1L, currentPrincipal());

            assertNotNull(response, "第三方监管调用推断应放行（只读）");
            assertNull(response.getData().getFindingId(),
                    "THIRD_PARTY 不应得到 findingId（只读，不落线索）");
            // 主体确实解析成了 THIRD_PARTY：否则下面的「零写入」只是空转
            Mockito.verify(inferenceService).inferEnterprise(Mockito.eq(1L),
                    Mockito.argThat(u -> u != null && u.hasRole("THIRD_PARTY")));
            Mockito.verifyNoInteractions(findingService);
        }
    }

    /** ADMIN 命中风险时恰好落一条线索，并把线索主键回填到响应（G-12-2 的主路径）。 */
    @Test
    @DisplayName("企业推断-管理员命中风险恰好落一条线索并回填 findingId")
    void inferEnterprise_admin_recordsFindingOnce() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.EnterpriseInferenceController controller =
                    ctx.getBean(com.oaiss.chain.controller.EnterpriseInferenceController.class);
            com.oaiss.chain.service.ml.EnterpriseInferenceService inferenceService =
                    ctx.getBean(com.oaiss.chain.service.ml.EnterpriseInferenceService.class);
            com.oaiss.chain.service.RegulatoryFindingService findingService =
                    ctx.getBean(com.oaiss.chain.service.RegulatoryFindingService.class);

            // id 在 BaseEntity 上，@Builder 不含父类字段——只能 build() 后 setId()
            com.oaiss.chain.entity.RegulatoryFinding finding =
                    com.oaiss.chain.entity.RegulatoryFinding.builder()
                            .enterpriseId(1L)
                            .ruleCode(com.oaiss.chain.entity.RegulatoryFinding.RULE_AI_COMPLIANCE_RISK)
                            .severity(com.oaiss.chain.entity.RegulatoryFinding.SEVERITY_HIGH)
                            .evidence("[AI_INFERENCE period=2026] complianceStatus=at_risk")
                            .resolved(false)
                            .build();
            finding.setId(7L);

            Mockito.when(inferenceService.inferEnterprise(Mockito.eq(1L), Mockito.any()))
                    .thenReturn(atRiskInference());
            Mockito.when(findingService.recordFromInference(
                            Mockito.eq(1L), Mockito.any(), Mockito.anyInt()))
                    .thenReturn(java.util.Optional.of(finding));

            authenticateAs("ADMIN");

            ApiResponse<com.oaiss.chain.dto.EnterpriseInferenceResponse> response =
                    controller.inferEnterprise(1L, currentPrincipal());

            assertNotNull(response);
            assertEquals(7L, response.getData().getFindingId(), "findingId 应回填线索主键 7");
            Mockito.verify(findingService, Mockito.times(1))
                    .recordFromInference(Mockito.eq(1L), Mockito.any(), Mockito.anyInt());
        }
    }

    /**
     * 拒绝发生在方法体之前（T-12-08 保持）：ENTERPRISE 不在注解角色集内。
     * 同时断言零写入——若拒绝失效而方法体被执行，这里会因写入被记录而变红。
     */
    @Test
    @DisplayName("企业推断-企业角色被方法级安全拒绝且零写入")
    void inferEnterprise_enterpriseRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.EnterpriseInferenceController controller =
                    ctx.getBean(com.oaiss.chain.controller.EnterpriseInferenceController.class);
            com.oaiss.chain.service.RegulatoryFindingService findingService =
                    ctx.getBean(com.oaiss.chain.service.RegulatoryFindingService.class);

            authenticateAs("ENTERPRISE");

            assertThrows(AccessDeniedException.class,
                    () -> controller.inferEnterprise(1L, currentPrincipal()),
                    "企业用户不应能遍历同行的合规画像（REQ-R3-08）");
            Mockito.verifyNoInteractions(findingService);
        }
    }

    /** 审核员不承担监管画像职责，同样必须在拒绝前不发生任何写入。 */
    @Test
    @DisplayName("企业推断-审核员角色被方法级安全拒绝且零写入")
    void inferEnterprise_reviewerRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.EnterpriseInferenceController controller =
                    ctx.getBean(com.oaiss.chain.controller.EnterpriseInferenceController.class);
            com.oaiss.chain.service.RegulatoryFindingService findingService =
                    ctx.getBean(com.oaiss.chain.service.RegulatoryFindingService.class);

            authenticateAs("REVIEWER");

            assertThrows(AccessDeniedException.class,
                    () -> controller.inferEnterprise(1L, currentPrincipal()),
                    "审核员不承担监管画像职责");
            Mockito.verifyNoInteractions(findingService);
        }
    }

    // ==================== POST /auction/orders/{orderId}/cancel（REQ-D-09，T-13-05） ====================

    /**
     * 拒绝发生在方法体之前，因此不需要 stub service、currentUser 传 null 亦可。
     * 这里刻意传 null：若哪天 security 代理失效而方法体被执行，会因 NPE 而非「静默通过」暴露。
     */
    @Test
    @DisplayName("撤销挂单-第三方监管角色被方法级安全拒绝")
    void cancelOrder_thirdPartyRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.DoubleAuctionController controller =
                    ctx.getBean(com.oaiss.chain.controller.DoubleAuctionController.class);
            authenticateAs("THIRD_PARTY");

            assertThrows(AccessDeniedException.class,
                    () -> controller.cancelOrder(null, 1L),
                    "第三方监管为只读核查角色，不应能撤销企业拍卖挂单");
        }
    }

    @Test
    @DisplayName("撤销挂单-审核员角色被方法级安全拒绝")
    void cancelOrder_reviewerRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.DoubleAuctionController controller =
                    ctx.getBean(com.oaiss.chain.controller.DoubleAuctionController.class);
            authenticateAs("REVIEWER");

            assertThrows(AccessDeniedException.class,
                    () -> controller.cancelOrder(null, 1L),
                    "审核员不应能撤销企业拍卖挂单");
        }
    }

    @Test
    @DisplayName("撤销挂单-企业角色放行")
    void cancelOrder_enterpriseRole_isAllowed() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.DoubleAuctionController controller =
                    ctx.getBean(com.oaiss.chain.controller.DoubleAuctionController.class);
            com.oaiss.chain.service.DoubleAuctionService doubleAuctionService =
                    ctx.getBean(com.oaiss.chain.service.DoubleAuctionService.class);

            Mockito.when(doubleAuctionService.cancelOrder(Mockito.any(), Mockito.eq(1L)))
                    .thenReturn(com.oaiss.chain.dto.AuctionOrderResponse.builder()
                            .id(1L)
                            .userId(1L)
                            .direction(1)
                            .quantity(new BigDecimal("100.00"))
                            .price(new BigDecimal("50.00"))
                            .status(3)
                            .build());

            authenticateAs("ENTERPRISE");

            ApiResponse<com.oaiss.chain.dto.AuctionOrderResponse> response =
                    controller.cancelOrder(currentPrincipal(), 1L);

            assertNotNull(response, "企业角色撤销本人挂单应放行");
            assertEquals(3, response.getData().getStatus(), "撤销后状态应为 CANCELLED(3)");
        }
    }

    // ==================== PUT /auction/orders/{orderId}（REQ-D-08，T-13-17） ====================

    /** 改单请求体：三个字段均必填，供授权用例构造合法入参 */
    private com.oaiss.chain.dto.AuctionOrderRequest amendRequest() {
        com.oaiss.chain.dto.AuctionOrderRequest request = new com.oaiss.chain.dto.AuctionOrderRequest();
        request.setDirection(1);
        request.setQuantity(new BigDecimal("60.00"));
        request.setPrice(new BigDecimal("55.00"));
        return request;
    }

    /**
     * 拒绝发生在方法体之前，因此不需要 stub service、currentUser 传 null 亦可。
     * 刻意传 null：若 security 代理失效而方法体被执行，会因 NPE 而非「静默通过」暴露。
     */
    @Test
    @DisplayName("修改挂单-第三方监管角色被方法级安全拒绝")
    void amendOrder_thirdPartyRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.DoubleAuctionController controller =
                    ctx.getBean(com.oaiss.chain.controller.DoubleAuctionController.class);
            authenticateAs("THIRD_PARTY");

            assertThrows(AccessDeniedException.class,
                    () -> controller.amendOrder(null, 1L, amendRequest()),
                    "第三方监管为只读核查角色，不应能修改企业拍卖挂单");
        }
    }

    @Test
    @DisplayName("修改挂单-审核员角色被方法级安全拒绝")
    void amendOrder_reviewerRole_isDenied() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.DoubleAuctionController controller =
                    ctx.getBean(com.oaiss.chain.controller.DoubleAuctionController.class);
            authenticateAs("REVIEWER");

            assertThrows(AccessDeniedException.class,
                    () -> controller.amendOrder(null, 1L, amendRequest()),
                    "审核员不应能修改企业拍卖挂单");
        }
    }

    @Test
    @DisplayName("修改挂单-企业角色放行")
    void amendOrder_enterpriseRole_isAllowed() {
        try (AnnotationConfigApplicationContext ctx = newContext()) {
            com.oaiss.chain.controller.DoubleAuctionController controller =
                    ctx.getBean(com.oaiss.chain.controller.DoubleAuctionController.class);
            com.oaiss.chain.service.DoubleAuctionService doubleAuctionService =
                    ctx.getBean(com.oaiss.chain.service.DoubleAuctionService.class);

            Mockito.when(doubleAuctionService.amendOrder(Mockito.any(), Mockito.eq(1L), Mockito.any()))
                    .thenReturn(com.oaiss.chain.dto.AuctionOrderResponse.builder()
                            .id(2L)
                            .userId(1L)
                            .direction(1)
                            .quantity(new BigDecimal("60.00"))
                            .price(new BigDecimal("55.00"))
                            .status(0)
                            .build());

            authenticateAs("ENTERPRISE");

            ApiResponse<com.oaiss.chain.dto.AuctionOrderResponse> response =
                    controller.amendOrder(currentPrincipal(), 1L, amendRequest());

            assertNotNull(response, "企业角色修改本人挂单应放行");
            assertEquals(new BigDecimal("60.00"), response.getData().getQuantity(),
                    "改单后应返回按新参数挂出的新单");
        }
    }
}