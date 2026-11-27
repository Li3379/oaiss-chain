import { describe, it, expect } from 'vitest'
import {
  FREEZE_TX_TYPE_FREEZE,
  FREEZE_TX_TYPE_SETTLE_FROZEN,
  FREEZE_TX_TYPE_TRANSFER_FROZEN_OUT,
  FREEZE_TX_TYPE_UNFREEZE,
  ORDER_STATUS_CANCELLED,
  freezeReconTagType,
  mulQtyPrice,
  reconcileFreezeConservation,
  reconcileOrderFreeze,
  type FreezeLedgerRow,
  type FreezeMatchRow,
  type FreezeOrderRow,
  type PendingTradeRow,
} from '../freezeReconcile'

const AUDIT_FROM = '2026-11-26T00:00:00+08:00'
const AFTER = '2026-11-27T10:00:00+08:00'
const BEFORE = '2026-11-01T10:00:00+08:00'

/** 造一条冻结类流水 */
function row(txType: number, amount: number, extra: Partial<FreezeLedgerRow> = {}): FreezeLedgerRow {
  return { id: 1000 + txType + Math.round(amount * 100), txType, amount, at: AFTER, ...extra }
}

/** 造一笔买入挂单 */
function order(extra: Partial<FreezeOrderRow> = {}): FreezeOrderRow {
  return {
    id: 1,
    orderNo: 'B001',
    direction: 1,
    price: 100,
    quantity: 10,
    matchedQuantity: 0,
    frozenAmount: 1000,
    status: 0,
    createdAt: AFTER,
    ...extra,
  }
}

/** 造一条撮合结果 */
function match(extra: Partial<FreezeMatchRow> = {}): FreezeMatchRow {
  return {
    id: 9,
    buyOrderId: 1,
    buyerId: 8,
    matchedQuantity: 4,
    settlementPrice: 100,
    totalAmount: 400,
    ...extra,
  }
}

/** 造一条待审拍卖交易（/trade/my-trades?tradeType=1&status=1&identity=buyer 的映射） */
function pending(extra: Partial<PendingTradeRow> = {}): PendingTradeRow {
  return {
    id: 71,
    tradeType: 1,
    status: 1,
    buyerId: 8,
    totalAmount: 320,
    auditStatus: 1,
    ...extra,
  }
}

/** 齐全的取数默认值（避免每条用例重复写四个闸门字段） */
const fullFetch = {
  ordersComplete: true,
  matchesComplete: true,
  pendingTrades: [] as PendingTradeRow[],
  pendingComplete: true,
  selfUserId: 8,
  auditFrom: AUDIT_FROM,
}

