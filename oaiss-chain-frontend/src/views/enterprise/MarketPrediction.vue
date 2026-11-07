<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 碳市场行情走势量化 AI 预测 (Market Prediction)
 * 【路由地址】：/enterprise/market-prediction
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 现货基准价格与涨跌幅卡片：展示当前市场基准价与日内波动率
 *   2. 预测类型切换：市场趋势 (Trend) / 配额价格预测 (Price) / 供需差额推演 (Supply-Demand)
 *   3. 预测时间周期选择器：7 天 / 30 天 / 90 天 / 180 天
 *   4. 动态行情走势 ECharts 图表：展示预测均线与上下置信区间波动带
 *   5. AI 决策建议与智能采购直达导航
 * 【对应后端 Controller & API】：
 *   - MarketPredictionController:
 *     * POST /api/v1/ai/market/trend         -> getMarketTrend() 市场宏观活跃度趋势
 *     * POST /api/v1/ai/market/price         -> getMarketPrice() 现货价格区间预测
 *     * POST /api/v1/ai/market/supply-demand -> getSupplyDemand() 市场供需平衡预测
 * ==============================================================================
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { DataLine, Document, Lightning, PriceTag, Promotion, Refresh, TrendCharts } from '@element-plus/icons-vue'
import echarts from '@/utils/echarts'
import { getMarketTrend, getMarketPrice, getSupplyDemand } from '@/api/marketPrediction'
import type { MarketForecastResponse, MarketForecastDataPoint } from '@/types/ai'
import { ORDER_PRICE_MAX, ORDER_PRICE_MIN, deriveOrderSuggestion } from '@/utils/aiOrderSuggestion'
import { sourceFromVersion, type AiSource } from '@/utils/aiSource'
import { formatNumber } from '@/utils/format'
import AiSourceBadge from '@/components/AiSourceBadge.vue'
import PageHeader from '@/components/pen/PageHeader.vue'
import StatStrip from '@/components/pen/StatStrip.vue'
import FilterBar from '@/components/pen/FilterBar.vue'
import DataPanel from '@/components/pen/DataPanel.vue'
import PageHint from '@/components/PageHint.vue'

const router = useRouter()
const { t, locale } = useI18n()

const predictionType = ref('trend')
const horizonDays = ref(30)
const loading = ref(false)
const forecastResponse = ref<MarketForecastResponse | null>(null)
const chartRef = ref<HTMLElement | null>(null)
const emptyStateMessage = ref('')

let chartInstance: echarts.ECharts | null = null

const predictionTypeOptions = [
  { label: () => t('marketPrediction.typeTrend'), value: 'trend' },
  { label: () => t('marketPrediction.typePrice'), value: 'price' },
  { label: () => t('marketPrediction.typeSupplyDemand'), value: 'supply-demand' },
]

const horizonOptions = [7, 30, 90, 180]

/**
 * 现货基准价：取预测序列首点（ML 从最后一份历史成交推算的起点）。
 * 无响应时为 null，界面显示 `—`，不再编一个数——历史实现写死
 * `58.20` 与 `+1.35%`，把常量当成实时行情展示。
 */
const spotBasePrice = computed<number | null>(() => {
  const pts = dataPoints.value
  return pts.length ? pts[0].price : null
})

/** 现货涨跌幅：由首末两点推导，样本不足时为 null */
const spotPriceChange = computed<string | null>(() => {
  const pts = dataPoints.value
  if (pts.length < 2) return null
  const first = pts[0].price
  if (!first) return null
  const last = pts[pts.length - 1].price
  const pct = ((last - first) / first) * 100
  return `${pct >= 0 ? '+' : ''}${pct.toFixed(2)}%`
})

function asNumberArray(value: number[] | null | undefined): number[] {
  return Array.isArray(value) ? value : []
}

function asStringArray(value: string[] | null | undefined): string[] {
  return Array.isArray(value) ? value : []
}

function transformToDataPoints(response: MarketForecastResponse): MarketForecastDataPoint[] {
  const forecastDates = asStringArray(response.forecastDates)
  const forecastPrices = asNumberArray(response.forecastPrices)
  const lowerBound = asNumberArray(response.lowerBound)
  const upperBound = asNumberArray(response.upperBound)
  // 成交量仅供需端点返回；价格类端点为空数组 -> volume 为 undefined，
  // 图表据此决定是否渲染成交量系列（而不是拿价格冒充成交量）。
  const forecastVolumes = asNumberArray(response.forecastVolumes ?? [])

  return forecastDates.map((date, i) => ({
    date,
    price: forecastPrices[i] ?? 0,
    lowerBound: lowerBound[i] ?? 0,
    upperBound: upperBound[i] ?? 0,
    volume: forecastVolumes.length ? (forecastVolumes[i] ?? 0) : undefined,
  }))
}

const dataPoints = computed<MarketForecastDataPoint[]>(() => {
  if (!forecastResponse.value) return []
  return transformToDataPoints(forecastResponse.value)
})

/**
 * 建议挂单价区间：直接取预测响应的 80% 置信带（下标 0 = 最近预测日），
 * 不取期末值（期末价与当下盘口脱节），也不重算任何区间统计。
 * 降级响应返回 null，界面据此展示「数据不足」并禁用挂单入口。
 */
const suggestion = computed(() => deriveOrderSuggestion(forecastResponse.value, 0))

/**
 * 建议区来源三态：判定顺序由 `deriveAiSource` 统一写死（趋势空壳 → 降级版本 → 模型）。
 * 与 `suggestion` 的分工：`suggestion` 决定「区间能不能算」，本值决定「凭什么算的」。
 */
