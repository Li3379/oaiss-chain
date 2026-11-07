// script-setup 组件不把绑定暴露进 vm 类型；测试断言用 any 视图访问。
// 注意：行首勿用 "(wrapper.vm as any)"——与上行 await 组合会触发 ASI 解析陷阱。
function vmOf(w: { vm: unknown }): Record<string, any> {
  return w.vm as Record<string, any>
}

import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, getActivePinia, setActivePinia } from 'pinia'

const mockReplace = vi.fn()
const mockRoute: { query: Record<string, unknown>; path: string } = {
  query: {},
  path: '/enterprise/trading/market',
}

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<Record<string, unknown>>()
  return {
    ...actual,
    useRouter: vi.fn(() => ({ push: vi.fn(), replace: mockReplace })),
    useRoute: vi.fn(() => mockRoute),
  }
})

// 准入证书门禁：默认返回有效证书，个别用例改为空列表以验证禁用态
vi.mock('../../api/enterprise', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../api/enterprise')>()
  return {
    ...actual,
    getMyEnterpriseAdmission: vi.fn(() => Promise.resolve([{
      id: 1,
      enterpriseId: 1,
      certificateNo: 'EA-20260101-000001',
      issuedDate: '2026-01-01',
      expiryDate: '2099-12-31',
      status: 1,
      createdAt: '2026-01-01T00:00:00',
      updatedAt: '2026-01-01T00:00:00',
    }])),
    getEnterpriseInfo: vi.fn(() => Promise.resolve({ carbonTradable: 38000 })),
  }
})

// 工厂是全量替换：ProcurementAdviceResponse 六个字段必须齐全，漏字段会让 type-check 红
vi.mock('../../api/auction', () => ({
  submitBuyOrder: vi.fn(),
  submitSellOrder: vi.fn(),
  getAuctionOrders: vi.fn(),
  getMyOrders: vi.fn(),
  getMatchResults: vi.fn(),
  cancelAuctionOrder: vi.fn(),
  amendAuctionOrder: vi.fn(),
  getProcurementAdvice: vi.fn(() => Promise.resolve({
    shortfall_tons: 0,
    risk_level: 'LOW',
    estimated_cost: 0,
    advice: 'stub advice',
    action_items: [],
    model_used: 'DualCarbon-Optimizer-v1.0',
  })),
}))

vi.mock('../../api/carbon', () => ({
  getMyReports: vi.fn(() => Promise.resolve({ items: [], total: 0, page: 1, size: 100, totalPages: 0 })),
}))

vi.mock('../../api/carbonCoin', () => ({
  getMyAccount: vi.fn(() => Promise.resolve({ balance: 1000 })),
}))

