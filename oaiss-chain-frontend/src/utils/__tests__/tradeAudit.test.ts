import { describe, expect, it } from 'vitest'
import { riskReasonLabel } from '../tradeAudit'

/**
 * 风险理由的「码 → 中文词条」渲染（A4）。
 *
 * 缺陷现场：后端 `trade_audit.risk_reasons` 存的是机器码串
 * （`["LARGE_AMOUNT(1500>=1000)","PRICE_DEVIATION(30%>20%)"]`），
 * 而审核台此前把整串原样塞进 `<el-tag>{{ reason }}</el-tag>`——
 * 审核员看到的是一行英文码加括号表达式，不是「大额成交」这种可判断的中文。
 *
 * 已有的 `tradeAudit.reason.*` 五个词条（zh-CN.ts:2653）此前只被驳回下拉使用，
 * 风险理由列完全没走 i18n。本组用例锁住「风险理由也走同一套词条」这条契约。
 *
 * 这里用假 `t` 返回 key 本身，断言的是**组件向 i18n 要了哪个 key**，
 * 而不是某个具体译文——译文改动不该让契约测试变红。
 */
const fakeT = (key: string) => key

describe('riskReasonLabel（风险理由 → i18n 词条）', () => {
  it('带括号证据的码：码走词条，括号里的数值证据保留', () => {
    // 括号里是「为什么命中」的依据（1500 吨 >= 1000 吨阈值），审核员需要它；
    // 但码本身必须是中文词条，不能是 LARGE_AMOUNT。
    expect(riskReasonLabel('LARGE_AMOUNT(1500>=1000)', fakeT)).toBe(
      'tradeAudit.reason.LARGE_AMOUNT(1500>=1000)',
    )
    expect(riskReasonLabel('PRICE_DEVIATION(30%>20%)', fakeT)).toBe(
      'tradeAudit.reason.PRICE_DEVIATION(30%>20%)',
    )
  })

  it('不带括号的纯码：整串就是一个词条', () => {
    expect(riskReasonLabel('WASH_TRADING', fakeT)).toBe('tradeAudit.reason.WASH_TRADING')
    expect(riskReasonLabel('LOW_CREDIT', fakeT)).toBe('tradeAudit.reason.LOW_CREDIT')
    expect(riskReasonLabel('OTHER', fakeT)).toBe('tradeAudit.reason.OTHER')
  })

  it('未知码不丢信息：退回原文（审核员宁可看到脏文本，也不能看到空白）', () => {
    // 后端将来若新增一类理由而前端词条还没跟上，不能渲染成空标签。
    expect(riskReasonLabel('SOME_FUTURE_CODE', fakeT)).toBe('SOME_FUTURE_CODE')
    // 历史脏数据（非 JSON 数组里的原始文本）
    expect(riskReasonLabel('"LOW_CREDIT"', fakeT)).toBe('"LOW_CREDIT"')
  })

  it('空值渲染为空串，不产生空白标签', () => {
    expect(riskReasonLabel('', fakeT)).toBe('')
    expect(riskReasonLabel('   ', fakeT)).toBe('')
  })
})