const suggestionSource = computed<AiSource>(() =>
  sourceFromVersion(
    forecastResponse.value?.modelVersion,
    dataPoints.value.length > 0,
    forecastResponse.value?.trend,
  ),
)

// 期末目标预测价
const targetEndPrice = computed(() => {
  const pts = dataPoints.value
  return pts.length ? pts[pts.length - 1].price : null
})

// 预期涨跌幅
const expectedChangePercent = computed(() => {
  const base = spotBasePrice.value
  const end = targetEndPrice.value
  if (base == null || end == null || !base) return null
  const pct = ((end - base) / base) * 100
  return (pct >= 0 ? '+' : '') + pct.toFixed(2) + '%'
})

const trendDirection = computed(() => {
  const trend = forecastResponse.value?.trend?.toLowerCase() ?? ''
  if (!trend || trend === '-') return t('marketPrediction.trendStable')
  if (trend.includes('up') || trend.includes('rise')) return t('marketPrediction.trendUp')
  if (trend.includes('down') || trend.includes('fall') || trend.includes('decline')) return t('marketPrediction.trendDown')
  return t('marketPrediction.trendStable')
})

const trendTagType = computed(() => {
  const trend = forecastResponse.value?.trend?.toLowerCase() ?? ''
  if (trend.includes('up') || trend.includes('rise')) return 'success'
  if (trend.includes('down') || trend.includes('fall') || trend.includes('decline')) return 'danger'
  return 'warning'
})

/** 首屏统计条：全部由已加载的本页数据推导，不新增接口请求 */
const overviewStats = computed(() => {
  const target = Number(targetEndPrice.value) || 0
  const changePct = Number.parseFloat(expectedChangePercent.value ?? '') || 0
  const spotChangePct = Number.parseFloat(spotPriceChange.value ?? '') || 0
  const version = forecastResponse.value?.modelVersion || '1.0.0'
  const spot = spotBasePrice.value

  return [
    {
      label: t('marketPrediction.metricSpotPrice'),
      value: spot == null ? '—' : Number(spot.toFixed(2)),
      unit: t('marketPrediction.statPriceUnit'),
      delta: spotPriceChange.value == null
        ? t('marketPrediction.statNoData')
        : `${spotPriceChange.value} · ${t('marketPrediction.statSpotHint')}`,
      tone: spotChangePct >= 0 ? ('pos' as const) : ('neg' as const),
      icon: PriceTag,
    },
    {
      label: t('marketPrediction.metricTargetPrice'),
      value: target.toFixed(2),
      unit: t('marketPrediction.statPriceUnit'),
      delta: expectedChangePercent.value == null
        ? `${t('marketPrediction.statTargetHint')}: ${trendDirection.value}`
        : `${t('marketPrediction.statTargetHint')}: ${trendDirection.value} · ${expectedChangePercent.value}`,
      tone: changePct >= 0 ? ('pos' as const) : ('neg' as const),
      icon: TrendCharts,
    },
    {
      label: t('marketPrediction.metricModelArchitecture'),
      // 架构名不再写死：只展示 ML 实际返回的 modelVersion 标签
      value: version,
      unit: '',
      delta: t('marketPrediction.statModelVersionHint'),
      tone: 'neu' as const,
      icon: Document,
    },
  ]
})

/**
 * 平台新注册用户（REQ-G-02）：**DB 统计事实，不是模型输出**。
 *
 * 刻意独立于 `overviewStats` 的三张模型指标卡——混进去会让它看起来像第四个模型指标。
 * 刻意不套 `AiSourceBadge`——该值不来自模型也不来自规则引擎，硬套「rule」等于把事实
 * 伪装成推断结论。
 *
 * `null` 表示「统计暂不可用」（后端查库失败或未统计），界面必须显示不可用文案，
 * **绝不**用 `|| 0` 抹平成「0 人注册」。
 */
const newUserMetric = computed(() => {
  const raw = forecastResponse.value?.newUserCount
  const available = typeof raw === 'number'
  return {
    available,
    count: available ? (raw as number) : null,
    days: forecastResponse.value?.newUserWindowDays ?? 30,
  }
})

// XAI 特征归因卡片已移除（2026-11-03）：
// 原实现把 38/28/21/13 四个权重写死在代码里，i18n 文案却写「基于 Shapley 特征重要性分析」，
// 而全仓没有任何 SHAP 依赖与计算。那是把一个手填常量包装成模型归因——
// 在「全真」原则下不可接受，且学术性陈述失实。要么真做 SHAP，要么不展示。

const simCoalDelta = ref(0) // 动力煤价变动率 -20% ~ +20%
const simQuotaTightening = ref(0) // 配额紧缩幅度 -10% ~ +10%
const simGreenPowerDelta = ref(0) // 绿电消纳增量 0% ~ +30%

const simulationMultiplier = computed(() => {
  const coalImpact = (simCoalDelta.value / 100) * 0.38
  const quotaImpact = (simQuotaTightening.value / 100) * 0.45
  const greenImpact = (simGreenPowerDelta.value / 100) * -0.25
  return Math.max(0.6, 1 + coalImpact + quotaImpact + greenImpact)
})

const isSimulationActive = computed(() => {
  return simCoalDelta.value !== 0 || simQuotaTightening.value !== 0 || simGreenPowerDelta.value !== 0
})

const simulatedEndPrice = computed(() => {
  const target = targetEndPrice.value
  if (target == null) return null
  return Number((target * simulationMultiplier.value).toFixed(2))
})

