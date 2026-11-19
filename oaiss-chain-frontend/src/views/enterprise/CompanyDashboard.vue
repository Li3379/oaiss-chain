<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 工作台（Workbench）
 * 【路由地址】：/enterprise/company/dashboard（登录后企业默认落地页，D-16-01）
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 第一屏「今天该做什么」：本期排放 / 待办事项 / 碳资产 三个数字，
 *      每个数字配一个动作按钮（去填报 / 去处理 / 去交易）
 *   2. 次要区（三数字卡下方）：资产核心指标、准入证书状态、6 张图表与筛选条
 *   3. 资产编号与多条件维度检索过滤（只影响次要区图表）
 * 【对应后端 Controller & API】：
 *   - CarbonController:
 *     * GET /api/v1/carbon/my-reports        -> getMyReports() 获取历史排放与「本期排放」
 *     * GET /api/v1/carbon/my-todo-count     -> getMyTodoCount() 获取待办计数（草稿+驳回）
 *   - TradeController:
 *     * GET /api/v1/trade/my-trades          -> getMyTrades() 获取交易订单聚合
 *   - CreditScoreController:
 *     * GET /api/v1/credit/my-score          -> getMyScore() 获取信誉分与评级
 *   - CarbonCoinController:
 *     * GET /api/v1/carbon-coin/account      -> getMyAccount() 获取碳币钱包余额
 *   - EnterpriseController:
 *     * GET /api/v1/enterprise/quota         -> getQuotaInfo() 获取配额使用率
 *     * GET /api/v1/enterprise/admission/my  -> getMyEnterpriseAdmission() 获取准入凭据
 * ==============================================================================
 */
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Coin, DataAnalysis, Tickets, TrendCharts } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import echarts from '../../utils/echarts'
import { getMyReports, getMyTodoCount } from '../../api/carbon'
import { getMyTrades } from '../../api/trade'
import { getMyScore } from '../../api/credit'
import { getMyAccount } from '../../api/carbonCoin'
import { getMyEnterpriseAdmission, getQuotaInfo } from '../../api/enterprise'
import type {
  CarbonReportResponse,
  EnterpriseAdmissionResponse,
  EnterpriseQuotaResponse,
  MyTodoCountResponse,
  TradeResponse,
} from '../../types'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import FilterBar from '../../components/pen/FilterBar.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import PageHint from '../../components/PageHint.vue'
import { formatNumber } from '../../utils/format'

const { t, locale } = useI18n()
const router = useRouter()

/** 数值缺省占位：与「0」严格区分——0 是合法排放量/合法待办数，`—` 是「没有数据」 */
const NO_DATA = '—'

type DashboardAsset = {
  assetNo: string
  other: string
  keyword: string
}

const loading = ref(false)
const queryForm = reactive({
  assetNo: '',
  otherCondition: '',
  keyword: '',
})

const appliedFilters = ref({
  assetNo: '',
  otherCondition: '',
  keyword: '',
})

const timeDimension = ref('month')

const assetPool = ref<DashboardAsset[]>([])
/**
 * 资产与信誉三数字：`null` = 未取到（加载失败），模板渲染 `—`。
 * 与 `todoCount` 同一条诚信约束——「查不到」不能显示成 0，
 * 否则企业会把接口故障读成「余额为零 / 配额已用尽 / 信誉清零」。
 */
const creditScore = ref<number | null>(null)
const creditLevel = ref('')
const quotaTotal = ref<number | null>(null)
const carbonCoinTotal = ref<number | null>(null)
const tradeData = ref<TradeResponse[]>([])
const carbonReports = ref<CarbonReportResponse[]>([])
const admissionStatus = ref<EnterpriseAdmissionResponse | null>(null)
/**
 * 准入证书是否「取数失败」。`admissionStatus === null` 有两种含义：
 * 真的没签发（空列表，正常业务结论）和 接口挂了（不知道）。
 * 只有前者才能渲染「未签发」。
 */
const admissionLoadFailed = ref(false)
/**
 * 待办计数。`null` = 未取到（加载中或失败），模板渲染 `—`。
 * **不要初始化成 0**：0 会被读成「今天没有待办」，而真相可能是接口挂了。
 */
const todoCount = ref<MyTodoCountResponse | null>(null)

const chartTradeBarRef = ref<HTMLElement | null>(null)
const chartTrendLineRef = ref<HTMLElement | null>(null)
const chartSuggestBarRef = ref<HTMLElement | null>(null)
const chartEmissionPieRef = ref<HTMLElement | null>(null)
const chartTradePieRef = ref<HTMLElement | null>(null)
const chartCreditLineRef = ref<HTMLElement | null>(null)

