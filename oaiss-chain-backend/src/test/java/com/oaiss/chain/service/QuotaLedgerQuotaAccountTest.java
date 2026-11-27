package com.oaiss.chain.service;

import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.entity.QuotaTransaction;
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
 * 迁到 {@code quota_account}（D-18-01）。本类守住迁移后必须成立的不变量：
 * <ol>
 *   <li>入账：{@code total} 与 {@code tradable} 同增，{@code used}/{@code frozen} 不动</li>
 *   <li>账户缺失时懒创建零余额行，入账从零起算</li>
 *   <li>流水连续：相邻两条 {@code tradableAfter == tradableBefore}</li>
 * </ol>
 *
 * <p>Phase 21（Window #16）删除 {@code revokeAllocation} 后，原本描述冲正的两条不变量
 * （「total/tradable 同减且 used 不动」「tradable 不足即拒绝」）随方法一并移除——
 * 它们描述的是 revoke 的副作用，方法不存在即无从断言。校验先行与恒等式由
 * {@code QuotaLedgerAllocationTest} 的 {@code increase} 路径继续覆盖。</p>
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

    /**
     * 流水连续性：相邻两条 {@code tradableAfter == tradableBefore}。
     *
     * <p><b>为什么保留这条而删掉另两个冲正用例：</b>它测的是「流水链不断裂」这个
     * <b>通用不变量</b>，只是过去顺手用 revoke 当第三步。Phase 21 删除
     * {@code revokeAllocation} 后，改用两次 increase 仍能完整表达该不变量——
     * 删除它才是真的丢了覆盖。而 {@code revoke_decreasesTradableAndTotal} /
     * {@code revoke_rejectsWhenTradableInsufficient} 的断言整体就是在描述 revoke 的
     * 副作用，方法不存在后它们没有任何可表达能力，只能整例删除。</p>
     *
     * <p>三次 → 两次后余额同步改为 1000 + 100 + 200 = 1300（原为再减 50 的 1250）。</p>
     */
    @Test
    @DisplayName("流水连续：连续 increase/increase，相邻记录 after == before")
    void ledgerRecords_areContiguous() {
        QuotaAccount account = accountOf("1000.0000", "0", "1000.0000", "0");
        givenAccount(account);

        ledgerService.increase(ENTERPRISE_ID, new BigDecimal("100.0000"), "入账1", 7L, "REDEEM", null);
        ledgerService.increase(ENTERPRISE_ID, new BigDecimal("200.0000"), "入账2", 7L, "REDEEM", null);

        ArgumentCaptor<QuotaTransaction> captor = ArgumentCaptor.forClass(QuotaTransaction.class);
        verify(quotaTransactionRepository, times(2)).save(captor.capture());
        List<QuotaTransaction> records = captor.getAllValues();
        assertEquals(2, records.size());

        // 链式断言是本用例存在的理由：前一条的 after 必须等于后一条的 before
        for (int i = 0; i < records.size() - 1; i++) {
            assertEquals(0, records.get(i).getTradableAfter()
                            .compareTo(records.get(i + 1).getTradableBefore()),
                    "第 " + (i + 1) + " 条与第 " + (i + 2) + " 条流水的可交易余额断裂");
        }
        // 最终余额：1000 + 100 + 200 = 1300
        assertEquals(0, new BigDecimal("1300.0000").compareTo(account.getTradable()));
        assertEquals(0, new BigDecimal("1300.0000").compareTo(account.getTotal()));
    }

    @Test
    @DisplayName("划转守恒：卖方 total−X、买方 total+X，两侧之和不变（total = used + tradable + frozen）")
    void transfer_conservesTotalAcrossBothSides() {
        Long buyerEnterpriseId = 20L;
        QuotaAccount sellerAccount = accountOf("1000.0000", "0", "700.0000", "300.0000");
        QuotaAccount buyerAccount = QuotaAccount.builder()
                .enterpriseId(buyerEnterpriseId)
                .total(new BigDecimal("500.0000"))
                .used(BigDecimal.ZERO)
                .tradable(new BigDecimal("500.0000"))
                .frozen(BigDecimal.ZERO)
                .build();
        buyerAccount.setId(2L);

        givenAccount(sellerAccount);
        Enterprise buyerEnterprise = new Enterprise();
        buyerEnterprise.setId(buyerEnterpriseId);
        when(enterpriseRepository.findById(buyerEnterpriseId)).thenReturn(Optional.of(buyerEnterprise));
        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(buyerEnterpriseId))
                .thenReturn(Optional.of(buyerAccount));

        BigDecimal sumBefore = sellerAccount.getTotal().add(buyerAccount.getTotal());

        ledgerService.transfer(ENTERPRISE_ID, buyerEnterpriseId, new BigDecimal("300.0000"),
                "P2P", 7L, "成交划转", 99L);

        assertEquals(0, new BigDecimal("700.0000").compareTo(sellerAccount.getTotal()),
                "卖方 total 应 1000 → 700");
        assertEquals(0, new BigDecimal("800.0000").compareTo(buyerAccount.getTotal()),
                "买方 total 应 500 → 800");
        assertEquals(0, sumBefore.compareTo(sellerAccount.getTotal().add(buyerAccount.getTotal())),
                "划转不得改变两侧 total 之和");

        // 迁移后不变量：total = used + tradable + frozen（账户字段在真库里非空，这里按 0 补齐）
        assertEquals(0, sellerAccount.getTotal().compareTo(
                        sellerAccount.getUsed().add(sellerAccount.getTradable()).add(sellerAccount.getFrozen())),
                "卖方 total 必须等于 used + tradable + frozen");
        assertEquals(0, buyerAccount.getTotal().compareTo(
                        buyerAccount.getUsed().add(buyerAccount.getTradable()).add(buyerAccount.getFrozen())),
                "买方 total 必须等于 used + tradable + frozen");
    }
}