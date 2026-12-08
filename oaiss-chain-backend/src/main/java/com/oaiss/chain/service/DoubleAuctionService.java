package com.oaiss.chain.service;

import com.oaiss.chain.annotation.DistributedLock;
import com.oaiss.chain.aop.AuditLogWriter;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.AuctionOrderRequest;
import com.oaiss.chain.dto.AuctionOrderResponse;
import com.oaiss.chain.dto.AuctionMatchingStatusResponse;
import com.oaiss.chain.dto.MatchingResultResponse;
import com.oaiss.chain.entity.AuctionOrder;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.MatchingResult;
import com.oaiss.chain.entity.OperationLog;
import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.entity.User;
import com.oaiss.chain.enums.AuctionOrderStatusEnum;
import com.oaiss.chain.enums.MatchingStatusEnum;
import com.oaiss.chain.enums.TradeStatusEnum;
import com.oaiss.chain.enums.TradeTypeEnum;
import com.oaiss.chain.exception.TradeException;
import com.oaiss.chain.repository.AuctionOrderRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.MatchingResultRepository;
import com.oaiss.chain.repository.QuotaAccountRepository;
import com.oaiss.chain.repository.TransactionRepository;
import com.oaiss.chain.repository.UserRepository;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.util.CommonUtils;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * [DEFENSE-TRACE-AUCTION-DOUBLE-01]
 * 【核心算法】：双向连续竞价拍卖（Continuous Double Auction / CDA）撮合出清引擎
 * 【对应前端页面】：views/enterprise/TradingMarket.vue (/enterprise/trading/market)
 * 【对应前端API】：api/auction.ts -> placeBuyOrder() / placeSellOrder() / triggerMatching()
 * 【可见UI操作】：在“集中竞价/交易大厅”查看买卖盘深度口，输入价格数量提交买单/卖单并执行实时出清
 * 
 * 核心撮合出清算法与状态机流转：
 * 1. 优先法则：买方按最高出价优先（Price-Descending）、卖方按最低要价优先（Price-Ascending），
 *    同价时先比发起方企业信誉分（高者优先，Phase 3 风控裁定），再比挂单时间（先挂先成交），
 *    同秒以自增 id 兜底（created_at 是秒级 DATETIME，秒内无法仅靠时间定序）。
 * 2. 出清价格：成交价格 P_clear = (P_buy + P_sell) / 2，买方若有折价撮合差额，系统自动执行差价原路解冻退回。
 * 3. 并发安全：基于 Redis 分布式锁 `@DistributedLock(key = "'auction:matching'")` 保证全局单实例串行撮合出清，杜绝资金配额超卖超买。
 * 4. 履约结算：货款两讫（DVP），原子划转买卖双方碳币与碳配额，并异步触发区块链落块存证事件。
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
@SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "构造器注入的是 Spring 单例仓储、服务与事件发布器 Bean，Lombok 持有引用是框架约定。")
public class DoubleAuctionService {

    private final AuctionOrderRepository auctionOrderRepository;
    private final MatchingResultRepository matchingResultRepository;
    private final TransactionRepository transactionRepository;
    private final EnterpriseRepository enterpriseRepository;
    private final UserRepository userRepository;
    private final NotificationService notificationService;
    private final CarbonCoinService carbonCoinService;
    private final CreditScoreService creditScoreService;
    private final AuditLogWriter auditLogWriter;
    private final org.springframework.context.ApplicationEventPublisher eventPublisher;
    private final QuotaLedgerService quotaLedgerService;
    private final QuotaAccountRepository quotaAccountRepository;
    private final TradeRiskAssessor tradeRiskAssessor;
    private final TradeAuditService tradeAuditService;
    private final PriceLimitService priceLimitService;
    /** 准入证书门禁：未签发 / 已吊销 / 已过期都不得挂单与结算 */
    private final CertificateGateService certificateGateService;

    // 注意：此处曾存在一个手写「向后兼容构造器」，它与 @RequiredArgsConstructor 生成的
    // 构造器并存且两者均未标 @Autowired，Spring 无法判定注入哪个，回退寻找无参构造并抛
    // "No default constructor found"，导致后端连续 4 次启动崩溃（2026-11-25）。
    // 该构造器还把新增依赖 quotaAccountRepository 硬编码传 null（运行期 NPE 隐患）。
    // 现统一由 @RequiredArgsConstructor 生成唯一构造器；历史集成测试改为显式传入全部依赖。

    private static final List<Integer> ACTIVE_ORDER_STATUSES = Arrays.asList(
            AuctionOrderStatusEnum.PENDING.getCode(),
            AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode()
    );

    private static final ThreadLocalRandom MATCH_RNG = ThreadLocalRandom.current();

    /**
     * 查不到信誉分时采用的中性分（0-100 区间的中间值）。
     * 采用中性分而非最低分，保证数据缺失的挂单不会被动排到最后。
     */
    private static final int NEUTRAL_CREDIT_SCORE = 50;

    /**
     * 提交买入挂单
     *
     * <p>方法体已抽到 {@link #doPlaceBuy}：public 入口只负责持有 {@code @DistributedLock}
     * 与 {@code @Transactional}，业务逻辑由私有核心承担，供 {@link #amendOrder} 在同一事务内复用。
     */
    @DistributedLock(key = "'auction:order:' + #currentUser.userId", expireTime = 10)
    @Transactional
    public AuctionOrderResponse placeBuyOrder(JwtUserDetails currentUser, AuctionOrderRequest request) {
        return doPlaceBuy(currentUser, request);
    }

