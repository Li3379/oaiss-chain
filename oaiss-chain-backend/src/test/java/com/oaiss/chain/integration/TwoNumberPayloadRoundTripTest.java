package com.oaiss.chain.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.H2IntegrationTest;
import com.oaiss.chain.dto.CarbonReportRequest;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.dto.PowerGenerationCalculationResponse;
import com.oaiss.chain.dto.SignatureResult;
import com.oaiss.chain.dto.TemplatePreviewResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.User;
import com.oaiss.chain.excel.EmissionDataMapper;
import com.oaiss.chain.excel.TemplateField;
import com.oaiss.chain.excel.TemplateFieldRegistry;
import com.oaiss.chain.excel.TemplateGenerator;
import com.oaiss.chain.excel.TemplateParser;
import com.oaiss.chain.excel.TemplateType;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.UserRepository;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.CarbonService;
import com.oaiss.chain.service.CarbonTemplateService;
import com.oaiss.chain.service.DigitalSignatureService;
import com.oaiss.chain.service.PowerGenerationFormulaService;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 「两数载荷 → 真实 H2 落库 → 详情读回」的集成证明（REQ-S1-01 / REQ-S1-03 / REQ-S1-04）。
 *
 * <p><b>为什么必须有这一层：</b>{@code CarbonTwoNumberPayloadTest}（19-01）抓的是
 * {@code save} 的入参再回灌 mock，它证明的是<b>内存对象</b>。列映射错位
 * （例如 {@code scope2_emission} 写进了 {@code scope1_emission}）时那些用例全绿，
 * 而线上每一份报告的三列都是 0。本类用 {@code @SpringBootTest} + 真实 JPA 映射 +
 * 真实 H2 列，把「落库」与「读回」分别断言一次。
 *
 * <p><b>为什么不需要 mock {@code CarbonService}：</b>那会退化成 19-01 已覆盖的单元断言，
 * 本计划要证明的恰恰是服务之下那一层（{@code carbon_report} 的真实列与 JSON 列）。
 *
 * <p><b>为什么本类不挂 {@code deleteAll()} 清理链</b>（与 {@code BusinessScenarioTest} 的
 * 刻意区别，四条理由）：
 * <ol>
 *   <li>{@code BusinessScenarioTest} 能一路 {@code carbonReportRepository.deleteAll()} →
 *       … → {@code userRepository.deleteAll()}，是因为它同时装配了那串共 13 个仓储。
 *       本类只装配 {@code UserRepository} / {@code EnterpriseRepository} /
 *       {@code CarbonReportRepository} / {@code CarbonService} / {@code DigitalSignatureService}。
 *       照搬删除链就得为「清理」再注入七八个用不到的仓储，依赖清单被清理逻辑绑架。</li>
 *   <li>test profile 是 {@code jdbc:h2:mem:testdb;DB_CLOSE_DELAY=-1} + {@code ddl-auto: create-drop}，
 *       <b>同一个 Spring 上下文里的所有测试类共享一个库</b>。即便只清自己这四张表，
 *       也清不掉别的类留下的行——「清了一半」最容易让人误以为隔离已成立。</li>
 *   <li>正确性不依赖删除：{@code uk_user_username} / {@code uk_enterprise_credit_code} /
 *       {@code Enterprise.userId} 三个唯一约束由「逐用例新标识符」满足；
 *       {@code uk_report_period} 含 {@code enterprise_id}，每条用例都是新企业，天然不撞。</li>
 *   <li>因此断言一律以本用例创建的 {@code enterprise.id} 与 jwt 为作用域
 *       （{@code carbonReportRepository.findByIdAndDeletedFalse(id)}、
 *       {@code carbonService.getReport(jwt, id)}），<b>禁止</b>写「总数 / 列表长度 /
 *       全表第一条」这类跨用例判据。</li>
 * </ol>
 *
 * <p><b>跨计划依赖：</b>本类的两数载荷只带因子三要素（{@code gridEmissionFactor} /
 * {@code gridFactorYear} / {@code gridFactorSource}），<b>不带</b> {@code templateType}。
 * 这依赖 19-01 Task 3 已把 {@code assertMagnitudeInRange} 改成「无量级窗口键 → 放行」；
 * 若该分流被拆掉，本类会在第一步抛 3003。带上 {@code templateType} 就不是两数载荷的真实形状了。
 */
