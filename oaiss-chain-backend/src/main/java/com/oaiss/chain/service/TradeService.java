package com.oaiss.chain.service;

import com.oaiss.chain.dto.TradeRequest;
import com.oaiss.chain.dto.TradeResponse;
import com.oaiss.chain.entity.AuctionOrder;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.enums.TradeStatusEnum;
import com.oaiss.chain.enums.TradeTypeEnum;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.annotation.DistributedLock;
import com.oaiss.chain.exception.TradeException;
import com.oaiss.chain.repository.AuctionOrderRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.QuotaAccountRepository;
import com.oaiss.chain.repository.TransactionRepository;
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
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 碳交易服务
 * 
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
@SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "构造器注入的是 Spring 单例协作者（无状态 Bean），"
                + "Lombok 生成构造器直接持有引用是框架约定；返回副本会破坏代理与事务语义。")
public class TradeService {

    private final TransactionRepository transactionRepository;
    private final EnterpriseRepository enterpriseRepository;
    private final MetricsService metricsService;
    private final NotificationService notificationService;
    private final CarbonCoinService carbonCoinService;
    private final CreditScoreService creditScoreService;
    private final PriceLimitService priceLimitService;
    /** 准入证书门禁：未签发 / 已吊销 / 已过期都不得参与交易 */
    private final CertificateGateService certificateGateService;
    /** 成交风控分流：与拍卖撮合同一套规则（大额 / 偏离均价 / 低信誉 / 洗售） */
    private final TradeRiskAssessor tradeRiskAssessor;
    /** 命中风控时建待审工单；审核通过才结算，驳回纯解冻 */
    private final TradeAuditService tradeAuditService;
    private final org.springframework.context.ApplicationEventPublisher eventPublisher;
    /**
     * 参与方姓名脱敏的唯一实现方（D-14-05）。
     *
     * <p>交易侧只消费其 {@code resolveParticipantNames} 的结果，不得自行实现哈希或脱敏逻辑；
     * {@code SearchService} 不依赖 {@code TradeService}，不构成循环依赖。</p>
     */
    private final SearchService searchService;
    private final QuotaAccountRepository quotaAccountRepository;
    private final QuotaLedgerService quotaLedgerService;
    private final AuctionOrderRepository auctionOrderRepository;

