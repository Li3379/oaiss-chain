<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 碳配额集中竞价与双向拍卖大厅 (Double Auction Market)
 * 【路由地址】：/enterprise/trading/market
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 资产状态卡片：可用碳币资金余额、当前可用碳配额吨数、市场 AI 参考基准价
 *   2. 买卖委托报单面板：支持买入（申购）与卖出（出让）限价报单录入与提交防抖
 *   3. 订单簿深度盘口：实时呈现买一至买五、卖一至卖五挂单队列及撮合深度
 *   4. 我的挂单与成交历史：切换查看当前企业的委托报单及撮合成交出清记录
 *   5. AI 智能履约采购顾问：根据当前排碳和缺口推演采购时机与履约成本
 * 【对应后端 Controller & API】：
 *   - DoubleAuctionController:
 *     * POST /api/v1/auction/buy       -> submitBuyOrder() 提交买入委托挂单
 *     * POST /api/v1/auction/sell      -> submitSellOrder() 提交卖出委托挂单
 *     * GET  /api/v1/auction/orders    -> getAuctionOrders() 查询市场订单簿盘口
 *     * GET  /api/v1/auction/my-orders -> getMyOrders() 查询企业自身挂单
 *     * GET  /api/v1/auction/results   -> getMatchResults() 查询撮合成交结果
 *   - CarbonCoinController:
 *     * GET  /api/v1/carbon-coin/account -> getMyAccount() 获取碳币钱包资产
 * ==============================================================================
 */
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { CircleCheck, Cpu, Histogram, InfoFilled, PriceTag, Wallet } from '@element-plus/icons-vue'
import type { FormInstance, FormItemRule, FormRules } from 'element-plus'
import {
  getAuctionOrders,
  getMatchResults,
  getMyOrders,
  submitBuyOrder,
  submitSellOrder,
  cancelAuctionOrder,
  amendAuctionOrder,
  getProcurementAdvice,
  type ProcurementAdviceResponse,
} from '../../api/auction'
import { getMyAccount } from '../../api/carbonCoin'
import { getMyReports } from '../../api/carbon'
import { getMarketPrice } from '../../api/marketPrediction'
import { getEnterpriseInfo } from '../../api/enterprise'
import { useCertificateStatus } from '../../composables/useCertificateStatus'
import type { AuctionOrderRequest, AuctionOrderResponse, MatchingResultResponse, MarketForecastResponse } from '../../types'
import { deriveOrderSuggestion, type OrderSuggestion } from '../../utils/aiOrderSuggestion'
import { sourceFromVersion, type AiSource } from '../../utils/aiSource'
import { deriveProcurementInput } from '../../utils/procurementInput'
import { formatDateTime, formatNumber } from '../../utils/format'
import StatusTag from '../../components/StatusTag.vue'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import MarketSuggestionBar from '../../components/MarketSuggestionBar.vue'
import MarketTrendSection from '../../components/MarketTrendSection.vue'
import AiAssistantFab from '../../components/AiAssistantFab.vue'
import { useAppStore } from '../../store'
import { useAiContext } from '../../composables/useAiContext'

const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const appStore = useAppStore()
const { setAiContext, clearAiContext } = useAiContext()

// 准入证书门禁：无有效证书时不得发起挂单（后端会以 7001 拒绝）。
// 前端据此禁用入口按钮并给出原因，避免用户点了才被拒。
const { admitted, blockReason, refreshAdmission } = useCertificateStatus()

interface TradingMarketForm {
  direction: number | null
  quantity: string
  price: string
}

const userBalance = ref(0)
const userQuota = ref(0)
/**
 * 真实可用配额：`null` 表示企业信息不可用或字段缺失。
 * 与 `userQuota`（展示用，缺失按 0 处理）分开，避免 `|| 0` 把「缺失」压成「配额为 0」
 * ——后者在采购建议里是合法值，两者不可混同（D-07）。
 */
const realQuota = ref<number | null>(null)

/** AI 参考价：只由真实预测响应填充；空串表示无可用预测（界面显示 '—'） */
const aiReferencePrice = ref('')
/** 原始预测响应，供建议区间与日期展示复用 */
const aiForecast = ref<MarketForecastResponse | null>(null)
const aiSuggestion = ref<OrderSuggestion | null>(null)
const aiPriceLoading = ref(false)

const loadUserAssets = async () => {
  try {
    const acc = await getMyAccount()
    if (acc) userBalance.value = acc.balance || 0
  } catch {
    // fallback
  }
  try {
    const ent = await getEnterpriseInfo()
    if (ent) {
      // 缺失与「配额为 0」必须区分：Number(null) === 0，直接转换会把缺失压成合法零配额
      const raw = ent.carbonTradable
      const quota = raw === null || raw === undefined || raw === '' ? Number.NaN : Number(raw)
      realQuota.value = Number.isFinite(quota) ? quota : null
      userQuota.value = realQuota.value ?? 0
    }
  } catch {
    realQuota.value = null
  }
}

/**
 * 从真实市场预测接口取参考价与建议区间。
 * 失败或响应不可用（fallback / insufficient-data / 空序列）时保持空串，
 * 绝不回退到任何字面量参考价——页面会显示 '—' 并禁用「采用预测价」。
 */
const loadAiReferencePrice = async () => {
  aiPriceLoading.value = true
  try {
    const resp = await getMarketPrice(30)
    aiForecast.value = resp
    aiSuggestion.value = deriveOrderSuggestion(resp, 0)
    aiReferencePrice.value = aiSuggestion.value ? String(aiSuggestion.value.mid) : ''
  } catch {
    aiForecast.value = null
    aiSuggestion.value = null
    aiReferencePrice.value = ''
  } finally {
    aiPriceLoading.value = false
  }
}

const applyAiPrice = () => {
  if (!aiReferencePrice.value) {
    ElMessage.warning(t('tradingMarket.aiPriceUnavailable'))
    return
  }
  formModel.price = aiReferencePrice.value
  ElMessage.success(t('tradingMarket.appliedAiPrice'))
}

