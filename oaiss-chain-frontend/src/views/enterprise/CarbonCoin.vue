<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 碳币资产代币钱包 (Carbon Coin Account)
 * 【路由地址】：/enterprise/carbon-coin/account
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 碳币钱包资产卡片：可用余额 / 冻结中 / 账户余额（含冻结）+ 累计发放 / 回收 / 消费
 *   2. 账户对账：逐笔首尾相接 + 末笔对当前余额，断点指名道姓地摊开
 *   3. 资金交易流水明细表：按类型筛选，含变动前余额与关联单据
 *   4. 兑换配额：三值并列 + 兑换不可逆说明 + 成功后的兑换凭据
 * 【对应后端 Controller & API】：
 *   - CarbonCoinController:
 *     * GET  /api/v1/carbon-coin/account      -> getMyAccount() 获取钱包资产与余额
 *     * GET  /api/v1/carbon-coin/transactions -> getTransactions() 查询资金交易流水（txType 筛选）
 *     * POST /api/v1/carbon-coin/redeem-quota -> redeemQuota() 碳币兑换配额
 *   - EnterpriseController:
 *     * GET  /api/v1/enterprise/quota          -> getQuotaInfo() 兑换凭据里的当前可交易配额
 *     * GET  /api/v1/enterprise/quota/transactions -> getQuotaTransactions() 兑换凭据里的配额流水号
 * ==============================================================================
 */
import { ref, computed, onMounted, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Coin, Lock, RefreshLeft, ShoppingCart, TrendCharts, Wallet } from '@element-plus/icons-vue'
import { getMyAccount, getTransactions, redeemQuota } from '../../api/carbonCoin'
import { getQuotaInfo, getQuotaTransactions } from '../../api/enterprise'
import TermTip from '../../components/TermTip.vue'
import { formatDateTime, formatNumber } from '../../utils/format'
import type {
  CarbonCoinAccountResponse,
  CarbonCoinTransaction,
  CarbonCoinTransactionQuery,
  QuotaTransactionRow,
} from '../../types'
import EmptyHint from '../../components/EmptyHint.vue'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import LedgerReconPanel from '../../components/pen/LedgerReconPanel.vue'
import FreezeReconPanel from '../../components/pen/FreezeReconPanel.vue'
import { getMatchResults, getMyOrders } from '../../api/auction'
import { getMyTrades } from '../../api/trade'
import {
  LEDGER_EPSILON_COIN,
  ledgerBreakRowIds,
  reconcileAccountIdentity,
  reconcileLedger,
} from '../../utils/ledgerReconcile'
import {
  FREEZE_TX_TYPE_FREEZE,
  FREEZE_TX_TYPE_SETTLE_FROZEN,
  FREEZE_TX_TYPE_TRANSFER_FROZEN_OUT,
  FREEZE_TX_TYPE_UNFREEZE,
  ORDER_DIRECTION_BUY,
  TRADE_STATUS_PROCESSING,
  TRADE_TYPE_AUCTION,
  reconcileFreezeConservation,
  reconcileOrderFreeze,
  type FreezeConservationResult,
  type FreezeLedgerRow,
  type FreezeMatchRow,
  type FreezeOrderRow,
  type OrderFreezeRecon,
  type PendingTradeRow,
} from '../../utils/freezeReconcile'
import { COIN_LEDGER_AUDIT_FROM } from '../../config/ledger'

const { t } = useI18n()

/** 数值缺省占位：与「0」严格区分——0 是合法余额，`—` 是「没取到」 */
const NO_DATA = '—'

/**
 * 对账面板的运行期熔断开关。
 * 若线上出现无法解释的误报，热修只需置 false：面板整体退化为「仅展示流水、不判定」，
 * 不动后端、不动数据。
 */
const RECON_ENABLED: boolean = true

const accountData = ref<CarbonCoinAccountResponse | null>(null)
const accountLoading = ref(false)
/**
 * 账户是否取数失败。`accountData === null` 有两种含义：加载中/失败（不知道）
 * 与 响应确实为空。后端 getOrCreateAccount 会自动建户，所以成功响应必非空——
 * 也就是说「没数据」只可能是失败了，不能渲染成「0 余额 / 未激活 / 去赚取」。
 */
const accountLoadFailed = ref(false)

const transactionData = ref<CarbonCoinTransaction[]>([])
const transactionLoading = ref(false)
const transactionLoadFailed = ref(false)
const currentPage = ref(1)
const pageSize = ref(10)
const total = ref(0)

/** 类型筛选。`null` = 全部类型；clearable 可能给空串，因此统一走 activeTxType 归一 */
const filterTxType = ref<number | null>(null)
const activeTxType = computed<number | null>(() => (
  typeof filterTxType.value === 'number' ? filterTxType.value : null
))

/**
 * 累计回收：用「既有」GET /carbon-coin/transactions?txType=6 自取一页（本方案唯一新增读请求），
 * 不在后端新增聚合端点。超过一页时数值降级为「≥」，不写一个假装完整的数。
 */
const CLAWBACK_FETCH_SIZE = 200
const clawbackSum = ref<number | null>(null)
const clawbackTotal = ref(0)
const clawbackExact = ref(false)

const loadAccount = async () => {
  try {
    accountLoading.value = true
    const result = await getMyAccount()
    accountData.value = result
    accountLoadFailed.value = false
  } catch (error) {
    ElMessage.error(t('carbonCoin.loadAccountFailed'))
    accountLoadFailed.value = true
  } finally {
    accountLoading.value = false
  }
}

const loadTransactions = async () => {
  try {
    transactionLoading.value = true
    transactionLoadFailed.value = false
    const params: CarbonCoinTransactionQuery = {
      pageNum: currentPage.value,
      pageSize: pageSize.value,
    }
    // txType 只在真正筛选时出现：不筛选时保持与原调用完全一致的参数形状
    if (activeTxType.value !== null) params.txType = activeTxType.value
    const result = await getTransactions(params)
    transactionData.value = result?.items || []
    total.value = result?.total || 0
  } catch (error) {
    transactionLoadFailed.value = true
    ElMessage.error(t('carbonCoin.loadRecordFailed'))
  } finally {
    transactionLoading.value = false
  }
}

