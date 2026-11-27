/**
 * Format ISO date string to friendly display format
 * "2026-05-14T17:22:28" → "2026-05-14 17:22:28"
 */
export function formatDateTime(value: string | null | undefined): string {
  if (!value) return ''
  return value.replace('T', ' ').substring(0, 19)
}

/**
 * 链上时间（UTC）→ 本地时区展示时间。
 *
 * 链码写入的 `createdAt` 是 `time.Now().Format(time.RFC3339)`，容器时区为 UTC，
 * 形如 `2026-11-27T09:47:49Z`。`formatDateTime` 只做字符串截断，等于把 UTC 当本地时间打印：
 * 东八区用户会在同一块「链上履历」面板里看到「版本时间 09:47」与「存证上链时间 17:47」
 * 两个相差 8 小时的时间（2026-11-27 实测 id=14 / id=5 均如此）。
 *
 * 本地时间串（无时区标记）不走此函数——那些由后端按本地时区序列化，截断即正确。
 */
export function formatChainTime(value: string | null | undefined): string {
  if (!value) return ''
  const text = value.trim()
  const hasZone = /(Z|[+-]\d{2}:?\d{2})$/.test(text)
  const date = new Date(hasZone ? text : `${text}Z`)
  if (Number.isNaN(date.getTime())) {
    // 解析不了就退回原样截断：显示一个可疑时间，好过显示空
    return formatDateTime(value)
  }
  const pad = (n: number) => String(n).padStart(2, '0')
  return (
    `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ` +
    `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
  )
}

/**
 * 数字千分位格式化（UI/UX 规范：长数字必须加千分位，避免 "50000" 这类难读数字）
 *
 * - 千位以上加分隔符：50000 → "50,000"
 * - 保留小数（最多 maxFractionDigits 位，去掉无意义的尾随零）：9449.98 → "9,449.98"
 * - 非数字/空值原样返回占位符，避免出现 "NaN"
 *
 * @param value 数值或数字字符串
 * @param fallback 不可解析时的占位符（默认 '-'）
 * @param maxFractionDigits 最多保留的小数位（默认 2）
 */
export function formatNumber(
  value: number | string | null | undefined,
  fallback = '-',
  maxFractionDigits = 2,
): string {
  if (value === null || value === undefined || value === '') return fallback
  const num = typeof value === 'number' ? value : Number(value)
  if (!Number.isFinite(num)) return fallback
  return num.toLocaleString('zh-CN', { maximumFractionDigits: maxFractionDigits })
}

/**
 * 带单位的数量展示：50000 → "50,000 tCO₂e"
 */
export function formatNumberWithUnit(
  value: number | string | null | undefined,
  unit: string,
  fallback = '-',
  maxFractionDigits = 2,
): string {
  const formatted = formatNumber(value, fallback, maxFractionDigits)
  return formatted === fallback ? fallback : `${formatted} ${unit}`
}

/**
 * 附件字节数展示：1536 → "2 KB"，3145728 → "3.0 MB"
 *
 * 原为 3 处页面各写一份（AuditList / CarbonReportDetail / CarbonReportForm），
 * 前两份逐字节相同，第三份缺了空值与负数兜底。合并后统一取更严谨的语义：
 * 空值或负数一律显示占位符，避免把 -1 渲染成 "-1 B"。
 */
export function formatAttachmentSize(
  size: number | null | undefined,
  fallback = '-',
): string {
  if (size === null || size === undefined || !Number.isFinite(size) || size < 0) {
    return fallback
  }
  if (size >= 1024 * 1024) return `${(size / 1024 / 1024).toFixed(1)} MB`
  if (size >= 1024) return `${(size / 1024).toFixed(0)} KB`
  return `${size} B`
}