const chartInstances: Array<ReturnType<typeof echarts.init> | undefined> = []

const filteredAssets = computed(() => {
  const f = appliedFilters.value
  const assetNo = f.assetNo.trim().toLowerCase()
  const otherCondition = f.otherCondition.trim().toLowerCase()
  const keyword = f.keyword.trim().toLowerCase()

  return assetPool.value.filter((item) => {
    const matchAssetNo = !assetNo || item.assetNo.toLowerCase().includes(assetNo)
    const matchOther = !otherCondition || item.other.toLowerCase().includes(otherCondition)
    const matchKeyword = !keyword || item.keyword.toLowerCase().includes(keyword)
    return matchAssetNo && matchOther && matchKeyword
  })
})

const matchedAssetNumbers = computed(() => new Set(filteredAssets.value.map((item) => item.assetNo)))

// ELI5：筛选零匹配时必须给用户明确反馈，否则 6 张空白图表会被当成页面故障
const hasActiveFilter = computed(() => {
  const f = appliedFilters.value
  return Boolean(f.assetNo.trim() || f.otherCondition.trim() || f.keyword.trim())
})

const filterEmpty = computed(() => hasActiveFilter.value && filteredAssets.value.length === 0)

const filteredReports = computed(() =>
  carbonReports.value.filter((report) => {
    return Boolean(report.reportNo) && matchedAssetNumbers.value.has(report.reportNo)
  }),
)

const filteredTrades = computed(() => {
  const reportIds = new Set(filteredReports.value.map((report) => report.id))
  return tradeData.value.filter((trade) => reportIds.has(trade.reportId))
})

const toTimeBucket = (input: string | undefined, dimension: string) => {
  if (!input) return ''
  const date = new Date(input)
  if (Number.isNaN(date.getTime())) return ''

  const year = date.getFullYear()
  const month = String(date.getMonth() + 1).padStart(2, '0')
  const day = String(date.getDate()).padStart(2, '0')

  if (dimension === 'day') return `${year}-${month}-${day}`
  if (dimension === 'year') return `${year}`
  return `${year}-${month}`
}

const aggregateSeries = <T,>(
  rows: T[],
  getDate: (row: T) => string | undefined,
  getValue: (row: T) => number,
  dimension: string,
) => {
  const map = new Map<string, number>()

  rows.forEach((row) => {
    const bucket = toTimeBucket(getDate(row), dimension)
    if (!bucket) return
    map.set(bucket, (map.get(bucket) || 0) + Number(getValue(row) || 0))
  })

  const labels = Array.from(map.keys()).sort()
  const values = labels.map((label) => map.get(label) || 0)

  return { labels, values }
}

const currentData = computed(() => {
  const round = (n: number) => Math.round(n)
  const dimension = timeDimension.value
  const trades = filteredTrades.value
  const reports = filteredReports.value

  const tradeSeries = aggregateSeries(
    trades,
    (trade) => trade.createdAt,
    (trade) => Number(trade.quantity || trade.totalAmount || 0),
    dimension,
  )

  const reportTrendSeries = aggregateSeries(
    reports,
    (report) => report.createdAt || report.accountingPeriod,
    (report) => Number(report.totalEmission || 0),
    dimension,
  )

  const reportSuggestSeries = aggregateSeries(
    reports,
    (report) => report.createdAt || report.accountingPeriod,
    (report) => Number(report.scope1Emission || 0) + Number(report.scope2Emission || 0),
    dimension,
  )

  const creditTrendSource = tradeSeries.values.length ? tradeSeries.values : reportTrendSeries.values
  // 图表只是趋势示意：取不到当前信誉分时按 0 起算，但卡片本身仍显示 `—`
  const creditBase = creditScore.value ?? 0
  const creditTrend = creditTrendSource.map((_, index) => {
    const delta = (creditTrendSource.length - 1 - index) * 2
    return Math.max(0, creditBase - delta)
  })

  return {
    tradeLabels: tradeSeries.labels,
    tradeCount: tradeSeries.values.map((value) => round(value)),
    reportLabels: reportTrendSeries.labels,
    aiTrend: reportTrendSeries.values.map((value) => round(value)),
    aiSuggest: reportSuggestSeries.values.map((value) => round(value)),
    creditLabels: tradeSeries.labels.length ? tradeSeries.labels : reportTrendSeries.labels,
    creditTrend: creditTrend.map((value) => round(value)),
    summary: {
      carbonCoinTotal: carbonCoinTotal.value,
      carbonQuotaTotal: quotaTotal.value,
      creditScore: creditScore.value,
    },
    emissionPie: [
      { name: t('companyDashboard.pieGasEmission'), value: reports.reduce((sum, report) => sum + Number(report.scope1Emission || 0), 0) },
      { name: t('companyDashboard.pieWaterEmission'), value: reports.reduce((sum, report) => sum + Number(report.scope2Emission || 0), 0) },
      { name: t('companyDashboard.pieSolidEmission'), value: reports.reduce((sum, report) => sum + Number(report.scope3Emission || 0), 0) },
      { name: t('companyDashboard.pieRatedEmission'), value: reports.reduce((sum, report) => sum + Number(report.totalEmission || 0), 0) },
    ].filter((item) => item.value > 0),
    tradePie: [
      { name: t('companyDashboard.pieTransactionExpense'), value: trades.reduce((sum, trade) => sum + Number(trade.totalAmount || 0), 0) },
      { name: t('companyDashboard.pieTradeQuantity'), value: trades.reduce((sum, trade) => sum + Number(trade.quantity || 0), 0) },
    ].filter((item) => item.value > 0),
  }
})

