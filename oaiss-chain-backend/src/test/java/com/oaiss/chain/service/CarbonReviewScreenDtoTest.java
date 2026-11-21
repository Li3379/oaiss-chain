package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.dto.DataSourceDeclarationDto;
import com.oaiss.chain.dto.PriorEmissionDto;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.Reviewer;
import com.oaiss.chain.entity.User;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.IndustryBenchmarkRepository;
import com.oaiss.chain.repository.ReportChainRecordRepository;
import com.oaiss.chain.repository.ReportReviewHistoryRepository;
import com.oaiss.chain.repository.ReviewerRepository;
import com.oaiss.chain.repository.UserRepository;
import com.oaiss.chain.security.JwtUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 审核一屏的 DTO 下发契约（REQ-S3-01..04 / D-22-07 / D-22-10 / D-22-11）。
 *
 * <p><b>为什么单独立类：</b>这一组字段的失败模式都是「静默错值」——来源判定用了
 * 错的判据（voucherNo 而不是 type）、两数报告取不到因子年度、上期把被驳回的报告
 * 当成上期、无历史时轮次返回 0。这些都不会抛异常，只会在审核员眼前显示一条
 * 看似合理的错误信息，所以必须逐条钉住。</p>
 *
 * <p><b>为什么不启 Spring：</b>{@code CarbonService} 的依赖全部是接口，
 * 手工装配比 {@code @SpringBootTest} 快一个数量级，也不会因为容量/上下文差异
 * 掩盖「解析判据」这类纯逻辑缺陷。ObjectMapper 用真实实例——本类关心的正是解析路径。</p>
 *
 * <p><b>两条轮次通道各断言一次：</b>详情返回写 {@code CarbonReportResponse.lastReviewRound}
 * （DTO），列表页写 {@code CarbonReport.lastReviewRound}（实体 @Transient）。
 * 只测其中一条时，「另一条忘了填」会在真实页面上表现为恒空，而测试全绿。</p>
 */
class CarbonReviewScreenDtoTest {

    private static final Long REPORT_ID = 11L;
    private static final Long ENTERPRISE_ID = 5L;

    /** 完整声明 + 两数载荷的国标参数（含 gridFactorYear / gridFactorSource，但无 templateType）。 */
    private static final String TWO_NUMBER_PAYLOAD = "{"
            + "\"scope1\":2000,"
            + "\"scope2\":[{\"name\":\"净购入电量\",\"activity_data\":12345,\"emission_factor\":0.5703}],"
            + "\"nationalStandardInputs\":{"
            + "\"purchasedElectricity\":12345,"
            + "\"electricityEmissionFactor\":0.5703,"
            + "\"gridEmissionFactor\":0.5703,"
            + "\"gridFactorYear\":2022,"
            + "\"gridFactorSource\":\"生态环境部 2023-02-04 通知（环办气候函）\"},"
            + "\"dataSource\":{\"type\":\"THIRD_PARTY_REPORT\","
            + "\"voucherNo\":\"晋环核告〔2026〕-0123\","
            + "\"issuer\":\"山西省生态环境厅\","
            + "\"issuedOn\":\"2026-03-15\"}}";

    /** 历史 25 参载荷：有 templateType，没有 gridFactor* 三个键。 */
    private static final String HISTORICAL_25_PARAM_PAYLOAD = "{"
            + "\"scope1\":[{\"name\":\"原煤\",\"activity_data\":100,\"emission_factor\":2.5}],"
            + "\"nationalStandardInputs\":{"
            + "\"templateType\":\"POWGEN_25\","
            + "\"rawCoalNcv\":20000,\"rawCoalCc\":26.18}}";

    /** 有 dataSource 键但 type 为空串：按 D-22-08 判为「未声明」，整体为 null。 */
    private static final String PAYLOAD_WITHOUT_SOURCE_TYPE = "{"
            + "\"scope1\":2000,"
            + "\"dataSource\":{\"voucherNo\":\"X-1\"}}";

    private final ObjectMapper objectMapper = new ObjectMapper();

