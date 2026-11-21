package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.CarbonReportRequest;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.security.JwtUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code scope1 > 0} 不变量（REQ-S1-02 / D-19-03）。
 *
 * <p><b>为什么需要这条不变量：</b>{@code EmissionDataValidator.calculateScopeTotal}
 * 对缺失键恒返回 {@link BigDecimal#ZERO}、永不返回 {@code null}。于是
 * {@code QuotaAllocationService.judge()} 里的 {@code scope1 == null → UNDETERMINED}
 * 分支是死代码，{@code 0} 会直接走「全额盈余」分支——等于凭空发放整份配额。
 *
 * <p><b>为什么两个入口都要拦：</b>REQ-S1-02 的判据是「绕过界面直连
 * {@code POST /carbon/reports} 返回同一业务错误码与同一文案」，那个接口就是
 * {@link CarbonService#createReport}；只拦提交会让审核通过（不经过 submit）
 * 的草稿仍然带着 0 排放进入 {@code judge()}。
 *
 * <p><b>为什么不动 {@code EmissionDataValidator}：</b>它被计算器、导入、预览多条
 * 路径共用；在那里一律拒绝 {@code scope1=0} 会连「电网企业只有范围二」这类
 * 合理场景一起打死。不变量属于主路径，属于本服务的两个写入口。
 */
class CarbonScope1InvariantTest {

    /** 缺失 scope1：这是「绕过界面直连 POST /carbon/reports」的典型形态。 */
    private static final String MISSING_SCOPE1 = "{\"scope2\":24000}";

    /** scope1 显式为 0：与「缺失」同等语义（都是「没有直接排放」），错误码必须相同。 */
    private static final String ZERO_SCOPE1 = "{\"scope1\":0,\"scope2\":24000}";

    /** 合法载荷：范围一为正。 */
    private static final String POSITIVE_SCOPE1 = "{\"scope1\":2000,\"scope2\":24000}";

    private static final int CODE_SUBMIT_FAILED = 3001;

    private CarbonReportRepository reportRepository;
    private EnterpriseRepository enterpriseRepository;
    private DigitalSignatureService digitalSignatureService;
    private CarbonService carbonService;

    @BeforeEach
    void setUp() {
        reportRepository = mock(CarbonReportRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);
        digitalSignatureService = mock(DigitalSignatureService.class);

        Enterprise enterprise = Enterprise.builder().userId(1L).enterpriseName("测试企业").build();
        enterprise.setId(10L);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(enterprise));
        when(reportRepository.save(any(CarbonReport.class))).thenAnswer(i -> i.getArgument(0));
    }

    /**
     * 装配照抄 {@code CarbonReportFieldMappingTest.buildService()}：14 个构造参数，
     * 只把与签名相关的依赖留成字段以便个案打桩。
     *
     * <p>{@code objectMapper} 必须是真实实例：{@code createReport} 要真的把载荷
     * 解析成三范围数值，mock 的 {@code readTree} 返回 null 会让 scope1 判成 0 之外的东西。
     */
    private void buildService() {
        carbonService = new CarbonService(
                reportRepository,
                enterpriseRepository,
                mock(com.oaiss.chain.repository.UserRepository.class),
                new ObjectMapper(),
                mock(CreditScoreService.class),
                mock(EmissionRatingService.class),
                mock(BlockchainServicePort.class),
                digitalSignatureService,
                mock(CertificateGateService.class),
                mock(QuotaAllocationService.class),
                mock(com.oaiss.chain.repository.IndustryBenchmarkRepository.class),
                new UnitConversionService(),
                mock(CarbonCoinService.class),
                mock(com.oaiss.chain.repository.ReportChainRecordRepository.class),
                mock(com.oaiss.chain.repository.ReportReviewHistoryRepository.class));
    }

    private static JwtUserDetails enterpriseUser() {
        JwtUserDetails user = new JwtUserDetails();
        user.setUserId(1L);
        user.setUsername("enterprise001");
        return user;
    }

    private static CarbonReportRequest requestWith(String emissionData) {
        CarbonReportRequest request = new CarbonReportRequest();
        request.setAccountingPeriod("2026-Q1");
        request.setTitle("2026年一季度碳排放报告");
        request.setReportType(1);
        request.setEmissionData(emissionData);
        return request;
    }

    // ==================== createReport：直连 POST /carbon/reports 的入口 ====================

    @Test
    @DisplayName("createReport 拒绝缺失 scope1：code=3001 且不落库")
    void createReport_rejectsMissingScope1() {
        buildService();

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(enterpriseUser(), requestWith(MISSING_SCOPE1)),
                "{\"scope2\":24000} 没有范围一，必须被拒（否则 0 会被判为全额盈余）");

        assertEquals(CODE_SUBMIT_FAILED, ex.getCode(), "错误码必须是 3001，不是 3003/3005");
        assertTrue(ex.getMessage().contains("范围一"),
                "文案须点名「范围一」，实际: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("大于 0"),
                "文案须写明「大于 0」，实际: " + ex.getMessage());
        verify(reportRepository, never()).save(any());
    }

    @Test
    @DisplayName("createReport 拒绝 scope1=0：code=3001 且不落库")
    void createReport_rejectsZeroScope1() {
        buildService();

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(enterpriseUser(), requestWith(ZERO_SCOPE1)),
                "显式填 0 与缺失同等对待，都必须拒绝");

        assertEquals(CODE_SUBMIT_FAILED, ex.getCode(), "错误码必须是 3001，不是 3003/3005");
        assertTrue(ex.getMessage().contains("范围一"), "实际: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("大于 0"), "实际: " + ex.getMessage());
        verify(reportRepository, never()).save(any());
    }

    @Test
    @DisplayName("createReport 放行 scope1>0：正常落库，scope1Emission 原样保存")
    void createReport_acceptsPositiveScope1() {
        buildService();

        CarbonReportResponse response = carbonService.createReport(
                enterpriseUser(), requestWith(POSITIVE_SCOPE1));

        assertNotNull(response);
        verify(reportRepository, times(1)).save(any(CarbonReport.class));
        assertEquals(0, new BigDecimal("2000").compareTo(response.getScope1Emission()),
                "scope1 必须原样落库，实际: " + response.getScope1Emission());
    }

    // ==================== submitReport：草稿推进为已提交的入口 ====================

    /** 存量为草稿的企业报告，enterpriseId 与 stub 企业一致（否则先被越权判断拦下）。 */
    private CarbonReport draftWith(String emissionData) {
        CarbonReport report = CarbonReport.builder()
                .reportNo("CR2026Q10001")
                .enterpriseId(10L)
                .submitterId(1L)
                .accountingPeriod("2026-Q1")
                .title("2026年一季度碳排放报告")
                .reportType(1)
                .emissionData(emissionData)
                .status(ReportStatusEnum.DRAFT.getCode())
                .totalEmission(BigDecimal.ZERO)
                .build();
        report.setId(1L);
        return report;
    }

    @Test
    @DisplayName("submitReport 拒绝 scope1=0 的存量草稿：code=3001，状态保持 DRAFT，不落库")
    void submitReport_rejectsZeroScope1AndKeepsDraft() {
        buildService();
        CarbonReport report = draftWith(ZERO_SCOPE1);
        when(reportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(report));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.submitReport(enterpriseUser(), 1L),
                "草稿的 scope1=0 同样不能推进为已提交");

        assertEquals(CODE_SUBMIT_FAILED, ex.getCode(), "错误码必须是 3001，与创建路径同码");
        assertTrue(ex.getMessage().contains("范围一"), "实际: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("大于 0"), "实际: " + ex.getMessage());
        assertEquals(ReportStatusEnum.DRAFT.getCode(), report.getStatus(),
                "被拒后状态必须仍是 DRAFT——不能出现「已提交但被拒」的半状态");
        verify(reportRepository, never()).save(any());
    }

    /**
     * 文案同源证明：同一份 {@code {"scope1":0,...}} 载荷走两条入口，异常消息必须逐字相等。
     *
     * <p>这条用例的价值不在于覆盖分支，而在于<b>结构性禁止</b>「各写一套文案」：
     * 两个入口只要有一处把措辞改了（哪怕只是标点），这里就红。
     */
    @Test
    @DisplayName("两条入口的拒绝文案同源：同一载荷逐字相等")
    void bothEntries_shareOneMessage() {
        buildService();
        CarbonReport report = draftWith(ZERO_SCOPE1);
        when(reportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(report));

        CarbonException fromCreate = assertThrows(CarbonException.class,
                () -> carbonService.createReport(enterpriseUser(), requestWith(ZERO_SCOPE1)));
        CarbonException fromSubmit = assertThrows(CarbonException.class,
                () -> carbonService.submitReport(enterpriseUser(), 1L));

        assertEquals(fromCreate.getMessage(), fromSubmit.getMessage(),
                "两条路径必须共用 assertScope1Positive 的同一句文案");
        assertEquals(fromCreate.getCode(), fromSubmit.getCode());
    }

    @Test
    @DisplayName("submitReport 放行 scope1>0 的草稿：推进为 SUBMITTED")
    void submitReport_acceptsPositiveScope1() {
        buildService();
        CarbonReport report = draftWith(POSITIVE_SCOPE1);
        when(reportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(report));
        when(digitalSignatureService.signReport(any(), any()))
                .thenReturn(com.oaiss.chain.dto.SignatureResult.builder()
                        .signature("SIG-OK").build());

        CarbonReportResponse response = carbonService.submitReport(enterpriseUser(), 1L);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.SUBMITTED.getCode(), response.getStatus(),
                "正数载荷不得被误拦");
        verify(reportRepository, times(1)).save(any(CarbonReport.class));
    }
}
