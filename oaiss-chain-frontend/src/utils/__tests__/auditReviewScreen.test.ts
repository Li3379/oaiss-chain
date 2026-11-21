import { describe, expect, it } from 'vitest'
import {
  buildComparisonRows,
  hasNationalParams,
  REVIEWABLE_STATUSES,
  reviewRoundOf,
} from '../auditReviewScreen'

/**
 * 审核一屏纯函数穷举（REQ-S3-01..04 / 22-UI-SPEC §S1.1 / §S5）。
 *
 * 【为什么这些用例值得写满】
 * 六列 × 七种取值状态的组合在 DOM 上断言不完；而这里的每一个错误都是
 * 「静默错值」——不抛异常，只是在审核员眼前显示一条看似合理的错误信息。
 */
describe('auditReviewScreen / reviewRoundOf', () => {
  /**
   * §S5 六行状态表（公式优先，本表即权威）。「两个标签页」两列的读法是
   * 「同一 row 送入本函数的输出与标签页无关」，因此这里只断言返回值，
   * 并用「函数签名不含 tab 参数」把这条约束钉在类型层。
   */
  it('六行状态表逐行对齐（含 status=4 不发散成第 2 次）', () => {
    // #1 首次待审，lastReviewRound 0 / null → 第 1 次
    expect(reviewRoundOf({ status: 1, lastReviewRound: 0 })).toBe(1)
    expect(reviewRoundOf({ status: 1, lastReviewRound: null })).toBe(1)
    // #2 已被驳回等待重提（status=4, last=1）→ 第 1 次（刚走完第 1 轮）
    expect(reviewRoundOf({ status: 4, lastReviewRound: 1 })).toBe(1)
    // #3 重提后待审（status=1, last=1）→ 第 2 次（修正点）
    expect(reviewRoundOf({ status: 1, lastReviewRound: 1 })).toBe(2)
    // #4 重提后通过/已上链（status=2, last=1）→ 第 2 次
    expect(reviewRoundOf({ status: 2, lastReviewRound: 1 })).toBe(2)
    // #5 重提后通过（status=3, last=2）→ 第 2 次
    expect(reviewRoundOf({ status: 3, lastReviewRound: 2 })).toBe(2)
    // #6 第二次被驳回（status=4, last=2）→ 第 2 次（公式对任意 N 成立）
    expect(reviewRoundOf({ status: 4, lastReviewRound: 2 })).toBe(2)
  })

  it('lastReviewRound 为 null / undefined 时按 0 兜底，最小显示第 1 次', () => {
    expect(reviewRoundOf({ status: 1 })).toBe(1)
    expect(reviewRoundOf({ status: 3, lastReviewRound: undefined })).toBe(1)
    expect(reviewRoundOf(null)).toBe(1)
    expect(reviewRoundOf(undefined)).toBe(1)
  })

  it('第三次驳回仍按公式给出第 3 次（不是「最多 2 次」的二分特例）', () => {
    expect(reviewRoundOf({ status: 4, lastReviewRound: 3 })).toBe(3)
    expect(reviewRoundOf({ status: 1, lastReviewRound: 2 })).toBe(3)
  })

  it('同一 row 的返回值与「此刻在哪个队列」无关（签名不含 activeTab）', () => {
    const row = { status: 1, lastReviewRound: 1 }
    // 两次独立调用必须同值：函数没有任何外部状态或 tab 分支
    expect(reviewRoundOf(row)).toBe(reviewRoundOf({ ...row }))
    // 类型层约束：函数只接受 status + lastReviewRound；多余属性不参与计算
    expect(reviewRoundOf({ ...row, activeTab: 'all' } as unknown as typeof row)).toBe(2)
    expect(reviewRoundOf({ ...row, activeTab: 'pending' } as unknown as typeof row)).toBe(2)
    // REVIEWABLE_STATUSES 从本模块导出，AuditList.vue 改为 import 而非本地再定义一份
    expect([...REVIEWABLE_STATUSES].sort()).toEqual([1, 2])
  })
})

