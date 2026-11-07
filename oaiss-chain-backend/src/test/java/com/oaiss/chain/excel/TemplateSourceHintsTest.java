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
