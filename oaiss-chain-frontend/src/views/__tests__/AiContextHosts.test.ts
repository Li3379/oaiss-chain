/**
 * 宿主页 → AI 上下文的接线契约（REQ-R3-02 / REQ-R3-03）。
 *
 * 用**真实** `useAiContext()`（不 mock）：这层测的正是「三页共享同一份上下文」，
 * mock 掉就等于把被测对象换成测试自己的替身。
 *
 * 触发方式一律走模板边界（表格事件 / 按钮点击），不调用 `<script setup>` 的内部函数——
 * 内部函数不是组件契约的一部分，改名就该让测试红。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, getActivePinia, setActivePinia } from 'pinia'
import { cloneVNode, h } from 'vue'

/* ==================== 依赖替身（三个页面共用一个文件） ==================== */

vi.mock('../../api/carbon', () => ({
  getMyReports: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  createReport: vi.fn(() => Promise.resolve()),
  updateReport: vi.fn(() => Promise.resolve()),
  deleteReport: vi.fn(() => Promise.resolve()),
  submitReport: vi.fn(() => Promise.resolve()),
  getReport: vi.fn(() => Promise.resolve(null)),
  getAiReportAnalysis: vi.fn(() => Promise.resolve(null)),
  reviewReport: vi.fn(() => Promise.resolve()),
}))

vi.mock('../../api/carbonTemplate', () => ({
  downloadTemplate: vi.fn(() => Promise.resolve(new Blob(['x']))),
  importTemplate: vi.fn(),
}))

vi.mock('../../api/signature', () => ({
  getKeyPair: vi.fn(() => Promise.resolve(null)),
  generateKeyPair: vi.fn(),
  deleteKeyPair: vi.fn(),
  signData: vi.fn(),
  verifySignature: vi.fn(),
}))

vi.mock('../../api/file', () => ({
  uploadFile: vi.fn(() => Promise.resolve({})),
  getPresignedUrl: vi.fn(() => Promise.resolve('')),
  downloadFile: vi.fn(),
  deleteFile: vi.fn(),
  batchDeleteFiles: vi.fn(),
  getFileInfo: vi.fn(),
  fileExists: vi.fn(),
  getPresignedUploadUrl: vi.fn(),
  listFiles: vi.fn(),
  batchUploadFiles: vi.fn(),
}))

vi.mock('../../api/auction', () => ({
  submitBuyOrder: vi.fn(() => Promise.resolve({})),
  submitSellOrder: vi.fn(() => Promise.resolve({})),
  getAuctionOrders: vi.fn(() => Promise.resolve({ items: [], total: 0, page: 1, size: 10, totalPages: 0 })),
  getMyOrders: vi.fn(() => Promise.resolve({ items: [], total: 0, page: 1, size: 10, totalPages: 0 })),
  getMatchResults: vi.fn(() => Promise.resolve({ items: [], total: 0, page: 1, size: 10, totalPages: 0 })),
  getProcurementAdvice: vi.fn(() => Promise.resolve({})),
}))

vi.mock('../../api/carbonCoin', () => ({
  getMyAccount: vi.fn(() => Promise.resolve(null)),
}))

vi.mock('../../api/enterprise', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../api/enterprise')>()
  return {
    ...actual,
    getEnterpriseInfo: vi.fn(() => Promise.resolve(null)),
    getMyEnterpriseAdmission: vi.fn(() => Promise.resolve([])),
    searchEnterprises: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  }
})

