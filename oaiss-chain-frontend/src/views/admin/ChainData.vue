<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：管理员端 - 链上数据管理（对账 + 死信 + 链上浏览）(Chain Ops)
 * 【路由地址】：/admin/blockchain
 * 【访问权限】：ROLE_ADMIN (系统管理员)
 * 【界面可见功能】：
 *   1. 链上对账：支持碳报告 (REPORT) 与碳交易 (TRADE) 切换、按状态/关键词筛选、
 *      按 filteredTotal 分页、查看链上原始快照或交易解码详情、跳转到搜索或补救上链
 *   2. 死信队列：支持 aggregateType (REPORT/TRADE) 与状态 (ALL/DEAD/FAILED/PENDING)
 *      筛选、载荷 JSON 预览、@size-change 重置页码、DEAD 状态单条重放
 *   3. 链上浏览：Promise.allSettled 独立加载节点状态 / 区块流 / 交易流（失败互不牵连），
 *      支持分页、区块下钻 (queryBlock)、交易解码抽屉 (ChainTxDetailDrawer) 与跳转浏览器
 *   4. 双向 route.query 同步：支持从 Search.vue / ChainTxDetailDrawer 带参数跳入与切换
 * 【设计说明】：
 *   Fabric 账本是只读追加的，本页刻意不提供任何「删除 / 回滚 / 覆盖链上数据」的操作。
 *   加载中 / 加载失败 / 字段缺失统一以 `—` 诚实呈现（§6.3），绝不以 `0` 替代缺失。
 * ==============================================================================
 */
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Connection, Document, Refresh, Tickets } from '@element-plus/icons-vue'
import {
  getChainReconciliation,
  getDeadLetters,
  replayDeadLetter,
  type ChainReconciliationDetail,
  type ChainReconciliationQuery,
  type ChainReconciliationResult,
  type DeadLetterRow,
  type DeadLettersQuery,
} from '../../api/admin'
import {
  getLatestBlocks,
  getLedgerSummary,
  getStatus,
  queryBlock,
} from '../../api/blockchain'
import { getReportList } from '../../api/carbon'
import { listTrades } from '../../api/trade'
import { useAppStore } from '../../store'
import { ROLE } from '../../config/menu'
import { formatDateTime, formatNumber } from '../../utils/format'
import { blockchainModeLabel } from '../../utils/blockchainMode'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import FilterBar from '../../components/pen/FilterBar.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import ChainTxDetailDrawer from '../../components/ChainTxDetailDrawer.vue'
import type {
  BlockchainBlockResponse,
  BlockchainLedgerSummaryResponse,
  BlockchainStatusResponse,
  BlockchainTransactionResponse,
} from '../../types'

const EMPTY = '—'

/**
 * 合并后的四个页签。
 *
 * <p>对账的「报告/交易」原来是页签内单选，现拆成两个独立页签——管理员一眼能看出
 * 现在看的是哪类数据；「链上浏览」与「交易记录」页签已删除（浏览内容并入最新区块，
 * 原始交易列表不再单列）。</p>
 */
type ChainDataTab = 'report' | 'trade' | 'dead' | 'blocks'
type ReconEntityType = 'REPORT' | 'TRADE'

const VALID_TABS = new Set<ChainDataTab>(['report', 'trade', 'dead', 'blocks'])
/** 旧书签兼容：合并前 tab 取值（reconciliation / browse）映射到新页签 */
const LEGACY_TAB_MAP: Record<string, ChainDataTab> = {
  reconciliation: 'report',
  browse: 'blocks',
  // 旧「交易记录」页签已并入最新区块：深链落到区块页签并直接打开该交易抽屉
  transactions: 'blocks',
}
const VALID_RECON_STATUSES = new Set([
  'ALL',
  'MATCHED',
  'MISSING_ON_CHAIN',
  'CONTENT_MISMATCH',
  'INSUFFICIENT_DATA',
  'HISTORICAL_V1',
  'HISTORICAL_MOCK',
  'UNVERIFIABLE',
])
const VALID_DEAD_STATUSES = new Set(['ALL', 'DEAD', 'FAILED', 'PENDING', 'SENT'])

const { t } = useI18n()
const route = useRoute()
const router = useRouter()

const activeTab = ref<ChainDataTab>('report')

const parseRecord = <T>(value: unknown): T | Record<string, unknown> | null => {
  if (value === null || value === undefined || value === '') return null
  if (typeof value === 'string') {
    const trimmed = value.trim()
    if (!trimmed) return null
    try {
      return JSON.parse(trimmed) as T
    } catch {
      return { raw: value }
    }
  }
  if (typeof value === 'object') {
    return value as T
  }
  return { value }
}

const firstQueryString = (value: unknown): string => {
  if (Array.isArray(value)) {
    return typeof value[0] === 'string' ? value[0].trim() : ''
  }
  return typeof value === 'string' ? value.trim() : ''
}

const parseTabFromQuery = (q: Record<string, unknown> | undefined): ChainDataTab => {
  const raw = firstQueryString(q?.tab)
  if (VALID_TABS.has(raw as ChainDataTab)) return raw as ChainDataTab
  const legacy = LEGACY_TAB_MAP[raw]
  return legacy ?? 'report'
}

const parseEntityTypeFromQuery = (q: Record<string, unknown> | undefined): ReconEntityType => {
  const raw = firstQueryString(q?.entityType).toUpperCase()
  return raw === 'TRADE' ? 'TRADE' : 'REPORT'
}

const parseReconStatusFromQuery = (q: Record<string, unknown> | undefined): string => {
  const raw = firstQueryString(q?.status).toUpperCase()
  return VALID_RECON_STATUSES.has(raw) ? raw : 'ALL'
}

const parseDeadStatusFromQuery = (q: Record<string, unknown> | undefined): string => {
  const raw = firstQueryString(q?.status).toUpperCase()
  return VALID_DEAD_STATUSES.has(raw) ? raw : 'DEAD'
}

// ---------------- 业务清单（对账的「全部 / 已上链 / 未上链」三个视图共用一张表） ----------------
/**
 * 一张表回答三件事，而不是三张表：
 * 「全部」看业务总量、「已上链」看核对结果、「未上链」看还差什么。
 * 核对结果列只有已上链行有值；「问题」列仅在该行确有异常时才出现（列本身按需渲染）。
 */
type ChainScope = 'all' | 'on' | 'off'

interface BizRow {
  key: string
  /** 报告编号 / 交易编号 */
  no: string
  /** 业务状态文案（已上链 / 审核中 / 已完成 …） */
  statusText: string
  /** 金额文案（报告为总排放，交易为成交额） */
  amount: string
  onChain: boolean
  /** 核对结论码，未上链为 null */
  reconStatus: string | null
  /** 异常说明（仅异常行非空）：不符字段 + 后端原因 */
  problem: string
  /** 链上交易哈希（用于打开链上详情） */
  txHash: string
}

const reportScope = ref<ChainScope>('all')
const tradeScope = ref<ChainScope>('all')
const reportBizRows = ref<BizRow[]>([])
const tradeBizRows = ref<BizRow[]>([])
const bizLoading = ref(false)
const bizLoadFailed = ref(false)
/** 核对结果筛选：ALL / MATCHED / MISMATCH / UNVERIFIABLE / OFF_CHAIN */
const bizResultFilter = ref<string>('ALL')

