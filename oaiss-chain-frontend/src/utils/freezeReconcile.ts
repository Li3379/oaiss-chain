/**
 * ==============================================================================
 * 【工具模块】：冻结对账（L2 冻结守恒式 + L3 买入挂单剩余冻结）
 * 【使用方】：企业端碳币账户页 (CarbonCoin.vue) → components/pen/FreezeReconPanel.vue
 * 【性质】：纯函数——不引 Vue、不引 i18n、不发请求、不落库
 *
 * 【与 L1 的关系】
 *   ledgerReconcile.ts 的 L1 只核「可用余额」的链式与期末；恒等式（issued − clawback
 *   − spent = available + frozen）只把 frozen 当成一个黑盒数字。本模块补的是 frozen
 *   这个数字**从哪来**：
 *     - L2：账户冻结 vs 冻结类流水（txType 8/9/10/11）求和——「账本能不能解释这个数」。
 *     - L3：账户冻结 vs 买入挂单剩余冻结 + 待审未结算额——「单据能不能解释这个数」。
 *   两者结论必须分开呈现、互不冲抵：L2 = MATCHED 推不出 L3 = 平，反之亦然。
 *
 * 【口径不许扩散】
 *   全部折算公式只在本文件出现一次。.vue 只做 DTO → 输入、结果 → 格式化两层适配。
 *   若页面另写一份 `frozenAmount − settled`，两处必然在边界（撤单/差价退回/舍入）分叉。
 *
 * 【为什么以「分」做整数运算】
 *   浮点累加 0.1 + 0.2 会带出尾差，容差再一收就变成随机的红/绿。碳币列是 2 位小数，
 *   统一乘 100 取整后累加，残差是精确的整数分，展示时再除以 100。
 * ==============================================================================
 */
import {
  LEDGER_EPSILON_COIN,
  type LedgerIdentityStatus,
  type LedgerReconReason,
  type LedgerStatus,
} from './ledgerReconcile'

/**
 * 冻结对账结论：**沿用既有字面量**，不新造状态词表。
 * - MATCHED / UNVERIFIABLE 来自 {@link LedgerStatus}；
 * - EQUATION_GAP 来自 {@link LedgerIdentityStatus}（冻结也是一条守恒式，差额同义）。
 * 徽标颜色统一走 {@link freezeReconTagType}，与 ledgerStatusTagType 共用四类语气。
 */
export type FreezeReconStatus =
  | Extract<LedgerStatus, 'MATCHED' | 'UNVERIFIABLE'>
  | Extract<LedgerIdentityStatus, 'EQUATION_GAP'>

/** L3 的差额方向：单据高估（单据 > 账户）/ 无主冻结（账户 > 单据） */
export type FreezeDiffKind = 'DOC_OVERSTATED' | 'ORPHAN_FROZEN'

/** 冻结类流水类型，与 CarbonCoinService.java:76-82 一一对应 */
export const FREEZE_TX_TYPE_FREEZE = 8
export const FREEZE_TX_TYPE_UNFREEZE = 9
export const FREEZE_TX_TYPE_SETTLE_FROZEN = 10
export const FREEZE_TX_TYPE_TRANSFER_FROZEN_OUT = 11

/** 拍卖挂单「已取消」状态码，对应 AuctionOrderStatusEnum.CANCELLED(3) */
export const ORDER_STATUS_CANCELLED = 3

/**
 * 撮合记录「失败」状态码，对应 MatchingStatusEnum.FAILED(2)。
 * 驳回后的撮合不再代表成交：既不推进 matchedQuantity，也不再占用冻结，必须整条排除。
 */
export const MATCH_STATUS_FAILED = 2

/** 买入方向码，对应 AuctionOrder.direction = 1（DoubleAuctionController.java:200-205 的既有查询参数） */
export const ORDER_DIRECTION_BUY = 1

/** 拍卖交易类型码，对应 TradeTypeEnum.AUCTION(1)（TradeTypeEnum.java:12） */
export const TRADE_TYPE_AUCTION = 1

/**
 * 交易「处理中」状态码，对应 TradeStatusEnum.PROCESSING(1)（TradeStatusEnum.java:15）。
 * 免审分支会先置 COMPLETED 再落库（DoubleAuctionService.java:418-423），
 * 故 `AUCTION + status=1` 只可能是待审。
 */
export const TRADE_STATUS_PROCESSING = 1

/** 成交待审核状态码，对应 TradeAudit.AUDIT_PENDING(1) */
export const TRADE_AUDIT_PENDING = 1

/** 数量容差：撮合量按 1e-4 记，Σ成交明细与挂单 matchedQuantity 的差在此之内视为齐全 */
export const QUANTITY_EPSILON = 1e-4

/** 有限数归一：null/undefined/NaN/Infinity 一律返回 null（「不知道」不是 0） */
function toFinite(value: number | null | undefined): number | null {
  if (value === null || value === undefined) return null
  const num = Number(value)
  return Number.isFinite(num) ? num : null
}

/** 金额 → 整数分；非有限数返回 null（不静默当 0） */
function toCents(value: number | null | undefined): number | null {
  const num = toFinite(value)
  return num === null ? null : Math.round(num * 100)
}

/** 分 → 元，两位小数（整数除法之后不会再有尾差） */
function fromCents(cents: number): number {
  return cents / 100
}

/**
 * 整数除法 + 四舍五入（HALF_UP，含负数侧「远离 0」）。
 * 与后端 BigDecimal.setScale(2, RoundingMode.HALF_UP) 对齐，全程整数不产生浮点尾差。
 */
function halfUpDivide(numerator: number, denominator: number): number {
  const sign = numerator < 0 ? -1 : 1
  const abs = Math.abs(numerator)
  return sign * Math.floor((abs + denominator / 2) / denominator)
}

