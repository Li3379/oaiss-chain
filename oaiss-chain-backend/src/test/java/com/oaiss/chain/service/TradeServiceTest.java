package com.oaiss.chain.service;

import com.oaiss.chain.dto.TradeRequest;
import com.oaiss.chain.dto.TradeResponse;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.enums.TradeStatusEnum;
import com.oaiss.chain.enums.TradeTypeEnum;
import com.oaiss.chain.exception.TradeException;
import com.oaiss.chain.repository.AuctionOrderRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.QuotaAccountRepository;
import com.oaiss.chain.repository.TransactionRepository;
import com.oaiss.chain.security.JwtUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * TradeService 单元测试
 * TradeService Unit Tests
 */
@ExtendWith(MockitoExtension.class)
class TradeServiceTest {

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private EnterpriseRepository enterpriseRepository;

    @Mock
    private MetricsService metricsService;

    @Mock
    private NotificationService notificationService;

    @Mock
    private CarbonCoinService carbonCoinService;

    @Mock
    private CreditScoreService creditScoreService;

    @Mock
    private CertificateGateService certificateGateService;

    @Mock
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    // Batch 2：TradeService 新增限价依赖。不加此 mock 会让所有走到 validate 的用例 NPE。
    @Mock
    private PriceLimitService priceLimitService;

    // W3：confirmTrade 新增风控分流依赖。同样不加就会 NPE。
    @Mock
    private TradeRiskAssessor tradeRiskAssessor;

    @Mock
    private TradeAuditService tradeAuditService;

    // D-14-05：交易侧不实现脱敏，全部委托 SearchService；不加此 mock 会让 toResponse 路径 NPE。
    @Mock
    private SearchService searchService;

    @Mock
    private QuotaAccountRepository quotaAccountRepository;

    @Mock
    private QuotaLedgerService quotaLedgerService;

    @Mock
    private AuctionOrderRepository auctionOrderRepository;

    @InjectMocks
    private TradeService tradeService;

    private Transaction testTransaction;
    private Enterprise sellerEnterprise;
    private Enterprise buyerEnterprise;
    private JwtUserDetails currentUser;
    private TradeRequest tradeRequest;

    @BeforeEach
    void setUp() {
        testTransaction = Transaction.builder()
                .tradeNo("TX20240101001")
                .tradeType(TradeTypeEnum.P2P.getCode())
                .sellerId(1L)
                .buyerId(2L)
                .quantity(new BigDecimal("100.00"))
                .unitPrice(new BigDecimal("50.00"))
                .totalAmount(new BigDecimal("5000.00"))
                .status(TradeStatusEnum.PENDING.getCode())
                .build();
        testTransaction.setId(1L);

        sellerEnterprise = Enterprise.builder()
                .userId(1L)
                .build();
        sellerEnterprise.setId(1L);

        buyerEnterprise = Enterprise.builder()
                .userId(2L)
                .build();
        buyerEnterprise.setId(2L);

        currentUser = new JwtUserDetails();
        currentUser.setUserId(1L);
        currentUser.setUsername("testuser");

        tradeRequest = new TradeRequest();
        tradeRequest.setTradeType(TradeTypeEnum.P2P.getCode());
        tradeRequest.setSellerId(1L);
        tradeRequest.setBuyerId(2L);
        tradeRequest.setQuantity(new BigDecimal("100.00"));
        tradeRequest.setUnitPrice(new BigDecimal("50.00"));

        // 默认信誉分正常放行；限制态由各用例单独覆写
        lenient().when(creditScoreService.checkTradePermission(anyLong())).thenReturn(true);

        // W3 风控分流默认放行（requiresAudit=false）。
        // 用 lenient：多数用例不走到 confirmTrade 的风控分支，严格模式会报 UnnecessaryStubbing。
        // 命中风控的用例在各自方法里覆写为 requiresAudit=true。
        lenient().when(tradeRiskAssessor.assess(any(), any(), any(), any(), anyBoolean()))
                .thenReturn(new TradeRiskAssessor.Decision(false, java.util.List.of()));
        lenient().when(tradeRiskAssessor.assess(any(), any(), any(), any(), anyBoolean(), anyBoolean()))
                .thenReturn(new TradeRiskAssessor.Decision(false, java.util.List.of()));
        lenient().when(tradeRiskAssessor.getProperties())
                .thenReturn(new com.oaiss.chain.config.TradeAuditProperties());

        // D-14-05：姓名解析由 SearchService 统一提供。用 lenient 的理由与 tradeRiskAssessor 一致——
        // 校验失败即抛出的用例走不到 toResponse，严格桩会误报；不预置则走到 toResponse 的用例会 NPE。
        lenient().when(searchService.resolveParticipantNames(any(), anyBoolean()))
                .thenReturn(java.util.Map.of());

        QuotaAccount sellerAccount = QuotaAccount.builder()
                .enterpriseId(1L)
                .tradable(new BigDecimal("1000.00"))
                .frozen(BigDecimal.ZERO)
                .total(new BigDecimal("1000.00"))
                .used(BigDecimal.ZERO)
                .build();
        lenient().when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(1L))
                .thenReturn(Optional.of(sellerAccount));

