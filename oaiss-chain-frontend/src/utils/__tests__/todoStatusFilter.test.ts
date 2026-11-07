import { describe, it, expect } from 'vitest'
import {
  TODO_STATUS_CODES,
  filterByTodoStatus,
  parseStatusQuery,
  toBackendStatus,
} from '../todoStatusFilter'
import { ReportStatusEnum } from '../../types'

describe('todoStatusFilter', () => {
  describe('TODO_STATUS_CODES', () => {
    it('is draft + rejected, taken from ReportStatusEnum (no bare literals)', () => {
      expect(TODO_STATUS_CODES).toEqual([ReportStatusEnum.DRAFT, ReportStatusEnum.REJECTED])
      expect(TODO_STATUS_CODES).toEqual([0, 4])
    })
  })

  describe('parseStatusQuery', () => {
    it('returns empty mode for absent / empty input', () => {
      expect(parseStatusQuery(undefined)).toBe('')
      expect(parseStatusQuery(null)).toBe('')
      expect(parseStatusQuery('')).toBe('')
      expect(parseStatusQuery('   ')).toBe('')
      expect(parseStatusQuery([])).toBe('')
    })

    it('recognises single states', () => {
      expect(parseStatusQuery('draft')).toBe('draft')
      expect(parseStatusQuery('rejected')).toBe('rejected')
    })

    it('recognises the combined mode regardless of order', () => {
      expect(parseStatusQuery('draft,rejected')).toBe('draft,rejected')
      expect(parseStatusQuery('rejected,draft')).toBe('draft,rejected')
    })

    it('is case-insensitive and tolerates surrounding / inner whitespace', () => {
      expect(parseStatusQuery('  DRAFT  ')).toBe('draft')
      expect(parseStatusQuery(' Rejected , Draft ')).toBe('draft,rejected')
    })

    it('takes the first element when the query is repeated (array form)', () => {
      expect(parseStatusQuery(['draft', 'rejected'])).toBe('draft')
      expect(parseStatusQuery(['draft,rejected'])).toBe('draft,rejected')
    })

    it('collapses duplicates of the same state to that single state', () => {
      expect(parseStatusQuery('draft,draft')).toBe('draft')
      expect(parseStatusQuery('rejected,rejected')).toBe('rejected')
    })

    it('falls back to no filter for unknown or partial combinations', () => {
      expect(parseStatusQuery('unknown')).toBe('')
      expect(parseStatusQuery('draft,approved')).toBe('')
      expect(parseStatusQuery('draft,rejected,submitted')).toBe('')
      expect(parseStatusQuery('0')).toBe('')
    })
  })

  describe('toBackendStatus', () => {
    it('maps single states to their enum codes', () => {
      expect(toBackendStatus('draft')).toBe(ReportStatusEnum.DRAFT)
      expect(toBackendStatus('rejected')).toBe(ReportStatusEnum.REJECTED)
    })

    it('never narrows the combined mode to one state', () => {
      expect(toBackendStatus('draft,rejected')).toBeUndefined()
      expect(toBackendStatus('')).toBeUndefined()
    })
  })

  describe('filterByTodoStatus', () => {
    const rows = [
      { id: 1, status: ReportStatusEnum.DRAFT },
      { id: 2, status: ReportStatusEnum.SUBMITTED },
      { id: 3, status: ReportStatusEnum.REJECTED },
      { id: 4, status: ReportStatusEnum.APPROVED },
      { id: 5, status: ReportStatusEnum.ON_CHAIN },
    ]

    it('keeps only draft + rejected in the combined mode', () => {
      expect(filterByTodoStatus(rows, 'draft,rejected').map((r) => r.id)).toEqual([1, 3])
    })

    it('returns the same reference for single-state modes (server already filtered)', () => {
      expect(filterByTodoStatus(rows, 'draft')).toBe(rows)
      expect(filterByTodoStatus(rows, 'rejected')).toBe(rows)
      expect(filterByTodoStatus(rows, '')).toBe(rows)
    })

    it('drops rows without a numeric status instead of treating them as todo', () => {
      const withMissing = [{ id: 1, status: ReportStatusEnum.DRAFT }, { id: 2 }, { id: 3, status: null }]
      expect(filterByTodoStatus(withMissing, 'draft,rejected').map((r) => r.id)).toEqual([1])
    })

    it('returns an empty array when nothing is pending', () => {
      expect(filterByTodoStatus([{ id: 9, status: ReportStatusEnum.APPROVED }], 'draft,rejected')).toEqual([])
    })
  })
})
