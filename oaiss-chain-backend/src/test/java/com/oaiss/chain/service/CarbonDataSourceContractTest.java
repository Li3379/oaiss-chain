package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.CarbonReportRequest;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.security.JwtUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 数据来源声明（{@code emissionData.dataSource}）与建单路径的契约（REQ-S1-05 / D-19-01）。
 *
 * <p><b>为什么单独立类：</b>{@code dataSource} 是一个<b>纯新增</b>的载荷字段，它既不该
 * 干扰四列求和，也不该被建单路径拒收。上一轮（{@code CarbonTwoNumberPayloadTest}）
 * 锁的是「两数载荷不被门禁误拒」；本轮新增的字段会走同一条递归遍历
 * （{@code assertNoNegativeValues}）与同一条求和路径，所以必须再锁一次——
 * 否则「加了个自由文本字段」这件事，要么让官方凭证编号被误判为负数，
 * 要么让总量被它悄悄改掉，两种都能在既有用例全绿的情况下发生。</p>
 *
 * <p><b>为什么第一条用例要断言载荷原文逐字相等：</b>{@code emissionData} 是签名载荷的一部分
 * （{@link CarbonService#signaturePayload}）。任何「顺手把 dataSource 剥出来单独存」
 * 或「重新序列化一遍」的实现，都会让同一份数据产出不同的签名文本，已签报告再也验不过。
 * 落库的字符串必须与请求里的一模一样。</p>
 *
 * <p><b>为什么不 stub {@code objectMapper}：</b>本类关心的正是解析路径。
 * mock 掉 {@code readTree} 等于把被测代码换成桩，测出来的东西与生产无关。</p>
 */
class CarbonDataSourceContractTest {

    /** 官方凭证编号：含全角方括号与连字符前缀段，是 {@code voucherNo} 最容易踩雷的形态。 */
    private static final String VOUCHER_NO = "晋环核告〔2026〕-0123";

    /** 含完整 dataSource 的两数载荷（REQ-S1-05 验收原文的载荷形状）。 */
    private static final String PAYLOAD_WITH_DATA_SOURCE =
            "{\"scope1\":2000,\"scope2\":24000,"
                    + "\"dataSource\":{\"type\":\"THIRD_PARTY_REPORT\","
                    + "\"voucherNo\":\"" + VOUCHER_NO + "\","
                    + "\"issuer\":\"山西省生态环境厅\","
                    + "\"issuedOn\":\"2026-03-15\"}}";

    /** 同一份载荷去掉 dataSource：用于证明声明不参与列计算。 */
    private static final String PAYLOAD_WITHOUT_DATA_SOURCE = "{\"scope1\":2000,\"scope2\":24000}";

    /** 缺 type 的 dataSource：后端不校验声明形状，只保证不误杀。 */
    private static final String PAYLOAD_INCOMPLETE_DATA_SOURCE =
            "{\"scope1\":2000,\"scope2\":24000,\"dataSource\":{\"voucherNo\":\"X-1\"}}";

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
        // save 原样返回入参，便于断言「库里存的是什么」。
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
        request.setTitle("2026年一季度碳排放报告");
        request.setReportType(1);
        request.setEmissionData(emissionData);
        request.setPeriodYear(2026);
        request.setPeriodQuarter(1);
        return request;
    }

    @Test
    @DisplayName("含完整 dataSource 的两数载荷创建成功：四列正确且载荷原文逐字落库")
    void createReport_acceptsPayloadWithCompleteDataSource() {
        CarbonReportResponse response =
                carbonService.createReport(USER, request(PAYLOAD_WITH_DATA_SOURCE));

        assertNotNull(response, "带数据来源声明的两数载荷是 REQ-S1-01 的主路径，不得被拒");

        ArgumentCaptor<CarbonReport> captor = ArgumentCaptor.forClass(CarbonReport.class);
        verify(reportRepository, times(1)).save(captor.capture());
        CarbonReport saved = captor.getValue();

        assertEquals(0, saved.getTotalEmission().compareTo(new BigDecimal("26000")),
                "总量必须是 2000+24000=26000，实际: " + saved.getTotalEmission());
        assertEquals(0, saved.getScope1Emission().compareTo(new BigDecimal("2000")),
                "scope1 必须原样落库，实际: " + saved.getScope1Emission());
        assertEquals(0, saved.getScope2Emission().compareTo(new BigDecimal("24000")),
                "scope2 必须原样落库，实际: " + saved.getScope2Emission());
        assertEquals(PAYLOAD_WITH_DATA_SOURCE, saved.getEmissionData(),
                "emissionData 必须逐字落库——signaturePayload 直接拿它拼字符串，"
                        + "任何重排或剥离都会让签名文本变化");
    }

    @Test
    @DisplayName("dataSource 不参与列计算：有无声明总量都是 26000")
    void dataSource_doesNotAffectColumnTotals() {
        carbonService.createReport(USER, request(PAYLOAD_WITH_DATA_SOURCE));
        carbonService.createReport(USER, request(PAYLOAD_WITHOUT_DATA_SOURCE));

        ArgumentCaptor<CarbonReport> captor = ArgumentCaptor.forClass(CarbonReport.class);
        verify(reportRepository, times(2)).save(captor.capture());
        List<CarbonReport> saved = captor.getAllValues();

        assertEquals(0, saved.get(0).getTotalEmission().compareTo(new BigDecimal("26000")),
                "带声明时总量必须是 26000，实际: " + saved.get(0).getTotalEmission());
        assertEquals(0, saved.get(1).getTotalEmission().compareTo(new BigDecimal("26000")),
                "不带声明时总量必须是 26000，实际: " + saved.get(1).getTotalEmission());
        assertEquals(0, saved.get(0).getTotalEmission().compareTo(saved.get(1).getTotalEmission()),
                "两次总量必须相等——若有实现把 dataSource 里的数值字段"
                        + "（如 issuedOn 的年份）加进求和，这里立刻不等");
    }

    @Test
    @DisplayName("dataSource 缺 type 不影响建单：后端只保证不误杀，形状校验是前端职责")
    void dataSource_missingTypeDoesNotBlockCreation() {
        CarbonReportResponse response =
                carbonService.createReport(USER, request(PAYLOAD_INCOMPLETE_DATA_SOURCE));

        assertNotNull(response, "后端不校验 dataSource 形状：缺 type 只意味着该声明不可判定，不意味着数据非法");

        ArgumentCaptor<CarbonReport> captor = ArgumentCaptor.forClass(CarbonReport.class);
        verify(reportRepository, times(1)).save(captor.capture());

        assertEquals(0, captor.getValue().getTotalEmission().compareTo(new BigDecimal("26000")),
                "缺 type 时总量仍必须是 26000，实际: " + captor.getValue().getTotalEmission());
        assertEquals(PAYLOAD_INCOMPLETE_DATA_SOURCE, captor.getValue().getEmissionData(),
                "载荷原文同样不得被改写：后端无权替企业补全或剔除声明");
    }
}
