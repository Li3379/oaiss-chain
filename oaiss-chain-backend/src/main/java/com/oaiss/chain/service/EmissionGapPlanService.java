package com.oaiss.chain.service;

import com.oaiss.chain.dto.EmissionForecastResponse;
import com.oaiss.chain.dto.EmissionGapPlanResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.repository.CarbonReportRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Year;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 年度缺口规划服务：把「下一年度预计排放 − 已发配额 = 缺口」一次性算好。
 *
 * <p><b>为什么不用 {@code /emission/predict} 的结果：</b>那个端点的月份值是
 * 「该月日度预测的算术平均」且 period 被改写成无年份的 {@code "M+n"}，
 * 既不是月总量也没有年份锚点。本服务改走
 * {@link CarbonPredictionService#dailyForecast(Long, Integer)} 拿到逐日序列后自行求和。</p>
 *
 * <p><b>两条口径纪律（CONTEXT D-05 / D-06）：</b></p>
 * <ol>
 *   <li><b>年化</b>：ML 起点是最后一份历史报告的 {@code createdAt}、horizon ≤ 365，
 *       目标年覆盖几乎不可能满年。把窗口和直接当全年会系统性低估排放、高估盈余，
 *       故 {@code predictedEmission = 目标年窗口和 × 365 / coverageDays}。
 *       {@code coverageDays == 0} 是**唯一**因覆盖而降级的条件。</li>
 *   <li><b>基准年</b>：下一年度在现实中不会有配额记录，严格按目标年过滤会让缺口永久
 *       insufficient_data。故目标年无任何非空 {@code quotaAllocatedAmount} 时，
 *       回退到 periodYear 最大的已结算年份，并在响应里显式返回
 *       {@code baselineYear} / {@code baselineIsTarget}。</li>
 * </ol>
 *
 * <p><b>历史序列口径的取舍（D11 教训，显式声明）：</b>预测序列沿用
 * {@code findByEnterpriseIdAndDeletedFalse}——即**包含草稿与已驳回报告**。这是 Phase 11
 * 已生效的 {@code predict()} 语义，本服务抽取 dailyForecast 时不得改变它（否则既有
 * 端点数值与 12 条基线测试同时漂移）。因此口径被刻意分成两半：</p>
 * <ul>
 *   <li><b>预测侧</b>保留全历史：拟合要的是「排放随时间的形状」，模型来源由
 *       {@code modelVersion} + {@code confidence} 标注；</li>
 *   <li><b>配额侧</b>严格只用 {@link ReportStatusEnum#authoritativeCodes()}（3 已通过 / 5 已上链）：
 *       对外负责的数值不能掺入未审核数据。</li>
 * </ul>
 * <p>残余风险（草稿异常值进入趋势拟合）登记为 T-12-22，在 Phase 11 就已存在；
 * 若后续要收口，应作为独立任务改 {@code predict} 的取数口径并同步基线测试。</p>
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmissionGapPlanService {

    /** 年化基准天数：固定按 365 天折算（闰年 366 天差异 &lt; 0.3%，且口径可向用户解释）。 */
    private static final BigDecimal ANNUALIZATION_DAYS = BigDecimal.valueOf(365);

    private static final Set<String> DEGRADED_MODEL_VERSIONS =
            Set.of("fallback", "n/a", "unknown", "");

    private static final int MIN_DATA_POINTS = 2;

    /**
     * 缺口可信度门槛：基线年至少要有 2 份已结算报告，才允许给出 {@code source=model} 的缺口结论。
     *
     * <p>单份结算报告的配额聚合不足以支撑一个会直接驱动采购/抵扣决策的年度数字
     * （G-12-1：UAT 实测 1 份结算 + 全 0 预测却判出 −985.80 盈余）。这是判据 5
     * 「数据不足时如实返回、不编造」的可信度门槛，与 {@link #MIN_DATA_POINTS}
     * （预测侧历史点数）是两个独立维度。</p>
     */
    private static final int MIN_SETTLED_REPORTS = 2;

    private final CarbonPredictionService carbonPredictionService;
    private final CarbonReportRepository carbonReportRepository;

    /**
     * 计算目标年度（当前自然年 + 1）的排放缺口。
     *
     * @param enterpriseId  企业主键，由控制器从 JWT 解析后传入（不来自请求体）
     * @param predictMonths 预测月数，null 时取 12
     */
    public EmissionGapPlanResponse plan(Long enterpriseId, Integer predictMonths) {
        int months = predictMonths == null ? 12 : predictMonths;
        int forecastYear = LocalDate.now().getYear() + 1;
        int windowDays = Year.of(forecastYear).length();

        EmissionForecastResponse forecast = carbonPredictionService.dailyForecast(enterpriseId, months);

        // 步骤 2：历史数据不足
        if (forecast == null) {
            log.info("Gap plan insufficient for enterpriseId={}: history < {} reports", enterpriseId, MIN_DATA_POINTS);
            return insufficient(enterpriseId, forecastYear, 0, windowDays, "N/A", 0.1,
                    "历史数据不足，至少需要 2 期碳报告", 0);
        }

        // 步骤 3：ML 降级（200 空壳 / 空序列）
        List<String> forecastDates = forecast.getForecastDates();
        List<Double> forecastEmissions = forecast.getForecastEmissions();
        if (isDegraded(forecast.getModelVersion())
                || forecastEmissions == null || forecastEmissions.isEmpty()
                || forecastDates == null || forecastDates.isEmpty()) {
            log.info("Gap plan insufficient for enterpriseId={}: ML degraded (modelVersion={})",
                    enterpriseId, forecast.getModelVersion());
            return insufficient(enterpriseId, forecastYear, 0, windowDays,
                    forecast.getModelVersion(), forecast.getConfidence(),
                    "AI 服务降级，未返回可用预测序列", 0);
        }

        // 步骤 4：逐日求和，仅统计目标年区间
        BigDecimal windowSum = BigDecimal.ZERO;
        int coverageDays = 0;
        int limit = Math.min(forecastDates.size(), forecastEmissions.size());
        for (int i = 0; i < limit; i++) {
            String dateStr = forecastDates.get(i);
            Double value = forecastEmissions.get(i);
            LocalDate date;
            try {
                date = LocalDate.parse(dateStr);
            } catch (DateTimeParseException | NullPointerException e) {
                log.debug("Skip unparseable forecast date '{}' at index {}", dateStr, i);
                continue;
            }
            if (date.getYear() != forecastYear) {
                continue;
            }
            if (value == null) {
                log.debug("Skip null forecast emission at index {} ({})", i, dateStr);
                continue;
            }
            windowSum = windowSum.add(BigDecimal.valueOf(value));
            coverageDays++;
        }

        // 步骤 5：目标年零覆盖——唯一因覆盖而降级的条件（D-05）
        if (coverageDays == 0) {
            log.info("Gap plan insufficient for enterpriseId={}: no ML coverage in {}", enterpriseId, forecastYear);
            return insufficient(enterpriseId, forecastYear, 0, windowDays,
                    forecast.getModelVersion(), forecast.getConfidence(),
                    "模型预测未覆盖 " + forecastYear + " 年度", 0);
        }

        // 步骤 6：年化（D-05）
        boolean annualized = coverageDays < windowDays;
        BigDecimal predictedEmission = annualize(windowSum, coverageDays);

        // 步骤 7：配额基准年（D-06）
        List<CarbonReport> authoritativeReports = carbonReportRepository
                .findByEnterpriseIdAndStatusInAndDeletedFalse(enterpriseId, ReportStatusEnum.authoritativeCodes());

        int skippedUnsettled = 0;
        Map<Integer, BigDecimal> quotaByYear = new HashMap<>();
        for (CarbonReport report : authoritativeReports) {
            // 先判配额为空：无配额的空报告不得污染候选年份
            if (report.getQuotaAllocatedAmount() == null) {
                skippedUnsettled++;
                continue;
            }
            Integer periodYear = report.getPeriodYear();
            if (periodYear == null) {
                continue;
            }
            quotaByYear.merge(periodYear, report.getQuotaAllocatedAmount(), BigDecimal::add);
        }

        boolean baselineIsTarget = quotaByYear.containsKey(forecastYear);
        Integer baselineYear;
        if (baselineIsTarget) {
            baselineYear = forecastYear;
        } else {
            baselineYear = quotaByYear.keySet().stream().max(Integer::compareTo).orElse(null);
        }

        // 步骤 8：无可作基准的年份
        if (baselineYear == null) {
            log.info("Gap plan insufficient for enterpriseId={}: no settled quota in any year", enterpriseId);
            return insufficient(enterpriseId, forecastYear, coverageDays, windowDays,
                    forecast.getModelVersion(), forecast.getConfidence(),
                    forecastYear + " 及历史各年度均无已结算配额，无法计算缺口", skippedUnsettled);
        }

        // 步骤 9：缺口可信度守卫（G-12-1）。两道守卫都必须在任何缺口算术之前，
        // 保证降级路径零算术、零写入——先算出金额再降级会浪费一次误导性的中间值。
        int settledReportCount = countSettledReports(authoritativeReports, baselineYear);

        // 守卫一：结算报告数门槛。必须排在零预测守卫之前，否则「只有 1 份结算」
        // 这个可修的问题会被「预测合计为 0」掩盖（同类误导换位复现）。
        if (settledReportCount < MIN_SETTLED_REPORTS) {
            log.info("Gap plan insufficient for enterpriseId={}: baselineYear={} has only {} settled reports (min {})",
                    enterpriseId, baselineYear, settledReportCount, MIN_SETTLED_REPORTS);
            return insufficient(enterpriseId, forecastYear, coverageDays, windowDays,
                    forecast.getModelVersion(), forecast.getConfidence(),
                    "基线年 " + baselineYear + " 仅 " + settledReportCount + " 份已结算报告（最少需要 "
                            + MIN_SETTLED_REPORTS + " 份），不足以支撑模型缺口结论", skippedUnsettled);
        }

        // 守卫二：零预测。用窗口和而非年化值，避免小数舍入把极小正值抹成 0.00 造成误判。
        if (windowSum.signum() == 0) {
            log.info("Gap plan insufficient for enterpriseId={}: zero window sum in {}", enterpriseId, forecastYear);
            return insufficient(enterpriseId, forecastYear, coverageDays, windowDays,
                    forecast.getModelVersion(), forecast.getConfidence(),
                    "模型预测的目标年度排放合计为 0，不能作为缺口结论", skippedUnsettled);
        }

        // 步骤 10：缺口。DB 列 scale=4，响应金额统一收敛到 2 位（与 CarbonPredictionResponse 一致）。
        BigDecimal allocatedQuota = quotaByYear.get(baselineYear).setScale(2, RoundingMode.HALF_UP);
        BigDecimal gap = predictedEmission.subtract(allocatedQuota).setScale(2, RoundingMode.HALF_UP);

        EmissionGapPlanResponse response = baseBuilder(enterpriseId, forecastYear, coverageDays, windowDays,
                annualized, forecast.getModelVersion(), forecast.getConfidence())
                .predictedEmission(predictedEmission)
                .baselineYear(baselineYear)
                .baselineIsTarget(baselineIsTarget)
                .allocatedQuota(allocatedQuota)
                .gap(gap)
                .hasShortfall(gap.compareTo(BigDecimal.ZERO) > 0)
                .settledReportCount(settledReportCount)
                .skippedUnsettledReports(skippedUnsettled)
                .source("model")
                .generatedAt(LocalDateTime.now())
                .build();

        log.info("Gap plan for enterpriseId={}: forecastYear={}, coverage={}/{}, annualized={}, "
                        + "predicted={}, baselineYear={}, allocated={}, gap={}",
                enterpriseId, forecastYear, coverageDays, windowDays, annualized,
                predictedEmission, baselineYear, allocatedQuota, gap);
        return response;
    }

    /** 年化：窗口和 × 365 / coverageDays，全程 BigDecimal，避免 double 尾差。 */
    private BigDecimal annualize(BigDecimal windowSum, int coverageDays) {
        return windowSum.multiply(ANNUALIZATION_DAYS)
                .divide(BigDecimal.valueOf(coverageDays), 2, RoundingMode.HALF_UP);
    }

    private int countSettledReports(List<CarbonReport> reports, Integer year) {
        int count = 0;
        for (CarbonReport report : reports) {
            if (report.getQuotaAllocatedAmount() != null && year.equals(report.getPeriodYear())) {
                count++;
            }
        }
        return count;
    }

    private boolean isDegraded(String modelVersion) {
        return modelVersion == null || DEGRADED_MODEL_VERSIONS.contains(modelVersion.trim().toLowerCase());
    }

    /**
     * 不足分支：金额一律 null（不编造缺口值），annualized=false（没有产出年化值）。
     */
    private EmissionGapPlanResponse insufficient(Long enterpriseId, int forecastYear, int coverageDays,
                                                 int windowDays, String modelVersion, Double confidence,
                                                 String reason, int skippedUnsettled) {
        return baseBuilder(enterpriseId, forecastYear, coverageDays, windowDays, false, modelVersion, confidence)
                .predictedEmission(null)
                .baselineYear(null)
                .baselineIsTarget(false)
                .allocatedQuota(null)
                .gap(null)
                .hasShortfall(false)
                .settledReportCount(0)
                .skippedUnsettledReports(skippedUnsettled)
                .source("insufficient_data")
                .insufficientDataReason(reason)
                .generatedAt(LocalDateTime.now())
                .build();
    }

    private EmissionGapPlanResponse.EmissionGapPlanResponseBuilder baseBuilder(
            Long enterpriseId, int forecastYear, int coverageDays, int windowDays,
            boolean annualized, String modelVersion, Double confidence) {
        return EmissionGapPlanResponse.builder()
                .enterpriseId(enterpriseId)
                .forecastYear(forecastYear)
                .coverageDays(coverageDays)
                .windowDays(windowDays)
                .annualized(annualized)
                .modelVersion(modelVersion)
                .confidence(confidence);
    }
}