package com.oaiss.chain.util;

import java.util.List;

/**
 * 推断输入的数据完整度（结果真实性）。
 *
 * <h2>为什么需要这个类</h2>
 *
 * <p>{@link com.oaiss.chain.service.ml.EnterpriseInferenceService} 在信誉分、
 * 排放评级、距上次报告三个<b>关键特征</b>缺失时会填默认值（50 / 3.0 / 365 天）。
 * 默认值本身是必要的——模型不接受空值；但它们与被查询到的真实值在请求体里
 * <b>长得完全一样</b>，于是「几乎没有数据的企业」也会得到一个看起来同样专业的结论，
 * 用户无从判断这条结论背后到底有多少真实数据。</p>
 *
 * <p>本类把「哪些关键特征用了默认值」变成可回传、可审计的事实：
 * 取默认值的特征名逐项点名，且当取默认值的特征达到
 * {@link #PARTIAL_THRESHOLD} 项（多数）时判为 {@link #PARTIAL}。
 * 服务层据此把结论收口为「无法判定」，界面据此显式标注「数据不足」。</p>
 *
 * <h2>为什么阈值是「多数」而不是「任意一项」</h2>
 *
 * <p>单项缺失在正常运行中是常态（信誉分行由 {@code CreditScoreService} 懒创建、
 * 年度评级只在报告核证后生成）。把单项缺失也判成数据不全，会让绝大多数正常企业
 * 失去结论——那不是诚实，而是另一种失真。三项里两项及以上取默认值，
 * 才意味着这条结论主要是由常量推出来的。</p>
 *
 * <p><b>特征名与 ML 请求体的 snake_case 字段名保持一致</b>，前端与日志可以直接
 * 对上 {@code credit_score} 等字段，不需要再维护一张对照表。</p>
 *
 * @author OAISS Team
 */
public final class InferenceDataQuality {

    /** 关键特征均有真实取值：结论可以按模型输出采信 */
    public static final String COMPLETE = "complete";

    /** 关键特征多数取默认值：结论不得与真实数据算出的结论同形 */
    public static final String PARTIAL = "partial";

    /** 取默认值的特征达到该数量即判为数据不全（三项关键特征里的「多数」） */
    public static final int PARTIAL_THRESHOLD = 2;

    /** 信誉分缺失（默认 50） */
    public static final String FEATURE_CREDIT_SCORE = "credit_score";

    /** 排放评级缺失（默认 3.0） */
    public static final String FEATURE_EMISSION_RATING = "emission_rating";

    /** 报告创建时间全部缺失（默认 365 天） */
    public static final String FEATURE_DAYS_SINCE_LAST_REPORT = "days_since_last_report";

    private InferenceDataQuality() {
    }

    /**
     * 按取默认值的特征清单判定完整度。
     *
     * @param defaultedFeatures 取默认值的特征名（可重复、可为 null）
     * @return {@link #PARTIAL} 或 {@link #COMPLETE}，永不为 null
     */
    public static String evaluate(List<String> defaultedFeatures) {
        if (defaultedFeatures == null) {
            return COMPLETE;
        }
        long distinct = defaultedFeatures.stream()
                .filter(java.util.Objects::nonNull)
                .distinct()
                .count();
        return distinct >= PARTIAL_THRESHOLD ? PARTIAL : COMPLETE;
    }

    /** 该完整度是否意味着「结论不可采信」 */
    public static boolean isPartial(String completeness) {
        return PARTIAL.equalsIgnoreCase(completeness == null ? "" : completeness.trim());
    }
}
