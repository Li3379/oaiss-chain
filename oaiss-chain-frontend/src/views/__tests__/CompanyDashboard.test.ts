import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ref } from 'vue'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

vi.mock('vue-i18n', () => ({
  useI18n: () => ({ t: (key: string) => key, locale: ref('zh-CN') }),
}))

const pushMock = vi.fn()
vi.mock('vue-router', () => ({
  useRouter: () => ({ push: pushMock, replace: vi.fn() }),
  useRoute: () => ({ query: {}, path: '/enterprise/company/dashboard' }),
}))

vi.mock('../../api/carbon', () => ({
  getMyReports: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  getMyTodoCount: vi.fn(() => Promise.resolve({ count: 0, draftCount: 0, rejectedCount: 0 })),
}))

vi.mock('../../api/trade', () => ({
  getMyTrades: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
}))

vi.mock('../../api/credit', () => ({
  getMyScore: vi.fn(() => Promise.resolve({ score: 0, level: '' })),
}))

vi.mock('../../api/carbonCoin', () => ({
  getMyAccount: vi.fn(() => Promise.resolve({ balance: 0 })),
}))

vi.mock('../../api/enterprise', () => ({
  getQuotaInfo: vi.fn(() => Promise.resolve({ totalQuota: 0 })),
  getMyEnterpriseAdmission: vi.fn(() => Promise.resolve([])),
}))

