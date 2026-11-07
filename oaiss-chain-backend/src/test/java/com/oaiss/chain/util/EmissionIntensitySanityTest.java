package com.oaiss.chain.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EmissionIntensitySanity} 的判据用例（判据 6 第二半 / REQ-P-09）。
 *
 * <p>五种输入（空产量 / 无基准值 / 正常 / 偏高 / 偏低）必须都不抛异常——
 * 「缺信息不是异常」是本判据的硬约束。
 */
class EmissionIntensitySanityTest {

    private static final BigDecimal BENCHMARK_2026_CLASS_I = new BigDecimal("0.7894");

    @Test
    @DisplayName("空产量：assessable=false 且 INTENSITY_UNAVAILABLE，不抛异常")
    void testAssessUnavailableWhenOutputMissing() {
        EmissionIntensitySanity.Assessment a =
                EmissionIntensitySanity.assess(new BigDecimal("1000"), null, BENCHMARK_2026_CLASS_I);

        assertFalse(a.assessable());
        assertNull(a.intensity());
        assertEquals(EmissionIntensitySanity.CODE_UNAVAILABLE, a.code());
        assertNull(a.detail());
    }

    @Test
    @DisplayName("产量为 0 或负数：同样视为不可评估（不猜、不报错）")
    void testAssessUnavailableWhenOutputNotPositive() {
        EmissionIntensitySanity.Assessment zero =
                EmissionIntensitySanity.assess(new BigDecimal("1000"), BigDecimal.ZERO, BENCHMARK_2026_CLASS_I);
        EmissionIntensitySanity.Assessment negative =
                EmissionIntensitySanity.assess(new BigDecimal("1000"), new BigDecimal("-5"), BENCHMARK_2026_CLASS_I);

        assertFalse(zero.assessable());
        assertEquals(EmissionIntensitySanity.CODE_UNAVAILABLE, zero.code());
        assertFalse(negative.assessable());
        assertEquals(EmissionIntensitySanity.CODE_UNAVAILABLE, negative.code());
    }

    @Test
    @DisplayName("无基准值：assessable=false 且 INTENSITY_NO_BENCHMARK，不抛异常")
    void testAssessNoBenchmark() {
        EmissionIntensitySanity.Assessment a =
                EmissionIntensitySanity.assess(new BigDecimal("1000"), new BigDecimal("1200"), null);

        assertFalse(a.assessable());
        assertNull(a.intensity());
        assertEquals(EmissionIntensitySanity.CODE_NO_BENCHMARK, a.code());
        assertNull(a.detail());
    }

    @Test
    @DisplayName("正常：强度 = 排放 ÷ 产量，保留 6 位小数，code=INTENSITY_NORMAL")
    void testAssessNormal() {
        // 1000 / 1200 = 0.833333... 落在 0.7894 的 [1/3, 3] 区间内
        EmissionIntensitySanity.Assessment a =
                EmissionIntensitySanity.assess(new BigDecimal("1000"), new BigDecimal("1200"), BENCHMARK_2026_CLASS_I);

        assertTrue(a.assessable());
        assertEquals(new BigDecimal("0.833333"), a.intensity());
        assertEquals(EmissionIntensitySanity.CODE_NORMAL, a.code());
        assertNull(a.detail());
    }

    @Test
    @DisplayName("偏高：强度超过 3 倍基准 → INTENSITY_OUT_OF_RANGE，detail 含强度/基准/倍数")
    void testAssessOutOfRangeHigh() {
        // 排放 1000 t，发电 100 MWh → 10 tCO2/MWh，约 12.67 倍基准
        EmissionIntensitySanity.Assessment a =
                EmissionIntensitySanity.assess(new BigDecimal("1000"), new BigDecimal("100"), BENCHMARK_2026_CLASS_I);

        assertTrue(a.assessable());
        assertEquals(new BigDecimal("10.000000"), a.intensity());
        assertEquals(EmissionIntensitySanity.CODE_OUT_OF_RANGE, a.code());
        assertNotNull(a.detail());
        assertTrue(a.detail().contains("10.000000"), a.detail());
        assertTrue(a.detail().contains("0.7894"), a.detail());
        assertTrue(a.detail().contains("12.7"), a.detail());
    }

    @Test
    @DisplayName("偏低：强度低于 1/3 基准 → INTENSITY_OUT_OF_RANGE（发电量 100 万 MWh + 排放 1 吨）")
    void testAssessOutOfRangeLow() {
        EmissionIntensitySanity.Assessment a = EmissionIntensitySanity.assess(
                BigDecimal.ONE, new BigDecimal("1000000"), BENCHMARK_2026_CLASS_I);

        assertTrue(a.assessable());
        assertEquals(new BigDecimal("0.000001"), a.intensity());
        assertEquals(EmissionIntensitySanity.CODE_OUT_OF_RANGE, a.code());
        assertNotNull(a.detail());
        assertTrue(a.detail().contains("0.000001"), a.detail());
    }

    @Test
    @DisplayName("边界：恰好等于 3 倍基准不算偏离（严格大于才提示）")
    void testAssessBoundaryExactlyThreeTimes() {
        BigDecimal emission = new BigDecimal("2368.2");   // 0.7894 × 3 × 1000
        EmissionIntensitySanity.Assessment a =
                EmissionIntensitySanity.assess(emission, new BigDecimal("1000"), BENCHMARK_2026_CLASS_I);

        assertEquals(EmissionIntensitySanity.CODE_NORMAL, a.code());
    }
}
