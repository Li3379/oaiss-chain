package com.oaiss.chain.service;

import com.oaiss.chain.annotation.DistributedLock;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.entity.AuctionOrder;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.MatchingResult;
import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.entity.TradeAudit;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.enums.AuctionOrderStatusEnum;
import com.oaiss.chain.enums.CreditEventTypeEnum;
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
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;

/**
 * 成交审核服务：把「成交」与「结算」拆开的那一半。
 *
 * <p>核心不变量（由 TradeAuditServiceTest 逐条守住）：
 * <ol>
 *   <li><b>只有待审可裁决</b>——已通过/已驳回再裁决必须失败。这不是幂等，
 *       而是明确拒绝：重复裁决意味着重复结算，钱会凭空多出来</li>
 *   <li><b>驳回必须回滚而非冲正</b>——待审期资产从未转移；P2P 是纯解冻卖方配额。
 *       拍卖则必须「吨数回到盘口」与「抵押是否释放」严格配对：单未撤就把钱/配额
 *       继续冻结，单已撤才按本笔匹配量释放本笔抵押。绝不能在吨数回退的同时保留
 *       整单冻结、也不能在单还挂着时释放抵押（那会让盘口出现无抵押吨数）</li>
 *   <li><b>驳回必须扣分并归因</b>——CreditEvent 要能指回这笔交易</li>
 *   <li><b>裁决必须留痕</b>——审核人、时间、意见、命中的风险理由全部落库</li>
 * </ol>
 *
 * <p>审核通过才发 {@code TradeCompletedEvent}：链上存证一旦写入不可改，
 * 「未审先上链」会让链上数据成为半成品。这与报告域「审核通过即自动上链」
 * 的既有语义一致。
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
@SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "构造器注入的是 Spring 单例仓储、服务与事件发布器 Bean，Lombok 持有引用是框架约定。")
public class TradeAuditService {

    private final TransactionRepository transactionRepository;
    private final TradeAuditRepository tradeAuditRepository;
    private final EnterpriseRepository enterpriseRepository;
    /** 配额账本：用于审核通过时为买方增加入账（deliverQuota） */
    private final QuotaLedgerService quotaLedgerService;
    private final QuotaAccountRepository quotaAccountRepository;
    private final CreditScoreService creditScoreService;
    private final CarbonCoinService carbonCoinService;
    private final NotificationService notificationService;
    private final ApplicationEventPublisher eventPublisher;
    /** 拍卖买方锁定额反查（BUG-06）：matching_result → auction_order.frozen_amount */
    private final MatchingResultRepository matchingResultRepository;
    private final AuctionOrderRepository auctionOrderRepository;
    /** 审核员资质证书门禁（TASK-PHASE5-01：消除与 CarbonService 资质断层） */
    private final CertificateGateService certificateGateService;

    /**
     * 分页查询审核工单。
     *
     * @param status            审核态；null 表示全部
     * @param page              页码（1-based）
     * @param size              每页大小
     * @param enterpriseKeyword 企业名称/信用代码关键词（可选，供监管与审核员按企业检索）
     */
    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<TradeAudit> listByStatus(
            Integer status, Integer page, Integer size, String enterpriseKeyword) {
        int safePage = page == null || page < 1 ? 1 : page;
        int safeSize = size == null || size < 1 ? 20 : Math.min(size, 200);
        org.springframework.data.domain.Pageable pageable =
                org.springframework.data.domain.PageRequest.of(safePage - 1, safeSize,
                        org.springframework.data.domain.Sort.by(
                                org.springframework.data.domain.Sort.Direction.ASC, "createdAt"));

        // 关键词检索暂未接入（需要 join 企业表），先按状态返回，避免假装支持
        if (status == null) {
            return tradeAuditRepository.findAll(pageable);
        }
        return tradeAuditRepository.findByAuditStatusAndDeletedFalseOrderByCreatedAtAsc(status, pageable);
    }

    /**
     * 创建待审记录。由撮合路径在分流器判定需要人工审核时调用。
     *
     * <p><b>为什么必须防重（A4）：</b>工单是结算的凭据——每张待审工单被「通过」都会
     * 走一次 {@link #approve} 的完整结算。同一笔交易若产生两张待审工单，两次通过
     * 就是两次扣款/划转，钱凭空多出来。两道闸：
     * <ol>
     *   <li>前置查重：同交易已有待审工单则显式失败。刻意<b>不</b>做成幂等返回旧单——
     *       幂等返回会让调用方以为「这笔是我刚建的」，掩盖状态机本该拦住的那次重复确认；</li>
     *   <li>库层唯一索引 {@code uk_trade_audit_trade_status (trade_id, audit_status)}：
     *       并发下两个事务都可能通过前置查重，最后一道由数据库拒绝。</li>
     * </ol>
     *
     * @param tradeId     交易ID
     * @param riskReasons 分流器给出的风险理由列表
     */
    @Transactional
    public TradeAudit createPendingAudit(Long tradeId, List<String> riskReasons) {
        Transaction trade = loadTrade(tradeId);

        tradeAuditRepository
                .findFirstByTradeIdAndAuditStatusAndDeletedFalse(tradeId, TradeAudit.AUDIT_PENDING)
                .ifPresent(existing -> {
                    throw new BusinessException(ErrorCode.ORDER_ALREADY_EXISTS,
                            "该交易已有待审核工单，不可重复建单（tradeId=" + tradeId
                                    + ", auditId=" + existing.getId() + "）");
                });

        trade.setAuditStatus(TradeAudit.AUDIT_PENDING);
        transactionRepository.save(trade);

        TradeAudit record = TradeAudit.builder()
                .tradeId(tradeId)
                .auditStatus(TradeAudit.AUDIT_PENDING)
                .riskReasons(toJsonArray(riskReasons))
                .build();
        try {
            return tradeAuditRepository.save(record);
        } catch (DataIntegrityViolationException e) {
            // 前置查重没拦住（并发事务尚未提交）→ 唯一索引兜底。
            // 保留 cause：日志里要能区分唯一键冲突与非空/外键等其它完整性违规。
            throw new BusinessException(ErrorCode.ORDER_ALREADY_EXISTS,
                    "该交易已有待审核工单，不可重复建单（tradeId=" + tradeId + "）", e);
        }
    }

    /**
     * 审核通过：**此时才真正结算**，然后上链。
     *
     * <p><b>待审期间的资产状态按交易类型不同（2026-11-28 更正，此前这段 javadoc 与代码相反）：</b></p>
     * <ul>
     *   <li><b>拍卖（AUCTION）</b>：卖方配额与<b>买方碳币</b>在挂单时就已冻结，待审期间两者
     *       一直保持冻结态，通过时才发生第一次资产移动。</li>
     *   <li><b>P2P</b>：<b>只冻结卖方配额</b>，买方碳币不在挂单时托管。通过时买方的货款
     *       是直接在 {@link CarbonCoinService#buyQuota} 里从<b>可用余额</b>扣的
     *       （见本类结算分支与 {@code isAuctionTrade} 的注释）。</li>
     * </ul>
     *
     * <p><b>由此带来的已知边界（已登记于 GSD-STATUS.md「已知缺口」）</b>：P2P 买方在
     * 「挂单 → 审核通过」之间可以把碳币花掉，导致通过时余额不足、结算失败。
     * 这属既有设计（BUG-06 划定的边界），不在本方法内兜底；要根治需在挂单阶段
     * 托管买方货款，牵动账本恒等式与驳回解冻路径，须单独立项。</p>
     *
     * <p>驳回路径：两种类型都退化为「解冻卖方配额 + 按责任方扣信誉分」——因为买方从未被冻结。</p>
     */
    @DistributedLock(key = "'trade:audit:' + #tradeId", expireTime = 30, waitTime = 0)
    @Transactional
    public void approve(Long tradeId, Long auditorId, String remark) {
        certificateGateService.assertReviewerQualifiedByUserId(auditorId);
        Transaction trade = loadTrade(tradeId);
        requirePending(trade, "通过");
        requireRemark(remark);

        BigDecimal quantity = trade.getQuantity();

        if (!isAuctionTrade(trade)) {
            BigDecimal totalAmount = trade.getTotalAmount();
            // 1. 碳币资金货款两讫结算 (DVP)
            // 买方扣除可用碳币（记录 BUY_QUOTA 流水凭证，累加 totalSpent）
            carbonCoinService.buyQuota(trade.getBuyerId(), totalAmount, quantity, trade.getId());
            // 卖方全额入账碳币货款（记录 SELL_QUOTA 流水凭证）
            carbonCoinService.sellQuota(trade.getSellerId(), totalAmount, quantity, trade.getId());

            // 2. 配额标的所有权交割
            deliverQuota(trade, quantity, "P2P", "P2P成交配额划转");
        } else {
            // 针对 AUCTION 交易类型 (TradeTypeEnum.AUCTION)
            // 0. 解析本笔撮合的完整结算上下文：缺任一单据/金额不一致即整笔回滚。
            //    旧实现缺数据时静默降级，留下「交易已 COMPLETED、钱却没退也没扣」的假结算。
            Settlement settlement = resolveSettlement(trade);
            // 1. 买方侧扣减本笔冻结资金并退还本笔限价差额
            settleAuctionBuyer(trade, settlement);
            // 2. 卖方侧入账实际成交总额碳币（对齐 DoubleAuctionService.java:461）
            carbonCoinService.sellQuota(trade.getSellerId(), trade.getTotalAmount(), quantity, trade.getId());
            // 3. 配额交割：卖方扣冻结/总额、买方增可交易/总额，由一次账本 transfer 写两行流水
            deliverQuota(trade, quantity, "AUCTION", "双向拍卖撮合成交配额划转");
            // 4. 撮合记录随结算同一事务推进为「已结算」：与钱、额度、事件同一提交，
            //    任一失败整体回滚，状态不会单独前进。不校验旧 status（历史待审行是旧值）。
            settlement.match().setStatus(MatchingStatusEnum.SETTLED.getCode());
            settlement.match().setSettledAt(LocalDateTime.now());
            matchingResultRepository.save(settlement.match());
        }

        // 3) 状态落定
        trade.setAuditStatus(TradeAudit.AUDIT_APPROVED);
        trade.setStatus(TradeStatusEnum.COMPLETED.getCode());
        trade.setCompletedAt(LocalDateTime.now());
        trade.setAuditRemark(remark);
        transactionRepository.save(trade);

        writeAuditRecord(tradeId, TradeAudit.AUDIT_APPROVED, auditorId, remark, null);

        // 4) 结算完成后才上链：链上存证不可修改，未审先上链会让链上数据成为半成品
        String tradeDataJson = buildTradeDataJson(trade, auditorId);
        eventPublisher.publishEvent(
                new com.oaiss.chain.event.TradeCompletedEvent(this, trade.getId(), tradeDataJson));

        notifyBothParties(trade, "成交审核通过",
                "您的成交已通过审核，额度与资金已结算完成。");

        log.info("成交审核通过并结算: tradeId={}, auditorId={}", tradeId, auditorId);
    }

    /**
     * 审核驳回：拍卖回退本笔吨数并按撤单状态配对释放抵押，P2P 为纯解冻；不做冲正。
     */
    @DistributedLock(key = "'trade:audit:' + #tradeId", expireTime = 30, waitTime = 0)
    @Transactional
    public void reject(Long tradeId, Long auditorId, String remark, String reason) {
        reject(tradeId, auditorId, remark, reason, "BOTH");
    }

    /**
     * 审核驳回（含违约责任主体指定，TASK-PHASE5-05）。
     *
     * @param tradeId          交易ID
     * @param auditorId        审核员ID
     * @param remark           审核意见
     * @param reason           驳回理由代码
     * @param responsibleParty 违约责任主体（BUYER / SELLER / BOTH）
     */
    @DistributedLock(key = "'trade:audit:' + #tradeId", expireTime = 30, waitTime = 0)
    @Transactional
    public void reject(Long tradeId, Long auditorId, String remark, String reason, String responsibleParty) {
        certificateGateService.assertReviewerQualifiedByUserId(auditorId);
        Transaction trade = loadTrade(tradeId);
        requirePending(trade, "驳回");
        requireRemark(remark);

        BigDecimal quantity = trade.getQuantity();

        // 信誉扣分按 enterpriseId 记账，需从 userId 换算（仅驳回路径使用）
        Long sellerEnterpriseId = resolveEnterpriseId(trade.getSellerId());
        Long buyerEnterpriseId = resolveEnterpriseId(trade.getBuyerId());

        // 驳回：拍卖走「吨数回退盘口 + 按撤单状态决定是否释放抵押」，P2P 沿用纯解冻。
        String settlementNote;
        if (isAuctionTrade(trade)) {
            settlementNote = rollbackAuctionMatch(trade, auditorId);
        } else {
            // 驳回：原路纯解冻卖方 QuotaAccount 配额（流水的 operatorId 记裁定人，便于追责）
            unfreezeSellerQuota(trade, quantity, auditorId);
            settlementNote = "卖方配额已原路解冻退回。";
        }

        // 3) 信誉扣分并归因到该笔交易：按违约责任主体分流判定（TASK-PHASE5-05）
        String party = (responsibleParty != null && !responsibleParty.isBlank())
                ? responsibleParty.trim().toUpperCase(Locale.ROOT) : "BOTH";

        if ("SELLER".equals(party) || "BOTH".equals(party)) {
            creditScoreService.deductPointsForTrade(sellerEnterpriseId,
                    CreditEventTypeEnum.TRADE_AUDIT_REJECTED.getCode(),
                    "成交被驳回(责任方:卖方): " + remark, auditorId, tradeId);
        }
        if ("BUYER".equals(party) || "BOTH".equals(party)) {
            creditScoreService.deductPointsForTrade(buyerEnterpriseId,
                    CreditEventTypeEnum.TRADE_AUDIT_REJECTED.getCode(),
                    "成交被驳回(责任方:买方): " + remark, auditorId, tradeId);
        }

        // 4) 交易置已取消、审核态置驳回
        trade.setAuditStatus(TradeAudit.AUDIT_REJECTED);
        trade.setStatus(TradeStatusEnum.CANCELLED.getCode());
        trade.setAuditRemark(remark);
        transactionRepository.save(trade);

        writeAuditRecord(tradeId, TradeAudit.AUDIT_REJECTED, auditorId, remark, reason, party);

        notifyBothParties(trade, "成交审核驳回",
                "您的成交未通过审核：" + remark + "。违约责任主体：" + party + "。" + settlementNote);

        log.info("成交审核驳回: tradeId={}, auditorId={}, reason={}, responsibleParty={}",
                tradeId, auditorId, reason, party);
    }

    // ==================== 内部方法 ====================

    /** 拍卖交易判定：只有拍卖在挂单时冻结买方，P2P 只冻结卖方（BUG-06 的边界） */
    private boolean isAuctionTrade(Transaction trade) {
        return com.oaiss.chain.enums.TradeTypeEnum.AUCTION.getCode()
                .equals(trade.getTradeType());
    }

    /**
     * 配额交割通用方法：卖方冻结/总额同减 + 买方可交易/总额同增。
     *
     * <p><b>两侧由同一次 {@link QuotaLedgerService#transfer} 完成</b>：一次调用写两行流水
     * （卖方 {@code TRANSFER} 在前、买方 {@code INCREASE} 在后），要么都写要么都不写。
     * 此前「卖方内联改 + 买方 increase」的两段式让卖方那一半没有流水，账本加总永远差一笔。
     *
     * <p>下面这两道前置校验<b>刻意保留</b>：错误码（{@code PARAM_ERROR}）与文案是审核台
     * 展示的契约，账本内部的同类校验是第二道防线，不是替代品。
     */
    private void deliverQuota(Transaction trade, BigDecimal quantity, String source, String remark) {
        Long sellerEnterpriseId = resolveEnterpriseId(trade.getSellerId());
        Long buyerEnterpriseId = resolveEnterpriseId(trade.getBuyerId());

        QuotaAccount sellerAccount = quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(sellerEnterpriseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PARAM_ERROR, "卖方配额账户不存在: enterpriseId=" + sellerEnterpriseId));

        BigDecimal frozen = sellerAccount.getFrozen() != null ? sellerAccount.getFrozen() : BigDecimal.ZERO;
        if (frozen.compareTo(quantity) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "卖方冻结配额不足以完成交割: 冻结=" + frozen + ", 需扣减=" + quantity);
        }

        // 卖方：扣减冻结配额与配额总量，所有权正式转出；买方：可交易与总量同增。
        // 两行流水都在账本内写，本方法不再持有任何配额列的 setter。
        quotaLedgerService.transfer(sellerEnterpriseId, buyerEnterpriseId, quantity,
                source, trade.getBuyerId(), remark, trade.getId());
    }

    /**
     * 审核驳回原路解冻卖方配额：减少 frozen，增加 tradable，total 保持不变。
     */
    private void unfreezeSellerQuota(Transaction trade, BigDecimal quantity, Long auditorId) {
        Long sellerEnterpriseId = resolveEnterpriseId(trade.getSellerId());
        QuotaAccount sellerAccount = quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(sellerEnterpriseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PARAM_ERROR, "卖方配额账户不存在: enterpriseId=" + sellerEnterpriseId));

        BigDecimal currentFrozen = sellerAccount.getFrozen() != null ? sellerAccount.getFrozen() : BigDecimal.ZERO;
        // 容错安全保护：解冻量不得超过当前冻结量，防止负数（账本内部同样 clamp，这里是第二道防线）
        BigDecimal unfreezeAmount = quantity.min(currentFrozen);

        // 写由账本完成：total 保持严格不变，维护 total = used + tradable + frozen 不变量；
        // 解冻量由账本按当前冻结量 clamp 后记入流水 amount（记请求量会让流水与账户变动对不上）。
        quotaLedgerService.unfreeze(sellerEnterpriseId, quantity, "AUDIT", auditorId,
                "审核驳回原路解冻卖方配额", trade.getId());

        log.info("[AUDIT] 审核驳回原路解冻卖方配额: tradeId={}, enterpriseId={}, unfreezeQty={}",
                trade.getId(), sellerEnterpriseId, unfreezeAmount);
    }

    /**
     * 本笔撮合的结算上下文：撮合记录 + 买/卖两张挂单。
     *
     * <p>三者缺一不可——金额与状态的每一步都同时依赖它们，分两次查会出现在
     * 「查到撮合、查不到挂单」时已经动过账的中间态。
     */
    private record Settlement(MatchingResult match, AuctionOrder buyOrder, AuctionOrder sellOrder) {
    }

    /**
     * 一次性取齐本笔拍卖撮合的结算上下文，<b>任一项缺失或对不上就整笔回滚</b>（fail-closed）。
     *
     * <p>改前：缺撮合时 approve 只扣成交额、reject 跳过解冻并 warn 后 return——结果是
     * 「交易已 CANCELLED/COMPLETED，钱却一分没退也没扣」，账面上看不出来。
     * 改后：宁可裁决失败让人工核查，也不产生这种静默的半结算状态。
     *
     * <p>金额一致性（与 {@code DoubleAuctionService} 建单时同源，:351-353 / :383-385）：
     * {@code match.matchedQuantity == trade.quantity} 且
     * {@code match.totalAmount == trade.totalAmount}，必须 {@code compareTo == 0}。
     */
    private Settlement resolveSettlement(Transaction trade) {
        MatchingResult match = matchingResultRepository
                .findFirstByTransactionIdAndDeletedFalse(trade.getId())
                .orElseThrow(() -> new BusinessException(ErrorCode.PARAM_ERROR,
                        "找不到该交易对应的撮合记录，无法裁决（tradeId=" + trade.getId() + "）"));

        if (match.getBuyOrderId() == null || match.getSellOrderId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "撮合记录缺少买/卖挂单关联，无法裁决（tradeId=" + trade.getId() + "）");
        }

        AuctionOrder buyOrder = auctionOrderRepository.findByIdAndDeletedFalse(match.getBuyOrderId())
                .orElseThrow(() -> new BusinessException(ErrorCode.PARAM_ERROR,
                        "撮合对应的买入挂单不存在（buyOrderId=" + match.getBuyOrderId() + "）"));
        AuctionOrder sellOrder = auctionOrderRepository.findByIdAndDeletedFalse(match.getSellOrderId())
                .orElseThrow(() -> new BusinessException(ErrorCode.PARAM_ERROR,
                        "撮合对应的卖出挂单不存在（sellOrderId=" + match.getSellOrderId() + "）"));

        BigDecimal matchedQuantity = match.getMatchedQuantity();
        BigDecimal matchTotal = match.getTotalAmount();
        BigDecimal tradeQuantity = trade.getQuantity();
        BigDecimal tradeTotal = trade.getTotalAmount();
        if (trade.getBuyerId() == null
                || matchedQuantity == null || matchTotal == null
                || tradeQuantity == null || tradeTotal == null
                || matchedQuantity.compareTo(tradeQuantity) != 0
                || matchTotal.compareTo(tradeTotal) != 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "撮合与交易的吨数/成交额不一致或买方缺失，无法裁决（tradeId=" + trade.getId()
                            + ", matchQty=" + matchedQuantity + ", tradeQty=" + tradeQuantity
                            + ", matchTotal=" + matchTotal + ", tradeTotal=" + tradeTotal + "）");
        }

        return new Settlement(match, buyOrder, sellOrder);
    }

    /**
     * 审批通过时补齐买方结算（BUG-06 修复，与免审路径完全对称）。
     *
     * <p>拍卖买单在挂单时按「数量 × 挂单价」全额冻结买方（{@code DoubleAuctionService.doPlaceBuy}
     * 的 {@code freezeBalance}）。免审路径在撮合时做两件事：
     * {@code deductFrozenBalance(实际成交额)} + {@code unfreezeBalance(锁定价 − 成交额)}。
     * 待审路径把结算推迟到本方法所在的 {@code approve}。
     *
     * <p><b>改前</b>：差价按整单 {@code frozenAmount − dealAmount} 退还——一笔部分成交待审通过时，
     * 会把尚未成交那部分的抵押也退给买方（300t@60 成交 100t@55 时退 18000−5500=12500）。
     * <b>改后</b>：只退本笔「匹配吨数 × 挂单价 − 本笔成交额」（6000−5500=500），
     * 剩余吨数的抵押继续留在冻结里，与「剩余量还能被撤销/继续撮合」一致。
     */
    private void settleAuctionBuyer(Transaction trade, Settlement settlement) {
        Long buyerId = trade.getBuyerId();
        BigDecimal dealAmount = trade.getTotalAmount();
        BigDecimal matchQty = settlement.match().getMatchedQuantity();

        // 1) 从买方冻结里扣掉本笔实际成交额（冻结不足时由 CarbonCoinService 只扣本笔并补齐）
        carbonCoinService.deductFrozenBalance(buyerId, dealAmount, matchQty, trade.getId());

        // 2) 退还「本笔锁定价 − 本笔成交额」的差价。
        //
        // 本笔锁定价 = 挂单价 × 本笔匹配吨数；成交额 = 成交价 × 本笔匹配吨数。
        // 撮合价不高于挂单价（价格优先撮合），所以差价恒非负；
        // 若因历史数据导致为负（成交价高于挂单价），不退还也不额外扣款——
        // 那属于撮合逻辑异常，应由对账发现，而不是在这里做二次扣款。
        BigDecimal lockedForMatch = settlement.buyOrder().getPrice()
                .multiply(matchQty).setScale(2, RoundingMode.HALF_UP);
        BigDecimal refund = lockedForMatch.subtract(dealAmount);
        if (refund.compareTo(BigDecimal.ZERO) > 0) {
            carbonCoinService.unfreezeBalance(buyerId, refund);
            log.info("[AUDIT] 拍卖买方差价退还: tradeId={}, buyer={}, lockedForMatch={}, deal={}, refund={}",
                    trade.getId(), buyerId, lockedForMatch, dealAmount, refund);
        }

        log.info("[AUDIT] 拍卖买方结算完成: tradeId={}, buyer={}, dealAmount={}, quantity={}",
                trade.getId(), buyerId, dealAmount, matchQty);
    }

    /**
     * 驳回拍卖撮合：把本笔吨数退回盘口，并按两张挂单的实际状态决定抵押是否释放。
     *
     * <p>核心配对原则：<b>吨数回到盘口 ⇒ 该吨数的抵押继续冻结</b>。
     * 若一边把 matchedQuantity 减回去、一边又把钱/配额解冻，盘口就会凭空多出
     * 没有抵押的吨数（或钱退了单还挂着），这是新的不平，比原来的错账更难发现。
     *
     * <p>逐侧独立判定（买卖两单可以一开一撤）：
     * <ul>
     *   <li>买单未撤：本笔 q 重新挂出，q×挂单价 的碳币继续冻结，<b>不解冻</b>；</li>
     *   <li>买单已撤：撤单已解冻「未成交部分」，本笔 q 的抵押被当成已成交部分留下，
     *       故按 q×<b>挂单价</b>（锁定额口径，不是成交额）解冻；</li>
     *   <li>卖单未撤：q 吨配额继续冻结，<b>不解冻</b>；</li>
     *   <li>卖单已撤：按 q 吨解冻卖方配额（沿用 9 类解冻流水，operatorId=裁定人）。</li>
     * </ul>
     *
     * <p>单调性守卫：任何释放前先读账户，冻结量不足即抛 {@code PARAM_ERROR}。
     * 不依赖 CarbonCoinService / QuotaLedgerService 的 clamp——clamp 会把
     * 「该退未退」变成看起来正常的账户。
     *
     * @return 通知文案里对本笔处置的说明（不再谎称「额度与资金已原路退回」）
     */
    private String rollbackAuctionMatch(Transaction trade, Long auditorId) {
        Settlement settlement = resolveSettlement(trade);
        BigDecimal matchQty = settlement.match().getMatchedQuantity();
        AuctionOrder buyOrder = settlement.buyOrder();
        AuctionOrder sellOrder = settlement.sellOrder();

        // 先全部校验，后统一写入：避免「买单已回退、卖单发现不足」的半回退
        assertRollbackable(buyOrder, matchQty);
        assertRollbackable(sellOrder, matchQty);

        boolean buyCancelled = AuctionOrderStatusEnum.CANCELLED.getCode().equals(buyOrder.getStatus());
        boolean sellCancelled = AuctionOrderStatusEnum.CANCELLED.getCode().equals(sellOrder.getStatus());

        BigDecimal buyerLockedForMatch = buyOrder.getPrice()
                .multiply(matchQty).setScale(2, RoundingMode.HALF_UP);
        if (buyCancelled) {
            BigDecimal buyerFrozen = nz(carbonCoinService.getOrCreateAccount(trade.getBuyerId())
                    .getFrozenBalance());
            if (buyerFrozen.compareTo(buyerLockedForMatch) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "买方冻结资金不足以释放本笔抵押: 冻结=" + buyerFrozen
                                + ", 需释放=" + buyerLockedForMatch + "（tradeId=" + trade.getId() + "）");
            }
        }
        if (sellCancelled) {
            Long sellerEnterpriseId = resolveEnterpriseId(trade.getSellerId());
            QuotaAccount sellerAccount = quotaAccountRepository
                    .findByEnterpriseIdAndDeletedFalse(sellerEnterpriseId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.PARAM_ERROR,
                            "卖方配额账户不存在: enterpriseId=" + sellerEnterpriseId));
            BigDecimal sellerFrozen = nz(sellerAccount.getFrozen());
            if (sellerFrozen.compareTo(matchQty) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "卖方冻结配额不足以释放本笔抵押: 冻结=" + sellerFrozen
                                + ", 需释放=" + matchQty + "（tradeId=" + trade.getId() + "）");
            }
        }

        // 吨数回退：两张单各自回到「成交前」的匹配量与状态
        rollbackMatchedQuantity(buyOrder, matchQty);
        rollbackMatchedQuantity(sellOrder, matchQty);
        auctionOrderRepository.save(buyOrder);
        auctionOrderRepository.save(sellOrder);

        // 抵押按撤单状态逐侧释放（与上面的吨数处置严格配对）
        StringBuilder note = new StringBuilder();
        if (buyCancelled) {
            carbonCoinService.unfreezeBalance(trade.getBuyerId(), buyerLockedForMatch);
            note.append(matchQty.stripTrailingZeros().toPlainString())
                    .append(" 吨对应的买方冻结资金 ").append(buyerLockedForMatch.toPlainString())
                    .append(" 已解冻退回");
        } else {
            note.append(matchQty.stripTrailingZeros().toPlainString())
                    .append(" 吨已退回买入挂单继续等待撮合，对应冻结资金保持冻结");
        }
        note.append("；");
        if (sellCancelled) {
            unfreezeSellerQuota(trade, matchQty, auditorId);
            note.append("对应卖方配额已解冻退回");
        } else {
            note.append("对应卖方配额保持冻结");
        }
        note.append("。");

        // 撮合记录置「失败」：表达「这笔撮合没有成交」，不新增枚举取值
        settlement.match().setStatus(MatchingStatusEnum.FAILED.getCode());
        settlement.match().setSettledAt(null);
        matchingResultRepository.save(settlement.match());

        log.info("[AUDIT] 拍卖撮合驳回回退: tradeId={}, matchQty={}, buyStatus={}, sellStatus={}, buyerLocked={}",
                trade.getId(), matchQty, buyOrder.getStatus(), sellOrder.getStatus(), buyerLockedForMatch);
        return note.toString();
    }

    /** 回退前置守卫：已匹配量不得小于本笔匹配量（否则会回退出负剩余量） */
    private void assertRollbackable(AuctionOrder order, BigDecimal matchQty) {
        if (nz(order.getMatchedQuantity()).compareTo(matchQty) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "挂单已匹配量小于本笔撮合量，无法回退（orderId=" + order.getId()
                            + ", matched=" + order.getMatchedQuantity() + ", matchQty=" + matchQty + "）");
        }
    }

    /**
     * 把一张挂单的已匹配量回退 {@code matchQty} 吨，并按回退后的剩余量就地重算状态。
     *
     * <p>状态口径与 {@code DoubleAuctionService.updateOrderStatus} 对齐，但补了两条它没有的规则：
     * <ol>
     *   <li>已取消（CANCELLED）的挂单<b>只减 matchedQuantity，状态与 matchedAt 不动</b>——
     *       撤单已把未成交部分解冻，把单子拉回盘口会凭空多出无抵押吨数；</li>
     *   <li>回退到 0 匹配时置 PENDING 并清空 matchedAt / settlementPrice——
     *       否则响应会给一张零成交的单子显示成交价；</li>
     *   <li>0 &lt; 剩余 &lt; quantity 一律 PARTIALLY_MATCHED（含从 FULLY_MATCHED 退回的情形），
     *       单子因此重新可撤。</li>
     * </ol>
     * 不调用 private 的 {@code DoubleAuctionService.updateOrderStatus}：它的二分会把
     * 0 匹配误判成 PARTIALLY_MATCHED，且跨类复制写入口径容易漂移。
     */
    private void rollbackMatchedQuantity(AuctionOrder order, BigDecimal matchQty) {
        BigDecimal newMatched = nz(order.getMatchedQuantity()).subtract(matchQty);
        order.setMatchedQuantity(newMatched);

        // Integer 状态码必须用 equals 比较（理由见 DoubleAuctionService.java:832-835）
        if (AuctionOrderStatusEnum.CANCELLED.getCode().equals(order.getStatus())) {
            return; // 已撤单：吨数回退但不恢复盘口状态
        }
        if (newMatched.compareTo(BigDecimal.ZERO) == 0) {
            order.setStatus(AuctionOrderStatusEnum.PENDING.getCode());
            order.setMatchedAt(null);
            order.setSettlementPrice(null);
        } else if (newMatched.compareTo(order.getQuantity()) < 0) {
            order.setStatus(AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        } else {
            order.setStatus(AuctionOrderStatusEnum.FULLY_MATCHED.getCode());
        }
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private Transaction loadTrade(Long tradeId) {
        return transactionRepository.findById(tradeId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TRADE_NOT_FOUND,
                        "交易不存在: " + tradeId));
    }

    private void requirePending(Transaction trade, String action) {
        Integer current = trade.getAuditStatus();
        if (current == null || !current.equals(TradeAudit.AUDIT_PENDING)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "该交易当前审核态为 " + current + "，不可" + action
                            + "（仅待审核状态可裁决，防止重复结算）");
        }
    }

    private void requireRemark(String remark) {
        if (remark == null || remark.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "审核意见不能为空——裁决必须可解释、可追责");
        }
    }

    /** 交易里存的是 userId，信誉账本按 enterpriseId 记账，需换算（驳回路径专用） */
    private Long resolveEnterpriseId(Long userId) {
        Enterprise enterprise = enterpriseRepository.findByUserIdAndDeletedFalse(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND,
                        "交易方未关联企业: userId=" + userId));
        return enterprise.getId();
    }

    private void writeAuditRecord(Long tradeId, int status, Long auditorId,
                                   String remark, String decisionReason) {
        writeAuditRecord(tradeId, status, auditorId, remark, decisionReason, null);
    }

    private void writeAuditRecord(Long tradeId, int status, Long auditorId,
                                   String remark, String decisionReason, String responsibleParty) {
        String finalRemark = (responsibleParty != null && !responsibleParty.isBlank() && !"BOTH".equals(responsibleParty))
                ? String.format("[责任方:%s] %s", responsibleParty, remark)
                : remark;
        TradeAudit record = TradeAudit.builder()
                .tradeId(tradeId)
                .auditStatus(status)
                .auditRemark(finalRemark)
                .decisionReason(decisionReason)
                .auditorId(auditorId)
                .auditedAt(LocalDateTime.now())
                .build();
        tradeAuditRepository.save(record);
    }

    private String toJsonArray(List<String> reasons) {
        if (reasons == null || reasons.isEmpty()) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < reasons.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append("\"").append(reasons.get(i).replace("\"", "\\\"")).append("\"");
        }
        return sb.append("]").toString();
    }

    private String buildTradeDataJson(Transaction trade, Long auditorId) {
        String tradeType = isAuctionTrade(trade) ? "AUCTION" : "P2P";
        return String.format(
                "{\"tradeNo\":\"%s\",\"tradeType\":\"%s\",\"sellerId\":%d,\"buyerId\":%d,"
                        + "\"quantity\":%s,\"unitPrice\":%s,\"totalAmount\":%s,"
                        + "\"completedAt\":\"%s\",\"auditMode\":\"MANUAL\",\"auditorId\":%d}",
                trade.getTradeNo(), tradeType, trade.getSellerId(), trade.getBuyerId(),
                trade.getQuantity(), trade.getUnitPrice(), trade.getTotalAmount(),
                trade.getCompletedAt(), auditorId);
    }

    private void notifyBothParties(Transaction trade, String title, String content) {
        notificationService.sendBatchNotificationsAsync(
                List.of(trade.getSellerId(), trade.getBuyerId()),
                title, content, "TRADE");
    }
}