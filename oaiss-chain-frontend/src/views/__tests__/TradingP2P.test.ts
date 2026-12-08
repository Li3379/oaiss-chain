import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ref } from 'vue'

const mockAdmitted = ref(true)
const mockBlockReason = ref<string | null>(null)

vi.mock('vue-i18n', () => ({
  useI18n: () => ({
    t: (key: string) => key,
    locale: ref('zh-CN'),
  }),
}))

vi.mock('../../composables/useCertificateStatus', () => ({
  useCertificateStatus: vi.fn(() => ({
    admitted: mockAdmitted,
    blockReason: mockBlockReason,
  })),
}))

vi.mock('../../api/trade', () => ({
  getMyTrades: vi.fn(() => Promise.resolve({ items: [], total: 0, page: 0, size: 10, totalPages: 0 })),
  createP2PTrade: vi.fn(() => Promise.resolve()),
  cancelTrade: vi.fn(() => Promise.resolve()),
  confirmTrade: vi.fn(() => Promise.resolve()),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import TradingP2P from '../enterprise/TradingP2P.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import { getMyTrades, confirmTrade } from '../../api/trade'
import { ElMessage, ElMessageBox } from 'element-plus'

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /></div>' },
  'el-breadcrumb': { template: '<div class="el-breadcrumb"><slot /></div>' },
  'el-breadcrumb-item': { template: '<span class="el-breadcrumb-item"><slot /></span>' },
  'el-tooltip': {
    template: '<div class="el-tooltip" :data-content="content" :data-disabled="disabled"><slot /></div>',
    props: ['content', 'disabled', 'placement'],
  },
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
    template: '<button :disabled="loading || disabled" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'size', 'loading', 'link', 'plain', 'disabled'],
    emits: ['click'],
  },
  'el-table': {
    template: '<table><slot /><slot :row="data[0] || {}" :$index="0" /><slot name="append" /></table>',
    props: ['data', 'border', 'emptyText'],
  },
  'el-table-column': {
    template: '<td><slot :row="row ?? {}" :$index="0" /></td>',
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip', 'row'],
  },
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type'] },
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
}

function mountComponent() {
  return mount(TradingP2P, {
    global: {
      plugins: [createPinia()],
      stubs,
    },
  })
}

describe('TradingP2P.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    // 逐用例恢复默认实现：某个用例换了 mock 实现，不能泄漏给下一个用例
    vi.mocked(getMyTrades).mockImplementation(
      (() => Promise.resolve({ items: [], total: 0, page: 0, size: 10, totalPages: 0 })) as never,
    )
    setActivePinia(createPinia())
    mockAdmitted.value = true
    mockBlockReason.value = null
  })

  it('loads p2p trades from backend on mount', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(getMyTrades).toHaveBeenCalledWith({
      pageNum: 1,
      pageSize: 10,
      tradeType: 2,
      tradeNo: undefined,
      keyword: undefined,
      identity: undefined,
    })

    wrapper.unmount()
  })

  it('passes keyword, trade number and identity filters to backend', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    vi.mocked(getMyTrades).mockClear()

    const inputs = wrapper.findAll('input')
    await inputs[0].setValue('Buyer Co')
    await inputs[1].setValue('TRX-42')
    await wrapper.find('select').setValue('buyer')
    await wrapper.find('button').trigger('click')
    await flushPromises()

    expect(getMyTrades).toHaveBeenLastCalledWith({
      pageNum: 1,
      pageSize: 10,
      tradeType: 2,
      tradeNo: 'TRX-42',
      keyword: 'Buyer Co',
      identity: 'buyer',
    })

    wrapper.unmount()
  })

  /**
   * E2 回归（筛选即时生效）：改筛选条件不需要再点「查询」。
   *
   * 缺陷现场：三个筛选条件唯一的生效闸门是「查询」按钮，没有 @change /
   * @keyup.enter / watch。用户把对手方改成「北京***集团」后列表纹丝不动，
   * 会以为筛选是死控件。这里断言「回车即发请求」，且参数里带上新关键词。
   */
  it('E2: applies the keyword filter immediately on Enter without pressing the search button', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    vi.mocked(getMyTrades).mockClear()

    const keywordInput = wrapper.findAll('input')[0]
    await keywordInput.setValue('北京***集团')
    await keywordInput.trigger('keyup', { key: 'Enter' })
    await flushPromises()

    expect(getMyTrades).toHaveBeenCalledTimes(1)
    expect(getMyTrades).toHaveBeenLastCalledWith({
      pageNum: 1,
      pageSize: 10,
      tradeType: 2,
      tradeNo: undefined,
      keyword: '北京***集团',
      identity: undefined,
    })

    wrapper.unmount()
  })

  /**
   * E2 回归（同参不再重发）：首屏已用同一组参数取过一次，
   * 再点「查询」不应发出逐字节相同的第二个请求。
   */
  it('E2: does not resend the request when query parameters are unchanged', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    expect(getMyTrades).toHaveBeenCalledTimes(1)
    vi.mocked(getMyTrades).mockClear()

    await wrapper.find('button').trigger('click')
    await flushPromises()

    expect(getMyTrades).not.toHaveBeenCalled()

    wrapper.unmount()
  })

  /**
   * 同参去重的边界：去重只能挡「上一次已成功取回同一组参数」。
   * 请求失败后参数并没有真的拿到手，用户再点「查询」必须真的重试。
   */
  it('E2: still retries the same parameters after a failed load', async () => {
    vi.mocked(getMyTrades).mockRejectedValueOnce(new Error('network error'))

    const wrapper = mountComponent()
    await flushPromises()
    expect(getMyTrades).toHaveBeenCalledTimes(1)

    await wrapper.find('button').trigger('click')
    await flushPromises()

    expect(getMyTrades).toHaveBeenCalledTimes(2)

    wrapper.unmount()
  })

  /**
   * E2 回归（骨架只在首屏）：统计条骨架是「首屏还没有数字」的占位。
   * 换筛选条件时数值就在眼前，再闪一次骨架看起来就像整页刷新。
   *
   * 断言 StatStrip 的 loading 入参：true 才会渲染骨架，比匹配骨架的私有类名更贴近契约。
   */
  it('E2: shows the stat skeleton only on the first load, not on later filter changes', async () => {
    // 用可控的 pending 队列把请求卡在「加载中」，直接观察统计条的 loading 入参。
    // 不用 mockImplementationOnce：一旦被测代码少发一次请求，未消费的排队实现会
    // 泄漏到后续用例（表现为别的用例因错误的原因失败）。
    const pending: Array<() => void> = []
    vi.mocked(getMyTrades).mockImplementation((() => new Promise((resolve) => {
      pending.push(() => resolve({ items: [], total: 0, page: 0, size: 10, totalPages: 0 }))
    })) as never)

    try {
      const wrapper = mountComponent()
      await flushPromises()

      const statStrip = () => wrapper.findComponent(StatStrip)
      expect(statStrip().props('loading')).toBe(true)

      pending[0]()
      await flushPromises()
      expect(statStrip().props('loading')).toBe(false)

      const keywordInput = wrapper.findAll('input')[0]
      await keywordInput.setValue('绿能')
      await keywordInput.trigger('keyup', { key: 'Enter' })
      await flushPromises()

      // 第二轮仍在加载中：表格遮罩可以出现，但统计条不该再退回骨架
      expect(getMyTrades).toHaveBeenCalledTimes(2)
      expect(statStrip().props('loading')).toBe(false)

      pending[1]?.()
      await flushPromises()

      wrapper.unmount()
    } finally {
      vi.mocked(getMyTrades).mockImplementation(
        (() => Promise.resolve({ items: [], total: 0, page: 0, size: 10, totalPages: 0 })) as never,
      )
    }
  })

  it('shows an error message when the query fails', async () => {
    vi.mocked(getMyTrades).mockRejectedValueOnce(new Error('network error'))

    const wrapper = mountComponent()
    await flushPromises()

    expect(ElMessage.error).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('renders returned trade data', async () => {
    vi.mocked(getMyTrades).mockResolvedValueOnce({
      items: [{
        id: 1,
        tradeNo: 'TRX-1',
        tradeType: 2,
        tradeTypeText: 'P2P',
        sellerId: 1,
        sellerName: 'Seller',
        buyerId: 2,
        buyerName: 'Buyer',
        quantity: 50,
        unitPrice: 10,
        totalAmount: 500,
        reportId: 0,
        status: 0,
        statusText: 'Pending',
        remark: '',
        blockchainTxHash: '',
        completedAt: '',
        createdAt: '2026-05-31 12:00:00',
      }],
      total: 1,
      page: 0,
      size: 10,
      totalPages: 1,
    })

    const wrapper = mountComponent()
    await flushPromises()

    expect(getMyTrades).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('blocks trade confirmation with warning when enterprise admission is invalid', async () => {
    mockAdmitted.value = false
    mockBlockReason.value = null

    const trade = {
      id: 1,
      tradeNo: 'TRX-1',
      tradeType: 2,
      sellerId: 1,
      sellerName: 'Seller',
      buyerId: 2,
      buyerName: 'Buyer',
      quantity: 50,
      unitPrice: 10,
      totalAmount: 500,
      reportId: 0,
      status: 0,
      statusText: 'Pending',
      tradeTypeText: 'P2P',
      remark: '',
      blockchainTxHash: '',
      completedAt: '',
      createdAt: '2026-05-31 12:00:00',
    }

    vi.mocked(getMyTrades).mockResolvedValueOnce({
      items: [trade],
      total: 1,
      page: 0,
      size: 10,
      totalPages: 1,
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      admitted: boolean
      onConfirmTrade: (row: typeof trade) => Promise<void>
    }
    expect(vm.admitted).toBe(false)

    await vm.onConfirmTrade(trade)
    expect(ElMessage.warning).toHaveBeenCalledWith('tradingP2P.confirmAdmissionBlocked')
    expect(confirmTrade).not.toHaveBeenCalled()

    wrapper.unmount()
  })

  it('allows trade confirmation when enterprise admission is valid', async () => {
    mockAdmitted.value = true
    mockBlockReason.value = null

    const trade = {
      id: 1,
      tradeNo: 'TRX-1',
      tradeType: 2,
      sellerId: 1,
      sellerName: 'Seller',
      buyerId: 2,
      buyerName: 'Buyer',
      quantity: 50,
      unitPrice: 10,
      totalAmount: 500,
      reportId: 0,
      status: 0,
      statusText: 'Pending',
      tradeTypeText: 'P2P',
      remark: '',
      blockchainTxHash: '',
      completedAt: '',
      createdAt: '2026-05-31 12:00:00',
    }

    vi.mocked(getMyTrades).mockResolvedValueOnce({
      items: [trade],
      total: 1,
      page: 0,
      size: 10,
      totalPages: 1,
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      admitted: boolean
      onConfirmTrade: (row: typeof trade) => Promise<void>
    }
    expect(vm.admitted).toBe(true)

    await vm.onConfirmTrade(trade)
    expect(ElMessageBox.confirm).toHaveBeenCalled()
    expect(confirmTrade).toHaveBeenCalledWith(1)
    expect(ElMessage.success).toHaveBeenCalledWith('tradingP2P.confirmSuccess')

    wrapper.unmount()
  })
})
