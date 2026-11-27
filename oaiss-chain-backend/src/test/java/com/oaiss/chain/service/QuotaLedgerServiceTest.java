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
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 配额账本入账。
 *
 * <p><b>为什么这个测试必须存在：</b>配额是链上履约的物理依据。本服务的三条不变量
 * 一旦破掉，账就会在无人察觉的情况下失衡：</p>
 * <ol>
 *   <li><b>校验先行</b>：任何失败都不得改余额、不得写流水（半截状态最难对账）；</li>
 *   <li><b>不为拼错的 enterpriseId 建孤儿账户</b>——孤儿账户的余额永远无人认领；</li>
 *   <li><b>流水必须记录 before/after 三段快照</b>，否则事后无法复核余额演变。</li>
 * </ol>
 */
@DisplayName("QuotaLedgerService 配额入账")
class QuotaLedgerServiceTest {

    private static final Long ENTERPRISE_ID = 7L;
    private static final Long OPERATOR_ID = 1L;

    private EnterpriseRepository enterpriseRepository;
    private QuotaAccountRepository quotaAccountRepository;
    private QuotaTransactionRepository quotaTransactionRepository;
    private QuotaLedgerService service;

    @BeforeEach
    void setUp() {
        enterpriseRepository = mock(EnterpriseRepository.class);
        quotaAccountRepository = mock(QuotaAccountRepository.class);
        quotaTransactionRepository = mock(QuotaTransactionRepository.class);
        service = new QuotaLedgerService(
                enterpriseRepository, quotaAccountRepository, quotaTransactionRepository);

        // 默认：企业存在、账户存在、流水 save 原样返回
        when(enterpriseRepository.findById(ENTERPRISE_ID))
                .thenReturn(Optional.of(new Enterprise()));
        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(ENTERPRISE_ID))
                .thenReturn(Optional.of(accountWith("100", "10", "40", "5")));
        when(quotaAccountRepository.save(any(QuotaAccount.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(quotaTransactionRepository.save(any(QuotaTransaction.class)))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    private static QuotaAccount accountWith(String total, String used, String tradable, String frozen) {
        return QuotaAccount.builder()
                .enterpriseId(ENTERPRISE_ID)
                .total(new BigDecimal(total))
                .used(new BigDecimal(used))
                .tradable(new BigDecimal(tradable))
                .frozen(new BigDecimal(frozen))
                .build();
    }

    // ==================== 余额与流水 ====================

    @Test
    @DisplayName("入账：可交易与总额同时增加，used 与 frozen 不动")
    void increaseRaisesTradableAndTotalOnly() {
        service.increase(ENTERPRISE_ID, new BigDecimal("50"), "买入", OPERATOR_ID, "AUCTION", 99L);

        ArgumentCaptor<QuotaAccount> acc = ArgumentCaptor.forClass(QuotaAccount.class);
        verify(quotaAccountRepository).save(acc.capture());

        assertThat(acc.getValue().getTradable()).isEqualByComparingTo("90");   // 40 + 50
        assertThat(acc.getValue().getTotal()).isEqualByComparingTo("150");      // 100 + 50
        assertThat(acc.getValue().getUsed()).isEqualByComparingTo("10");
        assertThat(acc.getValue().getFrozen()).isEqualByComparingTo("5");
    }

    @Test
    @DisplayName("流水记录三段 before/after 快照，入账侧 frozen/used 前后相等")
    void ledgerSnapshotIsComplete() {
        service.increase(ENTERPRISE_ID, new BigDecimal("50"), "买入", OPERATOR_ID, "AUCTION", 99L);

        ArgumentCaptor<QuotaTransaction> tx = ArgumentCaptor.forClass(QuotaTransaction.class);
        verify(quotaTransactionRepository).save(tx.capture());
        QuotaTransaction v = tx.getValue();

        assertThat(v.getChangeType()).isEqualTo(QuotaLedgerService.TYPE_INCREASE);
        assertThat(v.getAmount()).isEqualByComparingTo("50");
        assertThat(v.getTradableBefore()).isEqualByComparingTo("40");
        assertThat(v.getTradableAfter()).isEqualByComparingTo("90");
        assertThat(v.getFrozenBefore()).isEqualByComparingTo("5");
        assertThat(v.getFrozenAfter()).isEqualByComparingTo("5");
        assertThat(v.getUsedBefore()).isEqualByComparingTo("10");
        assertThat(v.getUsedAfter()).isEqualByComparingTo("10");
        assertThat(v.getTxNo()).isNotBlank();
    }

    @Test
    @DisplayName("金额精确：小数位不因 BigDecimal 运算丢失（配额按吨带小数）")
    void decimalAmountsAreExact() {
        service.increase(ENTERPRISE_ID, new BigDecimal("0.5703"), "小额入账", OPERATOR_ID, "TEST", null);

        ArgumentCaptor<QuotaTransaction> tx = ArgumentCaptor.forClass(QuotaTransaction.class);
        verify(quotaTransactionRepository).save(tx.capture());
        assertThat(tx.getValue().getTradableAfter()).isEqualByComparingTo("40.5703");
    }

    // ==================== 校验先行 ====================

    @Test
    @DisplayName("金额为 0：拒绝，且余额与流水都未动（校验先行）")
    void zeroAmountRejectedBeforeAnyWrite() {
        assertThatThrownBy(() -> service.increase(
                ENTERPRISE_ID, BigDecimal.ZERO, "零额", OPERATOR_ID, "TEST", null))
                .isInstanceOf(BusinessException.class);

        verify(quotaAccountRepository, never()).save(any());
        verify(quotaTransactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("金额为负：拒绝（负入账等于凭空扣减，可用来洗配额）")
    void negativeAmountRejected() {
        assertThatThrownBy(() -> service.increase(
                ENTERPRISE_ID, new BigDecimal("-1"), "负数", OPERATOR_ID, "TEST", null))
                .isInstanceOf(BusinessException.class);

        verify(quotaAccountRepository, never()).save(any());
        verify(quotaTransactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("金额为 null：拒绝")
    void nullAmountRejected() {
        assertThatThrownBy(() -> service.increase(
                ENTERPRISE_ID, null, "空", OPERATOR_ID, "TEST", null))
                .isInstanceOf(BusinessException.class);

        verify(quotaTransactionRepository, never()).save(any());
    }

    // ==================== 账户懒创建 ====================

    @Test
    @DisplayName("企业不存在：拒绝，且不创建孤儿账户")
    void missingEnterpriseRejectedWithoutOrphanAccount() {
        when(enterpriseRepository.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.increase(
                999L, new BigDecimal("5"), "错ID", OPERATOR_ID, "TEST", null))
                .isInstanceOf(BusinessException.class);

        verify(quotaAccountRepository, never()).save(any());
        verify(quotaTransactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("企业存在但账户不存在：懒创建零余额账户后再入账（新企业不能永久失败）")
    void missingAccountIsCreatedLazily() {
        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(ENTERPRISE_ID))
                .thenReturn(Optional.empty());

        service.increase(ENTERPRISE_ID, new BigDecimal("25"), "首笔入账", OPERATOR_ID, "TEST", null);

        // 懒创建会 save 两次：一次建零余额账户、一次写入账后的余额。
        // 两次捕获到的是同一个对象引用（mock 原样返回），所以不比较「创建时快照」，
        // 只断言最终落库状态与调用次数——这才是「账户被建出来并入账」的可观测证据。
        ArgumentCaptor<QuotaAccount> acc = ArgumentCaptor.forClass(QuotaAccount.class);
        verify(quotaAccountRepository, times(2)).save(acc.capture());
        QuotaAccount credited = acc.getValue();

        assertThat(credited.getEnterpriseId()).isEqualTo(ENTERPRISE_ID);
        assertThat(credited.getTradable()).isEqualByComparingTo("25");
        assertThat(credited.getTotal()).isEqualByComparingTo("25");
        assertThat(credited.getUsed()).isEqualByComparingTo("0");
        assertThat(credited.getFrozen()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("账户字段为 null 时按 0 处理，不抛 NPE（历史行可能是 NULL）")
    void nullAccountFieldsTreatedAsZero() {
        QuotaAccount bare = QuotaAccount.builder().enterpriseId(ENTERPRISE_ID).build();
        bare.setTotal(null);
        bare.setUsed(null);
        bare.setTradable(null);
        bare.setFrozen(null);
        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(ENTERPRISE_ID))
                .thenReturn(Optional.of(bare));

        service.increase(ENTERPRISE_ID, new BigDecimal("3"), "空字段", OPERATOR_ID, "TEST", null);

        ArgumentCaptor<QuotaAccount> acc = ArgumentCaptor.forClass(QuotaAccount.class);
        verify(quotaAccountRepository).save(acc.capture());
        assertThat(acc.getValue().getTradable()).isEqualByComparingTo("3");
        assertThat(acc.getValue().getTotal()).isEqualByComparingTo("3");
    }

    @Test
    @DisplayName("审计字段透传：source / relatedTradeId / operatorId / remark 落到流水")
    void auditFieldsPropagate() {
        service.increase(ENTERPRISE_ID, new BigDecimal("1"), "备注内容", OPERATOR_ID, "P2P", 42L);

        ArgumentCaptor<QuotaTransaction> tx = ArgumentCaptor.forClass(QuotaTransaction.class);
        verify(quotaTransactionRepository).save(tx.capture());
        assertThat(tx.getValue().getSource()).isEqualTo("P2P");
        assertThat(tx.getValue().getRelatedTradeId()).isEqualTo(42L);
        assertThat(tx.getValue().getOperatorId()).isEqualTo(OPERATOR_ID);
        assertThat(tx.getValue().getRemark()).isEqualTo("备注内容");
        assertThat(tx.getValue().getEnterpriseId()).isEqualTo(ENTERPRISE_ID);
    }

    // ==================== 冻结 / 解冻 / 划转（Legacy 内联写点的替代实现） ====================
    //
    // 这组用例存在的理由：此前 8 个逻辑写点（16 次 setter）散落在三个交易服务里就地加减
    // quota_account 的四列，卖方那一半永远没有流水。收敛到本服务后，这里必须证明
    // 「余额动、流水也跟着动」，且失败路径一行都不写。

    @Test
    @DisplayName("冻结：tradable−、frozen+、total 不变，写 FREEZE 流水")
    void freeze_movesTradableToFrozen_andWritesFreezeRow() {
        service.freeze(ENTERPRISE_ID, new BigDecimal("10"), "P2P", OPERATOR_ID, "挂单冻结", 42L);

        ArgumentCaptor<QuotaAccount> acc = ArgumentCaptor.forClass(QuotaAccount.class);
        verify(quotaAccountRepository).save(acc.capture());
        assertThat(acc.getValue().getTradable()).isEqualByComparingTo("30");   // 40 - 10
        assertThat(acc.getValue().getFrozen()).isEqualByComparingTo("15");     // 5 + 10
        assertThat(acc.getValue().getTotal()).isEqualByComparingTo("100");     // 不变
        assertThat(acc.getValue().getUsed()).isEqualByComparingTo("10");

        ArgumentCaptor<QuotaTransaction> tx = ArgumentCaptor.forClass(QuotaTransaction.class);
        verify(quotaTransactionRepository).save(tx.capture());
        QuotaTransaction v = tx.getValue();
        assertThat(v.getChangeType()).isEqualTo(QuotaLedgerService.TYPE_FREEZE);
        assertThat(v.getAmount()).isEqualByComparingTo("10");
        assertThat(v.getTradableBefore()).isEqualByComparingTo("40");
        assertThat(v.getTradableAfter()).isEqualByComparingTo("30");
        assertThat(v.getFrozenBefore()).isEqualByComparingTo("5");
        assertThat(v.getFrozenAfter()).isEqualByComparingTo("15");
        assertThat(v.getRelatedTradeId()).isEqualTo(42L);
        assertThat(v.getEnterpriseId()).isEqualTo(ENTERPRISE_ID);
    }

    @Test
    @DisplayName("冻结：可交易不足 → 抛错，且余额与流水都未动（校验先行）")
    void freeze_rejectsWhenTradableInsufficient_withoutAnyWrite() {
        assertThatThrownBy(() -> service.freeze(
                ENTERPRISE_ID, new BigDecimal("41"), "P2P", OPERATOR_ID, "超额冻结", null))
                .isInstanceOf(BusinessException.class);

        verify(quotaAccountRepository, never()).save(any());
        verify(quotaTransactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("冻结：金额为 0 / 负数 / null 一律拒绝且零写入")
    void freeze_rejectsNonPositiveAmounts_withoutAnyWrite() {
        assertThatThrownBy(() -> service.freeze(ENTERPRISE_ID, BigDecimal.ZERO, "P2P", OPERATOR_ID, "零", null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.freeze(ENTERPRISE_ID, new BigDecimal("-1"), "P2P", OPERATOR_ID, "负", null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.freeze(ENTERPRISE_ID, null, "P2P", OPERATOR_ID, "空", null))
                .isInstanceOf(BusinessException.class);

        verify(quotaAccountRepository, never()).save(any());
        verify(quotaTransactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("解冻：frozen−、tradable+、total 不变，写 UNFREEZE 流水")
    void unfreeze_movesFrozenBackToTradable_andWritesUnfreezeRow() {
        service.unfreeze(ENTERPRISE_ID, new BigDecimal("3"), "AUDIT", OPERATOR_ID, "驳回解冻", 43L);

        ArgumentCaptor<QuotaAccount> acc = ArgumentCaptor.forClass(QuotaAccount.class);
        verify(quotaAccountRepository).save(acc.capture());
        assertThat(acc.getValue().getFrozen()).isEqualByComparingTo("2");      // 5 - 3
        assertThat(acc.getValue().getTradable()).isEqualByComparingTo("43");   // 40 + 3
        assertThat(acc.getValue().getTotal()).isEqualByComparingTo("100");     // 不变

        ArgumentCaptor<QuotaTransaction> tx = ArgumentCaptor.forClass(QuotaTransaction.class);
        verify(quotaTransactionRepository).save(tx.capture());
        QuotaTransaction v = tx.getValue();
        assertThat(v.getChangeType()).isEqualTo(QuotaLedgerService.TYPE_UNFREEZE);
        assertThat(v.getAmount()).isEqualByComparingTo("3");
        assertThat(v.getFrozenBefore()).isEqualByComparingTo("5");
        assertThat(v.getFrozenAfter()).isEqualByComparingTo("2");
        assertThat(v.getTradableBefore()).isEqualByComparingTo("40");
        assertThat(v.getTradableAfter()).isEqualByComparingTo("43");
    }

    @Test
    @DisplayName("解冻：冻结已为 0 → 返回 null、不写流水（0 元流水不得落库）")
    void unfreeze_withNothingFrozen_returnsNullAndWritesNoRow() {
        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(ENTERPRISE_ID))
                .thenReturn(Optional.of(accountWith("100", "10", "45", "0")));

        QuotaTransaction row = service.unfreeze(
                ENTERPRISE_ID, new BigDecimal("20"), "AUCTION", OPERATOR_ID, "撤单解冻", null);

        assertThat(row).isNull();
        verify(quotaAccountRepository, never()).save(any());
        verify(quotaTransactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("划转：卖方 TRANSFER 在前、买方 INCREASE 在后，两行同一 relatedTradeId")
    void transfer_writesSellerRowFirstThenBuyerRow() {
        Long buyerEnterpriseId = 8L;
        QuotaAccount buyerAccount = QuotaAccount.builder()
                .enterpriseId(buyerEnterpriseId)
                .total(new BigDecimal("20")).used(BigDecimal.ZERO)
                .tradable(new BigDecimal("20")).frozen(BigDecimal.ZERO)
                .build();
        when(enterpriseRepository.findById(buyerEnterpriseId)).thenReturn(Optional.of(new Enterprise()));
        when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(buyerEnterpriseId))
                .thenReturn(Optional.of(buyerAccount));

        service.transfer(ENTERPRISE_ID, buyerEnterpriseId, new BigDecimal("5"),
                "P2P", OPERATOR_ID, "成交划转", 77L);

        ArgumentCaptor<QuotaTransaction> tx = ArgumentCaptor.forClass(QuotaTransaction.class);
        verify(quotaTransactionRepository, times(2)).save(tx.capture());
        java.util.List<QuotaTransaction> rows = tx.getAllValues();

        QuotaTransaction sellerRow = rows.get(0);
        assertThat(sellerRow.getEnterpriseId()).isEqualTo(ENTERPRISE_ID);
        assertThat(sellerRow.getChangeType()).isEqualTo(QuotaLedgerService.TYPE_TRANSFER);
        assertThat(sellerRow.getAmount()).isEqualByComparingTo("5");
        assertThat(sellerRow.getFrozenBefore()).isEqualByComparingTo("5");
        assertThat(sellerRow.getFrozenAfter()).isEqualByComparingTo("0");
        assertThat(sellerRow.getTradableBefore()).isEqualByComparingTo("40");
        assertThat(sellerRow.getTradableAfter()).isEqualByComparingTo("40"); // 卖方可交易不变
        assertThat(sellerRow.getUsedBefore()).isEqualByComparingTo("10");
        assertThat(sellerRow.getUsedAfter()).isEqualByComparingTo("10");

        QuotaTransaction buyerRow = rows.get(1);
        assertThat(buyerRow.getEnterpriseId()).isEqualTo(buyerEnterpriseId);
        assertThat(buyerRow.getChangeType()).isEqualTo(QuotaLedgerService.TYPE_INCREASE);
        assertThat(buyerRow.getTradableBefore()).isEqualByComparingTo("20");
        assertThat(buyerRow.getTradableAfter()).isEqualByComparingTo("25");

        // 两行必须能被同一笔成交串起来
        assertThat(sellerRow.getRelatedTradeId()).isEqualTo(77L);
        assertThat(buyerRow.getRelatedTradeId()).isEqualTo(77L);

        // 卖方总额同减（所有权转出），买方总额同增
        assertThat(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(ENTERPRISE_ID)
                .orElseThrow().getTotal()).isEqualByComparingTo("95");
        assertThat(buyerAccount.getTotal()).isEqualByComparingTo("25");
    }

    @Test
    @DisplayName("划转：卖方冻结不足 → 抛错，两行流水都不写（原子划转的核心断言）")
    void transfer_rejectsWhenSellerFrozenInsufficient_withoutAnyWrite() {
        assertThatThrownBy(() -> service.transfer(ENTERPRISE_ID, 8L, new BigDecimal("50"),
                "P2P", OPERATOR_ID, "超量划转", 78L))
                .isInstanceOf(BusinessException.class);

        verify(quotaAccountRepository, never()).save(any());
        verify(quotaTransactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("三个新类型的六值快照完整：used 前后相等、冻结/可交易前后值都非空")
    void newChangeTypes_writeCompleteSixValueSnapshots() {
        service.freeze(ENTERPRISE_ID, new BigDecimal("2"), "AUCTION", OPERATOR_ID, "冻结", 1L);
        service.unfreeze(ENTERPRISE_ID, new BigDecimal("3"), "AUCTION", OPERATOR_ID, "解冻", 2L);

        ArgumentCaptor<QuotaTransaction> tx = ArgumentCaptor.forClass(QuotaTransaction.class);
        verify(quotaTransactionRepository, times(2)).save(tx.capture());

        for (QuotaTransaction v : tx.getAllValues()) {
            assertThat(v.getTradableBefore()).isNotNull();
            assertThat(v.getTradableAfter()).isNotNull();
            assertThat(v.getFrozenBefore()).isNotNull();
            assertThat(v.getFrozenAfter()).isNotNull();
            assertThat(v.getUsedBefore()).isEqualTo(v.getUsedAfter());
            assertThat(v.getTradableAfter().subtract(v.getTradableBefore())
                    .add(v.getFrozenAfter().subtract(v.getFrozenBefore())))
                    .as("冻结/解冻只在 tradable 与 frozen 之间搬运，两侧变动必须相抵")
                    .isEqualByComparingTo("0");
        }
    }
}