class TwoNumberPayloadRoundTripTest extends H2IntegrationTest {

    /**
     * 逐用例递增的序号：{@code User.username}、{@code Enterprise.creditCode}、
     * {@code Enterprise.userId} 三处唯一约束都靠它满足。
     *
     * <p>固定值（如 {@code roundtrip-ent-01} + 固定 18 位信用代码）在第二个用例起必撞唯一键，
     * 而 {@code @BeforeEach} 每个用例都跑一次——本类最终共四条用例。
     */
    private static final AtomicInteger SEQ = new AtomicInteger();

    /** 因子三要素：与 D-19-04 裁决的字段名和取值逐字一致。 */
    private static final String FACTOR_TRIO =
            "\"gridEmissionFactor\":0.5703,"
                    + "\"gridFactorYear\":2022,"
                    + "\"gridFactorSource\":\"生态环境部 2023-02-04 通知（环办气候函）\"";

    /** 两数载荷：两个标量 + 因子三要素，无 templateType、无 dataSource。 */
    private static final String TWO_NUMBER_EMISSION_DATA =
            "{\"scope1\":2000,\"scope2\":24000,\"desulf\":0,"
                    + "\"nationalStandardInputs\":{" + FACTOR_TRIO + "}}";

    /** 带数据来源声明的两数载荷：凭证含全角括号与连字符，是最易被清洗/截断的样本。 */
    private static final String DATA_SOURCE_EMISSION_DATA =
            "{\"scope1\":2000,\"scope2\":24000,"
                    + "\"dataSource\":{\"type\":\"THIRD_PARTY_REPORT\","
                    + "\"voucherNo\":\"晋环核告〔2026〕-0123\","
                    + "\"issuer\":\"山西省生态环境厅\","
                    + "\"issuedOn\":\"2026-03-15\"}}";

    private static final String DATA_SOURCE_VOUCHER_NO = "晋环核告〔2026〕-0123";

    /**
     * 存量 25 参载荷：{@code nationalStandardInputs} 齐全、{@code templateType=POWGEN_25}、
     * 无 {@code dataSource}。预期 total = 2091.3 + 2851.5 = 4942.8。
     */
    private static final String LEGACY_25_PARAM_EMISSION_DATA =
            "{\"scope1\":[{\"name\":\"原煤\",\"activity_data\":1000,\"emission_factor\":2.0913}],"
                    + "\"scope2\":[{\"name\":\"净购入电力\",\"activity_data\":5000,\"emission_factor\":0.5703}],"
                    + "\"nationalStandardInputs\":{"
                    + "\"templateType\":\"POWGEN_25\","
                    + "\"rawCoalFc\":1000,\"rawCoalNcv\":20908,\"rawCoalCc\":27.84,\"rawCoalOf\":0.98,"
                    + "\"cleanedCoalFc\":0,\"cleanedCoalNcv\":0,\"cleanedCoalCc\":0,\"cleanedCoalOf\":0,"
                    + "\"otherWashedCoalFc\":0,\"otherWashedCoalNcv\":0,\"otherWashedCoalCc\":0,\"otherWashedCoalOf\":0,"
                    + "\"briquetteFc\":0,\"briquetteNcv\":0,\"briquetteCc\":0,\"briquetteOf\":0,"
                    + "\"otherCoalFc\":0,\"otherCoalNcv\":0,\"otherCoalCc\":0,\"otherCoalOf\":0,"
                    + "\"purchasedElectricity\":5000,\"electricityEmissionFactor\":0.5703,"
                    + "\"desulfEmissionFactor\":0.44,\"desulfConversionRate\":0.95"
                    + "}}";

    private static final BigDecimal LEGACY_EXPECTED_TOTAL = new BigDecimal("4942.8");

    private static final BigDecimal EXPECTED_TOTAL = new BigDecimal("26000");
    private static final BigDecimal EXPECTED_SCOPE1 = new BigDecimal("2000");
    private static final BigDecimal EXPECTED_SCOPE2 = new BigDecimal("24000");

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private UserRepository userRepository;
    @Autowired private EnterpriseRepository enterpriseRepository;
    @Autowired private CarbonReportRepository carbonReportRepository;
    @Autowired private CarbonService carbonService;
    @Autowired private DigitalSignatureService digitalSignatureService;
    @Autowired private CarbonTemplateService carbonTemplateService;
    @Autowired private PowerGenerationFormulaService powerGenerationFormulaService;
    @Autowired private ObjectMapper objectMapper;

