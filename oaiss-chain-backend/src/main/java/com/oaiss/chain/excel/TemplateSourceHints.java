package com.oaiss.chain.excel;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 国标填报模板「字段说明」Sheet 第六列「数据来源」的文案表。
 *
 * <p>键名与 {@link TemplateFieldRegistry} 两套模板（发电 28 列 / 电网 12 列）的字段 key
 * 逐字一致，覆盖率由 {@code TemplateSourceHintsTest} 以 {@code keysOf(type)} 为基准双向断言。
 * 缺一个键，企业下载的模板上就有一个格子不知道该翻哪张单据。</p>
 *
 * <p><b>与前端 {@code carbonSourceHints.ts} / i18n {@code carbonSource.*} 的关系：</b>
 * 同一套「去哪拿」说法的跨语言人工镜像。后端 jar 读不到前端 TypeScript，因此这里不共享代码，
 * 只共享口径；改动任一侧时必须人工同步另一侧。</p>
 *
 * <p><b>写法约束（T-15-07 防编造出处）：</b>
 * <ul>
 *   <li>只说单据名与位置（化验单 / 地磅单 / 电费单 / 铭牌 / 台帐），不说抽象概念；</li>
 *   <li>国标表 1 燃煤行的低位发热量与含碳量为空，对应 10 个煤质列只允许写「必须实测」，
 *       不得出现任何具体数值区间；</li>
 *   <li>不写「参见系统内提示」——模板下载后即离线，不能引用在线内容。</li>
 * </ul>
 *
 * @author OAISS Team
 */
public final class TemplateSourceHints {

    /** 未知 key 的占位文本，与 {@link TemplateField#rangeText()} 对无约束列返回 {@code —} 的口径一致。 */
    private static final String UNKNOWN = "—";

    private static final Map<String, String> HINTS = new LinkedHashMap<>();