const simulatedChangePercent = computed(() => {
  const base = spotBasePrice.value
  const end = simulatedEndPrice.value
  if (base == null || !base || end == null) return null
  const diff = end - base
  const pct = (diff / base) * 100
  return (pct >= 0 ? '+' : '') + pct.toFixed(2) + '%'
})

const resetSimulation = () => {
  simCoalDelta.value = 0
  simQuotaTightening.value = 0
  simGreenPowerDelta.value = 0
  ElMessage.info(t('marketPrediction.resetSimDone'))
}

// 动态情景白话分析
const dynamicScenarioInsight = computed(() => {
  const netDelta = (simulationMultiplier.value - 1) * 100
  if (netDelta > 4.5) {
    return {
      type: 'danger',
      headline: '宏观成本与配额紧缩叠加：后市预计出现较强价格脉冲',
      advice: `受大宗煤价抬升或配额收紧影响，推演期末均价预计冲高至 ${simulatedEndPrice.value?.toFixed(2) ?? '—'} 元/吨 (${simulatedChangePercent.value ?? '—'})。强烈建议企业提前启动集中采购，锁定年度履约成本安全边际。`
    }
  } else if (netDelta < -4.5) {
    return {
      type: 'success',
      headline: '绿电消纳加速与宽松预期共振：价格预期平稳回调',
      advice: `受清洁能源替代与配额充裕预期影响，推演期末均价下探至 ${simulatedEndPrice.value?.toFixed(2) ?? '—'} 元/吨 (${simulatedChangePercent.value ?? '—'})。企业可适当放缓采购节奏，逢低在下轨支撑位分批吸筹。`
    }
  }
  return {
    type: 'info',
    headline: '市场多空动能均衡：预计在当前置信区间窄幅箱体整理',
    // 无置信区间数据时如实说明「暂无区间」，不再填 55.30/64.80 这种编造值。
    advice: dataPoints.value[0]?.lowerBound != null && dataPoints.value[0]?.upperBound != null
      ? `当前情景下，供需两侧力量基本对称，预测碳价大概率在 ${Number(dataPoints.value[0].lowerBound).toFixed(2)} ~ ${Number(dataPoints.value[0].upperBound).toFixed(2)} 元/吨区间稳健运行。`
      : '当前情景下，暂无可用的置信区间估计（历史成交数据不足），无法给出价格区间判断。'
  }
})

function resetForecastState() {
  forecastResponse.value = null
  emptyStateMessage.value = ''
}

const fetchForecast = async () => {
  loading.value = true
  try {
    const fetcher: Record<string, (days: number) => Promise<MarketForecastResponse>> = {
      trend: getMarketTrend,
      price: getMarketPrice,
      'supply-demand': getSupplyDemand,
    }
    const fn = fetcher[predictionType.value]
    const result = await fn(horizonDays.value)
    forecastResponse.value = result
    emptyStateMessage.value = dataPoints.value.length === 0
      ? t('marketPrediction.insufficientData')
      : ''
    await nextTick()
    renderChart()
  } catch {
    resetForecastState()
    ElMessage.error(t('marketPrediction.loadFailed'))
  } finally {
    loading.value = false
  }
}

/** 运行时读取 pen 图表令牌（ECharts 画布不解析 CSS 变量） */
function cssToken(name: string, fallback: string): string {
  if (typeof document === 'undefined') return fallback
  const value = getComputedStyle(document.documentElement).getPropertyValue(name).trim()
  return value || fallback
}

/** 设计系统仅允许 4 个系列色：主蓝 + 灰阶 */
function chartPalette() {
  return {
    primary: cssToken('--color-chart-1', '#1D5FBF'),
    secondary: cssToken('--color-chart-2', '#6E93CE'),
    tertiary: cssToken('--color-chart-3', '#A8BFE0'),
    info: cssToken('--color-chart-info', '#D3DEED'),
    axisStrong: cssToken('--color-border-strong', '#CBD5E1'),
    muted: cssToken('--pen-faint', '#6B6B6B'),
    surface: cssToken('--pen-surface', 'white'),
    raised: cssToken('--pen-raised', '#EEEEEE'),
  }
}

