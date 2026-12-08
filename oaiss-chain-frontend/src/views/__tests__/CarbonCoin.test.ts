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

/**
 * 挂载碳币账户页。
 *
 * <p>冻结对账面板自 2026-12-03 起**默认关闭**（用户要求先隐藏），因此断言该面板的
 * 用例必须显式传 `freezeReconEnabled: true`；不传即代表生产默认形态。
 * 需要验证「关闭后不发请求、不渲染」的用例传 `false`（与默认等价）。
 */
function mountComponent(options: { props?: Record<string, unknown>; freezeRecon?: boolean } = {}) {
  const props = { ...(options.props ?? {}) }
  if (options.freezeRecon !== undefined) props.freezeReconEnabled = options.freezeRecon
  return mount(CarbonCoin, {
    props,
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

    const wrapper = mountComponent({ freezeRecon: true })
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

    const wrapper = mountComponent({ freezeRecon: true })
    await flushPromises()

    // L2 仍然一致（流水侧与单据侧是两条独立口径）
    expect(wrapper.find('[data-testid="freeze-conservation-status"]').text()).toContain('一致')
    // L3 必须给出「挂单侧偏高」这一具体分类（而不是笼统的「不一致」），
    // 且差额 -100.00 原样显示：不夹取、不归零。
    const orderBadge = wrapper.find('[data-testid="freeze-order-status"]').text()
    expect(orderBadge).not.toBe('')
    expect(orderBadge).not.toBe('一致')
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

    const wrapper = mountComponent({ freezeRecon: true })
    await flushPromises()

    // E = 400（已结算 4×100）、R = 1000 − 720 − 80 = 200、P = 320 + 80
    // E 不再单独占一格：它是构成「挂单算出合计」的中间量，收进等式下方的说明行
    expect(wrapper.find('[data-testid="freeze-order-settled"]').text()).toContain('400')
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

    const wrapper = mountComponent({ freezeRecon: true })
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

  /**
   * 健康态（账户冻结 = Σ8 = 单据冻结）的整组 fixture：
   * 收起与单位这两条用例都只需要「对平」这一种形态，重复写两遍容易漂移。
   */
  const mountHealthyFreezePanel = async () => {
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
    const wrapper = mountComponent({ freezeRecon: true })
    await flushPromises()
    return wrapper
  }

  /**
   * 回归（2026-12-03 企业用户二次反馈）：
   * 「此处功能意义不明确：避免不必要的文字说明与辅助标签，让布局本身发挥作用」。
   *
   * <p>上一版用「白话总述」补了三大段文字，方向错了——用户要的是<b>布局承载含义</b>，
   * 不是更多解释。现在改成等式布局：账户冻结 【= / ≠ / ?】 来源合计，
   * 结论由运算符与颜色表达，差额数字紧跟其后。</p>
   *
   * <p>本条锁三件事：①等式三要素齐备；②对平显示 `=`；③有差额显示 `≠` 且差额带符号。
   * 刻意不断言任何说明性段落——那正是本轮要削减的东西。</p>
   */
  it('冻结对账：用等式布局表达结论，对平显示 = 而不是一段解释文字', async () => {
    const wrapper = await mountHealthyFreezePanel()

    const eq = wrapper.find('[data-testid="freeze-conservation-equation"]')
    expect(eq.exists(), '两个数值块必须是等式布局，不是并排的数字格').toBe(true)
    expect(wrapper.find('[data-testid="freeze-conservation-account"]').text()).toBe('600')
    expect(wrapper.find('[data-testid="freeze-conservation-computed"]').text()).toBe('600')

    // 对平 → 运算符是 =，差额 0.00 仍显示（不靠颜色代替数字）
    const op = wrapper.find('[data-testid="freeze-conservation-operator"]')
    expect(op.text()).toBe('=')
    expect(op.classes()).toContain('freeze-recon__eq-op--ok')
    expect(wrapper.find('[data-testid="freeze-conservation-residual"]').text()).toBe('0.00')

    // L3 同样用等式（账户 = R + P = D）
    expect(wrapper.find('[data-testid="freeze-order-equation"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="freeze-order-operator"]').text()).toBe('=')

    wrapper.unmount()
  })

  /**
   * 回归（2026-12-03 二次实现，实测截图驱动）：
   * 全零账户上原来显示 `0 ? (0 + 0 = 0)` 且徽标写「无法判定」——差额明明是 0.00，
   * 却像算错了；而且三个 0 摆成等式本身不含任何信息。
   *
   * <p>现在按金额判定空态：账户与单据两侧都是 0 且差额 0，整块收敛成一行，
   * 不摆等式、不给运算符、不展开说明。</p>
   */
  it('冻结对账：全零账户收敛成一行空态，不摆三个 0 的等式也不写「无法判定」', async () => {
    vi.mocked(getMyAccount).mockResolvedValue({
      id: 1, userId: 8, balance: 0, frozenBalance: 0,
      totalRecharged: 0, totalIssued: 0, totalSpent: 0, status: 1,
    })
    mockFreezeTransactions(0)
    vi.mocked(getMyOrders).mockResolvedValue(
      // 两笔都早于审计起点 → historyCount > 0 → UNVERIFIABLE，但金额全 0
      paged([
        buyOrderDto({ id: 1, orderNo: 'B001', frozenAmount: 0, createdAt: '2026-05-01T10:00:00' }),
        buyOrderDto({ id: 2, orderNo: 'B002', frozenAmount: 0, createdAt: '2026-05-02T10:00:00' }),
      ], 2),
    )

    const wrapper = mountComponent({ freezeRecon: true })
    await flushPromises()

    // 空态一行：两笔账都是 0，不该把「没有冻结」分两个小节各说一遍
    expect(wrapper.find('[data-testid="freeze-recon-empty"]').exists(), '全零账户应收敛成一行空态').toBe(true)
    expect(wrapper.find('[data-testid="freeze-recon-empty-amount"]').text()).toBe('0')
    // 两个小节都不渲染，等式与运算符也不出现
    expect(wrapper.find('[data-testid="freeze-conservation"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="freeze-order"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="freeze-order-equation"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="freeze-order-operator"]').exists()).toBe(false)
    // 逐单明细仍可展开（历史挂单存在时不能连明细一起藏掉）
    const detail = wrapper.find('[data-testid="freeze-order-detail"]')
    expect(detail.exists()).toBe(true)
    const wrap = detail.find('.el-collapse-item__wrap') as unknown as { element: HTMLElement }
    expect((wrap.element as HTMLElement).style.display, '空态下明细应保持收起').toBe('none')

    wrapper.unmount()
  })

  /**
   * `≈` 的适用场景：两边金额相等（差额 0.00），但落在历史窗口内不能认证。
   * 既不能给 `=`（没核过），也不该给 `?`（像算错）。
   */
  it('冻结对账：金额相等但落在历史窗口时给 ≈，徽标与运算符同义', async () => {
    vi.mocked(getMyAccount).mockResolvedValue({
      id: 1, userId: 8, balance: 0, frozenBalance: 600,
      totalRecharged: 0, totalIssued: 0, totalSpent: 0, status: 1,
    })
    mockFreezeTransactions(600)
    vi.mocked(getMyOrders).mockResolvedValue(
      paged([buyOrderDto({ createdAt: '2026-05-01T10:00:00' })], 1),
    )

    const wrapper = mountComponent({ freezeRecon: true })
    await flushPromises()

    const op = wrapper.find('[data-testid="freeze-order-operator"]')
    expect(op.text()).toBe('≈')
    expect(op.classes()).toContain('freeze-recon__eq-op--approx')
    // 徽标必须与运算符同义，不能一边说「金额相符」一边说「无法判定」
    const badge = wrapper.find('[data-testid="freeze-order-status"]').text()
    expect(badge).not.toContain('无法判定')
    expect(badge.length).toBeGreaterThan(0)

    wrapper.unmount()
  })

  it('冻结对账：有差额时运算符变 ≠ 且差额带符号，结论不靠文字复述', async () => {
    vi.mocked(getMyAccount).mockResolvedValue({
      id: 1, userId: 8, balance: 100, frozenBalance: 500,
      totalRecharged: 0, totalIssued: 60, totalSpent: 40, status: 1,
    })
    mockFreezeTransactions(500)
    // 冻结 1000、成交 4 吨 @100 → 单据剩余 600，账户只有 500 → 差 −100
    vi.mocked(getMyOrders).mockResolvedValue(paged([
      buyOrderDto({ quantity: 10, frozenAmount: 1000, matchedQuantity: 4 }),
    ], 1))
    vi.mocked(getMatchResults).mockResolvedValue(paged([
      {
        id: 9, matchNo: 'M001', buyOrderId: 1, sellOrderId: 2, buyerId: 8, sellerId: 9,
        buyerName: '买方', sellerName: '卖方', matchedQuantity: 4, settlementPrice: 100,
        totalAmount: 400, status: 1, statusText: '已结算', transactionId: 5,
        settledAt: '2026-11-27T10:00:00', createdAt: '2026-11-27T10:00:00',
      },
    ], 1))

    const wrapper = mountComponent({ freezeRecon: true })
    await flushPromises()

    const op = wrapper.find('[data-testid="freeze-order-operator"]')
    expect(op.text()).toBe('≠')
    expect(op.classes()).toContain('freeze-recon__eq-op--gap')
    // 差额带符号原样显示，不夹取、不归零
    expect(wrapper.find('[data-testid="freeze-order-residual"]').text()).toBe('-100.00')

    wrapper.unmount()
  })

  it('冻结对账：加载未完成时数值与状态一律「—」，不得把「尚未加载」渲染成取数失败', async () => {
    // 取数一直挂起：面板处于「加载中」，不是「失败」，也不是「没有冻结」
    const pending = <T,>() => new Promise<T>(() => undefined)
    vi.mocked(getTransactions).mockImplementation(() => pending())
    vi.mocked(getMyOrders).mockImplementation(() => pending())
    vi.mocked(getMatchResults).mockImplementation(() => pending())
    vi.mocked(getMyTrades).mockImplementation(() => pending())

    const wrapper = mountComponent({ freezeRecon: true })

    // §6.3.2：加载中统一渲染 —；null 只是「尚未加载」的初值，不能当成该口径取数失败
    const assertLoadingFrame = () => {
      expect(wrapper.find('[data-testid="freeze-conservation-failed"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="freeze-order-failed"]').exists()).toBe(false)

      // 加载中不给判定（「无法判定」也是一个结论，此刻还没有结论）
      expect(wrapper.find('[data-testid="freeze-conservation-status"]').text()).toBe('—')
      expect(wrapper.find('[data-testid="freeze-order-status"]').text()).toBe('—')

      // 九个数值格一律 —：既不显示 0，也不显示旧快照
      const blankIds = [
        'freeze-conservation-account',
        'freeze-conservation-computed',
        'freeze-conservation-residual',
        'freeze-order-account',
        'freeze-order-settled',
        'freeze-order-remaining-total',
        'freeze-order-pending',
        'freeze-order-document',
        'freeze-order-residual',
      ]
      for (const id of blankIds) {
        const cell = wrapper.find(`[data-testid="${id}"]`)
        expect(cell.exists(), `${id} 应作为 — 占位渲染`).toBe(true)
        expect(cell.text()).toBe('—')
      }
    }

    // 第一帧（sync render）：挂载时还没发出任何请求，两个结果都是初始 null。
    // 这一帧最容易被误报成「取数失败」，必须在 flush 之前就断言。
    assertLoadingFrame()

    await flushPromises()
    // 请求已发出且仍未返回：仍是加载中
    assertLoadingFrame()

    wrapper.unmount()
  })

  it('冻结对账：口径解释文案默认收起，健康态不再常驻整段 10.5px 灰字', async () => {
    const wrapper = await mountHealthyFreezePanel()

    // 两段解释都收进 el-collapse（本仓既有交互），默认收起；内容仍在 DOM，展开可见
    for (const id of ['freeze-conservation-explanation', 'freeze-order-explanation']) {
      const item = wrapper.find(`[data-testid="${id}"]`)
      expect(item.exists(), `${id} 应存在`).toBe(true)
      expect(item.classes()).toContain('el-collapse-item')
      const wrap = item.find('.el-collapse-item__wrap') as unknown as { element: HTMLElement }
      expect((wrap.element as HTMLElement).style.display).toBe('none')
    }

    // 可展开：点开 L2 说明后口径文字才占版面
    const l2 = wrapper.find('[data-testid="freeze-conservation-explanation"]')
    await l2.find('.el-collapse-item__header').trigger('click')
    await flushPromises()
    const l2wrap = wrapper.find('[data-testid="freeze-conservation-explanation"] .el-collapse-item__wrap') as unknown as { element: HTMLElement }
    expect((l2wrap.element as HTMLElement).style.display).not.toBe('none')

    // 判定本身（状态徽标 + 三个值）仍在明面上，收起的只是解释
    expect(wrapper.find('[data-testid="freeze-order-status"]').text()).toContain('一致')
    expect(wrapper.find('[data-testid="freeze-order-residual"]').text()).toBe('0.00')

    wrapper.unmount()
  })

  it('冻结对账：有差额时口径说明自动展开——此时它就是判定依据，收起等于只看结论', async () => {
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
    // 单据侧差 -100（冻结 1000、成交 4 吨 @100）；L2 仍然对平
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

    const wrapper = mountComponent({ freezeRecon: true })
    await flushPromises()

    // L2 对平 → 收起；L3 有差额 → 展开
    const l2wrap = wrapper.find('[data-testid="freeze-conservation-explanation"] .el-collapse-item__wrap') as unknown as { element: HTMLElement }
    expect((l2wrap.element as HTMLElement).style.display).toBe('none')
    const l3wrap = wrapper.find('[data-testid="freeze-order-explanation"] .el-collapse-item__wrap') as unknown as { element: HTMLElement }
    expect((l3wrap.element as HTMLElement).style.display).not.toBe('none')
    // 展开的正是差额来源说明（不是一句笼统的「异常」）。
    // 断言「有来源说明段落」而非文案字面量：文案要随企业用户的可读性迭代，
    // 锁死原文会让每次改措辞都误报，而真正要守的是「差额必须给出原因」。
    const explanation = wrapper.find('[data-testid="freeze-order-explanation"]')
    expect(explanation.findAll('.freeze-recon__causes li').length).toBeGreaterThan(0)

    wrapper.unmount()
  })

  it('冻结对账：两个数值块各自声明单位（碳币），不再是一排没有单位的数字', async () => {
    const wrapper = await mountHealthyFreezePanel()

    // unit 属性此前声明未使用：每块声明一次单位，九个数值格共享这一个口径
    expect(wrapper.find('[data-testid="freeze-conservation-unit"]').text()).toBe('碳币')
    expect(wrapper.find('[data-testid="freeze-order-unit"]').text()).toBe('碳币')
    expect(wrapper.findAll('[data-testid="freeze-order-unit"]')).toHaveLength(1)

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

  /**
   * 回归（2026-12-03 用户要求「先隐藏前端页面此处对账内容」）：
   *
   * <p>不传任何 prop 时（= 生产默认形态）冻结对账必须完全不出现，
   * 且不发那 4 个额外分页请求。组件与算法仍在仓库里，需要时显式开启即可恢复。</p>
   */
  it('默认不渲染冻结对账：不传 prop 即隐藏，且不发起额外分页请求', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(wrapper.find('[data-testid="carbon-coin-freeze-panel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="freeze-recon"]').exists()).toBe(false)

    const calledUrls = [
      ...vi.mocked(getMyOrders).mock.calls.map(() => 'my-orders'),
      ...vi.mocked(getMatchResults).mock.calls.map(() => 'auction-results'),
      ...vi.mocked(getMyTrades).mock.calls.map(() => 'my-trades'),
    ]
    expect(calledUrls, '默认隐藏时不得为对账多发请求').toEqual([])
    const txTypes = vi.mocked(getTransactions).mock.calls.map(([params]) => params?.txType)
    for (const hidden of [8, 9, 10, 11]) {
      expect(txTypes).not.toContain(hidden)
    }

    // 隐藏的只是这一块：账户卡、六格统计、既有账本对账都照常
    expect(wrapper.findAll('.pen-stat__value')).toHaveLength(6)
    expect(wrapper.find('[data-testid="ledger-recon"]').exists()).toBe(true)

    wrapper.unmount()
  })
})
