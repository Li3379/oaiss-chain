<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：全站多维数据综合搜索中心 (Unified Search Center)
 * 【路由地址】：/search
 * 【访问权限】：企业 / 审核员 / 第三方监管 / 管理员（四角色均可访问）
 * 【界面可见功能】：
 *   1. 双 Tab：碳报告搜索 / 交易搜索，均为只读检索，不含任何写操作
 *   2. 碳报告检索：按关键词、企业 ID、报告状态过滤，分页呈现
 *   3. 交易检索：按关键词（企业/审核员仅按交易编号；管理员/监管支持交易号、企业名、信用代码及 TxHash）、
 *      交易类型、成交状态过滤，分页呈现买卖双方、数量、单价、总额、状态
 *   4. 匿名化与链上穿透门控：企业/审核员仅见脱敏别名且绝不渲染信用代码/哈希/链状态/跳链入口；
 *      管理员/第三方监管可见真实企业名、信用代码、上链状态并跳 /enterprise/blockchain/browser；
 *      仅管理员可见「去对账」跳 /admin/blockchain
 *   5. 双向 route.query 同步（tab / keyword / enterpriseId / status）与 DataPanel 失败占位重试
 * 【对应后端 Controller & API】：
 *   - SearchController:
 *     * GET /api/v1/search/reports -> searchReports() 碳报告历史检索
 *     * GET /api/v1/search/trades  -> searchTrades() 交易流水检索（按角色脱敏）
 * ==============================================================================
 */
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { CopyDocument, Document, Tickets } from '@element-plus/icons-vue'
import { searchReports, searchTrades } from '../api/search'
import { searchEnterprises } from '../api/enterprise'
import { useAppStore } from '../store'
import { ROLE } from '../config/menu'
import { formatDateTime, formatNumber } from '../utils/format'
import PageHeader from '../components/pen/PageHeader.vue'
import FilterBar from '../components/pen/FilterBar.vue'
import DataPanel from '../components/pen/DataPanel.vue'
import StatusTag from '../components/StatusTag.vue'
import type { CarbonReportSummary, SearchTradesQuery, TradeSummary } from '../types'

const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const appStore = useAppStore()

const activeTab = ref<'reports' | 'trades'>('reports')

const isAdmin = computed(() => appStore.role === ROLE.ADMIN)

/** 管理员与第三方监管具备真实主体与链上字段穿透权限（Fail-Closed） */
const canPenetrateChain = computed(
  () => appStore.role === ROLE.ADMIN || appStore.role === ROLE.THIRD_PARTY,
)

/** 企业/审核员检索到的是脱敏别名；管理员/第三方监管可见真实主体名称 */
const namesAreMasked = computed(
  () => appStore.role === ROLE.ENTERPRISE || appStore.role === ROLE.REVIEWER,
)

/* ---------- 碳报告搜索 ---------- */
const reportForm = reactive<{ keyword: string; enterpriseId: number | ''; status: '' | number }>({
  keyword: '',
  enterpriseId: '',
  status: '',
})

/**
 * 企业选择器只给管理员。
 *
 * <p>两个理由，缺一不可：</p>
 * <ol>
 *   <li>{@code GET /enterprise/search} 的授权是 {@code ENTERPRISE/ADMIN}，
 *       而搜索中心对 REVIEWER/THIRD_PARTY 也开放——对他们发起远程搜索会直接 403。</li>
 *   <li>企业角色的 {@code enterpriseId} 会被服务端强制改写为本企业
 *       （{@code SearchService.searchCarbonReports}），选择器对它是假选项。</li>
 * </ol>
 */
const canPickEnterprise = computed(() => appStore.role === ROLE.ADMIN)

const reportEnterpriseOptions = ref<Array<{ enterpriseId: number; label: string }>>([])
const reportEnterpriseOptionsLoading = ref(false)
/** 请求序号：连续输入时只认最后一次响应 */
let reportEnterpriseSearchSeq = 0

/**
 * 管理员按「企业名称 / 信用代码」远程检索企业。
 *
 * <p>这是本缺陷的根：检索条件只接受企业 ID 精确等值，而报告列表过去不显示 ID，
 * 管理员在界面上无从得知该填什么。选项文案同时给出名称与 ID，选完即写入 ID。</p>
 */
