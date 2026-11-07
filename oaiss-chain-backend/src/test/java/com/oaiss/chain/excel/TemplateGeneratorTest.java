package com.oaiss.chain.excel;

import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.dto.PowerGridCalculationRequest;
import com.oaiss.chain.service.UnitConversionService;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模板生成测试：双 sheet、三行表头、Sheet2 与 Sheet1 同源、生成→识别闭环。
 */
class TemplateGeneratorTest {

    /**
     * Sheet2 六列表头。前五项是 09 阶段约定，第六项「数据来源」由 15-02 追加在末尾。
     */
    private static final List<String> DOC_HEADERS =
            List.of("字段名", "中文名", "单位", "国标取值范围", "是否必填", "数据来源");

    @Test
    @DisplayName("每个模板恰好两个 sheet，顺序为「数据录入」在前、「字段说明」在后")
    void workbooks_haveTwoSheetsInOrder() throws IOException {
        for (TemplateType type : TemplateType.values()) {
            try (XSSFWorkbook workbook = open(type)) {
                assertEquals(2, workbook.getNumberOfSheets(), type + " 的 sheet 数");
                assertEquals(TemplateGenerator.DATA_SHEET_NAME, workbook.getSheetName(0));
                assertEquals(TemplateGenerator.DOC_SHEET_NAME, workbook.getSheetName(1));
            }
        }
    }

    @Test
    @DisplayName("Sheet1 三行表头逐字等于 registry 的 key / headerLabel / exampleValue")
    void dataSheetHeaderRows_matchRegistry() throws IOException {
        for (TemplateType type : TemplateType.values()) {
            List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(type);
            try (XSSFWorkbook workbook = open(type)) {
                Sheet sheet = workbook.getSheetAt(0);
                Row keyRow = sheet.getRow(0);
                Row labelRow = sheet.getRow(1);
                Row exampleRow = sheet.getRow(2);
                assertNotNull(keyRow);
                assertNotNull(labelRow);
                assertNotNull(exampleRow);

                DataFormatter formatter = new DataFormatter();
                for (int i = 0; i < fields.size(); i++) {
                    TemplateField field = fields.get(i);
                    assertEquals(field.key(), formatter.formatCellValue(keyRow.getCell(i)),
                            type + " 第 " + i + " 列 key");
                    assertEquals(field.headerLabel(), formatter.formatCellValue(labelRow.getCell(i)),
                            type + " 第 " + i + " 列中文表头");
                    assertEquals(field.exampleValue(), formatter.formatCellValue(exampleRow.getCell(i)),
                            type + " 第 " + i + " 列示例值");
                }
            }
        }
    }

    @Test
    @DisplayName("数据区（POI index 3）为空：只给表头 + 一行示例，不预填数据行")
    void dataRegion_isEmpty() throws IOException {
        for (TemplateType type : TemplateType.values()) {
            try (XSSFWorkbook workbook = open(type)) {
                Sheet sheet = workbook.getSheetAt(0);
                assertNull(sheet.getRow(TemplateFieldRegistry.dataStartRow()),
                        type + " 不应预填第 4 行数据");
            }
        }
    }

    @Test
    @DisplayName("Sheet1 列数：发电 28 / 电网 12")
    void dataSheetColumnCounts() throws IOException {
        assertEquals(28, lastCellNum(TemplateType.POWGEN_25));
        assertEquals(12, lastCellNum(TemplateType.POWERGRID_9));
    }

    @Test
    @DisplayName("Sheet2 行数 == 列数 + 1，六个表头逐字匹配")
    void documentationSheet_hasHeaderPlusOneRowPerField() throws IOException {
        for (TemplateType type : TemplateType.values()) {
            int columns = TemplateFieldRegistry.fieldsOf(type).size();
            try (XSSFWorkbook workbook = open(type)) {
                Sheet sheet = workbook.getSheetAt(1);
                assertEquals(columns + 1, sheet.getLastRowNum() + 1,
                        type + " 的说明行数必须是表头 1 行 + 字段行");
                DataFormatter formatter = new DataFormatter();
                Row header = sheet.getRow(0);
                assertEquals(DOC_HEADERS.size(), header.getLastCellNum(),
                        type + " 说明表头必须恰好 " + DOC_HEADERS.size() + " 列");
                for (int i = 0; i < DOC_HEADERS.size(); i++) {
                    assertEquals(DOC_HEADERS.get(i), formatter.formatCellValue(header.getCell(i)),
                            type + " 说明表头第 " + i + " 列");
                }
            }
        }
    }

