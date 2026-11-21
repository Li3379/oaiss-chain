package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.enums.ReportStatusEnum;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 签名载荷覆盖范围测试（AC-21）。
 *
 * <p><b>问题</b>：签名载荷自始至终只有 {@code emissionData}。配额发放依赖的
 * {@code outputQuantity}（发电量）与 {@code unitType}（机组类型）**不在签名覆盖范围内**。
 * 也就是说，一份带有效签名的报告，其发电量可以被任意篡改而验签依然通过——
 * 而发电量直接决定发多少吨配额。
 *
 * <p>「编辑后强制重签」不解决这个问题：它保证的是「签名与 emissionData 一致」，
 * 篡改产量的人只要不碰 emissionData，就不会触发重签。
 *
 * <p><b>为什么载荷要版本化</b>：改成新载荷会让存量报告的签名全部失效。
 * 存量报告的 {@code output_quantity} 为 NULL（该列是本轮才加的），
 * 因此规则是「有产量/机组类型 → 用新载荷；两者都没有 → 用旧载荷」。
 * 两条路径对称：签名和验签调用同一个 {@code signaturePayload}。
 */
class CarbonSignaturePayloadTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private CarbonReport report(String emissionData, String outputQuantity, String unitType) {
        CarbonReport r = CarbonReport.builder()
                .reportNo("CR20260101001")
                .enterpriseId(10L)
                .accountingPeriod("2026-Q1")
                .title("测试")
                .reportType(1)
                .emissionData(emissionData)
                .status(ReportStatusEnum.SUBMITTED.getCode())
                .outputQuantity(outputQuantity == null ? null : new BigDecimal(outputQuantity))
                .unitType(unitType)
                .build();
        r.setId(100L);
        return r;
    }

    private CarbonService service() {
        return new CarbonService(
                org.mockito.Mockito.mock(com.oaiss.chain.repository.CarbonReportRepository.class),
                org.mockito.Mockito.mock(com.oaiss.chain.repository.EnterpriseRepository.class),
                org.mockito.Mockito.mock(com.oaiss.chain.repository.UserRepository.class),
                objectMapper,
                org.mockito.Mockito.mock(CreditScoreService.class),
                org.mockito.Mockito.mock(EmissionRatingService.class),
                org.mockito.Mockito.mock(BlockchainServicePort.class),
                org.mockito.Mockito.mock(DigitalSignatureService.class),
                org.mockito.Mockito.mock(CertificateGateService.class),
                org.mockito.Mockito.mock(QuotaAllocationService.class),
                org.mockito.Mockito.mock(com.oaiss.chain.repository.IndustryBenchmarkRepository.class),
                new UnitConversionService(),
                org.mockito.Mockito.mock(CarbonCoinService.class),
                org.mockito.Mockito.mock(com.oaiss.chain.repository.ReportChainRecordRepository.class),
                org.mockito.Mockito.mock(com.oaiss.chain.repository.ReportReviewHistoryRepository.class));
    }

    @Test
    @DisplayName("有产量与机组类型 → 载荷包含这两个字段")
    void payload_includesQuotaBasisFields() {
        String payload = service().signaturePayload(report("{\"scope1\":[]}", "1234.5678", "II"));

        assertTrue(payload.contains("1234.5678"), "载荷必须含发电量，否则篡改产量验签仍通过");
        assertTrue(payload.contains("II"), "载荷必须含机组类型");
    }

    @Test
    @DisplayName("篡改发电量 → 载荷变化（签名因此失效）")
    void payload_changesWhenOutputQuantityTampered() {
        CarbonService svc = service();
        String original = svc.signaturePayload(report("{\"scope1\":[]}", "1234.5678", "II"));
        String tampered = svc.signaturePayload(report("{\"scope1\":[]}", "9999.0000", "II"));

        assertNotEquals(original, tampered, "产量变了载荷必须变，否则篡改不可检测");
    }

    @Test
    @DisplayName("篡改机组类型 → 载荷变化")
    void payload_changesWhenUnitTypeTampered() {
        CarbonService svc = service();
        String original = svc.signaturePayload(report("{\"scope1\":[]}", "1234.5678", "II"));
        String tampered = svc.signaturePayload(report("{\"scope1\":[]}", "1234.5678", "IV"));

        assertNotEquals(original, tampered, "机组类型决定查哪一行基准值，篡改它会改配额");
    }

    @Test
    @DisplayName("存量报告（无产量无机组类型）→ 载荷退回旧格式，既有签名仍可验")
    void payload_fallsBackToLegacyForExistingReports() {
        CarbonReport legacy = report("{\"scope1\":[]}", null, null);

        assertEquals("{\"scope1\":[]}", service().signaturePayload(legacy),
                "存量报告不能因为本轮改造而集体验签失败——那会让所有历史报告卡在审核");
    }

    @Test
    @DisplayName("有 dataSource 但无产量/机组类型 → 载荷尾部追加 dataSource，不再原样返回")
    void payload_appendsDataSourceWhenDeclared() {
        String emissionData = "{\"scope1\":2000,\"dataSource\":{\"type\":\"METERED\","
                + "\"voucherNo\":\"晋环核告〔2026〕-0123\",\"issuer\":\"山西省生态环境厅\","
                + "\"issuedOn\":\"2026-03-15\"}}";

        String payload = service().signaturePayload(report(emissionData, null, null));

        assertNotEquals(emissionData, payload,
                "带 dataSource 的报告若原样返回 emissionData，数据来源就不在签名范围内，改凭证编号验签仍然通过");
        assertTrue(payload.contains(",\"dataSource\":{\"type\":\"METERED\""),
                "dataSource 必须原样进入载荷，实际载荷: " + payload);
        assertTrue(payload.endsWith("}"), "载荷必须是完整的 JSON 对象，实际载荷: " + payload);
    }

    @Test
    @DisplayName("载荷是确定性的：同一份报告两次生成完全相同")
    void payload_isDeterministic() {
        CarbonService svc = service();
        CarbonReport r = report("{\"scope1\":[]}", "1234.5678", "II");

        assertEquals(svc.signaturePayload(r), svc.signaturePayload(r));
    }

    // ==================== dataSource 参与载荷后的兼容性与防篡改（19-01 Task 2） ====================

    /**
     * 带 dataSource 的两数排序载荷，字段与 D-19-01 的四字段逐字一致。
     *
     * <p>凭证号做成参数：篡改用例只需要换这一个值，其余字段（含 {@code issuedOn}
     * 与第三方报告的枚举值）保持不变，两次载荷的差异才可归因到凭证号。
     */
    private static String withDataSource(String voucherNo) {
        return "{\"scope1\":2000,\"scope2\":24000,\"dataSource\":{\"type\":\"THIRD_PARTY_REPORT\","
                + "\"voucherNo\":\"" + voucherNo + "\",\"issuer\":\"山西省生态环境厅\","
                + "\"issuedOn\":\"2026-03-15\"}}";
    }

    @Test
    @DisplayName("有产量与机组类型但没有 dataSource → 仍是三段式，载荷里不出现 dataSource 键")
    void payload_omitsDataSourceKeyWhenNotDeclared() {
        String payload = service().signaturePayload(report("{\"scope1\":2000}", "1234.5678", "II"));

        // 守卫若写成「有任一字段就包裹成四段」，这里就会多出一个 "dataSource":null 段。
        // 那不只是多几个字节：它会让所有「有产量但未声明来源」的报告载荷与改造前不同。
        assertFalse(payload.contains("dataSource"),
                "未声明来源时载荷不得出现 dataSource 键，实际载荷: " + payload);
        assertEquals("{\"emissionData\":{\"scope1\":2000},\"outputQuantity\":1234.5678,\"unitType\":\"II\"}",
                payload, "配额依据非空时的载荷必须与改造前逐字相同（只可能多出末尾一段）");
    }

    @Test
    @DisplayName("dataSource 追加在 unitType 之后，键顺序仍是 emissionData → outputQuantity → unitType → dataSource")
    void payload_appendsDataSourceAfterUnitType() {
        String payload = service().signaturePayload(report(withDataSource("晋环核告〔2026〕-0123"), null, null));

        int emissionDataAt = payload.indexOf("\"emissionData\"");
        int outputQuantityAt = payload.indexOf("\"outputQuantity\"");
        int unitTypeAt = payload.indexOf("\"unitType\"");
        // emissionData 是原样嵌入的 JSON 对象，里面本来就含一个 dataSource 子节点；
        // 要找的是载荷自己追加的那一段，所以从 unitType 之后开始找。
        int dataSourceAt = payload.indexOf("\"dataSource\":", unitTypeAt);

        assertTrue(emissionDataAt >= 0 && outputQuantityAt > emissionDataAt && unitTypeAt > outputQuantityAt,
                "前三段的相对顺序不可变，顺序一改全部存量签名失效。实际载荷: " + payload);
        assertTrue(dataSourceAt > unitTypeAt,
                "dataSource 必须追加在 unitType 之后，否则既有段的字节位置全部漂移。实际载荷: " + payload);
        assertTrue(dataSourceAt < payload.lastIndexOf("}}"),
                "追加段必须落在对象闭合之前，实际载荷: " + payload);
    }

    @Test
    @DisplayName("篡改 dataSource.voucherNo → 载荷变化（改凭证编号可被验签发现）")
    void payload_changesWhenDataSourceVoucherTampered() {
        CarbonService svc = service();
        String original = svc.signaturePayload(report(withDataSource("晋环核告〔2026〕-0123"), null, null));
        String tampered = svc.signaturePayload(report(withDataSource("京环核〔2025〕第 087 号"), null, null));

        assertNotEquals(original, tampered,
                "两个凭证号都是合法格式，若载荷不随凭证变化，换一份别人的核查报告也能验签通过");
        assertTrue(original.contains("dataSource") && tampered.contains("dataSource"),
                "两条载荷都应处于四段式，差异才可归因到凭证号而不是格式切换");
    }

    @Test
    @DisplayName("带 dataSource 时仍确定性：同一份报告连续两次生成完全相同")
    void payload_isDeterministicWithDataSource() {
        CarbonService svc = service();
        CarbonReport r = report(withDataSource("晋环核告〔2026〕-0123"), null, null);

        assertEquals(svc.signaturePayload(r), svc.signaturePayload(r),
                "JsonNode.toString() 必须对同一输入稳定，否则同一份报告两次签名会互相判为失效");
    }
}
