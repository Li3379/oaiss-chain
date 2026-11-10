/** Market forecast data point (derived from parallel lists) */
export interface MarketForecastDataPoint {
  date: string
  price: number
  lowerBound: number
  upperBound: number
  /** 成交量预测（仅供需端点有值，价格类端点为 undefined） */
  volume?: number
}

/** Market forecast response from backend (parallel lists format) */
export interface MarketForecastResponse {
  forecastDates: string[]
  forecastPrices: number[]
  lowerBound: number[]
  upperBound: number[]
  trend: string
  modelVersion: string
  /** 成交量预测序列：仅供需端点填充 */
  forecastVolumes?: number[]
  /** 成交量单位，如 tCO2e */
  forecastVolumeUnit?: string | null
  /** 近 N 天新注册用户数：DB 统计事实，非模型输出；null = 暂不可用 */
  newUserCount?: number | null
  /** 统计窗口天数（当前 30）；缺少窗口的裸数字会被误读成全站总数 */
  newUserWindowDays?: number | null
  /** 统计时刻 */
  newUserCountedAt?: string | null
}

/** Enterprise inference response from backend */
export interface EnterpriseInferenceResponse {
  enterpriseId: number
  complianceStatus: string
  /**
   * 后端唯一权威结论：compliant / anomalous / at_risk / non_compliant / unknown。
   * `complianceStatus` 与 `isAnomaly` 是模型原始事实（可追溯），二者冲突时以本字段为准。
   * 旧版本后端可能不返回——此时由界面回落到 `complianceStatus`。
   */
  verdict?: string
  confidence: number
  anomalyScore: number
  isAnomaly: boolean
  riskFactors: string[]
  modelVersion: string
}
