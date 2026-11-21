package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.CarbonReportRequest;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.security.JwtUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 两数载荷（scope1 + scope2 两个标量）的往返与因子三要素可读性（REQ-S1-01 / REQ-S1-03）。
 *
 * <p><b>为什么单独立类：</b>两数载荷与国标模板产物长得很像（都在
 * {@code nationalStandardInputs} 里），但语义完全不同——它只带因子三要素
 * （{@code gridEmissionFactor} / {@code gridFactorYear} / {@code gridFactorSource}），
 * <b>不带</b> {@code templateType}，因为它不是任何国标模板的产物。
 *
 * <p>而 {@code assertMagnitudeInRange} 此前对「是对象就必须给 templateType」一刀切，
 * 于是两数报告在建单第一步就被 3003 拦死（REQ-S1-01 根本走不通）。本类守住的正是
 * 那条分流的两个方向：
 * <ul>
 *   <li>只有因子三要素 → 放行（无键可判，放行不等于绕过）；</li>
 *   <li>带煤质参数却缺/非法 templateType → 仍抛 3003（T-13-34 的棘轮不动）。</li>
 * </ul>
 *
 * <p><b>不只测「save 被调用」：</b>{@code CarbonServiceTest} 曾经只断言保存次数，
 * 结果五个填报字段被静默丢弃而用例全绿。这里把 {@code totalEmission} /
 * {@code scope1Emission} / {@code scope2Emission} / {@code emissionData} 四项一起钉死，
 * 再加一条读回路径——「落库正确」与「读出来也正确」是两件事。
 */
class CarbonTwoNumberPayloadTest {

    /** 因子三要素：与 D-19-04 裁决的字段名和取值逐字一致。 */
    private static final String FACTOR_TRIO =
            "\"gridEmissionFactor\":0.5703,"
                    + "\"gridFactorYear\":2022,"
                    + "\"gridFactorSource\":\"生态环境部 2023-02-04 通知（环办气候函）\"";

    /** 纯两数载荷：只有因子三要素，不带 templateType（19-05 的载荷形状）。 */
    private static final String TWO_NUMBER_PAYLOAD =
            "{\"scope1\":2000,\"scope2\":24000,\"nationalStandardInputs\":{" + FACTOR_TRIO + "}}";

    /** 带 desulf=0 的两数载荷：0 是「本期无该项」的合法写法，不应影响总量。 */
    private static final String TWO_NUMBER_PAYLOAD_WITH_DESULF =
            "{\"scope1\":2000,\"scope2\":24000,\"desulf\":0,"
                    + "\"nationalStandardInputs\":{" + FACTOR_TRIO + "}}";

    private final ObjectMapper objectMapper = new ObjectMapper();

    private CarbonReportRepository reportRepository;
    private EnterpriseRepository enterpriseRepository;
    private CarbonService carbonService;

    private static final JwtUserDetails USER = new JwtUserDetails();

    static {
        USER.setUserId(1L);
        USER.setUsername("testuser");
    }

    @BeforeEach
    void setUp() {
        reportRepository = mock(CarbonReportRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);

        Enterprise enterprise = Enterprise.builder().userId(1L).enterpriseName("测试企业").build();
        enterprise.setId(10L);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(enterprise));
        // save 原样返回入参，便于后续断言「库里存的是什么」。
        when(reportRepository.save(any(CarbonReport.class))).thenAnswer(i -> i.getArgument(0));

