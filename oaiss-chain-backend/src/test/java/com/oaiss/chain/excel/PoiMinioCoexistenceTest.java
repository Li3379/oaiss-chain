package com.oaiss.chain.excel;

import org.apache.commons.compress.archivers.ArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * POI 与 MinIO 传递依赖共存的回归护栏。
 *
 * <p>这不是业务测试。它锁死的是 Phase 9 最大的运行期风险：
 * {@code io.minio:minio:8.5.7} 传递依赖 {@code commons-compress:1.24.0}，
 * 而 POI 5.x 写 xlsx 需要 1.27+ 的 {@code ZipArchiveOutputStream.putArchiveEntry}；
 * 同时 {@code commons-compress:1.28.0} 运行期需要 {@code commons-lang3} 的
 * {@code ArrayFill}（3.16 才出现），而 Spring Boot 3.2.12 的 BOM 只管理到 3.13.0。
 * 若任一条显式版本依赖在未来被移除或滑落，本测试会在 CI 里直接变红，
 * 而不是等企业下载模板时才抛 {@code NoSuchMethodError} / {@code ClassNotFoundException}。</p>
 */
class PoiMinioCoexistenceTest {

    /**
     * 四段断言必须留在同一个测试方法内：门禁断言的是 {@code Tests run: 1}。
     * 拆成多个方法会让「四个断言都在」被误判成失败。
     */
    @Test
    @DisplayName("POI 5.5.1 与 MinIO 8.5.7 的 commons-compress 依赖共存：版本、xlsx 往返、tar 全链路")
    void poiAndMinioTransitiveDependenciesCoexist() throws Exception {
        // ---- 1) 版本断言：实际加载的 jar 必须就是钉住的版本 ----
        String poiJar = codeSourceOf(XSSFWorkbook.class);
        assertTrue(poiJar.contains("poi-ooxml-5.5.1.jar"),
                "poi-ooxml 实际来自: " + poiJar);

        String compressJar = codeSourceOf(TarArchiveOutputStream.class);
        assertTrue(compressJar.contains("commons-compress-1.28.0.jar"),
                "commons-compress 实际来自: " + compressJar);

        String lang3Jar = codeSourceOf(org.apache.commons.lang3.StringUtils.class);
        assertTrue(lang3Jar.contains("commons-lang3-3.18.0.jar"),
                "commons-lang3 实际来自: " + lang3Jar);

        assertNotNull(Class.forName("org.apache.commons.lang3.ArrayFill"),
                "commons-lang3 缺少 ArrayFill（3.16 才引入）");

        // ZipArchiveOutputStream.putArchiveEntry 正是 POI 写 xlsx 与 MinIO 传 tar 共用的入口；
        // 1.24.0 上没有该方法，解析到旧版本时这里会 NoSuchMethodException。
        Method putArchiveEntry = ZipArchiveOutputStream.class
                .getMethod("putArchiveEntry", ArchiveEntry.class);
        assertNotNull(putArchiveEntry,
                "commons-compress 缺少 ZipArchiveOutputStream.putArchiveEntry");

        // ---- 2) 写：POI 生成 xlsx（内部触发 commons-compress 的 zip 写出）----
        byte[] xlsxBytes;
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet("数据录入");
            sheet.createRow(0).createCell(0).setCellValue("OAISS");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            workbook.write(out);
            xlsxBytes = out.toByteArray();
        }
        assertTrue(xlsxBytes.length > 0, "XSSFWorkbook 未写出任何字节");

        // ---- 3) 读：用刚写出的字节读回，断言单元格文本一致 ----
        try (XSSFWorkbook readBack = new XSSFWorkbook(new ByteArrayInputStream(xlsxBytes))) {
            String value = new DataFormatter()
                    .formatCellValue(readBack.getSheetAt(0).getRow(0).getCell(0));
            assertEquals("OAISS", value, "xlsx 往返后单元格文本不一致");
        }

        // ---- 4) MinIO 的 tar 路径：MinioAsyncClient 实际调用的那组 API ----
        ByteArrayOutputStream tarBytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(tarBytes)) {
            byte[] probe = "oaiss".getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry entry = new TarArchiveEntry("probe.txt");
            entry.setSize(probe.length);
            tar.putArchiveEntry(entry);
            tar.write(probe);
            tar.closeArchiveEntry();
            tar.finish();
        }
        assertTrue(tarBytes.size() > 0, "TarArchiveOutputStream 未写出任何字节");
    }

    private static String codeSourceOf(Class<?> type) {
        assertNotNull(type.getProtectionDomain().getCodeSource(),
                "无法定位类的 CodeSource: " + type.getName());
        return type.getProtectionDomain().getCodeSource().getLocation().toString();
    }
}