/**
 * 审核一屏的纯判定函数（REQ-S3-01..04 / 22-UI-SPEC §S1.1 / §S5）。
 *
 * 【为什么这些逻辑必须离开 .vue】
 * 对照表是「六列 × 七种取值状态」的组合，一致性、变化幅度、差异原因三者还要
 * 按固定优先级求值（R5 → R2/R3/R4 → R6 → R1）。这类判定靠 DOM 断言覆盖不完：
 * 一个「先判参照系缺失还是先判本期缺失」的顺序错误，在界面上只表现为某一行
 * 少了一句「本期未申报」，肉眼很难在评审时看出来。抽成纯函数后可以逐格穷举。
 *
 * 【本模块的硬约束】
 * - 不 import 任何 i18n（返回 key + params，由模板 t() 渲染）；
 * - 不 import `GRID_FACTOR_*` 等前端常量（因子与来源必须来自后端 DTO，
 *   见 D-22-07 / D-22-10「服务端无法证实就不放行」）；
 * - 不解析 `emissionData` 取来源或因子——只读后端下发字段。
 *
 * @author OAISS Team
 */

/** 可审核状态：SUBMITTED(1) / UNDER_REVIEW(2)。与 AuditList.vue 的闸门共用同一实现。 */
export const REVIEWABLE_STATUSES = new Set([1, 2])

/** 一行对照表的最小结构（来自 `CarbonReportResponse`） */
export interface ComparisonSource {
  /** 报告状态（1/2 待审，3 通过，4 驳回，5 已上链） */
  status?: number | null
  /** 最近一次审核轮次 = MAX(round_no)；无历史为 null/undefined */
  lastReviewRound?: number | null
  scope1Emission?: number | null
  scope2Emission?: number | null
  scope3Emission?: number | null
  totalEmission?: number | null
}

/** 上期同一组排放项（后端 `priorEmission`）；无上期为 null */
export interface PriorEmissionSource {
  reportNo?: string | null
  accountingPeriod?: string | null
  scope1Emission?: number | null
  scope2Emission?: number | null
  scope3Emission?: number | null
  totalEmission?: number | null
}

/** 来源声明（后端 `dataSource`）；未声明为 null */
export interface DataSourceSource {
  type?: string | null
  voucherNo?: string | null
  issuer?: string | null
  issuedOn?: string | null
}

/** 一致性三态 */
export type Consistency = 'consistent' | 'inconsistent' | 'uncomparable'

/** 差异原因的 i18n key + 插值参数（模板侧 t() 渲染） */
export interface ReasonText {
  /**
   * i18n key；为 null 时渲染 {@link literal}。
   *
   * `—` 不是语言，而是「无须解释」的占位符（§S1.1 的 R1 / R6），
   * 归于 i18n 只会在双语里各加一个同值的键，门禁计数虚增而无消费者收益。
   */
  key: string | null
  params?: Record<string, string>
  /** key 为 null 时直接渲染的字面量 */
  literal?: string
}

export interface ComparisonRow {
  /** 行身份（i18n key，如 `auditReview.rowScope1`） */
  itemKey: string
  /** 本期值（核查报告列）；null 表示未申报 */
  current: number | null
  /** 上期值（排放报告(核查前)列）；null 表示无上期 */
  prior: number | null
  consistency: Consistency
  /** 变化幅度文本；不适用时为 null（模板渲染 deltaNotApplicable） */
  deltaText: string | null
  /** 差异原因 */
  reason: ReasonText
  /** 是否总量行（模板据此加 Heading 档与 tabular-nums） */
  isTotal: boolean
}

/** 该行「本期是否有值」的数值判据：null / undefined / 非有限数一律视为缺失 */
function num(value: number | null | undefined): number | null {
  if (value === null || value === undefined) return null
  const n = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(n) ? n : null
}

/**
 * 审核轮次（§S5 谓词 B：显示用，**只读 status 与 lastReviewRound**）。
 *
 * 【为什么签名里没有 activeTab / canReviewRow】
 * 轮次回答的是「这份报告被送审到第几次」——报告自身的属性。
 * `canReviewRow` 回答的是「这一行现在能不能被点开审核」——与审核员此刻在哪个
 * 队列里有关（`activeTab === 'pending'`）。两者用同一个输入会给出两个值：
 * 一条 status∈{1,2}、lastReviewRound=1 的重提报告，按 canReviewRow 取数会在
 * pending 页显示「第 2 次」、在 all 页显示「第 1 次」。把 tab 从签名里去掉，
 * 让「不该读」这件事在类型层面就写不出来。
 *
 * 规则：可审核状态（1/2）→ `lastReviewRound + 1`（接下来要审的是下一轮）；
 * 其它状态 → `max(lastReviewRound, 1)`（已完成/已驳回的轮次，最小为 1）。
 */
export function reviewRoundOf(row: Pick<ComparisonSource, 'status' | 'lastReviewRound'> | null | undefined): number {
  const lastReviewRound = Number(row?.lastReviewRound ?? 0)
  const status = Number(row?.status)
  return REVIEWABLE_STATUSES.has(status)
    ? lastReviewRound + 1
    : Math.max(lastReviewRound, 1)
}

