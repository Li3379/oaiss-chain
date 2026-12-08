package com.oaiss.chain.service;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.CarbonCoinAccountResponse;
import com.oaiss.chain.entity.AuctionOrder;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.MatchingResult;
import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.entity.TradeAudit;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.enums.AuctionOrderStatusEnum;
import com.oaiss.chain.enums.MatchingStatusEnum;
import com.oaiss.chain.enums.TradeStatusEnum;
import com.oaiss.chain.enums.TradeTypeEnum;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.AuctionOrderRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.MatchingResultRepository;
import com.oaiss.chain.repository.QuotaAccountRepository;
import com.oaiss.chain.repository.TradeAuditRepository;
import com.oaiss.chain.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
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
 *   <li><b>驳回必须配对回滚</b>：P2P 原路解冻卖方配额；拍卖把本笔吨数退回盘口，
 *       单未撤则抵押保持冻结、单已撤才按本笔匹配量释放——吨数与抵押必须同时成立</li>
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
    private QuotaAccountRepository quotaAccountRepository;
    private CreditScoreService creditScoreService;
    private CarbonCoinService carbonCoinService;
    private NotificationService notificationService;
    private ApplicationEventPublisher eventPublisher;
    private MatchingResultRepository matchingResultRepository;
    private AuctionOrderRepository auctionOrderRepository;
    private CertificateGateService certificateGateService;

    private TradeAuditService auditService;

    private Transaction trade;
    private Enterprise buyer;
    private Enterprise seller;
    private QuotaAccount sellerQuotaAccount;
    private QuotaAccount buyerQuotaAccount;

    @BeforeEach
    void setUp() {
        transactionRepository = mock(TransactionRepository.class);
        tradeAuditRepository = mock(TradeAuditRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);
        quotaLedgerService = mock(QuotaLedgerService.class);
        quotaAccountRepository = mock(QuotaAccountRepository.class);
        creditScoreService = mock(CreditScoreService.class);
        carbonCoinService = mock(CarbonCoinService.class);
        notificationService = mock(NotificationService.class);
        eventPublisher = mock(ApplicationEventPublisher.class);
        matchingResultRepository = mock(MatchingResultRepository.class);
        auctionOrderRepository = mock(AuctionOrderRepository.class);
        certificateGateService = mock(CertificateGateService.class);

        auditService = new TradeAuditService(transactionRepository, tradeAuditRepository,
                enterpriseRepository, quotaLedgerService, quotaAccountRepository, creditScoreService,
                carbonCoinService, notificationService, eventPublisher,
                matchingResultRepository, auctionOrderRepository, certificateGateService);

        // 拍卖买方锁定额反查：查不到撮合记录时返回 empty，走「只扣成交额」降级分支。
        // 各用例可在需要时覆写这两个 stub 来验证差价退还。
        when(matchingResultRepository.findFirstByTransactionIdAndDeletedFalse(anyLong()))
                .thenReturn(Optional.empty());

        buyer = new Enterprise();
        buyer.setId(20L);
        buyer.setUserId(2L);

        seller = new Enterprise();
        seller.setId(10L);
        seller.setUserId(1L);

        trade = new Transaction();
        trade.setId(100L);
        trade.setTradeNo("T100");
        trade.setTradeType(TradeTypeEnum.P2P.getCode());
        trade.setSellerId(1L);
        trade.setBuyerId(2L);
        trade.setQuantity(new BigDecimal("200"));
        trade.setUnitPrice(new BigDecimal("50"));
        trade.setTotalAmount(new BigDecimal("10000"));
        trade.setStatus(TradeStatusEnum.PROCESSING.getCode());
        trade.setAuditStatus(TradeAudit.AUDIT_PENDING);

        sellerQuotaAccount = QuotaAccount.builder()
                .enterpriseId(10L)
                .total(new BigDecimal("1000.0000"))
                .tradable(new BigDecimal("800.0000"))
                .frozen(new BigDecimal("200.0000"))
                .used(BigDecimal.ZERO)
                .build();
        // 主键必须显式设置：BaseEntity 上的 Lombok @Data 生成的 equals 只比较基类字段，
        // 两个 id 为 null 的账户彼此相等——那会让 verify(save(sellerQuotaAccount))
        // 把买方的保存也算进来（实测 2 次）。真实账户必有主键，这里如实补上。
        sellerQuotaAccount.setId(10L);

        buyerQuotaAccount = QuotaAccount.builder()
                .enterpriseId(20L)
                .total(new BigDecimal("500.0000"))
                .tradable(new BigDecimal("500.0000"))
                .frozen(BigDecimal.ZERO)
                .used(BigDecimal.ZERO)
                .build();
        buyerQuotaAccount.setId(20L);

        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(10L))
                .thenAnswer(i -> Optional.of(sellerQuotaAccount));
        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(20L))
                .thenAnswer(i -> Optional.of(buyerQuotaAccount));
        when(quotaAccountRepository.save(any(QuotaAccount.class))).thenAnswer(i -> i.getArgument(0));

        when(transactionRepository.findById(100L)).thenReturn(Optional.of(trade));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(i -> i.getArgument(0));
        when(tradeAuditRepository.save(any(TradeAudit.class))).thenAnswer(i -> i.getArgument(0));
        when(enterpriseRepository.findById(10L)).thenReturn(Optional.of(seller));
        when(enterpriseRepository.findById(20L)).thenReturn(Optional.of(buyer));
        // 交易里存的是 userId，额度账本按 enterpriseId 记账，实现需换算
        when(enterpriseRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(seller));
        when(enterpriseRepository.findByUserIdAndDeletedFalse(2L)).thenReturn(Optional.of(buyer));

        // ── 账本替身（shim）───────────────────────────────────────────────────────────
        // 交割与解冻的写已迁到 QuotaLedgerService（配额四列的唯一合法写入口）。
        // 这里让 mock 的 transfer/unfreeze 真的改动「同一个」QuotaAccount 实例并落库，
        // 因此本类原有的 frozen/tradable/total 与 save 断言字面保留、语义不变：
        // 既证明走了账本，也证明最终状态。账本自身行为由 QuotaLedgerServiceTest 锁定。
        lenient().doAnswer(inv -> {
            BigDecimal amount = inv.getArgument(2, BigDecimal.class);
            QuotaAccount sellerAcc = quotaAccountRepository
                    .findByEnterpriseIdAndDeletedFalse(inv.getArgument(0, Long.class)).orElseThrow();
            sellerAcc.setFrozen(nz(sellerAcc.getFrozen()).subtract(amount));
            sellerAcc.setTotal(nz(sellerAcc.getTotal()).subtract(amount));
            quotaAccountRepository.save(sellerAcc);

            QuotaAccount buyerAcc = quotaAccountRepository
                    .findByEnterpriseIdAndDeletedFalse(inv.getArgument(1, Long.class)).orElseThrow();
            buyerAcc.setTradable(nz(buyerAcc.getTradable()).add(amount));
            buyerAcc.setTotal(nz(buyerAcc.getTotal()).add(amount));
            quotaAccountRepository.save(buyerAcc);
            return null;
        }).when(quotaLedgerService).transfer(anyLong(), anyLong(), any(), any(), any(), any(), any());

        lenient().doAnswer(inv -> {
            QuotaAccount sellerAcc = quotaAccountRepository
                    .findByEnterpriseIdAndDeletedFalse(inv.getArgument(0, Long.class)).orElseThrow();
            BigDecimal amount = inv.getArgument(1, BigDecimal.class).min(nz(sellerAcc.getFrozen()));
            sellerAcc.setFrozen(nz(sellerAcc.getFrozen()).subtract(amount));
            sellerAcc.setTradable(nz(sellerAcc.getTradable()).add(amount));
            quotaAccountRepository.save(sellerAcc);
            return null;
        }).when(quotaLedgerService).unfreeze(anyLong(), any(), any(), any(), any(), any());
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    @Test
    @DisplayName("P2P 交易审核通过：买方扣币、卖方收款、卖方扣配额、买方增配额 (原子 DVP)")
    void approve_p2pTrade_atomicallySettlesDvp() {
        trade.setTradeType(TradeTypeEnum.P2P.getCode());
        trade.setQuantity(new BigDecimal("200"));
        trade.setUnitPrice(new BigDecimal("50"));
        trade.setTotalAmount(new BigDecimal("10000"));

        when(transactionRepository.findById(100L)).thenReturn(Optional.of(trade));

        auditService.approve(100L, 7L, "核对无误");

        assertEquals(TradeStatusEnum.COMPLETED.getCode(), trade.getStatus(), "交易应置已完成");
        assertEquals(TradeAudit.AUDIT_APPROVED, trade.getAuditStatus(), "审核态应置通过");
        assertEquals("核对无误", trade.getAuditRemark());

        // 1. 买方扣除可用碳币（记录 BUY_QUOTA 流水凭证，累加 totalSpent）
        verify(carbonCoinService).buyQuota(eq(2L), eq(new BigDecimal("10000")), eq(new BigDecimal("200")), eq(100L));
        // 2. 卖方全额入账碳币货款（记录 SELL_QUOTA 流水凭证）
        verify(carbonCoinService).sellQuota(eq(1L), eq(new BigDecimal("10000")), eq(new BigDecimal("200")), eq(100L));

        // 3. 卖方配额账户扣减冻结与总额
        assertEquals(0, sellerQuotaAccount.getFrozen().compareTo(BigDecimal.ZERO));
        assertEquals(800, sellerQuotaAccount.getTotal().intValue());
        verify(quotaAccountRepository).save(sellerQuotaAccount);

        // 4. 买方配额通过法定账本入账——入口由 increase 换成 transfer（卖方 TRANSFER +
        //    买方 INCREASE 同一次调用两行），断言意图不变：交割必须原子且两侧都留痕。
        verify(quotaLedgerService).transfer(eq(10L), eq(20L), eq(new BigDecimal("200")),
                eq("P2P"), eq(2L), contains("P2P成交配额划转"), eq(100L));
        verify(quotaLedgerService, never()).increase(anyLong(), any(), anyString(), anyLong(), anyString(), anyLong());
        // 买方一侧的最终状态（账本替身落库后可见）：500 → 700
        assertEquals(0, buyerQuotaAccount.getTradable().compareTo(new BigDecimal("700.0000")),
                "买方 tradable 应 500 → 700");
        assertEquals(0, buyerQuotaAccount.getTotal().compareTo(new BigDecimal("700.0000")),
                "买方 total 应 500 → 700");

        // 5. 负向防护断言
        verify(carbonCoinService, never()).transferFrozen(any(), any(), any(), any());
        verify(carbonCoinService, never()).deductFrozenBalance(any(), any(), any(), any());

        ArgumentCaptor<TradeAudit> auditCaptor = ArgumentCaptor.forClass(TradeAudit.class);
        verify(tradeAuditRepository).save(auditCaptor.capture());
        TradeAudit record = auditCaptor.getValue();
        assertEquals(TradeAudit.AUDIT_APPROVED, record.getAuditStatus());
        assertEquals(7L, record.getAuditorId());
        assertNotNull(record.getAuditedAt());
        assertEquals(100L, record.getTradeId());

        // 验证上链事件
        ArgumentCaptor<com.oaiss.chain.event.TradeCompletedEvent> eventCaptor =
                ArgumentCaptor.forClass(com.oaiss.chain.event.TradeCompletedEvent.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        assertTrue(eventCaptor.getValue().getTradeData().contains("\"tradeType\":\"P2P\""));
    }

    @Test
    @DisplayName("P2P 交易驳回：原路纯解冻卖方配额，绝不触碰卖方碳币，信誉扣分归因到交易")
    void reject_p2pTrade_unfreezesSellerQuota_withoutTouchingSellerCarbonCoin() {
        trade.setTradeType(TradeTypeEnum.P2P.getCode());
        trade.setQuantity(new BigDecimal("200"));

        when(transactionRepository.findById(100L)).thenReturn(Optional.of(trade));

        auditService.reject(100L, 7L, "成交价异常，疑似对敲", TradeAudit.REASON_PRICE_DEVIATION);

        assertEquals(TradeStatusEnum.CANCELLED.getCode(), trade.getStatus(), "驳回后交易应置已取消");
        assertEquals(TradeAudit.AUDIT_REJECTED, trade.getAuditStatus());

        // 1. 卖方配额账户原路解冻：frozen 变为 0，tradable 恢复为 1000，total 保持 1000 不变
        assertEquals(0, sellerQuotaAccount.getFrozen().compareTo(BigDecimal.ZERO));
        assertEquals(0, sellerQuotaAccount.getTradable().compareTo(new BigDecimal("1000.0000")));
        assertEquals(0, sellerQuotaAccount.getTotal().compareTo(new BigDecimal("1000.0000")));
        verify(quotaAccountRepository).save(sellerQuotaAccount);

        // 2. 卖方与买方碳币零交互防护
        verify(carbonCoinService, never()).unfreezeBalance(eq(1L), any());
        verify(carbonCoinService, never()).unfreezeBalance(eq(2L), any());

        // 3. 配额入账未触发（入口由 increase 换成 transfer：驳回是纯解冻，绝不清算）
        verify(quotaLedgerService, never()).increase(anyLong(), any(), anyString(), anyLong(), anyString(), anyLong());
        verify(quotaLedgerService, never()).transfer(anyLong(), anyLong(), any(), any(), any(), any(), any());
        // 解冻必须真的走了账本（UNFREEZE + source=AUDIT，operatorId 记裁定人）
        verify(quotaLedgerService).unfreeze(eq(10L), eq(new BigDecimal("200")), eq("AUDIT"),
                eq(7L), anyString(), eq(100L));

        // 4. 信誉扣分归因到交易（双方违规责任）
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

        verify(creditScoreService, never()).deductPointsForTrade(anyLong(), anyInt(), anyString(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("非待审状态不得裁决：无需审核的交易无法驳回")
    void reject_tradeNotRequiringAudit_isRejected() {
        trade.setAuditStatus(TradeAudit.AUDIT_NOT_REQUIRED);

        assertThrows(BusinessException.class,
                () -> auditService.reject(100L, 7L, "误操作", TradeAudit.REASON_LARGE_AMOUNT));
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

    @Test
    @DisplayName("A4 回归：同一笔交易已有待审工单时，再次建单必须被拒（不得静默产生第二张工单）")
    void createPendingAudit_secondPendingForSameTrade_isRejected() {
        TradeAudit existing = TradeAudit.builder()
                .tradeId(100L)
                .auditStatus(TradeAudit.AUDIT_PENDING)
                .riskReasons("[\"LARGE_AMOUNT(1500>=1000)\"]")
                .build();
        existing.setId(900L);
        when(tradeAuditRepository.findFirstByTradeIdAndAuditStatusAndDeletedFalse(
                eq(100L), eq(TradeAudit.AUDIT_PENDING)))
                .thenReturn(java.util.Optional.of(existing));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> auditService.createPendingAudit(100L,
                        java.util.List.of(TradeRiskAssessor.REASON_PRICE_DEVIATION)));

        // 两张待审工单各自被「通过」= 两次结算，钱凭空多出来。
        // 因此重复建单必须显式失败，而不是幂等返回旧单——
        // 幂等返回会让调用方以为「这笔工单是我刚建的」，掩盖状态机的漏判。
        assertTrue(ex.getMessage().contains("待审") || ex.getMessage().contains("审核"),
                "错误信息应说明该交易已在待审中，实际: " + ex.getMessage());
        verify(tradeAuditRepository, never()).save(any(TradeAudit.class));
    }

    @Test
    @DisplayName("A4 回归：唯一索引兜底触发时转业务错误，不把 DataIntegrityViolation 抛给调用方")
    void createPendingAudit_uniqueViolation_becomesBusinessError() {
        // 前置查重没看到（并发下另一个事务尚未提交），落库时被 uk_trade_audit_trade_status 拒绝。
        // 库层是最后一道闸；它命中时必须转成可解释的业务错误，否则前端只看到「系统异常」。
        when(tradeAuditRepository.findFirstByTradeIdAndAuditStatusAndDeletedFalse(
                eq(100L), eq(TradeAudit.AUDIT_PENDING)))
                .thenReturn(java.util.Optional.empty());
        when(tradeAuditRepository.save(any(TradeAudit.class)))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException(
                        "Duplicate entry '100-1' for key 'trade_audit.uk_trade_audit_trade_status'"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> auditService.createPendingAudit(100L,
                        java.util.List.of(TradeRiskAssessor.REASON_LARGE_AMOUNT)));

        assertEquals(ErrorCode.ORDER_ALREADY_EXISTS, ex.getCode(),
                "唯一键冲突必须落成「该工单已存在」的业务错误码");
        // 保留 cause：日志里要能看出是唯一键冲突还是别的完整性违规
        assertNotNull(ex.getCause(), "必须保留原始异常作为 cause");
    }

    @Test
    @DisplayName("BUG-06 回归增强：双向拍卖审核通过，买方扣冻结与退差价、卖方入账货款并完成配额交割 (对齐自动撮合结算)")
    void approve_auctionTrade_mirrorsAutoSettle() {
        // 挂 200 吨 @60 锁 12000；成交价 55 => 应付 11000，应退 1000
        trade.setTradeType(TradeTypeEnum.AUCTION.getCode());
        trade.setQuantity(new BigDecimal("200"));
        trade.setUnitPrice(new BigDecimal("55"));
        trade.setTotalAmount(new BigDecimal("11000"));

        MatchingResult match = new MatchingResult();
        match.setBuyOrderId(555L);
        match.setSellOrderId(556L);
        // fixture 补齐（测试写错了，不是代码回归）：旧实现只读 frozenAmount、不读卖单价，
        // 新实现按「本笔匹配吨数 × 挂单价」退差价，且要求 match 与 trade 分毫一致。
        match.setMatchedQuantity(new BigDecimal("200"));
        match.setTotalAmount(new BigDecimal("11000"));
        match.setStatus(MatchingStatusEnum.PENDING_SETTLEMENT.getCode());

        AuctionOrder buyOrder = new AuctionOrder();
        buyOrder.setId(555L);
        buyOrder.setQuantity(new BigDecimal("200"));
        buyOrder.setMatchedQuantity(new BigDecimal("200"));
        buyOrder.setPrice(new BigDecimal("60"));
        buyOrder.setStatus(AuctionOrderStatusEnum.FULLY_MATCHED.getCode());
        buyOrder.setFrozenAmount(new BigDecimal("12000"));

        AuctionOrder sellOrder = new AuctionOrder();
        sellOrder.setId(556L);
        sellOrder.setQuantity(new BigDecimal("200"));
        sellOrder.setMatchedQuantity(new BigDecimal("200"));
        sellOrder.setPrice(new BigDecimal("50"));
        sellOrder.setStatus(AuctionOrderStatusEnum.FULLY_MATCHED.getCode());

        when(transactionRepository.findById(100L)).thenReturn(Optional.of(trade));
        stubSettlement(match, buyOrder, sellOrder);

        auditService.approve(100L, 7L, "通过");

        // 1. 从买方冻结里扣掉实际成交额（不是挂单锁定额）
        verify(carbonCoinService).deductFrozenBalance(
                eq(2L), eq(new BigDecimal("11000")), eq(new BigDecimal("200")), eq(100L));
        // 2. 退还挂单价与成交价的差额 (200×60 − 11000 = 1000)，金额值不变；
        //    匹配改用 compareTo：锁定额按金额精度 setScale(2) 折算，BigDecimal.equals 会比较 scale
        verify(carbonCoinService).unfreezeBalance(eq(2L),
                argThat(amount -> amount.compareTo(new BigDecimal("1000")) == 0));
        // 3. 卖方入账货款碳币 (11000)
        verify(carbonCoinService).sellQuota(eq(1L), eq(new BigDecimal("11000")), eq(new BigDecimal("200")), eq(100L));
        // 4. 卖方扣减配额、买方增配额
        assertEquals(0, sellerQuotaAccount.getFrozen().compareTo(BigDecimal.ZERO));
        assertEquals(800, sellerQuotaAccount.getTotal().intValue());
        verify(quotaAccountRepository).save(sellerQuotaAccount);
        verify(quotaLedgerService).transfer(eq(10L), eq(20L), eq(new BigDecimal("200")),
                eq("AUCTION"), eq(2L), contains("双向拍卖撮合成交配额划转"), eq(100L));
        verify(quotaLedgerService, never()).increase(anyLong(), any(), anyString(), anyLong(), anyString(), anyLong());
        // 5. 负向防护断言
        verify(carbonCoinService, never()).transferFrozen(any(), any(), any(), any());
        // 6. 撮合记录随结算推进为已结算（同一事务）
        assertEquals(MatchingStatusEnum.SETTLED.getCode(), match.getStatus());
        assertNotNull(match.getSettledAt());
        // 7. approve 不修改 matchedQuantity（成交是真的）
        assertEquals(0, buyOrder.getMatchedQuantity().compareTo(new BigDecimal("200")));
    }

    @Test
    @DisplayName("BUG-06 回归增强：拍卖交易驳回，吨数回到盘口、抵押保持冻结、撮合置失败")
    void reject_auctionTrade_releasesBuyerFullLock_andUnfreezesSellerQuota() {
        // 该用例原名断言「全额解冻买方 + 解冻卖方配额」，那正是 D4/D6 的缺陷口径：
        // 单子未撤却释放抵押，会让盘口出现没有抵押的吨数。现改为「未撤单 ⇒ 抵押零释放」。
        trade.setTradeType(TradeTypeEnum.AUCTION.getCode());
        trade.setQuantity(new BigDecimal("200"));
        trade.setUnitPrice(new BigDecimal("50"));
        trade.setTotalAmount(new BigDecimal("10000"));

        MatchingResult match = new MatchingResult();
        match.setBuyOrderId(556L);
        match.setSellOrderId(557L);
        match.setMatchedQuantity(new BigDecimal("200"));
        match.setTotalAmount(new BigDecimal("10000"));
        match.setStatus(MatchingStatusEnum.SETTLED.getCode());

        AuctionOrder buyOrder = new AuctionOrder();
        buyOrder.setId(556L);
        buyOrder.setQuantity(new BigDecimal("200"));
        buyOrder.setMatchedQuantity(new BigDecimal("200"));
        buyOrder.setPrice(new BigDecimal("50"));
        buyOrder.setStatus(AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        buyOrder.setFrozenAmount(new BigDecimal("10000"));

        AuctionOrder sellOrder = new AuctionOrder();
        sellOrder.setId(557L);
        sellOrder.setQuantity(new BigDecimal("200"));
        sellOrder.setMatchedQuantity(new BigDecimal("200"));
        sellOrder.setPrice(new BigDecimal("50"));
        sellOrder.setStatus(AuctionOrderStatusEnum.FULLY_MATCHED.getCode());

        when(transactionRepository.findById(100L)).thenReturn(Optional.of(trade));
        stubSettlement(match, buyOrder, sellOrder);

        auditService.reject(100L, 7L, "驳回", "TEST", "SELLER");

        // 1. 买单未撤：本笔抵押继续冻结，绝不解冻（旧断言期望的 12000 全额退回即缺陷）
        verify(carbonCoinService, never()).unfreezeBalance(eq(2L), any());
        // 2. 卖单未撤：配额保持冻结（frozen=200 / tradable=800）
        assertEquals(0, sellerQuotaAccount.getFrozen().compareTo(new BigDecimal("200.0000")));
        assertEquals(0, sellerQuotaAccount.getTradable().compareTo(new BigDecimal("800.0000")));
        verify(quotaLedgerService, never()).unfreeze(anyLong(), any(), anyString(), anyLong(), anyString(), any());
        // 3. 卖方碳币绝不解冻
        verify(carbonCoinService, never()).unfreezeBalance(eq(1L), any());
        // 4. 驳回绝不扣除买方资金
        verify(carbonCoinService, never()).deductFrozenBalance(eq(2L), any(), any(), any());
        // 5. 仅卖方扣除信誉分
        verify(creditScoreService).deductPointsForTrade(eq(10L), anyInt(), anyString(), anyLong(), anyLong());
        verify(creditScoreService, never()).deductPointsForTrade(eq(20L), anyInt(), anyString(), anyLong(), anyLong());
        // 6. 吨数回退：两单都回到零匹配、待匹配
        assertEquals(0, buyOrder.getMatchedQuantity().compareTo(BigDecimal.ZERO));
        assertEquals(AuctionOrderStatusEnum.PENDING.getCode(), buyOrder.getStatus());
        assertEquals(0, sellOrder.getMatchedQuantity().compareTo(BigDecimal.ZERO));
        assertEquals(AuctionOrderStatusEnum.PENDING.getCode(), sellOrder.getStatus());
        // 7. 撮合置失败并清空结算时间
        assertEquals(MatchingStatusEnum.FAILED.getCode(), match.getStatus());
        assertNull(match.getSettledAt());
    }

    @Test
    @DisplayName("防御性边界：卖方冻结配额异常不足时阻断审核通过并回滚")
    void approve_sellerInsufficientFrozenQuota_throwsParamError() {
        trade.setTradeType(TradeTypeEnum.P2P.getCode());
        trade.setQuantity(new BigDecimal("200"));
        // 卖方冻结仅 50 < 200
        sellerQuotaAccount.setFrozen(new BigDecimal("50.0000"));

        when(transactionRepository.findById(100L)).thenReturn(Optional.of(trade));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> auditService.approve(100L, 7L, "通过"));

        assertEquals(ErrorCode.PARAM_ERROR, ex.getCode());
        assertTrue(ex.getMessage().contains("卖方冻结配额不足以完成交割"));
        verify(quotaLedgerService, never()).increase(anyLong(), any(), anyString(), anyLong(), anyString(), anyLong());
        verify(quotaLedgerService, never()).transfer(anyLong(), anyLong(), any(), any(), any(), any(), any());
        verify(transactionRepository, never()).save(any(Transaction.class));
    }

    @Test
    @DisplayName("TASK-PHASE5-01: 资质证书失效/未认证人员调用 approve 时，被 QUALIFICATION_REQUIRED 门禁拦截")
    void approve_unqualifiedReviewer_throwsQualificationRequired() {
        doThrow(BusinessException.of(com.oaiss.chain.constant.ErrorCode.QUALIFICATION_REQUIRED, "error.qualification.required"))
                .when(certificateGateService).assertReviewerQualifiedByUserId(7L);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> auditService.approve(100L, 7L, "核对无误"));

        assertEquals(com.oaiss.chain.constant.ErrorCode.QUALIFICATION_REQUIRED, ex.getCode());
        verify(carbonCoinService, never()).buyQuota(anyLong(), any(), any(), anyLong());
        verify(carbonCoinService, never()).sellQuota(anyLong(), any(), any(), anyLong());
        verify(quotaAccountRepository, never()).save(any());
        verify(transactionRepository, never()).save(any(Transaction.class));
    }

    @Test
    @DisplayName("TASK-PHASE5-01: 资质证书失效/未认证人员调用 reject 时，被 QUALIFICATION_REQUIRED 门禁拦截")
    void reject_unqualifiedReviewer_throwsQualificationRequired() {
        doThrow(BusinessException.of(com.oaiss.chain.constant.ErrorCode.QUALIFICATION_REQUIRED, "error.qualification.required"))
                .when(certificateGateService).assertReviewerQualifiedByUserId(7L);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> auditService.reject(100L, 7L, "价格异常", TradeAudit.REASON_PRICE_DEVIATION));

        assertEquals(com.oaiss.chain.constant.ErrorCode.QUALIFICATION_REQUIRED, ex.getCode());
        verify(carbonCoinService, never()).unfreezeBalance(anyLong(), any());
        verify(quotaAccountRepository, never()).save(any());
        verify(creditScoreService, never()).deductPointsForTrade(anyLong(), anyInt(), anyString(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("TASK-PHASE5-05: 驳回判定买方违规，仅买方被扣减信誉分")
    void reject_buyerResponsibleParty_onlyDeductsBuyerCredit() {
        auditService.reject(100L, 7L, "买方违规出价", TradeAudit.REASON_PRICE_DEVIATION, "BUYER");

        assertEquals(TradeStatusEnum.CANCELLED.getCode(), trade.getStatus());
        verify(creditScoreService, never()).deductPointsForTrade(eq(10L), anyInt(), anyString(), anyLong(), anyLong());
        verify(creditScoreService).deductPointsForTrade(eq(20L), anyInt(), contains("买方"), eq(7L), eq(100L));
    }

    @Test
    @DisplayName("TASK-PHASE5-05: 驳回判定卖方违规，仅卖方被扣减信誉分")
    void reject_sellerResponsibleParty_onlyDeductsSellerCredit() {
        auditService.reject(100L, 7L, "卖方虚假挂单", TradeAudit.REASON_OTHER, "SELLER");

        assertEquals(TradeStatusEnum.CANCELLED.getCode(), trade.getStatus());
        verify(creditScoreService).deductPointsForTrade(eq(10L), anyInt(), contains("卖方"), eq(7L), eq(100L));
        verify(creditScoreService, never()).deductPointsForTrade(eq(20L), anyInt(), anyString(), anyLong(), anyLong());
    }

    // ==================== 驳回回退吨数（D1/D5/D6）与 fail-closed（D7）====================

    @Test
    @DisplayName("驳回部分成交：matchedQuantity 只回退本笔，单据回到部分匹配且 settlementPrice 保留")
    void reject_partialMatch_rollsBackToPartiallyMatched() {
        // 单 300 吨，已匹配 200（前一笔通过 100 + 本笔 100），本笔驳回后应剩 100
        prepareAuctionTrade("100", "5000");
        MatchingResult match = newMatch(556L, 557L, "100", "5000",
                MatchingStatusEnum.SETTLED.getCode());
        AuctionOrder buyOrder = newOrder(556L, 2L, "300", "50", "200",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        buyOrder.setSettlementPrice(new BigDecimal("50"));
        AuctionOrder sellOrder = newOrder(557L, 1L, "300", "50", "200",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        stubSettlement(match, buyOrder, sellOrder);

        auditService.reject(100L, 7L, "驳回", "TEST", "BOTH");

        assertEquals(0, buyOrder.getMatchedQuantity().compareTo(new BigDecimal("100")));
        assertEquals(AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode(), buyOrder.getStatus());
        assertEquals(0, buyOrder.getSettlementPrice().compareTo(new BigDecimal("50")),
                "仍有成交时 settlementPrice 应保留");
        assertEquals(0, sellOrder.getMatchedQuantity().compareTo(new BigDecimal("100")));
    }

    @Test
    @DisplayName("驳回最后一笔成交：完全匹配退回到待匹配，matchedAt/settlementPrice 清空且重新可撤")
    void reject_lastMatch_rollsBackToPending() {
        prepareAuctionTrade("100", "5000");
        MatchingResult match = newMatch(556L, 557L, "100", "5000",
                MatchingStatusEnum.SETTLED.getCode());
        AuctionOrder buyOrder = newOrder(556L, 2L, "300", "50", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        buyOrder.setMatchedAt(LocalDateTime.now().minusDays(1));
        buyOrder.setSettlementPrice(new BigDecimal("50"));
        AuctionOrder sellOrder = newOrder(557L, 1L, "300", "50", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        stubSettlement(match, buyOrder, sellOrder);

        auditService.reject(100L, 7L, "驳回", "TEST", "BOTH");

        assertEquals(0, buyOrder.getMatchedQuantity().compareTo(BigDecimal.ZERO));
        assertEquals(AuctionOrderStatusEnum.PENDING.getCode(), buyOrder.getStatus());
        assertNull(buyOrder.getMatchedAt());
        assertNull(buyOrder.getSettlementPrice(), "零成交单不得继续显示成交价");
        assertTrue(AuctionOrderStatusEnum.fromCode(buyOrder.getStatus()).isCancellable(),
                "回退后单子必须重新可撤（D5 闭环）");
        assertEquals(AuctionOrderStatusEnum.PENDING.getCode(), sellOrder.getStatus());
    }

    @Test
    @DisplayName("驳回未撤单：吨数回到盘口，买方碳币与卖方配额抵押零释放")
    void reject_openOrder_keepsCollateralFrozen() {
        prepareAuctionTrade("100", "5000");
        MatchingResult match = newMatch(556L, 557L, "100", "5000",
                MatchingStatusEnum.SETTLED.getCode());
        AuctionOrder buyOrder = newOrder(556L, 2L, "300", "50", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        AuctionOrder sellOrder = newOrder(557L, 1L, "300", "50", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        stubSettlement(match, buyOrder, sellOrder);

        auditService.reject(100L, 7L, "驳回", "TEST", "BOTH");

        verify(carbonCoinService, never()).unfreezeBalance(anyLong(), any());
        verify(quotaLedgerService, never()).unfreeze(anyLong(), any(), anyString(), anyLong(), anyString(), any());
        assertEquals(0, sellerQuotaAccount.getFrozen().compareTo(new BigDecimal("200.0000")),
                "卖单未撤，冻结配额必须保持");
    }

    @Test
    @DisplayName("驳回已撤买单：只释放本笔匹配量×挂单价的抵押，不释放整单锁定额")
    void reject_cancelledBuyOrder_releasesOnlyThisMatch() {
        prepareAuctionTrade("100", "100");
        MatchingResult match = newMatch(556L, 557L, "100", "100",
                MatchingStatusEnum.SETTLED.getCode());
        AuctionOrder buyOrder = newOrder(556L, 2L, "300", "1.00", "100",
                AuctionOrderStatusEnum.CANCELLED.getCode());
        buyOrder.setMatchedAt(LocalDateTime.now().minusDays(1));
        AuctionOrder sellOrder = newOrder(557L, 1L, "300", "1.00", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        when(carbonCoinService.getOrCreateAccount(2L)).thenReturn(
                CarbonCoinAccountResponse.builder().frozenBalance(new BigDecimal("300")).build());
        stubSettlement(match, buyOrder, sellOrder);

        auditService.reject(100L, 7L, "驳回", "TEST", "BOTH");

        // 本笔抵押 = 100 吨 × 1.00 = 100.00；整单锁定额 300 不得释放
        verify(carbonCoinService).unfreezeBalance(eq(2L), eq(new BigDecimal("100.00")));
        verify(carbonCoinService, never()).unfreezeBalance(eq(2L), eq(new BigDecimal("300")));
        // 已撤单：吨数回退但不恢复盘口状态
        assertEquals(0, buyOrder.getMatchedQuantity().compareTo(BigDecimal.ZERO));
        assertEquals(AuctionOrderStatusEnum.CANCELLED.getCode(), buyOrder.getStatus());
    }

    @Test
    @DisplayName("驳回把撮合记录置失败并清空 settledAt")
    void reject_setsMatchFailedAndClearsSettledAt() {
        prepareAuctionTrade("100", "5000");
        MatchingResult match = newMatch(556L, 557L, "100", "5000",
                MatchingStatusEnum.SETTLED.getCode());
        match.setSettledAt(LocalDateTime.now().minusHours(1));
        AuctionOrder buyOrder = newOrder(556L, 2L, "300", "50", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        AuctionOrder sellOrder = newOrder(557L, 1L, "300", "50", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        stubSettlement(match, buyOrder, sellOrder);

        auditService.reject(100L, 7L, "驳回", "TEST", "BOTH");

        assertEquals(MatchingStatusEnum.FAILED.getCode(), match.getStatus());
        assertNull(match.getSettledAt());
    }

    @Test
    @DisplayName("驳回缺少撮合记录：fail-closed，整笔回滚且零写入")
    void reject_missingMatchingResult_failsClosed() {
        prepareAuctionTrade("100", "5000");
        when(matchingResultRepository.findFirstByTransactionIdAndDeletedFalse(100L))
                .thenReturn(Optional.empty());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> auditService.reject(100L, 7L, "驳回", "TEST", "BOTH"));

        assertEquals(ErrorCode.PARAM_ERROR, ex.getCode());
        verify(carbonCoinService, never()).unfreezeBalance(anyLong(), any());
        verify(quotaLedgerService, never()).unfreeze(anyLong(), any(), anyString(), anyLong(), anyString(), any());
        verify(auctionOrderRepository, never()).save(any(AuctionOrder.class));
        verify(matchingResultRepository, never()).save(any(MatchingResult.class));
    }

    @Test
    @DisplayName("驳回时挂单已匹配量小于本笔撮合量：fail-closed，不产生负剩余量")
    void reject_matchedQuantityLessThanMatch_failsClosed() {
        prepareAuctionTrade("100", "5000");
        MatchingResult match = newMatch(556L, 557L, "100", "5000",
                MatchingStatusEnum.SETTLED.getCode());
        AuctionOrder buyOrder = newOrder(556L, 2L, "300", "50", "50",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        AuctionOrder sellOrder = newOrder(557L, 1L, "300", "50", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        stubSettlement(match, buyOrder, sellOrder);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> auditService.reject(100L, 7L, "驳回", "TEST", "BOTH"));

        assertEquals(ErrorCode.PARAM_ERROR, ex.getCode());
        // 两单都校验通过才写入：一单不足时零写入
        verify(auctionOrderRepository, never()).save(any(AuctionOrder.class));
        verify(carbonCoinService, never()).unfreezeBalance(anyLong(), any());
    }

    @Test
    @DisplayName("重复驳回：第二次被拒，回退与解冻各只发生一次")
    void reject_duplicate_secondCall_rejected() {
        prepareAuctionTrade("100", "5000");
        MatchingResult match = newMatch(556L, 557L, "100", "5000",
                MatchingStatusEnum.SETTLED.getCode());
        AuctionOrder buyOrder = newOrder(556L, 2L, "300", "50", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        AuctionOrder sellOrder = newOrder(557L, 1L, "300", "50", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        stubSettlement(match, buyOrder, sellOrder);

        auditService.reject(100L, 7L, "驳回", "TEST", "BOTH");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> auditService.reject(100L, 7L, "再次驳回", "TEST", "BOTH"));

        assertEquals(ErrorCode.PARAM_ERROR, ex.getCode());
        verify(auctionOrderRepository, times(1)).save(buyOrder);
        verify(auctionOrderRepository, times(1)).save(sellOrder);
        verify(matchingResultRepository, times(1)).save(match);
        verify(carbonCoinService, never()).unfreezeBalance(anyLong(), any());
    }

    // ==================== approve 金额口径（D3）====================

    @Test
    @DisplayName("拍卖通过：只退本笔「匹配吨数×挂单价 − 成交额」的差价，不退整单锁定额")
    void approve_refundsOnlyThisMatchPriceDiff() {
        // 挂 300 吨 @60（整单锁 18000），本笔成交 100 吨 @55 = 5500
        prepareAuctionTrade("100", "5500");
        MatchingResult match = newMatch(556L, 557L, "100", "5500",
                MatchingStatusEnum.PENDING_SETTLEMENT.getCode());
        AuctionOrder buyOrder = newOrder(556L, 2L, "300", "60", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        AuctionOrder sellOrder = newOrder(557L, 1L, "300", "50", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        stubSettlement(match, buyOrder, sellOrder);

        auditService.approve(100L, 7L, "通过");

        verify(carbonCoinService).deductFrozenBalance(
                eq(2L), eq(new BigDecimal("5500")), eq(new BigDecimal("100")), eq(100L));
        // 本笔锁定价 100×60=6000，成交 5500，退 500（compareTo 匹配，容纳金额精度 scale）
        verify(carbonCoinService).unfreezeBalance(eq(2L),
                argThat(amount -> amount.compareTo(new BigDecimal("500")) == 0));
        // 旧口径会退 18000−5500=12500，把另外 200 吨的抵押退光
        verify(carbonCoinService, never()).unfreezeBalance(eq(2L), eq(new BigDecimal("12500")));
        // approve 不修改 matchedQuantity（成交是真的）
        assertEquals(0, buyOrder.getMatchedQuantity().compareTo(new BigDecimal("100")));
    }

    @Test
    @DisplayName("拍卖通过：撮合记录置已结算且 matchedQuantity 不变")
    void approve_setsMatchSettled() {
        prepareAuctionTrade("100", "5500");
        MatchingResult match = newMatch(556L, 557L, "100", "5500",
                MatchingStatusEnum.PENDING_SETTLEMENT.getCode());
        AuctionOrder buyOrder = newOrder(556L, 2L, "300", "60", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        AuctionOrder sellOrder = newOrder(557L, 1L, "300", "50", "100",
                AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        stubSettlement(match, buyOrder, sellOrder);

        auditService.approve(100L, 7L, "通过");

        assertEquals(MatchingStatusEnum.SETTLED.getCode(), match.getStatus());
        assertNotNull(match.getSettledAt());
        assertEquals(0, buyOrder.getMatchedQuantity().compareTo(new BigDecimal("100")));
    }

    // ==================== 测试夹具 ====================

    /** 把交易改成拍卖成交，并让 loadTrade 返回它 */
    private void prepareAuctionTrade(String quantity, String totalAmount) {
        trade.setTradeType(TradeTypeEnum.AUCTION.getCode());
        trade.setQuantity(new BigDecimal(quantity));
        trade.setTotalAmount(new BigDecimal(totalAmount));
        trade.setUnitPrice(new BigDecimal(totalAmount)
                .divide(new BigDecimal(quantity), 2, RoundingMode.HALF_UP));
        when(transactionRepository.findById(100L)).thenReturn(Optional.of(trade));
    }

    private MatchingResult newMatch(long buyOrderId, long sellOrderId,
                                    String matchedQuantity, String totalAmount, int status) {
        MatchingResult match = new MatchingResult();
        match.setBuyOrderId(buyOrderId);
        match.setSellOrderId(sellOrderId);
        match.setMatchedQuantity(new BigDecimal(matchedQuantity));
        match.setTotalAmount(new BigDecimal(totalAmount));
        match.setStatus(status);
        return match;
    }

    private AuctionOrder newOrder(long id, long userId, String quantity,
                                  String price, String matchedQuantity, int status) {
        AuctionOrder order = new AuctionOrder();
        order.setId(id);
        order.setUserId(userId);
        order.setQuantity(new BigDecimal(quantity));
        order.setPrice(new BigDecimal(price));
        order.setMatchedQuantity(new BigDecimal(matchedQuantity));
        order.setStatus(status);
        return order;
    }

    private void stubSettlement(MatchingResult match, AuctionOrder buyOrder, AuctionOrder sellOrder) {
        when(matchingResultRepository.findFirstByTransactionIdAndDeletedFalse(100L))
                .thenReturn(Optional.of(match));
        when(auctionOrderRepository.findByIdAndDeletedFalse(buyOrder.getId()))
                .thenReturn(Optional.of(buyOrder));
        when(auctionOrderRepository.findByIdAndDeletedFalse(sellOrder.getId()))
                .thenReturn(Optional.of(sellOrder));
    }

}