    /**
     * 买入挂单核心（四道闸门 + 冻结 + 落库）。
     *
     * <p>由 public {@link #placeBuyOrder} 与 {@link #amendOrder} 共用；
     * {@code amendOrder} 已持有 {@code auction:matching} 锁与事务，因此这里不再需要自己的锁
     * ——这正是把方法体抽出来的原因：若改为 {@code this.placeBuyOrder(...)} 自调用，
     * 两个注解都会因绕过 Spring 代理而静默失效。
     */
    private AuctionOrderResponse doPlaceBuy(JwtUserDetails currentUser, AuctionOrderRequest request) {
        validateOrderRequest(request);

        Enterprise buyerEnterprise = enterpriseRepository.findByUserId(currentUser.getUserId())
                .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, request.getQuantity()));

        // 信誉分风控闸门：被限制交易或账户冻结的发起方不得挂买单。
        // 必须排在其他业务校验之前——冻结账户无论挂单参数如何都不该参与市场，
        // 否则会被自成交/余额等次要提示掩盖，用户看不到真正原因。
        assertTradeAllowed(buyerEnterprise.getId());

        // 自成交与洗售交易防范：同一主体存在未完成的反向挂单时禁止提交
        if (auctionOrderRepository.existsByUserIdAndDirectionAndStatusInAndDeletedFalse(
                currentUser.getUserId(), 2, ACTIVE_ORDER_STATUSES)) {
            throw new TradeException(ErrorCode.PARAM_ERROR, "存在未完成的卖出挂单，同一主体禁止同时买卖以防自成交/洗售交易");
        }

        // 验证买方碳币余额是否足以支付买入意向金并执行全额现货锁定
        BigDecimal requiredAmount = request.getQuantity().multiply(request.getPrice()).setScale(2, RoundingMode.HALF_UP);
        var coinAccount = carbonCoinService.getOrCreateAccount(currentUser.getUserId());
        if (coinAccount.getBalance().compareTo(requiredAmount) < 0) {
            throw TradeException.insufficientBalance(coinAccount.getBalance(), requiredAmount);
        }
        carbonCoinService.freezeBalance(currentUser.getUserId(), requiredAmount);

        AuctionOrder order = AuctionOrder.builder()
                .orderNo(generateOrderNo("B"))
                .userId(currentUser.getUserId())
                .direction(1)
                .quantity(request.getQuantity())
                .price(request.getPrice())
                .matchedQuantity(BigDecimal.ZERO)
                .frozenAmount(requiredAmount)
                .status(AuctionOrderStatusEnum.PENDING.getCode())
                .build();

        order = auctionOrderRepository.save(order);
        log.info("Buy order placed: {} by user {}, qty={}, price={}, frozen={}",
                order.getOrderNo(), currentUser.getUsername(), request.getQuantity(), request.getPrice(), requiredAmount);

        return toOrderResponse(order);
    }

    /**
     * 提交卖出挂单
     *
     * <p>方法体已抽到 {@link #doPlaceSell}，理由同 {@link #placeBuyOrder}。
     */
    @DistributedLock(key = "'auction:order:' + #currentUser.userId", expireTime = 10)
    @Transactional
    public AuctionOrderResponse placeSellOrder(JwtUserDetails currentUser, AuctionOrderRequest request) {
        return doPlaceSell(currentUser, request);
    }

    /**
     * 卖出挂单核心（四道闸门 + 冻结 + 落库）。
     *
     * <p>由 public {@link #placeSellOrder} 与 {@link #amendOrder} 共用；
     * 锁与事务由调用它的 public 入口持有——禁止类内以 {@code this.placeSellOrder(...)} 复用。
     */
    private AuctionOrderResponse doPlaceSell(JwtUserDetails currentUser, AuctionOrderRequest request) {
        validateOrderRequest(request);

        Enterprise enterprise = enterpriseRepository.findByUserId(currentUser.getUserId())
                .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, request.getQuantity()));

        // 信誉分风控闸门：被限制交易或账户冻结的发起方不得挂卖单。
        // 必须排在其他业务校验之前，理由同 placeBuyOrder。
        assertTradeAllowed(enterprise.getId());

        // 自成交与洗售交易防范：同一主体存在未完成的反向挂单时禁止提交
        if (auctionOrderRepository.existsByUserIdAndDirectionAndStatusInAndDeletedFalse(
                currentUser.getUserId(), 1, ACTIVE_ORDER_STATUSES)) {
            throw new TradeException(ErrorCode.PARAM_ERROR, "存在未完成的买入挂单，同一主体禁止同时买卖以防自成交/洗售交易");
        }

        // 卖单冻结碳配额：校验并扣减可交易配额，计入冻结配额
        // 前置读只做拒绝（TradeException 是与前端约定的错误码/文案），写由账本完成——
        // 配额四列的唯一合法写入口是 QuotaLedgerService。
        QuotaAccount quotaAccount = quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(enterprise.getId())
                .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, request.getQuantity()));
        if (quotaAccount.getTradable() == null || quotaAccount.getTradable().compareTo(request.getQuantity()) < 0) {
            throw TradeException.insufficientQuota(
                    quotaAccount.getTradable() != null ? quotaAccount.getTradable() : BigDecimal.ZERO,
                    request.getQuantity());
        }
        quotaLedgerService.freeze(enterprise.getId(), request.getQuantity(), "AUCTION",
                currentUser.getUserId(), "卖单挂单冻结配额", null);

        AuctionOrder order = AuctionOrder.builder()
                .orderNo(generateOrderNo("S"))
                .userId(currentUser.getUserId())
                .direction(2)
                .quantity(request.getQuantity())
                .price(request.getPrice())
                .matchedQuantity(BigDecimal.ZERO)
                .frozenAmount(request.getQuantity())
                .status(AuctionOrderStatusEnum.PENDING.getCode())
                .build();

        order = auctionOrderRepository.save(order);
        log.info("Sell order placed: {} by user {}, qty={}, price={}, frozenQuota={}",
                order.getOrderNo(), currentUser.getUsername(), request.getQuantity(), request.getPrice(), request.getQuantity());

        return toOrderResponse(order);
    }

    /**
     * 执行双向拍卖撮合
     * <p>
     * 核心算法：
     * 1. 取出所有待匹配/部分匹配的买单（按价格降序）
     * 2. 取出所有待匹配/部分匹配的卖单（按价格升序）
     * 3. 双指针匹配：买价 >= 卖价时撮合
     * 4. 成交价 = (买价 + 卖价) / 2
     * 5. 创建撮合记录 + 交易记录
     * 6. 更新双方企业配额
     *
     * @return 撮合结果列表
     */
    /**
     * 挂单参数校验——买/卖两个入口的公共前置。
     *
     * <p>平台限价放在这里而不是两个入口各写一遍：4 个交易写入口收敛为 2 处
     * （TradeService 两处 + 此处一处覆盖双向），减少遗漏新入口的风险。
     *
     * <p>顺序也重要：限价必须在任何资源冻结之前——{@code placeBuyOrder} 会
     * freezeBalance、{@code placeSellOrder} 会冻结配额，若先冻结再因价格被拒，
     * 用户会看到一次无意义的资产锁定。
     */
    private void validateOrderRequest(AuctionOrderRequest request) {
        if (request == null) {
            throw new TradeException(ErrorCode.PARAM_ERROR, "拍卖挂单请求不能为空");
        }
        if (request.getQuantity() == null || request.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
            throw new TradeException(ErrorCode.PARAM_ERROR, "挂单数量必须为正数");
        }
        if (request.getPrice() == null || request.getPrice().compareTo(BigDecimal.ZERO) <= 0) {
            throw new TradeException(ErrorCode.PARAM_ERROR, "挂单价格必须为正数");
        }
        // 平台限价（与 TradeService 同源校验）
        priceLimitService.validate(request.getPrice(), LocalDateTime.now());
    }

    @DistributedLock(key = "'auction:matching'", expireTime = 30, waitTime = 0)
    @Transactional
    public List<MatchingResultResponse> executeMatching() {
        List<Integer> activeStatuses = ACTIVE_ORDER_STATUSES;

        // 买方：价格降序（出价高的优先）
        List<AuctionOrder> buyOrders = sortByPriceCreditThenTime(
                auctionOrderRepository.findByDirectionAndStatusInAndDeletedFalseOrderByPriceDescCreatedAtAscIdAsc(1, activeStatuses),
                true);

        // 卖方：价格升序（出价低的优先）
        List<AuctionOrder> sellOrders = sortByPriceCreditThenTime(
                auctionOrderRepository.findByDirectionAndStatusInAndDeletedFalseOrderByPriceAscCreatedAtAscIdAsc(2, activeStatuses),
                false);

        List<MatchingResultResponse> results = new ArrayList<>();

        if (buyOrders.isEmpty() || sellOrders.isEmpty()) {
            log.info("No matching opportunity: buy={}, sell={}", buyOrders.size(), sellOrders.size());
            return results;
        }

        Set<AuctionOrder> modifiedSellOrders = new HashSet<>();

        for (AuctionOrder buyOrder : buyOrders) {
            BigDecimal buyRemaining = buyOrder.getQuantity().subtract(buyOrder.getMatchedQuantity());

            for (AuctionOrder sellOrder : sellOrders) {
                if (buyRemaining.compareTo(BigDecimal.ZERO) <= 0) {
                    break;
                }

                BigDecimal sellRemaining = sellOrder.getQuantity().subtract(sellOrder.getMatchedQuantity());
                if (sellRemaining.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }

                // 检查价格是否匹配：买方价格 >= 卖方价格
                if (buyOrder.getPrice().compareTo(sellOrder.getPrice()) < 0) {
                    break; // 后续卖方价格更高，无法匹配
                }

                // 自成交 / 洗售交易拦截 (Wash Trading Prevention)
                if (isSameParty(buyOrder, sellOrder)) {
                    log.warn("[WASH_TRADING] 检测到自成交风险，已跳过撮合配对: buyOrder={}, sellOrder={}, userId={}",
                            buyOrder.getOrderNo(), sellOrder.getOrderNo(), buyOrder.getUserId());
                    recordWashTradingAudit(buyOrder, sellOrder);
                    continue;
                }

                // 证书门禁：挂单时合规、冻结期内却被吊销的对手方不得再成交。
                // 与自成交拦截同属「跳过该配对」而非整批中断——一笔不合规订单
                // 不应阻塞市场上其他人的正常出清。
                if (!isPairAdmitted(buyOrder, sellOrder)) {
                    log.warn("[CERT-GATE] 撮合跳过证书不合规的挂单: buyOrder={}, sellOrder={}",
                            buyOrder.getOrderNo(), sellOrder.getOrderNo());
                    continue;
                }

                BigDecimal matchQty = buyRemaining.min(sellRemaining);

                // 计算成交价格：(买方价格 + 卖方价格) / 2
                BigDecimal settlementPrice = buyOrder.getPrice()
                        .add(sellOrder.getPrice())
                        .divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP);

                BigDecimal totalAmount = matchQty.multiply(settlementPrice)
                        .setScale(2, RoundingMode.HALF_UP);

                MatchingResult match = MatchingResult.builder()
                        .matchNo(generateMatchNo())
                        .buyOrderId(buyOrder.getId())
                        .sellOrderId(sellOrder.getId())
                        .buyerId(buyOrder.getUserId())
                        .sellerId(sellOrder.getUserId())
                        .matchedQuantity(matchQty)
                        .settlementPrice(settlementPrice)
                        .totalAmount(totalAmount)
                        .status(MatchingStatusEnum.PENDING_SETTLEMENT.getCode())
                        .build();

                // ---- 结算价复核（限价）----
                // 必须早于 MatchingResult 落库：否则会先产生一条孤儿撮合记录再拒绝配对。
                // 注：绝对区间那半实际恒真（两侧挂单在挂单时都已校验，平均价必在区间内），
                // 真正有判别力的是偏离带——成交价可能因买卖报价跨度大而显著偏离均价。
                try {
                    priceLimitService.validate(settlementPrice, LocalDateTime.now());
                } catch (com.oaiss.chain.exception.BusinessException ex) {
                    log.warn("[PRICE-LIMIT] 撮合结算价复核不通过，跳过该配对: buy={}, sell={}, "
                                    + "settlePrice={}, reason={}",
                            buyOrder.getOrderNo(), sellOrder.getOrderNo(), settlementPrice,
                            ex.getMessage());
                    // 记录一条审计，便于事后区分「撮合未成交」与「成交但被限价拦下」
                    recordPriceLimitBlockedAudit(buyOrder, sellOrder, settlementPrice, ex.getMessage());
                    continue;
                }

                match = matchingResultRepository.save(match);

                // ---- 成交风险分流（S4）：决定这笔成交是当场结算还是转人工审核 ----
                // 待审期间资产始终保持挂单时的冻结态，绝不在此处结算——
                // 否则「待审」就成了账面谎言：看起来在审，钱和额度已经走了。
                Transaction pendingTrade = Transaction.builder()
                        .tradeNo(CommonUtils.generateTradeId())
                        .tradeType(TradeTypeEnum.AUCTION.getCode())
                        .sellerId(sellOrder.getUserId())
                        .buyerId(buyOrder.getUserId())
                        .quantity(matchQty)
                        .unitPrice(settlementPrice)
                        .totalAmount(totalAmount)
                        .status(TradeStatusEnum.PROCESSING.getCode())
                        .auditStatus(com.oaiss.chain.entity.TradeAudit.AUDIT_PENDING)
                        .build();

                BigDecimal referencePrice = null;
                Integer buyerCredit = null;
                Integer sellerCredit = null;
                try {
                    referencePrice = transactionRepository.findAverageUnitPriceSince(
                            LocalDateTime.now().minusDays(30));
                    java.util.Map<Long, Integer> scores =
                            creditScoreService.getScoresByUserIds(
                                    java.util.Set.of(buyOrder.getUserId(), sellOrder.getUserId()));
                    if (scores != null) {
                        buyerCredit = scores.get(buyOrder.getUserId());
                        sellerCredit = scores.get(sellOrder.getUserId());
                    }
                } catch (Exception e) {
                    // 分流数据取数失败不应阻断撮合：降级为「无参考价/无信誉」，
                    // 由分流器的缺失值规则决定（无均价跳过价格检查、无信誉按最低分处理）
                    log.warn("[AUDIT] 风险分流取数失败，降级评估: {}", e.getMessage());
                }

                TradeRiskAssessor.Decision riskDecision = tradeRiskAssessor.assess(
                        pendingTrade, referencePrice, buyerCredit, sellerCredit, false);

                Transaction trade;
                if (riskDecision.requiresAudit()) {
                    // 待审分支：建交易（处理中/待审）、建工单、更新挂单匹配量，然后 continue——
                    // 不转额度、不结算碳币、不发上链事件。结算整体推迟到审核通过。
                    trade = transactionRepository.save(pendingTrade);
                } else {
                    trade = pendingTrade;
                    trade.setStatus(TradeStatusEnum.COMPLETED.getCode());
                    trade.setAuditStatus(com.oaiss.chain.entity.TradeAudit.AUDIT_NOT_REQUIRED);
                    trade.setCompletedAt(LocalDateTime.now());
                    trade = transactionRepository.save(trade);
                }

                // 撮合记录状态：待审分支保持 PENDING_SETTLEMENT(0)，只有免审分支才在同一事务内
                // 随真实扣款推进为 SETTLED(1)。改前无条件置 SETTLED，让「待审」在账面上
                // 看起来已结算——这正是待审期间冻结对不上单据的根源。
                match.setTransactionId(trade.getId());
                if (!riskDecision.requiresAudit()) {
                    match.setStatus(MatchingStatusEnum.SETTLED.getCode());
                    match.setSettledAt(LocalDateTime.now());
                }
                matchingResultRepository.save(match);

                buyOrder.setMatchedQuantity(buyOrder.getMatchedQuantity().add(matchQty));
                buyOrder.setSettlementPrice(settlementPrice);
                updateOrderStatus(buyOrder);

                sellOrder.setMatchedQuantity(sellOrder.getMatchedQuantity().add(matchQty));
                sellOrder.setSettlementPrice(settlementPrice);
                updateOrderStatus(sellOrder);
                modifiedSellOrders.add(sellOrder);

                if (riskDecision.requiresAudit()) {
                    tradeAuditService.createPendingAudit(trade.getId(), riskDecision.reasons());

                    notificationService.sendBatchNotificationsAsync(
                            java.util.List.of(buyOrder.getUserId(), sellOrder.getUserId()),
                            "拍卖撮合成交待审核",
                            "您的拍卖订单已撮合 " + matchQty + " 吨，成交价 " + settlementPrice
                                    + " 碳币/吨，正在审核中。审核通过后资金与配额才会结算。",
                            "TRADE");

                    buyRemaining = buyRemaining.subtract(matchQty);
                    results.add(toMatchResponse(match));

                    log.info("Matched (pending audit): buy={}, sell={}, qty={}, price={}, reasons={}",
                            buyOrder.getOrderNo(), sellOrder.getOrderNo(), matchQty,
                            settlementPrice, riskDecision.reasons());
                    continue;
                }

                updateEnterpriseQuota(buyOrder.getUserId(), sellOrder.getUserId(), matchQty, trade.getId());

                // 碳币货款两讫结算 (DVP): 买方扣除已冻结的碳币资金，卖方增加可用碳币资金
                carbonCoinService.deductFrozenBalance(buyOrder.getUserId(), totalAmount, matchQty, trade.getId());
                carbonCoinService.sellQuota(sellOrder.getUserId(), totalAmount, matchQty, trade.getId());

                // 买方折价成交解冻退差价：如果实际撮合单价低于买方挂单价，解冻多锁定的资金退回买方可用余额
                if (settlementPrice.compareTo(buyOrder.getPrice()) < 0) {
                    BigDecimal priceDiff = buyOrder.getPrice().subtract(settlementPrice);
                    BigDecimal refund = priceDiff.multiply(matchQty).setScale(2, RoundingMode.HALF_UP);
                    if (refund.compareTo(BigDecimal.ZERO) > 0) {
                        carbonCoinService.unfreezeBalance(buyOrder.getUserId(), refund);
                    }
                }

                // 发布交易完成事件，驱动异步区块链存证
                String tradeDataJson = String.format(
                        "{\"tradeNo\":\"%s\",\"tradeType\":\"AUCTION\",\"sellerId\":%d,\"buyerId\":%d,\"quantity\":%s,\"unitPrice\":%s,\"totalAmount\":%s,\"completedAt\":\"%s\"}",
                        trade.getTradeNo(), trade.getSellerId(), trade.getBuyerId(), matchQty, settlementPrice, totalAmount, trade.getCompletedAt()
                );
                eventPublisher.publishEvent(new com.oaiss.chain.event.TradeCompletedEvent(this, trade.getId(), tradeDataJson));

                // 通知买卖双方：撮合成交（成交由后台自动撮合周期产生，文案需让用户明白无需手动操作）
                notificationService.sendBatchNotificationsAsync(
                        java.util.List.of(buyOrder.getUserId(), sellOrder.getUserId()),
                        "拍卖撮合成交",
                        "您的拍卖订单已成交 " + matchQty + " 吨，成交价 " + settlementPrice
                                + " 碳币/吨（系统自动撮合），资金与配额已同步结算。",
                        "TRADE");

                buyRemaining = buyRemaining.subtract(matchQty);

                results.add(toMatchResponse(match));

                log.info("Matched: buy={}, sell={}, qty={}, price={}, total={}",
                        buyOrder.getOrderNo(), sellOrder.getOrderNo(), matchQty, settlementPrice, totalAmount);
            }

            auctionOrderRepository.save(buyOrder);
        }

        if (!modifiedSellOrders.isEmpty()) {
            auctionOrderRepository.saveAll(modifiedSellOrders);
        }

        log.info("Matching round completed: {} matches", results.size());
        return results;
    }

    /**
     * 交易准入校验（证书 + 信誉分）。
     * <p>
     * 先判证书再判信誉分：证书是「有没有资格进场」，信誉分是「进场后守不守规矩」。
     *
     * @param enterpriseId 挂单方企业ID
     */
    private void assertTradeAllowed(Long enterpriseId) {
        if (enterpriseId == null) {
            return;
        }
        certificateGateService.assertEnterpriseAdmitted(enterpriseId);
        if (!creditScoreService.checkTradePermission(enterpriseId)) {
            throw TradeException.creditTradeRestricted(
                    "您的信誉分过低，暂不可参与碳交易（账户可能已被限制交易或冻结），请联系平台管理员");
        }
    }

    /**
     * 撮合候选排序，完整键序（D-05）：<b>价格 → 信誉分降序 → 创建时间升序 → id 升序</b>。
     * <p>
     * 信誉分排在时间之前是 Phase 3 的风控裁定：同价时优先把成交给信誉高的主体；
     * 只有同价且同信誉才轮到「先挂先成交」。反过来（时间优先于信誉）会推翻既有的
     * 信誉风控行为，也不是本阶段的目标。
     * <p>
     * 时间键与 id 键都带 {@code nullsLast}：大量挂单 fixture 不设置 {@code createdAt}/{@code id}，
     * 裸 {@code naturalOrder()} 会在比较时 NPE，导致这些用例集体失败。缺失者排在末尾而非抛错。
     * <p>
     * 仓储 finder 同样按 {@code price/created_at/id} 排序——两处都显式定序，互为双保险，
     * 因此本方法<b>不依赖 {@code List.sort} 的稳定性</b>来区分「同价同信誉」的并列组。
     * 注意 {@code created_at} 是秒级 {@code DATETIME}，同一秒挂出的两张单只能靠自增 {@code id} 定序。
     *
     * @param orders         仓储按价格排好序的候选挂单
     * @param priceDescending true=买方（价格降序），false=卖方（价格升序）
     * @return 价格优先、同价信誉优先、再按时间与 id 定序的挂单列表
     */
    private List<AuctionOrder> sortByPriceCreditThenTime(List<AuctionOrder> orders, boolean priceDescending) {
        if (orders == null || orders.size() < 2) {
            return orders;
        }

        Map<Long, Integer> scoresByUserId = resolveCreditScores(orders);

        Comparator<AuctionOrder> comparator = Comparator.comparing(
                (AuctionOrder order) -> order.getPrice() != null ? order.getPrice() : BigDecimal.ZERO);
        comparator = priceDescending ? comparator.reversed() : comparator;
        comparator = comparator.thenComparing(
                (AuctionOrder order) -> scoresByUserId.getOrDefault(order.getUserId(), NEUTRAL_CREDIT_SCORE),
                Comparator.reverseOrder());
        comparator = comparator.thenComparing(
                AuctionOrder::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()));
        comparator = comparator.thenComparing(
                AuctionOrder::getId, Comparator.nullsLast(Comparator.naturalOrder()));

        List<AuctionOrder> sorted = new ArrayList<>(orders);
        sorted.sort(comparator);
        return sorted;
    }

    /**
     * 批量解析挂单发起方的企业信誉分；评分不可用时降级为空 Map（全部按中性分处理），绝不阻断撮合。
     */
    private Map<Long, Integer> resolveCreditScores(List<AuctionOrder> orders) {
        Set<Long> userIds = orders.stream()
                .map(AuctionOrder::getUserId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        if (userIds.isEmpty()) {
            return java.util.Collections.emptyMap();
        }
        try {
            return creditScoreService.getScoresByUserIds(userIds);
        } catch (Exception e) {
            log.warn("[AUCTION-CREDIT] 信誉分批量查询失败，本轮按中性分排序: {}", e.getMessage());
            return java.util.Collections.emptyMap();
        }
    }

    /**
     * 判断买卖双方是否都属于「持有效准入证书」的企业。
     *
     * <p>挂单只记录 userId，企业归属需要二次解析；解析不到企业时按不合规处理
     * （宁可跳过一笔也不放行身份不明的结算）。</p>
     */
    private boolean isPairAdmitted(AuctionOrder buyOrder, AuctionOrder sellOrder) {
        return isOrderAdmitted(buyOrder) && isOrderAdmitted(sellOrder);
    }

    private boolean isOrderAdmitted(AuctionOrder order) {
        if (order.getUserId() == null) {
            return false;
        }
        return enterpriseRepository.findByUserId(order.getUserId())
                .map(e -> certificateGateService.isEnterpriseAdmitted(e.getId()))
                .orElse(false);
    }

    /**
     * 判断买卖双方是否属于同一主体（自成交防范）
     */
    private boolean isSameParty(AuctionOrder buyOrder, AuctionOrder sellOrder) {
        if (buyOrder.getUserId() != null && buyOrder.getUserId().equals(sellOrder.getUserId())) {
            return true;
        }
        if (buyOrder.getUserId() != null && sellOrder.getUserId() != null) {
            Enterprise buyerEnterprise = enterpriseRepository.findByUserId(buyOrder.getUserId()).orElse(null);
            Enterprise sellerEnterprise = enterpriseRepository.findByUserId(sellOrder.getUserId()).orElse(null);
            if (buyerEnterprise != null && sellerEnterprise != null
                    && buyerEnterprise.getId() != null && buyerEnterprise.getId().equals(sellerEnterprise.getId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 记录自成交/洗售交易拦截审计日志
     */
    private void recordWashTradingAudit(AuctionOrder buyOrder, AuctionOrder sellOrder) {
        if (auditLogWriter == null) {
            return;
        }
        try {
            OperationLog opLog = OperationLog.builder()
                    .userId(buyOrder.getUserId())
                    .username("SYSTEM-MATCH-ENGINE")
                    .userType(1)
                    .module("双向拍卖撮合")
                    .action("WASH_TRADING_BLOCKED")
                    .description(String.format("拦截自成交/洗售交易风险: 买单 %s 与卖单 %s 属于同一主体 (用户ID: %d)",
                            buyOrder.getOrderNo(), sellOrder.getOrderNo(), buyOrder.getUserId()))
                    .httpMethod("INTERNAL")
                    .requestUrl("/api/v1/auction/match")
                    .requestParams(String.format("{\"buyOrder\":\"%s\",\"sellOrder\":\"%s\",\"userId\":%d}",
                            buyOrder.getOrderNo(), sellOrder.getOrderNo(), buyOrder.getUserId()))
                    .status(2)
                    .errorMsg("同一主体自买自卖被撮合引擎强力阻断")
                    .build();
            auditLogWriter.saveAsync(opLog);
        } catch (Exception e) {
            log.warn("Failed to record wash trading audit log: {}", e.getMessage());
        }
    }

    /**
     * 记录「撮合出清被限价拦下」的审计。
     *
     * <p>与自成交拦截不同：那笔配对根本没成立，这一笔是**价格算出来了但被规则拒绝**。
     * 若不记审计，事后无法区分「市场没撮合到」与「撮合到了但被限价挡回」，
     * 前者是常态，后者是风控事件。
     */
    private void recordPriceLimitBlockedAudit(AuctionOrder buyOrder, AuctionOrder sellOrder,
                                              BigDecimal settlementPrice, String reason) {
        if (auditLogWriter == null) {
            return;
        }
        try {
            OperationLog opLog = OperationLog.builder()
                    .userId(buyOrder.getUserId())
                    .username("SYSTEM-MATCH-ENGINE")
                    .userType(1)
                    .module("双向拍卖撮合")
                    .action("PRICE_LIMIT_BLOCKED")
                    .description(String.format("撮合结算价超出平台限价被拦下: 买单 %s / 卖单 %s，结算价 %s",
                            buyOrder.getOrderNo(), sellOrder.getOrderNo(), settlementPrice.toPlainString()))
                    .httpMethod("INTERNAL")
                    .requestUrl("/api/v1/auction/match")
                    .requestParams(String.format("{\"buyOrder\":\"%s\",\"sellOrder\":\"%s\",\"settlementPrice\":%s}",
                            buyOrder.getOrderNo(), sellOrder.getOrderNo(), settlementPrice.toPlainString()))
                    .status(2)
                    .errorMsg(reason)
                    .build();
            auditLogWriter.saveAsync(opLog);
        } catch (Exception e) {
            log.warn("Failed to record price limit audit log: {}", e.getMessage());
        }
    }

    /**
     * 分页查询挂单
     */
    public Page<AuctionOrderResponse> listOrders(Integer direction, Integer status,
                                                   Integer page, Integer size) {
        size = CommonUtils.sanitizePageSize(size);
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<AuctionOrder> orders;
        if (direction != null && status != null) {
            orders = auctionOrderRepository.findByDirectionAndStatusAndDeletedFalse(direction, status, pageable);
        } else {
            orders = auctionOrderRepository.findByDeletedFalse(pageable);
        }
        return orders.map(this::toOrderResponse);
    }

    /**
     * 查询我的挂单
     */
    public Page<AuctionOrderResponse> listMyOrders(JwtUserDetails currentUser,
                                                     Integer direction, Integer status,
                                                     Integer page, Integer size) {
        size = CommonUtils.sanitizePageSize(size);
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<AuctionOrder> orders;
        if (direction != null && status != null) {
            orders = auctionOrderRepository.findByUserIdAndDirectionAndStatusAndDeletedFalse(
                    currentUser.getUserId(), direction, status, pageable);
        } else if (direction != null) {
            orders = auctionOrderRepository.findByUserIdAndDirectionAndDeletedFalse(
                    currentUser.getUserId(), direction, pageable);
        } else {
            orders = auctionOrderRepository.findByUserIdAndDeletedFalse(currentUser.getUserId(), pageable);
        }
        return orders.map(this::toOrderResponse);
    }

    /**
     * 查询撮合结果
     */
    public Page<MatchingResultResponse> listMatchingResults(JwtUserDetails currentUser,
                                                              Integer page, Integer size) {
        size = CommonUtils.sanitizePageSize(size);
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<MatchingResult> results = matchingResultRepository.findByUserIdRelated(currentUser.getUserId(), pageable);
        Map<Long, String> userNames = resolveUserNames(results.getContent());
        return results.map(m -> toMatchResponse(m, userNames));
    }

    /**
     * 查询全平台撮合成交明细（管理员撮合控制台）
     */
    @Transactional(readOnly = true)
    public Page<MatchingResultResponse> listAllMatchingResults(Integer page, Integer size) {
        size = CommonUtils.sanitizePageSize(size);
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<MatchingResult> results = matchingResultRepository.findByDeletedFalse(pageable);
        Map<Long, String> userNames = resolveUserNames(results.getContent());
        return results.map(m -> toMatchResponse(m, userNames));
    }

    /**
     * 查询撮合控制台运行态：自动撮合开关、间隔、盘口待撮合规模、上次出清时间
     *
     * @param autoMatchingEnabled 自动撮合是否已启用（由调度器持有的配置决定）
     * @param intervalMs          自动撮合间隔（毫秒）
     */
    @Transactional(readOnly = true)
    public AuctionMatchingStatusResponse getMatchingStatus(
            boolean autoMatchingEnabled, long intervalMs) {
        long pendingBuys = auctionOrderRepository
                .countByDirectionAndStatusInAndDeletedFalse(1, ACTIVE_ORDER_STATUSES);
        long pendingSells = auctionOrderRepository
                .countByDirectionAndStatusInAndDeletedFalse(2, ACTIVE_ORDER_STATUSES);

        java.time.LocalDateTime lastMatchAt = matchingResultRepository
                .findFirstByDeletedFalseOrderByCreatedAtDesc()
                .map(MatchingResult::getCreatedAt)
                .orElse(null);

        return AuctionMatchingStatusResponse.builder()
                .autoMatchingEnabled(autoMatchingEnabled)
                .intervalSeconds(Math.max(1L, intervalMs / 1000L))
                .pendingBuyOrders(pendingBuys)
                .pendingSellOrders(pendingSells)
                .lastMatchAt(lastMatchAt)
                .build();
    }

    // ==================== 私有方法 ====================

    /**
     * 更新挂单状态（根据匹配数量判断）
     */
    private void updateOrderStatus(AuctionOrder order) {
        BigDecimal remaining = order.getQuantity().subtract(order.getMatchedQuantity());
        if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
            order.setStatus(AuctionOrderStatusEnum.FULLY_MATCHED.getCode());
            order.setMatchedAt(LocalDateTime.now());
        } else {
            order.setStatus(AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode());
        }
    }

    /**
     * 撤销挂单（将未成交的冻结资产 100% 解冻原路退回）
     *
     * <p><b>2026-11-06 变更</b>：撤单与撮合共用 {@code auction:matching} 锁域。
     * 修复前撤单的锁键是 {@code auction:order:{userId}}，与撮合的 {@code auction:matching}
     * 不同域、互不阻塞——撮合读到 PENDING 挂单后，撤单线程可并发解冻并将其置为
     * CANCELLED，撮合继续执行 deductFrozenBalance，导致资产错账或整轮撮合回滚。
     *
     * <p>{@code waitTime = 0} 表示撮合进行中发起撤单会快速失败并返回 1009
     * 「操作正在处理中」，这是<b>预期行为</b>，前端提示用户稍后重试即可
     * （撮合每 30 秒一轮，见 application.yml 的
     * {@code app.auction.auto-matching.interval-ms}）。
     */
    @DistributedLock(key = "'auction:matching'", expireTime = 30, waitTime = 0)
    @Transactional
    public AuctionOrderResponse cancelOrder(JwtUserDetails currentUser, Long orderId) {
        AuctionOrder order = auctionOrderRepository.findById(orderId)
                .orElseThrow(() -> new TradeException(ErrorCode.TRADE_NOT_FOUND, "拍卖挂单不存在: " + orderId));
        return doCancel(order, currentUser);
    }

    /**
     * 撤单核心（所有权 → 状态闸门 → 解冻 → 置 CANCELLED → 落库）。
     *
     * <p>由 public {@link #cancelOrder} 与 {@link #amendOrder} 共用。两个 public 入口
     * **各自**持有 {@code auction:matching} 锁与事务；禁止在类内以
     * {@code this.cancelOrder(...)} 方式复用——自调用绕过 Spring 代理，
     * {@code @DistributedLock} 与 {@code @Transactional} 都会静默失效。
     *
     * <p>这也是解冻口径的唯一实现：复制一份出来意味着两份会漂移的解冻逻辑，
     * 而解冻口径直接决定资金账对不对。
     *
     * @param order       已查出的挂单实体（调用方负责 404 判定）
     * @param currentUser 当前登录用户，用于所有权校验与解冻归属
     * @return 置为 CANCELLED 后的挂单响应
     */
    private AuctionOrderResponse doCancel(AuctionOrder order, JwtUserDetails currentUser) {
        Long orderId = order.getId();

        if (!order.getUserId().equals(currentUser.getUserId())) {
            throw new TradeException(ErrorCode.PERMISSION_DENIED, "无权撤销他人的挂单");
        }

        // 注意：getStatus() 返回 Integer，必须用 equals 比较。
        // 用 == 比的是引用；Integer 只在 -128..127 有缓存，本枚举当前取值落在此区间
        // 所以现状碰巧正确——但只要将来新增一个大于 127 的状态码，
        // 这里会静默变成「永远不相等」，撤单闸门失效。
        if (!AuctionOrderStatusEnum.PENDING.getCode().equals(order.getStatus())
                && !AuctionOrderStatusEnum.PARTIALLY_MATCHED.getCode().equals(order.getStatus())) {
            throw TradeException.orderCancelled(orderId);
        }

        BigDecimal unmatchedQty = order.getQuantity().subtract(
                order.getMatchedQuantity() != null ? order.getMatchedQuantity() : BigDecimal.ZERO);

        if (unmatchedQty.compareTo(BigDecimal.ZERO) > 0) {
            if (order.getDirection() == 1) {
                // 买单：解冻剩余未成交金额对应的碳币
                BigDecimal unfreezeCash = unmatchedQty.multiply(order.getPrice()).setScale(2, RoundingMode.HALF_UP);
                carbonCoinService.unfreezeBalance(currentUser.getUserId(), unfreezeCash);
            } else if (order.getDirection() == 2) {
                // 卖单：解冻碳配额（写由账本完成，账本内部按当前冻结量 clamp）
                Enterprise enterprise = enterpriseRepository.findByUserId(currentUser.getUserId())
                        .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, unmatchedQty));
                quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(enterprise.getId())
                        .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, unmatchedQty));
                quotaLedgerService.unfreeze(enterprise.getId(), unmatchedQty, "AUCTION",
                        currentUser.getUserId(), "撤单解冻剩余配额", null);
            }
        }

        order.setStatus(AuctionOrderStatusEnum.CANCELLED.getCode());
        order = auctionOrderRepository.save(order);
        log.info("Auction order cancelled: orderId={}, user={}, direction={}, unfreezeQty={}",
                orderId, currentUser.getUsername(), order.getDirection(), unmatchedQty);
        return toOrderResponse(order);
    }

    /**
     * 改单：原子地「撤销旧单 + 按新价格/新数量重挂新单」（D-02）。
     *
     * <p>四条契约：
     * <ol>
     *   <li><b>原子性来自本方法的 {@code @Transactional}</b>：任一步失败（方向守卫、限价、
     *       准入/信誉闸门、余额不足）都会让整笔操作回滚——旧单不会真的被撤销，
     *       新单也不会真的挂出，绝不留下「已撤销但没重挂」的半成品状态。</li>
     *   <li><b>解冻先于冻结</b>：第 4 步 {@code doCancel} 先解冻旧单剩余冻结额，
     *       第 5 步 {@code doPlace*} 再按新参数冻结，因此余额检查看到的是解冻后的可用余额。</li>
     *   <li><b>禁止两条错误路径</b>：不得由 Controller 连调撤单+挂单两个端点（两个 HTTP 请求
     *       = 两个事务）；不得类内 {@code this.cancelOrder(...)} / {@code this.placeBuyOrder(...)}
     *       自调用（绕过 Spring 代理，锁与事务注解全部静默失效）。</li>
     *   <li><b>不原地改记录</b>：新单号由 {@link #generateOrderNo} 生成，与旧单无关联，
     *       避免冻结额与挂单参数出现中间态。</li>
     * </ol>
     *
     * <p>业务校验全部复用挂单路径（{@link #validateOrderRequest} 的限价与正数校验、
     * {@link #doPlaceBuy}/{@link #doPlaceSell} 的准入证书 + 信誉分 + 反向挂单自成交 + 冻结），
     * 不新增平行校验——两处真相源必然漂移。
     *
     * @param currentUser 当前登录用户（所有权在 {@link #doCancel} 内校验）
     * @param orderId     待修改的挂单 ID
     * @param request     新参数；direction 必须与旧单一致（改价/改量，不改向）
     * @return 新挂出的挂单响应（旧单已置 CANCELLED）
     */
    @DistributedLock(key = "'auction:matching'", expireTime = 30, waitTime = 0)
    @Transactional
    public AuctionOrderResponse amendOrder(JwtUserDetails currentUser, Long orderId, AuctionOrderRequest request) {
        AuctionOrder order = auctionOrderRepository.findById(orderId)
                .orElseThrow(() -> new TradeException(ErrorCode.TRADE_NOT_FOUND, "拍卖挂单不存在: " + orderId));

        // 方向守卫（D-02 只授权改价/改量）。
        // 允许改方向会同时触发两个问题：反向自成交闸门要按新方向重查，
        // 且「刚撤的旧单算不算活跃反向挂单」的语义会变得纠缠不清。
        // 换向请走「先撤单再重新挂单」两步，语义明确且各自有独立审计。
        // 此步只读，失败时零资产变动、零写入。
        if (request == null || request.getDirection() == null
                || !request.getDirection().equals(order.getDirection())) {
            throw new TradeException(ErrorCode.PARAM_ERROR,
                    "改单不允许变更买卖方向：方向变更等于另一笔挂单，请撤销后重新下单");
        }

        // 新参数的限价与正数校验必须在任何资产变动之前（与挂单入口同一条约束）。
        // 若先解冻再因超限价被拒，用户会看到一次无意义的资产解锁/重锁。
        validateOrderRequest(request);

        // 步骤 4：撤旧——所有权、状态闸门、解冻、置 CANCELLED 全在 doCancel 内；
        // 非本人或状态不可撤时在此抛出，此前（步骤 2-3）零资产变动。
        doCancel(order, currentUser);

        // 步骤 5：挂新——用已校验一致的旧单方向分派，复用全部四道闸门与冻结顺序。
        // 因方向不变，反向自成交闸门查的是另一方向，刚被置 CANCELLED 的旧单不可能被误判为冲突。
        return order.getDirection() == 1 ? doPlaceBuy(currentUser, request) : doPlaceSell(currentUser, request);
    }

    /**
     * 撮合成交时转让配额。
     *
     * <p>卖方 {@code frozen−, total−} 与买方 {@code tradable+, total+} 由同一次
     * {@link QuotaLedgerService#transfer} 完成——一次调用两行流水，卖方行先写。
     * 之前的「卖方内联改、买方走账本」两段式会让卖方那一半永远没有流水。
     *
     * @param buyerUserId  买方
     * @param sellerUserId 卖方
     * @param quantity     撮合数量（配额吨数）
     * @param tradeId      交易ID
     */
    private void updateEnterpriseQuota(Long buyerUserId, Long sellerUserId, BigDecimal quantity, Long tradeId) {
        Enterprise sellerEnterprise = enterpriseRepository.findByUserId(sellerUserId)
                .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, quantity));
        Enterprise buyerEnterprise = enterpriseRepository.findByUserId(buyerUserId)
                .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, quantity));

        quotaLedgerService.transfer(sellerEnterprise.getId(), buyerEnterprise.getId(), quantity,
                "AUCTION", buyerUserId, "双向拍卖撮合成交配额划转", tradeId);
    }

    /**
     * 生成挂单编号
     */
    private String generateOrderNo(String prefix) {
        return prefix + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                + String.format("%04d", MATCH_RNG.nextInt(10000));
    }

    /**
     * 生成撮合编号
     */
    private String generateMatchNo() {
        return "MT" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                + String.format("%04d", MATCH_RNG.nextInt(10000));
    }

    /**
     * AuctionOrder → AuctionOrderResponse
     */
    private AuctionOrderResponse toOrderResponse(AuctionOrder order) {
        BigDecimal remaining = order.getQuantity().subtract(
                order.getMatchedQuantity() != null ? order.getMatchedQuantity() : BigDecimal.ZERO);

        String directionText = order.getDirection() == 1 ? "买入" : "卖出";
        String statusText = safeAuctionStatusText(order.getStatus());

        return AuctionOrderResponse.builder()
                .id(order.getId())
                .orderNo(order.getOrderNo())
                .userId(order.getUserId())
                .direction(order.getDirection())
                .directionText(directionText)
                .quantity(order.getQuantity())
                .price(order.getPrice())
                .matchedQuantity(order.getMatchedQuantity())
                .remainingQuantity(remaining)
                .frozenAmount(order.getFrozenAmount())
                .status(order.getStatus())
                .statusText(statusText)
                .settlementPrice(order.getSettlementPrice())
                .matchedAt(order.getMatchedAt())
                .createdAt(order.getCreatedAt())
                .build();
    }

    /**
     * 批量解析撮合结果涉及的用户名称（解决 N+1 查询问题）
     */
    private Map<Long, String> resolveUserNames(List<MatchingResult> matches) {
        Set<Long> userIds = new HashSet<>();
        for (MatchingResult m : matches) {
            userIds.add(m.getBuyerId());
            userIds.add(m.getSellerId());
        }
        return userRepository.findAllById(userIds).stream()
                .collect(Collectors.toMap(User::getId, User::getRealName, (a, b) -> a));
    }

    /**
     * MatchingResult → MatchingResultResponse
     */
    private MatchingResultResponse toMatchResponse(MatchingResult match) {
        String buyerName = userRepository.findById(match.getBuyerId())
                .map(User::getRealName).orElse("未知");
        String sellerName = userRepository.findById(match.getSellerId())
                .map(User::getRealName).orElse("未知");
        String statusText = safeMatchingStatusText(match.getStatus());

        return buildMatchResponse(match, buyerName, sellerName, statusText);
    }

    private MatchingResultResponse toMatchResponse(MatchingResult match, Map<Long, String> userNames) {
        String buyerName = userNames.getOrDefault(match.getBuyerId(), "未知");
        String sellerName = userNames.getOrDefault(match.getSellerId(), "未知");
        String statusText = safeMatchingStatusText(match.getStatus());

        return buildMatchResponse(match, buyerName, sellerName, statusText);
    }

    private MatchingResultResponse buildMatchResponse(MatchingResult match, String buyerName,
                                                       String sellerName, String statusText) {

        return MatchingResultResponse.builder()
                .id(match.getId())
                .matchNo(match.getMatchNo())
                .buyOrderId(match.getBuyOrderId())
                .sellOrderId(match.getSellOrderId())
                .buyerId(match.getBuyerId())
                .sellerId(match.getSellerId())
                .buyerName(buyerName)
                .sellerName(sellerName)
                .matchedQuantity(match.getMatchedQuantity())
                .settlementPrice(match.getSettlementPrice())
                .totalAmount(match.getTotalAmount())
                .status(match.getStatus())
                .statusText(statusText)
                .transactionId(match.getTransactionId())
                .settledAt(match.getSettledAt())
                .createdAt(match.getCreatedAt())
                .build();
    }

    private String safeAuctionStatusText(Integer code) {
        AuctionOrderStatusEnum e = AuctionOrderStatusEnum.fromCode(code);
        return e != null ? e.getDescription() : "";
    }

    private String safeMatchingStatusText(Integer code) {
        MatchingStatusEnum e = MatchingStatusEnum.fromCode(code);
        return e != null ? e.getDescription() : "";
    }
}
