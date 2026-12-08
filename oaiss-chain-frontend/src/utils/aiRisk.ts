/**
 * AI 风险命中判定（前端镜像）。
 *
 * 存在理由：`isRiskHit` 决定「生成监管线索」入口是否出现。判据必须与后端
 * `RegulatoryFindingService#recordFromInference` 逐条一致，否则会出现
 * 「前端有按钮、点了后端说未命中」或更糟的「前端漏掉真实风险」。
 *
 * **降级排除（T-12-10 / RESEARCH Pitfall 6）**：ML 服务熔断时返回
 * `modelVersion=fallback` 且 `complianceStatus=unknown`。若写成
 * 「status !== 'compliant' 即风险」，熔断会瞬间对所有企业弹按钮。
 * 降级既不是风险、也不是合规——唯一正确的处理是「不命中」。
 */
import type { EnterpriseInferenceResponse } from '../types/ai'

/**
 * 降级模型版本（小写比较）。
 *
 * 导出以便测试断言与后续计划复用；与服务端
 * `RegulatoryFindingService.DEGRADED_MODEL_VERSIONS` 保持同集合。
 *
 * 注意：`utils/aiSource.ts` 也声明了同名集合，**两处刻意保持独立**——
 * 本文件判「风险命中」（决定写操作入口），aiSource 判「来源标注」（展示层），
 * 反向 import 会把业务语义耦合进展示层。修改任一侧时必须同步另一侧。
 */
export const DEGRADED_MODEL_VERSIONS: ReadonlySet<string> = new Set([
  'fallback',
  'unknown',
  'n/a',
  '',
])

/**
 * 推断结果是否命中风险。
 *
 * @param inference 服务端推断结果；null / undefined 视为「无结论」
 */
export function isRiskHit(
  inference: EnterpriseInferenceResponse | null | undefined,
): boolean {
  if (!inference) return false

  // 数据不全时后端已把 verdict 收口为 unknown，也绝不会落线索；
  // 这里同样不命中——否则会出现「前端有按钮、点了后端说未命中」。
  if (isPartialData(inference)) return false

  const version = (inference.modelVersion ?? '').trim().toLowerCase()
  if (DEGRADED_MODEL_VERSIONS.has(version)) return false

  const status = (inference.complianceStatus ?? '').trim().toLowerCase()
  return inference.isAnomaly === true || status === 'at_risk' || status === 'non_compliant'
}

/* ==================== 数据完整度（结果真实性） ==================== */

/**
 * 关键特征多数取默认值（`dataCompleteness=partial`）。
 *
 * **为什么必须影响展示**：信誉分 / 排放评级 / 距上次报告缺失时后端会填默认值
 * （50 / 3.0 / 365 天）。这类结论由常量推出，与真实数据算出的结论**不得同形**——
 * 否则「几乎没有数据的企业」看起来与被认真评估过的企业一样可信。
 *
 * 旧后端不返回该字段 → 视为完整，不改变既有行为。
 */
export function isPartialData(
  inference: EnterpriseInferenceResponse | null | undefined,
): boolean {
  if (!inference) return false
  return (inference.dataCompleteness ?? '').trim().toLowerCase() === 'partial'
}

/**
 * 该推断是否**有可采信的结论**。
 *
 * 降级（熔断）与数据不全都不产生结论：前者没跑模型，后者跑的是常量。
 */
export function hasInferenceConclusion(
  inference: EnterpriseInferenceResponse | null | undefined,
): boolean {
  if (!inference) return false
  if (isPartialData(inference)) return false
  const version = (inference.modelVersion ?? '').trim().toLowerCase()
  return !DEGRADED_MODEL_VERSIONS.has(version)
}

/**
 * 主结论行的 i18n key。
 *
 * 判定顺序：数据不全 → 无法判定（优先于后端 verdict：即使后端漏收口，
 * 界面也不得把常量推出的结论当结论展示）；其后才是后端 verdict 与原始字段回落。
 *
 * @returns 数据不全时恒为 `aiAssistant.verdictUnknown`；否则同 {@link verdictLabelKey}
 *          （缺失返回 null，由调用方回落到 `complianceStatus`）
 */
