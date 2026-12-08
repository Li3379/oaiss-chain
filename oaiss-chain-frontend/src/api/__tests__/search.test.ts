import { describe, it, expect, vi, beforeEach } from 'vitest'
import request from '../request'
import { getMarketOverview, searchReports, searchTrades } from '../../api/search'

vi.mock('../request', () => ({
  default: {
    get: vi.fn(),
  },
}))

describe('Search API', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('should export functions', async () => {
    const mod = await import('../../api/search')
    expect(Object.keys(mod).length).toBeGreaterThan(0)
  })

  it('getMarketOverview passes suppressErrorMessage: true to request.get', async () => {
    vi.mocked(request.get).mockResolvedValue({ totalEnterprises: 100 })
    await getMarketOverview()
    expect(request.get).toHaveBeenCalledWith('/search/market-overview', {
      suppressErrorMessage: true,
    })
  })

  it('searchReports forwards keyword, enterpriseId, status and paging params', async () => {
    vi.mocked(request.get).mockResolvedValue({ items: [], total: 0 })
    await searchReports({
      pageNum: 1,
      pageSize: 10,
      keyword: 'CR-2026',
      enterpriseId: 7,
      status: 5,
    })
    expect(request.get).toHaveBeenCalledWith('/search/reports', {
      params: {
        pageNum: 1,
        pageSize: 10,
        keyword: 'CR-2026',
        enterpriseId: 7,
        status: 5,
      },
    })
  })

  it('searchTrades forwards keyword, tradeType, status and paging params', async () => {
    vi.mocked(request.get).mockResolvedValue({ items: [], total: 0 })
    await searchTrades({
      pageNum: 2,
      pageSize: 20,
      keyword: 'TR-001',
      sellerId: 3,
      buyerId: 4,
      tradeType: 1,
      status: 2,
    })
    expect(request.get).toHaveBeenCalledWith('/search/trades', {
      params: {
        pageNum: 2,
        pageSize: 20,
        keyword: 'TR-001',
        sellerId: 3,
        buyerId: 4,
        tradeType: 1,
        status: 2,
      },
    })
  })
})
