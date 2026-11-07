import { describe, it, expect, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ParameterSourceTag from '../ParameterSourceTag.vue'
import { PARAM_LAYER } from '../../config/systemPresets'

/** el-tooltip 桩：把 content 渲染成可见文本，便于断言 ⓘ 的存在与内容 */
const stubs = {
  'el-tooltip': {
    template: '<span class="el-tooltip" :data-content="content"><slot /></span>',
    props: ['content', 'placement', 'effect', 'showAfter', 'popperClass'],
  },
}

function mountTag(props: InstanceType<typeof ParameterSourceTag>['$props']) {
  return mount(ParameterSourceTag, { props, global: { stubs } })
}

describe('ParameterSourceTag（参数来源标签）', () => {
  it('合法 layer 渲染层徽标，文案取 paramLayer.<layer> 词条', () => {
    const wrapper = mountTag({ layer: PARAM_LAYER.measured, label: '本期实测' })
    expect(wrapper.find('.source-tag__badge').text()).toBe('本期实测')
    expect(wrapper.attributes('data-layer')).toBe('measured')
    wrapper.unmount()
  })

  it.each(Object.values(PARAM_LAYER))('六个层枚举值 %s 都能渲染出非空徽标', (layer) => {
    const wrapper = mountTag({ layer, label: layer })
    expect(wrapper.find('.source-tag__badge').exists()).toBe(true)
    expect(wrapper.find('.source-tag__badge').text().length).toBeGreaterThan(0)
    wrapper.unmount()
  })

  it('未知 layer 渲染为空且不抛异常（历史/后端脏值不得让表单崩掉）', () => {
    expect(() => mountTag({ layer: 'notALayer' })).not.toThrow()
    const wrapper = mountTag({ layer: 'notALayer', label: '不该出现' })
    expect(wrapper.find('.source-tag').exists()).toBe(false)
    expect(wrapper.text()).toBe('')
    wrapper.unmount()
  })

  it('sourceRef 与 sourceNote 都渲染：出处直出，说明进 ⓘ', () => {
    const wrapper = mountTag({
      layer: PARAM_LAYER.systemPreset,
      label: '系统预置',
      sourceRef: 'GB/T 32150-2015 表 1',
      sourceNote: '国标表 1 燃煤行推荐值',
    })

    expect(wrapper.find('.source-tag__ref').text()).toBe('GB/T 32150-2015 表 1')
    const tip = wrapper.find('.el-tooltip')
    expect(tip.exists()).toBe(true)
    expect(tip.attributes('data-content')).toContain('GB/T 32150-2015 表 1')
    expect(tip.attributes('data-content')).toContain('国标表 1 燃煤行推荐值')
    wrapper.unmount()
  })

  it('无 sourceRef/sourceNote 时不渲染 ⓘ（不产出空浮层）', () => {
    const wrapper = mountTag({ layer: PARAM_LAYER.measured, label: '本期实测' })
    expect(wrapper.find('.el-tooltip').exists()).toBe(false)
    wrapper.unmount()
  })

  it('actions 渲染为可点击按钮，点击回调被调用', async () => {
    const run = vi.fn()
    const wrapper = mountTag({
      layer: PARAM_LAYER.carriedOver,
      label: '沿用上期',
      actions: [
        { key: 'viewPrior', label: '查看上期报告', run },
        { key: 'toMeasured', label: '改为本期实测', run },
      ],
    })

    const buttons = wrapper.findAll('.source-tag__action')
    expect(buttons).toHaveLength(2)
    expect(buttons[0].text()).toBe('查看上期报告')
    await buttons[0].trigger('click')
    expect(run).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('label 缺省时按动态键 paramLayer.<layer> 取词条，且不抛异常', () => {
    // `paramLayer.*` 的实际词条由表单层（Task 2）落地，本任务不断言徽标文案——
    // 只锁定「按约定取键、不崩、不空白」这条契约（T1 的 i18n-verify 不因此受阻）。
    const wrapper = mountTag({ layer: PARAM_LAYER.derived })
    const badge = wrapper.find('.source-tag__badge')
    expect(badge.exists()).toBe(true)
    expect(badge.text().length).toBeGreaterThan(0)
    wrapper.unmount()
  })

  it('语气类按层推导：measured / derived / systemPreset 各自不同', () => {
    const measured = mountTag({ layer: PARAM_LAYER.measured, label: 'a' })
    const derived = mountTag({ layer: PARAM_LAYER.derived, label: 'a' })
    const preset = mountTag({ layer: PARAM_LAYER.systemPreset, label: 'a' })

    expect(measured.find('.source-tag').classes()).toContain('source-tag--measured')
    expect(derived.find('.source-tag').classes()).toContain('source-tag--derived')
    expect(preset.find('.source-tag').classes()).toContain('source-tag--preset')
    expect(measured.html()).not.toBe(derived.html())
    measured.unmount()
    derived.unmount()
    preset.unmount()
  })

  it('本组件不含输入元素（它是标签，不是编辑器）', () => {
    const wrapper = mountTag({
      layer: PARAM_LAYER.measured,
      label: '本期实测',
      sourceRef: 'x',
      actions: [{ key: 'k', label: '动作', run: () => {} }],
    })
    expect(wrapper.find('input').exists()).toBe(false)
    expect(wrapper.find('textarea').exists()).toBe(false)
    expect(wrapper.find('el-input').exists()).toBe(false)
    wrapper.unmount()
  })
})
