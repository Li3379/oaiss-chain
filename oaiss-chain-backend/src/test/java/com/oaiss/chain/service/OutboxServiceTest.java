package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.OutboxMessage;
import com.oaiss.chain.entity.ReportChainRecord;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.OutboxMessageRepository;
import com.oaiss.chain.repository.ReportChainRecordRepository;
import com.oaiss.chain.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OutboxServiceTest {

    @Mock
    private OutboxMessageRepository outboxMessageRepository;

    @Mock
    private BlockchainServicePort blockchainService;

    @Mock
    private CarbonReportRepository carbonReportRepository;

    @Mock
    private TransactionRepository transactionRepository;

    /**
     * 链上双写依赖（REQ-D4-04）。
     *
     * <p><b>必须存在：</b>{@code @InjectMocks} 少一个依赖就是 null，报告分支会在
     * {@code upsertChainRecord} 处 NPE，被 {@code processMessage} 的 catch 吞掉后
     * 状态变 FAILED——表现为「上链成功」的用例静默变成失败，且错误信息指向
     * 一个与被测逻辑无关的字段。
     */
    @Mock
    private ReportChainRecordRepository reportChainRecordRepository;

    @Mock
    private ObjectProvider<OutboxService> selfProvider;

    /** 真实 mapper：快照构建要从 emissionData 原文里取过程排放三项 */
    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private OutboxService outboxService;

    private CarbonReport testReport;
    private Transaction testTransaction;
    private OutboxMessage reportMessage;
    private OutboxMessage tradeMessage;

    @BeforeEach
    void setUp() {
        lenient().when(selfProvider.getIfAvailable(any())).thenReturn(outboxService);

        testReport = CarbonReport.builder()
                .enterpriseId(1L)
                .submitterId(1L)
                .accountingPeriod("2024")
                .title("2024年度报告")
                .reportType(2)
                .reportNo("CR-2024-0001")
                .emissionData("{\"totalEmission\":100,\"desulf\":5,\"transmissionLoss\":10,\"sf6\":3}")
                .totalEmission(new java.math.BigDecimal("118"))
                .status(3)
                .build();
        testReport.setId(101L);

        testTransaction = Transaction.builder()
                .tradeNo("TX20240101001")
                .sellerId(1L)
                .buyerId(2L)
                .status(2)
                .build();
        testTransaction.setId(201L);

        reportMessage = OutboxMessage.builder()
                .messageId("msg-report-101")
                .aggregateType(OutboxService.AGGREGATE_REPORT)
                .aggregateId(101L)
                .topic("CreateCarbonReport")
                .payload("{\"totalEmission\":100}")
                .status(OutboxService.STATUS_PENDING)
                .retryCount(0)
                .build();
        reportMessage.setId(1L);

        tradeMessage = OutboxMessage.builder()
                .messageId("msg-trade-201")
                .aggregateType(OutboxService.AGGREGATE_TRADE)
                .aggregateId(201L)
                .topic("CreateTradeRecord")
                .payload("{\"tradeNo\":\"TX20240101001\"}")
                .status(OutboxService.STATUS_PENDING)
                .retryCount(0)
                .build();
        tradeMessage.setId(2L);
    }

    @Test
    @DisplayName("saveOutboxMessage-成功在本地事务中持久化PENDING消息")
    void testSaveOutboxMessageSuccess() {
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> {
            OutboxMessage msg = inv.getArgument(0);
            msg.setId(10L);
            return msg;
        });

        OutboxMessage result = outboxService.saveOutboxMessage(
                OutboxService.AGGREGATE_REPORT, 101L, "CreateCarbonReport", "{}");

        assertNotNull(result);
        assertEquals(10L, result.getId());
        assertEquals(OutboxService.STATUS_PENDING, result.getStatus());
        assertEquals(0, result.getRetryCount());
        assertNotNull(result.getMessageId());
        verify(outboxMessageRepository, times(1)).save(any(OutboxMessage.class));
    }

    @Test
    @DisplayName("processMessage-报告存证成功回写哈希并标记SENT")
    void testProcessMessageReportSuccess() {
        when(outboxMessageRepository.findById(1L)).thenReturn(Optional.of(reportMessage));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx_report_hash_101");
        when(carbonReportRepository.findById(101L)).thenReturn(Optional.of(testReport));
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean ok = outboxService.processMessage(1L);

        assertTrue(ok);
        assertEquals(OutboxService.STATUS_SENT, reportMessage.getStatus());
        assertNull(reportMessage.getErrorMessage());
        assertEquals("tx_report_hash_101", testReport.getBlockchainTxHash());
        assertEquals(5, testReport.getStatus()); // 报告分支上链后应为已上链
        assertNotNull(testReport.getOnChainAt());
        verify(carbonReportRepository, times(1)).save(testReport);
        verify(outboxMessageRepository, times(1)).save(reportMessage);
    }

    @Test
    @DisplayName("processMessage-交易存证成功回写哈希、双写ReportChainRecord(TRADE)并标记SENT")
    void testProcessMessageTradeSuccess() {
        when(outboxMessageRepository.findById(2L)).thenReturn(Optional.of(tradeMessage));
        when(blockchainService.commitTradeToChain(eq(201L), anyString())).thenReturn("tx_trade_hash_201");
        when(transactionRepository.findByIdAndDeletedFalse(201L)).thenReturn(Optional.of(testTransaction));
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean ok = outboxService.processMessage(2L);

        assertTrue(ok);
        assertEquals(OutboxService.STATUS_SENT, tradeMessage.getStatus());
        assertNull(tradeMessage.getErrorMessage());
        assertEquals("tx_trade_hash_201", testTransaction.getBlockchainTxHash());
        verify(transactionRepository, times(1)).save(testTransaction);
        verify(outboxMessageRepository, times(1)).save(tradeMessage);

        ArgumentCaptor<ReportChainRecord> recordCaptor = ArgumentCaptor.forClass(ReportChainRecord.class);
        verify(reportChainRecordRepository, times(1)).save(recordCaptor.capture());
        ReportChainRecord savedRecord = recordCaptor.getValue();
        assertEquals(ReportChainRecord.ENTITY_TYPE_TRADE, savedRecord.getEntityType());
        assertEquals(201L, savedRecord.getEntityId());
        assertEquals("tx_trade_hash_201", savedRecord.getTxHash());
        assertNull(savedRecord.getChainMark());
        assertNull(savedRecord.getChainMarkReason());
    }

    @Test
    @DisplayName("processMessage-交易已有txHash时幂等短路不重复写链，并补齐ReportChainRecord与清标")
    void testProcessMessageTradeAlreadyHasTxHashShortCircuits() {
        testTransaction.setBlockchainTxHash("tx_existing_trade_201");
        ReportChainRecord dirtyRecord = ReportChainRecord.builder()
                .entityType(ReportChainRecord.ENTITY_TYPE_TRADE)
                .entityId(201L)
                .txHash("tx_old")
                .chainMark("HISTORICAL_MOCK")
                .chainMarkReason("dirty")
                .build();
        when(outboxMessageRepository.findById(2L)).thenReturn(Optional.of(tradeMessage));
        when(transactionRepository.findByIdAndDeletedFalse(201L)).thenReturn(Optional.of(testTransaction));
        when(reportChainRecordRepository.findByEntityTypeAndEntityIdAndDeletedFalse(
                ReportChainRecord.ENTITY_TYPE_TRADE, 201L)).thenReturn(Optional.of(dirtyRecord));
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean ok = outboxService.processMessage(2L);

        assertTrue(ok);
        assertEquals(OutboxService.STATUS_SENT, tradeMessage.getStatus());
        verify(blockchainService, never()).commitTradeToChain(any(), any());
        verify(transactionRepository, never()).save(any());

        ArgumentCaptor<ReportChainRecord> recordCaptor = ArgumentCaptor.forClass(ReportChainRecord.class);
        verify(reportChainRecordRepository, times(1)).save(recordCaptor.capture());
        ReportChainRecord saved = recordCaptor.getValue();
        assertEquals("tx_existing_trade_201", saved.getTxHash());
        assertNull(saved.getChainMark());
        assertNull(saved.getChainMarkReason());
    }

    @Test
    @DisplayName("processMessage-交易提交返回null/空白（如Mock模式）时不得标SENT并进入重试")
    void testProcessMessageTradeBlankTxHashRetries() {
        when(outboxMessageRepository.findById(2L)).thenReturn(Optional.of(tradeMessage));
        when(transactionRepository.findByIdAndDeletedFalse(201L)).thenReturn(Optional.of(testTransaction));
        when(blockchainService.commitTradeToChain(eq(201L), anyString())).thenReturn(null);
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean ok = outboxService.processMessage(2L);

        assertFalse(ok);
        assertEquals(OutboxService.STATUS_FAILED, tradeMessage.getStatus());
        assertEquals(1, tradeMessage.getRetryCount());
        verify(reportChainRecordRepository, never()).save(any());
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("processMessage-交易不存在或已删除时拒绝上链并记失败")
    void testProcessMessageTradeNotFoundOrDeletedFails() {
        when(outboxMessageRepository.findById(2L)).thenReturn(Optional.of(tradeMessage));
        when(transactionRepository.findByIdAndDeletedFalse(201L)).thenReturn(Optional.empty());
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean ok = outboxService.processMessage(2L);

        assertFalse(ok);
        assertEquals(OutboxService.STATUS_FAILED, tradeMessage.getStatus());
        verify(blockchainService, never()).commitTradeToChain(any(), any());
        verify(reportChainRecordRepository, never()).save(any());
    }

    @Test
    @DisplayName("processMessage-报告重提重新上链时显式清零CERTIFY_REJECTED标记")
    void testProcessMessageReportClearsCertifyRejectedMark() {
        ReportChainRecord rejectedRecord = ReportChainRecord.builder()
                .entityType(ReportChainRecord.ENTITY_TYPE_REPORT)
                .entityId(101L)
                .txHash("tx_old")
                .chainMark("CERTIFY_REJECTED")
                .chainMarkReason("认证复核驳回，主表哈希已清理")
                .build();
        when(outboxMessageRepository.findById(1L)).thenReturn(Optional.of(reportMessage));
        when(carbonReportRepository.findById(101L)).thenReturn(Optional.of(testReport));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx_rechained_101");
        when(reportChainRecordRepository.findByEntityTypeAndEntityIdAndDeletedFalse(
                ReportChainRecord.ENTITY_TYPE_REPORT, 101L)).thenReturn(Optional.of(rejectedRecord));
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean ok = outboxService.processMessage(1L);

        assertTrue(ok);
        assertNull(rejectedRecord.getChainMark());
        assertNull(rejectedRecord.getChainMarkReason());
        assertEquals("tx_rechained_101", rejectedRecord.getTxHash());
        verify(reportChainRecordRepository, times(1)).save(rejectedRecord);
    }

    @Test
    @DisplayName("processMessage-并发重放撞 already exists 但目标已有哈希时判为 SENT，不回退成 FAILED（BUG-QA-10）")
    void testProcessMessageConcurrentReplayMarksSent() {
        // 实测 trade 6：@Async 首次投递与 @Scheduled 补偿同时处理同一条消息。
        // 先到者成功并把哈希写进 transaction，后到者撞链码 already exists。
        // 旧实现把已成功的结果覆盖成 FAILED → 重试 5 次 → DEAD，运维会去补救
        // 一笔已经成功的交易，而补救只会再撞 already exists，永不解开。
        // 注意：EndorseException 只带 "ABORTED: failed to endorse transaction"，
        // 拿不到 already exists 文本，所以判据必须是「目标是否已有哈希」。
        Transaction beforeRaceCommit = Transaction.builder()
                .tradeNo("TX20240101001")
                .sellerId(1L)
                .buyerId(2L)
                .status(2)
                .build();
        beforeRaceCommit.setId(201L);
        testTransaction.setBlockchainTxHash("tx_already_on_chain");
        when(outboxMessageRepository.findById(2L)).thenReturn(Optional.of(tradeMessage));
        when(transactionRepository.findByIdAndDeletedFalse(201L))
                .thenReturn(Optional.of(beforeRaceCommit), Optional.of(testTransaction));
        when(blockchainService.commitTradeToChain(eq(201L), anyString()))
                .thenThrow(new RuntimeException(
                        "智能合约执行错误: CreateTradeRecord - io.grpc.StatusRuntimeException: ABORTED: failed to endorse transaction"));
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean ok = outboxService.processMessage(2L);

        assertTrue(ok, "目标已有链上哈希，本消息的目的已达成，必须返回成功");
        assertEquals(OutboxService.STATUS_SENT, tradeMessage.getStatus());
        assertNull(tradeMessage.getErrorMessage());
        assertEquals(0, tradeMessage.getRetryCount(), "不得累加重试次数，否则会走到 DEAD");
    }

    @Test
    @DisplayName("processMessage-目标没有哈希时仍然是真失败，正常重试（幂等判定不能吞掉真故障）")
    void testProcessMessageRealFailureStillRetries() {
        // 对照用例：哈希为空说明这次确实没上链成功，必须走重试而不是被误判为 SENT。
        testTransaction.setBlockchainTxHash(null);
        when(outboxMessageRepository.findById(2L)).thenReturn(Optional.of(tradeMessage));
        when(blockchainService.commitTradeToChain(eq(201L), anyString()))
                .thenThrow(new RuntimeException("ABORTED: failed to endorse transaction"));
        when(transactionRepository.findByIdAndDeletedFalse(201L)).thenReturn(Optional.of(testTransaction));
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean ok = outboxService.processMessage(2L);

        assertFalse(ok);
        assertEquals(OutboxService.STATUS_FAILED, tradeMessage.getStatus());
        assertEquals(1, tradeMessage.getRetryCount());
    }

    @Test
    @DisplayName("processMessage-上链异常时触发指数退避重试并标记FAILED")
    void testProcessMessageRetryBackoff() {
        when(outboxMessageRepository.findById(1L)).thenReturn(Optional.of(reportMessage));
        when(carbonReportRepository.findById(101L)).thenReturn(Optional.of(testReport));
        when(blockchainService.commitReportSnapshot(any()))
                .thenThrow(new RuntimeException("Fabric network timeout"));
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean ok = outboxService.processMessage(1L);

        assertFalse(ok);
        assertEquals(OutboxService.STATUS_FAILED, reportMessage.getStatus());
        assertEquals(1, reportMessage.getRetryCount());
        assertNotNull(reportMessage.getNextRetryAt());
        assertTrue(reportMessage.getNextRetryAt().isAfter(LocalDateTime.now()));
        assertEquals("Fabric network timeout", reportMessage.getErrorMessage());
        verify(outboxMessageRepository, times(1)).save(reportMessage);
    }

    @Test
    @DisplayName("processMessage-达到5次重试上限转入DEAD死信队列")
    void testProcessMessageMaxRetriesToDeadLetter() {
        reportMessage.setRetryCount(4); // 下一次为第5次
        when(outboxMessageRepository.findById(1L)).thenReturn(Optional.of(reportMessage));
        when(carbonReportRepository.findById(101L)).thenReturn(Optional.of(testReport));
        when(blockchainService.commitReportSnapshot(any()))
                .thenThrow(new RuntimeException("Persistent chaincode error"));
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean ok = outboxService.processMessage(1L);

        assertFalse(ok);
        assertEquals(OutboxService.STATUS_DEAD, reportMessage.getStatus());
        assertEquals(5, reportMessage.getRetryCount());
        assertNull(reportMessage.getNextRetryAt());
        assertEquals("Persistent chaincode error", reportMessage.getErrorMessage());
        verify(outboxMessageRepository, times(1)).save(reportMessage);
    }

    @Test
    @DisplayName("scheduleRetryPendingMessages-扫描重试队列并自动处理")
    void testScheduleRetryPendingMessages() {
        when(outboxMessageRepository.findPendingOrRetryableMessages(any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(List.of(reportMessage));
        when(outboxMessageRepository.findById(1L)).thenReturn(Optional.of(reportMessage));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx_recovered_hash");
        when(carbonReportRepository.findById(101L)).thenReturn(Optional.of(testReport));
        when(outboxMessageRepository.save(any(OutboxMessage.class))).thenAnswer(inv -> inv.getArgument(0));

        outboxService.scheduleRetryPendingMessages();

        verify(outboxMessageRepository, times(1)).findPendingOrRetryableMessages(any(), any());
        assertEquals(OutboxService.STATUS_SENT, reportMessage.getStatus());
    }

    @Test
    @DisplayName("scheduleRetryPendingMessages-通过ObjectProvider自代理调用processMessage以保留@Transactional")
    void testScheduleRetryUsesSelfProviderProxy() {
        OutboxService proxy = mock(OutboxService.class);
        when(outboxMessageRepository.findPendingOrRetryableMessages(any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(List.of(reportMessage));
        when(selfProvider.getIfAvailable(any())).thenReturn(proxy);

        outboxService.scheduleRetryPendingMessages();

        verify(selfProvider, times(1)).getIfAvailable(any());
        verify(proxy, times(1)).processMessage(1L);
    }

    @Test
    @DisplayName("scheduleRetryPendingMessages-无待处理消息时安全返回")
    void testScheduleRetryPendingMessagesEmpty() {
        when(outboxMessageRepository.findPendingOrRetryableMessages(any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(Collections.emptyList());

        outboxService.scheduleRetryPendingMessages();

        verify(outboxMessageRepository, times(1)).findPendingOrRetryableMessages(any(), any());
        verify(blockchainService, never()).commitReportSnapshot(any());
    }
}