/**
 * 数量 × 单价 → 金额（分），复刻后端 `multiply(...).setScale(2, HALF_UP)`。
 *
 * <p>数量按 1e-4、单价按分做整数乘法（对应两列的真实精度），再 HALF_UP 到分。
 * 这是 L3 里**唯一**的折算 helper：差价退回用它，成交额直接用后端返回的 totalAmount
 * （后端已经算过舍入，前端再算一遍只会引入第二套舍入）。
 *
 * @returns 金额（元）；入参不可解析或为负时返回 null（由调用方判 UNVERIFIABLE）
 */
export function mulQtyPrice(quantity: number, price: number): number | null {
  const qty = toFinite(quantity)
  const unit = toFinite(price)
  if (qty === null || unit === null || qty < 0 || unit < 0) return null
  const qtyUnits = Math.round(qty * 10000) // 1e-4 单位
  const priceCents = Math.round(unit * 100) // 分
  // 1e-4 × 分 = 1e-6 元；除以 10000 后即为「分」
  return fromCents(halfUpDivide(qtyUnits * priceCents, 10000))
}

/** 审计起点之前的行/单：时间戳不可解析的留在 audited 段（与 L1 同口径：判不了就不能假装是历史） */
function makeHistoryPredicate(auditFrom: string | null | undefined): (at: string) => boolean {
  const auditFromMs = typeof auditFrom === 'string' ? Date.parse(auditFrom) : NaN
  if (!Number.isFinite(auditFromMs)) return () => false
  return (at: string) => {
    const atMs = Date.parse(at)
    if (!Number.isFinite(atMs)) return false
    return atMs < auditFromMs
  }
}

// ==============================================================================
// L2：冻结守恒式
// ==============================================================================

/** 一条冻结类流水的对账视角（页面只从自家字段映射这四列） */
export interface FreezeLedgerRow {
  id: number
  /** 8 冻结 / 9 解冻 / 10 撮合扣划 / 11 P2P 卖方冻结转出 */
  txType: number
  /** 实际发生量（8/9/10 均为 clamp 之后的真值） */
  amount: number
  /** 发生时间（ISO 字符串） */
  at: string
}

export interface FreezeConservationInput {
  /** 已取到的 8/9/10/11 流水（可跨页，按 id 去重由调用方负责并回填 complete） */
  rows: FreezeLedgerRow[]
  /** 账户当前冻结余额；null/undefined = 不知道，不得默认 0 */
  accountFrozen: number | null | undefined
  /** 分页是否取全（触页数上限 / 去重后数量与 total 不符时为 false） */
  complete: boolean
  /** 后端报告的总笔数（用于「已取 X / 应取 Y」）；缺省 = 已取笔数 */
  expectedTotal?: number
  /** 审计起点（ISO 8601），沿用 COIN_LEDGER_AUDIT_FROM */
  auditFrom?: string | null
  epsilon?: number
}

/** 四段求和（原样呈现，便于人眼对上每一类流水） */
export interface FreezeConservationSums {
  /** Σ txType=8 */
  freeze: number
  /** Σ txType=9 */
  unfreeze: number
  /** Σ txType=10 */
  settle: number
  /** Σ txType=11 */
  transferOut: number
}

export interface FreezeConservationResult {
  status: FreezeReconStatus
  reason: LedgerReconReason
  sums: FreezeConservationSums
  /** Σ8 − Σ9 − Σ10 − Σ11；金额不可解析或不全时为 null */
  computedFrozen: number | null
  accountFrozen: number | null
  /** accountFrozen − computedFrozen（带符号原样，不夹取、不归零） */
  residual: number | null
  /** 参与求和（audited 段）的笔数 */
  auditedCount: number
  /** 已取到的冻结类流水笔数 */
  fetchedCount: number
  /** 后端报告的应取笔数（供 PARTIAL 时显示「已取 X / 应取 Y」） */
  expectedCount: number
  /** 审计起点之前的笔数（不参与求和，但必须如实报出） */
  historyCount: number
  /** audited 段里金额不可解析的笔数（>0 时无法给出可信的 computedFrozen） */
  invalidCount: number
}

/**
 * L2 冻结守恒式：`frozen = Σ(8) − Σ(9) − Σ(10) − Σ(11)`。
 *
 * <p><b>四类语义（CarbonCoinService.java:76-82）</b>
 * <ul>
 *   <li>8 FREEZE：可用 → 冻结，amount = 实际冻结量（CarbonCoinService.java:197-215），frozen 加；</li>
 *   <li>9 UNFREEZE：冻结 → 可用，amount = clamp 后实际解冻量（CarbonCoinService.java:233-261），frozen 减；</li>
 *   <li>10 SETTLE_FROZEN：撮合成交扣划，amount = 实际成交额（CarbonCoinService.java:273-303）。
 *       足额分支可用余额通常不变（before == after）；<b>冻结不足的 shortfall 分支会从可用补差</b>，
 *       故意打破本式——那种情况只能呈现为 EQUATION_GAP，不得归一化；</li>
 *   <li>11 TRANSFER_FROZEN_OUT：P2P 卖方冻结转出，frozen 减。
 *       <b>11 是单向冻结转出：只减 frozen、不加回 available</b>（CarbonCoinService.java:580-612：
 *       `seller.setFrozenBalance(...)` 之后没有 `setBalance`，TX_TYPE_TRANSFER_FROZEN_OUT 见
 *       CarbonCoinService.java:82）。若把它当 9 处理（解冻退回可用），
 *       可用余额会被凭空放大而冻结式仍看似平衡——这正是本模块把它单列一段求和的原因。
 *       买方到账是买方账本上的 2 号行（CarbonCoinService.java:613-616），与本账户冻结式无关。</li>
 * </ul>
 * 4 号类型永久保留、禁止复用（CarbonCoinService.java:58-64），不参与本式。
 *
 * <p><b>历史区间</b>：审计起点之前的行不参与求和（起点时点的 frozen 快照无法从只记可用余额的
 * 流水反推），但 historyCount &gt; 0 时结论只能是 UNVERIFIABLE/'HISTORY'——不得判 MATCHED。
 * 求和值与残差仍然返回，界面必须把数字显示出来并注明「起点冻结快照不可推得」。
 *
 * <p><b>判定顺序</b>：账户冻结缺失 → 金额不可解析 → 分页未取全(PARTIAL) → 有历史区间(HISTORY)
 * → 残差超容差(EQUATION_GAP) → MATCHED。后两者不覆盖前面的「无法判定」。
 */
