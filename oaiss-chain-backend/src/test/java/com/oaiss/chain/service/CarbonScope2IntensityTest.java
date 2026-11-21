package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.IndustryBenchmark;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.util.EmissionIntensitySanity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 强度判定的分子与分母（REQ-S1-06 / T-19-23 / T-19-24）。
 *
 * <p><b>这条需求不是「加功能」，是「锁住现状」。</b>{@code enrichIntensity} 现在就是
 * {@code totalEmission ÷ outputQuantity}，而 {@code totalEmission} 含 scope2。
 * 于是「含 scope2 的报告会不会被系统性判成越界」这个问题的答案是「不会」——
 * 只要分子分母不再被人改动。</p>
 *
 * <p><b>两种改动都能在既有用例全绿的情况下发生</b>，这正是本类存在的理由：
 * <ol>
 *   <li>把分子改成「只算 scope1」——含 scope2 的火电报告集体落到基准 1/3 以下，
 *       审核员看到满屏「强度严重偏离」，进而怀疑数据而非怀疑公式；</li>
 *   <li>把分母换成别的量（产量缺失时拿排放量或配额凑）——强度从此永远「可评估」，
 *       {@code INTENSITY_UNAVAILABLE} 变成死代码，缺数据的报告也被下一个结论。</li>
 * </ol>
 *
 * <p><b>为什么必须走 {@code getReport}：</b>列表路径（{@code toResponse}）刻意不查基准值
 * （N+1，T-15-41），那里的 {@code intensityCode} 恒为 {@code INTENSITY_NO_BENCHMARK}。
 * 在列表路径上断言只会得到「永远 NO_BENCHMARK」的假结论——这与「公式测不到」是同一类错误。</p>
 */
class CarbonScope2IntensityTest {

    /** 2026 年度 I 类机组基准值，与 V26__seed_power_benchmarks.sql 逐位一致。 */
    private static final BigDecimal BENCHMARK_2026_CLASS_I = new BigDecimal("0.7894");

    /** 26000 / 30000 = 0.866666…，按 6 位 HALF_UP 记为 0.866667。 */
    private static final BigDecimal EXPECTED_INTENSITY = new BigDecimal("0.866667");

    private CarbonReportRepository reportRepository;
    private EnterpriseRepository enterpriseRepository;
    private com.oaiss.chain.repository.IndustryBenchmarkRepository industryBenchmarkRepository;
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
        industryBenchmarkRepository =
                mock(com.oaiss.chain.repository.IndustryBenchmarkRepository.class);