const loadClawbackSummary = async () => {
  try {
    const result = await getTransactions({ txType: 6, page: 1, size: CLAWBACK_FETCH_SIZE })
    const items = result?.items || []
    clawbackSum.value = items.reduce((sum, row) => sum + Number(row.amount || 0), 0)
    clawbackTotal.value = result?.total ?? items.length
    clawbackExact.value = (result?.total ?? items.length) <= items.length
  } catch {
    // 回收合计是次要读数：失败留 null → 渲染 `—`，不影响账户与流水主体
    clawbackSum.value = null
    clawbackTotal.value = 0
    clawbackExact.value = false
  }
}

// ==================== 冻结对账（L2 流水侧 / L3 单据侧） ====================
/**
 * 冻结对账开关（当前默认关闭）。
 *
 * <p><b>为什么默认关闭</b>：这是一块面向审计的对账口径，企业用户在实际使用中
 * 无法据此采取任何动作（既不能改账、也不能撤单），展示出来只会增加理解成本。
 * 2026-12-03 用户明确要求先隐藏，故默认 false：不渲染面板，也不发起 L2/L3 的
 * 四个额外分页请求（txType 8/9/10/11 + my-orders + auction/results + my-trades）。
 *
 * <p><b>为什么不删代码</b>：算法（utils/freezeReconcile.ts）、面板组件与 24 条守卫测试
 * 全部保留。对账本身有价值，只是不适合放在企业端首屏；需要时把调用点改成
 * `:freeze-recon-enabled="true"`（或默认值改回 true）即可原样恢复，无需重写。
 *
 * <p>做成 prop 而不是写死常量，也让测试能锁住两条契约：关闭时不发请求、不渲染；
 * 显式打开时行为与关闭前完全一致。
 */
const props = withDefaults(defineProps<{ freezeReconEnabled?: boolean }>(), {
  freezeReconEnabled: false,
})
const FREEZE_RECON_ENABLED = computed(() => props.freezeReconEnabled !== false)

/**
 * 后端 MAX_PAGE_SIZE = 100（CommonUtils.java:155），超过会被静默夹到 100。
 * 因此这里固定 100：写 200 只会拿到 100 行，totalPages 却按 200 算，必然漏页。
 */
const FREEZE_FETCH_SIZE = 100

/** 页数上限：触顶即 complete = false —— 宁可 PARTIAL，也不假装取全 */
const FREEZE_MAX_PAGES = 20

interface PagedFetch<T> {
  items: T[]
  total: number
  complete: boolean
}

/**
 * 按页取全 + 按 id 去重。
 *
 * <p>完整性是「能下结论」的前提：触页数上限、去重后数量与 total 不符、
 * 翻页途中 total 变化（并发写）——任一发生都置 complete=false，由纯函数降级为 PARTIAL。
 */
const fetchAllPages = async <T extends { id: number }>(
  fetchPage: (page: number, size: number) => Promise<{ items?: T[]; total?: number } | null | undefined>,
): Promise<PagedFetch<T>> => {
  const seen = new Map<number, T>()
  let expectedTotal = 0
  let complete = true
  let page = 1
  let totalPages = 1

  while (page <= totalPages) {
    if (page > FREEZE_MAX_PAGES) {
      complete = false
      break
    }
    const result = await fetchPage(page, FREEZE_FETCH_SIZE)
    const items = result?.items ?? []
    const total = Number(result?.total ?? items.length)
    if (Number.isFinite(total)) {
      if (page === 1) {
        expectedTotal = total
      } else if (total !== expectedTotal) {
        // 翻页途中总数变了：两页不是同一个快照，拼起来必然缺行
        complete = false
      }
      totalPages = Math.ceil(total / FREEZE_FETCH_SIZE)
    }
    for (const item of items) seen.set(item.id, item)
    page += 1
  }

  if (seen.size !== expectedTotal) complete = false
  return { items: [...seen.values()], total: expectedTotal, complete }
}

/** 数值字段缺失 → NaN（让纯函数判「不可解析」），绝不在页面这一层默认成 0 */
const toNumberOrNaN = (value: number | string | null | undefined): number => {
  if (value === null || value === undefined) return Number.NaN
  const num = Number(value)
  return Number.isFinite(num) ? num : Number.NaN
}

const freezeConservation = ref<FreezeConservationResult | null>(null)
const orderFreeze = ref<OrderFreezeRecon | null>(null)
/**
 * 初值即「加载中」（开关打开时）：首屏还没发请求的那一帧里两个结果都是 null，
 * 若初值为 false，面板会把这一帧渲染成「该口径取数失败」。null 只有在加载结束
 * 之后才等于失败。
 */
const freezeLoading = ref(FREEZE_RECON_ENABLED.value)

const FREEZE_TX_TYPES = [
  FREEZE_TX_TYPE_FREEZE,
  FREEZE_TX_TYPE_UNFREEZE,
  FREEZE_TX_TYPE_SETTLE_FROZEN,
  FREEZE_TX_TYPE_TRANSFER_FROZEN_OUT,
]

/**
 * L2 取数：逐类型（8/9/10/11）翻页取全，只用既有的 GET /carbon-coin/transactions，
 * 不新增聚合端点；不用 balanceBefore/After 反推冻结（10/11 的 before == after，反推必错）。
 */
