package com.oaiss.chain.excel;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 参数来源提示表的完整性守卫。
 *
 * <p>锁两件事（T-15-08）：</p>
 * <ol>
 *   <li>正向：{@link TemplateFieldRegistry} 两套模板的<b>每一个</b> key 都有非空说明 ——
 *       少一个键，企业下载的模板上就有一个格子不知道该翻哪张单据；</li>
 *   <li>反向：提示表里不存在两套模板都用不到的孤立键 —— 否则它会慢慢长成第二个字段真相源。</li>
 * </ol>
 *
 * <p>断言基准一律由 {@code keysOf(type)} 派生，不硬编码字段总数。</p>
 */
class TemplateSourceHintsTest {

    /** 一句话说明的下限长度，挡住 {@code put("rawCoalFc", "台帐")} 这类无信息量占位。 */
    private static final int MIN_HINT_LENGTH = 8;

    @Test
    @DisplayName("两套模板的每个 key 都有非空、非占位、够长的来源说明")
    void everyRegistryKey_hasSubstantiveHint() {
        for (TemplateType type : TemplateType.values()) {
            for (String key : TemplateFieldRegistry.keysOf(type)) {
                String hint = TemplateSourceHints.of(key);
                assertThat(hint)
                        .as("%s 的字段 %s 必须有来源说明", type, key)
                        .isNotNull()
                        .isNotBlank()
                        .isNotEqualTo("—");
                assertThat(hint.length())
                        .as("%s 的字段 %s 说明过短，疑似占位：%s", type, key, hint)
                        .isGreaterThanOrEqualTo(MIN_HINT_LENGTH);
            }
        }
    }

    @Test
    @DisplayName("提示表无孤立键：每个 key 都被两套模板之一使用")
    void hintsTable_hasNoOrphanKeys() {
        Set<String> registryKeys = new LinkedHashSet<>();
        for (TemplateType type : TemplateType.values()) {
            registryKeys.addAll(TemplateFieldRegistry.keysOf(type));
        }

        assertThat(TemplateSourceHints.keys())
                .as("提示表不得出现字段表里没有的 key（否则它会变成第二个字段真相源）")
                .isSubsetOf(registryKeys);
    }

    @Test
    @DisplayName("提示表与字段表键集合完全相等（双向覆盖，零缺口零冗余）")
    void hintsTable_coversExactlyTheRegistryKeys() {
        Set<String> registryKeys = new LinkedHashSet<>();
        for (TemplateType type : TemplateType.values()) {
            registryKeys.addAll(TemplateFieldRegistry.keysOf(type));
        }

        assertThat(TemplateSourceHints.keys()).isEqualTo(registryKeys);
    }

    @Test
    @DisplayName("电网因子两条说明同时给出年度、发布日与未更新声明")
    void gridFactorHints_stateYearIssueDateAndNoUpdate() {
        // 模板离线发放后是企业唯一可读的「该填什么」权威指引，缺任一项都会让审核员
        // 无法判断这个因子是哪一年的、官方有没有更新过（T-19-14）。
        for (String key : new String[]{"electricityEmissionFactor", "gridEmissionFactor"}) {
            String hint = TemplateSourceHints.of(key);
            assertThat(hint)
                    .as("%s 说明必须点明发布年度", key)
                    .contains("2022 年度");
            assertThat(hint)
                    .as("%s 说明必须给出发布日", key)
                    .contains("2023-02-04");
            assertThat(hint)
                    .as("%s 说明必须声明官方未发布更新", key)
                    .contains("官方尚未发布 2023 年度以后");
            assertThat(hint)
                    .as("%s 说明必须称全国电网（单一全国口径，不按区域）", key)
                    .contains("全国电网");
            assertThat(hint)
                    .as("%s 说明不得再指示按区域取值（系统无区域因子表，无法执行）", key)
                    .doesNotContain("按企业所在区域");
        }
    }

    @Test
    @DisplayName("未知 key 返回破折号而不是空串（避免写出空单元格）")
    void unknownKey_returnsDash() {
        assertThat(TemplateSourceHints.of("thisKeyDoesNotExist")).isEqualTo("—");
    }

    @Test
    @DisplayName("国标无推荐值的煤质列只写「必须实测」，不出现任何数值区间")
    void coalMeasuredOnlyColumns_sayMustMeasureAndCarryNoRange() {
        int checked = 0;
        for (TemplateType type : TemplateType.values()) {
            for (String key : TemplateFieldRegistry.keysOf(type)) {
                if (!key.endsWith("Ncv") && !key.endsWith("Cc")) {
                    continue;
                }
                String hint = TemplateSourceHints.of(key);
                assertThat(hint)
                        .as("%s 说明必须写明「必须实测」", key)
                        .contains("必须实测");
                assertThat(hint)
                        .as("%s 说明不得编造数值区间", key)
                        .doesNotMatch(".*\\d+\\s*[~-]\\s*\\d+.*");
                checked++;
            }
        }
        assertThat(checked)
                .as("煤质列必须存在，否则本断言会空跑通过")
                .isPositive();
    }
}
