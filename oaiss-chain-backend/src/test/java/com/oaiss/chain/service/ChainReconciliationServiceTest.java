package com.oaiss.chain.service;

import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.OutboxMessage;
import com.oaiss.chain.entity.ReportChainRecord;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.OutboxMessageRepository;
import com.oaiss.chain.repository.ReportChainRecordRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.math.BigDecimal;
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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 链上对账服务单元测试。
 *
 * <p>对账回答的是「本地库说上链了，链上真的有吗」——此前系统只有单向写入，
 * 没有任何从链上读回并比对的通道，因此「还原」无从谈起。</p>
 */
@ExtendWith(MockitoExtension.class)
class ChainReconciliationServiceTest {

    @Mock
    private CarbonReportRepository carbonReportRepository;

    @Mock
    private BlockchainServicePort blockchainService;

    @Mock
    private OutboxMessageRepository outboxMessageRepository;

    @Mock
    private com.oaiss.chain.repository.TransactionRepository transactionRepository;

    @Mock
    private ReportChainRecordRepository reportChainRecordRepository;

    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private ChainReconciliationService chainReconciliationService;

    @BeforeEach
    void wireService() {
        chainReconciliationService = new ChainReconciliationService(
                carbonReportRepository, blockchainService, outboxMessageRepository,
                transactionRepository, objectMapper, null, reportChainRecordRepository);
    }

    private com.oaiss.chain.entity.Transaction pendingTrade;
    private CarbonReport onChainReport;
    private CarbonReport dbOnlyReport;

    @BeforeEach
    void seedReports() {
        onChainReport = CarbonReport.builder()
                .reportNo("CR-001")
                .enterpriseId(1L)
                .totalEmission(new java.math.BigDecimal("100.00"))
                .blockchainTxHash("tx-001")
                .build();
        onChainReport.setId(1L);

        dbOnlyReport = CarbonReport.builder()
                .reportNo("CR-002")
                .enterpriseId(1L)
                .totalEmission(new java.math.BigDecimal("200.00"))
                .blockchainTxHash(null)
                .build();
        dbOnlyReport.setId(2L);

        pendingTrade = com.oaiss.chain.entity.Transaction.builder()
                .tradeNo("TX-MOCK-1")
                .sellerId(1L)
                .buyerId(2L)
                .blockchainTxHash("tx_mock_999")
                .build();
        pendingTrade.setId(9L);
    }


    // ==================== 标记历史脏数据 ====================

    @Test
    @DisplayName("标记历史脏数据-写入标记与原因，且不改动民业务状态与 txHash")
    void markHistoricalMockData_recordsMarkWithoutTouchingBusinessState() {
        onChainReport.setBlockchainTxHash("tx_mock_123");
        when(carbonReportRepository.findByBlockchainTxHashLikeAndDeletedFalse(any()))
                .thenReturn(List.of(onChainReport));
        when(carbonReportRepository.saveAll(any())).thenReturn(List.of(onChainReport));

        int marked = chainReconciliationService.markHistoricalMockData();

        assertEquals(1, marked);
        assertEquals("HISTORICAL_MOCK", onChainReport.getChainMark());
        assertNotNull(onChainReport.getChainMarkReason());
        // 关键：业务状态与哈希原样保留——标记是「加注解」，不是「改事实」
        assertEquals("tx_mock_123", onChainReport.getBlockchainTxHash());
    }

    @Test
    @DisplayName("标记历史脏数据-重复执行幂等，已标记的不再重复写")
    void markHistoricalMockData_isIdempotent() {
        onChainReport.setChainMark("HISTORICAL_MOCK");
        when(carbonReportRepository.findByBlockchainTxHashLikeAndDeletedFalse(any()))
                .thenReturn(List.of(onChainReport));

        int marked = chainReconciliationService.markHistoricalMockData();

        assertEquals(0, marked, "已标记的记录不应重复计数");
        verify(carbonReportRepository, never()).saveAll(any());
    }

    @Test
    @DisplayName("标记历史脏数据-同时标记交易表的 Mock 哈希")
    void markHistoricalMockData_alsoMarksTrades() {
        when(carbonReportRepository.findByBlockchainTxHashLikeAndDeletedFalse(any()))
                .thenReturn(List.of());
        when(transactionRepository.findByBlockchainTxHashLikeAndDeletedFalse(any()))
                .thenReturn(List.of(pendingTrade));

        int marked = chainReconciliationService.markHistoricalMockData();

        assertEquals(1, marked);
        assertEquals("HISTORICAL_MOCK", pendingTrade.getChainMark());
    }

    // ==================== 判定优先级表（9 行）====================

    /** 全量遍历桩：返回给定列表。 */
    private void stubAll(List<CarbonReport> reports) {
        when(carbonReportRepository.findByBlockchainTxHashIsNotNullAndDeletedFalse(any(Sort.class)))
                .thenReturn(reports);
    }

    /**
     * 构造一份 11 字段齐全的 v2 链上快照。
     *
     * <p><b>三项过程排放刻意留空串</b>（REQ-S5-03）：链上「未申报」的表达就是空串，
     * {@code ChainReconciliationService.decimal()} 用 {@code text()} 取字段，空串归一为
     * {@code null}，再由 {@code new BigDecimal(...)} 只在非空时才执行——两侧都 null 即
     * 「未申报 vs 未申报」安全放行。若这里写 {@code "0"}，就变成「链上申报了 0 吨」，
     * 与库侧未申报的 null 构成「仅一侧非空」，凭空产生三条假差异（两数报告对账假阳性）。
     * </p>
     *
     * <p>也不能反过来给 {@code alignAllFields()} 设 {@code emissionData} 来回避：
     * {@code compareSnapshot} 还会比对 {@code data} 原文，而本快照没有 {@code data} 键，
     * 那样只是把 3 条假差异换成 1 条假差异，MATCHED 仍然到不了；
     * 且 {@code reconcile_detectsDataFieldTampering} 正是依赖「库侧 emissionData 非空 +
     * 快照无 data 键」这个组合。</p>
     */
    private String v2Snapshot(String txHash) {
        return "{\"reportId\":\"1\",\"reportNo\":\"CR-001\",\"enterpriseId\":\"1\",\"accountingPeriod\":\"2026-Q1\",\"totalEmission\":\"100.00\",\"scope1Emission\":\"80.00\",\"scope2Emission\":\"20.00\",\"scope3Emission\":\"0.00\",\"desulfEmission\":\"\",\"transmissionLossEmission\":\"\",\"sf6Emission\":\"\",\"signature\":\"sig-001\",\"schemaVersion\":\"v2\",\"txHash\":\"" + txHash + "\"}";
    }
    /** 对账必须传「完整链上身份」：数据库 ID + reportNo（Phase 22 读回键）。 */
    private static ReportLedgerRef ref(long reportId, String reportNo) {
        return ReportLedgerRef.of(reportId, reportNo);
    }

