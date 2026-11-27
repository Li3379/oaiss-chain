import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

vi.mock('../../api/carbonCoin', () => ({
  getMyAccount: vi.fn(),
  getTransactions: vi.fn(),
  redeemQuota: vi.fn(),
}))

// 兑换凭据用到的两个既有接口：本页只读它们的返回值，这里给出最小桩
vi.mock('../../api/enterprise', () => ({
  getQuotaInfo: vi.fn(() => Promise.resolve({ tradableQuota: 3000 })),
  getQuotaTransactions: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
}))

// 冻结对账（L3）只读这两个既有 GET；这里给最小桩，避免测试打到真实 axios
vi.mock('../../api/auction', () => ({
  getMyOrders: vi.fn(),
  getMatchResults: vi.fn(),
}))

// 待审未结算额只用既有的 GET /trade/my-trades；默认空集 = 没有待审成交
vi.mock('../../api/trade', () => ({
  getMyTrades: vi.fn(),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

import CarbonCoin from '../enterprise/CarbonCoin.vue'
import { getMyAccount, getTransactions } from '../../api/carbonCoin'
import { getMatchResults, getMyOrders } from '../../api/auction'
import { getMyTrades } from '../../api/trade'
import { ElMessage } from 'element-plus'

// script-setup 组件不把绑定暴露进 vm 类型；测试断言用 any 视图访问。
function vmOf(w: { vm: unknown }): Record<string, any> {
  return w.vm as Record<string, any>
}

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /></div>' },
  'el-empty': { template: '<div class="el-empty">{{ description }}</div>', props: ['description'] },
  'el-form': {
    template: '<form @submit.prevent><slot /></form>',
    methods: {
      validate() {
        return Promise.resolve(true)
      },
      resetFields() {},
    },
  },
  'el-form-item': { template: '<div class="el-form-item"><slot /></div>', props: ['label', 'prop'] },
  'el-input': {
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
    props: ['modelValue', 'type', 'placeholder', 'showPassword', 'clearable', 'rows', 'maxlength'],
    emits: ['update:modelValue'],
  },
  'el-input-number': {
    template: '<input type="number" :value="modelValue ?? \'\'" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
    props: ['modelValue', 'min', 'precision', 'placeholder'],
    emits: ['update:modelValue'],
  },
  'el-button': {
    template: '<button :disabled="loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'size', 'loading'],
    emits: ['click'],
  },
  'el-table': {
    template: '<table><slot /></table>',
    props: ['data', 'border'],
  },
  'el-table-column': {
    template: '<div class="el-table-column"><slot :row="row" :$index="0" /></div>',
    props: ['prop', 'label', 'minWidth', 'width', 'showOverflowTooltip'],
    computed: {
      row() {
        return {}
      },
    },
  },
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type', 'size'] },
  'el-pagination': {
    template: '<div class="el-pagination"></div>',
    props: ['currentPage', 'pageSize', 'background', 'pageSizes', 'layout', 'total'],
    emits: ['size-change', 'current-change', 'update:current-page', 'update:page-size'],
  },
  'el-dialog': {
    template: '<div v-if="modelValue" class="el-dialog"><slot /><slot name="footer" /></div>',
    props: ['modelValue', 'title', 'width', 'destroyOnClose'],
    emits: ['update:modelValue'],
  },
}

function mountComponent(options: { props?: Record<string, unknown> } = {}) {
  return mount(CarbonCoin, {
    props: options.props,
    global: {
      plugins: [createPinia()],
      stubs,
    },
  })
}

/** 分页响应的最小形态（request 拦截器归一后的 PagedItems） */
function paged<T>(items: T[], total: number, size = 100) {
  return { items, total, page: 1, size, totalPages: Math.ceil(total / size) }
}

describe('CarbonCoin.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())

    vi.mocked(getMyAccount).mockResolvedValue({
      id: 1,
      userId: 8,
      balance: 100,
      frozenBalance: 30,
      totalRecharged: 140,
      totalIssued: 60,
      totalSpent: 40,
      status: 1,
    })

    vi.mocked(getTransactions).mockResolvedValue({
      items: [
        {
          id: 101,
          txNo: 'CCT001',
          userId: 8,
          txType: 1,
          amount: 25,
          balanceBefore: 75,
          balanceAfter: 100,
          relatedQuota: null,
          relatedTradeId: null,
          relatedReportId: null,
          remark: '充值',
          createdAt: '2026-05-31 12:00:00',
          updatedAt: '2026-05-31 12:00:00',
        },
      ],
      total: 1,
      page: 0,
      size: 10,
      totalPages: 1,
    })

    // 冻结对账（L3）默认空集：没有挂单/成交/待审时 documentFrozen = 0
    vi.mocked(getMyOrders).mockResolvedValue(paged([], 0))
    vi.mocked(getMatchResults).mockResolvedValue(paged([], 0))
    vi.mocked(getMyTrades).mockResolvedValue(paged([], 0))
  })

  it('loads account and paged transactions on mount', async () => {
    mountComponent()
    await flushPromises()

    expect(getMyAccount).toHaveBeenCalledTimes(1)
    expect(getTransactions).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10 })
  })

  it('shows an error when account loading fails', async () => {
    vi.mocked(getMyAccount).mockRejectedValueOnce(new Error('network error'))

    mountComponent()
    await flushPromises()

    expect(ElMessage.error).toHaveBeenCalledWith('加载账户信息失败')
  })

  it('加载账户失败时统计条显示 —，且不给出「去赚取」的业务结论', async () => {
    vi.mocked(getMyAccount).mockRejectedValueOnce(new Error('network error'))

    const wrapper = mountComponent()
    await flushPromises()

    const values = wrapper.findAll('.pen-stat__value').map((node) => node.text())
    // 六格：可用 / 冻结 / 合计 / 累计发放 / 累计回收 / 累计消费
    expect(values).toHaveLength(6)
    // 前 3 格全部来自账户响应，账户取不到时必须是「不知道」：不能显示 0，更不能显示「受限」
    expect(values.slice(0, 3).every((text) => text === '—')).toBe(true)
    expect(wrapper.text()).not.toContain('受限')
    expect(wrapper.text()).not.toContain('还没有碳币流水')
    expect(wrapper.find('.empty-hint').exists()).toBe(false)
    wrapper.unmount()
  })

  it('可用 / 冻结 / 合计三值并列，合计=可用+冻结', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const values = wrapper.findAll('.pen-stat__value').map((node) => node.text())
    // fixture：balance 100 / frozen 30 / totalIssued 60
    expect(values[0]).toBe('100')
    expect(values[1]).toBe('30')
    expect(values[2]).toBe('130')
    wrapper.unmount()
  })

  it('类型筛选把 txType 透传给既有端点，并把对账置为「无法判定」', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    // 初始未筛选：参数形状与旧实现完全一致，不多传 txType
    expect(getTransactions).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10 })

    vi.mocked(getTransactions).mockClear()
    vmOf(wrapper).filterTxType = 6
    await flushPromises()

    expect(getTransactions).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10, txType: 6 })
    // 子集流水天然不连续：此时链式校验必然误报，必须明确拒绝判定
    const reconEl = wrapper.find('[data-testid="ledger-recon"]')
    expect(reconEl.exists()).toBe(true)
    expect(reconEl.text()).toContain('已按交易类型筛选')
    wrapper.unmount()
  })

  it('shows an error when transaction loading fails', async () => {
    vi.mocked(getTransactions).mockRejectedValueOnce(new Error('network error'))

    mountComponent()
    await flushPromises()

    expect(ElMessage.error).toHaveBeenCalledWith('加载交易记录失败')
  })

  it('does not render any transfer entry (feature removed)', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(wrapper.text()).not.toContain('转账')
  })

  // ==================== 本轮新增：冻结语义（txType 8-11） ====================

  /** 造一条流水（关联字段/时间按需覆写） */
  const coinRow = (txType: number, extra: Record<string, unknown> = {}) => ({
    id: 500 + txType,
    txNo: `CCT${txType}`,
    userId: 8,
    txType,
    amount: 10,
    balanceBefore: 100,
    balanceAfter: 90,
    relatedQuota: null,
    relatedTradeId: null,
    relatedReportId: null,
    remark: '',
    createdAt: '2026-11-27T10:00:00',
    updatedAt: '2026-11-27T10:00:00',
    ...extra,
  })

  it('coinRowKind：8/9/10/11 按类型认领；2/3 的历史启发式保持不变', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    const vm = vmOf(wrapper)

    // 新增四类：类型本身即语义，不看关联字段
    expect(vm.coinRowKind(coinRow(8))).toBe('freeze')
    expect(vm.coinRowKind(coinRow(9))).toBe('unfreeze')
    expect(vm.coinRowKind(coinRow(10))).toBe('settle')
    expect(vm.coinRowKind(coinRow(11))).toBe('p2p_out_v2')

    // 历史启发式必须保留：cutover 之前的 P2P 行只有这一条识别路径，
    // 删掉它们会被误标成「出售/购买」
    expect(vm.coinRowKind(coinRow(3, { relatedQuota: 12 }))).toBe('sell')
    expect(vm.coinRowKind(coinRow(3))).toBe('p2p_out')
    expect(vm.coinRowKind(coinRow(2, { relatedTradeId: 9 }))).toBe('p2p_in')
    expect(vm.coinRowKind(coinRow(2))).toBe('buy')
    expect(vm.coinRowKind(coinRow(4))).toBe('legacy')
    expect(vm.coinRowKind(coinRow(99))).toBe('unknown')
    wrapper.unmount()
  })

  it('8-11 四类行各自映射到正确的类型标签（不落到「其他」）', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    const vm = vmOf(wrapper)

    // 标签由 ROW_KIND_LABEL + i18n 决定；直接问页面拿渲染文案，
    // 避免依赖 el-table 桩的插槽（桩不透传真实 row）
    expect(vm.getTransactionTypeText(coinRow(8))).toBe('挂单冻结')
    expect(vm.getTransactionTypeText(coinRow(9))).toBe('解冻退回')
    expect(vm.getTransactionTypeText(coinRow(10))).toBe('冻结扣划')
    expect(vm.getTransactionTypeText(coinRow(11))).toBe('P2P 冻结转出')
    // 未知类型仍回退到 common.status，不会因为新增类型而抛错
    expect(vm.getTransactionTypeText(coinRow(99))).toBe('状态')
    wrapper.unmount()
  })

  it('页内出现 P2P 动账时恒等式不下判定：既不显示「一致」，也不显示「口径差额」红标', async () => {
    // 单笔且末笔等于当前余额：确保面板没有断点行需要渲染
    vi.mocked(getMyAccount).mockResolvedValue({
      id: 1,
      userId: 8,
      balance: 100,
      frozenBalance: 0,
      totalRecharged: 0,
      totalIssued: 60,
      totalSpent: 40,
      status: 1,
    })
    vi.mocked(getTransactions).mockResolvedValue({
      items: [coinRow(11, { relatedTradeId: 77, balanceBefore: 100, balanceAfter: 100 })],
      total: 1,
      page: 0,
      size: 10,
      totalPages: 1,
    })

    const wrapper = mountComponent()
    await flushPromises()

    // fixture 账户 issued=60 / spent=40 / balance=100 / frozen=0 本来不平，
    // 但那笔差异来自 P2P 转让（口径外变动），因此只能「不判定」
    expect(wrapper.find('[data-testid="ledger-identity"]').exists()).toBe(false)
    const na = wrapper.find('[data-testid="ledger-identity-unavailable"]')
    expect(na.exists()).toBe(true)
    expect(na.text()).toContain('P2P')
    expect(wrapper.text()).not.toContain('口径差额')
    wrapper.unmount()
  })

  it('存在历史区间流水时如实报出「不可对账」，而不是给出已对平的结论', async () => {
    // 默认 fixture 的 createdAt 是 2026-05-31，早于审计起点 → 整页属历史区间
    const wrapper = mountComponent()
    await flushPromises()

    const status = wrapper.find('[data-testid="ledger-recon-status"]')
    expect(status.exists()).toBe(true)
    expect(status.text()).toContain('无法判定')
    expect(wrapper.text()).toContain('历史区间')
    wrapper.unmount()
  })

  // ==================== 冻结对账（L2 流水侧 / L3 单据侧） ====================

  /** 造一笔买入挂单 DTO（字段与 AuctionOrderResponse 对齐，含此前前端类型漏掉的 frozenAmount） */
  const buyOrderDto = (extra: Record<string, unknown> = {}) => ({
    id: 1,
    orderNo: 'B001',
    userId: 8,
    direction: 1,
    directionText: '买入',
    quantity: 6,
    price: 100,
    matchedQuantity: 0,
    remainingQuantity: 6,
    frozenAmount: 600,
    status: 0,
    statusText: '待匹配',
    settlementPrice: 0,
    matchedAt: '',
    createdAt: '2026-11-27T10:00:00',
    ...extra,
  })

  /** 按 txType 分流返回：只有 8 号有冻结流水，其余类型为空 */
  const mockFreezeTransactions = (freezeAmount: number) => {
    vi.mocked(getTransactions).mockImplementation((params) => {
      if (params?.txType === 8) {
        return Promise.resolve(paged([coinRow(8, { amount: freezeAmount, createdAt: '2026-11-27T10:00:00' })], 1))
      }
      if (params?.txType !== undefined) return Promise.resolve(paged([], 0))
      // 主流水表：空表不影响本节断言
      return Promise.resolve(paged([], 0))
    })
  }

  it('冻结对账：账户 / 单据 / 差额三列常显，对平时差额显示 0.00（不只是一个绿标）', async () => {
    vi.mocked(getMyAccount).mockResolvedValue({
      id: 1,
      userId: 8,
      balance: 100,
      frozenBalance: 600,
      totalRecharged: 0,
      totalIssued: 60,
      totalSpent: 40,
      status: 1,
    })
    mockFreezeTransactions(600)
    vi.mocked(getMyOrders).mockResolvedValue(paged([buyOrderDto()], 1))

    const wrapper = mountComponent()
    await flushPromises()

    // 面板存在
    expect(wrapper.find('[data-testid="freeze-recon"]').exists()).toBe(true)

    // L2：Σ8 = 600 = 账户冻结
    expect(wrapper.find('[data-testid="freeze-conservation-status"]').text()).toContain('一致')
    expect(wrapper.find('[data-testid="freeze-conservation-sums"]').text()).toContain('600')
    expect(wrapper.find('[data-testid="freeze-conservation-computed"]').text()).toBe('600')
    expect(wrapper.find('[data-testid="freeze-conservation-residual"]').text()).toBe('0.00')

    // L3：单据冻结 600 = 账户冻结
    expect(wrapper.find('[data-testid="freeze-order-status"]').text()).toContain('一致')
    expect(wrapper.find('[data-testid="freeze-order-document"]').text()).toBe('600')
    expect(wrapper.find('[data-testid="freeze-order-residual"]').text()).toBe('0.00')
    // 待审项走既有端点，参数是后端既有查询参数（status 必须是 Integer 1）
    expect(getMyTrades).toHaveBeenCalledWith({
      tradeType: 1,
      status: 1,
      identity: 'buyer',
      pageNum: 1,
      pageSize: 100,
    })

    wrapper.unmount()
  })

  it('冻结对账：单据未递减单独分类并显示带符号差额，不被 L2 的对平冲抵', async () => {
    vi.mocked(getMyAccount).mockResolvedValue({
      id: 1,
      userId: 8,
      balance: 100,
      frozenBalance: 500,
      totalRecharged: 0,
      totalIssued: 60,
      totalSpent: 40,
      status: 1,
    })
    mockFreezeTransactions(500)
    // 冻结 1000、成交 4 吨 @100（totalAmount 400）→ 单据剩余 600，账户只有 500
    vi.mocked(getMyOrders).mockResolvedValue(paged([
      buyOrderDto({ quantity: 10, frozenAmount: 1000, matchedQuantity: 4 }),
    ], 1))
    vi.mocked(getMatchResults).mockResolvedValue(paged([
      {
        id: 9,
        matchNo: 'M001',
        buyOrderId: 1,
        sellOrderId: 2,
        buyerId: 8,
        sellerId: 9,
        buyerName: '买方',
        sellerName: '卖方',
        matchedQuantity: 4,
        settlementPrice: 100,
        totalAmount: 400,
        status: 1,
        statusText: '已结算',
        transactionId: 5,
        settledAt: '2026-11-27T10:00:00',
        createdAt: '2026-11-27T10:00:00',
      },
    ], 1))

    const wrapper = mountComponent()
    await flushPromises()

    // L2 仍然一致（流水侧与单据侧是两条独立口径）
    expect(wrapper.find('[data-testid="freeze-conservation-status"]').text()).toContain('一致')
    // L3 给出「单据未递减」与 -100.00，不夹取、不归零
    expect(wrapper.find('[data-testid="freeze-order-status"]').text()).toContain('单据未递减')
    expect(wrapper.find('[data-testid="freeze-order-document"]').text()).toBe('600')
    expect(wrapper.find('[data-testid="freeze-order-residual"]').text()).toBe('-100.00')

    wrapper.unmount()
  })

  it('待审未结算额单独呈现：E / R / P 三值常显，单据冻结只按 R+P 汇总一次', async () => {
    vi.mocked(getMyAccount).mockResolvedValue({
      id: 1,
      userId: 8,
      balance: 0,
      frozenBalance: 600,
      totalRecharged: 0,
      totalIssued: 60,
      totalSpent: 40,
      status: 1,
    })
    mockFreezeTransactions(600)
    // 冻结 1000；已结算 4 吨 @100（无差价）；待审 4 吨 @80（成交额 320 + 差价 80）
    vi.mocked(getMyOrders).mockResolvedValue(paged([
      buyOrderDto({ quantity: 10, frozenAmount: 1000, matchedQuantity: 8 }),
    ], 1))
    vi.mocked(getMatchResults).mockResolvedValue(paged([
      {
        id: 91,
        matchNo: 'M001',
        buyOrderId: 1,
        sellOrderId: 2,
        buyerId: 8,
        sellerId: 9,
        buyerName: '买方',
        sellerName: '卖方',
        matchedQuantity: 4,
        settlementPrice: 100,
        totalAmount: 400,
        status: 1,
        statusText: '已结算',
        transactionId: 5,
        settledAt: '2026-11-27T10:00:00',
        createdAt: '2026-11-27T10:00:00',
      },
      {
        id: 92,
        matchNo: 'M002',
        buyOrderId: 1,
        sellOrderId: 2,
        buyerId: 8,
        sellerId: 9,
        buyerName: '买方',
        sellerName: '卖方',
        matchedQuantity: 4,
        settlementPrice: 80,
        totalAmount: 320,
        status: 1,
        statusText: '已结算',
        transactionId: 6,
        settledAt: '2026-11-27T10:00:00',
        createdAt: '2026-11-27T10:00:00',
      },
    ], 2))
    vi.mocked(getMyTrades).mockResolvedValue(paged([
      {
        id: 6,
        tradeNo: 'T001',
        tradeType: 1,
        tradeTypeText: '拍卖',
        sellerId: 9,
        sellerName: '卖方',
        buyerId: 8,
        buyerName: '买方',
        quantity: 4,
        unitPrice: 80,
        totalAmount: 320,
        reportId: 0,
        status: 1,
        statusText: '处理中',
        remark: '',
        blockchainTxHash: '',
        completedAt: '',
        createdAt: '2026-11-27T10:00:00',
        auditStatus: 1,
      },
    ], 1))

    const wrapper = mountComponent()
    await flushPromises()

    // E = 400（已结算 4×100）、R = 1000 − 720 − 80 = 200、P = 320 + 80
    expect(wrapper.find('[data-testid="freeze-order-settled"]').text()).toBe('400')
    expect(wrapper.find('[data-testid="freeze-order-remaining-total"]').text()).toBe('200')
    expect(wrapper.find('[data-testid="freeze-order-pending"]').text()).toBe('400')
    // 单据冻结 = R + P = 600，只出现一次（把 P 加两次会得 1000）
    expect(wrapper.findAll('[data-testid="freeze-order-document"]')).toHaveLength(1)
    expect(wrapper.find('[data-testid="freeze-order-document"]').text()).toBe('600')
    expect(wrapper.find('[data-testid="freeze-order-status"]').text()).toContain('一致')

    wrapper.unmount()
  })

  it('auction 接口失败时只把单据侧置为「无法判定」，账户 / 流水照常且不弹账户级错误', async () => {
    vi.mocked(getMyOrders).mockRejectedValueOnce(new Error('auction down'))

    const wrapper = mountComponent()
    await flushPromises()

    // 账户卡与统计条仍然渲染
    const values = wrapper.findAll('.pen-stat__value').map((node) => node.text())
    expect(values).toHaveLength(6)
    expect(values[1]).toBe('30')

    // 单据侧：无法判定 + 明确「取数失败」，不伪造 0
    expect(wrapper.find('[data-testid="freeze-order-status"]').text()).toContain('无法判定')
    expect(wrapper.find('[data-testid="freeze-order-failed"]').exists()).toBe(true)
    // 不得用账户级错误提示替代「无法判定」
    expect(ElMessage.error).not.toHaveBeenCalled()

    wrapper.unmount()
  })

  it('FREEZE_RECON_ENABLED=false：不发起 L2/L3 请求，也不渲染冻结面板', async () => {
    const wrapper = mountComponent({ props: { freezeReconEnabled: false } })
    await flushPromises()

    expect(getMyOrders).not.toHaveBeenCalled()
    expect(getMatchResults).not.toHaveBeenCalled()
    // 8/9/10/11 的额外分页请求也一次都不发
    const txTypes = vi.mocked(getTransactions).mock.calls.map(([params]) => params?.txType)
    expect(txTypes).not.toContain(8)
    expect(txTypes).not.toContain(9)
    expect(wrapper.find('[data-testid="freeze-recon"]').exists()).toBe(false)
    // 既有账户与流水入口仍在
    expect(wrapper.findAll('.pen-stat__value')).toHaveLength(6)
    expect(wrapper.find('[data-testid="ledger-recon"]').exists()).toBe(true)

    wrapper.unmount()
  })
})
