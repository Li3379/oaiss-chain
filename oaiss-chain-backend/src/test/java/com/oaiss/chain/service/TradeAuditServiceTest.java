package com.oaiss.chain.service;

import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.entity.TradeAudit;
import com.oaiss.chain.enums.TradeStatusEnum;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.TradeAuditRepository;
import com.oaiss.chain.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * S3 接缝：成交审核状态机。
 *
 * <p>存在理由：撮合成交原本在单事务内一口气从「创建」走到「COMPLETED + 额度转移 +
 * 碳币结算 + 发事件上链」，整个过程没有任何人工裁决的空间。审核功能要求把
 * 「结算」从「成交」里拆出来：待审的成交持有冻结资产，审核通过才真正结算，
 * 驳回则原路退回。
 *
 * <p>本接缝必须守住的四条不变量：
 * <ol>
 *   <li><b>只有待审可裁决</b>：已通过/已驳回的交易再次裁决必须失败（幂等保护的镜像：
 *       不幂等，而是明确拒绝重复裁决，避免二次结算）</li>
 *   <li><b>驳回必须全额回滚</b>：额度与碳币都回到成交前状态，分毫不差</li>
 *   <li><b>驳回必须扣分并归因</b>：信誉事件要能指回这笔交易（relatedTradeId），
 *       否则「这笔交易害你扣了分」在系统里无法回答</li>
 *   <li><b>裁决必须留痕</b>：审核人、时间、意见、命中的风险理由全部落库</li>
 * </ol>
 *
 * <p>会漏掉的：与异步通知/上链事件的时序耦合——那需要集成测试，
 * 在 S4 单独覆盖。
 */
class TradeAuditServiceTest {

    private TransactionRepository transactionRepository;
    private TradeAuditRepository tradeAuditRepository;
    private EnterpriseRepository enterpriseRepository;
    private QuotaLedgerService quotaLedgerService;
    private CreditScoreService creditScoreService;
    private CarbonCoinService carbonCoinService;
    private NotificationService notificationService;
    private org.springframework.context.ApplicationEventPublisher eventPublisher;
    private com.oaiss.chain.repository.MatchingResultRepository matchingResultRepository;
    private com.oaiss.chain.repository.AuctionOrderRepository auctionOrderRepository;

    private TradeAuditService auditService;

    private Transaction trade;
    private Enterprise buyer;
    private Enterprise seller;

    @BeforeEach
    void setUp() {
        transactionRepository = mock(TransactionRepository.class);
        tradeAuditRepository = mock(TradeAuditRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);
        quotaLedgerService = mock(QuotaLedgerService.class);
        creditScoreService = mock(CreditScoreService.class);
        carbonCoinService = mock(CarbonCoinService.class);
        notificationService = mock(NotificationService.class);
        eventPublisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        matchingResultRepository = mock(com.oaiss.chain.repository.MatchingResultRepository.class);
        auctionOrderRepository = mock(com.oaiss.chain.repository.AuctionOrderRepository.class);

        auditService = new TradeAuditService(transactionRepository, tradeAuditRepository,
                enterpriseRepository, quotaLedgerService, creditScoreService,
                carbonCoinService, notificationService, eventPublisher,
                matchingResultRepository, auctionOrderRepository);

        // 拍卖买方锁定额反查：查不到撮合记录时返回 empty，走「只扣成交额」降级分支。
        // 各用例可在需要时覆写这两个 stub 来验证差价退还。
        when(matchingResultRepository.findFirstByTransactionIdAndDeletedFalse(anyLong()))
                .thenReturn(java.util.Optional.empty());

        buyer = new Enterprise();
        buyer.setId(20L);
        buyer.setUserId(2L);

        seller = new Enterprise();
        seller.setId(10L);
        seller.setUserId(1L);

        trade = new Transaction();
        trade.setId(100L);
        trade.setTradeNo("T100");
        trade.setTradeType(1);
        trade.setSellerId(1L);
        trade.setBuyerId(2L);
        trade.setQuantity(new BigDecimal("200"));
        trade.setUnitPrice(new BigDecimal("60"));
        trade.setTotalAmount(new BigDecimal("12000"));
        trade.setStatus(TradeStatusEnum.PROCESSING.getCode());
        trade.setAuditStatus(TradeAudit.AUDIT_PENDING);

        when(transactionRepository.findById(100L)).thenReturn(Optional.of(trade));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(i -> i.getArgument(0));
        when(tradeAuditRepository.save(any(TradeAudit.class))).thenAnswer(i -> i.getArgument(0));
        when(enterpriseRepository.findById(10L)).thenReturn(Optional.of(seller));
        when(enterpriseRepository.findById(20L)).thenReturn(Optional.of(buyer));
        // 交易里存的是 userId，额度账本按 enterpriseId 记账，实现需换算
        when(enterpriseRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(seller));
        when(enterpriseRepository.findByUserIdAndDeletedFalse(2L)).thenReturn(Optional.of(buyer));
    }

