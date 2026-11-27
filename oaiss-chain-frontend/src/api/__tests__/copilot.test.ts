import { beforeEach, describe, expect, it, vi } from 'vitest'

/**
 * AI Copilot 三端点的调用链路契约测试。
 *
 * 回归背景：历史上这三处使用裸 fetch('/copilot/*')，绕过 request 实例 →
 * 不携带 JWT、且浏览器直连 ML 服务导致 X-ML-Service-Secret 缺失（401）。
 * 本测试锁定：必须走后端 request 实例的 /copilot/* 端点。
 *
 * 超时断言（第四参数位置）锁定另一条回归：接入真实 LLM 后单次生成实测 16~18s，
 * 而全局 REQUEST_TIMEOUT_MS 只有 15000，前端会先于后端 30s 的 block 掐断请求，
 * 界面显示「AI 服务暂不可用」而后端日志显示成功。三个端点都必须显式放宽超时。
 */
const COPILOT_TIMEOUT_MS = { timeout: 60000 }
const requestMocks = vi.hoisted(() => ({
  postMock: vi.fn(),
  getMock: vi.fn(),
}))

vi.mock('../request', () => ({
  default: {
    post: requestMocks.postMock,
    get: requestMocks.getMock,
  },
}))

import { askPolicyQa } from '../carbonFormula'
import { getAiReportAnalysis } from '../carbon'
import { getProcurementAdvice } from '../auction'

const fetchSpy = vi.fn()

describe('AI Copilot 调用链路必须经后端代理', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    requestMocks.postMock.mockResolvedValue({})
    vi.stubGlobal('fetch', fetchSpy)
  })

  it('askPolicyQa 走 request.post -> /copilot/policy-qa（含放宽超时）', async () => {
    await askPolicyQa('GB/T 32150 是什么', 'power-generation')
    expect(requestMocks.postMock).toHaveBeenCalledWith(
      '/copilot/policy-qa',
      {
        question: 'GB/T 32150 是什么',
        context_topic: 'power-generation',
      },
      COPILOT_TIMEOUT_MS,
    )
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  it('getAiReportAnalysis 走 request.post -> /copilot/report-analysis（含放宽超时）', async () => {
    const payload = { total_emission: 1000, enterprise_name: '测试企业' }
    await getAiReportAnalysis(payload)
    expect(requestMocks.postMock).toHaveBeenCalledWith(
      '/copilot/report-analysis',
      payload,
      COPILOT_TIMEOUT_MS,
    )
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  it('getProcurementAdvice 走 request.post -> /copilot/procurement-advice（含放宽超时）', async () => {
    const payload = { current_emission: 4000, current_quota: 3500 }
    await getProcurementAdvice(payload)
    expect(requestMocks.postMock).toHaveBeenCalledWith(
      '/copilot/procurement-advice',
      payload,
      COPILOT_TIMEOUT_MS,
    )
    expect(fetchSpy).not.toHaveBeenCalled()
  })
})
