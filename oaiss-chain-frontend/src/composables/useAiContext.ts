/**
 * AI 智囊上下文（模块级单例）。
 *
 * 宿主页（碳报告详情 / 交易详情 / 拍卖挂单 / 碳中和项目 / 成交审核 / 企业档案）
 * 只需 `setAiContext({ page, entityType, entityId })`，页面与浮层即共享同一份上下文；
 * 真正的归属校验发生在 `GET /copilot/context`，这里只负责传递。
 *
 * 六种实体类型与后端 `CopilotContextService` 的 `entityType` 分支逐字一致，
 * 拼错会被后端以「不支持的实体类型」拒绝，因此用字面量联合类型锁死。
 */
import { ref } from 'vue'

export type AiContextEntityType =
  | 'REPORT'
  | 'TRADE'
  | 'AUCTION_ORDER'
  | 'CARBON_NEUTRAL_PROJECT'
  | 'TRADE_AUDIT'
  | 'ENTERPRISE'

export interface AiContext {
  /** 唤起页面标识，仅回填，不参与授权判定（D-04） */
  page: string
  entityType: AiContextEntityType
  entityId: number
}

const context = ref<AiContext | null>(null)

export function useAiContext() {
  /**
   * 写入上下文。
   *
   * 非法主键（<= 0 / NaN / Infinity）直接拒绝并保留原值——
   * 把 `undefined` 或 `0` 写进去会让后续请求打到一个不存在的实体上，
   * 用户看到的是「实体不存在」而不是「尚未选择」，误导排查方向。
   */
  function setAiContext(next: AiContext): boolean {
    if (!next) return false
    if (!Number.isFinite(next.entityId) || next.entityId <= 0) return false
    if (!next.entityType || !next.page) return false
    context.value = { page: next.page, entityType: next.entityType, entityId: next.entityId }
    return true
  }

  function clearAiContext(): void {
    context.value = null
  }

  return { context, setAiContext, clearAiContext }
}
