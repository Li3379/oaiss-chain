/**
 * AI 智囊 API 契约。
 *
 * 锁住两条最容易退化的约定：
 *   1. `/copilot/context` 必须带 suppressErrorMessage —— 否则 403 会被 request.ts
 *      压成通用「无权限」，面板拿不到后端原始 reason（Pitfall 7 / T-11-11）。
 *   2. 企业推断的 URL 必须拼进真实 id —— 拼成 undefined 时后端会静默查错实体。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMocks = vi.hoisted(() => ({
  getMock: vi.fn(),
  postMock: vi.fn(),
}))

vi.mock('../request', () => ({
  default: {
    get: requestMocks.getMock,
    post: requestMocks.postMock,
  },
}))

vi.mock('../carbonFormula', () => ({
  askPolicyQa: vi.fn(() => Promise.resolve({ answer: 'ok' })),
}))

vi.mock('../carbon', () => ({
  getAiReportAnalysis: vi.fn(() => Promise.resolve({ summary: 'ok' })),
}))

import { getAiContext, getEnterpriseInference, runPolicyQa, runReportAnalysis } from '../aiAssistant'
import { askPolicyQa } from '../carbonFormula'
import { getAiReportAnalysis } from '../carbon'

describe('aiAssistant api contract', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    requestMocks.getMock.mockResolvedValue({})
    requestMocks.postMock.mockResolvedValue({})
  })

  it('getAiContext 走 GET /copilot/context 且完整透传三个参数', async () => {
    await getAiContext({ page: 'carbon-report-detail', entityType: 'REPORT', entityId: 42 })

    expect(requestMocks.getMock).toHaveBeenCalledWith('/copilot/context', {
      params: { page: 'carbon-report-detail', entityType: 'REPORT', entityId: 42 },
      suppressErrorMessage: true,
    })
  })

  it('getAiContext 必须关闭全局错误提示（403 需要渲染后端原始 reason）', async () => {
    await getAiContext({ page: 'trade-detail', entityType: 'TRADE', entityId: 7 })

    const [, config] = requestMocks.getMock.mock.calls[0]
    expect(config.suppressErrorMessage).toBe(true)
  })

  it('getEnterpriseInference 把 enterpriseId 拼进 URL 而不是 undefined', async () => {
    await getEnterpriseInference(7)

    expect(requestMocks.getMock).toHaveBeenCalledWith('/predict/enterprise/7/inference', {
      suppressErrorMessage: true,
    })
  })

  it('runPolicyQa 直接转调既有 askPolicyQa（不新增推理实现）', async () => {
    await runPolicyQa('GB/T 32150 是什么', 'power-generation')

    expect(askPolicyQa).toHaveBeenCalledWith('GB/T 32150 是什么', 'power-generation')
  })

  it('runReportAnalysis 直接转调既有 getAiReportAnalysis', async () => {
    const payload = { report_id: 12, total_emission: 100 }
    await runReportAnalysis(payload)

    expect(getAiReportAnalysis).toHaveBeenCalledWith(payload)
  })
})