export function inferenceConclusionKey(
  inference: EnterpriseInferenceResponse | null | undefined,
): string | null {
  if (!inference) return null
  if (isPartialData(inference)) return VERDICT_LABEL_KEYS[VERDICT.UNKNOWN]
  return verdictLabelKey(inference.verdict)
}

/**
 * 取默认值的关键特征名 → 展示用 i18n key（**复用既有词条**，不新增键）。
 *
 * 只给「数据不足」而不说缺哪几项，监管无法判断该去补哪份数据。
 * 未知特征名直接丢弃：宁可少一行，也不显示一个裸英文标识。
 */
const DEFAULTED_FEATURE_LABEL_KEYS: Readonly<Record<string, string>> = {
  credit_score: 'creditManage.colScore',
  emission_rating: 'emissionData.colRating',
  days_since_last_report: 'carbonReportDetail.submittedAt',
}

export function defaultedFeatureLabelKeys(
  features: readonly string[] | null | undefined,
): string[] {
  if (!Array.isArray(features)) return []
  const keys: string[] = []
  for (const name of features) {
    const key = DEFAULTED_FEATURE_LABEL_KEYS[String(name ?? '').trim().toLowerCase()]
    if (key && !keys.includes(key)) keys.push(key)
  }
  return keys
}

/* ==================== 命中理由（riskFactors）中文化 ==================== */

/**
 * ML 服务产出的 riskFactors → 展示用 i18n key。
 *
 * <h2>为什么在展示层映射，而不是把 ML 的文案改成中文</h2>
 *
 * <p>{@code enterprise_service.py} 里的五条字符串（{@code "Low credit score"} 等）
 * 是**语言无关的判据标识**：它们同时被写进监管线索的 {@code evidence}
 * （会被程序解析、也是可解释性的承载物），并由 ML 侧单测断言。把它们改成中文，
 * 会让英文界面也显示中文，并打坏既有 evidence 文本契约。</p>
 *
 * <p>映射放在展示层，与成交审核的 {@code riskReasonLabel} 同一套路：
 * 认识标识就给译文，不认识就退回原文——宁可显示脏文本，也不能渲染成空白，
 * 否则监管看不到「为什么命中」。</p>
 */
const RISK_FACTOR_LABEL_KEYS: Readonly<Record<string, string>> = {
  'low credit score': 'aiAssistant.riskFactorLowCredit',
  'high compliance flag count': 'aiAssistant.riskFactorComplianceFlags',
  'extended reporting gap': 'aiAssistant.riskFactorReportingGap',
  'anomalous emission pattern detected': 'aiAssistant.riskFactorEmissionAnomaly',
  'high average emissions per report': 'aiAssistant.riskFactorHighAverageEmission',
}

/**
 * 取一条命中理由的展示用 i18n key。
 *
 * @returns 已知判据返回对应 key；未知返回 null，由调用方退回原文
 */
export function riskFactorLabelKey(
  factor: string | null | undefined,
): string | null {
  return RISK_FACTOR_LABEL_KEYS[normalizeRiskFactor(factor)] ?? null
}

/**
 * 渲染一条命中理由。
 *
 * <p>未知判据原样返回：它可能是 ML 新增的规则，也可能是更早的历史数据。
 * 显示原文总好过显示空白——监管失去依据就无法判断该不该提请处置。</p>
 *
 * @param factor ML 返回的判据字符串
 * @param t      翻译函数
 */
export function riskFactorLabel(
  factor: string | null | undefined,
  t: (key: string) => string,
): string {
  const raw = String(factor ?? '')
  const key = riskFactorLabelKey(raw)
  return key === null ? raw : t(key)
}

function normalizeRiskFactor(factor: string | null | undefined): string {
  return String(factor ?? '').trim().toLowerCase()
}

/* ==================== 唯一权威结论 verdict（G-12-3） ==================== */

/**
 * 后端 `util/InferenceVerdict` 的五个状态（展示层镜像）。
 *
 * **只用于文案映射**，不参与 `isRiskHit`：写入口的可用性不能依赖新字段存在，
 * 否则旧后端下「生成监管线索」按钮会整体消失。
 */
export const VERDICT = {
  COMPLIANT: 'compliant',
  ANOMALOUS: 'anomalous',
  AT_RISK: 'at_risk',
  NON_COMPLIANT: 'non_compliant',
  UNKNOWN: 'unknown',
} as const

