package com.oaiss.chain.excel;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.exception.CarbonException;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 表头识别完整失败矩阵。
 *
 * <p>这里锁定的是 T-09-04：识别必须用「列名集合相等 + 列数相等」，既不做
 * {@code containsAll} 包含关系，也不按位置兜底。每一条失败用例都断言错误码 3003，
 * 确保用户拿到的是「请勿改表头」这类可操作提示，而不是笼统的系统错误。</p>
 */
class TemplateDetectorTest {

    private static final List<String> POWGEN_KEYS =
            TemplateFieldRegistry.keysInOrder(TemplateType.POWGEN_25);
    private static final List<String> POWERGRID_KEYS =
            TemplateFieldRegistry.keysInOrder(TemplateType.POWERGRID_9);

    // ==================== 正例 ====================

    @Test
    @DisplayName("标准发电表头 → POWGEN_25")
    void detect_standardPowgenHeader_returnsPowgen25() throws IOException {
        assertEquals(TemplateType.POWGEN_25,
                TemplateDetector.detect(workbookWithHeader(POWGEN_KEYS)));
    }

    @Test
    @DisplayName("标准电网表头 → POWERGRID_9")
    void detect_standardPowergridHeader_returnsPowergrid9() throws IOException {
        assertEquals(TemplateType.POWERGRID_9,
                TemplateDetector.detect(workbookWithHeader(POWERGRID_KEYS)));
    }

    @Test
    @DisplayName("表头顺序打乱但集合不变 → 仍识别成功（集合相等语义）")
    void detect_shuffledColumns_stillSucceeds() throws IOException {
        List<String> reversed = new ArrayList<>(POWGEN_KEYS);
        Collections.reverse(reversed);
        // 只锁识别层：解析层「乱序文件解析结果与顺序无关」由 09-03 的 TemplateParserTest 锁定。
        assertEquals(TemplateType.POWGEN_25,
                TemplateDetector.detect(workbookWithHeader(reversed)));
    }

    @Test
    @DisplayName("表头尾部补 2 个空列 → 仍识别成功（Excel/WPS 另存会补尾部空单元格）")
    void detect_trailingBlankColumns_stillSucceeds() throws IOException {
        List<String> withTrailingBlanks = new ArrayList<>(POWGEN_KEYS);
        withTrailingBlanks.add("");
        withTrailingBlanks.add("");
        assertEquals(TemplateType.POWGEN_25,
                TemplateDetector.detect(workbookWithHeader(withTrailingBlanks)));
    }

    @Test
    @DisplayName("表头单元格带前后空格 → trim 后仍识别成功")
    void detect_headersWithSurroundingWhitespace_stillSucceeds() throws IOException {
        List<String> padded = new ArrayList<>();
        for (String key : POWERGRID_KEYS) {
            padded.add("  " + key + "  ");
        }
        assertEquals(TemplateType.POWERGRID_9,
                TemplateDetector.detect(workbookWithHeader(padded)));
    }

    // ==================== 失败矩阵 ====================

    @Test
    @DisplayName("少一列 → 抛 3003，消息含实际列数 27")
    void detect_missingOneColumn_fails() throws IOException {
        List<String> missing = new ArrayList<>(POWGEN_KEYS);
        missing.remove("rawCoalFc");

        CarbonException exception = assertHeaderRejected(missing);
        assertTrue(exception.getMessage().contains("实际非空列数：27"),
                "实际列数必须写进消息，实际: " + exception.getMessage());
    }

    @Test
    @DisplayName("多一列 → 抛 3003")
    void detect_extraColumn_fails() throws IOException {
        List<String> extra = new ArrayList<>(POWGEN_KEYS);
        extra.add("unknownColumn");
        assertHeaderRejected(extra);
    }

    @Test
    @DisplayName("改一列名（大小写变化 rawCoalFc → rawCoalFC）→ 抛 3003")
    void detect_renamedColumn_fails() throws IOException {
        List<String> renamed = new ArrayList<>(POWGEN_KEYS);
        int index = renamed.indexOf("rawCoalFc");
        assertTrue(index >= 0, "标准表头必须包含 rawCoalFc");
        renamed.set(index, "rawCoalFC");
        assertHeaderRejected(renamed);
    }

    @Test
    @DisplayName("列名重复 + 另一列缺失 → 抛 3003")
    void detect_duplicateColumnAndMissingColumn_fails() throws IOException {
        List<String> duplicated = new ArrayList<>(POWGEN_KEYS);
        int index = duplicated.indexOf("rawCoalCc");
        assertTrue(index >= 0, "标准表头必须包含 rawCoalCc");
        duplicated.set(index, "rawCoalNcv");

        // 28 个非空单元格，但集合只有 27 个 key、且少了 rawCoalCc：
        // 仅靠「重复列 + 缺列」也必须被拒绝，绝不能让 Set.equals 之外的输入蒙混过关。
        CarbonException exception = assertHeaderRejected(duplicated);
        assertTrue(exception.getMessage().contains("实际非空列数：28"),
                "重复列仍是 28 个非空单元格，实际: " + exception.getMessage());
    }