const loadFreezeConservation = async (): Promise<FreezeConservationResult> => {
  const pages = await Promise.all(
    FREEZE_TX_TYPES.map((txType) => fetchAllPages((page, size) => getTransactions({ txType, page, size }))),
  )

  const rowsById = new Map<number, FreezeLedgerRow>()
  let complete = true
  let expectedTotal = 0
  for (const result of pages) {
    complete = complete && result.complete
    expectedTotal += result.total
    for (const row of result.items) {
      rowsById.set(row.id, {
        id: row.id,
        txType: row.txType,
        amount: toNumberOrNaN(row.amount),
        at: row.createdAt,
      })
    }
  }

  return reconcileFreezeConservation({
    rows: [...rowsById.values()],
    accountFrozen: accountData.value?.frozenBalance ?? null,
    complete,
    expectedTotal,
    auditFrom: COIN_LEDGER_AUDIT_FROM,
  })
}

/**
 * L3 取数：只查 direction=1 的买入挂单（卖单冻结配额，单位不同）与本人相关撮合结果，
 * 外加本人作为买方的待审拍卖交易。
 *
 * <p>三个都是**既有** GET，`direction` / `tradeType` / `status` / `identity` 都是后端既有查询参数，
 * 这里只是第一次用上。`status` 在 TradeController 是 Integer，故必须传 1(PROCESSING)——
 * 传 `PROCESSING` 字面量会被 Spring 绑定失败（400），而不是「查不到」。
 */
const loadOrderFreeze = async (): Promise<OrderFreezeRecon> => {
  const [orderPages, matchPages, pendingPages] = await Promise.all([
    fetchAllPages((page, size) => getMyOrders({ direction: ORDER_DIRECTION_BUY, page, size })),
    fetchAllPages((page, size) => getMatchResults({ page, size })),
    fetchAllPages((page, size) => getMyTrades({
      tradeType: TRADE_TYPE_AUCTION,
      status: TRADE_STATUS_PROCESSING,
      identity: 'buyer',
      pageNum: page,
      pageSize: size,
    })),
  ])

  const orders: FreezeOrderRow[] = orderPages.items.map((order) => ({
    id: order.id,
    orderNo: order.orderNo,
    direction: toNumberOrNaN(order.direction),
    price: toNumberOrNaN(order.price),
    quantity: toNumberOrNaN(order.quantity),
    matchedQuantity: toNumberOrNaN(order.matchedQuantity),
    // 缺失就是「不知道」：传给纯函数 null，由它判 UNVERIFIABLE，不在这里补 0
    frozenAmount: order.frozenAmount === null || order.frozenAmount === undefined
      ? null
      : toNumberOrNaN(order.frozenAmount),
    status: toNumberOrNaN(order.status),
    createdAt: order.createdAt,
  }))

  const matches: FreezeMatchRow[] = matchPages.items.map((match) => ({
    id: match.id,
    buyOrderId: match.buyOrderId,
    buyerId: match.buyerId,
    matchedQuantity: toNumberOrNaN(match.matchedQuantity),
    settlementPrice: toNumberOrNaN(match.settlementPrice),
    totalAmount: toNumberOrNaN(match.totalAmount),
    status: match.status,
    settledAt: match.settledAt,
    // 待审归属的唯一依据（match.status/settledAt 对待审不再是 SETTLED）
    transactionId: match.transactionId ?? null,
    // 历史窗口判定：修复前口径的撮合金额不可复核
    createdAt: match.createdAt ?? null,
  }))

  const pendingTrades: PendingTradeRow[] = pendingPages.items.map((trade) => ({
    id: trade.id,
    tradeType: toNumberOrNaN(trade.tradeType),
    status: toNumberOrNaN(trade.status),
    buyerId: trade.buyerId ?? null,
    totalAmount: toNumberOrNaN(trade.totalAmount),
    auditStatus: trade.auditStatus ?? null,
  }))

  return reconcileOrderFreeze({
    orders,
    matches,
    pendingTrades,
    pendingComplete: pendingPages.complete,
    accountFrozen: accountData.value?.frozenBalance ?? null,
    ordersComplete: orderPages.complete,
    matchesComplete: matchPages.complete,
    ordersTotal: orderPages.total,
    matchesTotal: matchPages.total,
    pendingTotal: pendingPages.total,
    selfUserId: accountData.value?.userId ?? null,
    auditFrom: COIN_LEDGER_AUDIT_FROM,
  })
}

/**
 * L2/L3 独立取数：allSettled 保证一路失败不会连坐另一路，也不会冒泡成账户级错误。
 * 失败的那一路置 null，面板渲染「无法判定」，账户/流水/兑换照常。
 */
const loadFreezeRecon = async () => {
  if (!FREEZE_RECON_ENABLED.value) return
  freezeLoading.value = true
  try {
    const [conservation, orderResult] = await Promise.allSettled([
      loadFreezeConservation(),
      loadOrderFreeze(),
    ])
    freezeConservation.value = conservation.status === 'fulfilled' ? conservation.value : null
    orderFreeze.value = orderResult.status === 'fulfilled' ? orderResult.value : null
  } finally {
    freezeLoading.value = false
  }
}

const onSizeChange = (size: number) => {
  pageSize.value = size
  currentPage.value = 1
  loadTransactions()
}
const onCurrentChange = (page: number) => {
  currentPage.value = page
  loadTransactions()
}

/** 筛选变化回到第 1 页：否则会停在超出范围的页码上显示空表 */
watch(activeTxType, () => {
  currentPage.value = 1
  loadTransactions()
})

// ==================== 行类型（按行判定，不按 txType 单值猜） ====================
/**
 * 行类型按 txType 与关联字段共同判定，顺序很重要：
 *  1. **先认 8/9/10/11**（本轮新增的冻结语义）。它们与 2/3 的关联字段形状可能相同，
 *     必须先按类型认领，否则冻结行会被误标成「购买/出售」。
 *  2. **再保留 2/3 的历史启发式**（`relatedQuota` 为空 + 有 tradeId）。cutover 之前
 *     产生的 P2P 行没有独立类型可用，只能靠这个约定识别；删掉启发式会让历史 P2P 行
 *     被标成「出售/购买」——历史数据不可改，但显示不能撒谎。
 *  3. 1 是充值端点下线前的历史值；4 是历史转账（已下线，永久保留）。
 */