async function reportEnterpriseSearch(keyword: string): Promise<void> {
  if (!canPickEnterprise.value) return
  const kw = (keyword || '').trim()
  if (!kw) {
    reportEnterpriseOptions.value = []
    return
  }
  const seq = ++reportEnterpriseSearchSeq
  reportEnterpriseOptionsLoading.value = true
  try {
    const result = await searchEnterprises(kw, 1, 20)
    if (seq !== reportEnterpriseSearchSeq) return
    reportEnterpriseOptions.value = (result?.items ?? []).map((item) => ({
      enterpriseId: item.enterpriseId,
      label: t('certificateManage.enterpriseOptionLabel', {
        name: item.enterpriseName,
        id: item.enterpriseId,
      }),
    }))
  } catch {
    if (seq === reportEnterpriseSearchSeq) reportEnterpriseOptions.value = []
  } finally {
    if (seq === reportEnterpriseSearchSeq) reportEnterpriseOptionsLoading.value = false
  }
}

/** 非管理员沿用直接填 ID 的输入框；与选择器共用同一字段，只是字符串进出。 */
const reportEnterpriseIdText = computed({
  get: () => (reportForm.enterpriseId === '' ? '' : String(reportForm.enterpriseId)),
  set: (value: string) => {
    const trimmed = (value ?? '').trim()
    const parsed = Number(trimmed)
    reportForm.enterpriseId = trimmed !== '' && Number.isFinite(parsed) ? parsed : ''
  },
})

const reports = ref<CarbonReportSummary[]>([])
const reportsLoading = ref(false)
const reportsLoadFailed = ref(false)
const reportPage = ref(1)
const reportPageSize = ref(10)
const reportTotal = ref(0)

const hasReportFilter = computed(
  () =>
    reportForm.keyword.trim() !== '' ||
    reportForm.enterpriseId !== '' ||
    reportForm.status !== '',
)

const reportEmptyText = computed(() => {
  if (reportsLoading.value) return t('common.loading')
  if (reportsLoadFailed.value) return t('common.loadFailedHint')
  return hasReportFilter.value ? t('searchCenter.emptyFilteredHint') : t('common.noData')
})

const loadReports = async () => {
  try {
    reportsLoading.value = true
    reportsLoadFailed.value = false
    const parsedEnterpriseId = Number(reportForm.enterpriseId)
    const result = await searchReports({
      pageNum: reportPage.value,
      pageSize: reportPageSize.value,
      keyword: reportForm.keyword.trim() || undefined,
      enterpriseId:
        reportForm.enterpriseId === '' || !Number.isFinite(parsedEnterpriseId)
          ? undefined
          : parsedEnterpriseId,
      status: reportForm.status === '' ? undefined : reportForm.status,
    })
    reports.value = result?.items || []
    reportTotal.value = result?.total || 0
  } catch {
    reportsLoadFailed.value = true
    reports.value = []
    reportTotal.value = 0
    ElMessage.error(t('searchCenter.loadReportsFailed'))
  } finally {
    reportsLoading.value = false
  }
}

const onReportSearch = () => {
  reportPage.value = 1
  syncRouteQuery()
  loadReports()
}

const onReportReset = () => {
  reportForm.keyword = ''
  reportForm.enterpriseId = ''
  reportForm.status = ''
  reportEnterpriseOptions.value = []
  reportPage.value = 1
  syncRouteQuery()
  loadReports()
}

const onReportSizeChange = (size: number) => {
  reportPageSize.value = size
  reportPage.value = 1
  loadReports()
}

const onReportCurrentChange = (page: number) => {
  reportPage.value = page
  loadReports()
}

/* ---------- 交易搜索 ---------- */
const tradeForm = reactive<{ keyword: string; tradeType: '' | number; status: '' | number }>({
  keyword: '',
  tradeType: '',
  status: '',
})

const tradeKeywordPlaceholder = computed(() =>
  canPenetrateChain.value
    ? t('searchCenter.tradeKeywordPlaceholder')
    : t('searchCenter.tradeKeywordTradeNoPlaceholder'),
)

const trades = ref<TradeSummary[]>([])
const tradesLoading = ref(false)
const tradesLoadFailed = ref(false)
const tradePage = ref(1)
const tradePageSize = ref(10)
const tradeTotal = ref(0)