/**
 * 建议价来源三态（模型 / 规则 / 数据不足）。
 * 判定顺序写死在 `utils/aiSource.ts`，本页不自造一份——否则同一条降级响应
 * 会在这里标 model、在别处标 insufficient_data（T-12-12）。
 */
const aiSource = computed<AiSource>(() =>
  sourceFromVersion(
    aiForecast.value?.modelVersion,
    aiSuggestion.value !== null,
    aiForecast.value?.trend,
  ),
)

/**
 * 建议条「采用建议价」：把建议中值写进挂单表单。
 *
 * **必须复用 `openAddDialog()` 而不是直接置 `dialogVisible = true`**：
 * 该函数内含准入证书二次校验（T-16-12）。绕过它等于给未准入企业开了一个
 * 「填完表单再被服务器拒绝」的挂单入口。
 *
 * 打开后若 `dialogVisible` 仍为假，说明被证书门禁拦下，此时不写表单
 * （与 `applyAiOrderQuery` 同一模式）。
 */
const applySuggestion = () => {
  const suggestion = aiSuggestion.value
  if (!suggestion) return
  openAddDialog()
  if (!dialogVisible.value) return
  formModel.price = String(suggestion.mid)
  ElMessage.success(t('tradingMarket.suggestBarApplied'))
}

/**
 * 从 axios 错误里取出后端 `message`。
 *
 * 后端 `ApiResponse` 的 message 是面向用户的（含具体数值与可挂区间），
 * 直接丢弃它只显示「提交订单失败」等于把可操作信息变成不可操作信息。
 */
const extractErrorMessage = (error: unknown): string => {
  const resp = (error as { response?: { data?: { message?: unknown } } })?.response
  const msg = resp?.data?.message
  return typeof msg === 'string' && msg.trim() ? msg.trim() : ''
}

/**
 * 该错误是否是「价格被平台限价拒绝」。
 *
 * 判据是后端 `PriceLimitService` 的两种拒绝文案（绝对区间 / 偏离带），
 * 用关键词而非整句匹配，避免后端调整措辞后前端静默失效。
 */
const isPriceRejection = (message: string): boolean =>
  message.includes('碳币/吨') && (message.includes('限价') || message.includes('偏离'))

/**
 * 推荐价是否已被平台限价拒绝过。
 *
 * 系统推荐的价与平台风控不同源：推荐价来自 ML 预测，限价来自「近 30 日均价 ±20%」。
 * 二者冲突时（例如市场刚建立、均价极低而预测价很高），一键采用必然失败。
 * 一旦被拒就置真，不再显示「采用预测价」——不能让用户反复点一个必然失败的按钮。
 */
const suggestionRejected = ref(false)

const selectedRows = ref<AuctionOrderResponse[]>([])

const page = ref(1)
const pageSize = ref(10)
const total = ref(0)

const dialogVisible = ref(false)
const formRef = ref<FormInstance>()

const activeTab = ref<'all' | 'my' | 'match'>('all')
const tableLoading = ref(false)

const formModel = reactive<TradingMarketForm>({
  direction: null,
  quantity: '',
  price: '',
})

const estimatedTotal = computed(() => {
  const q = parseFloat(formModel.quantity)
  const p = parseFloat(formModel.price)
  if (!Number.isFinite(q) || !Number.isFinite(p) || q <= 0 || p <= 0) return '0.00'
  return (q * p).toFixed(2)
})

const isSubmitDisabled = computed(() => {
  if (formModel.direction === 2) {
    const qty = Number.parseFloat(formModel.quantity || '0')
    return Number.isFinite(qty) && qty > userQuota.value
  }
  return false
})

const tableData = ref<AuctionOrderResponse[]>([])

/**
 * 挂单列表是否取数失败。失败后 tableData 被清空，表格会显示 Element Plus 的
 * 「暂无数据」——那会把网络/后端故障误读成「市场上没有挂单」，必须单独渲染失败占位。
 */
const tableLoadFailed = ref(false)

const matchData = ref<MatchingResultResponse[]>([])
const matchLoadFailed = ref(false)
const matchLoading = ref(false)
const matchPage = ref(1)
const matchPageSize = ref(10)
const matchTotal = ref(0)

const formRules: FormRules<TradingMarketForm> = {
  direction: [{ required: true, message: t('tradingMarket.selectDirection'), trigger: 'change' }],
  quantity: [
    { required: true, message: t('tradingMarket.enterQuantity'), trigger: 'blur' },
    positiveNumberRule(t('tradingMarket.quantityPositive')),
  ],
  price: [
    { required: true, message: t('tradingMarket.enterPrice'), trigger: 'blur' },
    positiveNumberRule(t('tradingMarket.pricePositive')),
  ],
}

// HTML min 属性不拦截手输的 0/负数/科学计数法，必须用 validator 兜底
function positiveNumberRule(message: string): FormItemRule {
  return {
    validator: (_rule: unknown, value: string, callback: (error?: Error) => void) => {
      const n = Number.parseFloat(value)
      if (!Number.isFinite(n) || n <= 0) {
        callback(new Error(message))
      } else if (n > 1_000_000_000) {
        callback(new Error(t('tradingMarket.valueOutOfRange')))
      } else {
        callback()
      }
    },
    trigger: 'blur',
  }
}

const directionOptions = [
  { label: 'tradingMarket.buy', value: 1 },
  { label: 'tradingMarket.sell', value: 2 },
]

const fetchData = async () => {
  if (activeTab.value === 'match') {
    await fetchMatchResults()
    return
  }

  tableLoading.value = true
  tableLoadFailed.value = false
  try {
    const response = activeTab.value === 'my'
      ? await getMyOrders({ pageNum: page.value, pageSize: pageSize.value })
      : await getAuctionOrders({ pageNum: page.value, pageSize: pageSize.value })

    tableData.value = response.items
    total.value = response.total
  } catch {
    tableLoadFailed.value = true
    ElMessage.error(t('tradingMarket.fetchDataFailed'))
    tableData.value = []
    total.value = 0
  } finally {
    tableLoading.value = false
  }
}

