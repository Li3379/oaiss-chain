package com.oaiss.chain.service;

import com.oaiss.chain.dto.CarbonCoinAccountResponse;
import com.oaiss.chain.dto.CarbonCoinRechargeRequest;
import com.oaiss.chain.entity.CarbonCoinAccount;
import com.oaiss.chain.entity.CarbonCoinTransaction;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.CarbonCoinAccountRepository;
import com.oaiss.chain.repository.CarbonCoinTransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * CarbonCoinService 单元测试
 * CarbonCoinService Unit Tests
 */
@ExtendWith(MockitoExtension.class)
class CarbonCoinServiceTest {

    @Mock
    private CarbonCoinAccountRepository accountRepository;

    @Mock
    private CarbonCoinTransactionRepository transactionRepository;

    @Mock
    private CertificateGateService certificateGateService;

    @InjectMocks
    private CarbonCoinService carbonCoinService;

    private CarbonCoinAccount testAccount;

    @BeforeEach
    void setUp() {
        // 默认放行：既有用例验证的是合规主体的账户行为
        lenient().doNothing().when(certificateGateService).assertEnterpriseAdmittedByUserId(anyLong());

        testAccount = CarbonCoinAccount.builder()
                .userId(1L)
                .balance(new BigDecimal("1000.00"))
                .totalRecharged(new BigDecimal("2000.00"))
                .totalSpent(new BigDecimal("1000.00"))
                .status(1)
                .build();
        testAccount.setId(1L);
    }