export function reconcileFreezeConservation(
  input: FreezeConservationInput,
  epsilon: number = LEDGER_EPSILON_COIN,
): FreezeConservationResult {
  const rows = (input.rows ?? []).filter((row) => row !== null && row !== undefined)
  const isHistory = makeHistoryPredicate(input.auditFrom)

  const audited = rows.filter((row) => !isHistory(row.at))
  const historyCount = rows.length - audited.length

  let freezeCents = 0
  let unfreezeCents = 0
  let settleCents = 0
  let transferOutCents = 0
  let invalidCount = 0

  for (const row of audited) {
    const amountCents = toCents(row.amount)
    if (amountCents === null) {
      // 金额不可解析 = 这笔不知道是多少；当成 0 会让 sums 与账户「看起来对上了」
      invalidCount += 1
      continue
    }
    switch (row.txType) {
      case FREEZE_TX_TYPE_FREEZE:
        freezeCents += amountCents
        break
      case FREEZE_TX_TYPE_UNFREEZE:
        unfreezeCents += amountCents
        break
      case FREEZE_TX_TYPE_SETTLE_FROZEN:
        settleCents += amountCents
        break
      case FREEZE_TX_TYPE_TRANSFER_FROZEN_OUT:
        // 11 是单向冻结转出：只减 frozen、绝不加回 available（CarbonCoinService.java:580-612
        // 里 seller.setFrozenBalance(...) 之后没有 setBalance）。当成 9 处理会把可用余额凭空放大。
        transferOutCents += amountCents
        break
      default:
        // 非冻结类（理论上不会出现在本查询里）不参与本式，也不计入 auditedCount 之外的语义
        break
    }
  }

  const sums: FreezeConservationSums = {
    freeze: fromCents(freezeCents),
    unfreeze: fromCents(unfreezeCents),
    settle: fromCents(settleCents),
    transferOut: fromCents(transferOutCents),
  }

  const accountCents = toCents(input.accountFrozen)
  // 有一笔金额不可解析时，任何「和」都是残缺的：宁可 null，也不给一个假精确的数
  const computedCents = invalidCount > 0
    ? null
    : freezeCents - unfreezeCents - settleCents - transferOutCents
  const residualCents = accountCents === null || computedCents === null
    ? null
    : accountCents - computedCents

  const base = {
    sums,
    computedFrozen: computedCents === null ? null : fromCents(computedCents),
    accountFrozen: accountCents === null ? null : fromCents(accountCents),
    residual: residualCents === null ? null : fromCents(residualCents),
    auditedCount: audited.length,
    fetchedCount: rows.length,
    expectedCount: input.expectedTotal ?? rows.length,
    historyCount,
    invalidCount,
  }

  // 1) 账户冻结没取到：不知道账户这一侧，就不能下任何结论（也不能默认 0）
  if (accountCents === null) {
    return { ...base, status: 'UNVERIFIABLE', reason: null }
  }
  // 2) 金额不可解析：求和不可信
  if (invalidCount > 0) {
    return { ...base, status: 'UNVERIFIABLE', reason: null }
  }
  // 3) 分页未取全：绝不能因为「取到的部分刚好相等」就判 MATCHED
  if (input.complete === false) {
    return { ...base, status: 'UNVERIFIABLE', reason: 'PARTIAL' }
  }
  // 4) 有审计起点之前的冻结流水：起点时的 frozen 快照推不出来
  if (historyCount > 0) {
    return { ...base, status: 'UNVERIFIABLE', reason: 'HISTORY' }
  }
  // 5) 残差超容差：带符号原样报出，负就是负
  if (Math.abs(residualCents as number) > epsilon * 100) {
    return { ...base, status: 'EQUATION_GAP', reason: null }
  }
  // 6) 无冻结流水 + 账户冻结为 0 也走这里：这是「空账但与账户一致」，界面另附注记
  return { ...base, status: 'MATCHED', reason: null }
}

// ==============================================================================
// L3：买入挂单剩余冻结
// ==============================================================================

/** 一笔买入挂单（页面从 AuctionOrderResponse 映射；卖单不得进入本集合） */
export interface FreezeOrderRow {
  id: number
  orderNo: string
  /** 1 = 买入，2 = 卖出。只有 1 参与本式 */
  direction: number
  price: number
  quantity: number
  matchedQuantity: number
  /** 创建时写入的锁定额；后端此后从不递减（全仓无 setFrozenAmount），缺失时必须 UNVERIFIABLE */
  frozenAmount: number | null | undefined
  /** 0 待撮合 / 1 部分成交 / 2 完全成交 / 3 已取消 */
  status: number
  createdAt: string
}