    private CarbonReportRepository carbonReportRepository;
    private EnterpriseRepository enterpriseRepository;
    private UserRepository userRepository;
    private ReportReviewHistoryRepository reportReviewHistoryRepository;
    private CarbonService carbonService;

    private JwtUserDetails currentUser;
    private CarbonReport report;

    @BeforeEach
    void setUp() {
        carbonReportRepository = mock(CarbonReportRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);
        userRepository = mock(UserRepository.class);
        reportReviewHistoryRepository = mock(ReportReviewHistoryRepository.class);

        carbonService = new CarbonService(
                carbonReportRepository,
                enterpriseRepository,
                userRepository,
                objectMapper,
                mock(CreditScoreService.class),
                mock(EmissionRatingService.class),
                mock(BlockchainServicePort.class),
                mock(DigitalSignatureService.class),
                mock(CertificateGateService.class),
                mock(QuotaAllocationService.class),
                mock(IndustryBenchmarkRepository.class),
                new UnitConversionService(),
                mock(CarbonCoinService.class),
                mock(ReportChainRecordRepository.class),
                reportReviewHistoryRepository);

        currentUser = new JwtUserDetails();
        currentUser.setUserId(1L);
        currentUser.setUsername("reviewer");

        report = CarbonReport.builder()
                .reportNo("CR20260101001")
                .enterpriseId(ENTERPRISE_ID)
                .submitterId(1L)
                .accountingPeriod("2026-Q1")
                .title("2026 年一季度碳排放报告")
                .reportType(1)
                .emissionData(TWO_NUMBER_PAYLOAD)
                .status(ReportStatusEnum.SUBMITTED.getCode())
                .periodYear(2026)
                .periodQuarter(1)
                .scope1Emission(new BigDecimal("2000"))
                .scope2Emission(new BigDecimal("7040.36"))
                .totalEmission(new BigDecimal("9040.36"))
                .build();
        report.setId(REPORT_ID);
        // 无签名 → 验签直接返回 null，不触发 digitalSignatureService（保持本类聚焦）
        report.setSignatureData(null);

        when(carbonReportRepository.findByIdAndDeletedFalse(REPORT_ID)).thenReturn(Optional.of(report));
        // 默认无上期、无审核历史：每条用例按需覆盖
        when(carbonReportRepository.findPriorPeriodCandidates(
                eq(ENTERPRISE_ID), any(), any(), eq(ReportStatusEnum.REJECTED.getCode()), any(Pageable.class)))
                .thenReturn(List.of());
        when(reportReviewHistoryRepository.findMaxRoundNoByReportId(REPORT_ID))
                .thenReturn(Optional.empty());
    }

    // ==================== 来源声明（判据是 type）====================

    @Test
    @DisplayName("dataSource 完整 → 四个字段逐一透出（凭证编号里的全角括号原样保留）")
    void dataSourceComplete_exposesFourFields() {
        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        DataSourceDeclarationDto ds = response.getDataSource();
        assertNotNull(ds, "完整声明必须下发；若为 null，审核员只能看到「未声明来源」");
        assertEquals("THIRD_PARTY_REPORT", ds.getType());
        assertEquals("晋环核告〔2026〕-0123", ds.getVoucherNo());
        assertEquals("山西省生态环境厅", ds.getIssuer());
        assertEquals("2026-03-15", ds.getIssuedOn());
    }

    @Test
    @DisplayName("无 dataSource 键 → 来源为 null（前端渲染「未声明来源」，不推断）")
    void dataSourceAbsent_isNull() {
        report.setEmissionData("{\"scope1\":2000,\"scope2\":24000}");

        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        assertNull(response.getDataSource(), "缺失就是缺失：不得凭空构造一个来源对象");
    }

    @Test
    @DisplayName("有 dataSource 键但 type 为空 → null（判据是 type，不是 voucherNo）")
    void dataSourceWithoutType_isNull() {
        report.setEmissionData(PAYLOAD_WITHOUT_SOURCE_TYPE);

        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        assertNull(response.getDataSource(),
                "只有 voucherNo 的对象不是可判定的声明；若这里返回非 null，"
                        + "「已声明」与「未声明」在界面上就无法区分（D-22-08）");
    }

