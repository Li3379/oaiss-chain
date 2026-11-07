package com.oaiss.chain.excel;

import com.fasterxml.jackson.databind.JsonNode;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.service.UnitConversionService;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 煤质参数单位量级校验器 —— 模板导入与报告落库两条路径共用的唯一实现。
 *
 * <p><b>为什么必须是静态工具类而不是 Spring Bean：</b>{@link TemplateParser} 是纯静态工具类
 * （私有构造器、静态 {@code processCell}），引入 Bean 会迫使 {@code parse} 改签名并把注入点
 * 扩散到 {@code CarbonTemplateService} 与 34KB 的既有测试。{@link UnitConversionService}
 * 本身是无状态 {@code @Service}，作为方法参数传入即可 —— 换算的唯一入口仍是它，
 * 本类<b>不复制任何换算系数</b>。</p>
 *
 * <p><b>唯一真相源：</b>量级窗口只来自 {@link TemplateFieldRegistry#magnitudeWindows(TemplateType)}。
 * 本类不新增阈值、不新增窗口；窗口表的唯一维护点是 {@link TemplateFieldRegistry}。</p>
 *
 * <h2>覆盖边界（D-06）</h2>
 *
 * <p>「填报全字段量级校验」在本阶段只交付一半，边界如下 —— 承接方与未覆盖项必须显式登记，
 * 否则后续会把「全字段」误认为已完成（T-13-36）。</p>
 *
 * <ul>
 *   <li>✅ <b>模板导入路径</b>：由 {@link TemplateParser} 消费（唯一真相源仍是
 *       {@link TemplateFieldRegistry#magnitudeWindows(TemplateType)}）。</li>
 *   <li>✅ <b>携带 {@code nationalStandardInputs} 的 {@code emissionData}</b>
 *       （模板产物、单据驱动产物）：由 {@code CarbonService#assertMagnitudeInRange} 消费，
 *       经 {@link #collectOutOfRangeFields} 汇总全部越界字段。</li>
 *   <li>❌ <b>结构化三列路径</b>（{@code activity_data × emission_factor}）：因子是「排放因子」
 *       不是 NCV/CC，量级窗口定义不存在。<b>承接方：Phase 15 / REQ-P-08。</b></li>
 *   <li>❌ <b>计算器扁平标量路径</b>：提交前已用 {@code carbonUnit.ts} 做过量级归一，
 *       后端无字段可判。<b>承接方：Phase 15 / REQ-P-08。</b></li>
 *   <li>❌ <b>电网模板（{@code POWERGRID_9}）</b>：窗口表为空 —— 无有出处的阈值，
 *       补表需领域决策（RESEARCH P8）。不得为让「全字段」字面成立而臆造区间。</li>
 * </ul>
 *
 * <p>本类不新增阈值、不新增窗口；窗口表的唯一维护点是 {@code TemplateFieldRegistry}。</p>
 *
 * @author OAISS Team
 */
public final class MagnitudeValidator {

    /** 量级检查的模板口径与内部口径换算倍率（GJ/t ×1000 = kJ/kg；tC/GJ ×1000 = tC/TJ）。 */
    private static final BigDecimal MAGNITUDE_DISPLAY_FACTOR = new BigDecimal("1000");

    private MagnitudeValidator() {
        // 无状态工具类，禁止实例化
    }

    /**
     * 判定单个值是否越出量级窗口。
     *
     * <p><b>0 在本模板里是「未填/无该项」的语义：</b>{@code TemplateFieldRegistry} 的示例行
     * 把未启用的燃料列写成 0，对 0 做量级判定会把系统自己的模板示例判成非法。量级检查只对
     * 非零值生效 —— 它要拦的是「把另一种单位当成本单位填」造成的 1000× 偏差，而不是缺省值。</p>
     *
     * <p>单位为闭区间：恰在 {@code min} 或 {@code max} 上视为合法。</p>
     *
     * @param key                   字段 key，用于选择换算规则（{@code *Ncv} / {@code *Cc}）
     * @param value                 模板口径的原始值（kJ/kg 或 tC/TJ）
     * @param window                内部口径的窗口；{@code null} 表示该列不做量级检查
     * @param unitConversionService 单位换算服务（换算唯一入口）
     * @return 越界返回 {@code true}；窗口缺失、值为 null 或 0、值在区间内均返回 {@code false}
     * @throws CarbonException 字段 key 没有任何已定义的量级换算规则
     */
    public static boolean isOutOfRange(String key, BigDecimal value,
                                       TemplateFieldRegistry.MagnitudeWindow window,
                                       UnitConversionService unitConversionService) {
        if (window == null) {
            return false;
        }
        if (value == null || value.signum() == 0) {
            return false;
        }
        BigDecimal internalValue = convertToInternal(key, value, unitConversionService);
        return internalValue.compareTo(window.min()) < 0
                || internalValue.compareTo(window.max()) > 0;
    }

    /**
     * 把内部口径窗口渲染成模板口径的人读区间，如 {@code 5000 ~ 40000 kJ/kg}。
     *
     * <p>输出必须与重构前逐字相同：模板侧的错误 {@code expected} 直接展示这段文本，
     * 前端 i18n 与既有断言都依赖这个形状。</p>
     *
     * @param key    字段 key（以 {@code Ncv} / {@code Cc} 结尾决定单位）
     * @param window 内部口径窗口
     * @return 模板口径区间文本
     */
    public static String rangeText(String key, TemplateFieldRegistry.MagnitudeWindow window) {
        boolean ncv = key.endsWith("Ncv");
        String unit = ncv ? "kJ/kg" : "tC/TJ";
        return plain(window.min().multiply(MAGNITUDE_DISPLAY_FACTOR))
                + " ~ " + plain(window.max().multiply(MAGNITUDE_DISPLAY_FACTOR))
                + " " + unit;
    }

    /**
     * 收集 {@code nationalStandardInputs} 中全部越界字段（供报告落库路径使用）。
     *
     * <p><b>返回全量而不是第一个：</b>与模板导入「一次看到所有要改的地方」的产品原则一致，
     * 用户不该「改一条、提交一次」。每条包含字段中文名、key、实际值与允许区间，
     * 便于直接定位（D-04 要求错误带字段名）。</p>
     *
     * <p>节点缺失、非数值、值为 0 一律跳过（0 = 该燃料未启用，与模板语义逐字一致）。
     * 电网模板的窗口表为空，天然返回空列表。</p>
     *
     * @param nationalStandardInputs 模板产物中的国标口径入参对象
     * @param type                   模板类型，决定使用哪张窗口表
     * @param unitConversionService  单位换算服务
     * @return 越界字段描述列表（可能为空）
     */
    public static List<String> collectOutOfRangeFields(JsonNode nationalStandardInputs,
                                                       TemplateType type,
                                                       UnitConversionService unitConversionService) {
        if (nationalStandardInputs == null || !nationalStandardInputs.isObject()) {
            return List.of();
        }
        Map<String, TemplateFieldRegistry.MagnitudeWindow> windows =
                TemplateFieldRegistry.magnitudeWindows(type);
        Map<String, String> cnNames = cnNameByKey(type);

        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, TemplateFieldRegistry.MagnitudeWindow> entry : windows.entrySet()) {
            String key = entry.getKey();
            TemplateFieldRegistry.MagnitudeWindow window = entry.getValue();
            BigDecimal value = readNumericOrNull(nationalStandardInputs.get(key));
            if (!isOutOfRange(key, value, window, unitConversionService)) {
                continue;
            }
            String cnName = cnNames.getOrDefault(key, key);
            violations.add(cnName + "(" + key + ") = " + plain(value)
                    + "，允许区间 " + rangeText(key, window));
        }
        return List.copyOf(violations);
    }

    /**
     * 把模板口径（kJ/kg、tC/TJ）换算成量级窗口的内部口径（GJ/t、tC/GJ）。
     *
     * <p>换算唯一入口是 {@link UnitConversionService}；本类不复制任何换算系数。</p>
     */
    private static BigDecimal convertToInternal(String key, BigDecimal value,
                                                UnitConversionService unitConversionService) {
        if (key.endsWith("Ncv")) {
            return unitConversionService.kjPerKgToGjPerT(value);
        }
        if (key.endsWith("Cc")) {
            return unitConversionService.tcPerTjToTcPerGj(value);
        }
        throw CarbonException.dataFormatError("未定义量级换算规则的字段: " + key);
    }

    private static Map<String, String> cnNameByKey(TemplateType type) {
        Map<String, String> cnNames = new LinkedHashMap<>();
        for (TemplateField field : TemplateFieldRegistry.fieldsOf(type)) {
            cnNames.put(field.key(), field.cnName());
        }
        return cnNames;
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
}