/** 一条撮合结果（MatchingResultResponse 的映射） */
export interface FreezeMatchRow {
  id: number
  buyOrderId: number
  buyerId: number | null | undefined
  matchedQuantity: number
  settlementPrice: number
  /** 后端已按 HALF_UP 保留 2 位的成交额（matchQty × settlementPrice） */
  totalAmount: number
  /**
   * 后端撮合状态。2 = FAILED（审核驳回）的撮合整条排除：驳回已把吨数回退盘口，
   * 它既不占用冻结、也不再计入 matchedQuantity。PENDING_SETTLEMENT(0) 与 SETTLED(1)
   * 都参与汇总——待审与已结算的区分靠 transactionId ∩ PROCESSING 交易集合，不靠本字段。
   */
  status?: number
  /** 同上：待审撮合 settledAt 为 null，不得据此过滤 */
  settledAt?: string | null
  /**
   * 撮合创建时间（MatchingResultResponse.createdAt）。用于历史窗口判定：
   * 修复前口径的撮合金额不可复核，出现即整体降级为 UNVERIFIABLE/HISTORY。
   */
  createdAt?: string | null
  /**
   * 该撮合对应的交易 id（MatchingResultResponse.java:31、DoubleAuctionService.java:425）。
   * 待审与否**只能**靠它与 `/trade/my-trades?tradeType=1&status=1&identity=buyer`
   * 返回的交易 id 求交判定；缺该字段的撮合无法归属到待审项。
   */
  transactionId?: number | null
}

/**
 * 一笔「待审未结算」的拍卖交易（/trade/my-trades?tradeType=1&status=1&identity=buyer 的映射）。
 *
 * <p>待审分支建 Trade 时用撮合同一个局部变量 totalAmount（DoubleAuctionService.java:378-388），
 * 随后在 :455 `continue`，跳过 deductFrozenBalance / sellQuota / unfreezeBalance：
 * 待审期间成交额与差价都还留在冻结桶里。因此它既不是「已结算」也不是「无主冻结」。
 */
export interface PendingTradeRow {
  id: number
  /** 1 = AUCTION；其它类型不进入待审项 */
  tradeType: number
  /** 1 = PROCESSING（待审）；其它状态按「已结算」处理，不计入待审 */
  status: number
  /** 必须等于本人：卖方侧待审冻结的是配额（tCO2e），单位不同 */
  buyerId: number | null | undefined
  /** 成交额（后端已 HALF_UP 到分） */
  totalAmount: number
  /** 1 = 待审核；null/0 = 无需审核。存在且 ≠1 说明数据契约不一致 */
  auditStatus?: number | null
}

export interface OrderFreezeInput {
  /** 挂单（含卖出；函数内部只取 direction = 1） */
  orders: FreezeOrderRow[]
  /** 与本人相关的全部撮合结果（/auction/results 已按 buyer/seller 相关过滤） */
  matches: FreezeMatchRow[]
  /**
   * 本人作为买方的待审拍卖交易（/trade/my-trades?tradeType=1&status=1&identity=buyer）。
   * **必填**：缺省会在类型层被拒绝，避免「没取到」被悄悄当成「没有待审」。
   */
  pendingTrades: PendingTradeRow[]
  /** 待审交易分页是否取全；false 时待审额与单据冻结额一律 null */
  pendingComplete: boolean
  /** 账户当前冻结余额 */
  accountFrozen: number | null | undefined
  /** 挂单分页是否取全 */
  ordersComplete: boolean
  /** 撮合结果分页是否取全 */
  matchesComplete: boolean
  /** 当前用户 id：用于识别「buyerId = self 但挂单不在集合里」的孤儿成交 */
  selfUserId?: number | null
  /** 后端报告的挂单总数（供 PARTIAL 时显示「已取 X / 应取 Y」）；缺省 = 已取笔数 */
  ordersTotal?: number
  /** 后端报告的撮合结果总数 */
  matchesTotal?: number
  /** 后端报告的待审交易总数（供 PARTIAL 时显示「已取 X / 应取 Y」）；缺省 = 已取笔数 */
  pendingTotal?: number
  auditFrom?: string | null
  epsilon?: number
  quantityEpsilon?: number
}

/** 逐单明细：remaining 为负时原样保留（不 clamp、不用其他单的正数摊平） */
export interface OrderFreezeLine {
  orderId: number
  orderNo: string
  frozenAmount: number | null
  /** Σ 该单全部撮合结果的 totalAmount（已离开冻结桶的成交额） */
  settled: number
  /** Σ 差价退回：成交价低于挂单价时被 unfreeze 回可用的部分 */
  refund: number
  /** frozenAmount − settled − refund；已取消强制为 0；frozenAmount 缺失时为 null */
  remaining: number | null
  /**
   * 该单「待审未结算」额 = Σ(待审撮合的成交额 + 同一笔撮合的差价)。
   * 归属按 `match.transactionId ∈ 待审交易集合` 判定，**不按订单状态**——
   * 已取消但仍有待审成交时，待审资金仍然冻结。
   */
  pending: number | null
  status: number
  /** remaining < 0：释放额超过冻结额（逐笔计数，单独一行红字） */
  overReleased: boolean
  /** 该单成交明细不足以覆盖 matchedQuantity */
  detailIncomplete: boolean
  /**
   * 该单或其任一撮合创建于审计起点之前。修复前口径下金额不可复核
   * （可能多退、未退，或已驳回但未回退吨数），界面必须逐单明确标注。
   */
  legacy: boolean
}