describe('auditReviewScreen / hasNationalParams', () => {
  it('历史 25 参载荷（有 templateType）→ true', () => {
    expect(hasNationalParams(JSON.stringify({
      nationalStandardInputs: { templateType: 'POWGEN_25', rawCoalNcv: 20000 },
    }))).toBe(true)
    expect(hasNationalParams(JSON.stringify({
      nationalStandardInputs: { templateType: 'POWERGRID_9' },
    }))).toBe(true)
  })

  it('两数载荷（有 nationalStandardInputs 但无 templateType）→ false', () => {
    // 这是本模块最重要的一条：两数载荷**确实带** nationalStandardInputs，
    // 按「有没有该节点」判断会把两数报告误挂 25 参明细面板（REQ-S3-03 禁止）
    expect(hasNationalParams(JSON.stringify({
      scope1: 2000,
      nationalStandardInputs: {
        purchasedElectricity: 12345,
        electricityEmissionFactor: 0.5703,
        gridEmissionFactor: 0.5703,
        gridFactorYear: 2022,
        gridFactorSource: '生态环境部 2023-02-04 通知（环办气候函）',
      },
    }))).toBe(false)
  })

  it('templateType 为空串 / 纯空白 → false（空模板不算 25 参报告）', () => {
    expect(hasNationalParams(JSON.stringify({
      nationalStandardInputs: { templateType: '' },
    }))).toBe(false)
    expect(hasNationalParams(JSON.stringify({
      nationalStandardInputs: { templateType: '   ' },
    }))).toBe(false)
  })

  it('坏 JSON / 无 emissionData / 无 nationalStandardInputs → false', () => {
    expect(hasNationalParams('not-json')).toBe(false)
    expect(hasNationalParams('')).toBe(false)
    expect(hasNationalParams(null)).toBe(false)
    expect(hasNationalParams(undefined)).toBe(false)
    expect(hasNationalParams(JSON.stringify({ scope1: 2000 }))).toBe(false)
  })
})