const fetchMatchResults = async () => {
  matchLoading.value = true
  matchLoadFailed.value = false
  try {
    const result = await getMatchResults({
      pageNum: matchPage.value,
      pageSize: matchPageSize.value,
    })
    matchData.value = result.items
    matchTotal.value = result.total
  } catch {
    matchLoadFailed.value = true
    ElMessage.error(t('tradingMarket.fetchMatchFailed'))
    matchData.value = []
    matchTotal.value = 0
  } finally {
    matchLoading.value = false
  }
}

/** 当前 tab 对应的加载失败标志与重试入口（挂单 / 成交明细共用同一个面板） */
const activeLoadFailed = computed(() =>
  activeTab.value === 'match' ? matchLoadFailed.value : tableLoadFailed.value,
)

const retryActiveTab = () => {
  if (activeTab.value === 'match') {
    fetchMatchResults()
  } else {
    fetchData()
  }
}

const onMatchSizeChange = (size: number) => {
  matchPageSize.value = size
  matchPage.value = 1
  fetchMatchResults()
}

const onMatchPageChange = (current: number) => {
  matchPage.value = current
  fetchMatchResults()
}

const onTabChange = () => {
  page.value = 1
  matchPage.value = 1
  // 切 tab 即换数据源：match tab 渲染成交明细（无挂单实体），其余 tab 的勾选也已被清空，
  // 一律清掉上下文，等用户在目标表格重新勾选，避免把上个 tab 的挂单带进面板。
  clearAiContext()
  fetchData()
}

const onQuery = () => {
  page.value = 1
  fetchData()
}

const goToOrders = () => {
  activeTab.value = 'all'
  page.value = 1
  fetchData()
}

const onSelectionChange = (rows: AuctionOrderResponse[]) => {
  selectedRows.value = rows
  // 只有「恰好选中一条」才有明确的实体可问；多选与清空都归零。
  if (rows.length === 1) {
    setAiContext({ page: 'trading-market', entityType: 'AUCTION_ORDER', entityId: rows[0].id })
  } else {
    clearAiContext()
  }
}

const onSizeChange = (size: number) => {
  pageSize.value = size
  page.value = 1
  fetchData()
}

const onPageChange = (current: number) => {
  page.value = current
  fetchData()
}

/**
 * 这笔挂单是不是当前登录用户自己挂的。
 *
 * **必须判**：本页的「全部挂单」标签列出所有企业的挂单，只按状态渲染入口会让
 * 用户在别人的单上看到【改单】【撤单】，点下去后端 403（`PERMISSION_DENIED`），
 * 界面只弹出「You do not have permission to perform this action」这种非本地化原文。
 * 后端的所有权校验仍是权威闸门，这里是不渲染**必然失败**的入口。
 */
const isOwnOrder = (row: AuctionOrderResponse) =>
  row.userId != null && row.userId === appStore.userId

/**
 * 状态 2（完全成交）/ 3（已撤销）不可撤。
 * 后端是权威闸门（Service 内仍是 PENDING/PARTIALLY_MATCHED 判断），
 * 此处只是不渲染必然失败的入口，见 D-01。
 */
const canCancelOrder = (row: AuctionOrderResponse) =>
  isOwnOrder(row) && (row.status === 0 || row.status === 1)

/**
 * 改单与撤单同一口径：只有 0（待撮合）/ 1（部分成交）的**本人**挂单可以改。
 * D-02 的改单是「原子撤旧 + 挂新」，旧单必须处于可撤状态，因此两者闸门天然相同。
 * 同上，这里只决定是否渲染入口，后端仍是权威闸门。
 */
const canAmendOrder = (row: AuctionOrderResponse) =>
  isOwnOrder(row) && (row.status === 0 || row.status === 1)

/** 正在撤单的行 id，用于单行按钮 loading 与防连点 */
const cancelingId = ref<number | null>(null)

const onCancelOrder = async (row: AuctionOrderResponse) => {
  if (cancelingId.value !== null) return
  try {
    await ElMessageBox.confirm(t('tradingMarket.confirmCancelOrder'), t('tradingMarket.btnCancelOrder'), {
      confirmButtonText: t('common.confirm'),
      cancelButtonText: t('common.cancel'),
      type: 'warning',
    })
    cancelingId.value = row.id
    await cancelAuctionOrder(row.id)
    ElMessage.success(t('tradingMarket.cancelOrderSuccess'))
    await fetchData()
  } catch (error) {
    // 用户点「取消」/关闭确认框时 ElMessageBox 以 'cancel' 拒绝，这不是失败
    if (error !== 'cancel') {
      ElMessage.error(t('tradingMarket.cancelOrderFailed'))
    }
  } finally {
    cancelingId.value = null
  }
}

const resetForm = () => {
  formModel.direction = null
  formModel.quantity = ''
  formModel.price = ''
}

/**
 * 正在改单的挂单 id：`null` 表示弹窗处于「新建」模式。
 * 与新建复用同一个 el-dialog —— 两个弹窗意味着两份表单状态，必然漂移。
 */
const amendingId = ref<number | null>(null)

const openAddDialog = () => {
  // 兜底拦截：即使按钮未被禁用（例如证书状态拉取晚于页面渲染），
  // 也不能让用户走到「填完表单再被服务器拒绝」这一步。
  if (!admitted.value) {
    ElMessage.warning(admissionBlockMessage.value)
    return
  }
  amendingId.value = null
  resetForm()
  loadUserAssets()
  dialogVisible.value = true
}

/**
 * 打开改单弹窗：复用挂单弹窗，仅预填旧单参数并锁定方向。
 *
 * 预填口径是 `remainingQuantity`（剩余未成交量）而不是 `quantity`：
 * 改单只解冻旧单剩余部分的冻结资产，若预填含已成交部分的原始数量，
 * 新单所需冻结额会超过解冻回来的资金，导致必然的余额不足失败。
 */
const openAmendDialog = async (row: AuctionOrderResponse) => {
  if (!admitted.value) {
    ElMessage.warning(admissionBlockMessage.value)
    return
  }
  resetForm()
  amendingId.value = row.id
  formModel.direction = row.direction
  formModel.quantity = String(row.remainingQuantity ?? row.quantity)
  formModel.price = String(row.price)
  await loadUserAssets()
  dialogVisible.value = true
}