export interface OrderFreezeRecon {
  status: FreezeReconStatus
  /** 仅 EQUATION_GAP 时非空：单据高估 / 无主冻结 */
  kind: FreezeDiffKind | null
  reason: LedgerReconReason
  accountFrozen: number | null
  /** Σ 逐单 remaining（含负数）——「挂单剩余额」R */
  remainingTotal: number | null
  /** Σ 逐单 (settled + refund) ——「已结算额」E（成交扣划 + 已退差价 + 撤单解冻） */
  settledAmount: number | null
  /**
   * 「待审未结算额」P = Σ(待审成交额 + 待审差价)。取数不全/无法精确归属时为 null，
   * 与「确实没有待审（0）」严格区分。
   */
  pendingUnsettled: number | null
  /** P 中的成交额部分（= Σ 待审交易的 totalAmount） */
  pendingSettleAmount: number | null
  /** P 中的差价部分（= Σ 同一笔待审撮合的 (挂单价 − 成交价) × 数量） */
  pendingRefundAmount: number | null
  /** 计入 P 的待审交易笔数（卖方侧、非 PROCESSING 的不计） */
  pendingTradeCount: number
  /** 后端报告的待审交易总数 */
  pendingExpected: number
  /** 待审交易分页是否取全 */
  pendingComplete: boolean
  /**
   * 单据侧冻结 D = ΣR + ΣP；任一侧未知即 null。
   * 恒等：L_o = E_o + R_o + P_o（L_o 为建单锁定额）。
   */
  documentFrozen: number | null
  /** accountFrozen − documentFrozen（带符号原样） */
  residual: number | null
  /** |residual|；差额为 0 时也返回 0（界面必须显示 0.00） */
  diffAmount: number | null
  lines: OrderFreezeLine[]
  /** remaining 为负的挂单笔数 */
  overReleasedCount: number
  /** 被排除的卖单笔数（冻结的是配额，单位不同，不得混算） */
  excludedSellCount: number
  /** 创建时间早于审计起点的买单数 + 撮合数（整体降级为 UNVERIFIABLE/HISTORY） */
  historyCount: number
  /** 其中创建时间早于审计起点的撮合数（供逐单 legacy 标注） */
  legacyMatchCount: number
  /** buyerId = self 但 buyOrderId 不在挂单集合中的撮合数（PARTIAL） */
  orphanMatchCount: number
  /** frozenAmount 缺失的挂单号（缺失不是 0） */
  missingFrozenOrderNos: string[]
  /** 成交明细覆盖不了 matchedQuantity 的挂单号 */
  incompleteOrderNos: string[]
  buyOrderCount: number
  matchCount: number
  /** 挂单分页是否取全（PARTIAL 原因之一） */
  ordersComplete: boolean
  /** 撮合结果分页是否取全（PARTIAL 原因之一） */
  matchesComplete: boolean
  /** 后端报告的挂单总数 / 已取数 */
  ordersExpected: number
  /** 后端报告的撮合结果总数 / 已取数 */
  matchesExpected: number
}

/**
 * L3 买入挂单剩余冻结：逐单
 * `remaining = frozenAmount − Σ totalAmount − Σ 差价退回`，再与账户冻结比对。
 *
 * <p><b>为什么必须减去「已结算额」（本模块的核心约束）</b>：
 * `AuctionOrder.frozenAmount` 只在建单时写入一次（DoubleAuctionService.java:164 / 228），
 * 全仓生产代码**没有任何 setFrozenAmount 递减调用**。它记录的是「建单那一刻锁了多少」，
 * 不是「现在还锁着多少」——<b>frozenAmount 从不递减，故必须减去已结算额</b>。
 * 直接对 frozenAmount 求和会把已成交、已撤单的部分也算成仍在冻结，系统性高估。
 *
 * <p><b>「已结算额」= 成交额 settled + 差价退回 refund</b>：两者都是「已离开冻结桶的金额」。
 * 只减 settled 会高估剩余冻结——成交价低于挂单价时，差额已通过 unfreezeBalance 退回可用
 * （DoubleAuctionService.java:466-471）；待审路径同样按「挂单锁定额 − 实际成交额」退差价
 * （TradeAuditService.java:322-338）。settled 直接用后端 totalAmount
 * （DoubleAuctionService.java:342-345 已按 HALF_UP 保留 2 位），refund 用 {@link mulQtyPrice}。
 *
 * <p><b>为什么按 transactionId 而不是 match.status 判定待审</b>：2026-11 修复后待审撮合是
 * PENDING_SETTLEMENT(0)、已结算是 SETTLED(1)，但库里的历史行仍全部是 SETTLED——
 * 单靠 status 会把历史待审成交误当已结算。主判据因此仍是
 * `transactionId ∈ PROCESSING 交易集合`；status 只用于剔除 FAILED（已驳回）。
 *
 * <p><b>为什么已取消挂单强制 remaining = 0</b>：撤单已把未成交部分的冻结原路解冻
 * （DoubleAuctionService.java:841-853）并置 CANCELLED（DoubleAuctionService.java:857），
 * 账本内按当前 frozen clamp，实际剩余必然为 0。把它计入会制造「单据未递减」的假象。
 *
 * <p><b>待审未结算额 P（本轮新增的一项）</b>：待审分支建 Trade 时 status=PROCESSING、
 * auditStatus=PENDING（DoubleAuctionService.java:378-388），随后 :455 `continue`，
 * 跳过 deductFrozenBalance / sellQuota / unfreezeBalance——待审期间成交额与差价都没有
 * 离开冻结桶。它既不是「已结算」（不能减），也不是「无主冻结」（必须能从单据解释）。
 * 故逐单：
 * <pre>
 *   E_o = settled_o + refund_o                     // 已结算额（成交扣划 + 已退差价）
 *   R_o = frozenAmount − A_o − RF_o                // 挂单剩余额（已取消强制 0）
 *   P_o = Σ_{待审撮合} (totalAmount + 该笔差价)     // 待审未结算额
 *   L_o = E_o + R_o + P_o                          // 恒等
 *   D   = ΣR + ΣP                                  // 单据侧冻结
 * </pre>
 * 待审归属**只按** `match.transactionId ∈ PROCESSING 交易集合`（DoubleAuctionService.java:425），
 * 不按 match.status/settledAt（历史行状态不可信）。P 取不全或无法精确
 * 归属时 D 与 P 一律为 null（UNVERIFIABLE/'PARTIAL'），绝不把 totalAmount-only 显示成平。
 *
 * <p><b>为什么只算买入挂单</b>：卖单冻结的是配额（DoubleAuctionService.java:218），
 * 单位是 tCO2e，与碳币 frozenBalance 不是同一量纲，相加即单位错误。全仓 setFrozenBalance
 * 的调用点只有 CarbonCoinService 的 8/9/10/11 四个方法，P2P transferFrozen 当前生产代码无调用点，
 * 因此生产环境碳币冻结的单据来源就是买入挂单。
 *
 * <p><b>完整性闸门</b>：分页未取全、frozenAmount 缺失、成交明细覆盖不了 matchedQuantity、
 * 出现孤儿成交（buyerId = self 但挂单不在集合里）→ 一律 UNVERIFIABLE/'PARTIAL'，不做二分类验。
 * 历史窗口（任一挂单或相关撮合创建早于审计起点）→ 一律 UNVERIFIABLE/'HISTORY'，
 * 数值照常返回但不给结论（修复前金额口径不可复核，详见 {@link OrderFreezeRecon.legacyMatchCount}）。
 */
