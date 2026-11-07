package com.oaiss.chain.excel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.service.UnitConversionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 共享量级校验器的直接用例（非 Excel 入参）。
 *
 * <p>换算用真实 {@link UnitConversionService} 实例，不 mock —— 换算系数是这一层的核心，
 * mock 掉等于没测（T-13-33：留空 mock 会让量级判定静默放行）。</p>
 */
class MagnitudeValidatorTest {

    private final UnitConversionService unitConversionService = new UnitConversionService();
    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final TemplateFieldRegistry.MagnitudeWindow NCV_WINDOW =
            TemplateFieldRegistry.magnitudeWindows(TemplateType.POWGEN_25).get("rawCoalNcv");
    private static final TemplateFieldRegistry.MagnitudeWindow CC_WINDOW =
            TemplateFieldRegistry.magnitudeWindows(TemplateType.POWGEN_25).get("rawCoalCc");

    @Test
    @DisplayName("0 值永不判越界（模板语义：0 = 该燃料未启用）")
    void zeroValue_isNeverOutOfRange() {
        assertFalse(MagnitudeValidator.isOutOfRange(
                "rawCoalNcv", BigDecimal.ZERO, NCV_WINDOW, unitConversionService));
        assertFalse(MagnitudeValidator.isOutOfRange(
                "rawCoalCc", BigDecimal.ZERO, CC_WINDOW, unitConversionService));
    }

    @Test
    @DisplayName("闭区间边界：5000 / 40000 kJ/kg 合法，4999 / 40001 越界")
    void boundaryValues_areInclusive() {
        assertFalse(MagnitudeValidator.isOutOfRange(
                "rawCoalNcv", new BigDecimal("5000"), NCV_WINDOW, unitConversionService));
        assertFalse(MagnitudeValidator.isOutOfRange(
                "rawCoalNcv", new BigDecimal("40000"), NCV_WINDOW, unitConversionService));
        assertTrue(MagnitudeValidator.isOutOfRange(
                "rawCoalNcv", new BigDecimal("4999"), NCV_WINDOW, unitConversionService));
        assertTrue(MagnitudeValidator.isOutOfRange(
                "rawCoalNcv", new BigDecimal("40001"), NCV_WINDOW, unitConversionService));
    }

    @Test
    @DisplayName("错填口径被抓：GJ/t 当 kJ/kg（22.0）、tC/TJ 当 tC/GJ（0.00003）")
    void wrongScale_isCaught() {
        // 22 GJ/t 若被当成 22 kJ/kg 填进来，内部口径 0.022 GJ/t 远低于下限 5
        assertTrue(MagnitudeValidator.isOutOfRange(
                "rawCoalNcv", new BigDecimal("22.0"), NCV_WINDOW, unitConversionService));
        // 0.00003 tC/GJ 若被当成 tC/TJ 填进来，内部口径 3e-8 tC/GJ 低于下限 0.012
        assertTrue(MagnitudeValidator.isOutOfRange(
                "rawCoalCc", new BigDecimal("0.00003"), CC_WINDOW, unitConversionService));
    }

    @Test
    @DisplayName("窗口为 null（该列不做量级检查）→ 恒不越界")
    void nullWindow_isNoOp() {
        assertFalse(MagnitudeValidator.isOutOfRange(
                "rawCoalFc", new BigDecimal("999999"), null, unitConversionService));
    }

    @Test
    @DisplayName("有窗口但无换算规则的 key → 抛 CarbonException（不静默放行）")
    void unknownKeyWithWindow_throws() {
        assertThrows(CarbonException.class, () -> MagnitudeValidator.isOutOfRange(
                "rawCoalFc", new BigDecimal("10000"), NCV_WINDOW, unitConversionService));
    }

    @Test
    @DisplayName("rangeText 与重构前的模板口径文案逐字符一致")
    void rangeText_matchesLegacyFormat() {
        assertEquals("5000 ~ 40000 kJ/kg",
                MagnitudeValidator.rangeText("rawCoalNcv", NCV_WINDOW));
        assertEquals("12 ~ 45 tC/TJ",
                MagnitudeValidator.rangeText("rawCoalCc", CC_WINDOW));
    }

    @Test
    @DisplayName("collectOutOfRangeFields 返回全量越界字段（不只第一条）")
    void collectOutOfRangeFields_reportsAllViolations() throws Exception {
        JsonNode inputs = objectMapper.readTree(
                "{\"rawCoalNcv\":22.0,\"cleanedCoalCc\":0.00003,\"rawCoalFc\":10000}");

        List<String> violations = MagnitudeValidator.collectOutOfRangeFields(
                inputs, TemplateType.POWGEN_25, unitConversionService);

        assertEquals(2, violations.size(), "实际: " + violations);
        assertTrue(violations.stream().anyMatch(v ->
                        v.contains("原煤低位发热量") && v.contains("5000 ~ 40000 kJ/kg")),
                "实际: " + violations);
        assertTrue(violations.stream().anyMatch(v ->
                        v.contains("洗精煤含碳量") && v.contains("12 ~ 45 tC/TJ")),
                "实际: " + violations);
    }

    @Test
    @DisplayName("0 值与缺失键不触发校验")
    void collectOutOfRangeFields_skipsZeroAndMissing() throws Exception {
        assertEquals(List.of(), MagnitudeValidator.collectOutOfRangeFields(
                objectMapper.readTree("{\"rawCoalNcv\":0}"),
                TemplateType.POWGEN_25, unitConversionService));
        assertEquals(List.of(), MagnitudeValidator.collectOutOfRangeFields(
                objectMapper.readTree("{}"),
                TemplateType.POWGEN_25, unitConversionService));
    }

    @Test
    @DisplayName("无窗口的键（如 purchasedElectricity）不触发校验")
    void collectOutOfRangeFields_ignoresUnknownKeys() throws Exception {
        assertEquals(List.of(), MagnitudeValidator.collectOutOfRangeFields(
                objectMapper.readTree("{\"purchasedElectricity\":999999999}"),
                TemplateType.POWGEN_25, unitConversionService));
    }
}