/**
 * 关闭弹窗时统一复位改单态。
 * 右上角关闭、`@closed` 与「取消」按钮都会走到这里——漏掉任何一处，
 * 下一次点「创建订单」都会把新建请求误当成改单发出去。
 */
const resetAmendState = () => {
  amendingId.value = null
}

/** 无证书时的提示文案，按「未签发 / 已吊销 / 已过期」区分 */
const admissionBlockMessage = computed(() => {
  if (blockReason.value === 'expired') return t('admissionBanner.bodyExpired', { date: '-' })
  if (blockReason.value === 'revoked') return t('admissionBanner.bodyRevoked')
  return t('admissionBanner.bodyNone')
})

const getDirectionLabel = (direction: number) => {
  return direction === 1 ? t('tradingMarket.buy') : t('tradingMarket.sell')
}

const getDirectionType = (direction: number) => {
  return direction === 1 ? 'success' : 'danger'
}

const getStatusLabel = (status: number) => {
  const statusMap: Record<number, string> = {
    0: t('tradingMarket.statusPending'),
    1: t('tradingMarket.statusPartial'),
    2: t('tradingMarket.statusMatched'),
    3: t('tradingMarket.statusCancelled'),
  }
  return statusMap[status] || t('tradingMarket.statusUnknown')
}

const getStatusType = (status: number) => {
  const typeMap: Record<number, string> = {
    0: 'info',
    1: 'warning',
    2: 'success',
    3: 'info',
  }
  return typeMap[status] || 'info'
}

const submitting = ref(false)

const onSave = async () => {
  // 同步置位防抖：若放在 await validate() 之后，连点会在事件循环间隙全部穿透
  if (submitting.value) return
  submitting.value = true
  try {
    const valid = await formRef.value?.validate().catch(() => false)
    if (!valid || formModel.direction === null) {
      ElMessage.warning(t('tradingMarket.incompleteForm'))
      return
    }

    if (formModel.direction === 2 && Number.parseFloat(formModel.quantity || '0') > userQuota.value) {
      ElMessage.error(t('tradingMarket.quotaInsufficientWarn'))
      return
    }

    const orderData: AuctionOrderRequest = {
      direction: formModel.direction,
      quantity: Number.parseFloat(formModel.quantity),
      price: Number.parseFloat(formModel.price),
    }

    // 改单走单一 PUT 端点：后端在一个事务内完成「撤旧 + 挂新」。
    // 绝不在这里连调 cancel + submit —— 那是两个 HTTP 请求、两个事务，
    // 中途失败会留下「已撤销但没重新挂上」的半成品状态。
    if (amendingId.value !== null) {
      await amendAuctionOrder(amendingId.value, orderData)
      ElMessage.success(t('tradingMarket.amendOrderSuccess'))
    } else if (formModel.direction === 1) {
      await submitBuyOrder(orderData)
      ElMessage.success(`${t('tradingMarket.buySuccess')} ${t('nextSteps.afterTradeCreated')}`)
    } else {
      await submitSellOrder(orderData)
      ElMessage.success(`${t('tradingMarket.sellSuccess')} ${t('nextSteps.afterTradeCreated')}`)
    }

    dialogVisible.value = false
    amendingId.value = null
    await fetchData()
  } catch (error) {
    // 后端的价格拒绝信息含「偏离多少、可挂区间是多少」，吞掉它只留一句
    // 「提交订单失败」会让用户无从下手——尤其当这个价格正是系统自己推荐的。
    // 有后端原文就用原文；只有拿不到时才退回通用文案。
    const detail = extractErrorMessage(error)
    if (detail) {
      ElMessage.error(detail)
      // 推荐价被限价拒绝：该推荐价对本平台不可用，不再提供一键采用
      if (isPriceRejection(detail)) {
        suggestionRejected.value = true
      }
    } else {
      // 失败提示按分支区分：用户需要知道是「改单没成功」还是「新挂单没成功」
      ElMessage.error(amendingId.value !== null
        ? t('tradingMarket.amendOrderFailed')
        : t('tradingMarket.submitFailed'))
    }
  } finally {
    submitting.value = false
  }
}

const onCancelDialog = () => {
  dialogVisible.value = false
  amendingId.value = null
  ElMessage.info(t('common.cancelled'))
}

const adviceData = ref<ProcurementAdviceResponse | null>(null)
const adviceLoading = ref(false)
/** 输入不足：面板仍然渲染（能力保留），但如实说明缺数据而不是编造数值 */
const adviceUnavailable = ref(false)
/**
 * AI 服务本身不可用（后端 502 + code 6000，ML 鉴权配置或服务离线）。
 *
 * <p>与 `adviceUnavailable`（输入不足）必须分开：前者「等一会儿再来」，
 * 后者「补数据再来」，合成一句会让人白等或白补数据。二者都是**非阻塞**的：
 * 页面挂单、盘口、成交记录照常可用，所以只在建议卡片原位说明，不弹全局错误。</p>
 */
const adviceServiceUnavailable = ref(false)

/**
 * 采购建议输入改接真实来源（D-07）：
 *   - current_emission ← 本企业当年权威状态报告（status 3/5）的 totalEmission 合计
 *   - current_quota    ← 既有 getEnterpriseInfo().carbonTradable
 * 任一缺失时不调用 ML，只把 adviceUnavailable 置真让面板显示「输入不足」。
 */
const loadProcurementAdvice = async () => {
  adviceLoading.value = true
  try {
    const res = await getMyReports({ pageNum: 1, pageSize: 100 })
    const input = deriveProcurementInput(res?.items ?? [], new Date().getFullYear(), realQuota.value)

    if (!input.ready) {
      adviceUnavailable.value = true
      adviceServiceUnavailable.value = false
      adviceData.value = null
      return
    }

    adviceUnavailable.value = false
    const price = Number.parseFloat(aiReferencePrice.value)
    const advice = await getProcurementAdvice({
      current_emission: input.currentEmission as number,
      current_quota: input.currentQuota as number,
      // 无真实参考价时省略该字段，让 ML 用自己的默认值，而不是前端再写一遍假数
      ...(Number.isFinite(price) && price > 0 ? { current_market_price: price } : {}),
    })
    adviceData.value = advice
    adviceServiceUnavailable.value = false
  } catch (error) {
    // 拉取失败时不编造：保持无建议，界面不显示伪造结论
    adviceData.value = null
    // AI 侧故障（502/503/504，后端已归一为 code 6000）要原位说清楚：
    // 这是「服务暂时不可用」，不是「你的数据不够」，也不该升级成整页系统错误。
    const status = (error as { response?: { status?: number } })?.response?.status
    adviceServiceUnavailable.value = status === 502 || status === 503 || status === 504
  } finally {
    adviceLoading.value = false
  }
}

