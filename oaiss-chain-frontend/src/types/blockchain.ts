import type { PageRequest } from './api'

export interface BlockchainStatusResponse {
  connected: boolean
  channel?: string
  peers?: number
  orderers?: number
  mode?: string
  mspId?: string
  chaincode?: string
  caEnabled?: boolean
  timestamp?: string
}

export interface BlockchainBlockResponse {
  blockNumber: number
  /** Fabric 区块头 dataHash（命名沿用历史契约，实际为 dataHash 而非整块哈希） */
  blockHash: string
  previousHash?: string
  /**
   * 块内交易数。可选：Mock 模式没有账本，Fabric 列表接口以外也可能缺失。
   * 缺失表示「没给」，**不是 0**——展示层必须区分二者（§6.3）。
   */
  txCount?: number
  timestamp?: string
  blockType?: string
  channel?: string
}

/**
 * 区块详情（`GET /blockchain/block/{n}`）。
 *
 * `transactions` 存在即「已知」：`[]` 表示该块确实没有可解析的交易。
 * 字段缺失（如 Mock 模式）表示「未提供」，调用方不得当作 0 笔。
 */
export interface BlockchainBlockDetailResponse extends BlockchainBlockResponse {
  transactions?: BlockchainTransactionResponse[]
}

/** 背书节点签名明细（来自 Fabric Endorsement 解码） */
export interface BlockchainEndorsementDetail {
  mspId: string
  certSubjectCn?: string
  signatureLength: number
  signatureSha256?: string
}

/** 链码执行响应 */
export interface BlockchainChaincodeResponse {
  status: number
  message?: string
}

/** 账本读写集：读集条目的键值与版本 */
export interface BlockchainRwSetRead {
  namespace: string
  key: string
  blockNum?: number
  txNum?: number
}

/** 账本读写集：写集条目的键值与脱敏预览 */
export interface BlockchainRwSetWrite {
  namespace: string
  key: string
  isDelete: boolean
  valueBytes: number
  valuePreview?: string
}

/** 多动作交易中的单条子动作摘要 */
export interface BlockchainTxActionSummary {
  function?: string
  args?: string[]
  chaincodeName?: string
  chaincodeVersion?: string
  chaincodeResponse?: BlockchainChaincodeResponse
  endorsers?: string[]
  writeKeys?: string[]
}

/** 链上交易对应的本地数据库业务单据关联 */
export interface BlockchainTxBusinessRef {
  entityType?: 'REPORT' | 'TRADE' | null
  entityId?: number | null
  businessNo?: string | null
  dbFound: boolean
  dbStatus?: number | null
  dbCurrentTxHash?: string | null
  dbCurrentTxHashMatches: boolean
  source: 'CHAIN_RECORD' | 'BUSINESS_TABLE' | 'NONE'
}

/**
 * 链上交易记录。字段全部来自 Fabric 区块信封解析，不含数据库推导值。
 *
 * 注意：`status` 取自区块元数据的 TRANSACTIONS_FILTER（交易校验码），
 * 不再是写死的 `VALID`；`senderMsp` / `endorsers` 来自签名头与背书列表。
 */
export interface BlockchainTransactionResponse {
  txHash: string
  txId?: string
  status?: string
  validationCode?: number
  validationCodeName?: string
  blockNumber?: number
  blockHash?: string
  previousHash?: string
  timestamp?: string
  timestampNanos?: number
  channelId?: string
  /** ChannelHeader.type：3 = ENDORSER_TRANSACTION */
  type?: string | number
  typeName?: string
  /** 交易发起者所属组织 MSP */
  senderMsp?: string
  senderCertSubjectCn?: string
  senderCertSha256?: string
  /** 背书节点所属组织 MSP 列表 */
  endorsers?: string[]
  /** 本次调用的链码函数名，如 CreateCarbonReportV2 */
  function?: string
  /** 链码入参（不含签名等敏感字段） */
  args?: string[]
  chaincodeName?: string
  chaincodeVersion?: string
  businessType?: 'REPORT' | 'TRADE' | string
  businessNo?: string
  ledgerKey?: string
  writeKeys?: string[]
  actionCount?: number
  actions?: BlockchainTxActionSummary[]
}

/**
 * 单笔链上交易完整解码详情（`GET /blockchain/transactions/{txHash}`）。
 * 包含背书明细、链码响应、RWSet 读写集与本地数据库关联 `businessRef`。
 */
export interface BlockchainTxDetailResponse extends BlockchainTransactionResponse {
  endorsementDetails?: BlockchainEndorsementDetail[]
  chaincodeResponse?: BlockchainChaincodeResponse
  rwSetReads?: BlockchainRwSetRead[]
  rwSetWrites?: BlockchainRwSetWrite[]
  businessRef?: BlockchainTxBusinessRef | null
}

/** `GET /blockchain/transactions` 分页与过滤参数 */
export interface BlockchainTransactionsQuery extends PageRequest {
  txHash?: string
  blockNumber?: number
  function?: string
  status?: string
  keyword?: string
}

/**
 * 账本口径汇总（`GET /blockchain/ledger-summary`）。
 * Mock 模式下链上计数字段为 `null`，展示层需区分 `null` 与 `0`（§6.3）。
 */
export interface BlockchainLedgerSummaryResponse {
  isMockMode: boolean
  channel: string
  chainBlocksTotal: number | null
  chainTxsTotal: number | null
  chainTxsValid: number | null
  chainTxsInvalid: number | null
  chainFunctionCounts: Record<string, number> | null
  chainReportTxsValid: number | null
  chainTradeTxsValid: number | null
  dbReportsTotal: number
  dbReportsOnChain: number
  dbReportsApprovedPending: number
  dbTradesTotal: number
  dbTradesCompleted: number
  dbTradesOnChain: number
  dbTradesPending: number
  dbTradesCancelled: number
}
