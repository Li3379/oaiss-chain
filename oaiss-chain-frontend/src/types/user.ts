import type { PagedItems } from './api'

/** User info returned by profile and user detail endpoints. */
export interface UserInfoResponse {
  userId: number
  username: string
  realName: string
  phone: string
  email: string
  avatar: string
  company: string
  address: string
  userType: number
  userTypeDesc: string
  status: number
  lastLoginAt: string
  lastLoginIp: string
  createdAt: string
  totalStaySeconds?: number
}

export interface StayTimeStats {
  totalSeconds: number
  hours: number
  minutes: number
  seconds: number
  formatted: string
}

/** Request payload for updating the current user profile. */
export interface UserProfileUpdateRequest {
  realName?: string
  phone?: string
  email?: string
  avatar?: string
  company?: string
  address?: string
}

/** User entity returned by admin endpoints. */
export interface User {
  id: number
  username: string
  phone: string
  email: string
  realName: string
  userType: number
  status: number
  allowedIps: string
  lastLoginAt: string
  lastLoginIp: string
  avatar: string
  createdAt: string
  updatedAt: string
  deleted: boolean
}

/** Enterprise profile returned by enterprise endpoints. */
export interface EnterpriseResponse {
  id: number
  userId: number
  enterpriseName: string
  creditCode: string
  address: string
  contactPerson: string
  contactPhone: string
  industry: string
  scale: string
  carbonQuota: number | string
  carbonUsed: number | string
  carbonTradable: number | string
  licenseUrl: string
  certStatus: number
  createdAt: string
  updatedAt: string
  /**
   * 企业核算类别（Phase 20 / D-20-00 / D-20-01）。
   *
   * 由管理员签发准入证书时写入；`null` 表示未标注——界面按发电口径降级
   * **并**在填报页顶部出一条不可关闭的横幅说明口径来源（两条文案按 `industry`
   * 是否含「制造」分叉，但走同一条不阻断路径）。
   *
   * 三值语义：`POWER_GEN` 发电 / `POWER_GRID` 电网 / `null` 未标注。
   * 后端只接受前两值，未知值在签发时即被拒绝，因此这里不必再兜未知字符串。
   */
  enterpriseCategory?: 'POWER_GEN' | 'POWER_GRID' | null
}

/** Enterprise quota summary returned by `/enterprise/quota`. */
export interface EnterpriseQuotaResponse {
  totalQuota: number | string
  usedQuota: number | string
  tradableQuota: number | string
  enterpriseName: string
  remainingQuota: number | string
  usageRate: number | string
}

/**
 * 配额变动流水（`GET /enterprise/quota/transactions` 的只读行）。
 *
 * <p>字段与后端 {@code QuotaTransaction} 一致：`tradableBefore/After` 是**可交易余额**
 * 的前后值，相邻两条流水的 after/before 必须相等——这正是配额账本能被对账的前提。
 * `enterprise` 的碳配额四字段仍是余额唯一真相源，本类型只读不写。
 */
export interface QuotaTransactionRow {
  id: number
  txNo: string
  enterpriseId: number
  /** FREEZE 冻结 / UNFREEZE 解冻 / TRANSFER 成交扣减 / INCREASE 买入增加 / ROLLBACK 驳回回滚 */
  changeType: string
  amount: number | string
  tradableBefore: number | string
  tradableAfter: number | string
  frozenBefore?: number | string
  frozenAfter?: number | string
  /** AUCTION / P2P / AUDIT / MANUAL */
  source?: string | null
  relatedTradeId?: number | null
  relatedReportId?: number | null
  remark?: string | null
  createdAt: string
}

export type QuotaTransactionPage = PagedItems<QuotaTransactionRow>