/**
 * 消费上游（市场预测「按建议挂单」/ 缺口卡「购买配额」）带来的预填参数。
 * query 完全由 URL 控制，三个参数逐个做 Number.isFinite && > 0 校验；
 * direction 仅接受 1 / 2。非法参数整体不动作（不弹窗、不 replace）。
 *
 * 关键顺序：赋值必须在 openAddDialog() **之后**——该函数内部先 resetForm()，
 * 之前写入的表单值会被清空（RESEARCH Pitfall 3）。
 */
const applyAiOrderQuery = async () => {
  const read = (key: string): number | null => {
    const raw = route.query[key]
    const value = Number(Array.isArray(raw) ? raw[0] : raw)
    return Number.isFinite(value) && value > 0 ? value : null
  }

  const price = read('price')
  const quantity = read('quantity')
  // direction 只接受 1 / 2；7 这类越界值视为无效，不得写进表单（T-12-04）
  const rawDirection = read('direction')
  const direction = rawDirection === 1 || rawDirection === 2 ? rawDirection : null

  // 三者全无 → 不消费、不 replace，避免抹掉无关 query
  if (price === null && quantity === null && direction === null) return

  // 无有效准入证书：给出准入提示并保留 query，便于补证后刷新即用
  if (!admitted.value) {
    ElMessage.warning(admissionBlockMessage.value)
    return
  }

  openAddDialog()
  // openAddDialog 可能因证书二次校验而拒绝打开；此时不写表单也不清 query
  if (!dialogVisible.value) return

  if (direction !== null) formModel.direction = direction
  if (quantity !== null) formModel.quantity = String(quantity)
  if (price !== null) formModel.price = String(price)

  const { price: _price, quantity: _quantity, direction: _direction, ...rest } = route.query
  await router.replace({ path: route.path, query: rest })
  ElMessage.success(t('tradingMarket.prefillApplied'))
}

onMounted(async () => {
  fetchData()
  // 预填依赖证书状态；采购建议依赖资产（realQuota）与参考价，故按此顺序串行
  await refreshAdmission()
  await loadUserAssets()
  await loadAiReferencePrice()
  await applyAiOrderQuery()
  await loadProcurementAdvice()
})

onUnmounted(() => clearAiContext())

/**
 * 「行情走势」折叠区状态。
 *
 * - 初值 `[]`：默认折叠 —— 判据要求首屏留给盘口与建议条，图表不占第一屏。
 * - `trendActivated` 一旦置真**不再回退**：折叠区反复展开/收起不应反复请求 ML，
 *   否则用户每点一次折叠就付一次网络与渲染成本（T-16-15）。
 */
const trendPanels = ref<string[]>([])
const trendActivated = ref(false)

const onTrendPanelChange = (panels: (string | number)[]) => {
  if (Array.isArray(panels) && panels.includes('trend')) trendActivated.value = true
}

/** 页头右上角主操作：创建挂单（索引 0） */
const onHeaderAction = (_index: number) => {
  openAddDialog()
}

/** 首屏统计条：全部取自本页已加载的数据（账户/配额/参考价/挂单列表），不新增接口请求 */
const marketStats = computed(() => [
  {
    label: t('tradingMarket.statBalance'),
    value: Number((userBalance.value || 0).toFixed(2)),
    unit: t('common.unit_coin'),
    delta: t('tradingMarket.statBalanceHint'),
    tone: 'neu' as const,
    icon: Wallet,
  },
  {
    label: t('tradingMarket.statQuota'),
    value: Number((userQuota.value || 0).toFixed(2)),
    unit: t('common.unit_ton'),
    delta: t('tradingMarket.statQuotaHint'),
    tone: 'neu' as const,
    icon: Histogram,
  },
  {
    label: t('tradingMarket.statAiPrice'),
    // 无真实预测时如实显示 '—'，不编造参考价
    value: aiReferencePrice.value || '—',
    unit: t('tradingMarket.unitPricePerTon'),
    delta: t('tradingMarket.statAiPriceHint'),
    tone: 'neu' as const,
    icon: PriceTag,
  },
  {
    label: t('tradingMarket.statOrders'),
    value: total.value,
    unit: t('tradingMarket.unitDeals'),
    delta: t('tradingMarket.statOrdersHint'),
    tone: total.value > 0 ? ('pos' as const) : ('neu' as const),
    icon: CircleCheck,
  },
])

</script>

