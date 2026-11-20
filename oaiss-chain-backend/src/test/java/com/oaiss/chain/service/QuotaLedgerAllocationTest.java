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
 * 配额账本层的字段级测试（唯一存活写入口 {@code increase}）。
 *
 * <p><b>为什么必须单独立类</b>：{@code QuotaAllocationServiceTest} 里
 * {@link QuotaLedgerService} 是 mock，只能验证"调了对的方法"，无法验证
 * <b>方法内部把哪几个字段改了、改成什么方向</b>。方向错一次就是资产错账。
 *
 * <p>本类直接构造真实的 {@code QuotaLedgerService}（repository 用 mock），
 * 断言 {@code quota_account} 字段级的前后值。
 *
 * <p>Phase 18（D-18-01）已删除 {@code increaseForReport} 与 {@code rollback}：
 * 配额只算不发，且回滚一笔扣减与冲正一次发放方向相反，保留会诱导误用。
 *
 * <p>Phase 21（Window #16）删除了 {@code revokeAllocation} 及本类的四个冲正用例：
 * 自 Phase 18 起它的生产调用方为零，「收回一份从未发放的配额」在账本上没有对象。
 * 通用不变量（流水连续性、校验先行、恒等式）仍由本类与
 * {@code QuotaLedgerQuotaAccountTest} 通过 {@code increase} 路径守住——
 * 不变量属于账本本身，不随某个方法的删除而失效。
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

    // ==================== 入账 ====================
    //
    // Phase 21（Window #16）删除了 revokeAllocation，本类原有的 4 个冲正用例随之删除。
    // 剩下的断言全部针对唯一存活写入口 increase：它同样是「改余额 + 写流水」的原子操作，
    // 方向错一次（少加 total、动 used）就是资产错账，因此字段级断言一条都不能少。

    @Test
    @DisplayName("入账：total 与 tradable 同增，used/frozen 绝不动，恒等式保持")
    void increase_raisesTotalAndTradable_keepsUsedAndFrozen() {
        BigDecimal usedBefore = account.getUsed();
        BigDecimal frozenBefore = account.getFrozen();

        ledgerService.increase(ENTERPRISE_ID, new BigDecimal("200.0000"),
                "入账", 7L, "REDEEM", null);

        assertEquals(0, new BigDecimal("1700.0000").compareTo(account.getTotal()),
                "total 应 1500 → 1700");
        assertEquals(0, new BigDecimal("1200.0000").compareTo(account.getTradable()),
                "tradable 应 1000 → 1200");
        assertEquals(0, usedBefore.compareTo(account.getUsed()), "入账不得动 used");
        assertEquals(0, frozenBefore.compareTo(account.getFrozen()), "入账不得动 frozen");
        assertInvariant();
    }

    @Test
    @DisplayName("入账流水：类型 INCREASE、记在账户所属企业、allocation 两列为空")
    void increase_writesLedgerWithNullAllocationKey() {
        ledgerService.increase(ENTERPRISE_ID, new BigDecimal("200.0000"), "入账", 7L, "REDEEM", null);

        ArgumentCaptor<QuotaTransaction> captor = ArgumentCaptor.forClass(QuotaTransaction.class);
        verify(quotaTransactionRepository).save(captor.capture());
        QuotaTransaction r = captor.getValue();

        assertEquals("INCREASE", r.getChangeType());
        assertEquals(Long.valueOf(ENTERPRISE_ID), r.getEnterpriseId(),
                "流水 enterpriseId 必须取账户的 enterpriseId，不是账户主键");
        assertEquals("REDEEM", r.getSource());
        assertNull(r.getAllocationKey(), "本路径不发放配额，allocation_key 必须为 NULL");
        assertNull(r.getAllocationSeq());
        // 流水两侧快照必须与余额变动一致，否则逐笔对账会断链
        assertEquals(0, new BigDecimal("1000.0000").compareTo(r.getTradableBefore()));
        assertEquals(0, new BigDecimal("1200.0000").compareTo(r.getTradableAfter()));
    }

    @Test
    @DisplayName("入账金额必须为正数：0 与负数都被拒绝，余额不变、不留流水")
    void increase_rejectsNonPositive() {
        assertThrows(BusinessException.class,
                () -> ledgerService.increase(ENTERPRISE_ID, BigDecimal.ZERO, "零入账", 7L, "REDEEM", null));
        assertThrows(BusinessException.class,
                () -> ledgerService.increase(ENTERPRISE_ID, new BigDecimal("-5"), "负入账", 7L, "REDEEM", null));

        assertEquals(0, new BigDecimal("1500.0000").compareTo(account.getTotal()),
                "失败的入账不得改变余额");
        verify(quotaAccountRepository, never()).save(any(QuotaAccount.class));
        verify(quotaTransactionRepository, never()).save(any(QuotaTransaction.class));
    }
}
