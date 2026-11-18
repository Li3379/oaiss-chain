package com.oaiss.chain.excel;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 国标填报模板字段表 —— 生成、识别、解析、Sheet2 说明四处共同的唯一权威来源。
 *
 * <p>字段与校验注解全部由两个 Request DTO 派生，不另行发明规则：
 * <ul>
 *   <li>发电：{@code PowerGenerationCalculationRequest} 的 25 个数值字段 + 2 个元数据，另加
 *       {@code outputQuantity}（配额发放依据，不在 DTO 内）；</li>
 *   <li>电网：{@code PowerGridCalculationRequest} 的有效 9 个数值字段 + 2 个元数据，另加
 *       {@code outputQuantity}；三个不参与计算的字段
 *       （{@code transmissionVolume} / {@code lineLossRate} 已 {@code @Deprecated}，
 *       {@code importEmissionFactor} 服务从不读取）一律不进模板。</li>
 * </ul>
 *
 * <p><b>一处定义、三处消费：</b>Sheet1 表头、Sheet2 说明、{@link TemplateDetector} 的期望 key 集合。
 * 任何一处另写一份字段列表，都会导致「模板被自己的检测器拒绝」。</p>
 *
 * @author OAISS Team
 */
public final class TemplateFieldRegistry {

    /** 发电模板列数（28）。 */
    public static final int POWGEN_COLUMN_COUNT = 28;

    /** 电网模板列数（12）。 */
    public static final int POWERGRID_COLUMN_COUNT = 12;

    /** 数据起始行（POI 0-based）：三行表头之后，即 Excel 第 4 行。 */
    private static final int DATA_START_ROW = 3;

    /**
     * 核算年份的允许区间（闭区间）。
     *
     * <p>只用来挡明显荒谬的输入（如 9999、123），不承担「只能填最近 N 年」这种业务规则：
     * 补报历史期与预填下一期都是正常操作。真正的约束来自数据库的
     * 「同企业同周期唯一」，这里只是不让一个手滑值占掉一个永不再用的周期槽位。</p>
     */
    public static final BigDecimal YEAR_MIN = new BigDecimal("2000");

    /** 核算年份上限，见 {@link #YEAR_MIN}。 */
    public static final BigDecimal YEAR_MAX = new BigDecimal("2100");

