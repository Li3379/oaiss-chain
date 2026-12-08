import { describe, expect, it } from 'vitest'
import {
  DEGRADED_MODEL_VERSIONS,
  defaultedFeatureLabelKeys,
  hasInferenceConclusion,
  inferenceConclusionKey,
  isRiskHit,
  riskFactorLabel,
  riskFactorLabelKey,
  showsAnomalyAlarm,
  verdictLabelKey,
} from '../aiRisk'
import type { EnterpriseInferenceResponse } from '../../types/ai'

function inference(
  modelVersion: string,
  complianceStatus: string,
  isAnomaly: boolean,
): EnterpriseInferenceResponse {
  return {
    enterpriseId: 1,
    complianceStatus,
    confidence: 0.7,
    anomalyScore: 0,
    isAnomaly,
    riskFactors: [],
    modelVersion,
  }
}

describe('aiRisk.isRiskHit', () => {
  it('降级模型版本（fallback / unknown / N/A）一律不命中，即使 isAnomaly=true', () => {
    for (const version of ['fallback', 'unknown', 'N/A', ' FallBack ']) {
      expect(isRiskHit(inference(version, 'unknown', true))).toBe(false)
    }
    expect(DEGRADED_MODEL_VERSIONS.has('n/a')).toBe(true)
  })

  it('complianceStatus=at_risk / non_compliant 命中', () => {
    expect(isRiskHit(inference('1.0.0', 'at_risk', false))).toBe(true)
    expect(isRiskHit(inference('1.0.0', 'non_compliant', false))).toBe(true)
  })

  it('isAnomaly=true 且 complianceStatus=compliant 仍算命中', () => {
    expect(isRiskHit(inference('1.0.0', 'compliant', true))).toBe(true)
  })

  it('inference 为 null / undefined 返回 false', () => {
    expect(isRiskHit(null)).toBe(false)
    expect(isRiskHit(undefined)).toBe(false)
  })

  it('合规且无异常不命中', () => {
    expect(isRiskHit(inference('1.0.0', 'compliant', false))).toBe(false)
  })
})

describe('aiRisk.verdictLabelKey', () => {
  it('五个合法 verdict 各自映射到 aiAssistant 命名空间的 i18n key', () => {
    expect(verdictLabelKey('compliant')).toBe('aiAssistant.verdictCompliant')
    expect(verdictLabelKey('anomalous')).toBe('aiAssistant.verdictAnomalous')
    expect(verdictLabelKey('at_risk')).toBe('aiAssistant.verdictAtRisk')
    expect(verdictLabelKey('non_compliant')).toBe('aiAssistant.verdictNonCompliant')
    expect(verdictLabelKey('unknown')).toBe('aiAssistant.verdictUnknown')
  })

  it('缺失或非法值返回 null（旧后端 / 脏数据由调用方回落，不炸）', () => {
    expect(verdictLabelKey(undefined)).toBeNull()
    expect(verdictLabelKey(null)).toBeNull()
    expect(verdictLabelKey('')).toBeNull()
    expect(verdictLabelKey('ANOMALOUS')).toBeNull()
    expect(verdictLabelKey('bogus')).toBeNull()
  })
})

/**
 * 结果真实性：关键特征多数取默认值（dataCompleteness=partial）时，
 * 结论是常量推出来的，与真实数据算出的结论不得同形。
 */
describe('aiRisk 数据不全（dataCompleteness=partial）', () => {
  function partialInference(): EnterpriseInferenceResponse {
    return {
      enterpriseId: 1,
      complianceStatus: 'at_risk',
      verdict: 'unknown',
      dataCompleteness: 'partial',
      defaultedFeatures: ['credit_score', 'emission_rating'],
      confidence: 0.7,
      anomalyScore: 0,
      isAnomaly: false,
      riskFactors: [],
      modelVersion: '1.0.0',
    }
  }

  it('isRiskHit 不得因为模型原始状态是 at_risk 就放行写入口（后端不会落线索）', () => {
    expect(isRiskHit(partialInference())).toBe(false)
  })

  it('结论行不得回落到 complianceStatus，必须显示「无法判定」', () => {
    expect(inferenceConclusionKey(partialInference())).toBe('aiAssistant.verdictUnknown')
  })

  it('来源徽标不得标成 model，必须标成 insufficient_data', () => {
    expect(hasInferenceConclusion(partialInference())).toBe(false)
  })

  it('取默认值的特征用既有词条点名，便于监管知道该补哪份数据', () => {
    expect(defaultedFeatureLabelKeys(partialInference().defaultedFeatures ?? [])).toEqual([
      'creditManage.colScore',
      'emissionData.colRating',
    ])
  })

  it('完整 / 旧后端（无 dataCompleteness）不改变既有判定', () => {
    const complete = { ...partialInference(), dataCompleteness: 'complete', verdict: 'at_risk' }
    expect(isRiskHit(complete)).toBe(true)
    expect(hasInferenceConclusion(complete)).toBe(true)
    expect(inferenceConclusionKey(complete)).toBe('aiAssistant.verdictAtRisk')

    const legacy = { ...inference('1.0.0', 'compliant', false) }
    expect(isRiskHit(legacy)).toBe(false)
    expect(hasInferenceConclusion(legacy)).toBe(true)
    expect(defaultedFeatureLabelKeys([])).toEqual([])
  })
})