/** 读取语义色令牌（ECharts 不解析 var()，运行时取值并保留兜底） */
function cssToken(name: string, fallback: string): string {
  if (typeof window === 'undefined') return fallback
  const value = getComputedStyle(document.documentElement).getPropertyValue(name).trim()
  return value || fallback
}

/**
 * 「本期排放」：最近一期报告的 totalEmission。
 *
 * 口径是**最新创建的那一期**（按 createdAt 降序取第一条），不是历史合计，
 * 也不是 accountingPeriod 最大者——「本期」问的是「我刚填的这一期」，而
 * 期间字符串可能因补录而乱序。列表为空返回 null → 模板渲染 `—`。
 */
const latestReport = computed<CarbonReportResponse | null>(() => {
  if (carbonReports.value.length === 0) return null
  return [...carbonReports.value].sort((a, b) => {
    const ta = a.createdAt ? new Date(a.createdAt).getTime() : 0
    const tb = b.createdAt ? new Date(b.createdAt).getTime() : 0
    return tb - ta
  })[0] ?? null
})

/** 待办卡片的动作文案：有活干叫「去处理」，没活干叫「查看填报记录」（D-16-01） */
const todoActionLabel = computed(() =>
  todoCount.value && todoCount.value.count === 0
    ? t('workbench.btnReviewRecords')
    : t('workbench.btnHandleTodo'),
)

/** 待办卡片的副标题：草稿/驳回拆分；取不到数据时给出明确提示而不是空着 */
const todoDelta = computed(() => {
  if (!todoCount.value) return t('workbench.todoUnavailable')
  return t('workbench.todoDelta', {
    draft: todoCount.value.draftCount,
    rejected: todoCount.value.rejectedCount,
  })
})

/**
 * 第一屏三数字（D-16-01）——「今天该做什么」。
 *
 * 每项自带 `action`（文案 + 跳转），三个动作按钮就渲染在卡片内部。
 * 注意 ①②③ 的 `value` 在无数据时是字符串 `—` 而不是 0：
 * `StatStrip` 对 number 做千分位、对 string 原样输出，因此 `—` 不会被格式化。
 */
const workbenchCards = computed(() => [
  {
    key: 'emission',
    label: t('workbench.cardEmission'),
    value: latestReport.value ? formatNumber(latestReport.value.totalEmission) : NO_DATA,
    unit: t('workbench.cardEmissionUnit'),
    delta: latestReport.value
      ? (latestReport.value.accountingPeriod || t('workbench.cardEmissionNoPeriod'))
      : t('workbench.cardEmissionEmpty'),
    tone: 'neu' as const,
    icon: DataAnalysis,
    actionLabel: t('workbench.btnFillIn'),
    actionTarget: '/enterprise/carbon/upload',
  },
  {
    key: 'todo',
    label: t('workbench.cardTodo'),
    // 只有真正取到计数才显示数字；失败保持 `—`，绝不回落 0
    value: todoCount.value ? todoCount.value.count : NO_DATA,
    unit: t('workbench.cardTodoUnit'),
    delta: todoDelta.value,
    tone: todoCount.value && todoCount.value.count > 0 ? ('neg' as const) : ('neu' as const),
    icon: Tickets,
    actionLabel: todoActionLabel.value,
    actionTarget: { path: '/enterprise/carbon/upload', query: { status: 'draft,rejected' } },
  },
  {
    key: 'assets',
    label: t('workbench.cardAssets'),
    // 取不到余额显示 `—`：0 会被读成「碳币已花光」
    value: carbonCoinTotal.value === null ? NO_DATA : formatNumber(carbonCoinTotal.value),
    unit: t('common.unit_coin'),
    delta: t('workbench.cardAssetsHint'),
    tone: carbonCoinTotal.value === null ? ('neu' as const) : ('pos' as const),
    icon: Coin,
    actionLabel: t('workbench.btnTrade'),
    actionTarget: '/enterprise/trading/market',
  },
])