const RECON_STATUS_TEXT_KEYS: Readonly<Record<string, string>> = {
  MATCHED: 'chainOps.statusMatched',
  CONTENT_MISMATCH: 'chainData.resultMismatch',
  MISSING_ON_CHAIN: 'chainData.resultMismatch',
  INSUFFICIENT_DATA: 'chainData.resultUnverifiable',
  HISTORICAL_V1: 'chainData.resultUnverifiable',
  HISTORICAL_MOCK: 'chainData.resultUnverifiable',
  UNVERIFIABLE: 'chainData.resultUnverifiable',
}

/** 七个后端判据 → 三句人话（一致 / 不一致 / 无法核验） */
const reconResultLabel = (status: string | null): string => {
  if (!status) return EMPTY
  const key = RECON_STATUS_TEXT_KEYS[status]
  return key ? t(key) : t('chainData.resultUnverifiable')
}

const resultTone = (status: string | null): 'success' | 'danger' | 'warning' | 'info' => {
  if (!status) return 'info'
  if (status === 'MATCHED') return 'success'
  if (status === 'CONTENT_MISMATCH' || status === 'MISSING_ON_CHAIN') return 'danger'
  return 'warning'
}

const loadBizRows = async () => {
  if (!isAdmin.value) return
  bizLoading.value = true
  bizLoadFailed.value = false
  const [reportsRes, tradesRes] = await Promise.allSettled([
    getReportList({ pageNum: 1, pageSize: 100 }),
    listTrades({ pageNum: 1, pageSize: 100 }),
  ])

  const reconByNo = new Map<string, { status?: string; mismatchFields?: string[]; reason?: string }>()
  for (const row of reconResult.value?.details ?? []) {
    const key = String(row.reportNo || '')
    if (key) reconByNo.set(key, row)
  }

  if (reportsRes.status === 'fulfilled') {
    const items = reportsRes.value?.items ?? []
    reportBizRows.value = items.map((r) => {
      const recon = reconByNo.get(String(r.reportNo ?? ''))
      return {
        key: `report-${r.id}`,
        no: String(r.reportNo ?? r.id ?? EMPTY),
        statusText: r.statusText || String(r.status ?? EMPTY),
        amount: formatNumber(r.totalEmission),
        onChain: Boolean(r.blockchainTxHash),
        reconStatus: recon?.status ?? null,
        problem: [recon?.mismatchFields?.length ? recon.mismatchFields.join('、') : '', recon?.reason || '']
          .filter(Boolean)
          .join(' · '),
        txHash: String(r.blockchainTxHash || ''),
      }
    })
  } else {
    bizLoadFailed.value = true
    reportBizRows.value = []
  }

  if (tradesRes.status === 'fulfilled') {
    const items = tradesRes.value?.items ?? []
    tradeBizRows.value = items.map((tr) => {
      const recon = reconByNo.get(String(tr.tradeNo ?? ''))
      return {
        key: `trade-${tr.id}`,
        no: String(tr.tradeNo ?? tr.id ?? EMPTY),
        statusText: tr.statusText || String(tr.status ?? EMPTY),
        amount: formatNumber(tr.totalAmount),
        onChain: Boolean(tr.blockchainTxHash),
        reconStatus: recon?.status ?? null,
        problem: [recon?.mismatchFields?.length ? recon.mismatchFields.join('、') : '', recon?.reason || '']
          .filter(Boolean)
          .join(' · '),
        txHash: String(tr.blockchainTxHash || ''),
      }
    })
  } else {
    bizLoadFailed.value = true
    tradeBizRows.value = []
  }

  bizLoading.value = false
}

const scopeOf = (tab: ChainDataTab): ChainScope =>
  tab === 'trade' ? tradeScope.value : reportScope.value

const bizRowsOfTab = computed<BizRow[]>(() => (
  isTradeReconMode.value ? tradeBizRows.value : reportBizRows.value
))

/** 当前页签 + 分段开关 + 关键词 + 核对结果筛选后的行 */
const visibleBizRows = computed<BizRow[]>(() => {
  const scope = scopeOf(activeTab.value)
  const kw = reconKeyword.value.trim().toLowerCase()
  const filter = bizResultFilter.value
  return bizRowsOfTab.value.filter((row) => {
    if (scope === 'on' && !row.onChain) return false
    if (scope === 'off' && row.onChain) return false
    if (kw && !row.no.toLowerCase().includes(kw)) return false
    if (filter === 'OFF_CHAIN' && row.onChain) return false
    if (filter === 'MATCHED' && row.reconStatus !== 'MATCHED') return false
    if (filter === 'MISMATCH' && !['CONTENT_MISMATCH', 'MISSING_ON_CHAIN'].includes(String(row.reconStatus))) return false
    if (filter === 'UNVERIFIABLE'
      && !['INSUFFICIENT_DATA', 'HISTORICAL_V1', 'HISTORICAL_MOCK', 'UNVERIFIABLE'].includes(String(row.reconStatus))) return false
    return true
  })
})

/** 存在异常行时才渲染「问题」列与核对结果筛选——空列不占版面 */
const hasProblemRows = computed(() => bizRowsOfTab.value.some((row) => row.problem !== ''))
const hasReconIssues = computed<boolean>(() => {
  const r = reconResult.value
  if (!r) return false
  return (r.missingOnChain ?? 0) + (r.contentMismatch ?? 0) + (r.insufficientData ?? 0)
    + (r.historicalV1 ?? 0) + (r.historicalMock ?? 0) + (r.unverifiable ?? 0) > 0
})

const onSegmentChange = (payload: { index: number; value: string }) => {
  const scope = payload.value as ChainScope
  if (payload.index === 1) {
    reportScope.value = scope
    activeTab.value = 'report'
  } else if (payload.index === 2) {
    tradeScope.value = scope
    activeTab.value = 'trade'
  }
}

// ---------------- 对账 ----------------
const reconEntityType = ref<ReconEntityType>('REPORT')
const reconStatusFilter = ref<string>('ALL')
const reconKeyword = ref('')
const reconPage = ref(1)
const reconPageSize = ref(20)

const reconLoading = ref(false)
const reconLoadFailed = ref(false)
const reconResult = ref<ChainReconciliationResult | null>(null)
let reconFetchSeq = 0

const loadReconciliation = async () => {
  const seq = ++reconFetchSeq
  reconLoading.value = true
  reconLoadFailed.value = false
  try {
    const keyword = reconKeyword.value.trim()
    const status = reconStatusFilter.value.trim()
    const params: ChainReconciliationQuery = {
      pageNum: reconPage.value,
      pageSize: reconPageSize.value,
      entityType: reconEntityType.value,
      ...(status && status !== 'ALL' ? { status } : {}),
      ...(keyword ? { keyword } : {}),
    }
    const result = await getChainReconciliation(params)
    if (seq !== reconFetchSeq) return
    reconResult.value = result ?? null
  } catch {
    if (seq !== reconFetchSeq) return
    reconLoadFailed.value = true
    ElMessage.error(t('chainOps.reconciliationFailed'))
    reconResult.value = null
  } finally {
    if (seq === reconFetchSeq) {
      reconLoading.value = false
    }
  }
}

