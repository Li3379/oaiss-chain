package com.oaiss.chain.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.excel.TemplateFieldRegistry;

import java.math.BigDecimal;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 碳核算数据载荷（emissionData）模式与非负数值深度校验器
 *
 * <p>核心职责：
 * 1. 结构与语法校验：严格要求为有效 JSON 对象结构，防止畸形文本或数组结构绕过解析；
 * 2. 深度非负递归审计：遍历 JSON 树形结构的所有节点（含对象、数组、标量数值及字符串形式数值），
 *    一旦发现任何小于零的负数值，立即强阻断并抛出 {@link CarbonException}；
 * 3. 煤质参数量级校验：对 {@code nationalStandardInputs} 下的 10 个煤质键（五煤种 × NCV/CC）
 *    做量级断言，判据与模板导入路径同源（见 {@link TemplateFieldRegistry#powgenMagnitudeWindows()}）；
 * 4. 多模式汇总计算：兼容标准排放项数组（activity_data * emission_factor）、标量简写（如电网/发电公式直传）
 *    及显式 totalEmission，精准计算范围一、二、三及总排放量。
 * </p>
 *
 * @author OAISS Chain Team
 * @since 1.0.0
 */
public final class EmissionDataValidator {

    /** 五个煤种前缀 → 中文名（报错消息必须可诊断到具体煤种）。 */
    private static final Map<String, String> COAL_PREFIX_CN_NAMES = Map.of(
            "rawCoal", "原煤",
            "cleanedCoal", "洗精煤",
            "otherWashedCoal", "其他洗煤",
            "briquette", "型煤",
            "otherCoal", "其他煤"
    );

    /** 煤种前缀的稳定顺序（{@code Map.of} 迭代顺序不稳定，报错与用例都需要确定性）。 */
    private static final List<String> COAL_PREFIXES = List.of(
            "rawCoal", "cleanedCoal", "otherWashedCoal", "briquette", "otherCoal");

    /**
     * 国标口径与内部口径之间的换算系数，恒为 1000。
     *
     * <p>1 GJ/t = 1000 kJ/kg，1 tC/GJ = 1000 tC/TJ（见 {@code UnitConversionService} 类注释）。
     * 本类把<b>窗口 ×1000</b> 换算到国标口径后与原始值比较，而<b>不是</b>把值 ÷1000 换算到内部口径：
     * 乘法不引入 scale / rounding 选择，边界值（如恰好 5000 kJ/kg）不会因舍入方向产生假阴性。</p>
     *
     * <p><b>方向警告：</b>绝不能把「值 ×1000」拿去和内部口径窗口比 ——
     * {@code 20908 × 1000 = 20,908,000} 对 {@code [5, 40]} 必然越界，会让全部合法报告被拒（T-15-28）。</p>
     */
    private static final BigDecimal CALIBER_FACTOR = BigDecimal.valueOf(1000);

    private EmissionDataValidator() {
        // 工具类私有构造
    }

    /**
     * 校验并解析碳核算数据
     *
     * @param emissionData JSON 载荷字符串
     * @param objectMapper Jackson 对象映射器
     * @return 包含 [scope1, scope2, scope3, totalEmission] 的 BigDecimal 数组
     * @throws CarbonException 当格式不合法或包含负数时抛出
     */
    public static BigDecimal[] validateAndParse(String emissionData, ObjectMapper objectMapper) {
        if (emissionData == null || emissionData.isBlank()) {
            return new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
        }

        JsonNode rootNode = null;
        try {
            rootNode = (objectMapper != null) ? objectMapper.readTree(emissionData) : null;
        } catch (CarbonException ce) {
            throw ce;
        } catch (Exception ignored) {
        }

        // 兼容测试桩中如果 mapper 被 mock 且未显式 stub 返回 null 的情况：回退用标准 ObjectMapper 解析真实数据
        if (rootNode == null) {
            try {
                rootNode = new ObjectMapper().readTree(emissionData);
            } catch (Exception ignored) {
            }
        }

        if (rootNode == null || !rootNode.isObject()) {
            // 历史行为：任何无法识别为 JSON 对象的载荷都静默返回全 0，
            // 于是「报告创建成功、totalEmission=0」这种最危险的组合无人察觉
            // （真实排放被记成 0，后续评级/配额/交易全部失真）。
            //
            // 现在的策略是「区分合法空值 vs 结构错误」：
            //   - 空数组 `[]` / JSON null：合法地表示「本次无排放数据」，返回全 0；
            //   - 纯文本、畸形 JSON、标量根：这些是**填写或传输错误**，必须报错，
            //     而不是把错误伪装成一次成功的零排放申报。
            if (rootNode != null && rootNode.isArray() && rootNode.isEmpty()) {
                return new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
            }
            if (rootNode != null && rootNode.isNull()) {
                return new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
            }
            throw CarbonException.dataFormatError(
                    "emissionData: 期望 JSON 对象（如 {\"scope1\":[...]}），实际无法解析");
        }

        // 深度递归遍历所有叶子节点，排查任何负数值与非法格式
        assertNoNegativeValues(rootNode, "$");

        // 煤质参数量级：与模板导入路径共用同一份窗口
        assertMagnitudeReasonable(rootNode);

        // 计算 scope1, scope2, scope3 及总排放量
        BigDecimal scope1 = calculateScopeTotal(rootNode, "scope1");
        BigDecimal scope2 = calculateScopeTotal(rootNode, "scope2");
        BigDecimal scope3 = calculateScopeTotal(rootNode, "scope3");

        BigDecimal desulf = parsePositiveOrZero(rootNode.get("desulf"));
        BigDecimal transmissionLoss = parsePositiveOrZero(rootNode.get("transmissionLoss"));
        // SF6 绝缘设备泄漏排放（电网企业）。历史缺陷：该键从未被读取，
        // 于是 {"scope2":1000,"sf6":717} 会被静默算成 total=1000，丢失 717 吨。
        // 只有显式写 totalEmission 时才借「总量抬高」规则救回来——这是不可接受的静默丢数。
        BigDecimal sf6 = parsePositiveOrZero(rootNode.get("sf6"));

        BigDecimal computedTotal = scope1.add(scope2).add(scope3)
                .add(desulf).add(transmissionLoss).add(sf6);

        if (rootNode.has("totalEmission")) {
            BigDecimal explicitTotal = parsePositiveOrZero(rootNode.get("totalEmission"));
            if (computedTotal.compareTo(BigDecimal.ZERO) == 0 && explicitTotal.compareTo(BigDecimal.ZERO) > 0) {
                computedTotal = explicitTotal;
            } else if (explicitTotal.compareTo(BigDecimal.ZERO) > 0 && computedTotal.compareTo(explicitTotal) < 0) {
                computedTotal = explicitTotal;
            }
        }

        return new BigDecimal[]{scope1, scope2, scope3, computedTotal};
    }

    /**
     * 仅执行非负性与结构合法性校验
     */
    public static void validate(String emissionData, ObjectMapper objectMapper) {
        validateAndParse(emissionData, objectMapper);
    }

    /**
     * 单独取出**过程排放**三项：脱硫 / 输配电线损 / SF6 泄漏。
     *
     * <p>用途：链上快照需要把这三项独立存证。总量 {@code totalEmission} 是含过程排放的，
     * 但快照原本只有三个 scope 字段，于是链上核对时必然出现
     * 「总量 ≠ 范围一 + 二 + 三」而无法解释差额来自哪里。</p>
     *
     * <p><b>未申报 ≠ 0（REQ-S5-03）</b>：本方法刻意<b>不</b>把缺失折算成 {@code BigDecimal.ZERO}。
     * 两数报告（{@code scope1} + {@code scope2}）根本没有 {@code desulf} /
     * {@code transmissionLoss} / {@code sf6} 三个键，那表示「企业未申报」，不是「申报了 0 吨」。
     * 两者在链上存证与对账里必须区分：若把未申报当成 0，两数报告一旦上链就会被判成
     * 「链上 0 / 库里 0 一致」或反过来「链上 0 / 库里缺失 不一致」，都是对审计事实的错误陈述。
     * 因此缺失、空白、非法、解析失败一律返回 {@code null} —— 快照侧 {@code stringify}
     * 会把 {@code null} 写成空串（链码参数不允许 null），对账侧 {@code decimal()}
     * 又把空串解析回 {@code null}，两侧语义闭环。</p>
     *
     * <p>注意：总量计算（{@link #validateAndParse}）不受影响，那里仍以 0 参与求和——
     * 「未申报的过程排放不加减总量」与「未申报要能与 0 区分」是两个独立的判据。</p>
     *
     * @return {@code [desulf, transmissionLoss, sf6]}，未申报/非法值为 {@code null}；
     *         显式为 0 或正数时返回对应数值
     */
    public static BigDecimal[] parseProcessEmissions(String emissionData, ObjectMapper objectMapper) {
        if (emissionData == null || emissionData.isBlank()) {
            return new BigDecimal[]{null, null, null};
        }
        try {
            JsonNode root = (objectMapper != null)
                    ? objectMapper.readTree(emissionData)
                    : new ObjectMapper().readTree(emissionData);
            if (root == null || !root.isObject()) {
                return new BigDecimal[]{null, null, null};
            }
            return new BigDecimal[]{
                    parseNullablePositive(root.get("desulf")),
                    parseNullablePositive(root.get("transmissionLoss")),
                    parseNullablePositive(root.get("sf6"))
            };
        } catch (Exception e) {
            // 解析失败不能影响上链主流程：过程排放缺失时链上留空，而不是让整笔存证失败。
            return new BigDecimal[]{null, null, null};
        }
    }

    /**
     * 读取过程排放：<b>缺失/非法返回 {@code null}</b>，显式 0 与正数原样返回。
     *
     * <p>与 {@link #parsePositiveOrZero} 的唯一差别就是缺失态的语义：
     * 后者把「没有这个键」压成 0，本方法保留「未申报」这一事实（REQ-S5-03 / T-21-07）。</p>
     *
     * <p>负数在 {@code validateAndParse} 的深度审计里已被拦截；这里仍需把它们折算成
     * {@code null} 而不是 0，否则绕过校验的负数会以「0」的身份进快照，制造一条假存证。</p>
     */
    private static BigDecimal parseNullablePositive(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        BigDecimal val;
        if (node.isNumber()) {
            val = node.decimalValue();
        } else if (node.isTextual()) {
            String text = node.asText().trim();
            if (text.isEmpty()) {
                // 空串是链上快照表达「未申报」的形态，必须解析回 null 才能与库侧对齐。
                return null;
            }
            try {
                val = new BigDecimal(text);
            } catch (NumberFormatException e) {
                return null;
            }
        } else {
            return null;
        }
        return val.compareTo(BigDecimal.ZERO) >= 0 ? val : null;
    }

    /**
     * 递归遍历 JSON 节点，断言不存在任何负数
     */
    private static void assertNoNegativeValues(JsonNode node, String path) {
        if (node == null || node.isNull()) {
            return;
        }

        if (node.isNumber()) {
            BigDecimal val = node.decimalValue();
            if (val.compareTo(BigDecimal.ZERO) < 0) {
                throw CarbonException.submitFailed("碳核算数据中所有排放量、活动水平数据及排放因子均不能为负数: " + path + " = " + val);
            }
            return;
        }

        if (node.isTextual()) {
            String text = node.asText().trim();
            if (text.startsWith("-")) {
                try {
                    BigDecimal val = new BigDecimal(text);
                    if (val.compareTo(BigDecimal.ZERO) < 0) {
                        throw CarbonException.submitFailed("碳核算数据中所有排放量、活动水平数据及排放因子均不能为负数: " + path + " = " + text);
                    }
                } catch (NumberFormatException ignored) {
                    // 非数字字符串，放行
                }
            }
            return;
        }

        if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                assertNoNegativeValues(node.get(i), path + "[" + i + "]");
            }
            return;
        }

        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                assertNoNegativeValues(field.getValue(), path + "." + field.getKey());
            }
        }
    }

    /**
     * 煤质参数量级断言：五煤种 × NCV/CC 共 10 个键。
     *
     * <p><b>为什么需要这一步：</b>模板导入路径（{@code TemplateParser}）一直有这 10 个量级窗口，
     * 表单/JSON 路径此前一个都没有 —— 同一份报告换个入口就绕过全部量级检查，
     * 「把 GJ/t 当 kJ/kg 填」造成的 1000× 排放偏差因此无人察觉（T-15-26 / T-15-27）。
     * 本方法把两条路径的判据合并为同一份常量（{@link TemplateFieldRegistry#powgenMagnitudeWindows()}）。</p>
     *
     * <p><b>作用范围严格受限：</b>只读 {@code nationalStandardInputs} 对象，只判这 10 个键。
     * 存量估算型（三列半）与标量型载荷没有该对象，直接跳过；{@code emission_factor} /
     * {@code activity_data} 一律不判 —— 因子跨行业与跨区域波动极大，任何窄窗口都会误杀真实数据
     * （理由与 {@code TemplateFieldRegistry.POWGEN_MAGNITUDE_WINDOWS} 的 javadoc 同源，不另写一套）。</p>
     *
     * <p><b>换算方向（本类最容易搞错的一处）：</b></p>
     * <ul>
     *   <li>{@code nationalStandardInputs} 里是<b>国标原始口径</b>：NCV 为 kJ/kg（如 20908）、
     *       CC 为 tC/TJ（如 27.84）；</li>
     *   <li>registry 的窗口是<b>内部计算口径</b>：NCV 为 GJ/t（[5, 40]）、CC 为 tC/GJ（[0.012, 0.045]）；</li>
     *   <li>因此必须把<b>窗口 ×1000</b>（→ [5000, 40000] kJ/kg、[12, 45] tC/TJ）再与原始值比较。</li>
     * </ul>
     * <p>把「值 ×1000」写进实现会让 20908 变成 20,908,000，对任何窗口都越界，
     * 结果是全部合法报告被拒（T-15-28 的误杀面）。</p>
     *
     * <p><b>0 与缺失跳过：</b>0 表示「本期无消耗/未启用该煤种」，模板示例行就是这么写的；
     * 键缺失同样合法（该煤种未用）。对它们做量级判定会把系统自己的示例判成非法。</p>
     *
     * @param rootNode 已确认为 JSON 对象的根节点
     * @throws CarbonException 任一非零煤质键超出合理量级时抛出，消息含中文名、实际值与允许窗口
     */
    private static void assertMagnitudeReasonable(JsonNode rootNode) {
        JsonNode inputs = rootNode.get("nationalStandardInputs");
        if (inputs == null || !inputs.isObject()) {
            return;
        }

        TemplateFieldRegistry.MagnitudeWindow ncvWindow = TemplateFieldRegistry.coalNcvWindow();
        TemplateFieldRegistry.MagnitudeWindow ccWindow = TemplateFieldRegistry.coalCcWindow();

        for (String prefix : COAL_PREFIXES) {
            assertSingleCoalMagnitude(inputs, prefix, "Ncv", "低位发热量", "kJ/kg",
                    ncvWindow, "GJ/t 与 kJ/kg");
            assertSingleCoalMagnitude(inputs, prefix, "Cc", "单位热值含碳量", "tC/TJ",
                    ccWindow, "tC/GJ 与 tC/TJ");
        }
    }

    private static void assertSingleCoalMagnitude(JsonNode inputs, String prefix, String suffix,
                                                  String paramCnName, String unit,
                                                  TemplateFieldRegistry.MagnitudeWindow window,
                                                  String mixedUnits) {
        if (window == null) {
            return;
        }
        BigDecimal value = readNumericOrNull(inputs.get(prefix + suffix));
        if (value == null || value.signum() == 0) {
            // 缺失或非数值 = 该煤种未启用；0 = 本期无消耗。两者都不参与量级判定。
            return;
        }

        // 窗口 ×1000 换算到国标口径（唯一实现方式：无除法、无舍入）
        BigDecimal min = window.min().multiply(CALIBER_FACTOR);
        BigDecimal max = window.max().multiply(CALIBER_FACTOR);

        if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
            String coalCn = COAL_PREFIX_CN_NAMES.getOrDefault(prefix, prefix);
            throw CarbonException.submitFailed(
                    coalCn + paramCnName + " " + plain(value) + " " + unit
                            + " 超出合理量级 [" + plain(min) + ", " + plain(max) + "] " + unit
                            + "，请检查是否把 " + mixedUnits + " 混用");
        }
    }

    /**
     * 读取数值节点：数值型直接取值，字符串型尝试解析；其余（缺失、null、布尔、对象）返回 null。
     */
    private static BigDecimal readNumericOrNull(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        if (node.isTextual()) {
            try {
                return new BigDecimal(node.asText().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    /**
     * 计算范围排放量
     */
    private static BigDecimal calculateScopeTotal(JsonNode rootNode, String scopeKey) {
        if (!rootNode.has(scopeKey)) {
            return BigDecimal.ZERO;
        }

        JsonNode scopeNode = rootNode.get(scopeKey);
        if (scopeNode.isArray()) {
            BigDecimal total = BigDecimal.ZERO;
            for (JsonNode item : scopeNode) {
                if (item.isObject()) {
                    if (item.has("activity_data") || item.has("emission_factor")) {
                        BigDecimal activity = parsePositiveOrZero(item.get("activity_data"));
                        BigDecimal factor = parsePositiveOrZero(item.get("emission_factor"));
                        total = total.add(activity.multiply(factor));
                    } else if (item.has("emission")) {
                        total = total.add(parsePositiveOrZero(item.get("emission")));
                    } else if (item.has("value")) {
                        total = total.add(parsePositiveOrZero(item.get("value")));
                    }
                } else if (item.isNumber()) {
                    total = total.add(item.decimalValue());
                }
            }
            return total;
        } else if (scopeNode.isNumber()) {
            return scopeNode.decimalValue();
        } else if (scopeNode.isTextual()) {
            try {
                return new BigDecimal(scopeNode.asText().trim());
            } catch (Exception e) {
                return BigDecimal.ZERO;
            }
        }

        return BigDecimal.ZERO;
    }

    private static BigDecimal parsePositiveOrZero(JsonNode node) {
        if (node == null || node.isNull()) {
            return BigDecimal.ZERO;
        }
        if (node.isNumber()) {
            BigDecimal val = node.decimalValue();
            return val.compareTo(BigDecimal.ZERO) > 0 ? val : BigDecimal.ZERO;
        }
        if (node.isTextual()) {
            try {
                BigDecimal val = new BigDecimal(node.asText().trim());
                return val.compareTo(BigDecimal.ZERO) > 0 ? val : BigDecimal.ZERO;
            } catch (Exception e) {
                return BigDecimal.ZERO;
            }
        }
        return BigDecimal.ZERO;
    }
}
