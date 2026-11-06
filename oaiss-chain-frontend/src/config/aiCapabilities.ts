import { ROLE, type RoleType } from './menu'

/**
 * AI 能力矩阵（前端镜像）—— 「角色 → 能力」的单一真相源之前端一侧（D-02）。
 *
 * 后端对应声明：`oaiss-chain-backend/.../constant/AiCapabilityMatrix.java`。
 * 两处独立声明无法共享代码，由 `scripts/gates/ai-capability-verify.mjs`
 * 在 CI 中逐项比对强制相等；只改一侧必然让门禁变红。
 *
 * 注意：本矩阵只决定「页面显示哪些能力」，**不是授权边界**。
 * 真正的越权判定由后端方法级 `@PreAuthorize` 完成。
 */

/** AI 能力枚举。键名与 Java 内嵌枚举 `AiCapabilityMatrix.Capability` 逐字相同。 */
export const AI_CAPABILITY = {
  POLICY_QA: 'POLICY_QA',
  REPORT_ANALYSIS: 'REPORT_ANALYSIS',
  PROCUREMENT_ADVICE: 'PROCUREMENT_ADVICE',
  MARKET_FORECAST: 'MARKET_FORECAST',
  ENTERPRISE_INFERENCE: 'ENTERPRISE_INFERENCE',
} as const

export type AiCapability = (typeof AI_CAPABILITY)[keyof typeof AI_CAPABILITY]

/**
 * 能力 → 可使用角色。
 *
 * 角色集合必须与后端 `AiCapabilityMatrix.ROLES` 逐项一致：
 *   - POLICY_QA            四角色全开放（只读知识）
 *   - REPORT_ANALYSIS      企业自查 + 审核辅助
 *   - PROCUREMENT_ADVICE   企业
 *   - MARKET_FORECAST      企业
 *   - ENTERPRISE_INFERENCE 仅监管侧 THIRD_PARTY / ADMIN（REQ-R3-08）
 * ADMIN 出现在全部五项上，是超管全矩阵（D-05）。
 */
export const AI_CAPABILITY_ROLES: Record<AiCapability, RoleType[]> = {
  [AI_CAPABILITY.POLICY_QA]: [ROLE.ENTERPRISE, ROLE.REVIEWER, ROLE.THIRD_PARTY, ROLE.ADMIN],
  [AI_CAPABILITY.REPORT_ANALYSIS]: [ROLE.ENTERPRISE, ROLE.REVIEWER, ROLE.ADMIN],
  [AI_CAPABILITY.PROCUREMENT_ADVICE]: [ROLE.ENTERPRISE, ROLE.ADMIN],
  [AI_CAPABILITY.MARKET_FORECAST]: [ROLE.ENTERPRISE, ROLE.ADMIN],
  [AI_CAPABILITY.ENTERPRISE_INFERENCE]: [ROLE.THIRD_PARTY, ROLE.ADMIN],
}

/**
 * 按角色派生可用能力列表。
 *
 * 返回顺序恒为 `AI_CAPABILITY` 的键声明顺序（与 Java 枚举声明顺序一致），
 * 因此页面渲染顺序稳定。未知角色返回空数组，页面据此渲染空态而不白屏。
 */
export function capabilitiesFor(role: RoleType): AiCapability[] {
  return (Object.keys(AI_CAPABILITY) as AiCapability[]).filter((capability) =>
    AI_CAPABILITY_ROLES[capability].includes(role),
  )
}