/**
 * 回归（结论字段互相矛盾）：verdict / complianceStatus / isAnomaly 来自不同模型，
 * 可能互不一致。结论行已按 verdict 收口，但「异常: ⚠」曾直接读原始 isAnomaly，
 * 于是界面会同时出现「合规」（或「暂无结论」）与「⚠」——用户无法判断这家企业
 * 到底有没有问题。⚠ 必须与结论行同源判定，不能单独展示一个反向事实。
 */
describe('aiRisk.showsAnomalyAlarm（⚠ 不得与结论行矛盾）', () => {
  it('verdict=compliant 时即使 isAnomaly=true 也不显示 ⚠（后端收口错误 / 脏数据）', () => {
    const inconsistent: EnterpriseInferenceResponse = {
      ...inference('1.0.0', 'compliant', true),
      verdict: 'compliant',
    }
    expect(showsAnomalyAlarm(inconsistent)).toBe(false)
  })

  it('旧后端无 verdict 且 complianceStatus=compliant 时不显示 ⚠（结论行回落显示 compliant）', () => {
    expect(showsAnomalyAlarm(inference('1.0.0', 'compliant', true))).toBe(false)
  })

  it('数据不全（无结论）时不显示 ⚠：不能把常量推出的异常说成结论', () => {
    const partial: EnterpriseInferenceResponse = {
      ...inference('1.0.0', 'at_risk', true),
      verdict: 'unknown',
      dataCompleteness: 'partial',
      defaultedFeatures: ['credit_score', 'emission_rating'],
    }
    expect(showsAnomalyAlarm(partial)).toBe(false)
  })

  it('降级（modelVersion=fallback）时不显示 ⚠', () => {
    expect(showsAnomalyAlarm(inference('fallback', 'unknown', true))).toBe(false)
  })

  it('结论本就是异常 / 风险时保留 ⚠（不得过度隐藏）', () => {
    expect(
      showsAnomalyAlarm({ ...inference('1.0.0', 'compliant', true), verdict: 'anomalous' }),
    ).toBe(true)
    expect(
      showsAnomalyAlarm({ ...inference('1.0.0', 'at_risk', true), verdict: 'at_risk' }),
    ).toBe(true)
    // 旧后端无 verdict：at_risk + 异常，两者同向，保留
    expect(showsAnomalyAlarm(inference('1.0.0', 'at_risk', true))).toBe(true)
  })

  it('isAnomaly 非 true（缺失 / false）一律不显示 ⚠', () => {
    expect(showsAnomalyAlarm({ ...inference('1.0.0', 'at_risk', false), verdict: 'at_risk' })).toBe(false)
    expect(
      showsAnomalyAlarm({ ...inference('1.0.0', 'at_risk', false), verdict: 'at_risk', isAnomaly: undefined as unknown as boolean }),
    ).toBe(false)
    expect(showsAnomalyAlarm(null)).toBe(false)
  })
})

/**
 * 命中理由中文化。
 *
 * 回归背景：ML 服务（`enterprise_service.py`）产出的是 5 条**英文**判据字符串，
 * 抽屉与监管提请凭证曾原样渲染，监管端看到的是
 * `Low credit score / Anomalous emission pattern detected / ...`。
 *
 * 判据标识本身语言无关（同时写进监管线索 evidence），所以修法在展示层映射，
 * 不是改 ML 的文案。这里锁三件事：
 *   ① 5 条已知判据都能映射到 i18n 键（不是漏接）；
 *   ② 大小写 / 首尾空白不影响识别（后端透传时不保证规范化）；
 *   ③ 未知判据退回原文——宁可显示脏文本，也不能变成空白，否则监管看不到依据。
 */
describe('aiRisk.riskFactorLabel', () => {
  const KNOWN = [
    ['Low credit score', 'aiAssistant.riskFactorLowCredit'],
    ['High compliance flag count', 'aiAssistant.riskFactorComplianceFlags'],
    ['Extended reporting gap', 'aiAssistant.riskFactorReportingGap'],
    ['Anomalous emission pattern detected', 'aiAssistant.riskFactorEmissionAnomaly'],
    ['High average emissions per report', 'aiAssistant.riskFactorHighAverageEmission'],
  ] as const

  it('5 条已知判据全部映射到对应 i18n 键', () => {
    for (const [raw, key] of KNOWN) {
      expect(riskFactorLabelKey(raw), `${raw} 必须映射到 ${key}`).toBe(key)
      expect(riskFactorLabel(raw, (k) => k)).toBe(key)
    }
  })

  it('大小写与首尾空白不影响识别', () => {
    expect(riskFactorLabelKey('  low CREDIT score  ')).toBe('aiAssistant.riskFactorLowCredit')
    expect(riskFactorLabelKey('ANOMALOUS EMISSION PATTERN DETECTED')).toBe(
      'aiAssistant.riskFactorEmissionAnomaly',
    )
  })

  it('未知判据退回原文，不渲染成空白', () => {
    expect(riskFactorLabelKey('credit_score_low')).toBeNull()
    expect(riskFactorLabel('credit_score_low', (k) => k)).toBe('credit_score_low')
    expect(riskFactorLabel('', (k) => k)).toBe('')
    expect(riskFactorLabel(null, (k) => k)).toBe('')
  })
})