        // 14 参装配与 CarbonReportFieldMappingTest.buildService() 一致：真实 ObjectMapper、
        // 真实 UnitConversionService（量级换算是真实逻辑），其余 12 个依赖全部 mock。
        carbonService = new CarbonService(
                reportRepository,
                enterpriseRepository,
                mock(com.oaiss.chain.repository.UserRepository.class),
                objectMapper,
                mock(CreditScoreService.class),
                mock(EmissionRatingService.class),
                mock(BlockchainServicePort.class),
                mock(DigitalSignatureService.class),
                mock(CertificateGateService.class),
                mock(QuotaAllocationService.class),
                mock(com.oaiss.chain.repository.IndustryBenchmarkRepository.class),
                new UnitConversionService(),
                mock(CarbonCoinService.class),
                mock(com.oaiss.chain.repository.ReportChainRecordRepository.class),
                mock(com.oaiss.chain.repository.ReportReviewHistoryRepository.class));
    }

    private CarbonReportRequest request(String emissionData) {
        CarbonReportRequest request = new CarbonReportRequest();
        request.setAccountingPeriod("2026-Q1");
        request.setTitle("两数报告");
        request.setReportType(1);
        request.setEmissionData(emissionData);
        request.setPeriodYear(2026);
        request.setPeriodQuarter(1);
        return request;
    }

    // ==================== 门禁分流（T-19-03b） ====================

    @Test
    @DisplayName("只有因子三要素、无 templateType 的两数载荷可以建单（不被 3003 误拒）")
    void createReport_acceptsTwoNumberPayloadWithoutTemplateType() {
        CarbonReportResponse response = carbonService.createReport(USER, request(TWO_NUMBER_PAYLOAD));

        assertNotNull(response, "两数载荷是 REQ-S1-01 的主路径，不能在建单第一步就被门禁打死");
        verify(reportRepository, times(1)).save(any(CarbonReport.class));

        ArgumentCaptor<CarbonReport> captor = ArgumentCaptor.forClass(CarbonReport.class);
        verify(reportRepository).save(captor.capture());
        assertEquals(0, captor.getValue().getTotalEmission().compareTo(new BigDecimal("26000")),
                "2000 + 24000 必须落成 26000，实际: " + captor.getValue().getTotalEmission());
    }

    @Test
    @DisplayName("带 templateType=UNKNOWN 仍被拒（未知模板类型不得静默跳过全部量级校验）")
    void createReport_stillRejectsUnknownTemplateType() {
        String payload = "{\"scope1\":2000,\"nationalStandardInputs\":"
                + "{\"templateType\":\"UNKNOWN\",\"gridFactorYear\":2022}}";

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(USER, request(payload)));

        assertTrue(ex.getMessage().contains("不支持模板类型"),
                "T-13-34 的棘轮：显式给了非法类型名必须报错，实际: " + ex.getMessage());
        verify(reportRepository, never()).save(any());
    }

    @Test
    @DisplayName("带煤质参数却缺 templateType 仍被拒（有可判参数就必须说明模板类型）")
    void createReport_rejectsCoalParamsWithoutTemplateType() {
        String payload = "{\"scope1\":2000,\"nationalStandardInputs\":{\"rawCoalNcv\":20908}}";

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(USER, request(payload)));

        assertTrue(ex.getMessage().contains("不支持模板类型"),
                "煤质参数在量级窗口内，必须要求调用方说明模板类型，实际: " + ex.getMessage());
        verify(reportRepository, never()).save(any());
    }

    // ==================== 落库四列（REQ-S1-01 / REQ-S1-03） ====================

    @Test
    @DisplayName("两数载荷建单后四列正确：total=26000 / scope1=2000 / scope2=24000 / 原文逐字相等")
    void createReport_persistsTwoNumberTotals() {
        carbonService.createReport(USER, request(TWO_NUMBER_PAYLOAD_WITH_DESULF));

        ArgumentCaptor<CarbonReport> captor = ArgumentCaptor.forClass(CarbonReport.class);
        verify(reportRepository).save(captor.capture());
        CarbonReport saved = captor.getValue();

        assertEquals(0, saved.getTotalEmission().compareTo(new BigDecimal("26000")),
                "总量必须等于 scope1 + scope2，实际: " + saved.getTotalEmission());
        assertEquals(0, saved.getScope1Emission().compareTo(new BigDecimal("2000")),
                "scope1 必须原样落库，实际: " + saved.getScope1Emission());
        assertEquals(0, saved.getScope2Emission().compareTo(new BigDecimal("24000")),
                "scope2 必须原样落库，实际: " + saved.getScope2Emission());
        assertEquals(TWO_NUMBER_PAYLOAD_WITH_DESULF, saved.getEmissionData(),
                "emissionData 必须逐字落库——因子三要素只有在这里才留得下来");
    }

    @Test
    @DisplayName("往返读回：getReport 三列与库内一致，且 gridFactorYear=2022 / gridFactorSource 非空")
    void getReport_readsBackTwoNumberTotalsAndFactorTrio() throws Exception {
        carbonService.createReport(USER, request(TWO_NUMBER_PAYLOAD_WITH_DESULF));

        ArgumentCaptor<CarbonReport> captor = ArgumentCaptor.forClass(CarbonReport.class);
        verify(reportRepository).save(captor.capture());
        CarbonReport saved = captor.getValue();
        saved.setId(55L);
        when(reportRepository.findByIdAndDeletedFalse(55L)).thenReturn(Optional.of(saved));

        CarbonReportResponse response = carbonService.getReport(USER, 55L);

        assertEquals(0, response.getTotalEmission().compareTo(new BigDecimal("26000")),
                "详情页的总量与建单时一致，实际: " + response.getTotalEmission());
        assertEquals(0, response.getScope1Emission().compareTo(new BigDecimal("2000")),
                "详情页的 scope1 与建单时一致，实际: " + response.getScope1Emission());
        assertEquals(0, response.getScope2Emission().compareTo(new BigDecimal("24000")),
                "详情页的 scope2 与建单时一致，实际: " + response.getScope2Emission());

        JsonNode inputs = objectMapper.readTree(response.getEmissionData()).get("nationalStandardInputs");
        assertEquals(2022, inputs.path("gridFactorYear").asInt(),
                "因子年度必须原样读回，否则审核员无从判断这个因子是哪一年的");
        assertFalse(inputs.path("gridFactorSource").asText("").isBlank(),
                "因子出处必须非空，否则「官方有没有更新过」无从查证");
    }

    // ==================== 因子三要素不被吞（REQ-S1-03） ====================

    @Test
    @DisplayName("因子三要素按类型原样保留：0.5703 数值 / 2022 整数 / 出处非空文本")
    void payload_keepsFactorTrioTypes() throws Exception {
        carbonService.createReport(USER, request(TWO_NUMBER_PAYLOAD_WITH_DESULF));

        ArgumentCaptor<CarbonReport> captor = ArgumentCaptor.forClass(CarbonReport.class);
        verify(reportRepository).save(captor.capture());
        JsonNode inputs = objectMapper.readTree(captor.getValue().getEmissionData())
                .get("nationalStandardInputs");

        assertNotNull(inputs, "nationalStandardInputs 必须留在载荷里");
        assertTrue(inputs.get("gridEmissionFactor").isNumber(),
                "因子值必须是数值，实际: " + inputs.get("gridEmissionFactor"));
        assertEquals(0, inputs.get("gridEmissionFactor").decimalValue()
                        .compareTo(new BigDecimal("0.5703")),
                "因子值必须逐字保留 0.5703（2022 年度全国口径；2021 年度旧值已废弃），实际: "
                        + inputs.get("gridEmissionFactor"));
        assertTrue(inputs.get("gridFactorYear").isInt(),
                "因子年度必须是整数，实际: " + inputs.get("gridFactorYear"));
        assertEquals(2022, inputs.get("gridFactorYear").asInt(),
                "因子绑定发布年度 2022，不是报告年度（D-19-04）");
        assertTrue(inputs.get("gridFactorSource").isTextual()
                        && !inputs.get("gridFactorSource").asText().isBlank(),
                "因子出处必须是非空文本，实际: " + inputs.get("gridFactorSource"));
    }
}