const hasTradeFilter = computed(
  () =>
    tradeForm.keyword.trim() !== '' ||
    tradeForm.tradeType !== '' ||
    tradeForm.status !== '',
)

const tradeEmptyText = computed(() => {
  if (tradesLoading.value) return t('common.loading')
  if (tradesLoadFailed.value) return t('common.loadFailedHint')
  return hasTradeFilter.value ? t('searchCenter.emptyFilteredHint') : t('common.noData')
})

const loadTrades = async () => {
  try {
    tradesLoading.value = true
    tradesLoadFailed.value = false
    const kw = tradeForm.keyword.trim()
    const params: SearchTradesQuery = {
      pageNum: tradePage.value,
      pageSize: tradePageSize.value,
      tradeType: tradeForm.tradeType === '' ? undefined : tradeForm.tradeType,
      status: tradeForm.status === '' ? undefined : tradeForm.status,
    }
    if (kw) {
      params.keyword = kw
    }
    const result = await searchTrades(params)
    trades.value = result?.items || []
    tradeTotal.value = result?.total || 0
  } catch {
    tradesLoadFailed.value = true
    trades.value = []
    tradeTotal.value = 0
    ElMessage.error(t('searchCenter.loadTradesFailed'))
  } finally {
    tradesLoading.value = false
  }
}

const onTradeSearch = () => {
  tradePage.value = 1
  syncRouteQuery()
  loadTrades()
}

const onTradeReset = () => {
  tradeForm.keyword = ''
  tradeForm.tradeType = ''
  tradeForm.status = ''
  tradePage.value = 1
  syncRouteQuery()
  loadTrades()
}

const onTradeSizeChange = (size: number) => {
  tradePageSize.value = size
  tradePage.value = 1
  loadTrades()
}

const onTradeCurrentChange = (page: number) => {
  tradePage.value = page
  loadTrades()
}

/** 交易类型文案走前端 i18n（后端不返回 tradeTypeText，避免 en 界面混入中文） */
const tradeTypeLabel = (tradeType: number | null | undefined) => {
  if (tradeType === 1) return t('searchCenter.tradeTypeAuction')
  if (tradeType === 2) return t('searchCenter.tradeTypeP2P')
  if (tradeType === 3) return t('searchCenter.tradeTypeAllocation')
  return '-'
}

type ChainStatusKind = 'historicalMock' | 'onChain' | 'unchained'

const resolveChainStatusKind = (row: {
  blockchainTxHash?: string | null
  chainMark?: string | null
}): ChainStatusKind => {
  if (row.chainMark === 'HISTORICAL_MOCK') return 'historicalMock'
  if (row.blockchainTxHash) return 'onChain'
  return 'unchained'
}

const chainStatusTagType = (row: {
  blockchainTxHash?: string | null
  chainMark?: string | null
}): 'success' | 'info' => {
  return resolveChainStatusKind(row) === 'onChain' ? 'success' : 'info'
}

const chainStatusText = (row: {
  blockchainTxHash?: string | null
  chainMark?: string | null
}): string => {
  const kind = resolveChainStatusKind(row)
  if (kind === 'historicalMock') return t('searchCenter.chainStatusHistoricalMock')
  if (kind === 'onChain') return t('searchCenter.chainStatusOnChain')
  return t('searchCenter.chainStatusUnchained')
}

const copyTxHash = async (hash?: string | null) => {
  if (!canPenetrateChain.value || !hash) return
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(hash)
    }
    ElMessage.success(t('searchCenter.copySuccess'))
  } catch {
    // 浏览器剪贴板不可用时静默忽略
  }
}

const goToChainTx = (txHash?: string | null) => {
  if (!canPenetrateChain.value || !txHash) return
  void router.push({
    path: '/enterprise/blockchain/browser',
    query: { tab: 'transactions', txHash },
  })
}

const goBrowseChainTrades = () => {
  if (!canPenetrateChain.value) return
  void router.push({
    path: '/enterprise/blockchain/browser',
    query: { tab: 'blocks' },
  })
}

const goToReconcile = (entityType: 'REPORT' | 'TRADE', keyword?: string | null) => {
  if (!isAdmin.value) return
  const trimmed = (keyword || '').trim()
  void router.push({
    path: '/admin/blockchain',
    query: {
      tab: 'reconciliation',
      entityType,
      ...(trimmed ? { keyword: trimmed } : {}),
    },
  })
}

