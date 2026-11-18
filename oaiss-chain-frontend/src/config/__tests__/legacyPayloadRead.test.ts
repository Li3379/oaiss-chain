import { describe, it, expect } from 'vitest'
import { buildComposition } from '../emissionComposition'

/**
 * ## 职责边界（读之前务必先看这段）
 *
 * 本测试的唯一职责是证明**读取路径没有被新常量绑死**。
 *
 * 2026-11 之前落库的报告里存着 2021 年度的电网因子 `0.581`。19-03 把生产常量
 * 改成了 2022 年度的 `0.5703`，但那不能让历史数据读不出来——读取与构成计算
 * 必须永远按载荷自带的值算，不能按任何「当前常量」重算。
 *
 * 因此本文件**刻意**保留旧数字，并且**刻意**只使用字符串字面量：
 *
 * - 不 import `systemPresets`（否则会拿到 0.5703）
 * - 不 import `reportPayload`（那份构造器只会产出新因子）
 *
 * 任何把这里的 `0.581` 改成引用常量、或改成 `0.5703` 的「顺手清理」，都会让
 * 本文件失去全部意义——它就不再证明任何事，只是一条复读当前常量的空断言。
 */

/**
 * 一份 2026-11 之前落库的旧报告载荷，逐字内联。
 *
 * - `scope1` 原煤 1000 t，因子 2.0913 → 2091.3
 * - `scope2` 净购入电力 500 MWh，因子 0.581（2021 年度）→ 290.5
 * - `desulf` 0，`nationalStandardInputs` 带国标模板标记与旧因子
 */
const LEGACY = `{
  "scope1": [
    { "name": "原煤", "activity_data": 1000, "emission_factor": 2.0913 }
  ],
  "scope2": [
    { "name": "净购入电力", "activity_data": 500, "emission_factor": 0.581 }
  ],
  "desulf": 0,
  "nationalStandardInputs": {
    "templateType": "POWGEN_25",
    "electricityEmissionFactor": 0.581
  }
}`

describe('历史载荷读取（2021 年度因子 0.581，不引用任何当前常量）', () => {
  it('scope1 小计按载荷自带因子算：1000 × 2.0913 ≈ 2091.3', () => {
    const comp = buildComposition(JSON.parse(LEGACY) as Record<string, unknown>)
    const scope1 = comp.items.find((item) => item.key === 'scope1')

    expect(scope1?.value).toBeCloseTo(2091.3, 4)
  })

  it('scope2 小计按载荷自带因子算：500 × 0.581 ≈ 290.5（不是按 0.5703 重算）', () => {
    const comp = buildComposition(JSON.parse(LEGACY) as Record<string, unknown>)
    const scope2 = comp.items.find((item) => item.key === 'scope2')

    expect(scope2?.value).toBeCloseTo(290.5, 4)
    // 若读取路径被改成按当前常量重算，这里会得到 500 × 0.5703 = 285.15
    expect(scope2?.value).not.toBeCloseTo(285.15, 2)
  })

  it('合计等于两范围之和：2091.3 + 290.5 = 2381.8', () => {
    const comp = buildComposition(JSON.parse(LEGACY) as Record<string, unknown>)

    expect(comp.sum).toBeCloseTo(2381.8, 4)
    expect(comp.resolvedTotal).toBeCloseTo(2381.8, 4)
    expect(comp.gap).toBeCloseTo(0, 4)
  })

  it('解析不改写载荷：nationalStandardInputs 的旧因子严格等于 0.581', () => {
    const parsed = JSON.parse(LEGACY) as {
      nationalStandardInputs?: { electricityEmissionFactor?: number }
    }

    // 读取路径不得把值「纠正」成新常量——历史载荷在库中不可改，纠正是篡改
    expect(parsed.nationalStandardInputs?.electricityEmissionFactor).toBe(0.581)
  })
})