type CoinRowKind =
  | 'recharge_legacy'
  | 'buy'
  | 'sell'
  | 'p2p_out'
  | 'p2p_in'
  | 'legacy'
  | 'issue'
  | 'clawback'
  | 'redeem'
  | 'freeze'
  | 'unfreeze'
  | 'settle'
  | 'p2p_out_v2'
  | 'unknown'

const coinRowKind = (row: CarbonCoinTransaction): CoinRowKind => {
  const hasQuota = row.relatedQuota !== null && row.relatedQuota !== undefined
  const hasTrade = row.relatedTradeId !== null && row.relatedTradeId !== undefined
  // 1) 本轮新增的四类：类型本身就是语义，不看关联字段
  switch (row.txType) {
    case 8: return 'freeze'
    case 9: return 'unfreeze'
    case 10: return 'settle'
    case 11: return 'p2p_out_v2'
    default: break
  }
  // 2) 历史启发式（cutover 之前的行只有这一条识别路径）
  if (row.txType === 3) return hasQuota ? 'sell' : 'p2p_out'
  if (row.txType === 2) return !hasQuota && hasTrade ? 'p2p_in' : 'buy'
  if (row.txType === 1) return 'recharge_legacy'
  switch (row.txType) {
    case 4: return 'legacy'
    case 5: return 'issue'
    case 6: return 'clawback'
    case 7: return 'redeem'
    default: return 'unknown'
  }
}

const ROW_KIND_LABEL: Record<CoinRowKind, string> = {
  recharge_legacy: 'carbonCoin.txTypeRechargeLegacy',
  buy: 'carbonCoin.txTypeBuy',
  sell: 'carbonCoin.txTypeSell',
  p2p_out: 'carbonCoin.txTypeP2POut',
  p2p_in: 'carbonCoin.txTypeP2PIn',
  legacy: 'carbonCoin.txTypeLegacy',
  issue: 'carbonCoin.txTypeIssue',
  clawback: 'carbonCoin.txTypeClawback',
  redeem: 'carbonCoin.txTypeRedeem',
  freeze: 'carbonCoin.txTypeFreeze',
  unfreeze: 'carbonCoin.txTypeUnfreeze',
  settle: 'carbonCoin.txTypeSettleFrozen',
  p2p_out_v2: 'carbonCoin.txTypeTransferOut',
  unknown: 'common.status',
}

const ROW_KIND_TAG: Record<CoinRowKind, string> = {
  recharge_legacy: 'success',
  buy: 'danger',
  sell: 'success',
  p2p_out: 'warning',
  p2p_in: 'success',
  legacy: 'warning',
  issue: 'success',
  clawback: 'warning',
  redeem: 'danger',
  // 冻结类：金额离开可用余额但仍在账户内，用 warning/info 与「真实支出」区分
  freeze: 'warning',
  unfreeze: 'info',
  settle: 'danger',
  p2p_out_v2: 'warning',
  unknown: 'info',
}

/**
 * 余额真正增加的几类：金额符号跟「可用余额的增减」走，与两列「变动前/后余额」自洽。
 * - unfreeze（9）可用余额真的增加 → 标 +；
 * - freeze（8）可用余额减少 → 负号；
 * - settle（10）足额扣划时可用余额不变、p2p_out_v2（11）卖方可用余额不变 → 无符号，
 *   去由类型标签 + 关联单据表达（与列上前后值相等的自洽性一致）。
 */
const POSITIVE_KINDS: CoinRowKind[] = ['recharge_legacy', 'sell', 'p2p_in', 'issue', 'unfreeze']

const getTransactionTypeText = (row: CarbonCoinTransaction) => t(ROW_KIND_LABEL[coinRowKind(row)])
const getTransactionTypeTag = (row: CarbonCoinTransaction) => ROW_KIND_TAG[coinRowKind(row)]
const getAmountClass = (row: CarbonCoinTransaction) => (
  POSITIVE_KINDS.includes(coinRowKind(row)) ? 'amount-positive' : 'amount-negative'
)
const formatAmount = (row: CarbonCoinTransaction) => {
  const prefix = POSITIVE_KINDS.includes(coinRowKind(row)) ? '+' : ''
  return prefix + formatNumber(row.amount)
}

/** 关联单据跳转路径：只认结构化字段，绝不从 remark 文本里猜编号 */
const reportPath = (id: number) => `/enterprise/carbon/reports/${id}`
const tradePath = (id: number) => `/enterprise/trading/orders/${id}`

// ==================== 对账 ====================
const recon = computed(() => {
  if (!RECON_ENABLED) return null
  return reconcileLedger(
    transactionData.value.map((row) => ({
      id: row.id,
      before: row.balanceBefore,
      after: row.balanceAfter,
      at: row.createdAt,
      label: row.txNo,
    })),
    {
      currentBalance: accountData.value ? Number(accountData.value.balance || 0) : null,
      isNewestPage: currentPage.value === 1,
      hasOlderRows: total.value > currentPage.value * pageSize.value,
      // 筛选态下流水天然不连续：此时做链式校验必然误报，结构上直接拒绝判定
      nonContiguous: activeTxType.value !== null,
      // cutover 之前的流水由 D1-D3 缺陷产生（数值是编造的），不迁移、不重算：
      // 只对审计起点之后的段下结论，历史段如实计数但不下判定。
      auditFrom: COIN_LEDGER_AUDIT_FROM,
      epsilon: LEDGER_EPSILON_COIN,
    },
  )
})

const transactionLabelOf = computed<Record<number, string>>(() => {
  const map: Record<number, string> = {}
  for (const row of transactionData.value) {
    map[row.id] = `${row.txNo} ${formatDateTime(row.createdAt)}`
  }
  return map
})