/* ---------- route.query 双向同步（tab / keyword / enterpriseId / status） ---------- */
const readQueryParam = (value: unknown): string => {
  if (Array.isArray(value)) {
    const first = value.find((item) => typeof item === 'string' && item.trim() !== '')
    return typeof first === 'string' ? first.trim() : ''
  }
  return typeof value === 'string' ? value.trim() : ''
}

const parseOptionalInt = (raw: string): number | '' => {
  if (!raw) return ''
  const parsed = Number(raw)
  return Number.isFinite(parsed) ? parsed : ''
}

const applyRouteQuery = (query: Record<string, unknown> | undefined): 'reports' | 'trades' => {
  const rawTab = readQueryParam(query?.tab)
  const nextTab: 'reports' | 'trades' = rawTab === 'trades' ? 'trades' : 'reports'
  const nextKeyword = readQueryParam(query?.keyword)
  const nextEnterpriseId = parseOptionalInt(readQueryParam(query?.enterpriseId))
  const nextStatus = parseOptionalInt(readQueryParam(query?.status))

  activeTab.value = nextTab
  if (nextTab === 'trades') {
    tradeForm.keyword = nextKeyword
    tradeForm.status = nextStatus
    tradePage.value = 1
  } else {
    reportForm.keyword = nextKeyword
    reportForm.enterpriseId = nextEnterpriseId
    reportForm.status = nextStatus
    reportPage.value = 1
  }
  return nextTab
}

const buildQueryFromState = (): Record<string, string> => {
  const query: Record<string, string> = { tab: activeTab.value }
  if (activeTab.value === 'trades') {
    const kw = tradeForm.keyword.trim()
    if (kw) query.keyword = kw
    if (tradeForm.status !== '') query.status = String(tradeForm.status)
    return query
  }
  const kw = reportForm.keyword.trim()
  if (kw) query.keyword = kw
  if (reportForm.enterpriseId !== '' && Number.isFinite(Number(reportForm.enterpriseId))) {
    query.enterpriseId = String(reportForm.enterpriseId)
  }
  if (reportForm.status !== '') query.status = String(reportForm.status)
  return query
}

const serializeSyncQuery = (query: Record<string, unknown> | undefined): string => {
  const tab = readQueryParam(query?.tab) === 'trades' ? 'trades' : 'reports'
  const keyword = readQueryParam(query?.keyword)
  const enterpriseId = readQueryParam(query?.enterpriseId)
  const status = readQueryParam(query?.status)
  return JSON.stringify({ tab, keyword, enterpriseId, status })
}

let syncingFromRoute = false
let lastSyncedQueryKey = serializeSyncQuery(route?.query as Record<string, unknown> | undefined)
applyRouteQuery(route?.query as Record<string, unknown> | undefined)

function syncRouteQuery() {
  if (syncingFromRoute) return
  const query = buildQueryFromState()
  const nextKey = serializeSyncQuery(query)
  if (nextKey === lastSyncedQueryKey) return
  lastSyncedQueryKey = nextKey
  try {
    const res = router?.replace?.({ path: route?.path || '/search', query })
    if (res && typeof (res as Promise<unknown>).catch === 'function') {
      ;(res as Promise<unknown>).catch(() => {})
    }
  } catch {
    // 忽略同路径冗余导航异常
  }
}

watch(
  () => route?.query,
  async (newQuery) => {
    const incomingKey = serializeSyncQuery(newQuery as Record<string, unknown> | undefined)
    if (incomingKey === lastSyncedQueryKey) return
    syncingFromRoute = true
    lastSyncedQueryKey = incomingKey
    const targetTab = applyRouteQuery(newQuery as Record<string, unknown> | undefined)
    await nextTick()
    syncingFromRoute = false
    if (targetTab === 'trades') {
      await loadTrades()
    } else {
      await loadReports()
    }
  },
  { deep: true },
)

watch(activeTab, () => {
  syncRouteQuery()
})

/** 第三方监管与管理员的检索口径说明（穿透实名） */
const regulatorHint = computed(() => t('searchCenter.hintRegulator'))

onMounted(() => {
  loadReports()
  loadTrades()
})
</script>

