package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.ImportErrorItem;
import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.dto.PowerGenerationCalculationResponse;
import com.oaiss.chain.dto.TemplatePreviewResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.excel.TemplateField;
import com.oaiss.chain.excel.TemplateFieldRegistry;
import com.oaiss.chain.excel.TemplateGenerator;
import com.oaiss.chain.excel.TemplateType;
import com.oaiss.chain.exception.AuthorizationException;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.util.EmissionDataValidator;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link CarbonTemplateService} 的端到端测试：真实生成的 xlsx → 识别 → 解析 →
 * 真实公式服务 → 映射 → 预览体。
 *
 * <p><b>不断言「调用成功」，只断言「数字对得上」：</b>把预览体的 {@code emissionData}
 * 再喂给 {@link EmissionDataValidator}，四元组必须与公式服务在落库精度（scale 4）上
 * 逐位相等。这是 REQ-R2-04「表单路径与导入路径产出同一结构」的可执行证明。</p>
 *
 * @author OAISS Team
 */
class CarbonTemplateServiceTest {

    private static final int SCALE = 4;
    private static final RoundingMode ROUNDING = RoundingMode.HALF_UP;
    private static final String XLSX_MIME =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private UnitConversionService unitConversionService;
    private PowerGenerationFormulaService powerGenerationFormulaService;
    private PowerGridFormulaService powerGridFormulaService;
    private ObjectMapper objectMapper;
    private CarbonReportRepository carbonReportRepository;
    private EnterpriseRepository enterpriseRepository;
    private CarbonTemplateService service;

    @BeforeEach
    void setUp() {
        unitConversionService = new UnitConversionService();
        // 同一个换算服务实例既传给公式服务、也传给编排服务：两边口径必须一致，
        // 否则「模板量级检查」与「公式换算」各用一套，1000× 缺陷会从窗口的缝隙里漏过。
        powerGenerationFormulaService =
                spy(new PowerGenerationFormulaService(unitConversionService));
        powerGridFormulaService = new PowerGridFormulaService();
        objectMapper = new ObjectMapper();
        carbonReportRepository = mock(CarbonReportRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);
        service = new CarbonTemplateService(
                powerGenerationFormulaService, powerGridFormulaService,
                unitConversionService, objectMapper,
                carbonReportRepository, enterpriseRepository);
    }

    // ==================== 全链路 ====================

    @Test
    @DisplayName("发电模板全链路：生成 → 识别 → 解析 → 计算 → 映射，预览有效且总量 > 0")
    void importAndPreview_filledPowgenTemplate_returnsValidPreview() throws IOException {
        byte[] xlsx = fillTemplate(TemplateType.POWGEN_25, standardPowgenValues());

        TemplatePreviewResponse preview = service.importAndPreview(xlsxFile(xlsx));

        assertTrue(preview.isValid(), "合法数据必须 valid=true");
        assertEquals("POWGEN_25", preview.getTemplateType());
        assertEquals(1, preview.getRowCount());
        assertTrue(preview.getTotalEmission().compareTo(BigDecimal.ZERO) > 0);
        assertTrue(preview.getErrors().isEmpty());
        assertEquals(0, preview.getTotalErrors());
        assertFalse(preview.isTruncated());
        assertFalse(preview.isNetElectricityNegative());
        assertTrue(preview.getEmissionData().contains("nationalStandardInputs"));
    }

    @Test
    @DisplayName("REQ-R2-04：预览 emissionData 再解析后与公式响应在 scale 4 上逐位相等")
    void importAndPreview_powgenEmissionDataReconcilesWithFormula() throws IOException {
        byte[] xlsx = fillTemplate(TemplateType.POWGEN_25, standardPowgenValues());
        TemplatePreviewResponse preview = service.importAndPreview(xlsxFile(xlsx));

        PowerGenerationCalculationResponse response =
                powerGenerationFormulaService.calculate(standardPowgenRequest());
        BigDecimal[] totals = EmissionDataValidator.validateAndParse(
                preview.getEmissionData(), objectMapper);

        assertScale4(response.getCombustionEmission(), totals[0], "scope1");
        assertScale4(response.getPurchasedElectricityEmission(), totals[1], "scope2");
        assertEquals(0, totals[2].compareTo(BigDecimal.ZERO), "scope3");
        assertScale4(response.getTotalEmission(), totals[3], "totalEmission");
        assertScale4(preview.getTotalEmission(), totals[3], "预览体 totalEmission");
    }

