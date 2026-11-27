import type { PagedItems, PageRequest } from './api'

/** Request payload for auction buy/sell orders. */
export interface AuctionOrderRequest {
  direction: number
  quantity: number
  price: number
}

/** Auction order returned by backend auction endpoints. */
export interface AuctionOrderResponse {
  id: number
  orderNo: string
  userId: number
  direction: number
  directionText: string
  quantity: number
  price: number
  matchedQuantity: number
  remainingQuantity: number
  /**
   * 建单时写入的锁定额（`quantity × price`，HALF_UP 2 位）。
   *
   * <p>后端 DTO 早已返回该字段（AuctionOrderResponse.java:27），前端此前只是类型漏了。
   * 注意它是「建单那一刻锁了多少」，不是「现在还锁着多少」——全仓无 setFrozenAmount
   * 递减调用，所以前端做剩余冻结时必须减去已结算额（见 utils/freezeReconcile.ts）。
   */
  frozenAmount: number
  status: number
  statusText: string
  settlementPrice: number
  matchedAt: string
  createdAt: string
}

/** Matching result returned by the auction matching endpoints. */
export interface MatchingResultResponse {
  id: number
  matchNo: string
  buyOrderId: number
  sellOrderId: number
  buyerId: number
  sellerId: number
  buyerName: string
  sellerName: string
  matchedQuantity: number
  settlementPrice: number
  totalAmount: number
  status: number
  statusText: string
  transactionId: number
  settledAt: string
  createdAt: string
}

export type AuctionOrderPage = PagedItems<AuctionOrderResponse>
export type MatchingResultPage = PagedItems<MatchingResultResponse>

/**
 * 「我的挂单」查询条件。
 *
 * <p>`direction` / `status` 都是后端早已实现的既有 query 参数
 * （DoubleAuctionController.java:200-205），此前前端类型只声明了分页，等于把能力锁死。
 * 这里只补类型，不新增端点、不改后端。
 */
export interface AuctionOrderQuery extends PageRequest {
  /** 挂单方向：1 买入 / 2 卖出；缺省 = 全部 */
  direction?: number
  /** 挂单状态：0 待撮合 / 1 部分成交 / 2 完全成交 / 3 已取消 */
  status?: number
}