<template>
  <section class="market-page pen-enter">
    <PageHeader
      :title="t('menu.doubleAuction')"
      :description="t('pageHints.tradingMarket')"
      :crumbs="[t('tradingMarket.breadcrumbTrading'), t('tradingMarket.breadcrumbAuction')]"
      :actions="[{ label: t('tradingMarket.dialogCreate'), variant: 'primary' }]"
      @action="onHeaderAction"
    />

    <!-- 撮合时钟提示：CDA 引擎由后端定时器驱动，企业无需也不该手动触发 -->
    <aside class="auto-match-note" role="note">
      <span class="auto-match-note__dot" aria-hidden="true" />
      <span class="auto-match-note__text">{{ t('tradingMarket.autoMatchNote') }}</span>
    </aside>

    <!-- AI 智能履约与采购决策面板：输入不足时如实说明，不隐藏面板（D-07 能力保留） -->
    <section v-if="adviceData || adviceUnavailable || adviceServiceUnavailable" class="advice-panel">
      <div class="advice-panel__row">
        <div class="advice-panel__main">
          <div class="advice-panel__head">
            <span class="advice-panel__title"><el-icon :size="15"><Cpu /></el-icon>{{ t('tradingMarket.aiAdviceCardTitle') }}</span>
            <template v-if="adviceData">
              <el-tag :type="adviceData.risk_level === 'HIGH' ? 'danger' : (adviceData.risk_level === 'MEDIUM' ? 'warning' : 'success')" size="small">
                {{ t('tradingMarket.riskLevel') }}: {{ adviceData.risk_level }}
              </el-tag>
              <span class="advice-panel__meta">缺口: {{ formatNumber(adviceData.shortfall_tons) }} 吨 ｜ 预估成本: {{ formatNumber(adviceData.estimated_cost) }} 元</span>
            </template>
          </div>
          <p v-if="adviceUnavailable" class="advice-panel__text advice-panel__text--unavailable" data-testid="advice-input-unavailable">
            {{ t('tradingMarket.adviceInputUnavailable') }}
          </p>
          <!-- AI 侧故障与「输入不足」分开说：前者等一会儿再来，后者补数据再来 -->
          <p v-else-if="adviceServiceUnavailable" class="advice-panel__text advice-panel__text--unavailable" data-testid="advice-service-unavailable">
            {{ t('aiAssistant.serviceUnavailable') }}
          </p>
          <template v-else-if="adviceData">
            <p class="advice-panel__text">
              {{ adviceData.advice }}
            </p>
            <div v-if="adviceData.action_items?.length" class="advice-panel__actions-list">
              <div v-for="(act, idx) in adviceData.action_items" :key="idx" class="advice-panel__action-item">
                • {{ act }}
              </div>
            </div>
          </template>
        </div>
        <el-tooltip :disabled="admitted" :content="admissionBlockMessage" placement="top">
          <span>
            <el-button
              type="primary"
              size="small"
              :disabled="!admitted"
              data-testid="market-create-order"
              @click="openAddDialog"
            >
              {{ t('tradingMarket.dialogCreate') }}
            </el-button>
          </span>
        </el-tooltip>
      </div>
    </section>

    <StatStrip :items="marketStats" :loading="tableLoading" />

    <!--
      建议挂单价提示条（D-16-05）：把 MarketPrediction 的「按建议挂单」能力并入本页，
      从跨页跳转 + query 预填改为同页填表。请求仍由本页 `loadAiReferencePrice` 承担一次。
    -->
    <MarketSuggestionBar
      :suggestion="aiSuggestion"
      :loading="aiPriceLoading"
      :source="aiSource"
      :forecast-date="aiForecast?.forecastDates?.[0] ?? null"
      :reason="aiSource === 'insufficient_data' ? t('marketPrediction.orderSuggestUnavailable') : null"
      :rejected="suggestionRejected"
      @apply="applySuggestion"
    />

    <el-tabs v-model="activeTab" class="market-tabs" @tab-change="onTabChange">
      <el-tab-pane :label="t('tradingMarket.tabAll')" name="all" />
      <el-tab-pane :label="t('tradingMarket.tabMine')" name="my" />
      <el-tab-pane :label="t('tradingMarket.tabMatch')" name="match" />
    </el-tabs>

    <DataPanel
      :title="t('tradingMarket.panelTitle')"
      :error="activeLoadFailed"
      @retry="retryActiveTab"
    >
      <template #actions>
        <el-button @click="onQuery">{{ t('common.search') }}</el-button>
        <el-tooltip :disabled="admitted" :content="admissionBlockMessage" placement="top">
          <span>
            <el-button
              type="primary"
              :disabled="!admitted"
              data-testid="market-create-order"
              @click="openAddDialog"
            >
              {{ t('tradingMarket.dialogCreate') }}
            </el-button>
          </span>
        </el-tooltip>
      </template>

      <div v-if="activeTab !== 'match'" class="table-tip">{{ t('common.total', { count: total }) }}</div>

      <el-table
        v-if="activeTab !== 'match'"
        :data="tableData"
        :loading="tableLoading"
        @selection-change="onSelectionChange"
      >
        <el-table-column type="selection" width="56" />
        <el-table-column :label="t('tradingMarket.colIndex')" width="80">
          <template #default="scope">
            {{ (page - 1) * pageSize + scope.$index + 1 }}
          </template>
        </el-table-column>
        <el-table-column :label="t('tradingMarket.colDirection')" min-width="100">
          <template #default="{ row }">
            <el-tag :type="getDirectionType(row.direction)">
              {{ getDirectionLabel(row.direction) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="quantity" :label="t('tradingMarket.colQuantity')" min-width="120">
          <template #default="{ row }">{{ formatNumber(row.quantity) }}</template>
        </el-table-column>
        <el-table-column prop="price" :label="t('tradingMarket.colPrice')" min-width="130">
          <template #default="{ row }">{{ formatNumber(row.price) }}</template>
        </el-table-column>
        <el-table-column prop="status" :label="t('tradingMarket.colStatus')" min-width="110">
          <template #default="{ row }">
            <StatusTag :type="getStatusType(row.status)" :text="getStatusLabel(row.status)" />
          </template>
        </el-table-column>
        <el-table-column prop="createdAt" :label="t('tradingMarket.colCreateTime')" min-width="180">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column :label="t('tradingMarket.colActions')" width="160">
          <template #default="{ row }">
            <el-button
              v-if="canAmendOrder(row)"
              link
              type="primary"
              size="small"
              :data-testid="`amend-order-${row.id}`"
              @click="openAmendDialog(row)"
            >
              {{ t('tradingMarket.btnAmendOrder') }}
            </el-button>
            <el-button
              v-if="canCancelOrder(row)"
              link
              type="danger"
              size="small"
              :loading="cancelingId === row.id"
              :data-testid="`cancel-order-${row.id}`"
              @click="onCancelOrder(row)"
            >
              {{ t('tradingMarket.btnCancelOrder') }}
            </el-button>
            <!-- 他人挂单：明确说明为什么没有操作按钮，而不是留一片空白 -->
            <span
              v-if="!isOwnOrder(row)"
              class="not-own-hint"
              :data-testid="`not-own-${row.id}`"
            >{{ t('tradingMarket.notOwnOrder') }}</span>
            <!-- 本人挂单但状态已终结：说明为什么不能改/撤 -->
            <span
              v-else-if="!canCancelOrder(row)"
              class="not-own-hint"
              :data-testid="`order-final-${row.id}`"
            >{{ t('tradingMarket.orderAlreadyFinal') }}</span>
          </template>
        </el-table-column>
      </el-table>

      <el-alert
        v-if="activeTab === 'match'"
        class="match-guide"
        :title="t('tradingMarket.matchGuideTitle')"
        :description="t('tradingMarket.matchGuideText')"
        type="info"
        show-icon
        :closable="false"
      >
        <template #default>
          <el-button type="primary" link size="small" @click="goToOrders">
            {{ t('tradingMarket.goToOrders') }}
          </el-button>
        </template>
      </el-alert>

      <el-table
        v-if="activeTab === 'match'"
        :data="matchData"
        :loading="matchLoading"
      >
        <el-table-column :label="t('tradingMarket.colIndex')" width="80">
          <template #default="scope">
            {{ (matchPage - 1) * matchPageSize + scope.$index + 1 }}
          </template>
        </el-table-column>
        <el-table-column prop="buyOrderId" :label="t('tradingMarket.colBuyId')" min-width="100" />
        <el-table-column prop="sellOrderId" :label="t('tradingMarket.colSellId')" min-width="100" />
        <el-table-column prop="matchedQuantity" :label="t('tradingMarket.colMatchQuantity')" min-width="130" />
        <el-table-column prop="settlementPrice" :label="t('tradingMarket.colMatchPrice')" min-width="140" />
        <el-table-column prop="settledAt" :label="t('tradingMarket.colMatchTime')" min-width="180">
          <template #default="{ row }">{{ formatDateTime(row.settledAt) }}</template>
        </el-table-column>
      </el-table>

      <template #footer>
        <el-pagination
          v-if="activeTab !== 'match'"
          v-model:current-page="page"
          v-model:page-size="pageSize"
          background
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next, jumper"
          :total="total"
          @size-change="onSizeChange"
          @current-change="onPageChange"
        />
        <el-pagination
          v-if="activeTab === 'match'"
          v-model:current-page="matchPage"
          v-model:page-size="matchPageSize"
          background
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next, jumper"
          :total="matchTotal"
          @size-change="onMatchSizeChange"
          @current-change="onMatchPageChange"
        />
      </template>
    </DataPanel>

    <!--
      行情走势折叠区（D-16-05）：图表与推演沙盘默认收起，用户不展开时首屏不被图表占据。
      折叠区展开后才挂载 `MarketTrendSection`，由它首次 mounted 时发起
      `getMarketTrend` / `getSupplyDemand`（首屏对这些端点调用次数为 0）。
      刻意不做成第四个 tab：`activeTab` 已承载 all/my/match 三种数据视图，混入图表会让 tab 语义断裂。
    -->
    <DataPanel :title="t('tradingMarket.trendSectionTitle')" :meta="t('tradingMarket.trendSectionMeta')">
      <el-collapse v-model="trendPanels" @change="onTrendPanelChange">
        <el-collapse-item name="trend" :title="t('tradingMarket.trendSectionToggle')" data-testid="trend-section">
          <MarketTrendSection v-if="trendActivated" :active="trendActivated" />
        </el-collapse-item>
      </el-collapse>
    </DataPanel>

    <el-dialog
      v-model="dialogVisible"
      :title="amendingId !== null ? t('tradingMarket.dialogAmend') : t('tradingMarket.dialogCreate')"
      width="560px"
      destroy-on-close
      @closed="resetAmendState"
    >
      <el-form ref="formRef" :model="formModel" :rules="formRules" label-width="100px" scroll-to-error>
        <el-form-item :label="t('tradingMarket.colDirection')" prop="direction">
          <!-- 改单锁定方向：D-02 只授权改价/改量，换向等于另一笔挂单 -->
          <el-select
            v-model="formModel.direction"
            :placeholder="t('tradingMarket.selectDirection')"
            :disabled="amendingId !== null"
            style="width: 100%"
          >
            <el-option
              v-for="item in directionOptions"
              :key="item.value"
              :label="t(item.label)"
              :value="item.value"
            />
          </el-select>
          <div
            v-if="amendingId !== null"
            style="font-size: 12px; color: var(--color-text-muted); line-height: 1.5; margin-top: 4px;"
          >
            {{ t('tradingMarket.amendDirectionLocked') }}
          </div>
        </el-form-item>

        <el-form-item :label="t('tradingMarket.colQuantity')" prop="quantity">
          <el-input
            v-model="formModel.quantity"
            type="number"
            :placeholder="t('tradingMarket.enterQuantity')"
            :min="0"
            :step="0.01"
          />
        </el-form-item>

        <el-form-item :label="t('tradingMarket.colPrice')" prop="price">
          <el-input
            v-model="formModel.price"
            type="number"
            :placeholder="t('tradingMarket.enterPrice')"
            :min="0"
            :step="0.01"
          />
        </el-form-item>

        <div style="margin: -10px 0 16px 100px; display: flex; align-items: center; justify-content: space-between;">
          <span style="font-size: 12px; color: var(--color-text-muted); display: inline-flex; align-items: center; gap: 5px;">
            <el-icon :size="13" color="var(--color-accent)"><InfoFilled /></el-icon>
            <span v-if="aiReferencePrice">
              {{ aiForecast?.forecastDates?.[0]
                ? t('tradingMarket.aiPriceTip', { date: aiForecast.forecastDates[0], price: aiReferencePrice })
                : t('tradingMarket.aiPriceTipShort', { price: aiReferencePrice }) }}
            </span>
            <span v-else>{{ t('tradingMarket.aiPriceUnavailable') }}</span>
          </span>
          <el-button
            link
            type="primary"
            size="small"
            :loading="aiPriceLoading"
            :disabled="!aiReferencePrice"
            data-testid="apply-ai-price"
            @click="applyAiPrice"
          >
            {{ t('tradingMarket.btnApplyAiPrice') }}
          </el-button>
        </div>

        <!-- ELI5 预估总额与竞价规则卡片 -->
        <div class="auction-preview-card">
          <div class="preview-row">
            <span>{{ t('tradingMarket.estimatedTotal') }}:</span>
            <strong class="preview-total">{{ estimatedTotal }}</strong>
            <span class="preview-unit">{{ t('common.unit_coin') }}</span>
          </div>

          <!-- 买入资产联动卡片 -->
          <div v-if="formModel.direction === 1" style="margin-top: 10px; font-size: 13px; line-height: 1.8;">
            <div style="color: var(--color-text-muted); display: flex; justify-content: space-between;">
              <span>{{ t('tradingMarket.userBalance') }}:</span>
              <strong>{{ formatNumber(userBalance) }} {{ t('common.unit_coin') }}</strong>
            </div>
            <div style="color: var(--color-text-muted); display: flex; justify-content: space-between;">
              <span>{{ t('tradingMarket.estimatedFreeze') }}:</span>
              <strong style="color: var(--color-status-warning);">{{ estimatedTotal }} {{ t('common.unit_coin') }}</strong>
            </div>
            <div v-if="parseFloat(estimatedTotal) > userBalance" style="margin-top: 6px;">
              <el-alert type="error" :closable="false" show-icon :title="t('tradingMarket.balanceInsufficientWarn')" />
            </div>
          </div>

          <!-- 卖出配额联动卡片 -->
          <div v-else-if="formModel.direction === 2" style="margin-top: 10px; font-size: 13px; line-height: 1.8;">
            <div style="color: var(--color-text-muted); display: flex; justify-content: space-between;">
              <span>{{ t('tradingMarket.userQuota') }}:</span>
              <strong>{{ formatNumber(userQuota) }} 吨</strong>
            </div>
            <div style="color: var(--color-text-muted); display: flex; justify-content: space-between;">
              <span>{{ t('tradingMarket.estimatedQuotaFreeze') }}:</span>
              <strong style="color: var(--color-status-warning);">{{ formModel.quantity || '0' }} 吨</strong>
            </div>
            <div v-if="parseFloat(formModel.quantity || '0') > userQuota" style="margin-top: 6px;">
              <el-alert type="error" :closable="false" show-icon :title="t('tradingMarket.quotaInsufficientWarn')" />
            </div>
          </div>

          <div v-if="formModel.direction === 1" class="preview-tip preview-tip--buy" style="margin-top: 10px;">
            {{ t('tradingMarket.directionTipBuy') }}
          </div>
          <div v-else-if="formModel.direction === 2" class="preview-tip preview-tip--sell" style="margin-top: 10px;">
            {{ t('tradingMarket.directionTipSell') }}
          </div>
        </div>
      </el-form>

      <template #footer>
        <el-button @click="onCancelDialog">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="submitting" :disabled="isSubmitDisabled" @click="onSave">{{ t('tradingMarket.btnSubmit') }}</el-button>
      </template>
    </el-dialog>

    <AiAssistantFab :role="appStore.role" page="trading-market" entity-type="AUCTION_ORDER" />
  </section>
</template>

<style scoped>
.market-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

/* 「他人挂单」「已终结」：不可操作时的说明文字，不能留空白让用户以为加载失败 */
.not-own-hint {
  color: var(--pen-muted);
  font-size: var(--fs-caption);
}

/* 撮合时钟提示：低干扰发丝线细条，仅说明「系统会自动出清」 */
.auto-match-note {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  padding: 7px var(--space-3);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  background: var(--pen-surface);
  color: var(--pen-muted);
  font-size: var(--fs-caption);
  line-height: 1.5;
}

.auto-match-note__dot {
  flex-shrink: 0;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--pen-pill-pos-ink);
}

/* AI 履约建议面板：与 pen 面板同构（白底 + 发丝线 + 2px 圆角） */
.advice-panel {
  padding: var(--space-3) var(--space-4);
  background: var(--pen-surface);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

.advice-panel__row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-4);
}

