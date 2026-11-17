package com.oaiss.chain.service;

import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.entity.QuotaTransaction;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.QuotaAccountRepository;
import com.oaiss.chain.repository.QuotaTransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 配额冲正的账本层测试。
 *
 * <p><b>为什么必须单独立类</b>：{@code QuotaAllocationServiceTest} 里
 * {@link QuotaLedgerService} 是 mock，只能验证"调了对的方法"，无法验证
 * <b>方法内部把哪几个字段改了、改成什么方向</b>。而配额冲正是全仓唯一让
 * 配额总额下降的路径，方向错一次就是资产错账。
 *
 * <p>本类直接构造真实的 {@code QuotaLedgerService}（repository 用 mock），
 * 断言 {@code quota_account} 字段级的前后值。
 *
 * <p>Phase 18（D-18-01）已删除 {@code increaseForReport} 与 {@code rollback}：
 * 配额只算不发，且回滚一笔扣减与冲正一次发放方向相反，保留会诱导误用。
 */
class QuotaLedgerAllocationTest {

    private static final Long ENTERPRISE_ID = 10L;

    private EnterpriseRepository enterpriseRepository;
    private QuotaAccountRepository quotaAccountRepository;
    private QuotaTransactionRepository quotaTransactionRepository;
    private QuotaLedgerService ledgerService;

    private QuotaAccount account;

    @BeforeEach
    void setUp() {
        enterpriseRepository = mock(EnterpriseRepository.class);
        quotaAccountRepository = mock(QuotaAccountRepository.class);
        quotaTransactionRepository = mock(QuotaTransactionRepository.class);
        ledgerService = new QuotaLedgerService(enterpriseRepository, quotaAccountRepository,
                quotaTransactionRepository);

        account = QuotaAccount.builder()
                .enterpriseId(ENTERPRISE_ID)
                // 夹具满足恒等式 total = tradable + frozen + used
                .total(new BigDecimal("1500.0000"))
                .tradable(new BigDecimal("1000.0000"))
                .used(new BigDecimal("500.0000"))
                .frozen(BigDecimal.ZERO)
                .build();
        account.setId(1L);

        when(enterpriseRepository.findById(ENTERPRISE_ID))
                .thenReturn(Optional.of(new com.oaiss.chain.entity.Enterprise()));
        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(ENTERPRISE_ID))
                .thenReturn(Optional.of(account));
        when(quotaAccountRepository.save(any(QuotaAccount.class))).thenAnswer(i -> i.getArgument(0));
        when(quotaTransactionRepository.save(any(QuotaTransaction.class)))
                .thenAnswer(i -> i.getArgument(0));
    }

    private void assertInvariant() {
        BigDecimal expected = account.getTradable()
                .add(account.getFrozen())
                .add(account.getUsed());
        assertEquals(0, account.getTotal().compareTo(expected),
                String.format("恒等式破裂：total=%s，但 tradable+frozen+used=%s",
                        account.getTotal(), expected));
    }

    // ==================== 冲正 ====================

    @Test
    @DisplayName("冲正：total 与 tradable 同减，used 绝不动，恒等式保持")
    void revokeAllocation_decreasesTotalAndTradable_keepsUsed() {
        BigDecimal usedBefore = account.getUsed();

        ledgerService.revokeAllocation(ENTERPRISE_ID, new BigDecimal("200.0000"),
                "冲正", 7L, 100L);

        assertEquals(0, new BigDecimal("1300.0000").compareTo(account.getTotal()),
                "total 应 1500 → 1300");
        assertEquals(0, new BigDecimal("800.0000").compareTo(account.getTradable()),
                "tradable 应 1000 → 800");
        assertEquals(0, usedBefore.compareTo(account.getUsed()),
                "冲正不得动 used");
        assertInvariant();
    }

    @Test
    @DisplayName("冲正流水：类型 ALLOCATION_REVOKE、allocation_key 为 NULL（可与重发共存）")
    void revokeAllocation_writesLedgerWithNullAllocationKey() {
        ledgerService.revokeAllocation(ENTERPRISE_ID, new BigDecimal("200.0000"), "冲正", 7L, 100L);

        ArgumentCaptor<QuotaTransaction> captor = ArgumentCaptor.forClass(QuotaTransaction.class);
        verify(quotaTransactionRepository).save(captor.capture());
        QuotaTransaction r = captor.getValue();

        assertEquals("ALLOCATION_REVOKE", r.getChangeType());
        assertEquals(Long.valueOf(100L), r.getRelatedReportId());
        assertEquals(Long.valueOf(ENTERPRISE_ID), r.getEnterpriseId(),
                "流水 enterpriseId 必须取账户的 enterpriseId，不是账户主键");
        assertNull(r.getAllocationKey(),
                "冲正行的 allocation_key 必须为 NULL——否则会与重发的新序号冲突");
        assertNull(r.getAllocationSeq());
    }

    @Test
    @DisplayName("冲正时 tradable 不足 → 拒绝，余额不变、不留流水（不做负余额兜底）")
    void revokeAllocation_rejectsWhenTradableInsufficient() {
        // 企业 tradable 只有 1000，要冲正 1500
        assertThrows(BusinessException.class,
                () -> ledgerService.revokeAllocation(ENTERPRISE_ID, new BigDecimal("1500.0000"),
                        "超额冲正", 7L, 100L));

        assertEquals(0, new BigDecimal("1000.0000").compareTo(account.getTradable()),
                "失败的冲正不得改变余额");
        verify(quotaAccountRepository, never()).save(any(QuotaAccount.class));
        verify(quotaTransactionRepository, never()).save(any(QuotaTransaction.class));
    }

    @Test
    @DisplayName("冲正金额必须为正数")
    void revokeAllocation_rejectsNonPositive() {
        assertThrows(BusinessException.class,
                () -> ledgerService.revokeAllocation(ENTERPRISE_ID, BigDecimal.ZERO, "零冲正", 7L, 100L));
        assertThrows(BusinessException.class,
                () -> ledgerService.revokeAllocation(ENTERPRISE_ID, new BigDecimal("-5"), "负冲正", 7L, 100L));
    }
}