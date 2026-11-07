import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ref } from 'vue'

const mockPush = vi.fn()

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<Record<string, unknown>>()
  return {
    ...actual,
    useRouter: vi.fn(() => ({ push: mockPush })),
  }
})

// t 只回键名，但带参数时把参数值拼在键名后：这样「近 {days} 天」这类
// 带插值的文案在 DOM 里仍能断言到数字（否则窗口天数不可见）。
vi.mock('vue-i18n', () => ({
  useI18n: () => ({
    t: (key: string, params?: Record<string, unknown>) =>
      params ? `${key} ${Object.values(params).join(' ')}` : key,
    locale: ref('zh-CN'),
  }),
}))

vi.mock('../../api/marketPrediction', () => ({
  getMarketTrend: vi.fn(() => Promise.resolve({
    forecastDates: null,
    forecastPrices: null,
    lowerBound: null,
    upperBound: null,
    trend: 'up',
    modelVersion: '1.0.0',
  })),
  getMarketPrice: vi.fn(() => Promise.resolve({
    forecastDates: ['2026-05-22'],
    forecastPrices: [100],
    lowerBound: [95],
    upperBound: [105],
    trend: 'up',
    modelVersion: '1.0.0',
    newUserCount: 42,
    newUserWindowDays: 30,
  })),
  getSupplyDemand: vi.fn(() => Promise.resolve({
    forecastDates: ['2026-05-22'],
    forecastPrices: [100],
    lowerBound: [95],
    upperBound: [105],
    trend: 'flat',
    modelVersion: '1.0.0',
  })),
}))