    @Test
    @DisplayName("审核通过：此时才真正结算——额度转移 + 碳币划转 + 上链事件")
    void approve_settlesAssets_andPublishesOnChainEvent() {
        auditService.approve(100L, 7L, "核对无误");

        assertEquals(TradeStatusEnum.COMPLETED.getCode(), trade.getStatus(), "交易应置已完成");
        assertEquals(TradeAudit.AUDIT_APPROVED, trade.getAuditStatus(), "审核态应置通过");
        assertEquals("核对无误", trade.getAuditRemark());

        // 2026-11-03：配额退出资产层，结算改为「碳币转让」一步。
        // 卖方挂单冻结的 N 枚直接给买方，卖方不再收到对价（碳币换碳币无计价）。
        verify(carbonCoinService).transferFrozen(eq(1L), eq(2L), eq(new BigDecimal("200")), eq(100L));
        // Phase 18（D-18-01）删除了 settleSell 等六个零调用方法；此处改断言账本仅存的两个写入口
        verify(quotaLedgerService, never()).revokeAllocation(anyLong(), any(), anyString(), anyLong(), anyLong());
        verify(quotaLedgerService, never()).increase(anyLong(), any(), anyString(), anyLong(), anyString(), anyLong());
        verify(carbonCoinService, never()).sellQuota(anyLong(), any(), any(), anyLong());

        ArgumentCaptor<TradeAudit> auditCaptor = ArgumentCaptor.forClass(TradeAudit.class);
        verify(tradeAuditRepository).save(auditCaptor.capture());
        TradeAudit record = auditCaptor.getValue();
        assertEquals(TradeAudit.AUDIT_APPROVED, record.getAuditStatus());
        assertEquals(7L, record.getAuditorId());
        assertNotNull(record.getAuditedAt());
        assertEquals(100L, record.getTradeId());

        // 通过后才允许上链：事件必须在审核通过路径里发布
        verify(eventPublisher).publishEvent(any(com.oaiss.chain.event.TradeCompletedEvent.class));
    }

    @Test
    @DisplayName("审核驳回：待审期资产本就冻结，故只需解冻——不做已发生的转移，避免无中生有")
    void reject_unfreezesFrozenAssets_andDeductsCreditAttributedToTrade() {
        auditService.reject(100L, 7L, "成交价异常，疑似对敲", TradeAudit.REASON_PRICE_DEVIATION);

        assertEquals(TradeStatusEnum.CANCELLED.getCode(), trade.getStatus(), "驳回后交易应置已取消");
        assertEquals(TradeAudit.AUDIT_REJECTED, trade.getAuditStatus());

        // 方案 A：待审期额度保持挂单时的冻结态，驳回是解冻而非回滚。
        // 关键点：绝不能调用配额入账/冲正——那些都假定转移已经发生，
        // 在冻结语义下调它们会造成"无中生有"（卖方可交易凭空增加、买方凭空多一份额度）。
        verify(quotaLedgerService, never()).increase(anyLong(), any(), anyString(), anyLong(), anyString(), anyLong());
        verify(quotaLedgerService, never()).revokeAllocation(anyLong(), any(), anyString(), anyLong(), anyLong());

        // 2026-11-03：挂单冻结的是**卖方碳币**，驳回时解冻的是卖方。
        // 原实现对 buyerId 解冻——但买方从未冻结过，那会让买方凭空多出一笔币。
        verify(carbonCoinService).unfreezeBalance(eq(1L), eq(new BigDecimal("200")));
        verify(carbonCoinService, never()).unfreezeBalance(eq(2L), any());
        // 配额账本 unfreeze 已于 Phase 18 删除（死方法）；驳回路径的解冻走碳币账户，
        // 对配额账户零交互——上面两条 never() 已覆盖该语义，此处不再重复断言。

        // 信誉扣分必须能指回这笔交易，且买卖双方各扣一次
        // （异常成交中双方都参与价格形成，只罚一方会留下靠对手方低信誉规避的口子）
        verify(creditScoreService).deductPointsForTrade(
                eq(10L), eq(6), anyString(), eq(7L), eq(100L));   // seller enterpriseId=10
        verify(creditScoreService).deductPointsForTrade(
                eq(20L), eq(6), anyString(), eq(7L), eq(100L));   // buyer enterpriseId=20
    }

