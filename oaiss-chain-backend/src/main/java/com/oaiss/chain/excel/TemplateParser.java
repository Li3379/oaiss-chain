package com.oaiss.chain.excel;

import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.dto.PowerGridCalculationRequest;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.service.UnitConversionService;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模板解析器：一次遍历把企业填好的 xlsx 变成「结构化 DTO + 逐单元格错误清单」。
 *
 * <p><b>坐标契约（全类唯一口径，循环内不做任何 ±1 手工换算）：</b>
 * <ul>
 *   <li>POI 行/列索引均 0-based；数据从 {@link TemplateFieldRegistry#dataStartRow()}（索引 3）开始；</li>
 *   <li>错误的 {@code row} = POI 索引 + 1（Excel 1-based）；</li>
 *   <li>错误的 {@code cell} 一律由 {@link CellAddress#address(int, int)} 生成，
 *       {@code CellReference} 负责把 0-based 索引转成 {@code C5} 这类界面坐标。</li>
 * </ul>
 *
 * <p><b>取值契约（T-09-10）：</b>row0 建立「列名 → 列索引」映射（{@code columnIndexByKey}），
 * 之后每一格都经由该映射取值。<b>绝不使用 {@code fieldsOf(type)} 的 List 位置当列索引</b> ——
 * 表头乱序时那会把 A 列的值写进 B 字段。识别器只比较列名集合与列数、不依赖顺序；
 * 解析器按列名映射取值，两者合起来才让「乱序文件解析正确」成立。</p>
 *
 * <p><b>读取契约：</b>所有单元格都走 {@link DataFormatter#formatCellValue(Cell)} 读显示值。
 * 按单元格类型强转的数值读取 API 会在文本格式的数字单元格上抛
 * {@code IllegalStateException}，因此解析层统一用前者，稀疏单元格一律视同空串。</p>
 *
 * <p><b>错误契约：</b>错误累积而非快速失败；单次最多 50 条明细 + 真实总数
 * （见 {@link ImportErrorCollector}）。文件级问题（缺表头、行数超限）才抛
 * {@link CarbonException}，逐单元格问题一律进错误清单。</p>
 *
 * @author OAISS Team
 */
public final class TemplateParser {

    /**
     * 一份模板承载的报告数上限。
     *
     * <p>模板一次只填一个核算期间，同企业同周期只能有一份报告（09-RESEARCH.md 已定稿）。
     * 单行 DTO 在行循环外创建，允许多行会让后行静默覆盖前行，所以这里是硬性的 1。
     * 它同时也是解析工作量的上界：第 2 个非空行就中止，比原先的 5000 行上限更强。</p>
     */
    private static final int MAX_REPORT_ROWS = 1;

    /** 错误码：必填缺失。 */
    private static final String CODE_REQUIRED = "import.required";

    /** 错误码：不是合法数字。 */
    private static final String CODE_NOT_NUMBER = "import.notNumber";

    /** 错误码：低于最小值。 */
    private static final String CODE_BELOW_MIN = "import.belowMin";

    /** 错误码：高于最大值。 */
    private static final String CODE_ABOVE_MAX = "import.aboveMax";

    /** 错误码：不是整数。 */
    private static final String CODE_NOT_INTEGER = "import.notInteger";

    /** 错误码：数据区没有任何数据行。 */
    private static final String CODE_NO_DATA_ROWS = "import.noDataRows";

    /** 错误码：单位量级与本列应填口径相差数量级（如把 GJ/t 当 kJ/kg 填）。 */
    private static final String CODE_MAGNITUDE_OUT_OF_RANGE = "import.magnitudeOutOfRange";

    /**
     * 错误码：整行核算参数全空（只填了元数据）。
     *
     * <p>公开常量，供测试与调用方按码断言，避免各处硬编码字符串。</p>
     */
    public static final String CODE_ALL_PARAMETERS_BLANK = "import.allParametersBlank";

    /**
     * 五组燃料的跨字段条件必填关系（权威来源：{@code PowerGenerationFormulaService.calculateFuelEmission()}）。
     *
     * <p>消耗量为 null 或 0 时，其余三项不要求；消耗量 &gt; 0 而 NCV / CC / OF 为空时，
     * 公式层会抛不带单元格地址的异常 —— 解析期必须在这里补上带坐标的 {@code import.required}。</p>
     */
    private static final List<FuelGroup> FUEL_GROUPS = List.of(
            new FuelGroup("rawCoalFc", "rawCoalNcv", "rawCoalCc", "rawCoalOf"),
            new FuelGroup("cleanedCoalFc", "cleanedCoalNcv", "cleanedCoalCc", "cleanedCoalOf"),
            new FuelGroup("otherWashedCoalFc", "otherWashedCoalNcv", "otherWashedCoalCc", "otherWashedCoalOf"),
            new FuelGroup("briquetteFc", "briquetteNcv", "briquetteCc", "briquetteOf"),
            new FuelGroup("otherCoalFc", "otherCoalNcv", "otherCoalCc", "otherCoalOf")
    );

    /** 一组燃料的消耗量与其三项燃烧参数。 */
    private record FuelGroup(String fcKey, String ncvKey, String ccKey, String ofKey) {
    }

    private TemplateParser() {
        // 无状态工具类，禁止实例化
    }

    /**
     * 解析 xlsx 字节流（本计划唯一签名，不提供两参重载）。
     *
     * <p>{@code unitConversionService} 由调用方（09-04 的 {@code CarbonTemplateService}）注入，
     * 解析器不自造实例、也不复制换算系数 —— REQ-R2-02 要求复用该服务，复制一份等于制造第二个换算点。</p>
     *
     * @param xlsx                 xlsx 文件字节
     * @param type                 已识别出的模板类型
     * @param unitConversionService 单位换算服务（用于煤质参数的量级自洽检查）
     * @return 解析结果
     * @throws CarbonException 文件级错误（空字节、无 sheet、缺表头、缺列、行数超限、非法 xlsx）
     */
    public static TemplateParseResult parse(byte[] xlsx, TemplateType type,
                                            UnitConversionService unitConversionService) {
        if (xlsx == null || xlsx.length == 0) {
            throw CarbonException.dataFormatError("模板文件为空，无法解析，请重新导出模板。");
        }
        if (type == null) {
            throw CarbonException.dataFormatError("模板类型不能为空。");
        }
        if (unitConversionService == null) {
            throw CarbonException.dataFormatError("单位换算服务不能为空。");
        }

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(xlsx))) {
            if (workbook.getNumberOfSheets() == 0) {
                throw CarbonException.dataFormatError("模板缺少工作表，请使用系统导出的原始模板。");
            }
            Sheet sheet = workbook.getSheetAt(0);
            Row headerRow = sheet.getRow(0);
            if (headerRow == null) {
                throw CarbonException.dataFormatError("模板缺少表头行，请使用系统导出的原始模板。");
            }

            Map<String, Integer> columnIndexByKey = buildColumnIndex(headerRow);
            List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(type);
            for (TemplateField field : fields) {
                if (!columnIndexByKey.containsKey(field.key())) {
                    throw CarbonException.dataFormatError(
                            "表头缺少列: " + field.key() + "，请勿改表头。");
                }
            }

            Map<String, TemplateFieldRegistry.MagnitudeWindow> windows =
                    TemplateFieldRegistry.magnitudeWindows(type);
            Map<String, TemplateField> fieldsByKey = new LinkedHashMap<>();
            for (TemplateField field : fields) {
                fieldsByKey.put(field.key(), field);
            }
            DataFormatter formatter = new DataFormatter();
            ImportErrorCollector collector = new ImportErrorCollector();
            Object request = newRequest(type);
            Map<String, String> extraValues = new LinkedHashMap<>();
            int rowCount = 0;

            for (int r = TemplateFieldRegistry.dataStartRow(); r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) {
                    // 稀疏行：整行不存在，跳过且不计为错误（Trap 13）
                    continue;
                }

                Map<String, String> rawValues = new LinkedHashMap<>();
                boolean blankRow = true;
                for (TemplateField field : fields) {
                    String raw = readCell(row, columnIndexByKey.get(field.key()), formatter);
                    rawValues.put(field.key(), raw);
                    if (!raw.isEmpty()) {
                        blankRow = false;
                    }
                }
                if (blankRow) {
                    // 整行空白（无单元格或全空格）：跳过，不计为错误
                    continue;
                }

                rowCount++;
                if (rowCount > MAX_REPORT_ROWS) {
                    // 契约（09-RESEARCH.md 已定稿）：一份模板只承载一份报告，多行即报错。
                    // 单行 DTO 在循环外创建，若继续解析，后行会静默覆盖前行，
                    // 预览里最后只剩最后一行 —— 这比报错危险得多，因此这里直接拒绝整个文件。
                    // 行号用 Excel 1-based，便于企业直接定位到多出来的那一行。
                    throw CarbonException.dataFormatError(
                            "模板只支持一份报告，检出第 " + (r + 1) + " 行仍有多余数据；"
                                    + "请只保留一行数据后重新导入。");
                }

                Set<String> filledKeys = new HashSet<>();
                Map<String, BigDecimal> validValues = new LinkedHashMap<>();
                for (TemplateField field : fields) {
                    int col = columnIndexByKey.get(field.key());
                    processCell(field, rawValues.get(field.key()), r + 1,
                            CellAddress.address(r, col), collector, request, extraValues,
                            windows, unitConversionService, filledKeys, validValues);
                }

                if (type == TemplateType.POWGEN_25
                        && request instanceof PowerGenerationCalculationRequest) {
                    appendConditionalRequired(collector, r, columnIndexByKey, filledKeys,
                            validValues, fieldsByKey);
                }

                appendAllParametersBlank(collector, r, validValues);
            }

            if (rowCount == 0) {
                collector.add(TemplateFieldRegistry.dataStartRow() + 1, "", "",
                        CODE_NO_DATA_ROWS, "至少 1 行数据");
            }

            return new TemplateParseResult(type, request, extraValues,
                    collector.items(), collector.totalErrors(), rowCount);
        } catch (CarbonException e) {
            throw e;
        } catch (Exception e) {
            // POI 对非 zip / 非 OOXML / 损坏文件的异常类型不一，统一收口为可操作的 3003，
            // 不外泄异常类型与栈信息。
            throw CarbonException.dataFormatError(
                    "模板解析失败，请确认文件是系统导出的 .xlsx 模板且未改表头。");
        }
    }

    private static Object newRequest(TemplateType type) {
        return switch (type) {
            case POWGEN_25 -> new PowerGenerationCalculationRequest();
            case POWERGRID_9 -> new PowerGridCalculationRequest();
        };
    }

    /**
     * 从 row0 建立「列名 → 列索引」映射（trim 后非空的单元格才入表）。
     */
    private static Map<String, Integer> buildColumnIndex(Row headerRow) {
        DataFormatter formatter = new DataFormatter();
        Map<String, Integer> mapping = new LinkedHashMap<>();
        int lastCell = headerRow.getLastCellNum();
        for (int i = 0; i < lastCell; i++) {
            Cell cell = headerRow.getCell(i);
            if (cell == null) {
                continue;
            }
            String key = formatter.formatCellValue(cell).trim();
            if (!key.isEmpty()) {
                mapping.putIfAbsent(key, i);
            }
        }
        return mapping;
    }

    /**
     * 读取一个单元格的显示值；空单元格/sparse 单元格一律返回空串。
     */
    private static String readCell(Row row, int columnIndex, DataFormatter formatter) {
        Cell cell = row.getCell(columnIndex);
        if (cell == null) {
            return "";
        }
        String value = formatter.formatCellValue(cell);
        return value == null ? "" : value.trim();
    }

    /**
     * 校验并赋值单个单元格。
     *
     * <p>顺序固定：空值/必填 → 文本 → 数字解析 → 整型 → 范围 → 量级 → 赋值。
     * 量级检查放在范围之后、赋值之前：越界时该字段保持 null，不把错值带进公式。
     * 若 min/max 与量级同时可触发（如 {@code v = -1}），优先只报 {@code belowMin} ——
     * 量级错误会掩盖「填了负数」这个更明确的问题。</p>
     */
    private static void processCell(TemplateField field, String raw, int excelRow, String cell,
                                    ImportErrorCollector collector, Object request,
                                    Map<String, String> extraValues,
                                    Map<String, TemplateFieldRegistry.MagnitudeWindow> windows,
                                    UnitConversionService unitConversionService,
                                    Set<String> filledKeys,
                                    Map<String, BigDecimal> validValues) {
        String expected = field.rangeText();

        if (raw.isEmpty()) {
            if (field.required()) {
                collector.add(excelRow, field.cnName(), cell, CODE_REQUIRED, expected);
            }
            // 非必填留空：DTO 保持 null，公式按 0 处理
            return;
        }
        filledKeys.add(field.key());

        if (field.kind() == TemplateField.CellKind.TEXT) {
            assignText(request, field.key(), raw);
            return;
        }

        BigDecimal value;
        try {
            value = new BigDecimal(raw);
        } catch (NumberFormatException e) {
            collector.add(excelRow, field.cnName(), cell, CODE_NOT_NUMBER, expected);
            return;
        }

        if (field.kind() == TemplateField.CellKind.INTEGER) {
            if (value.stripTrailingZeros().scale() > 0) {
                collector.add(excelRow, field.cnName(), cell, CODE_NOT_INTEGER, "整数（如 2024）");
                return;
            }
            // 整型列在下面统一的范围检查之前就 return 了，所以区间必须在这里独立判一次。
            // 漏这一步的话，registry 上写的 min/max 对年份列完全不生效（WR-06 的坑）。
            if (field.min() != null && value.compareTo(field.min()) < 0) {
                collector.add(excelRow, field.cnName(), cell, CODE_BELOW_MIN, expected);
                return;
            }
            if (field.max() != null && value.compareTo(field.max()) > 0) {
                collector.add(excelRow, field.cnName(), cell, CODE_ABOVE_MAX, expected);
                return;
            }
            try {
                assignInteger(request, field.key(), value);
            } catch (ArithmeticException e) {
                // intValueExact 在超出 int 范围时抛：这里统一按「不是整数」提示，
                // 因为对填表人来说 9999999999 与 2024.5 是同一类错误——填错了格子。
                collector.add(excelRow, field.cnName(), cell, CODE_NOT_INTEGER, expected);
            }
            return;
        }

        boolean rangeViolation = false;
        if (field.min() != null && value.compareTo(field.min()) < 0) {
            collector.add(excelRow, field.cnName(), cell, CODE_BELOW_MIN, expected);
            rangeViolation = true;
        } else if (field.max() != null && value.compareTo(field.max()) > 0) {
            collector.add(excelRow, field.cnName(), cell, CODE_ABOVE_MAX, expected);
            rangeViolation = true;
        }
        if (rangeViolation) {
            return;
        }

        TemplateFieldRegistry.MagnitudeWindow window = windows.get(field.key());
        // 判据与报告落库路径共用一份实现（MagnitudeValidator），本类不再自带量级逻辑。
        // 0 = 未启用、闭区间、换算规则都在校验器里，语义与重构前逐字等价。
        if (MagnitudeValidator.isOutOfRange(field.key(), value, window, unitConversionService)) {
            collector.add(excelRow, field.cnName(), cell, CODE_MAGNITUDE_OUT_OF_RANGE,
                    MagnitudeValidator.rangeText(field.key(), window));
            return;
        }

        if ("outputQuantity".equals(field.key())) {
            // 配额发放依据：不在任何 DTO 内，单独进 extraValues（09-04 写进预览体 suggestedMeta）
            //
            // 0 按「未填」处理，不进 extraValues：落库 DTO 对 outputQuantity 是
            // @Positive，0 一定在建报告时 400。若这里放行 0，就会出现
            // 「预览说 valid=true、点创建却报错」的裂缝（WR-07）。留空则
            // suggestedMeta 不含该键，前端按既有设计要求企业补填 —— 不编造产量。
            // 负数走上面的 belowMin（registry 的 min=0），不会被这条吞掉。
            if (value.signum() != 0) {
                extraValues.put(field.key(), raw);
            }
            return;
        }
        validValues.put(field.key(), value);
        assignNumeric(request, field.key(), value);
    }

    /**
     * 全空核算参数哨兵（REQ-S5-01 / T-21-03）：一行只填了元数据、没有任何有效核算参数时阻断。
     *
     * <p><b>为什么必须有这道哨兵：</b>{@code TemplateFieldRegistry.numeric()} 把全部数值列
     * 标成 {@code required = false}（模板示例行用 0 / 留空表示该燃料未启用），于是一张
     * 「表头齐全、25 项参数全空、只填了年份与企业名」的表格在旧实现里<b>完全合法</b>，
     * 公式服务按 0 输入重算出 {@code totalEmission = 0.0000} 并给出 {@code valid=true} 的预览。
     * 这正是两数报告导出全空表后再导入时的归零路径，必须在解析层堵死。</p>
     *
     * <p><b>判据就是 {@code validValues.isEmpty()}，不要另写「排除元数据列」的过滤：</b>
     * {@code validValues.put} 只在 {@link #processCell} 的最后一个分支发生，而那个分支之前的
     * 提前 return 已经挡掉了三列非核算参数 —— {@code enterpriseName} 走
     * {@link #assignText}（TEXT 早返回）、{@code reportingYear} 走 INTEGER 早返回、
     * {@code outputQuantity} 被路由进 {@code extraValues}。三者天然不在 {@code validValues} 里，
     * 再加一层排除逻辑是空操作，只会让人误以为这里藏着陷阱。</p>
     *
     * <p><b>为什么不能放宽成「只在整行完全空白时触发」：</b>那样「填了年份就能提交空参数表」
     * 会重新变成漏洞 —— 而全空行本就在循环上方被 {@code blankRow} 跳过、不计行数。
     * 因此只要这一行被计为一个数据行（{@code rowCount} 已 +1），就必须至少有一项有效核算参数。</p>
     *
     * @param collector   错误收集器（累积而非快速失败）
     * @param rowIndex    该行在 POI 里的 0-based 行索引（错误行号统一 +1 转 Excel 1-based）
     * @param validValues 本行成功赋值给 DTO 的核算参数（键 → 值）
     */
    private static void appendAllParametersBlank(ImportErrorCollector collector, int rowIndex,
                                                 Map<String, BigDecimal> validValues) {
        if (!validValues.isEmpty()) {
            return;
        }
        // 2026-11-28（RV-06 复核结论：**保持原行为，不改**）
        // 曾考虑「该行已有别的错误就跳过哨兵」，实测打破 10 条既有断言，且那些场景里
        // 哨兵本是准确的（例：年份填错、参数一个没填 → 「至少填报 1 项有效核算参数」成立）。
        // 文案里的「有效」二字已经覆盖了「填了但不合法」，因此不构成误导；
        // 为一个 WARNING 改掉 10 条刻意契约不划算。详见 GSD-STATUS RV-06。
        // 报在 A 列（该行第一个数据列）：错误必须可定位到一行，而不是散落的某一格。
        collector.add(rowIndex + 1, "核算参数", CellAddress.address(rowIndex, 0),
                CODE_ALL_PARAMETERS_BLANK, "至少填报 1 项有效核算参数");
    }

    /**
     * 跨字段条件必填（发电模板）：消耗量 &gt; 0 时，该燃料的 NCV / CC / OF 三项必须填正数。
     *
     * <p>本检查在「逐格校验」之后执行。补 {@code import.required} 的两种情况：
     * <b>空单元格</b>，以及<b>显式填 0</b>。后者是必须单独处理的漏洞 —— 量级检查刻意
     * 跳过 0（模板示例行用 0 表示该燃料未启用），若这里只认「非空」，那么
     * 「消耗 10000 而 NCV=0」会通过全部校验并产出 0 燃烧排放的有效预览。
     * 0 在「消耗量 &gt; 0」的语境下就是缺值，不是有效的因子。</p>
     *
     * <p>已填但值非法（如 {@code abc}、{-1}）的字段不在此重复报错：逐格校验已经报过
     * 自己的 {@code notNumber} / {@code belowMin}，再补一条 required 只是噪音。</p>
     */
    private static void appendConditionalRequired(ImportErrorCollector collector, int rowIndex,
                                                  Map<String, Integer> columnIndexByKey,
                                                  Set<String> filledKeys,
                                                  Map<String, BigDecimal> validValues,
                                                  Map<String, TemplateField> fieldsByKey) {
        for (FuelGroup group : FUEL_GROUPS) {
            BigDecimal consumption = validValues.get(group.fcKey());
            if (consumption == null || consumption.compareTo(BigDecimal.ZERO) <= 0) {
                // 与 PowerGenerationFormulaService.calculateFuelEmission() 一致：
                // fc 为 null 或 0 时不要求其余三项
                continue;
            }
            appendMissingRequired(collector, rowIndex, group.ncvKey(), columnIndexByKey,
                    filledKeys, validValues, fieldsByKey);
            appendMissingRequired(collector, rowIndex, group.ccKey(), columnIndexByKey,
                    filledKeys, validValues, fieldsByKey);
            appendMissingRequired(collector, rowIndex, group.ofKey(), columnIndexByKey,
                    filledKeys, validValues, fieldsByKey);
        }
    }

    private static void appendMissingRequired(ImportErrorCollector collector, int rowIndex,
                                              String key,
                                              Map<String, Integer> columnIndexByKey,
                                              Set<String> filledKeys,
                                              Map<String, BigDecimal> validValues,
                                              Map<String, TemplateField> fieldsByKey) {
        if (filledKeys.contains(key)) {
            BigDecimal value = validValues.get(key);
            // 已填且值有效且非零 → 齐全；已填但值非法 → 逐格校验已报过，不重复；
            // 已填但恰为 0 → 在「消耗量 > 0」语境下等同缺值，按 required 处理。
            if (value == null || value.signum() != 0) {
                return;
            }
        }
        TemplateField field = fieldsByKey.get(key);
        collector.add(rowIndex + 1, field.cnName(),
                CellAddress.address(rowIndex, columnIndexByKey.get(key)),
                CODE_REQUIRED, field.rangeText());
    }

    private static void assignText(Object request, String key, String value) {
        if (!"enterpriseName".equals(key)) {
            throw unknownColumn(key);
        }
        if (request instanceof PowerGenerationCalculationRequest powgen) {
            powgen.setEnterpriseName(value);
        } else if (request instanceof PowerGridCalculationRequest powergrid) {
            powergrid.setEnterpriseName(value);
        } else {
            throw unknownColumn(key);
        }
    }

    private static void assignInteger(Object request, String key, BigDecimal value) {
        if (!"reportingYear".equals(key)) {
            throw unknownColumn(key);
        }
        int intValue = value.intValueExact();
        if (request instanceof PowerGenerationCalculationRequest powgen) {
            powgen.setReportingYear(intValue);
        } else if (request instanceof PowerGridCalculationRequest powergrid) {
            powergrid.setReportingYear(intValue);
        } else {
            throw unknownColumn(key);
        }
    }

    /**
     * 显式 setter 分支（不用反射）：编译期可查，DTO 字段改名会立刻编译失败。
     */
    private static void assignNumeric(Object request, String key, BigDecimal value) {
        if (request instanceof PowerGenerationCalculationRequest powgen) {
            switch (key) {
                case "rawCoalFc" -> powgen.setRawCoalFc(value);
                case "rawCoalNcv" -> powgen.setRawCoalNcv(value);
                case "rawCoalCc" -> powgen.setRawCoalCc(value);
                case "rawCoalOf" -> powgen.setRawCoalOf(value);
                case "cleanedCoalFc" -> powgen.setCleanedCoalFc(value);
                case "cleanedCoalNcv" -> powgen.setCleanedCoalNcv(value);
                case "cleanedCoalCc" -> powgen.setCleanedCoalCc(value);
                case "cleanedCoalOf" -> powgen.setCleanedCoalOf(value);
                case "otherWashedCoalFc" -> powgen.setOtherWashedCoalFc(value);
                case "otherWashedCoalNcv" -> powgen.setOtherWashedCoalNcv(value);
                case "otherWashedCoalCc" -> powgen.setOtherWashedCoalCc(value);
                case "otherWashedCoalOf" -> powgen.setOtherWashedCoalOf(value);
                case "briquetteFc" -> powgen.setBriquetteFc(value);
                case "briquetteNcv" -> powgen.setBriquetteNcv(value);
                case "briquetteCc" -> powgen.setBriquetteCc(value);
                case "briquetteOf" -> powgen.setBriquetteOf(value);
                case "otherCoalFc" -> powgen.setOtherCoalFc(value);
                case "otherCoalNcv" -> powgen.setOtherCoalNcv(value);
                case "otherCoalCc" -> powgen.setOtherCoalCc(value);
                case "otherCoalOf" -> powgen.setOtherCoalOf(value);
                case "carbonateConsumed" -> powgen.setCarbonateConsumed(value);
                case "desulfEmissionFactor" -> powgen.setDesulfEmissionFactor(value);
                case "desulfConversionRate" -> powgen.setDesulfConversionRate(value);
                case "purchasedElectricity" -> powgen.setPurchasedElectricity(value);
                case "electricityEmissionFactor" -> powgen.setElectricityEmissionFactor(value);
                default -> throw unknownColumn(key);
            }
        } else if (request instanceof PowerGridCalculationRequest powergrid) {
            switch (key) {
                case "gridEmissionFactor" -> powergrid.setGridEmissionFactor(value);
                case "generationVolume" -> powergrid.setGenerationVolume(value);
                case "importedElectricity" -> powergrid.setImportedElectricity(value);
                case "exportedElectricity" -> powergrid.setExportedElectricity(value);
                // soldElectricity 在 DTO 上没有任何校验注解（T-09-11 / Trap 11），
                // 其 >= 0 的唯一防线是 registry 的 min = 0 走上面的通用 belowMin 分支。
                case "soldElectricity" -> powergrid.setSoldElectricity(value);
                case "recCapacity" -> powergrid.setRecCapacity(value);
                case "recRecovery" -> powergrid.setRecRecovery(value);
                case "repCapacity" -> powergrid.setRepCapacity(value);
                case "repRecovery" -> powergrid.setRepRecovery(value);
                default -> throw unknownColumn(key);
            }
        } else {
            throw unknownColumn(key);
        }
    }

    private static CarbonException unknownColumn(String key) {
        return CarbonException.dataFormatError(
                "模板列 " + key + " 没有对应的解析分支，请使用系统导出的原始模板。");
    }
}