vi.mock('../../utils/echarts', () => ({
  default: {
    init: vi.fn(() => ({
      setOption: vi.fn(),
      clear: vi.fn(),
      resize: vi.fn(),
      dispose: vi.fn(),
    })),
  },
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

import MarketPrediction from '../enterprise/MarketPrediction.vue'
import { getMarketPrice, getMarketTrend } from '../../api/marketPrediction'

const stubs = {
  'el-card': { template: '<div><slot /></div>' },
  'el-row': { template: '<div><slot /></div>' },
  'el-col': { template: '<div><slot /></div>' },
  'el-select': { template: '<select><slot /></select>', props: ['modelValue'] },
  'el-option': { template: '<option><slot /></option>', props: ['label', 'value'] },
  'el-button': {
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
    props: ['disabled', 'type', 'size', 'icon', 'link'],
    emits: ['click'],
  },
  'el-tag': { template: '<span><slot /></span>' },
  'el-empty': { template: '<div class="el-empty">{{ description }}</div>', props: ['description'] },
  'el-slider': { template: '<div></div>', props: ['modelValue', 'min', 'max', 'step', 'marks'] },
  'el-icon': { template: '<i><slot /></i>' },
}

function mountComponent() {
  return mount(MarketPrediction, {
    global: {
      plugins: [createPinia()],
      stubs,
    },
  })
}

const modelForecast = {
  forecastDates: ['2026-05-22', '2026-05-23'],
  forecastPrices: [88.5, 89.1],
  lowerBound: [80.2, 81.0],
  upperBound: [96.8, 97.4],
  trend: 'up',
  modelVersion: '1.0.0',
}

describe('MarketPrediction.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
    // clearAllMocks 不清实现：把 getMarketPrice 复位到默认模型响应，避免
    // 上一用例的 mockResolvedValueOnce 队列与 debounce watcher 串场
    vi.mocked(getMarketPrice).mockResolvedValue({
      forecastDates: ['2026-05-22'],
      forecastPrices: [100],
      lowerBound: [95],
      upperBound: [105],
      trend: 'up',
      modelVersion: '1.0.0',
      newUserCount: 42,
      newUserWindowDays: 30,
    } as never)
  })

  it('renders without crashing when forecast arrays are null', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    expect(getMarketTrend).toHaveBeenCalled()
    expect(wrapper.exists()).toBe(true)
    wrapper.unmount()
  })

  it('renders the suggested low / mid / high from the model series at index 0', async () => {
    vi.mocked(getMarketPrice).mockResolvedValueOnce(modelForecast as never)
    const wrapper = mountComponent()
    await flushPromises()
    // 切到价格预测，触发 getMarketPrice
    ;(wrapper.vm as any).predictionType = 'price'
    ;(wrapper.vm as any).fetchForecast()
    await flushPromises()

    const card = wrapper.find('[data-testid="market-order-suggestion"]')
    expect(card.exists()).toBe(true)
    const text = card.text()
    expect(text).toContain('80.20')
    expect(text).toContain('88.50')
    expect(text).toContain('96.80')
    wrapper.unmount()
  })

  it('hides the range and disables the order button for degraded forecasts', async () => {
    vi.mocked(getMarketPrice).mockResolvedValueOnce({
      ...modelForecast,
      modelVersion: 'fallback',
    } as never)
    const wrapper = mountComponent()
    await flushPromises()
    ;(wrapper.vm as any).predictionType = 'price'
    ;(wrapper.vm as any).fetchForecast()
    await flushPromises()

    expect(wrapper.find('[data-testid="order-suggestion-unavailable"]').exists()).toBe(true)
    const btn = wrapper.find('[data-testid="market-order-with-suggestion"]')
    expect(btn.exists()).toBe(true)
    expect(btn.attributes('disabled')).toBeDefined()

    await btn.trigger('click')
    expect(mockPush).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('pushes the suggested mid price as a string query when ordering', async () => {
    vi.mocked(getMarketPrice).mockResolvedValueOnce(modelForecast as never)
    const wrapper = mountComponent()
    await flushPromises()
    ;(wrapper.vm as any).predictionType = 'price'
    ;(wrapper.vm as any).fetchForecast()
    await flushPromises()

    await wrapper.find('[data-testid="market-order-with-suggestion"]').trigger('click')

    expect(mockPush).toHaveBeenCalledWith({
      path: '/enterprise/trading/market',
      query: { price: '88.5' },
    })
    wrapper.unmount()
  })

  it('labels the suggestion with insufficient_data on a degraded forecast, and shows no price', async () => {
    // 用 mockResolvedValue 而非 Once：切类型会触发防抖 watcher 再取一次，
    // Once 队列会被那次取数消耗掉，断言随后读到 beforeEach 的默认响应。
    vi.mocked(getMarketPrice).mockResolvedValue({
      ...modelForecast,
      modelVersion: 'fallback',
    } as never)
    const wrapper = mountComponent()
    await flushPromises()
    ;(wrapper.vm as any).predictionType = 'price'
    ;(wrapper.vm as any).fetchForecast()
    await flushPromises()

    const card = wrapper.find('[data-testid="market-order-suggestion"]')
    const badge = card.find('[data-testid="ai-source-badge"]')
    expect(badge.attributes('data-source')).toBe('insufficient_data')
    // 不足态不渲染任何价格数值（中值 88.5 / 下限 80.2 / 上限 96.8 都不该出现）
    expect(card.text()).not.toContain('88.50')
    expect(card.text()).not.toContain('80.20')
    expect(card.text()).not.toContain('96.80')
    wrapper.unmount()
  })

  it('labels the suggestion as model on a normal forecast and keeps the raw modelVersion visible', async () => {
    vi.mocked(getMarketPrice).mockResolvedValue(modelForecast as never)
    const wrapper = mountComponent()
    await flushPromises()
    ;(wrapper.vm as any).predictionType = 'price'
    ;(wrapper.vm as any).fetchForecast()
    await flushPromises()

    const card = wrapper.find('[data-testid="market-order-suggestion"]')
    expect(
      card.find('[data-testid="ai-source-badge"]').attributes('data-source'),
    ).toBe('model')
    // 三态是叠加信息：原始版本行仍必须渲染。
    // 本文件的 t mock 只回键名、不做插值，因此「版本行在 DOM 里」用键名断言，
    // 「版本值确实是原始字段」用组件状态断言。
    expect(card.text()).toContain('marketPrediction.modelVersionLabel')
    expect((wrapper.vm as any).forecastResponse.modelVersion).toBe('1.0.0')
    wrapper.unmount()
  })

  it('shows the clamp notice when the suggestion was clamped to the platform limit', async () => {
    vi.mocked(getMarketPrice).mockResolvedValueOnce({
      ...modelForecast,
      forecastPrices: [900],
      lowerBound: [0.4],
      upperBound: [1200],
    } as never)
    const wrapper = mountComponent()
    await flushPromises()
    ;(wrapper.vm as any).predictionType = 'price'
    ;(wrapper.vm as any).fetchForecast()
    await flushPromises()

    expect(wrapper.find('[data-testid="order-suggestion-clamped"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('shows dashes instead of fabricated spot price / R² / architecture when no forecast exists', async () => {
    // 历史实现写死现货 58.20、R² 91.2、架构 Prophet + XGBoost，无数据时照样展示，
    // 把常量伪装成实时指标。降级响应下这些位必须是「—」或真实 modelVersion。
    vi.mocked(getMarketPrice).mockResolvedValue({
      forecastDates: [],
      forecastPrices: [],
      lowerBound: [],
      upperBound: [],
      trend: null,
      modelVersion: 'degraded',
    } as never)

    const wrapper = mountComponent()
    await flushPromises()
    ;(wrapper.vm as any).predictionType = 'price'
    ;(wrapper.vm as any).fetchForecast()
    await flushPromises()

    const text = wrapper.text()
    expect(text).not.toContain('58.20')
    expect(text).not.toContain('91.2')
    expect(text).not.toContain('XGBoost')
    expect(text).toContain('—')
    wrapper.unmount()
  })

  it('renders new-user metric as a statistic card', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    // 首屏走 trend（无该字段）；切到价格预测拿到带 newUserCount 的响应
    ;(wrapper.vm as any).predictionType = 'price'
    ;(wrapper.vm as any).fetchForecast()
    await flushPromises()

    const card = wrapper.find('[data-testid="new-user-metric"]')
    expect(card.exists()).toBe(true)
    const text = card.text()
    // 42 是来自注册记录的统计值；30 是窗口天数（含在单位文案里）
    expect(text).toContain('42')
    expect(text).toContain('30')
    expect(text).toContain('marketPrediction.newUserMetricHint')
    // 统计事实不得伪装成模型/规则结论 —— 卡片内不得出现来源徽标
    expect(card.find('.ai-source-badge').exists()).toBe(false)
    expect(card.find('[data-testid="ai-source-badge"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('shows unavailable when newUserCount is null', async () => {
    vi.mocked(getMarketPrice).mockResolvedValue({
      forecastDates: ['2026-05-22'],
      forecastPrices: [100],
      lowerBound: [95],
      upperBound: [105],
      trend: 'up',
      modelVersion: '1.0.0',
      newUserCount: null,
      newUserWindowDays: 30,
    } as never)

    const wrapper = mountComponent()
    await flushPromises()
    ;(wrapper.vm as any).predictionType = 'price'
    ;(wrapper.vm as any).fetchForecast()
    await flushPromises()

    const card = wrapper.find('[data-testid="new-user-metric"]')
    expect(card.exists()).toBe(true)
    expect(card.find('[data-testid="new-user-metric-unavailable"]').text())
      .toContain('marketPrediction.newUserMetricUnavailable')
    // 「不可用」绝不能被抹平成「0 人注册」
    expect(card.find('.new-user-metric__value').text()).toBe('—')
    wrapper.unmount()
  })
})
