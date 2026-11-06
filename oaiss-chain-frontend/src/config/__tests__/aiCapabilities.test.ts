/**
 * AI 能力矩阵前端镜像契约。
 *
 * 背景（D-02 / D-05 / REQ-R3-08）：角色 → 能力只在两处声明——
 * 后端 `AiCapabilityMatrix.ROLES` 与这里的 `AI_CAPABILITY_ROLES`。
 * 本测试锁定前端一侧的字面集合；两侧相等由 CI 门禁
 * `scripts/gates/ai-capability-verify.mjs` 强制，失败退出码非零。
 */
import { describe, expect, it } from 'vitest'
import { ROLE } from '../menu'
import { AI_CAPABILITY, AI_CAPABILITY_ROLES, capabilitiesFor } from '../aiCapabilities'

describe('AI 能力矩阵（前端镜像）', () => {
  it('AI_CAPABILITY 有且仅有 5 个键，键名与 Java 内嵌枚举相同', () => {
    expect(Object.keys(AI_CAPABILITY)).toEqual([
      'POLICY_QA',
      'REPORT_ANALYSIS',
      'PROCUREMENT_ADVICE',
      'MARKET_FORECAST',
      'ENTERPRISE_INFERENCE',
    ])
  })

  it('ENTERPRISE_INFERENCE 仅 THIRD_PARTY / ADMIN（监管侧，REQ-R3-08）', () => {
    expect(AI_CAPABILITY_ROLES[AI_CAPABILITY.ENTERPRISE_INFERENCE]).toEqual([
      ROLE.THIRD_PARTY,
      ROLE.ADMIN,
    ])
  })

  it('capabilitiesFor(ADMIN) 覆盖全部 5 项（D-05 超管）', () => {
    expect(capabilitiesFor(ROLE.ADMIN)).toHaveLength(5)
  })

  it('capabilitiesFor(THIRD_PARTY) 恰为 POLICY_QA + ENTERPRISE_INFERENCE', () => {
    expect(capabilitiesFor(ROLE.THIRD_PARTY)).toEqual([
      AI_CAPABILITY.POLICY_QA,
      AI_CAPABILITY.ENTERPRISE_INFERENCE,
    ])
  })

  it('capabilitiesFor(ENTERPRISE) 不含 ENTERPRISE_INFERENCE', () => {
    const caps = capabilitiesFor(ROLE.ENTERPRISE)
    expect(caps).toContain(AI_CAPABILITY.POLICY_QA)
    expect(caps).toContain(AI_CAPABILITY.REPORT_ANALYSIS)
    expect(caps).toContain(AI_CAPABILITY.PROCUREMENT_ADVICE)
    expect(caps).toContain(AI_CAPABILITY.MARKET_FORECAST)
    expect(caps).not.toContain(AI_CAPABILITY.ENTERPRISE_INFERENCE)
  })

  it('每个角色至少拥有一个能力，不存在空能力页', () => {
    for (const role of Object.values(ROLE)) {
      expect(capabilitiesFor(role), `角色 ${role} 的能力列表为空`).not.toHaveLength(0)
    }
  })

  it('capabilitiesFor 按 AI_CAPABILITY 键顺序返回（顺序稳定）', () => {
    expect(capabilitiesFor(ROLE.ENTERPRISE)).toEqual([
      AI_CAPABILITY.POLICY_QA,
      AI_CAPABILITY.REPORT_ANALYSIS,
      AI_CAPABILITY.PROCUREMENT_ADVICE,
      AI_CAPABILITY.MARKET_FORECAST,
    ])
  })

  it('每个能力的角色列表非空', () => {
    for (const capability of Object.values(AI_CAPABILITY)) {
      expect(AI_CAPABILITY_ROLES[capability], `能力 ${capability} 无任何角色`).not.toHaveLength(0)
    }
  })
})