    @Test
    @DisplayName("重复裁决被拒绝：已通过的交易不能再驳回")
    void approveThenReject_isRejected() {
        trade.setAuditStatus(TradeAudit.AUDIT_APPROVED);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> auditService.reject(100L, 7L, "重复驳回", TradeAudit.REASON_LARGE_AMOUNT));

        assertTrue(ex.getMessage().contains("审核") || ex.getMessage().contains("裁决"),
                "错误信息应说明该交易已裁决，实际: " + ex.getMessage());

        // 不得产生任何回滚与扣分——这是防重复结算的核心
        verify(quotaLedgerService, never()).revokeAllocation(anyLong(), any(), anyString(), anyLong(), anyLong());
        verify(creditScoreService, never()).deductPointsForTrade(anyLong(), anyInt(), anyString(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("非待审状态不得裁决：无需审核的交易无法驳回")
    void reject_tradeNotRequiringAudit_isRejected() {
        trade.setAuditStatus(TradeAudit.AUDIT_NOT_REQUIRED);

        assertThrows(BusinessException.class,
                () -> auditService.reject(100L, 7L, "误操作", TradeAudit.REASON_LARGE_AMOUNT));

        verify(quotaLedgerService, never()).revokeAllocation(anyLong(), any(), anyString(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("交易不存在时报错")
    void audit_missingTrade_throws() {
        when(transactionRepository.findById(999L)).thenReturn(Optional.empty());

        assertThrows(BusinessException.class,
                () -> auditService.approve(999L, 7L, "ok"));
    }

    @Test
    @DisplayName("审核意见不能为空（裁决必须留痕可解释）")
    void audit_blankRemark_isRejected() {
        assertThrows(BusinessException.class,
                () -> auditService.approve(100L, 7L, "   "));

        verify(tradeAuditRepository, never()).save(any(TradeAudit.class));
    }

    @Test
    @DisplayName("创建待审记录：命中风险理由全部落库，供审核员作为判断依据")
    void createPendingAudit_persistsRiskReasons() {
        TradeAudit pending = auditService.createPendingAudit(100L,
                java.util.List.of("LARGE_AMOUNT(1500>=1000)", "PRICE_DEVIATION(30%>20%)"));

        assertEquals(TradeAudit.AUDIT_PENDING, pending.getAuditStatus());
        assertEquals(100L, pending.getTradeId());
        assertTrue(pending.getRiskReasons().contains("LARGE_AMOUNT"),
                "风险理由应落库，实际: " + pending.getRiskReasons());
        assertTrue(pending.getRiskReasons().contains("PRICE_DEVIATION"));
    }

    // ==================== BUG-06 回归：拍卖待审路径的买方结算 ====================
    //
    // Regression: BUG-06 — the pending-audit path left the bidder's locked
    // carbon coins frozen forever on a completed order.
    // Found by /qa on 2026-11-18
    // Report: .planning/phases/18-entity-adaptation/18-UAT-FULL-REGRESSION.md
    //
    // 拍卖买单在挂单时按「数量 × 挂单价」全额冻结买方（DoubleAuctionService.doPlaceBuy）。
    // 免审路径会 deductFrozenBalance + 退差价；待审路径原先把结算推迟到 approve()，
    // 却只做了卖方的 transferFrozen —— 买方那笔钱就此永久锁死。
    //
    // 这两条用例钉住的正是「免审路径与待审路径必须对称」这一不变量：
    // 一旦有人再把买方结算从 approve() 里删掉，它们会立刻红。

    @Test
    @DisplayName("BUG-06：拍卖待审通过时，买方冻结必须被扣划并退还挂单价差")
    void approve_auctionTrade_settlesBuyerFrozenAndRefundsPriceDifference() {
        // 挂 200 吨 @60 锁 12000；成交价 55 => 应付 11000，应退 1000
        trade.setTradeType(com.oaiss.chain.enums.TradeTypeEnum.AUCTION.getCode());
        trade.setTotalAmount(new BigDecimal("11000"));

        com.oaiss.chain.entity.MatchingResult match = new com.oaiss.chain.entity.MatchingResult();
        match.setBuyOrderId(555L);
        com.oaiss.chain.entity.AuctionOrder buyOrder = new com.oaiss.chain.entity.AuctionOrder();
        buyOrder.setId(555L);
        buyOrder.setFrozenAmount(new BigDecimal("12000"));

        when(transactionRepository.findById(100L)).thenReturn(java.util.Optional.of(trade));
        when(matchingResultRepository.findFirstByTransactionIdAndDeletedFalse(100L))
                .thenReturn(java.util.Optional.of(match));
        when(auctionOrderRepository.findByIdAndDeletedFalse(555L))
                .thenReturn(java.util.Optional.of(buyOrder));

        auditService.approve(100L, 7L, "通过");

        // 1) 从买方冻结里扣掉实际成交额（不是挂单锁定额）
        verify(carbonCoinService).deductFrozenBalance(
                eq(2L), eq(new BigDecimal("11000")), eq(new BigDecimal("200")), eq(100L));
        // 2) 退还挂单价与成交价的差额
        verify(carbonCoinService).unfreezeBalance(2L, new BigDecimal("1000"));
        // 3) 卖方那份冻结照旧转出
        verify(carbonCoinService).transferFrozen(1L, 2L, new BigDecimal("200"), 100L);
    }

    @Test
    @DisplayName("BUG-06：拍卖待审驳回时，买方挂单锁定额必须全额退回")
    void reject_auctionTrade_releasesBuyerFullLock() {
        trade.setTradeType(com.oaiss.chain.enums.TradeTypeEnum.AUCTION.getCode());

        com.oaiss.chain.entity.MatchingResult match = new com.oaiss.chain.entity.MatchingResult();
        match.setBuyOrderId(556L);
        com.oaiss.chain.entity.AuctionOrder buyOrder = new com.oaiss.chain.entity.AuctionOrder();
        buyOrder.setId(556L);
        buyOrder.setFrozenAmount(new BigDecimal("12000"));

        when(transactionRepository.findById(100L)).thenReturn(java.util.Optional.of(trade));
        when(enterpriseRepository.findByUserIdAndDeletedFalse(1L))
                .thenReturn(java.util.Optional.of(seller));
        when(enterpriseRepository.findByUserIdAndDeletedFalse(2L))
                .thenReturn(java.util.Optional.of(buyer));
        when(matchingResultRepository.findFirstByTransactionIdAndDeletedFalse(100L))
                .thenReturn(java.util.Optional.of(match));
        when(auctionOrderRepository.findByIdAndDeletedFalse(556L))
                .thenReturn(java.util.Optional.of(buyOrder));

        auditService.reject(100L, 7L, "驳回", "TEST");

        // 卖方冻结解冻 + 买方全额锁定退回，两者都必须发生
        verify(carbonCoinService).unfreezeBalance(1L, new BigDecimal("200"));
        verify(carbonCoinService).unfreezeBalance(2L, new BigDecimal("12000"));
        // 驳回路径绝不能扣买方的钱——成交从未发生
        verify(carbonCoinService, never())
                .deductFrozenBalance(eq(2L), any(), any(), any());
    }

    @Test
    @DisplayName("P2P 交易通过时不触碰买方冻结（P2P 只冻结卖方）")
    void approve_p2pTrade_doesNotTouchBuyerFrozen() {
        trade.setTradeType(com.oaiss.chain.enums.TradeTypeEnum.P2P.getCode());

        when(transactionRepository.findById(100L)).thenReturn(java.util.Optional.of(trade));

        auditService.approve(100L, 7L, "通过");

        verify(carbonCoinService).transferFrozen(1L, 2L, new BigDecimal("200"), 100L);
        verify(carbonCoinService, never()).deductFrozenBalance(anyLong(), any(), any(), any());
        verify(carbonCoinService, never()).unfreezeBalance(anyLong(), any());
    }
}
