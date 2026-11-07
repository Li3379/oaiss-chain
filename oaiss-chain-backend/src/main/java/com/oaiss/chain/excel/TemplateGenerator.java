package com.oaiss.chain.excel;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.exception.BusinessException;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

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

    /**
     * Sheet2 表头（D-06 逐字约定，六列）。
     *
     * <p>前五列是 09 阶段既有约定，顺序与内容不得变动；第六列「数据来源」由 15-02 追加在末尾，
     * 因此既有依赖「列 0-4」的读取方与断言零位移。</p>
     */
    private static final List<String> DOC_SHEET_HEADERS = List.of(
            "字段名", "中文名", "单位", "国标取值范围", "是否必填", "数据来源");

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
        return generateWithData(type, null);
    }

    /**
     * 生成指定类型的国标填报模板，并在数据区第 4 行写入给定数据（带参模板导出）。
     *
     * @param type   模板类型
     * @param values 字段 key 到参数值的映射
     * @return 可被 {@code new XSSFWorkbook(new ByteArrayInputStream(bytes))} 读回且被 {@code TemplateParser} 解析的 xlsx 字节
     */
    public static byte[] generateWithData(TemplateType type, Map<String, Object> values) {
        List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(type);
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            writeDataSheet(workbook, fields);
            writeDocumentationSheet(workbook, fields);

            if (values != null && !values.isEmpty()) {
                Sheet sheet = workbook.getSheet(DATA_SHEET_NAME);
                Row row = sheet.createRow(TemplateFieldRegistry.dataStartRow());
                for (int i = 0; i < fields.size(); i++) {
                    TemplateField field = fields.get(i);
                    Object val = values.get(field.key());
                    if (val != null) {
                        if (val instanceof Number num) {
                            row.createCell(i).setCellValue(num.doubleValue());
                        } else {
                            String strVal = String.valueOf(val);
                            if (!strVal.isEmpty()) {
                                row.createCell(i).setCellValue(strVal);
                            }
                        }
                    }
                }
            }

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

    /**
     * Sheet2「字段说明」：表头 1 行 + 每个字段 1 行，不加汇总行、不加空行。
     *
     * <p>行数必须等于 Sheet1 的列数 —— 两处同源于 {@link TemplateFieldRegistry}，
     * 企业看到的说明与机器解析的列一一对应。</p>
     *
     * <p><b>六列：</b>前五列（字段名 / 中文名 / 单位 / 国标取值范围 / 是否必填）是 09 阶段的既有约定；
     * 第六列「数据来源」由 15-02 追加在末尾，内容取自 {@link TemplateSourceHints}。新列只做尾部追加，
     * 既有的 {@code createCell(0..4)} 位置与内容逐字不变，因此按列号读取的既有代码零位移。</p>
     *
     * <p><b>为什么是镜像而不是共享：</b>第六列的措辞是前端 {@code carbonSourceHints.ts} 与
     * i18n {@code carbonSource.*} 词条的人工镜像。后端 jar 在运行期读不到前端 TypeScript 源码，
     * 也没有把前端资源打进 jar 的既有机制，所以只能共享口径、不能共享代码；
     * 改动任一侧时必须人工同步另一侧。</p>
     */
    private static void writeDocumentationSheet(XSSFWorkbook workbook, List<TemplateField> fields) {
        Sheet sheet = workbook.createSheet(DOC_SHEET_NAME);
        Row headerRow = sheet.createRow(0);
        for (int i = 0; i < DOC_SHEET_HEADERS.size(); i++) {
            headerRow.createCell(i).setCellValue(DOC_SHEET_HEADERS.get(i));
        }
        // 第六列是长句，默认宽度会挤成一行看不全
        sheet.setColumnWidth(5, 60 * 256);

        for (int r = 0; r < fields.size(); r++) {
            TemplateField field = fields.get(r);
            Row row = sheet.createRow(r + 1);
            row.createCell(0).setCellValue(field.key());
            row.createCell(1).setCellValue(field.cnName());
            row.createCell(2).setCellValue(field.unit());
            row.createCell(3).setCellValue(field.rangeText());
            row.createCell(4).setCellValue(field.required() ? "是" : "否");
            row.createCell(5).setCellValue(TemplateSourceHints.of(field.key()));
        }
    }
}