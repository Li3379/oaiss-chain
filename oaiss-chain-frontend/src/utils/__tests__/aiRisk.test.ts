import { describe, expect, it } from 'vitest'
import { DEGRADED_MODEL_VERSIONS, isRiskHit, verdictLabelKey } from '../aiRisk'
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