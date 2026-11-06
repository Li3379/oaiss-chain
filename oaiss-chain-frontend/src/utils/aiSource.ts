/**
 * AI 结论来源三态判定（纯函数，无 Vue / axios / store 依赖）。
 *
 * 四个判定源（市场 / 排放 / 推断 / 采购）返回的原始字段各不相同，
 * 但语义只有三态：`model`（真模型产出）/ `rule`（规则引擎产出）/ `insufficient_data`（算不出）。
 * 判定顺序写死在本文件，页面不得自行复制一份——否则同一份 fallback 响应会在
 * A 页标 model、在 B 页标 insufficient_data，审计口径随之漂移（T-12-12）。
 *
 * 三态是**展示层叠加信息**，不替换原始 `modelVersion` / `model_used`：
 * 原始字段继续展示，否则审计会丢失「具体哪个模型」。
 */
export type AiSource = 'model' | 'rule' | 'insufficient_data'

export interface AiSourceInput {
  /** 市场 / 排放 / 推断端点给出的模型版本 */
  modelVersion?: string | null
  /** 政策问答 / 报告诊断 / 采购建议端点给出的模型标识 */
  modelUsed?: string | null
  /** 数组非空 / 有结论；false 直接判不足，优先于一切 */
  hasData: boolean
  /** 市场端点空结果的信号：'insufficient-data' */
  trend?: string | null
}

/**
 * 规则引擎标识（小写比较）。
 * 采购建议的 `DualCarbon-Optimizer-v1.0` 名字像模型，实际是规则引擎。
 */
export const RULE_MODEL_LABELS = ['builtin-rule-engine', 'DualCarbon-Optimizer-v1.0'] as const

/**
 * 降级模型版本（小写比较）。
 *
 * 注意：`utils/aiRisk.ts` 也声明了同名集合。**两处刻意保持独立**——
 * aiRisk 的判据是「风险命中」（决定写操作入口是否出现），本文件的判据是
 * 「来源标注」（展示层）。二者服务端契约不同（前者对齐
 * `RegulatoryFindingService.DEGRADED_MODEL_VERSIONS`），反向 import 会把
 * 业务语义耦合进展示层。修改任一侧时必须同步另一侧。
 */
export const DEGRADED_MODEL_VERSIONS: ReadonlySet<string> = new Set([
  'fallback',
  'unknown',
  'n/a',
  '',
])

/** 判定顺序写死：命中即返回，后面的步骤不再执行 */
export function deriveAiSource(input: AiSourceInput): AiSource {
  // 1. 没有数据：无论版本多正常，结论都不成立
  if (input.hasData === false) return 'insufficient_data'

  // 2. 市场端点用 trend 表示空结果（HTTP 200 的空壳，RESEARCH Pitfall 5）
  if ((input.trend ?? '').trim().toLowerCase() === 'insufficient-data') {
    return 'insufficient_data'
  }

  // 3. 降级版本：熔断兜底不是预测，绝不能标成 model（Pitfall 6）
  if (input.modelVersion !== undefined && input.modelVersion !== null) {
    const version = String(input.modelVersion).trim().toLowerCase()
    if (DEGRADED_MODEL_VERSIONS.has(version)) return 'insufficient_data'
  }

  // 4. 规则引擎：如实标注，不冒充模型
  const used = String(input.modelUsed ?? '').trim().toLowerCase()
  if (used && RULE_MODEL_LABELS.some((label) => used.includes(label.toLowerCase()))) {
    return 'rule'
  }

  // 5. 其余：无降级证据即视为模型产出，不臆造「不足」
  return 'model'
}

/**
 * 便捷封装：只传版本的三态判定。
 * 市场预测 / 企业推断三处调用点都用它，避免每处构造一遍对象字面量。
 */
export function sourceFromVersion(
  modelVersion: string | null | undefined,
  hasData: boolean,
  trend?: string | null,
): AiSource {
  return deriveAiSource({ modelVersion, hasData, trend })
}