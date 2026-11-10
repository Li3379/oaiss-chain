package com.oaiss.chain.excel;

import java.math.BigDecimal;

/**
 * 模板字段定义 —— 全阶段唯一的列定义来源。
 *
 * <p>{@code key} 必须与对应 DTO 的字段名逐字相同：Sheet1 第 1 行输出它、解析器按它赋值，
 * 这样「列名」与「字段名」是同一个字符串，不可能错位。</p>
 *
 * <p><b>刻意不提供 {@code columnIndex()} 或任何位置字段。</b>
 * registry 中 List 的顺序只用于生成模板与 Sheet2 展示；解析时必须按 row0 的
 * 「列名 → 列索引」动态建映射取值，否则企业把列拖动重排后就会串列。</p>
 *
 * @param key          英文列名（与 DTO 字段名逐字一致）
 * @param cnName       中文名（取自 DTO 注释）
 * @param unit         单位（与 {@code UnitConversionService} 的模板入参口径一致；无量纲/文本列留空）
 * @param min          最小值（来自 DTO 的 {@code @DecimalMin}；无约束时为 {@code null}）
 * @param max          最大值（来自 DTO 的 {@code @DecimalMax}；无上限时为 {@code null}）
 * @param required     是否必填（来自 {@code @NotNull} / {@code @NotBlank}）
 * @param kind         单元格取值类型
 * @param exampleValue 示例行的取值（自身必须合法，能通过 09-03 的解析校验）
 * @author OAISS Team
 */
public record TemplateField(
        String key,
        String cnName,
        String unit,
        BigDecimal min,
        BigDecimal max,
        boolean required,
        CellKind kind,
        String exampleValue) {

    /** 单元格取值类型。 */
    public enum CellKind {
        /** 小数（t、kJ/kg、tC/TJ、MWh 等）。 */
        DECIMAL,
        /** 整数（核算年份）。 */
        INTEGER,
        /** 文本（企业名称）。 */
        TEXT
    }

    /**
     * Sheet2「字段说明」第 4 列「国标取值范围」的展示文本。
     *
     * <p>写法规则（避免把参考区间伪装成强制值）：
     * <ul>
     *   <li>同时有 min 与 max → {@code 0 ~ 1}</li>
     *   <li>只有 min=0 → {@code >= 0}</li>
     *   <li>五类煤的 NCV / CC 共 10 列 → {@code 实测值（无国标推荐值）}（国标表 1 只有一行「燃煤」，两格为空）</li>
     *   <li>文本列 → {@code 文本}；年份列 → {@code 年份（2000 ~ 2100）}，
     *       未设区间时退回 {@code 年份（如 2024）}</li>
     * </ul>
     */
    public String rangeText() {
        if (kind == CellKind.TEXT) {
            return "文本";
        }
        if (kind == CellKind.INTEGER) {
            // 年份列一旦有显式区间，就必须把它写进「期望值」：belowMin/aboveMax 的报错
            // 文案直接取这一段，只说「填错了」而不说「多少算对」等于没提示。
            if (min != null && max != null) {
                return "年份（" + plain(min) + " ~ " + plain(max) + "）";
            }
            return "年份（如 2024）";
        }
        // 煤质参数（*Ncv / *Cc）在 GB/T 32150-2015 表 1 中没有逐煤种推荐值，
        // 只能如实标注「实测值」，不能编造 20~35 这类参考区间当成硬性拒收条件（T-09-06）。
        if (isCoalMeasuredOnlyColumn()) {
            return "实测值（无国标推荐值）";
        }
        if (min != null && max != null) {
            return plain(min) + " ~ " + plain(max);
        }
        if (min != null) {
            return ">= " + plain(min);
        }
        return "—";
    }

    /**
     * Sheet1 第 2 行的人读表头：{@code 中文名(单位)}。
     *
     * <p>文本列与年份列没有可写的单位，返回裸中文名，避免出现 {@code 企业名称()} 这类空括号。</p>
     */
    public String headerLabel() {
        if (kind != CellKind.DECIMAL || unit == null || unit.isBlank()) {
            return cnName;
        }
        return cnName + "(" + unit + ")";
    }

    /**
     * 是否属于「只有实测值、无国标推荐值」的煤质列。
     *
     * <p>当前 registry 中以 {@code Ncv} / {@code Cc} 结尾的 key 恰好就是五类煤的
     * 低位发热量与单位热值含碳量共 10 列；新增其它同类煤质列时该判断自动适用。</p>
     */
    private boolean isCoalMeasuredOnlyColumn() {
        return key.endsWith("Ncv") || key.endsWith("Cc");
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}