    static {
        // ==================== 发电模板：五类燃料消耗量 ====================
        HINTS.put("rawCoalFc",
                "从原煤采购台帐、过磅单或领料单取本期入炉消耗量，单位 t；按入炉煤计量，不是采购量。");
        HINTS.put("cleanedCoalFc",
                "从洗精煤采购台帐与领料单取本期入炉消耗量，单位 t；未掺烧洗精煤填 0。");
        HINTS.put("otherWashedCoalFc",
                "从其他洗煤采购台帐与领料单取本期入炉消耗量，单位 t；未掺烧填 0。");
        HINTS.put("briquetteFc",
                "从型煤采购台帐与领料单取本期入炉消耗量，单位 t；未掺烧填 0。");
        HINTS.put("otherCoalFc",
                "从其他煤种采购台帐与领料单取本期入炉消耗量，单位 t；未掺烧填 0。");

        // ==================== 发电模板：五类燃料低位发热量（国标无推荐值） ====================
        HINTS.put("rawCoalNcv",
                "从原煤煤质化验单的「低位发热量」取，单位 kJ/kg；国标表 1 燃煤行无推荐值，必须实测。");
        HINTS.put("cleanedCoalNcv",
                "从洗精煤煤质化验单的「低位发热量」取，单位 kJ/kg；国标表 1 燃煤行无推荐值，必须实测。");
        HINTS.put("otherWashedCoalNcv",
                "从其他洗煤煤质化验单的「低位发热量」取，单位 kJ/kg；国标表 1 燃煤行无推荐值，必须实测。");
        HINTS.put("briquetteNcv",
                "从型煤煤质化验单的「低位发热量」取，单位 kJ/kg；国标表 1 燃煤行无推荐值，必须实测。");
        HINTS.put("otherCoalNcv",
                "从其他煤种煤质化验单的「低位发热量」取，单位 kJ/kg；国标表 1 燃煤行无推荐值，必须实测。");

        // ==================== 发电模板：五类燃料含碳量（国标无推荐值） ====================
        HINTS.put("rawCoalCc",
                "从原煤煤质化验单的「收到基元素碳含量」换算，单位 tC/TJ；国标表 1 燃煤行无推荐值，必须实测。");
        HINTS.put("cleanedCoalCc",
                "从洗精煤煤质化验单的「收到基元素碳含量」换算，单位 tC/TJ；国标表 1 燃煤行无推荐值，必须实测。");
        HINTS.put("otherWashedCoalCc",
                "从其他洗煤煤质化验单的「收到基元素碳含量」换算，单位 tC/TJ；国标表 1 燃煤行无推荐值，必须实测。");
        HINTS.put("briquetteCc",
                "从型煤煤质化验单的「收到基元素碳含量」换算，单位 tC/TJ；国标表 1 燃煤行无推荐值，必须实测。");
        HINTS.put("otherCoalCc",
                "从其他煤种煤质化验单的「收到基元素碳含量」换算，单位 tC/TJ；国标表 1 燃煤行无推荐值，必须实测。");

        // ==================== 发电模板：五类燃料碳氧化率 ====================
        HINTS.put("rawCoalOf",
                "原煤碳氧化率常规取国标表 1 推荐值（燃煤 98%）；有灰渣化验数据可用实测反推。");
        HINTS.put("cleanedCoalOf",
                "洗精煤碳氧化率常规取国标表 1 推荐值（燃煤 98%）；有灰渣化验数据可用实测反推。");
        HINTS.put("otherWashedCoalOf",
                "其他洗煤碳氧化率常规取国标表 1 推荐值（燃煤 98%）；有灰渣化验数据可用实测反推。");
        HINTS.put("briquetteOf",
                "型煤碳氧化率常规取国标表 1 推荐值（燃煤 98%）；有灰渣化验数据可用实测反推。");
        HINTS.put("otherCoalOf",
                "其他煤碳氧化率常规取国标表 1 推荐值（燃煤 98%）；有灰渣化验数据可用实测反推。");

        // ==================== 发电模板：脱硫参数 ====================
        HINTS.put("carbonateConsumed",
                "从脱硫剂（石灰石/白云石）采购与消耗台帐取本期用量，单位 t。");
        HINTS.put("desulfEmissionFactor",
                "取脱硫剂完全转化时的排放因子，查脱硫剂供应商质检单或行业标准；石灰石与白云石取值不同。");
        HINTS.put("desulfConversionRate",
                "脱硫剂实际转化比例，国标默认 100%（填 1）；有脱硫效率检测报告时按报告填写，有灰渣化验数据可用实测反推。");

        // ==================== 发电模板：净购入电力 ====================
        HINTS.put("purchasedElectricity",
                "从电费结算单的「本期购电量」取，单位 MWh；纯自备电厂不购电填 0。");
        HINTS.put("electricityEmissionFactor",
                "取 2022 年度全国电网平均排放因子 0.5703 tCO₂/MWh（生态环境部 2023-02-04 通知）；"
                        + "官方尚未发布 2023 年度以后的履约口径因子，不得自行改用其他年度值；"
                        + "0.5366 / 0.5856 / 0.8325 属参考使用口径，不可用于履约核算。");

        // ==================== 电网模板：电量参数 ====================
        HINTS.put("gridEmissionFactor",
                "同口径：2022 年度全国电网平均排放因子 0.5703 tCO₂/MWh（生态环境部 2023-02-04 通知）；"
                        + "官方尚未发布 2023 年度以后的履约口径因子。");
        HINTS.put("generationVolume",
                "从发电厂上网电量结算单取，单位 MWh；是上网电量，不是发电量（需扣除厂用电）。");
        HINTS.put("importedElectricity",
                "从跨省跨区购电合同与结算单取本期购入电量，单位 MWh。");
        HINTS.put("exportedElectricity",
                "从跨省跨区送电合同与结算单取本期输出电量，单位 MWh。");
        HINTS.put("soldElectricity",
                "从售电合同与电费结算单取本期售电量，单位 MWh。");

        // ==================== 电网模板：SF6 设备参数 ====================
        HINTS.put("recCapacity",
                "退役设备铭牌上的 SF6 额定充装量，单位 kg；查设备台帐或铭牌。");
        HINTS.put("recRecovery",
                "退役设备实际回收的 SF6 重量，单位 kg；查回收记录单。");
        HINTS.put("repCapacity",
                "检修设备铭牌上的 SF6 额定充装量，单位 kg；查设备台帐或铭牌。");
        HINTS.put("repRecovery",
                "检修设备实际回收的 SF6 重量，单位 kg；查检修回收记录单。");

        // ==================== 两套模板共享的元数据与配额列 ====================
        HINTS.put("reportingYear",
                "填本报告核算所属的日历年，如 2024；须与所有活动数据的统计年度一致。");
        HINTS.put("enterpriseName",
                "填企业营业执照上的完整名称，与系统注册名称保持一致。");
        HINTS.put("outputQuantity",
                "从生产报表或发电量结算单取本期上网电量；仅用于配额发放，不参与排放核算。");
    }

    private TemplateSourceHints() {
        // 纯静态常量表，禁止实例化
    }

    /**
     * 返回字段 key 对应的取数指引。
     *
     * @param key 字段 key（与 {@link TemplateFieldRegistry} 一致）
     * @return 一句话说明；未知 key 返回 {@code —}（不返回空串，避免写出空单元格）
     */
    public static String of(String key) {
        String hint = HINTS.get(key);
        return hint == null ? UNKNOWN : hint;
    }

    /**
     * 提示表覆盖的全部 key（不可变副本），仅供完整性测试做反向断言。
     */
    static Set<String> keys() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(HINTS.keySet()));
    }
}
