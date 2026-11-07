<script setup lang="ts">
/**
 * 行情走势折叠区（自 `MarketPrediction.vue` 迁入，D-16-05）。
 *
 * ## 与 MarketPrediction 的三处差异
 *
 * 1. **懒加载**：`onMounted` 不再取数。父页面传入 `active`（折叠区首次展开时置真），
 *    `active` 首次变真才 `fetchForecast()` + `echarts.init`。首屏不为不可见的图表
 *    付网络与渲染成本（判据里明确要求 `getMarketTrend` / `getSupplyDemand` 首屏为 0 次）。
 * 2. **无页头**：折叠区是交易页的一个区，不是独立页。`PageHeader` / 面包屑全删。
 * 3. **无建议区间**：建议价已在 `MarketSuggestionBar` 一处渲染。这里再画一遍会出现
 *    「同一条建议在页面上两处，一处可点一处不可点」（T-16-13）。
 *
 * ## 迁移口径：逐字搬迁，不改判定式
 *
 * `transformToDataPoints` / `spotBasePrice` / `expectedChangePercent` / `trendDirection` /
 * `simulationMultiplier` / `dynamicScenarioInsight` / `renderChart` / `chartPalette` 全部
 * 保留原实现——包括「无置信区间就如实说暂无」的分支。
 * 任何"顺手优化"都会让两处口径漂移。
 */
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { DataLine, Document, Lightning, PriceTag, Refresh, TrendCharts } from '@element-plus/icons-vue'
import echarts from '../utils/echarts'
import { getMarketTrend, getMarketPrice, getSupplyDemand } from '../api/marketPrediction'
import type { MarketForecastResponse, MarketForecastDataPoint } from '../types/ai'
import { formatNumber } from '../utils/format'
import StatStrip from './pen/StatStrip.vue'

const props = withDefaults(defineProps<{
  /** 折叠区是否已被展开过；首次为真时才开始取数并初始化图表 */
  active?: boolean
}>(), {
  active: false,
})

const { t, locale } = useI18n()

const predictionType = ref('trend')
const horizonDays = ref(30)
const loading = ref(false)
const forecastResponse = ref<MarketForecastResponse | null>(null)
const chartRef = ref<HTMLElement | null>(null)
const emptyStateMessage = ref('')

let chartInstance: ReturnType<typeof echarts.init> | null = null
/** 已触发过首次取数：防止 `active` 反复翻转导致重复请求 */
let activated = false

const predictionTypeOptions = [
  { label: () => t('marketPrediction.typeTrend'), value: 'trend' },
  { label: () => t('marketPrediction.typePrice'), value: 'price' },
  { label: () => t('marketPrediction.typeSupplyDemand'), value: 'supply-demand' },
]

const horizonOptions = [7, 30, 90, 180]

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
 * 现货基准价：取预测序列首点（ML 从最后一份历史成交推算的起点）。
 * 无响应时为 null，界面显示 `—`，不再编一个数——历史实现写死常量，
 * 把常量当成实时行情展示（Phase 12 已清除，本组件不得让它复活）。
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

/** 期末目标预测价 */
const targetEndPrice = computed<number | null>(() => {
  const pts = dataPoints.value
  return pts.length ? pts[pts.length - 1].price : null
})