.advice-panel__main {
  flex: 1 1 auto;
  min-width: 0;
}

.advice-panel__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2-5);
  margin-bottom: var(--space-2);
}

.advice-panel__title {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1-5);
  font-size: var(--fs-body);
  font-weight: 500;
  color: var(--pen-ink);
}

.advice-panel__meta {
  font-size: var(--fs-sub);
  color: var(--pen-faint);
}

.advice-panel__text {
  margin: 0 0 var(--space-2);
  font-size: var(--fs-body);
  line-height: 1.6;
  color: var(--pen-muted);
}

.advice-panel__text--unavailable {
  margin-bottom: 0;
  color: var(--pen-faint);
}

.advice-panel__actions-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
}

.advice-panel__action-item {
  font-size: var(--fs-sub);
  color: var(--pen-muted);
}

.market-tabs {
  margin-bottom: 0;
}

.table-tip {
  padding: var(--space-3) var(--space-4) 0;
  color: var(--pen-faint);
  font-size: var(--fs-caption);
}

.match-guide {
  margin: var(--space-3) var(--space-4) 0;
}

/* 行情走势折叠区：折叠标题与面板头同字号，展开后由 MarketTrendSection 自带内边距 */
.market-page :deep(.el-collapse) {
  border-top: none;
  border-bottom: none;
}

.market-page :deep(.el-collapse-item__header) {
  padding: 0 var(--space-4);
  font-size: var(--fs-caption);
  color: var(--pen-muted);
}

.market-page :deep(.el-collapse-item__wrap) {
  border-bottom: none;
  background: var(--pen-ground);
}

.market-page :deep(.el-collapse-item__content) {
  padding-bottom: 0;
}

.auction-preview-card {
  margin-top: var(--space-2-5);
  padding: var(--space-3) var(--space-3);
  background: var(--pen-sunken);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

.preview-row {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  font-size: var(--fs-sub);
  color: var(--pen-ink);
}

.preview-total {
  font-size: var(--fs-stat);
  color: var(--pen-ink);
  font-weight: 500;
  font-variant-numeric: tabular-nums;
}

.preview-unit {
  color: var(--pen-faint);
  font-size: var(--fs-caption);
}

.preview-tip {
  margin-top: var(--space-1-5);
  font-size: var(--fs-caption);
  line-height: 1.5;
}

.preview-tip--buy {
  color: var(--pen-muted);
}

.preview-tip--sell {
  color: var(--pen-muted);
}
</style>
