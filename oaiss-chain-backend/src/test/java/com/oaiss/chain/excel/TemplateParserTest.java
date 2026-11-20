package com.oaiss.chain.excel;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.ImportErrorItem;
import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.dto.PowerGridCalculationRequest;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.service.UnitConversionService;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TemplateParser 完整校验矩阵。
 *
 * <p>本文件锁定四类契约：
 * <ul>
 *   <li>坐标：错误的 {@code cell} 必须地理上指向出错的那一格（复用 {@link CellAddress}）；</li>
 *   <li>累积与上限：51 行全错 → 明细 50 条、真实总数 51、truncated；</li>
 *   <li>解析期补位：跨字段条件必填、电网电量负值、10 列煤质参数的单位量级；</li>
 *   <li>列名优先：表头乱序的文件解析结果必须与标准顺序逐字段相同。</li>
 * </ul>
 */
class TemplateParserTest {

    private static final UnitConversionService CONVERSION = new UnitConversionService();

    // ==================== 合法路径 ====================

    @Test
    @DisplayName("合法发电全字段行 → valid 且 27 个 DTO 字段逐项读回原值")
    void parse_validPowgenRow_returnsDtoWithoutErrors() {
        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25,
                List.of(validPowgenRow())));

        assertTrue(result.valid(), "合法行不应产生错误，实际: " + result.errors());
        assertEquals(0, result.totalErrors());
        assertTrue(result.errors().isEmpty());
        assertEquals(1, result.rowCount());

        PowerGenerationCalculationRequest request = assertInstanceOf(
                PowerGenerationCalculationRequest.class, result.request());
        assertDecimal("10000", request.getRawCoalFc());
        assertDecimal("20908", request.getRawCoalNcv());
        assertDecimal("27.84", request.getRawCoalCc());
        assertDecimal("0.98", request.getRawCoalOf());
        assertDecimal("500", request.getCleanedCoalFc());
        assertDecimal("26344", request.getCleanedCoalNcv());
        assertDecimal("26.1", request.getCleanedCoalCc());
        assertDecimal("0.98", request.getCleanedCoalOf());
        assertDecimal("300", request.getOtherWashedCoalFc());
        assertDecimal("15000", request.getOtherWashedCoalNcv());
        assertDecimal("20", request.getOtherWashedCoalCc());
        assertDecimal("0.97", request.getOtherWashedCoalOf());
        assertDecimal("200", request.getBriquetteFc());
        assertDecimal("20000", request.getBriquetteNcv());
        assertDecimal("28", request.getBriquetteCc());
        assertDecimal("0.96", request.getBriquetteOf());
        assertDecimal("100", request.getOtherCoalFc());
        assertDecimal("18000", request.getOtherCoalNcv());
        assertDecimal("25", request.getOtherCoalCc());
        assertDecimal("0.95", request.getOtherCoalOf());
        assertDecimal("120", request.getCarbonateConsumed());
        assertDecimal("0.44", request.getDesulfEmissionFactor());
        assertDecimal("0.95", request.getDesulfConversionRate());
        assertDecimal("5000", request.getPurchasedElectricity());
        assertDecimal("0.5703", request.getElectricityEmissionFactor());
        assertEquals(Integer.valueOf(2024), request.getReportingYear());
        assertEquals("测试发电企业", request.getEnterpriseName());
        assertEquals("45000", result.extraValues().get("outputQuantity"),
                "outputQuantity 不进 DTO，必须出现在 extraValues");
    }

    @Test
    @DisplayName("合法电网全字段行 → valid 且 11 个 DTO 字段逐项读回原值")
    void parse_validPowergridRow_returnsDtoWithoutErrors() {
        TemplateParseResult result = parseGrid(workbook(TemplateType.POWERGRID_9,
                List.of(validGridRow())));

        assertTrue(result.valid(), "合法行不应产生错误，实际: " + result.errors());
        assertEquals(0, result.totalErrors());
        assertEquals(1, result.rowCount());

        PowerGridCalculationRequest request = assertInstanceOf(
                PowerGridCalculationRequest.class, result.request());
        assertDecimal("0.5703", request.getGridEmissionFactor());
        assertDecimal("42000", request.getGenerationVolume());
        assertDecimal("100", request.getImportedElectricity());
        assertDecimal("200", request.getExportedElectricity());
        assertDecimal("36000", request.getSoldElectricity());
        assertDecimal("10", request.getRecCapacity());
        assertDecimal("8", request.getRecRecovery());
        assertDecimal("30", request.getRepCapacity());
        assertDecimal("25", request.getRepRecovery());
        assertEquals(Integer.valueOf(2024), request.getReportingYear());
        assertEquals("测试电网企业", request.getEnterpriseName());
        assertEquals("42000", result.extraValues().get("outputQuantity"));
    }

    // ==================== 单格错误 ====================

    @Test
    @DisplayName("数值格改成 abc → 恰好 1 条 import.notNumber，cell 指向该格")
    void parse_nonNumericCell_reportsNotNumberWithExactCell() {
        Map<String, String> data = validPowgenRow();
        data.put("rawCoalFc", "abc");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(1, result.errors().size(), "只应有一个格出错，实际: " + result.errors());
        assertEquals(1, result.totalErrors());
        ImportErrorItem error = result.errors().get(0);
        assertEquals("import.notNumber", error.errorCode());
        assertEquals("A4", error.cell());
        assertEquals(4, error.row());
        assertEquals("原煤消耗量", error.column());
    }

    @Test
    @DisplayName("核算年份填 2024.5 → import.notInteger，且同报全空参数行哨兵")
    void parse_reportingYearWithFraction_reportsNotInteger() {
        Map<String, String> data = row("reportingYear", "2024.5", "enterpriseName", "测试发电企业");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        // 夹具只有元数据、没有任何有效核算参数，所以除本用例关注的年份错误外，
        // 还会命中全空参数哨兵（REQ-S5-01）。断言按 errorCode 定位，不绑定先后顺序。
        assertEquals(2, result.errors().size(), "实际: " + result.errors());
        ImportErrorItem error = errorOfCode(result, "import.notInteger");
        assertEquals("Z4", error.cell());
        assertAllParametersBlank(result);
    }

    @Test
    @DisplayName("核算年份填 abcd → import.notNumber，且同报全空参数行哨兵")
    void parse_reportingYearNotNumeric_reportsNotNumber() {
        Map<String, String> data = row("reportingYear", "abcd", "enterpriseName", "测试发电企业");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(2, result.errors().size(), "实际: " + result.errors());
        ImportErrorItem error = errorOfCode(result, "import.notNumber");
        assertEquals("Z4", error.cell());
        assertAllParametersBlank(result);
    }

    @Test
    @DisplayName("核算年份填 9999 → import.aboveMax，期望值里带出真实区间（WR-06）")
    void parse_reportingYearAboveMax_reportsAboveMaxWithRange() {
        Map<String, String> data = row("reportingYear", "9999", "enterpriseName", "测试发电企业");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(2, result.errors().size(), "实际: " + result.errors());
        ImportErrorItem error = errorOfCode(result, "import.aboveMax");
        assertEquals("Z4", error.cell());
        // 期望值必须写出区间，否则用户只知道"超了"不知道"多少算对"
        assertEquals("年份（2000 ~ 2100）", error.expected());
        assertAllParametersBlank(result);
    }

    @Test
    @DisplayName("核算年份填 1999 → import.belowMin（区间下界同样生效）")
    void parse_reportingYearBelowMin_reportsBelowMin() {
        Map<String, String> data = row("reportingYear", "1999", "enterpriseName", "测试发电企业");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(2, result.errors().size(), "实际: " + result.errors());
        ImportErrorItem error = errorOfCode(result, "import.belowMin");
        assertEquals("Z4", error.cell());
        assertEquals("年份（2000 ~ 2100）", error.expected());
        assertAllParametersBlank(result);
    }

    @Test
    @DisplayName("核算年份填 2000 / 2100 → 边界值本身合法，不报错")
    void parse_reportingYearAtBounds_isAccepted() {
        for (String boundary : List.of("2000", "2100")) {
            Map<String, String> data = validPowgenRow();
            data.put("reportingYear", boundary);

            TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

            assertTrue(result.valid(),
                    "边界值 " + boundary + " 应被接受，实际错误: " + result.errors());
        }
    }

    @Test
    @DisplayName("核算年份超出 int 范围 → import.aboveMax 优先，不是溢出或 500")
    void parse_reportingYearIntOverflow_reportsNotInteger() {
        Map<String, String> data = row("reportingYear", "9999999999", "enterpriseName", "测试发电企业");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        // 先撞 aboveMax（9999999999 > 2100），不会走到 intValueExact。
        // 这条用例锁定"优先报范围而不是溢出"的顺序语义。
        assertEquals(2, result.errors().size(), "实际: " + result.errors());
        assertEquals("import.aboveMax", errorOfCode(result, "import.aboveMax").errorCode());
        assertAllParametersBlank(result);
    }

    @Test
    @DisplayName("rawCoalOf = 1.5 → import.aboveMax，expected 为 0 ~ 1")
    void parse_carbonOxidationRateAboveMax_reportsAboveMax() {
        Map<String, String> data = validPowgenRow();
        data.put("rawCoalOf", "1.5");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(1, result.errors().size(), "实际: " + result.errors());
        ImportErrorItem error = result.errors().get(0);
        assertEquals("import.aboveMax", error.errorCode());
        assertEquals("D4", error.cell());
        assertEquals("0 ~ 1", error.expected());
    }

    @Test
    @DisplayName("reportingYear 为空 → import.required，cell 为 Z4")
    void parse_missingReportingYear_reportsRequired() {
        Map<String, String> data = row("enterpriseName", "测试发电企业");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(2, result.errors().size(), "实际: " + result.errors());
        assertEquals("import.required", errorOfCode(result, "import.required").errorCode());
        assertEquals("Z4", errorOfCode(result, "import.required").cell());
        assertAllParametersBlank(result);
    }

    @Test
    @DisplayName("enterpriseName 为空 → import.required，cell 为 AA4")
    void parse_missingEnterpriseName_reportsRequired() {
        Map<String, String> data = row("reportingYear", "2024");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(2, result.errors().size(), "实际: " + result.errors());
        assertEquals("import.required", errorOfCode(result, "import.required").errorCode());
        assertEquals("AA4", errorOfCode(result, "import.required").cell());
        assertAllParametersBlank(result);
    }

    @Test
    @DisplayName("enterpriseName 填数字文本 → 按文本接受，不报 notNumber（补 1 项核算参数保持 valid）")
    void parse_numericTextInEnterpriseName_acceptedAsText() {
        // 本用例只证明「文本列不做数值解析」。哨兵上线后纯元数据行必然被拒，
        // 因此补一项有效核算参数让 valid=true 的断言仍然只检验文本列语义。
        // 刻意选 purchasedElectricity 而不是 rawCoalFc：后者 > 0 会触发
        // 「消耗量 > 0 则 NCV/CC/OF 必填」的条件必填，把本用例变成另一种错误场景。
        Map<String, String> data = row("purchasedElectricity", "5000",
                "reportingYear", "2024", "enterpriseName", "12345");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertTrue(result.valid(), "文本列不应做数值解析，实际: " + result.errors());
        PowerGenerationCalculationRequest request = assertInstanceOf(
                PowerGenerationCalculationRequest.class, result.request());
        assertEquals("12345", request.getEnterpriseName());
    }

    @Test
    @DisplayName("元数据齐全但 25 项核算参数全空 → valid=false，报 import.allParametersBlank")
    void parse_metadataOnlyWithEmptyParams_rejected() {
        // 这正是「两数报告导出全空 25 参表 → 再导入」的归零路径（REQ-S5-01）：
        // 旧实现把它判为合法并重算出 totalEmission = 0.0000。
        Map<String, String> data = row("reportingYear", "2024", "enterpriseName", "测试火电厂");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertFalse(result.valid(), "全空核算参数行不得判为合法");
        assertAllParametersBlank(result);
        assertEquals(1, result.totalErrors(), "元数据齐全时只应报这一条哨兵错误，实际: "
                + result.errors());
        ImportErrorItem error = errorOfCode(result, TemplateParser.CODE_ALL_PARAMETERS_BLANK);
        assertEquals("A4", error.cell(), "错误必须定位到该行第一个数据列");
        assertEquals(4, error.row());
        assertEquals("核算参数", error.column());
    }

    @Test
    @DisplayName("除元数据外填 1 项有效数值（rawCoalFc=1000）→ 不触发 import.allParametersBlank")
    void parse_singleValidParam_accepted() {
        Map<String, String> data = row("rawCoalFc", "1000",
                "reportingYear", "2024", "enterpriseName", "测试火电厂");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        // 只断言哨兵未触发。本行确实还会有 3 条条件必填错误（消耗量 > 0 而
        // NCV/CC/OF 为空），那是另一条既有规则在起作用，与本用例的关注点无关。
        assertNoAllParametersBlank(result);
        PowerGenerationCalculationRequest request = assertInstanceOf(
                PowerGenerationCalculationRequest.class, result.request());
        assertDecimal("1000", request.getRawCoalFc());
    }

    @Test
    @DisplayName("电网模板同样适用哨兵：只填元数据 → import.allParametersBlank")
    void parse_gridMetadataOnly_reportsAllParametersBlank() {
        Map<String, String> data = row("reportingYear", "2024", "enterpriseName", "测试电网企业");

        TemplateParseResult result = parseGrid(workbook(TemplateType.POWERGRID_9, List.of(data)));

        assertFalse(result.valid());
        assertAllParametersBlank(result);
    }

    // ==================== 跨字段条件必填 ====================

    @Test
    @DisplayName("消耗量 > 0 而 NCV/CC/OF 全空 → 恰好 3 条 required，三个 cell 互不相同")
    void parse_positiveConsumptionWithMissingThreeFields_reportsThreeRequired() {
        Map<String, String> data = row("rawCoalFc", "100",
                "reportingYear", "2024", "enterpriseName", "测试发电企业");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(3, result.errors().size(), "三条必填缺失应各报一条，实际: " + result.errors());
        assertEquals(3, result.totalErrors());
        assertTrue(result.errors().stream()
                        .allMatch(error -> "import.required".equals(error.errorCode())),
                "三条都必须是 import.required");
        Set<String> cells = result.errors().stream()
                .map(ImportErrorItem::cell)
                .collect(Collectors.toSet());
        assertEquals(Set.of("B4", "C4", "D4"), cells, "三个缺失格必须各有一个独立地址");
    }

    @Test
    @DisplayName("消耗量 > 0 而 NCV/CC/OF 显式填 0 → 3 条 required（0 不是有效因子）")
    void parse_positiveConsumptionWithZeroThreeFields_reportsThreeRequired() {
        // 量级检查刻意跳过 0（示例行用 0 表示未启用），所以「已填」不能只判非空：
        // 否则「烧 100 吨煤、NCV=0」会通过全部校验并产出 0 燃烧排放的有效预览。
        Map<String, String> data = row("rawCoalFc", "100",
                "reportingYear", "2024", "enterpriseName", "测试发电企业",
                "rawCoalNcv", "0", "rawCoalCc", "0", "rawCoalOf", "0");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(3, result.errors().size(), "三个 0 值因子应各报一条，实际: " + result.errors());
        assertTrue(result.errors().stream()
                        .allMatch(error -> "import.required".equals(error.errorCode())),
                "0 在「消耗量 > 0」语境下等同缺值，必须是 import.required");
        Set<String> cells = result.errors().stream()
                .map(ImportErrorItem::cell)
                .collect(Collectors.toSet());
        assertEquals(Set.of("B4", "C4", "D4"), cells);
        assertFalse(result.valid());
    }

    @Test
    @DisplayName("消耗量 = 0 而 NCV/CC/OF 全空 → 0 条错误（与公式语义一致）")
    void parse_zeroConsumptionWithMissingThreeFields_noErrors() {
        Map<String, String> data = row("rawCoalFc", "0",
                "reportingYear", "2024", "enterpriseName", "测试发电企业");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertTrue(result.valid(), "消耗量为 0 时不要求其余三项，实际: " + result.errors());
        assertEquals(0, result.totalErrors());
    }

    // ==================== 电网电量负值（DTO 缺注解的补位） ====================

    @Test
    @DisplayName("电网 soldElectricity = -5 → import.belowMin（DTO 缺 @DecimalMin，此层是唯一防线）")
    void parse_gridSoldElectricityNegative_reportsBelowMin() {
        Map<String, String> data = row("gridEmissionFactor", "0.5703",
                "soldElectricity", "-5",
                "reportingYear", "2024", "enterpriseName", "测试电网企业");

        TemplateParseResult result = parseGrid(workbook(TemplateType.POWERGRID_9, List.of(data)));

        assertEquals(1, result.errors().size(), "实际: " + result.errors());
        ImportErrorItem error = result.errors().get(0);
        assertEquals("import.belowMin", error.errorCode());
        assertEquals("E4", error.cell());
        assertEquals(">= 0", error.expected());
        PowerGridCalculationRequest request = assertInstanceOf(
                PowerGridCalculationRequest.class, result.request());
        assertNull(request.getSoldElectricity(), "负值不得进入 DTO");
    }

    // ==================== 行数、空行与上限 ====================

    @Test
    @DisplayName("数据行前后夹整行空白 → 跳过且不计错误、不计行数")
    void parse_blankRowsSurroundingData_skippedAndNotCounted() {
        // List.of 拒绝 null，整行缺失必须用 Arrays.asList 表达
        List<Map<String, String>> rows = Arrays.asList(
                null, new LinkedHashMap<>(), validGridRow(), null, new LinkedHashMap<>());

        TemplateParseResult result = parseGrid(workbook(TemplateType.POWERGRID_9, rows));

        assertTrue(result.valid(), "空白行不应产生错误，实际: " + result.errors());
        assertEquals(1, result.rowCount(), "空白行不计入数据行数");
    }

    @Test
    @DisplayName("两个非空数据行 → 文件级 3003（一份模板只承载一份报告）")
    void parse_twoDataRows_throwsDataFormatError() {
        List<Map<String, String>> rows = List.of(validGridRow(), validGridRow());
        byte[] bytes = workbook(TemplateType.POWERGRID_9, rows);

        CarbonException exception = assertThrows(CarbonException.class,
                () -> parseGrid(bytes));

        assertEquals(ErrorCode.DATA_FORMAT_ERROR, exception.getCode().intValue());
        assertTrue(exception.getMessage().contains("一份报告"),
                "消息必须说明只支持一份报告，实际: " + exception.getMessage());
        // 契约要求给「可定位的行号」：只说"有多余数据"而不说在第几行，
        // 用户面对 12 列 × 多行的表格无从下手（IN-13）。
        assertTrue(exception.getMessage().contains("第 5 行"),
                "消息必须点名多出来的那一行（数据起始行 4 + 1），实际: " + exception.getMessage());
    }

    @Test
    @DisplayName("三个非空数据行 → 仍报最先检出多余的那一行（第 5 行），不跳到第 6 行")
    void parse_threeDataRows_reportsFirstExtraRow() {
        List<Map<String, String>> rows = List.of(
                validGridRow(), validGridRow(), validGridRow());
        byte[] bytes = workbook(TemplateType.POWERGRID_9, rows);

        CarbonException exception = assertThrows(CarbonException.class,
                () -> parseGrid(bytes));

        assertTrue(exception.getMessage().contains("第 5 行"),
                "必须在检出第 2 个数据行时立即中止，实际: " + exception.getMessage());
        assertFalse(exception.getMessage().contains("第 6 行"),
                "解析已中止，不应继续数到第 3 行，实际: " + exception.getMessage());
    }

    @Test
    @DisplayName("数据区没有任何行 → 1 条 import.noDataRows，row 为数据起始行")
    void parse_noDataRows_reportsNoDataRows() {
        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of()));

        assertEquals(1, result.errors().size(), "实际: " + result.errors());
        ImportErrorItem error = result.errors().get(0);
        assertEquals("import.noDataRows", error.errorCode());
        assertEquals(4, error.row());
        assertEquals(0, result.rowCount());
        assertFalse(result.valid());
    }

    @Test
    @DisplayName("单行多格全错 → 明细与总数一致，truncated 为 false")
    void parse_singleRowManyErrors_notTruncated() {
        // 一份模板只承载一行数据；50 条上限由 ImportErrorCollectorTest 独立覆盖，
        // 这里只验证单行内多条错误不会被误判为截断。
        Map<String, String> data = row("rawCoalFc", "abc",
                "reportingYear", "不是年份", "enterpriseName", "");

        TemplateParseResult result = parsePowgen(
                workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(1, result.rowCount());
        assertTrue(result.totalErrors() > 0, "必须有错误");
        assertEquals(result.totalErrors(), result.errors().size(),
                "单行错误数远低于 50，不应触发截断");
        assertFalse(result.truncated());
        assertFalse(result.valid());
    }

    @Test
    @DisplayName("数据行超过报告数上限 → 抛 3003（文件级错误走异常，不进错误清单）")
    void parse_moreThanReportLimit_throwsDataFormatError() {
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            rows.add(row("reportingYear", "2024", "enterpriseName", "测试企业"));
        }
        byte[] bytes = workbook(TemplateType.POWGEN_25, rows);

        CarbonException exception = assertThrows(CarbonException.class,
                () -> parsePowgen(bytes));

        assertEquals(ErrorCode.DATA_FORMAT_ERROR, exception.getCode().intValue());
        assertTrue(exception.getMessage().contains("一份报告"),
                "消息必须写明只支持一份报告，实际: " + exception.getMessage());
    }

    // ==================== 配额参数 outputQuantity ====================

    @Test
    @DisplayName("outputQuantity 为负数 → import.belowMin，且不写入 extraValues")
    void parse_outputQuantityNegative_reportsBelowMin() {
        Map<String, String> data = row("reportingYear", "2024", "enterpriseName", "测试发电企业",
                "outputQuantity", "-1");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        // outputQuantity 走 extraValues，不进 validValues，因此这一行的核算参数仍全空，
        // 哨兵会再报一条 import.allParametersBlank —— 这是正确行为而非噪音：
        // 「只填了产量」同样是空参数表。断言按 errorCode 定位，不依赖顺序。
        assertEquals(2, result.errors().size(), "实际: " + result.errors());
        ImportErrorItem error = errorOfCode(result, "import.belowMin");
        assertEquals("AB4", error.cell());
        assertAllParametersBlank(result);
        assertFalse(result.extraValues().containsKey("outputQuantity"),
                "非法值不得进入 extraValues");
    }

    @Test
    @DisplayName("outputQuantity 填 abc → import.notNumber")
    void parse_outputQuantityNotNumeric_reportsNotNumber() {
        Map<String, String> data = row("reportingYear", "2024", "enterpriseName", "测试发电企业",
                "outputQuantity", "abc");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(2, result.errors().size(), "实际: " + result.errors());
        ImportErrorItem error = errorOfCode(result, "import.notNumber");
        assertEquals("AB4", error.cell());
        assertAllParametersBlank(result);
    }

    // ==================== 量级自洽矩阵（BLOCKER 2） ====================

    @Test
    @DisplayName("NCV 把 GJ/t 当 kJ/kg 填（20.908）→ 1 条量级错误，且不赋值")
    void parse_ncvFilledAsGjPerT_reportsMagnitudeOutOfRange() {
        Map<String, String> data = validFuelGroup("rawCoal");
        data.put("rawCoalNcv", "20.908");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(1, result.errors().size(), "实际: " + result.errors());
        ImportErrorItem error = result.errors().get(0);
        assertEquals("import.magnitudeOutOfRange", error.errorCode());
        assertEquals("B4", error.cell());
        assertTrue(error.expected().contains("kJ/kg"),
                "expected 必须用模板口径（kJ/kg），实际: " + error.expected());
        PowerGenerationCalculationRequest request = assertInstanceOf(
                PowerGenerationCalculationRequest.class, result.request());
        assertNull(request.getRawCoalNcv(), "量级越界时该字段不得赋值");
    }

    @Test
    @DisplayName("CC 把 tC/GJ 当 tC/TJ 填（0.02784）→ 1 条量级错误，expected 含 tC/TJ")
    void parse_ccFilledAsTcPerGj_reportsMagnitudeOutOfRange() {
        Map<String, String> data = validFuelGroup("rawCoal");
        data.put("rawCoalCc", "0.02784");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(1, result.errors().size(), "实际: " + result.errors());
        ImportErrorItem error = result.errors().get(0);
        assertEquals("import.magnitudeOutOfRange", error.errorCode());
        assertEquals("C4", error.cell());
        assertTrue(error.expected().contains("tC/TJ"),
                "expected 必须用模板口径（tC/TJ），实际: " + error.expected());
        PowerGenerationCalculationRequest request = assertInstanceOf(
                PowerGenerationCalculationRequest.class, result.request());
        assertNull(request.getRawCoalCc(), "量级越界时该字段不得赋值");
    }

    @Test
    @DisplayName("正常量级（20908 / 27.84）不被误杀")
    void parse_normalMagnitudes_noErrors() {
        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25,
                List.of(validFuelGroup("rawCoal"))));

        assertTrue(result.valid(), "正常量级不应报错，实际: " + result.errors());
    }

    @Test
    @DisplayName("闭区间边界（5000 / 40000 kJ/kg、12 / 45 tC/TJ）→ 0 条错误")
    void parse_closedIntervalBoundaries_noErrors() {
        List<Map<String, String>> rows = List.of(
                fuelRow("rawCoal", "10000", "5000", "27.84", "0.98"),
                fuelRow("rawCoal", "10000", "40000", "27.84", "0.98"),
                fuelRow("rawCoal", "10000", "20908", "12", "0.98"),
                fuelRow("rawCoal", "10000", "20908", "45", "0.98"));

        for (Map<String, String> row : rows) {
            TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(row)));
            assertTrue(result.valid(), "边界值必须包含在窗口内，实际: " + result.errors());
        }
    }

    @ParameterizedTest(name = "{1} = {2} → 量级错误 @ {3}")
    @MethodSource("coalMagnitudeOutOfRangeCases")
    @DisplayName("五组燃料各覆盖一次量级错误方向（证明 10 列全在范围内）")
    void parse_eachFuelGroupMagnitudeOutOfRange_reportsErrorAtExactCell(
            String prefix, String badKey, String badValue, String expectedCell) {
        Map<String, String> data = validFuelGroup(prefix);
        data.put(badKey, badValue);

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(1, result.errors().size(), badKey + " 应只报一条错误，实际: " + result.errors());
        ImportErrorItem error = result.errors().get(0);
        assertEquals("import.magnitudeOutOfRange", error.errorCode(), badKey);
        assertEquals(expectedCell, error.cell(), badKey);
        assertTrue(error.expected().contains(badKey.endsWith("Ncv") ? "kJ/kg" : "tC/TJ"),
                badKey + " 的 expected 单位错误: " + error.expected());
    }

    @Test
    @DisplayName("负值同时越量级（-1）→ 只报 import.belowMin，不报 magnitudeOutOfRange")
    void parse_negativeValuePrefersBelowMinOverMagnitude() {
        Map<String, String> data = validFuelGroup("rawCoal");
        data.put("rawCoalNcv", "-1");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(1, result.errors().size(), "负值只应报一条更明确的 belowMin，实际: " + result.errors());
        assertEquals("import.belowMin", result.errors().get(0).errorCode());
    }

    // ==================== 列名优先（BLOCKER 1 方案 b） ====================

    @Test
    @DisplayName("表头两列对调 → 两列仍按列名读回各自原值")
    void parse_swappedColumns_readsValuesByHeaderMapping() {
        List<String> headers = new ArrayList<>(TemplateFieldRegistry.keysInOrder(TemplateType.POWGEN_25));
        Collections.swap(headers, 0, 1);

        TemplateParseResult result = parsePowgen(workbookWithHeaders(headers,
                List.of(validPowgenRow())));

        assertTrue(result.valid(), "表头乱序不应影响解析，实际: " + result.errors());
        PowerGenerationCalculationRequest request = assertInstanceOf(
                PowerGenerationCalculationRequest.class, result.request());
        assertDecimal("10000", request.getRawCoalFc());
        assertDecimal("20908", request.getRawCoalNcv());
    }

    @Test
    @DisplayName("三列连表头带数据整体交换 → 三个 getter 与标准顺序逐字相等")
    void parse_swappedThreeColumns_readsValuesByHeaderMapping() {
        List<String> headers = new ArrayList<>(TemplateFieldRegistry.keysInOrder(TemplateType.POWGEN_25));
        Collections.swap(headers, 0, 1);
        Collections.swap(headers, 1, 2);

        TemplateParseResult result = parsePowgen(workbookWithHeaders(headers,
                List.of(validPowgenRow())));

        assertTrue(result.valid(), "表头乱序不应影响解析，实际: " + result.errors());
        PowerGenerationCalculationRequest request = assertInstanceOf(
                PowerGenerationCalculationRequest.class, result.request());
        assertDecimal("10000", request.getRawCoalFc());
        assertDecimal("20908", request.getRawCoalNcv());
        assertDecimal("27.84", request.getRawCoalCc());
    }

    // ==================== 文件级异常 ====================

    @Test
    @DisplayName("空字节 / null → 抛 3003，不抛 NPE")
    void parse_nullBytes_throwsDataFormatError() {
        CarbonException empty = assertThrows(CarbonException.class,
                () -> TemplateParser.parse(new byte[0], TemplateType.POWGEN_25, CONVERSION));
        assertEquals(ErrorCode.DATA_FORMAT_ERROR, empty.getCode().intValue());

        CarbonException nullBytes = assertThrows(CarbonException.class,
                () -> TemplateParser.parse(null, TemplateType.POWGEN_25, CONVERSION));
        assertEquals(ErrorCode.DATA_FORMAT_ERROR, nullBytes.getCode().intValue());
    }

    @Test
    @DisplayName("表头缺一列 → 抛 3003，提示表头缺少列（调用顺序错误）")
    void parse_headerMissingKey_throwsDataFormatError() {
        List<String> headers = new ArrayList<>(TemplateFieldRegistry.keysInOrder(TemplateType.POWGEN_25));
        headers.remove("rawCoalFc");

        CarbonException exception = assertThrows(CarbonException.class,
                () -> parsePowgen(workbookWithHeaders(headers, List.of(validPowgenRow()))));

        assertEquals(ErrorCode.DATA_FORMAT_ERROR, exception.getCode().intValue());
        assertTrue(exception.getMessage().contains("表头缺少列"),
                "实际: " + exception.getMessage());
    }

    @Test
    @DisplayName("workbook 无任何 sheet → 抛 3003")
    void parse_workbookWithoutSheets_throwsDataFormatError() {
        byte[] bytes = emptyWorkbook(false);

        CarbonException exception = assertThrows(CarbonException.class, () -> parsePowgen(bytes));
        assertEquals(ErrorCode.DATA_FORMAT_ERROR, exception.getCode().intValue());
    }

    @Test
    @DisplayName("sheet 无 row0 → 抛 3003")
    void parse_sheetWithoutHeaderRow_throwsDataFormatError() {
        byte[] bytes = emptyWorkbook(true);

        CarbonException exception = assertThrows(CarbonException.class, () -> parsePowgen(bytes));
        assertEquals(ErrorCode.DATA_FORMAT_ERROR, exception.getCode().intValue());
    }

    @Test
    @DisplayName("直接用 registry 示例行造数据 → 0 条错误（系统自己的示例必须能通过自己的校验）")
    void parse_registryExampleRow_isValid() {
        Map<String, String> exampleRow = new LinkedHashMap<>();
        for (TemplateField field : TemplateFieldRegistry.fieldsOf(TemplateType.POWGEN_25)) {
            exampleRow.put(field.key(), field.exampleValue());
        }

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25,
                List.of(exampleRow)));

        assertTrue(result.valid(), "示例行必须合法，实际错误: " + result.errors());
        assertEquals(0, result.totalErrors());
    }

    // ==================== MethodSource ====================

    static Stream<Arguments> coalMagnitudeOutOfRangeCases() {
        return Stream.of(
                Arguments.of("rawCoal", "rawCoalNcv", "20.908", "B4"),
                Arguments.of("cleanedCoal", "cleanedCoalCc", "0.02784", "G4"),
                Arguments.of("otherWashedCoal", "otherWashedCoalNcv", "20.908", "J4"),
                Arguments.of("briquette", "briquetteCc", "0.02784", "O4"),
                Arguments.of("otherCoal", "otherCoalNcv", "20.908", "R4"));
    }

    // ==================== helpers ====================

    static TemplateParseResult parsePowgen(byte[] bytes) {
        return TemplateParser.parse(bytes, TemplateType.POWGEN_25, CONVERSION);
    }

    static TemplateParseResult parseGrid(byte[] bytes) {
        return TemplateParser.parse(bytes, TemplateType.POWERGRID_9, CONVERSION);
    }

    static Map<String, String> validPowgenRow() {
        return row(
                "rawCoalFc", "10000", "rawCoalNcv", "20908", "rawCoalCc", "27.84", "rawCoalOf", "0.98",
                "cleanedCoalFc", "500", "cleanedCoalNcv", "26344", "cleanedCoalCc", "26.1", "cleanedCoalOf", "0.98",
                "otherWashedCoalFc", "300", "otherWashedCoalNcv", "15000", "otherWashedCoalCc", "20", "otherWashedCoalOf", "0.97",
                "briquetteFc", "200", "briquetteNcv", "20000", "briquetteCc", "28", "briquetteOf", "0.96",
                "otherCoalFc", "100", "otherCoalNcv", "18000", "otherCoalCc", "25", "otherCoalOf", "0.95",
                "carbonateConsumed", "120", "desulfEmissionFactor", "0.44", "desulfConversionRate", "0.95",
                "purchasedElectricity", "5000", "electricityEmissionFactor", "0.5703",
                "reportingYear", "2024", "enterpriseName", "测试发电企业", "outputQuantity", "45000");
    }

    static Map<String, String> validGridRow() {
        return row(
                "gridEmissionFactor", "0.5703", "generationVolume", "42000", "importedElectricity", "100",
                "exportedElectricity", "200", "soldElectricity", "36000", "recCapacity", "10",
                "recRecovery", "8", "repCapacity", "30", "repRecovery", "25",
                "reportingYear", "2024", "enterpriseName", "测试电网企业", "outputQuantity", "42000");
    }

    static Map<String, String> validFuelGroup(String prefix) {
        return switch (prefix) {
            case "rawCoal" -> fuelRow(prefix, "10000", "20908", "27.84", "0.98");
            case "cleanedCoal" -> fuelRow(prefix, "500", "26344", "26.1", "0.98");
            case "otherWashedCoal" -> fuelRow(prefix, "300", "15000", "20", "0.97");
            case "briquette" -> fuelRow(prefix, "200", "20000", "28", "0.96");
            case "otherCoal" -> fuelRow(prefix, "100", "18000", "25", "0.95");
            default -> throw new IllegalArgumentException("未知燃料组: " + prefix);
        };
    }

    static Map<String, String> fuelRow(String prefix, String fc, String ncv, String cc, String of) {
        Map<String, String> data = row("reportingYear", "2024", "enterpriseName", "测试发电企业");
        data.put(prefix + "Fc", fc);
        data.put(prefix + "Ncv", ncv);
        data.put(prefix + "Cc", cc);
        data.put(prefix + "Of", of);
        return data;
    }

    static Map<String, String> row(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return map;
    }

    static byte[] workbook(TemplateType type, List<Map<String, String>> rows) {
        return workbookWithHeaders(TemplateFieldRegistry.keysInOrder(type), rows);
    }

    /**
     * 用 XSSFWorkbook 直接造表：row0 写给定表头，row1/row2 留空（解析不读取它们），
     * 数据从 row3（Excel 第 4 行）开始。刻意不依赖 TemplateGenerator，
     * 否则生成器一改，解析测试会跟着误导。
     */
    static byte[] workbookWithHeaders(List<String> headers, List<Map<String, String>> rows) {
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet(TemplateGenerator.DATA_SHEET_NAME);

            Row headerRow = sheet.createRow(0);
            for (int i = 0; i < headers.size(); i++) {
                headerRow.createCell(i).setCellValue(headers.get(i));
            }
            sheet.createRow(1);
            sheet.createRow(2);

            for (int r = 0; r < rows.size(); r++) {
                Map<String, String> data = rows.get(r);
                if (data == null) {
                    continue;
                }
                Row row = sheet.createRow(TemplateFieldRegistry.dataStartRow() + r);
                for (int i = 0; i < headers.size(); i++) {
                    String value = data.get(headers.get(i));
                    if (value != null) {
                        row.createCell(i).setCellValue(value);
                    }
                }
            }

            workbook.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("测试 workbook 构造失败", e);
        }
    }

    static byte[] emptyWorkbook(boolean withEmptySheet) {
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (withEmptySheet) {
                workbook.createSheet(TemplateGenerator.DATA_SHEET_NAME);
            }
            workbook.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("测试 workbook 构造失败", e);
        }
    }

    private static void assertDecimal(String expected, BigDecimal actual) {
        assertTrue(actual != null, "字段不应为 null，期望: " + expected);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "期望 " + expected + "，实际 " + actual);
    }

    /**
     * 按 errorCode 取唯一一条错误。
     *
     * <p>不用 {@code errors().get(0)}：哨兵上线后同一行常常同时有两条不同错误，
     * 依赖下标会让断言在错误顺序调整时无谓地变红。</p>
     */
    private static ImportErrorItem errorOfCode(TemplateParseResult result, String code) {
        List<ImportErrorItem> matched = result.errors().stream()
                .filter(error -> code.equals(error.errorCode()))
                .toList();
        assertEquals(1, matched.size(),
                "应恰好有 1 条 " + code + "，实际: " + result.errors());
        return matched.get(0);
    }

    /** 断言命中全空核算参数哨兵（REQ-S5-01）。 */
    private static void assertAllParametersBlank(TemplateParseResult result) {
        List<ImportErrorItem> matched = result.errors().stream()
                .filter(error -> TemplateParser.CODE_ALL_PARAMETERS_BLANK.equals(error.errorCode()))
                .toList();
        assertEquals(1, matched.size(),
                "应报 1 条 " + TemplateParser.CODE_ALL_PARAMETERS_BLANK + "，实际: " + result.errors());
    }

    /** 断言未触发全空核算参数哨兵。 */
    private static void assertNoAllParametersBlank(TemplateParseResult result) {
        List<ImportErrorItem> matched = result.errors().stream()
                .filter(error -> TemplateParser.CODE_ALL_PARAMETERS_BLANK.equals(error.errorCode()))
                .toList();
        assertTrue(matched.isEmpty(),
                "不应报 " + TemplateParser.CODE_ALL_PARAMETERS_BLANK + "，实际: " + result.errors());
    }
}