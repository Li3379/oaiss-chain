import { describe, it, expect } from 'vitest'
import { mount } from '@vue/test-utils'
import EmissionComposition from '../EmissionComposition.vue'
import { buildComposition } from '../../config/emissionComposition'

/**
 * 构成清单的三种历史输入形态回归（D-15-08 / T-15-18）。
 *
 * 三列估算器删除后，库里仍有三种形态的 `emissionData`：
 *   1. 国标模板型 —— scope1 数组每项含 name / activity_data / emission_factor，
 *      另有 desulf 与 nationalStandardInputs；
 *   2. 标量型 —— scope1 / scope2 是数字，desulf 是数字；
 *   3. 历史估算型 —— scope1 数组只有 activity_data 与 emission_factor，没有 name。
 *
 * 三条都必须能算出并展示构成，且总数与 `authoritative-total` 一致。
 * 第三种若历史上就退化成「未分类差额」，保留该行为并测试锁定——
 * 不为好看而编造分类（那是改变展示口径，超出本计划）。
 */
const stubs = {
  'el-collapse': {
    template: '<div class="el-collapse"><slot /></div>',
    props: ['modelValue'],
  },
  'el-collapse-item': {
    template: '<div class="el-collapse-item"><slot name="title" /><slot /></div>',
    props: ['name'],
  },
}

function mountComposition(props: {
  data: string | null | undefined
  authoritativeTotal?: number | null
}) {
  return mount(EmissionComposition, { props, global: { stubs } })
}

/** 国标模板型：与 reportPayload.buildEmissionData 的实际输出同形状 */
const STANDARD_TEMPLATE_DATA = JSON.stringify({
  scope1: [
    { name: '原煤', activity_data: 1000, emission_factor: 1900 },
    { name: '洗精煤', activity_data: 500, emission_factor: 2400 },
  ],
  scope2: [{ name: '净购入电力', activity_data: 42000, emission_factor: 0.5703 }],
  desulf: 120.5,
  nationalStandardInputs: { templateType: 'POWGEN_25', rawCoalFc: 1000 },
})

/** 标量型：旧数据的简化形态 */
const SCALAR_DATA = JSON.stringify({
  scope1: 10000,
  scope2: 2500,
  desulf: 300,
})

/** 历史估算型：三列估算器的产物，数组项没有 name */
const LEGACY_ESTIMATOR_DATA = JSON.stringify({
  scope1: [
    { activity_data: 100, emission_factor: 2.5 },
    { activity_data: 200, emission_factor: 1.5 },
  ],
  scope2: [{ activity_data: 500, emission_factor: 0.8 }],
})

describe('EmissionComposition — 三种历史形态都能算出构成（D-15-08 / T-15-18）', () => {
  it('形态 1（国标模板型）：三范围 + 脱硫逐项列出，总数与权威总量一致', () => {
    // 1000×1900 + 500×2400 = 1,900,000 + 1,200,000 = 3,100,000
    // 42000×0.5703 = 23,952.6
    // desulf = 120.5
    const expectedSum = 3_100_000 + 23_952.6 + 120.5
    const comp = buildComposition(JSON.parse(STANDARD_TEMPLATE_DATA))
    expect(comp.items.find((i) => i.key === 'scope1')?.value).toBeCloseTo(3_100_000, 1)
    expect(comp.items.find((i) => i.key === 'scope2')?.value).toBeCloseTo(23_952.6, 1)
    expect(comp.items.find((i) => i.key === 'desulf')?.value).toBe(120.5)
    expect(comp.sum).toBeCloseTo(expectedSum, 1)

    const wrapper = mountComposition({
      data: STANDARD_TEMPLATE_DATA,
      authoritativeTotal: Number(expectedSum.toFixed(4)),
    })
    const text = wrapper.text()
    expect(text).toContain('总量构成')
    expect(text).toContain('脱硫')
    // 无未归类差额（总数已由构成推出）
    expect(text).not.toContain('未归类')
    wrapper.unmount()
  })

  it('形态 2（标量型）：三个 scope + desulf 直接取数', () => {
    const comp = buildComposition(JSON.parse(SCALAR_DATA))
    expect(comp.items.find((i) => i.key === 'scope1')?.value).toBe(10000)
    expect(comp.items.find((i) => i.key === 'scope2')?.value).toBe(2500)
    expect(comp.items.find((i) => i.key === 'scope3')?.value).toBe(0)
    expect(comp.items.find((i) => i.key === 'desulf')?.value).toBe(300)
    expect(comp.sum).toBe(12800)

    const wrapper = mountComposition({ data: SCALAR_DATA, authoritativeTotal: 12800 })
    expect(wrapper.text()).toContain('总量构成')
    wrapper.unmount()
  })

  it('形态 3（历史估算型，数组项无 name）：仍能算出构成', () => {
    // 100×2.5 + 200×1.5 = 250 + 300 = 550
    // 500×0.8 = 400
    const comp = buildComposition(JSON.parse(LEGACY_ESTIMATOR_DATA))
    expect(comp.items.find((i) => i.key === 'scope1')?.value).toBe(550)
    expect(comp.items.find((i) => i.key === 'scope2')?.value).toBe(400)
    expect(comp.sum).toBe(950)

    const wrapper = mountComposition({ data: LEGACY_ESTIMATOR_DATA, authoritativeTotal: 950 })
    expect(wrapper.text()).toContain('总量构成')
    wrapper.unmount()
  })

  it('形态 1 若权威总量大于构成之和，差额显式标为「未归类」而不是被抹平', () => {
    // 后端 total_emission 含过程排放时，构成之和可能小于权威总量
    const wrapper = mountComposition({
      data: STANDARD_TEMPLATE_DATA,
      authoritativeTotal: 3_200_000,
    })
    const text = wrapper.text()
    expect(text).toContain('未归类')
    // 差额 = 3,200,000 − 3,124,073.1 = 75,926.9
    expect(text).toContain('75,926')
    wrapper.unmount()
  })

  it('非法 JSON / 空值不崩，构成全 0', () => {
    for (const data of ['not-json', '', null, undefined]) {
      const wrapper = mountComposition({ data, authoritativeTotal: 0 })
      expect(wrapper.exists()).toBe(true)
      wrapper.unmount()
    }
    const comp = buildComposition(null)
    expect(comp.sum).toBe(0)
    expect(comp.gap).toBe(0)
  })
})