const reconDetails = computed(() => reconResult.value?.details || [])
const reconTotal = computed(() => reconResult.value?.filteredTotal ?? reconResult.value?.total ?? 0)
const isTradeReconMode = computed(() => reconEntityType.value === 'TRADE')

const isTradeRow = (row: ChainReconciliationDetail): boolean =>
  (row.entityType || reconEntityType.value) === 'TRADE'

const txHashForRow = (row: ChainReconciliationDetail): string => {
  if (row.chainTxHash) return row.chainTxHash
  if (row.dbTxHash && !row.dbTxHash.startsWith('tx_mock_')) return row.dbTxHash
  return ''
}

/** 明细行状态 → 标签色。只有 MATCHED 是正常的，其余都需要人看。 */
const reconStatusTag = (status?: string) => {
  switch (status) {
    case 'MATCHED': return 'success'
    case 'MISSING_ON_CHAIN': return 'danger'
    case 'CONTENT_MISMATCH': return 'warning'
    case 'UNVERIFIABLE': return 'info'
    // 数据不足需人介入，不能和「既定历史欠账」共用同一视觉语气
    case 'INSUFFICIENT_DATA': return 'warning'
    case 'HISTORICAL_V1': return 'info'
    case 'HISTORICAL_MOCK': return 'info'
    default: return 'info'
  }
}

const reconStatusText = (status?: string) => {
  switch (status) {
    case 'MATCHED': return t('chainOps.statusMatched')
    case 'MISSING_ON_CHAIN': return t('chainOps.statusMissingOnChain')
    case 'CONTENT_MISMATCH': return t('chainOps.statusContentMismatch')
    case 'UNVERIFIABLE': return t('chainOps.statusUnverifiable')
    case 'INSUFFICIENT_DATA': return t('chainOps.statusInsufficientData')
    case 'HISTORICAL_V1': return t('chainOps.statusHistoricalV1')
    case 'HISTORICAL_MOCK': return t('chainOps.statusHistoricalMock')
    default: return status || EMPTY
  }
}

// ---------------- 跨页联动 ----------------
const goVerifyRemedy = () => {
  void router?.push?.('/auditor/verify/list')
}

const goSearchForNo = (no: string, isTrade: boolean) => {
  void router?.push?.({
    path: '/search',
    query: {
      tab: isTrade ? 'trades' : 'reports',
      ...(no ? { keyword: no } : {}),
    },
  })
}

/** 刷新：先重核，再把核对结论 join 回业务清单 */
const refreshAll = async () => {
  await loadReconciliation()
  await loadBizRows()
}

// ---------------- 上链失败待处理（原「死信队列」） ----------------
const deadAggregateType = ref<string>('ALL')
const deadStatusFilter = ref<string>('DEAD')
/**
 * 是否存在「业务已完成但写链失败」的消息。
 *
 * <p>只有存在失败时才出现该页签：健康态不摆一个恒空的运维页签。
 * 探测用一次 status=ALL 拉取后按状态过滤（SENT 是历史成功记录，不算待处理）。</p>
 */
const chainFailureTotal = ref(0)
const probeChainFailures = async () => {
  if (!isAdmin.value) return
  try {
    const page = await getDeadLetters({ pageNum: 1, pageSize: 100, status: 'ALL' })
    chainFailureTotal.value = (page?.items ?? []).filter((r) => r.status !== 'SENT').length
  } catch {
    chainFailureTotal.value = 0
  }
}
const hasChainFailures = computed(() => chainFailureTotal.value > 0)

/** 死信状态 → 中文（DEAD/FAILED/PENDING/SENT 是后端枚举名，不该直接出现在界面） */
const DEAD_STATUS_I18N: Readonly<Record<string, string>> = {
  DEAD: 'chainData.deadStatusDead',
  FAILED: 'chainData.deadStatusFailed',
  PENDING: 'chainData.deadStatusPending',
  SENT: 'chainData.deadStatusSent',
}
const deadStatusLabel = (status?: string): string => {
  const key = DEAD_STATUS_I18N[String(status ?? '').trim().toUpperCase()]
  return key ? t(key) : (status || EMPTY)
}
const deadLoading = ref(false)
const deadLoadFailed = ref(false)
const deadRows = ref<DeadLetterRow[]>([])
const deadTotal = ref(0)
const deadTotalKnown = ref(false)
const deadPage = ref(1)
const deadPageSize = ref(10)
const replaying = ref<number | null>(null)
let deadFetchSeq = 0

const loadDeadLetters = async () => {
  const seq = ++deadFetchSeq
  deadLoading.value = true
  deadLoadFailed.value = false
  try {
    const aggregateType = deadAggregateType.value.trim()
    const status = deadStatusFilter.value.trim()
    const params: DeadLettersQuery = {
      pageNum: deadPage.value,
      pageSize: deadPageSize.value,
      ...(aggregateType && aggregateType !== 'ALL' ? { aggregateType } : {}),
      ...(status ? { status } : {}),
    }
    const page = await getDeadLetters(params)
    if (seq !== deadFetchSeq) return
    deadRows.value = page?.items || []
    if (typeof page?.total === 'number' && Number.isFinite(page.total)) {
      deadTotal.value = page.total
      deadTotalKnown.value = true
    } else {
      deadTotal.value = 0
      deadTotalKnown.value = false
    }
  } catch {
    if (seq !== deadFetchSeq) return
    deadLoadFailed.value = true
    deadTotalKnown.value = false
    ElMessage.error(t('chainOps.deadLoadFailed'))
    deadRows.value = []
    deadTotal.value = 0
  } finally {
    if (seq === deadFetchSeq) {
      deadLoading.value = false
    }
  }
}

const onReplay = async (row: DeadLetterRow) => {
  if (replaying.value !== null) return
  try {
    await ElMessageBox.confirm(
      t('chainOps.replayConfirm', { id: row.id }),
      t('chainOps.replayTitle'),
      { confirmButtonText: t('common.confirm'), cancelButtonText: t('common.cancel'), type: 'warning' },
    )
  } catch {
    return
  }
  replaying.value = row.id
  try {
    await replayDeadLetter(row.id)
    ElMessage.success(t('chainOps.replaySuccess'))
    await loadDeadLetters()
  } catch {
    ElMessage.error(t('chainOps.replayFailed'))
  } finally {
    replaying.value = null
  }
}

const deadPayloadVisible = ref(false)
const deadPayloadTitle = ref('')
const deadPayloadContent = ref('')

const openDeadPayload = (row: DeadLetterRow) => {
  const parsed = parseRecord(row.payload)
  deadPayloadTitle.value = `${t('chainOps.deadPayloadTitle')} · ${row.messageId || `#${row.id}`}`
  deadPayloadContent.value = parsed ? JSON.stringify(parsed, null, 2) : EMPTY
  deadPayloadVisible.value = true
}

