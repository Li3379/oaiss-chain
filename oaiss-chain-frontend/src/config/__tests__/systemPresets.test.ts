import { describe, it, expect } from 'vitest'
import {
  GRID_FACTOR_SOURCE,
  GRID_FACTOR_YEAR,
  PARAM_LAYER,
  PARAM_LAYER_ORDER,
  SYSTEM_PRESETS,
  SYSTEM_PRESET_LABEL_PREFIX,
  systemPreset,
  systemPresetValue,
} from '../systemPresets'
import { GB_TABLE1 } from '../gbTable1'

describe('systemPresets（系统预置常量与参数层枚举）', () => {
  it('SYSTEM_PRESETS 恰好四项，键与取值严格匹配国标/主管部门口径', () => {
    expect(SYSTEM_PRESETS).toHaveLength(4)
    expect(SYSTEM_PRESETS.map((p) => p.key)).toEqual([
      'gridEmissionFactor',
      'desulfEmissionFactor',
      'desulfConversionRate',
      'coalOxidationRate',
    ])

    expect(systemPresetValue('gridEmissionFactor')).toBe(0.5703)
    expect(systemPresetValue('desulfEmissionFactor')).toBe(0.44)
    expect(systemPresetValue('desulfConversionRate')).toBe(0.95)
    expect(systemPresetValue('coalOxidationRate')).toBe(0.98)
  })

  it('每项都带非空的 sourceRef 与 sourceNote（界面必须能显示出处）', () => {
    for (const preset of SYSTEM_PRESETS) {
      expect(preset.sourceRef.trim().length).toBeGreaterThan(0)
      expect(preset.sourceNote.trim().length).toBeGreaterThan(0)
      expect(preset.unit.trim().length).toBeGreaterThan(0)
    }
  })

  it('coalOxidationRate 的 sourceRef 含 GB/T 32150-2015 表 1', () => {
    const coal = systemPreset('coalOxidationRate')
    expect(coal).toBeDefined()
    expect(coal!.sourceRef).toContain('GB/T 32150-2015 表 1')
  })

  it('gridEmissionFactor 的出处文本同时含发布日、年度与「官方尚未发布 2023 年度以后」', () => {
    const grid = systemPreset('gridEmissionFactor')
    expect(grid).toBeDefined()
    // 三个子串缺一不可：只改数字不改出处，正是本阶段要消灭的缺陷
    expect(grid!.sourceRef).toContain('2023-02-04')
    expect(grid!.sourceRef).toContain('2022 年度')
    expect(grid!.sourceRef).toContain('官方尚未发布 2023 年度以后')
    // 防错：参考使用口径必须被点名，否则后来者可能拿 0.5366 当履约值
    expect(grid!.sourceNote).toContain('0.5366')
    expect(grid!.sourceNote).toContain('参考使用')
  })

  it('GRID_FACTOR_YEAR / GRID_FACTOR_SOURCE 可供载荷构造器复用（单一出处来源）', () => {
    expect(GRID_FACTOR_YEAR).toBe(2022)
    expect(GRID_FACTOR_SOURCE).toContain('生态环境部')
  })

  it('coalOxidationRate 与 GB_TABLE1.rawCoal.oxidationRate 严格相等（禁止两处漂移）', () => {
    const coal = systemPreset('coalOxidationRate')!
    expect(coal.value).toBe(GB_TABLE1.rawCoal.oxidationRate)
    // 同时确认它确实是 0.98，而不是「两边都设成 null」这种伪相等
    expect(coal.value).toBe(0.98)
  })

  it('脱硫转化率的 sourceNote 不与取值 0.95 自相矛盾', () => {
    const rate = systemPreset('desulfConversionRate')!
    // 只写「国标默认按 100% 转化」会与 0.95 冲突；必须说明「示例取 0.95」
    expect(rate.sourceNote).toContain('0.95')
    expect(rate.sourceNote).toContain('100%')
  })

  it('labelKey 指向 paramLayer.preset.* 命名空间，且不含中文字面量', () => {
    for (const preset of SYSTEM_PRESETS) {
      expect(preset.labelKey.startsWith(SYSTEM_PRESET_LABEL_PREFIX)).toBe(true)
      expect(preset.labelKey).not.toMatch(/[\u4e00-\u9fa5]/)
    }
    // 键名唯一
    const keys = SYSTEM_PRESETS.map((p) => p.labelKey)
    expect(new Set(keys).size).toBe(keys.length)
  })

  it('PARAM_LAYER 恰好六个键：判据 1 的五层 + D-15-03 的配额可选层', () => {
    expect(Object.keys(PARAM_LAYER)).toHaveLength(6)
    expect(Object.values(PARAM_LAYER).sort()).toEqual(
      ['carriedOver', 'derived', 'enterpriseProfile', 'measured', 'quotaOptional', 'systemPreset'].sort(),
    )
  })

  it('PARAM_LAYER_ORDER 覆盖全部六层且无重复', () => {
    expect(PARAM_LAYER_ORDER).toHaveLength(6)
    expect(new Set(PARAM_LAYER_ORDER).size).toBe(6)
    expect([...PARAM_LAYER_ORDER].sort()).toEqual(Object.values(PARAM_LAYER).sort())
  })

  it('未知键取预置值返回 undefined（不编造）', () => {
    expect(systemPreset('notAKey' as never)).toBeUndefined()
    expect(systemPresetValue('notAKey' as never)).toBeUndefined()
  })
})