/**
 * 报告是否为「历史 25 参国标模板」形态（REQ-S3-03 的唯一判据）。
 *
 * 【判据必须是 templateType，不是「有没有 nationalStandardInputs」】
 * 两数载荷**也带** `nationalStandardInputs`——里面放着 purchasedElectricity /
 * electricityEmissionFactor / gridEmissionFactor / gridFactorYear / gridFactorSource，
 * 唯独没有 `templateType`（`reportPayload.ts` 实测）。若按「有没有该节点」判断，
 * 两数报告会被误挂载 25 参明细面板，而那正是 REQ-S3-03 明令禁止的。
 *
 * 解析失败返回 false：坏载荷宁可当两数报告（不挂明细面板），
 * 也不当成 25 参报告去渲染一张不知所谓的参数表。
 */
export function hasNationalParams(emissionData: string | null | undefined): boolean {
  if (!emissionData) return false
  let parsed: unknown
  try {
    parsed = JSON.parse(emissionData)
  } catch {
    return false
  }
  const inputs = (parsed as { nationalStandardInputs?: { templateType?: unknown } } | null)
    ?.nationalStandardInputs
  if (!inputs || typeof inputs !== 'object') return false
  const templateType = inputs.templateType
  return typeof templateType === 'string' && templateType.trim() !== ''
}

/** 一致性阈值：两位小数显示值相同即视为一致（避免「差 0.004 却标不一致」的噪声） */
const CONSISTENCY_EPSILON = 0.005

/** 可选行的渲染阈值：绝对值为 0 或极小时不渲染该行 */
const ROW_VISIBLE_EPSILON = 0.0001

/**
 * 差异原因求值（§S1.1 规定值，顺序固定 **R5 → R2/R3/R4 → R6 → R1**）。
 *
 * 【为什么 R5 必须优先于 R6】
 * R5 说的是「本期没报」，R6 说的是「上期没有」。把确定事实（本期缺失）
 * 让位给参照系缺失（上期没有），审核员会以为问题出在对比，而问题出在申报。
 * 两数报告里 scope2 恒为 null 是常规形态（纯自供电企业不写 scope2），
 * 所以这不是边角情况——没有 R5，界面上就只能给「不可比」配一个空白或 `—`，
 * 把「本期没报」和「上期没有」混成同一种沉默。
 *
 * R1 必须最后判：只有「已判定一致」才意味着无须解释。
 */
function reasonFor(
  row: Pick<ComparisonRow, 'current' | 'consistency'>,
  dataSource: DataSourceSource | null | undefined,
): ReasonText {
  // R5：本期值为 null（未申报），无论上期有无
  if (row.current === null) {
    return { key: 'auditReview.reasonCurrentUndeclared' }
  }
  // R2 / R3 / R4：不一致时的三个互斥子因，按来源声明状态分流
  if (row.consistency === 'inconsistent') {
    const type = (dataSource?.type ?? '').trim()
    const voucherNo = (dataSource?.voucherNo ?? '').trim()
    if (!type) {
      // R4：未声明来源。复用 §S4 的 `未声明来源` 文案，不新建同义键
      return { key: 'auditReview.sourceUndeclared' }
    }
    const typeLabel = sourceTypeKey(type)
    if (voucherNo) {
      return {
        key: 'auditReview.reasonBasisWithVoucher',
        params: { type: typeLabel, voucherNo },
      }
    }
    return { key: 'auditReview.reasonBasis', params: { type: typeLabel } }
  }
  // R6 / R1：上期缺失或已判定一致 → `—`（无须解释，不是一句话）
  return { key: null, literal: '—' }
}

/**
 * 来源类型枚举 → i18n key（复用企业侧既有 `twoNumber.sourceType*`，不新建同义键）。
 *
 * 未知枚举值原样返回，便于现场看出后端下发了未映射的类型——
 * 比「悄悄渲染成空白」更可诊断。
 */
function sourceTypeKey(type: string): string {
  switch (type) {
    case 'METERED':
      return 'twoNumber.sourceTypeMetered'
    case 'OFFICIAL_DEFAULT':
      return 'twoNumber.sourceTypeOfficialDefault'
    case 'THIRD_PARTY_REPORT':
      return 'twoNumber.sourceTypeThirdPartyReport'
    default:
      return type
  }
}

/**
 * 数值格式化：与既有 `formatNumber(v, fallback, 2)` 同口径（千分位 + 最多两位小数）。
 *
 * 【为什么不直接 import formatNumber】
 * 本模块要求可在 node 环境纯函数测试，不依赖其它工具模块的副作用；
 * 二十行内的等价实现比一条跨模块依赖更容易锁定行为。`zh-CN` 千分位口径
 * 与 `utils/format.ts` 一致（逗号分位、小数点）。
 */
function formatAbs(value: number): string {
  return Math.abs(value).toLocaleString('zh-CN', {
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  })
}