    // ==================== 因子与净购电量 ====================

    @Test
    @DisplayName("两数载荷（有 nationalStandardInputs，无 templateType）→ 因子四字段透出，年度取到 2022")
    void twoNumberPayload_exposesFactorFields() {
        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        assertEquals(Integer.valueOf(2022), response.getGridFactorYear(),
                "两数报告的因子年度就在载荷里；取不到就会误渲染成「因子年度未下发」");
        assertEquals("生态环境部 2023-02-04 通知（环办气候函）", response.getGridFactorSource());
        assertEquals(0, response.getPurchasedElectricity().compareTo(new BigDecimal("12345")));
        assertEquals(0, response.getElectricityEmissionFactor().compareTo(new BigDecimal("0.5703")));
    }

    @Test
    @DisplayName("历史 25 参载荷（无 gridFactor*）→ 三个因子字段为 null（前端据此走企业填报口径脚注）")
    void historicalPayload_leavesFactorFieldsNull() {
        report.setEmissionData(HISTORICAL_25_PARAM_PAYLOAD);

        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        assertNull(response.getGridFactorYear(), "缺失不得回退到前端常量 GRID_FACTOR_YEAR=2022");
        assertNull(response.getGridFactorSource());
        assertNull(response.getPurchasedElectricity());
        assertNull(response.getElectricityEmissionFactor());
    }

    // ==================== 上期对比 ====================

    @Test
    @DisplayName("有上期 → priorEmission 六个字段来自上一份非驳回报告")
    void priorEmissionPresent_mapsAllFields() {
        CarbonReport prior = CarbonReport.builder()
                .reportNo("CR2025Q4001")
                .enterpriseId(ENTERPRISE_ID)
                .accountingPeriod("2025-Q4")
                .reportType(1)
                .emissionData("{}")
                .status(ReportStatusEnum.APPROVED.getCode())
                .scope1Emission(new BigDecimal("1900"))
                .scope2Emission(new BigDecimal("6800"))
                .scope3Emission(new BigDecimal("100"))
                .totalEmission(new BigDecimal("8800"))
                .build();
        prior.setId(88L);
        when(carbonReportRepository.findPriorPeriodCandidates(
                eq(ENTERPRISE_ID), eq(2026), eq(1),
                eq(ReportStatusEnum.REJECTED.getCode()), any(Pageable.class)))
                .thenReturn(List.of(prior));

        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        PriorEmissionDto priorDto = response.getPriorEmission();
        assertNotNull(priorDto, "有上期时必须下发，否则对照表整列显示「无上期」");
        assertEquals("CR2025Q4001", priorDto.getReportNo());
        assertEquals("2025-Q4", priorDto.getAccountingPeriod());
        assertEquals(0, priorDto.getScope1Emission().compareTo(new BigDecimal("1900")));
        assertEquals(0, priorDto.getScope2Emission().compareTo(new BigDecimal("6800")));
        assertEquals(0, priorDto.getScope3Emission().compareTo(new BigDecimal("100")));
        assertEquals(0, priorDto.getTotalEmission().compareTo(new BigDecimal("8800")));
    }

    @Test
    @DisplayName("无上期 → priorEmission 为 null（前端渲染「无上期」，绝不补 0）")
    void priorEmissionAbsent_isNull() {
        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        assertNull(response.getPriorEmission());
    }