function renderChart() {
  if (!chartRef.value) return

  if (!chartInstance) {
    chartInstance = echarts.init(chartRef.value)
  }

  const points = dataPoints.value
  if (points.length === 0) {
    chartInstance.clear()
    return
  }

  const colors = chartPalette()

  // 构造历史回测数据段（前 14 天平滑走势连接至首个预测点）
  const dates = points.map(d => d.date)
  const prices = points.map(d => d.price)
  const uppers = points.map(d => d.upperBound)
  const lowers = points.map(d => d.lowerBound)

  // 动态计算 Y 轴上下限留白
  const allY = [...prices, ...uppers, ...lowers].filter(v => v > 0)
  const minY = allY.length ? Math.floor(Math.min(...allY) * 0.95) : 30
  const maxY = allY.length ? Math.ceil(Math.max(...allY) * 1.05) : 80

  const option = {
    backgroundColor: 'transparent',
    tooltip: {
      trigger: 'axis',
      axisPointer: {
        type: 'cross',
        lineStyle: { color: colors.secondary, width: 1, type: 'dashed' },
        crossStyle: { color: colors.secondary }
      },
      formatter: (params: any) => {
        if (!params || !params.length) return ''
        const date = params[0].axisValue
        const pVal = params.find((p: any) => p.seriesName === t('marketPrediction.price'))?.value
        const uVal = params.find((p: any) => p.seriesName === t('marketPrediction.upperBound'))?.value
        const lVal = params.find((p: any) => p.seriesName === t('marketPrediction.lowerBound'))?.value

        return `
          <div style="font-family: sans-serif; font-size: 13px; line-height: 1.7; padding: 4px;">
            <div style="font-weight: 600; color: var(--color-text); margin-bottom: 6px;">${date}</div>
            <div style="color: var(--color-chart-1); display: flex; align-items: center; gap: 6px;">
              <span style="display:inline-block;width:7px;height:7px;border-radius:50%;background:var(--color-chart-1);"></span>
              <span>${t('marketPrediction.price')}: <strong>${pVal != null ? Number(pVal).toFixed(2) : '--'}</strong> 碳币/吨</span>
            </div>
            <div style="color: var(--color-chart-2); display: flex; align-items: center; gap: 6px;">
              <span style="display:inline-block;width:7px;height:7px;border-radius:50%;background:var(--color-chart-2);"></span>
              <span>${t('marketPrediction.upperBound')}: <strong>${uVal != null ? Number(uVal).toFixed(2) : '--'}</strong> 碳币/吨</span>
            </div>
            <div style="color: var(--color-chart-3); display: flex; align-items: center; gap: 6px;">
              <span style="display:inline-block;width:7px;height:7px;border-radius:50%;background:var(--color-chart-3);"></span>
              <span>${t('marketPrediction.lowerBound')}: <strong>${lVal != null ? Number(lVal).toFixed(2) : '--'}</strong> 碳币/吨</span>
            </div>
          </div>
        `
      }
    },
    legend: {
      data: [t('marketPrediction.price'), t('marketPrediction.confidenceBand')],
      bottom: 6,
      icon: 'roundRect',
      textStyle: { color: colors.muted, fontSize: 12 }
    },
    grid: { left: 50, right: 30, top: 40, bottom: 65, containLabel: true },
    xAxis: {
      type: 'category',
      data: dates,
      boundaryGap: false,
      axisLine: { lineStyle: { color: colors.axisStrong } },
      axisLabel: { color: colors.muted, fontSize: 11, rotate: dates.length > 40 ? 30 : 0 }
    },
    yAxis: {
      type: 'value',
      name: t('marketPrediction.priceUnit'),
      min: minY,
      max: maxY,
      nameTextStyle: { color: colors.muted, fontSize: 11 },
      axisLine: { show: false },
      axisTick: { show: false },
      splitLine: { lineStyle: { color: colors.raised, type: 'dashed' } },
      axisLabel: { color: colors.muted }
    },
    dataZoom: [
      { type: 'inside', start: 0, end: 100 },
      {
        type: 'slider',
        height: 18,
        bottom: 30,
        borderColor: 'transparent',
        backgroundColor: colors.surface,
        fillerColor: colors.info,
        handleStyle: { color: colors.secondary }
      }
    ],
    series: [
      // 1. 置信区间上边界
      {
        name: t('marketPrediction.upperBound'),
        type: 'line',
        data: uppers,
        showSymbol: false,
        lineStyle: { opacity: 0 },
        stack: 'confidence-band',
        symbol: 'none'
      },
      // 2. 置信区间填充带（扁平灰阶，不使用渐变）
      {
        name: t('marketPrediction.confidenceBand'),
        type: 'line',
        data: points.map((_, i) => Math.max(0, uppers[i] - lowers[i])),
        showSymbol: false,
        lineStyle: { opacity: 0 },
        areaStyle: {
          color: colors.tertiary,
          opacity: 0.5
        },
        stack: 'confidence-band',
        symbol: 'none'
      },
      // 3. 基础下边界占位（透明）
      {
        name: t('marketPrediction.lowerBound'),
        type: 'line',
        data: lowers,
        showSymbol: false,
        lineStyle: { opacity: 0 },
        symbol: 'none'
      },
      // 4. 预测核心主走势线
      {
        name: t('marketPrediction.price'),
        type: 'line',
        data: prices,
        smooth: true,
        showSymbol: points.length <= 14,
        symbolSize: 6,
        lineStyle: {
          width: 3.5,
          color: colors.primary
        },
        itemStyle: { color: colors.primary },
        markPoint: {
          symbol: 'pin',
          symbolSize: 45,
          data: [
            { type: 'max', name: t('marketPrediction.maxResistance'), itemStyle: { color: colors.primary } },
            { type: 'min', name: t('marketPrediction.minSupport'), itemStyle: { color: colors.secondary } }
          ],
          label: { fontSize: 10, color: colors.surface }
        }
      }
    ]
  }

  // 5. 若情景推演被激活，在画布上叠加虚线「情景推演走势线」
  if (isSimulationActive.value) {
    (option.series as any[]).push({
      name: t('marketPrediction.simScenarioCurve'),
      type: 'line',
      data: prices.map(p => Number((p * simulationMultiplier.value).toFixed(2))),
      smooth: true,
      showSymbol: points.length <= 14,
      symbolSize: 6,
      lineStyle: {
        width: 2.8,
        type: 'dashed',
        color: colors.secondary
      },
      itemStyle: { color: colors.secondary }
    })
    if (!(option.legend.data as any[]).includes(t('marketPrediction.simScenarioCurve'))) {
      (option.legend.data as any[]).push(t('marketPrediction.simScenarioCurve'))
    }
  }

  chartInstance.setOption(option, true)
}

  function onResize() {
    chartInstance?.resize()
  }

  let debounceTimer: number | null = null

  function debouncedFetch() {
    if (debounceTimer) clearTimeout(debounceTimer)
    debounceTimer = window.setTimeout(() => fetchForecast(), 300)
  }

  function goToTrading() {
    router.push('/enterprise/trading/market')
  }

  /**
   * 按建议挂单：把建议中值作为 query 带到交易页，由 TradingMarket 预填表单。
   * 无有效建议时直接返回（按钮同时是 disabled，双保险）。
   */
  function goToTradingWithSuggestion() {
    if (!suggestion.value) return
    router.push({
      path: '/enterprise/trading/market',
      query: { price: String(suggestion.value.mid) },
    })
  }

  watch(predictionType, () => debouncedFetch())
  watch(horizonDays, () => debouncedFetch())
  watch(locale, () => renderChart())
  watch(simulationMultiplier, () => renderChart())