vi.mock('../../api/marketPrediction', () => ({
  getMarketPrice: vi.fn(),
  getMarketTrend: vi.fn(),
  getSupplyDemand: vi.fn(),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import TradingMarket from '../enterprise/TradingMarket.vue'
import {
  amendAuctionOrder,
  cancelAuctionOrder,
  getAuctionOrders,
  getMatchResults,
  getMyOrders,
  getProcurementAdvice,
  submitBuyOrder,
  submitSellOrder,
} from '../../api/auction'
import { getMyReports } from '../../api/carbon'
import { getMarketPrice } from '../../api/marketPrediction'
import { getEnterpriseInfo, getMyEnterpriseAdmission } from '../../api/enterprise'
import { useCertificateStatus } from '../../composables/useCertificateStatus'
import { ElMessage, ElMessageBox } from 'element-plus'

const orderRows = [
  {
    id: 1,
    orderNo: 'AUC-001',
    userId: 7,
    direction: 1,
    directionText: 'BUY',
    quantity: 10,
    price: 88,
    matchedQuantity: 2,
    remainingQuantity: 8,
    status: 0,
    statusText: 'Pending',
    settlementPrice: 0,
    matchedAt: '2026-05-31T08:30:00',
    createdAt: '2026-05-31T08:00:00',
  },
]

const myOrderRows = [
  {
    ...orderRows[0],
    id: 2,
    orderNo: 'AUC-MY-001',
  },
]

const matchingRows = [
  {
    id: 11,
    matchNo: 'MATCH-001',
    buyOrderId: 100,
    sellOrderId: 101,
    buyerId: 7,
    sellerId: 9,
    buyerName: 'Buyer Co',
    sellerName: 'Seller Co',
    matchedQuantity: 6,
    settlementPrice: 90,
    totalAmount: 540,
    status: 1,
    statusText: 'Matched',
    transactionId: 5001,
    settledAt: '2026-05-31T09:00:00',
    createdAt: '2026-05-31T08:50:00',
  },
]

/** 当年权威报告 fixture：APPROVED 1200 + ON_CHAIN 800 = 2000 */
function authoritativeReports(year = new Date().getFullYear()) {
  return [
    {
      id: 101,
      accountingPeriod: `${year}-Q1`,
      status: 3,
      totalEmission: 1200,
    },
    {
      id: 102,
      accountingPeriod: `${year}-Q2`,
      status: 5,
      totalEmission: 800,
    },
  ]
}

function pageOf(items: unknown[]) {
  return { items, total: items.length, page: 1, size: 100, totalPages: 1 }
}

function modelForecast() {
  return {
    forecastDates: ['2026-05-22', '2026-05-23'],
    forecastPrices: [88.5, 89.1],
    lowerBound: [80.2, 81.0],
    upperBound: [96.8, 97.4],
    trend: 'up',
    modelVersion: '1.0.0',
  }
}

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
    props: ['modelValue', 'type', 'placeholder', 'showPassword', 'clearable', 'rows', 'min', 'step'],
    emits: ['update:modelValue'],
  },
  'el-button': {
    template: '<button :disabled="loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'size', 'loading', 'link', 'plain', 'icon'],
    emits: ['click'],
  },
  'el-table': {
    template: '<table><slot /></table>',
    props: ['data', 'border', 'emptyText', 'loading'],
    emits: ['selection-change'],
  },
  'el-table-column': {
    template: '<td><slot :row="row" :$index="0" /></td>',
    props: ['type', 'prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip'],
    data() {
      return { row: orderRows[0] }
    },
  },
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type'] },
  'el-tooltip': { template: '<div><slot /></div>', props: ['disabled', 'content', 'placement'] },
  'el-icon': { template: '<i><slot /></i>' },
  'el-alert': { template: '<div class="el-alert"><slot /></div>', props: ['title', 'description', 'type', 'showIcon', 'closable'] },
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
    template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', Number($event.target.value))"><slot /></select>',
    props: ['modelValue', 'placeholder', 'style'],
    emits: ['update:modelValue'],
  },
  'el-option': {
    template: '<option :value="value"><slot /></option>',
    props: ['label', 'value'],
  },
  'el-tabs': {
    template: '<div class="el-tabs"><slot /></div>',
    props: ['modelValue'],
    emits: ['tab-change', 'update:modelValue'],
  },
  'el-tab-pane': {
    template: '<div class="el-tab-pane"></div>',
    props: ['label', 'name'],
  },
}

function mountComponent() {
  // 复用 setActivePinia 的那个实例，否则组件读到的 store 与测试写入的不同
  return mount(TradingMarket, {
    global: {
      plugins: [getActivePinia()!],
      stubs,
    },
  })
}