vi.mock('../../api/reviewer', () => ({
  getPendingReports: vi.fn(() => Promise.resolve({ items: [], total: 0, page: 0, size: 10, totalPages: 0 })),
  getReviewHistory: vi.fn(() => Promise.resolve({ items: [], total: 0, page: 0, size: 10, totalPages: 0 })),
  getMyReviewerQualification: vi.fn(() => Promise.resolve([])),
  getReviewerInfo: vi.fn(() => Promise.resolve(null)),
  getStatistics: vi.fn(() => Promise.resolve(null)),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as Record<string, unknown>)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import TradingMarket from '../enterprise/TradingMarket.vue'
import AuditList from '../auditor/AuditList.vue'
import CarbonUpload from '../enterprise/CarbonUpload.vue'
import ReviewHistory from '../auditor/ReviewHistory.vue'
import CarbonReportDetail from '../enterprise/CarbonReportDetail.vue'
import { routeLocationKey } from 'vue-router'
import { useAiContext } from '../../composables/useAiContext'
import { getAuctionOrders, getMatchResults, getMyOrders } from '../../api/auction'
import { getPendingReports, getReviewHistory } from '../../api/reviewer'
import { getMyReports, getReport } from '../../api/carbon'
import { useCertificateStatus } from '../../composables/useCertificateStatus'
import i18n from '../../i18n'

/* ==================== Element Plus 最小替身 ==================== */

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /></div>' },
  'el-breadcrumb': { template: '<div><slot /></div>' },
  'el-breadcrumb-item': { template: '<span><slot /></span>' },
  'el-form': { template: '<form @submit.prevent><slot /></form>', methods: { validate: () => Promise.resolve(true), resetFields() {} } },
  'el-form-item': { template: '<div><slot /></div>', props: ['label', 'prop'] },
  'el-input': {
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
    props: ['modelValue', 'type', 'placeholder', 'clearable', 'rows', 'min', 'step'],
    emits: ['update:modelValue'],
  },
  'el-input-number': {
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
    props: ['modelValue', 'min', 'max', 'step', 'precision', 'controls', 'placeholder', 'ariaLabel'],
    emits: ['update:modelValue'],
  },
  'el-button': {
    template: '<button :disabled="loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'size', 'loading', 'link', 'plain', 'disabled'],
    emits: ['click'],
  },
  // 表格替身：按 data 逐行渲染，并把 row 注入每个列的作用域插槽，
  // 这样才能点到行内按钮、也能从测试侧触发 selection-change / row-dblclick。
  'el-table': {
    name: 'ElTable',
    props: { data: { type: Array, default: () => [] }, border: {}, emptyText: {}, loading: {} },
    emits: ['selection-change', 'row-dblclick', 'row-click'],
    setup(
      props: { data?: Record<string, unknown>[] },
      { slots, emit }: { slots: Record<string, (() => any[]) | undefined>; emit: (e: string, v: unknown) => void },
    ) {
      return () =>
        h('table', { class: 'el-table' }, [
          h(
            'tbody',
            (props.data ?? []).map((row) =>
              h(
                'tr',
                {
                  class: 'el-table-row',
                  onDblclick: () => emit('row-dblclick', row),
                  onClick: () => emit('row-click', row),
                },
                (slots.default?.() ?? []).map((column: any) => h('td', cloneVNode(column, { row }))),
              ),
            ),
          ),
        ])
    },
  },
  'el-table-column': {
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip', 'row', 'type'],
    setup(
      props: { prop?: string; row?: Record<string, unknown> },
      { slots }: { slots: Record<string, ((scope: { row: Record<string, unknown> }) => any) | undefined> },
    ) {
      return () =>
        slots.default?.({ row: props.row ?? {} }) ??
        (props.prop ? String(props.row?.[props.prop] ?? '') : '')
    },
  },
  'el-tag': { template: '<span><slot /></span>', props: ['type', 'size', 'effect'] },
  'el-checkbox': { template: '<span><slot /></span>', props: ['modelValue', 'ariaLabel'], emits: ['change'] },
  'el-radio-group': { template: '<div><slot /></div>', props: ['modelValue'], emits: ['update:modelValue'] },
  'el-radio-button': { template: '<span><slot /></span>', props: ['value'] },
  'el-radio': { template: '<label><slot /></label>', props: ['label', 'value'] },
  'el-tooltip': { template: '<span><slot /></span>', props: ['content', 'placement', 'effect', 'disabled'] },
  'el-alert': { template: '<div class="el-alert">{{ title }}</div>', props: ['title', 'description', 'type', 'closable', 'showIcon'] },
  'el-space': { template: '<div><slot /></div>', props: ['size'] },
  'el-pagination': {
    template: '<div class="el-pagination" />',
    props: ['currentPage', 'pageSize', 'background', 'pageSizes', 'layout', 'total'],
    emits: ['size-change', 'current-change', 'update:current-page', 'update:page-size'],
  },
  'el-dialog': {
    template: '<div class="el-dialog" v-if="modelValue"><slot /><slot name="footer" /></div>',
    props: ['modelValue', 'title', 'width', 'destroyOnClose'],
    emits: ['update:modelValue'],
  },
  'el-drawer': {
    template: '<div class="el-drawer" v-if="modelValue"><slot /></div>',
    props: ['modelValue', 'title', 'direction', 'size', 'appendToBody'],
    emits: ['update:modelValue'],
  },
  'el-tabs': {
    name: 'ElTabs',
    template: '<div class="el-tabs"><slot /></div>',
    props: ['modelValue'],
    emits: ['update:modelValue', 'tab-change'],
  },
  'el-tab-pane': { template: '<div><slot /></div>', props: ['label', 'name'] },
  'el-select': {
    template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><slot /></select>',
    props: ['modelValue', 'placeholder', 'style', 'filterable', 'loading'],
    emits: ['update:modelValue'],
  },
  'el-option': { template: '<option :value="value"><slot /></option>', props: ['label', 'value'] },
  'el-upload': { template: '<div><slot /></div>', props: ['autoUpload', 'showFileList', 'accept', 'disabled', 'onChange'] },
  'el-dropdown': { template: '<div><slot /><slot name="dropdown" /></div>', props: ['trigger'] },
  'el-dropdown-menu': { template: '<div><slot /></div>' },
  'el-dropdown-item': { template: '<div><slot /></div>', props: ['command'] },
  'el-icon': { template: '<i><slot /></i>' },
  'el-empty': { template: '<div />', props: ['description'] },
  // 面板与悬浮球不是本文件被测对象（各自有专测），stub 掉避免网络与抽屉噪音。
  AiAssistantPanel: true,
}

/* ==================== 夹具 ==================== */

const orderRow = {
  id: 77,
  orderNo: 'AUC-077',
  userId: 7,
  direction: 1,
  directionText: 'BUY',
  quantity: 10,
  price: 88,
  matchedQuantity: 0,
  remainingQuantity: 10,
  status: 0,
  statusText: 'Pending',
  settlementPrice: 0,
  matchedAt: '',
  createdAt: '2026-05-31T08:00:00',
}

const pendingReport = {
  id: 42,
  reportNo: 'RPT-042',
  enterpriseId: 5,
  enterpriseName: '',
  accountingPeriod: '2026-Q1',
  title: 'Emission Report',
  reportType: 1,
  emissionData: '{}',
  totalEmission: 78,
  scope1Emission: 20,
  scope2Emission: 30,
  scope3Emission: 28,
  calculationMethod: 'GB/T',
  status: 1,
  statusText: 'Submitted',
  reviewerId: null,
  reviewerName: '',
  reviewComment: '',
  reviewedAt: '',
  signatureData: '',
  blockchainTxHash: '',
  onChainAt: '',
  attachments: '',
  createdAt: '2026-05-31T09:00:00',
  updatedAt: '2026-05-31T09:30:00',
  signatureValid: true,
}

const { context, clearAiContext } = useAiContext()

/**
 * pinia 实例在 beforeEach 里重建；组件必须与测试共用同一个实例，
 * 否则 store.role 写入的是另一个 store。
 */
function mountHost(component: unknown) {
  return mount(component as never, {
    global: {
      plugins: [getActivePinia()!],
      stubs,
    },
  }) as ReturnType<typeof mount>
}

beforeEach(() => {
  vi.clearAllMocks()
  setActivePinia(createPinia())
  clearAiContext()
  useCertificateStatus().resetAdmission()

  vi.mocked(getAuctionOrders).mockResolvedValue({
    items: [orderRow],
    total: 1,
    page: 1,
    size: 10,
    totalPages: 1,
  } as never)
  vi.mocked(getMyOrders).mockResolvedValue({ items: [], total: 0, page: 1, size: 10, totalPages: 0 } as never)
  vi.mocked(getMatchResults).mockResolvedValue({ items: [], total: 0, page: 1, size: 10, totalPages: 0 } as never)
  vi.mocked(getPendingReports).mockResolvedValue({
    items: [pendingReport],
    total: 1,
    page: 0,
    size: 10,
    totalPages: 1,
  } as never)
  vi.mocked(getMyReports).mockResolvedValue({ items: [pendingReport], total: 1 } as never)
})

afterEach(() => {
  clearAiContext()
})

describe('AI 上下文接线契约', () => {
  it('TradingMarket 选中单条挂单后写入 AUCTION_ORDER 上下文', async () => {
    const wrapper = mountHost(TradingMarket)
    await flushPromises()

    wrapper.findComponent({ name: 'ElTable' }).vm.$emit('selection-change', [orderRow])
    await flushPromises()

    expect(context.value).toEqual({
      page: 'trading-market',
      entityType: 'AUCTION_ORDER',
      entityId: 77,
    })
    wrapper.unmount()
  })

  it('TradingMarket 选中两条及以上时清空上下文', async () => {
    const wrapper = mountHost(TradingMarket)
    await flushPromises()

    const table = wrapper.findComponent({ name: 'ElTable' })
    table.vm.$emit('selection-change', [orderRow])
    await flushPromises()
    expect(context.value).not.toBeNull()

    table.vm.$emit('selection-change', [orderRow, { ...orderRow, id: 78 }])
    await flushPromises()

    expect(context.value).toBeNull()
    wrapper.unmount()
  })

  it('TradingMarket 切换到 match tab 后清空上下文', async () => {
    const wrapper = mountHost(TradingMarket)
    await flushPromises()

    wrapper.findComponent({ name: 'ElTable' }).vm.$emit('selection-change', [orderRow])
    await flushPromises()
    expect(context.value).not.toBeNull()

    const tabs = wrapper.findComponent({ name: 'ElTabs' })
    tabs.vm.$emit('update:modelValue', 'match')
    tabs.vm.$emit('tab-change', 'match')
    await flushPromises()

    expect(context.value).toBeNull()
    wrapper.unmount()
  })

  it('AuditList 打开审核弹窗写入 REPORT 上下文，关闭后清空', async () => {
    const wrapper = mountHost(AuditList)
    await flushPromises()

    const reviewButton = wrapper
      .findAll('button')
      .find((btn) => btn.text() === i18n.global.t('auditList.reviewAction'))
    expect(reviewButton, '审核按钮应已渲染').toBeTruthy()
    await reviewButton!.trigger('click')
    await flushPromises()

    expect(context.value).toEqual({
      page: 'audit-list',
      entityType: 'REPORT',
      entityId: 42,
    })

    const cancelButton = wrapper
      .findAll('button')
      .find((btn) => btn.text() === i18n.global.t('common.cancel'))
    expect(cancelButton, '关闭按钮应已渲染').toBeTruthy()
    await cancelButton!.trigger('click')
    await flushPromises()

    expect(context.value).toBeNull()
    wrapper.unmount()
  })

  it('CarbonUpload 双击行写 REPORT 上下文，卸载后清空', async () => {
    const wrapper = mountHost(CarbonUpload)
    await flushPromises()

    wrapper.findComponent({ name: 'ElTable' }).vm.$emit('row-dblclick', pendingReport)
    await flushPromises()

    expect(context.value).toEqual({
      page: 'carbon-upload',
      entityType: 'REPORT',
      entityId: 42,
    })

    wrapper.unmount()
    expect(context.value).toBeNull()
  })

  it('ReviewHistory 单击行写 REPORT 上下文，卸载后清空', async () => {
    vi.mocked(getReviewHistory).mockResolvedValue({
      items: [pendingReport],
      total: 1,
      page: 0,
      size: 10,
      totalPages: 1,
    } as never)

    const wrapper = mountHost(ReviewHistory)
    await flushPromises()

    const rows = wrapper.findAll('tr.el-table-row')
    expect(rows.length, '历史行应已渲染').toBeGreaterThan(0)
    await rows[0].trigger('click')
    await flushPromises()

    expect(context.value).toEqual({
      page: 'review-history',
      entityType: 'REPORT',
      entityId: 42,
    })

    wrapper.unmount()
    expect(context.value).toBeNull()
  })

  it('CarbonReportDetail 报告加载成功后按 id 写 REPORT 上下文', async () => {
    vi.mocked(getReport).mockResolvedValue(pendingReport as never)

    // 本页的实体主键来自路由参数，必须覆盖全局 stub 的 routeLocationKey 才能构出有效 id。
    const wrapper = mount(CarbonReportDetail as never, {
      global: {
        plugins: [getActivePinia()!],
        stubs,
        provide: {
          [routeLocationKey]: {
            path: '/enterprise/carbon/reports/42',
            fullPath: '/enterprise/carbon/reports/42',
            params: { id: '42' },
            query: {},
            hash: '',
            name: 'EnterpriseCarbonReportDetail',
            meta: {},
            matched: [],
          },
        },
      },
    }) as ReturnType<typeof mount>
    await flushPromises()

    expect(getReport).toHaveBeenCalledWith(42)
    expect(context.value).toEqual({
      page: 'carbon-report-detail',
      entityType: 'REPORT',
      entityId: 42,
    })

    wrapper.unmount()
    expect(context.value).toBeNull()
  })

  it('CarbonReportDetail 报告不存在时不写入上下文', async () => {
    vi.mocked(getReport).mockResolvedValue(null as never)

    const wrapper = mount(CarbonReportDetail as never, {
      global: {
        plugins: [getActivePinia()!],
        stubs,
        provide: {
          [routeLocationKey]: {
            path: '/enterprise/carbon/reports/999',
            fullPath: '/enterprise/carbon/reports/999',
            params: { id: '999' },
            query: {},
            hash: '',
            name: 'EnterpriseCarbonReportDetail',
            meta: {},
            matched: [],
          },
        },
      },
    }) as ReturnType<typeof mount>
    await flushPromises()

    expect(context.value).toBeNull()
    wrapper.unmount()
  })

  it('useAiContext 是模块级单例：两处调用拿到同一个 ref', () => {
    const first = useAiContext()
    const second = useAiContext()

    expect(first.context).toBe(second.context)
  })
})
