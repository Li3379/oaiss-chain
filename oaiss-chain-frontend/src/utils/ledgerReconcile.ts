/**
 * ==============================================================================
 * 【工具模块】：账本对账（相邻流水首尾相接 + 末笔与当前余额比对）
 * 【使用方】：企业端碳币账户页 (CarbonCoin.vue) 与 企业信息页配额账本 (EnterpriseInfo.vue)
 * 【性质】：纯函数——不引 Vue、不引 i18n、不发请求、不落库
 *
 * 【为什么抽成一处】
 *   两页的账本字段名不同（carbon_coin_transaction.balance_before/after 与
 *   quota_transaction.tradable_before/after），但判定逻辑是同一件事：
 *   「较旧一笔的期末 === 较新一笔的期初」「最新一笔的期末 === 账户当前余额」。
 *   若两页各写一遍相邻比对，就是同一算法两份实现，必然在边界条件上分叉
 *   （倒序输入、精度、筛选子集）。页面只做「把自家行映射成 LedgerEntry」这一层适配。
 *
 * 【为什么不做定时对账/不落库】
 *   差异是「用已返回的前后值当场算」的即时判定。落库会把一个纯计算结论变成需要
 *   维护的状态机；而在写侧补齐前（Freeze/Unfreeze/Transfer 不写流水）它必然长期是
 *   「断」，持久化一个长期为「断」的状态没有业务收益。
 *
 * 【三类差异语义，不能混成一个红叉】
 *   - CHAIN_BREAK（danger）：账本身接不上——较旧一笔的期末 ≠ 较新一笔的期初，是事实缺陷。
 *   - BALANCE_GAP（warning）：末笔之后余额又动了但没流水。对碳币是「挂单冻结/解冻、
 *     P2P 转出未写流水」，对配额是「挂单冻结、成交扣减尚未记账」——原因已知的缺口。
 *   - UNVERIFIABLE（info）：不是差异，是「这段数据不适合下结论」（筛选子集/更早流水未加载/空账/
 *     只有历史区间流水）。
 *
 * 【为什么需要 auditFrom 切段（本轮新增）】
 *   写侧补齐之前的历史流水不迁移、不重算（重算等于伪造平账），它们的 before/after
 *   本来就是编造的，链式校验必然断裂。若把这类断裂当成 CHAIN_BREAK 报出来，面板永远红；
 *   若直接忽略，cutover 之后的真断裂又会被一起吞掉——那是假绿。
 *   唯一诚实的做法：按审计起点把流水切成 history / audited 两段，**只对 audited 段下结论**，
 *   history 段的笔数如实上报，由文案说明「历史区间不可对账」。
 * ==============================================================================
 */

/** 差异种类（也用作行状态；MATCHED 之外的三类都需要人看） */
export type LedgerDiffKind = 'CHAIN_BREAK' | 'BALANCE_GAP' | 'UNVERIFIABLE'

/** 整本账的判定结论 */
export type LedgerStatus = 'MATCHED' | LedgerDiffKind

/** 恒等式口径（累计发放 − 累计回收 − 累计消费 vs 可用 + 冻结）的判定结论 */
export type LedgerIdentityStatus = 'MATCHED' | 'EQUATION_GAP'

/** 无法下结论的原因：筛成子集 / 只核了本页 / 空账 / 全部落在历史区间 */
export type LedgerReconReason = 'FILTERED' | 'PARTIAL' | 'EMPTY' | 'HISTORY' | null

/** 一笔流水的对账视角——页面只需从自家字段映射出这五个值 */
export interface LedgerEntry {
  id: number
  /** 变动前余额；缺值为 null（不参与比对，不能当成 0） */
  before: number | null
  /** 变动后余额；缺值为 null */
  after: number | null
  /** 发生时间（ISO 字符串，用于归一先后顺序） */
  at: string
  /** 人可读的身份：流水号（无则 #id） */
  label: string
}

