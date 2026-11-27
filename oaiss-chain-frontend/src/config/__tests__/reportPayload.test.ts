import { describe, it, expect } from 'vitest'
import {
  buildEmissionData,
  buildTwoNumberEmissionData,
  parseTwoNumberEmissionData,
  FACTOR_SCALE,
  BURN_COEFFICIENT,
  FUEL_PREFIXES,
  type MeasuredInputs,
  type TwoNumberInputs,
} from '../reportPayload'
import { deriveCarbonContent, GB_TABLE1 } from '../gbTable1'
import { fuelTableKey } from '../fuelDocParams'

/**
 * 量级参照值（与 CarbonFormulaCalculator.vue:442 同源）：
 *
 *   E = FC × NCV(kJ/kg) × 1e-6 × CC(tC/TJ) × OF × 44/12
 *
 * FC=1000, NCV=20908, C%=58.2 → CC = 27.8362（deriveCarbonContent 的 4 位小数返回值）
 * OF=0.98 → E = 2091.3173754293 tCO₂，emission_factor = 2.0913173754
 */
const REF_CC = 27.8362
const REF_EMISSION_FACTOR = 2.0913173754
const REF_TOTAL = 2091.3173754293

const referenceInputs: MeasuredInputs = {
  rawCoalFc: 1000,
  rawCoalNcv: 20908,
  rawCoalCarbonPercent: 58.2,
  purchasedElectricity: 42000,
}

const parse = (json: string) => JSON.parse(json) as {
  scope1?: Array<{ name: string; activity_data: number; emission_factor: number }>
  scope2?: Array<{ name: string; activity_data: number; emission_factor: number }>
  desulf?: number
  nationalStandardInputs?: Record<string, unknown>
  dataSource?: Record<string, unknown>
}

