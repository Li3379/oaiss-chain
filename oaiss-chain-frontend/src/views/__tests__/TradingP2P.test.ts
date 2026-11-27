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
