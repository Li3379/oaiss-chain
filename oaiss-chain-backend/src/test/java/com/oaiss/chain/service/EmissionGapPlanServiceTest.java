package com.oaiss.chain.service;

import com.oaiss.chain.dto.EmissionForecastResponse;
import com.oaiss.chain.dto.EmissionGapPlanResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.repository.CarbonReportRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.Year;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * S12：年度缺口规划（REQ-R3-04）单元测试。
 *
 * <p><b>fixture 纪律：</b>目标年一律由 {@code Y = LocalDate.now().getYear() + 1} 相对生成，
 * 绝不写死 2027——否则跨年（或进入闰年）后整组用例必红。{@code coverageDays} 的期望值
 * 用 {@link ChronoUnit#DAYS} 独立推导，而不是照抄实现里的循环计数；否则实现与断言同源，
 * 测试就失去了证伪能力。</p>
 *
 * <p>核心不变量：目标年内每日恰为 100.0 时，年化结果恒为
 * {@code 100 × coverageDays × 365 / coverageDays = 36500.00}，与年份、闰年、锚点无关。</p>
 */
@DisplayName("EmissionGapPlanService unit tests")
class EmissionGapPlanServiceTest {

    /** 目标年（D-01：当前自然年 + 1）。 */
    private static final int Y = LocalDate.now().getYear() + 1;

    private CarbonPredictionService carbonPredictionService;
    private CarbonReportRepository carbonReportRepository;
    private EmissionGapPlanService service;

    @BeforeEach
    void setUp() {
        carbonPredictionService = mock(CarbonPredictionService.class);
        carbonReportRepository = mock(CarbonReportRepository.class);
        service = new EmissionGapPlanService(carbonPredictionService, carbonReportRepository);
    }

    // ==================== D-01：目标年份 ====================

    @Test
    @DisplayName("目标年恒为当前自然年 + 1（D-01）")
    void forecastYear_isCurrentYearPlusOne() {
        stubForecast(forecastInPartialYear(partialDates(Y - 1, 12, 15)));
        stubAuthoritativeReports(settledPair(Y, "10000.00"));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals(Y, response.getForecastYear());
        assertEquals(Year.of(Y).length(), response.getWindowDays());
    }

    // ==================== D-05：覆盖与年化 ====================

    @Test
    @DisplayName("目标年零覆盖 → insufficient_data，原因含目标年份（不是崩溃、不是 0）")
    void zeroCoverageInTargetYear_isInsufficientData() {
        // 锚点 Y-1-05-01：ML 从次日 05-02 起 180 天，终点 10-28，全部落在 Y-1 年内。
        List<String> dates = dateRun(LocalDate.of(Y - 1, 5, 2), 180);
        stubForecast(forecastWith(dates, allHundreds(dates), "1.0.0"));

        EmissionGapPlanResponse response = service.plan(1L, 6);

        assertEquals("insufficient_data", response.getSource());
        assertNull(response.getPredictedEmission());
        assertNull(response.getGap());
        assertFalse(response.getHasShortfall());
        assertEquals(0, response.getCoverageDays());
        assertNotNull(response.getInsufficientDataReason());
        assertTrue(response.getInsufficientDataReason().contains(String.valueOf(Y)),
                "原因应写明目标年份，实际: " + response.getInsufficientDataReason());
        verify(carbonReportRepository, never())
                .findByEnterpriseIdAndStatusInAndDeletedFalse(eq(1L), anyList());
    }

    @Test
    @DisplayName("部分覆盖（164 天）→ 照常年化出数，source=model，不降级（D-05）")
    void partialCoverage_isAnnualizedAndNotDegraded() {
        // 锚点 Y-1-12-15：窗口自 12-16 起 180 天，跨入 Y 年。
        List<String> dates = dateRun(LocalDate.of(Y - 1, 12, 16), 180);
        LocalDate end = LocalDate.of(Y - 1, 12, 16).plusDays(179);

        stubForecast(forecastWith(dates, allHundreds(dates), "1.0.0"));
        stubAuthoritativeReports(settledPair(Y, "10000.00"));

        EmissionGapPlanResponse response = service.plan(1L, 6);

        int expectedCoverage = (int) ChronoUnit.DAYS.between(LocalDate.of(Y, 1, 1), end) + 1;
        assertEquals(expectedCoverage, response.getCoverageDays());
        assertEquals(Year.of(Y).length(), response.getWindowDays());
        assertTrue(response.getAnnualized(), "coverageDays < windowDays 必须标记 annualized=true");
        assertEquals("model", response.getSource(), "部分覆盖不是数据不足，必须出数");
        assertEquals(new BigDecimal("36500.00"), response.getPredictedEmission(),
                "每日 100.0 的年化不变量恒为 36500.00");
        assertNotNull(response.getGap());
        assertNull(response.getInsufficientDataReason());
    }

    @Test
    @DisplayName("coverageDays 由锚点派生：改锚点则覆盖天数变化，年化值仍为 36500.00")
    void coverageDays_dependsOnAnchor_notConstant() {
        // 锚点 Y-1-12-02：窗口自 12-03 起 180 天，终点落在 Y 年 5 月底。
        List<String> dates = dateRun(LocalDate.of(Y - 1, 12, 3), 180);
        LocalDate end = LocalDate.of(Y - 1, 12, 3).plusDays(179);

        stubForecast(forecastWith(dates, allHundreds(dates), "1.0.0"));
        stubAuthoritativeReports(settledPair(Y, "10000.00"));

        EmissionGapPlanResponse response = service.plan(1L, 6);

        int expectedCoverage = (int) ChronoUnit.DAYS.between(LocalDate.of(Y, 1, 1), end) + 1;
        assertEquals(expectedCoverage, response.getCoverageDays());
        assertEquals(new BigDecimal("36500.00"), response.getPredictedEmission());

        // 与上一用例的 12-16 锚点相比覆盖天数不同——coverageDays 来自日期而非写死常量。
        List<String> otherDates = dateRun(LocalDate.of(Y - 1, 12, 16), 180);
        LocalDate otherEnd = LocalDate.of(Y - 1, 12, 16).plusDays(179);
        int otherCoverage = (int) ChronoUnit.DAYS.between(LocalDate.of(Y, 1, 1), otherEnd) + 1;
        assertNotEquals(expectedCoverage, otherCoverage,
                "两个锚点的覆盖天数必须不同，实际 " + expectedCoverage + " vs " + otherCoverage);
    }

    @Test
    @DisplayName("完整覆盖边界：coverageDays=windowDays、annualized=false")
    void fullCoverage_isNotAnnualized() {
        List<String> dates = dateRun(LocalDate.of(Y, 1, 1), Year.of(Y).length());
        stubForecast(forecastWith(dates, allHundreds(dates), "1.0.0"));
        stubAuthoritativeReports(settledPair(Y, "10000.00"));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals(Year.of(Y).length(), response.getCoverageDays());
        assertEquals(Year.of(Y).length(), response.getWindowDays());
        assertFalse(response.getAnnualized());
        // 全 100.0 时年化不变量不受闰年影响。
        assertEquals(new BigDecimal("36500.00"), response.getPredictedEmission());
    }

    @Test
    @DisplayName("只有目标年区间内的日期参与求和与计数")
    void onlyTargetYearDatesAreCounted() {
        List<String> dates = List.of(
                LocalDate.of(Y - 1, 12, 31).toString(),
                LocalDate.of(Y, 1, 1).toString(),
                LocalDate.of(Y, 6, 15).toString(),
                LocalDate.of(Y + 1, 1, 1).toString());
        List<Double> emissions = List.of(999.0, 100.0, 100.0, 999.0);

        stubForecast(forecastWith(dates, emissions, "1.0.0"));
        stubAuthoritativeReports(settledPair(Y, "10000.00"));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals(2, response.getCoverageDays());
        // 窗口和 200.0 × 365 / 2 = 36500.00（Y±1 的 999 不得计入）
        assertEquals(new BigDecimal("36500.00"), response.getPredictedEmission());
    }

    // ==================== D-06：配额基准年 ====================

    @Test
    @DisplayName("目标年有配额 → baselineYear=目标年、baselineIsTarget=true")
    void baselineYear_isTargetYearWhenQuotaExists() {
        stubPartialForecast();
        stubAuthoritativeReports(settledPair(Y, "10000.00"));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals(Y, response.getBaselineYear());
        assertTrue(response.getBaselineIsTarget());
        // settledPair 使基线年已结算报告数为 2（配额和不重复计入，见 helper 注释）。
        assertEquals(2, response.getSettledReportCount());
        assertEquals(0, response.getSkippedUnsettledReports());
    }

    @Test
    @DisplayName("目标年无配额 → 回退到 periodYear 最大的已结算年（baselineIsTarget=false）")
    void baselineYear_fallsBackToLatestSettledYear() {
        stubPartialForecast();
        stubAuthoritativeReports(List.of(
                quotaReport(Y - 1, "1000.00"),
                quotaReport(Y - 1, "0.00"),
                quotaReport(Y - 2, "5000.00")));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals(Y - 1, response.getBaselineYear());
        assertFalse(response.getBaselineIsTarget());
        assertEquals("model", response.getSource(), "回退基准年不是数据不足");
    }

    @Test
    @DisplayName("回退时只聚合 baselineYear 的报告，往年配额不重复计入")
    void baselineYear_aggregatesOnlyBaselineYear() {
        stubPartialForecast();
        stubAuthoritativeReports(List.of(
                quotaReport(Y - 1, "1000.00"),
                quotaReport(Y - 1, "0.00"),
                quotaReport(Y - 2, "5000.00"),
                quotaReport(Y - 3, "7000.00")));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals(Y - 1, response.getBaselineYear());
        assertEquals(0, response.getAllocatedQuota().compareTo(new BigDecimal("1000.00")),
                "只应聚合 baselineYear 的配额，实际: " + response.getAllocatedQuota());
        // baselineYear 的两份报告（1000.00 + 0.00）都算已结算。
        assertEquals(2, response.getSettledReportCount());
    }

    @Test
    @DisplayName("配额为 null 的报告被跳过并计数，且不参与基准年选取")
    void nullQuotaReports_areSkippedAndCounted() {
        stubPartialForecast();
        // Y 年有报告但无配额 → 不得被当成基准年
        stubAuthoritativeReports(List.of(
                quotaReport(Y, null),
                quotaReport(Y - 1, "1000.00"),
                quotaReport(Y - 1, "0.00")));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals(1, response.getSkippedUnsettledReports());
        assertEquals(Y - 1, response.getBaselineYear());
        assertFalse(response.getBaselineIsTarget());
    }

    // ==================== 缺口符号 ====================

    @Test
    @DisplayName("缺口为正 → hasShortfall=true")
    void positiveGap_hasShortfall() {
        stubPartialForecast();
        stubAuthoritativeReports(settledPair(Y, "10000.00"));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals(new BigDecimal("26500.00"), response.getGap());
        assertTrue(response.getHasShortfall());
    }

    @Test
    @DisplayName("配额超过预测 → gap 保留负值（盈余），hasShortfall=false")
    void negativeGap_isSurplusAndKeepsNegativeValue() {
        stubPartialForecast();
        stubAuthoritativeReports(settledPair(Y, "50000.00"));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals(new BigDecimal("-13500.00"), response.getGap());
        assertFalse(response.getHasShortfall());
    }

    // ==================== G-12-1：缺口可信度门槛 ====================

    @Test
    @DisplayName("基线年仅 1 份已结算报告 → insufficient_data，不判盈余")
    void singleSettledReport_isInsufficientData() {
        // UAT 实测形态复现：1 份已结算 + 28 份配额为 null 的未结算报告。
        stubPartialForecast();
        stubAuthoritativeReports(onePlusUnsettled());

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals("insufficient_data", response.getSource(),
                "单份结算报告不足以支撑会驱动采购决策的缺口结论");
        assertNull(response.getPredictedEmission());
        assertNull(response.getAllocatedQuota());
        assertNull(response.getGap(), "降级路径不得产出任何缺口金额（尤其是负值盈余）");
        assertFalse(response.getHasShortfall());
        assertEquals(28, response.getSkippedUnsettledReports());
        assertNotNull(response.getInsufficientDataReason());
        assertTrue(response.getInsufficientDataReason().contains("已结算报告"),
                "原因应说明结算报告数不足，实际: " + response.getInsufficientDataReason());
        assertTrue(response.getInsufficientDataReason().contains("2"),
                "原因应写明门槛数字 2，实际: " + response.getInsufficientDataReason());
    }

    @Test
    @DisplayName("基线年恰好 2 份已结算（含 0.00 配额）→ 仍出数，配额和不重复计入")
    void twoSettledReportsWithZeroQuotaCompanion_isModel() {
        // 门槛边界：settledReportCount 恰好等于 MIN_SETTLED_REPORTS，必须放行。
        stubPartialForecast();
        stubAuthoritativeReports(settledPair(Y, "10000.00"));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals("model", response.getSource(), "恰好 2 份结算即可出数，不得降级");
        assertEquals(0, response.getAllocatedQuota().compareTo(new BigDecimal("10000.00")),
                "0.00 伴随报告不得改变配额和，实际: " + response.getAllocatedQuota());
        assertEquals(2, response.getSettledReportCount());
        assertNotNull(response.getGap());
    }

    @Test
    @DisplayName("目标年预测合计为 0 → insufficient_data，不推导盈余")
    void allZeroForecast_isInsufficientData() {
        // 与 stubPartialForecast 同锚点，保证 coverageDays > 0 从而绕过步骤 5 的覆盖守卫。
        List<String> dates = partialDates(Y - 1, 12, 15);
        stubForecast(forecastWith(dates, zeros(dates), "1.0.0"));
        stubAuthoritativeReports(settledPair(Y, "10000.00"));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals("insufficient_data", response.getSource(),
                "全 0 预测不是模型结论，不得据此判盈余");
        assertNull(response.getPredictedEmission());
        assertNull(response.getGap(), "不得出现负 gap（盈余）");
        assertFalse(response.getHasShortfall());
        assertNotNull(response.getInsufficientDataReason());
        assertTrue(response.getInsufficientDataReason().contains("目标年度排放合计为 0"),
                "原因应指向零预测，实际: " + response.getInsufficientDataReason());
    }

    @Test
    @DisplayName("两道守卫同时触发 → 原因指向报告数不足，不掩盖真正原因")
    void bothGuardsTriggered_reportsReasonFirst() {
        List<String> dates = partialDates(Y - 1, 12, 15);
        stubForecast(forecastWith(dates, zeros(dates), "1.0.0"));
        // 只有 1 份已结算报告（< 门槛 2），同时预测全 0。
        stubAuthoritativeReports(List.of(quotaReport(Y, "10000.00")));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals("insufficient_data", response.getSource());
        assertTrue(response.getInsufficientDataReason().contains("已结算报告"),
                "报告数守卫必须先于零预测守卫，实际: " + response.getInsufficientDataReason());
        assertFalse(response.getInsufficientDataReason().contains("目标年度排放合计为 0"),
                "不得用次因掩盖「只有 1 份结算」这个可修的问题，实际: "
                        + response.getInsufficientDataReason());
    }

    // ==================== insufficient 分支 ====================

    @Test
    @DisplayName("ML 返回 modelVersion=fallback → insufficient_data，金额为 null")
    void degradedModelVersion_isInsufficientData() {
        List<String> dates = partialDates(Y - 1, 12, 15);
        stubForecast(forecastWith(dates, allHundreds(dates), "fallback"));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals("insufficient_data", response.getSource());
        assertNull(response.getPredictedEmission());
        assertNull(response.getAllocatedQuota());
        assertNull(response.getGap());
        assertFalse(response.getHasShortfall());
    }

    @Test
    @DisplayName("ML 序列为空 → insufficient_data")
    void emptyForecast_isInsufficientData() {
        stubForecast(emissionForecast(List.of(), List.of(), "1.0.0"));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals("insufficient_data", response.getSource());
        assertNull(response.getPredictedEmission());
    }

    @Test
    @DisplayName("权威报告里无任何非空配额 → insufficient_data，即使预测可用")
    void noSettledQuotaAtAll_isInsufficientData() {
        stubPartialForecast();
        stubAuthoritativeReports(List.of(quotaReport(Y, null), quotaReport(Y - 1, null)));

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals("insufficient_data", response.getSource());
        assertNull(response.getPredictedEmission());
        assertTrue(response.getInsufficientDataReason().contains("无已结算配额"));
    }

    @Test
    @DisplayName("历史报告少于 2 份 → insufficient_data，不调用 ML")
    void insufficientHistory_doesNotCallMl() {
        when(carbonPredictionService.dailyForecast(eq(1L), anyInt())).thenReturn(null);

        EmissionGapPlanResponse response = service.plan(1L, 12);

        assertEquals("insufficient_data", response.getSource());
        assertNull(response.getPredictedEmission());
        assertEquals("N/A", response.getModelVersion());
        assertTrue(response.getInsufficientDataReason().contains("历史数据不足"));
        verify(carbonReportRepository, never())
                .findByEnterpriseIdAndStatusInAndDeletedFalse(eq(1L), anyList());
    }

    // ==================== helpers ====================

    /** 12-16 锚点、180 天窗口的预测，用于各配额相关用例（覆盖天数 &gt; 0）。 */
    private void stubPartialForecast() {
        stubForecast(forecastInPartialYear(partialDates(Y - 1, 12, 15)));
    }

    private List<String> partialDates(int year, int month, int day) {
        return dateRun(LocalDate.of(year, month, day).plusDays(1), 180);
    }

    private List<Double> allHundreds(List<String> dates) {
        List<Double> values = new ArrayList<>(dates.size());
        for (int i = 0; i < dates.size(); i++) {
            values.add(100.0);
        }
        return values;
    }

    /** 与 {@link #allHundreds} 同形，但逐日预测为 0.0——用于零预测守卫用例。 */
    private List<Double> zeros(List<String> dates) {
        List<Double> values = new ArrayList<>(dates.size());
        for (int i = 0; i < dates.size(); i++) {
            values.add(0.0);
        }
        return values;
    }

    /**
     * 同一基線年的两份已结算报告：一份带真实配额、一份配额 0.00。
     *
     * <p>零配额伴随报告使 {@code settledReportCount} 由 1 变 2（满足
     * {@code MIN_SETTLED_REPORTS} 门槛），但 {@code quotaByYear.merge} 加 0 不改变
     * 配额和，故 {@code allocatedQuota / gap / hasShortfall} 的既有期望值全部不变。</p>
     */
    private static List<CarbonReport> settledPair(int year, String quota) {
        return List.of(quotaReport(year, quota), quotaReport(year, "0.00"));
    }

    private EmissionForecastResponse forecastInPartialYear(List<String> dates) {
        return forecastWith(dates, allHundreds(dates), "1.0.0");
    }

    private static List<String> dateRun(LocalDate start, int count) {
        List<String> dates = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            dates.add(start.plusDays(i).toString());
        }
        return dates;
    }

    private static EmissionForecastResponse forecastWith(List<String> dates, List<Double> emissions, String modelVersion) {
        return emissionForecast(dates, emissions, modelVersion);
    }

    private static EmissionForecastResponse emissionForecast(List<String> dates, List<Double> emissions,
                                                             String modelVersion) {
        return EmissionForecastResponse.builder()
                .enterpriseId(1L)
                .forecastDates(dates)
                .forecastEmissions(emissions)
                .trend("stable")
                .confidence(0.8)
                .modelVersion(modelVersion)
                .build();
    }

    private void stubForecast(EmissionForecastResponse response) {
        when(carbonPredictionService.dailyForecast(eq(1L), anyInt())).thenReturn(response);
    }

    private void stubAuthoritativeReports(List<CarbonReport> reports) {
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(
                eq(1L), eq(ReportStatusEnum.authoritativeCodes()))).thenReturn(reports);
    }

    private static CarbonReport quotaReport(int periodYear, String quota) {
        CarbonReport report = new CarbonReport();
        report.setEnterpriseId(1L);
        report.setPeriodYear(periodYear);
        report.setQuotaAllocatedAmount(quota == null ? null : new BigDecimal(quota).setScale(4, RoundingMode.HALF_UP));
        return report;
    }

    /**
     * UAT 实测形态：目标年 1 份已结算（985.80）+ 28 份配额为 null 的未结算报告。
     *
     * <p>{@code List.of} 无法逐条追加，故用可变 {@code ArrayList}。断言依赖的是
     * {@code skippedUnsettledReports=28} 与「基线年只有 1 份非空配额」。</p>
     */
    private static List<CarbonReport> onePlusUnsettled() {
        List<CarbonReport> reports = new ArrayList<>(29);
        reports.add(quotaReport(Y, "985.80"));
        for (int i = 0; i < 28; i++) {
            reports.add(quotaReport(Y - 1, null));
        }
        return reports;
    }
}