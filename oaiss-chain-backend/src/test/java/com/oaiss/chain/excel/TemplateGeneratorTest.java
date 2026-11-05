package com.oaiss.chain.excel;

import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 模板生成测试：双 sheet、三行表头、Sheet2 与 Sheet1 同源、生成→识别闭环。
 */
class TemplateGeneratorTest {

    private static final List<String> DOC_HEADERS =
            List.of("字段名", "中文名", "单位", "国标取值范围", "是否必填");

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
    @DisplayName("Sheet2 行数 == 列数 + 1，五个表头逐字匹配")
    void documentationSheet_hasHeaderPlusOneRowPerField() throws IOException {
        for (TemplateType type : TemplateType.values()) {
            int columns = TemplateFieldRegistry.fieldsOf(type).size();
            try (XSSFWorkbook workbook = open(type)) {
                Sheet sheet = workbook.getSheetAt(1);
                assertEquals(columns + 1, sheet.getLastRowNum() + 1,
                        type + " 的说明行数必须是表头 1 行 + 字段行");
                DataFormatter formatter = new DataFormatter();
                Row header = sheet.getRow(0);
                for (int i = 0; i < DOC_HEADERS.size(); i++) {
                    assertEquals(DOC_HEADERS.get(i), formatter.formatCellValue(header.getCell(i)),
                            type + " 说明表头第 " + i + " 列");
                }
            }
        }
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