    @Test
    @DisplayName("Sheet2 第 6 列「数据来源」每行非空，且与 TemplateSourceHints 同源")
    void documentationSourceColumn_isFilledForEveryField() throws IOException {
        for (TemplateType type : TemplateType.values()) {
            List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(type);
            try (XSSFWorkbook workbook = open(type)) {
                Sheet sheet = workbook.getSheetAt(1);
                DataFormatter formatter = new DataFormatter();
                for (int i = 0; i < fields.size(); i++) {
                    TemplateField field = fields.get(i);
                    Row row = sheet.getRow(i + 1);
                    assertNotNull(row, type + " 缺少第 " + (i + 1) + " 行说明");
                    String source = formatter.formatCellValue(row.getCell(5));
                    assertEquals(TemplateSourceHints.of(field.key()), source,
                            type + " 字段 " + field.key() + " 的来源列与提示表不一致");
                    assertFalse(source.isBlank(),
                            type + " 字段 " + field.key() + " 的来源列不得为空");
                    assertNotEquals("—", source,
                            type + " 字段 " + field.key() + " 的来源列落到了未知 key 占位");
                }
            }
        }
    }

    @Test
    @DisplayName("Sheet2 原五列零位移：列 0-4 逐字段等于 key/cnName/unit/rangeText/required")
    void documentationFirstFiveColumns_didNotShift() throws IOException {
        for (TemplateType type : TemplateType.values()) {
            List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(type);
            try (XSSFWorkbook workbook = open(type)) {
                Sheet sheet = workbook.getSheetAt(1);
                DataFormatter formatter = new DataFormatter();
                for (int i = 0; i < fields.size(); i++) {
                    TemplateField field = fields.get(i);
                    Row row = sheet.getRow(i + 1);
                    assertNotNull(row, type + " 缺少第 " + (i + 1) + " 行说明");
                    assertEquals(field.key(), formatter.formatCellValue(row.getCell(0)),
                            type + " 第 " + (i + 1) + " 行列 0 位移");
                    assertEquals(field.cnName(), formatter.formatCellValue(row.getCell(1)),
                            type + " 第 " + (i + 1) + " 行列 1 位移");
                    assertEquals(field.unit(), formatter.formatCellValue(row.getCell(2)),
                            type + " 第 " + (i + 1) + " 行列 2 位移");
                    assertEquals(field.rangeText(), formatter.formatCellValue(row.getCell(3)),
                            type + " 第 " + (i + 1) + " 行列 3 位移");
                    assertEquals(field.required() ? "是" : "否",
                            formatter.formatCellValue(row.getCell(4)),
                            type + " 第 " + (i + 1) + " 行列 4 位移");
                }
            }
        }
    }

    @Test
    @DisplayName("五个煤种的发热量与含碳量共 10 行：来源列写「必须实测」且不含数值区间")
    void coalMeasuredRows_sourceColumnSaysMustMeasure() throws IOException {
        int checked = 0;
        for (TemplateType type : TemplateType.values()) {
            List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(type);
            try (XSSFWorkbook workbook = open(type)) {
                Sheet sheet = workbook.getSheetAt(1);
                DataFormatter formatter = new DataFormatter();
                for (int i = 0; i < fields.size(); i++) {
                    TemplateField field = fields.get(i);
                    if (!field.key().endsWith("Ncv") && !field.key().endsWith("Cc")) {
                        continue;
                    }
                    String source = formatter.formatCellValue(sheet.getRow(i + 1).getCell(5));
                    assertTrue(source.contains("必须实测"),
                            type + " 字段 " + field.key() + " 的来源列必须写明「必须实测」，实际：" + source);
                    assertFalse(source.matches(".*\\d+\\s*[~-]\\s*\\d+.*"),
                            type + " 字段 " + field.key() + " 的来源列不得出现数值区间，实际：" + source);
                    checked++;
                }
            }
        }
        assertEquals(10, checked, "五类煤 × (发热量 + 含碳量) 应恰好 10 行");
    }

    @Test
    @DisplayName("Sheet2 每行从同一份字段表派生，必填列按 required 输出是/否")
    void documentationRows_matchRegistry() throws IOException {
        for (TemplateType type : TemplateType.values()) {
            List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(type);
            try (XSSFWorkbook workbook = open(type)) {
                Sheet sheet = workbook.getSheetAt(1);
                DataFormatter formatter = new DataFormatter();
                for (int i = 0; i < fields.size(); i++) {
                    TemplateField field = fields.get(i);
                    Row row = sheet.getRow(i + 1);
                    assertNotNull(row, type + " 缺少第 " + (i + 1) + " 行说明");
                    assertEquals(field.key(), formatter.formatCellValue(row.getCell(0)));
                    assertEquals(field.cnName(), formatter.formatCellValue(row.getCell(1)));
                    assertEquals(field.unit(), formatter.formatCellValue(row.getCell(2)));
                    assertEquals(field.rangeText(), formatter.formatCellValue(row.getCell(3)));
                    assertEquals(field.required() ? "是" : "否",
                            formatter.formatCellValue(row.getCell(4)));
                }
            }
        }
    }