const breakRowIds = computed(() => ledgerBreakRowIds(recon.value))
const transactionRowClass = ({ row }: { row: CarbonCoinTransaction }) => (
  breakRowIds.value.has(row.id) ? 'ledger-break-row' : ''
)

/**
 * 恒等式校验：只在「累计回收已完整取到」时计算。否则回收是个下界，
 * 残差必然为负且是取样假象——宁可不显示，也不给一个错的差额。
 *
 * <p><b>参与过 P2P 转让的账户，恒等式本就不成立</b>：P2P 转出只减冻结与对方余额，
 * 不进 totalIssued / totalSpent（口径外变动）。今天任何参与过 P2P 的账户都会看到
 * 「口径差额」红标——这是既有的假红。本轮新增 11 号类型会让它更显眼，
 * 所以这里先判「页内是否出现 P2P 动账」，出现即不下判定，并给出原因。
 *
 * <p><b>诚实边界</b>：判定依据是**当前已加载的页内行**（没有后端聚合口径可用）。
 * 更早的 P2P 行没加载出来时，恒等式仍可能因口径外变动而不平——
 * 那时显示的「口径差额」是真实残差，提示文案已说明它来自哪些口径外变动。
 */
const hasP2PMovement = computed(() => transactionData.value.some((row) => {
  const hasQuota = row.relatedQuota !== null && row.relatedQuota !== undefined
  // 11 = 卖方冻结转出（新）；2/3 + relatedQuota 为空 = 历史 P2P 收付（旧约定）
  if (row.txType === 11) return true
  return (row.txType === 2 || row.txType === 3) && !hasQuota
}))

const identity = computed(() => {
  const acc = accountData.value
  if (!acc || clawbackSum.value === null || !clawbackExact.value) return null
  // 出现 P2P 动账：口径外变动，恒等式不适用——此时给绿是假绿、给红是假红，只能不下判定
  if (hasP2PMovement.value) return null
  return reconcileAccountIdentity({
    issued: Number(acc.totalIssued || 0),
    clawback: clawbackSum.value,
    spent: Number(acc.totalSpent || 0),
    available: Number(acc.balance || 0),
    frozen: Number(acc.frozenBalance || 0),
  })
})

/** 恒等式「不可判定」的原因；为空表示按正常口径判定 */
const identityUnavailableReason = computed(() => {
  const acc = accountData.value
  if (!acc || clawbackSum.value === null || !clawbackExact.value) return ''
  if (!hasP2PMovement.value) return ''
  return t('carbonCoin.equationP2PExcluded')
})

const formatSigned = (value: number) => `${value > 0 ? '+' : ''}${formatNumber(value, '-', 2)}`

const identityText = computed(() => {
  const acc = accountData.value
  const result = identity.value
  if (!acc || !result) return ''
  return t('carbonCoin.equationText', {
    issued: formatNumber(acc.totalIssued),
    clawback: formatNumber(clawbackSum.value),
    spent: formatNumber(acc.totalSpent),
    expected: formatNumber(result.expected),
    available: formatNumber(acc.balance),
    frozen: formatNumber(acc.frozenBalance),
    actual: formatNumber(result.actual),
  })
})

const identityResidual = computed(() => {
  const result = identity.value
  if (!result || result.status === 'MATCHED') return ''
  return t('carbonCoin.equationResidual', { residual: formatSigned(result.residual) })
})

// ==================== 类型筛选选项 ====================
// 8-11 是本轮新增的冻结语义：不加进筛选器，用户就无法单独查「冻结/解冻/扣划」，
// 而这些正是对账时最需要对着看的那几笔。
const TX_TYPE_VALUES = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11]
const TX_TYPE_LABEL_KEYS: Record<number, string> = {
  1: 'carbonCoin.txTypeRechargeLegacy',
  2: 'carbonCoin.txTypeBuy',
  3: 'carbonCoin.txTypeSell',
  4: 'carbonCoin.txTypeLegacy',
  5: 'carbonCoin.txTypeIssue',
  6: 'carbonCoin.txTypeClawback',
  7: 'carbonCoin.txTypeRedeem',
  8: 'carbonCoin.txTypeFreeze',
  9: 'carbonCoin.txTypeUnfreeze',
  10: 'carbonCoin.txTypeSettleFrozen',
  11: 'carbonCoin.txTypeTransferOut',
}
const txTypeOptions = computed(() => TX_TYPE_VALUES.map((value) => ({
  value,
  label: t(TX_TYPE_LABEL_KEYS[value]),
})))

// ==================== 兑换配额 ====================

const redeemDialogVisible = ref(false)
const redeemAmount = ref<number | null>(null)
const redeemSubmitting = ref(false)
const redeemReceiptVisible = ref(false)
const redeemReceipt = ref<{ coinTxNo: string; quotaTxNo: string; tradable: string } | null>(null)

const openRedeemDialog = () => {
  redeemAmount.value = null
  redeemDialogVisible.value = true
}

/**
 * 从错误里取业务码与后端文案。
 * HTTP 400 走 axios 的 reject 分支（`response.data.code`），HTTP 200 带业务码时
 * 走 BusinessApiError（`businessCode`/`payload.message`）——两种形态都要认。
 */
const readBusinessError = (error: unknown): { code?: number; message?: string } => {
  const source = error as {
    businessCode?: number
    payload?: { message?: string }
    response?: { data?: { code?: number; message?: string } }
    serverMessage?: string
  }
  return {
    code: source?.businessCode ?? source?.response?.data?.code,
    message: source?.payload?.message ?? source?.response?.data?.message ?? source?.serverMessage,
  }
}