/**
 * 次要区统计条：配额 / 信誉 / 准入。
 *
 * 碳币已上移到第一屏卡片 ③，因此这里不再重复（同一数字出现两次会让用户
 * 怀疑哪个是准的）。信誉分用真实 `creditScore` 与 `creditLevel` 渲染，
 * 等级为空时只显示分数，不编造「AAA」（T-16-05）。
 */
const secondaryStats = computed(() => {
  const score = currentData.value.summary.creditScore
  const quota = currentData.value.summary.carbonQuotaTotal

  return [
    {
      label: t('companyDashboard.cardCarbonQuota'),
      value: quota === null ? NO_DATA : formatNumber(quota),
      unit: 'tCO2e',
      delta: t('companyDashboard.statQuotaHint'),
      tone: 'neu' as const,
      icon: DataAnalysis,
    },
    {
      label: t('companyDashboard.cardCreditScore'),
      value: score === null ? NO_DATA : score,
      unit: t('companyDashboard.statUnitScore'),
      delta: creditLevel.value
        ? t('companyDashboard.statCreditLevel', { level: creditLevel.value })
        : t('companyDashboard.statCreditHint'),
      tone: score !== null && score > 0 ? ('pos' as const) : ('neu' as const),
      icon: TrendCharts,
    },
    {
      label: t('companyDashboard.admissionStatus'),
      // 取数失败 → `—`；取数成功且无证书 → 「未签发」。两者不能混为一谈
      value: admissionLoadFailed.value
        ? NO_DATA
        : admissionStatus.value
          ? (admissionStatus.value.status === 1 ? t('certificateManage.active') : t('certificateManage.revoked'))
          : t('certificateManage.notIssued'),
      unit: '',
      delta: admissionLoadFailed.value
        ? t('companyDashboard.loadAdmissionFailed')
        : admissionStatus.value?.certificateNo
          ? t('companyDashboard.statAdmissionHint', { certNo: admissionStatus.value.certificateNo })
          : t('companyDashboard.statAdmissionMissing'),
      tone: admissionStatus.value?.status === 1 ? ('pos' as const) : ('neu' as const),
      icon: Tickets,
    },
  ]
})

const percentFormatter = (params: { name: string; value: number }, sourceArr: number[]) => {
  const total = sourceArr.reduce((sum, value) => sum + value, 0) || 1
  const percent = ((params.value / total) * 100).toFixed(2)
  return `${params.name}<br/>${t('companyDashboard.tooltipValue')}: ${params.value}<br/>${t('companyDashboard.tooltipRatio')}: ${percent}%`
}

/** 空数据标题层：所选时间维度内无有效数据时给出白话空态，而非空白画布（ELI5） */
const chartEmptyTitle = (data: number[]) =>
  data.some((value) => Number(value) > 0)
    ? []
    : [{
        text: t('companyDashboard.noChartData'),
        left: 'center' as const,
        top: 'middle' as const,
        textStyle: { color: cssToken('--pen-faint', '#6B6B6B'), fontSize: 13, fontWeight: 400 as const },
      }]

const buildBarOption = (title: string, labels: string[], data: number[], color: string) => ({
  title: [
    { text: title, left: 'center', textStyle: { fontSize: 14, fontWeight: 600 } },
    ...chartEmptyTitle(data),
  ],
  tooltip: {
    trigger: 'axis',
    formatter: (params: Array<{ name: string; value: number }>) => percentFormatter(params[0], data),
  },
  grid: { left: 50, right: 24, top: 50, bottom: 28 },
  xAxis: { type: 'category', data: labels },
  yAxis: { type: 'value' },
  series: [
    {
      type: 'bar',
      data,
      barMaxWidth: 30,
      itemStyle: {
        color,
        borderRadius: [5, 5, 0, 0],
      },
    },
  ],
})