    /**
     * 发电模板字段表（28 列）。
     *
     * <p>列顺序：5 类燃料按 DTO 声明顺序各 4 项（FC / NCV / CC / OF）→ 脱硫 3 列 →
     * 净购入电力 2 列 → {@code reportingYear} → {@code enterpriseName} → {@code outputQuantity}。
     * 这个顺序只约束<b>生成</b>与 Sheet2 的行序；识别与解析都不依赖列位置。</p>
     */
    private static final List<TemplateField> POWGEN_25_FIELDS = List.of(
            // ==================== 原煤 ====================
            numeric("rawCoalFc", "原煤消耗量", "t", "10000"),
            numeric("rawCoalNcv", "原煤低位发热量", "kJ/kg", "20908"),
            numeric("rawCoalCc", "原煤含碳量", "tC/TJ", "27.84"),
            ratio("rawCoalOf", "原煤碳氧化率", "0.98"),

            // ==================== 洗精煤 ====================
            numeric("cleanedCoalFc", "洗精煤消耗量", "t", "0"),
            numeric("cleanedCoalNcv", "洗精煤低位发热量", "kJ/kg", "0"),
            numeric("cleanedCoalCc", "洗精煤含碳量", "tC/TJ", "0"),
            ratio("cleanedCoalOf", "洗精煤碳氧化率", "0"),

            // ==================== 其他洗煤 ====================
            numeric("otherWashedCoalFc", "其他洗煤消耗量", "t", "0"),
            numeric("otherWashedCoalNcv", "其他洗煤低位发热量", "kJ/kg", "0"),
            numeric("otherWashedCoalCc", "其他洗煤含碳量", "tC/TJ", "0"),
            ratio("otherWashedCoalOf", "其他洗煤碳氧化率", "0"),

            // ==================== 型煤 ====================
            numeric("briquetteFc", "型煤消耗量", "t", "0"),
            numeric("briquetteNcv", "型煤低位发热量", "kJ/kg", "0"),
            numeric("briquetteCc", "型煤含碳量", "tC/TJ", "0"),
            ratio("briquetteOf", "型煤碳氧化率", "0"),

            // ==================== 其他煤 ====================
            numeric("otherCoalFc", "其他煤消耗量", "t", "0"),
            numeric("otherCoalNcv", "其他煤低位发热量", "kJ/kg", "0"),
            numeric("otherCoalCc", "其他煤含碳量", "tC/TJ", "0"),
            ratio("otherCoalOf", "其他煤碳氧化率", "0"),

            // ==================== 脱硫参数 ====================
            numeric("carbonateConsumed", "碳酸盐消耗量", "t", "120"),
            numeric("desulfEmissionFactor", "脱硫排放因子", "tCO2/t", "0.44"),
            ratio("desulfConversionRate", "脱硫转化率", "0.95"),

            // ==================== 净购入电力 ====================
            numeric("purchasedElectricity", "净购入电量 AD电", "MWh", "5000"),
            // 示例值是企业在模板上唯一看得见的「该填多少」：2022 年度全国电网平均排放因子
            // （生态环境部 2023-02-04 通知）。官方尚未发布 2023 年度以后的履约口径因子，
            // 因此这里既不写更旧年度，也不写 0.5366/0.5856/0.8325 那套参考使用口径。
            numeric("electricityEmissionFactor", "全国电网平均排放因子 EF电", "tCO2/MWh", "0.5703"),

            // ==================== 元数据 ====================
            // 年份是「同企业同周期唯一」键的组成部分，无限区间时一个手滑的 9999 会
            // 占掉一个永不再用的周期槽位、并让该企业此后每一期都撞唯一约束。
            // 2000~2100 只排除明显荒谬值，不限制正常的补报（历史期）与预填（下一期）。
            new TemplateField("reportingYear", "核算年份", "年",
                    YEAR_MIN, YEAR_MAX, true, TemplateField.CellKind.INTEGER, "2024"),
            new TemplateField("enterpriseName", "企业名称", "",
                    null, null, true, TemplateField.CellKind.TEXT, "示例发电企业"),

            // ==================== 配额参数（非国标公式参数） ====================
            // DTO 没有发电量字段；但配额引擎在 app.quota.allocation.enabled=true 时要求
            // outputQuantity 才能通过审核（CarbonService.validatePrerequisites）。因此模板额外
            // 提供一列，标注用途，不进 DTO 公式计算。
            new TemplateField("outputQuantity", "发电量（配额发放用）", "MWh",
                    BigDecimal.ZERO, null, false, TemplateField.CellKind.DECIMAL, "45000")
    );

    /**
     * 电网模板字段表（12 列）。
     *
     * <p>只收国标净电量式实际读取的 9 个数值字段。三个非参与字段绝不出现：
     * {@code transmissionVolume} / {@code lineLossRate}（{@code @Deprecated}）、
     * {@code importEmissionFactor}（服务从不读取，填了却毫无效果）。</p>
     */
    private static final List<TemplateField> POWERGRID_9_FIELDS = List.of(
            // 与发电模板同源同值：0.5703 是 2022 年度全国电网平均排放因子（生态环境部
            // 2023-02-04 通知），不是企业所在区域的区域值，也不是任何「最新年度」猜测值。
            new TemplateField("gridEmissionFactor", "全国电网平均排放因子", "tCO2/MWh",
                    BigDecimal.ZERO, null, true, TemplateField.CellKind.DECIMAL, "0.5703"),
            numeric("generationVolume", "发电量", "MWh", "42000"),
            numeric("importedElectricity", "外购电量", "MWh", "0"),
            numeric("exportedElectricity", "外售电量", "MWh", "0"),
            // DTO 的 soldElectricity 没有任何校验注解（RESEARCH §Template Field Registry 的校验缺口）。
            // registry 在这里显式给 min = 0，09-03 的解析器据此拦截负数，避免负数直接进净电量减法。
            numeric("soldElectricity", "售电量 EL售电", "MWh", "36000"),
            numeric("recCapacity", "退役设备 SF6 容量", "kg", "0"),
            numeric("recRecovery", "退役设备 SF6 回收量", "kg", "0"),
            numeric("repCapacity", "检修设备 SF6 容量", "kg", "30"),
            numeric("repRecovery", "检修设备 SF6 回收量", "kg", "0"),
            new TemplateField("reportingYear", "报告年份", "年",
                    YEAR_MIN, YEAR_MAX, true, TemplateField.CellKind.INTEGER, "2024"),
            new TemplateField("enterpriseName", "企业名称", "",
                    null, null, true, TemplateField.CellKind.TEXT, "示例电网企业"),
            new TemplateField("outputQuantity", "发电量（配额发放用）", "MWh",
                    BigDecimal.ZERO, null, false, TemplateField.CellKind.DECIMAL, "42000")
    );

