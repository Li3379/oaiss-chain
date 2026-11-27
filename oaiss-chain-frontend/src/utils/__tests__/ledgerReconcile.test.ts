import { describe, it, expect } from 'vitest'
import {
  reconcileLedger,
  reconcileAccountIdentity,
  ledgerStatusTagType,
  ledgerBreakRowIds,
  LEDGER_STATUS_KEYS,
  LEDGER_EPSILON_COIN,
  LEDGER_EPSILON_QUOTA,
  type LedgerEntry,
} from '../ledgerReconcile'

/** 造一笔流水：只需 before/after/时间/序号，label 用 ID 便于断言指针 */
function entry(id: number, before: number | null, after: number | null, at: string): LedgerEntry {
  return { id, before, after, at, label: `CCT${id}` }
}

/** 连续三笔：50 → 100 → 70 */
const continuous: LedgerEntry[] = [
  entry(1, 0, 50, '2026-11-03T10:00:00'),
  entry(2, 50, 100, '2026-11-03T10:01:00'),
  entry(3, 100, 70, '2026-11-03T10:02:00'),
]

describe('reconcileLedger 账本对账', () => {
  it('连续流水的首尾相接 → MATCHED，checked 计入全部笔数', () => {
    const recon = reconcileLedger(continuous, { isNewestPage: true, currentBalance: 70 })

    expect(recon.status).toBe('MATCHED')
    expect(recon.checked).toBe(3)
    expect(recon.breaks).toEqual([])
    expect(recon.reason).toBeNull()
  })

  it('中间缺一笔 → CHAIN_BREAK，指针指向较新那笔，差额带符号', () => {
    const broken: LedgerEntry[] = [
      entry(1, 0, 100, '2026-11-03T10:00:00'),
      // 少了 after=100 → before=70 之间漏记的 30 枚
      entry(2, 70, 40, '2026-11-03T10:01:00'),
    ]

    const recon = reconcileLedger(broken)

    expect(recon.status).toBe('CHAIN_BREAK')
    expect(recon.breaks).toHaveLength(1)
    const [item] = recon.breaks
    expect(item.kind).toBe('CHAIN_BREAK')
    expect(item.rowId).toBe(2)
    expect(item.counterRowId).toBe(1)
    expect(item.expected).toBe(100)
    expect(item.actual).toBe(70)
    expect(item.delta).toBe(-30)
    expect(item.at).toBe('2026-11-03T10:01:00')
  })

  it('末笔之后余额仍有变动 → BALANCE_GAP（冻结 300 的典型场景）', () => {
    const recon = reconcileLedger([entry(1, 0, 70, '2026-11-03T10:00:00')], {
      isNewestPage: true,
      currentBalance: 0,
    })

    expect(recon.status).toBe('BALANCE_GAP')
    expect(recon.breaks).toHaveLength(1)
    expect(recon.breaks[0].kind).toBe('BALANCE_GAP')
    expect(recon.breaks[0].rowId).toBe(1)
    expect(recon.breaks[0].counterRowId).toBeNull()
    expect(recon.breaks[0].delta).toBe(-70)
  })

  it('倒序输入（模拟 Repository 的 OrderByCreatedAtDesc）仍判同一结果', () => {
    const recon = reconcileLedger([...continuous].reverse(), {
      isNewestPage: true,
      currentBalance: 70,
    })

    expect(recon.status).toBe('MATCHED')
    expect(recon.checked).toBe(3)
  })

  it('同秒内多笔按 id 定序，不因时间相同时序抖动而误判', () => {
    const sameSecond: LedgerEntry[] = [
      entry(2, 50, 80, '2026-11-03T10:00:00'),
      entry(1, 10, 50, '2026-11-03T10:00:00'),
    ]

    const recon = reconcileLedger(sameSecond)

    expect(recon.status).toBe('MATCHED')
  })

  it('类型筛选后的子集 → UNVERIFIABLE/FILTERED，且一条断点都不产生', () => {
    const recon = reconcileLedger(continuous, {
      isNewestPage: true,
      currentBalance: 70,
      nonContiguous: true,
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('FILTERED')
    expect(recon.breaks).toEqual([])
    expect(recon.checked).toBe(0)
  })

  it('还有更早流水未加载 → UNVERIFIABLE/PARTIAL，checked 仍计数', () => {
    const recon = reconcileLedger(continuous, { isNewestPage: true, hasOlderRows: true })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('PARTIAL')
    expect(recon.checked).toBe(3)
    expect(recon.breaks).toEqual([])
  })

  it('非最新页不做期末比对（末笔不是最新一笔）', () => {
    // 第 2 页的末笔 after=70 与当前余额 0 不等，但这不是差异——不能报 BALANCE_GAP
    const recon = reconcileLedger(continuous, { isNewestPage: false, currentBalance: 0 })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('PARTIAL')
    expect(recon.breaks).toEqual([])
  })

  it('空流水 → UNVERIFIABLE/EMPTY，不显示「已对平」', () => {
    const recon = reconcileLedger([])

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('EMPTY')
    expect(recon.checked).toBe(0)
    expect(recon.breaks).toEqual([])
  })

  it('缺值的一笔不参与比对，也不被当成 0', () => {
    const recon = reconcileLedger([
      entry(1, null, null, '2026-11-03T10:00:00'),
      entry(2, 30, 50, '2026-11-03T10:01:00'),
    ], { isNewestPage: true, currentBalance: 50 })

    // (1) 的 after 为 null → 与 (2) 的 before 无法比对，不算断裂；
    // (2) 的 after=50 等于当前余额 → 整本账只能说「本页没发现问题」
    expect(recon.breaks).toEqual([])
    expect(recon.status).toBe('MATCHED')
  })
})

/**
 * 审计起点切段（cutover）。
 *
 * <p>这组用例守的是本轮最容易做错的一件事：把「历史编造值造成的断裂」和
 * 「cutover 之后的真断裂」区分开。前者不能报红（面板会永远红，信号失效），
 * 后者绝不能吞（吞掉就是假绿，正是本轮要消灭的东西）。
 */
describe('reconcileLedger 审计起点切段', () => {
  const AUDIT_FROM = '2026-11-26T00:00:00+08:00'

  it('历史段里的断裂不产生 CHAIN_BREAK，只如实计入 historyCount', () => {
    const rows: LedgerEntry[] = [
      // 历史区间：D2/D3 留下的编造值，必然接不上
      entry(1, 0, 100, '2026-11-10T10:00:00'),
      entry(2, 70, 40, '2026-11-11T10:00:00'),
      // cutover 之后：真值，首尾相接
      entry(3, 40, 70, '2026-11-27T10:00:00'),
      entry(4, 70, 60, '2026-11-28T10:00:00'),
    ]

    const recon = reconcileLedger(rows, {
      isNewestPage: true,
      currentBalance: 60,
      auditFrom: AUDIT_FROM,
    })

    expect(recon.breaks).toEqual([])
    expect(recon.status).toBe('MATCHED')
    expect(recon.historyCount).toBe(2)
    // checked 只统计真正参与判定的笔数，不能把历史笔数混进来
    expect(recon.checked).toBe(2)
  })

  it('整段皆历史 → UNVERIFIABLE/HISTORY，绝不返回 MATCHED', () => {
    const rows: LedgerEntry[] = [
      entry(1, 0, 100, '2026-11-10T10:00:00'),
      entry(2, 70, 40, '2026-11-11T10:00:00'),
    ]

    const recon = reconcileLedger(rows, {
      isNewestPage: true,
      currentBalance: 40,
      auditFrom: AUDIT_FROM,
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('HISTORY')
    expect(recon.checked).toBe(0)
    expect(recon.historyCount).toBe(2)
    expect(recon.breaks).toEqual([])
  })

  it('cutover 之后仍存在真断裂 → 照样 CHAIN_BREAK（防止「一切都算历史」的假绿）', () => {
    const rows: LedgerEntry[] = [
      entry(1, 0, 100, '2026-11-10T10:00:00'), // 历史
      entry(2, 100, 80, '2026-11-27T10:00:00'), // audited：与上一笔跨段，不算断（起点边界）
      entry(3, 50, 40, '2026-11-28T10:00:00'), // audited：80 → 50 是真断
    ]

    const recon = reconcileLedger(rows, {
      isNewestPage: true,
      currentBalance: 40,
      auditFrom: AUDIT_FROM,
    })

    expect(recon.status).toBe('CHAIN_BREAK')
    expect(recon.breaks).toHaveLength(1)
    expect(recon.breaks[0].kind).toBe('CHAIN_BREAK')
    expect(recon.breaks[0].rowId).toBe(3)
    expect(recon.breaks[0].counterRowId).toBe(2)
    expect(recon.historyCount).toBe(1)
  })

  it('期末比对只看 audited 段末笔：历史末笔不等于当前余额不算差额', () => {
    const rows: LedgerEntry[] = [
      entry(1, 0, 100, '2026-11-10T10:00:00'), // 历史末笔 after=100
      entry(2, 100, 60, '2026-11-27T10:00:00'),
    ]

    const recon = reconcileLedger(rows, {
      isNewestPage: true,
      currentBalance: 60,
      auditFrom: AUDIT_FROM,
    })

    expect(recon.breaks).toEqual([])
    expect(recon.status).toBe('MATCHED')
  })

  it('时间戳不可解析的笔留在 audited 段（判不了先后就不许藏进历史）', () => {
    const rows: LedgerEntry[] = [
      entry(1, 0, 100, 'not-a-date'),
      entry(2, 70, 40, '2026-11-27T10:00:00'),
    ]

    const recon = reconcileLedger(rows, { auditFrom: AUDIT_FROM })

    expect(recon.historyCount).toBe(0)
    expect(recon.status).toBe('CHAIN_BREAK')
  })

  it('不传 auditFrom 时行为与切段前一致（全部参与判定）', () => {
    const recon = reconcileLedger([
      entry(1, 0, 100, '2026-11-10T10:00:00'),
      entry(2, 70, 40, '2026-11-11T10:00:00'),
    ], { isNewestPage: true, currentBalance: 40 })

    expect(recon.status).toBe('CHAIN_BREAK')
    expect(recon.historyCount).toBe(0)
    expect(recon.checked).toBe(2)
  })
})

describe('reconcileLedger 精度容差', () => {
  it('碳币 2 位小数：差 0.004 视为相等，0.02 判断裂', () => {
    const withinTolerance = reconcileLedger([
      entry(1, 0, 100, '2026-11-03T10:00:00'),
      entry(2, 100.004, 90, '2026-11-03T10:01:00'),
    ])
    expect(withinTolerance.status).toBe('MATCHED')

    const beyondTolerance = reconcileLedger([
      entry(1, 0, 100, '2026-11-03T10:00:00'),
      entry(2, 100.02, 90, '2026-11-03T10:01:00'),
    ])
    expect(beyondTolerance.status).toBe('CHAIN_BREAK')
    expect(beyondTolerance.breaks[0].delta).toBeCloseTo(0.02, 6)
  })

  it('配额 4 位小数：epsilon=0.00005 下 0.00004 视为相等', () => {
    const recon = reconcileLedger([
      entry(1, 0, 12.5, '2026-11-03T10:00:00'),
      entry(2, 12.50004, 10, '2026-11-03T10:01:00'),
    ], { epsilon: LEDGER_EPSILON_QUOTA })

    expect(recon.status).toBe('MATCHED')
  })

  it('碳币默认容差取 2 位小数的半分位', () => {
    expect(LEDGER_EPSILON_COIN).toBe(0.005)
    expect(LEDGER_EPSILON_QUOTA).toBe(0.00005)
  })
})

describe('reconcileAccountIdentity 恒等式校验', () => {
  it('累计发放 − 累计回收 − 累计消费 = 可用 + 冻结 → MATCHED', () => {
    const result = reconcileAccountIdentity({
      issued: 300,
      clawback: 200,
      spent: 100,
      available: 0,
      frozen: 0,
    })

    expect(result.expected).toBe(0)
    expect(result.actual).toBe(0)
    expect(result.residual).toBe(0)
    expect(result.status).toBe('MATCHED')
  })

  it('口径外变动（出售配额所得）→ EQUATION_GAP，残差带符号', () => {
    const result = reconcileAccountIdentity({
      issued: 300,
      clawback: 200,
      spent: 100,
      available: 50,
      frozen: 0,
    })

    expect(result.residual).toBe(50)
    expect(result.status).toBe('EQUATION_GAP')
  })
})

describe('共用渲染表', () => {
  it('五类状态都有 i18n 键，且色映射沿用 success/danger/warning/info 四档', () => {
    expect(Object.keys(LEDGER_STATUS_KEYS)).toHaveLength(5)
    expect(ledgerStatusTagType('MATCHED')).toBe('success')
    expect(ledgerStatusTagType('CHAIN_BREAK')).toBe('danger')
    expect(ledgerStatusTagType('BALANCE_GAP')).toBe('warning')
    expect(ledgerStatusTagType('UNVERIFIABLE')).toBe('info')
    // 口径差额不是事实缺陷，用 info 而不是 danger
    expect(ledgerStatusTagType('EQUATION_GAP')).toBe('info')
  })

  it('断点行集合同一取法：较新一笔与配对的较旧一笔都在内', () => {
    const recon = reconcileLedger([
      entry(1, 0, 100, '2026-11-03T10:00:00'),
      entry(2, 70, 40, '2026-11-03T10:01:00'),
    ])

    expect([...ledgerBreakRowIds(recon)].sort()).toEqual([1, 2])
    expect(ledgerBreakRowIds(null).size).toBe(0)
  })
})
