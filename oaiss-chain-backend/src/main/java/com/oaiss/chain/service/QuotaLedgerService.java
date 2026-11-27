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
 * <p><b>二、语义化操作共四个，每个对应一种真实存在的余额变更。</b>
 * <ul>
 *   <li>{@link #increase}：买入 / 兑换入账（{@code total} 与 {@code tradable} 同增）</li>
 *   <li>{@link #freeze}：挂单冻结（{@code tradable → frozen}，{@code total} 不变）</li>
 *   <li>{@link #unfreeze}：撤单/驳回解冻（{@code frozen → tradable}，{@code total} 不变）</li>
 *   <li>{@link #transfer}：成交划转（卖方 {@code frozen−, total−}，买方 {@code tradable+, total+}，
 *       一次调用两行流水）</li>
 * </ul>
 * 这四个之外<b>不允许</b>存在任何直接改 {@code quota_account} 四列的代码路径：
 * 冻结、解冻、卖方结算此前以「调用方内联 set」的形式散落在三个交易服务里（8 个写点 /
 * 16 次 setter），每一处都是「余额变了、流水没写」的候选。收敛到此处的直接收益是
 * 每笔变动都有 {@code FREEZE/UNFREEZE/TRANSFER/INCREASE} 流水可归因。
 * 按报告发放已于 Phase 21 删除（配额只算不发），{@code ROLLBACK} 刻意不实现——
 * 驳回的语义是真解冻（{@code frozen−, tradable+}），写 {@code UNFREEZE + source=AUDIT}
 * 才准确，凭空造一个没有业务定义的 {@code ROLLBACK} 写点等于给账本加噪音。
 *
 * <p><b>三、每次变动都留一条流水</b>，使额度变动事后可逐笔归因。成交审核的裁决依据、
 * 额度周期上限、监管穿透，三者都依赖这条能力。相邻两条流水的
 * {@code tradableAfter} / {@code tradableBefore} 必须相等，可逐笔对账。
 *
 * <p><b>四、校验先行</b>：任何操作失败时<b>不得</b>改变余额、<b>不得</b>写流水。
 *
 * <p><b>MANDATORY 传播</b>：本服务必须加入调用方事务——入账是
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
    /** 挂单冻结：可交易 → 冻结，总额不变 */
    public static final String TYPE_FREEZE = "FREEZE";
    /** 解冻：冻结 → 可交易，总额不变 */
    public static final String TYPE_UNFREEZE = "UNFREEZE";
    /** 成交划转：卖方冻结与总额同减（一行），买方可交易与总额同增（另一行） */
    public static final String TYPE_TRANSFER = "TRANSFER";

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

        // 入账不改 used，故 usedBefore 与 usedAfter 相等。
        // relatedReportId 与 relatedTradeId 互斥：入账源自交易而非报告发放，故前者为 null。
        return writeLedgerWithReport(account.getEnterpriseId(), TYPE_INCREASE, amount,
                tradableBefore, tradableAfter, frozenBefore, frozenBefore,
                used, used,
                source, null, operatorId, remark, null, null, relatedTradeId);
    }

    /**
     * 挂单冻结：{@code tradable−}、{@code frozen+}、{@code total} 不变。
     *
     * <p><b>刻意不懒创建账户</b>：不存在的账户没有「可冻结」的东西，懒创建等于掩盖
     * 「上游丢了账户」这个真实缺陷——而这个缺陷会让冻结的配额凭空出现在一个零余额账户上。
     * 这与 {@link #increase} 的策略（{@code loadOrCreateAccount}）不同，是刻意的不对称：
     * 入账可以建账户，冻结必须有账户。
     *
     * @return 写入的 {@code FREEZE} 流水
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public QuotaTransaction freeze(Long enterpriseId, BigDecimal amount, String source,
                                   Long operatorId, String remark, Long relatedTradeId) {
        requirePositive(amount, "冻结");
        QuotaAccount account = loadAccount(enterpriseId);

        BigDecimal tradableBefore = nz(account.getTradable());
        BigDecimal frozenBefore = nz(account.getFrozen());
        BigDecimal used = nz(account.getUsed());
        if (tradableBefore.compareTo(amount) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "可交易配额不足: 可交易=" + tradableBefore.toPlainString()
                            + ", 需冻结=" + amount.toPlainString());
        }

        BigDecimal tradableAfter = tradableBefore.subtract(amount);
        BigDecimal frozenAfter = frozenBefore.add(amount);
        account.setTradable(tradableAfter);
        account.setFrozen(frozenAfter);
        quotaAccountRepository.save(account);

        // 冻结不改 used，故 usedBefore 与 usedAfter 相等（与 increase 同口径）。
        return writeLedgerWithReport(account.getEnterpriseId(), TYPE_FREEZE, amount,
                tradableBefore, tradableAfter, frozenBefore, frozenAfter,
                used, used,
                source, null, operatorId, remark, null, null, relatedTradeId);
    }

    /**
     * 解冻：{@code frozen−}、{@code tradable+}、{@code total} 不变。
     *
     * <p>请求量超过冻结量时按 <b>clamp 后的实际量</b> 记账（对齐审核驳回路径原有的
     * {@code quantity.min(currentFrozen)} 容错），否则流水 amount 与账户变动不一致，
     * 等于亲手制造一条对不上的账。
     *
     * <p>clamp 后为 0（frozen 已经是 0）时<b>不写流水</b>、不落库、返回 {@code null}：
     * 0 元流水会污染逐笔对账与笔数统计，且不携带任何信息。
     *
     * @return 写入的 {@code UNFREEZE} 流水；无可解冻金额时为 {@code null}
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public QuotaTransaction unfreeze(Long enterpriseId, BigDecimal amount, String source,
                                     Long operatorId, String remark, Long relatedTradeId) {
        requirePositive(amount, "解冻");
        QuotaAccount account = loadAccount(enterpriseId);

        BigDecimal frozenBefore = nz(account.getFrozen());
        BigDecimal actual = amount.min(frozenBefore);
        if (actual.compareTo(BigDecimal.ZERO) <= 0) {
            log.warn("配额解冻跳过：enterpriseId={} 请求解冻 {}，但冻结余额为 0，不写流水",
                    enterpriseId, amount.toPlainString());
            return null;
        }

        BigDecimal tradableBefore = nz(account.getTradable());
        BigDecimal tradableAfter = tradableBefore.add(actual);
        BigDecimal frozenAfter = frozenBefore.subtract(actual);
        BigDecimal used = nz(account.getUsed());
        account.setTradable(tradableAfter);
        account.setFrozen(frozenAfter);
        quotaAccountRepository.save(account);

        return writeLedgerWithReport(account.getEnterpriseId(), TYPE_UNFREEZE, actual,
                tradableBefore, tradableAfter, frozenBefore, frozenAfter,
                used, used,
                source, null, operatorId, remark, null, null, relatedTradeId);
    }

    /**
     * 成交划转：卖方 {@code frozen−, total−}（一行 {@code TRANSFER}）+
     * 买方 {@code tradable+, total+}（一行 {@code INCREASE}）。
     *
     * <p><b>为什么必须是单个方法，而不是「卖方转出 + 买方 increase」两段</b>：
     * 历史上所有配额错账都是两段式造成的——卖方在调用方内联改、买方走账本，
     * 于是漏一段、顺序错、异常路径只回滚一半，全都没人发现。合成一个方法后，
     * 两行流水要么都写要么都不写，调用方<b>不可能</b>只写一半。
     *
     * <p>卖方 {@code tradable} 不变（配额在挂单时已从可交易挪到冻结），
     * 因此卖方行的 {@code tradableBefore == tradableAfter} 是事实陈述。
     *
     * @throws BusinessException 卖方冻结不足时抛出，且两行流水都不写
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void transfer(Long sellerEnterpriseId, Long buyerEnterpriseId, BigDecimal amount,
                         String source, Long operatorId, String remark, Long relatedTradeId) {
        requirePositive(amount, "配额划转");

        QuotaAccount seller = loadAccount(sellerEnterpriseId);
        BigDecimal frozenBefore = nz(seller.getFrozen());
        if (frozenBefore.compareTo(amount) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "卖方冻结配额不足以完成交割: 冻结=" + frozenBefore.toPlainString()
                            + ", 需扣减=" + amount.toPlainString());
        }

        BigDecimal tradable = nz(seller.getTradable());
        BigDecimal frozenAfter = frozenBefore.subtract(amount);
        BigDecimal totalAfter = nz(seller.getTotal()).subtract(amount);
        seller.setFrozen(frozenAfter);
        seller.setTotal(totalAfter);
        quotaAccountRepository.save(seller);

        // 卖方行先写：它承载「所有权转出」，是这笔划转的因。
        writeLedgerWithReport(seller.getEnterpriseId(), TYPE_TRANSFER, amount,
                tradable, tradable, frozenBefore, frozenAfter,
                nz(seller.getUsed()), nz(seller.getUsed()),
                source, null, operatorId, remark, null, null, relatedTradeId);

        // 买方行复用既有入账路径（同一事务内，第二行）。
        increase(buyerEnterpriseId, amount, remark, operatorId, source, relatedTradeId);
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

    /**
     * 取企业配额账户，<b>不存在则报错（不懒创建）</b>。
     *
     * <p>冻结/解冻/划转三者都要求账户已存在：账户不存在意味着上游丢了资产载体，
     * 此时懒创建只会把「冻结/转出」落在一个零余额账户上，把真实缺陷伪装成正常。
     *
     * <p>与 {@link #loadOrCreateAccount} 的差异是刻意的，不是遗漏。
     */
    private QuotaAccount loadAccount(Long enterpriseId) {
        return quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(enterpriseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND,
                        "配额账户不存在: enterpriseId=" + enterpriseId));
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
     * <p>Phase 21 删除 {@code revokeAllocation} 后，调用方为 {@link #increase}
     * 与 {@link #freeze}/{@link #unfreeze}/{@link #transfer}——四种余额变更共用同一条写入口，
     * 六值快照的填法由各调用方保证；
     * {@code allocationKey} / {@code allocationSeq} 仍然保留为 {@code null}——
     * 它们是流水表的历史列（发放序号＋幂等键），删列属于独立的结构变更，不在本轮范围。</p>
     *
     * @param enterpriseId   企业ID。必须取账户的 {@code enterpriseId} 而非账户主键
     *                       {@code account.getId()}——两者在种子数据里恰好都是 1/2/3，
     *                       只有新企业才暴露，写错会让流水按错误企业归因
     * @param usedBefore     变动前已用快照
     * @param usedAfter      变动后已用快照（入账不改 used，故两者相等）
     * @param allocationKey  发放幂等键 {@code reportId#seq}；当前调用方恒传 null
     * @param allocationSeq  发放序号；当前调用方恒传 null
     */
    /**
     * 写一条配额变动流水。
     *
     * <p><b>relatedTradeId 是必传项，不是可选装饰</b>：{@link QuotaTransaction} 里
     * {@code relatedTradeId} 与 {@code relatedReportId} 互斥——一笔配额变动要么源自
     * 交易成交，要么源自报告发放。旧实现签名收下了 {@code relatedTradeId} 却在本方法
     * 里根本没有这个参数，于是每条「买入增加」流水都不带交易关联，事后无法从账本
     * 反查「这批配额是哪笔成交带来的」。审计链因此断在最后一环。</p>
     */
    private QuotaTransaction writeLedgerWithReport(Long enterpriseId, String changeType,
                                                   BigDecimal amount,
                                                   BigDecimal tradableBefore, BigDecimal tradableAfter,
                                                   BigDecimal frozenBefore, BigDecimal frozenAfter,
                                                   BigDecimal usedBefore, BigDecimal usedAfter,
                                                   String source, Long relatedReportId,
                                                   Long operatorId, String remark,
                                                   String allocationKey, Integer allocationSeq,
                                                   Long relatedTradeId) {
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
                .relatedTradeId(relatedTradeId)
                .operatorId(operatorId)
                .remark(remark)
                .allocationKey(allocationKey)
                .allocationSeq(allocationSeq)
                .build();
        return quotaTransactionRepository.save(record);
    }
}