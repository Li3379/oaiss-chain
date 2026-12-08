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
  /**
   * 推断输入的数据完整度：`complete` / `partial`。
   *
   * `partial` 表示信誉分 / 排放评级 / 距上次报告三个关键特征里**多数**取默认值——
   * 这种结论是由常量推出来的，与真实数据算出的结论不得同形展示（后端此时已把
   * `verdict` 收口为 `unknown`）。旧后端不返回该字段，视为 `complete`。
   */
  dataCompleteness?: string
  /** 本次推断中取默认值的关键特征名（如 `credit_score`），空数组表示全部真实取值 */
  defaultedFeatures?: string[]
  confidence: number
  anomalyScore: number
  isAnomaly: boolean
  riskFactors: string[]
  modelVersion: string
  /**
   * 本次推断自动生成的监管线索主键（G-12-2 / REQ-R3-06）。
   *
   * 仅 ADMIN 触发且命中风险时由后端回填；THIRD_PARTY 只读调用、未命中风险、
   * 降级推断三类情况恒为 null。当前界面不消费该字段（线索在监管线索列表查看）。
   */
  findingId?: number | null
  /**
   * 本次推断的产出时刻（服务端时钟，形如 `2026-12-01T10:00:00`）。
   *
   * THIRD_PARTY 不能写线索（写权限仅 ADMIN），它的闭环出口是把推断结果
   * 作为「向管理员提请处置」的凭证——凭证必须能回答「这是几时的推断」。
   * 缺失（旧后端）时界面不编造时刻，该行不渲染。
   */
  inferredAt?: string | null
}
