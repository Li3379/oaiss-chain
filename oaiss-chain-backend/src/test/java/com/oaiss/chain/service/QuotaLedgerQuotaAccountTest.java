package com.oaiss.chain.service;

import com.oaiss.chain.entity.Enterprise;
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
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 配额账户（{@code quota_account}）余额不变量测试。
 *
 * <p>Phase 18 把配额余额的唯一真相源从 {@code enterprise} 的四个 {@code carbon_*} 字段
 * 迁到 {@code quota_account}（D-18-01）。本类守住迁移后必须成立的五条不变量：
 * <ol>
 *   <li>入账：{@code total} 与 {@code tradable} 同增，{@code used}/{@code frozen} 不动</li>
 *   <li>冲正：{@code total} 与 {@code tradable} 同减，<b>{@code used} 绝不动</b></li>
 *   <li>冲正校验先行：tradable 不足即拒绝，余额不变、不写流水</li>
 *   <li>账户缺失时懒创建零余额行，入账从零起算</li>
 *   <li>流水连续：相邻两条 {@code tradableAfter == tradableBefore}</li>
 * </ol>
 *
 * <p>纯 Mockito，不起 Spring 上下文——{@code QuotaLedgerService} 是 {@code @Transactional}
 * 但测试里直接调用真实对象，事务语义由调用方保证（生产路径见 CarbonCoinService / QuotaAllocationService）。
 */
class QuotaLedgerQuotaAccountTest {

    private static final Long ENTERPRISE_ID = 10L;

    private EnterpriseRepository enterpriseRepository;
    private QuotaAccountRepository quotaAccountRepository;
    private QuotaTransactionRepository quotaTransactionRepository;
    private QuotaLedgerService ledgerService;

    @BeforeEach
    void setUp() {
        enterpriseRepository = mock(EnterpriseRepository.class);
        quotaAccountRepository = mock(QuotaAccountRepository.class);
        quotaTransactionRepository = mock(QuotaTransactionRepository.class);
        ledgerService = new QuotaLedgerService(enterpriseRepository, quotaAccountRepository,
                quotaTransactionRepository);

        // 企业存在性校验：默认通过（具体账户由各用例各自 stub）
        Enterprise enterprise = new Enterprise();
        enterprise.setId(ENTERPRISE_ID);
        when(enterpriseRepository.findById(ENTERPRISE_ID)).thenReturn(Optional.of(enterprise));
        when(quotaAccountRepository.save(any(QuotaAccount.class))).thenAnswer(i -> i.getArgument(0));
        when(quotaTransactionRepository.save(any(QuotaTransaction.class)))
                .thenAnswer(i -> i.getArgument(0));
    }

    private QuotaAccount accountOf(String total, String used, String tradable, String frozen) {
        QuotaAccount account = QuotaAccount.builder()
                .enterpriseId(ENTERPRISE_ID)
                .total(new BigDecimal(total))
                .used(new BigDecimal(used))
                .tradable(new BigDecimal(tradable))
                .frozen(new BigDecimal(frozen))
                .build();
        account.setId(1L);
        return account;
    }

