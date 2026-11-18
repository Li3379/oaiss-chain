package com.oaiss.chain.excel;

import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.dto.PowerGridCalculationRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 字段表与 DTO 的绑定测试。
 *
 * <p>这些断言把「模板列」与「公式入参」锁在一起：DTO 增删字段会让测试立刻变红，
 * 而不是等企业上传模板后才在公式层算出错误结果（T-09-05）。</p>
 */
class TemplateFieldRegistryTest {

    private static final TemplateType POWGEN = TemplateType.POWGEN_25;
    private static final TemplateType POWERGRID = TemplateType.POWERGRID_9;

    @Test
    @DisplayName("字段表列数：发电 28 / 电网 12")
    void fieldLists_haveExpectedColumnCounts() {
        assertEquals(28, TemplateFieldRegistry.fieldsOf(POWGEN).size());
        assertEquals(12, TemplateFieldRegistry.fieldsOf(POWERGRID).size());
        assertEquals(28, TemplateFieldRegistry.POWGEN_COLUMN_COUNT);
        assertEquals(12, TemplateFieldRegistry.POWERGRID_COLUMN_COUNT);
    }

    @Test
    @DisplayName("key 顺序：燃料组开头、outputQuantity 收尾")
    void keyOrder_firstAndLastAreStable() {
        List<String> powgen = TemplateFieldRegistry.keysInOrder(POWGEN);
        assertEquals("rawCoalFc", powgen.get(0));
        assertEquals("outputQuantity", powgen.get(powgen.size() - 1));

        List<String> powergrid = TemplateFieldRegistry.keysInOrder(POWERGRID);
        assertEquals("gridEmissionFactor", powergrid.get(0));
        assertEquals("outputQuantity", powergrid.get(powergrid.size() - 1));
    }

    @Test
    @DisplayName("两张模板只有三个共享列；各自的公式参数 key 互不相交")
    void keySets_overlapOnlyInSharedMetadataColumns() {
        // 计划原文写「两者的 key 集合天然不相交」，但 reportingYear / enterpriseName /
        // outputQuantity 必须是两张模板的共同列（两个 DTO 都有这两个元数据字段，
        // outputQuantity 是两份模板的配额参数）。真正要锁的是「识别不存在歧义」：
        // 共享列恰好只有这三个，且每个模板都有对方没有的公式参数字段。
        Set<String> powgenKeys = TemplateFieldRegistry.keysOf(POWGEN);
        Set<String> powergridKeys = TemplateFieldRegistry.keysOf(POWERGRID);

        Set<String> shared = new LinkedHashSet<>(powgenKeys);
        shared.retainAll(powergridKeys);
        assertEquals(Set.of("reportingYear", "enterpriseName", "outputQuantity"), shared);

        Set<String> powgenOnly = new LinkedHashSet<>(powgenKeys);
        powgenOnly.removeAll(powergridKeys);
        Set<String> powergridOnly = new LinkedHashSet<>(powergridKeys);
        powergridOnly.removeAll(powgenKeys);

        assertTrue(powgenOnly.contains("rawCoalFc"), "发电模板的独有列必须包含 rawCoalFc");
        assertTrue(powergridOnly.contains("gridEmissionFactor"),
                "电网模板的独有列必须包含 gridEmissionFactor");
        assertFalse(powgenKeys.equals(powergridKeys), "两套模板的 key 集合不得相等");
    }

    @Test
    @DisplayName("发电 key 集合去掉 outputQuantity 后与 DTO 字段名完全相等")
    void powgenKeys_matchDtoFields() {
        Set<String> registryKeys = new LinkedHashSet<>(TemplateFieldRegistry.keysOf(POWGEN));
        assertTrue(registryKeys.remove("outputQuantity"),
                "outputQuantity 是配额参数，必须单独存在于 registry，不在 DTO 里");
        assertEquals(declaredFieldNames(PowerGenerationCalculationRequest.class), registryKeys);
    }

    @Test
    @DisplayName("电网 key 集合只含有效字段，三个非参与字段不在其中")
    void powergridKeys_matchEffectiveDtoFields() {
        Set<String> registryKeys = new LinkedHashSet<>(TemplateFieldRegistry.keysOf(POWERGRID));
        assertTrue(registryKeys.remove("outputQuantity"));

        Set<String> excluded = Set.of(
                "transmissionVolume", "lineLossRate", "importEmissionFactor");
        Set<String> dtoFields = declaredFieldNames(PowerGridCalculationRequest.class);
        assertEquals(14, dtoFields.size(), "DTO 字段数变化时本断言会提醒复核模板映射");
        dtoFields.removeAll(excluded);
        assertEquals(11, dtoFields.size());

        assertEquals(dtoFields, registryKeys);
        for (String excludedField : excluded) {
            assertFalse(registryKeys.contains(excludedField),
                    "不参与计算的字段不得出现在模板中: " + excludedField);
        }
    }