    /**
     * 创建交易（P2P）
     */
    @DistributedLock(key = "'trade:seller:' + #currentUser.userId", expireTime = 30)
    @Transactional
    public TradeResponse createP2PTrade(JwtUserDetails currentUser, TradeRequest request) {
        if (!TradeTypeEnum.P2P.getCode().equals(request.getTradeType())) {
            throw TradeException.tradeNotFound(0L); // 不匹配类型
        }

        // 如果请求未携带 sellerId，则默认使用当前登录用户作为卖方
        Long sellerId = request.getSellerId() != null ? request.getSellerId() : currentUser.getUserId();
        Long buyerId = request.getBuyerId();

        if (buyerId == null) {
            throw new TradeException(ErrorCode.PARAM_ERROR, "买方ID不能为空");
        }

        if (sellerId.equals(buyerId)) {
            throw TradeException.samePartyError(sellerId);
        }

        // 验证当前用户必须是卖方（防止越权）
        if (!currentUser.getUserId().equals(sellerId)) {
            throw TradeException.unauthorizedTrade(currentUser.getUserId(), sellerId);
        }

        Enterprise sellerEnterprise = enterpriseRepository.findByUserId(sellerId)
                .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, request.getQuantity()));

        // 信誉分风控闸门：被限制交易或账户冻结的发起方不得创建 P2P 交易
        assertTradeAllowed(sellerEnterprise.getId());
        certificateGateService.assertEnterpriseAdmitted(sellerEnterprise.getId());

        BigDecimal transferAmount = request.getQuantity();
        BigDecimal unitPrice = request.getUnitPrice() != null && request.getUnitPrice().compareTo(BigDecimal.ZERO) > 0
                ? request.getUnitPrice() : BigDecimal.ONE;

        // P2P 挂单阶段：冻结卖方 QuotaAccount 配额指标而非碳币（对齐 PRO §4.4 REQ-TRADE-08 契约）
        //
        // 这里的读只做「前置拒绝」：让配额不足在交易行落库之前就以 TradeException 失败
        // （错误码与文案是前端契约）。真正的写交给账本——配额四列的唯一合法写入口是
        // QuotaLedgerService，内联 set 会让这次冻结在流水里没有任何痕迹。
        QuotaAccount quotaAccount = quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(sellerEnterprise.getId())
                .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, transferAmount));
        if (quotaAccount.getTradable() == null || quotaAccount.getTradable().compareTo(transferAmount) < 0) {
            throw TradeException.insufficientQuota(
                    quotaAccount.getTradable() != null ? quotaAccount.getTradable() : BigDecimal.ZERO,
                    transferAmount);
        }
        quotaLedgerService.freeze(sellerEnterprise.getId(), transferAmount, "P2P", sellerId,
                "P2P 挂单冻结配额", null);

        BigDecimal totalAmount = transferAmount.multiply(unitPrice);

        Transaction trade = Transaction.builder()
                .tradeNo(CommonUtils.generateTradeId())
                .tradeType(request.getTradeType())
                .sellerId(sellerId)
                .buyerId(buyerId)
                .quantity(request.getQuantity())
                .unitPrice(unitPrice)
                .totalAmount(totalAmount)
                .reportId(request.getReportId())
                .status(TradeStatusEnum.PENDING.getCode())
                .remark(request.getRemark())
                .build();

        trade = transactionRepository.save(trade);

        log.info("P2P trade created: {} ({} -> {}, qty: {}, price: {})",
                trade.getTradeNo(), sellerId, buyerId, request.getQuantity(), unitPrice);

        // 写路径调用方受 hasRole('ENTERPRISE') 约束，实际恒为匿名；仍走同一闸门以保持单一口径
        return toResponse(trade, canRevealRealNames(currentUser));
    }

    /**
     * [DEFENSE-TRACE-TRADE-CONFIRM-01]
     * 【业务功能】：P2P 交易确认与双向资产/配额货款两讫结算 (DVP)
     * 【对应前端页面】：views/enterprise/TradingP2P.vue (/enterprise/trading/p2p)
     * 【对应前端API】：api/trade.ts -> confirmTrade()
     * 【可见UI操作】：在“我的挂单/待确认交易”列表点击【确认成交】
     * 【底层核心服务】：TradeService.confirmTrade -> CarbonCoinService.buyQuota/sellQuota
     * 安全措施：
     * 1. 仅允许PENDING状态的交易确认（防止并发重复确认）
     * 2. 立即转移为PROCESSING状态，防止竞态条件
     *
     * <p>确认回执对双方一律匿名，与 D-14-05「成交后也不揭晓」一致；确认方身份由当前登录态决定，
     * 响应体不承担身份披露职责。本方法只有 userId 拿不到角色，`@PreAuthorize` 虽含 ADMIN，
     * 但 D-14-05 的实名豁免只覆盖交易列表与详情两条读路径，故此处固定匿名。</p>
     *
     * <p><b>为什么必须持锁（A4）：</b>状态机是「读状态 → 判定 → 写状态」，两个并发请求
     * 都能在对方写之前读到 PENDING。没有锁时两次确认都通过闸门，各建一张待审工单，
     * 两张工单各自「通过」就是两次结算。锁键按交易 ID 收敛，
     * 与 {@code TradeAuditService.approve/reject} 的 {@code trade:audit:{id}} 不重叠
     * （确认与裁决是先后关系，不需要互斥），但同一笔交易的确认彼此互斥。</p>
     */
    @DistributedLock(key = "'trade:confirm:' + #tradeId", expireTime = 30, waitTime = 0)
    @Transactional
    public TradeResponse confirmTrade(Long tradeId, Long currentUserId) {
        Transaction trade = transactionRepository.findById(tradeId)
                .orElseThrow(() -> TradeException.tradeNotFound(tradeId));

        if (!trade.getSellerId().equals(currentUserId) && !trade.getBuyerId().equals(currentUserId)) {
            throw TradeException.tradeNotFound(tradeId);
        }

        TradeStatusEnum status = TradeStatusEnum.fromCode(trade.getStatus());
        // 严格检查：仅PENDING状态允许确认（防止并发确认和重复确认）
        if (status != TradeStatusEnum.PENDING) {
            throw TradeException.orderCompleted(tradeId);
        }

        final BigDecimal tradeQuantity = trade.getQuantity();
        Enterprise sellerEnterprise = enterpriseRepository.findByUserId(trade.getSellerId())
                .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, tradeQuantity));
        Enterprise buyerEnterprise = enterpriseRepository.findByUserId(trade.getBuyerId())
                .orElseThrow(() -> TradeException.tradeNotFound(tradeId));

        // 结算门禁：挂单时的校验覆盖不了「冻结期内被吊销」的情况——此刻才真正发生
        // 配额与碳币的交割，必须以双方当时的证书状态为准，任一方不合规即整笔拒绝。
        // 放在状态改写之前，避免拒绝时把交易留在 PROCESSING 的半途状态。
        certificateGateService.assertEnterpriseAdmitted(sellerEnterprise.getId());
        certificateGateService.assertEnterpriseAdmitted(buyerEnterprise.getId());

        // ===== 风控分流（与拍卖撮合同口径）=====
        //
        // 历史缺口：拍卖撮合走 TradeRiskAssessor 分流，命中则生成待审工单、
        // 资产留在冻结态等审核；而 P2P 确认**确认即结算**，完全没有风控。
        // 同一个「成交审核」业务，两条通道口径不一致——P2P 成了绕开审核的后门。
        //
        // 现在把分流前置到任何资产移动之前：命中则建工单、**状态立刻推进到 PROCESSING**、
        // 资产一分不动。审核通过才发生首次移动（TradeAuditService.approve），
        // 驳回则纯解冻（reject）。这与拍卖侧完全对称。
        //
        // A4 修复：此处原先只写 auditStatus、status 仍是 PENDING。上面的
        // 「仅 PENDING 可确认」闸门因此对同一笔交易不再生效——第二次点击确认
        // 会再走一遍本分支、再建一张待审工单，两张工单各自「通过」就是两次结算。
        // 状态推进必须与工单创建在同一次落库里完成：先写状态再建工单，
        // 任何一步失败都整体回滚，不存在「状态已改、工单没建」的半途态。
        TradeRiskAssessor.Decision riskDecision = assessP2pRisk(trade);
        if (riskDecision.requiresAudit()) {
            trade.setStatus(TradeStatusEnum.PROCESSING.getCode());
            trade.setAuditStatus(com.oaiss.chain.entity.TradeAudit.AUDIT_PENDING);
            trade = transactionRepository.save(trade);
            tradeAuditService.createPendingAudit(trade.getId(), riskDecision.reasons());

            notificationService.sendBatchNotificationsAsync(
                    java.util.List.of(trade.getSellerId(), trade.getBuyerId()),
                    "P2P 成交待审核",
                    "您的 P2P 交易 " + trade.getTradeNo() + " 已达成 " + tradeQuantity
                            + " 吨，成交价 " + trade.getUnitPrice()
                            + " 碳币/吨，正在审核中。审核通过后资金与配额才会结算。",
                    "TRADE");

            log.info("P2P confirm routed to audit: tradeId={}, qty={}, price={}, reasons={}",
                    tradeId, tradeQuantity, trade.getUnitPrice(), riskDecision.reasons());
            return toResponse(trade, false);
        }

        // 立即将状态设置为PROCESSING并保存，防止并发请求重复操作
        trade.setStatus(TradeStatusEnum.PROCESSING.getCode());
        transactionRepository.save(trade);

        // P2P 成交交割契约（对齐 PRO §4.4 REQ-TRADE-08 与 DoubleAuctionService:952-968 原子交割规范）：
        // 1. 扣除买方支付碳币转给卖方
        BigDecimal totalAmount = trade.getTotalAmount();
        carbonCoinService.buyQuota(trade.getBuyerId(), totalAmount, tradeQuantity, trade.getId());
        carbonCoinService.sellQuota(trade.getSellerId(), totalAmount, tradeQuantity, trade.getId());

        // 2. 卖方扣冻结/总额、买方增可交易/总额——同一次账本 transfer 写两行流水
        updateEnterpriseQuota(trade.getBuyerId(), trade.getSellerId(), tradeQuantity, trade.getId());

        trade.setStatus(TradeStatusEnum.COMPLETED.getCode());
        trade.setCompletedAt(LocalDateTime.now());
        trade = transactionRepository.save(trade);

        // 发布交易完成事件，驱动异步区块链存证
        String tradeDataJson = String.format(
                "{\"tradeNo\":\"%s\",\"tradeType\":\"P2P\",\"sellerId\":%d,\"buyerId\":%d,\"quantity\":%s,\"unitPrice\":%s,\"totalAmount\":%s,\"completedAt\":\"%s\"}",
                trade.getTradeNo(), trade.getSellerId(), trade.getBuyerId(), trade.getQuantity(), trade.getUnitPrice(), trade.getTotalAmount(), trade.getCompletedAt()
        );
        eventPublisher.publishEvent(new com.oaiss.chain.event.TradeCompletedEvent(this, trade.getId(), tradeDataJson));

        // 通知对手方（非确认方）：交易已确认完成
        Long counterpartyId = currentUserId.equals(trade.getSellerId()) ? trade.getBuyerId() : trade.getSellerId();
        notificationService.sendNotificationAsync(counterpartyId,
                "P2P交易已完成", "您的 P2P 交易 " + trade.getTradeNo() + " 已被对方确认，交易完成",
                "TRADE", trade.getId(), "TRADE");

        log.info("Trade completed: {}", trade.getTradeNo());
        return toResponse(trade, false);
    }

    /**
     * 取消交易
     */
    @Transactional
    public TradeResponse cancelTrade(Long tradeId, JwtUserDetails currentUser) {
        Transaction trade = transactionRepository.findById(tradeId)
                .orElseThrow(() -> TradeException.tradeNotFound(tradeId));

        // 权限校验：仅卖方、买方或管理员允许取消
        boolean isParticipant = currentUser != null && (currentUser.isAdmin()
                || (trade.getSellerId() != null && trade.getSellerId().equals(currentUser.getUserId()))
                || (trade.getBuyerId() != null && trade.getBuyerId().equals(currentUser.getUserId())));
        if (!isParticipant) {
            throw new BusinessException(ErrorCode.PERMISSION_DENIED, "无权取消非本人参与的交易");
        }

        TradeStatusEnum status = TradeStatusEnum.fromCode(trade.getStatus());
        if (!status.isCancellable()) {
            throw TradeException.orderCancelled(tradeId);
        }

        trade.setStatus(TradeStatusEnum.CANCELLED.getCode());
        trade = transactionRepository.save(trade);

        // 撤单阶段：即时原路解冻卖方 QuotaAccount 配额（对齐 PRO §4.4 REQ-TRADE-08）
        // 写由账本完成；账本会把解冻量 clamp 到当前冻结量，因此不会出现「冻结扣成负数」。
        final BigDecimal cancelQty = trade.getQuantity();
        final Long sellerUserId = trade.getSellerId();
        Enterprise sellerEnterprise = enterpriseRepository.findByUserId(sellerUserId).orElse(null);
        if (sellerEnterprise != null) {
            quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(sellerEnterprise.getId()).ifPresent(ignored -> {
                quotaLedgerService.unfreeze(sellerEnterprise.getId(), cancelQty, "P2P",
                        sellerUserId, "P2P 撤单解冻配额", null);
                log.info("P2P 撤单解冻卖方配额: enterpriseId={}, qty={}", sellerEnterprise.getId(), cancelQty);
            });
        }

        // 通知对手方：订单已取消
        Long counterpartyId = currentUser.getUserId().equals(trade.getSellerId()) ? trade.getBuyerId() : trade.getSellerId();
        notificationService.sendNotificationAsync(counterpartyId,
                "P2P交易已取消", "您参与的 P2P 交易 " + trade.getTradeNo() + " 已被取消",
                "TRADE", trade.getId(), "TRADE");

        log.info("Trade cancelled: {} by user {}", trade.getTradeNo(), currentUser.getUsername());
        return toResponse(trade, canRevealRealNames(currentUser));
    }

    /**
     * 获取交易详情（含权限校验）
     */
    @Transactional(readOnly = true)
    public TradeResponse getTrade(Long tradeId, JwtUserDetails currentUser) {
        Transaction trade = transactionRepository.findById(tradeId)
                .orElseThrow(() -> TradeException.tradeNotFound(tradeId));

        // 权限校验：管理员/审核员/第三方可查看所有，企业用户只能查看自己参与的交易
        boolean isParticipant = trade.getSellerId().equals(currentUser.getUserId())
                || trade.getBuyerId().equals(currentUser.getUserId());
        if (!currentUser.isAdmin() && !currentUser.isReviewer() && !currentUser.hasRole("THIRD_PARTY") && !isParticipant) {
            throw new BusinessException(ErrorCode.PERMISSION_DENIED, "无权查看此交易详情");
        }

        return toResponse(trade, canRevealRealNames(currentUser));
    }

    /**
     * 分页查询交易
     */
    public Page<TradeResponse> listTrades(Long sellerId, Long buyerId,
            Integer tradeType, Integer status, Integer page, Integer size,
            JwtUserDetails currentUser) {
        size = CommonUtils.sanitizePageSize(size);
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<Transaction> trades = transactionRepository.search(sellerId, buyerId, tradeType, status, pageable);
        Map<Long, String> displayNames =
                searchService.resolveParticipantNames(trades.getContent(), canRevealRealNames(currentUser));
        return trades.map(t -> toResponse(t, displayNames));
    }

    /**
     * 查询我的交易（作为买方或卖方）
     */
    public Page<TradeResponse> listMyTrades(JwtUserDetails currentUser,
            Integer tradeType, Integer status, String tradeNo, String keyword, String identity,
            LocalDateTime startTime, LocalDateTime endTime,
            Integer page, Integer size) {
        size = CommonUtils.sanitizePageSize(size);
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Long userId = currentUser.getUserId();
        Page<Transaction> trades = transactionRepository.findByUserIdRelated(
                userId,
                tradeType,
                status,
                normalizeFilterValue(tradeNo),
                normalizeFilterValue(keyword),
                normalizeIdentity(identity),
                startTime,
                endTime,
                pageable);
        Map<Long, String> displayNames =
                searchService.resolveParticipantNames(trades.getContent(), canRevealRealNames(currentUser));
        return trades.map(t -> toResponse(t, displayNames));
    }

    // ==================== 私有方法 ====================

    /**
     * 交易准入校验（证书 + 信誉分）。
     *
     * <p>顺序有意为之：先判证书再判信誉分。证书是「有没有资格进场」，
     * 信誉分是「进场后守不守规矩」——先回答前者，错误提示才不会误导。</p>
     *
     * @param enterpriseId 发起方企业ID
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
     * 单笔交易的响应组装，按角色决定实名或匿名。
     *
     * <p>脱敏逻辑全部委托 {@link SearchService#resolveParticipantNames}，
     * 本类不持有任何哈希或盐值（D-14-05）。</p>
     *
     * @param revealNames true = 管理员 / 第三方监管，返回真实姓名；false = 其余角色，返回稳定别名
     */
    private TradeResponse toResponse(Transaction trade, boolean revealNames) {
        Map<Long, String> displayNames =
                searchService.resolveParticipantNames(java.util.List.of(trade), revealNames);
        String sellerName = displayNames.getOrDefault(trade.getSellerId(), SearchService.UNKNOWN_NAME);
        String buyerName = trade.getBuyerId() > 0
                ? displayNames.getOrDefault(trade.getBuyerId(), SearchService.UNKNOWN_NAME)
                : SearchService.PENDING_BUYER_NAME;

        return buildResponse(trade, sellerName, buyerName);
    }

    private TradeResponse toResponse(Transaction trade, Map<Long, String> userNames) {
        String sellerName = userNames.getOrDefault(trade.getSellerId(), "未知");
        String buyerName = trade.getBuyerId() > 0
                ? userNames.getOrDefault(trade.getBuyerId(), "未知")
                : "待定";

        return buildResponse(trade, sellerName, buyerName);
    }

    /**
     * 是否允许看到真实主体名称。
     *
     * <p>判据与 {@code SearchService.searchTradesWithKeyword} 同一口径：
     * 仅管理员与第三方监管具备穿透核查需要，其余角色（含审核员）一律匿名。</p>
     */
    private boolean canRevealRealNames(JwtUserDetails currentUser) {
        return currentUser != null
                && (currentUser.isAdmin() || currentUser.hasRole("THIRD_PARTY"));
    }

    private TradeResponse buildResponse(Transaction trade, String sellerName, String buyerName) {
        return TradeResponse.builder()
                .id(trade.getId())
                .tradeNo(trade.getTradeNo())
                .tradeType(trade.getTradeType())
                .tradeTypeText(safeTradeTypeText(trade.getTradeType()))
                .sellerId(trade.getSellerId())
                .sellerName(sellerName)
                .buyerId(trade.getBuyerId())
                .buyerName(buyerName)
                .quantity(trade.getQuantity())
                .unitPrice(trade.getUnitPrice())
                .totalAmount(trade.getTotalAmount())
                .reportId(trade.getReportId())
                .status(trade.getStatus())
                .statusText(safeTradeStatusText(trade.getStatus()))
                .remark(trade.getRemark())
                .blockchainTxHash(trade.getBlockchainTxHash())
                .completedAt(trade.getCompletedAt())
                .createdAt(trade.getCreatedAt())
                .auditStatus(trade.getAuditStatus())
                .build();
    }

    /**
     * P2P 成交的风控分流评估——与拍卖撮合 {@code DoubleAuctionService} 同一套规则。
     *
     * <p>TASK-PHASE5-03: 完善市场基准价格缺省时的风控多级兜底逻辑。
     * 当近 30 日成交均价为 null 时依次回退至当日挂单中位数与官方基准指导价，
     * 并在 TradeRiskAssessor 中记录 BENCHMARK_FALLBACK 标记，杜绝冷启动价格风控降级穿透。</p>
     */
    private TradeRiskAssessor.Decision assessP2pRisk(Transaction trade) {
        BigDecimal referencePrice = null;
        boolean benchmarkFallback = false;
        Integer buyerCredit = null;
        Integer sellerCredit = null;
        try {
            referencePrice = transactionRepository.findAverageUnitPriceSince(
                    LocalDateTime.now().minusDays(
                            tradeRiskAssessor.getProperties().getPriceReferenceDays()));
            if (referencePrice == null) {
                // 冷启动均价为空时，依次回退至当日挂单中位数与官方基准指导价
                referencePrice = resolveTodayMedianOrderPrice();
                if (referencePrice == null) {
                    referencePrice = tradeRiskAssessor.getProperties().getDefaultBenchmarkPrice();
                }
                benchmarkFallback = true;
            }
            Map<Long, Integer> scores =
                    creditScoreService.getScoresByUserIds(
                            Set.of(trade.getSellerId(), trade.getBuyerId()));
            if (scores != null) {
                sellerCredit = scores.get(trade.getSellerId());
                buyerCredit = scores.get(trade.getBuyerId());
            }
        } catch (Exception e) {
            // 参数含 e.getMessage()，显式守卫既满足 PMD GuardLogStatement，也避免异常路径上的无谓求值
            if (log.isWarnEnabled()) {
                log.warn("[AUDIT] P2P 风险分流取数失败，降级评估: {}", e.getMessage());
            }
            if (referencePrice == null) {
                referencePrice = tradeRiskAssessor.getProperties().getDefaultBenchmarkPrice();
                benchmarkFallback = true;
            }
        }
        // P2P 没有撮合环节，不存在自成交/洗售嫌疑，该维度传 false。
        return tradeRiskAssessor.assess(trade, referencePrice, buyerCredit, sellerCredit, false, benchmarkFallback);
    }

    private BigDecimal resolveTodayMedianOrderPrice() {
        if (auctionOrderRepository == null) {
            return null;
        }
        try {
            LocalDateTime startOfDay = LocalDateTime.now().with(LocalTime.MIN);
            List<AuctionOrder> orders = auctionOrderRepository.findByCreatedAtAfterAndDeletedFalseOrderByPriceAsc(startOfDay);
            if (orders == null || orders.isEmpty()) {
                return null;
            }
            int size = orders.size();
            if (size % 2 == 1) {
                return orders.get(size / 2).getPrice();
            } else {
                BigDecimal p1 = orders.get(size / 2 - 1).getPrice();
                BigDecimal p2 = orders.get(size / 2).getPrice();
                return p1.add(p2).divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP);
            }
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 更新买卖双方配额（对齐 DoubleAuctionService:952-968 原子交割规范）。
     *
     * <p>卖方 {@code frozen−, total−} 与买方 {@code tradable+, total+} 必须由<b>同一次</b>
     * {@link QuotaLedgerService#transfer} 完成：先前「卖方内联改、买方走账本」的两段式
     * 让卖方那一半永远没有流水，成交后账本加总与账户余额对不上。
     */
    private void updateEnterpriseQuota(Long buyerUserId, Long sellerUserId, BigDecimal quantity, Long tradeId) {
        Enterprise sellerEnterprise = enterpriseRepository.findByUserId(sellerUserId)
                .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, quantity));
        Enterprise buyerEnterprise = enterpriseRepository.findByUserId(buyerUserId)
                .orElseThrow(() -> TradeException.insufficientQuota(BigDecimal.ZERO, quantity));

        quotaLedgerService.transfer(sellerEnterprise.getId(), buyerEnterprise.getId(), quantity,
                "P2P", buyerUserId, "P2P成交配额划转", tradeId);
    }

    private String normalizeFilterValue(String value) {
        if (value == null) {
            return null;
        }

        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String normalizeIdentity(String identity) {
        String normalized = normalizeFilterValue(identity);
        if (normalized == null) {
            return null;
        }

        String lowercase = normalized.toLowerCase(Locale.ROOT);
        if ("buyer".equals(lowercase) || "seller".equals(lowercase)) {
            return lowercase;
        }
        return null;
    }

    private String safeTradeTypeText(Integer code) {
        try {
            TradeTypeEnum e = TradeTypeEnum.fromCode(code);
            return e.getDescription();
        } catch (IllegalArgumentException ex) {
            return "未知";
        }
    }

    private String safeTradeStatusText(Integer code) {
        try {
            TradeStatusEnum e = TradeStatusEnum.fromCode(code);
            return e.getDescription();
        } catch (IllegalArgumentException ex) {
            return "未知";
        }
    }
}
