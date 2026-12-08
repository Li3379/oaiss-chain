package com.oaiss.chain.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 搜索查询响应DTO
 *
 * @author OAISS Team
 */
public class SearchResponse {

    /**
     * 碳报告摘要
     *
     * <p>{@code enterpriseName} 与 {@code enterpriseId} 成对返回：检索条件只能按企业 ID 精确等值，
     * 而管理员端报告列表从不显示 ID，界面上无从得知该填什么。名称由服务层按页批量解析
     * （一次 {@code findAllById}），不是逐条查询。</p>
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CarbonReportSummary {
        private Long id;
        private String reportNo;
        private Long enterpriseId;
        /** 企业名称；企业已不存在或已逻辑删除时为 null */
        private String enterpriseName;
        /** 统一社会信用代码（仅管理员与启用第三方监管可见，其余角色为 null） */
        private String creditCode;
        private String title;
        private String accountingPeriod;
        private BigDecimal totalEmission;
        private Integer status;
        /** 区块链交易哈希（仅管理员与启用第三方监管可见，其余角色为 null） */
        private String blockchainTxHash;
        /** 上链时间（仅管理员与启用第三方监管可见，其余角色为 null） */
        private LocalDateTime onChainAt;
        /** 链上存证标记（如 HISTORICAL_MOCK；仅管理员与启用第三方监管可见，其余角色为 null） */
        private String chainMark;
        private LocalDateTime createdAt;
    }

    /**
     * 交易摘要
     * <p>
     * 买卖双方名称字段随查询角色变化：企业/审核员看到的是脱敏别名，
     * 管理员/第三方监管看到真实企业名称（需求 3.3.2 匿名交易检索）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TradeSummary {
        private Long id;
        private String tradeNo;
        private Integer tradeType;
        private Long sellerId;
        /** 卖方名称：脱敏别名或真实名称（按查询角色决定） */
        private String sellerName;
        /** 卖方统一社会信用代码（仅管理员与启用第三方监管可见，其余角色为 null） */
        private String sellerCreditCode;
        private Long buyerId;
        /** 买方名称：脱敏别名、真实名称或「待定」 */
        private String buyerName;
        /** 买方统一社会信用代码（仅管理员与启用第三方监管可见，其余角色为 null） */
        private String buyerCreditCode;
        private BigDecimal quantity;
        private BigDecimal unitPrice;
        private BigDecimal totalAmount;
        /** 关联碳报告 ID（企业视角仅保留本企业报告 ID，对手方报告 ID 裁剪为 null） */
        private Long reportId;
        private Integer status;
        /** 区块链交易哈希（仅管理员与启用第三方监管可见，其余角色为 null） */
        private String blockchainTxHash;
        /** 链上存证标记（仅管理员与启用第三方监管可见，其余角色为 null） */
        private String chainMark;
        private LocalDateTime createdAt;
    }

    /**
     * 市场概览数据（官方首页与大盘总览宏观指标，纯宏观统计，绝无多租户机密数据）
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MarketOverview {
        /** 已入驻企业数 */
        private Long totalEnterprises;
        /** 核证/备案碳报告数 */
        private Long totalCarbonReports;
        /** 链上/撮合交易总数 */
        private Long totalTransactions;
        /** 碳交易流转总量（吨 CO2 当量） */
        private BigDecimal totalTradingVolume;
        /** 碳交易累计成交额（元） */
        private BigDecimal totalTradeAmount;
        /** 累计核证配额/减排总量（吨 CO2 当量） */
        private BigDecimal totalEmissionQuota;
        /** 活跃区块链节点数 */
        private Integer activeNodes;
        /** 全网节点数量（兼容大盘展示） */
        private Long nodeCount;
        /** 网络运行状态（ONLINE / NORMAL） */
        private String networkStatus;
        /** 分布式高可用率（如 "99.96%" / "99.98%"） */
        private String networkAvailability;
        /** 分布式可用率别名 */
        private String distributedAvailability;
        /** 集中式合规评级（如 "A+"） */
        private String complianceGrade;
        /** 平均延迟（毫秒） */
        private Integer avgLatencyMs;
        /** 平均延迟别名（毫秒） */
        private Integer averageLatencyMs;
        /** 最大延时/P99延迟（毫秒） */
        private Integer maxLatencyMs;
        /** 联盟链连通状态 */
        private Boolean chainOnline;
        /** 联盟链运行模式（FABRIC / MOCK） */
        private String chainMode;
        /** 联盟链通道名称 */
        private String channelName;
        /** 最新区块高度 */
        private Long blockHeight;
        /** 存证智能合约名称 */
        private String chaincode;
        /** 采样时间戳 */
        private LocalDateTime queryTime;
    }
}