const buildLineOption = (title: string, labels: string[], data: number[], color: string) => ({
  title: [
    { text: title, left: 'center', textStyle: { fontSize: 14, fontWeight: 600 } },
    ...chartEmptyTitle(data),
  ],
  tooltip: {
    trigger: 'axis',
    formatter: (params: Array<{ name: string; value: number }>) => percentFormatter(params[0], data),
  },
  grid: { left: 50, right: 24, top: 50, bottom: 28 },
  xAxis: { type: 'category', data: labels },
  yAxis: { type: 'value' },
  series: [
    {
      type: 'line',
      smooth: true,
      data,
      symbolSize: 7,
      lineStyle: { color, width: 3 },
      itemStyle: { color },
      areaStyle: {
        color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
          { offset: 0, color: 'rgba(24, 169, 154, 0.35)' },
          { offset: 1, color: 'rgba(24, 169, 154, 0.02)' },
        ]),
      },
    },
  ],
})

const buildPieOption = (title: string, data: Array<{ name: string; value: number }>) => ({
  title: { text: title, left: 'center', textStyle: { fontSize: 14, fontWeight: 600 } },
  tooltip: {
    trigger: 'item',
    formatter: `{b}<br/>${t('companyDashboard.tooltipValue')}: {c}<br/>${t('companyDashboard.tooltipRatio')}: {d}%`,
  },
  legend: {
    bottom: 4,
    left: 'center',
  },
  series: [
    {
      type: 'pie',
      radius: ['38%', '64%'],
      center: ['50%', '48%'],
      avoidLabelOverlap: true,
      label: {
        formatter: '{b}: {d}%',
      },
      data,
    },
  ],
})

const getChartConfigs = () => {
  const d = currentData.value
  return [
    {
      ref: chartTradeBarRef,
      option: buildBarOption(t('companyDashboard.chartTransactionBar'), d.tradeLabels, d.tradeCount, cssToken('--pen-chart', '#1D5FBF')),
    },
    {
      ref: chartTrendLineRef,
      option: buildLineOption(t('companyDashboard.chartAIPrediction'), d.reportLabels, d.aiTrend, cssToken('--pen-chart-2', '#6E93CE')),
    },
    {
      ref: chartSuggestBarRef,
      option: buildBarOption(t('companyDashboard.chartAISuggestion'), d.reportLabels, d.aiSuggest, cssToken('--pen-chart-3', '#A8BFE0')),
    },
    {
      ref: chartEmissionPieRef,
      option: buildPieOption(t('companyDashboard.chartEmissionPie'), d.emissionPie),
    },
    {
      ref: chartTradePieRef,
      option: buildPieOption(t('companyDashboard.chartTransactionPie'), d.tradePie),
    },
    {
      ref: chartCreditLineRef,
      option: buildLineOption(t('companyDashboard.chartCreditLine'), d.creditLabels, d.creditTrend, cssToken('--pen-chart-4', '#D3DEED')),
    },
  ]
}

const renderCharts = async () => {
  await nextTick()
  const configs = getChartConfigs()

  configs.forEach(({ ref: domRef, option }, index) => {
    const dom = domRef.value
    if (!dom) return

    if (!chartInstances[index]) {
      chartInstances[index] = echarts.init(dom)
    }

    chartInstances[index]?.setOption(option, true)
  })
}

const fetchCreditScore = async () => {
  try {
    const result = await getMyScore()
    creditScore.value = result && result.score != null ? Number(result.score) : null
    creditLevel.value = result?.level || ''
  } catch {
    ElMessage.error(t('companyDashboard.loadUserFailed'))
    creditScore.value = null
    creditLevel.value = ''
  }
}

/**
 * 待办计数（D-16-02）。
 *
 * 失败时写入 `null` 而不是 0：卡片会渲染 `—`，用户看到的是「不知道」，
 * 而不是被误导成「今天没有待办」。这个区分是本页最重要的一条诚信约束——
 * 把「查不到」显示成 0 会让企业放弃当期填报。
 */
const fetchTodoCount = async () => {
  try {
    todoCount.value = await getMyTodoCount()
  } catch {
    todoCount.value = null
  }
}

const fetchQuotaSummary = async () => {
  try {
    const result: EnterpriseQuotaResponse = await getQuotaInfo()
    quotaTotal.value = result ? Number(result.totalQuota ?? 0) : null
  } catch {
    quotaTotal.value = null
  }
}

const fetchCarbonCoinSummary = async () => {
  try {
    const result = await getMyAccount()
    carbonCoinTotal.value = result && result.balance != null ? Number(result.balance) : null
  } catch {
    carbonCoinTotal.value = null
  }
}

const fetchTradeData = async () => {
  try {
    const result = await getMyTrades({
      pageNum: 1,
      pageSize: 100,
    })
    tradeData.value = result?.items || []
  } catch {
    ElMessage.error(t('companyDashboard.loadTradeFailed'))
    tradeData.value = []
  }
}