    @Test
    @DisplayName("生成 → 识别往返一致（两套模板）")
    void generatedWorkbooks_roundTripThroughDetector() {
        for (TemplateType type : TemplateType.values()) {
            assertEquals(type, TemplateDetector.detect(TemplateGenerator.generate(type)));
        }
    }

    @Test
    @DisplayName("中文表头不乱码：企业名称列读回与源码字面量相等")
    void chineseHeader_isNotGarbled() throws IOException {
        for (TemplateType type : TemplateType.values()) {
            int column = TemplateFieldRegistry.keysInOrder(type).indexOf("enterpriseName");
            try (XSSFWorkbook workbook = open(type)) {
                DataFormatter formatter = new DataFormatter();
                Sheet dataSheet = workbook.getSheetAt(0);
                assertEquals("企业名称", formatter.formatCellValue(dataSheet.getRow(1).getCell(column)));
                assertEquals("企业名称", formatter.formatCellValue(workbook.getSheetAt(1).getRow(column + 1).getCell(1)));
            }
        }
    }

    @Test
    @DisplayName("testGenerateWithData_powerGeneration: 写入 28 参真实值在 POI index 3，往返解析一致")
    void testGenerateWithData_powerGeneration() throws IOException {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("rawCoalFc", 10000.0);
        values.put("rawCoalNcv", 20908.0);
        values.put("rawCoalCc", 27.84);
        values.put("rawCoalOf", 0.98);

        values.put("cleanedCoalFc", 500.0);
        values.put("cleanedCoalNcv", 26344.0);
        values.put("cleanedCoalCc", 26.1);
        values.put("cleanedCoalOf", 0.98);

        values.put("otherWashedCoalFc", 300.0);
        values.put("otherWashedCoalNcv", 15000.0);
        values.put("otherWashedCoalCc", 20.0);
        values.put("otherWashedCoalOf", 0.97);

        values.put("briquetteFc", 200.0);
        values.put("briquetteNcv", 20000.0);
        values.put("briquetteCc", 28.0);
        values.put("briquetteOf", 0.96);

        values.put("otherCoalFc", 100.0);
        values.put("otherCoalNcv", 18000.0);
        values.put("otherCoalCc", 25.0);
        values.put("otherCoalOf", 0.95);

        values.put("carbonateConsumed", 120.0);
        values.put("desulfEmissionFactor", 0.44);
        values.put("desulfConversionRate", 0.95);

        values.put("purchasedElectricity", 5000.0);
        values.put("electricityEmissionFactor", 0.5810);

        values.put("reportingYear", 2024);
        values.put("enterpriseName", "示例发电企业");
        values.put("outputQuantity", 45000.0);

        byte[] bytes = TemplateGenerator.generateWithData(TemplateType.POWGEN_25, values);
        assertNotNull(bytes);

        // 验证 Sheet1 第 4 行（POI index 3）数据写入
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Sheet sheet = workbook.getSheetAt(0);
            Row dataRow = sheet.getRow(TemplateFieldRegistry.dataStartRow());
            assertNotNull(dataRow, "第 4 行数据区必须已创建");
            DataFormatter formatter = new DataFormatter();
            List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(TemplateType.POWGEN_25);
            for (int i = 0; i < fields.size(); i++) {
                TemplateField field = fields.get(i);
                Object expectedVal = values.get(field.key());
                String cellText = formatter.formatCellValue(dataRow.getCell(i));
                if (expectedVal instanceof Number num) {
                    assertEquals(0, new BigDecimal(cellText).compareTo(new BigDecimal(num.toString())),
                            field.key() + " 数值不匹配");
                } else {
                    assertEquals(String.valueOf(expectedVal), cellText, field.key() + " 文本不匹配");
                }
            }
        }

