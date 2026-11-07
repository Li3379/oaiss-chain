package com.oaiss.chain.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 排放强度合理性哨兵（判据 6 第二半 / REQ-P-09）。
 *
 * <p>强度 = 排放量 ÷ 产量（发电行业为 tCO2/MWh），以该报告核算年度、该机组类别的
 * <b>行业基准值</b>为参照，做「数量级偏离」提示。
 *
 * <h2>这是提示阈值，不是核查判定</h2>
 *
 * <p>官方核查的交叉核对公式是「装机容量 × 运行小时 × 负荷系数」，而本系统既没有
 * 装机容量字段，也没有运行小时字段（已登记为已知缺口）。因此这里只能用「年度基准值
 * 的 3 倍量级」做哨兵：它能把「发电量 100 万 MWh + 排放 1 吨」这类明显不可能的组合
 * 捞出来给审核员看，但<b>不能</b>替代官方核查结论。
 *
 * <p>3 倍的选择是保守的：正常机组年度强度通常落在基准值 0.7–1.3 倍之间，
 * 3 倍以外几乎只能是填报错误（产量单位填错、排放量漏填一个数量级等）。
 *
 * <h2>缺信息不是异常</h2>
 *
 * <p>配额开关关闭时 {@code outputQuantity} 常为空，基准值也可能尚未录入。
 * 这两种情况都返回 {@code assessable=false}，<b>不抛异常</b>，调用方据此不渲染提示。
 *
 * @author OAISS Team
 */
public final class EmissionIntensitySanity {

    /** 强度超出「基准值 3 倍 ~ 1/3 倍」区间：需要提示审核员核对填报 */
    public static final String CODE_OUT_OF_RANGE = "INTENSITY_OUT_OF_RANGE";

    /** 强度无法评估：产量缺失/非正（配额开关关闭时的常态） */
    public static final String CODE_UNAVAILABLE = "INTENSITY_UNAVAILABLE";

    /** 强度无法评估：该机组类别/年度没有行业基准值 */
    public static final String CODE_NO_BENCHMARK = "INTENSITY_NO_BENCHMARK";

    /** 强度在合理区间内 */
    public static final String CODE_NORMAL = "INTENSITY_NORMAL";

    /** 提示阈值倍数：强度 &gt; 3×基准 或 &lt; 1/3×基准 时提示 */
    private static final BigDecimal DEVIATION_THRESHOLD = new BigDecimal("3");

    /** 强度保留 6 位小数，与基准值的库内精度一致 */
    private static final int INTENSITY_SCALE = 6;

    private EmissionIntensitySanity() {
    }

    /**
     * 强度评估结果。
     *
     * @param assessable 是否可评估（false 表示缺信息，调用方不应渲染任何提示）
     * @param intensity  强度值 tCO2/MWh，不可评估时为 null
     * @param code       结论码，见本类常量
     * @param detail     给审核员看的可解释文案；仅偏离区间时非空
     */
    public record Assessment(boolean assessable, BigDecimal intensity, String code, String detail) {
    }

    /**
     * 评估排放强度是否严重偏离行业基准。
     *
     * @param totalEmission  报告总排放量（tCO2e）
     * @param outputQuantity 报告产量/发电量（MWh）
     * @param benchmarkValue 该机组类别、该核算年度的行业基准值（tCO2/MWh）
     * @return 评估结果；任何缺信息场景都返回 {@code assessable=false}，绝不抛异常
     */
    public static Assessment assess(BigDecimal totalEmission,
                                    BigDecimal outputQuantity,
                                    BigDecimal benchmarkValue) {
        // 产量缺失或非正：无法构成强度（配额开关关闭时 outputQuantity 本就是空）
        if (totalEmission == null
                || outputQuantity == null
                || outputQuantity.signum() <= 0) {
            return new Assessment(false, null, CODE_UNAVAILABLE, null);
        }

        // 基准值缺失或非正：无法构成参照（非正值属于数据异常，同样按「无基准」处理）
        if (benchmarkValue == null || benchmarkValue.signum() <= 0) {
            return new Assessment(false, null, CODE_NO_BENCHMARK, null);
        }

        BigDecimal intensity = totalEmission.divide(outputQuantity, INTENSITY_SCALE, RoundingMode.HALF_UP);

        BigDecimal upperBound = benchmarkValue.multiply(DEVIATION_THRESHOLD);
        BigDecimal lowerBound = benchmarkValue.divide(DEVIATION_THRESHOLD, INTENSITY_SCALE, RoundingMode.HALF_UP);

        if (intensity.compareTo(upperBound) > 0 || intensity.compareTo(lowerBound) < 0) {
            return new Assessment(true, intensity, CODE_OUT_OF_RANGE,
                    buildDetail(intensity, benchmarkValue));
        }
        return new Assessment(true, intensity, CODE_NORMAL, null);
    }

    private static String buildDetail(BigDecimal intensity, BigDecimal benchmarkValue) {
        BigDecimal ratio = intensity.divide(benchmarkValue, INTENSITY_SCALE, RoundingMode.HALF_UP);
        // 偏差一律按「大于 1 的倍数」表达：高于基准用 ratio，低于基准用 1/ratio
        BigDecimal deviation;
        if (ratio.signum() <= 0) {
            deviation = BigDecimal.ZERO;
        } else if (ratio.compareTo(BigDecimal.ONE) >= 0) {
            deviation = ratio;
        } else {
            deviation = BigDecimal.ONE.divide(ratio, INTENSITY_SCALE, RoundingMode.HALF_UP);
        }
        return String.format(
                "本报告强度 %s tCO2/MWh，该机组类型年度基准 %s tCO2/MWh，偏差 %s 倍",
                intensity.toPlainString(),
                benchmarkValue.stripTrailingZeros().toPlainString(),
                deviation.setScale(1, RoundingMode.HALF_UP).toPlainString());
    }
}