    /** xlsx 的标准 MIME，与 {@code ImportFileGuard} 的允许集合一致。 */
    private static final String XLSX_MIME =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private User enterpriseUser;
    private Enterprise enterprise;
    private JwtUserDetails jwt;

    @BeforeEach
    void setUp() {
        int n = SEQ.incrementAndGet();
        // 三个唯一列（username / creditCode / userId）都由 n 派生；phone 留空，
        // 多行 NULL 不触发唯一约束（H2 与 MySQL 同语义）。
        enterpriseUser = userRepository.save(User.builder()
                .username("roundtrip-ent-" + n)
                .password("not-used-by-this-test")
                .realName("RoundTrip " + n)
                .userType(1)
                .status(1)
                .build());

        enterprise = enterpriseRepository.save(Enterprise.builder()
                .userId(enterpriseUser.getId())
                .enterpriseName("RoundTrip Enterprise " + n)
                // 恰好 18 位且逐用例不同，满足 credit_code 的 length=18 + unique
                .creditCode(String.format("%018d", n))
                .certStatus(1)
                .industry("Power")
                .build());

        jwt = JwtUserDetails.builder()
                .userId(enterpriseUser.getId())
                .username(enterpriseUser.getUsername())
                .userType(1)
                .roles(List.of("ENTERPRISE"))
                .enterpriseId(enterprise.getId())
                .build();
    }

    // ==================== Task 1：两数载荷真实落库，从数据库读回 ====================

    @Test
    @DisplayName("两数载荷落库后，四列与载荷原文从数据库重新读回均正确")
    void twoNumberPayload_persistsAndReadsBackFromDatabase() {
        CarbonReportRequest request = twoNumberRequest("2026-Q1", "两数往返", 2026, 1);
        request.setEmissionData(TWO_NUMBER_EMISSION_DATA);

        CarbonReportResponse created = carbonService.createReport(jwt, request);
        assertNotNull(created.getId());

        // 刻意丢掉 createReport 的返回值、按 id 从数据库重新取实体：
        // 复用内存对象无法证明列映射正确（T-19-25）。
        CarbonReport fromDb = carbonReportRepository.findByIdAndDeletedFalse(created.getId())
                .orElseThrow(() -> new AssertionError("报告未真实落库: id=" + created.getId()));

        assertEquals(0, EXPECTED_TOTAL.compareTo(fromDb.getTotalEmission()),
                "total_emission 应从数据库读回 26000，实际: " + fromDb.getTotalEmission());
        assertEquals(0, EXPECTED_SCOPE1.compareTo(fromDb.getScope1Emission()),
                "scope1_emission 应从数据库读回 2000，实际: " + fromDb.getScope1Emission());
        assertEquals(0, EXPECTED_SCOPE2.compareTo(fromDb.getScope2Emission()),
                "scope2_emission 应从数据库读回 24000，实际: " + fromDb.getScope2Emission());
        assertEquals(0, BigDecimal.ZERO.compareTo(fromDb.getScope3Emission()),
                "scope3_emission 应为 0，实际: " + fromDb.getScope3Emission());
        // JSON 列不得被截断或清洗：原文逐字相等
        assertEquals(TWO_NUMBER_EMISSION_DATA, fromDb.getEmissionData(),
                "emission_data 列应逐字保留载荷原文");
    }

    // ==================== Task 2：详情路径读回 + dataSource 持久化 ====================