describe('reconcileFreezeConservation（L2 冻结守恒式）', () => {
  it('1. 8=300 / 9=50 / 10=200 / 11=30，账户 20 → MATCHED，四段求和与冻结量精确', () => {
    const recon = reconcileFreezeConservation({
      rows: [
        row(FREEZE_TX_TYPE_FREEZE, 300),
        row(FREEZE_TX_TYPE_UNFREEZE, 50),
        row(FREEZE_TX_TYPE_SETTLE_FROZEN, 200),
        row(FREEZE_TX_TYPE_TRANSFER_FROZEN_OUT, 30),
      ],
      accountFrozen: 20,
      complete: true,
      auditFrom: AUDIT_FROM,
    })

    expect(recon.sums).toEqual({ freeze: 300, unfreeze: 50, settle: 200, transferOut: 30 })
    expect(recon.computedFrozen).toBe(20)
    expect(recon.accountFrozen).toBe(20)
    expect(recon.residual).toBe(0)
    expect(recon.status).toBe('MATCHED')
    expect(recon.reason).toBeNull()
    expect(recon.auditedCount).toBe(4)
  })

  it('2. 8=100 / 11=30，账户 70 → MATCHED（11 必须减，且不得当 9 加回可用）', () => {
    const recon = reconcileFreezeConservation({
      rows: [row(FREEZE_TX_TYPE_FREEZE, 100), row(FREEZE_TX_TYPE_TRANSFER_FROZEN_OUT, 30)],
      accountFrozen: 70,
      complete: true,
      auditFrom: AUDIT_FROM,
    })

    // 漏减 11 会得 100（GAP）；把 11 当 9 处理会得 30（同样 GAP）
    expect(recon.computedFrozen).toBe(70)
    expect(recon.status).toBe('MATCHED')
  })

  it('3. 8=300 / 9=50，账户 300 → EQUATION_GAP，residual 带符号原样 +50', () => {
    const recon = reconcileFreezeConservation({
      rows: [row(FREEZE_TX_TYPE_FREEZE, 300), row(FREEZE_TX_TYPE_UNFREEZE, 50)],
      accountFrozen: 300,
      complete: true,
      auditFrom: AUDIT_FROM,
    })

    expect(recon.status).toBe('EQUATION_GAP')
    expect(recon.computedFrozen).toBe(250)
    expect(recon.residual).toBe(50)
  })

  it('4. 审计起点前的 8/9 行 → UNVERIFIABLE/HISTORY，historyCount 与 audited 段求和仍返回', () => {
    const recon = reconcileFreezeConservation({
      rows: [
        row(FREEZE_TX_TYPE_FREEZE, 500, { at: BEFORE }),
        row(FREEZE_TX_TYPE_UNFREEZE, 100, { at: BEFORE }),
        row(FREEZE_TX_TYPE_FREEZE, 200),
        row(FREEZE_TX_TYPE_UNFREEZE, 50),
      ],
      accountFrozen: 150,
      complete: true,
      auditFrom: AUDIT_FROM,
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('HISTORY')
    expect(recon.historyCount).toBe(2)
    expect(recon.auditedCount).toBe(2)
    // audited 段只算 200 − 50；把历史行算进来会得 550
    expect(recon.computedFrozen).toBe(150)
    expect(recon.residual).toBe(0)
  })

  it('5. 分页未取全 → UNVERIFIABLE/PARTIAL，不判 MATCHED，并报出已取/应取', () => {
    const recon = reconcileFreezeConservation({
      rows: [row(FREEZE_TX_TYPE_FREEZE, 100)],
      accountFrozen: 100,
      complete: false,
      expectedTotal: 5,
      auditFrom: AUDIT_FROM,
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('PARTIAL')
    expect(recon.fetchedCount).toBe(1)
    expect(recon.expectedCount).toBe(5)
  })

  it('6. 无冻结流水：账户 0 → MATCHED；账户 70 → EQUATION_GAP residual=70', () => {
    const empty = reconcileFreezeConservation({
      rows: [],
      accountFrozen: 0,
      complete: true,
      auditFrom: AUDIT_FROM,
    })
    expect(empty.status).toBe('MATCHED')
    expect(empty.computedFrozen).toBe(0)
    expect(empty.auditedCount).toBe(0)

    const gap = reconcileFreezeConservation({
      rows: [],
      accountFrozen: 70,
      complete: true,
      auditFrom: AUDIT_FROM,
    })
    expect(gap.status).toBe('EQUATION_GAP')
    expect(gap.residual).toBe(70)
  })

  it('7. 金额不可解析 → UNVERIFIABLE，且不把该行静默当 0', () => {
    const recon = reconcileFreezeConservation({
      rows: [row(FREEZE_TX_TYPE_FREEZE, 100), row(FREEZE_TX_TYPE_UNFREEZE, Number.NaN)],
      accountFrozen: 100,
      complete: true,
      auditFrom: AUDIT_FROM,
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.invalidCount).toBe(1)
    // 若静默当 0 会得 computedFrozen=100 并误判 MATCHED
    expect(recon.computedFrozen).toBeNull()
    expect(recon.residual).toBeNull()
  })

  it('账户冻结缺失 → UNVERIFIABLE，不默认 0', () => {
    const recon = reconcileFreezeConservation({
      rows: [row(FREEZE_TX_TYPE_FREEZE, 100)],
      accountFrozen: null,
      complete: true,
      auditFrom: AUDIT_FROM,
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.accountFrozen).toBeNull()
    expect(recon.computedFrozen).toBe(100)
    expect(recon.residual).toBeNull()
  })
})

describe('mulQtyPrice（唯一折算 helper）', () => {
  it('HALF_UP 到分，复刻后端 setScale(2, HALF_UP)', () => {
    expect(mulQtyPrice(4, 80)).toBe(320)
    expect(mulQtyPrice(4, 20)).toBe(80)
    expect(mulQtyPrice(0.0003, 33.33)).toBe(0.01) // 0.009999 → 0.01
    expect(mulQtyPrice(0.0002, 0.01)).toBe(0)
    expect(mulQtyPrice(Number.NaN, 1)).toBeNull()
  })
})

describe('reconcileOrderFreeze（L3 买入挂单剩余冻结）', () => {
  it('8. 价 100 / 量 10 / 冻结 1000，成交 4 吨@80 → settled=320、refund=80、remaining=600', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4 })],
      matches: [match({ matchedQuantity: 4, settlementPrice: 80, totalAmount: 320 })],
      accountFrozen: 600,
      ...fullFetch,
    })

    expect(recon.lines).toHaveLength(1)
    const line = recon.lines[0]
    expect(line.frozenAmount).toBe(1000)
    expect(line.settled).toBe(320)
    expect(line.refund).toBe(80)
    expect(line.remaining).toBe(600)
    expect(recon.documentFrozen).toBe(600)
    expect(recon.residual).toBe(0)
    expect(recon.status).toBe('MATCHED')
    expect(recon.kind).toBeNull()
  })

  it('9. 两笔完全成交各冻结 1000 → documentFrozen=0（锁死「不得对 frozenAmount 求和」）', () => {
    const recon = reconcileOrderFreeze({
      orders: [
        order({ id: 1, orderNo: 'B001', matchedQuantity: 10, status: 2 }),
        order({ id: 2, orderNo: 'B002', matchedQuantity: 10, status: 2 }),
      ],
      matches: [
        match({ id: 91, buyOrderId: 1, matchedQuantity: 10, settlementPrice: 100, totalAmount: 1000 }),
        match({ id: 92, buyOrderId: 2, matchedQuantity: 10, settlementPrice: 100, totalAmount: 1000 }),
      ],
      accountFrozen: 0,
      ...fullFetch,
    })

    // 直接求和会得 2000
    expect(recon.documentFrozen).toBe(0)
    expect(recon.status).toBe('MATCHED')
  })

  it('10. 已取消挂单 → 该单 remaining=0，不计入 documentFrozen', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ status: ORDER_STATUS_CANCELLED, matchedQuantity: 0, frozenAmount: 1000 })],
      matches: [],
      accountFrozen: 0,
      ...fullFetch,
    })

    expect(recon.lines[0].remaining).toBe(0)
    expect(recon.documentFrozen).toBe(0)
    expect(recon.status).toBe('MATCHED')
  })

  it('11. 卖单（direction=2，冻结 500 tCO2e）不参与 documentFrozen', () => {
    const recon = reconcileOrderFreeze({
      orders: [
        order({ id: 1, orderNo: 'B001', matchedQuantity: 10 }),
        order({ id: 2, orderNo: 'S001', direction: 2, frozenAmount: 500, quantity: 500 }),
      ],
      matches: [
        match({ id: 91, buyOrderId: 1, matchedQuantity: 10, settlementPrice: 100, totalAmount: 1000 }),
      ],
      accountFrozen: 0,
      ...fullFetch,
    })

    expect(recon.excludedSellCount).toBe(1)
    expect(recon.buyOrderCount).toBe(1)
    expect(recon.documentFrozen).toBe(0)
    expect(recon.status).toBe('MATCHED')
  })

  it('12. 账户 500 / 单据 600 → DOC_OVERSTATED，diffAmount=100、residual=−100', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4 })],
      matches: [match({ matchedQuantity: 4, settlementPrice: 100, totalAmount: 400 })],
      accountFrozen: 500,
      ...fullFetch,
    })

    expect(recon.documentFrozen).toBe(600)
    expect(recon.status).toBe('EQUATION_GAP')
    expect(recon.kind).toBe('DOC_OVERSTATED')
    expect(recon.diffAmount).toBe(100)
    expect(recon.residual).toBe(-100)
    expect(freezeReconTagType(recon.status, recon.kind)).toBe('warning')
  })

  it('13. 账户 700 / 单据 600 → ORPHAN_FROZEN，diffAmount=100、residual=+100', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4 })],
      matches: [match({ matchedQuantity: 4, settlementPrice: 100, totalAmount: 400 })],
      accountFrozen: 700,
      ...fullFetch,
    })

    expect(recon.status).toBe('EQUATION_GAP')
    expect(recon.kind).toBe('ORPHAN_FROZEN')
    expect(recon.diffAmount).toBe(100)
    expect(recon.residual).toBe(100)
    expect(freezeReconTagType(recon.status, recon.kind)).toBe('danger')
  })

  it('14. 成交明细不足（ΣmatchedQuantity < order.matchedQuantity）→ UNVERIFIABLE/PARTIAL，不分类', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 6 })],
      matches: [match({ matchedQuantity: 4, settlementPrice: 100, totalAmount: 400 })],
      accountFrozen: 600,
      ...fullFetch,
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('PARTIAL')
    expect(recon.kind).toBeNull()
    expect(recon.incompleteOrderNos).toEqual(['B001'])
    expect(recon.lines[0].remaining).toBeNull()
  })

  it('15. frozenAmount 缺失 → UNVERIFIABLE，不默认 0，并指出该单', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ frozenAmount: undefined, matchedQuantity: 0 })],
      matches: [],
      accountFrozen: 0,
      ...fullFetch,
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.missingFrozenOrderNos).toEqual(['B001'])
    expect(recon.lines[0].frozenAmount).toBeNull()
    expect(recon.lines[0].remaining).toBeNull()
    expect(recon.documentFrozen).toBeNull()
  })

  it('16. 待审撮合已取到待审交易（transactionId 命中）→ P=成交额+差价，MATCHED', () => {
    // 不按匹配状态过滤：过滤掉待审成交会得到 document=1000、residual=0 的假平
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4, status: 1 })],
      matches: [match({
        matchedQuantity: 4,
        settlementPrice: 80,
        totalAmount: 320,
        status: 1,
        settledAt: AFTER,
        transactionId: 71,
      })],
      accountFrozen: 1000,
      ...fullFetch,
      pendingTrades: [pending()],
    })

    expect(recon.lines[0].remaining).toBe(600)
    expect(recon.lines[0].pending).toBe(400)
    expect(recon.pendingSettleAmount).toBe(320)
    expect(recon.pendingRefundAmount).toBe(80)
    expect(recon.pendingUnsettled).toBe(400)
    expect(recon.pendingTradeCount).toBe(1)
    expect(recon.documentFrozen).toBe(1000)
    expect(recon.residual).toBe(0)
    expect(recon.status).toBe('MATCHED')
    expect(recon.kind).toBeNull()
  })

  it('16b. 待审列表取全但不含该撮合 → 账户多冻 400，ORPHAN_FROZEN（不伪造待审）', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4, status: 1 })],
      matches: [match({
        matchedQuantity: 4,
        settlementPrice: 80,
        totalAmount: 320,
        status: 1,
        settledAt: AFTER,
        transactionId: 71,
      })],
      accountFrozen: 1000,
      ...fullFetch,
    })

    expect(recon.pendingUnsettled).toBe(0)
    expect(recon.pendingTradeCount).toBe(0)
    expect(recon.documentFrozen).toBe(600)
    expect(recon.kind).toBe('ORPHAN_FROZEN')
  })

  it('17. 逐笔四舍五入残差：完全成交后 remaining=0.01，账户 0.01 → MATCHED', () => {
    // 冻结 0.03（0.025 × 1.00 HALF_UP），两笔成交各按 2 位舍入得 0.00 + 0.02
    const recon = reconcileOrderFreeze({
      orders: [order({
        price: 1,
        quantity: 0.025,
        matchedQuantity: 0.025,
        frozenAmount: 0.03,
        status: 2,
      })],
      matches: [
        match({ id: 91, matchedQuantity: 0.0001, settlementPrice: 1, totalAmount: 0 }),
        match({ id: 92, matchedQuantity: 0.0249, settlementPrice: 1, totalAmount: 0.02 }),
      ],
      accountFrozen: 0.01,
      ...fullFetch,
    })

    // 若用 remainingQuantity × price 会得 0，用例必须失败
    expect(recon.lines[0].remaining).toBe(0.01)
    expect(recon.documentFrozen).toBe(0.01)
    expect(recon.status).toBe('MATCHED')
  })

  it('18. 成交价高于挂单价 → remaining 为负、overReleased，且未被 clamp', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 10 })],
      matches: [match({ matchedQuantity: 10, settlementPrice: 110, totalAmount: 1100 })],
      accountFrozen: 0,
      ...fullFetch,
    })

    expect(recon.lines[0].remaining).toBe(-100)
    expect(recon.lines[0].overReleased).toBe(true)
    expect(recon.overReleasedCount).toBe(1)
    // 负 remaining 未被其他单的正数摊平（这里只有一单，直接看净额）
    expect(recon.documentFrozen).toBe(-100)
  })

  it('19. 历史窗口一律不判定：reason=HISTORY、status=UNVERIFIABLE、kind=null，数值照旧返回', () => {
    // 设计口径已推翻：修复前「历史只附注记、分类照给」会把不可复核的脏历史标成「已平」。
    // 现在只要窗口内有一笔，就直接降级；数字仍返回，供人工排查。
    const recon = reconcileOrderFreeze({
      orders: [
        order({ id: 1, orderNo: 'B001', status: ORDER_STATUS_CANCELLED, matchedQuantity: 0, createdAt: BEFORE }),
        order({ id: 2, orderNo: 'B002', matchedQuantity: 10, status: 2, createdAt: BEFORE }),
      ],
      matches: [
        match({ id: 91, buyOrderId: 2, matchedQuantity: 10, settlementPrice: 100, totalAmount: 1000 }),
      ],
      accountFrozen: 0,
      ...fullFetch,
    })

    expect(recon.historyCount).toBe(2)
    expect(recon.reason).toBe('HISTORY')
    expect(recon.documentFrozen).toBe(0)
    expect(recon.residual).toBe(0)
    // 历史窗口存在时不得给出结论
    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.kind).toBeNull()
    // 逐单 legacy 标注：两单都早于审计起点
    expect(recon.lines.map((line) => line.legacy)).toEqual([true, true])
  })

  it('孤儿成交（buyerId=self 但买单不在集合里）→ PARTIAL', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 0 })],
      matches: [match({ id: 91, buyOrderId: 999, matchedQuantity: 1, totalAmount: 100 })],
      accountFrozen: 1000,
      ...fullFetch,
    })

    expect(recon.orphanMatchCount).toBe(1)
    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('PARTIAL')
  })

  // ==================== 待审未结算额 P（本轮新增项） ====================
  it('P1. 待审=成交额+差价 → R=200 / P=400 / D=600，重复计与漏计都被排除', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 8, status: 1 })],
      matches: [
        match({ id: 91, matchedQuantity: 4, settlementPrice: 90, totalAmount: 360 }),
        match({ id: 92, matchedQuantity: 4, settlementPrice: 80, totalAmount: 320, transactionId: 71 }),
      ],
      accountFrozen: 600,
      ...fullFetch,
      pendingTrades: [pending()],
    })

    const line = recon.lines[0]
    expect(line.settled).toBe(680)
    expect(line.refund).toBe(120)
    expect(line.remaining).toBe(200)
    expect(line.pending).toBe(400)
    // E = 成交扣划 + 已退差价 − 待审部分 = 680 + 120 − 400
    expect(recon.settledAmount).toBe(400)
    expect(recon.remainingTotal).toBe(200)
    expect(recon.pendingUnsettled).toBe(400)
    expect(recon.pendingSettleAmount).toBe(320)
    expect(recon.pendingRefundAmount).toBe(80)
    expect(recon.documentFrozen).toBe(600)
    expect(recon.residual).toBe(0)
    expect(recon.status).toBe('MATCHED')
    // 把 P 加两次会得 1000；漏掉 P 只剩 R = 200。两者都必须不等
    expect(recon.documentFrozen).not.toBe(1000)
    expect(recon.documentFrozen).not.toBe(200)
  })

  it('P2. 纯待审（账户仍全额）→ P=400 / R=600 / D=1000，MATCHED（旧实现会误报 ORPHAN）', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4, status: 1 })],
      matches: [match({ matchedQuantity: 4, settlementPrice: 80, totalAmount: 320, transactionId: 71 })],
      accountFrozen: 1000,
      ...fullFetch,
      pendingTrades: [pending()],
    })

    expect(recon.lines[0].pending).toBe(400)
    expect(recon.pendingUnsettled).toBe(400)
    expect(recon.remainingTotal).toBe(600)
    expect(recon.documentFrozen).toBe(1000)
    expect(recon.residual).toBe(0)
    expect(recon.status).toBe('MATCHED')
    expect(recon.kind).toBeNull()
  })

  it('P3. 待审分页未取全 → UNVERIFIABLE/PARTIAL，P 与 D 均为 null（不近似成平）', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4, status: 1 })],
      matches: [match({ matchedQuantity: 4, settlementPrice: 80, totalAmount: 320, transactionId: 71 })],
      pendingTrades: [pending()],
      pendingComplete: false,
      pendingTotal: 3,
      accountFrozen: 1000,
      ordersComplete: true,
      matchesComplete: true,
      selfUserId: 8,
      auditFrom: AUDIT_FROM,
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('PARTIAL')
    expect(recon.kind).toBeNull()
    expect(recon.documentFrozen).toBeNull()
    expect(recon.pendingUnsettled).toBeNull()
    expect(recon.pendingExpected).toBe(3)
    expect(recon.status).not.toBe('MATCHED')
    expect(recon.status).not.toBe('EQUATION_GAP')
  })

  it('P4. 待审交易找不到 transactionId 对应撮合 → PARTIAL，不给近似值', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4, status: 1 })],
      // 撮合的 transactionId 与待审交易 id 不相等：无法归属
      matches: [match({ matchedQuantity: 4, settlementPrice: 80, totalAmount: 320, transactionId: 999 })],
      accountFrozen: 1000,
      ...fullFetch,
      pendingTrades: [pending()],
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('PARTIAL')
    expect(recon.documentFrozen).toBeNull()
    expect(recon.pendingUnsettled).toBeNull()
  })

  it('P5. 待审 totalAmount 与撮合差 0.01 → PARTIAL（分毫一致性闸门）', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4, status: 1 })],
      matches: [match({ matchedQuantity: 4, settlementPrice: 80, totalAmount: 320.01, transactionId: 71 })],
      accountFrozen: 1000,
      ...fullFetch,
      pendingTrades: [pending({ totalAmount: 320 })],
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('PARTIAL')
    expect(recon.documentFrozen).toBeNull()
  })

  it('P6. 卖方侧待审（buyerId≠self）不计入碳币待审项，也不影响分类', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4, status: 1 })],
      matches: [match({ matchedQuantity: 4, settlementPrice: 80, totalAmount: 320, transactionId: 71 })],
      accountFrozen: 600,
      ...fullFetch,
      pendingTrades: [pending({ buyerId: 99 })],
    })

    expect(recon.pendingUnsettled).toBe(0)
    expect(recon.pendingTradeCount).toBe(0)
    expect(recon.documentFrozen).toBe(600)
    expect(recon.status).toBe('MATCHED')
  })

  it('P7. 已取消但仍有待审成交 → R=0、P 照常计入，MATCHED（撤单边界）', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ status: ORDER_STATUS_CANCELLED, matchedQuantity: 4 })],
      matches: [match({ matchedQuantity: 4, settlementPrice: 80, totalAmount: 320, transactionId: 71 })],
      accountFrozen: 400,
      ...fullFetch,
      pendingTrades: [pending()],
    })

    expect(recon.lines[0].remaining).toBe(0)
    expect(recon.lines[0].pending).toBe(400)
    expect(recon.pendingUnsettled).toBe(400)
    expect(recon.documentFrozen).toBe(400)
    expect(recon.residual).toBe(0)
    expect(recon.status).toBe('MATCHED')
  })

  it('P8. 待审 totalAmount 不可解析 → PARTIAL，不当 0、不近似', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4, status: 1 })],
      matches: [match({ matchedQuantity: 4, settlementPrice: 80, totalAmount: 320, transactionId: 71 })],
      accountFrozen: 1000,
      ...fullFetch,
      pendingTrades: [pending({ totalAmount: Number.NaN })],
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('PARTIAL')
    expect(recon.pendingUnsettled).toBeNull()
    expect(recon.documentFrozen).toBeNull()
  })

  it('P9. 两单归集：P 落在正确订单行，D=ΣR+ΣP', () => {
    const recon = reconcileOrderFreeze({
      orders: [
        order({ id: 1, orderNo: 'B001', matchedQuantity: 4, status: 1 }),
        order({ id: 2, orderNo: 'B002', matchedQuantity: 4, status: 2, quantity: 4, frozenAmount: 400 }),
      ],
      matches: [
        match({ id: 91, buyOrderId: 1, matchedQuantity: 4, settlementPrice: 80, totalAmount: 320, transactionId: 71 }),
        match({ id: 92, buyOrderId: 2, matchedQuantity: 4, settlementPrice: 100, totalAmount: 400, transactionId: 72 }),
      ],
      accountFrozen: 1000,
      ...fullFetch,
      pendingTrades: [pending()],
    })

    expect(recon.lines[0].pending).toBe(400)
    expect(recon.lines[1].pending).toBe(0)
    expect(recon.pendingUnsettled).toBe(400)
    expect(recon.remainingTotal).toBe(600)
    expect(recon.documentFrozen).toBe((recon.remainingTotal as number) + (recon.pendingUnsettled as number))
    expect(recon.documentFrozen).toBe(1000)
    expect(recon.status).toBe('MATCHED')
  })

  it('P10. settlementPrice == 挂单价 → 待审差价 0，P=totalAmount', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4, status: 1 })],
      matches: [match({ matchedQuantity: 4, settlementPrice: 100, totalAmount: 400, transactionId: 71 })],
      accountFrozen: 1000,
      ...fullFetch,
      pendingTrades: [pending({ totalAmount: 400 })],
    })

    expect(recon.pendingRefundAmount).toBe(0)
    expect(recon.pendingUnsettled).toBe(400)
    expect(recon.pendingSettleAmount).toBe(400)
    expect(recon.lines[0].pending).toBe(400)
    expect(recon.remainingTotal).toBe(600)
    expect(recon.status).toBe('MATCHED')
  })

  it('P11. 不变量：D=ΣR+P、P=成交额+差价，负剩余不被 P 摊平', () => {
    const recon = reconcileOrderFreeze({
      orders: [
        order({ id: 1, orderNo: 'B001', matchedQuantity: 10, status: 2 }),
        order({ id: 2, orderNo: 'B002', matchedQuantity: 4, status: 1 }),
      ],
      matches: [
        // 成交价高于挂单价：该单释放超额，必须逐笔保留
        match({ id: 91, buyOrderId: 1, matchedQuantity: 10, settlementPrice: 110, totalAmount: 1100 }),
        match({ id: 92, buyOrderId: 2, matchedQuantity: 4, settlementPrice: 80, totalAmount: 320, transactionId: 71 }),
      ],
      accountFrozen: 900,
      ...fullFetch,
      pendingTrades: [pending()],
    })

    const sumRemaining = recon.lines.reduce((sum, line) => sum + (line.remaining ?? 0), 0)
    expect(recon.documentFrozen).toBe(sumRemaining + (recon.pendingUnsettled as number))
    expect(recon.pendingUnsettled).toBe(
      (recon.pendingSettleAmount as number) + (recon.pendingRefundAmount as number),
    )
    // 单笔负剩余仍为负，不被待审额或别的单摊平
    expect(recon.lines[0].remaining).toBe(-100)
    expect(recon.lines[0].pending).toBe(0)
    expect(recon.lines[0].overReleased).toBe(true)
    expect(recon.overReleasedCount).toBe(1)
    expect(recon.status).toBe('MATCHED')
  })

  // ==================== 修复后口径（驳回/历史窗口/契约不一致） ====================

  it('11. 驳回后：FAILED 撮合不计入已结算，剩余量恢复为整单冻结，MATCHED residual=0', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ quantity: 300, price: 1, frozenAmount: 300, matchedQuantity: 0, status: 0 })],
      matches: [match({
        buyOrderId: 1,
        matchedQuantity: 100,
        settlementPrice: 1,
        totalAmount: 100,
        status: 2, // MatchingStatusEnum.FAILED
        transactionId: 71,
      })],
      accountFrozen: 300,
      ...fullFetch,
    })

    // 驳回已把吨数退回盘口：这笔撮合不再是「已结算」
    expect(recon.lines[0].settled).toBe(0)
    expect(recon.lines[0].refund).toBe(0)
    expect(recon.lines[0].remaining).toBe(300)
    expect(recon.remainingTotal).toBe(300)
    expect(recon.documentFrozen).toBe(300)
    expect(recon.accountFrozen).toBe(300)
    expect(recon.residual).toBe(0)
    expect(recon.status).toBe('MATCHED')
    expect(recon.kind).toBeNull()
  })

  it('12. 撮合早于审计起点：即使 residual=0 也必须 UNVERIFIABLE/HISTORY，kind=null、数字照常返回', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4 })],
      matches: [match({
        matchedQuantity: 4,
        settlementPrice: 100,
        totalAmount: 400,
        status: 1,
        transactionId: 71,
        createdAt: BEFORE,
      })],
      accountFrozen: 600,
      ...fullFetch,
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('HISTORY')
    expect(recon.kind).toBeNull()
    expect(recon.historyCount).toBe(1)
    expect(recon.legacyMatchCount).toBe(1)
    expect(recon.lines[0].legacy).toBe(true)
    // 数值照旧返回：6 = 1000 − 400，账户也是 600，残差 0
    expect(recon.remainingTotal).toBe(600)
    expect(recon.documentFrozen).toBe(600)
    expect(recon.residual).toBe(0)
  })

  it('13. 撮合 status=0 但 transactionId 不在 PROCESSING 集合 → PARTIAL（契约不一致不得当成平）', () => {
    const recon = reconcileOrderFreeze({
      orders: [order({ matchedQuantity: 4, status: 1 })],
      matches: [match({
        matchedQuantity: 4,
        settlementPrice: 80,
        totalAmount: 320,
        status: 0, // PENDING_SETTLEMENT
        transactionId: 999, // 与待审交易 71 不匹配
      })],
      accountFrozen: 1000,
      ...fullFetch,
      pendingTrades: [pending()],
    })

    expect(recon.status).toBe('UNVERIFIABLE')
    expect(recon.reason).toBe('PARTIAL')
    expect(recon.pendingUnsettled).toBeNull()
    expect(recon.documentFrozen).toBeNull()
  })
})
