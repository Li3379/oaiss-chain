import { describe, it, expect } from 'vitest'
import { mount } from '@vue/test-utils'
import DerivationChain from '../DerivationChain.vue'
import { deriveCarbonContent, resolveOxidationRate } from '../../config/gbTable1'
import { fuelTableKey } from '../../config/fuelDocParams'

const stubs = {
  'el-tooltip': { template: '<span class="el-tooltip"><slot /></span>', props: ['content'] },
}

/**
 * 挂载推导链。
 *
 * 项目 `src/test/setup.ts` 已把真实 i18n 注入 `config.global.plugins`，
 * 这里不再重复注册（重复注册会触发 "Plugin has already been applied" 警告）。
 * 关键是**必须**用真实 i18n——`t: k => k` 直通桩会让「摘要含 × 10⁶ ÷」的断言
 * 退化成「含 derivation.cc.summary」，测不到任何真实文案。
 */
function mountChain(props: InstanceType<typeof DerivationChain>['$props']) {
  return mount(DerivationChain, {
    props,
    global: { stubs },
  })
}

describe('DerivationChain（专业推导链，只读）', () => {
  it('cc 模式摘要含「× 10⁶ ÷」与真实结果值，且结果与 deriveCarbonContent 逐字一致', () => {
    const wrapper = mountChain({ mode: 'cc', carbonPercent: 58.2, ncvKjPerKg: 20908 })

    const expected = deriveCarbonContent(58.2, 20908)
    expect(expected).toBe(27.8362)

    const text = wrapper.text()
    expect(text).toContain('× 10⁶ ÷')
    expect(text).toContain('27.8362')
    // 不得出现 27.84（二次格式化的痕迹）
    expect(text).not.toContain('27.84')
    // 结果必须与推导函数的返回值逐字一致（String() 直出，不做格式化）
    expect(text).toContain(String(expected))
    wrapper.unmount()
  })

  it('cc 模式算式明细默认隐藏，展开后才出现公式与 GB/T 32150-2015', async () => {
    const wrapper = mountChain({ mode: 'cc', carbonPercent: 58.2, ncvKjPerKg: 20908 })

    expect(wrapper.find('[data-testid="derivation-detail-cc"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('GB/T 32150-2015')

    await wrapper.find('[data-testid="derivation-toggle-cc"]').trigger('click')

    const detail = wrapper.find('[data-testid="derivation-detail-cc"]')
    expect(detail.exists()).toBe(true)
    expect(detail.text()).toContain('GB/T 32150-2015')
    expect(detail.text()).toContain('× 10⁶ ÷')
    // 展开后国标条款号（含 GB/T 213-2008 与 GB/T 476-2008）一并给出
    expect(detail.text()).toContain('GB/T 213-2008')
    expect(detail.text()).toContain('GB/T 476-2008')
    wrapper.unmount()
  })

  it('of 模式说明取自 resolveOxidationRate(...).note，不另写文案', () => {
    const wrapper = mountChain({ mode: 'of', fuelKey: 'rawCoal' })
    const expectedNote = resolveOxidationRate(fuelTableKey('rawCoal'), null).note

    expect(expectedNote).toBeTruthy()
    expect(wrapper.text()).toContain(expectedNote!)
    expect(wrapper.text()).toContain('0.98')
    wrapper.unmount()
  })

  it('of 模式传入 briquette 仍得 OF = 0.98（组件内部做了归一）', () => {
    const wrapper = mountChain({ mode: 'of', fuelKey: 'briquette' })

    // 证明归一发生在本组件内部：直接把 briquette 当表 1 键会拿到 null
    expect(resolveOxidationRate('briquette', null).value).toBeNull()
    expect(resolveOxidationRate(fuelTableKey('briquette'), null).value).toBe(0.98)

    expect(wrapper.text()).toContain('0.98')
    expect(wrapper.attributes('data-fuel')).toBe('briquette')
    wrapper.unmount()
  })

  it('ncv 模式摘要说明取化验单实测值并引用 GB/T 213-2008', async () => {
    const wrapper = mountChain({ mode: 'ncv', ncvKjPerKg: 20908 })

    expect(wrapper.text()).toContain('20908')
    await wrapper.find('[data-testid="derivation-toggle-ncv"]').trigger('click')
    expect(wrapper.find('[data-testid="derivation-detail-ncv"]').text()).toContain('GB/T 213-2008')
    wrapper.unmount()
  })

  it.each(['cc', 'of', 'ncv'] as const)('%s 模式都不渲染 input / textarea（只读约束）', (mode) => {
    const wrapper = mountChain({ mode, carbonPercent: 58.2, ncvKjPerKg: 20908, fuelKey: 'rawCoal' })

    expect(wrapper.find('input').exists()).toBe(false)
    expect(wrapper.find('textarea').exists()).toBe(false)
    expect(wrapper.find('el-input').exists()).toBe(false)
    expect(wrapper.find('el-input-number').exists()).toBe(false)
    wrapper.unmount()
  })

  it('输入缺失时给整行回填引导，而不是逐字段铺「待填写」', () => {
    const wrapper = mountChain({ mode: 'cc' })

    expect(deriveCarbonContent(null, null)).toBeNull()
    // 不再渲染结果行：一条链上连出四个「待填写」用户看不出缺什么
    expect(wrapper.find('.derivation-chain__value').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('待填写')

    const hint = wrapper.find('[data-testid="derivation-missing-cc"]')
    expect(hint.exists()).toBe(true)
    expect(hint.text()).toContain('本期实测')
    // 不得把 null 渲染成 0
    expect(wrapper.text()).not.toMatch(/\b0\b/)
    wrapper.unmount()
  })

  it('cc 模式只缺一项时仍按缺失处理（两个输入都是必需）', () => {
    const onlyCarbon = mountChain({ mode: 'cc', carbonPercent: 58.2 })
    expect(onlyCarbon.find('[data-testid="derivation-missing-cc"]').exists()).toBe(true)
    onlyCarbon.unmount()

    const onlyNcv = mountChain({ mode: 'cc', ncvKjPerKg: 20908 })
    expect(onlyNcv.find('[data-testid="derivation-missing-cc"]').exists()).toBe(true)
    onlyNcv.unmount()
  })

  it('of 模式从不需要用户输入（国标表 1 兜底），不显示缺失引导', () => {
    const wrapper = mountChain({ mode: 'of', fuelKey: 'rawCoal' })
    expect(wrapper.find('[data-testid="derivation-missing-of"]').exists()).toBe(false)
    expect(wrapper.find('.derivation-chain__value').text()).toBe('0.98')
    wrapper.unmount()
  })

  it('输入齐备后缺失引导消失，恢复正常结果行', async () => {
    const wrapper = mountChain({ mode: 'cc' })
    expect(wrapper.find('[data-testid="derivation-missing-cc"]').exists()).toBe(true)

    await wrapper.setProps({ carbonPercent: 58.2, ncvKjPerKg: 20908 })
    expect(wrapper.find('[data-testid="derivation-missing-cc"]').exists()).toBe(false)
    expect(wrapper.find('.derivation-chain__value').text()).toBe('27.8362')
    wrapper.unmount()
  })

  it('外部传入 result 时直接采用（不重复计算，也不二次取整）', () => {
    const wrapper = mountChain({ mode: 'cc', result: 27.8362 })
    expect(wrapper.find('.derivation-chain__value').text()).toBe('27.8362')
    wrapper.unmount()
  })

  it('灰渣实测值可覆盖 OF（0 < ashOf <= 1 时优先于表 1）', () => {
    const wrapper = mountChain({ mode: 'of', fuelKey: 'rawCoal', ashOf: 0.96 })
    expect(wrapper.find('.derivation-chain__value').text()).toBe('0.96')
    expect(wrapper.text()).toContain('反推')
    wrapper.unmount()
  })
})