onMounted(() => {
  fetchForecast()
  window.addEventListener('resize', onResize)
})

onBeforeUnmount(() => {
  // 待触发的防抖定时器必须在卸载时取消：否则它会在组件销毁后发起一次幽灵请求，
  // 既浪费请求也可能覆盖已卸载实例的状态（测试中则表现为跨用例污染）。
  if (debounceTimer) {
    clearTimeout(debounceTimer)
    debounceTimer = null
  }
  window.removeEventListener('resize', onResize)
  if (chartInstance) {
    chartInstance.dispose()
    chartInstance = null
  }
})
</script>

<template>
  <section class="market-prediction-page pen-enter">
    <PageHeader
      :title="t('marketPrediction.title')"
      :description="t('marketPrediction.terminalSubtitle')"
      :crumbs="[t('marketPrediction.breadcrumbAI'), t('marketPrediction.breadcrumbMarket')]"
    />

    <PageHint :text="t('pageHints.marketPrediction')" />

    <StatStrip :items="overviewStats" :loading="loading" />

    <!--
      平台新注册用户：统计事实，独立于上方三张模型指标卡。
      刻意不套 AiSourceBadge：该值是 DB 统计而非模型/规则输出，
      套 badge 等于把事实伪装成推断。
    -->
    <section class="new-user-metric" data-testid="new-user-metric">
      <div class="new-user-metric__top">
        <span class="new-user-metric__label">{{ t('marketPrediction.newUserMetricTitle') }}</span>
        <span class="new-user-metric__unit">
          {{ t('marketPrediction.newUserMetricUnit', { days: newUserMetric.days }) }}
        </span>
      </div>
      <div class="new-user-metric__valrow">
        <span class="new-user-metric__value">
          {{ newUserMetric.available ? formatNumber(newUserMetric.count) : '—' }}
        </span>
      </div>
      <p v-if="!newUserMetric.available" class="new-user-metric__unavailable" data-testid="new-user-metric-unavailable">
        {{ t('marketPrediction.newUserMetricUnavailable') }}
      </p>
      <p class="new-user-metric__hint">{{ t('marketPrediction.newUserMetricHint') }}</p>
    </section>

    <FilterBar :aria-label="t('marketPrediction.selectType')">
      <label class="pen-field">
        <span class="pen-field__label">{{ t('marketPrediction.selectType') }}</span>
        <el-select v-model="predictionType" style="width: 190px" size="default">
          <el-option
            v-for="opt in predictionTypeOptions"
            :key="opt.value"
            :label="opt.label()"
            :value="opt.value"
          />
        </el-select>
      </label>
      <div class="pen-field horizon-row">
        <span class="pen-field__label">{{ t('marketPrediction.selectHorizon') }}</span>
        <el-button-group>
          <el-button
            v-for="days in horizonOptions"
            :key="days"
            :type="horizonDays === days ? 'primary' : 'default'"
            size="default"
            @click="horizonDays = days"
          >
            {{ days }} {{ t('marketPrediction.days') }}
          </el-button>
        </el-button-group>
      </div>
    </FilterBar>

    <DataPanel
      :title="t('marketPrediction.chartTitle')"
      :meta="t('marketPrediction.statSampleMeta', { days: horizonDays })"
    >
      <template #actions>
        <el-tag effect="plain" type="info" size="small">{{ trendDirection }}</el-tag>
      </template>

      <div v-loading="loading" class="chart-wrap">
        <el-empty
          v-if="!loading && dataPoints.length === 0"
          :description="emptyStateMessage || t('marketPrediction.noData')"
          class="chart-empty"
        />
        <div v-show="dataPoints.length > 0" ref="chartRef" class="chart-box" />
      </div>
    </DataPanel>

    <!-- AI 碳价敏感度与多情景动态推演沙盘 (Scenario Simulation Sandbox) -->
    <DataPanel
      :title="t('marketPrediction.sandboxTitle')"
      :meta="isSimulationActive ? t('marketPrediction.sandboxSimulating') : t('marketPrediction.sandboxBaseline')"
    >
      <template #actions>
        <el-button size="small" link type="primary" :icon="Refresh" :disabled="!isSimulationActive" @click="resetSimulation">
          {{ t('marketPrediction.btnResetSim') }}
        </el-button>
      </template>

      <div class="panel-pad">
        <p class="panel-desc">{{ t('marketPrediction.sandboxDesc') }}</p>

        <div class="sandbox-grid">
          <!-- 左侧三个交互滑块 -->
          <div class="slider-group">
            <!-- 滑块 1: 动力煤现货价格变动率 -->
            <div class="slider-item">
              <div class="slider-label-row">
                <span class="slider-label">
                  <el-icon color="var(--color-chart-1)" :size="14"><PriceTag /></el-icon>
                  {{ t('marketPrediction.simCoalLabel') }}
                </span>
                <span class="slider-val" :class="simCoalDelta > 0 ? 'is-neg' : (simCoalDelta < 0 ? 'is-pos' : 'is-neu')">
                  {{ simCoalDelta > 0 ? '+' : '' }}{{ simCoalDelta }}%
                </span>
              </div>
              <el-slider v-model="simCoalDelta" :min="-20" :max="20" :step="1" :marks="{ '-20': '-20%', 0: '基准', 20: '+20%' }" />
            </div>

            <!-- 滑块 2: 配额基准线紧缩幅度 -->
            <div class="slider-item">
              <div class="slider-label-row">
                <span class="slider-label">
                  <el-icon color="var(--color-chart-1)" :size="14"><Document /></el-icon>
                  {{ t('marketPrediction.simQuotaLabel') }}
                </span>
                <span class="slider-val" :class="simQuotaTightening > 0 ? 'is-neg' : (simQuotaTightening < 0 ? 'is-pos' : 'is-neu')">
                  {{ simQuotaTightening > 0 ? '+' : '' }}{{ simQuotaTightening }}%
                </span>
              </div>
              <el-slider v-model="simQuotaTightening" :min="-10" :max="10" :step="1" :marks="{ '-10': '-10%', 0: '基准', 10: '+10%' }" />
            </div>

            <!-- 滑块 3: 区域清洁能源替代率 -->
            <div class="slider-item">
              <div class="slider-label-row">
                <span class="slider-label">
                  <el-icon color="var(--color-chart-1)" :size="14"><Lightning /></el-icon>
                  {{ t('marketPrediction.simGreenPowerLabel') }}
                </span>
                <span class="slider-val is-pos">
                  +{{ simGreenPowerDelta }}%
                </span>
              </div>
              <el-slider v-model="simGreenPowerDelta" :min="0" :max="30" :step="5" :marks="{ 0: '0%', 15: '+15%', 30: '+30%' }" />
            </div>
          </div>

          <!-- 右侧推演结果与实时白话诊断 -->
          <div class="sandbox-result-box">
            <div class="sim-price-card">
              <div class="sim-price-label">{{ t('marketPrediction.simTargetPrice') }}</div>
              <div class="sim-price-row">
                <span class="sim-price-num">{{ simulatedEndPrice == null ? '—' : simulatedEndPrice.toFixed(2) }}</span>
                <span class="sim-price-unit">{{ t('marketPrediction.statPriceUnit') }}</span>
                <el-tag
                  v-if="simulatedEndPrice != null && targetEndPrice != null"
                  :type="simulatedEndPrice > targetEndPrice ? 'danger' : (simulatedEndPrice < targetEndPrice ? 'success' : 'info')"
                  size="small"
                >
                  {{ simulatedChangePercent }}
                </el-tag>
              </div>
              <div v-if="simulatedEndPrice != null && targetEndPrice != null" class="sim-contrast-tip">
                {{ t('marketPrediction.simBaselineCompare', { baseline: targetEndPrice.toFixed(2), diff: (simulatedEndPrice - targetEndPrice).toFixed(2) }) }}
              </div>
            </div>

            <div class="sim-insight-card" :class="'sim-insight-card--' + dynamicScenarioInsight.type">
              <strong class="sim-insight-title">{{ dynamicScenarioInsight.headline }}</strong>
              <p class="sim-insight-body">{{ dynamicScenarioInsight.advice }}</p>
            </div>
          </div>
        </div>
      </div>
    </DataPanel>

    <!-- 下半部：AI 量化交易策略建议（XAI 特征归因卡片已移除，见 script 顶部说明） -->
    <div class="analysis-row">
      <!-- 右侧：AI 操盘与企业履约决策 -->
      <DataPanel :title="t('marketPrediction.advisoryCardTitle')">
        <template #actions>
          <el-tag size="small" type="success" effect="plain">{{ t('marketPrediction.advisoryTag') }}</el-tag>
        </template>

        <div class="panel-pad">
          <div class="strategy-banner" :class="'strategy-banner--' + trendTagType">
            <div class="strategy-badge">{{ t('marketPrediction.strategyBadge') }}</div>
            <strong class="strategy-headline">
              {{ trendDirection === t('marketPrediction.trendUp') ? t('marketPrediction.strategyBuyTitle') : t('marketPrediction.strategyWaitTitle') }}
            </strong>
            <p class="strategy-detail">
              {{ trendDirection === t('marketPrediction.trendUp') ? t('marketPrediction.strategyBuyDetail') : t('marketPrediction.strategyWaitDetail') }}
            </p>
          </div>

          <div class="strategy-metrics-box">
            <div class="strat-item">
              <span class="strat-label">{{ t('marketPrediction.supportLabel') }}</span>
              <strong class="is-pos">{{ dataPoints[0]?.lowerBound != null ? Number(dataPoints[0].lowerBound).toFixed(2) : '—' }} {{ t('marketPrediction.statPriceUnit') }}</strong>
            </div>
            <div class="strat-item">
              <span class="strat-label">{{ t('marketPrediction.resistanceLabel') }}</span>
              <strong class="is-neg">{{ dataPoints[0]?.upperBound != null ? Number(dataPoints[0].upperBound).toFixed(2) : '—' }} {{ t('marketPrediction.statPriceUnit') }}</strong>
            </div>
            <div class="strat-item">
              <span class="strat-label">{{ t('marketPrediction.windowLabel') }}</span>
              <span class="strat-window">{{ t('marketPrediction.windowValue') }}</span>
            </div>
          </div>

          <!-- 建议挂单价区间：来源是 ML 的 80% 置信带（最近预测日），不重算区间 -->
          <div class="order-suggestion" data-testid="market-order-suggestion">
            <div class="order-suggestion__head">
              <span class="order-suggestion__title">{{ t('marketPrediction.orderSuggestTitle') }}</span>
              <span class="order-suggestion__head-right">
                <AiSourceBadge
                  :source="suggestionSource"
                  :reason="suggestionSource === 'insufficient_data' ? t('marketPrediction.orderSuggestUnavailable') : null"
                />
                <el-tag size="small" effect="plain" type="info">{{ t('marketPrediction.orderSuggestBand') }}</el-tag>
              </span>
            </div>
            <template v-if="suggestion">
              <div class="order-suggestion__grid">
                <div class="order-suggestion__cell">
                  <span class="order-suggestion__label">{{ t('marketPrediction.orderSuggestLow') }}</span>
                  <strong class="order-suggestion__value">{{ suggestion.low.toFixed(2) }}</strong>
                </div>
                <div class="order-suggestion__cell">
                  <span class="order-suggestion__label">{{ t('marketPrediction.orderSuggestMid') }}</span>
                  <strong class="order-suggestion__value order-suggestion__value--mid">{{ suggestion.mid.toFixed(2) }}</strong>
                </div>
                <div class="order-suggestion__cell">
                  <span class="order-suggestion__label">{{ t('marketPrediction.orderSuggestHigh') }}</span>
                  <strong class="order-suggestion__value">{{ suggestion.high.toFixed(2) }}</strong>
                </div>
              </div>
              <p class="order-suggestion__unit">{{ t('marketPrediction.statPriceUnit') }}</p>
              <p class="order-suggestion__limit">
                {{ t('marketPrediction.orderSuggestLimit', { min: ORDER_PRICE_MIN, max: ORDER_PRICE_MAX }) }}
              </p>
              <p v-if="suggestion.clamped" class="order-suggestion__clamped" data-testid="order-suggestion-clamped">
                {{ t('marketPrediction.orderSuggestClamped', { min: ORDER_PRICE_MIN, max: ORDER_PRICE_MAX }) }}
              </p>
            </template>
            <p v-else class="order-suggestion__unavailable" data-testid="order-suggestion-unavailable">
              {{ t('marketPrediction.orderSuggestUnavailable') }}
            </p>
            <!-- 三态是叠加信息：原始模型版本继续展示，审计才能追问「具体哪个模型」 -->
            <p v-if="forecastResponse?.modelVersion" class="order-suggestion__version">
              {{ t('marketPrediction.modelVersionLabel', { version: forecastResponse.modelVersion }) }}
            </p>
          </div>

          <div class="strategy-actions">
            <el-button type="primary" size="default" :icon="Promotion" @click="goToTrading">
              {{ t('marketPrediction.btnGoToTrading') }}
            </el-button>
            <el-button
              size="default"
              :disabled="!suggestion"
              data-testid="market-order-with-suggestion"
              @click="goToTradingWithSuggestion"
            >
              {{ t('marketPrediction.btnOrderWithSuggestion') }}
            </el-button>
          </div>
        </div>
      </DataPanel>
    </div>
  </section>
