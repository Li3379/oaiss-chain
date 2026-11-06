/**
 * 三态来源判定契约（RESEARCH `## Source Attribution Contract` 第 2 节）。
 *
 * 判定优先级写死在一个纯函数里：任一分支各自实现一份，必然出现
 * 「同一份 fallback 响应在 A 页标 model、在 B 页标 insufficient_data」的漂移
 * （T-12-12）。这八条用例就是防漂移的锁。
 */
import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'

vi.mock('vue-i18n', () => ({
  useI18n: () => ({ t: (key: string) => key }),
}))

import {
  DEGRADED_MODEL_VERSIONS,
  RULE_MODEL_LABELS,
  deriveAiSource,
  sourceFromVersion,
} from '../aiSource'
import AiSourceBadge from '../../components/AiSourceBadge.vue'

describe('deriveAiSource', () => {
  it('hasData=false 判为 insufficient_data，即使 modelVersion 是正常版本', () => {
    expect(deriveAiSource({ hasData: false, modelVersion: '1.0.0' })).toBe('insufficient_data')
  })

  it('trend=insufficient-data 判为 insufficient_data（HTTP 200 的空壳）', () => {
    expect(
      deriveAiSource({ hasData: true, modelVersion: '1.0.0', trend: 'insufficient-data' }),
    ).toBe('insufficient_data')
  })

  it('降级模型版本（fallback / unknown / N/A / 空）判为 insufficient_data', () => {
    for (const version of ['fallback', 'unknown', 'N/A', 'n/a', '', '  ', ' FallBack ']) {
      expect(deriveAiSource({ hasData: true, modelVersion: version })).toBe('insufficient_data')
    }
  })

  it('规则引擎标识判为 rule', () => {
    expect(deriveAiSource({ hasData: true, modelUsed: 'builtin-rule-engine' })).toBe('rule')
    expect(deriveAiSource({ hasData: true, modelUsed: 'DualCarbon-Optimizer-v1.0' })).toBe('rule')
    expect(deriveAiSource({ hasData: true, modelUsed: 'Builtin-Rule-Engine' })).toBe('rule')
  })

  it('真实模型且数据齐备判为 model', () => {
    expect(deriveAiSource({ hasData: true, modelUsed: 'qwen-plus' })).toBe('model')
  })

  it('全部字段未提供但 hasData=true 时判为 model——无降级证据就不臆造「不足」', () => {
    expect(deriveAiSource({ hasData: true })).toBe('model')
  })

  it('判定优先级：降级版本优先于 rule', () => {
    expect(
      deriveAiSource({ hasData: true, modelVersion: 'fallback', modelUsed: 'builtin-rule-engine' }),
    ).toBe('insufficient_data')
  })
})

describe('sourceFromVersion', () => {
  it('等价于只传版本的三态判定', () => {
    expect(sourceFromVersion('1.0.0', true)).toBe('model')
    expect(sourceFromVersion('fallback', true)).toBe('insufficient_data')
    expect(sourceFromVersion('1.0.0', false)).toBe('insufficient_data')
    expect(sourceFromVersion('1.0.0', true, 'insufficient-data')).toBe('insufficient_data')
  })
})

describe('导出的常量', () => {
  it('RULE_MODEL_LABELS 覆盖两个规则引擎标识', () => {
    expect([...RULE_MODEL_LABELS]).toEqual([
      'builtin-rule-engine',
      'DualCarbon-Optimizer-v1.0',
    ])
  })

  it('DEGRADED_MODEL_VERSIONS 含四个降级版本', () => {
    for (const version of ['fallback', 'unknown', 'n/a', '']) {
      expect(DEGRADED_MODEL_VERSIONS.has(version)).toBe(true)
    }
  })
})

describe('AiSourceBadge', () => {
  it.each([
    ['model', 'aiSource.model'],
    ['rule', 'aiSource.rule'],
    ['insufficient_data', 'aiSource.insufficient'],
  ] as const)('%s 渲染 data-source 与对应 i18n 文案', (source, key) => {
    const wrapper = mount(AiSourceBadge, { props: { source } })

    expect(wrapper.attributes('data-testid')).toBe('ai-source-badge')
    expect(wrapper.attributes('data-source')).toBe(source)
    expect(wrapper.text()).toContain(key)
    wrapper.unmount()
  })

  it('insufficient_data 且带 reason 时追加原因文本', () => {
    const wrapper = mount(AiSourceBadge, {
      props: { source: 'insufficient_data', reason: '历史数据不足' },
    })

    expect(wrapper.find('.ai-source-badge__reason').text()).toBe('历史数据不足')
    wrapper.unmount()
  })

  it('model 态即使传了 reason 也不展示原因（原因只属于不足态）', () => {
    const wrapper = mount(AiSourceBadge, {
      props: { source: 'model', reason: '不应出现' },
    })

    expect(wrapper.find('.ai-source-badge__reason').exists()).toBe(false)
    wrapper.unmount()
  })
})