const fetchCarbonReports = async () => {
  try {
    const result = await getMyReports({
      pageNum: 1,
      pageSize: 100,
    })
    carbonReports.value = result?.items || []
    assetPool.value = (result?.items || [])
      .filter((report) => Boolean(report.reportNo))
      .map((report) => ({
        assetNo: report.reportNo,
        other: String(report.reportType ?? ''),
        keyword: String(report.accountingPeriod ?? ''),
      }))
  } catch {
    ElMessage.error(t('companyDashboard.loadEmissionFailed'))
    carbonReports.value = []
    assetPool.value = []
  }
}

const fetchAdmissionStatus = async () => {
  try {
    const list = await getMyEnterpriseAdmission()
    admissionStatus.value = list[0] || null
    admissionLoadFailed.value = false
  } catch {
    admissionStatus.value = null
    admissionLoadFailed.value = true
  }
}

const loadDashboardData = async () => {
  loading.value = true
  try {
    await Promise.all([
      fetchCreditScore(),
      fetchQuotaSummary(),
      fetchCarbonCoinSummary(),
      fetchTradeData(),
      fetchCarbonReports(),
      fetchAdmissionStatus(),
      fetchTodoCount(),
    ])
  } finally {
    loading.value = false
    await renderCharts()
  }
}

/**
 * 工作台卡片动作跳转（D-16-01）。
 *
 * 三个出口都留在企业端自己的页面里：
 * - 去填报 → 填报页（新建）
 * - 去处理 → 填报页 + `?status=draft,rejected`（待处理筛选视图）
 * - 去交易 → 交易市场
 *
 * 刻意不做跨页深链到 TradingMarket / TradingP2P / CarbonCoin / UserProfile
 * （D-16-07：那些页面在自己的任务里完成，工作台只给出「该做什么」的入口）。
 */
const onWorkbenchAction = (target: string | { path: string; query: Record<string, string> }) => {
  router.push(target)
}

const onSearch = () => {  appliedFilters.value = {
    assetNo: queryForm.assetNo,
    otherCondition: queryForm.otherCondition,
    keyword: queryForm.keyword,
  }
  // 匹配数随筛选结果一起反馈，零匹配时提示用户调整条件而非误以为筛选成功
  // 注意：vue-i18n 的 {n} 是复数保留变量，会被复数上下文覆盖为 0，必须用其他参数名
  ElMessage.success(t('companyDashboard.filterCompleteN', { count: filteredAssets.value.length }))
  renderCharts()
}

const onResize = () => {
  chartInstances.forEach((instance) => {
    instance?.resize()
  })
}

watch(timeDimension, () => {
  renderCharts()
})

watch(filteredAssets, () => {
  renderCharts()
})

watch(locale, () => {
  renderCharts()
})

onMounted(() => {
  loadDashboardData()
  window.addEventListener('resize', onResize)
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize)
  chartInstances.forEach((instance) => {
    instance?.dispose()
  })
})
</script>