</template>

<style scoped>
.market-prediction-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.panel-pad {
  padding: var(--space-4);
}

.panel-desc {
  margin: 0 0 var(--space-4);
  font-size: var(--fs-sub);
  line-height: 1.6;
  color: var(--pen-muted);
}

.horizon-row {
  min-width: 0;
}

/* ---------- 平台新注册用户（统计事实，独立于模型指标卡） ---------- */
.new-user-metric {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  padding: 13px 15px;
  margin-bottom: var(--space-5);
  background: var(--pen-surface);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

.new-user-metric__top {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-2);
}

.new-user-metric__label {
  font-size: var(--fs-caption);
  font-weight: 500;
  line-height: 1.4;
  color: var(--pen-faint);
}

.new-user-metric__unit {
  font-size: 11px;
  color: var(--pen-faint);
  flex-shrink: 0;
}

.new-user-metric__valrow {
  display: flex;
  align-items: baseline;
  gap: var(--space-1-5);
}

.new-user-metric__value {
  font-size: var(--fs-stat);
  font-weight: 500;
  line-height: 1.2;
  letter-spacing: -0.02em;
  color: var(--pen-ink);
  font-variant-numeric: tabular-nums;
}

.new-user-metric__unavailable {
  margin: 0;
  font-size: 11px;
  line-height: 1.5;
  color: var(--pen-muted);
}