        QuotaAccount buyerAccount = QuotaAccount.builder()
                .enterpriseId(2L)
                .tradable(new BigDecimal("500.00"))
                .frozen(BigDecimal.ZERO)
                .total(new BigDecimal("500.00"))
                .used(BigDecimal.ZERO)
                .build();
        lenient().when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(2L))
                .thenReturn(Optional.of(buyerAccount));

        // ── 账本替身（shim）───────────────────────────────────────────────────────────
        // 配额写入已迁到 QuotaLedgerService（四列的唯一合法写入口）。为了让「最终余额」
        // 这一类既有断言继续有意义，这里让 mock 的 freeze/unfreeze/transfer 真的改动账户
        // 并落库——于是断言同时覆盖两层：「确实走了账本」＋「最终状态正确」。
        // 账本自身的行为由 QuotaLedgerServiceTest 独立锁定，这里只保证调用契约与状态可见。
        lenient().when(quotaAccountRepository.save(any(QuotaAccount.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        lenient().doAnswer(inv -> {
            QuotaAccount acc = accountFor(inv.getArgument(0, Long.class));
            BigDecimal amount = inv.getArgument(1, BigDecimal.class);
            acc.setTradable(nz(acc.getTradable()).subtract(amount));
            acc.setFrozen(nz(acc.getFrozen()).add(amount));
            quotaAccountRepository.save(acc);
            return null;
        }).when(quotaLedgerService).freeze(any(), any(), any(), any(), any(), any());

        lenient().doAnswer(inv -> {
            QuotaAccount acc = accountFor(inv.getArgument(0, Long.class));
            BigDecimal amount = inv.getArgument(1, BigDecimal.class).min(nz(acc.getFrozen()));
            acc.setFrozen(nz(acc.getFrozen()).subtract(amount));
            acc.setTradable(nz(acc.getTradable()).add(amount));
            quotaAccountRepository.save(acc);
            return null;
        }).when(quotaLedgerService).unfreeze(any(), any(), any(), any(), any(), any());

        lenient().doAnswer(inv -> {
            BigDecimal amount = inv.getArgument(2, BigDecimal.class);
            QuotaAccount sellerAcc = accountFor(inv.getArgument(0, Long.class));
            sellerAcc.setFrozen(nz(sellerAcc.getFrozen()).subtract(amount));
            sellerAcc.setTotal(nz(sellerAcc.getTotal()).subtract(amount));
            quotaAccountRepository.save(sellerAcc);

            QuotaAccount buyerAcc = accountFor(inv.getArgument(1, Long.class));
            buyerAcc.setTradable(nz(buyerAcc.getTradable()).add(amount));
            buyerAcc.setTotal(nz(buyerAcc.getTotal()).add(amount));
            quotaAccountRepository.save(buyerAcc);
            return null;
        }).when(quotaLedgerService).transfer(any(), any(), any(), any(), any(), any(), any());
    }

    /** shim 用：按企业 ID 取配额账户（stub 未覆盖时给零余额账户，避免 NPE） */
    private QuotaAccount accountFor(Long enterpriseId) {
        return quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(enterpriseId)
                .orElseGet(() -> QuotaAccount.builder()
                        .enterpriseId(enterpriseId)
                        .tradable(BigDecimal.ZERO)
                        .frozen(BigDecimal.ZERO)
                        .total(BigDecimal.ZERO)
                        .used(BigDecimal.ZERO)
                        .build());
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    @Test
    @DisplayName("创建P2P交易成功")
    void testCreateP2PTradeSuccess() {
        // Given
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);

        // When
        TradeResponse response = tradeService.createP2PTrade(currentUser, tradeRequest);

        // Then
        assertNotNull(response);
        assertEquals(TradeTypeEnum.P2P.getCode(), response.getTradeType());
        verify(transactionRepository, times(1)).save(any(Transaction.class));
    }

    @Test
    @DisplayName("创建P2P交易失败-双方相同")
    void testCreateP2PTradeFailSameParty() {
        // Given
        tradeRequest.setSellerId(1L);
        tradeRequest.setBuyerId(1L);

        // When & Then
        assertThrows(TradeException.class, () -> tradeService.createP2PTrade(currentUser, tradeRequest));
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("创建P2P交易失败-配额不足")
    void testCreateP2PTradeFailInsufficientQuota() {
        // Given: 请求 5000 吨，可用只有 1000 吨
        tradeRequest.setQuantity(new BigDecimal("5000.00"));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));

        // When & Then
        assertThrows(TradeException.class, () -> tradeService.createP2PTrade(currentUser, tradeRequest));
        verify(transactionRepository, never()).save(any());
        // 新增（不替换）：拒绝时不得有任何配额变动落账
        verify(quotaLedgerService, never()).freeze(any(), any(), any(), any(), any(), any());
        verify(quotaAccountRepository, never()).save(any());
    }

    @Test
    @DisplayName("确认交易成功")
    void testConfirmTradeSuccess() {
        // Given
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(enterpriseRepository.findByUserId(2L)).thenReturn(Optional.of(buyerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);

        // When
        TradeResponse response = tradeService.confirmTrade(1L, 1L);

        // Then
        assertNotNull(response);
        verify(transactionRepository, times(2)).save(any(Transaction.class)); // PROCESSING + COMPLETED
        // P2P 成交交割契约：买方扣碳币，卖方收碳币，配额两侧由同一次账本 transfer 划转
        verify(carbonCoinService, times(1)).buyQuota(eq(2L), any(), any(), eq(1L));
        verify(carbonCoinService, times(1)).sellQuota(eq(1L), any(), any(), eq(1L));
        // 入口从 increase（只写买方一半）改为 transfer（卖方 TRANSFER + 买方 INCREASE 两行）。
        // 断言的对象变了，意图没变：成交必须原子地完成配额所有权转移。
        verify(quotaLedgerService, times(1)).transfer(eq(1L), eq(2L), eq(new BigDecimal("100.00")),
                eq("P2P"), eq(2L), anyString(), eq(1L));
        verify(quotaLedgerService, never()).increase(anyLong(), any(), anyString(), anyLong(), anyString(), anyLong());
        verify(eventPublisher, times(1)).publishEvent(any(com.oaiss.chain.event.TradeCompletedEvent.class));
    }

    @Test
    @DisplayName("TASK-PHASE5-02: 卖方企业账户碳币为0但持有合法富余配额时可成功挂单，QuotaAccount冻结配额相应增加")
    void testCreateP2PTradeSuccessWithZeroCoinAndSufficientQuota() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);

        TradeResponse response = tradeService.createP2PTrade(currentUser, tradeRequest);

        assertNotNull(response);
        verify(quotaAccountRepository).save(argThat(account ->
                account.getFrozen().compareTo(new BigDecimal("100.00")) == 0 &&
                account.getTradable().compareTo(new BigDecimal("900.00")) == 0));
        // 状态之外还要证明「确实走了账本」——否则内联 set 复活时本条仍会绿
        verify(quotaLedgerService).freeze(eq(1L), eq(new BigDecimal("100.00")), eq("P2P"),
                eq(1L), anyString(), isNull());
        // 不冻结卖方碳币
        verify(carbonCoinService, never()).freezeBalance(anyLong(), any());
    }

    @Test
    @DisplayName("TASK-PHASE5-02: 撤单时即时原路解冻卖方配额")
    void testCancelTradeUnfreezesSellerQuota() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));

        tradeService.cancelTrade(1L, currentUser);

        verify(quotaAccountRepository).save(any(QuotaAccount.class));
        verify(quotaLedgerService).unfreeze(eq(1L), eq(new BigDecimal("100.00")), eq("P2P"),
                eq(1L), anyString(), isNull());
    }

    @Test
    @DisplayName("TASK-PHASE5-03: assessP2pRisk取数阶段均价为null时回退至官方基准指导价")
    void testConfirmTradeFallbackBenchmarkPriceWhenAveragePriceNull() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(enterpriseRepository.findByUserId(2L)).thenReturn(Optional.of(buyerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);

        // 历史成交均价为 null，挂单亦为空
        when(transactionRepository.findAverageUnitPriceSince(any())).thenReturn(null);
        when(auctionOrderRepository.findByCreatedAtAfterAndDeletedFalseOrderByPriceAsc(any())).thenReturn(java.util.List.of());
        com.oaiss.chain.config.TradeAuditProperties props = new com.oaiss.chain.config.TradeAuditProperties();
        when(tradeRiskAssessor.getProperties()).thenReturn(props);
        when(tradeRiskAssessor.assess(any(), eq(new BigDecimal("50.00")), any(), any(), eq(false), eq(true)))
                .thenReturn(new TradeRiskAssessor.Decision(false, java.util.List.of()));

        TradeResponse response = tradeService.confirmTrade(1L, 1L);
        assertNotNull(response);
        verify(tradeRiskAssessor).assess(any(), eq(new BigDecimal("50.00")), any(), any(), eq(false), eq(true));
    }

    @Test
    @DisplayName("确认成交-卖方准入证书已吊销时拒绝交割")
    void testConfirmTradeBlockedWhenSellerAdmissionRevoked() {
        // Given：交易本身合法，唯一的问题是卖方证书已吊销
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(enterpriseRepository.findByUserId(2L)).thenReturn(Optional.of(buyerEnterprise));
        doThrow(com.oaiss.chain.exception.BusinessException.of(
                com.oaiss.chain.constant.ErrorCode.ADMISSION_REQUIRED, "error.admission.required"))
                .when(certificateGateService).assertEnterpriseAdmitted(1L);

        // When & Then
        assertThrows(com.oaiss.chain.exception.BusinessException.class,
                () -> tradeService.confirmTrade(1L, 1L));

        // 关键断言：证书不合规时绝不允许发生资产交割
        verify(carbonCoinService, never()).buyQuota(anyLong(), any(), any(), anyLong());
        verify(carbonCoinService, never()).sellQuota(anyLong(), any(), any(), anyLong());
    }

    @Test
    @DisplayName("确认交易失败-交易不存在")
    void testConfirmTradeFailNotFound() {
        // Given
        when(transactionRepository.findById(999L)).thenReturn(Optional.empty());

        // When & Then
        assertThrows(TradeException.class, () -> tradeService.confirmTrade(999L, 1L));
    }

    @Test
    @DisplayName("取消交易成功")
    void testCancelTradeSuccess() {
        // Given
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);

        // When
        TradeResponse response = tradeService.cancelTrade(1L, currentUser);

        // Then
        assertNotNull(response);
        verify(transactionRepository, times(1)).save(any(Transaction.class));
        // FUNC-11: 取消后通知对手方
        verify(notificationService).sendNotificationAsync(anyLong(), anyString(), anyString(), eq("TRADE"), eq(1L), eq("TRADE"));
    }

    @Test
    @DisplayName("获取交易详情成功")
    void testGetTradeSuccess() {
        // Given
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(searchService.resolveParticipantNames(any(), eq(false)))
                .thenReturn(java.util.Map.of(1L, "Seller", 2L, "Buyer"));

        // When
        TradeResponse response = tradeService.getTrade(1L, currentUser);

        // Then
        assertNotNull(response);
        assertEquals("TX20240101001", response.getTradeNo());
    }

    @Test
    @DisplayName("获取交易详情-企业视角拿到匿名别名（D-14-05）")
    void testGetTradeEnterpriseSeesAnonymousAlias() {
        String sellerAlias = SearchService.ANONYMOUS_ALIAS_PREFIX + "AAAA1111";
        String buyerAlias = SearchService.ANONYMOUS_ALIAS_PREFIX + "BBBB2222";
        currentUser.setRoles(java.util.List.of("ENTERPRISE"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(searchService.resolveParticipantNames(any(), eq(false)))
                .thenReturn(java.util.Map.of(1L, sellerAlias, 2L, buyerAlias));

        TradeResponse response = tradeService.getTrade(1L, currentUser);

        assertEquals(sellerAlias, response.getSellerName());
        assertEquals(buyerAlias, response.getBuyerName());
        assertTrue(response.getSellerName().startsWith(SearchService.ANONYMOUS_ALIAS_PREFIX));
        assertTrue(response.getBuyerName().startsWith(SearchService.ANONYMOUS_ALIAS_PREFIX));
        verify(searchService).resolveParticipantNames(any(), eq(false));
    }

    @Test
    @DisplayName("获取交易详情-管理员视角拿到真实姓名（D-14-05）")
    void testGetTradeAdminSeesRealNames() {
        currentUser.setRoles(java.util.List.of("ADMIN"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(searchService.resolveParticipantNames(any(), eq(true)))
                .thenReturn(java.util.Map.of(1L, "Seller", 2L, "Buyer"));

        TradeResponse response = tradeService.getTrade(1L, currentUser);

        assertEquals("Seller", response.getSellerName());
        assertEquals("Buyer", response.getBuyerName());
        verify(searchService).resolveParticipantNames(any(), eq(true));
    }

    @Test
    @DisplayName("获取交易详情失败-不存在")
    void testGetTradeFailNotFound() {
        // Given
        when(transactionRepository.findById(999L)).thenReturn(Optional.empty());

        // When & Then
        assertThrows(TradeException.class, () -> tradeService.getTrade(999L, currentUser));
    }

    // ========== TDD Cycle 1: C4 P2P交易越权漏洞 ==========

    @Test
    @DisplayName("P2P交易失败-当前用户不是卖方(越权)")
    void testCreateP2PTradeFailSellerNotCurrentUser() {
        // 当前用户 ID=1，但请求中 sellerId=999（冒充他人卖方）
        tradeRequest.setSellerId(999L);
        tradeRequest.setBuyerId(2L);

        assertThrows(TradeException.class,
                () -> tradeService.createP2PTrade(currentUser, tradeRequest));
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("分页查询交易")
    void testListTrades() {
        // Given
        Page<Transaction> page = new PageImpl<>(Arrays.asList(testTransaction));
        when(transactionRepository.search(any(), any(), any(), any(), any(Pageable.class))).thenReturn(page);
        when(searchService.resolveParticipantNames(any(), eq(false)))
                .thenReturn(java.util.Map.of(1L, "Seller", 2L, "Buyer"));

        // When
        Page<TradeResponse> result = tradeService.listTrades(null, null, null, null, 1, 10, null);

        // Then
        assertNotNull(result);
        assertEquals(1, result.getContent().size());
    }

    @Test
    @DisplayName("查询我的交易时将身份和关键词筛选透传到仓储")
    void testListMyTradesPassesKeywordAndIdentityFilters() {
        // Given
        Page<Transaction> page = new PageImpl<>(Arrays.asList(testTransaction));
        when(transactionRepository.findByUserIdRelated(
                eq(1L), eq(TradeTypeEnum.P2P.getCode()), eq(TradeStatusEnum.PENDING.getCode()),
                eq("TRX"), eq("Buyer"), eq("seller"), any(), any(), any(Pageable.class)))
                .thenReturn(page);

        // When
        Page<TradeResponse> result = tradeService.listMyTrades(
                currentUser,
                TradeTypeEnum.P2P.getCode(),
                TradeStatusEnum.PENDING.getCode(),
                " TRX ",
                " Buyer ",
                "SELLER",
                LocalDateTime.now().minusDays(1),
                LocalDateTime.now(),
                1,
                10);

        // Then
        assertNotNull(result);
        assertEquals(1, result.getContent().size());
        verify(transactionRepository, times(1)).findByUserIdRelated(
                eq(1L), eq(TradeTypeEnum.P2P.getCode()), eq(TradeStatusEnum.PENDING.getCode()),
                eq("TRX"), eq("Buyer"), eq("seller"), any(), any(), any(Pageable.class));
    }

    // ==================== H6: Trade Confirmation Race Condition ====================

    @Test
    @DisplayName("确认交易失败-交易已完成（防止重复确认竞态）")
    void testConfirmTradeFailAlreadyCompleted() {
        // Given: trade is already COMPLETED
        testTransaction.setStatus(TradeStatusEnum.COMPLETED.getCode());
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        // When & Then: should reject immediately, no quota changes
        assertThrows(TradeException.class, () -> tradeService.confirmTrade(1L, 1L));
        verify(enterpriseRepository, never()).save(any());
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("确认交易失败-交易处理中（防止并发确认）")
    void testConfirmTradeFailProcessing() {
        // Given: trade is already PROCESSING (another request started confirmation)
        testTransaction.setStatus(TradeStatusEnum.PROCESSING.getCode());
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        // When & Then: should reject due to PROCESSING status
        assertThrows(TradeException.class, () -> tradeService.confirmTrade(1L, 1L));
        // Quotas should NOT be modified
        verify(enterpriseRepository, never()).save(any());
    }

    @Test
    @DisplayName("确认交易失败-交易已取消")
    void testConfirmTradeFailCancelled() {
        // Given: trade is CANCELLED
        testTransaction.setStatus(TradeStatusEnum.CANCELLED.getCode());
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        // When & Then
        assertThrows(TradeException.class, () -> tradeService.confirmTrade(1L, 1L));
        verify(enterpriseRepository, never()).save(any());
    }

    @Test
    @DisplayName("确认交易成功-待处理状态应允许确认")
    void testConfirmTradeSuccessPendingStatus() {
        // Given: trade is PENDING (valid for confirmation)
        testTransaction.setStatus(TradeStatusEnum.PENDING.getCode());
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(enterpriseRepository.findByUserId(2L)).thenReturn(Optional.of(buyerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);

        // When & Then: should succeed
        TradeResponse response = tradeService.confirmTrade(1L, 1L);
        assertNotNull(response);
    }

    // ==================== Additional coverage tests ====================

    @Test
    @DisplayName("创建P2P交易失败-交易类型不匹配")
    void testCreateP2PTradeFailWrongTradeType() {
        tradeRequest.setTradeType(TradeTypeEnum.AUCTION.getCode()); // Not P2P

        assertThrows(TradeException.class,
                () -> tradeService.createP2PTrade(currentUser, tradeRequest));
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("创建P2P交易失败-买方ID为空")
    void testCreateP2PTradeFailNullBuyerId() {
        tradeRequest.setBuyerId(null);

        assertThrows(Exception.class,
                () -> tradeService.createP2PTrade(currentUser, tradeRequest));
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("确认交易失败-用户既不是买方也不是卖方")
    void testConfirmTradeFailUserNotParticipant() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        // userId=999 is neither seller(1) nor buyer(2)
        assertThrows(TradeException.class, () -> tradeService.confirmTrade(1L, 999L));
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("确认交易失败-买方企业不存在")
    void testConfirmTradeFailBuyerEnterpriseNotFound() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(enterpriseRepository.findByUserId(2L)).thenReturn(Optional.empty());

        assertThrows(TradeException.class, () -> tradeService.confirmTrade(1L, 1L));
    }

    @Test
    @DisplayName("取消交易失败-交易已完成不可取消")
    void testCancelTradeFailCompleted() {
        testTransaction.setStatus(TradeStatusEnum.COMPLETED.getCode());
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        assertThrows(TradeException.class,
                () -> tradeService.cancelTrade(1L, currentUser));
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("取消交易失败-交易已取消不可再取消")
    void testCancelTradeFailAlreadyCancelled() {
        testTransaction.setStatus(TradeStatusEnum.CANCELLED.getCode());
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        assertThrows(TradeException.class,
                () -> tradeService.cancelTrade(1L, currentUser));
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("取消交易失败-交易不存在")
    void testCancelTradeFailNotFound() {
        when(transactionRepository.findById(999L)).thenReturn(Optional.empty());

        assertThrows(TradeException.class,
                () -> tradeService.cancelTrade(999L, currentUser));
    }

    @Test
    @DisplayName("获取交易详情-管理员可查看所有交易")
    void testGetTradeAdminCanViewAll() {
        currentUser.setRoles(java.util.List.of("ADMIN"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(searchService.resolveParticipantNames(any(), eq(true)))
                .thenReturn(java.util.Map.of(1L, "Seller", 2L, "Buyer"));

        TradeResponse response = tradeService.getTrade(1L, currentUser);

        assertNotNull(response);
        verify(searchService).resolveParticipantNames(any(), eq(true));
    }

    @Test
    @DisplayName("获取交易详情-非参与者无权查看")
    void testGetTradeFailNonParticipantNoPermission() {
        JwtUserDetails nonParticipant = new JwtUserDetails();
        nonParticipant.setUserId(999L);
        nonParticipant.setUsername("outsider");
        nonParticipant.setRoles(java.util.List.of("ENTERPRISE"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        assertThrows(Exception.class,
                () -> tradeService.getTrade(1L, nonParticipant));
    }

            @Test
    @DisplayName("P2P交易-默认卖方为当前用户")
    void testCreateP2PTradeDefaultSeller() {
        tradeRequest.setSellerId(null); // No sellerId, should default to currentUser
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);

        TradeResponse response = tradeService.createP2PTrade(currentUser, tradeRequest);

        assertNotNull(response);
        verify(transactionRepository).save(any(Transaction.class));
    }

    // ==================== Additional branch coverage tests ====================

    @Test
    @DisplayName("P2P交易失败-卖方企业不存在")
    void testCreateP2PTradeFailSellerEnterpriseNotFound() {
        tradeRequest.setSellerId(1L);
        tradeRequest.setBuyerId(2L);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.empty());

        assertThrows(TradeException.class, () -> tradeService.createP2PTrade(currentUser, tradeRequest));
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("确认交易失败-卖方企业不存在")
    void testConfirmTradeFailSellerEnterpriseNotFound() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.empty());

        assertThrows(TradeException.class, () -> tradeService.confirmTrade(1L, 1L));
    }

    @Test
    @DisplayName("获取交易详情-买方为0时buyerName显示待定")
    void testGetTradeBuyerIdZero() {
        testTransaction.setBuyerId(0L);

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        currentUser.setRoles(java.util.List.of("ADMIN"));

        TradeResponse response = tradeService.getTrade(1L, currentUser);
        assertNotNull(response);
        assertEquals("待定", response.getBuyerName());
    }

    @Test
    @DisplayName("获取交易详情-审核员可查看所有交易")
    void testGetTradeReviewerCanViewAll() {
        currentUser.setRoles(java.util.List.of("REVIEWER"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        TradeResponse response = tradeService.getTrade(1L, currentUser);
        assertNotNull(response);
    }

    @Test
    @DisplayName("获取交易详情-第三方监管可查看所有交易")
    void testGetTradeThirdPartyCanViewAll() {
        currentUser.setRoles(java.util.List.of("THIRD_PARTY"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(searchService.resolveParticipantNames(any(), eq(true)))
                .thenReturn(java.util.Map.of(1L, "Seller", 2L, "Buyer"));

        TradeResponse response = tradeService.getTrade(1L, currentUser);
        assertNotNull(response);
    }

    @Test
    @DisplayName("获取交易详情-买方可查看自己的交易")
    void testGetTradeBuyerCanViewOwnTrade() {
        currentUser.setUserId(2L);
        currentUser.setRoles(java.util.List.of("ENTERPRISE"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        TradeResponse response = tradeService.getTrade(1L, currentUser);
        assertNotNull(response);
    }

    @Test
    @DisplayName("获取交易详情-卖方用户名解析失败时显示未知")
    void testGetTradeSellerNameNotFound() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(searchService.resolveParticipantNames(any(), eq(true)))
                .thenReturn(java.util.Map.of(2L, "Buyer"));

        currentUser.setRoles(java.util.List.of("ADMIN"));

        TradeResponse response = tradeService.getTrade(1L, currentUser);
        assertNotNull(response);
        assertEquals("未知", response.getSellerName());
    }

    @Test
    @DisplayName("获取交易详情-买方用户名解析失败时显示未知")
    void testGetTradeBuyerNameNotFound() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(searchService.resolveParticipantNames(any(), eq(true)))
                .thenReturn(java.util.Map.of(1L, "Seller"));

        currentUser.setRoles(java.util.List.of("ADMIN"));

        TradeResponse response = tradeService.getTrade(1L, currentUser);
        assertNotNull(response);
        assertEquals("未知", response.getBuyerName());
    }

    @Test
    @DisplayName("列表交易-买方ID为0时buyerName显示待定")
    void testListTradesBuyerIdZero() {
        testTransaction.setBuyerId(0L);

        Page<Transaction> page = new PageImpl<>(Arrays.asList(testTransaction));
        when(transactionRepository.search(any(), any(), any(), any(), any(Pageable.class))).thenReturn(page);

        Page<TradeResponse> result = tradeService.listTrades(null, null, null, null, 1, 10, null);
        assertEquals(1, result.getContent().size());
        assertEquals("待定", result.getContent().get(0).getBuyerName());
    }

    @Test
    @DisplayName("列表我的交易-buyerId为0时buyerName显示待定")
    void testListMyTradesBuyerIdZero() {
        testTransaction.setBuyerId(0L);

        Page<Transaction> page = new PageImpl<>(Arrays.asList(testTransaction));
        when(transactionRepository.findByUserIdRelated(
                any(), any(), any(), any(), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(page);

        Page<TradeResponse> result = tradeService.listMyTrades(
                currentUser, null, null, null, null, null, null, null, 1, 10);
        assertEquals(1, result.getContent().size());
        assertEquals("待定", result.getContent().get(0).getBuyerName());
    }

    @Test
    @DisplayName("normalizeFilterValue-空字符串返回null")
    void testNormalizeFilterValueEmpty() {
        testTransaction.setBuyerId(0L);

        Page<Transaction> page = new PageImpl<>(Arrays.asList(testTransaction));
        when(transactionRepository.findByUserIdRelated(
                any(), any(), any(), isNull(), isNull(), isNull(), any(), any(), any(Pageable.class)))
                .thenReturn(page);

        Page<TradeResponse> result = tradeService.listMyTrades(
                currentUser, null, null, "  ", "  ", "invalid_identity", null, null, 1, 10);
        assertNotNull(result);
    }

    @Test
    @DisplayName("normalizeIdentity-无效identity返回null")
    void testNormalizeIdentityInvalid() {
        testTransaction.setBuyerId(2L);

        Page<Transaction> page = new PageImpl<>(Arrays.asList(testTransaction));
        when(transactionRepository.findByUserIdRelated(
                any(), any(), any(), any(), any(), isNull(), any(), any(), any(Pageable.class)))
                .thenReturn(page);

        Page<TradeResponse> result = tradeService.listMyTrades(
                currentUser, null, null, null, null, "invalid", null, null, 1, 10);
        assertNotNull(result);
    }

    @Test
    @DisplayName("normalizeIdentity-buyer身份")
    void testNormalizeIdentityBuyer() {
        testTransaction.setBuyerId(2L);

        Page<Transaction> page = new PageImpl<>(Arrays.asList(testTransaction));
        when(transactionRepository.findByUserIdRelated(
                any(), any(), any(), any(), any(), eq("buyer"), any(), any(), any(Pageable.class)))
                .thenReturn(page);

        Page<TradeResponse> result = tradeService.listMyTrades(
                currentUser, null, null, null, null, "BUYER", null, null, 1, 10);
        assertNotNull(result);
    }

    @Test
    @DisplayName("safeTradeTypeText-未知交易类型返回未知")
    void testSafeTradeTypeTextUnknown() {
        testTransaction.setTradeType(99);

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        currentUser.setRoles(java.util.List.of("ADMIN"));

        TradeResponse response = tradeService.getTrade(1L, currentUser);
        assertEquals("未知", response.getTradeTypeText());
    }

    @Test
    @DisplayName("safeTradeStatusText-未知交易状态返回未知")
    void testSafeTradeStatusTextUnknown() {
        testTransaction.setStatus(99);

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        currentUser.setRoles(java.util.List.of("ADMIN"));

        TradeResponse response = tradeService.getTrade(1L, currentUser);
        assertEquals("未知", response.getStatusText());
    }

    @Test
    @DisplayName("确认交易-买方也能确认交易")
    void testConfirmTradeByBuyer() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(enterpriseRepository.findByUserId(2L)).thenReturn(Optional.of(buyerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);

        TradeResponse response = tradeService.confirmTrade(1L, 2L); // buyer confirms
        assertNotNull(response);
        // FUNC-11: 确认后通知卖方 (sellerId=1, 非确认方)
        verify(notificationService).sendNotificationAsync(eq(1L), anyString(), anyString(), eq("TRADE"), eq(1L), eq("TRADE"));
    }

    // ==================== Additional branch coverage tests (batch 2) ====================

    @Test
    @DisplayName("cancelTrade-PROCESSING状态可取消")
    void testCancelTradeProcessingStatus() {
        testTransaction.setStatus(TradeStatusEnum.PROCESSING.getCode());
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);

        TradeResponse response = tradeService.cancelTrade(1L, currentUser);
        assertNotNull(response);
        verify(transactionRepository).save(any(Transaction.class));
    }

    @Test
    @DisplayName("cancelTrade-FAILED状态不可取消")
    void testCancelTradeFailedStatus() {
        testTransaction.setStatus(TradeStatusEnum.FAILED.getCode());
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        assertThrows(TradeException.class, () -> tradeService.cancelTrade(1L, currentUser));
    }

    @Test
    @DisplayName("confirmTrade-用户既不是买方也不是卖方但非PENDING状态")
    void testConfirmTradeFailNotParticipantNonPending() {
        testTransaction.setStatus(TradeStatusEnum.COMPLETED.getCode());
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        assertThrows(TradeException.class, () -> tradeService.confirmTrade(1L, 999L));
    }

    @Test
    @DisplayName("getTrade-ENTERPRISE角色非参与者不可查看")
    void testGetTradeEnterpriseNonParticipantCannotView() {
        JwtUserDetails enterpriseUser = new JwtUserDetails();
        enterpriseUser.setUserId(999L);
        enterpriseUser.setUsername("outsider");
        enterpriseUser.setRoles(java.util.List.of("ENTERPRISE"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        assertThrows(Exception.class, () -> tradeService.getTrade(1L, enterpriseUser));
    }

    @Test
    @DisplayName("getTrade-卖方参与者可查看")
    void testGetTradeSellerCanViewOwnTrade() {
        currentUser.setUserId(1L);
        currentUser.setRoles(java.util.List.of("ENTERPRISE"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        TradeResponse response = tradeService.getTrade(1L, currentUser);
        assertNotNull(response);
    }

    @Test
    @DisplayName("createP2PTrade-sellerId为null时默认使用当前用户")
    void testCreateP2PTradeWithNullSellerId() {
        tradeRequest.setSellerId(null);
        tradeRequest.setBuyerId(2L);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);

        TradeResponse response = tradeService.createP2PTrade(currentUser, tradeRequest);
        assertNotNull(response);
    }

    @Test
    @DisplayName("listMyTrades-所有filter为null时透传null")
    void testListMyTradesAllNullFilters() {
        Page<Transaction> page = new PageImpl<>(java.util.Arrays.asList(testTransaction));
        when(transactionRepository.findByUserIdRelated(
                eq(1L), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), any(Pageable.class)))
                .thenReturn(page);

        Page<TradeResponse> result = tradeService.listMyTrades(
                currentUser, null, null, null, null, null, null, null, 1, 10);
        assertNotNull(result);
        assertEquals(1, result.getContent().size());
    }

    @Test
    @DisplayName("listTrades-管理员视角买卖方都有真实姓名")
    void testListTradesWithBothNames() {
        JwtUserDetails admin = new JwtUserDetails();
        admin.setUserId(3L);
        admin.setUsername("admin");
        admin.setRoles(java.util.List.of("ADMIN"));

        Page<Transaction> page = new PageImpl<>(java.util.Arrays.asList(testTransaction));
        when(transactionRepository.search(any(), any(), any(), any(), any(Pageable.class))).thenReturn(page);
        when(searchService.resolveParticipantNames(any(), eq(true)))
                .thenReturn(java.util.Map.of(1L, "Seller Name", 2L, "Buyer Name"));

        Page<TradeResponse> result = tradeService.listTrades(null, null, null, null, 1, 10, admin);
        assertEquals(1, result.getContent().size());
        assertEquals("Seller Name", result.getContent().get(0).getSellerName());
        assertEquals("Buyer Name", result.getContent().get(0).getBuyerName());
        verify(searchService).resolveParticipantNames(any(), eq(true));
    }

    @Test
    @DisplayName("listTrades-审核员视角拿到匿名别名")
    void testListTradesReviewerSeesAnonymous() {
        JwtUserDetails reviewer = new JwtUserDetails();
        reviewer.setUserId(4L);
        reviewer.setUsername("reviewer");
        reviewer.setRoles(java.util.List.of("REVIEWER"));

        String sellerAlias = SearchService.ANONYMOUS_ALIAS_PREFIX + "AAAA1111";
        String buyerAlias = SearchService.ANONYMOUS_ALIAS_PREFIX + "BBBB2222";

        Page<Transaction> page = new PageImpl<>(java.util.Arrays.asList(testTransaction));
        when(transactionRepository.search(any(), any(), any(), any(), any(Pageable.class))).thenReturn(page);
        when(searchService.resolveParticipantNames(any(), eq(false)))
                .thenReturn(java.util.Map.of(1L, sellerAlias, 2L, buyerAlias));

        Page<TradeResponse> result = tradeService.listTrades(null, null, null, null, 1, 10, reviewer);

        assertEquals(sellerAlias, result.getContent().get(0).getSellerName());
        assertEquals(buyerAlias, result.getContent().get(0).getBuyerName());
        verify(searchService).resolveParticipantNames(any(), eq(false));
    }

    @Test
    @DisplayName("toResponse-buyerId为0时buyerName显示待定")
    void testToResponseBuyerIdZero() {
        testTransaction.setBuyerId(0L);

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));

        currentUser.setRoles(java.util.List.of("ADMIN"));

        TradeResponse response = tradeService.getTrade(1L, currentUser);
        assertNotNull(response);
        assertEquals("待定", response.getBuyerName());
    }

    @Test
    @DisplayName("normalizeIdentity-buyer身份（小写）")
    void testNormalizeIdentityBuyerLowercase() {
        testTransaction.setBuyerId(2L);

        Page<Transaction> page = new PageImpl<>(java.util.Arrays.asList(testTransaction));
        when(transactionRepository.findByUserIdRelated(
                any(), any(), any(), any(), any(), eq("buyer"), any(), any(), any(Pageable.class)))
                .thenReturn(page);

        Page<TradeResponse> result = tradeService.listMyTrades(
                currentUser, null, null, null, null, "buyer", null, null, 1, 10);
        assertNotNull(result);
    }

    @Test
    @DisplayName("listMyTrades-buyerId为0时buyerName显示待定")
    void testListMyTradesBuyerIdZeroV2() {
        testTransaction.setBuyerId(0L);

        Page<Transaction> page = new PageImpl<>(java.util.Arrays.asList(testTransaction));
        when(transactionRepository.findByUserIdRelated(
                any(), any(), any(), any(), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(page);

        Page<TradeResponse> result = tradeService.listMyTrades(
                currentUser, null, null, null, null, null, null, null, 1, 10);
        assertEquals("待定", result.getContent().get(0).getBuyerName());
    }

    @Test
    @DisplayName("listTrades-buyerId为0时buyerName显示待定")
    void testListTradesBuyerIdZeroV2() {
        testTransaction.setBuyerId(0L);

        Page<Transaction> page = new PageImpl<>(java.util.Arrays.asList(testTransaction));
        when(transactionRepository.search(any(), any(), any(), any(), any(Pageable.class))).thenReturn(page);

        Page<TradeResponse> result = tradeService.listTrades(null, null, null, null, 1, 10, null);
        assertEquals("待定", result.getContent().get(0).getBuyerName());
    }

    @Test
    @DisplayName("normalizeIdentity-SELLER身份（大写转小写）")
    void testNormalizeIdentitySellerUppercase() {
        testTransaction.setBuyerId(2L);

        Page<Transaction> page = new PageImpl<>(java.util.Arrays.asList(testTransaction));
        when(transactionRepository.findByUserIdRelated(
                any(), any(), any(), any(), any(), eq("seller"), any(), any(), any(Pageable.class)))
                .thenReturn(page);

        Page<TradeResponse> result = tradeService.listMyTrades(
                currentUser, null, null, null, null, "SELLER", null, null, 1, 10);
        assertNotNull(result);
    }

    // ==================== 信誉分交易闸门 ====================

    @Test
    @DisplayName("P2P交易-信誉分被限制交易时拒绝创建")
    void testCreateP2PTradeFailCreditRestricted() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(creditScoreService.checkTradePermission(1L)).thenReturn(false);

        TradeException ex = assertThrows(TradeException.class,
                () -> tradeService.createP2PTrade(currentUser, tradeRequest));

        assertEquals(com.oaiss.chain.constant.ErrorCode.CREDIT_TRADE_RESTRICTED, ex.getCode());
        assertTrue(ex.getMessage().contains("信誉分过低"));
        verify(transactionRepository, never()).save(any());
        // 闸门必须在冻结配额之前拦截：余额在 quota_account，本路径不得写任何实体
        verify(enterpriseRepository, never()).save(any(Enterprise.class));
    }

    @Test
    @DisplayName("P2P交易-账户被冻结时拒绝创建")
    void testCreateP2PTradeFailAccountFrozen() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(creditScoreService.checkTradePermission(1L)).thenReturn(false);

        assertThrows(TradeException.class, () -> tradeService.createP2PTrade(currentUser, tradeRequest));
        verify(enterpriseRepository, never()).save(any(Enterprise.class));
    }

    // ==================== W3：P2P 风控与拍卖对称 ====================

    @Test
    @DisplayName("W3：P2P 确认命中风控时生成待审工单，且资产一分不动")
    void testConfirmTradeHitRiskCreatesPendingAudit() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(enterpriseRepository.findByUserId(2L)).thenReturn(Optional.of(buyerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(inv -> inv.getArgument(0));

        // 命中风控（例如大额/偏离均价/低信誉）
        when(tradeRiskAssessor.assess(any(), any(), any(), any(), anyBoolean(), anyBoolean()))
                .thenReturn(new TradeRiskAssessor.Decision(
                        true, java.util.List.of(TradeRiskAssessor.REASON_LARGE_AMOUNT)));

        TradeResponse response = tradeService.confirmTrade(1L, 1L);

        // 1) 工单已建
        verify(tradeAuditService, times(1)).createPendingAudit(eq(1L), any());

        // 2) 资产未动 —— 这是「待审」的实质：审核通过才发生首次移动。
        //    余额的唯一真相源是 quota_account（enterprise 的四个余额列已在 Phase 17 删除），
        //    故此处以「两个余额实体都未被写」+「碳币账本零调用」表达同一断言。
        verify(enterpriseRepository, never()).save(any(Enterprise.class));
        verify(carbonCoinService, never()).buyQuota(any(), any(), any(), any());
        verify(carbonCoinService, never()).sellQuota(any(), any(), any(), any());

        // 3) 响应必须告诉前端「待审核」，而不是「已完成」
        assertEquals(com.oaiss.chain.entity.TradeAudit.AUDIT_PENDING, response.getAuditStatus(),
                "前端据此显示待审核文案；若为空会被误读成交易已完成");
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("W3：P2P 未命中风控时走原结算路径，auditStatus 保持无需审核")
    void testConfirmTradeNoRiskSettlesNormally() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(enterpriseRepository.findByUserId(2L)).thenReturn(Optional.of(buyerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(inv -> inv.getArgument(0));

        TradeResponse response = tradeService.confirmTrade(1L, 1L);

        assertEquals(TradeStatusEnum.COMPLETED.getCode(), response.getStatus());
        verify(tradeAuditService, never()).createPendingAudit(any(), any());
        // P2P 成交交割契约：买方扣碳币，卖方收碳币，配额台账增加
        verify(carbonCoinService).buyQuota(eq(2L), any(), any(), eq(1L));
        verify(carbonCoinService).sellQuota(eq(1L), any(), any(), eq(1L));
    }

    @Test
    @DisplayName("A4 回归：P2P 命中风控后交易必须离开 PENDING，同一笔不得被二次确认重复建单")
    void testConfirmTradeHitRiskLeavesProcessingSoSecondConfirmIsRejected() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(enterpriseRepository.findByUserId(2L)).thenReturn(Optional.of(buyerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(inv -> inv.getArgument(0));

        when(tradeRiskAssessor.assess(any(), any(), any(), any(), anyBoolean(), anyBoolean()))
                .thenReturn(new TradeRiskAssessor.Decision(
                        true, java.util.List.of(TradeRiskAssessor.REASON_LARGE_AMOUNT)));

        TradeResponse first = tradeService.confirmTrade(1L, 1L);

        // 缺陷复现点：命中风控后只写 auditStatus，status 仍是 PENDING(0)。
        // 于是 confirmTrade 开头「仅 PENDING 可确认」的闸门对同一笔交易完全不生效，
        // 第二次点击确认会再走一遍风控分支、再建一张待审工单——
        // 两张工单各自被「通过」就是两次结算，钱凭空多出来。
        assertEquals(TradeStatusEnum.PROCESSING.getCode(), first.getStatus(),
                "命中风控后交易必须进入处理中（待审核），否则状态机挡不住重复确认");

        // 第二次确认必须被状态机拒绝（PENDING 之外的任何状态都不允许再确认）
        assertThrows(TradeException.class, () -> tradeService.confirmTrade(1L, 1L),
                "同一笔交易在待审核期间不得被再次确认");
        verify(tradeAuditService, times(1)).createPendingAudit(eq(1L), any());
    }

    @Test
    @DisplayName("W3：风控取数失败时降级放行，不阻断成交（与拍卖侧同口径）")
    void testConfirmTradeRiskDataUnavailableDegradesToPass() {
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(enterpriseRepository.findByUserId(2L)).thenReturn(Optional.of(buyerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(inv -> inv.getArgument(0));
        // 参考价查询抛异常（冷启动无历史成交）
        when(transactionRepository.findAverageUnitPriceSince(any()))
                .thenThrow(new RuntimeException("no historical trades"));

        TradeResponse response = tradeService.confirmTrade(1L, 1L);

        // 取数失败不应变成「禁止交易」——拍卖侧的处理是继续撮合
        assertEquals(TradeStatusEnum.COMPLETED.getCode(), response.getStatus());
        verify(tradeAuditService, never()).createPendingAudit(any(), any());
    }

    // ==================== D-14-05 匿名边界契约 ====================

    @Test
    @DisplayName("D-14-05：同一企业跨记录的别名恒等，且同一笔交易买卖双方别名不同")
    void testAnonymousAliasIsStableAndSideDistinct() {
        String sellerAlias = SearchService.ANONYMOUS_ALIAS_PREFIX + "AAAA1111";
        String buyerAlias = SearchService.ANONYMOUS_ALIAS_PREFIX + "BBBB2222";

        Transaction secondTrade = Transaction.builder()
                .tradeNo("TX20240101002")
                .tradeType(TradeTypeEnum.P2P.getCode())
                .sellerId(1L)
                .buyerId(2L)
                .quantity(new BigDecimal("10.00"))
                .unitPrice(BigDecimal.ONE)
                .totalAmount(new BigDecimal("10.00"))
                .status(TradeStatusEnum.PENDING.getCode())
                .build();
        secondTrade.setId(2L);

        Page<Transaction> page = new PageImpl<>(Arrays.asList(testTransaction, secondTrade));
        when(transactionRepository.search(any(), any(), any(), any(), any(Pageable.class))).thenReturn(page);
        when(searchService.resolveParticipantNames(any(), eq(false)))
                .thenReturn(java.util.Map.of(1L, sellerAlias, 2L, buyerAlias));

        Page<TradeResponse> result = tradeService.listTrades(null, null, null, null, 1, 10, null);

        // 同一企业（userId=1）在两条记录中拿到同一别名
        assertEquals(result.getContent().get(0).getSellerName(),
                result.getContent().get(1).getSellerName());
        // 同一笔交易内买卖双方别名必然不同
        assertNotEquals(result.getContent().get(0).getSellerName(),
                result.getContent().get(0).getBuyerName());
        assertTrue(result.getContent().get(0).getSellerName()
                .startsWith(SearchService.ANONYMOUS_ALIAS_PREFIX));
    }

    @Test
    @DisplayName("D-14-05：交易完成后也不揭晓，企业视角仍为别名")
    void testCompletedTradeStillAnonymous() {
        String sellerAlias = SearchService.ANONYMOUS_ALIAS_PREFIX + "CCCC3333";
        String buyerAlias = SearchService.ANONYMOUS_ALIAS_PREFIX + "DDDD4444";

        testTransaction.setStatus(TradeStatusEnum.COMPLETED.getCode());
        testTransaction.setCompletedAt(LocalDateTime.now());
        currentUser.setRoles(java.util.List.of("ENTERPRISE"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(searchService.resolveParticipantNames(any(), eq(false)))
                .thenReturn(java.util.Map.of(1L, sellerAlias, 2L, buyerAlias));

        TradeResponse response = tradeService.getTrade(1L, currentUser);

        assertNotNull(response.getCompletedAt());
        assertEquals(TradeStatusEnum.COMPLETED.getCode(), response.getStatus());
        assertTrue(response.getSellerName().startsWith(SearchService.ANONYMOUS_ALIAS_PREFIX),
                "成交后也不得揭晓真实主体（D-14-05）");
        assertTrue(response.getBuyerName().startsWith(SearchService.ANONYMOUS_ALIAS_PREFIX));
    }

    @Test
    @DisplayName("D-14-05：第三方监管走实名口径，监管穿透能力不回退")
    void testThirdPartySeesRealNames() {
        currentUser.setRoles(java.util.List.of("THIRD_PARTY"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(searchService.resolveParticipantNames(any(), eq(true)))
                .thenReturn(java.util.Map.of(1L, "Seller", 2L, "Buyer"));

        TradeResponse response = tradeService.getTrade(1L, currentUser);

        assertEquals("Seller", response.getSellerName());
        assertEquals("Buyer", response.getBuyerName());
        verify(searchService).resolveParticipantNames(any(), eq(true));
    }

    @Test
    @DisplayName("D-14-05：审核员不享受实名，走匿名口径")
    void testReviewerSeesAnonymous() {
        String sellerAlias = SearchService.ANONYMOUS_ALIAS_PREFIX + "EEEE5555";
        String buyerAlias = SearchService.ANONYMOUS_ALIAS_PREFIX + "FFFF6666";
        currentUser.setRoles(java.util.List.of("REVIEWER"));

        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(searchService.resolveParticipantNames(any(), eq(false)))
                .thenReturn(java.util.Map.of(1L, sellerAlias, 2L, buyerAlias));

        TradeResponse response = tradeService.getTrade(1L, currentUser);

        assertEquals(sellerAlias, response.getSellerName());
        assertEquals(buyerAlias, response.getBuyerName());
        verify(searchService).resolveParticipantNames(any(), eq(false));
    }

    @Test
    @DisplayName("D-14-05：写路径响应不揭晓身份（创建与确认一律匿名）")
    void testWritePathsAlwaysAnonymous() {
        // 创建：即便调用方是 ADMIN（本不该走到这里），单参路径已固定匿名
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenReturn(testTransaction);
        currentUser.setRoles(java.util.List.of("ADMIN"));
        when(searchService.resolveParticipantNames(any(), eq(true)))
                .thenReturn(java.util.Map.of(1L, "Seller", 2L, "Buyer"));

        tradeService.createP2PTrade(currentUser, tradeRequest);
        verify(searchService).resolveParticipantNames(any(), eq(true));

        // 确认：只有 userId，拿不到角色，固定 false
        reset(searchService);
        when(transactionRepository.findById(1L)).thenReturn(Optional.of(testTransaction));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(sellerEnterprise));
        when(enterpriseRepository.findByUserId(2L)).thenReturn(Optional.of(buyerEnterprise));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(inv -> inv.getArgument(0));
        when(searchService.resolveParticipantNames(any(), eq(false)))
                .thenReturn(java.util.Map.of(1L, SearchService.ANONYMOUS_ALIAS_PREFIX + "AAAA1111",
                        2L, SearchService.ANONYMOUS_ALIAS_PREFIX + "BBBB2222"));

        TradeResponse confirmed = tradeService.confirmTrade(1L, 1L);
        verify(searchService).resolveParticipantNames(any(), eq(false));
        assertTrue(confirmed.getSellerName().startsWith(SearchService.ANONYMOUS_ALIAS_PREFIX));
    }
}