<template>
  <section class="dashboard-page pen-enter">
    <PageHeader
      :title="t('workbench.title')"
      :description="t('workbench.description')"
      :crumbs="[t('companyDashboard.breadcrumbCompany'), t('workbench.title')]"
    />

    <PageHint :text="t('pageHints.companyDashboard')" />

    <!-- ============ 第一屏：三数字 + 三动作（D-16-01） ============ -->
    <section class="workbench-cards" :aria-label="t('workbench.title')">
      <article
        v-for="card in workbenchCards"
        :key="card.key"
        class="workbench-card"
        :data-key="card.key"
      >
        <div class="workbench-card__top">
          <span class="workbench-card__label">{{ card.label }}</span>
          <el-icon :size="15" class="workbench-card__icon" aria-hidden="true">
            <component :is="card.icon" />
          </el-icon>
        </div>

        <div v-if="loading" class="workbench-card__skeleton" aria-hidden="true" />
        <div v-else class="workbench-card__valrow">
          <span class="workbench-card__value">{{ card.value }}</span>
          <span v-if="card.unit" class="workbench-card__unit">{{ card.unit }}</span>
        </div>

        <p v-if="card.delta && !loading" class="workbench-card__delta" :class="`is-${card.tone}`">
          {{ card.delta }}
        </p>

        <button
          type="button"
          class="workbench-card__action"
          :class="{ 'is-primary': card.key === 'todo' }"
          @click="onWorkbenchAction(card.actionTarget)"
        >
          {{ card.actionLabel }}
        </button>
      </article>
    </section>

    <!-- ============ 次要区：经营数据（原「数据大屏」内容，一张未删） ============ -->
    <div class="secondary-head">
      <h2 class="secondary-title">{{ t('workbench.secondaryTitle') }}</h2>
      <!-- 市场预测入口：16-04 / D-16-05 起预测页并入交易页，此处直接指向落点，
           不再绕道已降级为 redirect 的 /enterprise/market-prediction。 -->
      <router-link to="/enterprise/trading/market" class="pen-action-link">
        <el-icon><TrendCharts /></el-icon>
        <span>{{ t('companyDashboard.btnMarketTerminal') }}</span>
      </router-link>
    </div>

    <StatStrip :items="secondaryStats" :loading="loading" />

    <FilterBar :aria-label="t('companyDashboard.filterLabel')">
      <label class="pen-field">
        <span class="pen-field__label">{{ t('companyDashboard.searchAssetNo') }}</span>
        <el-input v-model="queryForm.assetNo" :placeholder="t('companyDashboard.searchAssetNo')" clearable />
      </label>
      <label class="pen-field">
        <span class="pen-field__label">{{ t('companyDashboard.searchCategory') }}</span>
        <el-input v-model="queryForm.otherCondition" :placeholder="t('companyDashboard.searchCategory')" clearable />
      </label>
      <label class="pen-field">
        <span class="pen-field__label">{{ t('companyDashboard.searchPeriodRegion') }}</span>
        <el-input v-model="queryForm.keyword" :placeholder="t('companyDashboard.searchPeriodRegion')" clearable />
      </label>
      <el-button :loading="loading" type="primary" @click="onSearch">{{ t('common.search') }}</el-button>
      <div class="pen-field search-right">
        <span class="pen-field__label">{{ t('companyDashboard.timeDimension') }}</span>
        <el-radio-group v-model="timeDimension">
          <el-radio-button value="day">{{ t('companyDashboard.timeDay') }}</el-radio-button>
          <el-radio-button value="month">{{ t('companyDashboard.timeMonth') }}</el-radio-button>
          <el-radio-button value="year">{{ t('companyDashboard.timeYear') }}</el-radio-button>
        </el-radio-group>
      </div>
    </FilterBar>

    <el-alert
      v-if="!loading && filterEmpty"
      class="filter-empty-note"
      :title="t('companyDashboard.noMatchTitle')"
      :description="t('companyDashboard.noMatchDesc')"
      type="warning"
      show-icon
      :closable="false"
    />

    <div v-if="loading" class="loading-container">
      <el-skeleton :rows="3" animated />
    </div>

    <!-- 「AI 执行晨报」整块已移除（T-16-05）：
         原先该面板右侧挂着一个写死的信誉等级与分数标签 —— 两个值都不来自任何接口，
         是编造的指标。真正的信誉分与等级现在渲染在次要区的 StatStrip 里
         （来自 /credit/my-score 的 score 与 level）。
         保留一块无法用真实数据支撑的「晨报」比没有晨报更糟：用户会据此判断
         自己的合规状态。市场预测入口保留在次要区标题右侧。 -->

    <DataPanel
      v-if="admissionStatus !== null"
      :title="t('companyDashboard.admissionStatus')"
      :meta="admissionStatus.certificateNo || ''"
    >
      <div class="panel-pad">
        <div class="admission-row">
          <el-tag :type="admissionStatus.status === 1 ? 'success' : 'danger'">
            {{ admissionStatus.status === 1 ? t('certificateManage.active') : t('certificateManage.revoked') }}
          </el-tag>
          <span v-if="admissionStatus.certificateNo" class="admission-row__cert">
            {{ admissionStatus.certificateNo }}
          </span>
        </div>
      </div>
    </DataPanel>

    <section v-if="!loading" class="chart-grid" :aria-label="t('companyDashboard.panelChartsMeta')">
      <DataPanel :title="t('companyDashboard.chartTransactionBar')">
        <div class="chart-body"><div ref="chartTradeBarRef" class="chart-box" /></div>
      </DataPanel>
      <DataPanel :title="t('companyDashboard.chartAIPrediction')">
        <div class="chart-body"><div ref="chartTrendLineRef" class="chart-box" /></div>
      </DataPanel>
      <DataPanel :title="t('companyDashboard.chartAISuggestion')">
        <div class="chart-body"><div ref="chartSuggestBarRef" class="chart-box" /></div>
      </DataPanel>
      <DataPanel :title="t('companyDashboard.chartEmissionPie')">
        <div class="chart-body"><div ref="chartEmissionPieRef" class="chart-box" /></div>
      </DataPanel>
      <DataPanel :title="t('companyDashboard.chartTransactionPie')">
        <div class="chart-body"><div ref="chartTradePieRef" class="chart-box" /></div>
      </DataPanel>
      <DataPanel :title="t('companyDashboard.chartCreditLine')">
        <div class="chart-body"><div ref="chartCreditLineRef" class="chart-box" /></div>
      </DataPanel>
    </section>
  </section>
