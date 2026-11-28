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
import com.oaiss.chain.service.BlockchainServicePort;
import com.oaiss.chain.service.CarbonService;
import com.oaiss.chain.service.CarbonTemplateService;
import com.oaiss.chain.service.ChainReconciliationService;
import com.oaiss.chain.service.DigitalSignatureService;
import com.oaiss.chain.service.PowerGenerationFormulaService;
import com.oaiss.chain.service.ReportLedgerRef;
import com.oaiss.chain.util.EmissionDataValidator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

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
    @Autowired private ChainReconciliationService chainReconciliationService;
    @Autowired private ObjectMapper objectMapper;

    /**
     * 替换 test profile 的 {@code MockBlockchainService}（{@code queryReportSnapshot} 恒 null）。
     *
     * <p>{@code @MockBean} 会让本类拥有独立的 Spring 上下文缓存键（与其它
     * {@code H2IntegrationTest} 家族不共享上下文），代价是本类首次启动多花一次上下文启动时间；
     * 换来的是「链上对账判 MATCHED」这条路在测试里真实可达。
     * 不替换的话该断言只会永远看到 {@code MISSING_ON_CHAIN}，写了等于没写。</p>
     *
     * <p>只有对账那一条用例会 stub 它；其余用例只用到 {@code commitReportSnapshot}
     * 等未 stub 的方法（Mockito 默认返回 null，与 MockBlockchainService 的语义一致）。</p>
     */
    @MockBean private BlockchainServicePort blockchainService;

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
        assertTrue(ex.getMessage().contains("不是通过国标参数模板填报的"),
                "拒绝文案必须说明「不是通过国标参数模板填报」，并给出打印/PDF 替代路径，实际: " + ex.getMessage());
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

    // ==================== REQ-S5-03：历史 25 参全链路守恒 ====================

    /**
     * 历史 25 参报告（含真实的脱硫过程排放 120.00）。
     *
     * <p>与 {@link #LEGACY_25_PARAM_EMISSION_DATA} 的差别只有一个 {@code desulf}：
     * 这里要证明「已申报的过程排放在四处链路里被一致地读成 120.00」，
     * 而 Task 1 改的正是过程排放的提取语义，所以必须有一个非空值参与。
     * 总量 = 2091.3（原煤）+ 2851.5（净购入电）+ 120（脱硫）= 5062.8。
     */
    private static final String LEGACY_25_PARAM_WITH_DESULF_EMISSION_DATA =
            "{\"scope1\":[{\"name\":\"原煤\",\"activity_data\":1000,\"emission_factor\":2.0913}],"
                    + "\"scope2\":[{\"name\":\"净购入电力\",\"activity_data\":5000,\"emission_factor\":0.5703}],"
                    + "\"desulf\":120.00,"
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

    private static final BigDecimal LEGACY_DESULF = new BigDecimal("120.00");

    /**
     * REQ-S5-03：历史 25 参报告在详情 / 导出 / 快照 / 对账四处行为完全不变。
     *
     * <p><b>为什么对账这一段必须 {@code @MockBean}：</b>test profile 下
     * {@code BlockchainServicePort} 的唯一实现是 {@code MockBlockchainService}，
     * 它的 {@code queryReportSnapshot} 恒返回 {@code null}（Mock 模式没有账本）。
     * 于是链侧全空 → 一律判 {@code MISSING_ON_CHAIN}，{@code MATCHED} 在这条路径上
     * 不可能到达——断言会永远写不出来。这里换成可控 mock，让它返回一份与库侧
     * <b>逐项对齐</b>的 v2 快照，才真正证明「内容一致时能判一致」。</p>
     *
     * <p><b>为什么报告必须先有 {@code blockchainTxHash}：</b>{@code reconcile} 只扫
     * {@code findByBlockchainTxHashIsNotNullAndDeletedFalse}，没有哈希的报告根本不在遍历范围内。
     * 直接断言 {@code matched==0} 看着也「通过」，但那是在测空集合。</p>
     *
     * <p>快照里的 {@code data} 必须与 {@code emissionData} 原文<b>逐字</b>相等：
     * 这是「明细原文参与比对」的判据，也是本计划改动的邻接面——若某处顺手清洗了载荷，
     * 这里会立刻变红。</p>
     */
    @Test
    @DisplayName("REQ-S5-03: 历史 25 参报告在详情展示、带参导出、上链快照存证、链上对账四处行为保持完全不变")
    void historical25Param_regressionAllPass() throws Exception {
        // ---- 0. 落库一份典型的历史 25 参报告 ----
        CarbonReportRequest request = twoNumberRequest("2025-Q3", "历史 25 参全链路", 2025, 3);
        request.setEmissionData(LEGACY_25_PARAM_WITH_DESULF_EMISSION_DATA);
        CarbonReportResponse created = carbonService.createReport(jwt, request);

        CarbonReport report = carbonReportRepository.findByIdAndDeletedFalse(created.getId())
                .orElseThrow(() -> new AssertionError("历史报告未落库: id=" + created.getId()));

        // ---- 1. 详情展示：25 参明细、过程排放、强度评估 ----
        CarbonReportResponse detail = carbonService.getReport(jwt, report.getId());

        assertNotNull(detail, "详情必须可读回");
        assertEquals(0, new BigDecimal("2091.3").compareTo(detail.getScope1Emission()),
                "scope1 必须逐值不变，实际: " + detail.getScope1Emission());
        assertEquals(0, new BigDecimal("2851.5").compareTo(detail.getScope2Emission()),
                "scope2 必须逐值不变，实际: " + detail.getScope2Emission());
        // 总量含过程排放：2091.3 + 2851.5 + 120 = 5062.8
        assertEquals(0, new BigDecimal("5062.8").compareTo(detail.getTotalEmission()),
                "总量必须含脱硫 120.00，实际: " + detail.getTotalEmission());
        JsonNode inputs = JSON.readTree(detail.getEmissionData()).path("nationalStandardInputs");
        assertEquals("POWGEN_25", inputs.path("templateType").asText(),
                "25 参模板类型必须原样保留");
        assertEquals(27.84, inputs.path("rawCoalCc").asDouble(), 1e-9,
                "煤质参数必须完整保留");
        // 强度：无产量 → INTENSITY_UNAVAILABLE（存量报告本就没有产量）
        assertNull(detail.getOutputQuantity(), "存量报告无产量");
        assertEquals("INTENSITY_UNAVAILABLE", detail.getIntensityCode());

        // ---- 2. 带参导出：必须真的产出 xlsx，不被两数拦截器误杀 ----
        byte[] xlsx = carbonTemplateService.exportReportExcel(jwt, report.getId());
        assertNotNull(xlsx, "历史 25 参报告必须能导出 Excel（两数守卫不得误伤）");
        assertTrue(xlsx.length > 0, "导出的 xlsx 不能是空字节");

        // ---- 3. 存证快照：过程排放 120.00 必须被提取为数值，不是 null ----
        BigDecimal[] process = EmissionDataValidator.parseProcessEmissions(
                report.getEmissionData(), objectMapper);
        assertNotNull(process[0], "已申报的脱硫排放必须被提取（null 表示未申报）");
        assertEquals(0, LEGACY_DESULF.compareTo(process[0]),
                "脱硫排放应为 120.00，实际: " + process[0]);
        assertNull(process[1], "未申报的线损仍为 null（未申报 ≠ 0）");
        assertNull(process[2], "未申报的 SF6 仍为 null（未申报 ≠ 0）");

        // ---- 4. 上链快照存证：模拟 Fabric 上真实存在一份逐项对齐的 v2 快照 ----
        // 先给报告一个哈希，否则 reconcile 根本不会扫到它
        report.setBlockchainTxHash("tx-legacy-25param");
        report.setSignatureData("sig-legacy-25param");
        carbonReportRepository.save(report);

        String snapshot = alignedV2Snapshot(report);
        when(blockchainService.queryReportSnapshot(
                ReportLedgerRef.of(report.getId(), report.getReportNo()))).thenReturn(snapshot);

        // ---- 5. 链上对账：内容逐项一致 → MATCHED，且不在差异清单里 ----
        var result = chainReconciliationService.reconcile(1, 200);

        var row = result.getDetails().stream()
                .filter(r -> report.getId().equals(r.get("reportId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "本报告必须出现在对账明细里（说明它真的被扫到了）: " + result.getDetails()));

        assertEquals("MATCHED", row.get("status"),
                "内容逐项一致必须判 MATCHED，实际: " + row.get("status") + " / reason=" + row.get("reason"));
        assertEquals(Boolean.TRUE, row.get("txHashVerified"), "哈希也必须验证通过");
        @SuppressWarnings("unchecked")
        var mismatchFields = (java.util.List<String>) row.get("mismatchFields");
        assertTrue(mismatchFields == null || mismatchFields.isEmpty(),
                "对齐后不应有任何差异字段，实际: " + mismatchFields);
        assertEquals(0, result.getContentMismatch(),
                "历史 25 参报告的链上内容与库内一致，不得产生内容不符");
    }

    /**
     * 按 {@code ChainReconciliationService.compareSnapshot} 的字段口径构造一份逐项对齐的 v2 快照。
     *
     * <p>用 {@code ObjectNode} 而不是字符串拼接：{@code data} 是 emissionData 原文，
     * 里面本身带引号与花括号，手拼必然转义出错，而转义错一位就会变成「data 不一致」——
     * 那正是本用例要排除的噪声。</p>
     *
     * <p>三项过程排放里，已申报的写数值、未申报的写空串——与
     * {@code CarbonReportSnapshot} 经 {@code stringify(null) → ""} 落到链上的形态一致，
     * 也是 {@code decimal()} 能解析回 {@code null} 的唯一写法。</p>
     */
    private String alignedV2Snapshot(CarbonReport report) throws Exception {
        BigDecimal[] process = EmissionDataValidator.parseProcessEmissions(
                report.getEmissionData(), objectMapper);
        var node = objectMapper.createObjectNode();
        node.put("reportId", String.valueOf(report.getId()));
        node.put("reportNo", report.getReportNo());
        node.put("enterpriseId", String.valueOf(report.getEnterpriseId()));
        node.put("accountingPeriod", report.getAccountingPeriod());
        node.put("totalEmission", report.getTotalEmission().toPlainString());
        node.put("scope1Emission", report.getScope1Emission().toPlainString());
        node.put("scope2Emission", report.getScope2Emission().toPlainString());
        node.put("scope3Emission", report.getScope3Emission().toPlainString());
        node.put("desulfEmission", process[0] == null ? "" : process[0].toPlainString());
        node.put("transmissionLossEmission", process[1] == null ? "" : process[1].toPlainString());
        node.put("sf6Emission", process[2] == null ? "" : process[2].toPlainString());
        node.put("signature", report.getSignatureData());
        node.put("data", report.getEmissionData());
        node.put("schemaVersion", "v2");
        node.put("txHash", report.getBlockchainTxHash());
        return objectMapper.writeValueAsString(node);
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