    @Test
    @DisplayName("获取或创建账户-已存在")
    void testGetOrCreateAccountExisting() {
        // Given
        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));

        // When
        CarbonCoinAccountResponse response = carbonCoinService.getOrCreateAccount(1L);

        // Then
        assertNotNull(response);
        assertEquals(1L, response.getUserId());
        assertEquals(new BigDecimal("1000.00"), response.getBalance());
        verify(accountRepository, never()).save(any());
    }

    @Test
    @DisplayName("获取或创建账户-新建")
    void testGetOrCreateAccountNew() {
        // Given
        CarbonCoinAccount newAccount = CarbonCoinAccount.builder()
                .userId(3L)
                .balance(BigDecimal.ZERO)
                .totalRecharged(BigDecimal.ZERO)
                .totalSpent(BigDecimal.ZERO)
                .status(1)
                .build();
        newAccount.setId(3L);

        when(accountRepository.findByUserIdAndDeletedFalse(3L)).thenReturn(Optional.empty());
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenReturn(newAccount);

        // When
        CarbonCoinAccountResponse response = carbonCoinService.getOrCreateAccount(3L);

        // Then
        assertNotNull(response);
        assertEquals(3L, response.getUserId());
        verify(accountRepository, times(1)).save(any(CarbonCoinAccount.class));
    }

    @Test
    @DisplayName("充值碳币成功")
    void testRechargeSuccess() {
        // Given
        CarbonCoinRechargeRequest request = new CarbonCoinRechargeRequest();
        request.setAmount(new BigDecimal("500.00"));
        request.setRemark("测试充值");

        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenReturn(testAccount);
        when(transactionRepository.save(any(CarbonCoinTransaction.class))).thenReturn(new CarbonCoinTransaction());

        // When
        CarbonCoinAccountResponse response = carbonCoinService.recharge(1L, request);

        // Then
        assertNotNull(response);
        verify(accountRepository, times(1)).save(any(CarbonCoinAccount.class));
        verify(transactionRepository, times(1)).save(any(CarbonCoinTransaction.class));
    }

    @Test
    @DisplayName("充值碳币失败-账户已禁用")
    void testRechargeFailAccountDisabled() {
        // Given
        testAccount.setStatus(0);
        CarbonCoinRechargeRequest request = new CarbonCoinRechargeRequest();
        request.setAmount(new BigDecimal("500.00"));

        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));

        // When & Then
        assertThrows(BusinessException.class, () -> carbonCoinService.recharge(1L, request));
        verify(accountRepository, never()).save(any());
    }

    @Test
    @DisplayName("购买碳配额成功")
    void testBuyQuotaSuccess() {
        // Given
        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenReturn(testAccount);
        when(transactionRepository.save(any(CarbonCoinTransaction.class))).thenReturn(new CarbonCoinTransaction());

        // When
        CarbonCoinAccountResponse response = carbonCoinService.buyQuota(
                1L, new BigDecimal("100.00"), new BigDecimal("10.00"), 1L);

        // Then
        assertNotNull(response);
        verify(accountRepository, times(1)).save(any(CarbonCoinAccount.class));
        verify(transactionRepository, times(1)).save(any(CarbonCoinTransaction.class));
    }

    @Test
    @DisplayName("购买碳配额失败-余额不足")
    void testBuyQuotaFailInsufficientBalance() {
        // Given
        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));

        // When & Then - trying to buy more than balance (1000)
        assertThrows(BusinessException.class, () -> 
            carbonCoinService.buyQuota(1L, new BigDecimal("2000.00"), new BigDecimal("100.00"), 1L));
        verify(accountRepository, never()).save(any());
    }

    @Test
    @DisplayName("出售碳配额成功")
    void testSellQuotaSuccess() {
        // Given
        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenReturn(testAccount);
        when(transactionRepository.save(any(CarbonCoinTransaction.class))).thenReturn(new CarbonCoinTransaction());

        // When
        CarbonCoinAccountResponse response = carbonCoinService.sellQuota(
                1L, new BigDecimal("100.00"), new BigDecimal("10.00"), 1L);

        // Then
        assertNotNull(response);
        verify(accountRepository, times(1)).save(any(CarbonCoinAccount.class));
        verify(transactionRepository, times(1)).save(any(CarbonCoinTransaction.class));
    }

    @DisplayName("查询交易流水")
    void testGetTransactions() {
        // Given
        CarbonCoinTransaction tx1 = CarbonCoinTransaction.builder()
                .userId(1L)
                .txType(1)
                .amount(new BigDecimal("100.00"))
                .build();
        tx1.setId(1L);
        CarbonCoinTransaction tx2 = CarbonCoinTransaction.builder()
                .userId(1L)
                .txType(2)
                .amount(new BigDecimal("50.00"))
                .build();
        tx2.setId(2L);

        Page<CarbonCoinTransaction> page = new PageImpl<>(Arrays.asList(tx1, tx2));
        when(transactionRepository.findByUserIdAndDeletedFalseOrderByCreatedAtDesc(eq(1L), any(PageRequest.class)))
                .thenReturn(page);

        // When
        Page<CarbonCoinTransaction> result = carbonCoinService.getTransactions(1L, null, 1, 10);

        // Then
        assertNotNull(result);
        assertEquals(2, result.getContent().size());
    }

    @Test
    @DisplayName("查询交易流水-按类型筛选")
    void testGetTransactionsByType() {
        // Given
        CarbonCoinTransaction tx = CarbonCoinTransaction.builder()
                .userId(1L)
                .txType(1)
                .amount(new BigDecimal("100.00"))
                .build();
        tx.setId(1L);

        Page<CarbonCoinTransaction> page = new PageImpl<>(Arrays.asList(tx));
        when(transactionRepository.findByUserIdAndTxTypeAndDeletedFalseOrderByCreatedAtDesc(eq(1L), eq(1), any(PageRequest.class)))
                .thenReturn(page);

        // When
        Page<CarbonCoinTransaction> result = carbonCoinService.getTransactions(1L, 1, 1, 10);

        // Then
        assertNotNull(result);
        assertEquals(1, result.getContent().size());
        assertEquals(1, result.getContent().get(0).getTxType());
    }

    // ==================== 资产冻结/解冻/扣划测试 (Escrow) ====================

    @Test
    @DisplayName("freezeBalance-成功冻结碳币资金")
    void testFreezeBalanceSuccess() {
        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenReturn(testAccount);

        CarbonCoinAccountResponse response = carbonCoinService.freezeBalance(1L, new BigDecimal("300.00"));

        assertNotNull(response);
        assertEquals(new BigDecimal("700.00"), testAccount.getBalance());
        assertEquals(new BigDecimal("300.00"), testAccount.getFrozenBalance());
        verify(accountRepository, times(1)).save(testAccount);
    }

    @Test
    @DisplayName("freezeBalance-余额不足抛出异常")
    void testFreezeBalanceInsufficient() {
        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));

        assertThrows(BusinessException.class, () ->
                carbonCoinService.freezeBalance(1L, new BigDecimal("5000.00")));
        verify(accountRepository, never()).save(any());
    }

    @Test
    @DisplayName("unfreezeBalance-成功解冻碳币并返还可用余额")
    void testUnfreezeBalanceSuccess() {
        testAccount.setBalance(new BigDecimal("700.00"));
        testAccount.setFrozenBalance(new BigDecimal("300.00"));

        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenReturn(testAccount);

        CarbonCoinAccountResponse response = carbonCoinService.unfreezeBalance(1L, new BigDecimal("200.00"));

        assertNotNull(response);
        assertEquals(new BigDecimal("900.00"), testAccount.getBalance());
        assertEquals(new BigDecimal("100.00"), testAccount.getFrozenBalance());
        verify(accountRepository, times(1)).save(testAccount);
    }

    @Test
    @DisplayName("deductFrozenBalance-撮合成交扣除冻结资金并记录流水")
    void testDeductFrozenBalanceSuccess() {
        testAccount.setBalance(new BigDecimal("700.00"));
        testAccount.setFrozenBalance(new BigDecimal("300.00"));

        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenReturn(testAccount);
        when(transactionRepository.save(any(CarbonCoinTransaction.class))).thenReturn(new CarbonCoinTransaction());

        CarbonCoinAccountResponse response = carbonCoinService.deductFrozenBalance(
                1L, new BigDecimal("200.00"), new BigDecimal("10.00"), 88L);

        assertNotNull(response);
        assertEquals(new BigDecimal("100.00"), testAccount.getFrozenBalance());
        assertEquals(new BigDecimal("1200.00"), testAccount.getTotalSpent());
        verify(accountRepository, times(1)).save(testAccount);
        verify(transactionRepository, times(1)).save(any(CarbonCoinTransaction.class));
    }

    @Test
    @DisplayName("碳币充值-企业准入证书失效时拒绝，且不产生任何资金变动")
    void testRechargeBlockedWhenAdmissionInvalid() {
        doThrow(com.oaiss.chain.exception.BusinessException.of(
                com.oaiss.chain.constant.ErrorCode.ADMISSION_REQUIRED, "error.admission.required"))
                .when(certificateGateService).assertEnterpriseAdmittedByUserId(1L);

        assertThrows(com.oaiss.chain.exception.BusinessException.class,
                () -> carbonCoinService.recharge(1L, new com.oaiss.chain.dto.CarbonCoinRechargeRequest()));

        verify(accountRepository, never()).save(any());
        verify(transactionRepository, never()).save(any());
    }

    // ==================== 流水真实性回归锁（D1/D2/D3） ====================
    //
    // 这一组的共同命题：balance_before/after 必须是**账户上真实的可用余额**。
    // 旧实现里 D2 把期初写成「当前余额 + amount」（余额根本没动），D3 的卖方行
    // 用 3 号类型且靠 relatedQuota == null 隐式表达「冻结转出」——两者都让流水
    // 与账户脱钩，冻结量因此无法用求和式复核。

    @Test
    @DisplayName("D1: freezeBalance 写 8 号流水，可用余额真的减少（before ≠ after）")
    void freezeBalance_writesFreezeLedgerWithRealBalanceMove() {
        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenReturn(testAccount);
        when(transactionRepository.save(any(CarbonCoinTransaction.class))).thenReturn(new CarbonCoinTransaction());

        carbonCoinService.freezeBalance(1L, new BigDecimal("300.00"));

        org.mockito.ArgumentCaptor<CarbonCoinTransaction> captor =
                org.mockito.ArgumentCaptor.forClass(CarbonCoinTransaction.class);
        verify(transactionRepository).save(captor.capture());
        CarbonCoinTransaction tx = captor.getValue();

        assertEquals(CarbonCoinService.TX_TYPE_FREEZE, tx.getTxType());
        assertEquals(0, new BigDecimal("300.00").compareTo(tx.getAmount()));
        assertEquals(0, new BigDecimal("1000.00").compareTo(tx.getBalanceBefore()));
        assertEquals(0, new BigDecimal("700.00").compareTo(tx.getBalanceAfter()));
        // 冻结真的动了可用余额：两列相等才是假账
        assertNotEquals(0, tx.getBalanceBefore().compareTo(tx.getBalanceAfter()),
                "冻结改变可用余额，before/after 必须不相等");
    }

    @Test
    @DisplayName("D1 同源：freezeBalance 金额 ≤ 0 必须拒绝，且零写入（负冻结会凭空造资产）")
    void freezeBalance_rejectsNonPositiveAmountWithoutAnyWrite() {
        BusinessException zero = assertThrows(BusinessException.class,
                () -> carbonCoinService.freezeBalance(1L, BigDecimal.ZERO));
        assertEquals(4001, zero.getCode());

        BusinessException negative = assertThrows(BusinessException.class,
                () -> carbonCoinService.freezeBalance(1L, new BigDecimal("-100.00")));
        assertEquals(4001, negative.getCode());

        verify(accountRepository, never()).save(any());
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("D1: unfreezeBalance 写 9 号流水，可用余额真的增加")
    void unfreezeBalance_writesUnfreezeLedgerWithRealBalanceMove() {
        testAccount.setBalance(new BigDecimal("700.00"));
        testAccount.setFrozenBalance(new BigDecimal("300.00"));

        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenReturn(testAccount);
        when(transactionRepository.save(any(CarbonCoinTransaction.class))).thenReturn(new CarbonCoinTransaction());

        carbonCoinService.unfreezeBalance(1L, new BigDecimal("200.00"));

        org.mockito.ArgumentCaptor<CarbonCoinTransaction> captor =
                org.mockito.ArgumentCaptor.forClass(CarbonCoinTransaction.class);
        verify(transactionRepository).save(captor.capture());
        CarbonCoinTransaction tx = captor.getValue();

        assertEquals(CarbonCoinService.TX_TYPE_UNFREEZE, tx.getTxType());
        assertEquals(0, new BigDecimal("200.00").compareTo(tx.getAmount()));
        assertEquals(0, new BigDecimal("700.00").compareTo(tx.getBalanceBefore()));
        assertEquals(0, new BigDecimal("900.00").compareTo(tx.getBalanceAfter()));
        assertEquals(0, new BigDecimal("100.00").compareTo(testAccount.getFrozenBalance()));
    }

    @Test
    @DisplayName("D1: unfreezeBalance 请求量超冻结时，流水记 clamp 后的实际量")
    void unfreezeBalance_recordsClampedActualAmount() {
        testAccount.setBalance(new BigDecimal("700.00"));
        testAccount.setFrozenBalance(new BigDecimal("300.00"));

        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenReturn(testAccount);
        when(transactionRepository.save(any(CarbonCoinTransaction.class))).thenReturn(new CarbonCoinTransaction());

        carbonCoinService.unfreezeBalance(1L, new BigDecimal("500.00"));

        org.mockito.ArgumentCaptor<CarbonCoinTransaction> captor =
                org.mockito.ArgumentCaptor.forClass(CarbonCoinTransaction.class);
        verify(transactionRepository).save(captor.capture());
        CarbonCoinTransaction tx = captor.getValue();

        // 请求 500、实际只能解冻 300：流水记 300，否则流水 amount 与账户变动对不上
        assertEquals(0, new BigDecimal("300.00").compareTo(tx.getAmount()),
                "流水必须记实际解冻量，不是请求量");
        assertEquals(0, BigDecimal.ZERO.compareTo(testAccount.getFrozenBalance()));
        assertEquals(0, new BigDecimal("1000.00").compareTo(testAccount.getBalance()));
    }

    @Test
    @DisplayName("D1: unfreezeBalance 在冻结为 0 时零流水、零保存（0 元流水不得落库）")
    void unfreezeBalance_withNothingFrozenWritesNoLedgerRow() {
        testAccount.setBalance(new BigDecimal("1000.00"));
        testAccount.setFrozenBalance(BigDecimal.ZERO);

        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));

        CarbonCoinAccountResponse response = carbonCoinService.unfreezeBalance(1L, new BigDecimal("200.00"));

        assertNotNull(response);
        assertEquals(0, new BigDecimal("1000.00").compareTo(testAccount.getBalance()));
        verify(accountRepository, never()).save(any());
        verify(transactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("D2: deductFrozenBalance 足额分支写 10 号流水，before == after（可用余额真实不变）")
    void deductFrozenBalance_writesSettleFrozenLedgerWithTruthfulBalances() {
        testAccount.setBalance(new BigDecimal("700.00"));
        testAccount.setFrozenBalance(new BigDecimal("300.00"));

        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(testAccount));
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenReturn(testAccount);
        when(transactionRepository.save(any(CarbonCoinTransaction.class))).thenReturn(new CarbonCoinTransaction());

        carbonCoinService.deductFrozenBalance(1L, new BigDecimal("200.00"), new BigDecimal("10.00"), 88L);

        org.mockito.ArgumentCaptor<CarbonCoinTransaction> captor =
                org.mockito.ArgumentCaptor.forClass(CarbonCoinTransaction.class);
        verify(transactionRepository).save(captor.capture());
        CarbonCoinTransaction tx = captor.getValue();

        assertEquals(CarbonCoinService.TX_TYPE_SETTLE_FROZEN, tx.getTxType());
        assertEquals(0, new BigDecimal("200.00").compareTo(tx.getAmount()));
        // 旧实现写的是 balance + amount = 900 这个编造出来的期初值
        assertEquals(0, new BigDecimal("700.00").compareTo(tx.getBalanceBefore()),
                "期初必须是账户真实可用余额，不是 balance + amount");
        assertEquals(0, new BigDecimal("700.00").compareTo(tx.getBalanceAfter()),
                "足额扣划时可用余额确实不变，before == after 是事实");
        assertEquals(0, new BigDecimal("100.00").compareTo(testAccount.getFrozenBalance()));
        assertEquals(0, new BigDecimal("1200.00").compareTo(testAccount.getTotalSpent()));
    }

    @Test
    @DisplayName("D3: transferFrozen 卖方写 11 号流水（真值），买方写 2 号流水（真增）")
    void transferFrozen_writesDistinctSellerAndBuyerLedgerRows() {
        CarbonCoinAccount seller = CarbonCoinAccount.builder()
                .userId(1L).balance(new BigDecimal("700.00"))
                .frozenBalance(new BigDecimal("300.00"))
                .totalRecharged(BigDecimal.ZERO).totalSpent(BigDecimal.ZERO).status(1)
                .build();
        seller.setId(1L);
        CarbonCoinAccount buyer = CarbonCoinAccount.builder()
                .userId(2L).balance(new BigDecimal("50.00"))
                .frozenBalance(BigDecimal.ZERO)
                .totalRecharged(BigDecimal.ZERO).totalSpent(BigDecimal.ZERO).status(1)
                .build();
        buyer.setId(2L);

        when(accountRepository.findByUserIdAndDeletedFalse(1L)).thenReturn(Optional.of(seller));
        when(accountRepository.findByUserIdAndDeletedFalse(2L)).thenReturn(Optional.of(buyer));
        when(accountRepository.save(any(CarbonCoinAccount.class))).thenAnswer(inv -> inv.getArgument(0));
        when(transactionRepository.save(any(CarbonCoinTransaction.class))).thenReturn(new CarbonCoinTransaction());

        carbonCoinService.transferFrozen(1L, 2L, new BigDecimal("100.00"), 88L);

        org.mockito.ArgumentCaptor<CarbonCoinTransaction> captor =
                org.mockito.ArgumentCaptor.forClass(CarbonCoinTransaction.class);
        verify(transactionRepository, times(2)).save(captor.capture());
        java.util.List<CarbonCoinTransaction> rows = captor.getAllValues();

        CarbonCoinTransaction sellerRow = rows.get(0);
        assertEquals(CarbonCoinService.TX_TYPE_TRANSFER_FROZEN_OUT, sellerRow.getTxType(),
                "卖方冻结转出必须有独立类型，不能借 3 号「出售配额」");
        assertEquals(0, new BigDecimal("700.00").compareTo(sellerRow.getBalanceBefore()));
        assertEquals(0, sellerRow.getBalanceBefore().compareTo(sellerRow.getBalanceAfter()),
                "卖方可用余额确实不变，before == after 是事实");
        assertEquals(0, new BigDecimal("200.00").compareTo(seller.getFrozenBalance()));

        CarbonCoinTransaction buyerRow = rows.get(1);
        assertEquals(CarbonCoinService.TX_TYPE_BUY_QUOTA, buyerRow.getTxType());
        assertEquals(0, new BigDecimal("50.00").compareTo(buyerRow.getBalanceBefore()));
        assertEquals(0, new BigDecimal("150.00").compareTo(buyerRow.getBalanceAfter()));
        assertEquals(0, new BigDecimal("150.00").compareTo(buyer.getBalance()));
    }
}