    // ==================== 失败路径 ====================

    @Test
    @DisplayName("数值列填 abc：valid=false，不产出 emissionData，错误数 >= 1")
    void importAndPreview_nonNumericCell_returnsInvalidWithoutEmissionData() throws IOException {
        Map<String, String> values = standardPowgenValues();
        values.put("rawCoalFc", "abc");
        byte[] xlsx = fillTemplate(TemplateType.POWGEN_25, values);

        TemplatePreviewResponse preview = service.importAndPreview(xlsxFile(xlsx));

        assertFalse(preview.isValid());
        assertNull(preview.getEmissionData());
        assertNull(preview.getTotalEmission());
        assertNull(preview.getSuggestedMeta());
        assertFalse(preview.getErrors().isEmpty());
        assertTrue(preview.getTotalErrors() >= 1);
        ImportErrorItem first = preview.getErrors().get(0);
        assertEquals("import.notNumber", first.errorCode());
        assertEquals("A4", first.cell());
    }

    @Test
    @DisplayName("量级越界（NCV 填 20.908）：恰好 1 条 magnitudeOutOfRange，且不调用公式")
    void importAndPreview_magnitudeOutOfRange_doesNotCallFormula() throws IOException {
        Map<String, String> values = standardPowgenValues();
        values.put("rawCoalNcv", "20.908");
        byte[] xlsx = fillTemplate(TemplateType.POWGEN_25, values);

        TemplatePreviewResponse preview = service.importAndPreview(xlsxFile(xlsx));

        assertFalse(preview.isValid());
        assertNull(preview.getEmissionData());
        assertEquals(1, preview.getTotalErrors());
        assertEquals(1, preview.getErrors().size());
        ImportErrorItem error = preview.getErrors().get(0);
        assertEquals("import.magnitudeOutOfRange", error.errorCode());
        assertEquals("B4", error.cell(), "rawCoalNcv 是第 2 列、数据首行是 Excel 第 4 行");

        // 不进预览就不算数：公式服务一次都不该被调用。
        verify(powerGenerationFormulaService, never()).calculate(any(PowerGenerationCalculationRequest.class));
    }

    @Test
    @DisplayName("表头乱序但数据合法：valid=true，总量与标准顺序逐位相等")
    void importAndPreview_reorderedHeaders_sameTotal() throws IOException {
        byte[] standard = fillTemplate(TemplateType.POWGEN_25, standardPowgenValues());
        byte[] reordered = swapColumns(standard, 0, 1);

        TemplatePreviewResponse standardPreview = service.importAndPreview(xlsxFile(standard));
        TemplatePreviewResponse reorderedPreview = service.importAndPreview(xlsxFile(reordered));

        assertTrue(standardPreview.isValid());
        assertTrue(reorderedPreview.isValid(), "识别只比较列名集合，顺序无关");
        assertScale4(standardPreview.getTotalEmission(), reorderedPreview.getTotalEmission(),
                "乱序文件总量");
    }