const deadStatusTagType = (status?: string) => {
  switch (status) {
    case 'SENT': return 'success'
    case 'DEAD': return 'danger'
    case 'FAILED': return 'warning'
    case 'PENDING': return 'info'
    default: return 'info'
  }
}

// ---------------- 链上浏览（区块 + 状态，Promise.allSettled 独立容错） ----------------
const chainStatus = ref<BlockchainStatusResponse | null>(null)
const statusLoading = ref(false)
const statusLoadFailed = ref(false)

const ledgerSummary = ref<BlockchainLedgerSummaryResponse | null>(null)
const ledgerLoading = ref(false)
const ledgerLoadFailed = ref(false)

const blocks = ref<BlockchainBlockResponse[]>([])
const blocksTotal = ref(0)
const blocksTotalKnown = ref(false)
const blocksPage = ref(1)
const blocksPageSize = ref(10)
const blocksLoading = ref(false)
const blocksLoadFailed = ref(false)

const applyStatusResponse = (raw: unknown) => {
  const result = parseRecord<BlockchainStatusResponse>(raw)
  if (result && typeof result === 'object' && 'connected' in result) {
    const rec = result as Record<string, unknown>
    chainStatus.value = {
      connected: Boolean(rec.connected),
      channel: typeof rec.channel === 'string' ? rec.channel : undefined,
      peers: typeof rec.peers === 'number' ? rec.peers : undefined,
      orderers: typeof rec.orderers === 'number' ? rec.orderers : undefined,
      mode: typeof rec.mode === 'string' ? rec.mode : undefined,
      mspId: typeof rec.mspId === 'string' ? rec.mspId : undefined,
      chaincode: typeof rec.chaincode === 'string' ? rec.chaincode : undefined,
      caEnabled: typeof rec.caEnabled === 'boolean' ? rec.caEnabled : undefined,
      timestamp: typeof rec.timestamp === 'string' ? rec.timestamp : undefined,
    }
    return true
  }
  chainStatus.value = null
  return false
}

const loadStatus = async () => {
  statusLoading.value = true
  statusLoadFailed.value = false
  try {
    const raw = await getStatus()
    if (!applyStatusResponse(raw)) {
      statusLoadFailed.value = true
    }
  } catch {
    statusLoadFailed.value = true
    chainStatus.value = null
    ElMessage.error(t('blockchain.loadStatusFailed'))
  } finally {
    statusLoading.value = false
  }
}

const loadLedgerSummary = async () => {
  ledgerLoading.value = true
  ledgerLoadFailed.value = false
  try {
    const raw = await getLedgerSummary()
    const parsed = parseRecord<BlockchainLedgerSummaryResponse>(raw)
    ledgerSummary.value = parsed && typeof parsed === 'object'
      ? (parsed as BlockchainLedgerSummaryResponse)
      : null
    if (!ledgerSummary.value) ledgerLoadFailed.value = true
  } catch {
    ledgerLoadFailed.value = true
    ledgerSummary.value = null
  } finally {
    ledgerLoading.value = false
  }
}

const loadBlocks = async () => {
  blocksLoading.value = true
  blocksLoadFailed.value = false
  try {
    const blockPage = await getLatestBlocks({ pageNum: blocksPage.value, pageSize: blocksPageSize.value })
    blocks.value = blockPage?.items || []
    if (typeof blockPage?.total === 'number' && Number.isFinite(blockPage.total)) {
      blocksTotal.value = blockPage.total
      blocksTotalKnown.value = true
    } else {
      blocksTotal.value = 0
      blocksTotalKnown.value = false
    }
  } catch {
    blocksLoadFailed.value = true
    blocksTotalKnown.value = false
    blocks.value = []
    blocksTotal.value = 0
    ElMessage.error(t('blockchain.loadBlocksFailed'))
  } finally {
    blocksLoading.value = false
  }
}

/** 首屏/刷新：状态 + 区块独立容错，互不连坐 */
const loadChainBrowse = async () => {
  statusLoading.value = true
  blocksLoading.value = true
  statusLoadFailed.value = false
  blocksLoadFailed.value = false

  const [statusRes, blocksRes] = await Promise.allSettled([
    getStatus(),
    getLatestBlocks({ pageNum: blocksPage.value, pageSize: blocksPageSize.value }),
  ])

  if (statusRes.status === 'fulfilled') {
    if (!applyStatusResponse(statusRes.value)) {
      statusLoadFailed.value = true
    }
  } else {
    statusLoadFailed.value = true
    chainStatus.value = null
    ElMessage.error(t('blockchain.loadStatusFailed'))
  }
  statusLoading.value = false

  if (blocksRes.status === 'fulfilled') {
    const blockPage = blocksRes.value
    blocks.value = blockPage?.items || []
    if (typeof blockPage?.total === 'number' && Number.isFinite(blockPage.total)) {
      blocksTotal.value = blockPage.total
      blocksTotalKnown.value = true
    } else {
      blocksTotal.value = 0
      blocksTotalKnown.value = false
    }
  } else {
    blocksLoadFailed.value = true
    blocksTotalKnown.value = false
    blocks.value = []
    blocksTotal.value = 0
    ElMessage.error(t('blockchain.loadBlocksFailed'))
  }
  blocksLoading.value = false
}

const onBlocksSizeChange = (size: number) => {
  blocksPageSize.value = size
  blocksPage.value = 1
  void loadBlocks()
}

const onBlocksCurrentChange = (page: number) => {
  blocksPage.value = page
  void loadBlocks()
}

const statusDisplayMode = computed(() => {
  if (statusLoading.value || statusLoadFailed.value || !chainStatus.value?.mode) return EMPTY
  return blockchainModeLabel(chainStatus.value.mode, t)
})

const statusDisplayPeers = computed(() => {
  if (statusLoading.value || statusLoadFailed.value) return EMPTY
  const peers = chainStatus.value?.peers
  return typeof peers === 'number' && Number.isFinite(peers) ? formatNumber(peers) : EMPTY
})

const txStatusTag = (status?: string) => {
  switch (status) {
    case 'VALID':
    case 'CONFIRMED':
      return 'success'
    case 'INVALID':
    case 'FAILED':
      return 'danger'
    case 'PENDING':
      return 'warning'
    default:
      return 'info'
  }
}

const txStatusText = (status?: string) => {
  switch (status) {
    case 'VALID': return t('blockchain.txStatusValidated')
    case 'INVALID': return t('blockchain.txStatusInvalid')
    case 'CONFIRMED': return t('blockchain.txStatusConfirmed')
    case 'PENDING': return t('blockchain.txStatusPending')
    case 'FAILED': return t('blockchain.txStatusFailed')
    default: return status || EMPTY
  }
}

// ---------------- 区块下钻 (queryBlock) & 交易详情抽屉 (ChainTxDetailDrawer) ----------------
const blockDetailVisible = ref(false)
const blockDetailLoading = ref(false)
const blockDetail = ref<Record<string, unknown> | null>(null)
const blockDetailHeight = ref(0)

