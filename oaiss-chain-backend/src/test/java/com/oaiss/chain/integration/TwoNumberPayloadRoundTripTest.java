package com.oaiss.chain.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.H2IntegrationTest;
import com.oaiss.chain.dto.CarbonReportRequest;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.User;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.UserRepository;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.CarbonService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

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

    private static final BigDecimal EXPECTED_TOTAL = new BigDecimal("26000");
    private static final BigDecimal EXPECTED_SCOPE1 = new BigDecimal("2000");
    private static final BigDecimal EXPECTED_SCOPE2 = new BigDecimal("24000");

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private UserRepository userRepository;
    @Autowired private EnterpriseRepository enterpriseRepository;
    @Autowired private CarbonReportRepository carbonReportRepository;
    @Autowired private CarbonService carbonService;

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
                .regionCode("140000")
                .enterpriseCategory("POWER_GEN")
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

    // ==================== helpers ====================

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
