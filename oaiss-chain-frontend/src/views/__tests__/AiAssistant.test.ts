/**
 * AI 助手页面：角色裁剪与取数边界的回归测试。
 *
 * 两个必须锁住的业务约束：
 *   1. 能力卡片数量直接由 11-01 矩阵决定（ADMIN 5 / ENTERPRISE 4 / REVIEWER 2 / THIRD_PARTY 2）。
 *      矩阵被改坏时这里会立刻红，而不是等到用户发现某个角色少了一张卡片。
 *   2. THIRD_PARTY 的企业候选只走 /third-party/carbon-reports，绝不调用 /enterprise/search（D-08）。
 *      这条用**负向断言**锁：调用一次就红。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

vi.mock('vue-i18n', () => ({
  useI18n: () => ({
    t: (key: string) => key,
  }),
}))

const routeQuery = { value: {} as Record<string, string> }
const routerPush = vi.fn(() => Promise.resolve())

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: routeQuery.value }),
  useRouter: () => ({ push: routerPush }),
}))

vi.mock('../../api/aiAssistant', () => ({
  getAiContext: vi.fn(() => Promise.resolve(null)),
  getEnterpriseInference: vi.fn(() => Promise.resolve({})),
  runPolicyQa: vi.fn(() => Promise.resolve({ answer: '', relevant_standards: [], model_used: '' })),
  runReportAnalysis: vi.fn(() => Promise.resolve({ summary: '' })),
}))

vi.mock('../../api/thirdParty', () => ({
  getCarbonReports: vi.fn(() =>
    Promise.resolve({
      items: [
        { enterpriseId: 1, enterpriseName: 'Alpha Power' },
        { enterpriseId: 1, enterpriseName: 'Alpha Power' },
        { enterpriseId: 2, enterpriseName: 'Beta Steel' },
      ],
      total: 3,
      page: 1,
      size: 100,
      totalPages: 1,
    }),
  ),
}))

vi.mock('../../api/enterprise', () => ({
  searchEnterprises: vi.fn(() =>
    Promise.resolve({ items: [{ enterpriseId: 9, enterpriseName: 'Gamma Cement' }], total: 1 }),
  ),
}))

vi.mock('../../api/carbonFormula', () => ({
  askPolicyQa: vi.fn(),
}))

vi.mock('../../api/carbon', () => ({
  getAiReportAnalysis: vi.fn(),
}))

vi.mock('../../api/auction', () => ({
  getProcurementAdvice: vi.fn(() => Promise.resolve({})),
}))

vi.mock('../../api/marketPrediction', () => ({
  getMarketTrend: vi.fn(() => Promise.resolve({})),
}))

vi.mock('../../api/regulatoryFinding', () => ({
  FINDING_RULES: { AI_COMPLIANCE_RISK: 'AI_COMPLIANCE_RISK' },
  createFindingFromInference: vi.fn(() =>
    Promise.resolve({
      id: 1,
      enterpriseId: 1,
      ruleCode: 'AI_COMPLIANCE_RISK',
      severity: 'HIGH',
      resolved: false,
    }),
  ),
}))

/**
 * `ElMessage.success` 与 `ElMessage.error` 都必须在这里定义：
 * AiAssistantPanel 生成线索成功后调用 `ElMessage.success`，
 * 组件级 mock 缺这个属性会在用例里直接抛 "success is not a function"。
 */
vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as Record<string, unknown>)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
  }
})

import AiAssistant from '../ai/AiAssistant.vue'
import { getCarbonReports } from '../../api/thirdParty'
import { searchEnterprises } from '../../api/enterprise'
import { useAppStore } from '../../store'
import { ROLE, type RoleType } from '../../config/menu'
import { ElMessage } from 'element-plus'

const stubs = {
  'page-header': {
    template: '<header class="page-header"><slot /></header>',
    props: ['title', 'description', 'crumbs', 'actions'],
  },
  'data-panel': {
    template: '<section class="data-panel"><slot /></section>',
    props: ['title', 'meta', 'icon', 'bare'],
  },
  'ai-context-chip': { template: '<div class="ai-context-chip" />', props: ['context', 'resolved', 'loading', 'forbiddenReason'] },
  'el-input': {
    template: '<input />',
    props: ['modelValue', 'placeholder', 'type'],
  },
  'el-button': {
    template: '<button><slot /></button>',
    props: ['type', 'disabled', 'loading', 'size'],
  },
  'el-select': { template: '<select><slot /></select>', props: ['modelValue', 'placeholder', 'filterable', 'loading'] },
  'el-option': { template: '<option />', props: ['label', 'value'] },
}