    @Test
    @DisplayName("非 xlsx（.txt）：抛 BusinessException，原生码 1011")
    void importAndPreview_nonXlsx_throwsFileTypeNotSupported() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "data.txt", "text/plain", "hello".getBytes());

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.importAndPreview(file));

        assertEquals(1011, exception.getCode(), "FILE_TYPE_NOT_SUPPORTED");
    }

    @Test
    @DisplayName("未知模板类型：generateTemplate 抛 CarbonException(3003)")
    void generateTemplate_unknownType_throwsDataFormatError() {
        CarbonException exception = assertThrows(CarbonException.class,
                () -> service.generateTemplate("UNKNOWN"));

        assertEquals(3003, exception.getCode(), "DATA_FORMAT_ERROR");
    }

    // ==================== 电网 ====================

    @Test
    @DisplayName("电网净电量为负：预览带出标志，总量只剩 SF6")
    void importAndPreview_gridNegativeNetElectricity_setsFlag() throws IOException {
        Map<String, String> values = standardGridValues();
        values.put("generationVolume", "0");
        values.put("soldElectricity", "1000");
        byte[] xlsx = fillTemplate(TemplateType.POWERGRID_9, values);

        TemplatePreviewResponse preview = service.importAndPreview(xlsxFile(xlsx));

        assertTrue(preview.isValid());
        assertTrue(preview.isNetElectricityNegative(), "前端必须能显式提示，而不是看到 0 排放");
        assertEquals(Boolean.TRUE, preview.getSuggestedMeta().get("netElectricityNegative"));
        assertScale4(new BigDecimal("717.0000"), preview.getTotalEmission(), "SF6 泄漏排放");
    }

    // ==================== suggestedMeta ====================

    @Test
    @DisplayName("suggestedMeta：accountingPeriod / title / calculationMethod / 数值型 outputQuantity")
    void importAndPreview_suggestedMetaContainsFormPrefill() throws IOException {
        byte[] xlsx = fillTemplate(TemplateType.POWGEN_25, standardPowgenValues());
        TemplatePreviewResponse preview = service.importAndPreview(xlsxFile(xlsx));

        Map<String, Object> meta = preview.getSuggestedMeta();
        assertEquals("2024-Q4", meta.get("accountingPeriod"));
        assertTrue(((String) meta.get("title")).contains("测试发电企业"));
        assertTrue(((String) meta.get("title")).contains("2024"));
        assertTrue(((String) meta.get("calculationMethod")).endsWith("（导入）"));
        assertEquals("测试发电企业", meta.get("enterpriseName"));
        assertEquals(2024, meta.get("reportingYear"));

        Object outputQuantity = meta.get("outputQuantity");
        assertTrue(outputQuantity instanceof BigDecimal,
                "outputQuantity 必须是数值，不能把 Map<String,String> 的原始文本直接塞给前端");
        assertScale4(new BigDecimal("45000"), (BigDecimal) outputQuantity, "outputQuantity");
    }

    @Test
    @DisplayName("模板未填 outputQuantity 时，suggestedMeta 不放该键（不编造产量）")
    void importAndPreview_missingOutputQuantity_omitsKey() throws IOException {
        Map<String, String> values = standardPowgenValues();
        values.remove("outputQuantity");
        byte[] xlsx = fillTemplate(TemplateType.POWGEN_25, values);

        TemplatePreviewResponse preview = service.importAndPreview(xlsxFile(xlsx));

        assertTrue(preview.isValid());
        assertFalse(preview.getSuggestedMeta().containsKey("outputQuantity"));
    }

    @Test
    @DisplayName("outputQuantity=0 视同未填：不进 suggestedMeta，避免预览通过但建报告 400（WR-07）")
    void importAndPreview_zeroOutputQuantity_treatedAsMissing() throws IOException {
        Map<String, String> values = standardPowgenValues();
        values.put("outputQuantity", "0");
        byte[] xlsx = fillTemplate(TemplateType.POWGEN_25, values);

        TemplatePreviewResponse preview = service.importAndPreview(xlsxFile(xlsx));

        assertTrue(preview.isValid(), "0 是「未填」不是错误，预览仍应通过");
        assertFalse(preview.getSuggestedMeta().containsKey("outputQuantity"),
                "0 放进去必然在建报告时撞 @Positive —— 预览与落库必须一致");
    }

    @Test
    @DisplayName("超长企业名 → 派生 title 裁到 200 内且尖括号转全角，预览与落库仍然一致（WR-07）")
    void importAndPreview_oversizedEnterpriseName_yieldsValidTitle() throws IOException {
        Map<String, String> values = standardPowgenValues();
        // 250 个字的名称 + 尖括号：原实现会派生出一个 @Size/@Pattern 双违规的标题
        values.put("enterpriseName", "<".repeat(5) + "超长企业".repeat(60) + ">".repeat(5));
        byte[] xlsx = fillTemplate(TemplateType.POWGEN_25, values);

        TemplatePreviewResponse preview = service.importAndPreview(xlsxFile(xlsx));

        assertTrue(preview.isValid(), "标题是派生值，不该因派生失败否定用户的模板");
        String title = (String) preview.getSuggestedMeta().get("title");
        assertTrue(title.length() <= 200, "标题必须 <= 200，实际长度 " + title.length());
        assertFalse(title.contains("<"), "尖括号必须已转全角，实际: " + title);
        assertFalse(title.contains(">"), "尖括号必须已转全角，实际: " + title);
        // 后缀是标题的语义主体，截断时不能被裁掉
        assertTrue(title.endsWith("火力发电碳核算报告"),
                "年份与报告类型后缀必须完整保留，实际: " + title);
        assertTrue(title.contains("…"), "被截断时应以省略号收尾，实际: " + title);
    }

    // ==================== 架构约束 ====================

    @Test
    @DisplayName("构造函数：显式包含所需依赖（换算服务未被绕过，包含报告与企业Repository用于导出）")
    void constructor_hasExpectedDependencies() {
        Constructor<?>[] constructors = CarbonTemplateService.class.getConstructors();
        assertEquals(1, constructors.length, "服务应只有一个构造注入点");

        Class<?>[] parameterTypes = constructors[0].getParameterTypes();
        assertEquals(6, parameterTypes.length);
        List<Class<?>> types = Arrays.asList(parameterTypes);
        assertTrue(types.contains(UnitConversionService.class));
        assertTrue(types.contains(PowerGenerationFormulaService.class));
        assertTrue(types.contains(PowerGridFormulaService.class));
        assertTrue(types.contains(ObjectMapper.class));
        assertTrue(types.contains(CarbonReportRepository.class));
        assertTrue(types.contains(EnterpriseRepository.class));
    }

    // ==================== 测试夹具 ====================

    private Map<String, String> standardPowgenValues() {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("rawCoalFc", "10000");
        values.put("rawCoalNcv", "20908");
        values.put("rawCoalCc", "27.84");
        values.put("rawCoalOf", "0.98");
        values.put("carbonateConsumed", "120");
        values.put("desulfEmissionFactor", "0.44");
        values.put("desulfConversionRate", "0.95");
        values.put("purchasedElectricity", "5000");
        values.put("electricityEmissionFactor", "0.5703");
        values.put("reportingYear", "2024");
        values.put("enterpriseName", "测试发电企业");
        values.put("outputQuantity", "45000");
        return values;
    }

    private PowerGenerationCalculationRequest standardPowgenRequest() {
        PowerGenerationCalculationRequest request = new PowerGenerationCalculationRequest();
        request.setReportingYear(2024);
        request.setEnterpriseName("测试发电企业");
        request.setRawCoalFc(new BigDecimal("10000"));
        request.setRawCoalNcv(new BigDecimal("20908"));
        request.setRawCoalCc(new BigDecimal("27.84"));
        request.setRawCoalOf(new BigDecimal("0.98"));
        request.setCarbonateConsumed(new BigDecimal("120"));
        request.setDesulfEmissionFactor(new BigDecimal("0.44"));
        request.setDesulfConversionRate(new BigDecimal("0.95"));
        request.setPurchasedElectricity(new BigDecimal("5000"));
        request.setElectricityEmissionFactor(new BigDecimal("0.5703"));
        return request;
    }

    private Map<String, String> standardGridValues() {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("gridEmissionFactor", "0.5703");
        values.put("generationVolume", "42000");
        values.put("importedElectricity", "0");
        values.put("exportedElectricity", "0");
        values.put("soldElectricity", "36000");
        values.put("recCapacity", "0");
        values.put("recRecovery", "0");
        values.put("repCapacity", "30");
        values.put("repRecovery", "0");
        values.put("reportingYear", "2024");
        values.put("enterpriseName", "测试电网企业");
        values.put("outputQuantity", "42000");
        return values;
    }

    /**
     * 在生成的标准模板里填入一行数据（数据从 POI 索引 3 / Excel 第 4 行开始）。
     */
    private byte[] fillTemplate(TemplateType type, Map<String, String> values) throws IOException {
        byte[] base = TemplateGenerator.generate(type);
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(base));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.getSheetAt(0);
            List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(type);
            int dataRowIndex = TemplateFieldRegistry.dataStartRow();
            Row dataRow = sheet.getRow(dataRowIndex);
            if (dataRow == null) {
                dataRow = sheet.createRow(dataRowIndex);
            }
            for (int i = 0; i < fields.size(); i++) {
                String value = values.get(fields.get(i).key());
                if (value != null) {
                    dataRow.createCell(i).setCellValue(value);
                }
            }
            workbook.write(out);
            return out.toByteArray();
        }
    }

    /**
     * 交换两列（表头 / 中文名 / 示例 / 数据一起换），模拟企业调整列顺序。
     */
    private byte[] swapColumns(byte[] source, int firstColumn, int secondColumn) throws IOException {
        DataFormatter formatter = new DataFormatter();
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(source));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.getSheetAt(0);
            for (int r = 0; r <= TemplateFieldRegistry.dataStartRow(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) {
                    continue;
                }
                Cell first = row.getCell(firstColumn);
                Cell second = row.getCell(secondColumn);
                String firstValue = first == null ? "" : formatter.formatCellValue(first);
                String secondValue = second == null ? "" : formatter.formatCellValue(second);
                row.createCell(firstColumn).setCellValue(secondValue);
                row.createCell(secondColumn).setCellValue(firstValue);
            }
            workbook.write(out);
            return out.toByteArray();
        }
    }

    private MockMultipartFile xlsxFile(byte[] bytes) {
        return new MockMultipartFile("file", "carbon-template.xlsx", XLSX_MIME, bytes);
    }

    private static void assertScale4(BigDecimal expected, BigDecimal actual, String label) {
        BigDecimal normalizedExpected = expected.setScale(SCALE, ROUNDING);
        BigDecimal normalizedActual = actual.setScale(SCALE, ROUNDING);
        assertEquals(0, normalizedExpected.compareTo(normalizedActual),
                label + " 不一致: expected=" + normalizedExpected + ", actual=" + normalizedActual);
    }

    // ==================== 导出带参模板 ====================

    @Test
    @DisplayName("exportReportExcel: 企业用户导出本企业发电报告成功，Sheet1包含真实参数")
    void exportReportExcel_enterpriseOwnsReport_success() throws IOException {
        JwtUserDetails enterpriseUser = JwtUserDetails.builder()
                .userId(101L)
                .roles(List.of("ENTERPRISE"))
                .enterpriseId(10L)
                .build();

        Enterprise enterprise = Enterprise.builder()
                .userId(101L)
                .enterpriseName("华东火电一厂")
                .build();
        enterprise.setId(10L);

        String emissionData = "{\"nationalStandardInputs\":{\"templateType\":\"POWGEN_25\",\"rawCoalFc\":10000.0,\"rawCoalNcv\":20908.0,\"rawCoalCc\":27.84,\"rawCoalOf\":0.98,\"reportingYear\":2024,\"enterpriseName\":\"华东火电一厂\",\"outputQuantity\":45000.0}}";

        CarbonReport report = CarbonReport.builder()
                .reportNo("CR-2024-001")
                .enterpriseId(10L)
                .periodYear(2024)
                .emissionData(emissionData)
                .build();
        report.setId(1L);

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(report));
        when(enterpriseRepository.findByUserId(101L)).thenReturn(Optional.of(enterprise));

        byte[] bytes = service.exportReportExcel(enterpriseUser, 1L);
        assertNotNull(bytes);

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Sheet sheet = workbook.getSheetAt(0);
            Row dataRow = sheet.getRow(TemplateFieldRegistry.dataStartRow());
            assertNotNull(dataRow);
            DataFormatter formatter = new DataFormatter();
            assertEquals("10000", formatter.formatCellValue(dataRow.getCell(0)));
            assertEquals("20908", formatter.formatCellValue(dataRow.getCell(1)));
        }
    }

    @Test
    @DisplayName("exportReportExcel: 企业用户尝试导出其他企业报告抛出 AuthorizationException (403 阻断)")
    void exportReportExcel_crossEnterprise_throwsAuthorizationException() {
        JwtUserDetails enterpriseUser = JwtUserDetails.builder()
                .userId(101L)
                .roles(List.of("ENTERPRISE"))
                .enterpriseId(10L)
                .build();

        Enterprise enterprise = Enterprise.builder()
                .userId(101L)
                .enterpriseName("华东火电一厂")
                .build();
        enterprise.setId(10L);

        CarbonReport otherEnterpriseReport = CarbonReport.builder()
                .reportNo("CR-2024-002")
                .enterpriseId(99L)
                .periodYear(2024)
                .emissionData("{}")
                .build();
        otherEnterpriseReport.setId(2L);

        when(carbonReportRepository.findByIdAndDeletedFalse(2L)).thenReturn(Optional.of(otherEnterpriseReport));
        when(enterpriseRepository.findByUserId(101L)).thenReturn(Optional.of(enterprise));

        AuthorizationException ex = assertThrows(AuthorizationException.class,
                () -> service.exportReportExcel(enterpriseUser, 2L));
        assertEquals("无权导出其他企业的碳报告", ex.getMessage());
    }

    @Test
    @DisplayName("exportReportExcel: 审核员角色可跨企业导出报告")
    void exportReportExcel_reviewerCanExportAnyReport() {
        JwtUserDetails reviewerUser = JwtUserDetails.builder()
                .userId(201L)
                .roles(List.of("REVIEWER"))
                .build();

        // 本用例的语义是「授权」（审核员可跨企业导出），不是「模板判定」。
        // 因此夹具必须带 templateType：两数报告（无 templateType）现在会被 REQ-S5-01 的
        // 导出守卫拒绝，若这里仍写 "{}" 就把授权用例偷换成了拒绝用例，丢掉原有覆盖。
        CarbonReport report = CarbonReport.builder()
                .reportNo("CR-2024-003")
                .enterpriseId(99L)
                .periodYear(2024)
                .emissionData("{\"nationalStandardInputs\":{\"templateType\":\"POWGEN_25\"}}")
                .build();
        report.setId(3L);

        when(carbonReportRepository.findByIdAndDeletedFalse(3L)).thenReturn(Optional.of(report));

        byte[] bytes = service.exportReportExcel(reviewerUser, 3L);
        assertNotNull(bytes);
    }

    // ==================== REQ-S5-01：两数报告导出显式拒绝 ====================

    @Test
    @DisplayName("REQ-S5-01：两数报告（无 templateType）导出抛出 3003 且文案明确拒绝")
    void exportReportExcel_twoNumberReport_throwsDataFormatError() {
        JwtUserDetails reviewerUser = JwtUserDetails.builder()
                .userId(201L)
                .roles(List.of("REVIEWER"))
                .build();

        // 真实两数载荷形状：两个标量 + 电网因子三要素，没有 templateType。
        CarbonReport twoNumberReport = CarbonReport.builder()
                .reportNo("CR-2024-TWO")
                .enterpriseId(99L)
                .periodYear(2024)
                .emissionData("{\"scope1\":2000,\"scope2\":24000,\"desulf\":0,"
                        + "\"nationalStandardInputs\":{\"gridEmissionFactor\":0.5703,"
                        + "\"gridFactorYear\":2022,\"gridFactorSource\":\"生态环境部通知\"}}")
                .build();
        twoNumberReport.setId(4L);

        when(carbonReportRepository.findByIdAndDeletedFalse(4L)).thenReturn(Optional.of(twoNumberReport));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> service.exportReportExcel(reviewerUser, 4L));

        assertEquals(ErrorCode.DATA_FORMAT_ERROR, ex.getCode().intValue(),
                "两数报告导出的业务码必须是 3003，实际: " + ex.getCode());
        assertTrue(ex.getMessage().contains("不是通过国标参数模板填报的"),
                "拒绝文案必须写明未使用国标参数模板，实际: " + ex.getMessage());
    }

    @Test
    @DisplayName("REQ-S5-01：emissionData 为空 / \"{}\" / 非法 JSON 时同样拒绝导出，不兜底 POWGEN_25")
    void exportReportExcel_noTemplateMetadata_alwaysRejected() {
        JwtUserDetails reviewerUser = JwtUserDetails.builder()
                .userId(201L)
                .roles(List.of("REVIEWER"))
                .build();

        List<String> payloads = Arrays.asList(null, "", "{}",
                "{\"scope1\":2000,\"scope2\":24000}",
                "{\"nationalStandardInputs\":{}}",
                "{\"nationalStandardInputs\":{\"templateType\":\"\"}}",
                "not-a-json");
        long reportId = 10L;
        for (String payload : payloads) {
            CarbonReport report = CarbonReport.builder()
                    .reportNo("CR-NO-TEMPLATE-" + reportId)
                    .enterpriseId(99L)
                    .periodYear(2024)
                    .emissionData(payload)
                    .build();
            report.setId(reportId);
            when(carbonReportRepository.findByIdAndDeletedFalse(reportId)).thenReturn(Optional.of(report));

            long id = reportId;
            CarbonException ex = assertThrows(CarbonException.class,
                    () -> service.exportReportExcel(reviewerUser, id),
                    "载荷 " + payload + " 不得被兜底成 POWGEN_25 导出全空表");
            assertEquals(ErrorCode.DATA_FORMAT_ERROR, ex.getCode().intValue());
            assertTrue(ex.getMessage().contains("不是通过国标参数模板填报的"),
                    "载荷 " + payload + " 的拒绝文案不对，实际: " + ex.getMessage());
            reportId++;
        }
    }

    @Test
    @DisplayName("REQ-S5-01：声明了未知 templateType → 仍报 3003，不被当作「没用国标模板」")
    void exportReportExcel_unknownTemplateType_stillRejectedAsInvalidType() {
        JwtUserDetails reviewerUser = JwtUserDetails.builder()
                .userId(201L)
                .roles(List.of("REVIEWER"))
                .build();

        CarbonReport report = CarbonReport.builder()
                .reportNo("CR-2024-BAD")
                .enterpriseId(99L)
                .periodYear(2024)
                .emissionData("{\"nationalStandardInputs\":{\"templateType\":\"NUCLEAR_99\"}}")
                .build();
        report.setId(5L);
        when(carbonReportRepository.findByIdAndDeletedFalse(5L)).thenReturn(Optional.of(report));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> service.exportReportExcel(reviewerUser, 5L));

        assertEquals(ErrorCode.DATA_FORMAT_ERROR, ex.getCode().intValue());
        assertTrue(ex.getMessage().contains("不支持模板类型"),
                "「声明了但不认识」是数据损坏，不能误报成「没用国标模板」，实际: " + ex.getMessage());
        assertFalse(ex.getMessage().contains("不是通过国标参数模板填报的"),
                "未知 templateType 不应走两数拒绝分支，实际: " + ex.getMessage());
    }

    @Test
    @DisplayName("REQ-S5-01：历史 9 参电网报告（POWERGRID_9）导出不受守卫影响")
    void exportReportExcel_powerGridReport_stillExports() {
        JwtUserDetails reviewerUser = JwtUserDetails.builder()
                .userId(201L)
                .roles(List.of("REVIEWER"))
                .build();

        CarbonReport report = CarbonReport.builder()
                .reportNo("CR-2024-GRID")
                .enterpriseId(99L)
                .periodYear(2024)
                .emissionData("{\"nationalStandardInputs\":{\"templateType\":\"POWERGRID_9\","
                        + "\"gridEmissionFactor\":0.5703,\"generationVolume\":42000,"
                        + "\"importedElectricity\":0,\"exportedElectricity\":0,"
                        + "\"soldElectricity\":36000,\"recCapacity\":0,\"recRecovery\":0,"
                        + "\"repCapacity\":30,\"repRecovery\":0,"
                        + "\"reportingYear\":2024,\"enterpriseName\":\"华东电网\"}}")
                .build();
        report.setId(6L);
        when(carbonReportRepository.findByIdAndDeletedFalse(6L)).thenReturn(Optional.of(report));

        byte[] bytes = service.exportReportExcel(reviewerUser, 6L);

        assertNotNull(bytes);
        assertTrue(bytes.length > 0, "9 参报告必须仍能导出");
    }
}