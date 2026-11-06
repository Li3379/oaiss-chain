/**
 * 采购建议输入派生（纯函数，无 Vue / axios / i18n 依赖）。per CONTEXT D-07。
 *
 * 交易页此前把排放与配额两个输入写死成编造常量直接传给 ML。移除编造值后若没有
 * 可信来源，采购建议能力会永久空白——那是能力回退而不是闭环。本模块把两个输入
 * 接到真实来源：
 *
 *   - currentEmission ← 本企业**权威状态**报告（APPROVED / ON_CHAIN）当年 `totalEmission` 合计
 *   - currentQuota    ← 既有 `getEnterpriseInfo().carbonTradable`
 *
 * 任一来源缺失时返回 null（而不是 0）——0 会被 ML 当成「零排放 / 零配额」，
 * 从而给出与事实相反的采购建议。调用方据 `ready` 决定「如实提示输入不足」。
 */
import type { CarbonReportResponse } from '../types/carbon'
import { ReportStatusEnum } from '../types/enums'

export interface ProcurementInput {
  /** 当年权威状态报告排放合计（吨）；无权威报告时为 null，不是 0 */
  currentEmission: number | null
  /** 可用碳配额（吨）；0 是合法值（配额用尽正是最需要建议的场景） */
  currentQuota: number | null
  /** 两个来源都齐备才为 true */
  ready: boolean
  year: number
}

/** 权威状态：已审核通过 / 已上链存证（与后端权威口径一致） */
const AUTHORITATIVE_STATUSES = new Set<number>([
  ReportStatusEnum.APPROVED,
  ReportStatusEnum.ON_CHAIN,
])

function toNonNegativeNumber(value: unknown): number | null {
  if (value === null || value === undefined) return null
  if (typeof value === 'string' && value.trim() === '') return null
  const n = Number(value)
  return Number.isFinite(n) && n >= 0 ? n : null
}

/**
 * 派生采购建议输入。
 *
 * @param reports         `getMyReports` 返回的报告列表（可空）
 * @param year            当前年份（只聚合该年度的报告，不跨年累加）
 * @param carbonTradable  `getEnterpriseInfo().carbonTradable`（number | string | null）
 */
export function deriveProcurementInput(
  reports: CarbonReportResponse[] | null | undefined,
  year: number,
  carbonTradable: unknown,
): ProcurementInput {
  let emissionSum: number | null = null

  if (Array.isArray(reports)) {
    const yearPrefix = String(year)
    for (const report of reports) {
      if (!report) continue
      if (!AUTHORITATIVE_STATUSES.has(Number(report.status))) continue

      // accountingPeriod 形如 `2026-Q1`；只认前 4 位，不做任意位置猜测
      const period = typeof report.accountingPeriod === 'string' ? report.accountingPeriod : ''
      if (period.length < 4 || period.slice(0, 4) !== yearPrefix) continue

      const emission = toNonNegativeNumber(report.totalEmission)
      if (emission === null) continue
      emissionSum = (emissionSum ?? 0) + emission
    }
  }

  const currentEmission = emissionSum === null ? null : Number(emissionSum.toFixed(2))
  const quota = toNonNegativeNumber(carbonTradable)
  const currentQuota = quota === null ? null : Number(quota.toFixed(2))

  return {
    currentEmission,
    currentQuota,
    ready: currentEmission !== null && currentQuota !== null,
    year,
  }
}
