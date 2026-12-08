/**
 * ==============================================================================
 * 【API 模块】：监管线索 (Regulatory Finding API)
 * 【对应后端】：com.oaiss.chain.controller.RegulatoryFindingController (/regulatory)
 * 【主要服务页面】：
 *   - 监管面板线索区: views/third-party/Monitor.vue (/third-party/monitor)
 * ==============================================================================
 */
import request from './request'
import type { PageResponse } from '../types/api'

/** 严重等级（与后端 RegulatoryFinding.SEVERITY_* 一致） */
export const FINDING_SEVERITY = {
  LOW: 'LOW',
  MEDIUM: 'MEDIUM',
  HIGH: 'HIGH',
  CRITICAL: 'CRITICAL',
} as const

/** 规则代码（与后端 RegulatoryFinding.RULE_* 一致） */
export const FINDING_RULES = {
  REPEATED_REJECTION: 'REPEATED_REJECTION',
  QUOTA_OVERDRAFT: 'QUOTA_OVERDRAFT',
  CREDIT_PLUNGE: 'CREDIT_PLUNGE',
  WASH_TRADING_BLOCKED: 'WASH_TRADING_BLOCKED',
  /** 企业境况推断命中风险（REQ-R3-06），由 ADMIN 手动触发 */
  AI_COMPLIANCE_RISK: 'AI_COMPLIANCE_RISK',
} as const

export interface RegulatoryFindingRecord {
  id: number
  enterpriseId: number
  /**
   * 企业名称（后端列表接口批量回填，非持久化字段）。
   *
   * 缺失时（企业已不存在或已逻辑删除）由页面回退显示 `enterpriseId`，
   * 因此保持可选。
   */
  enterpriseName?: string | null
  ruleCode: string
  severity: string
  /** 触发依据（含实际数值，如「近 30 日成交被驳回 5 次」） */
  evidence?: string | null
  resolved: boolean
  resolvedBy?: number | null
  resolvedAt?: string | null
  resolveNote?: string | null
  createdAt?: string
}

export interface FindingQuery {
  pageNum: number
  pageSize: number
  /**
   * 处置状态过滤（T2）。
   *
   * 不传 = 只看待处置（后端默认口径，工作台不被历史淹没）；
   * `true` = 只看已处置（处置台账回看）；`false` = 显式只看待处置。
   */
  resolved?: boolean
}

/**
 * 【业务功能】：分页查询线索
 * 【对应后端端点】：GET /regulatory/findings
 *
 * 默认只返回待处置线索；传 `resolved=true` 可回看已处置记录——
 * 否则监管点下「标记已处置」后那条线索就彻底不可见，处置闭环没有留痕入口。
 */
export function listFindings(query: FindingQuery): Promise<PageResponse<RegulatoryFindingRecord>> {
  return request.get('/regulatory/findings', {
    params: {
      page: query.pageNum,
      size: query.pageSize,
      ...(query.resolved === undefined ? {} : { resolved: query.resolved }),
    },
  })
}

/**
 * 【业务功能】：标记线索已处置。
 *
 * 注意：这不改变任何企业或交易状态（不冻结、不扣分、不下市），
 * 只是给系统产出的一条发现打上「监管已处理」的印记。
 * 【对应后端端点】：PUT /regulatory/findings/{id}/resolve
 */
export function resolveFinding(findingId: number, note?: string): Promise<RegulatoryFindingRecord> {
  if (!findingId) return Promise.reject(new Error('线索ID不能为空'))
  return request.put(`/regulatory/findings/${findingId}/resolve`, { note: note ?? null })
}

/**
 * 【业务功能】：由企业境况推断生成监管线索（REQ-R3-06）。
 *
 * 【对应后端端点】：POST /regulatory/findings/from-inference（仅 ADMIN）
 *
 * **请求体只有 enterpriseId**：风险数值与严重级由服务端重新推断后裁决。
 * 前端传 `isAnomaly` / `severity` 会被忽略——这是刻意的，避免客户端为假数据背书。
 */
export function createFindingFromInference(enterpriseId: number): Promise<RegulatoryFindingRecord> {
  if (!enterpriseId || enterpriseId <= 0) {
    return Promise.reject(new Error('企业ID不能为空'))
  }
  return request.post('/regulatory/findings/from-inference', { enterpriseId })
}
