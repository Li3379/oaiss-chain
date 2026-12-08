import type { PageRequest } from './api'

/** 搜索-碳报告摘要 */
export interface CarbonReportSummary {
  id: number
  reportNo: string
  enterpriseId: number
  /** 企业名称：与 enterpriseId 成对返回，供检索结果把「名称」与「ID」并排显示 */
  enterpriseName?: string
  /** 统一社会信用代码（仅管理员与启用第三方监管可见，其余角色为 null） */
  creditCode?: string | null
  title: string
  accountingPeriod: string
  totalEmission: number
  status: number
  /** 区块链交易哈希（仅管理员与启用第三方监管可见，其余角色为 null） */
  blockchainTxHash?: string | null
  /** 上链时间（仅管理员与启用第三方监管可见，其余角色为 null） */
  onChainAt?: string | null
  /** 链上存证标记（如 HISTORICAL_MOCK；仅管理员与启用第三方监管可见，其余角色为 null） */
  chainMark?: string | null
  createdAt: string
}

/** 搜索-交易摘要 */
export interface TradeSummary {
  id: number
  tradeNo: string
  tradeType: number
  sellerId: number
  /** 卖方名称：企业/审核员看到脱敏别名，管理员/第三方监管看到真实名称 */
  sellerName?: string
  /** 卖方统一社会信用代码（仅管理员与启用第三方监管可见，其余角色为 null） */
  sellerCreditCode?: string | null
  buyerId: number
  /** 买方名称：脱敏别名、真实名称或「待定」 */
  buyerName?: string
  /** 买方统一社会信用代码（仅管理员与启用第三方监管可见，其余角色为 null） */
  buyerCreditCode?: string | null
  quantity: number
  unitPrice: number
  totalAmount: number
  /** 关联碳报告 ID（企业视角仅保留本企业报告 ID，对手方报告 ID 裁剪为 null） */
  reportId?: number | null
  status: number
  /** 区块链交易哈希（仅管理员与启用第三方监管可见，其余角色为 null） */
  blockchainTxHash?: string | null
  /** 链上存证标记（仅管理员与启用第三方监管可见，其余角色为 null） */
  chainMark?: string | null
  createdAt: string
}

/** `GET /search/reports` 检索参数 */
export interface SearchReportsQuery extends PageRequest {
  keyword?: string
  enterpriseId?: number
  status?: number | string
}

/** `GET /search/trades` 检索参数 */
export interface SearchTradesQuery extends PageRequest {
  keyword?: string
  sellerId?: number
  buyerId?: number
  tradeType?: number
  status?: number | string
}

/** 搜索-市场大盘宏观总览指标 */
export interface MarketOverview {
  /** 已入驻企业数 */
  totalEnterprises: number
  /** 核证/备案碳报告数 */
  totalCarbonReports: number
  /** 链上/撮合交易总数 */
  totalTransactions: number
  /** 碳交易流转总量（吨 CO2 当量） */
  totalTradingVolume?: number
  /** 碳交易累计成交额（元） */
  totalTradeAmount?: number
  /** 累计核证配额/减排总量（吨 CO2 当量） */
  totalEmissionQuota?: number
  /** 活跃区块链节点数 */
  activeNodes?: number
  /** 全网节点数量（兼容大盘展示） */
  nodeCount?: number
  /** 网络运行状态（ONLINE / NORMAL） */
  networkStatus?: string
  /** 分布式高可用率（如 "99.96%" / "99.98%"） */
  networkAvailability?: string
  /** 分布式可用率别名 */
  distributedAvailability?: string
  /** 集中式合规评级（如 "A+"） */
  complianceGrade?: string
  /** 平均延迟（毫秒） */
  avgLatencyMs?: number
  /** 平均延迟别名（毫秒） */
  averageLatencyMs?: number
  /** 最大延时/P99延迟（毫秒） */
  maxLatencyMs?: number
  /** 联盟链连通状态 */
  chainOnline?: boolean
  /** 联盟链运行模式（FABRIC / MOCK） */
  chainMode?: string
  /** 联盟链通道名称 */
  channelName?: string
  /** 最新区块高度 */
  blockHeight?: number
  /** 存证智能合约名称 */
  chaincode?: string
  /** 采样时间戳 (ISO 8601 格式字符串) */
  queryTime?: string
}