const blockDetailTxKnown = computed(() => Array.isArray(blockDetail.value?.transactions))
const blockDetailTransactions = computed(() =>
  Array.isArray(blockDetail.value?.transactions)
    ? (blockDetail.value.transactions as BlockchainTransactionResponse[])
    : [],
)
const blockDetailEmptyText = computed(() => {
  if (blockDetailLoading.value) return t('common.loading')
  return blockDetailTxKnown.value ? t('blockchain.blockDetailEmpty') : t('common.loadFailedHint')
})
const blockDetailMetaText = computed(() => {
  if (!blockDetailTxKnown.value) return t('common.loadFailed')
  return t('blockchain.blockDetailMeta', {
    count: blockDetailTransactions.value.length,
    channel: String(blockDetail.value?.channel || EMPTY),
  })
})

const openBlockDetail = async (blockNumber: number) => {
  blockDetailHeight.value = blockNumber
  blockDetailVisible.value = true
  blockDetailLoading.value = true
  blockDetail.value = null
  try {
    blockDetail.value = parseRecord<Record<string, unknown>>(await queryBlock(blockNumber)) as Record<string, unknown> | null
  } catch {
    ElMessage.error(t('blockchain.loadBlocksFailed'))
  } finally {
    blockDetailLoading.value = false
  }
}

const txDrawerVisible = ref(false)
const activeTxHash = ref<string | null>(null)
const activeTxInitial = ref<BlockchainTransactionResponse | null>(null)

const openTxDrawer = (txHash: string, initialTx?: BlockchainTransactionResponse | null) => {
  const hash = (txHash || '').trim()
  if (!hash) return
  activeTxHash.value = hash
  activeTxInitial.value = initialTx ?? null
  txDrawerVisible.value = true
}

// ---------------- 顶部概览条（4 张业务卡：连接状态 / 碳报告数 / 碳交易数 / 最新区块数） ----------------
/**
 * 4 张卡只回答「链上有什么、有多少」——不再铺开 7 类对账结果。
 *
 * <p>数据源仍是 `GET /blockchain/ledger-summary`（既有端点，端点基线不变）；
 * 原「三端口径对照条」已删除，其数据改为喂这 4 张卡。加载失败或字段缺失一律渲染 `—`，
 * 不填 0（0 是「确实是 0」，缺失是「不知道」）。</p>
 */
const overviewStats = computed(() => {
  const summary = ledgerSummary.value
  const unavailable = ledgerLoading.value || ledgerLoadFailed.value || summary === null
  const statusUnavailable = statusLoading.value || statusLoadFailed.value || chainStatus.value === null

  const num = (value: unknown): number | string => (
    typeof value === 'number' && Number.isFinite(value) ? value : EMPTY
  )
  const onChainSub = (value: unknown): string => (
    typeof value === 'number' && Number.isFinite(value)
      ? t('chainData.onChainSub', { count: value })
      : EMPTY
  )

  const connected = !statusUnavailable && chainStatus.value?.connected === true
  const modeLabel = !statusUnavailable && chainStatus.value?.mode
    ? blockchainModeLabel(chainStatus.value.mode, t)
    : ''
  const connectionValue = statusUnavailable
    ? EMPTY
    : (connected
      ? t('chainData.connectionOnline', { mode: modeLabel || EMPTY })
      : t('chainData.connectionOffline'))

  return [
    {
      label: t('chainData.cardConnection'),
      value: connectionValue,
      delta: !statusUnavailable && chainStatus.value?.channel ? chainStatus.value.channel : EMPTY,
      tone: connected ? ('pos' as const) : ('neu' as const),
      icon: Connection,
    },
    {
      label: t('chainData.cardReports'),
      value: unavailable ? EMPTY : num(summary?.dbReportsTotal),
      unit: unavailable ? '' : t('chainOps.unitReports'),
      delta: unavailable ? EMPTY : onChainSub(summary?.dbReportsOnChain),
      tone: 'neu' as const,
      icon: Document,
      segments: unavailable
        ? []
        : [
          { value: 'all', label: t('chainData.scopeAll'), count: Number(summary?.dbReportsTotal ?? 0) },
          { value: 'on', label: t('chainData.scopeOnChain'), count: Number(summary?.dbReportsOnChain ?? 0) },
          {
            value: 'off',
            label: t('chainData.scopeOffChain'),
            count: Math.max(0, Number(summary?.dbReportsTotal ?? 0) - Number(summary?.dbReportsOnChain ?? 0)),
          },
        ],
    },
    {
      label: t('chainData.cardTrades'),
      value: unavailable ? EMPTY : num(summary?.dbTradesTotal),
      unit: unavailable ? '' : t('chainOps.unitMessages'),
      delta: unavailable ? EMPTY : onChainSub(summary?.dbTradesOnChain),
      tone: 'neu' as const,
      icon: Tickets,
      segments: unavailable
        ? []
        : [
          { value: 'all', label: t('chainData.scopeAll'), count: Number(summary?.dbTradesTotal ?? 0) },
          { value: 'on', label: t('chainData.scopeOnChain'), count: Number(summary?.dbTradesOnChain ?? 0) },
          {
            value: 'off',
            label: t('chainData.scopeOffChain'),
            count: Math.max(0, Number(summary?.dbTradesTotal ?? 0) - Number(summary?.dbTradesOnChain ?? 0)),
          },
        ],
    },
    {
      label: t('chainData.cardBlocks'),
      value: unavailable ? EMPTY : num(summary?.chainBlocksTotal),
      delta: unavailable ? EMPTY : t('chainData.cardBlocksHint'),
      tone: 'neu' as const,
      icon: Refresh,
    },
  ]
})

// ---------------- 角色可见性：第三方监管只读区块 ----------------
const appStore = useAppStore()
const isAdmin = computed(() => appStore.role === ROLE.ADMIN)

/**
 * 合并页的四个页签里，对账与死信是管理员运维动作；第三方监管只保留「最新区块」。
 * 路由仍是同一个（`/enterprise/blockchain/browser`），内容按角色收敛。
 */
const visibleTabs = computed<ChainDataTab[]>(() => (
  isAdmin.value ? ['report', 'trade', 'dead', 'blocks'] : ['blocks']
))

const reconTabs = computed<ChainDataTab[]>(() => (
  visibleTabs.value.filter((tab) => tab === 'report' || tab === 'trade')
))

const tabLabel = (tab: ChainDataTab): string => {
  switch (tab) {
    case 'report': return t('chainData.tabReportRecon')
    case 'trade': return t('chainData.tabTradeRecon')
    case 'dead': return t('chainData.tabDeadLetters')
    default: return t('chainData.tabBlocks')
  }
}

// ---------------- 双向 route.query 同步 ----------------
const buildRouteQuery = (): Record<string, string> => {
  const query: Record<string, string> = {
    tab: activeTab.value,
  }
  if (activeTab.value === 'report' || activeTab.value === 'trade') {
    if (reconStatusFilter.value && reconStatusFilter.value !== 'ALL') {
      query.status = reconStatusFilter.value
    }
    const kw = reconKeyword.value.trim()
    if (kw) {
      query.keyword = kw
    }
  } else if (activeTab.value === 'dead') {
    if (deadStatusFilter.value && deadStatusFilter.value !== 'DEAD') {
      query.status = deadStatusFilter.value
    }
  }
  return query
}

