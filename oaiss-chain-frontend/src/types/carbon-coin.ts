import type { PagedItems, PageRequest } from './api'

export interface CarbonCoinAccountResponse {
  id: number
  userId: number
  balance: number
  frozenBalance?: number
  /** 累计充值——充值端点已下线，该值不再增长（历史遗留） */
  totalRecharged: number
  /** 累计发放——减排成果发放的核心指标，回收不减少 */
  totalIssued?: number
  totalSpent: number
  status: number
}

export interface CarbonCoinRechargeRequest {
  amount: number
  paymentMethod?: number
  remark?: string
}

export interface CarbonCoinTransaction {
  id: number
  txNo: string
  userId: number
  txType: number
  amount: number
  /** 变动前余额（后端 entity 已落库，此前前端只渲染了 after） */
  balanceBefore: number
  balanceAfter: number
  relatedQuota: number | null
  relatedTradeId: number | null
  /** 关联碳报告ID（发放 ISSUE / 回收 CLAWBACK 时填写）——用于「关联单据」列 */
  relatedReportId: number | null
  remark: string
  createdAt: string
  updatedAt: string
}

export type CarbonCoinTransactionPage = PagedItems<CarbonCoinTransaction>

/**
 * 碳币流水查询条件。
 *
 * <p>`txType` 是后端 {@code GET /carbon-coin/transactions} 早已支持、前端从未透传的
 * 筛选参数（Controller/Service 双分支都在）。分页沿用 `PageRequest` 的既有命名：
 * 请求拦截器（api/request.ts）已把 `pageNum/pageSize` 归一为 `page/size`。
 */
export interface CarbonCoinTransactionQuery extends PageRequest {
  /** 交易类型：1 充值 / 2 购买 / 3 出售 / 4 历史转账 / 5 发放 / 6 回收 / 7 兑换 */
  txType?: number
}
