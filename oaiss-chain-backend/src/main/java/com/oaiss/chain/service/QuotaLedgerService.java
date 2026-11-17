package com.oaiss.chain.service;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.entity.QuotaTransaction;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.QuotaAccountRepository;
import com.oaiss.chain.repository.QuotaTransactionRepository;
import com.oaiss.chain.util.CommonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

/**
 * 配额账户写入口。
 *
 * <p><b>一、本服务是配额账户的唯一写入口。</b>
 * 账户余额落在 {@code quota_account}（{@link QuotaAccount}），
 * {@code enterprise} 不再承载任何余额列——Phase 17 的 V1 基线已删除
 * {@code carbon_quota / carbon_used / carbon_tradable / carbon_frozen} 四列（D-18-01）。
 *
 * <p><b>二、只保留两个语义化操作。</b>
 * <ul>
 *   <li>{@link #increase}：买入 / 兑换入账（{@code total} 与 {@code tradable} 同增）</li>
 *   <li>{@link #revokeAllocation}：配额发放冲正（{@code total} 与 {@code tradable} 同减，
 *       {@code used} 绝不动）</li>
 * </ul>
 * 冻结、解冻、卖方结算、成交扣减、驳回回滚、按报告发放这六个操作已于 Phase 18 删除：
 * 它们的生产调用方为零（REQ-D4-03），保留等于永久维护一套不会被执行的余额变更路径。
 *
 * <p><b>三、每次变动都留一条流水</b>，使额度变动事后可逐笔归因。成交审核的裁决依据、
 * 额度周期上限、监管穿透，三者都依赖这条能力。相邻两条流水的
 * {@code tradableAfter} / {@code tradableBefore} 必须相等，可逐笔对账。
 *
 * <p><b>四、校验先行</b>：任何操作失败时<b>不得</b>改变余额、<b>不得</b>写流水。
 *
 * <p><b>MANDATORY 传播</b>：本服务必须加入调用方事务——入账与冲正都是
 * 「改余额 + 写流水 + 改业务状态」的原子操作，账本脱离调用方事务会造成
 * 余额变了而流水没写（或反之）的半截状态。
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuotaLedgerService {

    /** 买入增加：可交易与总额同时上升 */
    public static final String TYPE_INCREASE = "INCREASE";

    /** 配额发放来源标识 */
    public static final String SOURCE_AUDIT = "AUDIT";

    /** 配额冲正流水类型 */
    public static final String TYPE_ALLOCATION_REVOKE = "ALLOCATION_REVOKE";

    private final EnterpriseRepository enterpriseRepository;
    private final QuotaAccountRepository quotaAccountRepository;
    private final QuotaTransactionRepository quotaTransactionRepository;

    /**
     * 买入增加（买方侧）：配额与可交易同时上升。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public QuotaTransaction increase(Long enterpriseId, BigDecimal amount, String remark,
                                     Long operatorId, String source, Long relatedTradeId) {
        requirePositive(amount, "买入增加");
        QuotaAccount account = loadOrCreateAccount(enterpriseId);

        BigDecimal tradableBefore = nz(account.getTradable());
        BigDecimal frozenBefore = nz(account.getFrozen());
        BigDecimal used = nz(account.getUsed());

        BigDecimal tradableAfter = tradableBefore.add(amount);
        account.setTradable(tradableAfter);
        account.setTotal(nz(account.getTotal()).add(amount));
        quotaAccountRepository.save(account);

        // 入账不改 used，故 usedBefore 与 usedAfter 相等
        return writeLedgerWithReport(account.getEnterpriseId(), TYPE_INCREASE, amount,
                tradableBefore, tradableAfter, frozenBefore, frozenBefore,
                used, used,
                source, null, operatorId, remark, null, null);
    }

    /**
     * 配额冲正：{@code total} 与 {@code tradable} <b>同减</b>，{@code used} <b>绝不动</b>。
     *
     * <p>方向说明（这也是它不能与任何「回滚」类操作互换的原因）：
     * <pre>
     * revoke():       tradable -= amount;  used 不动;   total -= amount
     * 回滚一笔扣减:    tradable += amount;  used -= amount;  total 不动
     * </pre>
     * 用后者做配额冲正会造成：{@code tradable} 凭空增加（企业白拿一份可交易额度）、
     * {@code used} 被扣减（抹掉真实履约消耗）、{@code total} 不下降
     * （配额总量永久虚高）。恒等式 {@code total = used + tradable + frozen} 当场破裂。
     *
     * <p>前置条件：调用方必须已确认该批配额<b>未被动用</b>（used 未增长、无冻结）。
     * 本方法只校验 tradable 是否足够。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public QuotaTransaction revokeAllocation(Long enterpriseId, BigDecimal amount, String remark,
                                             Long operatorId, Long relatedReportId) {
        requirePositive(amount, "配额冲正");
        QuotaAccount account = loadOrCreateAccount(enterpriseId);

        BigDecimal tradableBefore = nz(account.getTradable());
        BigDecimal frozenBefore = nz(account.getFrozen());
        BigDecimal used = nz(account.getUsed());

        if (tradableBefore.compareTo(amount) < 0) {
            // 走到这里说明调用方的"未动用"判据有漏（例如内联余额被绕过账本改动）。
            // 不做负余额兜底——那正是「用负余额掩盖问题」的反模式。
            throw new BusinessException(ErrorCode.INSUFFICIENT_QUOTA,
                    String.format("可交易配额不足，无法冲正：当前 %s 吨，需冲正 %s 吨",
                            tradableBefore.toPlainString(), amount.toPlainString()));
        }

        BigDecimal tradableAfter = tradableBefore.subtract(amount);
        BigDecimal totalBefore = nz(account.getTotal());
        BigDecimal totalAfter = totalBefore.subtract(amount);

        account.setTradable(tradableAfter);
        account.setTotal(totalAfter);
        // used 不动：发放时就没动它，冲正也不该动
        quotaAccountRepository.save(account);

        log.info("配额冲正: enterprise={}, report={}, amount={}, total {} -> {}, tradable {} -> {}",
                enterpriseId, relatedReportId, amount,
                totalBefore, totalAfter, tradableBefore, tradableAfter);

        // 冲正行 allocation_key 留 NULL：MySQL 唯一索引不约束 NULL，
        // 若填 reportId 会与重发的新序号冲突（同一 key 只能发一次，但冲正可以多次）
        return writeLedgerWithReport(account.getEnterpriseId(), TYPE_ALLOCATION_REVOKE, amount,
                tradableBefore, tradableAfter, frozenBefore, frozenBefore,
                used, used,
                SOURCE_AUDIT, relatedReportId, operatorId, remark, null, null);
    }

    // ==================== 内部方法 ====================

    /**
     * 取企业配额账户，不存在则建一条零余额行。
     *
     * <p><b>先校验企业存在</b>：懒创建若跳过这一步，会为拼错的 enterpriseId 建出孤儿账户，
     * 而孤儿账户的余额永远无人对账。
     *
     * <p><b>为什么允许创建而不是直接报错</b>：种子数据只给 3 个企业插了账户行，
     * 真实环境新增企业时账户必须能懒创建；否则 {@code POST /carbon-coin/redeem-quota}
     * 会对所有非种子企业永久失败。
     *
     * <p>创建是隐性写路径，必须留日志——否则事后无法归因「这个账户是哪次请求建出来的」。
     */
    private QuotaAccount loadOrCreateAccount(Long enterpriseId) {
        enterpriseRepository.findById(enterpriseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND,
                        "企业不存在: " + enterpriseId));

        return quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(enterpriseId)
                .orElseGet(() -> {
                    log.info("为 enterpriseId={} 创建零余额配额账户", enterpriseId);
                    return quotaAccountRepository.save(QuotaAccount.builder()
                            .enterpriseId(enterpriseId)
                            .total(BigDecimal.ZERO)
                            .used(BigDecimal.ZERO)
                            .tradable(BigDecimal.ZERO)
                            .frozen(BigDecimal.ZERO)
                            .build());
                });
    }

    private void requirePositive(BigDecimal amount, String action) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, action + "数量必须为正数");
        }
    }

    private BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 配额变动流水写入（带报告维度与发放幂等键）。
     *
     * @param enterpriseId   企业ID。必须取账户的 {@code enterpriseId} 而非账户主键
     *                       {@code account.getId()}——两者在种子数据里恰好都是 1/2/3，
     *                       只有新企业才暴露，写错会让流水按错误企业归因
     * @param usedBefore     变动前已用快照
     * @param usedAfter      变动后已用快照（入账与冲正都不改 used，故两者相等）
     * @param allocationKey  发放幂等键 {@code reportId#seq}；冲正传 null
     * @param allocationSeq  发放序号；冲正传 null
     */
    private QuotaTransaction writeLedgerWithReport(Long enterpriseId, String changeType,
                                                   BigDecimal amount,
                                                   BigDecimal tradableBefore, BigDecimal tradableAfter,
                                                   BigDecimal frozenBefore, BigDecimal frozenAfter,
                                                   BigDecimal usedBefore, BigDecimal usedAfter,
                                                   String source, Long relatedReportId,
                                                   Long operatorId, String remark,
                                                   String allocationKey, Integer allocationSeq) {
        QuotaTransaction record = QuotaTransaction.builder()
                .txNo(CommonUtils.generateTradeId())
                .enterpriseId(enterpriseId)
                .changeType(changeType)
                .amount(amount)
                .tradableBefore(tradableBefore)
                .tradableAfter(tradableAfter)
                .frozenBefore(frozenBefore)
                .frozenAfter(frozenAfter)
                .usedBefore(usedBefore)
                .usedAfter(usedAfter)
                .source(source)
                .relatedReportId(relatedReportId)
                .operatorId(operatorId)
                .remark(remark)
                .allocationKey(allocationKey)
                .allocationSeq(allocationSeq)
                .build();
        return quotaTransactionRepository.save(record);
    }
}