export function reconcileOrderFreeze(
  input: OrderFreezeInput,
  epsilon: number = LEDGER_EPSILON_COIN,
): OrderFreezeRecon {
  const orders = (input.orders ?? []).filter((order) => order !== null && order !== undefined)
  // 已驳回（FAILED）的撮合整条排除：驳回会把吨数退回盘口，这笔撮合不再占用冻结、
  // 也不再计入 matchedQuantity。把它算进 settled 会让「驳回后」的剩余量凭空变小。
  const matches = (input.matches ?? [])
    .filter((match) => match !== null && match !== undefined)
    .filter((match) => match.status === null || match.status === undefined
      || match.status !== MATCH_STATUS_FAILED)

  const buys = orders.filter((order) => order.direction === ORDER_DIRECTION_BUY)
  const excludedSellCount = orders.filter((order) => order.direction !== ORDER_DIRECTION_BUY).length
  const isHistory = makeHistoryPredicate(input.auditFrom)

  const buyIds = new Set(buys.map((order) => order.id))
  const matchesByOrder = new Map<number, FreezeMatchRow[]>()
  let orphanMatchCount = 0
  const selfUserId = toFinite(input.selfUserId)

  for (const match of matches) {
    if (buyIds.has(match.buyOrderId)) {
      const bucket = matchesByOrder.get(match.buyOrderId)
      if (bucket) bucket.push(match)
      else matchesByOrder.set(match.buyOrderId, [match])
      continue
    }
    // 不在买单集合里，且买方就是本人 → 有一笔成交找不到对应买单，单据侧必然残缺
    if (selfUserId !== null && toFinite(match.buyerId) === selfUserId) {
      orphanMatchCount += 1
    }
  }

  // ---- 历史窗口：挂单或任何一笔相关撮合早于审计起点 → 整体不判定 ----
  //
  // 修复前的成交扣划与驳回退款金额口径不可复核（可能多退、可能没退，或已驳回但未回退吨数）。
  // 只要窗口里有一笔，任何「已平」结论都是把脏历史说成干净，因此直接降级；
  // 数值仍照常返回，界面负责把每个数字和逐单 legacy 标注显示出来。
  const historyOrderCount = buys.filter((order) => isHistory(order.createdAt)).length
  const legacyMatchCount = matches.filter((match) => buyIds.has(match.buyOrderId)
    && isHistory(match.createdAt ?? '')).length
  const historyCount = historyOrderCount + legacyMatchCount

  // ---- 待审未结算额 P：只认「transactionId ∈ PROCESSING 交易集合」的撮合 ----
  //
  // 为什么不按 match.status / settledAt：待审撮合同样被置为 SETTLED 且写 settledAt
  // （DoubleAuctionService.java:425-428），按状态过滤会漏判并制造假平。
  // 为什么还要加价差：settlementPrice = (买价 + 卖价) / 2 且撮合要求买价 ≥ 卖价
  // （DoubleAuctionService.java:314、338-340），买价 > 卖价时待审那笔还带着一笔
  // 「审批通过才退」的差价，待审期间同样锁在 frozen 里；只加 totalAmount 会把它
  // 算成单据缺口，误报 ORPHAN_FROZEN。
  const pendingTrades = (input.pendingTrades ?? []).filter((trade) => trade !== null && trade !== undefined)
  const pendingIds = new Set<number>()
  let pendingTradeCount = 0
  let pendingGateFailed = false

  for (const trade of pendingTrades) {
    const tradeType = toFinite(trade.tradeType)
    const status = toFinite(trade.status)
    // 只有 AUCTION + PROCESSING 才可能是「待审未结算」：免审分支直接置 COMPLETED
    if (tradeType !== TRADE_TYPE_AUCTION || status !== TRADE_STATUS_PROCESSING) continue
    const buyerId = toFinite(trade.buyerId)
    // 卖方侧待审冻结的是配额（tCO2e），不是碳币：与 identity=buyer 双重过滤
    if (selfUserId !== null && buyerId !== null && buyerId !== selfUserId) continue
    if (trade.auditStatus !== null && trade.auditStatus !== undefined
      && toFinite(trade.auditStatus) !== TRADE_AUDIT_PENDING) {
      // status 说待审、auditStatus 说不是：数据契约不一致，无法归类
      pendingGateFailed = true
    }
    const tradeCents = toCents(trade.totalAmount)
    if (tradeCents === null || tradeCents < 0) {
      // 金额不可解析：既不能当 0，也不能近似
      pendingGateFailed = true
      continue
    }
    pendingIds.add(trade.id)
    pendingTradeCount += 1
  }

  // transactionId → 撮合：确认「哪一笔撮合是待审」，并做分毫一致性校验
  const matchesByTransaction = new Map<number, FreezeMatchRow[]>()
  for (const match of matches) {
    const txId = toFinite(match.transactionId)
    if (txId === null) continue
    const bucket = matchesByTransaction.get(txId)
    if (bucket) bucket.push(match)
    else matchesByTransaction.set(txId, [match])
  }
  const pendingAmountById = new Map<number, number>()
  for (const trade of pendingTrades) {
    if (!pendingIds.has(trade.id)) continue
    const bucket = matchesByTransaction.get(trade.id) ?? []
    if (bucket.length !== 1) {
      // 找不到对应撮合，或对应多笔：无法把待审额精确归属到某一单
      pendingGateFailed = true
      continue
    }
    if (!buyIds.has(bucket[0].buyOrderId)) {
      // 待审撮合找不到对应买单：与 orphanMatchCount 同口径，单据侧残缺
      pendingGateFailed = true
      continue
    }
    const matchCents = toCents(bucket[0].totalAmount)
    const tradeCents = toCents(trade.totalAmount)
    if (matchCents === null || tradeCents === null || matchCents !== tradeCents) {
      // 两处金额必须分毫不差，否则不知道以哪个为准
      pendingGateFailed = true
      continue
    }
    pendingAmountById.set(trade.id, tradeCents)
  }

  /**
   * P 是否可精确得出：分页取全 + 每条待审都能唯一归属且金额分毫一致。
   * 任一条件不满足 → P 与 D 都置 null（UNVERIFIABLE/PARTIAL），绝不近似成平。
   */
  const pendingKnown = input.pendingComplete !== false && !pendingGateFailed

  const quantityEpsilon = input.quantityEpsilon ?? QUANTITY_EPSILON
  const lines: OrderFreezeLine[] = []
  const missingFrozenOrderNos: string[] = []
  const incompleteOrderNos: string[] = []
  let documentCents: number | null = 0
  let pendingSettleCents = 0
  let pendingRefundCents = 0
  let settledTotalCents = 0
  let settledTotalBroken = false

  for (const order of buys) {
    const orderMatches = matchesByOrder.get(order.id) ?? []
    const frozenCents = toCents(order.frozenAmount)

    // 成交明细是否覆盖 matchedQuantity：不足时不能用残缺明细下结论
    const matchedQty = toFinite(order.matchedQuantity) ?? 0
    let detailQty = 0
    let detailBroken = false
    let settledCents = 0
    let refundCents = 0
    let pendingCents = 0

    for (const match of orderMatches) {
      const qty = toFinite(match.matchedQuantity)
      const amountCents = toCents(match.totalAmount)
      const settlementPrice = toFinite(match.settlementPrice)
      if (qty === null || amountCents === null || settlementPrice === null) {
        detailBroken = true
        continue
      }
      detailQty += qty
      settledCents += amountCents
      let matchRefundCents = 0
      const orderPrice = toFinite(order.price)
      // 成交价低于挂单价：差额已被 unfreeze 回可用（DoubleAuctionService.java:466-471）
      if (orderPrice !== null && settlementPrice < orderPrice) {
        const refund = mulQtyPrice(qty, orderPrice - settlementPrice)
        if (refund === null) detailBroken = true
        else matchRefundCents = Math.round(refund * 100)
      }
      refundCents += matchRefundCents
      // 待审那笔：成交额 + 同一笔撮合的差价都还锁在冻结桶里（复算已在上面的闸门里完成）
      const txId = toFinite(match.transactionId)
      if (txId !== null && pendingIds.has(txId)) {
        const pendingAmountCents = pendingAmountById.get(txId) ?? amountCents
        pendingCents += pendingAmountCents + matchRefundCents
        pendingSettleCents += pendingAmountCents
        pendingRefundCents += matchRefundCents
      }
    }

    // E_o = 成交扣划 + 已退差价 − 待审部分（待审那部分还没结算，归 P 而不是 E）
    settledTotalCents += settledCents + refundCents - pendingCents

    const detailIncomplete = detailBroken || Math.abs(detailQty - matchedQty) > quantityEpsilon
    if (detailIncomplete) {
      incompleteOrderNos.push(order.orderNo)
      // 明细不全时「已结算额」只是下界，不能当精确值展示
      settledTotalBroken = true
    }

    // 逐单 legacy：本单或它名下任一撮合早于审计起点
    const legacy = isHistory(order.createdAt)
      || orderMatches.some((match) => isHistory(match.createdAt ?? ''))

    let remainingCents: number | null
    if (order.status === ORDER_STATUS_CANCELLED) {
      // 撤单已把未成交部分的冻结原路解冻：剩余冻结恒为 0（不看 frozenAmount）
      remainingCents = 0
    } else if (frozenCents === null) {
      missingFrozenOrderNos.push(order.orderNo)
      remainingCents = null
    } else if (detailIncomplete) {
      remainingCents = null
    } else {
      remainingCents = frozenCents - settledCents - refundCents
    }

    if (remainingCents === null) {
      documentCents = null
    } else if (documentCents !== null) {
      documentCents += remainingCents
    }

    lines.push({
      orderId: order.id,
      orderNo: order.orderNo,
      frozenAmount: frozenCents === null ? null : fromCents(frozenCents),
      settled: fromCents(settledCents),
      refund: fromCents(refundCents),
      remaining: remainingCents === null ? null : fromCents(remainingCents),
      pending: pendingKnown ? fromCents(pendingCents) : null,
      status: order.status,
      overReleased: remainingCents !== null && remainingCents < 0,
      detailIncomplete,
      legacy,
    })
  }

  const accountCents = toCents(input.accountFrozen)
  const pendingSettleTotalCents = pendingKnown ? pendingSettleCents : null
  const pendingRefundTotalCents = pendingKnown ? pendingRefundCents : null
  const pendingUnsettledCents = pendingSettleTotalCents === null || pendingRefundTotalCents === null
    ? null
    : pendingSettleTotalCents + pendingRefundTotalCents
  // 单据侧冻结 D = ΣR + ΣP；P 未取到/不精确时 D 也只能是 null，不拿 R 冒充
  const documentTotalCents = documentCents === null || pendingUnsettledCents === null
    ? null
    : documentCents + pendingUnsettledCents
  const residualCents = accountCents === null || documentTotalCents === null
    ? null
    : accountCents - documentTotalCents
  const overReleasedCount = lines.filter((line) => line.overReleased).length

  const base = {
    accountFrozen: accountCents === null ? null : fromCents(accountCents),
    remainingTotal: documentCents === null ? null : fromCents(documentCents),
    settledAmount: settledTotalBroken || !pendingKnown ? null : fromCents(settledTotalCents),
    pendingUnsettled: pendingUnsettledCents === null ? null : fromCents(pendingUnsettledCents),
    pendingSettleAmount: pendingSettleTotalCents === null ? null : fromCents(pendingSettleTotalCents),
    pendingRefundAmount: pendingRefundTotalCents === null ? null : fromCents(pendingRefundTotalCents),
    pendingTradeCount,
    pendingExpected: input.pendingTotal ?? pendingTrades.length,
    pendingComplete: input.pendingComplete !== false,
    documentFrozen: documentTotalCents === null ? null : fromCents(documentTotalCents),
    residual: residualCents === null ? null : fromCents(residualCents),
    diffAmount: residualCents === null ? null : fromCents(Math.abs(residualCents)),
    lines,
    overReleasedCount,
    excludedSellCount,
    historyCount,
    legacyMatchCount,
    orphanMatchCount,
    missingFrozenOrderNos,
    incompleteOrderNos,
    buyOrderCount: buys.length,
    matchCount: matches.length,
    ordersComplete: input.ordersComplete !== false,
    matchesComplete: input.matchesComplete !== false,
    ordersExpected: input.ordersTotal ?? orders.length,
    matchesExpected: input.matchesTotal ?? matches.length,
  }

  // 1) 账户冻结缺失：不知道账户这一侧
  if (accountCents === null) {
    return { ...base, status: 'UNVERIFIABLE', reason: null, kind: null }
  }
  // 2) 取数/明细不全：宁可 PARTIAL，不假装完整
  if (
    input.ordersComplete === false
    || input.matchesComplete === false
    || input.pendingComplete === false
    || pendingGateFailed
    || orphanMatchCount > 0
    || missingFrozenOrderNos.length > 0
    || incompleteOrderNos.length > 0
  ) {
    return { ...base, status: 'UNVERIFIABLE', reason: 'PARTIAL', kind: null }
  }

  // 3) 历史窗口存在：修复前的金额口径不可复核，一律不判定。
  //    改前「历史只附注记、分类照给」正是把脏历史标成「已平」的机制；现在数字照常返回，
  //    但不得给出 MATCHED / EQUATION_GAP（那会让一条不可复核的历史看起来是结论）。
  if (historyCount > 0) {
    return { ...base, status: 'UNVERIFIABLE', reason: 'HISTORY', kind: null }
  }

  const residual = residualCents as number
  const epsilonCents = epsilon * 100
  // 4) 分类：差额方向决定语气，绝不夹取
  let status: FreezeReconStatus = 'MATCHED'
  let kind: FreezeDiffKind | null = null
  if (residual < -epsilonCents) {
    status = 'EQUATION_GAP'
    kind = 'DOC_OVERSTATED'
  } else if (residual > epsilonCents) {
    status = 'EQUATION_GAP'
    kind = 'ORPHAN_FROZEN'
  }

  return { ...base, status, kind, reason: null }
}