describe('reportPayload.buildEmissionData（本期实测 → emissionData 的唯一构造器）', () => {
  it('四个实测值产出可 JSON.parse 的载荷，顶层键与 EmissionDataMapper 逐字一致', () => {
    const json = buildEmissionData(referenceInputs)
    expect(json.length).toBeGreaterThan(0)

    const root = parse(json)
    // 顶层键必须是 scope1 / scope2 / desulf / nationalStandardInputs
    expect(Object.keys(root).sort()).toEqual(['desulf', 'nationalStandardInputs', 'scope1', 'scope2'])

    expect(Array.isArray(root.scope1)).toBe(true)
    expect(root.scope1!.length).toBeGreaterThan(0)
    expect(root.scope1![0]).toHaveProperty('name')
    expect(root.scope1![0]).toHaveProperty('activity_data')
    expect(root.scope1![0]).toHaveProperty('emission_factor')
    expect(typeof root.nationalStandardInputs).toBe('object')
    expect(root.nationalStandardInputs!.templateType).toBe('POWGEN_25')
  })

  it('量级自检：emission_factor ≈ 2.0913，activity × factor ≈ 2091.32（锁死 ÷1000 回归）', () => {
    const root = parse(buildEmissionData(referenceInputs))
    const row = root.scope1![0]

    expect(row.emission_factor).toBeCloseTo(REF_EMISSION_FACTOR, 6)
    // 换算系数若写成 ÷1000，因子会变成 2091.3173754（1000 倍），这条断言直接失败
    expect(row.emission_factor).toBeLessThan(100)
    expect(row.emission_factor).toBeCloseTo(2.0913, 3)
    expect(row.activity_data).toBe(1000)
    expect(row.activity_data * row.emission_factor).toBeCloseTo(REF_TOTAL, 0)
    // 容差 0.05 的显式断言（保留 10 位小数后的实际误差远小于此）
    expect(Math.abs(row.activity_data * row.emission_factor - 2091.32)).toBeLessThan(0.05)
  })

  it('换算系数常量本身必须是 1e-6（防被改成 1e-3）', () => {
    expect(BURN_COEFFICIENT).toBe(1e-6)
    expect(FACTOR_SCALE).toBe(10)
  })

  it('nationalStandardInputs 逐键断言：rawCoalCc 是 27.8362，不是 58.2、也不是 27.84', () => {
    const inputs = parse(buildEmissionData(referenceInputs)).nationalStandardInputs!

    expect(inputs.rawCoalFc).toBe(1000)
    expect(inputs.rawCoalNcv).toBe(20908)
    expect(inputs.rawCoalCc).toBe(REF_CC)
    expect(inputs.rawCoalCc).not.toBe(58.2)
    expect(inputs.rawCoalCc).not.toBe(27.84)
    expect(inputs.rawCoalOf).toBe(0.98)
    expect(inputs.purchasedElectricity).toBe(42000)
    expect(inputs.electricityEmissionFactor).toBe(0.5703)
    expect(inputs.templateType).toBe('POWGEN_25')
  })

  it('CC 与 deriveCarbonContent 的返回值逐字一致（界面与载荷不得分裂）', () => {
    expect(deriveCarbonContent(58.2, 20908)).toBe(REF_CC)
    const inputs = parse(buildEmissionData(referenceInputs)).nationalStandardInputs!
    expect(inputs.rawCoalCc).toBe(deriveCarbonContent(58.2, 20908))
  })

  it('scope2：净购入电力一行，因子取系统预置 2022 年度全国因子 0.5703', () => {
    const root = parse(buildEmissionData(referenceInputs))
    expect(root.scope2).toHaveLength(1)
    expect(root.scope2![0].name).toBe('净购入电力')
    expect(root.scope2![0].activity_data).toBe(42000)
    expect(root.scope2![0].emission_factor).toBe(0.5703)
  })

  it('desulf 写 0（本期实测层不含脱硫剂消耗，不猜）', () => {
    expect(parse(buildEmissionData(referenceInputs)).desulf).toBe(0)
  })

  it('因子三要素：gridFactorYear 为发布年度 2022，gridFactorSource 含生态环境部', () => {
    const inputs = parse(buildEmissionData(referenceInputs)).nationalStandardInputs!

    // 年度绑定的是因子发布年度（2022），不是报告年度
    expect(inputs.gridFactorYear).toBe(2022)
    expect(typeof inputs.gridFactorSource).toBe('string')
    expect(inputs.gridFactorSource as string).toContain('生态环境部')
    // 三键同值/同源：gridEmissionFactor 与既有 electricityEmissionFactor 必须相等
    expect(inputs.gridEmissionFactor).toBe(inputs.electricityEmissionFactor)
    expect(inputs.gridEmissionFactor).toBe(0.5703)
  })

  it('未声明 dataSource 时载荷顶层不含该键（否则会改变已签报告的签名载荷）', () => {
    const root = parse(buildEmissionData(referenceInputs))

    expect(Object.prototype.hasOwnProperty.call(root, 'dataSource')).toBe(false)
    // 顶层键集仍为准四键——未声明来源不得引入第五个键
    expect(Object.keys(root).sort()).toEqual(['desulf', 'nationalStandardInputs', 'scope1', 'scope2'])
  })

  it('声明 dataSource 时四个字段原样写入，键序固定为 type → voucherNo → issuer → issuedOn', () => {
    const root = parse(
      buildEmissionData({
        ...referenceInputs,
        dataSource: {
          type: 'THIRD_PARTY_REPORT',
          voucherNo: '晋环核告〔2026〕-0123',
          issuer: '山西省生态环境厅',
          issuedOn: '2026-03-15',
        },
      }),
    )

    expect(root.dataSource).toEqual({
      type: 'THIRD_PARTY_REPORT',
      voucherNo: '晋环核告〔2026〕-0123',
      issuer: '山西省生态环境厅',
      issuedOn: '2026-03-15',
    })
    // 后端用 JsonNode.toString() 取值，键序即签名载荷的键序，必须固定
    expect(Object.keys(root.dataSource!)).toEqual(['type', 'voucherNo', 'issuer', 'issuedOn'])
  })

  it('多煤种不遗漏：原煤 1000 + 型煤 500 → scope1 恰两行，因子都在 (0,100)', () => {
    const root = parse(
      buildEmissionData({
        rawCoalFc: 1000,
        rawCoalNcv: 20908,
        rawCoalCarbonPercent: 58.2,
        briquetteFc: 500,
        briquetteNcv: 17000,
        briquetteCarbonPercent: 23.9,
      }),
    )

    expect(root.scope1).toHaveLength(2)
    expect(root.scope1!.map((r) => r.name)).toEqual(['原煤', '型煤'])
    for (const row of root.scope1!) {
      expect(row.emission_factor).toBeGreaterThan(0)
      expect(row.emission_factor).toBeLessThan(100)
    }
    // 型煤自己的 CC 由 23.9 / 17000 推导，不复用原煤的 27.8362
    const inputs = root.nationalStandardInputs!
    expect(inputs.briquetteCc).toBe(deriveCarbonContent(23.9, 17000))
    expect(inputs.briquetteCc).not.toBe(inputs.rawCoalCc)
  })

  it.each(FUEL_PREFIXES)('只填 %s 时 scope1 有且仅有该煤种一行（非原煤不静默丢失）', (prefix) => {
    const json = buildEmissionData({
      [`${prefix}Fc`]: 100,
      [`${prefix}Ncv`]: 20000,
      [`${prefix}CarbonPercent`]: 50,
    } as MeasuredInputs)

    const root = parse(json)
    expect(root.scope1).toHaveLength(1)
    expect(root.scope1![0].activity_data).toBe(100)
    expect(root.scope1![0].name).not.toBe('')
    expect(root.nationalStandardInputs![`${prefix}Fc`]).toBe(100)
  })

  it('OF 查表键归一：五个煤种单独填写时 <prefix>Of 都等于 0.98（不是 undefined）', () => {
    for (const prefix of FUEL_PREFIXES) {
      const inputs = parse(
        buildEmissionData({
          [`${prefix}Fc`]: 100,
          [`${prefix}Ncv`]: 20000,
          [`${prefix}CarbonPercent`]: 50,
        } as MeasuredInputs),
      ).nationalStandardInputs!

      // GB_TABLE1 没有 cleanedCoal/otherWashedCoal/briquette/otherCoal 四行；
      // 未归一时 resolveOxidationRate 会返回 {value: null}，这里的键就会缺失
      expect(inputs[`${prefix}Of`]).toBe(0.98)
      expect(Object.prototype.hasOwnProperty.call(inputs, `${prefix}Of`)).toBe(true)
    }
  })

  it('fuelTableKey 把五个界面小节全部归一到 rawCoal（归一逻辑的唯一来源）', () => {
    for (const prefix of FUEL_PREFIXES) {
      expect(fuelTableKey(prefix)).toBe('rawCoal')
    }
    expect(GB_TABLE1.rawCoal.oxidationRate).toBe(0.98)
    // 四个非原煤煤种确实不在表 1 里——这正是必须归一的原因
    expect(GB_TABLE1.cleanedCoal).toBeUndefined()
    expect(GB_TABLE1.briquette).toBeUndefined()
  })

  it('四个实测值只填两个时仍返回合法 JSON，缺失键不写 0 / null', () => {
    const json = buildEmissionData({ rawCoalNcv: 20908, rawCoalCarbonPercent: 58.2 })
    expect(json.length).toBeGreaterThan(0)

    const root = parse(json)
    const inputs = root.nationalStandardInputs!
    // 缺消耗量：Cc 仍可推出，但 scope1 不写行（不编造因子）
    expect(inputs.rawCoalNcv).toBe(20908)
    expect(inputs.rawCoalCc).toBe(REF_CC)
    expect(Object.prototype.hasOwnProperty.call(inputs, 'rawCoalFc')).toBe(false)
    expect(root.scope1).toBeUndefined()

    const raw = JSON.parse(json.normalize())
    const flat = JSON.stringify(raw)
    // 不得出现 null 或 0 占位
    expect(flat).not.toContain('null')
    expect(raw.nationalStandardInputs.rawCoalFc).toBeUndefined()
  })

  it('全部为空时返回空字符串（validateEmissionData 据此报「请填写排放数据」）', () => {
    expect(buildEmissionData({})).toBe('')
    expect(buildEmissionData({ rawCoalFc: null, rawCoalNcv: null })).toBe('')
    // 0 / NaN 不算「填了消耗量」以外的东西，但 0 会被写入 nationalStandardInputs
    // （0 是合法消耗量，「本期无消耗」由界面的二态选择负责，不靠这里静默丢弃）
  })

  it('每个煤种的碳氧化率都可被灰渣实测覆盖（0 < ashOf <= 1）', () => {
    const root = parse(
      buildEmissionData({
        rawCoalFc: 1000,
        rawCoalNcv: 20908,
        rawCoalCarbonPercent: 58.2,
        rawCoalAshOf: 0.96,
      }),
    )
    expect(root.nationalStandardInputs!.rawCoalOf).toBe(0.96)
  })

  it('非法数值（NaN / Infinity）按未填处理，不污染载荷', () => {
    const json = buildEmissionData({
      rawCoalFc: Number.NaN,
      rawCoalNcv: Number.POSITIVE_INFINITY,
      rawCoalCarbonPercent: Number.NaN,
    })
    // 三个字段全部非法 → 该煤种视为未填，因而无可写内容
    expect(json).toBe('')

    // 只坏掉一部分时：坏值不进载荷，好值照常进入
    const partial = buildEmissionData({
      rawCoalFc: Number.NaN,
      rawCoalNcv: 20908,
      rawCoalCarbonPercent: 58.2,
    })
    const root = parse(partial)
    expect(Object.prototype.hasOwnProperty.call(root.nationalStandardInputs!, 'rawCoalFc')).toBe(false)
    expect(root.nationalStandardInputs!.rawCoalNcv).toBe(20908)
    expect(partial).not.toContain('NaN')
  })
})

