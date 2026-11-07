import { describe, expect, it } from 'vitest'
import {
  CREDIT_FROZEN_BELOW,
  CREDIT_RESTRICTED_BELOW,
  creditConsequence,
} from '../creditConsequence'

/**
 * 四个边界逐条断言：19/20/39/40。
 *
 * 边界取「左闭右开」——恰好等于阈值时不再属于更严格的区间：
 *   19 → frozen（低于 20）
 *   20 → restricted（不再冻结，但仍限制交易）
 *   39 → restricted
 *   40 → normal（解除全部限制）
 * 与 `CreditScoreService#checkThresholds` 的 `<` 比较一致。
 */
describe('creditConsequence（信誉分 → 准入后果）', () => {
  it('阈值常量与后端 CreditScoreService 对齐（20 / 40）', () => {
    expect(CREDIT_FROZEN_BELOW).toBe(20)
    expect(CREDIT_RESTRICTED_BELOW).toBe(40)
    // 冻结阈值必须更严格，否则判断顺序失去意义
    expect(CREDIT_FROZEN_BELOW).toBeLessThan(CREDIT_RESTRICTED_BELOW)
  })

  it('19 → frozen 且禁用交易', () => {
    expect(creditConsequence(19)).toEqual({
      band: 'frozen',
      threshold: CREDIT_FROZEN_BELOW,
      tradeAllowed: false,
    })
  })

  it('20 → restricted 且禁用交易', () => {
    expect(creditConsequence(20)).toEqual({
      band: 'restricted',
      threshold: CREDIT_RESTRICTED_BELOW,
      tradeAllowed: false,
    })
  })

  it('39 → restricted 且禁用交易', () => {
    expect(creditConsequence(39)).toEqual({
      band: 'restricted',
      threshold: CREDIT_RESTRICTED_BELOW,
      tradeAllowed: false,
    })
  })

  it('40 → normal 且允许交易', () => {
    expect(creditConsequence(40)).toEqual({
      band: 'normal',
      threshold: null,
      tradeAllowed: true,
    })
  })

  it('0 分落在 frozen（最低边界）', () => {
    expect(creditConsequence(0).band).toBe('frozen')
  })

  it('高分（85 / 100）落在 normal', () => {
    expect(creditConsequence(85).band).toBe('normal')
    expect(creditConsequence(100).band).toBe('normal')
  })

  it('分数缺失时不猜：unknown + 不允许交易', () => {
    for (const missing of [null, undefined, Number.NaN, 'abc' as unknown as number]) {
      expect(creditConsequence(missing)).toEqual({
        band: 'unknown',
        threshold: null,
        tradeAllowed: false,
      })
    }
  })

  it('数字字符串按数值处理（后端偶有字符串化字段）', () => {
    expect(creditConsequence('35' as unknown as number).band).toBe('restricted')
  })
})