    @Test
    @DisplayName("详情路径三列与库内一致，有产量无基准时判为 INTENSITY_NO_BENCHMARK")
    void getReport_readsBackSameTotalsAndReportsNoBenchmark() throws Exception {
        CarbonReportRequest request = twoNumberRequest("2026-Q1", "详情读回", 2026, 1);
        request.setEmissionData(TWO_NUMBER_EMISSION_DATA);
        // 必须给产量：EmissionIntensitySanity.assess 先判 outputQuantity 为 null/非正 → UNAVAILABLE，
        // 早于「基准值缺失 → NO_BENCHMARK」。不设产量时 NO_BENCHMARK 断言不可达。
        request.setOutputQuantity(new BigDecimal("30000"));
        request.setUnitType("I");

        CarbonReportResponse created = carbonService.createReport(jwt, request);

        // 走生产详情入口（含归属校验、验签、强度后置填充）
        CarbonReportResponse detail = carbonService.getReport(jwt, created.getId());

        assertEquals(0, EXPECTED_TOTAL.compareTo(detail.getTotalEmission()));
        assertEquals(0, EXPECTED_SCOPE1.compareTo(detail.getScope1Emission()));
        assertEquals(0, EXPECTED_SCOPE2.compareTo(detail.getScope2Emission()),
                "详情响应的 scope2Emission 不应为 0/null");

        JsonNode parsed = JSON.readTree(detail.getEmissionData());
        assertEquals(2022, parsed.path("nationalStandardInputs").path("gridFactorYear").asInt(),
                "因子年度应可从详情返回的载荷解析为 2022");
        assertEquals(0, new BigDecimal("0.5703")
                        .compareTo(parsed.path("nationalStandardInputs").path("gridEmissionFactor").decimalValue()),
                "因子取值应为 0.5703");

        // H2 是 create-drop 且本类不写 industry_benchmark：有产量、无基准 → NO_BENCHMARK
        assertEquals(Boolean.FALSE, detail.getIntensityAssessable());
        assertEquals("INTENSITY_NO_BENCHMARK", detail.getIntensityCode());
        assertNull(detail.getIntensityTco2PerMwh(), "不可评估时强度值必须为 null");
    }

    @Test
    @DisplayName("dataSource 四字段经真实 JSON 列往返不失真（含全角括号与连字符）")
    void dataSource_survivesRealJsonColumn() throws Exception {
        CarbonReportRequest request = twoNumberRequest("2026-Q2", "来源声明往返", 2026, 2);
        request.setEmissionData(DATA_SOURCE_EMISSION_DATA);

        CarbonReportResponse created = carbonService.createReport(jwt, request);

        CarbonReport fromDb = carbonReportRepository.findByIdAndDeletedFalse(created.getId())
                .orElseThrow(() -> new AssertionError("报告未真实落库: id=" + created.getId()));

        JsonNode dataSource = JSON.readTree(fromDb.getEmissionData()).path("dataSource");
        assertFalse(dataSource.isMissingNode(), "dataSource 必须在 JSON 列中存活");
        assertEquals("THIRD_PARTY_REPORT", dataSource.path("type").asText());
        assertEquals(DATA_SOURCE_VOUCHER_NO, dataSource.path("voucherNo").asText(),
                "凭证编号含全角括号与连字符，不得被清洗或转义");
        assertEquals("山西省生态环境厅", dataSource.path("issuer").asText());
        assertEquals("2026-03-15", dataSource.path("issuedOn").asText());
    }

    // ==================== Task 3：存量 25 参报告兼容 ====================

    @Test
    @DisplayName("存量 25 参报告仍可创建，且生产验签被双向钉在 emissionData 原文上")
    void legacy25ParamReport_stillCreatesAndProductionVerifierUsesRawEmissionData() {
        CarbonReportRequest request = twoNumberRequest("2025-Q4", "存量 25 参报告", 2025, 4);
        request.setEmissionData(LEGACY_25_PARAM_EMISSION_DATA);
        // 刻意不设 outputQuantity / unitType：这正是存量报告的形态
        CarbonReportResponse created = carbonService.createReport(jwt, request);

        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(created.getId())
                .orElseThrow(() -> new AssertionError("存量报告未能落库: id=" + created.getId()));

        assertTrue(LEGACY_EXPECTED_TOTAL.subtract(report.getTotalEmission()).abs()
                        .compareTo(new BigDecimal("0.01")) < 0,
                "存量报告 total_emission 应约等于 4942.8，实际: " + report.getTotalEmission());
        assertNull(report.getOutputQuantity(), "存量报告不应有产量");
        assertNull(report.getUnitType(), "存量报告不应有机组类别");

        // 真实密钥：test profile 的 RSA_KEK 已在 application-test.yml 配好，
        // BusinessScenarioTest 同 profile 已跑通；此处不设降级分支。
        digitalSignatureService.generateKeyPair(enterpriseUser.getId());

        // ---- 负向：把「三段包裹载荷」签上，生产验签必须判 false ----
        //
        // 为什么这样才算 fail-signal：signaturePayload 是包级可见，本测试在 integration 包
        // 调不到；而「自己把 emissionData 传给 signReport 再调 verifySignature」恒为 true，
        // 无论 signaturePayload 写了什么——那是一条不可能失败的断言。因此这里签的是
        // 「若守卫退化成无条件包裹，生产端会用来验签的那份字符串」，再看生产入口的结论。
        String wrappedPayload = "{\"emissionData\":" + LEGACY_25_PARAM_EMISSION_DATA
                + ",\"outputQuantity\":null,\"unitType\":null}";
        SignatureResult wrappedSignature = digitalSignatureService.signReport(
                enterpriseUser.getId(), wrappedPayload);
        assertNotNull(wrappedSignature.getSignature());

        report.setSignatureData(wrappedSignature.getSignature());
        carbonReportRepository.save(report);

        assertEquals(Boolean.FALSE, carbonService.getReport(jwt, report.getId()).getSignatureValid(),
                "签在三段包裹载荷上的签名，生产验签必须为 false"
                        + "（为 true 说明 signaturePayload 对存量报告也做了包裹）");

        // ---- 正向：把 emissionData 原文签上，生产验签必须判 true ----
        SignatureResult rawSignature = digitalSignatureService.signReport(
                enterpriseUser.getId(), LEGACY_25_PARAM_EMISSION_DATA);
        assertNotNull(rawSignature.getSignature());

        report.setSignatureData(rawSignature.getSignature());
        carbonReportRepository.save(report);

        assertEquals(Boolean.TRUE, carbonService.getReport(jwt, report.getId()).getSignatureValid(),
                "签在 emissionData 原文上的签名，生产验签必须为 true"
                        + "（不为 true 说明存量报告的签名载荷被改了，哪怕只追加一个键）");
    }

