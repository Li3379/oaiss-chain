import { describe, expect, it } from 'vitest'
import { DEGRADED_MODEL_VERSIONS, isRiskHit } from '../aiRisk'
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