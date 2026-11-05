package com.oaiss.chain.excel;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.exception.BusinessException;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

/**
 * 国标填报模板生成器：从 {@link TemplateFieldRegistry} 的同一份字段表写出 .xlsx 字节流。
 *
 * <p>本类不碰 HTTP、不落盘，返回纯 {@code byte[]}，由 09-05 的端点负责响应头。</p>
 *
 * @author OAISS Team
 */
public final class TemplateGenerator {

    /** Sheet1 名称（D-06 逐字约定）。 */
    public static final String DATA_SHEET_NAME = "数据录入";

    /** Sheet2 名称（D-06 逐字约定）。 */
    public static final String DOC_SHEET_NAME = "字段说明";

    private TemplateGenerator() {
        // 无状态工具类，禁止实例化
    }

    /**
     * 生成指定类型的国标填报模板。
     *
     * @param type 模板类型
     * @return 可被 {@code new XSSFWorkbook(new ByteArrayInputStream(bytes))} 读回的 xlsx 字节
     */
    public static byte[] generate(TemplateType type) {
        List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(type);
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            writeDataSheet(workbook, fields);

            workbook.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "模板生成失败", e);
        }
    }

    /**
     * Sheet1「数据录入」：三行表头 + 不预填任何数据行。
     *
     * <p>POI 行索引 0/1/2 分别是英文 key、中文名(单位)、示例值；数据从索引 3
     * （Excel 第 4 行）开始，因此这里不创建第 4 行。</p>
     */
    private static void writeDataSheet(XSSFWorkbook workbook, List<TemplateField> fields) {
        Sheet sheet = workbook.createSheet(DATA_SHEET_NAME);
        Row keyRow = sheet.createRow(0);
        Row labelRow = sheet.createRow(1);
        Row exampleRow = sheet.createRow(2);

        for (int i = 0; i < fields.size(); i++) {
            TemplateField field = fields.get(i);
            keyRow.createCell(i).setCellValue(field.key());
            labelRow.createCell(i).setCellValue(field.headerLabel());
            exampleRow.createCell(i).setCellValue(field.exampleValue());
            sheet.setColumnWidth(i, 20 * 256);
        }
    }
}