vi.mock('../../utils/echarts', () => ({
  default: {
    init: vi.fn(() => ({
      setOption: vi.fn(),
      resize: vi.fn(),
      dispose: vi.fn(),
    })),
    graphic: {
      LinearGradient: vi.fn(function LinearGradient() {
        return {}
      }),
    },
  },
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import CompanyDashboard from '../enterprise/CompanyDashboard.vue'
import { getMyReports, getMyTodoCount } from '../../api/carbon'
import { getMyTrades } from '../../api/trade'
import { getMyScore } from '../../api/credit'
import { getMyAccount } from '../../api/carbonCoin'
import { getMyEnterpriseAdmission, getQuotaInfo } from '../../api/enterprise'
import { ElMessage } from 'element-plus'
import echarts from '../../utils/echarts'

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /></div>' },
  'el-breadcrumb': { template: '<div class="el-breadcrumb"><slot /></div>' },
  'el-breadcrumb-item': { template: '<span class="el-breadcrumb-item"><slot /></span>' },
  'el-form': {
    template: '<form @submit.prevent><slot /></form>',
    methods: {
      validate() { return Promise.resolve(true) },
      resetFields() {},
    },
  },
  'el-form-item': { template: '<div class="el-form-item"><slot /></div>', props: ['label', 'prop'] },
  'el-input': {
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
    props: ['modelValue', 'type', 'placeholder', 'showPassword', 'clearable', 'rows'],
    emits: ['update:modelValue'],
  },
  'el-button': {
    template: '<button :disabled="loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'size', 'loading', 'link', 'plain'],
    emits: ['click'],
  },
  'el-table': {
    template: '<table><slot /><slot name="append" /></table>',
    props: ['data', 'border', 'emptyText'],
  },
  'el-table-column': {
    template: '<td><slot :row="{}" :$index="0" /></td>',
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip'],
  },
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type'] },
  'el-icon': { template: '<i class="el-icon"><slot /></i>' },
  'el-alert': { template: '<div class="el-alert"><slot /></div>', props: ['title', 'description', 'type', 'showIcon', 'closable'] },
  'el-space': { template: '<div class="el-space"><slot /></div>' },
  'el-pagination': {
    template: '<div class="el-pagination"></div>',
    props: ['currentPage', 'pageSize', 'background', 'pageSizes', 'layout', 'total'],
    emits: ['size-change', 'current-change', 'update:current-page', 'update:page-size'],
  },
  'el-dialog': {
    template: '<div class="el-dialog" v-if="modelValue"><slot /><slot name="footer" /></div>',
    props: ['modelValue', 'title', 'width', 'destroyOnClose'],
    emits: ['update:modelValue'],
  },
  'el-select': {
    template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><slot /></select>',
    props: ['modelValue', 'placeholder', 'style', 'clearable'],
    emits: ['update:modelValue'],
  },
  'el-option': {
    template: '<option :value="value"><slot /></option>',
    props: ['label', 'value'],
  },
  'el-radio-group': {
    template: '<div class="el-radio-group"><slot /></div>',
    props: ['modelValue'],
    emits: ['update:modelValue'],
  },
  'el-radio-button': {
    template: '<button class="el-radio-button"><slot /></button>',
    props: ['label'],
  },
  'el-skeleton': { template: '<div class="el-skeleton"></div>', props: ['rows', 'animated'] },
}

function mountComponent() {
  return mount(CompanyDashboard, {
    global: {
      plugins: [createPinia()],
      stubs,
    },
  })
}

describe('CompanyDashboard.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
    pushMock.mockClear()
  })

  it('renders the dashboard shell', () => {
    const wrapper = mountComponent()
    expect(wrapper.exists()).toBe(true)
    wrapper.unmount()
  })

  it('calls dashboard APIs on mount', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    expect(getMyReports).toHaveBeenCalledWith({ pageNum: 1, pageSize: 100 })
    expect(getMyTrades).toHaveBeenCalledWith({ pageNum: 1, pageSize: 100 })
    expect(getMyScore).toHaveBeenCalled()
    expect(getMyAccount).toHaveBeenCalled()
    expect(getQuotaInfo).toHaveBeenCalled()
    expect(getMyTodoCount).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('shows an error message when report loading fails', async () => {
    vi.mocked(getMyReports).mockRejectedValueOnce(new Error('network error'))
    const wrapper = mountComponent()
    await flushPromises()
    expect(ElMessage.error).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('shows chart containers after loading finishes', async () => {
    vi.mocked(getMyReports).mockResolvedValueOnce({
      items: [{
        reportNo: 'RPT-001',
        reportType: 1,
        accountingPeriod: '2026-Q1',
        scope1Emission: 10,
        scope2Emission: 20,
        scope3Emission: 5,
        totalEmission: 35,
      }],
      total: 1,
    } as never)
    vi.mocked(getMyTrades).mockResolvedValueOnce({
      items: [{
        reportId: 11,
        quantity: 8,
        totalAmount: 100,
        createdAt: '2026-05-22T00:00:00Z',
      }] as never,
      total: 1,
    } as never)
    vi.mocked(getMyScore).mockResolvedValueOnce({ score: 88 } as never)
    vi.mocked(getMyAccount).mockResolvedValueOnce({ balance: 12 } as never)
    vi.mocked(getQuotaInfo).mockResolvedValueOnce({ totalQuota: 50 } as never)

    const wrapper = mountComponent()
    await flushPromises()

    expect(wrapper.findAll('.chart-box')).toHaveLength(6)
    wrapper.unmount()
  })

  it('builds chart data from real fields without synthetic ratio slices', async () => {
    const initMock = vi.mocked(echarts.init)
    const chartInstance = {
      setOption: vi.fn(),
      resize: vi.fn(),
      dispose: vi.fn(),
    }
    vi.mocked(initMock).mockReturnValue(chartInstance as never)

    vi.mocked(getMyReports).mockResolvedValueOnce({
      items: [{
        id: 11,
        reportNo: 'CR-001',
        reportType: 1,
        accountingPeriod: '2026-05',
        createdAt: '2026-05-01T00:00:00Z',
        scope1Emission: 10,
        scope2Emission: 20,
        scope3Emission: 5,
        totalEmission: 35,
      }],
      total: 1,
    } as never)
    vi.mocked(getMyTrades).mockResolvedValueOnce({
      items: [{
        reportId: 11,
        quantity: 8,
        totalAmount: 100,
        createdAt: '2026-05-22T00:00:00Z',
      }] as never,
      total: 1,
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    const options = chartInstance.setOption.mock.calls.map((call) => call[0])
    const emissionPieOption = options.find((option) => option.title?.text === 'companyDashboard.chartEmissionPie')
    const tradePieOption = options.find((option) => option.title?.text === 'companyDashboard.chartTransactionPie')

    expect(emissionPieOption.series[0].data).toEqual([
      { name: 'companyDashboard.pieGasEmission', value: 10 },
      { name: 'companyDashboard.pieWaterEmission', value: 20 },
      { name: 'companyDashboard.pieSolidEmission', value: 5 },
      { name: 'companyDashboard.pieRatedEmission', value: 35 },
    ])
    expect(tradePieOption.series[0].data).toEqual([
      { name: 'companyDashboard.pieTransactionExpense', value: 100 },
      { name: 'companyDashboard.pieTradeQuantity', value: 8 },
    ])
    wrapper.unmount()
  })

  it('filters charts by real asset identifiers instead of fallback asset numbers', async () => {
    const initMock = vi.mocked(echarts.init)
    const chartInstance = {
      setOption: vi.fn(),
      resize: vi.fn(),
      dispose: vi.fn(),
    }
    vi.mocked(initMock).mockReturnValue(chartInstance as never)

    vi.mocked(getMyReports).mockResolvedValueOnce({
      items: [
        {
          id: 11,
          reportNo: 'CR-001',
          reportType: 1,
          accountingPeriod: '2026-05',
          createdAt: '2026-05-01T00:00:00Z',
          scope1Emission: 10,
          scope2Emission: 20,
          scope3Emission: 5,
          totalEmission: 35,
        },
        {
          id: 12,
          reportNo: 'CR-002',
          reportType: 2,
          accountingPeriod: '2026-05',
          createdAt: '2026-05-02T00:00:00Z',
          scope1Emission: 30,
          scope2Emission: 10,
          scope3Emission: 0,
          totalEmission: 40,
        },
      ],
      total: 2,
    } as never)
    vi.mocked(getMyTrades).mockResolvedValueOnce({
      items: [
        {
          reportId: 11,
          quantity: 8,
          totalAmount: 100,
          createdAt: '2026-05-22T00:00:00Z',
        },
        {
          reportId: 12,
          quantity: 5,
          totalAmount: 60,
          createdAt: '2026-05-23T00:00:00Z',
        },
      ] as never,
      total: 2,
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    const inputs = wrapper.findAll('input')
    await inputs[0].setValue('CR-001')
    // 工作台三张卡片各有动作按钮，搜索按钮不再是第一个 button——按文案定位
    const searchButton = wrapper.findAll('button').find((b) => b.text() === 'common.search')
    expect(searchButton).toBeTruthy()
    await searchButton!.trigger('click')
    await flushPromises()

    const options = chartInstance.setOption.mock.calls.map((call) => call[0])
    const latestTradePie = options.filter((option) => option.title?.text === 'companyDashboard.chartTransactionPie').at(-1)

    expect(latestTradePie.series[0].data).toEqual([
      { name: 'companyDashboard.pieTransactionExpense', value: 100 },
      { name: 'companyDashboard.pieTradeQuantity', value: 8 },
    ])
    expect(ElMessage.success).toHaveBeenCalledWith('companyDashboard.filterCompleteN')
    wrapper.unmount()
  })

  // ==================== 工作台：三数字 + 三动作（D-16-01） ====================

  /** 读取某个工作台卡片的数值文本（按 data-key 定位，不依赖渲染顺序） */
  function cardValue(wrapper: ReturnType<typeof mountComponent>, key: string): string {
    const card = wrapper.find(`.workbench-card[data-key="${key}"]`)
    return card.exists() ? card.find('.workbench-card__value').text() : ''
  }

  it('renders exactly three workbench cards with the three actions', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const cards = wrapper.findAll('.workbench-card')
    expect(cards).toHaveLength(3)
    expect(cards.map((c) => c.find('.workbench-card__label').text())).toEqual([
      'workbench.cardEmission',
      'workbench.cardTodo',
      'workbench.cardAssets',
    ])
    // 每张卡都有自己的动作按钮（不是塞在页头）
    cards.forEach((card) => {
      expect(card.find('.workbench-card__action').exists()).toBe(true)
    })
    wrapper.unmount()
  })

  it('card ① shows totalEmission of the most recently created report', async () => {
    vi.mocked(getMyReports).mockResolvedValueOnce({
      items: [
        // 期间更新但创建更早 → 不是「本期」
        { id: 1, reportNo: 'R-OLD', createdAt: '2026-01-01T00:00:00Z', accountingPeriod: '2026-Q4', totalEmission: 111 },
        // 创建最新 → 本期
        { id: 2, reportNo: 'R-NEW', createdAt: '2026-06-01T00:00:00Z', accountingPeriod: '2026-Q1', totalEmission: 42.5 },
        { id: 3, reportNo: 'R-MID', createdAt: '2026-03-01T00:00:00Z', accountingPeriod: '2026-Q2', totalEmission: 77 },
      ],
      total: 3,
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    expect(cardValue(wrapper, 'emission')).toBe('42.5')
    wrapper.unmount()
  })

  it('card ① shows an em dash (not 0) when there are no reports', async () => {
    vi.mocked(getMyReports).mockResolvedValueOnce({ items: [], total: 0 } as never)

    const wrapper = mountComponent()
    await flushPromises()

    expect(cardValue(wrapper, 'emission')).toBe('—')
    wrapper.unmount()
  })

  it('card ② renders the server-provided todo count', async () => {
    vi.mocked(getMyTodoCount).mockResolvedValueOnce({ count: 3, draftCount: 2, rejectedCount: 1 } as never)

    const wrapper = mountComponent()
    await flushPromises()

    expect(cardValue(wrapper, 'todo')).toBe('3')
    expect(wrapper.text()).toContain('workbench.todoDelta')
    wrapper.unmount()
  })

  it('card ② shows an em dash (never 0) when the todo request fails', async () => {
    vi.mocked(getMyTodoCount).mockRejectedValueOnce(new Error('500'))

    const wrapper = mountComponent()
    await flushPromises()

    expect(cardValue(wrapper, 'todo')).toBe('—')
    expect(cardValue(wrapper, 'todo')).not.toBe('0')
    wrapper.unmount()
  })

  it('card ③ shows an em dash (never 0) when the carbon coin balance fails to load', async () => {
    vi.mocked(getMyAccount).mockRejectedValueOnce(new Error('network error'))

    const wrapper = mountComponent()
    await flushPromises()

    expect(cardValue(wrapper, 'assets')).toBe('—')
    expect(cardValue(wrapper, 'assets')).not.toBe('0')
    wrapper.unmount()
  })

  it('secondary stats show an em dash when quota / credit / admission fail to load', async () => {
    vi.mocked(getQuotaInfo).mockRejectedValueOnce(new Error('500'))
    vi.mocked(getMyScore).mockRejectedValueOnce(new Error('500'))
    vi.mocked(getMyEnterpriseAdmission).mockRejectedValueOnce(new Error('500'))

    const wrapper = mountComponent()
    await flushPromises()

    const stats = wrapper.findAll('.pen-stat')
    expect(stats).toHaveLength(3)
    stats.forEach((stat) => expect(stat.find('.pen-stat__value').text()).toBe('—'))
    // 准入失败必须与「确实未签发」区分：卡片下方给出失败原因，而不是「尚未获得准入证书」
    expect(stats[2].find('.pen-stat__delta').text()).toBe('companyDashboard.loadAdmissionFailed')
    wrapper.unmount()
  })

  it('card ③ renders the carbon coin balance from getMyAccount', async () => {
    vi.mocked(getMyAccount).mockResolvedValueOnce({ balance: 1234 } as never)

    const wrapper = mountComponent()
    await flushPromises()

    expect(cardValue(wrapper, 'assets')).toBe('1,234')
    wrapper.unmount()
  })

  it('pushes the three documented destinations from the card actions', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const actions = wrapper.findAll('.workbench-card__action')
    expect(actions).toHaveLength(3)

    await actions[0].trigger('click')
    await actions[1].trigger('click')
    await actions[2].trigger('click')

    expect(pushMock).toHaveBeenNthCalledWith(1, '/enterprise/carbon/upload')
    expect(pushMock).toHaveBeenNthCalledWith(2, {
      path: '/enterprise/carbon/upload',
      query: { status: 'draft,rejected' },
    })
    expect(pushMock).toHaveBeenNthCalledWith(3, '/enterprise/trading/market')
    wrapper.unmount()
  })

  it('relabels the todo action when there is nothing pending', async () => {
    vi.mocked(getMyTodoCount).mockResolvedValueOnce({ count: 0, draftCount: 0, rejectedCount: 0 } as never)

    const wrapper = mountComponent()
    await flushPromises()

    const todoCard = wrapper.findAll('.workbench-card')[1]
    expect(todoCard.find('.workbench-card__action').text()).toBe('workbench.btnReviewRecords')
    wrapper.unmount()
  })

  // ==================== 次要区：图表降级而非删除 ====================

  it('keeps all six chart containers below the three workbench cards', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(wrapper.findAll('.chart-box')).toHaveLength(6)

    // DOM 顺序：三数字卡容器必须先于任一图表面板
    const html = wrapper.html()
    expect(html.indexOf('workbench-cards')).toBeGreaterThan(-1)
    expect(html.indexOf('workbench-cards')).toBeLessThan(html.indexOf('chart-grid'))
    wrapper.unmount()
  })

  it('no longer renders the fabricated credit grade or hardcoded score in the template', () => {
    const source = readFileSync(
      resolve(__dirname, '../enterprise/CompanyDashboard.vue'),
      'utf8',
    )
    // 只断言模板段：注释里允许提及这两个历史值（说明为何移除）
    const template = source.slice(source.indexOf('<template>'), source.indexOf('<style'))
    expect(template).not.toContain('AAA')
    expect(template).not.toContain('85分')
    expect(template).not.toContain('AI EXECUTIVE BRIEFING')
  })
})