    private void givenAccount(QuotaAccount account) {
        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(ENTERPRISE_ID))
                .thenReturn(Optional.of(account));
    }

    @Test
    @DisplayName("入账：tradable 与 total 同增，used/frozen 不动")
    void increase_raisesTradableAndTotal_byAmount() {
        QuotaAccount account = accountOf("1000.0000", "0", "1000.0000", "0");
        givenAccount(account);

        ledgerService.increase(ENTERPRISE_ID, new BigDecimal("300.0000"), "入账", 7L, "REDEEM", null);

        assertEquals(0, new BigDecimal("1300.0000").compareTo(account.getTotal()),
                "total 应 1000 → 1300");
        assertEquals(0, new BigDecimal("1300.0000").compareTo(account.getTradable()),
                "tradable 应 1000 → 1300");
        assertEquals(0, BigDecimal.ZERO.compareTo(account.getUsed()), "used 不得变动");
        assertEquals(0, BigDecimal.ZERO.compareTo(account.getFrozen()), "frozen 不得变动");
        verify(quotaAccountRepository).save(account);
    }

    @Test
    @DisplayName("冲正：tradable 与 total 同减，used 仍为 500")
    void revoke_decreasesTradableAndTotal_butLeavesUsedUntouched() {
        QuotaAccount account = accountOf("1500.0000", "500.0000", "1000.0000", "0");
        givenAccount(account);

        ledgerService.revokeAllocation(ENTERPRISE_ID, new BigDecimal("200.0000"), "冲正", 7L, 100L);

        assertEquals(0, new BigDecimal("1300.0000").compareTo(account.getTotal()),
                "total 应 1500 → 1300");
        assertEquals(0, new BigDecimal("800.0000").compareTo(account.getTradable()),
                "tradable 应 1000 → 800");
        assertEquals(0, new BigDecimal("500.0000").compareTo(account.getUsed()),
                "used 必须保持 500 —— 冲正不动已用额度");
    }

    @Test
    @DisplayName("冲正：tradable 不足 → 抛错且不保存账户（校验先行）")
    void revoke_rejectsWhenTradableInsufficient() {
        QuotaAccount account = accountOf("1500.0000", "500.0000", "100.0000", "900.0000");
        givenAccount(account);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> ledgerService.revokeAllocation(ENTERPRISE_ID, new BigDecimal("500.0000"),
                        "超额冲正", 7L, 100L));

        assertTrue(ex.getMessage().contains("可交易配额不足"), "消息应说明可交易配额不足，实际: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("无法冲正"), "消息应说明无法冲正，实际: " + ex.getMessage());
        verify(quotaAccountRepository, never()).save(any(QuotaAccount.class));
        assertEquals(0, new BigDecimal("100.0000").compareTo(account.getTradable()),
                "失败的冲正不得改变余额");
    }

    @Test
    @DisplayName("账户缺失：懒创建零余额行，入账从零起算")
    void loadOrCreate_createsZeroAccountWhenAbsent() {
        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(ENTERPRISE_ID))
                .thenReturn(Optional.empty());

        // 快照式保存：save 返回的是同一个可变实例，若直接 ArgumentCaptor 抓引用，
        // 后续入账的 set 会把「创建时的零余额」覆盖掉，断言就再也看不到零起算。
        record SavedSnapshot(Long enterpriseId, BigDecimal total, BigDecimal tradable) {
        }
        List<SavedSnapshot> snapshots = new java.util.ArrayList<>();
        when(quotaAccountRepository.save(any(QuotaAccount.class))).thenAnswer(inv -> {
            QuotaAccount arg = inv.getArgument(0);
            snapshots.add(new SavedSnapshot(arg.getEnterpriseId(), arg.getTotal(), arg.getTradable()));
            return arg;
        });

        ledgerService.increase(ENTERPRISE_ID, new BigDecimal("250.0000"), "首次入账", 7L, "REDEEM", null);

        // 第一次 save 是懒创建零余额行，第二次是入账后的更新
        assertEquals(2, snapshots.size(), "应有一次懒创建 + 一次入账更新");
        SavedSnapshot created = snapshots.get(0);
        assertEquals(Long.valueOf(ENTERPRISE_ID), created.enterpriseId(), "懒创建的账户应归属该企业");
        assertEquals(0, BigDecimal.ZERO.compareTo(created.total()), "懒创建从零余额起算");
        assertEquals(0, BigDecimal.ZERO.compareTo(created.tradable()), "懒创建从零余额起算");

        SavedSnapshot updated = snapshots.get(1);
        assertEquals(0, new BigDecimal("250.0000").compareTo(updated.total()),
                "入账后 total 应为 amount（从 0 起算）");
        assertEquals(0, new BigDecimal("250.0000").compareTo(updated.tradable()),
                "入账后 tradable 应为 amount（从 0 起算）");
    }

    @Test
    @DisplayName("流水连续：连续 increase/increase/revoke，相邻记录 after == before")
    void ledgerRecords_areContiguous() {
        QuotaAccount account = accountOf("1000.0000", "0", "1000.0000", "0");
        givenAccount(account);

        ledgerService.increase(ENTERPRISE_ID, new BigDecimal("100.0000"), "入账1", 7L, "REDEEM", null);
        ledgerService.increase(ENTERPRISE_ID, new BigDecimal("200.0000"), "入账2", 7L, "REDEEM", null);
        ledgerService.revokeAllocation(ENTERPRISE_ID, new BigDecimal("50.0000"), "冲正", 7L, 100L);

        ArgumentCaptor<QuotaTransaction> captor = ArgumentCaptor.forClass(QuotaTransaction.class);
        verify(quotaTransactionRepository, times(3)).save(captor.capture());
        List<QuotaTransaction> records = captor.getAllValues();
        assertEquals(3, records.size());

        for (int i = 0; i < records.size() - 1; i++) {
            assertEquals(0, records.get(i).getTradableAfter()
                            .compareTo(records.get(i + 1).getTradableBefore()),
                    "第 " + (i + 1) + " 条与第 " + (i + 2) + " 条流水的可交易余额断裂");
        }
        // 最终余额：1000 + 100 + 200 - 50 = 1250
        assertEquals(0, new BigDecimal("1250.0000").compareTo(account.getTradable()));
        assertEquals(0, new BigDecimal("1250.0000").compareTo(account.getTotal()));
    }
}