/** 一条断点：指名道姓地摊开「哪两笔、期望、实际、差多少」 */
export interface LedgerBreak {
  kind: LedgerDiffKind
  /** 断点落在哪一行（链式断裂指向较新那一笔） */
  rowId: number | null
  /** 与之配对的那一行（较旧一笔）；期末差额时为空 */
  counterRowId: number | null
  expected: number | null
  actual: number | null
  /** 带符号：actual − expected */
  delta: number
  at: string
}

export interface LedgerRecon {
  status: LedgerStatus
  /** 实际参与判定的笔数（= audited 段笔数；空账/纯历史为 0） */
  checked: number
  /**
   * 审计起点之前的笔数（历史区间）。
   *
   * <p>这些笔**不参与**判定，但它们的存在必须在界面上如实说明——
   * 「没报断点」不等于「历史也是对的」。
   */
  historyCount: number
  breaks: LedgerBreak[]
  reason: LedgerReconReason
}

export interface LedgerReconOptions {
  /** 账户当前余额；null/undefined = 不做期末比对 */
  currentBalance?: number | null
  /** 只有最新页能拿末笔与当前余额比（第 2 页起末笔不是最新一笔） */
  isNewestPage?: boolean
  /** 还有更早流水未加载 → 期初不可验证 */
  hasOlderRows?: boolean
  /** 已被类型筛选成子集 → 相邻关系不存在，任何比对都是误报 */
  nonContiguous?: boolean
  /**
   * 审计起点（ISO 8601 带时区）。早于该时刻的流水划入 history 段：
   * 不参与链式与期末判定，也不产生 CHAIN_BREAK。缺省 = 不切段（全部参与判定）。
   */
  auditFrom?: string | null
  /** 容差；碳币列是 2 位小数、配额列是 4 位小数，见下方常量 */
  epsilon?: number
}

/** 恒等式校验的输入：账户的累计口径与当前两个余额 */
export interface LedgerIdentityInput {
  issued: number
  clawback: number
  spent: number
  available: number
  frozen: number
}

export interface LedgerIdentityResult {
  /** 累计发放 − 累计回收 − 累计消费 */
  expected: number
  /** 可用 + 冻结 */
  actual: number
  /** actual − expected（带符号） */
  residual: number
  status: LedgerIdentityStatus
}

/**
 * 碳币列精度 2 位 → 半分位容差。
 * 用「半分位」而不是「一位」是既容忍列精度的四舍五入，又不吞掉真实的 1 分钱断裂。
 */
export const LEDGER_EPSILON_COIN = 0.005

/** 配额列精度 4 位 → 万分位的一半 */
export const LEDGER_EPSILON_QUOTA = 0.00005

/** 恒等式默认容差：多笔累加的四舍五入误差上限，远小于 1 枚碳币 */
export const IDENTITY_DEFAULT_EPSILON = 0.05

/** 有限数归一：null/undefined/NaN/Infinity 一律返回 null（「不知道」不是 0） */
function toFinite(value: number | null | undefined): number | null {
  if (value === null || value === undefined) return null
  const num = Number(value)
  return Number.isFinite(num) ? num : null
}

/**
 * 归一为「旧 → 新」。
 *
 * <p>两个 Repository 都是 `OrderByCreatedAtDesc`（倒序返回），直接相邻比对会把
 * 「较新 → 较旧」当成断裂；同秒内多笔用 id 兜底定序（id 自增即写入顺序）。
 */
function sortAscending(entries: LedgerEntry[]): LedgerEntry[] {
  return [...entries].sort((a, b) => {
    if (a.at !== b.at) return a.at < b.at ? -1 : 1
    return a.id - b.id
  })
}