describe('auditReviewScreen / buildComparisonRows', () => {
  const declaredWithVoucher = {
    type: 'THIRD_PARTY_REPORT',
    voucherNo: '晋环核告〔2026〕-0123',
    issuer: '山西省生态环境厅',
    issuedOn: '2026-03-15',
  }
  const declaredWithoutVoucher = { type: 'METERED', voucherNo: '' }

  /**
   * §S1.1 枚举完备性表 #1–#7。判定的两个自变量是「本期该行 → 有值 / null」与
   * 「上期该行 → 有值 / null」；「都有值」再按差值拆成一致 / 不一致，共 5 格，
   * 外加「整份 priorEmission === null」的两个整列形态。
   */
  it('#1 两侧有值且差 ≤ 0.005 → 一致 + 差异原因「—」', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2000.004, scope2Emission: 7000, totalEmission: 9000.004 },
      { scope1Emission: 2000, scope2Emission: 7000, totalEmission: 9000 },
      declaredWithVoucher,
    )
    const scope1 = rows.find((r) => r.itemKey === 'auditReview.rowScope1')!
    expect(scope1.consistency).toBe('consistent')
    expect(scope1.reason).toEqual({ key: null, literal: '—' })
    expect(scope1.deltaText).toBe('+0.00（+0.00%）')
  })

  it('#2 两侧有值且差 > 0.005 → 不一致 + 已声明含凭证（R2）', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2100, scope2Emission: 7000, totalEmission: 9100 },
      { scope1Emission: 2000, scope2Emission: 7000, totalEmission: 9000 },
      declaredWithVoucher,
    )
    const scope1 = rows.find((r) => r.itemKey === 'auditReview.rowScope1')!
    expect(scope1.consistency).toBe('inconsistent')
    expect(scope1.reason.key).toBe('auditReview.reasonBasisWithVoucher')
    expect(scope1.reason.params).toEqual({
      type: 'twoNumber.sourceTypeThirdPartyReport',
      voucherNo: '晋环核告〔2026〕-0123',
    })
    expect(scope1.deltaText).toBe('+100.00（+5.00%）')
  })

  it('#2b 不一致 + 已声明但无凭证 → R3（本期依据：{type}）', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2100, totalEmission: 2100 },
      { scope1Emission: 2000, totalEmission: 2000 },
      declaredWithoutVoucher,
    )
    const scope1 = rows.find((r) => r.itemKey === 'auditReview.rowScope1')!
    expect(scope1.reason.key).toBe('auditReview.reasonBasis')
    expect(scope1.reason.params).toEqual({ type: 'twoNumber.sourceTypeMetered' })
  })

  it('#2c 不一致 + 未声明来源 → R4（复用 sourceUndeclared，不新建同义键）', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2100, totalEmission: 2100 },
      { scope1Emission: 2000, totalEmission: 2000 },
      null,
    )
    expect(rows[0].consistency).toBe('inconsistent')
    expect(rows[0].reason).toEqual({ key: 'auditReview.sourceUndeclared' })
  })

  it('#3 本期有值、上期 null → 不可比 + R6「—」', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2000, scope2Emission: 7000, totalEmission: 9000 },
      { scope1Emission: 2000, scope2Emission: null, totalEmission: 9000 },
      declaredWithVoucher,
    )
    const scope2 = rows.find((r) => r.itemKey === 'auditReview.rowScope2')!
    expect(scope2.consistency).toBe('uncomparable')
    expect(scope2.reason).toEqual({ key: null, literal: '—' })
    expect(scope2.deltaText).toBeNull()
  })

  it('#4 本期 null、上期有值 → 不可比 + R5「本期未申报」（常规态，非边角）', () => {
    // 纯自供电企业：buildTwoNumberEmissionData 在 purchasedElectricity 缺失时
    // 整段不写 scope2，因此 scope2Emission 恒为 null
    const rows = buildComparisonRows(
      { scope1Emission: 2000, scope2Emission: null, totalEmission: 2000 },
      { scope1Emission: 1900, scope2Emission: 5000, totalEmission: 6900 },
      declaredWithVoucher,
    )
    const scope2 = rows.find((r) => r.itemKey === 'auditReview.rowScope2')!
    expect(scope2.current).toBeNull()
    expect(scope2.consistency).toBe('uncomparable')
    expect(scope2.reason).toEqual({ key: 'auditReview.reasonCurrentUndeclared' })
    expect(scope2.deltaText).toBeNull()
  })

  it('#5 两侧 null → R5 优先于 R6（本期缺失是确定事实）', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2000, scope2Emission: null, totalEmission: 2000 },
      { scope1Emission: 2000, scope2Emission: null, totalEmission: 2000 },
      declaredWithVoucher,
    )
    const scope2 = rows.find((r) => r.itemKey === 'auditReview.rowScope2')!
    expect(scope2.consistency).toBe('uncomparable')
    expect(scope2.reason).toEqual({ key: 'auditReview.reasonCurrentUndeclared' })
  })

  it('#6 整份 priorEmission === null 且本期每行有值 → 整列 R6「—」', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2000, scope2Emission: 7000, totalEmission: 9000 },
      null,
      declaredWithVoucher,
    )
    expect(rows.every((r) => r.prior === null)).toBe(true)
    expect(rows.every((r) => r.consistency === 'uncomparable')).toBe(true)
    expect(rows.every((r) => r.reason.key === null && r.reason.literal === '—')).toBe(true)
    expect(rows.every((r) => r.deltaText === null)).toBe(true)
  })

  it('#7 整份 priorEmission === null 且本期某行 null → 该行 R5', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2000, scope2Emission: null, totalEmission: 2000 },
      null,
      declaredWithVoucher,
    )
    const scope2 = rows.find((r) => r.itemKey === 'auditReview.rowScope2')!
    expect(scope2.reason).toEqual({ key: 'auditReview.reasonCurrentUndeclared' })
    const scope1 = rows.find((r) => r.itemKey === 'auditReview.rowScope1')!
    expect(scope1.reason.key).toBeNull()
  })

  /** 行集：3 行 / 4 行 / 5 行的边界 */
  it('scope3 为 0 或 null 时不渲染该行；过程排放为极小值时不渲染 → 只剩 3 行', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2000, scope2Emission: 7000, scope3Emission: 0, totalEmission: 9000 },
      null,
      null,
    )
    expect(rows.map((r) => r.itemKey)).toEqual([
      'auditReview.rowScope1',
      'auditReview.rowScope2',
      'auditReview.rowTotal',
    ])
    // 过程排放 = 9000 − 2000 − 7000 − 0 = 0 → 不渲染
    expect(rows.some((r) => r.itemKey === 'auditReview.rowProcess')).toBe(false)
  })

  it('过程排放为 0.00005 时不渲染（阈值 0.0001）', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2000, scope2Emission: 7000, totalEmission: 9000.00005 },
      null,
      null,
    )
    expect(rows.some((r) => r.itemKey === 'auditReview.rowProcess')).toBe(false)
  })

  it('scope3 有值 → 4 行；再叠加过程排放 → 5 行，且顺序固定', () => {
    const fourRows = buildComparisonRows(
      { scope1Emission: 2000, scope2Emission: 7000, scope3Emission: 500, totalEmission: 9500 },
      null,
      null,
    )
    expect(fourRows.map((r) => r.itemKey)).toEqual([
      'auditReview.rowScope1',
      'auditReview.rowScope2',
      'auditReview.rowScope3',
      'auditReview.rowTotal',
    ])

    const fiveRows = buildComparisonRows(
      { scope1Emission: 2000, scope2Emission: 7000, scope3Emission: 500, totalEmission: 10000 },
      null,
      null,
    )
    expect(fiveRows.map((r) => r.itemKey)).toEqual([
      'auditReview.rowScope1',
      'auditReview.rowScope2',
      'auditReview.rowScope3',
      'auditReview.rowProcess',
      'auditReview.rowTotal',
    ])
    // 过程排放 = 10000 − 2000 − 7000 − 500 = 500
    expect(fiveRows.find((r) => r.itemKey === 'auditReview.rowProcess')!.current).toBe(500)
  })

  it('总量行标记 isTotal（模板据此加 Heading 档与 tabular-nums）', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2000, scope2Emission: 7000, totalEmission: 9000 },
      null,
      null,
    )
    expect(rows.filter((r) => r.isTotal)).toHaveLength(1)
    expect(rows[rows.length - 1].isTotal).toBe(true)
    expect(rows.slice(0, -1).every((r) => !r.isTotal)).toBe(true)
  })

  it('null 绝不渲染成 0：current / prior 保持 null 供模板渲染未申报 / 无上期', () => {
    const rows = buildComparisonRows(
      { scope1Emission: null, scope2Emission: null, totalEmission: null },
      null,
      null,
    )
    expect(rows.every((r) => r.current === null)).toBe(true)
    expect(rows.every((r) => r.prior === null)).toBe(true)
    // 任何一格都不得被填成 0——补 0 等于替企业声明「本期确实无此项排放」
    expect(rows.some((r) => r.current === 0)).toBe(false)
  })

  it('变化幅度：上期为 0 → null（模板渲染「不适用」），不产生 Infinity/NaN', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 100, totalEmission: 100 },
      { scope1Emission: 0, totalEmission: 0 },
      null,
    )
    const scope1 = rows.find((r) => r.itemKey === 'auditReview.rowScope1')!
    expect(scope1.consistency).toBe('inconsistent')
    expect(scope1.deltaText).toBeNull()
  })

  it('变化幅度：负向差异的符号与绝对值一致（不出现 +0.00（-0.01%））', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 999.996, totalEmission: 999.996 },
      { scope1Emission: 1000, totalEmission: 1000 },
      null,
    )
    const scope1 = rows.find((r) => r.itemKey === 'auditReview.rowScope1')!
    // 绝对差 0.004 ≤ 0.005 → 一致，百分比与绝对差同为 0，符号必须一致
    expect(scope1.consistency).toBe('consistent')
    expect(scope1.deltaText).toBe('+0.00（+0.00%）')
  })

  it('变化幅度：负向差异格式为 -1,234.56（-12.34%）', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 8765.44, totalEmission: 8765.44 },
      { scope1Emission: 10000, totalEmission: 10000 },
      null,
    )
    const scope1 = rows.find((r) => r.itemKey === 'auditReview.rowScope1')!
    expect(scope1.deltaText).toBe('-1,234.56（-12.35%）')
  })

  it('未知来源类型原样透出（便于诊断后端下发了未映射的枚举）', () => {
    const rows = buildComparisonRows(
      { scope1Emission: 2100, totalEmission: 2100 },
      { scope1Emission: 2000, totalEmission: 2000 },
      { type: 'SOME_NEW_TYPE' },
    )
    expect(rows[0].reason.params).toEqual({ type: 'SOME_NEW_TYPE' })
  })
})
