/**
 * 挂单建议区间派生（纯函数，无 Vue / axios / i18n 依赖）。
 *
 * 数据源是 ML 的 `MarketForecastResponse`：`lowerBound` / `forecastPrices` / `upperBound`
 * 三条平行序列就是 80% 置信带的上下轨与中值。本模块**只做取值与绝对限价收敛**，
 * 不重算任何区间统计（均值 / 标准差），也不对脏数据兜底成固定参考价——
 * 后者正是 12-02 要清除的假数据做法（见 CONTEXT D-07 的同一口径）。
 *
 * 判定顺序写死在这里，页面不得自行复制一份，避免各处漂移。
 */
import type { MarketForecastResponse } from '../types/ai'

export interface OrderSuggestion {
  low: number
  mid: number
  high: number
  /** 是否因平台绝对限价 [ORDER_PRICE_MIN, ORDER_PRICE_MAX] 发生过收敛 */
  clamped: boolean
  /** 仅当响应确为模型产出时才返回建议；降级响应一律 null，故此字段恒为 'model' */
  source: 'model'
}

/** 平台绝对限价下界（碳币/吨），与服务端 PriceLimitProperties.min 对齐 */
export const ORDER_PRICE_MIN = 1
/** 平台绝对限价上界（碳币/吨），与服务端 PriceLimitProperties.max 对齐 */
export const ORDER_PRICE_MAX = 500

/** 降级 / 占位模型版本：这些响应不能当成真实预测 */
const DEGRADED_MODEL_VERSIONS = new Set(['fallback', 'n/a', 'unknown', ''])

function toFinite(value: unknown): number | null {
  const n = Number(value)
  return Number.isFinite(n) ? n : null
}

/**
 * 从预测响应派生建议挂单价区间（取 `index` 处的预测日，默认最近预测日）。
 *
 * 返回 null 的任一条件即代表「不可用」，调用方必须据此禁用入口，
 * 而不是回退到任何字面量参考价。
 */
export function deriveOrderSuggestion(
  response: MarketForecastResponse | null | undefined,
  index = 0,
): OrderSuggestion | null {
  if (!response) return null

  const { forecastDates, forecastPrices, lowerBound, upperBound } = response
  if (
    !Array.isArray(forecastDates) ||
    !Array.isArray(forecastPrices) ||
    !Array.isArray(lowerBound) ||
    !Array.isArray(upperBound)
  ) {
    return null
  }
  if (forecastDates.length === 0 || forecastPrices.length === 0) return null

  // 降级标记：insufficient-data 是 HTTP 200 的空壳（RESEARCH Pitfall 5）
  if (String(response.trend ?? '').trim().toLowerCase() === 'insufficient-data') return null

  const version = String(response.modelVersion ?? '').trim().toLowerCase()
  if (DEGRADED_MODEL_VERSIONS.has(version)) return null

  const lowRaw = toFinite(lowerBound[index])
  const midRaw = toFinite(forecastPrices[index])
  const highRaw = toFinite(upperBound[index])
  if (lowRaw === null || midRaw === null || highRaw === null) return null
  // 0 或负数中值不能预填进表单，也不能当成「极低价建议」
  if (midRaw <= 0) return null
  // 区间倒挂（上轨低于下轨，或上下轨相对中值倒挂）→ 数据不可信
  if (highRaw < lowRaw || lowRaw > midRaw || highRaw < midRaw) return null

  let clamped = false
  const clamp = (value: number): number => {
    if (value < ORDER_PRICE_MIN) {
      clamped = true
      return ORDER_PRICE_MIN
    }
    if (value > ORDER_PRICE_MAX) {
      clamped = true
      return ORDER_PRICE_MAX
    }
    return value
  }

  return {
    low: Number(clamp(lowRaw).toFixed(2)),
    mid: Number(clamp(midRaw).toFixed(2)),
    high: Number(clamp(highRaw).toFixed(2)),
    clamped,
    source: 'model',
  }
}