/**
 * 变化幅度文本（§S1.1 规定格式）：`+1,234.56（+12.34%）` / `-1,234.56（-12.34%）`。
 *
 * 【为什么先算绝对差再定符号】
 * 直接由「本期/上期」算百分比会出现 `+0.00（-0.01%）` 这类自相矛盾的输出：
 * 绝对差四舍五入后是 0.00，百分比却仍是负数。先由绝对差定符号，再让百分比
 * 沿用同号，两处永远一致。
 *
 * 上期为 0 或任一为 null → null（模板渲染「不适用」）。
 */
function deltaTextOf(current: number | null, prior: number | null): string | null {
  if (current === null || prior === null || prior === 0) return null
  const diff = current - prior
  // 绝对差四舍五入后就是 0.00 → 统一给「+0.00（+0.00%）」。
  // 此时符号由浮点残差决定（999.996 − 1000 = −0.004），若照搬会输出 −0.00，
  // 与「一致」这一定性读起来自相矛盾。零就是零，不带方向。
  if (Math.round(Math.abs(diff) * 100) === 0) {
    return `+${formatAbs(0)}（+${(0).toFixed(2)}%）`
  }
  const sign = diff > 0 ? '+' : '-'
  const percent = (diff / Math.abs(prior)) * 100
  return `${sign}${formatAbs(diff)}（${sign}${Math.abs(percent).toFixed(2)}%）`
}

/** 一致性判定：两侧均有值且差 ≤ 0.005 → 一致；差 > 0.005 → 不一致；任一缺失 → 不可比 */
function consistencyOf(current: number | null, prior: number | null): Consistency {
  if (current === null || prior === null) return 'uncomparable'
  return Math.abs(current - prior) <= CONSISTENCY_EPSILON ? 'consistent' : 'inconsistent'
}

/** 组装一行 */
function buildRow(
  itemKey: string,
  current: number | null,
  prior: number | null,
  dataSource: DataSourceSource | null | undefined,
  isTotal = false,
): ComparisonRow {
  const consistency = consistencyOf(current, prior)
  return {
    itemKey,
    current,
    prior,
    consistency,
    deltaText: deltaTextOf(current, prior),
    reason: reasonFor({ current, consistency }, dataSource),
    isTotal,
  }
}

/**
 * 构建对照表行集（§S1.1，行序固定）。
 *
 * 行序：scope1（恒渲染）→ scope2（恒渲染）→ scope3（仅当非 null 且 |值| > 0.0001）
 * → 其他过程排放（total − s1 − s2 − s3，仅当 |值| > 0.0001）→ 总量（恒渲染）。
 *
 * 【为什么 scope3 不并入「其他过程排放」】
 * 那会让一个真实申报项消失在一句含混的行名里。两行都不渲染时表格只剩三行
 * （scope1 / scope2 / 总量）——这正是多数两数报告的实际形态，无需占位行。
 *
 * 【null 绝不渲染成 0】
 * 本期 null → 模板渲染「未申报」，上期 null → 「无上期」。补 0 等于替企业
 * 声明「本期确实无此项排放」，那是审核侧最不能做的推断。
 */
export function buildComparisonRows(
  report: ComparisonSource | null | undefined,
  priorEmission: PriorEmissionSource | null | undefined,
  dataSource: DataSourceSource | null | undefined,
): ComparisonRow[] {
  const scope1 = num(report?.scope1Emission)
  const scope2 = num(report?.scope2Emission)
  const scope3 = num(report?.scope3Emission)
  const total = num(report?.totalEmission)

  const priorScope1 = num(priorEmission?.scope1Emission)
  const priorScope2 = num(priorEmission?.scope2Emission)
  const priorScope3 = num(priorEmission?.scope3Emission)
  const priorTotal = num(priorEmission?.totalEmission)

  const rows: ComparisonRow[] = [
    buildRow('auditReview.rowScope1', scope1, priorScope1, dataSource),
    buildRow('auditReview.rowScope2', scope2, priorScope2, dataSource),
  ]

  if (scope3 !== null && Math.abs(scope3) > ROW_VISIBLE_EPSILON) {
    rows.push(buildRow('auditReview.rowScope3', scope3, priorScope3, dataSource))
  }

  // 其他过程排放 = 总量 − 三范围。任一侧缺总量或三范围不全时无法计算，该行不渲染。
  if (total !== null) {
    const process = total - (scope1 ?? 0) - (scope2 ?? 0) - (scope3 ?? 0)
    if (Math.abs(process) > ROW_VISIBLE_EPSILON) {
      let priorProcess: number | null = null
      if (priorTotal !== null && priorEmission) {
        priorProcess = priorTotal
          - (priorScope1 ?? 0) - (priorScope2 ?? 0) - (priorScope3 ?? 0)
      }
      rows.push(buildRow('auditReview.rowProcess', process, priorProcess, dataSource))
    }
  }

  rows.push(buildRow('auditReview.rowTotal', total, priorTotal, dataSource, true))
  return rows
}