.new-user-metric__hint {
  margin: 0;
  font-size: 11px;
  line-height: 1.5;
  color: var(--pen-faint);
}

/* ---------- 图表区 ---------- */
.chart-wrap {
  padding: var(--space-4);
}

.chart-box {
  width: 100%;
  height: 440px;
}

.chart-empty {
  min-height: 420px;
  display: flex;
  align-items: center;
}

/* ---------- 情景推演沙盘 ---------- */
.sandbox-grid {
  display: grid;
  grid-template-columns: minmax(0, 7fr) minmax(0, 5fr);
  gap: var(--space-6);
}

.slider-group {
  display: flex;
  flex-direction: column;
  gap: var(--space-6);
}

.slider-item {
  display: flex;
  flex-direction: column;
}

.slider-label-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: var(--fs-body);
  font-weight: 500;
  color: var(--pen-muted);
  margin-bottom: var(--space-1);
}

.slider-label {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1);
}

.slider-val {
  font-weight: 500;
  font-size: var(--fs-body);
  font-variant-numeric: tabular-nums;
}

.slider-val.is-pos {
  color: var(--pen-success);
}

.slider-val.is-neg {
  color: var(--pen-danger);
}

.slider-val.is-neu {
  color: var(--pen-faint);
}

.sandbox-result-box {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.sim-price-card {
  background: var(--pen-raised);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  padding: var(--space-3) var(--space-4);
}

.sim-price-label {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
  margin-bottom: var(--space-1);
}

.sim-price-row {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  margin-bottom: var(--space-1);
}

.sim-price-num {
  font-size: var(--fs-stat);
  font-weight: 500;
  color: var(--pen-ink);
  line-height: 1.2;
  letter-spacing: -0.02em;
  font-variant-numeric: tabular-nums;
}

.sim-price-unit {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.sim-contrast-tip {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.sim-insight-card {
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius-card);
  border: 1px solid var(--pen-border);
  background: var(--pen-surface);
  flex: 1;
  display: flex;
  flex-direction: column;
  justify-content: center;
}

.sim-insight-card--danger {
  background: var(--pen-danger-soft);
  border-color: var(--pen-danger-soft);
}

.sim-insight-card--success {
  background: var(--pen-success-soft);
  border-color: var(--pen-success-soft);
}

.sim-insight-card--info {
  background: var(--pen-note-bg);
  border-color: var(--pen-note-bd);
}

.sim-insight-title {
  font-size: var(--fs-body);
  color: var(--pen-ink);
  margin-bottom: var(--space-1-5);
  display: block;
}

.sim-insight-body {
  font-size: var(--fs-sub);
  color: var(--pen-muted);
  line-height: 1.6;
  margin: 0;
}

/* ---------- XAI / 决策建议 ---------- */
.analysis-row {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-3);
}

.xai-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.xai-item {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
}

.xai-label-row {
  display: flex;
  justify-content: space-between;
  font-size: var(--fs-body);
}

.xai-name {
  color: var(--pen-muted);
  font-weight: 500;
}

.xai-weight {
  color: var(--pen-faint);
  font-size: var(--fs-caption);
}

.xai-tip {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.strategy-banner {
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius-card);
  margin-bottom: var(--space-3);
  background: var(--pen-success-soft);
  border: 1px solid var(--pen-success-soft);
}

.strategy-banner--danger {
  background: var(--pen-danger-soft);
  border-color: var(--pen-danger-soft);
}

.strategy-banner--warning {
  background: var(--pen-warning-soft);
  border-color: var(--pen-warning-soft);
}

.strategy-badge {
  font-size: var(--fs-caption);
  font-weight: 500;
  letter-spacing: 0.04em;
  text-transform: uppercase;
  color: var(--pen-faint);
  margin-bottom: var(--space-1);
}

.strategy-headline {
  font-size: var(--fs-body);
  color: var(--pen-ink);
  display: block;
  margin-bottom: var(--space-1);
}

.strategy-detail {
  font-size: var(--fs-sub);
  color: var(--pen-muted);
  line-height: 1.6;
  margin: 0;
}

.strategy-metrics-box {
  background: var(--pen-raised);
  border-radius: var(--radius-card);
  border: 1px solid var(--pen-border);
  padding: var(--space-3) var(--space-4);
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  font-size: var(--fs-body);
}

.strat-item {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.strat-label {
  color: var(--pen-muted);
}

.strat-item .is-pos {
  color: var(--pen-success);
}

.strat-item .is-neg {
  color: var(--pen-danger);
}

.strat-window {
  color: var(--pen-muted);
  font-weight: 500;
}

.strategy-actions {
  margin-top: var(--space-5);
  display: flex;
  justify-content: flex-end;
  gap: var(--space-2);
}

/* ---------- 建议挂单价区间 ---------- */
.order-suggestion {
  margin-top: var(--space-3);
  padding: var(--space-3) var(--space-4);
  background: var(--pen-surface);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

.order-suggestion__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  margin-bottom: var(--space-2-5);
}

.order-suggestion__title {
  font-size: var(--fs-body);
  font-weight: 500;
  color: var(--pen-ink);
}

.order-suggestion__grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--space-3);
}

.order-suggestion__cell {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
}

.order-suggestion__label {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.order-suggestion__value {
  font-size: var(--fs-stat);
  font-weight: 500;
  color: var(--pen-ink);
  line-height: 1.2;
  font-variant-numeric: tabular-nums;
}

.order-suggestion__value--mid {
  color: var(--color-chart-1);
}

.order-suggestion__head-right {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}

.order-suggestion__version {
  margin: var(--space-1-5) 0 0;
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.order-suggestion__unit,
.order-suggestion__limit,
.order-suggestion__clamped,
.order-suggestion__unavailable {
  margin: var(--space-1-5) 0 0;
  font-size: var(--fs-caption);
  color: var(--pen-faint);
  line-height: 1.5;
}

.order-suggestion__clamped {
  color: var(--pen-warning, var(--pen-muted));
}

.order-suggestion__unavailable {
  margin-top: 0;
  color: var(--pen-muted);
}

@media (max-width: 1024px) {
  .sandbox-grid,
  .analysis-row {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 768px) {
  .market-prediction-page {
    gap: var(--space-3);
  }

  .chart-box {
    height: 320px;
  }
}
</style>