    @Test
    @DisplayName("第 1 行：已标记 HISTORICAL_MOCK → 不查链、txHashVerified=null")
    void reconcile_classifiesMarkedMockRecordsSeparately() {
        onChainReport.setChainMark("HISTORICAL_MOCK");
        onChainReport.setChainMarkReason("Mock 模式生成，链上不存在");
        stubAll(List.of(onChainReport));

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getHistoricalMock());
        assertEquals(0, result.getMissingOnChain(), "已标记的脏数据不应继续报缺失");
        assertEquals("HISTORICAL_MOCK", result.getDetails().get(0).get("status"));
        assertEquals(null, result.getDetails().get(0).get("txHashVerified"), "欠账永不验证");
        // 已标记的记录无须再去查链——那正是标记的意义：省掉必然失败的往返
        verify(blockchainService, never()).queryReportSnapshot(any());
    }

    @Test
    @DisplayName("第 2 行：链不可达 → UNVERIFIABLE，不得误判为缺失")
    void reconcile_marksUnverifiableWhenChainUnreachable() {
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001")))
                .thenThrow(new RuntimeException("Fabric network timeout"));

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getUnverifiable(), "网络故障不得渲染成「链上缺失」");
        assertEquals(0, result.getMissingOnChain());
        assertEquals(null, result.getDetails().get(0).get("txHashVerified"));
    }
    @Test
    @DisplayName("第 2 行：快照缺 txHash 字段 → UNVERIFIABLE（不得填 false）")
    void reconcile_marksUnverifiableWhenTxHashFieldMissing() {
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001")))
                .thenReturn("{\"reportId\":\"1\",\"totalEmission\":\"100.00\"}");

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getUnverifiable());
        assertEquals(null, result.getDetails().get(0).get("txHashVerified"),
                "「不知道」不能说成「哈希为假」");
    }
    @Test
    @DisplayName("第 3 行：链上查无记录 → MISSING_ON_CHAIN，txHashVerified=false")
    void reconcile_marksMissingWhenChainHasNoRecord() {
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(null);

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getMissingOnChain());
        assertEquals("MISSING_ON_CHAIN", result.getDetails().get(0).get("status"));
        assertEquals(false, result.getDetails().get(0).get("txHashVerified"));
    }

    @Test
    @DisplayName("第 4 行：v1 结构 → HISTORICAL_V1，仍做哈希验证、不做内容比对")
    void reconcile_classifiesV1AsHistoricalButStillVerifiesHash() {
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn("{\"reportId\":\"1\",\"totalEmission\":\"\",\"schemaVersion\":\"v1\",\"txHash\":\"tx-001\"}");

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getHistoricalV1(), "v1 归历史类，不落 INSUFFICIENT_DATA");
        assertEquals(0, result.getInsufficientData(), "v1 优先于金额不足判定");
        assertEquals(0, result.getMatched());
        assertEquals(true, result.getDetails().get(0).get("txHashVerified"),
                "v1 也必须验哈希——不得提前 return");
    }
    @Test
    @DisplayName("第 4 行：v1 哈希不符仍归 HISTORICAL_V1，仅由 txHashVerified=false 暴露")
    void reconcile_v1HashMismatchStaysHistorical() {
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn("{\"reportId\":\"1\",\"totalEmission\":\"\",\"schemaVersion\":\"v1\",\"txHash\":\"tx-OTHER\"}");

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getHistoricalV1());
        assertEquals(false, result.getDetails().get(0).get("txHashVerified"));
    }
    @Test
    @DisplayName("第 5 行：v2 但 totalEmission 为空 → INSUFFICIENT_DATA（不得判 MATCHED）")
    void reconcile_v2EmptyTotalIsInsufficientNotMatched() {
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn("{\"reportId\":\"1\",\"totalEmission\":\"\",\"schemaVersion\":\"v2\",\"txHash\":\"tx-001\"}");

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getInsufficientData(), "总量比不了就不许判一致");
        assertEquals(0, result.getMatched(), "这是本轮要消灭的假一致");
        assertEquals(true, result.getDetails().get(0).get("txHashVerified"));
    }
    @Test
    @DisplayName("第 6 行：可比对字段数 < 4 → INSUFFICIENT_DATA")
    void reconcile_tooFewComparableFieldsIsInsufficient() {
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn("{\"totalEmission\":\"100.00\",\"schemaVersion\":\"v2\",\"txHash\":\"tx-001\"}");

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getInsufficientData());
        assertEquals(0, result.getMatched());
    }
    @Test
    @DisplayName("第 7 行：内容字段不符 → CONTENT_MISMATCH，mismatchFields 列出具体字段")
    void reconcile_marksContentMismatchWithFieldList() {
        // 补 accountingPeriod / signatureData：过程排放三项改为「空串表达未申报」后，
        // 侧不计入可比对字段，若不补这两项可比对字段会从 6 掉到 3，跌破
        // MIN_COMPARABLE_FIELDS=4 而短路成 INSUFFICIENT_DATA（REQ-S5-03 的连锁效应）。
        // 补齐用 alignAllFields() 的非过程部分，与快照取值一致 → 不引入新的差异。
        onChainReport.setAccountingPeriod("2026-Q1");
        onChainReport.setSignatureData("sig-001");
        stubAll(List.of(onChainReport));
        String snap = v2Snapshot("tx-001").replace("\"totalEmission\":\"100.00\"", "\"totalEmission\":\"150.00\"");
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(snap);

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getContentMismatch());
        assertEquals("100.00", result.getDetails().get(0).get("dbTotalEmission"));
        assertEquals("150.00", result.getDetails().get(0).get("chainTotalEmission"));
        @SuppressWarnings("unchecked")
        var fields = (List<String>) result.getDetails().get(0).get("mismatchFields");
        assertTrue(fields.contains("totalEmission"), "应列出具体不符字段");
    }
    @Test
    @DisplayName("第 7 行：过程排放（脱硫）不符也能被发现——快照专为可核验而加的字段")
    void reconcile_detectsProcessEmissionMismatch() {
        onChainReport.setEmissionData("{\"desulf\":25}");
        // 补齐两项与快照一致的文本字段：过程排放留空后本夹具的可比对字段会从 6 降到 4，
        // 恰好卡在 MIN_COMPARABLE_FIELDS 上。补到 6 让本用例继续只考察「脱硫差异能否被发现」，
        // 而不是顺带考察下限判据（两者失败时的排障方向完全不同）。
        onChainReport.setAccountingPeriod("2026-Q1");
        onChainReport.setSignatureData("sig-001");
        stubAll(List.of(onChainReport));
        // 目标必须从空串起替换：v2Snapshot 的过程排放已是 ""（未申报语义），
        // 再拿 "0" 去 replace 是 no-op，链侧会一直留空 → 两侧 null → 判一致 → 用例假红。
        String snap = v2Snapshot("tx-001").replace("\"desulfEmission\":\"\"", "\"desulfEmission\":\"99\"");
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(snap);

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getContentMismatch());
        @SuppressWarnings("unchecked")
        var fields = (List<String>) result.getDetails().get(0).get("mismatchFields");
        assertTrue(fields.contains("desulfEmission"), "脱硫量被改必须被发现");
    }
    @Test
    @DisplayName("第 7 行：data 明细被改但派生量一致 → CONTENT_MISMATCH（堵绕过路径）")
    void reconcile_detectsDataFieldTampering() {
        onChainReport.setEmissionData("{\"scope1\":100}");
        // 同上：过程排放留空后可比对字段会跌破下限，补 accountingPeriod / signatureData
        // 把计数抬回 5 ≥ 4。两项取值与快照一致，因此不引入除 data 之外的差异。
        onChainReport.setAccountingPeriod("2026-Q1");
        onChainReport.setSignatureData("sig-001");
        stubAll(List.of(onChainReport));
        // v2Snapshot 无 data 字段 → 链侧为 null、库侧非空 → 仅一侧非空即差异
        String snap = v2Snapshot("tx-001");
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(snap);

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getContentMismatch());
        @SuppressWarnings("unchecked")
        var fields = (List<String>) result.getDetails().get(0).get("mismatchFields");
        assertTrue(fields.contains("data"), "明细原文必须参与比对");
    }

    @Test
    @DisplayName("第 8 行：内容全等但 txHash 不符 → CONTENT_MISMATCH（不得宣称哈希已验证）")
    void reconcile_hashMismatchWithEqualContentIsMismatch() {
        alignAllFields();
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(v2Snapshot("tx-OTHER"));

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getContentMismatch());
        assertEquals(false, result.getDetails().get(0).get("txHashVerified"));
        @SuppressWarnings("unchecked")
        var fields = (List<String>) result.getDetails().get(0).get("mismatchFields");
        assertTrue(fields.contains("txHash"));
        assertEquals(0, result.getMatched(), "内容对但哈希错，不是一致");
    }

    @Test
    @DisplayName("第 9 行：哈希已验证 + 全字段一致 → MATCHED")
    void reconcile_marksMatchedWhenEverythingAgrees() {
        alignAllFields();
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(v2Snapshot("tx-001"));

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getMatched());
        assertEquals(true, result.getDetails().get(0).get("txHashVerified"));
        assertEquals(0, result.getMissingOnChain());
        assertEquals(0, result.getContentMismatch());
    }

    /** 让库侧字段与 v2Snapshot 完全对齐（供第 8/9 行用例使用）。 */
    private void alignAllFields() {
        onChainReport.setSignatureData("sig-001");
        onChainReport.setAccountingPeriod("2026-Q1");
        onChainReport.setScope1Emission(new java.math.BigDecimal("80.00"));
        onChainReport.setScope2Emission(new java.math.BigDecimal("20.00"));
        onChainReport.setScope3Emission(new java.math.BigDecimal("0.00"));
    }

    /**
     * REQ-S5-03 / T-21-07：两数报告未申报过程排放（null vs null）安全放行。
     *
     * <p><b>夹具为什么长这样（每一处都不可改）：</b></p>
     * <ul>
     *   <li><b>不设 {@code emissionData}</b>：两数报告本来就没有 {@code desulf} /
     *       {@code transmissionLoss} / {@code sf6} 键，{@code emissionData} 为空即其真实形态。
     *       设了反而会同时给出「desulf 已申报」的假事实。</li>
     *   <li><b>调用 {@code alignAllFields()}</b>：补 signature / period / scope1-3，
     *       让可比对字段数达到 8（≥ {@code MIN_COMPARABLE_FIELDS=4}）。</li>
     *   <li><b>不给快照加 {@code data} 键</b>：{@code alignAllFields()} 不设 emissionData，
     *       两侧 data 都是空 → {@code compareSnapshot:457} 的 {@code checkText} 走
     *       「两侧皆空 → 不算差异」。若给快照加 data 而库里不设，反而人为制造一条
     *       「仅一侧非空」差异，把用例自己写红。</li>
     * </ul>
     *
     * <p><b>它防的是什么：</b>此前 {@code parseProcessEmissions} 把缺失键压成
     * {@code BigDecimal.ZERO}，链上快照也写 {@code "0"}，两数报告上链后会被判成
     * 「企业申报了 0 吨过程排放」。本用例锁定「未申报 ≠ 0」：两侧都是 null 时既不计入
     * 可比对字段，也不产生任何差异。</p>
     */
    @Test
    @DisplayName("REQ-S5-03: 两数报告未申报过程排放（null vs null）对账安全放行，不计入可比对字段")
    void reconcile_twoNumberReportUndeclaredProcess_notComparedAsZero() {
        alignAllFields(); // 不设 emissionData：两数报告的过程排放键本就不存在
        stubAll(List.of(onChainReport));
        // v2Snapshot 的过程排放三项已是空串（= 未申报），库侧亦为 null
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(v2Snapshot("tx-001"));

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(0, result.getContentMismatch(),
                "未申报 vs 未申报不得被判成内容不符（这正是两数报告对账假阳性）");
        assertEquals(1, result.getMatched(), "两侧过程排放同为未申报，应判一致");

        var row = result.getDetails().get(0);
        @SuppressWarnings("unchecked")
        var mismatchFields = (List<String>) row.get("mismatchFields");
        assertTrue(mismatchFields == null || mismatchFields.isEmpty(),
                "无差异时 mismatchFields 必须为空，实际: " + mismatchFields);
        // 三项过程排放既不在差异列表里（null vs null 安全放行）
        if (mismatchFields != null) {
            assertTrue(!mismatchFields.contains("desulfEmission"));
            assertTrue(!mismatchFields.contains("transmissionLossEmission"));
            assertTrue(!mismatchFields.contains("sf6Emission"));
        }
        assertEquals("MATCHED", row.get("status"));
    }
    // ==================== 计数口径与不变量 ====================

    @Test
    @DisplayName("不变量：7 类计数之和 == checkedGlobal（含 HISTORICAL_MOCK）")
    void reconcile_countsSumEqualsCheckedGlobal() {
        CarbonReport mock = CarbonReport.builder().reportNo("CR-M").enterpriseId(1L)
                .blockchainTxHash("tx_mock_1").chainMark("HISTORICAL_MOCK").build();
        mock.setId(3L);
        CarbonReport missing = CarbonReport.builder().reportNo("CR-X").enterpriseId(1L)
                .blockchainTxHash("tx-x").build();
        missing.setId(4L);

        stubAll(List.of(onChainReport, mock, missing));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(null);
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(4L, "CR-X"))).thenReturn(null);

        var r = chainReconciliationService.reconcile(1, 10);

        int sum = r.getMatched() + r.getInsufficientData() + r.getHistoricalV1()
                + r.getHistoricalMock() + r.getMissingOnChain() + r.getContentMismatch()
                + r.getUnverifiable();
        assertEquals(r.getCheckedGlobal(), sum, "7 类之和必须等于全局总数");
        assertEquals(3, r.getCheckedGlobal());
        assertEquals(1, r.getHistoricalMock());
        assertEquals(2, r.getMissingOnChain());
    }

    @Test
    @DisplayName("分页：明细按 offset 切片，但计数始终是全局")
    void reconcile_paginatesDetailsButKeepsGlobalCounts() {
        stubAll(List.of(onChainReport, dbOnlyReport));
        when(blockchainService.queryReportSnapshot(any())).thenReturn(null);

        var r = chainReconciliationService.reconcile(2, 1);

        assertEquals(2, r.getCheckedGlobal(), "计数为全局");
        assertEquals(1, r.getCheckedPage(), "每页 1 条，第 2 页恰好 1 条");
        assertEquals(2, r.getMissingOnChain(), "缺失仍是全局数");
        assertEquals(1, r.getDetails().size());
    }

    @Test
    @DisplayName("Mock 环境：链上恒 null 时不把全部报告误判为不一致")
    void reconcile_treatsMockNullAsMissingNotMismatch() {
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(any())).thenReturn(null);

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(0, result.getContentMismatch());
        assertEquals(1, result.getMissingOnChain());
    }

    @Test
    @DisplayName("死信列表-只返回 DEAD 状态的消息，并带业务归属")
    void listDeadLetters_returnsOnlyDeadMessages() {
        OutboxMessage dead = OutboxMessage.builder()
                .messageId("m-1")
                .aggregateType("REPORT")
                .aggregateId(1L)
                .topic("CreateCarbonReportV2")
                .payload("{}")
                .status("DEAD")
                .retryCount(5)
                .errorMessage("peer unreachable")
                .build();
        dead.setId(1L);
        when(outboxMessageRepository.findByStatusAndDeletedFalseOrderByCreatedAtDesc(any(), any()))
                .thenReturn(new PageImpl<>(List.of(dead), PageRequest.of(0, 10), 1));

        Page<OutboxMessage> page = chainReconciliationService.listDeadLetters(1, 10);

        assertEquals(1, page.getTotalElements());
        assertEquals("DEAD", page.getContent().get(0).getStatus());
        assertEquals(1L, page.getContent().get(0).getAggregateId());
    }

    @Test
    @DisplayName("死信重放-把 DEAD 消息复位为 PENDING 并清零重试计数，交由调度器重投")
    void replayDeadLetter_resetsToPending() {
        OutboxMessage dead = OutboxMessage.builder()
                .messageId("m-2")
                .aggregateType("REPORT")
                .aggregateId(2L)
                .topic("CreateCarbonReportV2")
                .payload("{}")
                .status("DEAD")
                .retryCount(5)
                .errorMessage("peer unreachable")
                .build();
        dead.setId(2L);
        when(outboxMessageRepository.findById(2L)).thenReturn(Optional.of(dead));
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenReturn(dead);

        OutboxMessage replayed = chainReconciliationService.replayDeadLetter(2L);

        assertNotNull(replayed);
        assertEquals("PENDING", replayed.getStatus());
        assertEquals(0, replayed.getRetryCount());
        assertTrue(replayed.getErrorMessage() == null || replayed.getErrorMessage().isBlank());
    }

    @Test
    @DisplayName("死信重放-非 DEAD 状态拒绝重放，避免误把在途消息重复提交")
    void replayDeadLetter_rejectsNonDead() {
        OutboxMessage sent = OutboxMessage.builder()
                .messageId("m-3")
                .aggregateType("REPORT")
                .aggregateId(3L)
                .topic("CreateCarbonReportV2")
                .payload("{}")
                .status("SENT")
                .retryCount(0)
                .build();
        sent.setId(3L);
        when(outboxMessageRepository.findById(3L)).thenReturn(Optional.of(sent));

        org.junit.jupiter.api.Assertions.assertThrows(
                com.oaiss.chain.exception.BusinessException.class,
                () -> chainReconciliationService.replayDeadLetter(3L));
    }

    // ==================== 历史快照编码兼容（REQ-S5-03 / CR-01）====================

    /**
     * 历史 v2 快照把「未申报」写成了 {@code "0"}。
     *
     * <p>Phase 21 之前 {@code parseProcessEmissions} 对缺失键返回 {@code BigDecimal.ZERO}，
     * {@code stringify} 出来即 {@code "0"}——所以 2026-11-20 之前上链的每一份快照，
     * 过程排放三项都是 {@code "0"}。改造后库侧对同一份载荷返回 {@code null}。
     * 若不放行「库侧 null + 链侧 0」，所有历史报告都会被误判成 CONTENT_MISMATCH。</p>
     *
     * <p><b>这条用例正是当初缺失、导致缺陷溜过去的那一条</b>：既有夹具 {@code v2Snapshot}
     * 写的是 {@code ""}（模拟新 writer），从未覆盖「旧 writer 的 0」这个真实历史形态。</p>
     */
    @Test
    @DisplayName("历史快照：未申报过程排放在链上为 \"0\"、库侧为 null → 不得判为篡改")
    void reconcile_legacyZeroEncodedUndeclaredProcess_isNotMismatch() {
        alignAllFields();
        // 库侧没有过程排放键 → parseProcessEmissions 返回 null
        // 链侧沿用历史 writer 的编码："0"
        String legacySnapshot = v2Snapshot("tx-001")
                .replace("\"desulfEmission\":\"\"", "\"desulfEmission\":\"0\"")
                .replace("\"transmissionLossEmission\":\"\"", "\"transmissionLossEmission\":\"0\"")
                .replace("\"sf6Emission\":\"\"", "\"sf6Emission\":\"0\"");
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(legacySnapshot);

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(0, result.getContentMismatch(),
                "历史快照的 \"0\" 是未申报的旧编码，不是篡改，不得计入 mismatch");
        assertEquals(1, result.getMatched(),
                "两侧表达同一事实（未申报），结论必须是 MATCHED");
        // MATCHED 行不挂 mismatchFields（该键只在差异/不足分支写入），
        // 所以这里断言「要么没有这个键，要么键里不含过程排放三项」。
        @SuppressWarnings("unchecked")
        var fields = (List<String>) result.getDetails().get(0).get("mismatchFields");
        if (fields != null) {
            assertFalse(fields.contains("desulfEmission"), "脱硫不得上榜");
            assertFalse(fields.contains("transmissionLossEmission"), "线损不得上榜");
            assertFalse(fields.contains("sf6Emission"), "SF6 不得上榜");
        }
    }

    /**
     * 放行必须严格限定方向：库侧 null + 链侧**非零**仍是差异，
     * 否则「链上被改成 99、库里没申报」这种真篡改会被吞掉。
     */
    @Test
    @DisplayName("反向守卫：库侧未申报但链侧为非零值 → 仍必须报差异")
    void reconcile_legacyZeroTolerance_doesNotSwallowRealTampering() {
        alignAllFields();
        String tampered = v2Snapshot("tx-001")
                .replace("\"desulfEmission\":\"\"", "\"desulfEmission\":\"99\"");
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(tampered);

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getContentMismatch(),
                "库侧未申报、链侧 99 是真差异，必须具备被发现的能力");
        @SuppressWarnings("unchecked")
        var fields = (List<String>) result.getDetails().get(0).get("mismatchFields");
        assertTrue(fields.contains("desulfEmission"), "脱硫必须上榜");
    }

    /**
     * 反向守卫之二：库侧申报了 0、链侧为 {@code ""}（未申报）→ 仍是差异。
     *
     * <p>放行语句是 {@code db == null && chain != null && chain.signum() == 0}，
     * 只认「库侧 null + 链侧 0」这一个方向。若有人把它写宽成
     * 「任一侧为 0 即放行」或「只看 chain 是否为零」，这个方向就会被吞掉——
     * 而那正是「本企业申报了 0 排放、链上却记成未申报」的口径不一致，
     * 属于该被发现的审计问题。上面那条用例覆盖的是 chain=99，
     * **不覆盖 chain=0 与非零库侧的交叉**，所以另立一条。</p>
     */
    @Test
    @DisplayName("反向守卫：库侧申报 0、链侧未申报 → 仍必须报差异")
    void reconcile_declaredZeroVersusUndeclaredChain_isStillMismatch() {
        alignAllFields();
        // 库侧显式声明 desulf=0（申报了 0，不是未申报）
        onChainReport.setEmissionData("{\"desulf\":0}");
        // 链侧是未申报（""）
        String snap = v2Snapshot("tx-001");
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(snap);

        var result = chainReconciliationService.reconcile(1, 10);

        assertTrue(result.getContentMismatch() >= 1,
                "库侧申报 0 与链侧未申报不是同一事实，不得判为一致");
        @SuppressWarnings("unchecked")
        var fields = (List<String>) result.getDetails().get(0).get("mismatchFields");
        assertTrue(fields != null && fields.contains("desulfEmission"),
                "脱硫口径不一致必须上榜，实际: " + fields);
    }

    /**
     * 反向守卫之三（2026-11-28 / RV-01）：库侧申报**非零**、链侧为 {@code "0"} → 仍是差异。
     *
     * <p><b>这条守的是 {@code checkDecimal} 里的 {@code db == null} 合取项。</b>
     * 放行语句是 {@code db == null && chain != null && chain.signum() == 0}——
     * 三个条件缺一不可。若有人把 {@code db == null} 删掉（只判「链侧是 0」就放行），
     * 那么「本企业申报了 99.5 吨脱硫排放、链上却记为 0」这种**口径不一致 + 可能的漏算**
     * 会被静默放行，对账从此看不见这一类问题。</p>
     *
     * <p>上面的 {@code declaredZeroVersusUndeclaredChain} 覆盖的是 db=0/chain=null，
     * 删除 {@code db == null} 后那条**仍然绿**（chain 是 null，条件本来就 false），
     * 所以必须另立这一条才能钉死该合取项。变异验证：删掉 {@code db == null} 时本用例变红。</p>
     */
    @Test
    @DisplayName("反向守卫：库侧申报非零、链侧 0 → 仍必须报差异（钉死 db == null 合取项）")
    void reconcile_declaredNonZeroVersusChainZero_isStillMismatch() {
        alignAllFields();
        // 库侧显式申报 desulf=99.5（非零）
        onChainReport.setEmissionData("{\"desulf\":99.5}");
        // 链侧是「申报了 0」（不是未申报的空串）
        String snap = v2Snapshot("tx-001").replace("\"desulfEmission\":\"\"", "\"desulfEmission\":\"0\"");
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001"))).thenReturn(snap);

        var result = chainReconciliationService.reconcile(1, 10);

        assertTrue(result.getContentMismatch() >= 1,
                "库侧非零（99.5）与链侧 0 不是同一事实，不得被「链侧为 0」放行");
        @SuppressWarnings("unchecked")
        var fields = (List<Object>) result.getDetails().get(0).get("mismatchFields");
        assertTrue(fields != null && fields.contains("desulfEmission"),
                "非零 vs 0 必须上榜，实际: " + fields);
    }

    // ==================== Phase 22 读回键：对账必须传完整身份 ====================
    //
    // 棘轮记录（2026-11-27）：
    //   改前：`queryReportSnapshot(report.getId())`——只查数字键。写侧按 reportNo 写链后，
    //        新建/重提报告在数字键下没有版本，对账一律报 MISSING_ON_CHAIN（假警报），
    //        而链上其实有该报告的最新快照。
    //   新判据：入参 `ReportLedgerRef.of(report.getId(), report.getReportNo())`。
    //   变红方式：退回 `queryReportSnapshot(report.getId())` 编译红；传 null reportNo
    //        桩不匹配 → 快照为 null → 断言 MATCHED 红（且现实里会变成 MISSING）。

    @Test
    @DisplayName("对账传 (id, reportNo)：身份不全就会把「链上有」误判成 MISSING")
    void reconcile_passesFullLedgerIdentity() {
        alignAllFields();
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ref(1L, "CR-001"))).thenReturn(v2Snapshot("tx-001"));

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(1, result.getMatched(), "内容逐项一致必须判 MATCHED，实际: " + result.getDetails());
        assertEquals(Boolean.TRUE, result.getDetails().get(0).get("txHashVerified"));

        org.mockito.ArgumentCaptor<ReportLedgerRef> captor =
                org.mockito.ArgumentCaptor.forClass(ReportLedgerRef.class);
        verify(blockchainService).queryReportSnapshot(captor.capture());
        assertEquals(Long.valueOf(1L), captor.getValue().reportId());
        assertEquals("CR-001", captor.getValue().reportNo(),
                "reportNo 必须随请求传下去；漏掉它适配器无法归属链上版本，对账会假报缺失");
    }

    // ==================== G-05 守卫测试：Mock 模式、TRADE 7步判据、filteredTotal、死信 ALL ====================

    private Transaction sampleTrade(Long id, String tradeNo, String txHash) {
        Transaction t = Transaction.builder()
                .tradeNo(tradeNo)
                .tradeType(2)
                .sellerId(10L)
                .buyerId(20L)
                .quantity(new BigDecimal("10.0000"))
                .unitPrice(new BigDecimal("50.00"))
                .totalAmount(new BigDecimal("500.00"))
                .blockchainTxHash(txHash)
                .status(2)
                .build();
        t.setId(id);
        return t;
    }

    private Map<String, Object> chainTradeTx(String txHash, String function, int validationCode, List<String> args) {
        Map<String, Object> tx = new LinkedHashMap<>();
        tx.put("txHash", txHash);
        tx.put("txId", txHash);
        tx.put("function", function);
        tx.put("validationCode", validationCode);
        tx.put("status", validationCode == 0 ? "VALID" : "INVALID");
        tx.put("args", args);
        return tx;
    }

    @Test
    @DisplayName("G-05: isMockMode()==true 时 REPORT 与 TRADE 均判 UNVERIFIABLE 且不调真实查询")
    void reconcile_mockModeMarksBothReportAndTradeAsUnverifiable() {
        when(blockchainService.isMockMode()).thenReturn(true);
        stubAll(List.of(onChainReport));

        var reportRes = chainReconciliationService.reconcile(1, 10, "REPORT", null, null);
        assertEquals("REPORT", reportRes.getEntityType());
        assertEquals(1, reportRes.getUnverifiable());
        assertEquals(0, reportRes.getMissingOnChain());
        assertNull(reportRes.getDetails().get(0).get("txHashVerified"));
        assertTrue(String.valueOf(reportRes.getDetails().get(0).get("reason")).contains("Mock 模式"));
        verify(blockchainService, never()).queryReportSnapshot(any());

        Transaction trade = sampleTrade(11L, "TX-11", "tx-trade-11");
        when(transactionRepository.findByBlockchainTxHashIsNotNullAndDeletedFalse(any(Sort.class)))
                .thenReturn(List.of(trade));

        var tradeRes = chainReconciliationService.reconcile(1, 10, "TRADE", null, null);
        assertEquals("TRADE", tradeRes.getEntityType());
        assertEquals(1, tradeRes.getUnverifiable());
        assertEquals(0, tradeRes.getMissingOnChain());
        assertNull(tradeRes.getDetails().get(0).get("txHashVerified"));
        verify(blockchainService, never()).queryTransactionByHash(any());
    }

    @Test
    @DisplayName("G-05: REPORT 若 chainMark 非 HISTORICAL_MOCK（如 CERTIFY_REJECTED）仍正常走链上核验")
    void reconcile_nonHistoricalMockMarkStillQueriesChain() {
        alignAllFields();
        onChainReport.setChainMark("CERTIFY_REJECTED");
        stubAll(List.of(onChainReport));
        when(blockchainService.queryReportSnapshot(ref(1L, "CR-001"))).thenReturn(v2Snapshot("tx-001"));

        var result = chainReconciliationService.reconcile(1, 10);

        assertEquals(0, result.getHistoricalMock());
        assertEquals(1, result.getMatched());
        verify(blockchainService).queryReportSnapshot(ref(1L, "CR-001"));
    }

    @Test
    @DisplayName("G-05: judgeTrade 非 CreateTradeRecord（如错绑报告哈希）→ CONTENT_MISMATCH (mismatchFields=[function])")
    void reconcileTrade_wrongFunctionReturnsContentMismatch() {
        Transaction trade = sampleTrade(12L, "TX-12", "tx-report-hijack");
        when(transactionRepository.findByBlockchainTxHashIsNotNullAndDeletedFalse(any(Sort.class)))
                .thenReturn(List.of(trade));
        when(blockchainService.queryTransactionByHash("tx-report-hijack"))
                .thenReturn(chainTradeTx("tx-report-hijack", "CreateCarbonReportV2", 0, List.of("CreateCarbonReportV2", "CR-1")));

        var res = chainReconciliationService.reconcile(1, 10, "TRADE", null, null);

        assertEquals("TRADE", res.getEntityType());
        assertEquals(1, res.getContentMismatch());
        Map<String, Object> row = res.getDetails().get(0);
        assertEquals("CONTENT_MISMATCH", row.get("status"));
        assertEquals(Boolean.TRUE, row.get("txHashVerified"));
        assertEquals(List.of("function"), row.get("mismatchFields"));
        assertTrue(String.valueOf(row.get("reason")).contains("CreateCarbonReportV2"));
    }

    @Test
    @DisplayName("G-05: judgeTrade 小数尾零按 compareTo 判 MATCHED，且包含全部 TRADE 行明细字段")
    void reconcileTrade_matchedWithTrailingZerosAndFullDetailFields() {
        Transaction trade = sampleTrade(13L, "TX-13", "tx-trade-13");
        when(transactionRepository.findByBlockchainTxHashIsNotNullAndDeletedFalse(any(Sort.class)))
                .thenReturn(List.of(trade));
        String chainJson = "{\"tradeNo\":\"TX-13\",\"sellerId\":10,\"buyerId\":20,\"quantity\":10,\"unitPrice\":50.0,\"totalAmount\":500}";
        when(blockchainService.queryTransactionByHash("tx-trade-13"))
                .thenReturn(chainTradeTx("tx-trade-13", "CreateTradeRecord", 0, List.of("CreateTradeRecord", "TX-13", chainJson)));

        var res = chainReconciliationService.reconcile(1, 10, "TRADE", null, null);

        assertEquals(1, res.getMatched());
        Map<String, Object> row = res.getDetails().get(0);
        assertEquals(13L, row.get("reportId"));
        assertEquals("TX-13", row.get("reportNo"));
        assertEquals("TRADE", row.get("entityType"));
        assertEquals("tx-trade-13", row.get("dbTxHash"));
        assertEquals("tx-trade-13", row.get("chainTxHash"));
        assertEquals("500.00", row.get("dbTotalEmission"));
        assertEquals("500", row.get("chainTotalEmission"));
        assertEquals("MATCHED", row.get("status"));
        assertEquals(Boolean.TRUE, row.get("txHashVerified"));
        assertTrue(row.containsKey("mismatchFields"));
        assertTrue(row.containsKey("reason"));
    }

    @Test
    @DisplayName("G-05: judgeTrade totalAmount == null 不 NPE（链侧非空报差异，链侧为空报 INSUFFICIENT_DATA）")
    void reconcileTrade_nullTotalAmountDoesNotNpe() {
        Transaction tradeNullTotal1 = sampleTrade(14L, "TX-14", "tx-trade-14");
        tradeNullTotal1.setTotalAmount(null);
        Transaction tradeNullTotal2 = sampleTrade(15L, "TX-15", "tx-trade-15");
        tradeNullTotal2.setTotalAmount(null);
        when(transactionRepository.findByBlockchainTxHashIsNotNullAndDeletedFalse(any(Sort.class)))
                .thenReturn(List.of(tradeNullTotal1, tradeNullTotal2));

        String chainJsonWithTotal = "{\"tradeNo\":\"TX-14\",\"sellerId\":10,\"buyerId\":20,\"quantity\":10,\"unitPrice\":50,\"totalAmount\":500}";
        String chainJsonWithoutTotal = "{\"tradeNo\":\"TX-15\",\"sellerId\":10,\"buyerId\":20,\"quantity\":10,\"unitPrice\":50}";
        when(blockchainService.queryTransactionByHash("tx-trade-14"))
                .thenReturn(chainTradeTx("tx-trade-14", "CreateTradeRecord", 0, List.of("CreateTradeRecord", "TX-14", chainJsonWithTotal)));
        when(blockchainService.queryTransactionByHash("tx-trade-15"))
                .thenReturn(chainTradeTx("tx-trade-15", "CreateTradeRecord", 0, List.of("CreateTradeRecord", "TX-15", chainJsonWithoutTotal)));

        var res = chainReconciliationService.reconcile(1, 10, "TRADE", null, null);

        assertEquals(2, res.getCheckedGlobal());
        assertEquals(1, res.getContentMismatch());
        assertEquals(1, res.getInsufficientData());
        assertNull(res.getDetails().get(0).get("dbTotalEmission"));
        assertEquals("500", res.getDetails().get(0).get("chainTotalEmission"));
        assertNull(res.getDetails().get(1).get("dbTotalEmission"));
        assertNull(res.getDetails().get(1).get("chainTotalEmission"));
    }

    @Test
    @DisplayName("G-05: judgeTrade args不足/不可解析JSON/validationCode!=0/txHash不符 各分支精确判定")
    void reconcileTrade_edgeCasesArgsInvalidValidationAndHashMismatch() {
        Transaction tShortArgs = sampleTrade(16L, "TX-16", "tx-16");
        Transaction tBadJson = sampleTrade(17L, "TX-17", "tx-17");
        Transaction tInvalidCode = sampleTrade(18L, "TX-18", "tx-18");
        Transaction tHashMismatch = sampleTrade(19L, "TX-19", "tx-19");

        when(transactionRepository.findByBlockchainTxHashIsNotNullAndDeletedFalse(any(Sort.class)))
                .thenReturn(List.of(tShortArgs, tBadJson, tInvalidCode, tHashMismatch));
        when(blockchainService.queryTransactionByHash("tx-16"))
                .thenReturn(chainTradeTx("tx-16", "CreateTradeRecord", 0, List.of("CreateTradeRecord", "TX-16")));
        when(blockchainService.queryTransactionByHash("tx-17"))
                .thenReturn(chainTradeTx("tx-17", "CreateTradeRecord", 0, List.of("CreateTradeRecord", "TX-17", "{not-json")));
        when(blockchainService.queryTransactionByHash("tx-18"))
                .thenReturn(chainTradeTx("tx-18", "CreateTradeRecord", 11, List.of("CreateTradeRecord", "TX-18", "{}")));
        String aligned19 = "{\"tradeNo\":\"TX-19\",\"sellerId\":10,\"buyerId\":20,\"quantity\":10,\"unitPrice\":50,\"totalAmount\":500}";
        when(blockchainService.queryTransactionByHash("tx-19"))
                .thenReturn(chainTradeTx("tx-other-19", "CreateTradeRecord", 0, List.of("CreateTradeRecord", "TX-19", aligned19)));

        var res = chainReconciliationService.reconcile(1, 10, "TRADE", null, null);

        assertEquals(4, res.getCheckedGlobal());
        assertEquals(2, res.getInsufficientData());
        assertEquals(1, res.getMissingOnChain());
        assertEquals(1, res.getContentMismatch());
        assertEquals(Boolean.FALSE, res.getDetails().get(3).get("txHashVerified"));
        assertEquals(List.of("txHash"), res.getDetails().get(3).get("mismatchFields"));
    }

    @Test
    @DisplayName("G-05: 按 statusFilter 与 keyword 过滤并剔除单维正交干扰项，返回准确 filteredTotal 与分页切片")
    void reconcile_filtersByStatusAndKeywordAndSlicesWithFilteredTotal() {
        Transaction t1 = sampleTrade(21L, "TX-MATCH-A", "tx-21");
        Transaction t2 = sampleTrade(22L, "TX-MATCH-B", "tx-22");
        Transaction t3 = sampleTrade(23L, "TX-MISS-C", "tx-23");
        // 正交干扰项：仅命中 status（不命中 keyword）与仅命中 keyword（不命中 status），防止 `||` 或单条件漏过滤
        Transaction tStatusOnly = sampleTrade(24L, "TX-OTHER-D", "tx-24");
        Transaction tKeywordOnly = sampleTrade(25L, "TX-MATCH-MISS-E", "tx-25");
        when(transactionRepository.findByBlockchainTxHashIsNotNullAndDeletedFalse(any(Sort.class)))
                .thenReturn(List.of(t1, t2, t3, tStatusOnly, tKeywordOnly));

        String json1 = "{\"tradeNo\":\"TX-MATCH-A\",\"sellerId\":10,\"buyerId\":20,\"quantity\":10,\"unitPrice\":50,\"totalAmount\":500}";
        String json2 = "{\"tradeNo\":\"TX-MATCH-B\",\"sellerId\":10,\"buyerId\":20,\"quantity\":10,\"unitPrice\":50,\"totalAmount\":500}";
        String json4 = "{\"tradeNo\":\"TX-OTHER-D\",\"sellerId\":10,\"buyerId\":20,\"quantity\":10,\"unitPrice\":50,\"totalAmount\":500}";
        when(blockchainService.queryTransactionByHash("tx-21"))
                .thenReturn(chainTradeTx("tx-21", "CreateTradeRecord", 0, List.of("CreateTradeRecord", "TX-MATCH-A", json1)));
        when(blockchainService.queryTransactionByHash("tx-22"))
                .thenReturn(chainTradeTx("tx-22", "CreateTradeRecord", 0, List.of("CreateTradeRecord", "TX-MATCH-B", json2)));
        when(blockchainService.queryTransactionByHash("tx-23")).thenReturn(null);
        when(blockchainService.queryTransactionByHash("tx-24"))
                .thenReturn(chainTradeTx("tx-24", "CreateTradeRecord", 0, List.of("CreateTradeRecord", "TX-OTHER-D", json4)));
        when(blockchainService.queryTransactionByHash("tx-25")).thenReturn(null);

        var res = chainReconciliationService.reconcile(2, 1, "TRADE", "MATCHED", "tx-match");

        assertEquals(5, res.getCheckedGlobal(), "全局总数应包含全部分支（含正交干扰项）");
        assertEquals(5L, res.getTotal());
        assertEquals(3, res.getMatched());
        assertEquals(2, res.getMissingOnChain());
        assertEquals(2L, res.getFilteredTotal(), "正交干扰项必须被剔除，过滤后总条数应严格为 2");
        assertEquals(1, res.getCheckedPage());
        assertEquals(1, res.getDetails().size());
        assertEquals("TX-MATCH-B", res.getDetails().get(0).get("reportNo"));
    }

    @Test
    @DisplayName("G-05: REPORT 分支按 statusFilter 与哈希 keyword（忽略大小写）正交过滤并准确分页")
    void reconcile_reportFiltersByStatusAndHashKeyword() {
        alignAllFields();
        CarbonReport rHit = CarbonReport.builder()
                .enterpriseId(10L).reportNo("CR-HIT").accountingPeriod("2026-Q1")
                .totalEmission(new BigDecimal("100.00")).status(5).blockchainTxHash("0xmiss-hash-1").build();
        rHit.setId(31L);
        CarbonReport rStatusOnly = CarbonReport.builder()
                .enterpriseId(10L).reportNo("CR-STAT-ONLY").accountingPeriod("2026-Q1")
                .totalEmission(new BigDecimal("100.00")).status(5).blockchainTxHash("0xother-hash-2").build();
        rStatusOnly.setId(32L);
        CarbonReport rKeywordOnly = onChainReport;
        rKeywordOnly.setBlockchainTxHash("0xMISS-HASH-OK");

        stubAll(List.of(rHit, rStatusOnly, rKeywordOnly));
        when(blockchainService.queryReportSnapshot(ref(31L, "CR-HIT"))).thenReturn(null);
        when(blockchainService.queryReportSnapshot(ref(32L, "CR-STAT-ONLY"))).thenReturn(null);
        when(blockchainService.queryReportSnapshot(ref(1L, "CR-001"))).thenReturn(v2Snapshot("0xMISS-HASH-OK"));

        var res = chainReconciliationService.reconcile(1, 10, "REPORT", "MISSING_ON_CHAIN", "0XMISS-HASH");

        assertEquals("REPORT", res.getEntityType());
        assertEquals(3, res.getCheckedGlobal());
        assertEquals(2, res.getMissingOnChain());
        assertEquals(1, res.getMatched());
        assertEquals(1L, res.getFilteredTotal());
        assertEquals("CR-HIT", res.getDetails().get(0).get("reportNo"));
    }

    @Test
    @DisplayName("G-05: judgeTrade 数值/主体不符、可比字段<3 与链查询异常各分支精确判定")
    void reconcileTrade_numericMismatchComparableUnder3AndQueryException() {
        Transaction tMismatch = sampleTrade(26L, "TX-26", "tx-26");
        Transaction tUnder3 = sampleTrade(27L, "TX-27", "tx-27");
        Transaction tErr = sampleTrade(28L, "TX-28", "tx-28");
        when(transactionRepository.findByBlockchainTxHashIsNotNullAndDeletedFalse(any(Sort.class)))
                .thenReturn(List.of(tMismatch, tUnder3, tErr));

        String jsonMismatch = "{\"tradeNo\":\"TX-26\",\"sellerId\":999,\"buyerId\":888,\"quantity\":12,\"unitPrice\":60,\"totalAmount\":500}";
        // totalAmount 非空但仅有 2 个可比对字段（< MIN_TRADE_COMPARABLE_FIELDS=3）
        String jsonUnder3 = "{\"tradeNo\":\"TX-27\",\"totalAmount\":500}";
        when(blockchainService.queryTransactionByHash("tx-26"))
                .thenReturn(chainTradeTx("tx-26", "CreateTradeRecord", 0, List.of("CreateTradeRecord", "TX-26", jsonMismatch)));
        when(blockchainService.queryTransactionByHash("tx-27"))
                .thenReturn(chainTradeTx("tx-27", "CreateTradeRecord", 0, List.of("CreateTradeRecord", "TX-27", jsonUnder3)));
        when(blockchainService.queryTransactionByHash("tx-28"))
                .thenThrow(com.oaiss.chain.exception.BlockchainException.connectionFailed("peer down"));

        var res = chainReconciliationService.reconcile(1, 10, "TRADE", null, null);

        assertEquals(3, res.getCheckedGlobal());
        assertEquals(1, res.getContentMismatch());
        assertEquals(1, res.getInsufficientData());
        assertEquals(1, res.getUnverifiable());
        assertEquals(List.of("sellerId", "buyerId", "quantity", "unitPrice"), res.getDetails().get(0).get("mismatchFields"));
        assertEquals("INSUFFICIENT_DATA", res.getDetails().get(1).get("status"));
        assertNull(res.getDetails().get(2).get("txHashVerified"));
        assertEquals("UNVERIFIABLE", res.getDetails().get(2).get("status"));
    }

    @Test
    @DisplayName("G-05: TRADE 分支对账不污染 REPORT 的 MetricsService 指标")
    void reconcile_tradeDoesNotPolluteReportMetrics() {
        MetricsService metricsMock = mock(MetricsService.class);
        ChainReconciliationService svcWithMetrics = new ChainReconciliationService(
                carbonReportRepository, blockchainService, outboxMessageRepository,
                transactionRepository, objectMapper, metricsMock, reportChainRecordRepository);
        when(transactionRepository.findByBlockchainTxHashIsNotNullAndDeletedFalse(any(Sort.class)))
                .thenReturn(List.of());

        svcWithMetrics.reconcile(1, 10, "TRADE", null, null);
        verify(metricsMock, never()).recordReconciliation(anyInt(), anyInt());

        when(carbonReportRepository.findByBlockchainTxHashIsNotNullAndDeletedFalse(any(Sort.class)))
                .thenReturn(List.of());
        svcWithMetrics.reconcile(1, 10, "REPORT", null, null);
        verify(metricsMock, times(1)).recordReconciliation(0, 0);
    }

    @Test
    @DisplayName("G-05: markHistoricalMockData 同步 upsert ReportChainRecord 标为 HISTORICAL_MOCK")
    void markHistoricalMockData_syncsReportChainRecord() {
        onChainReport.setBlockchainTxHash("tx_mock_r1");
        when(carbonReportRepository.findByBlockchainTxHashLikeAndDeletedFalse(any()))
                .thenReturn(List.of(onChainReport));
        when(transactionRepository.findByBlockchainTxHashLikeAndDeletedFalse(any()))
                .thenReturn(List.of(pendingTrade));

        int marked = chainReconciliationService.markHistoricalMockData(88L);

        assertEquals(2, marked);
        ArgumentCaptor<ReportChainRecord> captor = ArgumentCaptor.forClass(ReportChainRecord.class);
        verify(reportChainRecordRepository, times(2)).save(captor.capture());
        List<ReportChainRecord> saved = captor.getAllValues();
        assertEquals(ReportChainRecord.ENTITY_TYPE_REPORT, saved.get(0).getEntityType());
        assertEquals("HISTORICAL_MOCK", saved.get(0).getChainMark());
        assertEquals(88L, saved.get(0).getMarkedBy());
        assertEquals(ReportChainRecord.ENTITY_TYPE_TRADE, saved.get(1).getEntityType());
        assertEquals("HISTORICAL_MOCK", saved.get(1).getChainMark());
    }

    @Test
    @DisplayName("G-05: listDeadLetters 支持 status=ALL 与 aggregateType 筛选，并限制 MAX_PAGE_SIZE=200")
    void listDeadLetters_supportsStatusAllAggregateTypeAndMaxPageSize() {
        when(outboxMessageRepository.findByDeletedFalseOrderByCreatedAtDesc(any(Pageable.class)))
                .thenReturn(Page.empty());
        when(outboxMessageRepository.findByAggregateTypeAndDeletedFalseOrderByCreatedAtDesc(eq("TRADE"), any(Pageable.class)))
                .thenReturn(Page.empty());
        when(outboxMessageRepository.findByAggregateTypeAndStatusAndDeletedFalseOrderByCreatedAtDesc(eq("TRADE"), eq("FAILED"), any(Pageable.class)))
                .thenReturn(Page.empty());

        chainReconciliationService.listDeadLetters(1, 500, null, "ALL");
        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(outboxMessageRepository).findByDeletedFalseOrderByCreatedAtDesc(pageableCaptor.capture());
        assertEquals(200, pageableCaptor.getValue().getPageSize());

        chainReconciliationService.listDeadLetters(1, 10, "trade", "ALL");
        verify(outboxMessageRepository).findByAggregateTypeAndDeletedFalseOrderByCreatedAtDesc(eq("TRADE"), any(Pageable.class));

        chainReconciliationService.listDeadLetters(1, 10, "TRADE", "failed");
        verify(outboxMessageRepository).findByAggregateTypeAndStatusAndDeletedFalseOrderByCreatedAtDesc(eq("TRADE"), eq("FAILED"), any(Pageable.class));
    }

    @Test
    @DisplayName("G-05: replayDeadLetter 拒绝已逻辑删除的消息")
    void replayDeadLetter_rejectsDeletedMessage() {
        OutboxMessage deletedDead = OutboxMessage.builder()
                .messageId("m-del")
                .aggregateType("REPORT")
                .aggregateId(99L)
                .topic("CreateCarbonReportV2")
                .payload("{}")
                .status("DEAD")
                .retryCount(5)
                .build();
        deletedDead.setId(99L);
        deletedDead.setDeleted(true);
        when(outboxMessageRepository.findById(99L)).thenReturn(Optional.of(deletedDead));

        assertThrows(com.oaiss.chain.exception.BusinessException.class,
                () -> chainReconciliationService.replayDeadLetter(99L));
        verify(outboxMessageRepository, never()).save(any());
    }
}
