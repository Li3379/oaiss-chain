import { describe, it, expect } from 'vitest'
import {
  METHOD_CODE,
  KNOWN_METHOD_VALUES,
  methodLabel,
  isUnlabeledMethod,
} from '../reportMethod'

/**
 * 后端 `CarbonTemplateService.java:332-334` 实际落库的两种导入口径字符串。
 * 逐字复制（注意「25参数」「9参数」之间没有空格，后缀是全角括号「（导入）」）。
 *
 * 这两个值必须被 `methodLabel` 识别——否则 Phase 9/10 的存量导入报告会
 * 全部被标成「未标注口径」（T-15-52）。
 */
const BACKEND_IMPORT_POWGEN = 'GB/T 32150-2015 发电企业25参数国标公式（导入）'
const BACKEND_IMPORT_POWERGRID = 'GB/T 32150-2015 电网企业9参数国标公式（导入）'

describe('reportMethod — 口径落库值与如实反解（REQ-P-10 / 判据 7）', () => {
  describe('METHOD_CODE 常量', () => {
    it('表单主路径落库值为「国标参数法」', () => {
      expect(METHOD_CODE.STANDARD_FORM).toBe('GB/T 32150-2015 国标参数法')
    })

    it('模板导入路径落库值为「国标模板参数法」', () => {
      expect(METHOD_CODE.STANDARD_TEMPLATE).toBe('GB/T 32150-2015 国标模板参数法')
    })

    it('三项落库值都短于后端 calculationMethod 的 100 字符列约束', () => {
      for (const value of Object.values(METHOD_CODE)) {
        expect(value.length).toBeLessThan(100)
      }
    })
  })

  describe('methodLabel 已知值', () => {
    it('METHOD_CODE.STANDARD_FORM → 国标参数法', () => {
      expect(methodLabel(METHOD_CODE.STANDARD_FORM)).toBe('国标参数法')
    })

    it('METHOD_CODE.STANDARD_TEMPLATE → 国标模板参数法', () => {
      expect(methodLabel(METHOD_CODE.STANDARD_TEMPLATE)).toBe('国标模板参数法')
    })

    it('后端发电企业导入字符串 → 国标模板参数法（不是未标注口径）', () => {
      expect(methodLabel(BACKEND_IMPORT_POWGEN)).toBe('国标模板参数法')
      expect(methodLabel(BACKEND_IMPORT_POWGEN)).not.toBe('未标注口径')
    })

    it('后端电网企业导入字符串 → 国标模板参数法（不是未标注口径）', () => {
      expect(methodLabel(BACKEND_IMPORT_POWERGRID)).toBe('国标模板参数法')
      expect(methodLabel(BACKEND_IMPORT_POWERGRID)).not.toBe('未标注口径')
    })

    it('首尾空白被忽略后仍能精确命中', () => {
      expect(methodLabel(`  ${BACKEND_IMPORT_POWGEN}  `)).toBe('国标模板参数法')
    })
  })

  describe('methodLabel 未知值一律「未标注口径」', () => {
    it.each([
      ['空串', ''],
      ['纯空白', '   '],
      ['null', null],
      ['undefined', undefined],
      ['任意未知自由文本', '按老办法估的'],
      ['自称国标但不在白名单', 'GB/T 32150-2015 自定义算法'],
      ['只有标准号前缀', 'GB/T 32150'],
      ['大小写/连字符变体', 'gb/t 32150-2015 国标参数法'],
    ])('%s → 未标注口径', (_desc, raw) => {
      expect(methodLabel(raw as string | null | undefined)).toBe('未标注口径')
    })

    it('未知值绝不被前缀模糊匹配成国标口径', () => {
      // 若是 startsWith('GB/T') 实现，这条会返回国标模板参数法——正是要禁止的伪造
      const fake = 'GB/T 32150-2015 我编的公式'
      expect(methodLabel(fake)).toBe('未标注口径')
      expect(isUnlabeledMethod(fake)).toBe(true)
    })
  })

  describe('methodLabel 永不返回裸标准名兜底', () => {
    it.each([
      '',
      null,
      undefined,
      '任意未知自由文本',
      METHOD_CODE.STANDARD_FORM,
      METHOD_CODE.STANDARD_TEMPLATE,
      BACKEND_IMPORT_POWGEN,
      BACKEND_IMPORT_POWERGRID,
    ])('输入 %s 的返回值不含 GB/T 32150 兜底', (raw) => {
      const label = methodLabel(raw as string | null | undefined)
      expect(label).not.toContain('GB/T 32150')
      // 只可能落在两个已知标签或「未标注口径」
      expect(['国标参数法', '国标模板参数法', '未标注口径']).toContain(label)
    })
  })

  describe('isUnlabeledMethod', () => {
    it('已知落库值返回 false', () => {
      for (const value of KNOWN_METHOD_VALUES) {
        expect(isUnlabeledMethod(value)).toBe(false)
      }
    })

    it('空值与未知文本返回 true', () => {
      expect(isUnlabeledMethod('')).toBe(true)
      expect(isUnlabeledMethod(null)).toBe(true)
      expect(isUnlabeledMethod(undefined)).toBe(true)
      expect(isUnlabeledMethod('随便写的')).toBe(true)
    })
  })

  describe('KNOWN_METHOD_VALUES', () => {
    it('同时包含两个 METHOD_CODE 与两种后端导入字符串（T-15-52 的机械化锚点）', () => {
      expect(KNOWN_METHOD_VALUES).toContain(METHOD_CODE.STANDARD_FORM)
      expect(KNOWN_METHOD_VALUES).toContain(METHOD_CODE.STANDARD_TEMPLATE)
      expect(KNOWN_METHOD_VALUES).toContain(BACKEND_IMPORT_POWGEN)
      expect(KNOWN_METHOD_VALUES).toContain(BACKEND_IMPORT_POWERGRID)
      expect(KNOWN_METHOD_VALUES).toHaveLength(4)
    })
  })
})