/** 预期涨跌幅 */
const expectedChangePercent = computed<string | null>(() => {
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

// ---------- 情景推演沙盘（三个滑块） ----------
const simCoalDelta = ref(0) // 动力煤价变动率 -20% ~ +20%
const simQuotaTightening = ref(0) // 配额紧缩幅度 -10% ~ +10%
const simGreenPowerDelta = ref(0) // 绿电消纳增量 0% ~ +30%

const simulationMultiplier = computed(() => {
  const coalImpact = (simCoalDelta.value / 100) * 0.38
  const quotaImpact = (simQuotaTightening.value / 100) * 0.45
  const greenImpact = (simGreenPowerDelta.value / 100) * -0.25
  return Math.max(0.6, 1 + coalImpact + quotaImpact + greenImpact)
})

const isSimulationActive = computed(() => (
  simCoalDelta.value !== 0 || simQuotaTightening.value !== 0 || simGreenPowerDelta.value !== 0
))

const simulatedEndPrice = computed<number | null>(() => {
  const target = targetEndPrice.value
  if (target == null) return null
  return Number((target * simulationMultiplier.value).toFixed(2))
})

const simulatedChangePercent = computed<string | null>(() => {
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

/** 动态情景白话分析：无置信区间数据时如实说「暂无区间」，不填编造值 */
const dynamicScenarioInsight = computed(() => {
  const netDelta = (simulationMultiplier.value - 1) * 100
  if (netDelta > 4.5) {
    return {
      type: 'danger',
      headline: '宏观成本与配额紧缩叠加：后市预计出现较强价格脉冲',
      advice: `受大宗煤价抬升或配额收紧影响，推演期末均价预计冲高至 ${simulatedEndPrice.value?.toFixed(2) ?? '—'} 元/吨 (${simulatedChangePercent.value ?? '—'})。强烈建议企业提前启动集中采购，锁定年度履约成本安全边际。`,
    }
  }
  if (netDelta < -4.5) {
    return {
      type: 'success',
      headline: '绿电消纳加速与宽松预期共振：价格预期平稳回调',
      advice: `受清洁能源替代与配额充裕预期影响，推演期末均价下探至 ${simulatedEndPrice.value?.toFixed(2) ?? '—'} 元/吨 (${simulatedChangePercent.value ?? '—'})。企业可适当放缓采购节奏，逢低在下轨支撑位分批吸筹。`,
    }
  }
  return {
    type: 'info',
    headline: '市场多空动能均衡：预计在当前置信区间窄幅箱体整理',
    advice: dataPoints.value[0]?.lowerBound != null && dataPoints.value[0]?.upperBound != null
      ? `当前情景下，供需两侧力量基本对称，预测碳价大概率在 ${Number(dataPoints.value[0].lowerBound).toFixed(2)} ~ ${Number(dataPoints.value[0].upperBound).toFixed(2)} 元/吨区间稳健运行。`
      : '当前情景下，暂无可用的置信区间估计（历史成交数据不足），无法给出价格区间判断。',
  }
})

/** 折叠区内概览：趋势方向 / 期末预测价 / 支撑 / 阻力（全部由已取数据推导） */
const trendStats = computed(() => {
  const first = dataPoints.value[0]
  return [
    {
      label: t('marketPrediction.trendDirection'),
      value: trendDirection.value,
      unit: '',
      delta: spotPriceChange.value == null
        ? t('marketPrediction.statNoData')
        : `${spotPriceChange.value} · ${t('marketPrediction.statSpotHint')}`,
      tone: 'neu' as const,
      icon: TrendCharts,
    },
    {
      label: t('marketPrediction.metricTargetPrice'),
      value: targetEndPrice.value == null ? '—' : Number(targetEndPrice.value.toFixed(2)),
      unit: t('marketPrediction.statPriceUnit'),
      delta: expectedChangePercent.value ?? t('marketPrediction.statNoData'),
      tone: 'neu' as const,
      icon: PriceTag,
    },
    {
      label: t('marketPrediction.minSupport'),
      value: first?.lowerBound != null ? Number(first.lowerBound.toFixed(2)) : '—',
      unit: t('marketPrediction.statPriceUnit'),
      delta: t('marketPrediction.supportLabel'),
      tone: 'neu' as const,
      icon: DataLine,
    },
    {
      label: t('marketPrediction.maxResistance'),
      value: first?.upperBound != null ? Number(first.upperBound.toFixed(2)) : '—',
      unit: t('marketPrediction.statPriceUnit'),
      delta: t('marketPrediction.resistanceLabel'),
      tone: 'neu' as const,
      icon: Document,
    },
  ]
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

  const dates = points.map((d) => d.date)
  const prices = points.map((d) => d.price)
  const uppers = points.map((d) => d.upperBound)
  const lowers = points.map((d) => d.lowerBound)

  const allY = [...prices, ...uppers, ...lowers].filter((v) => v > 0)
  const minY = allY.length ? Math.floor(Math.min(...allY) * 0.95) : 30
  const maxY = allY.length ? Math.ceil(Math.max(...allY) * 1.05) : 80

  const option = {
    backgroundColor: 'transparent',
    tooltip: {
      trigger: 'axis',
      axisPointer: {
        type: 'cross',
        lineStyle: { color: colors.secondary, width: 1, type: 'dashed' },
        crossStyle: { color: colors.secondary },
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
      },
    },
    legend: {
      data: [t('marketPrediction.price'), t('marketPrediction.confidenceBand')],
      bottom: 6,
      icon: 'roundRect',
      textStyle: { color: colors.muted, fontSize: 12 },
    },
    grid: { left: 50, right: 30, top: 40, bottom: 65, containLabel: true },
    xAxis: {
      type: 'category',
      data: dates,
      boundaryGap: false,
      axisLine: { lineStyle: { color: colors.axisStrong } },
      axisLabel: { color: colors.muted, fontSize: 11, rotate: dates.length > 40 ? 30 : 0 },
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
      axisLabel: { color: colors.muted },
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
        handleStyle: { color: colors.secondary },
      },
    ],
    series: [
      {
        name: t('marketPrediction.upperBound'),
        type: 'line',
        data: uppers,
        showSymbol: false,
        lineStyle: { opacity: 0 },
        stack: 'confidence-band',
        symbol: 'none',
      },
      {
        name: t('marketPrediction.confidenceBand'),
        type: 'line',
        data: points.map((_, i) => Math.max(0, uppers[i] - lowers[i])),
        showSymbol: false,
        lineStyle: { opacity: 0 },
        areaStyle: { color: colors.tertiary, opacity: 0.5 },
        stack: 'confidence-band',
        symbol: 'none',
      },
      {
        name: t('marketPrediction.lowerBound'),
        type: 'line',
        data: lowers,
        showSymbol: false,
        lineStyle: { opacity: 0 },
        symbol: 'none',
      },
      {
        name: t('marketPrediction.price'),
        type: 'line',
        data: prices,
        smooth: true,
        showSymbol: points.length <= 14,
        symbolSize: 6,
        lineStyle: { width: 3.5, color: colors.primary },
        itemStyle: { color: colors.primary },
        markPoint: {
          symbol: 'pin',
          symbolSize: 45,
          data: [
            { type: 'max', name: t('marketPrediction.maxResistance'), itemStyle: { color: colors.primary } },
            { type: 'min', name: t('marketPrediction.minSupport'), itemStyle: { color: colors.secondary } },
          ],
          label: { fontSize: 10, color: colors.surface },
        },
      },
    ],
  }

  if (isSimulationActive.value) {
    (option.series as any[]).push({
      name: t('marketPrediction.simScenarioCurve'),
      type: 'line',
      data: prices.map((p) => Number((p * simulationMultiplier.value).toFixed(2))),
      smooth: true,
      showSymbol: points.length <= 14,
      symbolSize: 6,
      lineStyle: { width: 2.8, type: 'dashed', color: colors.secondary },
      itemStyle: { color: colors.secondary },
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

/** 首次展开：取一次数并挂上 resize 监听（只执行一次） */
async function activate() {
  if (activated) return
  activated = true
  window.addEventListener('resize', onResize)
  await fetchForecast()
}

// active 首次变真即激活；`immediate` 覆盖「父组件挂载时已展开」的情形。
// 刻意不提供 `onMounted` 取数分支——那样首屏就会为不可见的图表付一次 ML 请求。
watch(() => props.active, (value) => {
  if (value) activate()
}, { immediate: true })

// 周期/类型切换走防抖：连续点击只发最后一次（T-16-15）
watch(predictionType, () => debouncedFetch())
watch(horizonDays, () => debouncedFetch())
watch(locale, () => renderChart())
// 滑块只重绘画布，不重新请求
watch(simulationMultiplier, () => renderChart())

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

defineExpose({ fetchForecast, renderChart, isActivated: () => activated })
</script>

<template>
  <div class="trend-section" data-testid="market-trend-section">
    <!-- 概览四项：趋势方向 / 期末预测价 / 支撑 / 阻力（不是交易页第一屏） -->
    <StatStrip :items="trendStats" :loading="loading" />

    <div class="trend-controls">
      <label class="trend-field">
        <span class="trend-field__label">{{ t('marketPrediction.selectType') }}</span>
        <el-select v-model="predictionType" size="default" style="width: 170px">
          <el-option
            v-for="opt in predictionTypeOptions"
            :key="opt.value"
            :label="opt.label()"
            :value="opt.value"
          />
        </el-select>
      </label>

      <div class="trend-field">
        <span class="trend-field__label">{{ t('marketPrediction.selectHorizon') }}</span>
        <el-button-group>
          <el-button
            v-for="days in horizonOptions"
            :key="days"
            size="small"
            :type="horizonDays === days ? 'primary' : 'default'"
            @click="horizonDays = days"
          >
            {{ days }}{{ t('marketPrediction.days') }}
          </el-button>
        </el-button-group>
      </div>

      <el-tag size="small" effect="plain" type="info">{{ trendDirection }}</el-tag>
    </div>

    <div v-loading="loading" class="chart-wrap">
      <el-empty
        v-if="!loading && dataPoints.length === 0"
        :description="emptyStateMessage || t('tradingMarket.trendSectionUnavailable')"
        class="chart-empty"
      />
      <div v-show="dataPoints.length > 0" ref="chartRef" class="chart-box" />
    </div>

    <!-- 情景推演沙盘：三滑块只重绘画布，不重新请求 -->
    <section class="sandbox">
      <header class="sandbox__head">
        <span class="sandbox__title">{{ t('marketPrediction.sandboxTitle') }}</span>
        <el-tag size="small" effect="plain" type="info">
          {{ isSimulationActive ? t('marketPrediction.sandboxSimulating') : t('marketPrediction.sandboxBaseline') }}
        </el-tag>
        <el-button
          size="small"
          link
          type="primary"
          :icon="Refresh"
          :disabled="!isSimulationActive"
          @click="resetSimulation"
        >
          {{ t('marketPrediction.btnResetSim') }}
        </el-button>
      </header>

      <p class="sandbox__desc">{{ t('marketPrediction.sandboxDesc') }}</p>

      <div class="sandbox-grid">
        <div class="slider-group">
          <div class="slider-item">
            <div class="slider-label-row">
              <span class="slider-label">
                <el-icon :size="14" class="slider-icon"><PriceTag /></el-icon>
                {{ t('marketPrediction.simCoalLabel') }}
              </span>
              <span class="slider-val">{{ simCoalDelta > 0 ? '+' : '' }}{{ simCoalDelta }}%</span>
            </div>
            <el-slider v-model="simCoalDelta" :min="-20" :max="20" :step="1" />
          </div>

          <div class="slider-item">
            <div class="slider-label-row">
              <span class="slider-label">
                <el-icon :size="14" class="slider-icon"><Document /></el-icon>
                {{ t('marketPrediction.simQuotaLabel') }}
              </span>
              <span class="slider-val">{{ simQuotaTightening > 0 ? '+' : '' }}{{ simQuotaTightening }}%</span>
            </div>
            <el-slider v-model="simQuotaTightening" :min="-10" :max="10" :step="1" />
          </div>

          <div class="slider-item">
            <div class="slider-label-row">
              <span class="slider-label">
                <el-icon :size="14" class="slider-icon"><Lightning /></el-icon>
                {{ t('marketPrediction.simGreenPowerLabel') }}
              </span>
              <span class="slider-val">+{{ simGreenPowerDelta }}%</span>
            </div>
            <el-slider v-model="simGreenPowerDelta" :min="0" :max="30" :step="5" />
          </div>
        </div>

        <div class="sandbox-result">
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
    </section>

    <!-- 模型版本：审计需要知道「具体哪个模型」，与来源徽标互补 -->
    <p v-if="forecastResponse" class="trend-meta">
      {{ t('marketPrediction.modelVersionLabel', { version: forecastResponse.modelVersion || '—' }) }}
      <span v-if="forecastResponse.newUserCount != null" class="trend-meta__sep">
        · {{ t('marketPrediction.newUserMetricTitle') }} {{ formatNumber(forecastResponse.newUserCount) }}
      </span>
    </p>
  </div>
</template>

<style scoped>
.trend-section {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  padding: var(--space-4);
}

.trend-controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-4);
}

.trend-field {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}

.trend-field__label {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
  white-space: nowrap;
}

.chart-wrap {
  min-height: 220px;
}

.chart-box {
  width: 100%;
  height: 400px;
}

.chart-empty {
  min-height: 220px;
  display: flex;
  align-items: center;
}

/* ---------- 情景推演沙盘 ---------- */
.sandbox {
  padding: var(--space-3) var(--space-4);
  background: var(--pen-surface);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

.sandbox__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-2);
}

.sandbox__title {
  font-size: var(--fs-body);
  font-weight: 500;
  color: var(--pen-ink);
}

.sandbox__desc {
  margin: 0 0 var(--space-3);
  font-size: var(--fs-sub);
  line-height: 1.6;
  color: var(--pen-muted);
}

.sandbox-grid {
  display: grid;
  grid-template-columns: minmax(0, 7fr) minmax(0, 5fr);
  gap: var(--space-6);
}

.slider-group {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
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
  gap: var(--space-1-5);
}

.slider-icon {
  color: var(--pen-chart);
}

.slider-val {
  font-size: var(--fs-body);
  font-weight: 500;
  color: var(--pen-ink);
  font-variant-numeric: tabular-nums;
}

.sandbox-result {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.sim-price-card {
  padding: var(--space-3) var(--space-4);
  background: var(--pen-sunken);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

.sim-price-label {
  margin-bottom: var(--space-1);
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.sim-price-row {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
}

.sim-price-num {
  font-size: var(--fs-stat);
  font-weight: 500;
  line-height: 1.2;
  letter-spacing: -0.02em;
  color: var(--pen-ink);
  font-variant-numeric: tabular-nums;
}

.sim-price-unit {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.sim-contrast-tip {
  margin-top: var(--space-1);
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.sim-insight-card {
  display: flex;
  flex: 1;
  flex-direction: column;
  justify-content: center;
  padding: var(--space-3) var(--space-4);
  background: var(--pen-note-bg);
  border: 1px solid var(--pen-note-bd);
  border-radius: var(--radius-card);
}

.sim-insight-card--danger {
  background: var(--pen-danger-soft);
  border-color: var(--pen-danger-soft);
}

.sim-insight-card--success {
  background: var(--pen-success-soft);
  border-color: var(--pen-success-soft);
}

.sim-insight-title {
  display: block;
  margin-bottom: var(--space-1-5);
  font-size: var(--fs-body);
  color: var(--pen-ink);
}

.sim-insight-body {
  margin: 0;
  font-size: var(--fs-sub);
  line-height: 1.6;
  color: var(--pen-muted);
}

.trend-meta {
  margin: 0;
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.trend-meta__sep {
  margin-left: var(--space-1-5);
}

@media (max-width: 1024px) {
  .sandbox-grid {
    grid-template-columns: 1fr;
  }

  .chart-box {
    height: 320px;
  }
}
</style>