function mountAs(role: RoleType) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const store = useAppStore()
  store.role = role
  store.loggedIn = true
  return mount(AiAssistant, { global: { plugins: [pinia], stubs } })
}

describe('AiAssistant.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    routeQuery.value = {}
  })

  it.each([
    [ROLE.ADMIN, 5],
    [ROLE.ENTERPRISE, 4],
    [ROLE.REVIEWER, 2],
    [ROLE.THIRD_PARTY, 2],
  ])('%s 渲染 %i 张能力卡片（矩阵裁剪）', async (role, expected) => {
    const wrapper = mountAs(role)
    await flushPromises()

    expect(wrapper.findAll('[data-testid="capability-card"]')).toHaveLength(expected)
    wrapper.unmount()
  })

  it('THIRD_PARTY 挂载时拉取碳报告企业列表，且不调用 /enterprise/search', async () => {
    const wrapper = mountAs(ROLE.THIRD_PARTY)
    await flushPromises()

    expect(getCarbonReports).toHaveBeenCalled()
    expect(searchEnterprises).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('ADMIN 挂载时调用 /enterprise/search，不调用第三方碳报告端点', async () => {
    const wrapper = mountAs(ROLE.ADMIN)
    await flushPromises()

    expect(searchEnterprises).toHaveBeenCalled()
    expect(getCarbonReports).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('默认展示政策问答卡片（矩阵顺序第一项）', async () => {
    const wrapper = mountAs(ROLE.ENTERPRISE)
    await flushPromises()

    const first = wrapper.find('[data-testid="capability-card"]')
    expect(first.classes()).toContain('is-active')
    wrapper.unmount()
  })

  it('能力概览条与卡片数量一致', async () => {
    const wrapper = mountAs(ROLE.ADMIN)
    await flushPromises()

    expect(wrapper.findAll('[data-testid="capability-overview"] .ai-page__pill')).toHaveLength(5)
    wrapper.unmount()
  })

  it('报告诊断 502：显示「服务不可用」而非数据不足', async () => {
    const { runReportAnalysis, getAiContext } = await import('../../api/aiAssistant')
    vi.mocked(getAiContext).mockResolvedValueOnce({
      entityType: 'REPORT',
      entityId: 7,
      label: 'RPT-1',
      summary: { totalEmission: 100, scope1Emission: 60, scope2Emission: 40 },
    } as never)
    vi.mocked(runReportAnalysis).mockRejectedValueOnce({
      response: { status: 502, data: { code: 502, message: 'ML down' } },
    })

    const wrapper = mountAs(ROLE.ENTERPRISE)
    await flushPromises()

    await wrapper.findAll('[data-testid="capability-card"]')[1].trigger('click')
    await flushPromises()
    // el-button 在本文件被 stub 成原生 button，trigger('click') 不会走组件的 @click；
    // 直接调用面板方法，锁的是错误分态逻辑本身。
    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    await (panel.vm as unknown as { analyseReport: () => Promise<void> }).analyseReport()
    await flushPromises()

    const err = wrapper.find('[data-testid="ai-error"]')
    expect(err.exists()).toBe(true)
    expect(err.text()).toContain('aiAssistant.serviceUnavailable')
    expect(err.text()).not.toContain('aiAssistant.insufficientData')
    wrapper.unmount()
  })

  it('报告诊断 insufficient_data：显示数据不足与后端原因，而非服务不可用', async () => {
    const { runReportAnalysis, getAiContext } = await import('../../api/aiAssistant')
    vi.mocked(getAiContext).mockResolvedValueOnce({
      entityType: 'REPORT',
      entityId: 7,
      label: 'RPT-1',
      summary: { totalEmission: 100, scope1Emission: 60, scope2Emission: 40 },
    } as never)
    vi.mocked(runReportAnalysis).mockResolvedValueOnce({
      insufficient_data: true,
      insufficient_data_reason: '该报告缺少可用排放量',
    } as never)

    const wrapper = mountAs(ROLE.ENTERPRISE)
    await flushPromises()

    await wrapper.findAll('[data-testid="capability-card"]')[1].trigger('click')
    await flushPromises()
    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    await (panel.vm as unknown as { analyseReport: () => Promise<void> }).analyseReport()
    await flushPromises()

    const errEl = wrapper.find('[data-testid="ai-error"]')
    // 用分态 class 断言，不用文案子串——insufficientDataReason 标签在
    // 任何分态下都会渲染，纯文案断言会把 genericError 也判成通过。
    expect(errEl.classes()).toContain('ai-error--insufficientData')
    expect(errEl.classes()).not.toContain('ai-error--genericError')
    expect(errEl.text()).toContain('该报告缺少可用排放量')
    // 不足态必须带 insufficient_data 徽标（不是 model），且原因来自后端
    const badge = errEl.find('[data-testid="ai-source-badge"]')
    expect(badge.exists()).toBe(true)
    expect(badge.attributes('data-source')).toBe('insufficient_data')
    expect(badge.text()).toContain('aiSource.insufficient')
    wrapper.unmount()
  })

  // ==================== 五个能力分支的来源徽标（REQ-R3-04/05/06） ====================

  it('政策问答气泡带 model 徽标；规则引擎回答时为 rule', async () => {
    const { runPolicyQa } = await import('../../api/aiAssistant')
    vi.mocked(runPolicyQa)
      .mockResolvedValueOnce({ answer: '由模型回答', relevant_standards: [], model_used: 'qwen-plus' } as never)
      .mockResolvedValueOnce({ answer: '由规则回答', relevant_standards: [], model_used: 'builtin-rule-engine' } as never)

    const wrapper = mountAs(ROLE.ENTERPRISE)
    await flushPromises()

    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    const vm = panel.vm as unknown as {
      question: string
      sendQuestion: () => Promise<void>
    }
    vm.question = '第一个问题'
    await vm.sendQuestion()
    await flushPromises()
    vm.question = '第二个问题'
    await vm.sendQuestion()
    await flushPromises()

    const badges = wrapper.findAll('.ai-bubble .ai-source-badge')
    // 每条 assistant 气泡恰好一枚（user 气泡不挂）
    expect(badges).toHaveLength(2)
    expect(badges[0].attributes('data-source')).toBe('model')
    expect(badges[1].attributes('data-source')).toBe('rule')
    wrapper.unmount()
  })

  it('报告诊断结果块有 model 徽标，且恰好一枚', async () => {
    const { runReportAnalysis, getAiContext } = await import('../../api/aiAssistant')
    vi.mocked(getAiContext).mockResolvedValueOnce({
      entityType: 'REPORT',
      entityId: 7,
      label: 'RPT-1',
      summary: { totalEmission: 100, scope1Emission: 60, scope2Emission: 40 },
    } as never)
    vi.mocked(runReportAnalysis).mockResolvedValueOnce({
      summary: '诊断结论',
      key_findings: [],
      reduction_suggestions: [],
      full_text: '',
      analysis_hash: '',
      model_used: 'qwen-plus',
    } as never)

    const wrapper = mountAs(ROLE.ENTERPRISE)
    await flushPromises()
    await wrapper.findAll('[data-testid="capability-card"]')[1].trigger('click')
    await flushPromises()

    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    await (panel.vm as unknown as { analyseReport: () => Promise<void> }).analyseReport()
    await flushPromises()

    const result = wrapper.find('.ai-result')
    const badges = result.findAll('[data-testid="ai-source-badge"]')
    expect(badges).toHaveLength(1)
    expect(badges[0].attributes('data-source')).toBe('model')
    // 原始 model_used 仍必须可见
    expect(result.text()).toContain('aiAssistant.modelUsed')
    wrapper.unmount()
  })

  it('采购建议结果的徽标为 rule（后端 DualCarbon-Optimizer-v1.0 是规则引擎）', async () => {
    const { getProcurementAdvice } = await import('../../api/auction')
    vi.mocked(getProcurementAdvice).mockResolvedValueOnce({
      shortfall_tons: 100,
      risk_level: 'HIGH',
      estimated_cost: 5000,
      advice: '建议分批采购',
      action_items: [],
      model_used: 'DualCarbon-Optimizer-v1.0',
    } as never)

    const wrapper = mountAs(ROLE.ENTERPRISE)
    await flushPromises()
    // ENTERPRISE 矩阵顺序：政策问答 / 报告诊断 / 履约采购建议 / 市场行情预测
    await wrapper.findAll('[data-testid="capability-card"]')[2].trigger('click')
    await flushPromises()

    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    const vm = panel.vm as unknown as {
      currentEmission: string
      currentQuota: string
      generateAdvice: () => Promise<void>
    }
    vm.currentEmission = '1000'
    vm.currentQuota = '900'
    await vm.generateAdvice()
    await flushPromises()

    const result = wrapper.find('.ai-result')
    const badges = result.findAll('[data-testid="ai-source-badge"]')
    expect(badges).toHaveLength(1)
    expect(badges[0].attributes('data-source')).toBe('rule')
    expect(badges[0].text()).toContain('aiSource.rule')
    wrapper.unmount()
  })

  it('市场预测结果在 fallback 时为 insufficient_data，正常时为 model', async () => {
    const { getMarketTrend } = await import('../../api/marketPrediction')
    vi.mocked(getMarketTrend).mockResolvedValueOnce({
      forecastDates: [],
      forecastPrices: [],
      lowerBound: [],
      upperBound: [],
      trend: 'insufficient-data',
      modelVersion: 'fallback',
    } as never)

    const wrapper = mountAs(ROLE.ADMIN)
    await flushPromises()
    // ADMIN 矩阵顺序：政策问答 / 报告诊断 / 履约采购建议 / 市场行情预测 / 企业推断
    await wrapper.findAll('[data-testid="capability-card"]')[3].trigger('click')
    await flushPromises()

    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    const vm = panel.vm as unknown as { loadForecast: () => Promise<void> }
    await vm.loadForecast()
    await flushPromises()

    expect(
      wrapper.find('.ai-result [data-testid="ai-source-badge"]').attributes('data-source'),
    ).toBe('insufficient_data')

    vi.mocked(getMarketTrend).mockResolvedValueOnce({
      forecastDates: ['2026-05-22', '2026-05-23'],
      forecastPrices: [88.5, 89.1],
      lowerBound: [80.2, 81],
      upperBound: [96.8, 97.4],
      trend: 'up',
      modelVersion: '1.0.0',
    } as never)
    await vm.loadForecast()
    await flushPromises()

    expect(
      wrapper.find('.ai-result [data-testid="ai-source-badge"]').attributes('data-source'),
    ).toBe('model')
    wrapper.unmount()
  })

  it('企业推断结果在 modelVersion=fallback 时为 insufficient_data，且该分支只有一枚徽标', async () => {
    const wrapper = await openInference(ROLE.ADMIN, {
      ...AT_RISK,
      modelVersion: 'fallback',
      complianceStatus: 'unknown',
    })

    const badges = wrapper.find('.ai-result').findAll('[data-testid="ai-source-badge"]')
    expect(badges).toHaveLength(1)
    expect(badges[0].attributes('data-source')).toBe('insufficient_data')
    wrapper.unmount()
  })

  it('role 为空时渲染空态而不是崩溃', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useAppStore()
    store.role = null
    store.loggedIn = false
    const wrapper = mount(AiAssistant, { global: { plugins: [pinia], stubs } })
    await flushPromises()

    expect(wrapper.find('.ai-page__empty').exists()).toBe(true)
    expect(wrapper.findAll('[data-testid="capability-card"]')).toHaveLength(0)
    wrapper.unmount()
  })

  // ==================== 生成监管线索（REQ-R3-06 / D-02） ====================

  /** 切到「企业推断」卡片并设好选中的企业 */
  async function openInference(
    role: RoleType,
    inference: Record<string, unknown>,
  ): Promise<ReturnType<typeof mountAs>> {
    const { getEnterpriseInference } = await import('../../api/aiAssistant')
    vi.mocked(getEnterpriseInference).mockResolvedValue(inference as never)

    const wrapper = mountAs(role)
    await flushPromises()

    const cards = wrapper.findAll('[data-testid="capability-card"]')
    // 矩阵顺序：ENTERPRISE_INFERENCE 是最后一张（ADMIN 5 张 / THIRD_PARTY 2 张）
    await cards[cards.length - 1].trigger('click')
    await flushPromises()

    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    const vm = panel.vm as unknown as {
      selectedEnterpriseId: number | null
      runInference: () => Promise<void>
    }
    vm.selectedEnterpriseId = 1
    await vm.runInference()
    await flushPromises()
    return wrapper
  }

  const AT_RISK = {
    enterpriseId: 1,
    complianceStatus: 'at_risk',
    confidence: 0.7,
    anomalyScore: -0.2,
    isAnomaly: false,
    riskFactors: ['credit_score_low'],
    modelVersion: '1.0.0',
  }

  it('ADMIN + 命中风险：渲染「生成监管线索」按钮', async () => {
    const wrapper = await openInference(ROLE.ADMIN, AT_RISK)

    expect(wrapper.find('[data-testid="create-finding"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('THIRD_PARTY + 命中风险：不渲染生成按钮，只渲染「查看监管线索」出口', async () => {
    const wrapper = await openInference(ROLE.THIRD_PARTY, AT_RISK)

    expect(wrapper.find('[data-testid="create-finding"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="view-findings"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('THIRD_PARTY 点击「查看监管线索」跳转到 /third-party/monitor', async () => {
    const wrapper = await openInference(ROLE.THIRD_PARTY, AT_RISK)

    await wrapper.find('[data-testid="view-findings"]').trigger('click')
    await flushPromises()

    expect(routerPush).toHaveBeenCalledWith('/third-party/monitor')
    wrapper.unmount()
  })

  it('降级推断（modelVersion=fallback）下 ADMIN 也不出现生成按钮', async () => {
    const wrapper = await openInference(ROLE.ADMIN, {
      ...AT_RISK,
      modelVersion: 'fallback',
      complianceStatus: 'unknown',
      isAnomaly: true,
    })

    expect(wrapper.find('[data-testid="create-finding"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('ADMIN 生成成功：ElMessage.success，并展示返回的 ruleCode / severity', async () => {
    const { createFindingFromInference } = await import('../../api/regulatoryFinding')
    const wrapper = await openInference(ROLE.ADMIN, AT_RISK)

    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    await (panel.vm as unknown as { createFinding: () => Promise<void> }).createFinding()
    await flushPromises()

    expect(createFindingFromInference).toHaveBeenCalledWith(1)
    expect(ElMessage.success).toHaveBeenCalledWith('aiAssistant.findingCreated')

    // 本文件的 i18n mock 是 `t: (key) => key`，不会插值 {rule}/{severity}，
    // 因此插值内容断言组件状态，DOM 只断言「详情行已渲染」。
    const detail = wrapper.find('[data-testid="finding-created"]')
    expect(detail.exists()).toBe(true)
    expect(detail.text()).toContain('aiAssistant.findingCreatedDetail')

    const created = (panel.vm as unknown as {
      createdFinding: { ruleCode: string; severity: string } | null
    }).createdFinding
    expect(created?.ruleCode).toBe('AI_COMPLIANCE_RISK')
    expect(created?.severity).toBe('HIGH')
    wrapper.unmount()
  })

  it('ADMIN 生成失败（400 未命中）：走 genericError 并展示后端 message', async () => {
    const { createFindingFromInference } = await import('../../api/regulatoryFinding')
    vi.mocked(createFindingFromInference).mockRejectedValueOnce({
      response: { status: 400, data: { code: 1001, message: '当前推断未命中风险，不生成监管线索' } },
    } as never)

    const wrapper = await openInference(ROLE.ADMIN, AT_RISK)

    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    await (panel.vm as unknown as { createFinding: () => Promise<void> }).createFinding()
    await flushPromises()

    const errEl = wrapper.find('[data-testid="ai-error"]')
    expect(errEl.classes()).toContain('ai-error--genericError')
    expect(errEl.text()).toContain('当前推断未命中风险，不生成监管线索')
    wrapper.unmount()
  })

  // ==================== 主结论行渲染 verdict（G-12-3） ====================

  it('推断结论行渲染 verdict：anomalous 显示「分类合规但排放模式异常」而非 compliant', async () => {
    // UAT 实测形态：complianceStatus=compliant 且 isAnomaly=true。
    // 改动前用户会同时看到「合规状态: compliant」与「异常: ⚠」——自相矛盾。
    const wrapper = await openInference(ROLE.ADMIN, {
      ...AT_RISK,
      complianceStatus: 'compliant',
      isAnomaly: true,
      verdict: 'anomalous',
    })

    const line = wrapper.find('[data-testid="inference-verdict"]')
    expect(line.exists()).toBe(true)
    // 本文件 i18n mock 为 t: (key) => key，所以断言 key 即断言文案
    expect(line.text()).toContain('aiAssistant.verdictAnomalous')
    // 判别力来自「值」而非标签：标签仍是 complianceStatus，值必须换成权威结论
    expect(line.text()).not.toContain('aiAssistant.verdictCompliant')
    expect(line.text()).not.toContain('compliant')
    wrapper.unmount()
  })

  it('verdict 缺失（旧后端）时结论行回落到 complianceStatus', async () => {
    // AT_RISK 夹具不含 verdict 字段：模拟旧后端
    const wrapper = await openInference(ROLE.ADMIN, AT_RISK)

    const line = wrapper.find('[data-testid="inference-verdict"]')
    expect(line.exists()).toBe(true)
    expect(line.text()).toContain('aiAssistant.complianceStatus')
    expect(line.text()).toContain('at_risk')
    expect(line.text().trim()).not.toBe('')
    wrapper.unmount()
  })
})