    @Test
    @DisplayName("尾部追加一个重复列名（29 个非空单元格、集合仍相等）→ 抛 3003，证明列数检查真的在跑")
    void detect_duplicatedColumnKeepingAllOriginalColumns_fails() throws IOException {
        List<String> duplicated = new ArrayList<>(POWGEN_KEYS);
        duplicated.add("rawCoalFc");

        // 这个输入是「列数检查」存在的唯一理由：key 集合仍然与 POWGEN_25 完全相等
        // （28 个不同 key），若只有 Set.equals，它会被识别成合法模板。
        CarbonException exception = assertHeaderRejected(duplicated);
        assertTrue(exception.getMessage().contains("实际非空列数：29"),
                "实际: " + exception.getMessage());
    }

    @Test
    @DisplayName("中间列留空也算改表头 → 抛 3003")
    void detect_interiorBlankColumn_fails() throws IOException {
        List<String> blankInMiddle = new ArrayList<>(POWGEN_KEYS);
        blankInMiddle.set(3, "");
        assertHeaderRejected(blankInMiddle);
    }

    @Test
    @DisplayName("空字节 / null / 非 zip 字节 → 抛 3003 且不抛 NPE")
    void detect_emptyNullOrNonZipBytes_fails() {
        CarbonException empty = assertThrows(CarbonException.class,
                () -> TemplateDetector.detect(new byte[0]));
        assertEquals(ErrorCode.DATA_FORMAT_ERROR, empty.getCode().intValue());
        assertTrue(empty.getMessage().contains("不是有效的 xlsx 文件"));

        CarbonException nullInput = assertThrows(CarbonException.class,
                () -> TemplateDetector.detect(null));
        assertEquals(ErrorCode.DATA_FORMAT_ERROR, nullInput.getCode().intValue());

        CarbonException text = assertThrows(CarbonException.class,
                () -> TemplateDetector.detect("not an excel file".getBytes(StandardCharsets.UTF_8)));
        assertEquals(ErrorCode.DATA_FORMAT_ERROR, text.getCode().intValue());
        assertTrue(text.getMessage().contains("不是有效的 xlsx 文件"));
    }

    @Test
    @DisplayName("workbook 无任何 sheet → 抛 3003，提示缺少表头行")
    void detect_workbookWithoutSheets_fails() throws IOException {
        byte[] bytes;
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            workbook.write(out);
            bytes = out.toByteArray();
        }
        CarbonException exception = assertThrows(CarbonException.class,
                () -> TemplateDetector.detect(bytes));
        assertEquals(ErrorCode.DATA_FORMAT_ERROR, exception.getCode().intValue());
        assertTrue(exception.getMessage().contains("模板缺少表头行"));
        assertTrue(exception.getMessage().contains("请勿改表头"));
    }

    @Test
    @DisplayName("首个 sheet 无 row0 → 抛 3003，提示缺少表头行")
    void detect_sheetWithoutHeaderRow_fails() throws IOException {
        byte[] bytes;
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            workbook.createSheet(TemplateGenerator.DATA_SHEET_NAME);
            workbook.write(out);
            bytes = out.toByteArray();
        }
        CarbonException exception = assertThrows(CarbonException.class,
                () -> TemplateDetector.detect(bytes));
        assertEquals(ErrorCode.DATA_FORMAT_ERROR, exception.getCode().intValue());
        assertTrue(exception.getMessage().contains("模板缺少表头行"));
    }

    @Test
    @DisplayName("row0 全空 → 抛 3003，提示表头为空")
    void detect_allBlankHeader_fails() throws IOException {
        List<String> allBlank = new ArrayList<>(Collections.nCopies(POWGEN_KEYS.size(), ""));
        CarbonException exception = assertHeaderRejected(allBlank);
        assertTrue(exception.getMessage().contains("表头为空"),
                "全空表头必须给出明确原因，实际: " + exception.getMessage());
    }

    @Test
    @DisplayName("生成 → 识别往返一致（两套模板）")
    void detect_generatedWorkbooks_roundTrip() {
        for (TemplateType type : TemplateType.values()) {
            assertEquals(type, TemplateDetector.detect(TemplateGenerator.generate(type)));
        }
    }

    // ==================== helpers ====================

    private static CarbonException assertHeaderRejected(List<String> headers) throws IOException {
        CarbonException exception = assertThrows(CarbonException.class,
                () -> TemplateDetector.detect(workbookWithHeader(headers)));
        String message = exception.getMessage();
        assertEquals(ErrorCode.DATA_FORMAT_ERROR, exception.getCode().intValue(),
                "失败路径必须抛 3003 而非 SYSTEM_ERROR");
        assertTrue(message.contains("请勿改表头"), "错误消息必须可操作，实际: " + message);
        assertTrue(message.contains("28") && message.contains("12"),
                "错误消息必须给出两套模板的期望列数，实际: " + message);
        return exception;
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