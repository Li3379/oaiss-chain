import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMock = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
}))

vi.mock('../request', () => ({
  default: {
    get: requestMock.get,
    post: requestMock.post,
  },
}))

import {
  getChainReconciliation,
  getDeadLetters,
  markHistoricalMockData,
  replayDeadLetter,
} from '../admin'

describe('admin chain ops api client', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    requestMock.get.mockResolvedValue({})
    requestMock.post.mockResolvedValue({})
  })

  it('forwards entityType, status, keyword and paging params in getChainReconciliation', async () => {
    await getChainReconciliation({
      pageNum: 1,
      pageSize: 20,
      entityType: 'TRADE',
      status: 'CONTENT_MISMATCH',
      keyword: 'TR-2026',
    })

    expect(requestMock.get).toHaveBeenCalledWith('/admin/blockchain/reconciliation', {
      params: {
        pageNum: 1,
        pageSize: 20,
        entityType: 'TRADE',
        status: 'CONTENT_MISMATCH',
        keyword: 'TR-2026',
      },
    })
  })

  it('forwards aggregateType, status and paging params in getDeadLetters', async () => {
    await getDeadLetters({
      pageNum: 2,
      pageSize: 10,
      aggregateType: 'TRADE',
      status: 'ALL',
    })

    expect(requestMock.get).toHaveBeenCalledWith('/admin/outbox/dead-letters', {
      params: {
        pageNum: 2,
        pageSize: 10,
        aggregateType: 'TRADE',
        status: 'ALL',
      },
    })
  })

  it('posts markHistoricalMockData and replayDeadLetter to expected endpoints', async () => {
    await markHistoricalMockData()
    await replayDeadLetter(17)

    expect(requestMock.post).toHaveBeenNthCalledWith(1, '/admin/blockchain/mark-historical-mock')
    expect(requestMock.post).toHaveBeenNthCalledWith(2, '/admin/outbox/17/replay')
  })
})
