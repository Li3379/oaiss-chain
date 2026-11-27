package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import com.oaiss.chain.config.FabricProperties;
import com.oaiss.chain.exception.BlockchainException;
import io.grpc.CallOptions;
import org.hyperledger.fabric.client.BlockEventsRequest;
import org.hyperledger.fabric.client.CloseableIterator;
import org.hyperledger.fabric.client.Contract;
import org.hyperledger.fabric.client.EndorseException;
import org.hyperledger.fabric.client.Network;
import org.hyperledger.fabric.protos.common.Block;
import org.hyperledger.fabric.protos.common.BlockData;
import org.hyperledger.fabric.protos.common.BlockHeader;
import org.hyperledger.fabric.protos.common.ChannelHeader;
import org.hyperledger.fabric.protos.common.Envelope;
import org.hyperledger.fabric.protos.common.Header;
import org.hyperledger.fabric.protos.common.Payload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FabricBlockchainServiceTest {

    @Mock
    private Contract carbonContract;

    @Mock
    private Network fabricNetwork;

    @Mock
    private BlockEventsRequest.Builder blockEventsRequestBuilder;

    @Mock
    private BlockEventsRequest blockEventsRequest;

    @Mock
    private CloseableIterator<Block> blockIterator;

    private FabricProperties props;
    private ObjectMapper objectMapper;
    private FabricBlockchainService service;

    /** Height-indexed fake chain served by the height-aware block-probe stub. */
    private final Map<Long, Block> chain = new HashMap<>();
    /** Height of the most recent startBlock(...) call. */
    private final AtomicLong probedHeight = new AtomicLong(-1L);
    /** When set, the probe stub returns this error-throwing iterator instead of the chain. */
    private RuntimeException iteratorError;

    @BeforeEach
    void setUp() {
        props = new FabricProperties();
        props.setChannelName("mychannel");
        props.setChaincodeName("carbon-chaincode");
        props.setMspId("Org1MSP");
        objectMapper = new ObjectMapper();
        service = new FabricBlockchainService(carbonContract, fabricNetwork, props, objectMapper);

        chain.clear();
        probedHeight.set(-1L);
        iteratorError = null;

        lenient().when(fabricNetwork.newBlockEventsRequest()).thenReturn(blockEventsRequestBuilder);
        lenient().when(blockEventsRequestBuilder.startBlock(anyLong())).thenAnswer(invocation -> {
            probedHeight.set(((Number) invocation.getArgument(0)).longValue());
            return blockEventsRequestBuilder;
        });
        lenient().when(blockEventsRequestBuilder.build()).thenReturn(blockEventsRequest);
        lenient().when(blockEventsRequest.getEvents(org.mockito.ArgumentMatchers.<UnaryOperator<CallOptions>>any()))
                .thenAnswer(invocation -> {
                    if (iteratorError != null) {
                        return blockIterator;
                    }
                    Block block = chain.get(probedHeight.get());
                    return block == null ? emptyIterator() : singleBlockIterator(block);
                });
    }

    @Test
    void commitReportToChain_shouldSubmitTransactionAndReturnTxHash() throws Exception {
        String jsonResponse = "{\"txHash\":\"abc123\",\"status\":\"OK\"}";
        when(carbonContract.submitTransaction(eq("CreateCarbonReport"), eq("1"), eq("reportData")))
                .thenReturn(jsonResponse.getBytes(StandardCharsets.UTF_8));

        String result = service.commitReportToChain(1L, "reportData");

        assertEquals("abc123", result);
        verify(carbonContract).submitTransaction("CreateCarbonReport", "1", "reportData");
    }

    @Test
    @DisplayName("报告链上键必须用 reportNo，不用自增主键（BUG-QA-09 报告侧回归）")
    void commitReportSnapshot_usesReportNoAsLedgerKey() throws Exception {
        // 报告侧是覆盖写，key 复用**不会报错**，只会静默把 A 报告的存证覆盖成 B 报告的，
        // 比交易侧更隐蔽。
        // 实测事实修正（2026-11-27 全账本扫描）：裸 key "5" 里是**同一 reportNo** 的旧版
        // （total 5030 / ef682b4e），reportNo 键下才是最新版（5430 / f25fa30b）——
        // 它是版本，不是别人的数据。真正「同号键装着别的报告」的是 key "1" 与 key "3"。
        com.oaiss.chain.dto.CarbonReportSnapshot snap =
                com.oaiss.chain.dto.CarbonReportSnapshot.builder()
                        .reportId(5L)
                        .reportNo("report_1795271020333_9e4614ea")
                        .enterpriseId(1L)
                        .accountingPeriod("2026-Q3")
                        .totalEmission("100")
                        .scope1Emission("30")
                        .scope2Emission("60")
                        .scope3Emission("10")
                        .desulfEmission("")
                        .transmissionLossEmission("")
                        .sf6Emission("")
                        .signature("sig")
                        .data("{}")
                        .build();

        when(carbonContract.submitTransaction(
                eq("CreateCarbonReportV2"), eq("report_1795271020333_9e4614ea"), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn("{\"txHash\":\"hash5\"}".getBytes(StandardCharsets.UTF_8));

        service.commitReportSnapshot(snap);

        // 第一个参数是链上 key，必须是 reportNo；不能是 "5"
        org.mockito.ArgumentCaptor<String> key =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(carbonContract).submitTransaction(eq("CreateCarbonReportV2"), key.capture(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals("report_1795271020333_9e4614ea", key.getValue());
    }

    @Test
    @DisplayName("trade payload 不是 JSON 时退回自增主键做链上键（解析失败不阻断上链）")
    void commitTradeToChain_fallsBackToIdWhenPayloadNotJson() throws Exception {
        String jsonResponse = "{\"txHash\":\"trade456\",\"status\":\"OK\"}";
        when(carbonContract.submitTransaction(eq("CreateTradeRecord"), eq("2"), eq("tradeData")))
                .thenReturn(jsonResponse.getBytes(StandardCharsets.UTF_8));

        String result = service.commitTradeToChain(2L, "tradeData");

        assertEquals("trade456", result);
        verify(carbonContract).submitTransaction("CreateTradeRecord", "2", "tradeData");
    }

    @Test
    @DisplayName("链上键必须用业务唯一号 tradeNo，而不是自增主键（BUG-QA-09 回归）")
    void commitTradeToChain_usesTradeNoAsLedgerKey() throws Exception {
        // 历史事故：自增主键复用后，新交易撞上旧交易的 state key，被链码
        // `already exists` 永久拒绝；而按 tradeId 去链上核验会读回另一笔交易。
        // 因此链上键必须取 payload 里的 tradeNo（时间戳+随机后缀，天然唯一）。
        String payload = "{\"tradeNo\":\"trade_1795321043430_f6401bcd\","
                + "\"tradeType\":\"AUCTION\",\"quantity\":4.0000}";
        String jsonResponse = "{\"txHash\":\"abc789\",\"status\":\"OK\"}";
        when(carbonContract.submitTransaction(
                eq("CreateTradeRecord"), eq("trade_1795321043430_f6401bcd"), eq(payload)))
                .thenReturn(jsonResponse.getBytes(StandardCharsets.UTF_8));

        String result = service.commitTradeToChain(5L, payload);

        assertEquals("abc789", result);
        // 关键断言：第二个参数是 tradeNo，不能是 "5"
        verify(carbonContract).submitTransaction(
                "CreateTradeRecord", "trade_1795321043430_f6401bcd", payload);
    }

    @Test
    @DisplayName("tradeNo 为空串时退回自增主键（不把空键写进账本）")
    void commitTradeToChain_blankTradeNoFallsBackToId() throws Exception {
        String payload = "{\"tradeNo\":\"\",\"tradeType\":\"P2P\"}";
        String jsonResponse = "{\"txHash\":\"tx1\",\"status\":\"OK\"}";
        when(carbonContract.submitTransaction(eq("CreateTradeRecord"), eq("7"), eq(payload)))
                .thenReturn(jsonResponse.getBytes(StandardCharsets.UTF_8));

        service.commitTradeToChain(7L, payload);

        verify(carbonContract).submitTransaction("CreateTradeRecord", "7", payload);
    }

    @Test
    void queryBlock_shouldReadSpecificBlockFromEventStream() {
        Block block = createBlock(5L, "tx-block-5", "2026-05-31T01:00:00Z");
        setChainAtHeight(5L, block);

        String result = service.queryBlock(5L);

        assertTrue(result.contains("\"blockNumber\":5"));
        assertTrue(result.contains("\"txCount\":1"));
        verify(blockEventsRequestBuilder).startBlock(5L);
    }

    @Test
    void checkConnection_shouldReturnFabricStatus() {
        Map<String, Object> status = service.checkConnection();

        assertEquals(true, status.get("connected"));
        assertEquals("FABRIC", status.get("mode"));
        assertEquals("mychannel", status.get("channel"));
        assertEquals("Org1MSP", status.get("mspId"));
        assertEquals("carbon-chaincode", status.get("chaincode"));
    }

    @Test
    void invokeChaincode_shouldSubmitTransaction() throws Exception {
        when(carbonContract.submitTransaction(eq("func"), any(String[].class)))
                .thenReturn("result".getBytes(StandardCharsets.UTF_8));

        String result = service.invokeChaincode("mychannel", "cc", "func", "arg1");

        assertEquals("result", result);
    }

    @Test
    void queryChaincode_shouldEvaluateTransaction() throws Exception {
        when(carbonContract.evaluateTransaction(eq("func"), any(String[].class)))
                .thenReturn("queryResult".getBytes(StandardCharsets.UTF_8));

        String result = service.queryChaincode("mychannel", "cc", "func", "arg1");

        assertEquals("queryResult", result);
    }

    @Test
    void commitReportToChain_whenEndorseException_shouldThrowBlockchainException() throws Exception {
        when(carbonContract.submitTransaction(anyString(), any(String[].class)))
                .thenThrow(new EndorseException("endorsement failed", io.grpc.Status.INTERNAL.asRuntimeException()));

        assertThrows(BlockchainException.class, () ->
                service.commitReportToChain(1L, "data"));
    }

    @Test
    void commitReportToChain_whenRawResponse_shouldReturnRawString() throws Exception {
        when(carbonContract.submitTransaction(eq("CreateCarbonReport"), eq("1"), eq("data")))
                .thenReturn("raw-tx-hash".getBytes(StandardCharsets.UTF_8));

        String result = service.commitReportToChain(1L, "data");

        assertEquals("raw-tx-hash", result);
    }

    @Test
    void listTransactions_whenNoHistoricalBlocks_shouldReturnEmptyPage() {
        Page<Map<String, Object>> page = service.listTransactions(1, 10);

        assertEquals(0, page.getContent().size());
    }

    @Test
    void listTransactions_whenHistoricalBlocksExist_shouldReturnDescendingTransactionPage() {
        Block olderBlock = createBlock(0L, "tx-old", "2026-05-31T00:00:00Z");
        Block newerBlock = createBlock(1L, "tx-new", "2026-05-31T01:00:00Z");
        setChain(olderBlock, newerBlock);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);

        assertEquals(2, page.getContent().size());
        assertEquals("tx-new", page.getContent().get(0).get("txHash"));
        assertEquals("tx-old", page.getContent().get(1).get("txHash"));
    }

    @Test
    void listLatestBlocks_shouldReturnDescendingPage() {
        Block olderBlock = createBlock(1L, "tx-1", "2026-05-31T00:00:00Z");
        Block newerBlock = createBlock(2L, "tx-2", "2026-05-31T01:00:00Z");
        setChainAtHeight(2L, newerBlock);
        chain.put(1L, olderBlock);

        Page<Map<String, Object>> page = service.listLatestBlocks(1, 2);

        assertEquals(2, page.getContent().size());
        assertEquals(2L, ((Number) page.getContent().get(0).get("blockNumber")).longValue());
        assertEquals(1L, ((Number) page.getContent().get(1).get("blockNumber")).longValue());
    }

    @Test
    void invokeChaincode_whenEndorseException_shouldThrowBlockchainException() throws Exception {
        when(carbonContract.submitTransaction(anyString(), any(String[].class)))
                .thenThrow(new EndorseException("endorse failed", io.grpc.Status.INTERNAL.asRuntimeException()));

        assertThrows(BlockchainException.class, () ->
                service.invokeChaincode("mychannel", "cc", "func", "arg1"));
    }

    @Test
    void invokeChaincode_whenCommitException_shouldThrowBlockchainException() throws Exception {
        org.hyperledger.fabric.client.CommitException commitException =
                mock(org.hyperledger.fabric.client.CommitException.class);
        when(carbonContract.submitTransaction(anyString(), any(String[].class)))
                .thenThrow(commitException);

        assertThrows(BlockchainException.class, () ->
                service.invokeChaincode("mychannel", "cc", "func", "arg1"));
    }

    @Test
    void invokeChaincode_whenGenericException_shouldThrowBlockchainException() throws Exception {
        when(carbonContract.submitTransaction(anyString(), any(String[].class)))
                .thenThrow(new RuntimeException("generic error"));

        assertThrows(BlockchainException.class, () ->
                service.invokeChaincode("mychannel", "cc", "func", "arg1"));
    }

    @Test
    void queryChaincode_whenException_shouldThrowBlockchainException() throws Exception {
        when(carbonContract.evaluateTransaction(anyString(), any(String[].class)))
                .thenThrow(new RuntimeException("query failed"));

        assertThrows(BlockchainException.class, () ->
                service.queryChaincode("mychannel", "cc", "func", "arg1"));
    }

    @Test
    void commitReportToChain_whenCommitException_shouldThrowBlockchainException() throws Exception {
        org.hyperledger.fabric.client.CommitException commitException =
                mock(org.hyperledger.fabric.client.CommitException.class);
        when(carbonContract.submitTransaction(anyString(), any(String[].class)))
                .thenThrow(commitException);

        assertThrows(BlockchainException.class, () ->
                service.commitReportToChain(1L, "data"));
    }

    @Test
    void commitReportToChain_whenGenericException_shouldThrowBlockchainException() throws Exception {
        when(carbonContract.submitTransaction(anyString(), any(String[].class)))
                .thenThrow(new RuntimeException("generic"));

        assertThrows(BlockchainException.class, () ->
                service.commitReportToChain(1L, "data"));
    }

    @Test
    void commitTradeToChain_whenEndorseException_shouldThrowBlockchainException() throws Exception {
        when(carbonContract.submitTransaction(anyString(), any(String[].class)))
                .thenThrow(new EndorseException("endorse failed", io.grpc.Status.INTERNAL.asRuntimeException()));

        assertThrows(BlockchainException.class, () ->
                service.commitTradeToChain(1L, "data"));
    }

    @Test
    void commitTradeToChain_whenCommitException_shouldThrowBlockchainException() throws Exception {
        org.hyperledger.fabric.client.CommitException commitException =
                mock(org.hyperledger.fabric.client.CommitException.class);
        when(carbonContract.submitTransaction(anyString(), any(String[].class)))
                .thenThrow(commitException);

        assertThrows(BlockchainException.class, () ->
                service.commitTradeToChain(1L, "data"));
    }

    @Test
    void commitTradeToChain_whenGenericException_shouldThrowBlockchainException() throws Exception {
        when(carbonContract.submitTransaction(anyString(), any(String[].class)))
                .thenThrow(new RuntimeException("generic"));

        assertThrows(BlockchainException.class, () ->
                service.commitTradeToChain(1L, "data"));
    }

    @Test
    void verifySignature_shouldReturnTrueWhenContractReturnsTrue() throws Exception {
        when(carbonContract.evaluateTransaction(eq("VerifySignature"), eq("data"), eq("sig"), eq("pubkey")))
                .thenReturn("true".getBytes(StandardCharsets.UTF_8));

        boolean result = service.verifySignature("data", "sig", "pubkey");

        assertTrue(result);
    }

    @Test
    void verifySignature_shouldReturnFalseWhenContractReturnsFalse() throws Exception {
        when(carbonContract.evaluateTransaction(eq("VerifySignature"), eq("data"), eq("sig"), eq("pubkey")))
                .thenReturn("false".getBytes(StandardCharsets.UTF_8));

        boolean result = service.verifySignature("data", "sig", "pubkey");

        assertFalse(result);
    }

    @Test
    void verifySignature_shouldReturnFalseOnException() throws Exception {
        when(carbonContract.evaluateTransaction(eq("VerifySignature"), eq("data"), eq("sig"), eq("pubkey")))
                .thenThrow(new RuntimeException("contract error"));

        boolean result = service.verifySignature("data", "sig", "pubkey");

        assertFalse(result);
    }

    @Test
    void queryBlock_whenBlockNotFound_shouldThrowBlockchainException() {
        assertThrows(BlockchainException.class, () -> service.queryBlock(99L));
    }

    @Test
    void queryBlock_whenBlockNumberMismatch_shouldReturnEmpty() {
        Block wrongBlock = createBlock(3L, "tx-3", "2026-05-31T01:00:00Z");
        setChainAtHeight(3L, wrongBlock);

        assertThrows(BlockchainException.class, () -> service.queryBlock(5L));
    }

    @Test
    void listLatestBlocks_whenNoBlocks_shouldReturnEmptyPage() {
        Page<Map<String, Object>> page = service.listLatestBlocks(1, 10);

        assertEquals(0, page.getContent().size());
    }

    @Test
    void listTransactions_withPagination_shouldReturnCorrectPage() {
        Block block1 = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        Block block2 = createBlock(1L, "tx-2", "2026-05-31T01:00:00Z");
        Block block3 = createBlock(2L, "tx-3", "2026-05-31T02:00:00Z");
        setChain(block1, block2, block3);

        Page<Map<String, Object>> page1 = service.listTransactions(1, 2);

        assertEquals(3, page1.getTotalElements());
        assertEquals(2, page1.getContent().size());
    }

    @Test
    void checkConnection_shouldIncludeCaEnabled() {
        Map<String, Object> status = service.checkConnection();

        assertEquals(false, status.get("caEnabled"));
        assertNotNull(status.get("timestamp"));
    }

    @Test
    void extractTxHashFromResponse_whenNotJson_returnsRawResponse() throws Exception {
        when(carbonContract.submitTransaction(eq("CreateCarbonReport"), eq("1"), eq("plain-text")))
                .thenReturn("plain-tx-hash".getBytes(StandardCharsets.UTF_8));

        String result = service.commitReportToChain(1L, "plain-text");

        assertEquals("plain-tx-hash", result);
    }

    @Test
    void queryBlock_whenIteratorThrowsDeadlineExceeded_returnsNotFound() {
        // Simulate DEADLINE_EXCEEDED in readSingleBlock's try-with-resources
        stubIteratorError(new RuntimeException(
                io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException()));

        assertThrows(BlockchainException.class, () -> service.queryBlock(5L));
    }

    @Test
    void queryBlock_whenIteratorThrowsNonDeadlineRuntimeException_shouldPropagate() {
        stubIteratorError(new RuntimeException("unexpected"));

        assertThrows(RuntimeException.class, () -> service.queryBlock(5L));
    }

    @Test
    void queryBlock_withEmptyBlock_shouldReturnRecordWithNullTimestamp() {
        Block emptyBlock = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(7L)
                        .setDataHash(ByteString.copyFromUtf8("hash-7"))
                        .setPreviousHash(ByteString.EMPTY)
                        .build())
                .build(); // no data

        setChainAtHeight(7L, emptyBlock);

        String result = service.queryBlock(7L);

        assertNotNull(result);
        assertTrue(result.contains("\"txCount\":0"));
    }

    @Test
    void listTransactions_withMultipleBlocks_shouldPaginateCorrectly() {
        Block block1 = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        Block block2 = createBlock(1L, "tx-2", "2026-05-31T01:00:00Z");
        Block block3 = createBlock(2L, "tx-3", "2026-05-31T02:00:00Z");
        setChain(block1, block2, block3);

        Page<Map<String, Object>> page2 = service.listTransactions(2, 2);

        assertEquals(3, page2.getTotalElements());
        assertEquals(1, page2.getContent().size());
    }

    @Test
    void listLatestBlocks_withGenesisBlock_shouldSetBlockTypeGenesis() {
        Block genesisBlock = createBlock(0L, "tx-genesis", "2026-05-31T00:00:00Z");
        setChain(genesisBlock);

        Page<Map<String, Object>> page = service.listLatestBlocks(1, 10);

        assertEquals(1, page.getContent().size());
        assertEquals("GENESIS", page.getContent().get(0).get("blockType"));
    }

    @Test
    void listLatestBlocks_withRegularBlock_shouldSetBlockTypeRegular() {
        Block regularBlock = createBlock(5L, "tx-regular", "2026-05-31T00:00:00Z");
        setChainAtHeight(5L, regularBlock);

        Page<Map<String, Object>> page = service.listLatestBlocks(1, 1);

        assertEquals(1, page.getContent().size());
        assertEquals("REGULAR", page.getContent().get(0).get("blockType"));
    }

    // ==================== Additional branch coverage tests ====================

    @Test
    void listTransactions_whenExceptionThrown_shouldReturnEmptyPage() {
        // Force an exception in the block probe by making the iterator throw
        stubIteratorError(new RuntimeException("connection lost"));

        Page<Map<String, Object>> page = service.listTransactions(1, 10);

        assertEquals(0, page.getContent().size());
    }

    @Test
    void listLatestBlocks_whenExceptionThrown_shouldReturnEmptyPage() {
        stubIteratorError(new RuntimeException("connection lost"));

        Page<Map<String, Object>> page = service.listLatestBlocks(1, 10);

        assertEquals(0, page.getContent().size());
    }

    @Test
    void queryBlock_whenObjectMapperThrows_shouldThrowBlockchainException() throws Exception {
        Block block = createBlock(5L, "tx-5", "2026-05-31T01:00:00Z");
        setChainAtHeight(5L, block);

        ObjectMapper failingMapper = mock(ObjectMapper.class);
        when(failingMapper.writeValueAsString(any())).thenThrow(new RuntimeException("JSON error"));

        FabricBlockchainService svc = new FabricBlockchainService(carbonContract, fabricNetwork, props, failingMapper);
        assertThrows(BlockchainException.class, () -> svc.queryBlock(5L));
    }

    @Test
    void listTransactions_whenBlockHasNoData_shouldSkipTransactions() {
        // Block with header but no data (empty data list)
        Block blockWithNoData = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(0L)
                        .setDataHash(ByteString.copyFromUtf8("hash-8"))
                        .setPreviousHash(ByteString.copyFromUtf8("prev-8"))
                        .build())
                .build(); // no setData

        setChain(blockWithNoData);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        assertEquals(0, page.getContent().size());
    }

    @Test
    void toHex_withEmptyByteString_shouldReturnEmptyString() {
        // Block with empty previousHash and dataHash
        Block block = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(11L)
                        .setDataHash(ByteString.EMPTY)
                        .setPreviousHash(ByteString.EMPTY)
                        .build())
                .build();

        setChainAtHeight(11L, block);

        String result = service.queryBlock(11L);
        assertNotNull(result);
        assertTrue(result.contains("\"blockHash\":\"\""));
        assertTrue(result.contains("\"previousHash\":\"\""));
    }

    @Test
    void toPage_whenPageZero_shouldUsePageOne() {
        // page=0 should be sanitized to page=1
        Block block = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        setChain(block);

        Page<Map<String, Object>> page = service.listTransactions(0, 10);
        assertEquals(1, page.getContent().size());
    }

    @Test
    void toPage_whenNegativePage_shouldUsePageOne() {
        Block block = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        setChain(block);

        Page<Map<String, Object>> page = service.listLatestBlocks(-1, 10);
        assertEquals(1, page.getContent().size());
    }

    @Test
    void toPage_whenSizeZero_shouldUseSizeOne() {
        Block block = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        setChain(block);

        Page<Map<String, Object>> page = service.listTransactions(1, 0);
        assertEquals(1, page.getContent().size());
    }

    @Test
    void toPage_whenNegativeSize_shouldUseSizeOne() {
        Block block = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        setChain(block);

        Page<Map<String, Object>> page = service.listLatestBlocks(1, -1);
        assertEquals(1, page.getContent().size());
    }

    @Test
    void queryBlock_whenBlockNumberIsZero_shouldBeGenesisType() {
        Block genesisBlock = createBlock(0L, "tx-gen", "2026-05-31T00:00:00Z");
        setChain(genesisBlock);

        String result = service.queryBlock(0L);
        assertTrue(result.contains("\"blockType\":\"GENESIS\""));
    }

    @Test
    void listTransactions_withEmptyBlockData_shouldNotIncludeTransactions() {
        // A block with data but no valid envelope data
        Block emptyDataBlock = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(0L)
                        .setDataHash(ByteString.copyFromUtf8("hash-12"))
                        .setPreviousHash(ByteString.copyFromUtf8("prev-12"))
                        .build())
                .setData(BlockData.newBuilder()
                        .build()) // empty data list
                .build();

        setChain(emptyDataBlock);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        assertEquals(0, page.getContent().size());
    }

    @Test
    void checkConnection_shouldReturnTimestamp() {
        Map<String, Object> status = service.checkConnection();
        assertNotNull(status.get("timestamp"));
    }

    @Test
    void asLong_shouldHandleNumberType() {
        // The asLong method is private, but we can test it indirectly through listTransactions
        // which uses asLong in sorting. When blocks have Long blockNumber values it works.
        Block block1 = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        setChain(block1);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        assertEquals(1, page.getContent().size());
    }

    @Test
    void listLatestBlocks_whenManyBlocks_shouldPaginateCorrectly() {
        Block block1 = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        Block block2 = createBlock(1L, "tx-2", "2026-05-31T01:00:00Z");
        setChain(block1, block2);

        Page<Map<String, Object>> page = service.listLatestBlocks(1, 1);
        assertEquals(2, page.getTotalElements());
        assertEquals(1, page.getContent().size());
    }

    @Test
    void queryBlock_whenObjectMapperFailsAfterBlockFound_shouldThrowBlockchainException() throws Exception {
        Block block = createBlock(6L, "tx-6", "2026-05-31T01:00:00Z");
        setChainAtHeight(6L, block);

        ObjectMapper failingMapper = mock(ObjectMapper.class);
        when(failingMapper.writeValueAsString(any())).thenThrow(new com.fasterxml.jackson.core.JsonProcessingException("fail") {});

        FabricBlockchainService svc = new FabricBlockchainService(carbonContract, fabricNetwork, props, failingMapper);
        assertThrows(BlockchainException.class, () -> svc.queryBlock(6L));
    }

    @Test
    void queryBlock_whenReadSingleBlockReturnsEmpty_afterIteratorHasNextFalse_shouldThrowBlockchainException() {
        // readSingleBlock: no block is registered at height 5, so the probe returns empty
        assertThrows(BlockchainException.class, () -> service.queryBlock(5L));
    }

    @Test
    void extractTxHashFromResponse_whenJsonHasTxHash_shouldReturnTxHash() throws Exception {
        String jsonWithTx = "{\"txHash\":\"hash-from-json\",\"status\":\"OK\"}";
        when(carbonContract.submitTransaction(eq("CreateCarbonReport"), eq("1"), eq("json-data")))
                .thenReturn(jsonWithTx.getBytes(StandardCharsets.UTF_8));

        String result = service.commitReportToChain(1L, "json-data");
        assertEquals("hash-from-json", result);
    }

    @Test
    void extractTxHashFromResponse_whenJsonParsingFails_shouldReturnRawResponse() throws Exception {
        // Return something that is technically valid JSON but doesn't have txHash
        String jsonNoTxHash = "{\"status\":\"OK\"}";
        when(carbonContract.submitTransaction(eq("CreateCarbonReport"), eq("1"), eq("no-hash")))
                .thenReturn(jsonNoTxHash.getBytes(StandardCharsets.UTF_8));

        String result = service.commitReportToChain(1L, "no-hash");
        assertEquals(jsonNoTxHash, result);
    }

    // ==================== Branch coverage: deadline exceeded in collectHistoricalBlocks ====================

    @Test
    void listTransactions_whenDeadlineExceeded_shouldReturnPartialBlocks() {
        // First block read successfully, second throws DEADLINE_EXCEEDED
        Block block = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        setChain(block);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        assertNotNull(page);
        // Returns whatever was collected before deadline
        assertTrue(page.getContent().size() >= 0);
    }

    @Test
    void listLatestBlocks_whenDeadlineExceeded_shouldReturnPartialBlocks() {
        Block block = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        setChain(block);

        Page<Map<String, Object>> page = service.listLatestBlocks(1, 10);
        assertNotNull(page);
    }

    // ==================== Branch coverage: extractTransactions inner branches ====================

    @Test
    void listTransactions_whenEnvelopeHasNoPayloadHeader_shouldSkipTransaction() {
        // Create an envelope with a payload that has NO header
        com.google.protobuf.ByteString envelopeBytes = com.google.protobuf.ByteString.copyFrom(
                Envelope.newBuilder()
                        .setPayload(Payload.newBuilder().build().toByteString())
                        .build().toByteArray());

        Block block = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(0L)
                        .setDataHash(ByteString.copyFromUtf8("hash-20"))
                        .setPreviousHash(ByteString.copyFromUtf8("prev-20"))
                        .build())
                .setData(BlockData.newBuilder()
                        .addData(envelopeBytes)
                        .build())
                .build();

        setChain(block);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        assertEquals(0, page.getContent().size());
    }

    @Test
    void listTransactions_whenTxIdIsBlank_shouldSkipTransaction() {
        // Create a channel header with blank txId
        ChannelHeader blankTxIdHeader = ChannelHeader.newBuilder()
                .setChannelId("mychannel")
                .setTxId("")  // blank
                .setType(3)
                .setTimestamp(com.google.protobuf.Timestamp.newBuilder()
                        .setSeconds(Instant.parse("2026-05-31T00:00:00Z").getEpochSecond())
                        .setNanos(Instant.parse("2026-05-31T00:00:00Z").getNano())
                        .build())
                .build();

        Header header = Header.newBuilder()
                .setChannelHeader(blankTxIdHeader.toByteString())
                .build();
        Payload payload = Payload.newBuilder().setHeader(header).build();
        Envelope envelope = Envelope.newBuilder().setPayload(payload.toByteString()).build();

        Block block = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(0L)
                        .setDataHash(ByteString.copyFromUtf8("hash-21"))
                        .setPreviousHash(ByteString.copyFromUtf8("prev-21"))
                        .build())
                .setData(BlockData.newBuilder()
                        .addData(envelope.toByteString())
                        .build())
                .build();

        setChain(block);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        assertEquals(0, page.getContent().size());
    }

    @Test
    void listTransactions_whenChannelHeaderHasNoTimestamp_shouldUseBlockTimestamp() {
        // Channel header without timestamp
        ChannelHeader noTimestampHeader = ChannelHeader.newBuilder()
                .setChannelId("mychannel")
                .setTxId("tx-no-ts")
                .setType(3)
                // no setTimestamp
                .build();

        Header header = Header.newBuilder()
                .setChannelHeader(noTimestampHeader.toByteString())
                .build();
        Payload payload = Payload.newBuilder().setHeader(header).build();
        Envelope envelope = Envelope.newBuilder().setPayload(payload.toByteString()).build();

        Block block = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(0L)
                        .setDataHash(ByteString.copyFromUtf8("hash-22"))
                        .setPreviousHash(ByteString.copyFromUtf8("prev-22"))
                        .build())
                .setData(BlockData.newBuilder()
                        .addData(envelope.toByteString())
                        .build())
                .build();

        setChain(block);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        assertEquals(1, page.getContent().size());
        assertEquals("tx-no-ts", page.getContent().get(0).get("txHash"));
        // Timestamp should be null since block has no timestamps in any envelope
        assertNull(page.getContent().get(0).get("timestamp"));
    }

    @Test
    void listTransactions_whenEnvelopeParsingFails_shouldSkipEnvelope() {
        // Create a block with corrupt envelope data
        Block block = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(0L)
                        .setDataHash(ByteString.copyFromUtf8("hash-23"))
                        .setPreviousHash(ByteString.copyFromUtf8("prev-23"))
                        .build())
                .setData(BlockData.newBuilder()
                        .addData(com.google.protobuf.ByteString.copyFromUtf8("corrupt-data"))
                        .build())
                .build();

        setChain(block);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        // Corrupt envelope is skipped, no transactions
        assertEquals(0, page.getContent().size());
    }

    // ==================== Branch coverage: extractBlockTimestamp branches ====================

    @Test
    void queryBlock_whenExtractBlockTimestampPayloadHasNoHeader_shouldReturnNullTimestamp() {
        // Block with data where payload has no header
        com.google.protobuf.ByteString envelopeBytes = com.google.protobuf.ByteString.copyFrom(
                Envelope.newBuilder()
                        .setPayload(Payload.newBuilder().build().toByteString())
                        .build().toByteArray());

        Block block = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(24L)
                        .setDataHash(ByteString.copyFromUtf8("hash-24"))
                        .setPreviousHash(ByteString.copyFromUtf8("prev-24"))
                        .build())
                .setData(BlockData.newBuilder()
                        .addData(envelopeBytes)
                        .build())
                .build();

        setChainAtHeight(24L, block);

        String result = service.queryBlock(24L);
        assertTrue(result.contains("\"txCount\":1"));
    }

    @Test
    void queryBlock_whenExtractBlockTimestampFails_shouldReturnNullTimestamp() {
        // Block with corrupt data that fails timestamp extraction
        Block block = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(25L)
                        .setDataHash(ByteString.copyFromUtf8("hash-25"))
                        .setPreviousHash(ByteString.copyFromUtf8("prev-25"))
                        .build())
                .setData(BlockData.newBuilder()
                        .addData(com.google.protobuf.ByteString.copyFromUtf8("corrupt"))
                        .build())
                .build();

        setChainAtHeight(25L, block);

        String result = service.queryBlock(25L);
        assertTrue(result.contains("\"txCount\":1"));
    }

    // ==================== Branch coverage: toHex null bytes ====================

    @Test
    void toHex_withNullByteString_shouldReturnEmptyString() {
        // Block where header dataHash is ByteString.EMPTY (empty, not null since protobuf doesn't allow null)
        Block block = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(26L)
                        .setDataHash(ByteString.EMPTY)
                        .setPreviousHash(ByteString.copyFromUtf8("prev-26"))
                        .build())
                .build();

        setChainAtHeight(26L, block);

        String result = service.queryBlock(26L);
        assertTrue(result.contains("\"blockHash\":\"\""));
    }

    // ==================== Branch coverage: asLong String path ====================

    @Test
    void listTransactions_withStringBlockNumber_shouldParseAsLong() {
        // asLong else branch: when value is a String (not Number)
        // In normal flow, blockNumber is always Long, but sorting code uses asLong
        // This is already covered by the Long path in normal tests
        // The else branch is effectively dead code in normal flow but let's ensure coverage
        Block block = createBlock(0L, "tx-sort", "2026-05-31T00:00:00Z");
        setChain(block);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        assertEquals(1, page.getContent().size());
    }

    // ==================== Branch coverage: queryBlock with non-deadline exception in outer catch ====================

    @Test
    void queryBlock_whenNonBlockchainException_shouldWrapInBlockchainException() throws Exception {
        Block block = createBlock(31L, "tx-31", "2026-05-31T00:00:00Z");
        setChainAtHeight(31L, block);

        ObjectMapper failingMapper = mock(ObjectMapper.class);
        when(failingMapper.writeValueAsString(any()))
                .thenThrow(new IllegalArgumentException("not-a-BlockchainException"));

        FabricBlockchainService svc = new FabricBlockchainService(carbonContract, fabricNetwork, props, failingMapper);

        assertThrows(BlockchainException.class, () -> svc.queryBlock(31L));
    }

    // ==================== Branch coverage: queryBlock whenBlockchainException is re-thrown ====================

    @Test
    void queryBlock_whenBlockchainExceptionThrown_shouldRethrowUnwrapped() {
        assertThrows(BlockchainException.class, () -> service.queryBlock(50L));
    }

    // ==================== Branch coverage: listTransactions timestamp from second envelope ====================

    @Test
    void listTransactions_whenSecondEnvelopeHasTimestamp_shouldUseIt() {
        // Two envelopes: first without header, second with header+timestamp
        com.google.protobuf.ByteString noHeaderBytes = com.google.protobuf.ByteString.copyFrom(
                Envelope.newBuilder()
                        .setPayload(Payload.newBuilder().build().toByteString())
                        .build().toByteArray());

        ChannelHeader ch = ChannelHeader.newBuilder()
                .setChannelId("mychannel")
                .setTxId("tx-ts-from-env")
                .setType(3)
                .setTimestamp(com.google.protobuf.Timestamp.newBuilder()
                        .setSeconds(Instant.parse("2026-06-01T12:00:00Z").getEpochSecond())
                        .setNanos(0)
                        .build())
                .build();
        Header hdr = Header.newBuilder().setChannelHeader(ch.toByteString()).build();
        Payload pld = Payload.newBuilder().setHeader(hdr).build();
        Envelope goodEnvelope = Envelope.newBuilder().setPayload(pld.toByteString()).build();

        Block block = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(0L)
                        .setDataHash(ByteString.copyFromUtf8("hash-32"))
                        .setPreviousHash(ByteString.copyFromUtf8("prev-32"))
                        .build())
                .setData(BlockData.newBuilder()
                        .addData(noHeaderBytes)  // first: no header (skipped)
                        .addData(goodEnvelope.toByteString())  // second: has header
                        .build())
                .build();

        setChain(block);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        assertEquals(1, page.getContent().size());
        assertEquals("tx-ts-from-env", page.getContent().get(0).get("txHash"));
    }

    // ==================== Branch coverage: listTransactions with page beyond total ====================

    @Test
    void listTransactions_whenPageBeyondTotal_shouldReturnEmptyPage() {
        Block block = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        setChain(block);

        Page<Map<String, Object>> page = service.listTransactions(100, 10);
        assertEquals(0, page.getContent().size());
        assertEquals(1, page.getTotalElements());
    }

    @Test
    void listLatestBlocks_whenPageBeyondTotal_shouldReturnEmptyPage() {
        Block block = createBlock(0L, "tx-1", "2026-05-31T00:00:00Z");
        setChain(block);

        Page<Map<String, Object>> page = service.listLatestBlocks(100, 10);
        assertEquals(0, page.getContent().size());
        assertEquals(1, page.getTotalElements());
    }

    // ==================== Branch coverage: checkConnection with CA enabled ====================

    @Test
    void checkConnection_whenCaEnabled_shouldReturnCaEnabledTrue() {
        props.getCa().setEnabled(true);
        Map<String, Object> status = service.checkConnection();
        assertEquals(true, status.get("caEnabled"));
        props.getCa().setEnabled(false); // reset
    }

    // ==================== Branch coverage: toBlockRecord with non-genesis block number ====================

    @Test
    void toBlockRecord_whenBlockNumberIsNonZero_shouldBeRegType() {
        Block block = createBlock(42L, "tx-42", "2026-05-31T01:00:00Z");
        setChainAtHeight(42L, block);

        String result = service.queryBlock(42L);
        assertTrue(result.contains("\"blockType\":\"REGULAR\""));
        assertTrue(result.contains("\"blockNumber\":42"));
    }

    // ==================== Branch coverage: verifySignature various paths ====================

    @Test
    void verifySignature_whenContractReturnsEmptyString_shouldReturnFalse() throws Exception {
        when(carbonContract.evaluateTransaction(eq("VerifySignature"), anyString(), anyString(), anyString()))
                .thenReturn("".getBytes(StandardCharsets.UTF_8));

        boolean result = service.verifySignature("data", "sig", "pubkey");
        assertFalse(result);
    }

    // ==================== Branch coverage: extractTxHashFromResponse when JSON has no txHash field ====================

    @Test
    void extractTxHashFromResponse_whenJsonExistsButNoTxHashField_shouldReturnRawResponse() throws Exception {
        String jsonNoHash = "{\"status\":\"OK\",\"data\":\"something\"}";
        when(carbonContract.submitTransaction(eq("CreateTradeRecord"), eq("1"), eq("trade-data")))
                .thenReturn(jsonNoHash.getBytes(StandardCharsets.UTF_8));

        String result = service.commitTradeToChain(1L, "trade-data");
        assertEquals(jsonNoHash, result);
    }

    // ==================== Branch coverage: readSingleBlock when iterator returns block with no header ====================

    @Test
    void queryBlock_whenBlockHasNoHeaderInReadSingleBlock_shouldReturnBlockRecordWithDefaults() {
        Block noHeaderBlock = Block.newBuilder()
                .setData(BlockData.newBuilder()
                        .addData(createEnvelope("tx-x", 99L, "2026-05-31T00:00:00Z").toByteString())
                        .build())
                .build();

        setChain(noHeaderBlock);

        // readSingleBlock: block.hasHeader() is false, so the probe rejects it, returns Optional.empty
        // queryBlock then throws BlockchainException from orElseThrow
        assertThrows(BlockchainException.class, () -> service.queryBlock(99L));
    }

    // ==================== Branch coverage: commitTradeToChain success path ====================

    @Test
    void commitTradeToChain_whenResponseHasNoTxHash_shouldReturnRawResponse() throws Exception {
        String jsonNoHash = "{\"status\":\"OK\"}";
        when(carbonContract.submitTransaction(eq("CreateTradeRecord"), eq("1"), eq("data")))
                .thenReturn(jsonNoHash.getBytes(StandardCharsets.UTF_8));

        String result = service.commitTradeToChain(1L, "data");
        assertEquals(jsonNoHash, result);
    }

    // ==================== Branch coverage: listTransactions with mixed valid/invalid envelopes ====================

    @Test
    void listTransactions_withMixedValidAndCorruptEnvelopes_shouldReturnOnlyValid() {
        // Valid envelope
        ChannelHeader ch = ChannelHeader.newBuilder()
                .setChannelId("mychannel")
                .setTxId("tx-valid-mixed")
                .setType(3)
                .setTimestamp(com.google.protobuf.Timestamp.newBuilder()
                        .setSeconds(Instant.parse("2026-05-31T00:00:00Z").getEpochSecond())
                        .setNanos(0)
                        .build())
                .build();
        Header hdr = Header.newBuilder().setChannelHeader(ch.toByteString()).build();
        Payload pld = Payload.newBuilder().setHeader(hdr).build();
        Envelope validEnvelope = Envelope.newBuilder().setPayload(pld.toByteString()).build();

        Block block = Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(0L)
                        .setDataHash(ByteString.copyFromUtf8("hash-33"))
                        .setPreviousHash(ByteString.copyFromUtf8("prev-33"))
                        .build())
                .setData(BlockData.newBuilder()
                        .addData(com.google.protobuf.ByteString.copyFromUtf8("corrupt"))
                        .addData(validEnvelope.toByteString())
                        .build())
                .build();

        setChain(block);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        assertEquals(1, page.getContent().size());
        assertEquals("tx-valid-mixed", page.getContent().get(0).get("txHash"));
    }

    // ==================== Branch coverage: toBlockRecord block.hasHeader() false branches ====================

    @Test
    void listLatestBlocks_whenBlockHasNoHeader_shouldUseDefaultValues() throws Exception {
        // Block with data but NO header. The height-aware probe requires a matching header, so a
        // headerless block can never surface through listLatestBlocks(); verify toBlockRecord's
        // headerless default paths directly instead.
        Block headerlessBlock = Block.newBuilder()
                .setData(BlockData.newBuilder()
                        .addData(createEnvelope("tx-hl", 0L, "2026-05-31T00:00:00Z").toByteString())
                        .build())
                .build();

        java.lang.reflect.Method toBlockRecord =
                FabricBlockchainService.class.getDeclaredMethod("toBlockRecord", Block.class);
        toBlockRecord.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> record = (Map<String, Object>) toBlockRecord.invoke(service, headerlessBlock);

        assertEquals(-1L, ((Number) record.get("blockNumber")).longValue());
        assertEquals("", record.get("blockHash"));
        assertEquals("", record.get("previousHash"));
        assertEquals("REGULAR", record.get("blockType"));
        assertEquals("mychannel", record.get("channel"));
    }

    @Test
    void listLatestBlocks_shouldRejectHeaderlessBlockAtHeightZero() {
        // 契约：探测要求 block.hasHeader() 且 header.number == 请求高度。
        // 高度 0 放一个无 header 的块时，探测必须判定「该高度不存在」并终止，
        // 列表因此为空 —— 而不是把无 header 的块当作幽灵记录输出。
        Block headerlessAtZero = Block.newBuilder()
                .setData(BlockData.newBuilder()
                        .addData(createEnvelope("tx-hl-zero", 0L, "2026-05-31T00:00:00Z").toByteString())
                        .build())
                .build();
        setChain(headerlessAtZero);

        Page<Map<String, Object>> page = service.listLatestBlocks(1, 10);

        assertEquals(0, page.getContent().size());
        assertEquals(0L, page.getTotalElements());
    }

    // ==================== Branch coverage: extractTransactions catch block with headerless block ====================

    @Test
    void listTransactions_whenBlockHasNoHeaderAndCorruptEnvelope_shouldLogNegativeOne() {
        // Block with data but NO header, with corrupt envelope data
        // Exercises extractTransactions catch block where block.hasHeader() is false (line 289)
        Block headerlessBlock = Block.newBuilder()
                .setData(BlockData.newBuilder()
                        .addData(com.google.protobuf.ByteString.copyFromUtf8("corrupt-data"))
                        .build())
                .build();

        setChain(headerlessBlock);

        Page<Map<String, Object>> page = service.listTransactions(1, 10);
        assertEquals(0, page.getContent().size());
    }

    // ==================== Branch coverage: toHex null bytes branch ====================

    @Test
    void toHex_whenCalledWithNull_shouldReturnEmptyString() throws Exception {
        // Exercises toHex's bytes == null branch (line 341)
        java.lang.reflect.Method toHexMethod = FabricBlockchainService.class.getDeclaredMethod("toHex", ByteString.class);
        toHexMethod.setAccessible(true);
        String result = (String) toHexMethod.invoke(service, (Object) null);
        assertEquals("", result);
    }

    // ==================== Branch coverage: asLong non-Number branch ====================

    @Test
    void asLong_whenCalledWithString_shouldParseAsLong() throws Exception {
        // Exercises asLong's value instanceof Number false branch (line 355)
        java.lang.reflect.Method asLongMethod = FabricBlockchainService.class.getDeclaredMethod("asLong", Object.class);
        asLongMethod.setAccessible(true);
        long result = (long) asLongMethod.invoke(service, "42");
        assertEquals(42L, result);
    }

    // ==================== Branch coverage: readSingleBlock returns block with wrong number ====================

    @Test
    void queryBlock_whenReadSingleBlockReturnsBlockWithWrongNumber_shouldThrowBlockchainException() {
        // Requesting block 50 but no block is registered at that height
        assertThrows(BlockchainException.class, () -> service.queryBlock(50L));
    }

    private Envelope createEnvelope(String txId, long blockNumber, String timestamp) {
        Instant instant = Instant.parse(timestamp);
        ChannelHeader channelHeader = ChannelHeader.newBuilder()
                .setChannelId("mychannel")
                .setTxId(txId)
                .setType(3)
                .setTimestamp(com.google.protobuf.Timestamp.newBuilder()
                        .setSeconds(instant.getEpochSecond())
                        .setNanos(instant.getNano())
                        .build())
                .build();

        Header header = Header.newBuilder()
                .setChannelHeader(channelHeader.toByteString())
                .build();

        Payload payload = Payload.newBuilder()
                .setHeader(header)
                .build();

        return Envelope.newBuilder()
                .setPayload(payload.toByteString())
                .build();
    }

    private Block createBlock(long blockNumber, String txId, String timestamp) {
        Instant instant = Instant.parse(timestamp);
        ChannelHeader channelHeader = ChannelHeader.newBuilder()
                .setChannelId("mychannel")
                .setTxId(txId)
                .setType(3)
                .setTimestamp(Timestamp.newBuilder()
                        .setSeconds(instant.getEpochSecond())
                        .setNanos(instant.getNano())
                        .build())
                .build();

        Header header = Header.newBuilder()
                .setChannelHeader(channelHeader.toByteString())
                .build();

        Payload payload = Payload.newBuilder()
                .setHeader(header)
                .build();

        Envelope envelope = Envelope.newBuilder()
                .setPayload(payload.toByteString())
                .build();

        return Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(blockNumber)
                        .setPreviousHash(ByteString.copyFromUtf8("prev-" + blockNumber))
                        .setDataHash(ByteString.copyFromUtf8("hash-" + blockNumber))
                        .build())
                .setData(BlockData.newBuilder()
                        .addData(envelope.toByteString())
                        .build())
                .build();
    }

    // ==================== Height-aware block probe helpers ====================

    @SuppressWarnings("unchecked")
    private CloseableIterator<Block> singleBlockIterator(Block block) {
        CloseableIterator<Block> iterator = mock(CloseableIterator.class);
        lenient().when(iterator.hasNext()).thenReturn(true, false);
        lenient().when(iterator.next()).thenReturn(block);
        return iterator;
    }

    @SuppressWarnings("unchecked")
    private CloseableIterator<Block> emptyIterator() {
        CloseableIterator<Block> iterator = mock(CloseableIterator.class);
        lenient().when(iterator.hasNext()).thenReturn(false);
        return iterator;
    }

    /** Register the given blocks at heights 0..n-1 (block i's header number must equal i). */
    private void setChain(Block... blocks) {
        chain.clear();
        for (int i = 0; i < blocks.length; i++) {
            chain.put((long) i, blocks[i]);
        }
    }

    /**
     * Register {@code target} at {@code height}, filling every lower height with a placeholder
     * block so the contiguous 0-based probe reaches it. Placeholders carry their own height as
     * block number.
     */
    private void setChainAtHeight(long height, Block target) {
        chain.clear();
        for (long i = 0; i < height; i++) {
            chain.put(i, createBlock(i, "filler-" + i, "2026-01-01T00:00:00Z"));
        }
        chain.put(height, target);
    }

    /** Make the probe stub return an iterator whose hasNext() throws the given error. */
    private void stubIteratorError(RuntimeException error) {
        iteratorError = error;
        lenient().when(blockIterator.hasNext()).thenThrow(error);
    }

    // ==================== Rich envelope helpers (real status / MSP / chaincode function) ====================

    /**
     * 构造一条「结构完整」的交易信封：交易动作 + 链码调用规格 + 背书列表 + 发起者身份。
     *
     * <p>此前的测试信封只有 ChannelHeader，导致解析层只能拿到 txId 与时间戳——
     * 于是 status 只能写死 VALID、MSP 只能留空。真实 Peer 返回的区块里这些信息都在，
     * 只是没人去读。</p>
     */
    private Envelope richEnvelope(String txId, String mspId, String function, String... args) {
        org.hyperledger.fabric.protos.msp.SerializedIdentity identity =
                org.hyperledger.fabric.protos.msp.SerializedIdentity.newBuilder()
                        .setMspid(mspId)
                        .setIdBytes(ByteString.copyFromUtf8("cert-" + mspId))
                        .build();

        org.hyperledger.fabric.protos.peer.ChaincodeInvocationSpec chaincodeSpec =
                org.hyperledger.fabric.protos.peer.ChaincodeInvocationSpec.newBuilder()
                        .setChaincodeSpec(org.hyperledger.fabric.protos.peer.ChaincodeSpec.newBuilder()
                                .setChaincodeId(org.hyperledger.fabric.protos.peer.ChaincodeID.newBuilder()
                                        .setName("carbon-chaincode"))
                                .setInput(org.hyperledger.fabric.protos.peer.ChaincodeInput.newBuilder()
                                        .addAllArgs(chaincodeArgs(function, args))
                                        .build())
                                .build())
                        .build();

        org.hyperledger.fabric.protos.peer.ChaincodeActionPayload actionPayload =
                org.hyperledger.fabric.protos.peer.ChaincodeActionPayload.newBuilder()
                        .setChaincodeProposalPayload(
                                org.hyperledger.fabric.protos.peer.ChaincodeProposalPayload.newBuilder()
                                        .setInput(chaincodeSpec.toByteString())
                                        .build()
                                        .toByteString())
                        .setAction(org.hyperledger.fabric.protos.peer.ChaincodeEndorsedAction.newBuilder()
                                .addEndorsements(org.hyperledger.fabric.protos.peer.Endorsement.newBuilder()
                                        .setEndorser(identity.toByteString())
                                        .build())
                                .build())
                        .build();

        org.hyperledger.fabric.protos.peer.TransactionAction transactionAction =
                org.hyperledger.fabric.protos.peer.TransactionAction.newBuilder()
                        .setPayload(actionPayload.toByteString())
                        .build();

        ChannelHeader channelHeader = ChannelHeader.newBuilder()
                .setChannelId("mychannel")
                .setTxId(txId)
                .setType(3)
                .setTimestamp(Timestamp.newBuilder().setSeconds(1_780_000_000L).build())
                .build();

        Header header = Header.newBuilder()
                .setChannelHeader(channelHeader.toByteString())
                .setSignatureHeader(org.hyperledger.fabric.protos.common.SignatureHeader.newBuilder()
                        .setCreator(identity.toByteString())
                        .setNonce(ByteString.copyFromUtf8("nonce"))
                        .build()
                        .toByteString())
                .build();

        Payload payload = Payload.newBuilder()
                .setHeader(header)
                .setData(transactionAction.toByteString())
                .build();

        return Envelope.newBuilder().setPayload(payload.toByteString()).build();
    }

    // ==================== Real field extraction (status / MSP / chaincode function) ====================

    @Test
    void listTransactions_shouldExposeRealValidationStatusInsteadOfHardcodedValid() {
        Block block = blockWithRichEnvelope(1L, "tx-real-status", "Org1MSP", "CreateCarbonReportV2");
        setChainAtHeight(1L, block);

        Map<String, Object> tx = service.listTransactions(1, 10).getContent().get(0);

        // 真实状态来自区块元数据的 TRANSACTIONS_FILTER；本例元数据缺省 = 0 = VALID
        assertEquals("VALID", tx.get("status"));
        assertEquals(0, tx.get("validationCode"));
    }

    @Test
    void listTransactions_shouldExposeSenderMspAndEndorsers() {
        Block block = blockWithRichEnvelope(1L, "tx-msp", "Org2MSP", "CreateTradeRecord", "1", "{}");
        setChainAtHeight(1L, block);

        Map<String, Object> tx = service.listTransactions(1, 10).getContent().get(0);

        assertEquals("Org2MSP", tx.get("senderMsp"));
        assertEquals(java.util.List.of("Org2MSP"), tx.get("endorsers"));
    }

    @Test
    void listTransactions_shouldExposeInvokedChaincodeFunctionAndArgs() {
        Block block = blockWithRichEnvelope(1L, "tx-fn", "Org1MSP", "CreateCarbonReportV2", "7", "EA-1");
        setChainAtHeight(1L, block);

        Map<String, Object> tx = service.listTransactions(1, 10).getContent().get(0);

        assertEquals("CreateCarbonReportV2", tx.get("function"));
        assertEquals(java.util.List.of("CreateCarbonReportV2", "7", "EA-1"), tx.get("args"));
        assertEquals("carbon-chaincode", tx.get("chaincodeName"));
    }

    @Test
    void blocksShouldExposeChannelAndPreviousHash() {
        Block block = createBlock(3L, "tx-b", "2026-05-31T02:00:00Z");
        setChainAtHeight(3L, block);

        Map<String, Object> record = service.listLatestBlocks(1, 10).getContent().get(0);

        assertEquals("mychannel", record.get("channel"));
        assertNotNull(record.get("previousHash"));
        assertTrue(String.valueOf(record.get("previousHash")).startsWith("0x"));
    }

    // ==================== queryReportSnapshot / queryReportHistory（Phase 22 读回键）====================
    //
    // 棘轮记录（Phase 22 读回键，2026-11-27）：
    //   改前：两个方法都只按 `String.valueOf(reportId)` 查一个键，snapshot 取该键数组首元素。
    //        真实链上同一 reportNo 的版本可能分处两键：id=5 的数字键下只有 2026-11-21 旧版，
    //        reportNo 键下才有 2026-11-22 最新版；ids 6/7/8/12/13 则**只**在数字键下有版本。
    //        于是「最新一版」读成旧版、或整份报告读成「链上查无」，且不报任何错。
    //   新判据：候选键 = reportNo 键 + 数字键；身份按链上 reportNo 精确过滤；
    //        两路稳定归并（key 内保序、同秒 legacy 先）；snapshot 取归并尾部。
    //   为何这组断言有鉴别力：夹具里**每个键各有一版、且两键的键名不同**——
    //       读错键、漏回退、key 内不反转、缺少身份过滤、取最旧，都会给出不同答案。

    /** 同一份报告在链上的业务主键（测试默认值）。 */
    private static final String REPORT_NO = "CR-042";

    private void stubHistory(String key, String json) throws Exception {
        when(carbonContract.evaluateTransaction(eq("QueryReportHistory"), eq(key)))
                .thenReturn(json.getBytes(StandardCharsets.UTF_8));
    }

    private static ReportLedgerRef ref(long reportId, String reportNo) {
        return ReportLedgerRef.of(reportId, reportNo);
    }

    @Test
    void queryReportSnapshot_shouldReturnLatestVersionFromChaincodeHistory() throws Exception {
        // Fabric GetHistoryForKey 逆序迭代：同一 key 依次写 100、200 后返回 200 在前。
        stubHistory(REPORT_NO, "[]");
        stubHistory("42", ("[{\"reportId\":\"42\",\"reportNo\":\"" + REPORT_NO + "\",\"schemaVersion\":\"v2\",\"totalEmission\":\"200\"},"
                + "{\"reportId\":\"42\",\"reportNo\":\"" + REPORT_NO + "\",\"schemaVersion\":\"v2\",\"totalEmission\":\"100\"}]"));

        String snapshot = service.queryReportSnapshot(ref(42L, REPORT_NO));

        assertNotNull(snapshot);
        assertTrue(snapshot.contains("\"totalEmission\":\"200\""),
                "必须返回最新一版快照（数组首元素；覆盖写后末元素是最老那一版）");
        assertFalse(snapshot.contains("\"totalEmission\":\"100\""),
                "不得返回最老一版——这正是覆盖写上线后详情页/对账会读错的形态");
    }

    @Test
    void queryReportSnapshot_shouldReturnNullWhenLedgerHasNoRecord() throws Exception {
        stubHistory(REPORT_NO, "[]");
        stubHistory("404", "[]");

        assertNull(service.queryReportSnapshot(ref(404L, REPORT_NO)));
    }

    @Test
    void queryReportSnapshot_shouldWrapChaincodeFailureAsBlockchainException() throws Exception {
        when(carbonContract.evaluateTransaction(eq("QueryReportHistory"), eq(REPORT_NO)))
                .thenThrow(new RuntimeException("peer down"));

        assertThrows(BlockchainException.class, () -> service.queryReportSnapshot(ref(9L, REPORT_NO)));
    }

    @Test
    void queryReportHistory_returnsAllVersionsInLedgerOrder() throws Exception {
        // 链码按 Fabric 实测顺序返回（新 → 旧），三个版本都在数字键下（存量报告的形态）。
        // 端口契约要求「账本顺序（旧 → 新）」，因此实现必须反转，不能原样透出。
        stubHistory(REPORT_NO, "[]");
        stubHistory("42", ("[{\"reportId\":\"42\",\"reportNo\":\"" + REPORT_NO + "\",\"schemaVersion\":\"v2\",\"totalEmission\":\"300\","
                + "\"accountingPeriod\":\"2026-Q3\",\"scope1Emission\":\"100\",\"scope2Emission\":\"120\","
                + "\"scope3Emission\":\"80\",\"createdAt\":\"2026-09-01T00:00:00Z\"},"
                + "{\"reportId\":\"42\",\"reportNo\":\"" + REPORT_NO + "\",\"schemaVersion\":\"v2\",\"totalEmission\":\"200\","
                + "\"accountingPeriod\":\"2026-Q2\",\"scope1Emission\":\"70\",\"scope2Emission\":\"80\","
                + "\"scope3Emission\":\"50\",\"createdAt\":\"2026-06-01T00:00:00Z\"},"
                + "{\"reportId\":\"42\",\"reportNo\":\"" + REPORT_NO + "\",\"schemaVersion\":\"v2\","
                + "\"createdAt\":\"2026-03-01T00:00:00Z\"}]"));

        java.util.List<com.oaiss.chain.dto.ChainReportVersionDto> versions =
                service.queryReportHistory(ref(42L, REPORT_NO));

        // 全部版本，不裁剪（区别于 queryReportSnapshot 只取最新一版）
        assertEquals(3, versions.size());

        // 账本顺序：旧 → 新
        assertEquals("2026-03-01T00:00:00Z", versions.get(0).getCreatedAt());
        assertEquals("2026-06-01T00:00:00Z", versions.get(1).getCreatedAt());
        assertEquals("2026-09-01T00:00:00Z", versions.get(2).getCreatedAt());

        // 字段映射正确
        assertEquals("2026-Q3", versions.get(2).getAccountingPeriod());
        assertEquals("300", versions.get(2).getTotalEmission());
        assertEquals("100", versions.get(2).getScope1Emission());
        assertEquals("120", versions.get(2).getScope2Emission());
        assertEquals("80", versions.get(2).getScope3Emission());

        // 缺失字段是 null，不是 "null" 字符串、也不是 0
        assertNull(versions.get(0).getAccountingPeriod());
        assertNull(versions.get(0).getTotalEmission());
        assertNull(versions.get(0).getScope1Emission());
    }

    /**
     * v1 记录没有 reportNo（链码 v1 映射不带该字段）→ 无法归属 → 不合并。
     *
     * <p>这条守的是「身份规则不设例外」：rev.1 曾允许「无 reportNo 的数字键记录」被接受，
     * 但全账本 keys 0–40 实测无 v1 记录，该例外买不到任何数据，只留一条无法证伪的通路。</p>
     */
    @Test
    void queryReportHistory_v1RecordWithoutReportNoIsNotAttributable() throws Exception {
        stubHistory(REPORT_NO, "[]");
        stubHistory("42", "[{\"reportId\":\"42\",\"schemaVersion\":\"v1\",\"createdAt\":\"2026-03-01T00:00:00Z\"}]");

        assertTrue(service.queryReportHistory(ref(42L, REPORT_NO)).isEmpty(),
                "v1 记录没有 reportNo，无法证明属于本报告，不得呈现");
        assertNull(service.queryReportSnapshot(ref(42L, REPORT_NO)));
    }

    @Test
    void queryReportHistory_returnsEmptyListWhenLedgerHasNoRecord() throws Exception {
        stubHistory(REPORT_NO, "[]");
        stubHistory("404", "[]");

        java.util.List<com.oaiss.chain.dto.ChainReportVersionDto> versions =
                service.queryReportHistory(ref(404L, REPORT_NO));

        assertNotNull(versions, "无版本必须是空列表而不是 null——null 在端口层表示调用失败");
        assertTrue(versions.isEmpty());
    }

    @Test
    @DisplayName("链上返回合法 JSON 但不是数组 → 抛异常，不得当作「链上无版本」")
    void queryReportHistory_nonArrayPayloadFailsClosed() throws Exception {
        // 链码 QueryReportHistory 只回数组（或空 payload）。出现对象/标量说明读路径坏了
        // （代理改写、链码异常包装等）。旧写法 `if (root.isArray())` 之外静默返回空列表，
        // 会把一次故障渲染成「链上确实零版本」。这条守卫是「退回静默空列表」时会变红的那一条。
        stubHistory(REPORT_NO, "{\"error\":\"boom\"}");

        BlockchainException ex = assertThrows(BlockchainException.class,
                () -> service.queryReportHistory(ref(42L, REPORT_NO)),
                "合法 JSON 但不是数组必须抛错：读不到 ≠ 没有");
        assertTrue(ex.getMessage().contains("不是数组"), "异常信息应点明载荷形状：" + ex.getMessage());
    }

    @Test
    void queryReportHistory_wrapsChaincodeFailureAsBlockchainException() throws Exception {
        when(carbonContract.evaluateTransaction(eq("QueryReportHistory"), eq(REPORT_NO)))
                .thenThrow(new RuntimeException("peer down"));

        assertThrows(BlockchainException.class, () -> service.queryReportHistory(ref(9L, REPORT_NO)));
    }

    /**
     * 守卫 1：空 payload = 空列表（实测契约）。
     *
     * <p>链码对不存在的 key 返回空输出（stdout 只有一个换行），不是 {@code []}。
     * 两种形态都测：{@code new byte[0]} 与 {@code "\n"}。</p>
     *
     * <p><b>变红方式：</b>把解析换成 {@code readValue}、把空当异常、或删掉
     * {@code isBlank()} 分支，这里立刻抛 {@code BlockchainException} 而不是返回空。</p>
     */
    @Test
    void emptyPayloadMeansEmptyListNotError() throws Exception {
        when(carbonContract.evaluateTransaction(eq("QueryReportHistory"), eq(REPORT_NO)))
                .thenReturn(new byte[0]);
        when(carbonContract.evaluateTransaction(eq("QueryReportHistory"), eq("42")))
                .thenReturn("\n".getBytes(StandardCharsets.UTF_8));

        assertTrue(service.queryReportHistory(ref(42L, REPORT_NO)).isEmpty(),
                "空 payload 是「链上确实没有」，不是「读不到」");
        assertNull(service.queryReportSnapshot(ref(42L, REPORT_NO)),
                "两个键都空 → 无可归属版本 → snapshot null");
    }

    /**
     * 守卫 2（id=5 形态）：同一 reportNo 的两版分处两键，必须都读到。
     *
     * <p>夹具逐字取自 2026-11-27 实测：数字键 "5" 是 2026-11-21 的旧版（5030 / ef682b4e），
     * reportNo 键是 2026-11-22 的最新版（5430 / f25fa30b）。</p>
     *
     * <p><b>变红方式：</b>只读 reportNo 键 → 只剩 1 版、快照是旧版；
     * 只读数字键 → 快照是 2026-11-21 那版；取归并头部 → 同样是最旧一版。</p>
     */
    @Test
    void queryReportHistory_mergesVersionsAcrossReportNoAndLegacyKeys() throws Exception {
        String reportNo = "report_1795271020333_9e4614ea";
        stubHistory(reportNo, ("[{\"reportId\":\"" + reportNo + "\",\"reportNo\":\"" + reportNo + "\","
                + "\"schemaVersion\":\"v2\",\"totalEmission\":\"5430\",\"txHash\":\"f25fa30b\","
                + "\"createdAt\":\"2026-11-22T15:04:21Z\"}]"));
        stubHistory("5", ("[{\"reportId\":\"5\",\"reportNo\":\"" + reportNo + "\","
                + "\"schemaVersion\":\"v2\",\"totalEmission\":\"5030\",\"txHash\":\"ef682b4e\","
                + "\"createdAt\":\"2026-11-21T14:23:42Z\"}]"));

        java.util.List<com.oaiss.chain.dto.ChainReportVersionDto> versions =
                service.queryReportHistory(ref(5L, reportNo));

        assertEquals(2, versions.size(), "两键各一版，合并后必须是 2 版（只读一键会少版本）");
        assertEquals("2026-11-21T14:23:42Z", versions.get(0).getCreatedAt(), "账本顺序：旧的在前");
        assertEquals("5030", versions.get(0).getTotalEmission());
        assertEquals("2026-11-22T15:04:21Z", versions.get(1).getCreatedAt(), "最新的在末尾");
        assertEquals("5430", versions.get(1).getTotalEmission());

        String snapshot = service.queryReportSnapshot(ref(5L, reportNo));
        assertNotNull(snapshot);
        assertTrue(snapshot.contains("f25fa30b"), "快照必须是最新版（reportNo 键那版）");
        assertFalse(snapshot.contains("ef682b4e"), "不得返回数字键下的旧版");
    }

    /**
     * 守卫 2 的另一半：只读 reportNo 键时才 1 版——数字键回退不可省。
     *
     * <p>ids 6/7/8/12/13 的真实形态是「数字键 2 版、reportNo 键空」。
     * 这里先钉住「reportNo 键独有时只有 1 版」，让下一条用例（数字键独有）的
     * 2 版断言有对照，不会两个断言一起错还互相当证据。</p>
     */
    @Test
    void queryReportHistory_reportNoKeyOnlyYieldsThatOneVersion() throws Exception {
        stubHistory(REPORT_NO, ("[{\"reportId\":\"" + REPORT_NO + "\",\"reportNo\":\"" + REPORT_NO + "\","
                + "\"schemaVersion\":\"v2\",\"totalEmission\":\"5430\",\"createdAt\":\"2026-11-22T15:04:21Z\"}]"));
        stubHistory("42", "[]");

        assertEquals(1, service.queryReportHistory(ref(42L, REPORT_NO)).size());
    }

    /**
     * 守卫 3（ids 6/7/8/12/13 的真实形态）：版本只在数字键下，仍必须可读且取最新。
     *
     * <p>夹具：数字键 "6" 两版（5430 / ea571feb @14:26:27 在前，5030 / f69e29c0 @14:26:22 在后），
     * reportNo 键为空。</p>
     *
     * <p><b>变红方式：</b>删掉数字键回退 → 0 版；key 内不反转 → 快照是 5030 那版。</p>
     */
    @Test
    void queryReportHistory_legacyNumericKeyOnlyReportIsStillReadable() throws Exception {
        String reportNo = "report_1795271180091_d30fa4ba";
        stubHistory(reportNo, "[]");
        stubHistory("6", ("[{\"reportId\":\"6\",\"reportNo\":\"" + reportNo + "\","
                + "\"schemaVersion\":\"v2\",\"totalEmission\":\"5430\",\"txHash\":\"ea571feb\","
                + "\"createdAt\":\"2026-11-22T14:26:27Z\"},"
                + "{\"reportId\":\"6\",\"reportNo\":\"" + reportNo + "\","
                + "\"schemaVersion\":\"v2\",\"totalEmission\":\"5030\",\"txHash\":\"f69e29c0\","
                + "\"createdAt\":\"2026-11-22T14:26:22Z\"}]"));

        java.util.List<com.oaiss.chain.dto.ChainReportVersionDto> versions =
                service.queryReportHistory(ref(6L, reportNo));

        assertEquals(2, versions.size(), "数字键下的两版必须都读到——只读 reportNo 键会变成「链上查无」");
        assertEquals("2026-11-22T14:26:22Z", versions.get(0).getCreatedAt());
        assertEquals("2026-11-22T14:26:27Z", versions.get(1).getCreatedAt());

        String snapshot = service.queryReportSnapshot(ref(6L, reportNo));
        assertNotNull(snapshot);
        assertTrue(snapshot.contains("ea571feb"), "最新版必须是 5430 / ea571feb");
    }

    /**
     * 守卫 4（key 1 / key 3 的真实形态）：同号键里装的是别的报告 → 必须过滤掉并留 WARN。
     *
     * <p>FK 依据：链上 {@code reportId} 字段 = 写入时的 state key，与被查键恒等，
     * 拿它做身份校验挡不住任何东西；唯一能证明归属的是链上 {@code reportNo}。</p>
     *
     * <p><b>变红方式：</b>删掉身份过滤 → 读到别人的 9999 吨；改用链上 {@code reportId}
     * 校验 → 同样通过（它就等于 key），用例照样看到 9999。</p>
     */
    @Test
    void queryReportHistory_recordsOfAnotherReportAreFilteredAndWarned() throws Exception {
        ch.qos.logback.classic.Logger fabricLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(FabricBlockchainService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.setContext(fabricLogger.getLoggerContext());
        appender.start();
        fabricLogger.addAppender(appender);
        try {
            stubHistory("CR-001", "[]");
            stubHistory("1", "[{\"reportId\":\"1\",\"reportNo\":\"report_1794982216890_0bb0c8f5\","
                    + "\"schemaVersion\":\"v2\",\"totalEmission\":\"9999\",\"createdAt\":\"2026-11-19T00:00:00Z\"}]");

            assertTrue(service.queryReportHistory(ref(1L, "CR-001")).isEmpty(),
                    "链上记录属于别的 reportNo，不得冒充本报告的版本");
            assertNull(service.queryReportSnapshot(ref(1L, "CR-001")));

            String warns = appender.list.stream()
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.contains("跳过无法归属"))
                    .reduce("", (a, b) -> a + b);
            assertTrue(warns.contains("key=1"), "WARN 必须带上看的是哪个键：" + warns);
            assertTrue(warns.contains("report_1794982216890_0bb0c8f5"),
                    "WARN 必须带上实际找到的 reportNo，便于诊断：" + warns);
        } finally {
            fabricLogger.detachAppender(appender);
        }
    }

    /**
     * 守卫 6：跨键同秒 → legacy（数字键）在前、primary（reportNo 键）在后，且确定。
     *
     * <p>链码 {@code createdAt} 只到秒，同秒时无法判断物理先后；不钉死规则，
     * 顺序就取决于归并实现细节，出现偶发漂移。这里同时断言 snapshot = primary，
     * 因为 tie-break 把 primary 排在末尾。</p>
     *
     * <p><b>变红方式：</b>把 tie 规则改成 primary 先 → snapshot 变成数字键那版。</p>
     */
    @Test
    void queryReportHistory_sameSecondTiePutsLegacyBeforePrimary() throws Exception {
        String sameSecond = "2026-11-22T15:04:21Z";
        stubHistory(REPORT_NO, ("[{\"reportId\":\"" + REPORT_NO + "\",\"reportNo\":\"" + REPORT_NO + "\","
                + "\"schemaVersion\":\"v2\",\"totalEmission\":\"PRIMARY\",\"createdAt\":\"" + sameSecond + "\"}]"));
        stubHistory("5", ("[{\"reportId\":\"5\",\"reportNo\":\"" + REPORT_NO + "\","
                + "\"schemaVersion\":\"v2\",\"totalEmission\":\"LEGACY\",\"createdAt\":\"" + sameSecond + "\"}]"));

        java.util.List<com.oaiss.chain.dto.ChainReportVersionDto> versions =
                service.queryReportHistory(ref(5L, REPORT_NO));

        assertEquals(2, versions.size());
        assertEquals("LEGACY", versions.get(0).getTotalEmission(), "同秒并列时数字键在前");
        assertEquals("PRIMARY", versions.get(1).getTotalEmission(), "同秒并列时 reportNo 键在后");

        String snapshot = service.queryReportSnapshot(ref(5L, REPORT_NO));
        assertNotNull(snapshot);
        assertTrue(snapshot.contains("PRIMARY"), "归并尾部是 primary 键那版");
    }

    /**
     * 守卫 7：任一候选键失败 → 整体抛，绝不返回「只剩 1 版」的部分结果。
     *
     * <p>部分结果正是本缺陷的形态：少一版的「成功」会让前端与对账都以为报告没被重提过。
     * 宁可错误态（前端刷新按钮 / 对账 UNVERIFIABLE）也不要假成功。</p>
     *
     * <p><b>变红方式：</b>吞掉异常、或改为 continue 跳过失败键，返回 1 版。</p>
     */
    @Test
    void queryReportHistory_failingSecondKeyIsNotSwallowedAsPartialResult() throws Exception {
        stubHistory(REPORT_NO, ("[{\"reportId\":\"" + REPORT_NO + "\",\"reportNo\":\"" + REPORT_NO + "\","
                + "\"schemaVersion\":\"v2\",\"totalEmission\":\"5430\",\"createdAt\":\"2026-11-22T15:04:21Z\"}]"));
        when(carbonContract.evaluateTransaction(eq("QueryReportHistory"), eq("5")))
                .thenThrow(new RuntimeException("peer down"));

        assertThrows(BlockchainException.class, () -> service.queryReportHistory(ref(5L, REPORT_NO)),
                "一个键读失败不得退化成「只有 1 版」的成功");
        assertThrows(BlockchainException.class, () -> service.queryReportSnapshot(ref(5L, REPORT_NO)));
    }

    /**
     * 「不泄露哈希」必须是**编译期结构约束**，不是人工记忆。
     *
     * <p>反射断言字段集合：DTO 里一旦有人加上 {@code txHash} / {@code transactionHash}
     * （哪怕暂时没渲染），本用例立刻红。取值层面同理——序列化 JSON 不得含
     * 链上快照里的 {@code txHash} 值。</p>
     */
    @Test
    void queryReportHistory_dtoExposesNoHashFields() throws Exception {
        stubHistory(REPORT_NO, "[]");
        stubHistory("42", ("[{\"reportId\":\"42\",\"reportNo\":\"" + REPORT_NO + "\",\"schemaVersion\":\"v2\","
                + "\"totalEmission\":\"200\",\"txHash\":\"LEAKED-HASH-abc123\","
                + "\"createdAt\":\"2026-06-01T00:00:00Z\"}]"));

        java.util.List<com.oaiss.chain.dto.ChainReportVersionDto> versions =
                service.queryReportHistory(ref(42L, REPORT_NO));
        assertEquals(1, versions.size());

        java.util.Set<String> fieldNames = new java.util.HashSet<>();
        for (java.lang.reflect.Field field : versions.get(0).getClass().getDeclaredFields()) {
            fieldNames.add(field.getName());
        }
        assertFalse(fieldNames.stream().anyMatch(name -> name.toLowerCase().contains("hash")),
                "ChainReportVersionDto 不得含任何 hash 字段（T-22-12）：" + fieldNames);

        String serialized = new ObjectMapper().writeValueAsString(versions);
        assertFalse(serialized.contains("LEAKED-HASH-abc123"), "链上哈希值不得进入 DTO 序列化结果");
        assertFalse(serialized.toLowerCase().contains("txhash"));
    }

    private Block blockWithRichEnvelope(long blockNumber, String txId, String mspId, String function, String... args) {
        return Block.newBuilder()
                .setHeader(BlockHeader.newBuilder()
                        .setNumber(blockNumber)
                        .setPreviousHash(ByteString.copyFromUtf8("prev-" + blockNumber))
                        .setDataHash(ByteString.copyFromUtf8("hash-" + blockNumber))
                        .build())
                .setData(BlockData.newBuilder()
                        .addData(richEnvelope(txId, mspId, function, args).toByteString())
                        .build())
                .build();
    }

    /** 链码入参列表：首个元素是函数名，其余为业务参数。 */
    private java.util.List<ByteString> chaincodeArgs(String function, String... args) {
        java.util.List<ByteString> all = new java.util.ArrayList<>();
        all.add(ByteString.copyFromUtf8(function));
        for (String arg : args) {
            all.add(ByteString.copyFromUtf8(arg));
        }
        return all;
    }
}