        // toResponse 会按 enterpriseId 查企业名；不给 stub 会走到 orElse(null)，不影响断言，
        // 但显式给出更贴近真实路径。
        Enterprise enterprise = Enterprise.builder().userId(1L).enterpriseName("测试企业").build();
        enterprise.setId(10L);
        when(enterpriseRepository.findById(10L)).thenReturn(Optional.of(enterprise));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(enterprise));

        // 14 参装配与 CarbonReportFieldMappingTest.buildService() 一致。
        carbonService = new CarbonService(
                reportRepository,
                enterpriseRepository,
                mock(com.oaiss.chain.repository.UserRepository.class),
                new ObjectMapper(),
                mock(CreditScoreService.class),
                mock(EmissionRatingService.class),
                mock(BlockchainServicePort.class),
                mock(DigitalSignatureService.class),
                mock(CertificateGateService.class),
                mock(QuotaAllocationService.class),
                industryBenchmarkRepository,
                new UnitConversionService(),
                mock(CarbonCoinService.class),
                mock(com.oaiss.chain.repository.ReportChainRecordRepository.class),
                mock(com.oaiss.chain.repository.ReportReviewHistoryRepository.class));
    }

    /** 2026 年度 I 类机组基准值夹具，照抄 {@code CarbonServiceTest.benchmark(...)}。 */
    private IndustryBenchmark benchmark(BigDecimal value) {
        return IndustryBenchmark.builder()
                .industryCode(IndustryBenchmark.INDUSTRY_POWER)
                .unitType("I")
                .benchmarkYear(2026)
                .benchmarkKind(IndustryBenchmark.KIND_GENERATION)
                .benchmarkValue(value)
                .benchmarkUnit("tCO2/MWh")
                .build();
    }

    private void stubBenchmark() {
        stubBenchmark(BENCHMARK_2026_CLASS_I);
    }

    private void stubBenchmark(BigDecimal value) {
        when(industryBenchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        IndustryBenchmark.INDUSTRY_POWER, "I", 2026,
                        IndustryBenchmark.KIND_GENERATION))
                .thenReturn(Optional.of(benchmark(value)));
    }

    /**
     * 详情页读到的那份报告。
     *
     * <p>{@code unitType} 与 {@code periodYear} 是到达基准值分支的前提：缺任一，
     * {@code enrichIntensity} 根本不会查库，返回的码是 NO_BENCHMARK——那时断言 NORMAL
     * 与否都无法说明公式的对错。两者都在这里显式给出。</p>
     */
    private CarbonReport storedReport(BigDecimal total, BigDecimal scope1,
                                      BigDecimal scope2, BigDecimal output) {
        CarbonReport report = CarbonReport.builder()
                .reportNo("CR2026Q10001")
                .enterpriseId(10L)
                .submitterId(1L)
                .accountingPeriod("2026-Q1")
                .title("2026年一季度碳排放报告")
                .reportType(1)
                .emissionData("{\"scope1\":" + scope1.toPlainString()
                        + ",\"scope2\":" + scope2.toPlainString() + "}")
                .status(com.oaiss.chain.enums.ReportStatusEnum.APPROVED.getCode())
                .totalEmission(total)
                .scope1Emission(scope1)
                .scope2Emission(scope2)
                .outputQuantity(output)
                .outputUnit("MWh")
                .unitType("I")
                .periodYear(2026)
                .periodQuarter(1)
                .build();
        report.setId(1L);
        return report;
    }

    private CarbonReportResponse load(CarbonReport report) {
        when(reportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(report));
        return carbonService.getReport(USER, 1L);
    }

    @Test
    @DisplayName("含 scope2 的报告在合理产量下判 INTENSITY_NORMAL（26000÷30000=0.866667）")
    void reportWithScope2_isNormalAtReasonableOutput() {
        stubBenchmark();

        CarbonReportResponse response = load(storedReport(
                new BigDecimal("26000"), new BigDecimal("2000"), new BigDecimal("24000"),
                new BigDecimal("30000")));

        assertTrue(response.getIntensityAssessable(),
                "产量与基准值都齐备，强度必须可评估");
        assertEquals(EmissionIntensitySanity.CODE_NORMAL, response.getIntensityCode(),
                "0.866667 落在 0.7894 的 1/3~3 倍区间内，不得判为越界");
        assertNull(response.getIntensityDetail(),
                "只有越界才给可解释文案，NORMAL 必须是 null");
        assertEquals(EXPECTED_INTENSITY, response.getIntensityTco2PerMwh(),
                "强度必须逐位等于 26000÷30000，实际: " + response.getIntensityTco2PerMwh());
    }

    /**
     * 分子就是 {@code totalEmission}，不是 {@code scope1}。
     *
     * <p>只改 scope1（2000 → 5000）而总量不变：若分子是总量，强度恒为 0.866667；
     * 若有人把分子改成 scope1，这里立刻变成 5000/30000 = 0.166667，
     * 低于下界 0.263133 → OUT_OF_RANGE，本用例当场红。</p>
     */
    @Test
    @DisplayName("分子是 totalEmission 不是 scope1：只改 scope1 时强度不变")
    void numeratorIsTotalEmissionNotScope1() {
        stubBenchmark();

        CarbonReportResponse response = load(storedReport(
                new BigDecimal("26000"), new BigDecimal("5000"), new BigDecimal("24000"),
                new BigDecimal("30000")));

        assertEquals(EmissionIntensitySanity.CODE_NORMAL, response.getIntensityCode(),
                "总量仍是 26000，结论必须仍是 NORMAL——"
                        + "若判成 OUT_OF_RANGE，说明分子被换成了 scope1");
        assertEquals(EXPECTED_INTENSITY, response.getIntensityTco2PerMwh(),
                "scope1 从 2000 改到 5000 不该让强度移动分毫，实际: "
                        + response.getIntensityTco2PerMwh());
    }

    /**
     * 分母只为 {@code outputQuantity}：产量为 0 时不可评估，且不得去查基准值。
     *
     * <p>{@code verifyNoInteractions} 是本用例的实质断言：它禁止任何「产量缺失时
     * 拿别的量凑分母」的实现——那种实现为了让强度「看起来有值」，一定会先查一次基准值。</p>
     */
    @Test
    @DisplayName("分母只为 outputQuantity：产量为 0 时 INTENSITY_UNAVAILABLE 且不查基准值")
    void denominatorIsOutputQuantityOnly() {
        CarbonReportResponse response = load(storedReport(
                new BigDecimal("26000"), new BigDecimal("2000"), new BigDecimal("24000"),
                BigDecimal.ZERO));

        assertFalse(response.getIntensityAssessable(),
                "产量为 0 无法构成强度，必须不可评估");
        assertEquals(EmissionIntensitySanity.CODE_UNAVAILABLE, response.getIntensityCode(),
                "结论码必须是 UNAVAILABLE，不能用 NO_BENCHMARK 冒充");
        assertNull(response.getIntensityTco2PerMwh(),
                "不可评估时不得给出任何强度值（给出数值就等于换了个分母）");
        verifyNoInteractions(industryBenchmarkRepository);
    }

    /**
     * 越界由「排放 ÷ 产量」的比值决定，而不是「只要含 scope2 就越界」。
     *
     * <p>与用例 1 构成对照：同一份 26000 tCO2e 的报告，产量 30000 判 NORMAL、
     * 产量 100 判 OUT_OF_RANGE。这证明越界是数据问题（产量填错量级），
     * 不是 scope2 进入分子的副作用。</p>
     */
    @Test
    @DisplayName("scope2 极大但产量极低时才越界：越界是数据问题不是公式问题")
    void outOfRangeFollowsRatioNotScope2Presence() {
        stubBenchmark();

        CarbonReportResponse response = load(storedReport(
                new BigDecimal("26000"), new BigDecimal("2000"), new BigDecimal("24000"),
                new BigDecimal("100")));

        assertTrue(response.getIntensityAssessable());
        assertEquals(EmissionIntensitySanity.CODE_OUT_OF_RANGE, response.getIntensityCode(),
                "260 tCO2/MWh 远超基准 0.7894 的 3 倍，必须提示审核员");
        assertEquals(new BigDecimal("260.000000"), response.getIntensityTco2PerMwh(),
                "强度是 26000÷100 的真实比值，实际: " + response.getIntensityTco2PerMwh());
    }

    // ==================== 两数载荷专项（REQ-S5-02 / T-21-06）====================

    /**
     * 两数报告（只有 scope1 + scope2）在合理产量下必须判 NORMAL。
     *
     * <p><b>存在理由：</b>Phase 20 之后企业第一次可以只填两个数就提交，
     * 这时报告里没有 25 参、没有 rawCoal 折算路径，只有 {@code totalEmission}。
     * 如果强度公式对「两数报告」另有一套口径（例如拿 scope1 当分子），
     * 一份完全合规的火电报告会被判成「强度严重偏离基准」，
     * 审核员看到的是满屏假阳性，而不是真问题（T-21-06 的实质）。</p>
     *
     * <p>数值取自真实量级：10000 MWh 发电、化石燃料直接排放 7000 tCO2、
     * 外购电 1000 MWh × 0.5703 因子 = 570.30 tCO2，总量 7570.30 tCO2。
     * 7570.30 ÷ 10000 = 0.75703，火电基准 0.8500，落在 1/3~3 倍区间内。</p>
     *
     * <p>机组类型必须是 {@code "I"}：真实取值域只有 I/II/III/IV/NA，
     * 且 {@link #stubBenchmark()} 以 {@code "I"} 为键；写别的字符串查不到基准，
     * 结论会退化成 NO_BENCHMARK，这条用例就测不到公式本身。</p>
     */
    @Test
    @DisplayName("REQ-S5-02: 仅两数载荷下，含合理 scope2 的发电报告强度对标火电基准判定为 NORMAL")
    void twoNumberReport_withScope2_isNormalAtReasonableOutput() {
        stubBenchmark(new BigDecimal("0.8500"));

        CarbonReportResponse response = load(storedReport(
                new BigDecimal("7570.30"), new BigDecimal("7000.00"),
                new BigDecimal("570.30"), new BigDecimal("10000.00")));

        assertEquals(EmissionIntensitySanity.CODE_NORMAL, response.getIntensityCode(),
                "0.75703 落在 0.8500 的 1/3~3 倍（0.2833~2.5500）区间内，不得判为越界，实际: "
                        + response.getIntensityCode());
        assertTrue(response.getIntensityAssessable(),
                "两数报告的产量与基准值都齐备，强度必须可评估");
        assertNotNull(response.getIntensityTco2PerMwh(), "NORMAL 也必须给出强度数值");
        assertEquals(0, response.getIntensityTco2PerMwh()
                        .compareTo(new BigDecimal("0.75703")),
                "强度必须是 7570.30 ÷ 10000 = 0.75703，实际: "
                        + response.getIntensityTco2PerMwh());
        assertNull(response.getIntensityDetail(),
                "只有越界才给可解释文案，NORMAL 必须是 null");
    }

    /**
     * 未申报产量时安全降级，且绝不查基准值。
     *
     * <p><b>这条守的是两件事：</b>
     * <ol>
     *   <li>无产量不得抛异常（配额开关关闭时 {@code outputQuantity} 常为空，
     *       打开详情页就 500 是不可接受的）；</li>
     *   <li>结论码必须是 {@code INTENSITY_UNAVAILABLE} 而不是 {@code NO_BENCHMARK}——
     *       前者意思是「缺产量，算不了」，后者意思是「有产量但没录基准」，
     *       这两种情况的排障方向完全相反。</li>
     * </ol>
     *
     * <p>{@code verifyNoInteractions} 禁止「产量缺失时拿别的量凑分母」的实现：
     * 那种实现为了让强度看起来有值，一定会先查一次基准值。</p>
     */
    @Test
    @DisplayName("REQ-S5-02: 两数报告未申报产量时，enrichIntensity 安全跳过基准值查询，评定为不可评估")
    void twoNumberReport_withoutOutputQuantity_skipsBenchmarkAndSetsUnavailable() {
        CarbonReportResponse response = load(storedReport(
                new BigDecimal("7570.30"), new BigDecimal("7000.00"),
                new BigDecimal("570.30"), null));

        assertFalse(response.getIntensityAssessable(),
                "缺产量无法构成强度，必须不可评估");
        assertEquals(EmissionIntensitySanity.CODE_UNAVAILABLE, response.getIntensityCode(),
                "结论码必须是 INTENSITY_UNAVAILABLE（不存在 UNASSESSABLE 这个值），实际: "
                        + response.getIntensityCode());
        assertNull(response.getIntensityTco2PerMwh(),
                "不可评估时不得给出任何强度值");
        assertNull(response.getIntensityDetail(), "降级不产生提示文案");
        verifyNoInteractions(industryBenchmarkRepository);
    }
}
