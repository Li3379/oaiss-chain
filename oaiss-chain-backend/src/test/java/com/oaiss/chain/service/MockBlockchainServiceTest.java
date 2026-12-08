package com.oaiss.chain.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;
import org.springframework.data.domain.Page;

import static org.junit.jupiter.api.Assertions.*;

/**
 * * BlockchainService 单元测试
 * 
 * * @author OAISS Team
 */
@ExtendWith(MockitoExtension.class)
class MockBlockchainServiceTest {

    private MockBlockchainService blockchainService;

    @BeforeEach
    void setUp() {
        blockchainService = new MockBlockchainService();
    }

    @Test
    @DisplayName("W0：Mock 模式不得伪造交易哈希（历史上 tx_mock_ 会被当成真实存证）")
    void testInvokeChaincode() {
        String txHash = blockchainService.invokeChaincode(
                "carbon-channel",
                "carbon-report-cc",
                "commitReport",
                "arg1", "arg2"
        );

        // 语义已反转：此前断言 txHash 以 tx_mock_ 开头，等于把「伪造存证」写进契约。
        // 现在必须断言 null——调用方据此让报告停留在「审核通过」而非「已上链」。
        assertNull(txHash, "Mock 模式必须不产出哈希，否则会污染 blockchain_tx_hash");
    }

    @Test
    @DisplayName("测试链码查询")
    void testQueryChaincode() {
        String result = blockchainService.queryChaincode(
                "carbon-channel",
                "carbon-report-cc",
                "queryReport",
                "reportId"
        );

        assertNotNull(result);
        assertTrue(result.contains("status"));
        assertTrue(result.contains("success"));
    }

    @Test
    @DisplayName("W0：碳报告上链不产出哈希")
    void testCommitReportToChain() {
        Long reportId = 1L;
        String reportData = "{\"reportNo\":\"CR20240101001\",\"totalEmission\":1000.00}";

        String txHash = blockchainService.commitReportToChain(reportId, reportData);

        assertNull(txHash, "Mock 模式不产出 txHash，报告应停留 APPROVED 而非 ON_CHAIN");
    }

    @Test
    @DisplayName("W0：交易记录上链不产出哈希")
    void testCommitTradeToChain() {
        Long tradeId = 1L;
        String tradeData = "{\"tradeNo\":\"TX20240101001\",\"quantity\":100.00}";

        String txHash = blockchainService.commitTradeToChain(tradeId, tradeData);

        assertNull(txHash, "Mock 模式不产出 txHash，避免 trade 记录被误认为已存证");
    }

    @Test
    @DisplayName("测试区块查询")
    void testQueryBlock() {
        Long blockNumber = 100L;

        String blockInfo = blockchainService.queryBlock(blockNumber);

        assertNotNull(blockInfo);
        assertTrue(blockInfo.contains("blockNumber"));
        // 断言已反转（A1）：此前这里断言 `txCount` 存在，等于把「凭空捏造交易数」
        // 写进契约。Mock 无账本，正确的契约是「不给出该字段」。
        assertFalse(blockInfo.contains("txCount"), "Mock 无账本，不得给出交易数");
    }

    /**
     * A1 回归：Mock 模式没有账本，就不该给出「这个块里有几笔交易」的结论。
     *
     * <p>改前 {@code queryBlock} 恒返回 {@code "txCount":1}——一个凭空捏造的数字。
     * 前端把它当成账本事实展示，与「后端没给」在界面上完全同形，谁都分辨不出来。
     * 修后 Mock 不产出 {@code txCount}，也不产出 {@code transactions}；
     * 前端据「字段缺失」显示「未能加载，不代表没有」，而不是「0 笔」。</p>
     */
    @Test
    @DisplayName("A1：Mock 区块详情不得编造 txCount")
    void queryBlock_shouldNotFabricateTxCount() {
        String blockInfo = blockchainService.queryBlock(100L);

        assertFalse(blockInfo.contains("txCount"),
                "Mock 无账本，txCount 只能是编造值——不得出现在响应里");
        assertFalse(blockInfo.contains("transactions"),
                "Mock 无账本，不得声称块内有/没有交易");
    }

    @Test
    @DisplayName("A1：Mock 区块列表不得编造每个块的 txCount")
    void listLatestBlocks_shouldNotFabricateTxCount() {
        Page<Map<String, Object>> page = blockchainService.listLatestBlocks(1, 4);

        assertEquals(4, page.getContent().size());
        for (Map<String, Object> block : page.getContent()) {
            assertFalse(block.containsKey("txCount"),
                    "Mock 无账本，逐块随机的 txCount 会被演示现场当成真实存证核对");
        }
    }