/** 兑换凭据：三个值全部来自既有接口；任一取不到就明说取不到，不拼凑 */
const loadRedeemReceipt = async () => {
  // 碳币流水号取刷新后首页最新一条 txType=7（首页按时间倒序）
  const coinRow = transactionData.value.find((row) => row.txType === 7)

  let quotaRow: QuotaTransactionRow | undefined
  let tradable: string | undefined
  try {
    const [quotaPage, quotaInfo] = await Promise.all([getQuotaTransactions(1, 5), getQuotaInfo()])
    quotaRow = (quotaPage?.items || []).find((row) => row.changeType === 'INCREASE')
    const tradableValue = quotaInfo?.tradableQuota
    tradable = tradableValue === null || tradableValue === undefined
      ? undefined
      : formatNumber(tradableValue, '-', 4)
  } catch {
    quotaRow = undefined
    tradable = undefined
  }

  if (!coinRow || !quotaRow || tradable === undefined) {
    redeemReceipt.value = null
  } else {
    redeemReceipt.value = {
      coinTxNo: coinRow.txNo,
      quotaTxNo: quotaRow.txNo,
      tradable,
    }
  }
  redeemReceiptVisible.value = true
}

const submitRedeem = async () => {
  const amount = Number(redeemAmount.value || 0)
  if (amount <= 0) {
    ElMessage.warning(t('carbonCoin.redeemAmountRequired'))
    return
  }
  if (accountData.value && amount > Number(accountData.value.balance)) {
    ElMessage.warning(t('carbonCoin.redeemExceedsBalance'))
    return
  }
  redeemSubmitting.value = true
  try {
    // suppressErrorMessage：由下面按 businessCode 分流成更具体的说明，
    // 避免全局拦截器先弹一条笼统错误再弹我们这条
    await redeemQuota(amount, { suppressErrorMessage: true })
    ElMessage.success(t('carbonCoin.redeemSuccess'))
    redeemDialogVisible.value = false
    await Promise.all([loadAccount(), loadTransactions(), loadClawbackSummary()])
    // 兑换后冻结不变，但账户对象已刷新：重算一次，避免面板拿着旧快照下结论
    await loadFreezeRecon()
    await loadRedeemReceipt()
  } catch (error: unknown) {
    const { code, message } = readBusinessError(error)
    if (code === 4005) {
      // 「我明明有 300」→ 把可用/冻结/本次需一次摊开
      ElMessage.error(t('carbonCoin.redeemInsufficientDetail', {
        available: formatNumber(accountData.value?.balance ?? 0),
        frozen: formatNumber(accountData.value?.frozenBalance ?? 0),
        amount: formatNumber(amount),
      }))
    } else if (code === 4004) {
      ElMessage.error(t('carbonCoin.redeemAccountRestricted'))
    } else {
      ElMessage.error(message || t('carbonCoin.redeemFailed'))
    }
  } finally {
    redeemSubmitting.value = false
  }
}

onMounted(async () => {
  // 账户先到：L2/L3 都要用 accountData.frozenBalance / userId，且绝不重复请求账户
  await loadAccount()
  loadTransactions()
  loadClawbackSummary()
  await loadFreezeRecon()
})

/**
 * 首屏统计条：六格＝同一笔资产的两个约束（可用 / 冻结）+ 合计，再加三个累计口径。
 * 未取到一律渲染 `—`；冻结与合计都由已返回的账户字段推导，不新增接口。
 */
const accountStats = computed(() => {
  const acc = accountData.value
  const available = acc ? Number(acc.balance || 0) : null
  const frozen = acc ? Number(acc.frozenBalance || 0) : null
  const holdings = available !== null && frozen !== null ? available + frozen : null

  const clawbackValue = clawbackSum.value === null
    ? NO_DATA
    : clawbackExact.value
      ? Number(clawbackSum.value.toFixed(2))
      // 超过一页：只统计了最近 N 笔，用「≥」表达下界
      : `≥${formatNumber(clawbackSum.value, '0', 2)}`

  return [
    {
      label: t('carbonCoin.availableBalance'),
      value: available !== null ? Number(available.toFixed(2)) : NO_DATA,
      unit: t('carbonCoin.unit'),
      delta: t('carbonCoin.statBalanceHint'),
      tone: 'neu' as const,
      icon: Wallet,
    },
    {
      label: t('carbonCoin.frozenBalance'),
      value: frozen !== null ? Number(frozen.toFixed(2)) : NO_DATA,
      unit: t('carbonCoin.unit'),
      delta: t('carbonCoin.statFrozenHint'),
      tone: frozen ? ('neg' as const) : ('neu' as const),
      icon: Lock,
    },
    {
      // 沿用既有键 carbonCoin.balance（e2e 断言「账户余额」可见），语义改为「含冻结的合计」
      label: t('carbonCoin.balance'),
      value: holdings !== null ? Number(holdings.toFixed(2)) : NO_DATA,
      unit: t('carbonCoin.unit'),
      delta: acc
        ? t('carbonCoin.statHoldingsHint', {
          available: formatNumber(available),
          frozen: formatNumber(frozen),
        })
        : t('carbonCoin.statBalanceHint'),
      tone: 'neu' as const,
      icon: Coin,
    },
    {
      label: t('carbonCoin.totalIssued'),
      value: acc ? Number((acc.totalIssued || 0).toFixed(2)) : NO_DATA,
      unit: t('carbonCoin.unit'),
      delta: t('carbonCoin.statIssuedHint'),
      tone: 'pos' as const,
      icon: TrendCharts,
    },
    {
      label: t('carbonCoin.totalClawback'),
      value: clawbackValue,
      unit: t('carbonCoin.unit'),
      delta: clawbackSum.value === null || clawbackExact.value
        ? t('carbonCoin.statClawbackHint')
        // 只有「取到了但超过一页」才提示这是下界；取数失败不能伪装成取样提示
        : t('carbonCoin.statClawbackPartial', {
          count: Math.min(clawbackTotal.value, CLAWBACK_FETCH_SIZE),
          total: clawbackTotal.value,
        }),
      tone: 'neu' as const,
      icon: RefreshLeft,
    },
    {
      label: t('carbonCoin.totalConsume'),
      value: acc ? Number((acc.totalSpent || 0).toFixed(2)) : NO_DATA,
      unit: t('carbonCoin.unit'),
      delta: t('carbonCoin.statConsumeHint'),
      tone: 'neu' as const,
      icon: ShoppingCart,
    },
  ]
})

