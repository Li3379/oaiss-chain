/**
 * ==============================================================================
 * 【工具模块】：企业端「待处理报告」筛选口径（纯函数，无副作用）
 * 【对应页面】：views/enterprise/CarbonUpload.vue（工作台「去处理」的落点）
 * 【为什么单独成文件】：
 *   `?status=draft,rejected` 这种「两态合并」的语义无法直接交给后端
 *   （`GET /carbon/my-reports` 的 status 只收单个 Integer），因此必须在前端
 *   做一次收窄/过滤。把这段逻辑留在 SFC 里就只能靠挂载整页去测，
 *   抽成纯函数后边界（空值、未知值、大小写、前后空格）可以逐条断言。
 * ==============================================================================
 */
import { ReportStatusEnum } from '../types'

/**
 * 待处理筛选模式。
 *
 * - `''`                — 不过滤（显示全部）
 * - `'draft'`           — 仅草稿（可交给后端 status 参数）
 * - `'rejected'`        — 仅被驳回（可交给后端 status 参数）
 * - `'draft,rejected'`  — 草稿 + 被驳回（后端只收单状态，需前端过滤）
 */
export type TodoStatusMode = '' | 'draft' | 'rejected' | 'draft,rejected'

/**
 * 需要企业行动的状态码集合（D-16-02：待办 = 草稿 + 被驳回）。
 *
 * 从 `ReportStatusEnum` 取，不写裸数字——状态语义调整时这里自动跟随。
 */
export const TODO_STATUS_CODES: number[] = [
  ReportStatusEnum.DRAFT,
  ReportStatusEnum.REJECTED,
]

/**
 * 解析 URL 里的 `?status=` 原始值。
 *
 * 只认三种合法组合，其余一律退化为「不过滤」：
 * - 空 / null / undefined / 空数组 → `''`
 * - `'draft'` / `'rejected'` → 同名
 * - `'draft,rejected'`（顺序无关、允许空格） → `'draft,rejected'`
 *
 * 大小写不敏感、前后空格与项内空格都容忍（用户手改 URL 是常态）。
 * **未知值不报错也不猜**——静默退化为全部，避免拼错参数导致用户看到空列表
 * 却以为是「真的没有待办」。
 *
 * @param raw `route.query.status` 原始值（可能是 string、string[] 或 undefined）
 */
export function parseStatusQuery(raw: unknown): TodoStatusMode {
  const first = Array.isArray(raw) ? raw[0] : raw
  if (typeof first !== 'string') return ''

  const parts = first
    .split(',')
    .map((part) => part.trim().toLowerCase())
    .filter((part) => part.length > 0)

  if (parts.length === 0) return ''

  // 先去重再判长度：'draft,draft' 语义上就是单态 draft，不是「两态组合」。
  const unique = Array.from(new Set(parts))

  if (unique.length === 1) {
    if (unique[0] === 'draft') return 'draft'
    if (unique[0] === 'rejected') return 'rejected'
    return ''
  }

  if (unique.length === 2 && unique.includes('draft') && unique.includes('rejected')) {
    return 'draft,rejected'
  }
  return ''
}

/**
 * 该模式是否能交给后端 `status` 参数（单状态）。
 *
 * `'draft,rejected'` 返回 `undefined` —— 后端只收单个 Integer，
 * 硬塞任一状态都会漏掉另一半。
 */
export function toBackendStatus(mode: TodoStatusMode): number | undefined {
  if (mode === 'draft') return ReportStatusEnum.DRAFT
  if (mode === 'rejected') return ReportStatusEnum.REJECTED
  return undefined
}

/**
 * 按待处理模式过滤行数据（仅 `'draft,rejected'` 需要真正过滤）。
 *
 * 为什么不在 `'draft'` / `'rejected'` 时也过滤一遍：那两态已由后端过滤，
 * 前端再过滤一次只会掩盖「后端没按参数过滤」这类 bug——让服务端成为
 * 单状态的唯一事实来源。
 *
 * 空模式返回原数组（引用不变，避免下游 computed 无谓重算）。
 *
 * @param rows 报告行（任何带 `status` 字段的对象）
 * @param mode 待处理模式
 */
export function filterByTodoStatus<T extends { status?: number | null }>(
  rows: T[],
  mode: TodoStatusMode,
): T[] {
  if (mode !== 'draft,rejected') return rows
  return rows.filter((row) => typeof row.status === 'number' && TODO_STATUS_CODES.includes(row.status))
}
