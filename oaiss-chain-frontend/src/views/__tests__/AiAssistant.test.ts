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
import { useAiContext } from '../../composables/useAiContext'
import { ElMessage } from 'element-plus'

const { setAiContext, clearAiContext } = useAiContext()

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

  /**
   * 回归（监管侧企业候选只取第一页）：THIRD_PARTY 的候选来自
   * `GET /third-party/carbon-reports` 的第一页（pageSize 100）。企业数超过一页时，
   * 被点行的企业若不在该页，下拉框里根本没有它——宿主页明明带了
   * `entityId=999`，监管打开抽屉却看到「请选择企业」或选了别人。
   *
   * <p><b>根因</b>：候选集 = 第一页的派生结果，而不是「候选集 ∪ 上下文企业」。
   * 只把 selectedEnterpriseId 预选成 999 也不够——el-select 的值不在 options 里
   * 时不渲染任何可读标签，用户看到的是空框。</p>
   */
  it('THIRD_PARTY 上下文企业不在第一页候选内：该企业仍出现在候选并可被选中', async () => {
    // 第一页只有 1、2 两家；上下文指向 999（第 101 条之后的企业）
    vi.mocked(getCarbonReports).mockResolvedValueOnce({
      items: [
        { enterpriseId: 1, enterpriseName: 'Alpha Power' },
        { enterpriseId: 2, enterpriseName: 'Beta Steel' },
      ],
      total: 150,
      page: 1,
      size: 100,
      totalPages: 2,
    } as never)
    const { getAiContext } = await import('../../api/aiAssistant')
    vi.mocked(getAiContext).mockResolvedValueOnce({
      entityType: 'ENTERPRISE',
      entityId: 999,
      label: 'Omega Grid',
      summary: { enterpriseName: 'Omega Grid' },
    } as never)
    setAiContext({ page: 'monitor', entityType: 'ENTERPRISE', entityId: 999 })

    try {
      const wrapper = mountAs(ROLE.THIRD_PARTY)
      await flushPromises()

      const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
      const vm = panel.vm as unknown as {
        enterpriseOptions: Array<{ id: number; name: string }>
        selectedEnterpriseId: number | null
      }

      // 上下文企业必须并入候选（名称来自 /copilot/context 的 label，可读）
      expect(vm.enterpriseOptions).toEqual(
        expect.arrayContaining([{ id: 999, name: 'Omega Grid' }]),
      )
      // 且仍被预选——入口带进来的企业就是用户要诊断的那一家
      expect(vm.selectedEnterpriseId).toBe(999)
      wrapper.unmount()
    } finally {
      clearAiContext()
    }
  })

  it('THIRD_PARTY 上下文企业已在第一页候选内时不重复并入', async () => {
    // 默认 mock 只有 1、2；这次上下文指向 2
    setAiContext({ page: 'monitor', entityType: 'ENTERPRISE', entityId: 2 })
    try {
      const wrapper = mountAs(ROLE.THIRD_PARTY)
      await flushPromises()

      const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
      const vm = panel.vm as unknown as {
        enterpriseOptions: Array<{ id: number; name: string }>
      }
      const ids = vm.enterpriseOptions.map((o) => o.id)
      expect(ids.filter((id) => id === 2)).toHaveLength(1)
      wrapper.unmount()
    } finally {
      clearAiContext()
    }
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

  /**
   * 回归（1010 被当成通用失败）：UAT 实测形态是
   *   「操作失败，请稍后重试」+「原因：请求过于频繁，请稍后再试」
   * ——前半句把频控说成故障，后半句自己又建议「稍后再试」，自相矛盾，
   * 用户据此以为系统坏了。频控必须是独立分态，且文案只陈述「操作过于频繁」。
   */
  /**
   * 同一根因的第二处出口：上下文校验走 suppressErrorMessage，不弹浮层，
   * 失败时写进 contextNotice。1010 在那里也曾被写成 genericError
   * （「操作失败，请稍后重试」），同样是「频控被当成故障」。
   */
  it('上下文校验 1010：提示频控而不是「操作失败」', async () => {
    const { getAiContext } = await import('../../api/aiAssistant')
    // 前序用例大多没有上下文，它们排进 getAiContext 队列的 Once 值从未被消费；
    // 不先清队列，这里的拒绝值会被队首的旧 resolved 值顶掉（测试假绿）。
    vi.mocked(getAiContext).mockReset()
    vi.mocked(getAiContext).mockRejectedValueOnce({
      response: { status: 400, data: { code: 1010, message: '请求过于频繁，请稍后再试' } },
    } as never)

    // 面板只有在收到上下文时才会去校验；上下文是模块级单例，用完必须清掉，
    // 否则后续用例会在挂载时就消费掉各自的 mockResolvedValueOnce。
    setAiContext({ page: 'carbon-upload', entityType: 'REPORT', entityId: 7 })
    try {
      const wrapper = mountAs(ROLE.ENTERPRISE)
      await flushPromises()

      const notice = wrapper.find('.ai-panel__notice')
      expect(notice.exists()).toBe(true)
      expect(notice.text()).toContain('login.tooFrequent')
      expect(notice.text()).not.toContain('aiAssistant.genericError')
      wrapper.unmount()
    } finally {
      clearAiContext()
    }
  })

  it('报告诊断 1010：显示频控提示，而不是「操作失败」', async () => {
    const { runReportAnalysis, getAiContext } = await import('../../api/aiAssistant')
    vi.mocked(getAiContext).mockResolvedValueOnce({
      entityType: 'REPORT',
      entityId: 7,
      label: 'RPT-1',
      summary: { totalEmission: 100, scope1Emission: 60, scope2Emission: 40 },
    } as never)
    vi.mocked(runReportAnalysis).mockRejectedValueOnce({
      response: { status: 400, data: { code: 1010, message: '请求过于频繁，请稍后再试' } },
    })

    const wrapper = mountAs(ROLE.ENTERPRISE)
    await flushPromises()

    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    await (panel.vm as unknown as { analyseReport: () => Promise<void> }).analyseReport()
    await flushPromises()

    const errEl = wrapper.find('[data-testid="ai-error"]')
    expect(errEl.exists()).toBe(true)
    // 频控独立分态：不能落进 genericError（那一态渲染的正是「操作失败，请稍后重试」）
    expect(errEl.classes()).toContain('ai-error--rateLimited')
    expect(errEl.classes()).not.toContain('ai-error--genericError')
    expect(errEl.text()).toContain('login.tooFrequent')
    expect(errEl.text()).not.toContain('aiAssistant.genericError')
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

  /**
   * 回归（监管闭环出口缺失）：THIRD_PARTY 跑完推断、看到风险结论后，
   * 界面上只有一句「查看监管线索」，没有任何可追溯的提请依据。
   *
   * <p><b>缺陷形态</b>：监管不能生成线索（D-02：写权限仅 ADMIN，且
   * {@code POST /regulatory/findings/from-inference} 的路径含 {@code /findings}，
   * 会被 role-matrix 门禁的子串白名单静默豁免——所以更不能放宽授权）。
   * 但「不能写」不等于「无事可做」：监管的职责是**向管理员提请处置**。
   * 没有企业名称、结论、置信度、命中理由、推断时间与模型版本同屏可见，
   * 监管无法把这一屏当作提请凭证；也没有一句话说明线索入档由管理员执行，
   * 于是监管看到风险后既不能写、也不知道该找谁——闭环断在这里。</p>
   *
   * <p><b>本条锁的是「可追溯 + 职责边界 + 出口」三件事</b>，不锁样式。
   * 断言全部落在既有 i18n 键上（本文件 i18n mock 为 {@code t: key => key}），
   * 因此不需要新增词条就能表达「企业名称 / 结论 / 置信度 / 命中理由 /
   * 推断时间 / 模型版本 / 入档由管理员执行」。</p>
   */
  it('THIRD_PARTY + 命中风险：渲染可追溯的提请依据，并写明入档由管理员执行', async () => {
    const wrapper = await openInference(ROLE.THIRD_PARTY, {
      ...AT_RISK,
      verdict: 'at_risk',
      confidence: 0.7,
      riskFactors: ['credit_score_low'],
      inferredAt: '2026-12-01T10:00:00',
    })

    const voucher = wrapper.find('[data-testid="escalation-voucher"]')
    expect(voucher.exists(), '监管看到风险结论后必须有可追溯的提请凭证区块').toBe(true)

    const text = voucher.text()
    // ① 企业名称（来自企业候选，不是裸 ID）
    expect(text).toContain('monitor.colEnterpriseName')
    expect(text).toContain('Alpha Power')
    // ② 结论（后端权威 verdict 的本地化文案）
    expect(text).toContain('aiAssistant.complianceStatus')
    expect(text).toContain('aiAssistant.verdictAtRisk')
    // ③ 置信度（0-1 契约渲染成百分比，不能是 0.7%）
    expect(text).toContain('emissionData.confidence')
    expect(text).toContain('70.0%')
    // ④ 命中的 riskFactors
    expect(text).toContain('aiAssistant.riskFactors')
    expect(text).toContain('credit_score_low')
    // ⑤ 推断时间（服务端回传的推断时刻）
    expect(text).toContain('creditManage.colLastEvaluated')
    expect(text).toContain('2026-12-01 10:00:00')
    // ⑥ 模型版本
    expect(text).toContain('aiAssistant.modelVersion')
    expect(text).toContain('1.0.0')

    // ② 职责边界：线索入档由管理员执行（用既有词条拼出，不新增键）
    expect(text).toContain('aiAssistant.createFinding')
    expect(text).toContain('menu.admin')
    expect(text).toContain('monitor.findingBoundaryNote')

    // ② 出口：指向监管线索列表的入口仍在
    expect(wrapper.find('[data-testid="view-findings"]').exists()).toBe(true)
    // 写入口仍然不出现（D-02 不放宽）
    expect(wrapper.find('[data-testid="create-finding"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('THIRD_PARTY 提请依据：企业不在候选列表时回退显示企业ID，而不是空白', async () => {
    const wrapper = await openInference(ROLE.THIRD_PARTY, {
      ...AT_RISK,
      enterpriseId: 99,
      verdict: 'at_risk',
    })

    const voucher = wrapper.find('[data-testid="escalation-voucher"]')
    expect(voucher.exists()).toBe(true)
    // 名称缺失时显示 ID——凭证不能因为查不到名字就空着
    expect(voucher.text()).toContain('99')
    wrapper.unmount()
  })

  /**
   * 旧后端不返回 `inferredAt` 时，凭证的「推断时间」必须留空占位，
   * 不能拿渲染时刻顶替——那会把「页面打开时间」伪装成「推断时刻」，
   * 恰好摧毁这张凭证赖以成立的可追溯性。
   */
  it('THIRD_PARTY 提请依据：后端未回传 inferredAt 时不编造推断时间', async () => {
    const wrapper = await openInference(ROLE.THIRD_PARTY, {
      ...AT_RISK,
      verdict: 'at_risk',
    })

    const at = wrapper.find('[data-testid="voucher-inferred-at"]')
    expect(at.exists()).toBe(true)
    expect(at.text()).toBe('—')
    wrapper.unmount()
  })

  it('ADMIN + 命中风险：不渲染提请凭证（管理员直接生成线索，无需向自己提请）', async () => {
    const wrapper = await openInference(ROLE.ADMIN, { ...AT_RISK, verdict: 'at_risk' })

    expect(wrapper.find('[data-testid="escalation-voucher"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="create-finding"]').exists()).toBe(true)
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

  /**
   * 回归（结论字段互相矛盾）：结论行已按 verdict 收口，但同一结果块的
   * 「异常: ⚠」曾直接读原始 `isAnomaly`，于是 UI 会并排显示
   * 「合规状态: 合规」与「异常: ⚠」——三个字段来自不同模型、互相不一致时，
   * 用户看到的是一个自相矛盾的结论。
   *
   * <p><b>根因</b>：verdict 收口只覆盖了文字结论，没覆盖同一区块里的 ⚠ 标记。
   * 修法不是去掉 ⚠，而是让它与结论行同源：只有结论本身表明异常时才亮。</p>
   */
  it('verdict=compliant 但 isAnomaly=true（模型互不一致）：不同时展示「合规」与「⚠」', async () => {
    const wrapper = await openInference(ROLE.ADMIN, {
      ...AT_RISK,
      complianceStatus: 'compliant',
      isAnomaly: true,
      // 后端若按 InferenceVerdict.of 收口，此形态应为 anomalous；这里刻意模拟
      // 收口缺失 / 旧数据，界面必须自己不让两个结论并排。
      verdict: 'compliant',
    })

    const line = wrapper.find('[data-testid="inference-verdict"]')
    expect(line.text()).toContain('aiAssistant.verdictCompliant')
    // 同一结果块里不得出现 ⚠
    const result = wrapper.find('.ai-result')
    expect(result.text()).not.toContain('⚠')
    wrapper.unmount()
  })

  /**
   * 回归（结论字段互相矛盾 · 旧后端）：无 verdict 时结论行回落到
   * `complianceStatus=compliant`，而「异常: ⚠」来自 isAnomaly=true——
   * 同一屏两种结论。回落路径同样必须收口。
   */
  it('旧后端无 verdict、status=compliant 且 isAnomaly=true：不同时展示「compliant」与「⚠」', async () => {
    const wrapper = await openInference(ROLE.ADMIN, {
      ...AT_RISK,
      complianceStatus: 'compliant',
      isAnomaly: true,
      // 显式不带 verdict，模拟旧后端
      verdict: undefined,
    })

    const line = wrapper.find('[data-testid="inference-verdict"]')
    expect(line.text()).toContain('compliant')
    expect(wrapper.find('.ai-result').text()).not.toContain('⚠')
    wrapper.unmount()
  })

  /**
   * 不得过度隐藏：结论本就是 anomalous 时 ⚠ 必须保留——
   * 那一档的语义正是「分类合规但排放模式异常」，去掉 ⚠ 就丢了唯一可见的异常证据。
   */
  it('verdict=anomalous 时 ⚠ 仍保留（收口不等于抹掉异常证据）', async () => {
    const wrapper = await openInference(ROLE.ADMIN, {
      ...AT_RISK,
      complianceStatus: 'compliant',
      isAnomaly: true,
      verdict: 'anomalous',
    })

    const line = wrapper.find('[data-testid="inference-verdict"]')
    expect(line.text()).toContain('aiAssistant.verdictAnomalous')
    expect(wrapper.find('.ai-result').text()).toContain('⚠')
    wrapper.unmount()
  })

  /**
   * THIRD_PARTY 同样不得出现「合规 + ⚠」：监管看到这一屏是要拿去向管理员提请的，
   * 一张自相矛盾的单子无法作为处置依据。此例走 THIRD_PARTY 的模板分支，
   * 确保收口不是只修了 ADMIN 那一条渲染路径。
   *
   * <p><b>为什么不断言「无提请凭证 / 无写入口」</b>：后端
   * `RegulatoryFindingService#recordFromInference` 不读响应里的 verdict 字段，
   * 而是用 `InferenceVerdict.of(inference)` 从**原始字段**重算
   * （compliant + isAnomaly=true → anomalous → 命中风险）。前端 `isRiskHit`
   * 与它同口径，所以写入口/凭证仍按原始信号出现——本次只收口**展示**，
   * 不动写入口判据（改成依赖 verdict 会让旧后端整条写入口消失）。</p>
   */
  it('THIRD_PARTY：verdict=compliant 且 isAnomaly=true 时结果块内不出现 ⚠', async () => {
    const wrapper = await openInference(ROLE.THIRD_PARTY, {
      ...AT_RISK,
      complianceStatus: 'compliant',
      isAnomaly: true,
      verdict: 'compliant',
    })

    const line = wrapper.find('[data-testid="inference-verdict"]')
    expect(line.text()).toContain('aiAssistant.verdictCompliant')
    expect(wrapper.find('.ai-result').text()).not.toContain('⚠')
    // 写入口不在 THIRD_PARTY 出现（D-02 既有约束，不因本次改动放松）
    expect(wrapper.find('[data-testid="create-finding"]').exists()).toBe(false)
    wrapper.unmount()
  })

  // ==================== 结果真实性：默认值 / 降级语义 ====================

  /**
   * 回归（结果真实性 ①）：关键特征多数取默认值时（dataCompleteness=partial），
   * 结论不得与真实数据算出的结论长得一样。
   *
   * 缺陷形态：后端在默认值上仍返回 complianceStatus=at_risk，界面照常渲染
   * 「合规状态: 存在风险」并把徽标标成 model —— 一家几乎没有数据的企业
   * 看起来和被认真评估过的完全一样。
   */
  it('数据不全（dataCompleteness=partial）：结论显示「无法判定」，不标 model，并点名默认值特征', async () => {
    const wrapper = await openInference(ROLE.ADMIN, {
      ...AT_RISK,
      verdict: 'unknown',
      dataCompleteness: 'partial',
      defaultedFeatures: ['credit_score', 'emission_rating'],
    })

    const line = wrapper.find('[data-testid="inference-verdict"]')
    expect(line.text()).toContain('aiAssistant.verdictUnknown')
    // 原始 at_risk 不得作为结论展示
    expect(line.text()).not.toContain('at_risk')
    expect(line.text()).not.toContain('aiAssistant.verdictAtRisk')

    // 结论不成立 → 来源徽标必须是 insufficient_data，不能冒充模型产出
    const badge = wrapper.find('.ai-result [data-testid="ai-source-badge"]')
    expect(badge.attributes('data-source')).toBe('insufficient_data')

    // 点名缺哪几项（复用既有词条，不新增键）
    const note = wrapper.find('[data-testid="inference-defaulted-features"]')
    expect(note.exists()).toBe(true)
    expect(note.text()).toContain('creditManage.colScore')
    expect(note.text()).toContain('emissionData.colRating')

    // 后端不会为数据不全的推断落线索，前端也不得给写入口
    expect(wrapper.find('[data-testid="create-finding"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('数据不全但后端漏带 verdict 时，仍不得回落到 complianceStatus（界面自己兜底）', async () => {
    const wrapper = await openInference(ROLE.ADMIN, {
      ...AT_RISK,
      dataCompleteness: 'partial',
      defaultedFeatures: ['credit_score', 'emission_rating'],
    })

    const line = wrapper.find('[data-testid="inference-verdict"]')
    expect(line.text()).toContain('aiAssistant.verdictUnknown')
    expect(line.text()).not.toContain('at_risk')
    expect(wrapper.find('[data-testid="create-finding"]').exists()).toBe(false)
    wrapper.unmount()
  })

  /**
   * 回归（结果真实性 ③）：REQ-AI-03 的 6003 INSUFFICIENT_DATA 必须渲染成
   * 「数据不足」而不是通用失败，且与 3004（碳核算模块的数据缺失）分开——
   * 前者是 AI 能力没样本，后者是别的模块的参数/数据问题，混成一态会让监管
   * 去补错的数据。
   */
  it('企业推断 6003：渲染数据不足分态并带后端原因，而不是「操作失败」', async () => {
    const { getEnterpriseInference } = await import('../../api/aiAssistant')
    vi.mocked(getEnterpriseInference).mockRejectedValueOnce({
      response: {
        status: 400,
        data: { code: 6003, message: '该企业暂无已审核通过的碳排放报告，无法生成 AI 合规推理' },
      },
    } as never)

    const wrapper = await openInference(ROLE.THIRD_PARTY, {
      ...AT_RISK,
      modelVersion: 'fallback',
      complianceStatus: 'unknown',
    })

    const err = wrapper.find('[data-testid="ai-error"]')
    expect(err.classes()).toContain('ai-error--insufficientData')
    expect(err.classes()).not.toContain('ai-error--genericError')
    expect(err.text()).toContain('该企业暂无已审核通过的碳排放报告')
    wrapper.unmount()
  })

  /**
   * 3004 的语义只在**企业推断**这条路径上等价于 6003（旧后端兼容）：
   * 同一业务码在碳核算模块里表示「数据缺失 / 可用碳信用不足」，是另一回事。
   * 全局按码分流若把 3004 一律说成「AI 数据不足」，会让用户去补错的数据。
   */
  it('企业推断旧后端 3004（无权威报告）：按 AI 数据不足渲染，与 6003 同口径', async () => {
    const { getEnterpriseInference } = await import('../../api/aiAssistant')
    vi.mocked(getEnterpriseInference).mockRejectedValueOnce({
      response: {
        status: 400,
        data: { code: 3004, message: '该企业暂无已审核通过的碳排放报告，无法生成 AI 合规推理' },
      },
    } as never)

    const wrapper = await openInference(ROLE.THIRD_PARTY, {
      ...AT_RISK,
      modelVersion: 'fallback',
      complianceStatus: 'unknown',
    })

    const err = wrapper.find('[data-testid="ai-error"]')
    expect(err.classes()).toContain('ai-error--insufficientData')
    expect(err.classes()).not.toContain('ai-error--genericError')
    expect(err.text()).toContain('该企业暂无已审核通过的碳排放报告')
    wrapper.unmount()
  })

  it('其它 AI 能力上的 3004：不得被说成 AI 数据不足（那是碳核算模块的语义）', async () => {
    const { runReportAnalysis, getAiContext } = await import('../../api/aiAssistant')
    vi.mocked(getAiContext).mockResolvedValueOnce({
      entityType: 'REPORT',
      entityId: 7,
      label: 'RPT-1',
      summary: { totalEmission: 100 },
    } as never)
    vi.mocked(runReportAnalysis).mockRejectedValueOnce({
      response: { status: 400, data: { code: 3004, message: '可用碳信用不足' } },
    } as never)

    const wrapper = mountAs(ROLE.ENTERPRISE)
    await flushPromises()
    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    await (panel.vm as unknown as { analyseReport: () => Promise<void> }).analyseReport()
    await flushPromises()

    const err = wrapper.find('[data-testid="ai-error"]')
    expect(err.classes()).toContain('ai-error--genericError')
    expect(err.classes()).not.toContain('ai-error--insufficientData')
    expect(err.text()).toContain('可用碳信用不足')
    wrapper.unmount()
  })
})