/**
 * 对账面板的说明文字。
 *
 * <p>历史区间的笔数必须显式说出来：本轮之前 D2/D3 写下的 before/after 是编造的，
 * 那些行「没报断点」不是因为对上了，而是因为它们不在判定范围内。
 * 只显示「已核对 N 笔」会让读者以为整本账都核过了。
 */
const reconMeta = computed(() => {
  const result = recon.value
  if (!result) return t('carbonCoin.reconcileMeta')
  if (result.historyCount > 0) {
    return t('carbonCoin.reconcileMetaAudited', {
      since: formatDateTime(COIN_LEDGER_AUDIT_FROM),
      count: result.historyCount,
    })
  }
  return t('common.recon.checked', { count: result.checked })
})
</script>

<template>
  <section class="carbon-coin-page pen-enter">
    <PageHeader
      :title="t('carbonCoin.title')"
      :description="t('pageHints.carbonCoin')"
      :crumbs="[t('menu.accountManage'), t('menu.carbonCoinAccount')]"
    />

    <div class="account-info" data-testid="carbon-coin-status-card">
      <p class="info-label">{{ t('carbonCoin.accountInfo') }}<TermTip term="carbonCoin" /></p>
      <StatStrip :items="accountStats" :loading="accountLoading" />
      <!-- 兑换配额：碳币的唯一出口。碳币不支持提现，只能换回配额用于履约或挂单。 -->
      <div class="redeem-action">
        <el-button
          type="primary"
          :icon="ShoppingCart"
          :disabled="!accountData || Number(accountData.balance) <= 0"
          data-testid="redeem-quota-btn"
          @click="openRedeemDialog"
        >
          {{ t('carbonCoin.redeemQuota') }}
        </el-button>
        <span class="field-hint">{{ t('carbonCoin.redeemQuotaHint') }}</span>
      </div>
    </div>

    <!-- 只在「确实没有账户数据」时引导去赚取；加载失败时不能给出这个业务结论 -->
    <EmptyHint
      v-if="!accountData && !accountLoading && !accountLoadFailed"
      :description="t('nextSteps.emptyCoinTip')"
      :action-text="t('nextSteps.emptyCoinAction')"
      to="/enterprise/trading/market"
    />

    <!-- 账户对账：账本首尾相接 + 末笔对可用余额。差异分三类语气，不混成一个红叉 -->
    <DataPanel
      v-if="recon"
      :title="t('carbonCoin.reconcileTitle')"
      :meta="reconMeta"
      data-testid="carbon-coin-recon-panel"
    >
      <LedgerReconPanel
        :recon="recon"
        :unit="t('carbonCoin.unit')"
        :break-cause="t('carbonCoin.breakCause')"
        :label-of="transactionLabelOf"
        :fraction-digits="2"
        :identity="identity"
        :identity-label="t('carbonCoin.equationLabel')"
        :identity-text="identityText"
        :identity-residual="identityResidual"
        :identity-unavailable-reason="identityUnavailableReason"
      />
    </DataPanel>

    <!-- 冻结对账：L2 账户冻结 vs 冻结类流水求和；L3 账户冻结 vs 买入挂单剩余冻结。
         两条口径独立呈现，L2 对平推不出 L3 对平，反之亦然。 -->
    <DataPanel
      v-if="FREEZE_RECON_ENABLED"
      :title="t('carbonCoin.freezeReconTitle')"
      :meta="t('carbonCoin.freezeReconMeta')"
      data-testid="carbon-coin-freeze-panel"
    >
      <FreezeReconPanel
        :conservation="freezeConservation"
        :order-freeze="orderFreeze"
        :unit="t('carbonCoin.unit')"
        :fraction-digits="2"
        :loading="freezeLoading"
      />
    </DataPanel>

    <DataPanel :title="t('carbonCoin.txRecord')" :meta="t('common.total', { count: total })" :error="transactionLoadFailed" @retry="loadTransactions">
      <!-- 类型筛选：后端 txType 参数早已实现，此前前端从未传过 -->
      <template #actions>
        <el-select
          v-model="filterTxType"
          :placeholder="t('carbonCoin.filterTxType')"
          clearable
          class="tx-filter"
          data-testid="tx-type-filter"
        >
          <el-option :label="t('carbonCoin.filterAll')" :value="null" />
          <el-option v-for="opt in txTypeOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
        </el-select>
      </template>

      <el-table :data="transactionData" v-loading="transactionLoading" :row-class-name="transactionRowClass">
        <el-table-column :label="t('common.colIndex')" width="80">
          <template #default="scope">
            {{ (currentPage - 1) * pageSize + scope.$index + 1 }}
          </template>
        </el-table-column>
        <el-table-column prop="txNo" :label="t('carbonCoin.colTxNo')" min-width="180" />
        <el-table-column prop="txType" :label="t('carbonCoin.colTxType')" min-width="120">
          <template #default="{ row }">
            <el-tag :type="getTransactionTypeTag(row)">
              {{ getTransactionTypeText(row) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="amount" :label="t('carbonCoin.colAmount')" min-width="120">
          <template #default="{ row }">
            <span :class="getAmountClass(row)">
              {{ formatAmount(row) }}
            </span>
          </template>
        </el-table-column>
        <!-- 变动前余额：与变动后并列，流水是否首尾相接一眼可查 -->
        <el-table-column prop="balanceBefore" :label="t('carbonCoin.colBalanceBefore')" min-width="120">
          <template #default="{ row }">{{ formatNumber(row.balanceBefore) }}</template>
        </el-table-column>
        <el-table-column prop="balanceAfter" :label="t('carbonCoin.colBalanceAfter')" min-width="120">
          <template #default="{ row }">{{ formatNumber(row.balanceAfter) }}</template>
        </el-table-column>
        <!-- 关联单据：只认结构化字段，缺省 '-' -->
        <el-table-column :label="t('carbonCoin.colRelated')" min-width="180">
          <template #default="{ row }">
            <router-link
              v-if="row.relatedReportId"
              class="related-link"
              :to="reportPath(row.relatedReportId)"
            >
              {{ t('carbonCoin.linkReport', { id: row.relatedReportId }) }}
            </router-link>
            <router-link
              v-else-if="row.relatedTradeId"
              class="related-link"
              :to="tradePath(row.relatedTradeId)"
            >
              {{ t('carbonCoin.linkTrade', { id: row.relatedTradeId }) }}
            </router-link>
            <span v-else-if="row.relatedQuota !== null && row.relatedQuota !== undefined" class="related-quota">
              {{ t('carbonCoin.relatedQuotaArrow', { amount: formatNumber(row.relatedQuota, '-', 4) }) }}
            </span>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column prop="remark" :label="t('carbonCoin.colRemark')" min-width="200" show-overflow-tooltip />
        <el-table-column prop="createdAt" :label="t('carbonCoin.colTime')" min-width="170">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </el-table-column>
      </el-table>

      <template #footer>
        <el-pagination
          v-model:current-page="currentPage"
          v-model:page-size="pageSize"
          background
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next, jumper"
          :total="total"
          @size-change="onSizeChange"
          @current-change="onCurrentChange"
        />
      </template>
    </DataPanel>

    <!-- 兑换配额弹窗：碳币 → 配额（1 枚 = 1 吨） -->
    <el-dialog
      v-model="redeemDialogVisible"
      :title="t('carbonCoin.redeemQuota')"
      width="520px"
      destroy-on-close
      data-testid="redeem-quota-dialog"
    >
      <el-form label-width="140px">
        <el-form-item :label="t('carbonCoin.redeemAmount')">
          <el-input-number
            v-model="redeemAmount"
            :min="0.01"
            :precision="2"
            :step="10"
            style="width: 220px"
            data-testid="redeem-amount-input"
          />
          <span class="field-hint">{{ t('carbonCoin.redeemQuotaHint') }}</span>
        </el-form-item>
        <!-- 三值并列：可用 / 冻结 / 本次最多可兑（= 可用，冻结部分不可兑换） -->
        <el-form-item :label="t('carbonCoin.redeemAvailable')">
          <span>{{ formatNumber(accountData?.balance ?? 0) }}</span>
        </el-form-item>
        <el-form-item :label="t('carbonCoin.redeemFrozen')">
          <span>{{ formatNumber(accountData?.frozenBalance ?? 0) }}</span>
        </el-form-item>
        <el-form-item :label="t('carbonCoin.redeemMax')">
          <span>{{ formatNumber(accountData?.balance ?? 0) }}</span>
        </el-form-item>
      </el-form>
      <!-- 不可逆说明：碳币不能提现、不能换回法币（PRO §4.5 REQ-QUOTA-01） -->
      <p class="redeem-note">{{ t('carbonCoin.redeemIrreversible') }}</p>
      <template #footer>
        <el-button @click="redeemDialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="redeemSubmitting" data-testid="redeem-confirm" @click="submitRedeem">
          {{ t('common.confirm') }}
        </el-button>
      </template>
    </el-dialog>

    <!-- 兑换凭据：三个值都来自既有接口，取不到就明说取不到 -->
    <el-dialog
      v-model="redeemReceiptVisible"
      :title="t('carbonCoin.redeemReceiptTitle')"
      width="480px"
      data-testid="redeem-receipt-dialog"
    >
      <el-descriptions v-if="redeemReceipt" :column="1" border>
        <el-descriptions-item :label="t('carbonCoin.redeemReceiptCoin')">
          {{ redeemReceipt.coinTxNo }}
        </el-descriptions-item>
        <el-descriptions-item :label="t('carbonCoin.redeemReceiptQuota')">
          {{ redeemReceipt.quotaTxNo }}
        </el-descriptions-item>
        <el-descriptions-item :label="t('carbonCoin.redeemReceiptTradable')">
          {{ redeemReceipt.tradable }}
        </el-descriptions-item>
      </el-descriptions>
      <p v-else class="receipt-missing" data-testid="redeem-receipt-missing">
        {{ t('carbonCoin.redeemReceiptMissing') }}
      </p>
      <template #footer>
        <el-button type="primary" @click="redeemReceiptVisible = false">{{ t('common.close') }}</el-button>
      </template>
    </el-dialog>

  </section>
</template>

<style scoped>
.carbon-coin-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.account-info {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}

.info-label {
  display: inline-flex;
  align-items: center;
  margin: 0;
  font-size: var(--fs-caption);
  font-weight: 500;
  line-height: 1.4;
  color: var(--pen-faint);
}

.amount-positive {
  color: var(--pen-success);
  font-weight: 600;
}

.amount-negative {
  color: var(--pen-danger);
  font-weight: 600;
}

.tx-filter {
  width: 160px;
}

.related-link {
  color: var(--pen-chart);
  text-decoration: none;
}

.related-link:hover {
  text-decoration: underline;
}

.related-quota {
  color: var(--pen-muted);
}

.redeem-note {
  margin: var(--space-2) 0 0;
  font-size: var(--fs-caption);
  line-height: 1.6;
  color: var(--pen-warning);
}

.receipt-missing {
  margin: 0;
  font-size: var(--fs-caption);
  line-height: 1.6;
  color: var(--pen-warning);
}

/* 对账断点命中的两行（较新一笔 + 配对的较旧一笔）同底色，便于人眼成对查看 */
:deep(.el-table__row.ledger-break-row > td.el-table__cell) {
  background-color: var(--pen-warning-soft) !important;
}
</style>
