/**
 * 成交审核相关的前端纯函数。
 *
 * 抽成独立模块而不是留在 SFC 里，原因：
 * 1) 风险理由的解析规则是**数据契约**（后端存 JSON 数组字符串），
 *    值得单独测试且应能脱离组件渲染被断言
 * 2) 历史数据里该字段可能为 null 或非 JSON 脏值，容错分支必须可测
 */

/**
 * 解析后端存储的风险理由。
 *
 * 输入是 `trade_audit.risk_reasons` 的原文（JSON 数组字符串，
 * 如 `["LARGE_AMOUNT(1500>=1000)"]`）。
 *
 * 容错策略：解析失败时**退回原文**而不是丢弃——审核员看不到理由就失去了
 * 判断依据，宁可用脏文本也不能让工单变成无解释的空白。
 */
export function parseRiskReasons(raw: string | null | undefined): string[] {
  if (!raw) return []

  try {
    const parsed: unknown = JSON.parse(raw)
    if (Array.isArray(parsed)) {
      return parsed.map((item) => String(item))
    }
    // JSON 合法但不是数组（历史脏数据）：按原文展示
    return [raw]
  } catch {
    return [raw]
  }
}

/** 审核态：0 无需审核 / 1 待审核 / 2 已通过 / 3 已驳回 */
export const AUDIT_STATUS = {
  NOT_REQUIRED: 0,
  PENDING: 1,
  APPROVED: 2,
  REJECTED: 3,
} as const

/** 驳回理由代码（与后端 TradeAudit.REASON_* 一致） */
export const REJECT_REASONS = [
  'LARGE_AMOUNT',
  'PRICE_DEVIATION',
  'LOW_CREDIT',
  'WASH_TRADING',
  'OTHER',
] as const

export type RejectReason = (typeof REJECT_REASONS)[number]

/** 翻译函数签名（vue-i18n 的 `t`，或测试里的替身） */
export type TranslateFn = (key: string) => string

/**
 * 把一条风险理由渲染成审核员能读的文案。
 *
 * 后端存的是 `CODE(EVIDENCE)` 形态的机器码，例如
 * `LARGE_AMOUNT(1500>=1000)`、`PRICE_DEVIATION(30%>20%)`。
 *
 * 渲染规则：
 * - 码部分（括号前）走**既有** `tradeAudit.reason.*` 词条——与驳回理由下拉
 *   共用同一套译文，不新增任何 i18n 键；
 * - 括号里的证据原样保留：它是「为什么命中」的依据（1500 吨 vs 1000 吨阈值），
 *   翻译掉审核员就失去了判断输入；
 * - 未知码退回原文，宁可显示脏文本也不能渲染成空标签——审核员看不到理由，
 *   就等于工单没有解释。
 */
export function riskReasonLabel(reason: string, t: TranslateFn): string {
  const trimmed = (reason ?? '').trim()
  if (!trimmed) return ''

  const open = trimmed.indexOf('(')
  if (open <= 0) {
    // 无证据括号（或括号打头，不是合法码）：整串当码处理
    return isKnownReason(trimmed) ? t(`tradeAudit.reason.${trimmed}`) : trimmed
  }

  const code = trimmed.slice(0, open).trim()
  if (!isKnownReason(code)) return trimmed
  return `${t(`tradeAudit.reason.${code}`)}${trimmed.slice(open)}`
}

/** 码是否在既有词条集合内（决定走词条还是退回原文） */
function isKnownReason(code: string): code is RejectReason {
  return (REJECT_REASONS as readonly string[]).includes(code)
}
