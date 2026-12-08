import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMock = vi.hoisted(() => ({
  get: vi.fn(),
}))

vi.mock('../request', () => ({
  default: {
    get: requestMock.get,
  },
}))

import * as blockchainApi from '../blockchain'
import {
  getLatestBlocks,
  getLedgerSummary,
  getStatus,
  getTransactionByHash,
  getTransactions,
  queryBlock,
} from '../blockchain'

describe('blockchain api client', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    requestMock.get.mockResolvedValue({})
  })

  it('forwards typed blockchain queries to the backend endpoints', async () => {
    await getStatus()
    await getTransactions({
      pageNum: 2,
      pageSize: 20,
      txHash: 'abc',
      blockNumber: 5,
      function: 'CreateTradeRecord',
      status: 'VALID',
      keyword: 'TR-1',
    })
    await getLatestBlocks({ pageNum: 1, pageSize: 5 })
    await queryBlock(10)
    await getLedgerSummary()

    expect(requestMock.get).toHaveBeenNthCalledWith(1, '/blockchain/status')
    expect(requestMock.get).toHaveBeenNthCalledWith(2, '/blockchain/transactions', {
      params: {
        pageNum: 2,
        pageSize: 20,
        txHash: 'abc',
        blockNumber: 5,
        function: 'CreateTradeRecord',
        status: 'VALID',
        keyword: 'TR-1',
      },
    })
    expect(requestMock.get).toHaveBeenNthCalledWith(3, '/blockchain/blocks/latest', {
      params: { pageNum: 1, pageSize: 5 },
    })
    expect(requestMock.get).toHaveBeenNthCalledWith(4, '/blockchain/block/10')
    expect(requestMock.get).toHaveBeenNthCalledWith(5, '/blockchain/ledger-summary')
  })

  it('defaults suppressErrorMessage to true in getTransactionByHash and allows override', async () => {
    await getTransactionByHash('  tx_hash_001  ')
    await getTransactionByHash('tx/special', { suppressErrorMessage: false })

    expect(requestMock.get).toHaveBeenNthCalledWith(1, '/blockchain/transactions/tx_hash_001', {
      suppressErrorMessage: true,
    })
    expect(requestMock.get).toHaveBeenNthCalledWith(2, '/blockchain/transactions/tx%2Fspecial', {
      suppressErrorMessage: false,
    })
  })

  // 交易哈希面板已移除（2026-10-31）：链上交易一律从交易列表下钻查看，
  // 不再保留「输入哈希直接查询」这条独立入口，避免出现第二条查询口径。
  it('no longer exposes the removed transaction-hash lookup', () => {
    expect('queryTransaction' in blockchainApi).toBe(false)
  })
})
