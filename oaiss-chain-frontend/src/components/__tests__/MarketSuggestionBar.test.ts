import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, join } from 'node:path'

import MarketSuggestionBar from '../MarketSuggestionBar.vue'
import type { OrderSuggestion } from '../../utils/aiOrderSuggestion'

/** 可用建议：与 `deriveOrderSuggestion` 的返回形状一致 */
const availableSuggestion: OrderSuggestion = {
  low: 80.2,
  mid: 88.5,
  high: 96.8,
  clamped: false,
  source: 'model',
}

const stubs = {
  'el-icon': { template: '<i><slot /></i>' },
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type', 'size', 'effect'] },
  'el-button': {
    template: '<button :disabled="disabled" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'size', 'disabled'],
    emits: ['click'],
  },
}

function mountBar(props: Record<string, unknown>) {
  return mount(MarketSuggestionBar, {
    props: props as never,
    global: { stubs },
  })
}

/** 读本组件源码：用于「不得写死参考价」的回归锁 */
function sourceOf(relative: string): string {
  const here = dirname(fileURLToPath(import.meta.url))
  return readFileSync(join(here, relative), 'utf8')
}

describe('MarketSuggestionBar.vue（建议挂单价提示条）', () => {
  it('可用时渲染建议区间 low–high 与中值 mid', () => {
    const wrapper = mountBar({
      suggestion: availableSuggestion,
      source: 'model',
      forecastDate: '2026-05-22',
    })

    const bar = wrapper.find('[data-testid="market-suggestion-bar"]')
    expect(bar.exists()).toBe(true)

    const range = wrapper.find('[data-testid="market-suggestion-range"]').text()
    expect(range).toContain('80.20')
    expect(range).toContain('96.80')
    expect(range).toContain('88.50')
    // 预测日一并展示，便于用户知道区间对应哪一天
    expect(bar.text()).toContain('2026-05-22')

    wrapper.unmount()
  })

  it('「采用建议价」按钮可用，点击向父组件 emit apply（不自带任何参数）', async () => {
    const wrapper = mountBar({ suggestion: availableSuggestion, source: 'model' })

    const btn = wrapper.find('[data-testid="market-suggestion-apply"]')
    expect(btn.attributes('disabled')).toBeUndefined()

    await btn.trigger('click')

    // 无参数：父组件负责写 formModel.price，组件不碰父状态
    expect(wrapper.emitted('apply')).toHaveLength(1)
    expect(wrapper.emitted('apply')![0]).toEqual([])

    wrapper.unmount()
  })

  it('insufficient-data（suggestion 为 null）时渲染「暂无建议」并禁用按钮', () => {
    const wrapper = mountBar({
      suggestion: null,
      source: 'insufficient_data',
      reason: 'current forecast insufficient',
    })

    const unavailable = wrapper.find('[data-testid="market-suggestion-unavailable"]')
    expect(unavailable.exists()).toBe(true)
    expect(unavailable.text()).toContain('暂无建议')

    // 不得出现任何价格数字（判据 3：不可用时绝不回落常量或显示 0 / —）
    const barText = wrapper.find('[data-testid="market-suggestion-bar"]').text()
    expect(barText).not.toMatch(/\d+\.\d{2}/)
    expect(barText).not.toContain('—')
    expect(barText).not.toContain('0')

    const btn = wrapper.find('[data-testid="market-suggestion-apply"]')
    expect(btn.attributes('disabled')).toBeDefined()

    wrapper.unmount()
  })

  it('degraded 响应同样不渲染区间（判定交给 deriveOrderSuggestion，组件只认 null）', async () => {
    const wrapper = mountBar({ suggestion: null, source: 'insufficient_data' })

    expect(wrapper.find('[data-testid="market-suggestion-range"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="market-suggestion-unavailable"]').exists()).toBe(true)

    // 即使强制点击也不 emit
    await wrapper.find('[data-testid="market-suggestion-apply"]').trigger('click')
    expect(wrapper.emitted('apply')).toBeUndefined()

    wrapper.unmount()
  })

  it('loading 期间不显示「暂无建议」（避免把"还没取到"说成"数据不足"）', () => {
    const wrapper = mountBar({ suggestion: null, loading: true, source: 'insufficient_data' })

    expect(wrapper.find('[data-testid="market-suggestion-unavailable"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="market-suggestion-range"]').exists()).toBe(false)
    // 但仍不可点
    expect(
      wrapper.find('[data-testid="market-suggestion-apply"]').attributes('disabled'),
    ).toBeDefined()

    wrapper.unmount()
  })

  it('纯展示组件：源码中不出现任何取数调用（getMarketPrice / axios / request）', () => {
    const src = sourceOf('../MarketSuggestionBar.vue')

    expect(src).not.toContain('getMarketPrice')
    expect(src).not.toContain('getMarketTrend')
    expect(src).not.toContain('getSupplyDemand')
    expect(src).not.toMatch(/from ['"]\.\.\/api\//)
    expect(src).not.toMatch(/\baxios\b/)
  })

  it('源码不含已废弃的写死参考价（回归锁；字面量在测试里拼接构造，避免自失效）', () => {
    const src = sourceOf('../MarketSuggestionBar.vue')

    // 该字面量必须由两段拼接：整串写出会让本测试文件自身命中自己的搜索
    const deprecatedPrice = '58' + '.20'
    expect(src).not.toContain(deprecatedPrice)
    expect(src).not.toContain('58' + '.2')

    // 也不得在源码里留数字型初值（如 const price = ref('58.20')）
    expect(src).not.toMatch(/ref\(\s*['"`]\d/)
  })
})
