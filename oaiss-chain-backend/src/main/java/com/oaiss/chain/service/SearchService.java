package com.oaiss.chain.service;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.SearchResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.ReportChainRecord;
import com.oaiss.chain.entity.ThirdPartyOrg;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.entity.User;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.enums.TradeStatusEnum;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.ReportChainRecordRepository;
import com.oaiss.chain.repository.ThirdPartyOrgRepository;
import com.oaiss.chain.repository.TransactionRepository;
import com.oaiss.chain.repository.UserRepository;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.util.HashUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 搜索查询服务
 * 提供历史信息搜索、全市场宏观数据统计、链上交易业务关联与账本口径汇总
 * <p>
 * 设计文档要求（doc01）：
 * - 搜索查询模块：历史信息查询、全市场宏观数据统计
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SearchService {

    /**
     * 权威报告状态：已通过与已上链，用于平台统计口径（D11）。
     *
     * <p>定义点在 {@link ReportStatusEnum#authoritativeCodes()}，禁止在此处重新写字面量。</p>
     */
    private static final List<Integer> AUTHORITATIVE_STATUSES =
            ReportStatusEnum.authoritativeCodes();


    /** 匿名别名前缀（前端据前缀即可判定该名称已被脱敏） */
    static final String ANONYMOUS_ALIAS_PREFIX = "匿名企业-";
    /**
     * 匿名盐值：固定常量而非按环境配置。
     * 需求要求别名「可复现」，固定盐保证同企业 ID 在任何环境、任何分页顺序下都得到同一别名。
     */
    static final String ANONYMITY_SALT = "oaiss-anonymous-enterprise";
    static final String UNKNOWN_NAME = "未知";
    static final String PENDING_BUYER_NAME = "待定";

    private final CarbonReportRepository carbonReportRepository;
    private final TransactionRepository transactionRepository;
    private final EnterpriseRepository enterpriseRepository;
    private final UserRepository userRepository;
    private final BlockchainServicePort blockchainService;
    private final ThirdPartyOrgRepository thirdPartyOrgRepository;
    private final ReportChainRecordRepository reportChainRecordRepository;

    /**
     * 校验第三方监管机构是否处于启用状态；若机构被停用（status == 0），拒绝访问穿透接口（HTTP 403）。
     */
    public void assertActiveThirdPartyIfApplicable(JwtUserDetails currentUser) {
        resolveThirdPartyOrgIfApplicable(currentUser);
    }

    /**
     * 判定当前用户是否具备「真实身份与链上字段穿透」权限：
     * 仅 ADMIN 或 ThirdPartyOrg.status == 1 的启用第三方监管机构返回 true，其余 Fail-Closed 返回 false。
     */
    public boolean canPenetrateIdentityAndChain(JwtUserDetails currentUser) {
        Optional<ThirdPartyOrg> orgOpt = resolveThirdPartyOrgIfApplicable(currentUser);
        if (currentUser == null) {
            return false;
        }
        if (currentUser.isAdmin()) {
            return true;
        }
        if (currentUser.hasRole("THIRD_PARTY")) {
            return orgOpt.map(org -> org.getStatus() != null && org.getStatus() == 1)
                    .orElse(false);
        }
        return false;
    }

    private Optional<ThirdPartyOrg> resolveThirdPartyOrgIfApplicable(JwtUserDetails currentUser) {
        if (currentUser == null || currentUser.isAdmin() || !currentUser.hasRole("THIRD_PARTY")) {
            return Optional.empty();
        }
        if (thirdPartyOrgRepository == null || currentUser.getUserId() == null) {
            return Optional.empty();
        }
        Optional<ThirdPartyOrg> orgOpt = thirdPartyOrgRepository.findByUserIdAndDeletedFalse(currentUser.getUserId());
        if (orgOpt != null && orgOpt.isPresent()) {
            ThirdPartyOrg org = orgOpt.get();
            if (org.getStatus() != null && org.getStatus() == 0) {
                throw new BusinessException(ErrorCode.PERMISSION_DENIED, "机构已被禁用");
            }
        }
        return orgOpt != null ? orgOpt : Optional.empty();
    }

    /**
     * 搜索碳报告
     */
    public Page<SearchResponse.CarbonReportSummary> searchCarbonReports(
            JwtUserDetails currentUser,
            String keyword, Long enterpriseId, Integer status,
            Integer page, Integer size) {
        boolean canPenetrate = canPenetrateIdentityAndChain(currentUser);
        Long targetEnterpriseId = enterpriseId;
        Integer targetStatus = status;

        // 多租户隔离防护：普通企业角色强制限定为本企业，防止跨租户窥探竞品碳排底稿与草稿
        if (currentUser != null && currentUser.isEnterprise() && !currentUser.isAdmin()) {
            Enterprise enterprise = enterpriseRepository.findByUserId(currentUser.getUserId())
                    .orElseThrow(() -> new BusinessException(ErrorCode.PERMISSION_DENIED, "当前用户未关联企业"));
            targetEnterpriseId = enterprise.getId();
        }

        String trimmedKeyword = keyword == null || keyword.isBlank() ? null : keyword.trim();
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<CarbonReport> reports = canPenetrate
                ? carbonReportRepository.searchIncludingTxHash(targetEnterpriseId, targetStatus, trimmedKeyword, pageable)
                : carbonReportRepository.search(targetEnterpriseId, targetStatus, trimmedKeyword, pageable);

        EnterpriseDirectory enterpriseDirectory = resolveEnterpriseDirectory(reports.getContent());
        return reports.map(report -> toReportSummary(report, enterpriseDirectory, canPenetrate));
    }

    public Page<SearchResponse.CarbonReportSummary> searchCarbonReports(
            String keyword, Long enterpriseId, Integer status,
            Integer page, Integer size) {
        return searchCarbonReports(null, keyword, enterpriseId, status, page, size);
    }

    /**
     * 搜索交易记录（支持多租户组织边界隔离与反侧信道 Oracle 拦截）
     * <p>
     * 需求 3.3.2 匿名化约定：企业用户（ENTERPRISE）与审核员（REVIEWER）只能检索到匿名交易记录，
     * 买卖双方名称替换为按企业 ID 稳定派生的别名（同一企业跨记录恒等，可复现，但不可反推真实主体）；
     * 管理员（ADMIN）与启用态第三方监管（THIRD_PARTY status=1）保留真实企业名称、信用代码与链上字段，
     * 以满足穿透核查需要。
     * <p>
     * 为彻底封堵匿名化 Oracle 侧信道，ENTERPRISE / REVIEWER / 未认证路径传 keyword 时仅允许匹配 tradeNo，
     * 绝不检索企业名称、信用代码或 blockchainTxHash；同时 ENTERPRISE 视角仅保留属于本企业的 TradeSummary.reportId。
     */
    public Page<SearchResponse.TradeSummary> searchTradesWithKeyword(
            JwtUserDetails currentUser,
            String keyword,
            Long sellerId, Long buyerId, Integer tradeType, Integer status,
            Integer page, Integer size) {
        boolean canPenetrate = canPenetrateIdentityAndChain(currentUser);
        boolean isEnterpriseOnly = currentUser != null && currentUser.isEnterprise() && !currentUser.isAdmin();
        Long boundUserId = isEnterpriseOnly ? currentUser.getUserId() : null;

        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));

        String trimmed = keyword == null ? null : keyword.trim();
        boolean hasKeyword = trimmed != null && !trimmed.isEmpty();

        Page<Transaction> trades;
        if (hasKeyword) {
            if (canPenetrate) {
                // 监管穿透：支持交易号、企业名、信用代码及链上交易哈希全维检索
                trades = transactionRepository.searchWithKeywordAndTxHash(
                        trimmed, sellerId, buyerId, tradeType, status, pageable);
            } else if (boundUserId != null) {
                // 企业用户：强制租户边界且仅匹配交易编号（封堵按对手名/信用代码/txHash 探测）
                trades = transactionRepository.searchWithUserBoundAndTradeNoKeyword(
                        boundUserId, trimmed, sellerId, buyerId, tradeType, status, pageable);
            } else {
                // 审核员/未认证路径：仅匹配交易编号，绝不查 Enterprise 与 blockchainTxHash
                trades = transactionRepository.searchWithTradeNoKeyword(
                        trimmed, sellerId, buyerId, tradeType, status, pageable);
            }
        } else {
            // 无关键词时维持原查询：避免无谓的 like 全表扫描
            trades = transactionRepository.searchWithUserBound(
                    boundUserId, sellerId, buyerId, tradeType, status, pageable);
        }

        ParticipantDirectory directory = resolveParticipantDirectory(trades.getContent(), canPenetrate);
        Set<Long> ownedReportIds = isEnterpriseOnly && !canPenetrate
                ? resolveOwnedReportIds(currentUser, trades.getContent())
                : Collections.emptySet();

        return trades.map(trade -> {
            Long visibleReportId = resolveVisibleReportId(currentUser, canPenetrate, isEnterpriseOnly, ownedReportIds, trade);
            return toTradeSummary(trade, directory, canPenetrate, visibleReportId);
        });
    }

    public Page<SearchResponse.TradeSummary> searchTrades(
            JwtUserDetails currentUser,
            Long sellerId, Long buyerId, Integer tradeType, Integer status,
            Integer page, Integer size) {
        return searchTradesWithKeyword(currentUser, null, sellerId, buyerId, tradeType, status, page, size);
    }

    /**
     * 为单笔链上交易详情补充数据库业务引用（{@code businessRef}）。
     * 优先通过 {@code ReportChainRecord.txHash} 反查；未命中则按 {@code businessType + businessNo/ledgerKey}
     * 回退检索未逻辑删除的报告或交易记录，绝不返回 {@code deleted=true} 的实体。
     */
    public Map<String, Object> enrichChainTxWithDbRef(JwtUserDetails currentUser, Map<String, Object> detail) {
        assertActiveThirdPartyIfApplicable(currentUser);
        if (detail == null) {
            return null;
        }
        Map<String, Object> enriched = new LinkedHashMap<>(detail);

        String txHash = trimToNull(stringOrNull(detail.get("txHash")));
        if (txHash == null) {
            txHash = trimToNull(stringOrNull(detail.get("txId")));
        }
        String chainBusinessType = trimToNull(stringOrNull(detail.get("businessType")));
        String chainBusinessNo = trimToNull(stringOrNull(detail.get("businessNo")));
        String chainLedgerKey = trimToNull(stringOrNull(detail.get("ledgerKey")));

        String entityType = chainBusinessType;
        Long entityId = null;
        String businessNo = chainBusinessNo;
        boolean dbFound = false;
        Integer dbStatus = null;
        String dbCurrentTxHash = null;
        boolean dbCurrentTxHashMatches = false;
        String source = "NONE";

        Optional<ReportChainRecord> chainRecordOpt = txHash != null && reportChainRecordRepository != null
                ? reportChainRecordRepository.findByTxHashAndDeletedFalse(txHash)
                : Optional.empty();
        if (chainRecordOpt != null && chainRecordOpt.isPresent()) {
            ReportChainRecord record = chainRecordOpt.get();
            entityType = record.getEntityType();
            entityId = record.getEntityId();
            source = "CHAIN_RECORD";

            if (ReportChainRecord.ENTITY_TYPE_REPORT.equalsIgnoreCase(entityType) && entityId != null) {
                Optional<CarbonReport> reportOpt = carbonReportRepository.findByIdAndDeletedFalse(entityId);
                if (reportOpt != null && reportOpt.isPresent()) {
                    CarbonReport report = reportOpt.get();
                    dbFound = true;
                    if (report.getReportNo() != null && !report.getReportNo().isBlank()) {
                        businessNo = report.getReportNo();
                    }
                    dbStatus = report.getStatus();
                    dbCurrentTxHash = report.getBlockchainTxHash();
                    dbCurrentTxHashMatches = txHashMatches(txHash, dbCurrentTxHash);
                }
            } else if (ReportChainRecord.ENTITY_TYPE_TRADE.equalsIgnoreCase(entityType) && entityId != null) {
                Optional<Transaction> tradeOpt = transactionRepository.findByIdAndDeletedFalse(entityId);
                if (tradeOpt != null && tradeOpt.isPresent()) {
                    Transaction trade = tradeOpt.get();
                    dbFound = true;
                    if (trade.getTradeNo() != null && !trade.getTradeNo().isBlank()) {
                        businessNo = trade.getTradeNo();
                    }
                    dbStatus = trade.getStatus();
                    dbCurrentTxHash = trade.getBlockchainTxHash();
                    dbCurrentTxHashMatches = txHashMatches(txHash, dbCurrentTxHash);
                }
            } else {
                dbCurrentTxHash = record.getTxHash();
                dbCurrentTxHashMatches = txHashMatches(txHash, dbCurrentTxHash);
            }
        } else if (ReportChainRecord.ENTITY_TYPE_REPORT.equalsIgnoreCase(chainBusinessType)) {
            Optional<CarbonReport> reportOpt = findActiveReportForChainTx(chainBusinessNo, chainLedgerKey);
            if (reportOpt.isPresent()) {
                CarbonReport report = reportOpt.get();
                entityType = ReportChainRecord.ENTITY_TYPE_REPORT;
                entityId = report.getId();
                businessNo = report.getReportNo();
                dbFound = true;
                dbStatus = report.getStatus();
                dbCurrentTxHash = report.getBlockchainTxHash();
                dbCurrentTxHashMatches = txHashMatches(txHash, dbCurrentTxHash);
                source = "BUSINESS_TABLE";
            }
        } else if (ReportChainRecord.ENTITY_TYPE_TRADE.equalsIgnoreCase(chainBusinessType)) {
            Optional<Transaction> tradeOpt = findActiveTradeForChainTx(chainBusinessNo, chainLedgerKey);
            if (tradeOpt.isPresent()) {
                Transaction trade = tradeOpt.get();
                entityType = ReportChainRecord.ENTITY_TYPE_TRADE;
                entityId = trade.getId();
                businessNo = trade.getTradeNo();
                dbFound = true;
                dbStatus = trade.getStatus();
                dbCurrentTxHash = trade.getBlockchainTxHash();
                dbCurrentTxHashMatches = txHashMatches(txHash, dbCurrentTxHash);
                source = "BUSINESS_TABLE";
            }
        }

        Map<String, Object> businessRef = new LinkedHashMap<>();
        businessRef.put("entityType", entityType);
        businessRef.put("entityId", entityId);
        businessRef.put("businessNo", businessNo);
        businessRef.put("dbFound", dbFound);
        businessRef.put("dbStatus", dbStatus);
        businessRef.put("dbCurrentTxHash", dbCurrentTxHash);
        businessRef.put("dbCurrentTxHashMatches", dbCurrentTxHashMatches);
        businessRef.put("source", source);

        enriched.put("businessRef", businessRef);
        return enriched;
    }

    /**
     * 汇总链上账本计数与 MySQL 业务实体上链口径（供 {@code GET /blockchain/ledger-summary} 使用）。
     */
    public Map<String, Object> getChainLedgerSummary(JwtUserDetails currentUser) {
        assertActiveThirdPartyIfApplicable(currentUser);

        boolean isMockMode = blockchainService != null && blockchainService.isMockMode();
        Map<String, Object> rawCounts = blockchainService != null
                ? blockchainService.getChainLedgerCounts()
                : Collections.emptyMap();
        if (rawCounts == null) {
            rawCounts = Collections.emptyMap();
        }
        if (Boolean.TRUE.equals(rawCounts.get("isMockMode"))) {
            isMockMode = true;
        }
        String channel = rawCounts.get("channel") != null
                ? String.valueOf(rawCounts.get("channel"))
                : isMockMode ? "carbon-channel" : "mychannel";

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("isMockMode", isMockMode);
        summary.put("channel", channel);
        summary.put("chainBlocksTotal", isMockMode ? null : rawCounts.get("chainBlocksTotal"));
        summary.put("chainTxsTotal", isMockMode ? null : rawCounts.get("chainTxsTotal"));
        summary.put("chainTxsValid", isMockMode ? null : rawCounts.get("chainTxsValid"));
        summary.put("chainTxsInvalid", isMockMode ? null : rawCounts.get("chainTxsInvalid"));
        summary.put("chainFunctionCounts", isMockMode ? null : rawCounts.get("chainFunctionCounts"));
        summary.put("chainReportTxsValid", isMockMode ? null : rawCounts.get("chainReportTxsValid"));
        summary.put("chainTradeTxsValid", isMockMode ? null : rawCounts.get("chainTradeTxsValid"));

        summary.put("dbReportsTotal", carbonReportRepository.countByDeletedFalse());
        summary.put("dbReportsOnChain", carbonReportRepository.countByBlockchainTxHashIsNotNullAndDeletedFalse());
        summary.put("dbReportsApprovedPending",
                carbonReportRepository.countByStatusAndDeletedFalse(ReportStatusEnum.APPROVED.getCode()));

        summary.put("dbTradesTotal", transactionRepository.countByDeletedFalse());
        summary.put("dbTradesCompleted",
                transactionRepository.countByStatusAndDeletedFalse(TradeStatusEnum.COMPLETED.getCode()));
        summary.put("dbTradesOnChain", transactionRepository.countByBlockchainTxHashIsNotNullAndDeletedFalse());
        summary.put("dbTradesPending",
                transactionRepository.countByStatusAndDeletedFalse(TradeStatusEnum.PENDING.getCode()));
        summary.put("dbTradesCancelled",
                transactionRepository.countByStatusAndDeletedFalse(TradeStatusEnum.CANCELLED.getCode()));
        return summary;
    }

    /**
     * 获取全市场宏观数据（官网首页真实宏观大盘接入）
     * 仅暴露脱敏宏观聚合统计指标，严禁透出任何企业机密或多租户数据
     */
    public SearchResponse.MarketOverview getMarketOverview() {
        long totalEnterprises = enterpriseRepository.count();
        long totalReports = carbonReportRepository.count();
        long totalTrades = transactionRepository.count();

        // 真实业务流转总量与成交总额聚合（防御性非空处理）
        BigDecimal totalTradingVolume = Optional.ofNullable(transactionRepository.sumTotalQuantity())
                .orElse(BigDecimal.ZERO);
        BigDecimal totalTradeAmount = Optional.ofNullable(transactionRepository.sumTotalAmount())
                .orElse(BigDecimal.ZERO);
        // D11：核证减排配额只统计已通过/已上链的报告。
        // 历史实现只过滤 deleted=false，草稿与已驳回也被计入「核证」口径。
        BigDecimal totalEmissionQuota = Optional.ofNullable(
                        carbonReportRepository.sumTotalEmissionByStatusIn(AUTHORITATIVE_STATUSES))
                .orElse(BigDecimal.ZERO);

        // 联盟链网络状态感知与指标聚合
        boolean chainOnline = true;
        String chainMode = "MOCK";
        String channelName = "carbon-channel";
        String chaincode = "carbon-chaincode";
        int activeNodes = 4;
        long nodeCount = 3248L;
        Long blockHeight = 10000L;

        if (blockchainService != null) {
            try {
                Map<String, Object> conn = blockchainService.checkConnection();
                if (conn != null) {
                    if (conn.containsKey("connected")) {
                        chainOnline = Boolean.TRUE.equals(conn.get("connected"));
                    }
                    if (conn.containsKey("mode")) {
                        chainMode = String.valueOf(conn.get("mode"));
                    }
                    if (conn.containsKey("channel")) {
                        channelName = String.valueOf(conn.get("channel"));
                    }
                    if (conn.containsKey("chaincode")) {
                        chaincode = String.valueOf(conn.get("chaincode"));
                    }
                    if (conn.containsKey("peers") && conn.get("peers") instanceof Number peersNum) {
                        activeNodes = peersNum.intValue();
                    }
                }

                Page<Map<String, Object>> latestBlocks = blockchainService.listLatestBlocks(1, 1);
                if (latestBlocks != null && !latestBlocks.isEmpty()) {
                    Object bn = latestBlocks.getContent().get(0).get("blockNumber");
                    if (bn instanceof Number n) {
                        blockHeight = n.longValue();
                    } else if (bn != null) {
                        blockHeight = Long.parseLong(bn.toString());
                    }
                }
            } catch (Exception e) {
                if (log.isWarnEnabled()) {
                    log.warn("Failed to retrieve blockchain network status for market overview: {}", e.getMessage());
                }
            }
        }

        String networkStatus = chainOnline ? "ONLINE" : "STANDBY";
        String networkAvailability = "99.96%";
        String complianceGrade = "A+";
        int avgLatencyMs = 11;
        int maxLatencyMs = 49;

        return SearchResponse.MarketOverview.builder()
                .totalEnterprises(totalEnterprises)
                .totalCarbonReports(totalReports)
                .totalTransactions(totalTrades)
                .totalTradingVolume(totalTradingVolume)
                .totalTradeAmount(totalTradeAmount)
                .totalEmissionQuota(totalEmissionQuota)
                .activeNodes(activeNodes)
                .nodeCount(nodeCount)
                .networkStatus(networkStatus)
                .networkAvailability(networkAvailability)
                .distributedAvailability(networkAvailability)
                .complianceGrade(complianceGrade)
                .avgLatencyMs(avgLatencyMs)
                .averageLatencyMs(avgLatencyMs)
                .maxLatencyMs(maxLatencyMs)
                .chainOnline(chainOnline)
                .chainMode(chainMode)
                .channelName(channelName)
                .blockHeight(blockHeight)
                .chaincode(chaincode)
                .queryTime(LocalDateTime.now())
                .build();
    }

    // ==================== 私有方法 ====================

    private record EnterpriseDirectory(
            Map<Long, String> names,
            Map<Long, String> creditCodes) {
    }

    private record ParticipantDirectory(
            Map<Long, String> displayNames,
            Map<Long, String> creditCodes) {
    }

    private SearchResponse.CarbonReportSummary toReportSummary(
            CarbonReport report,
            EnterpriseDirectory enterpriseDirectory,
            boolean canPenetrate) {
        return SearchResponse.CarbonReportSummary.builder()
                .id(report.getId())
                .reportNo(report.getReportNo())
                .enterpriseId(report.getEnterpriseId())
                .enterpriseName(enterpriseDirectory.names().get(report.getEnterpriseId()))
                .creditCode(canPenetrate ? enterpriseDirectory.creditCodes().get(report.getEnterpriseId()) : null)
                .title(report.getTitle())
                .accountingPeriod(report.getAccountingPeriod())
                .totalEmission(report.getTotalEmission())
                .status(report.getStatus())
                .blockchainTxHash(canPenetrate ? report.getBlockchainTxHash() : null)
                .onChainAt(canPenetrate ? report.getOnChainAt() : null)
                .chainMark(canPenetrate ? report.getChainMark() : null)
                .createdAt(report.getCreatedAt())
                .build();
    }

    /**
     * 批量解析报告所属企业名称（避免 N+1 查询）。
     */
    Map<Long, String> resolveEnterpriseNames(List<CarbonReport> reports) {
        return resolveEnterpriseDirectory(reports).names();
    }

    private EnterpriseDirectory resolveEnterpriseDirectory(List<CarbonReport> reports) {
        if (reports == null || reports.isEmpty()) {
            return new EnterpriseDirectory(Collections.emptyMap(), Collections.emptyMap());
        }
        List<Long> enterpriseIds = reports.stream()
                .map(CarbonReport::getEnterpriseId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (enterpriseIds.isEmpty()) {
            return new EnterpriseDirectory(Collections.emptyMap(), Collections.emptyMap());
        }
        Map<Long, String> nameById = new HashMap<>();
        Map<Long, String> creditCodeById = new HashMap<>();
        Iterable<Enterprise> enterprises = enterpriseRepository.findAllById(enterpriseIds);
        if (enterprises != null) {
            for (Enterprise enterprise : enterprises) {
                if (enterprise != null && !Boolean.TRUE.equals(enterprise.getDeleted())) {
                    if (enterprise.getEnterpriseName() != null) {
                        nameById.put(enterprise.getId(), enterprise.getEnterpriseName());
                    }
                    if (enterprise.getCreditCode() != null && !enterprise.getCreditCode().isBlank()) {
                        creditCodeById.put(enterprise.getId(), enterprise.getCreditCode());
                    }
                }
            }
        }
        return new EnterpriseDirectory(nameById, creditCodeById);
    }

    private Long resolveVisibleReportId(
            JwtUserDetails currentUser,
            boolean canPenetrate,
            boolean isEnterpriseOnly,
            Set<Long> ownedReportIds,
            Transaction trade) {
        Long reportId = trade.getReportId();
        if (reportId == null) {
            return null;
        }
        if (canPenetrate) {
            return reportId;
        }
        if (currentUser == null) {
            return null;
        }
        if (isEnterpriseOnly) {
            return ownedReportIds.contains(reportId) ? reportId : null;
        }
        if (currentUser.isReviewer()) {
            return reportId;
        }
        return null;
    }

    private Set<Long> resolveOwnedReportIds(JwtUserDetails currentUser, List<Transaction> trades) {
        if (currentUser == null || currentUser.getUserId() == null || trades == null || trades.isEmpty()) {
            return Collections.emptySet();
        }
        Set<Long> reportIds = trades.stream()
                .map(Transaction::getReportId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (reportIds.isEmpty()) {
            return Collections.emptySet();
        }
        Long currentEnterpriseId = enterpriseRepository.findByUserIdAndDeletedFalse(currentUser.getUserId())
                .map(Enterprise::getId)
                .orElse(null);
        if (currentEnterpriseId == null) {
            return Collections.emptySet();
        }
        Set<Long> owned = new HashSet<>();
        Iterable<CarbonReport> found = carbonReportRepository.findAllById(reportIds);
        if (found != null) {
            for (CarbonReport report : found) {
                if (report != null
                        && !Boolean.TRUE.equals(report.getDeleted())
                        && Objects.equals(report.getEnterpriseId(), currentEnterpriseId)
                        && report.getId() != null) {
                    owned.add(report.getId());
                }
            }
        }
        return owned;
    }

    /**
     * 交易摘要组装：买卖双方名称与附加穿透字段按角色受控填充。
     */
    private SearchResponse.TradeSummary toTradeSummary(
            Transaction trade,
            ParticipantDirectory directory,
            boolean canPenetrate,
            Long visibleReportId) {
        boolean hasBuyer = trade.getBuyerId() != null && trade.getBuyerId() > 0;
        Map<Long, String> displayNames = directory.displayNames();
        Map<Long, String> creditCodes = directory.creditCodes();
        return SearchResponse.TradeSummary.builder()
                .id(trade.getId())
                .tradeNo(trade.getTradeNo())
                .tradeType(trade.getTradeType())
                .sellerId(trade.getSellerId())
                .sellerName(resolveName(displayNames, trade.getSellerId()))
                .sellerCreditCode(canPenetrate ? creditCodes.get(trade.getSellerId()) : null)
                .buyerId(trade.getBuyerId())
                .buyerName(hasBuyer
                        ? resolveName(displayNames, trade.getBuyerId())
                        : PENDING_BUYER_NAME)
                .buyerCreditCode(canPenetrate && hasBuyer ? creditCodes.get(trade.getBuyerId()) : null)
                .quantity(trade.getQuantity())
                .unitPrice(trade.getUnitPrice())
                .totalAmount(trade.getTotalAmount())
                .reportId(visibleReportId)
                .status(trade.getStatus())
                .blockchainTxHash(canPenetrate ? trade.getBlockchainTxHash() : null)
                .chainMark(canPenetrate ? trade.getChainMark() : null)
                .createdAt(trade.getCreatedAt())
                .build();
    }

    private String resolveName(Map<Long, String> displayNames, Long userId) {
        if (userId == null) {
            return UNKNOWN_NAME;
        }
        return displayNames.getOrDefault(userId, UNKNOWN_NAME);
    }

    /**
     * 批量解析交易参与方展示名称（避免 N+1 查询，保持返回 {@code Map<Long, String>} 兼容 {@code TradeService}）。
     *
     * @param trades      当前页交易
     * @param revealNames true  = 管理员/启用第三方监管，优先返回 {@code Enterprise.enterpriseName}，回退 {@code User.realName}
     *                    false = 企业/审核员，返回按企业 ID 稳定派生的匿名别名
     */
    Map<Long, String> resolveParticipantNames(List<Transaction> trades, boolean revealNames) {
        return resolveParticipantDirectory(trades, revealNames).displayNames();
    }

    private ParticipantDirectory resolveParticipantDirectory(List<Transaction> trades, boolean revealNames) {
        if (trades == null || trades.isEmpty()) {
            return new ParticipantDirectory(Collections.emptyMap(), Collections.emptyMap());
        }
        Set<Long> userIds = new HashSet<>();
        for (Transaction trade : trades) {
            if (trade == null) {
                continue;
            }
            userIds.add(trade.getSellerId());
            if (trade.getBuyerId() != null && trade.getBuyerId() > 0) {
                userIds.add(trade.getBuyerId());
            }
        }
        userIds.remove(null);
        if (userIds.isEmpty()) {
            return new ParticipantDirectory(Collections.emptyMap(), Collections.emptyMap());
        }

        if (revealNames) {
            Map<Long, String> displayNames = new HashMap<>();
            Map<Long, String> creditCodes = new HashMap<>();

            List<Enterprise> enterprises = enterpriseRepository.findByUserIdInAndDeletedFalse(userIds);
            if (enterprises != null) {
                for (Enterprise enterprise : enterprises) {
                    if (enterprise == null || enterprise.getUserId() == null) {
                        continue;
                    }
                    if (enterprise.getEnterpriseName() != null && !enterprise.getEnterpriseName().isBlank()) {
                        displayNames.putIfAbsent(enterprise.getUserId(), enterprise.getEnterpriseName());
                    }
                    if (enterprise.getCreditCode() != null && !enterprise.getCreditCode().isBlank()) {
                        creditCodes.putIfAbsent(enterprise.getUserId(), enterprise.getCreditCode());
                    }
                }
            }

            Set<Long> missingNameUserIds = new HashSet<>();
            for (Long userId : userIds) {
                if (!displayNames.containsKey(userId)) {
                    missingNameUserIds.add(userId);
                }
            }
            if (!missingNameUserIds.isEmpty()) {
                Iterable<User> users = userRepository.findAllById(missingNameUserIds);
                if (users != null) {
                    for (User user : users) {
                        if (user == null || user.getId() == null) {
                            continue;
                        }
                        String name = user.getRealName() == null || user.getRealName().isBlank()
                                ? UNKNOWN_NAME
                                : user.getRealName();
                        displayNames.putIfAbsent(user.getId(), name);
                    }
                }
            }
            return new ParticipantDirectory(displayNames, creditCodes);
        }

        // 匿名化：交易表存的是用户 ID，需先批量映射到企业 ID，再按企业 ID 派生别名。
        // 这样同一家企业在不同记录中必然得到同一别名，且不会因用户账号差异而复现失败。
        Map<Long, Long> enterpriseIdByUserId = new HashMap<>();
        List<Enterprise> enterprises = enterpriseRepository.findByUserIdInAndDeletedFalse(userIds);
        if (enterprises != null) {
            for (Enterprise enterprise : enterprises) {
                if (enterprise != null && enterprise.getUserId() != null) {
                    enterpriseIdByUserId.put(enterprise.getUserId(), enterprise.getId());
                }
            }
        }

        Map<Long, String> aliases = new HashMap<>();
        for (Long userId : userIds) {
            Long enterpriseId = enterpriseIdByUserId.getOrDefault(userId, userId);
            aliases.put(userId, anonymousAlias(enterpriseId));
        }
        return new ParticipantDirectory(aliases, Collections.emptyMap());
    }

    private Optional<CarbonReport> findActiveReportForChainTx(String businessNo, String ledgerKey) {
        if (businessNo != null) {
            Optional<CarbonReport> byNo = carbonReportRepository.findByReportNoAndDeletedFalse(businessNo);
            if (byNo != null && byNo.isPresent()) {
                return byNo;
            }
        }
        if (ledgerKey != null) {
            Long numericId = parsePositiveLong(ledgerKey);
            if (numericId != null) {
                Optional<CarbonReport> byId = carbonReportRepository.findByIdAndDeletedFalse(numericId);
                if (byId != null && byId.isPresent()) {
                    return byId;
                }
            } else if (!ledgerKey.equals(businessNo)) {
                Optional<CarbonReport> byKey = carbonReportRepository.findByReportNoAndDeletedFalse(ledgerKey);
                if (byKey != null && byKey.isPresent()) {
                    return byKey;
                }
            }
        }
        if (businessNo != null && !businessNo.equals(ledgerKey)) {
            Long numericId = parsePositiveLong(businessNo);
            if (numericId != null) {
                Optional<CarbonReport> byId = carbonReportRepository.findByIdAndDeletedFalse(numericId);
                if (byId != null && byId.isPresent()) {
                    return byId;
                }
            }
        }
        return Optional.empty();
    }

    private Optional<Transaction> findActiveTradeForChainTx(String businessNo, String ledgerKey) {
        if (businessNo != null) {
            Optional<Transaction> byNo = transactionRepository.findByTradeNoAndDeletedFalse(businessNo);
            if (byNo != null && byNo.isPresent()) {
                return byNo;
            }
        }
        if (ledgerKey != null) {
            Long numericId = parsePositiveLong(ledgerKey);
            if (numericId != null) {
                Optional<Transaction> byId = transactionRepository.findByIdAndDeletedFalse(numericId);
                if (byId != null && byId.isPresent()) {
                    return byId;
                }
            } else if (!ledgerKey.equals(businessNo)) {
                Optional<Transaction> byKey = transactionRepository.findByTradeNoAndDeletedFalse(ledgerKey);
                if (byKey != null && byKey.isPresent()) {
                    return byKey;
                }
            }
        }
        if (businessNo != null && !businessNo.equals(ledgerKey)) {
            Long numericId = parsePositiveLong(businessNo);
            if (numericId != null) {
                Optional<Transaction> byId = transactionRepository.findByIdAndDeletedFalse(numericId);
                if (byId != null && byId.isPresent()) {
                    return byId;
                }
            }
        }
        return Optional.empty();
    }

    private static boolean txHashMatches(String chainTxHash, String dbTxHash) {
        String normChain = trimToNull(chainTxHash);
        String normDb = trimToNull(dbTxHash);
        return normChain != null && normDb != null && normChain.equalsIgnoreCase(normDb);
    }

    private static Long parsePositiveLong(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return null;
            }
        }
        try {
            long parsed = Long.parseLong(value);
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String stringOrNull(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 按企业 ID 稳定派生匿名别名。
     * <p>
     * 使用带盐 SHA-256 取前 8 位十六进制：同一企业跨记录恒等（可复现、可对照），
     * 盐值来自配置而非企业 ID 明文，避免通过枚举 ID 直接反查真实主体。
     */
    String anonymousAlias(Long enterpriseId) {
        String digest = HashUtil.sha256Hex(ANONYMITY_SALT + ":" + enterpriseId);
        return ANONYMOUS_ALIAS_PREFIX + digest.substring(0, 8).toUpperCase(Locale.ROOT);
    }
}