    private static final Set<String> POWGEN_25_KEYS = keySetOf(POWGEN_25_FIELDS);
    private static final Set<String> POWERGRID_9_KEYS = keySetOf(POWERGRID_9_FIELDS);

    /**
     * 煤质参数的单位量级窗口。
     *
     * <p>{@code min} / {@code max} 用<b>内部计算口径</b>表示（NCV: GJ/t；CC: tC/GJ）。
     * 模板里企业填的是国标口径（kJ/kg、tC/TJ），09-03 必须先经 {@code UnitConversionService}
     * 换算再与窗口比对 —— 直接把模板原值（kJ/kg）与窗口比会把全部正常行判错。</p>
     *
     * @param min    内部口径下限（含）
     * @param max    内部口径上限（含）
     * @param source 阈值出处（09-03 只消费不重算）
     */
    public record MagnitudeWindow(BigDecimal min, BigDecimal max, String source) {
    }

    private static final String NCV_WINDOW_SOURCE =
            "GB/T 32150-2015 表 1 实际给出的 9 种燃料 NCV 为 12.726–52.27 GJ/t"
                    + "（12726–52270 kJ/kg，见 gbTable1.ts）；煤的物理量级取更宽的 [5, 40]，"
                    + "下限 5 已比误填 GJ/t 时的 0.005–0.035 高出两个数量级";

    private static final String CC_WINDOW_SOURCE =
            "oaiss-chain-frontend/src/config/gbTable1.ts:126 的 COAL_CC_TYPICAL_RANGE = [20, 35] tC/TJ"
                    + "（该常量自称『合理性提示，非国标强制值』），向两侧各放宽约 40% 以不误杀低阶煤；"
                    + "误填 tC/GJ 时为 2.8e-5 量级，低于下限约 3 个数量级";

    /**
     * 发电模板的 10 个煤质量级窗口：五类煤各一组 NCV / CC。
     *
     * <p><b>为什么只有这 10 列：</b>{@code Of} / {@code desulfConversionRate} 是 0~1 无量纲，
     * 已有 {@code @DecimalMax(1)}；{@code Fc} / {@code carbonateConsumed} / 电量 / SF6 的单位错填
     * 不会造成 1000× 系统性偏差（且无可靠的国标量级锚点）；三个排放因子跨行业与跨区域波动极大，
     * 任何窄窗口都会误杀真实数据。其余列不做量级检查的理由即本条，不允许静默跳过。</p>
     */
    private static final Map<String, MagnitudeWindow> POWGEN_MAGNITUDE_WINDOWS = windowsOf(
            entry("rawCoalNcv", "5", "40", NCV_WINDOW_SOURCE),
            entry("rawCoalCc", "0.012", "0.045", CC_WINDOW_SOURCE),
            entry("cleanedCoalNcv", "5", "40", NCV_WINDOW_SOURCE),
            entry("cleanedCoalCc", "0.012", "0.045", CC_WINDOW_SOURCE),
            entry("otherWashedCoalNcv", "5", "40", NCV_WINDOW_SOURCE),
            entry("otherWashedCoalCc", "0.012", "0.045", CC_WINDOW_SOURCE),
            entry("briquetteNcv", "5", "40", NCV_WINDOW_SOURCE),
            entry("briquetteCc", "0.012", "0.045", CC_WINDOW_SOURCE),
            entry("otherCoalNcv", "5", "40", NCV_WINDOW_SOURCE),
            entry("otherCoalCc", "0.012", "0.045", CC_WINDOW_SOURCE)
    );

    private TemplateFieldRegistry() {
        // 字段表是纯静态常量，禁止实例化
    }

    /**
     * 返回模板的全部字段（按生成/展示顺序）。
     */
    public static List<TemplateField> fieldsOf(TemplateType type) {
        return switch (type) {
            case POWGEN_25 -> POWGEN_25_FIELDS;
            case POWERGRID_9 -> POWERGRID_9_FIELDS;
        };
    }