/**
 * 结论 → i18n 键。**沿用 common.recon.* 的既有词表**，只有一处例外：
 * EQUATION_GAP 在冻结口径下叫「冻结差额」而不是「口径差额」——后者是恒等式
 * （累计发放/回收/消费）的专有名词，混用会让两处差异看起来是同一件事。
 */
export const FREEZE_STATUS_KEYS: Record<FreezeReconStatus, string> = {
  MATCHED: 'common.recon.statusMatched',
  UNVERIFIABLE: 'common.recon.statusUnverifiable',
  EQUATION_GAP: 'common.freezeRecon.statusFreezeGap',
}

/**
 * 结论 → el-tag 色，沿用 ledgerStatusTagType 的四类语气：
 * 一致 success；单据高估 warning（单据还没回写，原因已知）；无主冻结 danger（账上有冻结找不到单据）；
 * 无法判定 info（不是「坏」，是「没结论」）。
 */
export function freezeReconTagType(
  status: FreezeReconStatus,
  kind: FreezeDiffKind | null = null,
): 'success' | 'danger' | 'warning' | 'info' {
  if (status === 'UNVERIFIABLE') return 'info'
  if (status === 'MATCHED') return 'success'
  // EQUATION_GAP：按差额方向给语气
  if (kind === 'DOC_OVERSTATED') return 'warning'
  if (kind === 'ORPHAN_FROZEN') return 'danger'
  return 'warning'
}
