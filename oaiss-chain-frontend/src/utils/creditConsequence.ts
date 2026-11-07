/**
 * 信誉分 → 准入后果（纯函数，无 Vue / axios / i18n 依赖）。
 *
 * ## 为什么需要这个文件
 *
 * 信誉分页面此前只展示一个数字与等级徽标，用户看完不知道该做什么（D-16-03）。
 * 要把「分数」和「后果」连起来，就必须知道分数落在哪个区间——而这个判定在前端
 * 已经是**第二处实现**（第一处是 Java 的 `CreditScoreService#checkThresholds`）。
 * 两处各自散写数字，改一处忘另一处，用户就会看到「页面说可交易、点了被 4012 拒绝」。
 *
 * 因此阈值只在**本文件**出现，页面只能调用 `creditConsequence()`。
 *
 * ## 与后端保持一致
 *
 * 阈值与 `oaiss-chain-backend` 的
 * `service/CreditScoreService.java`（`checkThresholds`，约第 555-575 行）逐字对齐：
 *   - `score < 20` → 冻结账户 **且** 限制交易（最严格，先判断）
 *   - `score < 40` → 限制交易（不冻结）
 *   - 其余        → 解除全部限制
 * **改动任一侧必须同步另一侧**。这是「接受的重复」：代价小于为一次判定新增端点，
 * 且企业端拿不到自己的 `enterpriseId`，无法直接调 `checkTradePermission`。
 *
 * ## 未知分数不猜
 *
 * 分数缺失（响应未到 / 字段为 null / NaN）时返回 `band: 'unknown'`、
 * `tradeAllowed: false`。绝不把「不知道」当成「可以交易」——那样用户点了才被拒。
 */

/** 准入区间：冻结 / 限制交易 / 正常 / 未知 */
export type CreditBand = 'frozen' | 'restricted' | 'normal' | 'unknown'

/** 低于此分冻结账户（与 `CreditScoreService` 对齐） */
export const CREDIT_FROZEN_BELOW = 20
/** 低于此分限制交易（与 `CreditScoreService` 对齐） */
export const CREDIT_RESTRICTED_BELOW = 40

export interface CreditConsequence {
  /** 当前所处区间 */
  band: CreditBand
  /** 触发当前区间的阈值（normal / unknown 为 null） */
  threshold: number | null
  /** 是否允许挂单与成交（与后端 4012 的判定同口径） */
  tradeAllowed: boolean
}

/**
 * 按信誉分判定准入区间与后果。
 *
 * @param score 后端 `GET /credit/my-score` 的 `score` 字段；缺失时传 null
 */
export function creditConsequence(score: number | null | undefined): CreditConsequence {
  // null / undefined 必须先拦掉：`Number(null) === 0` 会把「没有分数」误判成 0 分冻结，
  // 而 0 分本身是合法的极端值，两者不能混同。
  if (score === null || score === undefined) {
    return { band: 'unknown', threshold: null, tradeAllowed: false }
  }
  const value = typeof score === 'number' ? score : Number(score)
  if (!Number.isFinite(value)) {
    return { band: 'unknown', threshold: null, tradeAllowed: false }
  }

  // 冻结优先判断：< 20 同时命中「限制交易」，但后果更重，必须单独呈现
  if (value < CREDIT_FROZEN_BELOW) {
    return { band: 'frozen', threshold: CREDIT_FROZEN_BELOW, tradeAllowed: false }
  }
  if (value < CREDIT_RESTRICTED_BELOW) {
    return { band: 'restricted', threshold: CREDIT_RESTRICTED_BELOW, tradeAllowed: false }
  }
  return { band: 'normal', threshold: null, tradeAllowed: true }
}