    @Test
    @DisplayName("年度推不出来时不查上期（不得拿最新一份报告冒充上一期）")
    void priorEmissionWithoutYear_skipsQuery() {
        report.setPeriodYear(null);
        report.setAccountingPeriod(null);

        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        assertNull(response.getPriorEmission());
        org.mockito.Mockito.verify(carbonReportRepository, org.mockito.Mockito.never())
                .findPriorPeriodCandidates(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("periodYear 缺失但 accountingPeriod 带 '2025-Q2' → 从周期串反解出年度与季度")
    void priorEmissionFallsBackToAccountingPeriod() {
        report.setPeriodYear(null);
        report.setPeriodQuarter(null);
        report.setAccountingPeriod("2025-Q2");

        carbonService.getReport(currentUser, REPORT_ID);

        org.mockito.Mockito.verify(carbonReportRepository).findPriorPeriodCandidates(
                eq(ENTERPRISE_ID), eq(2025), eq(2),
                eq(ReportStatusEnum.REJECTED.getCode()), any(Pageable.class));
    }

    // ==================== 轮次：详情 DTO 通道 ====================

    @Test
    @DisplayName("详情路径：无审核历史 → lastReviewRound 为 null（不是 0）")
    void detailLastReviewRound_nullWhenNoHistory() {
        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        assertNull(response.getLastReviewRound(),
                "「尚无审核事件」与「第 0 轮」是两件事；写 0 会让前端把两者混为一谈");
    }

    @Test
    @DisplayName("详情路径：有 2 条历史 → lastReviewRound 为 2")
    void detailLastReviewRound_equalsMaxRound() {
        when(reportReviewHistoryRepository.findMaxRoundNoByReportId(REPORT_ID)).thenReturn(Optional.of(2));

        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        assertEquals(Integer.valueOf(2), response.getLastReviewRound());
        // 实体上的同名字段不得被这条路径填充：它只服务列表，混用会让「谁写的」不可追踪
        assertNull(report.getLastReviewRound());
    }

    // ==================== 轮次：列表实体通道 ====================

    @Test
    @DisplayName("列表路径：ReviewerService.getPendingReports 用批量方法回填实体 lastReviewRound = 2")
    void listLastReviewRoundFilledOnEntity() {
        ReviewerRepository reviewerRepository = mock(ReviewerRepository.class);
        CarbonService delegatedCarbonService = mock(CarbonService.class);

        Reviewer reviewer = Reviewer.builder()
                .userId(11L)
                .completedReviews(0)
                .level(2)
                .organization("OAISS Review")
                .build();
        reviewer.setDeleted(false);
        User user = User.builder().username("reviewer").password("x").realName("Alice").userType(2).build();

        CarbonReport pending = CarbonReport.builder()
                .reportNo("CR-PENDING-1")
                .enterpriseId(ENTERPRISE_ID)
                .submitterId(1L)
                .accountingPeriod("2026-Q1")
                .title("待审报告")
                .reportType(1)
                .emissionData("{}")
                .status(ReportStatusEnum.SUBMITTED.getCode())
                .build();
        pending.setId(REPORT_ID);

        when(reviewerRepository.findByUserIdAndDeletedFalse(11L)).thenReturn(Optional.of(reviewer));
        when(userRepository.findByIdAndDeletedFalse(11L)).thenReturn(Optional.of(user));
        when(carbonReportRepository.findByStatusAndDeletedFalse(
                eq(ReportStatusEnum.SUBMITTED.getCode()), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(pending)));
        when(enterpriseRepository.findById(ENTERPRISE_ID)).thenReturn(Optional.empty());
        when(delegatedCarbonService.verifyReportSignature(pending)).thenReturn(null);
        // 批量方法返回 Object[]{reportId, MAX(round_no)}；此处刻意用 Long 模拟 Hibernate 的推导
        when(reportReviewHistoryRepository.findMaxRoundNoByReportIds(any()))
                .thenReturn(List.<Object[]>of(new Object[]{REPORT_ID, 2L}));

        ReviewerService reviewerService = new ReviewerService(
                reviewerRepository,
                carbonReportRepository,
                enterpriseRepository,
                userRepository,
                delegatedCarbonService,
                reportReviewHistoryRepository);

        Page<CarbonReport> page = reviewerService.getPendingReports(11L, 1, 10);

        assertEquals(Integer.valueOf(2), page.getContent().get(0).getLastReviewRound(),
                "列表页的轮次写的是实体字段；若这条通道没接上，列表「审核轮次」列永远为空");
        // 必须走批量，不得逐行查询（两个标签页 × 每次翻页）
        org.mockito.Mockito.verify(reportReviewHistoryRepository, org.mockito.Mockito.times(1))
                .findMaxRoundNoByReportIds(any());
        org.mockito.Mockito.verify(reportReviewHistoryRepository, org.mockito.Mockito.never())
                .findMaxRoundNoByReportId(any());
    }

    @Test
    @DisplayName("列表路径：无历史的行保持 null（批量方法不返回该 id）")
    void listLastReviewRoundStaysNullWithoutHistory() {
        ReviewerRepository reviewerRepository = mock(ReviewerRepository.class);
        CarbonService delegatedCarbonService = mock(CarbonService.class);

        Reviewer reviewer = Reviewer.builder().userId(11L).completedReviews(0).level(2)
                .organization("OAISS Review").build();
        reviewer.setDeleted(false);
        User user = User.builder().username("reviewer").password("x").realName("Alice").userType(2).build();

        CarbonReport pending = CarbonReport.builder()
                .reportNo("CR-PENDING-2").enterpriseId(ENTERPRISE_ID).submitterId(1L)
                .accountingPeriod("2026-Q1").title("待审报告").reportType(1)
                .emissionData("{}").status(ReportStatusEnum.SUBMITTED.getCode()).build();
        pending.setId(REPORT_ID);

        when(reviewerRepository.findByUserIdAndDeletedFalse(11L)).thenReturn(Optional.of(reviewer));
        when(userRepository.findByIdAndDeletedFalse(11L)).thenReturn(Optional.of(user));
        when(carbonReportRepository.findByStatusAndDeletedFalse(
                eq(ReportStatusEnum.SUBMITTED.getCode()), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(pending)));
        when(enterpriseRepository.findById(ENTERPRISE_ID)).thenReturn(Optional.empty());
        when(delegatedCarbonService.verifyReportSignature(pending)).thenReturn(null);
        when(reportReviewHistoryRepository.findMaxRoundNoByReportIds(any())).thenReturn(List.of());

        ReviewerService reviewerService = new ReviewerService(
                reviewerRepository, carbonReportRepository, enterpriseRepository,
                userRepository, delegatedCarbonService, reportReviewHistoryRepository);

        Page<CarbonReport> page = reviewerService.getPendingReports(11L, 1, 10);

        assertNull(page.getContent().get(0).getLastReviewRound());
        // 未被批量结果覆盖的实体不得残留上一页的值（对象复用时最容易发生）
        assertEquals(1, page.getContent().stream()
                .filter(r -> Objects.isNull(r.getLastReviewRound())).count());
    }

    // ==================== 未申报 ≠ 0（CR-03）====================

    /**
     * 两数报告的真实形态：载荷里**根本没有** scope2 键（纯自备电厂不购电）。
     *
     * <p>入库时 {@code calculateScopeTotal} 对缺键返回 {@code BigDecimal.ZERO}（求和承重），
     * 所以实体列是 0。DTO 必须把它还原成 {@code null}，否则前端 R5 判据
     * （{@code num() === null}）永不触发，审核表把「未申报」渲染成「0」——
     * 正是 UI-SPEC §S1.1 明令禁止的那件事。</p>
     */
    @Test
    @DisplayName("载荷无 scope2 键 → DTO 下发 null（未申报），不是 0")
    void scope2AbsentInPayload_deliversNullNotZero() {
        report.setEmissionData("{\"scope1\":2000}");
        report.setScope2Emission(java.math.BigDecimal.ZERO); // 模拟入库时被求和逻辑写成 0

        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        assertNull(response.getScope2Emission(),
                "载荷无 scope2 键时 DTO 必须为 null（未申报）；下发 0 会让审核表显示「0」");
    }

    /** 反向守卫：载荷**显式**写了 scope2=0 是「申报了 0」，不能也被改成 null。 */
    @Test
    @DisplayName("载荷显式 scope2=0 → DTO 保留 0（申报了 0 与未申报是两件事）")
    void scope2ExplicitZero_staysZero() {
        report.setEmissionData("{\"scope1\":2000,\"scope2\":0}");
        report.setScope2Emission(java.math.BigDecimal.ZERO);

        CarbonReportResponse response = carbonService.getReport(currentUser, REPORT_ID);

        assertNotNull(response.getScope2Emission(),
                "显式申报 0 是真实申报值，不得被降级成「未申报」");
        assertEquals(0, response.getScope2Emission().compareTo(java.math.BigDecimal.ZERO));
    }
}
