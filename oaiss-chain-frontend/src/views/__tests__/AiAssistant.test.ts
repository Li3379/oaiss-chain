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

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: routeQuery.value }),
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
})