    @Test
    @DisplayName("soldElectricity 显式 min=0；rangeText 规则正确")
    void soldElectricityAndRangeText_rules() {
        TemplateField soldElectricity = fieldOf(POWERGRID, "soldElectricity");
        assertNotNull(soldElectricity.min(), "DTO 缺注解，registry 必须显式补 min");
        assertEquals(0, soldElectricity.min().compareTo(BigDecimal.ZERO));

        assertEquals("0 ~ 1", fieldOf(POWGEN, "rawCoalOf").rangeText());
        assertEquals("实测值（无国标推荐值）", fieldOf(POWGEN, "rawCoalNcv").rangeText());
        assertEquals(">= 0", fieldOf(POWGEN, "rawCoalFc").rangeText());
        assertEquals("文本", fieldOf(POWGEN, "enterpriseName").rangeText());
        // WR-06：年份列有了显式区间后，期望值必须带出区间，
        // 否则 aboveMax/belowMin 的报错只说"超了"不说"多少算对"。
        assertEquals("年份（2000 ~ 2100）", fieldOf(POWGEN, "reportingYear").rangeText());
    }

    @Test
    @DisplayName("两个模板的 reportingYear 都带同一区间，避免补报/预填被单侧拒收")
    void reportingYear_hasSameBoundsInBothTemplates() {
        TemplateField powgenYear = fieldOf(POWGEN, "reportingYear");
        TemplateField gridYear = fieldOf(POWERGRID, "reportingYear");

        assertNotNull(powgenYear.min(), "发电模板年份必须有下界");
        assertNotNull(gridYear.min(), "电网模板年份必须有下界");
        assertEquals(0, powgenYear.min().compareTo(gridYear.min()), "两侧下界必须一致");
        assertEquals(0, powgenYear.max().compareTo(gridYear.max()), "两侧上界必须一致");
    }

    @Test
    @DisplayName("magnitudeWindows 恰好十个煤质键，电网为空，窗口为正且 min<max")
    void magnitudeWindows_coverExactlyTenCoalColumns() {
        Set<String> expectedKeys = Set.of(
                "rawCoalNcv", "rawCoalCc",
                "cleanedCoalNcv", "cleanedCoalCc",
                "otherWashedCoalNcv", "otherWashedCoalCc",
                "briquetteNcv", "briquetteCc",
                "otherCoalNcv", "otherCoalCc");

        Map<String, TemplateFieldRegistry.MagnitudeWindow> windows =
                TemplateFieldRegistry.magnitudeWindows(POWGEN);
        assertEquals(expectedKeys, windows.keySet());
        assertTrue(TemplateFieldRegistry.magnitudeWindows(POWERGRID).isEmpty(),
                "电网模板没有煤质参数，不应有量级窗口");

        for (Map.Entry<String, TemplateFieldRegistry.MagnitudeWindow> entry : windows.entrySet()) {
            TemplateFieldRegistry.MagnitudeWindow window = entry.getValue();
            assertNotNull(window.min(), entry.getKey() + " 缺下限");
            assertNotNull(window.max(), entry.getKey() + " 缺上限");
            assertTrue(window.min().compareTo(BigDecimal.ZERO) > 0,
                    entry.getKey() + " 下限必须为正");
            assertTrue(window.max().compareTo(BigDecimal.ZERO) > 0,
                    entry.getKey() + " 上限必须为正");
            assertTrue(window.min().compareTo(window.max()) < 0,
                    entry.getKey() + " 的 min 必须小于 max");
            assertNotNull(window.source(), entry.getKey() + " 缺出处说明");
            assertFalse(window.source().isBlank(), entry.getKey() + " 缺出处说明");
        }
    }

    @Test
    @DisplayName("两套模板的电网因子示例值都是 0.5703（2022 年度全国口径，不再印 2021 年度旧值）")
    void gridEmissionFactorExamples_areNational2022Value() {
        // 示例值是企业在模板上唯一看得见的「该填多少」，印错年度就会被照抄进报告（T-19-13）。
        // 按 key 从 registry 派生定位，不硬编码列索引 —— 字段顺序调整时不会假通过。
        BigDecimal expected = new BigDecimal("0.5703");
        TemplateField powgenFactor = fieldOf(POWGEN, "electricityEmissionFactor");
        TemplateField powergridFactor = fieldOf(POWERGRID, "gridEmissionFactor");

        assertEquals(0, new BigDecimal(powgenFactor.exampleValue()).compareTo(expected),
                "发电模板净购入电力因子示例值应为 0.5703，实际: " + powgenFactor.exampleValue());
        assertEquals(0, new BigDecimal(powergridFactor.exampleValue()).compareTo(expected),
                "电网模板电网因子示例值应为 0.5703，实际: " + powergridFactor.exampleValue());
    }

    @Test
    @DisplayName("两列中文名均称全国电网，不再指示按区域取值")
    void gridFactorColumns_sayNationalGridOnly() {
        for (TemplateField field : List.of(
                fieldOf(POWGEN, "electricityEmissionFactor"),
                fieldOf(POWERGRID, "gridEmissionFactor"))) {
            assertTrue(field.cnName().contains("全国电网"),
                    field.key() + " 中文名必须称全国电网，实际: " + field.cnName());
            assertFalse(field.cnName().contains("区域电网"),
                    field.key() + " 中文名不得再称区域电网，实际: " + field.cnName());
        }
    }

    private static TemplateField fieldOf(TemplateType type, String key) {
        return TemplateFieldRegistry.fieldsOf(type).stream()
                .filter(field -> field.key().equals(key))
                .findFirst()
                .orElseThrow(() -> new AssertionError("字段不存在: " + type + "/" + key));
    }

    private static Set<String> declaredFieldNames(Class<?> type) {
        Set<String> names = new LinkedHashSet<>();
        for (Field field : type.getDeclaredFields()) {
            if (!field.isSynthetic() && !Modifier.isStatic(field.getModifiers())) {
                names.add(field.getName());
            }
        }
        return names;
    }
}