import { describe, expect, it } from 'vitest'
import { deriveProcurementInput } from '../procurementInput'
import { ReportStatusEnum } from '../../types/enums'
import type { CarbonReportResponse } from '../../types/carbon'

const YEAR = 2026

function report(overrides: Partial<CarbonReportResponse>): CarbonReportResponse {
  return {
    id: 1,
    accountingPeriod: '2026-Q1',
    status: ReportStatusEnum.APPROVED,
    totalEmission: 0,
    ...overrides,
  } as CarbonReportResponse
}

describe('deriveProcurementInput', () => {
  it('sums authoritative reports (status 3 and 5) for the current year', () => {
    const result = deriveProcurementInput(
      [
        report({ id: 1, status: ReportStatusEnum.APPROVED, totalEmission: 1200 }),
        report({ id: 2, status: ReportStatusEnum.ON_CHAIN, totalEmission: 800 }),
      ],
      YEAR,
      38000,
    )
    expect(result.currentEmission).toBe(2000)
    expect(result.currentQuota).toBe(38000)
    expect(result.ready).toBe(true)
    expect(result.year).toBe(YEAR)
  })

  it('ignores draft and rejected reports (status 0 / 4)', () => {
    const result = deriveProcurementInput(
      [
        report({ id: 1, status: ReportStatusEnum.DRAFT, totalEmission: 500 }),
        report({ id: 2, status: ReportStatusEnum.REJECTED, totalEmission: 700 }),
        report({ id: 3, status: ReportStatusEnum.APPROVED, totalEmission: 1200 }),
      ],
      YEAR,
      38000,
    )
    expect(result.currentEmission).toBe(1200)
  })

  it('ignores authoritative reports from other years', () => {
    const result = deriveProcurementInput(
      [
        report({ id: 1, accountingPeriod: '2025-Q4', totalEmission: 999 }),
        report({ id: 2, accountingPeriod: '2026-Q1', totalEmission: 1200 }),
      ],
      YEAR,
      38000,
    )
    expect(result.currentEmission).toBe(1200)
  })

  it('returns null emission (not 0) when only cross-year reports exist', () => {
    const result = deriveProcurementInput(
      [report({ id: 1, accountingPeriod: '2025-Q4', totalEmission: 999 })],
      YEAR,
      38000,
    )
    expect(result.currentEmission).toBeNull()
    expect(result.ready).toBe(false)
  })

  it('treats carbonTradable 0 as a legitimate quota', () => {
    const result = deriveProcurementInput(
      [report({ id: 1, totalEmission: 1200 })],
      YEAR,
      0,
    )
    expect(result.currentQuota).toBe(0)
    expect(result.ready).toBe(true)
  })

  it('accepts a numeric string for carbonTradable', () => {
    const result = deriveProcurementInput(
      [report({ id: 1, totalEmission: 1200 })],
      YEAR,
      '38000',
    )
    expect(result.currentQuota).toBe(38000)
  })

  it.each([undefined, null, Number.NaN, -1, 'abc'])(
    'returns null quota for unusable carbonTradable %j',
    (value) => {
      const result = deriveProcurementInput(
        [report({ id: 1, totalEmission: 1200 })],
        YEAR,
        value,
      )
      expect(result.currentQuota).toBeNull()
      expect(result.ready).toBe(false)
    },
  )

  it('marks ready false when either source is missing', () => {
    expect(deriveProcurementInput([], YEAR, 38000).ready).toBe(false)
    expect(deriveProcurementInput([report({ totalEmission: 1200 })], YEAR, null).ready).toBe(false)
    expect(deriveProcurementInput([], YEAR, null).ready).toBe(false)
  })

  it('skips reports whose totalEmission is null or non-finite', () => {
    const result = deriveProcurementInput(
      [
        report({ id: 1, totalEmission: null as never }),
        report({ id: 2, totalEmission: Number.NaN }),
        report({ id: 3, totalEmission: -5 }),
        report({ id: 4, totalEmission: 1200 }),
      ],
      YEAR,
      38000,
    )
    expect(result.currentEmission).toBe(1200)
  })

  it('returns null emission when every report is skipped', () => {
    const result = deriveProcurementInput(
      [report({ id: 1, totalEmission: null as never })],
      YEAR,
      38000,
    )
    expect(result.currentEmission).toBeNull()
  })

  it.each([null, '', 'Q1-2026', '26-Q1', '202'])(
    'skips reports whose accountingPeriod cannot supply a four-digit year prefix (%j)',
    (accountingPeriod) => {
      const result = deriveProcurementInput(
        [report({ accountingPeriod: accountingPeriod as never, totalEmission: 1200 })],
        YEAR,
        38000,
      )
      expect(result.currentEmission).toBeNull()
    },
  )

  it('handles null/undefined report lists', () => {
    expect(deriveProcurementInput(null, YEAR, 38000).currentEmission).toBeNull()
    expect(deriveProcurementInput(undefined, YEAR, 38000).currentEmission).toBeNull()
  })
})
