import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

function vmOf(w: { vm: unknown }): Record<string, any> {
  return w.vm as Record<string, any>
}

const routerMocks = vi.hoisted(() => ({
  push: vi.fn(() => Promise.resolve()),
  replace: vi.fn((loc: { query?: Record<string, string> }) => {
    if (routerMocks.route && loc && 'query' in loc) {
      routerMocks.route.query = { ...(loc.query || {}) }
    }
    return Promise.resolve()
  }),
  route: null as { query: Record<string, string> } | null,
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const { reactive } = await import('vue')
  const route = reactive<{ query: Record<string, string> }>({ query: {} })
  routerMocks.route = route
  return {
    ...actual,
    useRoute: () => route,
    useRouter: () => ({
      push: routerMocks.push,
      replace: routerMocks.replace,
    }),
  }
})

vi.mock('../../api/admin', () => ({
  getChainReconciliation: vi.fn(() => Promise.resolve({
    entityType: 'REPORT',
    checkedGlobal: 1,
    checkedPage: 1,
    matched: 1,
    missingOnChain: 0,
    contentMismatch: 0,
    insufficientData: 0,
    historicalV1: 0,
    unverifiable: 0,
    historicalMock: 0,
    total: 1,
    filteredTotal: 1,
    // 只含「已上链」的行——与真实后端一致（无哈希的行根本不进对账）
    details: [
      {
        reportId: 1,
        reportNo: 'CR-1',
        entityType: 'REPORT',
        dbTxHash: '0xcr1',
        chainTxHash: '0xcr1',
        dbTotalEmission: '100.00',
        chainTotalEmission: '100.00',
        txHashVerified: true,
        status: 'MATCHED',
        mismatchFields: [],
        reason: null,
      },
    ],
  })),
  getDeadLetters: vi.fn(() => Promise.resolve({
    items: [{
      id: 5,
      messageId: 'm-5',
      aggregateType: 'REPORT',
      aggregateId: 7,
      topic: 'CreateCarbonReportV2',
      payload: '{"reportNo":"CR-7","totalEmission":"88.5"}',
      status: 'DEAD',
      retryCount: 5,
      errorMessage: 'peer unreachable',
      createdAt: '2026-10-01T10:00:00',
    }],
    total: 1,
  })),
  replayDeadLetter: vi.fn(() => Promise.resolve()),
}))

vi.mock('../../api/blockchain', () => ({
  getStatus: vi.fn(() => Promise.resolve({
    connected: true,
    mode: 'FABRIC',
    channel: 'mychannel',
    mspId: 'Org1MSP',
    chaincode: 'carbon-chaincode',
    peers: 1,
  })),
  getLedgerSummary: vi.fn(() => Promise.resolve({
    isMockMode: false,
    channel: 'mychannel',
    chainBlocksTotal: 56,
    chainTxsTotal: 64,
    chainTxsValid: 57,
    chainTxsInvalid: 7,
    chainFunctionCounts: {},
    chainReportTxsValid: 33,
    chainTradeTxsValid: 15,
    dbReportsTotal: 19,
    dbReportsOnChain: 12,
    dbReportsApprovedPending: 0,
    dbTradesTotal: 27,
    dbTradesCompleted: 8,
    dbTradesOnChain: 8,
    dbTradesPending: 16,
    dbTradesCancelled: 3,
  })),
  getLatestBlocks: vi.fn(() => Promise.resolve({
    items: [{ blockNumber: 1, blockHash: '0xabc', txCount: 2, timestamp: '2026-10-01T10:00:00' }],
    total: 1,
  })),
  queryBlock: vi.fn(() => Promise.resolve({
    blockNumber: 1,
    blockHash: '0xabc',
    channel: 'mychannel',
    txCount: 1,
    transactions: [{
      txHash: 'tx-1',
      senderMsp: 'Org1MSP',
      function: 'CreateCarbonReportV2',
      status: 'VALID',
      timestamp: '2026-10-01T10:00:00',
    }],
  })),
  getTransactionByHash: vi.fn(() => Promise.resolve({
    txHash: 'tx-1',
    blockNumber: 1,
    function: 'CreateCarbonReportV2',
    status: 'VALID',
    args: ['CreateCarbonReportV2'],
  })),
}))

vi.mock('../../api/carbon', () => ({
  getReportList: vi.fn(() => Promise.resolve({
    items: [
      {
        id: 1, reportNo: 'CR-1', status: 5, statusText: '已上链',
        totalEmission: 100, blockchainTxHash: '0xcr1', accountingPeriod: '2026-Q1',
      },
      {
        id: 2, reportNo: 'CR-2', status: 2, statusText: '审核中',
        totalEmission: 200, blockchainTxHash: '', accountingPeriod: '2026-Q2',
      },
    ],
    total: 2,
  })),
}))

vi.mock('../../api/trade', () => ({
  listTrades: vi.fn(() => Promise.resolve({
    items: [
      {
        id: 10, tradeNo: 'TX-1', tradeType: 1, tradeTypeText: '拍卖',
        sellerName: 'A', buyerName: 'B', quantity: 10, unitPrice: 50,
        totalAmount: 500, status: 2, statusText: '已完成',
        blockchainTxHash: '0xtx1',
      },
      {
        id: 11, tradeNo: 'TX-2', tradeType: 2, tradeTypeText: 'P2P',
        sellerName: 'A', buyerName: 'B', quantity: 5, unitPrice: 50,
        totalAmount: 250, status: 0, statusText: '待处理',
        blockchainTxHash: '',
      },
    ],
    total: 2,
  })),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import ChainData from '../admin/ChainData.vue'
import ChainTxDetailDrawer from '../../components/ChainTxDetailDrawer.vue'
import { getChainReconciliation, getDeadLetters, replayDeadLetter } from '../../api/admin'
import { getLatestBlocks, getLedgerSummary, getStatus, queryBlock } from '../../api/blockchain'
import { useAppStore } from '../../store'
import { ROLE } from '../../config/menu'
import i18n from '../../i18n'

const t = (key: string): string => i18n.global.t(key) as string

const stubs = {
  'page-header': {
    template: '<div class="page-header" :data-description="description"><slot name="note" /></div>',
    props: ['title', 'description', 'crumbs'],
  },
  'filter-bar': { template: '<div class="filter-bar"><slot /></div>', props: ['ariaLabel'] },
  'stat-strip': {
    template: `
      <div class="stat-strip" :data-columns="columns" :data-loading="loading">
        <div v-for="(item, idx) in items" :key="idx" class="stat-item" :data-label="item.label">
          <span class="stat-label">{{ item.label }}</span>
          <span class="stat-value">{{ item.value }}</span>
          <span class="stat-delta">{{ item.delta }}</span>
          <button
            v-for="seg in (item.segments || [])"
            :key="seg.value"
            type="button"
            class="pen-stat__segment"
            :data-segment="seg.value"
            :class="{ 'is-active': ((segmentValues && segmentValues[idx]) || 'all') === seg.value }"
            @click="$emit('segment-change', { index: idx, value: seg.value })"
          >{{ seg.label }}<span class="pen-stat__segment-count">{{ seg.count }}</span></button>
        </div>
      </div>
    `,
    props: ['items', 'loading', 'columns', 'segmentValues', 'segmentsDisabled'],
    emits: ['segment-change'],
  },
  'data-panel': {
    template:
      '<div class="data-panel" :data-title="title" :data-meta="meta" :data-error="error">' +
      '<div class="data-panel__actions"><slot name="actions" /></div>' +
      '<button v-if="error" type="button" class="data-panel__retry" @click="$emit(\'retry\')">retry</button>' +
      '<slot />' +
      '<slot name="footer" />' +
      '</div>',
    props: ['title', 'meta', 'icon', 'bare', 'error', 'errorTitle', 'errorHint'],
    emits: ['retry'],
  },
  'el-tabs': {
    template: '<div class="el-tabs" :data-active="modelValue"><slot /></div>',
    props: ['modelValue'],
    emits: ['update:modelValue', 'tab-change'],
  },
  'el-tab-pane': {
    template: '<div class="el-tab-pane" :data-name="name" :data-label="label"><slot /></div>',
    props: ['label', 'name'],
  },
  'el-table': {
    template: '<table class="el-table"><slot /></table>',
    props: ['data', 'emptyText', 'border', 'size'],
    provide() {
      const vm = this as unknown as { data?: unknown[] }
      return { getTableRows: () => vm.data || [] }
    },
  },
  'el-table-column': {
    template:
      '<td :data-prop="prop" :data-label="label">' +
      '<div class="col-header"><slot name="header">{{ label }}</slot></div>' +
      '<div v-for="(r, i) in rows" :key="i" class="cell-row">' +
      '<slot :row="r" :$index="i">{{ prop ? r[prop] : "" }}</slot>' +
      '</div>' +
      '</td>',
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip'],
    inject: { getTableRows: { default: () => () => [] } },
    computed: {
      rows(): Record<string, unknown>[] {
        const getter = (this as unknown as { getTableRows: () => unknown[] }).getTableRows
        return (getter() as Record<string, unknown>[]) || []
      },
    },
  },
  'el-tag': {
    template: '<span class="el-tag" :data-type="type"><slot /></span>',
    props: ['type', 'size'],
  },
  'el-button': {
    template:
      '<button type="button" class="el-button" :disabled="disabled || loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['icon', 'loading', 'link', 'type', 'size', 'disabled'],
    emits: ['click'],
  },
  'el-pagination': {
    template:
      '<div class="el-pagination" :data-total="total" :data-current-page="currentPage" :data-page-size="pageSize">' +
      '<button type="button" class="pg-size-20" @click="$emit(\'size-change\', 20)">20</button>' +
      '<button type="button" class="pg-page-2" @click="$emit(\'current-change\', 2)">2</button>' +
      '</div>',
    props: ['currentPage', 'pageSize', 'background', 'pageSizes', 'layout', 'total'],
    emits: [
      'size-change',
      'current-change',
      'update:currentPage',
      'update:pageSize',
      'update:current-page',
      'update:page-size',
    ],
  },
  'el-dialog': {
    template: '<div v-if="modelValue" class="el-dialog" :data-title="title"><slot /><slot name="footer" /></div>',
    props: ['modelValue', 'title', 'width', 'destroyOnClose'],
    emits: ['update:modelValue'],
  },
  'el-select': {
    template:
      '<select class="el-select" :value="modelValue" @change="onSelectChange($event)"><slot /></select>',
    props: ['modelValue', 'placeholder', 'clearable', 'style'],
    emits: ['update:modelValue', 'change'],
    methods: {
      onSelectChange(e: Event) {
        const val = (e.target as HTMLSelectElement).value
        const self = this as unknown as { $emit: (event: string, value: string) => void }
        self.$emit('update:modelValue', val)
        self.$emit('change', val)
      },
    },
  },
  'el-option': {
    template: '<option :value="value">{{ label }}</option>',
    props: ['label', 'value'],
  },
  'el-input': {
    template:
      '<input class="el-input" :value="modelValue" :placeholder="placeholder" ' +
      '@input="$emit(\'update:modelValue\', $event.target.value)" ' +
      '@keyup.enter="$emit(\'keyup.enter\')" />',
    props: ['modelValue', 'placeholder', 'clearable'],
    emits: ['update:modelValue', 'keyup.enter', 'clear'],
  },
  'el-alert': {
    template:
      '<div class="el-alert" :data-type="type"><slot name="title">{{ title }}</slot>' +
      '<div v-if="description" class="el-alert__desc">{{ description }}</div></div>',
    props: ['type', 'closable', 'showIcon', 'title', 'description'],
  },
  'el-descriptions': {
    template: '<div class="el-descriptions"><slot /></div>',
    props: ['column', 'border', 'size'],
  },
  'el-descriptions-item': {
    template: '<div class="el-descriptions-item" :data-label="label"><span>{{ label }}</span><span><slot /></span></div>',
    props: ['label', 'span'],
  },
  'chain-tx-detail-drawer': { template: '<div class="chain-tx-detail-drawer" />' },
}

function mountComponent(role: string = ROLE.ADMIN) {
  const pinia = createPinia()
  setActivePinia(pinia)
  useAppStore().role = role as never
  routerMocks.route!.query = {}
  return mount(ChainData, {
    global: {
      plugins: [pinia],
      stubs,
    },
  })
}

function tabNames(wrapper: ReturnType<typeof mountComponent>): string[] {
  return wrapper.findAll('.el-tab-pane').map((node) => node.attributes('data-name') || '')
}

function statByLabel(wrapper: ReturnType<typeof mountComponent>, labelKey: string) {
  return wrapper.find(`.stat-item[data-label="${t(labelKey)}"]`)
}

describe('ChainData.vue（链上数据管理：对账 + 死信 + 区块合并页）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
  })

  it('AC-4：管理员恰好四个页签，顺序为 碳报告对账 / 碳交易对账 / 死信队列 / 最新区块', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(tabNames(wrapper)).toEqual(['report', 'trade', 'dead', 'blocks'])
    const labels = wrapper.findAll('.el-tab-pane').map((n) => n.attributes('data-label'))
    expect(labels).toEqual([
      t('chainData.tabReportRecon'),
      t('chainData.tabTradeRecon'),
      t('chainData.tabDeadLetters'),
      t('chainData.tabBlocks'),
    ])
    // 旧页签名不得残留
    expect(tabNames(wrapper)).not.toContain('browse')
    expect(tabNames(wrapper)).not.toContain('reconciliation')
    wrapper.unmount()
  })

  it('AC-3：顶部恰好 4 张业务统计卡，报告/交易卡副标题写「已上链 N」', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const strip = wrapper.find('.stat-strip')
    expect(strip.attributes('data-columns')).toBe('4')
    const items = wrapper.findAll('.stat-item')
    expect(items).toHaveLength(4)

    expect(statByLabel(wrapper, 'chainData.cardConnection').exists()).toBe(true)
    expect(statByLabel(wrapper, 'chainData.cardReports').exists()).toBe(true)
    expect(statByLabel(wrapper, 'chainData.cardTrades').exists()).toBe(true)
    expect(statByLabel(wrapper, 'chainData.cardBlocks').exists()).toBe(true)

    const reports = statByLabel(wrapper, 'chainData.cardReports')
    expect(reports.find('.stat-value').text()).toBe('19')
    expect(reports.find('.stat-delta').text()).toContain('12')

    const trades = statByLabel(wrapper, 'chainData.cardTrades')
    expect(trades.find('.stat-value').text()).toBe('27')
    expect(trades.find('.stat-delta').text()).toContain('8')

    expect(statByLabel(wrapper, 'chainData.cardBlocks').find('.stat-value').text()).toBe('56')
    expect(getLedgerSummary).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('AC-5/AC-6：无查看快照、无标记历史 Mock、无「七类结果」小字', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(wrapper.find('[data-testid="recon-snapshot-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="recon-snapshot-dialog"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(t('chainOps.markHistoricalMock'))
    expect(wrapper.text()).not.toContain(t('chainOps.reconciliationMeta'))
    expect(wrapper.text()).not.toContain('七类结果')

    const panel = wrapper.find(`.data-panel[data-title="${t('chainData.panelReportList')}"]`)
    expect(panel.exists()).toBe(true)
    wrapper.unmount()
  })

  it('AC-2：第三方监管只有最新区块页签，且不请求对账/死信', async () => {
    const wrapper = mountComponent(ROLE.THIRD_PARTY)
    await flushPromises()

    expect(tabNames(wrapper)).toEqual(['blocks'])
    expect(getChainReconciliation).not.toHaveBeenCalled()
    expect(getDeadLetters).not.toHaveBeenCalled()
    // 区块仍加载
    expect(getLatestBlocks).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('碳报告页签：业务清单展示全部报告，已上链行给核对结论与链上详情入口', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const panel = wrapper.find(`.data-panel[data-title="${t('chainData.panelReportList')}"]`)
    expect(panel.text()).toContain('CR-1')
    expect(panel.text()).toContain('CR-2')
    // 已上链行：结论=一致，且有链上详情入口
    expect(panel.text()).toContain(t('chainData.resultMatched'))
    expect(panel.find('[data-testid="recon-view-tx-btn"]').exists()).toBe(true)
    // 未上链行不显示核对结论（渲染破折号）
    expect(panel.text()).toContain('审核中')
    expect(getChainReconciliation).toHaveBeenCalledWith(expect.objectContaining({ entityType: 'REPORT' }))
    wrapper.unmount()
  })

  it('卡片分段开关：点「未上链」只留未上链记录，点「已上链」只留已上链', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const segs = wrapper.findAll('.pen-stat__segment')
    expect(segs.length).toBeGreaterThan(0)

    const offBtn = wrapper.findAll('.pen-stat__segment').find((b) => b.attributes('data-segment') === 'off')
    expect(offBtn, '碳报告卡应有「未上链」分段').toBeTruthy()
    await offBtn!.trigger('click')
    await flushPromises()
    expect(wrapper.find(`.data-panel[data-title="${t('chainData.panelReportList')}"]`).text()).not.toContain('CR-1')

    const onBtn = wrapper.findAll('.pen-stat__segment').find((b) => b.attributes('data-segment') === 'on')
    await onBtn!.trigger('click')
    await flushPromises()
    const text = wrapper.find(`.data-panel[data-title="${t('chainData.panelReportList')}"]`).text()
    expect(text).toContain('CR-1')
    expect(text).not.toContain('CR-2')
    wrapper.unmount()
  })

  it('上链失败待处理：存在失败消息时出现，状态选项为中文', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const tabNamesNow = wrapper.findAll('.el-tab-pane').map((n) => n.attributes('data-name'))
    expect(tabNamesNow, '存在 DEAD 消息时应出现待处理页签').toContain('dead')

    vmOf(wrapper).activeTab = 'dead'
    await flushPromises()

    const options = wrapper.findAll('option').map((o) => o.text())
    expect(options).toContain(t('chainData.deadStatusDead'))
    expect(options).toContain(t('chainData.deadStatusFailed'))
    expect(options).toContain(t('chainData.deadStatusPending'))
    // 不得再出现后端枚举裸值
    expect(options).not.toContain('DEAD')
    expect(options).not.toContain('FAILED')
    wrapper.unmount()
  })

  it('健康态不渲染「问题」列（空列不占版面）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const headers = wrapper.findAll('td[data-label]').map((td) => td.attributes('data-label'))
    expect(headers).not.toContain(t('chainData.colProblem'))
    wrapper.unmount()
  })

  it('切到碳交易对账页签时以 entityType=TRADE 重新对账', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vmOf(wrapper).activeTab = 'trade'
    await flushPromises()

    expect(getChainReconciliation).toHaveBeenLastCalledWith(
      expect.objectContaining({ entityType: 'TRADE' }),
    )
    wrapper.unmount()
  })

  it('死信队列：筛选状态后传参，重放调用 API', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vmOf(wrapper).activeTab = 'dead'
    await flushPromises()

    const deadPanel = wrapper.find(`.data-panel[data-title="${t('chainOps.tabDeadLetters')}"]`)
    expect(deadPanel.text()).toContain('m-5')

    await deadPanel.find('[data-testid="dead-replay-btn"]').trigger('click')
    await flushPromises()
    expect(replayDeadLetter).toHaveBeenCalledWith(5)
    wrapper.unmount()
  })

  it('最新区块页签：区块列表可下钻 queryBlock 并展示块内交易', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vmOf(wrapper).activeTab = 'blocks'
    await flushPromises()

    const blocksPanel = wrapper.find(`.data-panel[data-title="${t('blockchain.tabBlocks')}"]`)
    expect(blocksPanel.text()).toContain('0xabc')

    await blocksPanel.find('[data-testid="browse-view-block-btn"]').trigger('click')
    await flushPromises()
    expect(queryBlock).toHaveBeenCalledWith(1)

    const detailDialog = wrapper.find('[data-testid="browse-block-detail-dialog"]')
    expect(detailDialog.exists()).toBe(true)
    expect(detailDialog.text()).toContain('tx-1')
    wrapper.unmount()
  })

  it('深链 tab=transactions&txHash 落在最新区块页签，并直接打开该交易详情', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    useAppStore().role = ROLE.ADMIN as never
    routerMocks.route!.query = { tab: 'transactions', txHash: 'tx-1' }

    const wrapper = mount(ChainData, {
      global: { plugins: [pinia], stubs },
    })
    await flushPromises()

    expect(tabNames(wrapper)).toEqual(['report', 'trade', 'dead', 'blocks'])
    expect(vmOf(wrapper).activeTab).toBe('blocks')
    expect(vmOf(wrapper).txDrawerVisible).toBe(true)
    wrapper.unmount()
  })

  it('深链 tab=reconciliation&entityType=TRADE 落在碳交易对账页签', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    useAppStore().role = ROLE.ADMIN as never
    routerMocks.route!.query = { tab: 'reconciliation', entityType: 'TRADE' }

    const wrapper = mount(ChainData, {
      global: { plugins: [pinia], stubs },
    })
    await flushPromises()

    expect(vmOf(wrapper).activeTab).toBe('trade')
    expect(getChainReconciliation).toHaveBeenLastCalledWith(
      expect.objectContaining({ entityType: 'TRADE' }),
    )
    wrapper.unmount()
  })

  it('AC-7：链上详情抽屉只剩 3 块业务信息，无读写集/背书/校验码', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    useAppStore().role = ROLE.ADMIN as never

    const wrapper = mount(ChainTxDetailDrawer, {
      props: { modelValue: true, txHash: 'tx-1' },
      global: {
        plugins: [pinia],
        stubs: {
          ...stubs,
          'el-drawer': {
            template: '<div class="el-drawer"><slot /><slot name="footer" /></div>',
            props: ['modelValue', 'title', 'size', 'destroyOnClose'],
          },
        },
      },
    })
    await flushPromises()

    const sections = wrapper.findAll('.tx-section')
    expect(sections.map((s) => s.attributes('data-testid'))).toEqual([
      'tx-section-basic',
      'tx-section-business',
      'tx-section-local-check',
    ])
    const text = wrapper.text()
    expect(text).not.toContain(t('blockchain.txDetailIdentitySection'))
    expect(text).not.toContain(t('blockchain.txDetailChaincodeSection'))
    expect(text).not.toContain(t('blockchain.txDetailRwSetSection'))
    expect(text).not.toContain('Namespace')
    expect(text).not.toContain('SHA-256')
    wrapper.unmount()
  })
})