describe('reportPayload.buildTwoNumberEmissionData（两数收敛载荷，与 buildEmissionData 并列）', () => {
  const twoNumberParse = (json: string) =>
    JSON.parse(json) as {
      scope1?: number
      scope2?: Array<{ name: string; activity_data: number; emission_factor: number }>
      scope3?: number
      desulf?: number
      totalEmission?: number
      dataSource?: Record<string, unknown>
      nationalStandardInputs?: Record<string, unknown>
    }

  /** 计划给的两数示例：2000 t 化石燃料 + 42083.1142 MWh 净购入电力 */
  const twoNumberInputs: TwoNumberInputs = {
    fossilEmission: 2000,
    purchasedElectricity: 42083.1142,
  }

  it('两数产出的载荷：scope1 是标量 2000，scope2 乘积 ≈ 24000 且因子为 0.5703', () => {
    const root = twoNumberParse(
      buildTwoNumberEmissionData(twoNumberInputs),
    )

    // REQ-S1-01 的载荷形状就是标量，不是 [{activity_data, emission_factor}]
    expect(root.scope1).toBe(2000)
    expect(root.scope2).toHaveLength(1)
    expect(root.scope2![0].name).toBe('净购入电力')
    expect(root.scope2![0].activity_data).toBe(42083.1142)
    expect(root.scope2![0].emission_factor).toBe(0.5703)

    const scope2Emission = root.scope2![0].activity_data * root.scope2![0].emission_factor
    expect(Math.abs(scope2Emission - 24000)).toBeLessThan(0.01)
    // 两范围相加即报告总排放
    expect(Math.abs(root.scope1! + scope2Emission - 26000)).toBeLessThan(0.01)
  })

  it('两数载荷写入因子三要素，年度与出处来自 systemPresets 常量', () => {
    const inputs = twoNumberParse(
      buildTwoNumberEmissionData(twoNumberInputs),
    ).nationalStandardInputs!

    expect(inputs.gridEmissionFactor).toBe(0.5703)
    expect(inputs.gridEmissionFactor).toBe(inputs.electricityEmissionFactor)
    expect(inputs.gridFactorYear).toBe(2022)
    expect(inputs.gridFactorSource as string).toContain('生态环境部')
  })

  it('fossilEmission 为 0 或缺失时返回空串（不生产后端 19-02 会拒绝的 scope1:0）', () => {
    // 0 不是「本期无直接排放」的替企业声明，而是「没填」——不能写进载荷
    expect(buildTwoNumberEmissionData({ fossilEmission: 0 })).toBe('')
    expect(buildTwoNumberEmissionData({ fossilEmission: 0, purchasedElectricity: 42083.1142 })).toBe('')
    expect(buildTwoNumberEmissionData({})).toBe('')
    expect(buildTwoNumberEmissionData({ fossilEmission: null, purchasedElectricity: 100 })).toBe('')
    expect(buildTwoNumberEmissionData({ fossilEmission: Number.NaN })).toBe('')
  })

  it('载荷不含 templateType / desulf / totalEmission / scope3 键（hasOwnProperty 断言）', () => {
    const root = twoNumberParse(
      buildTwoNumberEmissionData(twoNumberInputs),
    )

    // 两数载荷不是国标模板产物，templateType 是 Phase 21 的职责
    expect(root.nationalStandardInputs!.templateType).toBeUndefined()
    // 缺省即 0 由后端 parsePositiveOrZero 处理；写 0 等于替企业声明「本期无过程排放」
    for (const key of ['desulf', 'totalEmission', 'scope3'] as const) {
      expect(Object.prototype.hasOwnProperty.call(root, key)).toBe(false)
    }
  })

  it('声明 dataSource 时四字段写入顶层，键序固定', () => {
    const root = twoNumberParse(
      buildTwoNumberEmissionData({
        fossilEmission: 2000,
        purchasedElectricity: 42083.1142,
        dataSource: {
          type: 'THIRD_PARTY_REPORT',
          voucherNo: '晋环核告〔2026〕-0123',
          issuer: '山西省生态环境厅',
          issuedOn: '2026-03-15',
        },
      }),
    )

    expect(root.dataSource).toEqual({
      type: 'THIRD_PARTY_REPORT',
      voucherNo: '晋环核告〔2026〕-0123',
      issuer: '山西省生态环境厅',
      issuedOn: '2026-03-15',
    })
    expect(Object.keys(root.dataSource!)).toEqual(['type', 'voucherNo', 'issuer', 'issuedOn'])
  })

  it('未声明 dataSource 时顶层不含该键（与 buildEmissionData 同一契约）', () => {
    const root = twoNumberParse(buildTwoNumberEmissionData({ fossilEmission: 2000 }))

    expect(Object.prototype.hasOwnProperty.call(root, 'dataSource')).toBe(false)
    // 只有直接排放：无 scope2 行，也不编造 nationalStandardInputs
    expect(root.scope2).toBeUndefined()
    expect(Object.prototype.hasOwnProperty.call(root, 'nationalStandardInputs')).toBe(false)
  })

  it('buildEmissionData 未被改写为调用两数构造器（并列新增）', () => {
    // 25 参路径仍是向导的默认路径：同一入参仍产出数组形 scope1
    const root = parse(buildEmissionData(referenceInputs))
    expect(Array.isArray(root.scope1)).toBe(true)
    expect(root.nationalStandardInputs!.templateType).toBe('POWGEN_25')
  })
})