export type Verdict = (typeof VERDICT)[keyof typeof VERDICT]

/** verdict → i18n key（`aiAssistant` 命名空间） */
const VERDICT_LABEL_KEYS: Readonly<Record<Verdict, string>> = {
  [VERDICT.COMPLIANT]: 'aiAssistant.verdictCompliant',
  [VERDICT.ANOMALOUS]: 'aiAssistant.verdictAnomalous',
  [VERDICT.AT_RISK]: 'aiAssistant.verdictAtRisk',
  [VERDICT.NON_COMPLIANT]: 'aiAssistant.verdictNonCompliant',
  [VERDICT.UNKNOWN]: 'aiAssistant.verdictUnknown',
}

/**
 * 结论 → 展示用 i18n key。
 *
 * @returns 五个合法值各自的 key；缺失或非法值返回 `null`，由调用方回落到
 *          `complianceStatus` 渲染（旧后端不返回 verdict 时不出现空白结论）
 */
export function verdictLabelKey(
  verdict: string | null | undefined,
): string | null {
  if (!verdict) return null
  return VERDICT_LABEL_KEYS[verdict as Verdict] ?? null
}

/**
 * 「异常: ⚠」标记是否应当出现。
 *
 * <h2>为什么不能直接读 `isAnomaly`</h2>
 *
 * <p>推断结果里 {@code verdict} / {@code complianceStatus} / {@code isAnomaly}
 * 来自不同模型（分类器 vs 异常检测），**互不约束**。结论行已按 verdict 收口，
 * 若 ⚠ 仍读原始 {@code isAnomaly}，同一结果块就会并排渲染
 * 「合规状态: 合规」与「异常: ⚠」——用户看到两个互斥结论，无法判断这家企业
 * 到底有没有问题。这不是显示样式问题，而是同一屏输出两次互相否证的事实。</p>
 *
 * <h2>判定口径（与结论行同源）</h2>
 *
 * <ol>
 *   <li>{@code isAnomaly !== true}：没有异常信号，不显示 ⚠。</li>
 *   <li>无结论（数据不全 / 降级）：⚠ 不得出现。数据不全时模型异常分数由常量
 *       推出，把它标成「异常」等于把默认值当结论；降级时模型根本没跑。</li>
 *   <li>结论表明异常 / 风险（anomalous / at_risk / non_compliant）：保留 ⚠。
 *       这一档里 ⚠ 与结论同向，是唯一可见的异常证据，不能抹掉。</li>
 *   <li>结论为 compliant，或旧后端无 verdict 且 complianceStatus 为 compliant：
 *       不显示 ⚠。此时结论说「没问题」，⚠ 就是反向事实——二者按后端约定
 *       以 verdict 为准，异常信号已被收口成 anomalous（若真异常）；
 *       仍出现 compliant + isAnomaly=true 只可能是收口缺失或脏数据。</li>
 *   <li>其余（旧后端 status 既非 compliant 也非风险，即无法识别）：
 *       无正向结论可矛盾，保留 ⚠ 作为异常线索，不隐瞒证据。</li>
 * </ol>
 *
 * @param inference 推断结果；null 视为无异常
 */
export function showsAnomalyAlarm(
  inference: EnterpriseInferenceResponse | null | undefined,
): boolean {
  if (!inference) return false
  if (inference.isAnomaly !== true) return false
  // 数据不全 / 降级：没有可采信的结论，也就没有可展示的异常事实
  if (!hasInferenceConclusion(inference)) return false

  const verdict = inference.verdict
  if (
    verdict === VERDICT.ANOMALOUS ||
    verdict === VERDICT.AT_RISK ||
    verdict === VERDICT.NON_COMPLIANT
  ) {
    return true
  }

  // 结论行会渲染成「合规」：⚠ 与之互斥，不能同时出现
  if (verdict === VERDICT.COMPLIANT) return false
  if (verdict === VERDICT.UNKNOWN) return false

  // 旧后端无 verdict：用结论行的回落口径判断是否回落成了 compliant
  const status = (inference.complianceStatus ?? '').trim().toLowerCase()
  if (status === VERDICT.COMPLIANT) return false
  if (status === VERDICT.AT_RISK || status === VERDICT.NON_COMPLIANT) return true
  // status 无法识别：没有正向结论与之矛盾，保留异常证据
  return true
}