</template>

<style scoped>
.dashboard-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

/* ---------- 第一屏：工作台三数字卡 ---------- */
.workbench-cards {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--space-3);
  margin-bottom: var(--space-5);
}

.workbench-card {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding: 18px 20px;
  background: var(--pen-surface);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  transition: border-color var(--motion-base) var(--motion-ease);
}

.workbench-card:hover {
  border-color: var(--pen-muted);
}

.workbench-card__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}

.workbench-card__label {
  font-size: var(--fs-caption);
  font-weight: 500;
  line-height: 1.4;
  color: var(--pen-faint);
}

.workbench-card__icon {
  color: var(--pen-faint);
  flex-shrink: 0;
}

.workbench-card__valrow {
  display: flex;
  align-items: baseline;
  gap: var(--space-1-5);
  min-width: 0;
}

.workbench-card__value {
  font-size: var(--fs-stat);
  font-weight: 500;
  line-height: 1.2;
  letter-spacing: -0.02em;
  color: var(--pen-ink);
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}

.workbench-card__unit {
  font-size: 11px;
  color: var(--pen-faint);
  flex-shrink: 0;
}

.workbench-card__delta {
  margin: 0;
  font-size: 11px;
  line-height: 1.5;
}

.workbench-card__delta.is-pos {
  color: var(--pen-success);
}

.workbench-card__delta.is-neg {
  color: var(--pen-danger);
}

.workbench-card__delta.is-neu {
  color: var(--pen-faint);
}

.workbench-card__skeleton {
  height: 30px;
  width: 60%;
  border-radius: var(--radius-control);
  background: var(--pen-raised);
  animation: pen-pulse 1.2s ease-in-out infinite;
}

@keyframes pen-pulse {
  0%,
  100% {
    opacity: 0.55;
  }
  50% {
    opacity: 1;
  }
}

/* 卡片内动作按钮：不抢主视觉，但「去处理」用墨色填充提示这是当日主任务 */
.workbench-card__action {
  align-self: flex-start;
  margin-top: var(--space-1);
  height: 28px;
  padding: 0 var(--space-3);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-control);
  background: var(--pen-surface);
  color: var(--pen-ink);
  font-size: var(--fs-caption);
  font-weight: 500;
  cursor: pointer;
  transition: border-color var(--motion-base) var(--motion-ease),
    background var(--motion-base) var(--motion-ease);
}

.workbench-card__action:hover {
  border-color: var(--pen-muted);
}

.workbench-card__action.is-primary {
  background: var(--pen-action);
  border-color: var(--pen-action);
  color: var(--color-on-inverse);
}

.workbench-card__action.is-primary:hover {
  background: var(--pen-action-hover);
  border-color: var(--pen-action-hover);
}

/* ---------- 次要区标题 ---------- */
.secondary-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  margin-bottom: var(--space-3);
}

.secondary-title {
  margin: 0;
  font-size: var(--fs-body);
  font-weight: 500;
  color: var(--pen-ink);
}

.panel-pad {
  padding: var(--space-4);
}

.search-right {
  margin-left: auto;
}

.filter-empty-note {
  margin-bottom: 0;
}

.pen-action-link {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1-5);
  height: 28px;
  padding: 0 var(--space-2-5);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-control);
  background: var(--pen-surface);
  color: var(--pen-ink);
  font-size: var(--fs-caption);
  font-weight: 500;
  text-decoration: none;
  white-space: nowrap;
}

.pen-action-link:hover {
  border-color: var(--pen-muted);
}

/* ---------- 准入状态 ---------- */
.admission-row {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

.admission-row__cert {
  font-size: var(--fs-sub);
  color: var(--pen-muted);
}

/* ---------- 图表 ---------- */
.chart-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(280px, 1fr));
  gap: var(--space-3);
}

.chart-body {
  padding: var(--space-2) var(--space-3) var(--space-3);
}

.chart-box {
  width: 100%;
  height: 330px;
}

.loading-container {
  padding: var(--space-5);
  background: var(--pen-surface);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

@media (max-width: 1280px) {
  .chart-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 1024px) {
  .workbench-cards {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 768px) {
  .workbench-cards {
    grid-template-columns: 1fr;
  }

  .chart-grid {
    grid-template-columns: 1fr;
  }
}
</style>