<template>
  <section class="search-page pen-enter">
    <PageHeader
      :title="t('searchCenter.title')"
      :description="t('pageHints.searchCenter')"
      :crumbs="[t('searchCenter.breadcrumbCenter'), t('searchCenter.breadcrumbSearch')]"
    >
      <template #note>
        <!-- 匿名化/穿透说明：放入 PageHeader #note 插槽，绝不嵌套 role="note" -->
        <div class="mask-note">
          <template v-if="namesAreMasked">
            <span class="mask-note__tag">{{ t('searchCenter.maskTag') }}</span>
            <span class="mask-note__text">{{ t('searchCenter.maskHint') }}</span>
          </template>
          <template v-else>
            <span class="mask-note__tag">{{ t('searchCenter.realNameTag') }}</span>
            <span class="mask-note__text">{{ regulatorHint }}</span>
          </template>
        </div>
      </template>
    </PageHeader>

    <el-tabs v-model="activeTab" class="search-tabs">
      <!-- 碳报告搜索 -->
      <el-tab-pane :label="t('searchCenter.tabReports')" name="reports">
        <FilterBar :aria-label="t('searchCenter.reportFilterLabel')">
          <label class="pen-field">
            <span class="pen-field__label">{{ t('common.keyword') }}</span>
            <el-input
              v-model="reportForm.keyword"
              data-testid="report-keyword-input"
              :placeholder="t('common.enterKeyword')"
              clearable
              @keyup.enter="onReportSearch"
            />
          </label>
          <label v-if="canPickEnterprise" class="pen-field">
            <span class="pen-field__label">{{ t('searchCenter.enterpriseIdLabel') }}</span>
            <el-select
              v-model="reportForm.enterpriseId"
              data-testid="report-enterprise-select"
              filterable
              remote
              reserve-keyword
              :remote-method="reportEnterpriseSearch"
              :loading="reportEnterpriseOptionsLoading"
              :placeholder="t('certificateManage.enterpriseSelectPlaceholder')"
              clearable
              style="width: 260px"
            >
              <el-option
                v-for="option in reportEnterpriseOptions"
                :key="option.enterpriseId"
                :label="option.label"
                :value="option.enterpriseId"
              />
            </el-select>
          </label>
          <label v-else class="pen-field">
            <span class="pen-field__label">{{ t('searchCenter.enterpriseIdLabel') }}</span>
            <el-input
              v-model="reportEnterpriseIdText"
              data-testid="report-enterprise-id-input"
              :placeholder="t('searchCenter.enterpriseIdPlaceholder')"
              clearable
              @keyup.enter="onReportSearch"
            />
          </label>
          <label class="pen-field">
            <span class="pen-field__label">{{ t('searchCenter.reportStatusLabel') }}</span>
            <el-select v-model="reportForm.status" clearable style="width: 160px">
              <el-option :label="t('searchCenter.reportStatusDraft')" :value="0" />
              <el-option :label="t('searchCenter.reportStatusSubmitted')" :value="1" />
              <el-option :label="t('searchCenter.reportStatusUnderReview')" :value="2" />
              <el-option :label="t('searchCenter.reportStatusApproved')" :value="3" />
              <el-option :label="t('searchCenter.reportStatusRejected')" :value="4" />
              <el-option :label="t('searchCenter.reportStatusOnChain')" :value="5" />
            </el-select>
          </label>
          <el-button type="primary" @click="onReportSearch">{{ t('common.search') }}</el-button>
          <el-button @click="onReportReset">{{ t('common.reset') }}</el-button>
        </FilterBar>

        <DataPanel
          :title="t('searchCenter.reportTableTitle')"
          :meta="t('searchCenter.reportPanelMeta', { total: reportTotal })"
          :icon="Document"
          :error="reportsLoadFailed"
          @retry="loadReports"
        >
          <el-table :data="reports" v-loading="reportsLoading" :empty-text="reportEmptyText">
            <el-table-column prop="reportNo" :label="t('searchCenter.colReportNo')" min-width="160" show-overflow-tooltip />
            <el-table-column prop="title" :label="t('searchCenter.colReportTitle')" min-width="200" show-overflow-tooltip />
            <!-- 名称与 ID 并排：名称用来认出企业，ID 用来把值填进上面的检索条件。
                 文案复用 certificateManage 的企业列名/选择器词条，不新增词条。 -->
            <el-table-column prop="enterpriseName" :label="t('certificateManage.colEnterpriseName')" min-width="180" show-overflow-tooltip>
              <template #default="{ row }">{{ row.enterpriseName || '-' }}</template>
            </el-table-column>
            <el-table-column prop="enterpriseId" :label="t('searchCenter.colEnterpriseId')" min-width="110" />
            <el-table-column
              v-if="canPenetrateChain"
              prop="creditCode"
              :label="t('searchCenter.colCreditCode')"
              min-width="180"
              show-overflow-tooltip
            >
              <template #default="{ row }">
                <code v-if="row.creditCode" class="mono-text">{{ row.creditCode }}</code>
                <span v-else class="muted-dash">—</span>
              </template>
            </el-table-column>
            <el-table-column prop="accountingPeriod" :label="t('searchCenter.colAccountingPeriod')" min-width="120" />
            <el-table-column prop="totalEmission" :label="t('searchCenter.colTotalEmission')" min-width="140">
              <template #default="{ row }">{{ formatNumber(row.totalEmission) }}</template>
            </el-table-column>
            <el-table-column prop="status" :label="t('searchCenter.colReportStatus')" min-width="110">
              <template #default="{ row }">
                <StatusTag :status="row.status" domain="report" />
              </template>
            </el-table-column>
            <el-table-column
              v-if="canPenetrateChain"
              prop="chainStatus"
              :label="t('searchCenter.colChainStatus')"
              min-width="115"
            >
              <template #default="{ row }">
                <el-tag :type="chainStatusTagType(row)" size="small">
                  {{ chainStatusText(row) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column
              v-if="canPenetrateChain"
              prop="blockchainTxHash"
              :label="t('searchCenter.colTxHash')"
              min-width="190"
              show-overflow-tooltip
            >
              <template #default="{ row }">
                <div v-if="row.blockchainTxHash" class="tx-hash-cell">
                  <code class="mono-text tx-hash-text">{{ row.blockchainTxHash }}</code>
                  <el-button
                    link
                    size="small"
                    :icon="CopyDocument"
                    :aria-label="t('searchCenter.colTxHash')"
                    @click="copyTxHash(row.blockchainTxHash)"
                  />
                </div>
                <span v-else class="muted-dash">—</span>
              </template>
            </el-table-column>
            <el-table-column prop="createdAt" :label="t('searchCenter.colCreatedAt')" min-width="170">
              <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
            </el-table-column>
            <el-table-column
              v-if="canPenetrateChain"
              :label="t('common.operation')"
              min-width="170"
              fixed="right"
            >
              <template #default="{ row }">
                <div class="action-links">
                  <el-button
                    v-if="row.blockchainTxHash"
                    link
                    type="primary"
                    size="small"
                    data-testid="report-view-chain-btn"
                    @click="goToChainTx(row.blockchainTxHash)"
                  >
                    {{ t('searchCenter.btnViewOnChain') }}
                  </el-button>
                  <el-button
                    v-if="isAdmin && (row.blockchainTxHash || row.status === 5)"
                    link
                    type="primary"
                    size="small"
                    data-testid="report-go-reconcile-btn"
                    @click="goToReconcile('REPORT', row.reportNo)"
                  >
                    {{ t('searchCenter.btnGoReconcile') }}
                  </el-button>
                  <span v-if="!row.blockchainTxHash && !(isAdmin && row.status === 5)" class="muted-dash">—</span>
                </div>
              </template>
            </el-table-column>
          </el-table>

          <template #footer>
            <el-pagination
              v-model:current-page="reportPage"
              v-model:page-size="reportPageSize"
              background
              :page-sizes="[10, 20, 50]"
              layout="total, sizes, prev, pager, next, jumper"
              :total="reportTotal"
              @size-change="onReportSizeChange"
              @current-change="onReportCurrentChange"
            />
          </template>
        </DataPanel>
      </el-tab-pane>

      <!-- 交易搜索 -->
      <el-tab-pane :label="t('searchCenter.tabTrades')" name="trades">
        <FilterBar :aria-label="t('searchCenter.tradeFilterLabel')">
          <label class="pen-field">
            <span class="pen-field__label">{{ t('common.keyword') }}</span>
            <el-input
              v-model="tradeForm.keyword"
              data-testid="trade-keyword-input"
              :placeholder="tradeKeywordPlaceholder"
              clearable
              style="width: 260px"
              @keyup.enter="onTradeSearch"
            />
          </label>
          <label class="pen-field">
            <span class="pen-field__label">{{ t('searchCenter.tradeTypeLabel') }}</span>
            <el-select v-model="tradeForm.tradeType" clearable style="width: 160px">
              <el-option :label="t('searchCenter.tradeTypeAuction')" :value="1" />
              <el-option :label="t('searchCenter.tradeTypeP2P')" :value="2" />
              <el-option :label="t('searchCenter.tradeTypeAllocation')" :value="3" />
            </el-select>
          </label>
          <label class="pen-field">
            <span class="pen-field__label">{{ t('searchCenter.tradeStatusLabel') }}</span>
            <el-select v-model="tradeForm.status" clearable style="width: 160px">
              <el-option :label="t('statusMeta.tradePending')" :value="0" />
              <el-option :label="t('statusMeta.tradeProcessing')" :value="1" />
              <el-option :label="t('statusMeta.tradeCompleted')" :value="2" />
              <el-option :label="t('statusMeta.tradeCancelled')" :value="3" />
              <el-option :label="t('statusMeta.tradeFailed')" :value="4" />
            </el-select>
          </label>
          <el-button type="primary" @click="onTradeSearch">{{ t('common.search') }}</el-button>
          <el-button @click="onTradeReset">{{ t('common.reset') }}</el-button>
        </FilterBar>

        <div v-if="canPenetrateChain" class="caliber-note" data-testid="trade-caliber-note">
          <span class="caliber-note__text">{{ t('searchCenter.caliberTradeNote') }}</span>
          <el-button
            link
            type="primary"
            size="small"
            data-testid="trade-browse-chain-btn"
            @click="goBrowseChainTrades"
          >
            {{ t('searchCenter.btnBrowseChainTrades') }}
          </el-button>
        </div>

        <DataPanel
          :title="t('searchCenter.tradeTableTitle')"
          :meta="t('searchCenter.tradePanelMeta', { total: tradeTotal })"
          :icon="Tickets"
          :error="tradesLoadFailed"
          @retry="loadTrades"
        >
          <el-table :data="trades" v-loading="tradesLoading" :empty-text="tradeEmptyText">
            <el-table-column prop="tradeNo" :label="t('searchCenter.colTradeNo')" min-width="170" show-overflow-tooltip />
            <el-table-column prop="sellerName" :label="t('searchCenter.colSeller')" min-width="150" show-overflow-tooltip />
            <el-table-column prop="buyerName" :label="t('searchCenter.colBuyer')" min-width="150" show-overflow-tooltip />
            <el-table-column
              v-if="canPenetrateChain"
              prop="sellerCreditCode"
              :label="t('searchCenter.colCreditCode')"
              min-width="210"
            >
              <template #default="{ row }">
                <div class="credit-pair">
                  <div class="credit-pair__row">
                    <span class="credit-pair__label">{{ t('searchCenter.colSeller') }}:</span>
                    <code class="mono-text">{{ row.sellerCreditCode || '—' }}</code>
                  </div>
                  <div class="credit-pair__row">
                    <span class="credit-pair__label">{{ t('searchCenter.colBuyer') }}:</span>
                    <code class="mono-text">{{ row.buyerCreditCode || '—' }}</code>
                  </div>
                </div>
              </template>
            </el-table-column>
            <el-table-column prop="tradeType" :label="t('searchCenter.tradeTypeLabel')" min-width="110">
              <template #default="{ row }">{{ tradeTypeLabel(row.tradeType) }}</template>
            </el-table-column>
            <el-table-column prop="quantity" :label="t('searchCenter.colQuantity')" min-width="120">
              <template #default="{ row }">{{ formatNumber(row.quantity) }}</template>
            </el-table-column>
            <el-table-column prop="unitPrice" :label="t('searchCenter.colUnitPrice')" min-width="110">
              <template #default="{ row }">{{ formatNumber(row.unitPrice) }}</template>
            </el-table-column>
            <el-table-column prop="totalAmount" :label="t('searchCenter.colTotalAmount')" min-width="130">
              <template #default="{ row }">{{ formatNumber(row.totalAmount) }}</template>
            </el-table-column>
            <el-table-column prop="status" :label="t('searchCenter.tradeStatusLabel')" min-width="105">
              <template #default="{ row }">
                <StatusTag :status="row.status" domain="trade" />
              </template>
            </el-table-column>
            <el-table-column
              v-if="canPenetrateChain"
              prop="chainStatus"
              :label="t('searchCenter.colChainStatus')"
              min-width="115"
            >
              <template #default="{ row }">
                <el-tag :type="chainStatusTagType(row)" size="small">
                  {{ chainStatusText(row) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column
              v-if="canPenetrateChain"
              prop="blockchainTxHash"
              :label="t('searchCenter.colTxHash')"
              min-width="190"
              show-overflow-tooltip
            >
              <template #default="{ row }">
                <div v-if="row.blockchainTxHash" class="tx-hash-cell">
                  <code class="mono-text tx-hash-text">{{ row.blockchainTxHash }}</code>
                  <el-button
                    link
                    size="small"
                    :icon="CopyDocument"
                    :aria-label="t('searchCenter.colTxHash')"
                    @click="copyTxHash(row.blockchainTxHash)"
                  />
                </div>
                <span v-else class="muted-dash">—</span>
              </template>
            </el-table-column>
            <el-table-column prop="createdAt" :label="t('searchCenter.colCreatedAt')" min-width="170">
              <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
            </el-table-column>
            <el-table-column
              v-if="canPenetrateChain"
              :label="t('common.operation')"
              min-width="170"
              fixed="right"
            >
              <template #default="{ row }">
                <div class="action-links">
                  <el-button
                    v-if="row.blockchainTxHash"
                    link
                    type="primary"
                    size="small"
                    data-testid="trade-view-chain-btn"
                    @click="goToChainTx(row.blockchainTxHash)"
                  >
                    {{ t('searchCenter.btnViewOnChain') }}
                  </el-button>
                  <el-button
                    v-if="isAdmin && row.blockchainTxHash"
                    link
                    type="primary"
                    size="small"
                    data-testid="trade-go-reconcile-btn"
                    @click="goToReconcile('TRADE', row.tradeNo)"
                  >
                    {{ t('searchCenter.btnGoReconcile') }}
                  </el-button>
                  <span v-if="!row.blockchainTxHash" class="muted-dash">—</span>
                </div>
              </template>
            </el-table-column>
          </el-table>

          <template #footer>
            <el-pagination
              v-model:current-page="tradePage"
              v-model:page-size="tradePageSize"
              background
              :page-sizes="[10, 20, 50]"
              layout="total, sizes, prev, pager, next, jumper"
              :total="tradeTotal"
              @size-change="onTradeSizeChange"
              @current-change="onTradeCurrentChange"
            />
          </template>
        </DataPanel>
      </el-tab-pane>
    </el-tabs>
  </section>
</template>

<style scoped>
.search-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.mask-note {
  flex: 1 1 100%;
  display: flex;
  align-items: flex-start;
  gap: var(--space-2);
  padding: 8px 12px;
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  background: var(--pen-surface);
  color: var(--pen-muted);
  font-size: var(--fs-sub);
  line-height: 1.5;
}

.mask-note__tag {
  flex-shrink: 0;
  padding: 0 var(--space-1-5);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-pill);
  color: var(--pen-ink);
  font-size: var(--fs-caption);
  font-weight: 500;
}

.mask-note__text {
  flex: 1 1 auto;
  min-width: 0;
}

.search-tabs :deep(.el-tabs__header) {
  margin-bottom: var(--space-4);
}

.caliber-note {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
  padding: 8px 12px;
  border: 1px solid var(--pen-note-bd);
  border-radius: var(--radius-card);
  background: var(--pen-note-bg);
  color: var(--pen-muted);
  font-size: var(--fs-sub);
}

.caliber-note__text {
  flex: 1 1 auto;
  min-width: 0;
}

.mono-text {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--pen-ink);
}

.tx-hash-cell {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1);
  max-width: 100%;
}

.tx-hash-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.credit-pair {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.credit-pair__row {
  display: flex;
  align-items: center;
  gap: var(--space-1);
  font-size: var(--fs-caption);
}

.credit-pair__label {
  color: var(--pen-faint);
  flex-shrink: 0;
}

.action-links {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}

.muted-dash {
  color: var(--pen-faint);
}
</style>
