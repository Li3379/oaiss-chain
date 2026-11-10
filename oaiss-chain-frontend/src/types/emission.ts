/** 排放评级请求 */
export interface EmissionRatingRequest {
  enterpriseId: number
  year: string
  totalEmission: number
  revenue?: number
  ratedBy?: number
}

/** 排放评级实体 */
export interface EmissionRating {
  id: number
  enterpriseId: number
  ratingYear: string
  totalEmission: number
  emissionIntensity: number
  ratingLevel: string
  ratingScore: number
  percentileRank: number
  reductionRatio: number
  ratedBy: number
  remark: string
  createdAt: string
  updatedAt: string
  deleted: boolean
}

/** 碳排放预测请求 */
export interface CarbonPredictionRequest {
  /**
   * 目标企业 ID，可选。
   * 可选：ENTERPRISE 由后端按 JWT 关联企业覆盖（请求体值被忽略）；仅 ADMIN 生效，
   * ADMIN 省略时后端返回 1001。页面 UI 仍要求填写，此处的可选性只对齐后端契约。
   */
  enterpriseId?: number
  predictMonths?: number
}

/** 预测数据点 */
export interface PredictionPoint {
  period: string
  predictedEmission: number
}

/** 碳排放预测响应 */
export interface CarbonPredictionResponse {
  enterpriseId: number
  confidence: number
  message: string
  predictions: PredictionPoint[]
  /** ML 模型版本；历史不足时为 'N/A'，ML 降级时为 'fallback' */
  modelVersion?: string
  generatedAt: string
}

/** 年度缺口规划请求（不含 enterpriseId：企业身份由后端从 JWT 解析） */
export interface EmissionGapPlanRequest {
  predictMonths?: number
}

/**
 * 年度缺口规划响应。
 *
 * - `predictedEmission` 由 ML 日度序列按目标年区间求和后年化（窗口和 × 365 / coverageDays）；
 * - `coverageDays < windowDays` 时 `annualized = true`（部分覆盖，不得当成数据不足）；
 * - 目标年无配额时后端回退到最近已结算年，`baselineIsTarget = false`；
 * - `source = 'insufficient_data'` 时金额字段一律为 null。
 */
export interface EmissionGapPlanResponse {
  enterpriseId: number
  forecastYear: number
  coverageDays: number
  windowDays: number
  annualized: boolean
  predictedEmission: number | null
  baselineYear: number | null
  baselineIsTarget: boolean
  allocatedQuota: number | null
  gap: number | null
  hasShortfall: boolean
  settledReportCount: number
  skippedUnsettledReports: number
  source: 'model' | 'insufficient_data'
  insufficientDataReason: string | null
  modelVersion: string | null
  confidence: number | null
  generatedAt: string
}