    // ==================== REQ-S5-01：导出拒绝与导出→导入往返守恒 ====================

    @Test
    @DisplayName("REQ-S5-01: 存量 25 参报告导出 Excel 并重新导入解析，totalEmission 保持一致")
    void exportImportRoundTrip_preservesTotal() throws Exception {
        // ---- 1. 用同一份参数经真实公式生成载荷：库侧 totalEmission 与参数相容 ----
        //
        // 关键约束（计划 Task 3 一.1）：绝不能手写与参数不相容的 scope 数组。
        // 手工按 emission_factor 写出的 scope1 与「导出→重导入」按国标公式算出的值
        // 会相差 0.3 t 量级，远超本用例 0.0001 的容差 —— 那样断言在构造上不可能通过。
        PowerGenerationCalculationRequest formulaRequest = new PowerGenerationCalculationRequest();
        formulaRequest.setReportingYear(2024);
        formulaRequest.setEnterpriseName("往返守恒火电厂");
        formulaRequest.setRawCoalFc(new BigDecimal("10000"));
        formulaRequest.setRawCoalNcv(new BigDecimal("20908"));
        formulaRequest.setRawCoalCc(new BigDecimal("27.84"));
        formulaRequest.setRawCoalOf(new BigDecimal("0.98"));
        formulaRequest.setPurchasedElectricity(new BigDecimal("5000"));
        formulaRequest.setElectricityEmissionFactor(new BigDecimal("0.5703"));
        PowerGenerationCalculationResponse formulaResponse =
                powerGenerationFormulaService.calculate(formulaRequest);
        String emissionData = EmissionDataMapper.mapPowerGeneration(
                formulaRequest, formulaResponse, objectMapper, new BigDecimal("45000"));

        CarbonReportRequest createRequest = twoNumberRequest("2024-Q4", "存量 25 参导出往返", 2024, 4);
        createRequest.setEmissionData(emissionData);
        createRequest.setOutputQuantity(new BigDecimal("45000"));
        CarbonReportResponse created = carbonService.createReport(jwt, createRequest);

        CarbonReport beforeExport = carbonReportRepository
                .findByIdAndDeletedFalse(created.getId())
                .orElseThrow(() -> new AssertionError("存量报告未落库: id=" + created.getId()));
        BigDecimal totalBefore = beforeExport.getTotalEmission();
        assertTrue(totalBefore.compareTo(BigDecimal.ZERO) > 0,
                "前置条件：存量报告总量必须为正，否则往返守恒无意义，实际: " + totalBefore);

        // ---- 2. 导出（这一半必须真的产出 xlsx，不能被两数守卫拦下） ----
        byte[] xlsx = carbonTemplateService.exportReportExcel(jwt, beforeExport.getId());
        assertNotNull(xlsx, "存量 25 参报告必须能导出 Excel");
        assertTrue(xlsx.length > 0, "导出的 xlsx 不能为空字节");

        // ---- 3. 把导出的字节流重新导入（走生产预览入口） ----
        TemplatePreviewResponse preview = carbonTemplateService.importAndPreview(
                new MockMultipartFile("file", "roundtrip.xlsx", XLSX_MIME, xlsx));

        assertTrue(preview.isValid(),
                "导出的模板必须可再导入且校验通过，实际错误: " + preview.getErrors());
        assertEquals("POWGEN_25", preview.getTemplateType());

        // ---- 4. 往返守恒：差额绝对值 < 0.0001 ----
        BigDecimal totalAfter = preview.getTotalEmission();
        assertNotNull(totalAfter, "往返后必须算出总量");
        assertTrue(totalBefore.subtract(totalAfter).abs()
                        .compareTo(new BigDecimal("0.0001")) < 0,
                "导出→导入往返后 totalEmission 必须守恒：导出前=" + totalBefore
                        + "，往返后=" + totalAfter);
    }