    /**
     * Mock 模式没有账本：提交只返回哈希，不落存储。因此「链上快照」恒为空，
     * 语义等于「链上查无此报告」。刻意不伪造快照，否则开发环境的对账会呈现假绿。
     */
    @Test
    @DisplayName("测试链上报告快照在 Mock 下为空")
    void testQueryReportSnapshotReturnsNull() {
        assertNull(blockchainService.queryReportSnapshot(ReportLedgerRef.of(1L, "CR-001")));
    }

    @Test
    @DisplayName("测试签名验证")
    void testVerifySignature() {
        String data = "test-data-content";
        String signature = "mock-signature";
        String publicKey = "mock-public-key";

        boolean result = blockchainService.verifySignature(data, signature, publicKey);

        assertTrue(result); // Mock环境默认验证通过
    }

    @Test
    @DisplayName("测试连接状态检查")
    void testCheckConnection() {
        Map<String, Object> status = blockchainService.checkConnection();

        assertNotNull(status);
        assertEquals(true, status.get("connected"));
        assertEquals("carbon-channel", status.get("channel"));
        assertEquals(2, status.get("peers"));
        assertEquals(1, status.get("orderers"));
        assertEquals("MOCK", status.get("mode"));
        assertEquals("MockMSP", status.get("mspId"));
        assertEquals("carbon-chaincode", status.get("chaincode"));
        assertNotNull(status.get("timestamp"));
    }

    @Test
    @DisplayName("G-02：Mock 模式声明与对称查询契约")
    void mockSymmetryMethods_shouldRespectNoFakeLedgerContract() {
        assertTrue(blockchainService.isMockMode());
        assertNull(blockchainService.queryTransactionByHash("a".repeat(64)));

        Map<String, Object> counts = blockchainService.getChainLedgerCounts();
        assertEquals(true, counts.get("isMockMode"));
        assertEquals("carbon-channel", counts.get("channel"));
    }

    @Test
    @DisplayName("W0：链上交易列表返回空页而非编造流水")
    void testListTransactions() {
        Page<Map<String, Object>> page = blockchainService.listTransactions(2, 3);

        // 语义已反转：历史实现编造 size 条 tx_mock_ 流水、总数恒为 100，
        // 区块链浏览器在 Mock 模式下因此显示一屏假交易，演示时会被当成真实存证核对。
        assertTrue(page.getContent().isEmpty(), "Mock 模式必须无链上数据，不得编造流水");
        assertEquals(0, page.getTotalElements());
    }

    @Test
    @DisplayName("G-02：listTransactions 7 参重载与非正数/空分页参数不抛错")
    void listTransactions_withInvalidPageSizeAndFilterOverload_shouldNotThrow() {
        Page<Map<String, Object>> p1 = blockchainService.listTransactions(0, -1);
        Page<Map<String, Object>> p2 = blockchainService.listTransactions(null, null);
        Page<Map<String, Object>> p3 = blockchainService.listTransactions(
                0, -1, "abc", 1L, "CreateCarbonReportV2", "VALID", "kw");

        assertTrue(p1.getContent().isEmpty());
        assertEquals(0, p1.getTotalElements());
        assertTrue(p2.getContent().isEmpty());
        assertEquals(10, p2.getSize());
        assertTrue(p3.getContent().isEmpty());
    }

    @Test
    @DisplayName("测试最新区块列表分页")
    void testListLatestBlocks() {
        Page<Map<String, Object>> page = blockchainService.listLatestBlocks(1, 4);

        assertEquals(4, page.getContent().size());
        assertEquals(10000, page.getTotalElements());
        assertEquals(0, page.getNumber());
        assertEquals(4, page.getSize());
        assertEquals("REGULAR", page.getContent().get(0).get("blockType"));
        assertEquals("carbon-channel", page.getContent().get(0).get("channel"));
        assertNotNull(page.getContent().get(0).get("previousHash"));
        assertTrue(page.getContent().get(1).containsKey("blockHash"));
    }

    @Test
    @DisplayName("G-02：区块 #0 为 GENESIS 且非正数/空分页参数不抛错")
    void listLatestBlocks_genesisAndSafePagination() {
        Page<Map<String, Object>> genesisPage = blockchainService.listLatestBlocks(2501, 4);
        assertEquals(1, genesisPage.getContent().size());
        assertEquals(0L, ((Number) genesisPage.getContent().get(0).get("blockNumber")).longValue());
        assertEquals("GENESIS", genesisPage.getContent().get(0).get("blockType"));
        assertEquals("", genesisPage.getContent().get(0).get("previousHash"));
        assertEquals("carbon-channel", genesisPage.getContent().get(0).get("channel"));

        Page<Map<String, Object>> clamped = blockchainService.listLatestBlocks(0, -1);
        assertEquals(1, clamped.getContent().size());
        assertEquals(10000L, ((Number) clamped.getContent().get(0).get("blockNumber")).longValue());

        Page<Map<String, Object>> defaults = blockchainService.listLatestBlocks(null, null);
        assertEquals(10, defaults.getContent().size());
    }
}
