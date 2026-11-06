/**
 * AI 风险命中判定（前端镜像）。
 *
 * 存在理由：`isRiskHit` 决定「生成监管线索」入口是否出现。判据必须与后端
 * `RegulatoryFindingService#recordFromInference` 逐条一致，否则会出现
 * 「前端有按钮、点了后端说未命中」或更糟的「前端漏掉真实风险」。
 *
 * **降级排除（T-12-10 / RESEARCH Pitfall 6）**：ML 服务熔断时返回
 * `modelVersion=fallback` 且 `complianceStatus=unknown`。若写成
 * 「status !== 'compliant' 即风险」，熔断会瞬间对所有企业弹按钮。
 * 降级既不是风险、也不是合规——唯一正确的处理是「不命中」。
 */
import type { EnterpriseInferenceResponse } from '../types/ai'

/**
 * 降级模型版本（小写比较）。
 *
 * 导出以便测试断言与后续计划复用；与服务端
 * `RegulatoryFindingService.DEGRADED_MODEL_VERSIONS` 保持同集合。
 *
 * 注意：`utils/aiSource.ts` 也声明了同名集合，**两处刻意保持独立**——
 * 本文件判「风险命中」（决定写操作入口），aiSource 判「来源标注」（展示层），
 * 反向 import 会把业务语义耦合进展示层。修改任一侧时必须同步另一侧。
 */
export const DEGRADED_MODEL_VERSIONS: ReadonlySet<string> = new Set([
  'fallback',
  'unknown',
  'n/a',
  '',
])

/**
 * 推断结果是否命中风险。
 *
 * @param inference 服务端推断结果；null / undefined 视为「无结论」
 */
export function isRiskHit(
  inference: EnterpriseInferenceResponse | null | undefined,
): boolean {
  if (!inference) return false

  const version = (inference.modelVersion ?? '').trim().toLowerCase()
  if (DEGRADED_MODEL_VERSIONS.has(version)) return false

  const status = (inference.complianceStatus ?? '').trim().toLowerCase()
  return inference.isAnomaly === true || status === 'at_risk' || status === 'non_compliant'
}