/**
 * 账本对账：链式首尾相接 + 期末余额，按固定判定顺序给唯一结论。
 *
 * <p>判定顺序：子集(不判定) → 空账(不判定) → 切段 → 链式(audited) → 期末(audited)
 * → 纯历史(不判定) → 期初不可验证 → 一致。
 *
 * <p><b>切段的口径</b>：时间戳可解析且早于 {@code auditFrom} 的笔进 history 段；
 * 时间戳不可解析的笔**留在 audited 段**（判不了先后就不能假装它是历史——
 * 宁可多报一个断点，也不要把真断点藏进历史）。
 */
export function reconcileLedger(entries: LedgerEntry[], opts: LedgerReconOptions = {}): LedgerRecon {
  const epsilon = opts.epsilon ?? LEDGER_EPSILON_COIN

  // 1) 类型筛选后的子集：相邻两笔之间本来就隔着别的类型，比对必然误报。
  //    这是结构上的保险——比事后「熔断开关」更靠前。
  if (opts.nonContiguous) {
    return { status: 'UNVERIFIABLE', checked: 0, historyCount: 0, breaks: [], reason: 'FILTERED' }
  }

  const list = (entries ?? []).filter((entry) => entry !== null && entry !== undefined)
  // 2) 空账：没有流水不等于「已对平」，不显示绿色结论
  if (list.length === 0) {
    return { status: 'UNVERIFIABLE', checked: 0, historyCount: 0, breaks: [], reason: 'EMPTY' }
  }

  // 3) 按审计起点切段。auditFrom 缺失/不可解析时不切段（全部参与判定）。
  const auditFromMs = typeof opts.auditFrom === 'string' ? Date.parse(opts.auditFrom) : NaN
  const hasCutover = Number.isFinite(auditFromMs)
  const isHistory = (entry: LedgerEntry): boolean => {
    if (!hasCutover) return false
    const atMs = Date.parse(entry.at)
    if (!Number.isFinite(atMs)) return false // 判不了先后 → 留在 audited，宁可吵
    return atMs < auditFromMs
  }

  const audited = list.filter((entry) => !isHistory(entry))
  const historyCount = list.length - audited.length

  if (audited.length === 0) {
    // 4) 全部落在历史区间：没有任何可判定的一笔。这不是 MATCHED，
    //    也不是缺陷——如实说「只有历史流水，不可对账」。
    return {
      status: 'UNVERIFIABLE',
      checked: 0,
      historyCount,
      breaks: [],
      reason: 'HISTORY',
    }
  }

  const sorted = sortAscending(audited)
  const breaks: LedgerBreak[] = []

  // 5) 链式：每对相邻 older → newer，要求 older.after ≈ newer.before
  for (let i = 1; i < sorted.length; i += 1) {
    const older = sorted[i - 1]
    const newer = sorted[i]
    const olderAfter = toFinite(older.after)
    const newerBefore = toFinite(newer.before)
    // 任一侧缺值就无法判定，跳过——不能把「不知道」记成断裂
    if (olderAfter === null || newerBefore === null) continue
    if (Math.abs(newerBefore - olderAfter) > epsilon) {
      breaks.push({
        kind: 'CHAIN_BREAK',
        rowId: newer.id,
        counterRowId: older.id,
        expected: olderAfter,
        actual: newerBefore,
        delta: newerBefore - olderAfter,
        at: newer.at,
      })
    }
  }

  // 6) 期末：仅最新页且已知当前余额时，末笔 after 应等于当前余额
  if (opts.isNewestPage === true) {
    const currentBalance = toFinite(opts.currentBalance)
    if (currentBalance !== null) {
      const newest = sorted[sorted.length - 1]
      const newestAfter = toFinite(newest.after)
      if (newestAfter !== null && Math.abs(currentBalance - newestAfter) > epsilon) {
        breaks.push({
          kind: 'BALANCE_GAP',
          rowId: newest.id,
          counterRowId: null,
          expected: newestAfter,
          actual: currentBalance,
          delta: currentBalance - newestAfter,
          at: newest.at,
        })
      }
    }
  }

  // 7) 状态取最严重者：CHAIN_BREAK > BALANCE_GAP > UNVERIFIABLE > MATCHED
  if (breaks.some((item) => item.kind === 'CHAIN_BREAK')) {
    return { status: 'CHAIN_BREAK', checked: sorted.length, historyCount, breaks, reason: null }
  }
  if (breaks.length > 0) {
    return { status: 'BALANCE_GAP', checked: sorted.length, historyCount, breaks, reason: null }
  }
  // 页内连续但更早流水未加载 / 不是最新页 → 只能说「本页接得上」，不能说「账已对平」
  if (opts.hasOlderRows === true || opts.isNewestPage === false) {
    return { status: 'UNVERIFIABLE', checked: sorted.length, historyCount, breaks: [], reason: 'PARTIAL' }
  }
  return { status: 'MATCHED', checked: sorted.length, historyCount, breaks: [], reason: null }
}

