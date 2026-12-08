/**
 * ==============================================================================
 * 【API 模块】：超级账本（Hyperledger Fabric）区块链浏览器与存证溯源 (Blockchain API)
 * 【对应后端】：com.oaiss.chain.controller.BlockchainController (/blockchain)
 * 【主要服务页面】：
 *   - 区块链浏览器: views/admin/ChainData.vue (/enterprise/blockchain/browser，路径前缀为历史包袱，Phase 16 / D-16-06)
 *   - 官网首页链状态: views/OfficialHome.vue (/official-home)
 *   - 审核员上链补救: views/admin/VerifyList.vue (/auditor/verify/list)
 * ==============================================================================
 */
import request from './request'
import type {
  BlockchainBlockDetailResponse,
  BlockchainBlockResponse,
  BlockchainLedgerSummaryResponse,
  BlockchainStatusResponse,
  BlockchainTransactionResponse,
  BlockchainTransactionsQuery,
  BlockchainTxDetailResponse,
  PageRequest,
  PageResponse,
} from '../types'

/**
 * 【业务功能】：探活底层 Hyperledger Fabric 网络健康度（通道、节点状态、最新区块高度与智能合约版本）
 * 【对应前端页面】：views/admin/ChainData.vue (/enterprise/blockchain/browser), OfficialHome.vue
 * 【界面触发操作】：区块链浏览器顶部“网络状态监控卡片”及官网首页底层节点运行指示灯
 * 【后端对应端点】：BlockchainController -> GET /blockchain/status
 */
export function getStatus(): Promise<BlockchainStatusResponse> {
  return request.get('/blockchain/status')
}

/**
 * 【业务功能】：分页查询链上所有碳报告存证与交易结算事务流水列表（支持多维可选过滤）
 * 【对应前端页面】：views/admin/ChainData.vue (/enterprise/blockchain/browser), ChainData.vue
 * 【界面触发操作】：切换至“交易存证流”Tab查看并按函数/状态/区块号/关键词筛选链上交易记录
 * 【后端对应端点】：BlockchainController -> GET /blockchain/transactions
 */
export function getTransactions(
  params?: BlockchainTransactionsQuery,
): Promise<PageResponse<BlockchainTransactionResponse>> {
  return request.get('/blockchain/transactions', { params })
}

/**
 * 【业务功能】：按交易哈希查询单笔链上交易完整解码详情与数据库业务关联
 * 【对应前端页面】：components/ChainTxDetailDrawer.vue
 * 【界面触发操作】：从交易列表、区块下钻或搜索中心点击查看链上交易详情抽屉
 * 【后端对应端点】：BlockchainController -> GET /blockchain/transactions/{txHash}
 *
 * 默认 `suppressErrorMessage: true`，避免抽屉内部渲染错误占位时与全局拦截器重复弹 Toast；
 * Mock 模式下服务端返回 `null`。
 */
export function getTransactionByHash(
  txHash: string,
  config?: { suppressErrorMessage?: boolean },
): Promise<BlockchainTxDetailResponse | null> {
  const suppressErrorMessage = config?.suppressErrorMessage ?? true
  return request.get(`/blockchain/transactions/${encodeURIComponent(txHash.trim())}`, {
    suppressErrorMessage,
  })
}

/**
 * 【业务功能】：获取链上账本口径汇总（物理区块数、链上交易数与数据库报告/交易对照口径）
 * 【对应前端页面】：views/admin/ChainData.vue (/enterprise/blockchain/browser)
 * 【界面触发操作】：顶部 4 张业务统计卡（连接状态 / 碳报告数 / 碳交易数 / 最新区块数）
 * 【后端对应端点】：BlockchainController -> GET /blockchain/ledger-summary
 */
export function getLedgerSummary(): Promise<BlockchainLedgerSummaryResponse> {
  return request.get('/blockchain/ledger-summary')
}

/**
 * 【业务功能】：查询底层区块链最新打包生成的区块列表（出块高度、区块哈希、包含交易数）
 * 【对应前端页面】：views/admin/ChainData.vue (/enterprise/blockchain/browser)
 * 【界面触发操作】：浏览器左侧“最新区块高度瀑布流”实时展示最新出块动态
 * 【后端对应端点】：BlockchainController -> GET /blockchain/blocks/latest
 */
export function getLatestBlocks(params?: PageRequest): Promise<PageResponse<BlockchainBlockResponse>> {
  return request.get('/blockchain/blocks/latest', { params })
}

/**
 * 【业务功能】：根据区块高度（Block Number）查询具体区块的头哈希、前序哈希与完整交易列表
 * 【对应前端页面】：views/admin/ChainData.vue (/enterprise/blockchain/browser)
 * 【界面触发操作】：点击区块列表中的区块高度，下钻查看该区块内的交易明细
 * 【后端对应端点】：BlockchainController -> GET /blockchain/block/{blockNumber}
 *
 * 返回体的 `transactions` 是块内交易数组；`[]` 表示该块确实没有可解析的交易，
 * 字段缺失表示后端未提供（Mock 模式）。两者不可混为一谈。
 */
export function queryBlock(blockNumber: number): Promise<BlockchainBlockDetailResponse> {
  return request.get(`/blockchain/block/${blockNumber}`)
}