        // 验证往返解析一致
        TemplateParseResult result = TemplateParser.parse(bytes, TemplateType.POWGEN_25, new UnitConversionService());
        assertTrue(result.valid(), "解析应当成功无错误，实际错误: " + result.errors());
        PowerGenerationCalculationRequest request = assertInstanceOf(PowerGenerationCalculationRequest.class, result.request());
        assertEquals(0, new BigDecimal("10000").compareTo(request.getRawCoalFc()));
        assertEquals(0, new BigDecimal("20908").compareTo(request.getRawCoalNcv()));
        assertEquals(0, new BigDecimal("27.84").compareTo(request.getRawCoalCc()));
        assertEquals(0, new BigDecimal("0.98").compareTo(request.getRawCoalOf()));
        assertEquals(0, new BigDecimal("120").compareTo(request.getCarbonateConsumed()));
        assertEquals(0, new BigDecimal("5000").compareTo(request.getPurchasedElectricity()));
        assertEquals(Integer.valueOf(2024), request.getReportingYear());
        assertEquals("示例发电企业", request.getEnterpriseName());
        assertEquals(0, new BigDecimal("45000").compareTo(new BigDecimal(result.extraValues().get("outputQuantity"))));
    }

    @Test
    @DisplayName("testGenerateWithData_powerGrid: 写入 12 参真实值在 POI index 3，往返解析一致")
    void testGenerateWithData_powerGrid() throws IOException {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("gridEmissionFactor", 0.5810);
        values.put("generationVolume", 42000.0);
        values.put("importedElectricity", 100.0);
        values.put("exportedElectricity", 200.0);
        values.put("soldElectricity", 36000.0);
        values.put("recCapacity", 10.0);
        values.put("recRecovery", 8.0);
        values.put("repCapacity", 30.0);
        values.put("repRecovery", 25.0);
        values.put("reportingYear", 2024);
        values.put("enterpriseName", "示例电网企业");
        values.put("outputQuantity", 42000.0);

        byte[] bytes = TemplateGenerator.generateWithData(TemplateType.POWERGRID_9, values);
        assertNotNull(bytes);

        // 验证 Sheet1 第 4 行（POI index 3）数据写入
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Sheet sheet = workbook.getSheetAt(0);
            Row dataRow = sheet.getRow(TemplateFieldRegistry.dataStartRow());
            assertNotNull(dataRow, "第 4 行数据区必须已创建");
            DataFormatter formatter = new DataFormatter();
            List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(TemplateType.POWERGRID_9);
            for (int i = 0; i < fields.size(); i++) {
                TemplateField field = fields.get(i);
                Object expectedVal = values.get(field.key());
                String cellText = formatter.formatCellValue(dataRow.getCell(i));
                if (expectedVal instanceof Number num) {
                    assertEquals(0, new BigDecimal(cellText).compareTo(new BigDecimal(num.toString())),
                            field.key() + " 数值不匹配");
                } else {
                    assertEquals(String.valueOf(expectedVal), cellText, field.key() + " 文本不匹配");
                }
            }
        }

        // 验证往返解析一致
        TemplateParseResult result = TemplateParser.parse(bytes, TemplateType.POWERGRID_9, new UnitConversionService());
        assertTrue(result.valid(), "解析应当成功无错误，实际错误: " + result.errors());
        PowerGridCalculationRequest request = assertInstanceOf(PowerGridCalculationRequest.class, result.request());
        assertEquals(0, new BigDecimal("0.5810").compareTo(request.getGridEmissionFactor()));
        assertEquals(0, new BigDecimal("42000").compareTo(request.getGenerationVolume()));
        assertEquals(0, new BigDecimal("100").compareTo(request.getImportedElectricity()));
        assertEquals(0, new BigDecimal("200").compareTo(request.getExportedElectricity()));
        assertEquals(0, new BigDecimal("36000").compareTo(request.getSoldElectricity()));
        assertEquals(0, new BigDecimal("10").compareTo(request.getRecCapacity()));
        assertEquals(0, new BigDecimal("8").compareTo(request.getRecRecovery()));
        assertEquals(0, new BigDecimal("30").compareTo(request.getRepCapacity()));
        assertEquals(0, new BigDecimal("25").compareTo(request.getRepRecovery()));
        assertEquals(Integer.valueOf(2024), request.getReportingYear());
        assertEquals("示例电网企业", request.getEnterpriseName());
        assertEquals(0, new BigDecimal("42000").compareTo(new BigDecimal(result.extraValues().get("outputQuantity"))));
    }

    private static XSSFWorkbook open(TemplateType type) throws IOException {
        return new XSSFWorkbook(new ByteArrayInputStream(TemplateGenerator.generate(type)));
    }

    private static int lastCellNum(TemplateType type) throws IOException {
        try (XSSFWorkbook workbook = open(type)) {
            Sheet sheet = workbook.getSheetAt(0);
            Row keyRow = sheet.getRow(0);
            List<String> keys = new ArrayList<>();
            DataFormatter formatter = new DataFormatter();
            for (int i = 0; i < keyRow.getLastCellNum(); i++) {
                keys.add(formatter.formatCellValue(keyRow.getCell(i)));
            }
            assertEquals(TemplateFieldRegistry.keysInOrder(type), keys);
            return keyRow.getLastCellNum();
        }
    }
}