/**
 * 恒等式校验：累计发放 − 累计回收 − 累计消费 = 可用 + 冻结。
 *
 * <p><b>只对「纯发放/回收/兑换」账户严格成立</b>：sellQuota 只加 balance 不加
 * totalIssued，P2P 接收只加 balance，P2P 转出只减 frozen。所以残差不为 0
 * 是**口径外变动**（出售配额所得、P2P 收付），页面必须给出解释项而不是判红。
 */
export function reconcileAccountIdentity(
  input: LedgerIdentityInput,
  epsilon = IDENTITY_DEFAULT_EPSILON,
): LedgerIdentityResult {
  const issued = toFinite(input.issued) ?? 0
  const clawback = toFinite(input.clawback) ?? 0
  const spent = toFinite(input.spent) ?? 0
  const available = toFinite(input.available) ?? 0
  const frozen = toFinite(input.frozen) ?? 0

  const expected = issued - clawback - spent
  const actual = available + frozen
  // 抹掉浮点尾差（如 0.30000000000000004），避免把机器噪声当业务差异
  const residual = Number((actual - expected).toFixed(6))
  return {
    expected,
    actual,
    residual,
    status: Math.abs(residual) > epsilon ? 'EQUATION_GAP' : 'MATCHED',
  }
}

/**
 * 状态 → i18n 键。两侧页面共用同一张表，**不存在第二套差异表达**。
 * 键均落在 common.recon.*（跨页共用词表）。
 */
export const LEDGER_STATUS_KEYS: Record<LedgerStatus | LedgerIdentityStatus, string> = {
  MATCHED: 'common.recon.statusMatched',
  CHAIN_BREAK: 'common.recon.statusChainBreak',
  BALANCE_GAP: 'common.recon.statusBalanceGap',
  EQUATION_GAP: 'common.recon.statusEquationGap',
  UNVERIFIABLE: 'common.recon.statusUnverifiable',
}

/**
 * 状态 → el-tag 色，沿用 ChainOps.vue 的四类视觉范式：
 * 只有 MATCHED 是正常（success）；事实缺陷 danger；原因已知的缺口 warning；
 * 无法判定 info（info 不是「坏」，是「没结论」）。
 */
export function ledgerStatusTagType(
  status: LedgerStatus | LedgerIdentityStatus,
): 'success' | 'danger' | 'warning' | 'info' {
  switch (status) {
    case 'MATCHED':
      return 'success'
    case 'CHAIN_BREAK':
      return 'danger'
    case 'BALANCE_GAP':
      return 'warning'
    default:
      return 'info'
  }
}

/**
 * 断点命中的行 id 集合：流水表用它给「较新一笔 + 配对的较旧一笔」同时加高亮。
 * 两页共用，避免各自从 breaks 里再推一遍。
 */
export function ledgerBreakRowIds(recon: LedgerRecon | null | undefined): Set<number> {
  const ids = new Set<number>()
  for (const item of recon?.breaks ?? []) {
    if (item.rowId !== null) ids.add(item.rowId)
    if (item.counterRowId !== null) ids.add(item.counterRowId)
  }
  return ids
}