describe('TradingMarket.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
    // composable 是模块级单例，用例之间必须清空，否则状态串场
    useCertificateStatus().resetAdmission()

    mockRoute.query = {}
    mockRoute.path = '/enterprise/trading/market'

    // clearAllMocks 不清实现：上一用例的 mockResolvedValue 会串场，必须显式复位
    vi.mocked(getMyEnterpriseAdmission).mockResolvedValue([{
      id: 1,
      enterpriseId: 1,
      certificateNo: 'EA-20260101-000001',
      issuedDate: '2026-01-01',
      expiryDate: '2099-12-31',
      status: 1,
      createdAt: '2026-01-01T00:00:00',
      updatedAt: '2026-01-01T00:00:00',
    }] as never)
    vi.mocked(getAuctionOrders).mockResolvedValue(pageOf(orderRows) as never)
    vi.mocked(getMyOrders).mockResolvedValue(pageOf(myOrderRows) as never)
    vi.mocked(getMatchResults).mockResolvedValue(pageOf(matchingRows) as never)
    vi.mocked(submitBuyOrder).mockResolvedValue(orderRows[0] as never)
    vi.mocked(submitSellOrder).mockResolvedValue({ ...orderRows[0], direction: 2, directionText: 'SELL' } as never)
    // clearAllMocks 不清实现：不复位会让撤单调用返回 undefined 并抛错
    vi.mocked(cancelAuctionOrder).mockResolvedValue({ ...orderRows[0], status: 3, statusText: 'Cancelled' } as never)
    vi.mocked(amendAuctionOrder).mockResolvedValue({
      ...orderRows[0],
      id: 2,
      quantity: 8,
      price: 90,
      orderNo: 'AUC-AMEND-001',
    } as never)
    vi.mocked(getMarketPrice).mockResolvedValue(modelForecast() as never)
    vi.mocked(getMyReports).mockResolvedValue(pageOf(authoritativeReports()) as never)
    vi.mocked(getEnterpriseInfo).mockResolvedValue({ carbonTradable: 38000 } as never)
    vi.mocked(getProcurementAdvice).mockResolvedValue({
      shortfall_tons: 0,
      risk_level: 'LOW',
      estimated_cost: 0,
      advice: 'stub advice',
      action_items: [],
      model_used: 'DualCarbon-Optimizer-v1.0',
    } as never)
  })

  // ---------- 既有 8 条（保持绿） ----------

  it('loads auction orders on mount using the paged backend contract', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(getAuctionOrders).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10 })
    expect(vmOf(wrapper).tableData).toEqual(orderRows)
    expect(vmOf(wrapper).total).toBe(1)
    expect(wrapper.find('.table-tip').text()).toContain('1')

    wrapper.unmount()
  })

  it('correctly displays total in table-tip instead of selectedRows.length (C-1 defect fix)', async () => {
    vi.mocked(getAuctionOrders).mockResolvedValueOnce({
      items: orderRows,
      total: 42,
      page: 1,
      size: 10,
      totalPages: 5,
    } as never)
    const wrapper = mountComponent()
    await flushPromises()

    expect(vmOf(wrapper).total).toBe(42)
    expect(vmOf(wrapper).selectedRows).toEqual([])
    const tip = wrapper.find('.table-tip')
    expect(tip.exists()).toBe(true)
    expect(tip.text()).toContain('42')
    expect(tip.text()).not.toContain('共 0 条')

    wrapper.unmount()
  })

  it('switches to my orders and matched results using the correct backend endpoints', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vmOf(wrapper).activeTab = 'my'
    await vmOf(wrapper).onTabChange()
    await flushPromises()
    expect(getMyOrders).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10 })
    expect(vmOf(wrapper).tableData).toEqual(myOrderRows)

    vmOf(wrapper).activeTab = 'match'
    await vmOf(wrapper).onTabChange()
    await flushPromises()
    expect(getMatchResults).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10 })
    expect(vmOf(wrapper).matchData).toEqual(matchingRows)
    expect(vmOf(wrapper).matchTotal).toBe(1)

    wrapper.unmount()
  })

  it('submits a buy order and refreshes the backend list', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vmOf(wrapper).formRef = {
      validate: vi.fn(() => Promise.resolve(true)),
    }
    vmOf(wrapper).formModel.direction = 1
    vmOf(wrapper).formModel.quantity = '12.5'
    vmOf(wrapper).formModel.price = '87.6'

    await vmOf(wrapper).onSave()
    await flushPromises()

    expect(submitBuyOrder).toHaveBeenCalledWith({
      direction: 1,
      quantity: 12.5,
      price: 87.6,
    })
    expect(ElMessage.success).toHaveBeenCalledWith(expect.stringContaining('买单提交成功'))
    expect(getAuctionOrders).toHaveBeenCalledTimes(2)

    wrapper.unmount()
  })

  it('submits a sell order when the form direction is sell', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vmOf(wrapper).formRef = {
      validate: vi.fn(() => Promise.resolve(true)),
    }
    vmOf(wrapper).formModel.direction = 2
    vmOf(wrapper).formModel.quantity = '6'
    vmOf(wrapper).formModel.price = '99'

    await vmOf(wrapper).onSave()
    await flushPromises()

    expect(submitSellOrder).toHaveBeenCalledWith({
      direction: 2,
      quantity: 6,
      price: 99,
    })
    expect(ElMessage.success).toHaveBeenCalledWith(expect.stringContaining('卖单提交成功'))

    wrapper.unmount()
  })

  it('shows an error when loading auction orders fails', async () => {
    vi.mocked(getAuctionOrders).mockRejectedValueOnce(new Error('network error'))

    const wrapper = mountComponent()
    await flushPromises()

    expect(ElMessage.error).toHaveBeenCalledWith('获取数据失败')
    expect(vmOf(wrapper).tableData).toEqual([])
    expect(vmOf(wrapper).total).toBe(0)

    wrapper.unmount()
  })

  it('无有效准入证书时禁用「发起挂单」按钮', async () => {
    vi.mocked(getMyEnterpriseAdmission).mockResolvedValue([] as never)

    const wrapper = mountComponent()
    await flushPromises()
    // 触发证书状态拉取
    await vmOf(wrapper).refreshAdmission?.()
    await flushPromises()

    const btn = wrapper.find('[data-testid="market-create-order"]')
    expect(btn.exists()).toBe(true)
    expect(btn.attributes('disabled')).toBeDefined()

    wrapper.unmount()
  })

  it('无有效准入证书时点击挂单入口会被前置拦截，不打开弹窗', async () => {
    vi.mocked(getMyEnterpriseAdmission).mockResolvedValue([] as never)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).refreshAdmission?.()
    await flushPromises()

    vmOf(wrapper).openAddDialog()
    await flushPromises()

    // 拦截：弹窗不打开，且给出原因提示
    expect(vmOf(wrapper).dialogVisible).toBe(false)
    expect(ElMessage.warning).toHaveBeenCalled()

    wrapper.unmount()
  })

  // ---------- AI 参考价（真实预测） ----------

  it('loads the AI reference price from getMarketPrice and uses the suggested mid', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(getMarketPrice).toHaveBeenCalledWith(30)
    expect(vmOf(wrapper).aiReferencePrice).toBe('88.5')

    wrapper.unmount()
  })

  it('keeps the reference price empty and shows a dash when the forecast is degraded', async () => {
    vi.mocked(getMarketPrice).mockResolvedValueOnce({
      ...modelForecast(),
      modelVersion: 'fallback',
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    expect(vmOf(wrapper).aiReferencePrice).toBe('')
    // 模板里统计条第三项直接渲染 value，这里从 DOM 断言真实占位符
    const aiStat = wrapper.findAll('.pen-stat__value')
    expect(aiStat.some((node) => node.text() === '—')).toBe(true)

    // 无参考价时 payload 不带 current_market_price
    expect(getProcurementAdvice).toHaveBeenCalled()
    const payload = vi.mocked(getProcurementAdvice).mock.calls[0][0]
    expect(payload).not.toHaveProperty('current_market_price')

    wrapper.unmount()
  })

  // ---------- D-07：真实采购输入 ----------

  it('sends current_emission from authoritative reports and current_quota from carbonTradable', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(getMyReports).toHaveBeenCalledWith({ pageNum: 1, pageSize: 100 })
    expect(getProcurementAdvice).toHaveBeenCalledTimes(1)
    const payload = vi.mocked(getProcurementAdvice).mock.calls[0][0]
    expect(payload.current_emission).toBe(2000)
    expect(payload.current_quota).toBe(38000)
    expect(payload.current_market_price).toBe(88.5)

    wrapper.unmount()
  })

  it('does not call the advice API and renders the insufficient-input notice when there are no reports', async () => {
    vi.mocked(getMyReports).mockResolvedValueOnce(pageOf([]) as never)

    const wrapper = mountComponent()
    await flushPromises()

    expect(getProcurementAdvice).not.toHaveBeenCalled()
    const notice = wrapper.find('[data-testid="advice-input-unavailable"]')
    expect(notice.exists()).toBe(true)
    expect(notice.text()).toBe('输入不足：缺少本企业当年权威状态报告排放量或可用配额，无法生成采购建议。请先完成报告审核上链或核对配额数据。')

    wrapper.unmount()
  })

  it('does not call the advice API when carbonTradable is missing', async () => {
    vi.mocked(getEnterpriseInfo).mockResolvedValueOnce({ carbonTradable: null } as never)

    const wrapper = mountComponent()
    await flushPromises()

    expect(getProcurementAdvice).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="advice-input-unavailable"]').exists()).toBe(true)

    wrapper.unmount()
  })

  it('still calls the advice API when carbonTradable is 0 (a legitimate exhausted quota)', async () => {
    vi.mocked(getEnterpriseInfo).mockResolvedValue({ carbonTradable: 0 } as never)

    const wrapper = mountComponent()
    await flushPromises()

    expect(getProcurementAdvice).toHaveBeenCalledTimes(1)
    expect(vi.mocked(getProcurementAdvice).mock.calls[0][0].current_quota).toBe(0)

    wrapper.unmount()
  })

  // ---------- query 预填 ----------

  it('prefills the form after openAddDialog (so resetForm does not wipe it)', async () => {
    mockRoute.query = { price: '88.5', quantity: '12', direction: '1' }

    const wrapper = mountComponent()
    await flushPromises()

    expect(vmOf(wrapper).dialogVisible).toBe(true)
    expect(vmOf(wrapper).formModel.price).toBe('88.5')
    expect(vmOf(wrapper).formModel.quantity).toBe('12')
    expect(vmOf(wrapper).formModel.direction).toBe(1)

    wrapper.unmount()
  })

  it('blocks prefill with an admission warning when the certificate is invalid', async () => {
    vi.mocked(getMyEnterpriseAdmission).mockResolvedValue([] as never)
    mockRoute.query = { price: '88.5', quantity: '12', direction: '1' }

    const wrapper = mountComponent()
    await flushPromises()

    expect(vmOf(wrapper).dialogVisible).toBe(false)
    expect(ElMessage.warning).toHaveBeenCalled()
    // 保留 query，便于补证后刷新即用
    expect(mockReplace).not.toHaveBeenCalled()

    wrapper.unmount()
  })

  it('strips the consumed keys from the query after prefill', async () => {
    mockRoute.query = { price: '88.5', quantity: '12', direction: '1', keep: 'yes' }

    const wrapper = mountComponent()
    await flushPromises()

    expect(mockReplace).toHaveBeenCalledWith({
      path: '/enterprise/trading/market',
      query: { keep: 'yes' },
    })

    wrapper.unmount()
  })

  it('ignores illegal query values (no dialog, no assignment, no replace)', async () => {
    mockRoute.query = { price: 'abc', quantity: '-3', direction: '7' }

    const wrapper = mountComponent()
    await flushPromises()

    expect(vmOf(wrapper).dialogVisible).toBe(false)
    expect(vmOf(wrapper).formModel.price).toBe('')
    expect(vmOf(wrapper).formModel.quantity).toBe('')
    expect(vmOf(wrapper).formModel.direction).toBeNull()
    expect(mockReplace).not.toHaveBeenCalled()

    wrapper.unmount()
  })

  // ---------- D-01：撤单入口 ----------

  it('canCancelOrder 只允许 status 0/1', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const canCancelOrder = vmOf(wrapper).canCancelOrder
    expect(canCancelOrder(0)).toBe(true)
    expect(canCancelOrder(1)).toBe(true)
    expect(canCancelOrder(2)).toBe(false)
    expect(canCancelOrder(3)).toBe(false)

    wrapper.unmount()
  })

  it('挂单表格渲染撤单按钮（status=0 可撤）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const btn = wrapper.find('[data-testid="cancel-order-1"]')
    expect(btn.exists()).toBe(true)
    expect(btn.text()).toContain('撤单')

    wrapper.unmount()
  })

  it('onCancelOrder 确认后调用 cancelAuctionOrder 并刷新列表', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const before = vi.mocked(getAuctionOrders).mock.calls.length
    vi.mocked(ElMessageBox.confirm).mockResolvedValueOnce('confirm' as never)

    await vmOf(wrapper).onCancelOrder(orderRows[0])
    await flushPromises()

    expect(cancelAuctionOrder).toHaveBeenCalledWith(1)
    expect(ElMessage.success).toHaveBeenCalled()
    expect(vi.mocked(getAuctionOrders).mock.calls.length).toBe(before + 1)

    wrapper.unmount()
  })

  it('取消确认时不发请求、不弹错误提示', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vi.mocked(ElMessageBox.confirm).mockRejectedValueOnce('cancel')

    await vmOf(wrapper).onCancelOrder(orderRows[0])
    await flushPromises()

    expect(cancelAuctionOrder).not.toHaveBeenCalled()
    expect(ElMessage.error).not.toHaveBeenCalled()

    wrapper.unmount()
  })

  // ---------- D-02：改单入口 ----------

  it('canAmendOrder 只允许 status 0/1', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const canAmendOrder = vmOf(wrapper).canAmendOrder
    expect(canAmendOrder(0)).toBe(true)
    expect(canAmendOrder(1)).toBe(true)
    expect(canAmendOrder(2)).toBe(false)
    expect(canAmendOrder(3)).toBe(false)

    wrapper.unmount()
  })

  it('openAmendDialog 预填剩余量并锁定方向', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    await vmOf(wrapper).openAmendDialog(orderRows[0])
    await flushPromises()

    // fixture: remainingQuantity=8 / quantity=10 / price=88 / direction=1
    // 预填剩余量而非原始量：改单只解冻剩余部分，预填含已成交部分会必然余额不足
    expect(vmOf(wrapper).formModel.quantity).toBe('8')
    expect(vmOf(wrapper).formModel.price).toBe('88')
    expect(vmOf(wrapper).formModel.direction).toBe(1)
    expect(vmOf(wrapper).amendingId).toBe(1)
    expect(vmOf(wrapper).dialogVisible).toBe(true)

    wrapper.unmount()
  })

  it('改单提交走 amendAuctionOrder 而不是 submitBuyOrder', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    await vmOf(wrapper).openAmendDialog(orderRows[0])
    await flushPromises()

    vmOf(wrapper).formRef = {
      validate: vi.fn(() => Promise.resolve(true)),
    }
    vmOf(wrapper).formModel.price = '90'

    await vmOf(wrapper).onSave()
    await flushPromises()

    expect(amendAuctionOrder).toHaveBeenCalledWith(1, {
      direction: 1,
      quantity: 8,
      price: 90,
    })
    expect(submitBuyOrder).not.toHaveBeenCalled()
    expect(submitSellOrder).not.toHaveBeenCalled()
    expect(ElMessage.success).toHaveBeenCalledWith(expect.stringContaining('已修改'))

    wrapper.unmount()
  })

  it('关闭弹窗后复位 amendingId，下一次新建不会被误当成改单', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    await vmOf(wrapper).openAmendDialog(orderRows[0])
    await flushPromises()
    expect(vmOf(wrapper).amendingId).toBe(1)

    vmOf(wrapper).onCancelDialog()
    await flushPromises()

    expect(vmOf(wrapper).amendingId).toBeNull()
    expect(vmOf(wrapper).dialogVisible).toBe(false)

    wrapper.unmount()
  })
})
