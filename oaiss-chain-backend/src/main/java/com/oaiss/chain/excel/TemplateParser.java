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

    /** 量级检查的模板口径与内部口径换算倍率（GJ/t ×1000 = kJ/kg；tC/GJ ×1000 = tC/TJ）。 */
    private static final BigDecimal MAGNITUDE_DISPLAY_FACTOR = new BigDecimal("1000");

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
            try {
                assignInteger(request, field.key(), value);
            } catch (ArithmeticException e) {
                collector.add(excelRow, field.cnName(), cell, CODE_NOT_INTEGER, "整数（如 2024）");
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
        // 0 在本模板里是「未填/无该项」的语义：registry 的示例行把未启用的燃料列写成 0，
        // 对 0 做量级判定会把系统自己的模板示例判成非法。量级检查只对非零值生效，
        // 它要拦的是「把另一种单位当成本单位填」造成的 1000× 偏差，而不是缺省值。
        if (window != null && value.signum() != 0) {
            BigDecimal internalValue = convertToInternal(field.key(), value, unitConversionService);
            if (internalValue.compareTo(window.min()) < 0
                    || internalValue.compareTo(window.max()) > 0) {
                collector.add(excelRow, field.cnName(), cell, CODE_MAGNITUDE_OUT_OF_RANGE,
                        magnitudeRangeText(field.key(), window));
                return;
            }
        }

        if ("outputQuantity".equals(field.key())) {
            // 配额发放依据：不在任何 DTO 内，单独进 extraValues（09-04 写进预览体 suggestedMeta）
            extraValues.put(field.key(), raw);
            return;
        }
        validValues.put(field.key(), value);
        assignNumeric(request, field.key(), value);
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

    /**
     * 把内部口径窗口渲染成模板口径的人读区间，如 {@code 5000 ~ 40000 kJ/kg}。
     */
    private static String magnitudeRangeText(String key,
                                             TemplateFieldRegistry.MagnitudeWindow window) {
        boolean ncv = key.endsWith("Ncv");
        String unit = ncv ? "kJ/kg" : "tC/TJ";
        return plain(window.min().multiply(MAGNITUDE_DISPLAY_FACTOR))
                + " ~ " + plain(window.max().multiply(MAGNITUDE_DISPLAY_FACTOR))
                + " " + unit;
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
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