const queryMatchesCurrentRoute = (nextQuery: Record<string, string>): boolean => {
  const cur = (route?.query ?? {}) as Record<string, unknown>
  const curTab = firstQueryString(cur.tab)
  const curStatus = firstQueryString(cur.status)
  const curKeyword = firstQueryString(cur.keyword)
  return (
    curTab === (nextQuery.tab || '') &&
    curStatus === (nextQuery.status || '') &&
    curKeyword === (nextQuery.keyword || '')
  )
}

const syncRouteQuery = () => {
  const nextQuery = buildRouteQuery()
  if (queryMatchesCurrentRoute(nextQuery)) return
  void Promise.resolve(router?.replace?.({ query: nextQuery })).catch(() => {})
}

/**
 * 从 `route.query` 反推页面状态。
 *
 * <p>兼容三种历史深链：<br>
 * · `tab=reconciliation&entityType=TRADE`（旧对账单选）→ 交易对账页签；<br>
 * · `tab=transactions&txHash=…`（Search「查看链上交易」）→ 最新区块页签并直接打开该交易详情；<br>
 * · `tab=browse`（旧链上浏览）→ 最新区块页签。</p>
 */
const applyRouteQuery = (rawQuery: unknown, reloadOnDiff: boolean) => {
  const q = (rawQuery && typeof rawQuery === 'object' ? rawQuery : {}) as Record<string, unknown>
  const rawTab = firstQueryString(q.tab)
  let nextTab = parseTabFromQuery(q)
  if (rawTab === 'reconciliation' && parseEntityTypeFromQuery(q) === 'TRADE') {
    nextTab = 'trade'
  }
  if (!visibleTabs.value.includes(nextTab)) {
    nextTab = 'blocks'
  }
  let reconChanged = false
  let deadChanged = false

  if (nextTab !== activeTab.value) {
    activeTab.value = nextTab
  }

  if (nextTab === 'report' || nextTab === 'trade') {
    const wantedEntityType: ReconEntityType = nextTab === 'trade' ? 'TRADE' : 'REPORT'
    const nextStatus = parseReconStatusFromQuery(q)
    const nextKeyword = firstQueryString(q.keyword)
    if (wantedEntityType !== reconEntityType.value) {
      reconEntityType.value = wantedEntityType
      reconChanged = true
    }
    if (nextStatus !== reconStatusFilter.value) {
      reconStatusFilter.value = nextStatus
      reconChanged = true
    }
    if (nextKeyword !== reconKeyword.value) {
      reconKeyword.value = nextKeyword
      reconChanged = true
    }
  } else if (nextTab === 'dead') {
    const nextDeadStatus = parseDeadStatusFromQuery(q)
    if (nextDeadStatus !== deadStatusFilter.value) {
      deadStatusFilter.value = nextDeadStatus
      deadChanged = true
    }
  }

  const deepLinkTxHash = firstQueryString(q.txHash)
  if (deepLinkTxHash && deepLinkTxHash !== activeTxHash.value) {
    openTxDrawer(deepLinkTxHash)
  }

  if (reloadOnDiff) {
    if (reconChanged) {
      reconPage.value = 1
      void loadReconciliation()
    }
    if (deadChanged) {
      deadPage.value = 1
      void loadDeadLetters()
    }
  }
}

applyRouteQuery(route?.query, false)

watch(
  () => route?.query,
  (nextQuery) => {
    applyRouteQuery(nextQuery, true)
  },
  { deep: true },
)

watch(activeTab, (tab) => {
  if (tab === 'report' || tab === 'trade') {
    const wantedEntityType: ReconEntityType = tab === 'trade' ? 'TRADE' : 'REPORT'
    if (wantedEntityType !== reconEntityType.value) {
      reconEntityType.value = wantedEntityType
      reconPage.value = 1
      void loadReconciliation()
    }
  }
  syncRouteQuery()
})

// ---------------- 筛选与分页交互处理 ----------------
const onReconStatusChange = (val?: string) => {
  reconStatusFilter.value = val ? val : 'ALL'
  reconPage.value = 1
  syncRouteQuery()
  void loadReconciliation()
}

const onReconSearch = () => {
  reconPage.value = 1
  syncRouteQuery()
  void loadReconciliation()
}

const onReconReset = () => {
  reconStatusFilter.value = 'ALL'
  reconKeyword.value = ''
  reconPage.value = 1
  syncRouteQuery()
  void loadReconciliation()
}

const onReconSizeChange = (size: number) => {
  reconPageSize.value = size
  reconPage.value = 1
  void loadReconciliation()
}

const onReconCurrentChange = (page: number) => {
  reconPage.value = page
  void loadReconciliation()
}

const onDeadFilterChange = () => {
  deadPage.value = 1
  syncRouteQuery()
  void loadDeadLetters()
}

const onDeadSizeChange = (size: number) => {
  deadPageSize.value = size
  deadPage.value = 1
  void loadDeadLetters()
}

const onDeadCurrentChange = (page: number) => {
  deadPage.value = page
  void loadDeadLetters()
}

onMounted(() => {
  // 第三方监管只有最新区块页签：不请求对账/死信（既省一次往返，也避免无权数据进内存）
  if (isAdmin.value) {
    void loadReconciliation().then(() => loadBizRows())
    void probeChainFailures()
    if (deadStatusFilter.value) void loadDeadLetters()
  }
  void loadLedgerSummary()
  void loadChainBrowse()
})
</script>

