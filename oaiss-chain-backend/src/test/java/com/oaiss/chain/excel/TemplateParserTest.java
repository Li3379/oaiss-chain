package com.oaiss.chain.excel;

import com.oaiss.chain.dto.ImportErrorItem;
import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.service.UnitConversionService;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TemplateParser 切片基底：Task 1 先闭合「合法行、单格错误地址、表头乱序」三条端到端路径，
 * Task 2 在同一个文件上扩充电网、跨字段、量级与 51 行上限的完整矩阵。
 */
class TemplateParserTest {

    private static final UnitConversionService CONVERSION = new UnitConversionService();

    // ==================== Task 1：端到端切片 ====================

    @Test
    @DisplayName("合法发电单行 → valid 且各字段读回原值")
    void parse_validPowgenRow_returnsDtoWithoutErrors() {
        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25,
                List.of(validPowgenRow())));

        assertTrue(result.valid(), "合法行不应产生错误，实际: " + result.errors());
        assertEquals(0, result.totalErrors());
        assertTrue(result.errors().isEmpty());
        assertEquals(1, result.rowCount());

        PowerGenerationCalculationRequest request = assertInstanceOf(
                PowerGenerationCalculationRequest.class, result.request());
        assertEquals(0, new BigDecimal("10000").compareTo(request.getRawCoalFc()));
        assertEquals(0, new BigDecimal("20908").compareTo(request.getRawCoalNcv()));
        assertEquals(0, new BigDecimal("27.84").compareTo(request.getRawCoalCc()));
        assertEquals(0, new BigDecimal("0.98").compareTo(request.getRawCoalOf()));
        assertEquals(2024, request.getReportingYear());
        assertEquals("测试发电企业", request.getEnterpriseName());
        assertEquals("45000", result.extraValues().get("outputQuantity"));
    }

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
    @DisplayName("表头两列对调 → 两列仍按列名读回各自原值（按表头映射取值，而非按位置）")
    void parse_swappedColumns_readsValuesByHeaderMapping() {
        List<String> headers = new ArrayList<>(TemplateFieldRegistry.keysInOrder(TemplateType.POWGEN_25));
        Collections.swap(headers, 0, 1);

        TemplateParseResult result = parsePowgen(workbookWithHeaders(headers,
                List.of(validPowgenRow())));

        assertTrue(result.valid(), "表头乱序不应影响解析，实际: " + result.errors());
        PowerGenerationCalculationRequest request = assertInstanceOf(
                PowerGenerationCalculationRequest.class, result.request());
        assertEquals(0, new BigDecimal("10000").compareTo(request.getRawCoalFc()),
                "rawCoalFc 必须仍取原煤消耗量列的值");
        assertEquals(0, new BigDecimal("20908").compareTo(request.getRawCoalNcv()),
                "rawCoalNcv 必须仍取原煤低位发热量列的值");
    }

    @Test
    @DisplayName("NCV 把 GJ/t 当 kJ/kg 填（20.908）→ 1 条 import.magnitudeOutOfRange，且不赋值")
    void parse_ncvFilledAsGjPerT_reportsMagnitudeOutOfRange() {
        Map<String, String> data = validPowgenRow();
        data.put("rawCoalNcv", "20.908");

        TemplateParseResult result = parsePowgen(workbook(TemplateType.POWGEN_25, List.of(data)));

        assertEquals(1, result.errors().size(), "只应有一条量级错误，实际: " + result.errors());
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

    // ==================== helpers ====================

    static TemplateParseResult parsePowgen(byte[] bytes) {
        return TemplateParser.parse(bytes, TemplateType.POWGEN_25, CONVERSION);
    }

    static Map<String, String> validPowgenRow() {
        return row(
                "rawCoalFc", "10000", "rawCoalNcv", "20908", "rawCoalCc", "27.84", "rawCoalOf", "0.98",
                "cleanedCoalFc", "500", "cleanedCoalNcv", "26344", "cleanedCoalCc", "26.1", "cleanedCoalOf", "0.98",
                "otherWashedCoalFc", "300", "otherWashedCoalNcv", "15000", "otherWashedCoalCc", "20", "otherWashedCoalOf", "0.97",
                "briquetteFc", "200", "briquetteNcv", "20000", "briquetteCc", "28", "briquetteOf", "0.96",
                "otherCoalFc", "100", "otherCoalNcv", "18000", "otherCoalCc", "25", "otherCoalOf", "0.95",
                "carbonateConsumed", "120", "desulfEmissionFactor", "0.44", "desulfConversionRate", "0.95",
                "purchasedElectricity", "5000", "electricityEmissionFactor", "0.5810",
                "reportingYear", "2024", "enterpriseName", "测试发电企业", "outputQuantity", "45000");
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
}