describe('reportPayload.parseTwoNumberEmissionData（两数载荷反解，构造器的对偶）', () => {
  it('构造器产出的载荷能被反解回原样两数（往返一致）', () => {
    const built = buildTwoNumberEmissionData({ fossilEmission: 1200, purchasedElectricity: 5000 })
    const parsed = parseTwoNumberEmissionData(built)

    expect(parsed).not.toBeNull()
    expect(parsed!.fossilEmission).toBe(1200)
    expect(parsed!.purchasedElectricity).toBe(5000)
  })

  it('只有直接排放、无购电量时，电量反解为 null 而不是 0', () => {
    const built = buildTwoNumberEmissionData({ fossilEmission: 2000 })
    const parsed = parseTwoNumberEmissionData(built)

    expect(parsed!.fossilEmission).toBe(2000)
    // 0 会被当作「本期购电量为零」提交出去；null 才是「没填」
    expect(parsed!.purchasedElectricity).toBeNull()
  })

  it('25 参历史载荷（scope1 是数组）不反解，返回 null 由调用方保留原文', () => {
    // 这类报告的两个数无从对应，猜一个值填进表单比留空更危险
    expect(parseTwoNumberEmissionData('{"scope1":[{"activity_data":10,"emission_factor":2}]}')).toBeNull()
  })

  it('空值、非法 JSON、非对象、scope1 缺失都安全返回 null', () => {
    expect(parseTwoNumberEmissionData('')).toBeNull()
    expect(parseTwoNumberEmissionData(null)).toBeNull()
    expect(parseTwoNumberEmissionData(undefined)).toBeNull()
    expect(parseTwoNumberEmissionData('not json')).toBeNull()
    expect(parseTwoNumberEmissionData('[]')).toBeNull()
    expect(parseTwoNumberEmissionData('"str"')).toBeNull()
    expect(parseTwoNumberEmissionData('{"scope2":[]}')).toBeNull()
  })

  it('购电量字段非数值时不编造数字', () => {
    const parsed = parseTwoNumberEmissionData(
      '{"scope1":1200,"nationalStandardInputs":{"purchasedElectricity":"abc"}}',
    )
    expect(parsed!.fossilEmission).toBe(1200)
    expect(parsed!.purchasedElectricity).toBeNull()
  })
})