<template>
  <section class="chain-ops-page pen-enter">
    <PageHeader
      :title="t('chainOps.title')"
      :description="t('pageHints.chainOps')"
      :crumbs="[t('chainOps.breadcrumbOps'), t('chainOps.breadcrumbChain')]"
    />

    <StatStrip
      :items="overviewStats"
      :columns="4"
      :loading="ledgerLoading || statusLoading"
      :segment-values="{ 1: reportScope, 2: tradeScope }"
      :segments-disabled="bizLoading"
      @segment-change="onSegmentChange"
    />

    <el-tabs v-model="activeTab" class="chain-ops-tabs">
      <!-- Tab 1: 链上对账 -->
      <el-tab-pane
        v-for="reconTab in reconTabs"
        :key="reconTab"
        :label="tabLabel(reconTab)"
        :name="reconTab"
      >
        <FilterBar :aria-label="t('chainOps.tabReconciliation')">
          <label v-if="hasProblemRows" class="pen-field">
            <span class="pen-field__label">{{ t('chainData.filterResult') }}</span>
            <el-select
              v-model="bizResultFilter"
              data-testid="recon-status-select"
              style="width: 170px"
            >
              <el-option :label="t('chainData.scopeAll')" value="ALL" />
              <el-option :label="t('chainData.resultMatched')" value="MATCHED" />
              <el-option :label="t('chainData.resultMismatch')" value="MISMATCH" />
              <el-option :label="t('chainData.resultUnverifiable')" value="UNVERIFIABLE" />
              <el-option :label="t('chainData.resultOffChain')" value="OFF_CHAIN" />
            </el-select>
          </label>

          <label class="pen-field">
            <span class="pen-field__label">{{ t('common.keyword') }}</span>
            <el-input
              v-model="reconKeyword"
              data-testid="recon-keyword-input"
              :placeholder="t('chainOps.filterKeywordPlaceholder')"
              clearable
              style="width: 240px"
            />
          </label>
        </FilterBar>

        <DataPanel
          :title="isTradeReconMode ? t('chainData.panelTradeList') : t('chainData.panelReportList')"
          :meta="bizLoadFailed ? t('common.loadFailed') : t('common.total', { count: visibleBizRows.length })"
          :error="bizLoadFailed"
          @retry="loadBizRows"
        >
          <template #actions>
            <el-button
              :icon="Refresh"
              :loading="bizLoading || reconLoading"
              @click="refreshAll"
            >
              {{ t('chainData.refreshAll') }}
            </el-button>
          </template>

          <el-table
            :data="visibleBizRows"
            v-loading="bizLoading || reconLoading"
            :empty-text="bizLoading ? t('common.loading') : t('chainData.listEmpty')"
          >
            <el-table-column
              prop="no"
              :label="isTradeReconMode ? t('chainOps.colTradeNo') : t('chainOps.colReportNo')"
              min-width="180"
              show-overflow-tooltip
            />
            <el-table-column prop="statusText" :label="t('common.status')" min-width="110" />
            <el-table-column
              prop="amount"
              :label="isTradeReconMode ? t('chainOps.colDbTradeAmount') : t('chainOps.colDbEmission')"
              min-width="130"
            />
            <el-table-column prop="reconStatus" :label="t('chainData.colReconResult')" min-width="110">
              <template #default="{ row }">
                <el-tag v-if="row.reconStatus" :type="resultTone(row.reconStatus)" size="small">
                  {{ reconResultLabel(row.reconStatus) }}
                </el-tag>
                <span v-else class="recon-muted">{{ EMPTY }}</span>
              </template>
            </el-table-column>
            <!-- 只有存在异常行时才出现「问题」列：健康态不摆一整列破折号 -->
            <el-table-column
              v-if="hasProblemRows"
              prop="problem"
              :label="t('chainData.colProblem')"
              min-width="240"
              show-overflow-tooltip
            >
              <template #default="{ row }">
                <span v-if="row.problem">{{ row.problem }}</span>
                <span v-else class="recon-muted">{{ EMPTY }}</span>
              </template>
            </el-table-column>
            <el-table-column :label="t('common.operation')" width="200" fixed="right">
              <template #default="{ row }">
                <div class="row-actions">
                  <el-button
                    v-if="row.txHash"
                    link
                    type="primary"
                    data-testid="recon-view-tx-btn"
                    @click="openTxDrawer(row.txHash)"
                  >
                    {{ t('chainOps.btnViewTx') }}
                  </el-button>
                  <el-button
                    link
                    type="primary"
                    data-testid="recon-go-search-btn"
                    @click="goSearchForNo(row.no, isTradeReconMode)"
                  >
                    {{ t('chainOps.btnGoSearch') }}
                  </el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
        </DataPanel>
      </el-tab-pane>

      <!-- Tab 2: 死信队列 -->
      <el-tab-pane v-if="isAdmin && hasChainFailures" :label="tabLabel('dead')" name="dead">
        <FilterBar :aria-label="t('chainOps.tabDeadLetters')">
          <label class="pen-field">
            <span class="pen-field__label">{{ t('chainOps.deadFilterType') }}</span>
            <el-select
              v-model="deadAggregateType"
              data-testid="dead-type-select"
              style="width: 160px"
              @change="onDeadFilterChange"
            >
              <el-option :label="t('common.all')" value="ALL" />
              <el-option :label="t('chainOps.reconEntityReport')" value="REPORT" />
              <el-option :label="t('chainOps.reconEntityTrade')" value="TRADE" />
            </el-select>
          </label>

          <label class="pen-field">
            <span class="pen-field__label">{{ t('chainOps.deadFilterStatus') }}</span>
            <el-select
              v-model="deadStatusFilter"
              data-testid="dead-status-select"
              style="width: 160px"
              @change="onDeadFilterChange"
            >
              <el-option :label="t('common.all')" value="ALL" />
              <el-option :label="t('chainData.deadStatusDead')" value="DEAD" />
              <el-option :label="t('chainData.deadStatusFailed')" value="FAILED" />
              <el-option :label="t('chainData.deadStatusPending')" value="PENDING" />
            </el-select>
          </label>

          <el-button :icon="Refresh" :loading="deadLoading" @click="loadDeadLetters">
            {{ t('common.refresh') }}
          </el-button>
        </FilterBar>

        <DataPanel
          :title="t('chainOps.tabDeadLetters')"
          :meta="deadLoadFailed ? t('chainOps.deadLoadFailed') : (deadTotalKnown ? t('common.total', { count: deadTotal }) : EMPTY)"
          :error="deadLoadFailed"
          @retry="loadDeadLetters"
        >
          <template #actions>
            <el-button :icon="Refresh" :loading="deadLoading" @click="loadDeadLetters">
              {{ t('common.refresh') }}
            </el-button>
          </template>

          <div class="tab-note" data-testid="dead-replay-hint">
            {{ t('chainOps.deadReplayHint') }}
          </div>

          <el-table
            :data="deadRows"
            v-loading="deadLoading"
            :empty-text="deadLoading ? t('common.loading') : t('chainOps.deadEmpty')"
          >
            <el-table-column prop="messageId" :label="t('chainOps.colMessageId')" min-width="190" show-overflow-tooltip />
            <el-table-column prop="aggregateType" :label="t('chainOps.colAggregate')" min-width="120">
              <template #default="{ row }">{{ row.aggregateType }} #{{ row.aggregateId }}</template>
            </el-table-column>
            <el-table-column prop="topic" :label="t('chainOps.colTopic')" min-width="160" show-overflow-tooltip />
            <el-table-column prop="status" :label="t('common.status')" min-width="100">
              <template #default="{ row }">
                <el-tag :type="deadStatusTagType(row.status)" size="small">{{ deadStatusLabel(row.status) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="retryCount" :label="t('chainOps.colRetryCount')" min-width="90" />
            <el-table-column prop="errorMessage" :label="t('chainOps.colError')" min-width="210" show-overflow-tooltip>
              <template #default="{ row }">{{ row.errorMessage || EMPTY }}</template>
            </el-table-column>
            <el-table-column prop="createdAt" :label="t('chainOps.colCreatedAt')" min-width="165">
              <template #default="{ row }">{{ formatDateTime(row.createdAt) || EMPTY }}</template>
            </el-table-column>
            <el-table-column :label="t('common.operation')" width="150" fixed="right">
              <template #default="{ row }">
                <div class="row-actions">
                  <el-button
                    link
                    type="primary"
                    data-testid="dead-payload-btn"
                    @click="openDeadPayload(row)"
                  >
                    {{ t('chainOps.deadPayloadBtn') }}
                  </el-button>
                  <el-button
                    link
                    type="primary"
                    :loading="replaying === row.id"
                    :disabled="Boolean(row.status && row.status !== 'DEAD')"
                    data-testid="dead-replay-btn"
                    @click="onReplay(row)"
                  >
                    {{ t('chainOps.replay') }}
                  </el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>

          <template #footer>
            <el-pagination
              v-model:current-page="deadPage"
              v-model:page-size="deadPageSize"
              background
              :page-sizes="[10, 20, 50]"
              layout="total, sizes, prev, pager, next"
              :total="deadTotal"
              data-testid="dead-pagination"
              @size-change="onDeadSizeChange"
              @current-change="onDeadCurrentChange"
            />
          </template>
        </DataPanel>
      </el-tab-pane>

      <!-- Tab 3: 链上浏览 -->
      <el-tab-pane :label="tabLabel('blocks')" name="blocks">
        <div class="browse-grid">
          <DataPanel
            :title="t('blockchain.tabBlocks')"
            :meta="blocksLoadFailed ? t('blockchain.loadBlocksFailed') : (blocksTotalKnown ? t('common.total', { count: blocksTotal }) : EMPTY)"
            :error="blocksLoadFailed"
            @retry="loadBlocks"
          >
            <el-table :data="blocks" v-loading="blocksLoading" :empty-text="t('common.noData')">
              <el-table-column prop="blockNumber" :label="t('blockchain.colBlockHeight')" min-width="110" />
              <el-table-column prop="blockHash" :label="t('blockchain.colBlockHash')" min-width="180" show-overflow-tooltip>
                <template #default="{ row }">{{ row.blockHash || EMPTY }}</template>
              </el-table-column>
              <el-table-column prop="txCount" :label="t('blockchain.colTxCount')" min-width="90">
                <template #default="{ row }">{{ typeof row.txCount === 'number' ? row.txCount : EMPTY }}</template>
              </el-table-column>
              <el-table-column prop="timestamp" :label="t('blockchain.colTimestamp')" min-width="165">
                <template #default="{ row }">{{ formatDateTime(row.timestamp) || EMPTY }}</template>
              </el-table-column>
              <el-table-column :label="t('common.operation')" width="90" fixed="right">
                <template #default="{ row }">
                  <el-button
                    link
                    type="primary"
                    data-testid="browse-view-block-btn"
                    @click="openBlockDetail(row.blockNumber)"
                  >
                    {{ t('common.view') }}
                  </el-button>
                </template>
              </el-table-column>
            </el-table>

            <template #footer>
              <el-pagination
                v-model:current-page="blocksPage"
                v-model:page-size="blocksPageSize"
                background
                :page-sizes="[10, 20, 50]"
                layout="total, sizes, prev, pager, next"
                :total="blocksTotal"
                data-testid="browse-blocks-pagination"
                @size-change="onBlocksSizeChange"
                @current-change="onBlocksCurrentChange"
              />
            </template>
          </DataPanel>


        </div>


      </el-tab-pane>
    </el-tabs>

    <!-- 死信载荷 JSON 预览弹窗 -->
    <el-dialog
      v-model="deadPayloadVisible"
      :title="deadPayloadTitle"
      width="680px"
      data-testid="dead-payload-dialog"
    >
      <pre class="snapshot-json" data-testid="dead-payload-pre">{{ deadPayloadContent }}</pre>
      <template #footer>
        <el-button @click="deadPayloadVisible = false">{{ t('common.close') }}</el-button>
      </template>
    </el-dialog>

    <!-- 区块下钻：块内交易明细 -->
    <el-dialog
      v-model="blockDetailVisible"
      :title="t('blockchain.blockDetailTitle', { height: blockDetailHeight })"
      width="880px"
      data-testid="browse-block-detail-dialog"
    >
      <div v-loading="blockDetailLoading">
        <p class="block-detail-meta" data-testid="browse-block-detail-meta">
          {{ blockDetailMetaText }}
        </p>
        <el-table :data="blockDetailTransactions" :empty-text="blockDetailEmptyText">
          <el-table-column prop="txHash" :label="t('blockchain.colTxHash')" min-width="200" show-overflow-tooltip />
          <el-table-column prop="senderMsp" :label="t('blockchain.colSenderMsp')" min-width="130">
            <template #default="{ row }">{{ row.senderMsp || EMPTY }}</template>
          </el-table-column>
          <el-table-column prop="function" :label="t('blockchain.colFunction')" min-width="170" show-overflow-tooltip>
            <template #default="{ row }">{{ row.function || EMPTY }}</template>
          </el-table-column>
          <el-table-column prop="status" :label="t('blockchain.colTxStatus')" min-width="100">
            <template #default="{ row }">
              <el-tag :type="txStatusTag(row.status)" size="small">{{ txStatusText(row.status) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="timestamp" :label="t('blockchain.colTimestamp')" min-width="165">
            <template #default="{ row }">{{ formatDateTime(row.timestamp) || EMPTY }}</template>
          </el-table-column>
          <el-table-column :label="t('common.operation')" width="110" fixed="right">
            <template #default="{ row }">
              <el-button
                v-if="row.txHash"
                link
                type="primary"
                data-testid="block-dialog-view-tx-btn"
                @click="openTxDrawer(row.txHash, row)"
              >
                {{ t('blockchain.btnViewTx') }}
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
      <template #footer>
        <el-button @click="blockDetailVisible = false">{{ t('common.close') }}</el-button>
      </template>
    </el-dialog>

    <!-- 链上交易完整解码抽屉 -->
    <ChainTxDetailDrawer
      v-model="txDrawerVisible"
      :tx-hash="activeTxHash"
      :initial-tx="activeTxInitial"
      @view-block="openBlockDetail"
    />
  </section>
</template>

<style scoped>
.chain-ops-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.chain-ops-tabs {
  padding: 0;
}

.tab-note {
  padding: var(--space-2) var(--space-4);
  border-bottom: 1px solid var(--pen-border);
  background: var(--pen-raised);
  color: var(--pen-muted);
  font-size: var(--fs-caption);
  line-height: 1.5;
}

.row-actions {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-2);
}

.recon-muted {
  color: var(--pen-faint);
}

.browse-grid {
  display: grid;
  gap: var(--space-4);
  margin-bottom: var(--space-4);
}

.status-row {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: var(--space-3);
  padding: var(--space-4);
}

.status-item {
  display: flex;
  flex-direction: column;
  gap: var(--space-1-5);
  padding: var(--space-3);
  border-radius: var(--radius-card);
  background: var(--pen-raised);
}

.status-label {
  color: var(--pen-faint);
  font-size: var(--fs-caption);
}

.dialog-body {
  min-height: 120px;
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.alert-action-row {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}

.dialog-guide-actions {
  display: flex;
  justify-content: flex-end;
}

.snapshot-json {
  margin: 0;
  padding: var(--space-3);
  max-height: 420px;
  overflow: auto;
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-control);
  background: var(--pen-sunken);
  color: var(--pen-ink);
  font-family: var(--font-mono);
  font-size: var(--fs-caption);
  line-height: 1.55;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.block-detail-meta {
  margin: 0 0 var(--space-3);
  color: var(--pen-muted);
  font-size: var(--fs-caption);
}
</style>
