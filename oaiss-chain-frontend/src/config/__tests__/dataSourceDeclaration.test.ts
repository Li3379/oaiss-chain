import { describe, it, expect } from 'vitest'
import { buildDataSource, DATA_SOURCE_TYPE } from '../reportPayload'

/**
 * 数据来源声明构造器（D-19-01 / REQ-S1-05）。
 *
 * ## 这三条用例各自钉住什么
 *
 * 1. **接受任意凭证文本**——`晋环核告〔2026〕-0123` 必须原样返回。凭证编号格式
 *    五花八门（全角方括号、连字符、空格、中文数字），任何正则都会误拒；
 *    D-19-01 明令「不做格式校验」。这条用例让「顺手加个校验」立刻变红。
 * 2. **拒绝未知枚举**——`MANUAL` 不是三个固定值之一，返回 null 而不是原样透传。
 *    一旦放行，后端 `readDataNode` 的 `type` 判定会把它当成一份可判定的声明
 *    写进签名载荷，而审核员无法据此机器判断「这数据凭什么可信」。
 * 3. **不写空字符串字段**——只给 `type` 时对象恰有一个键。空串会让载荷键集
 *    随「用户点没点过那个输入框」变化，而键集变化会改变签名文本。
 *
 * 本文件只测构造器，不测 `buildEmissionData` / `buildTwoNumberEmissionData`
 * 的载荷形状（那两条路径已有覆盖）——职责单一，失败时才能一眼定位。
 */
describe('buildDataSource — 数据来源声明构造器', () => {
  it('三个枚举值都原样返回，且含连字符前缀的凭证编号不被拒绝、不被改写', () => {
    const voucherNo = '晋环核告〔2026〕-0123'

    for (const type of Object.values(DATA_SOURCE_TYPE)) {
      const result = buildDataSource({
        type,
        voucherNo,
        issuer: '山西省生态环境厅',
        issuedOn: '2026-03-15',
      })

      expect(result).toEqual({
        type,
        voucherNo,
        issuer: '山西省生态环境厅',
        issuedOn: '2026-03-15',
      })
      // 逐字相等：这条断言禁止任何正则清洗（去空格、去连字符、补括号）
      expect(result?.voucherNo).toBe(voucherNo)
    }
  })

  it('未知枚举返回 null，不原样透传', () => {
    const result = buildDataSource({
      // @ts-expect-error — 故意越过类型约束，模拟来自表外的脏值
      type: 'MANUAL',
      voucherNo: 'X-1',
    })

    expect(result).toBeNull()
  })

  it('只给 type 时对象恰好只有 type 一个键（空字符串凭证不写入）', () => {
    const result = buildDataSource({ type: DATA_SOURCE_TYPE.METERED })

    expect(result).toEqual({ type: DATA_SOURCE_TYPE.METERED })
    expect(Object.keys(result ?? {})).toEqual(['type'])
  })
})