    /**
     * 返回模板的 key 集合（用于表头识别时的集合相等比较）。
     */
    public static Set<String> keysOf(TemplateType type) {
        return switch (type) {
            case POWGEN_25 -> POWGEN_25_KEYS;
            case POWERGRID_9 -> POWERGRID_9_KEYS;
        };
    }

    /**
     * 返回模板的 key 顺序列表（用于生成 Sheet1 第 1 行）。
     */
    public static List<String> keysInOrder(TemplateType type) {
        return fieldsOf(type).stream().map(TemplateField::key).toList();
    }

    /**
     * 数据起始行（POI 0-based）。返回 3 表示 Excel 第 4 行。
     */
    public static int dataStartRow() {
        return DATA_START_ROW;
    }

    /**
     * 返回模板的单位量级窗口。电网模板没有煤质参数，返回空 Map。
     */
    public static Map<String, MagnitudeWindow> magnitudeWindows(TemplateType type) {
        return switch (type) {
            case POWGEN_25 -> POWGEN_MAGNITUDE_WINDOWS;
            case POWERGRID_9 -> Map.of();
        };
    }

    /**
     * 返回发电模板的 10 个煤质量级窗口（内部口径 GJ/t、tC/GJ）。
     *
     * <p><b>为什么要把这张表开放给 {@code util} 包：</b>表单/JSON 路径（{@code EmissionDataValidator}）
     * 与模板导入路径（{@link TemplateParser}）若是两套判据，同一份报告换个入口就绕过全部量级检查
     * ——这就是 T-15-27 的绕过面。本方法把窗口提升为共享常量，禁止在别处另写一份。</p>
     *
     * <p>调用方必须自己完成口径换算：这里返回的是<b>内部计算口径</b>，而
     * {@code nationalStandardInputs} 存的是国标原始口径（kJ/kg、tC/TJ），
     * 换算系数恒为 1000（见 {@code UnitConversionService}）。</p>
     *
     * @return 不可变 Map，键为 {@code <fuel>Ncv} / {@code <fuel>Cc}
     */
    public static Map<String, MagnitudeWindow> powgenMagnitudeWindows() {
        return POWGEN_MAGNITUDE_WINDOWS;
    }

    /**
     * 五个煤种共用的低位发热量窗口（内部口径 GJ/t）。
     *
     * <p>表里五类煤逐行重复同一对值，便捷访问器让调用方不必猜 key，
     * 也不必假设「随便取一行就代表全部」。</p>
     */
    public static MagnitudeWindow coalNcvWindow() {
        return POWGEN_MAGNITUDE_WINDOWS.get("rawCoalNcv");
    }

    /**
     * 五个煤种共用的单位热值含碳量窗口（内部口径 tC/GJ）。
     */
    public static MagnitudeWindow coalCcWindow() {
        return POWGEN_MAGNITUDE_WINDOWS.get("rawCoalCc");
    }

    private static TemplateField numeric(String key, String cnName, String unit, String exampleValue) {
        return new TemplateField(key, cnName, unit,
                BigDecimal.ZERO, null, false, TemplateField.CellKind.DECIMAL, exampleValue);
    }

    private static TemplateField ratio(String key, String cnName, String exampleValue) {
        return new TemplateField(key, cnName, "",
                BigDecimal.ZERO, BigDecimal.ONE, false, TemplateField.CellKind.DECIMAL, exampleValue);
    }

    private static Set<String> keySetOf(List<TemplateField> fields) {
        Set<String> keys = new LinkedHashSet<>();
        for (TemplateField field : fields) {
            keys.add(field.key());
        }
        return Collections.unmodifiableSet(keys);
    }

    private static Map<String, MagnitudeWindow> windowsOf(Map.Entry<String, MagnitudeWindow>... entries) {
        Map<String, MagnitudeWindow> windows = new LinkedHashMap<>();
        for (Map.Entry<String, MagnitudeWindow> entry : entries) {
            windows.put(entry.getKey(), entry.getValue());
        }
        return Collections.unmodifiableMap(windows);
    }

    private static Map.Entry<String, MagnitudeWindow> entry(String key, String min, String max, String source) {
        return Map.entry(key, new MagnitudeWindow(new BigDecimal(min), new BigDecimal(max), source));
    }
}