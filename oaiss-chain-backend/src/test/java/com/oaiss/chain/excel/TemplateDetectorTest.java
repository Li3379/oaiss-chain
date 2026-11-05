package com.oaiss.chain.excel;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.exception.CarbonException;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 表头识别的最小基底（Task 1）：生成 → 识别的端到端闭环。
 *
 * <p>完整的失败矩阵（少列/多列/改名/乱序/重复列/尾部空列/空文件）在 Task 3 扩充。</p>
 */
class TemplateDetectorTest {

    @Test
    @DisplayName("标准发电表头 → POWGEN_25；改一列名立即抛 3003")
    void detect_powgenHeader_andRenamedHeaderFails() throws IOException {
        List<String> keys = TemplateFieldRegistry.keysInOrder(TemplateType.POWGEN_25);
        assertEquals(TemplateType.POWGEN_25,
                TemplateDetector.detect(workbookWithHeader(keys)));

        List<String> renamed = new ArrayList<>(keys);
        int index = renamed.indexOf("rawCoalFc");
        assertTrue(index >= 0, "标准表头必须包含 rawCoalFc");
        renamed.set(index, "rawCoalFC");

        CarbonException exception = assertThrows(CarbonException.class,
                () -> TemplateDetector.detect(workbookWithHeader(renamed)));
        assertEquals(ErrorCode.DATA_FORMAT_ERROR, exception.getCode().intValue());
        assertTrue(exception.getMessage().contains("请勿改表头"),
                "错误消息必须给出可操作提示，实际: " + exception.getMessage());
    }

    @Test
    @DisplayName("标准电网表头 → POWERGRID_9")
    void detect_powergridHeader_returnsPowergrid9() throws IOException {
        assertEquals(TemplateType.POWERGRID_9,
                TemplateDetector.detect(
                        workbookWithHeader(TemplateFieldRegistry.keysInOrder(TemplateType.POWERGRID_9))));
    }

    @Test
    @DisplayName("生成 → 识别往返一致，且生成的 row0 与 keysInOrder 逐字相等")
    void detect_generatedWorkbooks_roundTrip() throws IOException {
        for (TemplateType type : TemplateType.values()) {
            byte[] generated = TemplateGenerator.generate(type);
            assertEquals(type, TemplateDetector.detect(generated));
            assertHeaderRowEquals(type, generated);
        }
    }

    private static void assertHeaderRowEquals(TemplateType type, byte[] xlsx) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(xlsx))) {
            Row row = workbook.getSheetAt(0).getRow(0);
            DataFormatter formatter = new DataFormatter();
            List<String> actual = new ArrayList<>();
            for (int i = 0; i < row.getLastCellNum(); i++) {
                actual.add(formatter.formatCellValue(row.getCell(i)));
            }
            assertEquals(TemplateFieldRegistry.keysInOrder(type), actual);
        }
    }

    private static byte[] workbookWithHeader(List<String> headers) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet(TemplateGenerator.DATA_SHEET_NAME);
            Row row = sheet.createRow(0);
            for (int i = 0; i < headers.size(); i++) {
                row.createCell(i).setCellValue(headers.get(i));
            }
            workbook.write(out);
            return out.toByteArray();
        }
    }
}