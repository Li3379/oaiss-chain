package com.oaiss.chain.excel;

import com.oaiss.chain.exception.CarbonException;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 模板类型识别器：只依据第一个 sheet 的第 1 行表头判定是哪一套模板。
 *
 * <p><b>识别算法（D-02：识别不出就明确报错，绝不猜测）：</b>
 * <ol>
 *   <li>逐个 {@code DataFormatter.formatCellValue(cell).trim()} 读表头；</li>
 *   <li>丢弃尾部连续空单元格（Excel/WPS 另存后会补尾部空 {@code <c>}）；</li>
 *   <li>与两套模板的 key 集合做 <b>集合相等</b>（不是包含关系）比较；</li>
 *   <li>同时要求「非空列数 == 期望列数」（28 / 12）—— 集合相等单独无法挡住
 *       「列名重复 + 另一列缺失」这类仍保持 28 个非空单元格的输入。</li>
 * </ol>
 *
 * <p><b>识别只使用列名集合，不使用列位置</b> —— 这是与 09-03 解析器的契约：
 * 识别通过后，解析器按 row0 的「列名 → 列索引」映射取值，因此表头乱序的文件
 * 解析结果必须与标准顺序逐字段相同。</p>
 *
 * <p><b>不做任何模糊匹配、不按位置兜底。</b>位置兜底会把 A 列的值塞进 B 字段，
 * 算出错得离谱且无提示的排放量（T-09-04）。</p>
 *
 * @author OAISS Team
 */
public final class TemplateDetector {

    private TemplateDetector() {
        // 无状态工具类，禁止实例化
    }

    /**
     * 识别 xlsx 字节流对应哪一种模板。
     *
     * @param xlsx xlsx 文件字节（可为 {@code null}）
     * @return {@link TemplateType#POWGEN_25} 或 {@link TemplateType#POWERGRID_9}
     * @throws CarbonException 输入不是有效 xlsx、缺少表头行、或表头与任一模板都不完全匹配（错误码 3003）
     */
    public static TemplateType detect(byte[] xlsx) {
        if (xlsx == null || xlsx.length == 0) {
            throw invalidFile();
        }
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(xlsx))) {
            if (workbook.getNumberOfSheets() == 0) {
                throw headerError("模板缺少表头行。", 0);
            }
            Sheet sheet = workbook.getSheetAt(0);
            Row headerRow = sheet == null ? null : sheet.getRow(0);
            if (headerRow == null) {
                throw headerError("模板缺少表头行。", 0);
            }

            List<String> headers = dropTrailingBlanks(readHeader(headerRow));
            if (headers.isEmpty()) {
                throw headerError("表头为空。", 0);
            }

            Set<String> headerKeys = new LinkedHashSet<>();
            int nonEmptyColumns = 0;
            for (String header : headers) {
                if (!header.isEmpty()) {
                    headerKeys.add(header);
                    nonEmptyColumns++;
                }
            }

            for (TemplateType type : TemplateType.values()) {
                Set<String> expectedKeys = TemplateFieldRegistry.keysOf(type);
                // 两项必须同时成立：列名集合相等挡住改名/增删，
                // 列数相等挡住「重复列 + 另一列缺失」这种集合大小看似没变的输入。
                if (expectedKeys.size() == nonEmptyColumns && headerKeys.equals(expectedKeys)) {
                    return type;
                }
            }
            throw headerError("无法识别模板类型。", nonEmptyColumns);
        } catch (CarbonException e) {
            throw e;
        } catch (Exception e) {
            // POI 对非 zip / 非 OOXML 输入抛出的异常类型不一（IOException、NotOfficeXmlFileException、
            // InvalidFormatException…），统一收口为可操作的 DATA_FORMAT_ERROR，绝不泄漏栈信息。
            throw invalidFile();
        }
    }

    private static List<String> readHeader(Row row) {
        DataFormatter formatter = new DataFormatter();
        int lastCell = row.getLastCellNum();
        List<String> values = new ArrayList<>();
        for (int i = 0; i < lastCell; i++) {
            Cell cell = row.getCell(i);
            // 解析必须走 DataFormatter：按单元格类型强转的数值读取 API 会在文本格式的
            // 数字单元格上抛 IllegalStateException。稀疏行/空单元格一律视同空串。
            String value = cell == null ? "" : formatter.formatCellValue(cell);
            values.add(value == null ? "" : value.trim());
        }
        return values;
    }

    private static List<String> dropTrailingBlanks(List<String> values) {
        int end = values.size();
        while (end > 0 && values.get(end - 1).isEmpty()) {
            end--;
        }
        return values.subList(0, end);
    }

    private static CarbonException headerError(String detail, int actualNonEmptyColumns) {
        return CarbonException.dataFormatError(
                detail
                        + "请勿改表头，表头必须与系统导出的原始模板逐字一致"
                        + "（列顺序可以调整，但不得增删列或改名）。"
                        + "期望列数：发电模板 28 列 / 电网模板 12 列；"
                        + "实际非空列数：" + actualNonEmptyColumns + "。");
    }

    private static CarbonException invalidFile() {
        return CarbonException.dataFormatError(
                "不是有效的 xlsx 文件，请上传系统导出的 .xlsx 模板（请勿改表头或另存为其他格式）。");
    }
}