    @Test
    @DisplayName("REQ-S5-01: 两数报告调用 exportReportExcel 抛出 DATA_FORMAT_ERROR 阻断")
    void twoNumberReportExport_rejected() {
        CarbonReportRequest request = twoNumberRequest("2026-Q3", "两数导出应被拒", 2026, 3);
        request.setEmissionData(TWO_NUMBER_EMISSION_DATA);
        CarbonReportResponse created = carbonService.createReport(jwt, request);

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonTemplateService.exportReportExcel(jwt, created.getId()));

        assertEquals(3003, ex.getCode().intValue(),
                "两数报告导出的业务码必须是 3003（DATA_FORMAT_ERROR），实际: " + ex.getCode());
        assertTrue(ex.getMessage().contains("本报告未使用国标参数模板"),
                "拒绝文案必须明确指向「未使用国标参数模板」，实际: " + ex.getMessage());
    }

    @Test
    @DisplayName("REQ-S5-01: 全空参数表格导入重算被拒，杜绝归零风险")
    void blankExcelImport_rejected() {
        // 只有元数据（年份 + 企业名）、25 项核算参数全空 —— 这正是两数报告被旧实现
        // 导出后再导入的形状，旧行为是 valid=true 且 totalEmission=0.0000。
        byte[] blankExcel = powgenTemplateWithOnlyMetadata();

        TemplatePreviewResponse preview = carbonTemplateService.importAndPreview(
                new MockMultipartFile("file", "blank.xlsx", XLSX_MIME, blankExcel));

        assertFalse(preview.isValid(), "全空核算参数表必须被判为不合法");
        assertNull(preview.getTotalEmission(),
                "不合法预览不得带出总量（否则就是 0.0000 的假成功）");
        assertTrue(preview.getErrors().stream()
                        .anyMatch(error -> TemplateParser.CODE_ALL_PARAMETERS_BLANK
                                .equals(error.errorCode())),
                "必须报 import.allParametersBlank，实际: " + preview.getErrors());
    }

    // ==================== helpers ====================

    /** 用系统自己的生成器造模板，只填年份与企业名，25 项核算参数保持全空。 */
    private static byte[] powgenTemplateWithOnlyMetadata() {
        byte[] base = TemplateGenerator.generate(TemplateType.POWGEN_25);
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(base));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.getSheetAt(0);
            Row dataRow = sheet.createRow(TemplateFieldRegistry.dataStartRow());
            List<TemplateField> fields = TemplateFieldRegistry.fieldsOf(TemplateType.POWGEN_25);
            for (int i = 0; i < fields.size(); i++) {
                String key = fields.get(i).key();
                if ("reportingYear".equals(key)) {
                    dataRow.createCell(i).setCellValue("2024");
                } else if ("enterpriseName".equals(key)) {
                    dataRow.createCell(i).setCellValue("全空参数测试企业");
                }
            }
            workbook.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("测试 workbook 构造失败", e);
        }
    }

    private CarbonReportRequest twoNumberRequest(String accountingPeriod, String title,
                                                 int periodYear, int periodQuarter) {
        CarbonReportRequest request = new CarbonReportRequest();
        request.setAccountingPeriod(accountingPeriod);
        request.setTitle(title);
        request.setReportType(1);
        request.setPeriodYear(periodYear);
        request.setPeriodQuarter(periodQuarter);
        return request;
    }
}
