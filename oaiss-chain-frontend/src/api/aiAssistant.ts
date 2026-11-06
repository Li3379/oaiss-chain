/**
 * ==============================================================================
 * 【API 模块】：AI 智囊入口与上下文层 (AI Assistant API)
 * 【对应后端】：com.oaiss.chain.controller.CopilotController (/copilot)
 *                com.oaiss.chain.controller.EnterpriseInferenceController (/predict/enterprise)
 * 【主要服务页面】：
 *   - 四角色 AI 助手页: views/ai/AiAssistant.vue
 *   - 三个宿主页的悬浮面板（11-04）
 * ==============================================================================
 *
 * 本模块只做「入口 + 上下文」：政策问答 / 报告诊断 / 采购建议 / 市场预测
 * 全部转调既有函数，不新增任何推理实现或 ML 端点（D-01）。
 */
import request from './request'
import type { EnterpriseInferenceResponse } from '../types/ai'
import { askPolicyQa, type PolicyQaResponse } from './carbonFormula'
import { getAiReportAnalysis, type AiReportAnalysisResponse } from './carbon'

/**
 * 【业务功能】：上下文校验与摘要
 * 【对应后端端点】：GET /copilot/context
 *
 * 字段与后端 `CopilotContextResponse` 一一对应。`capabilities` 由服务端按角色裁剪，
 * 前端只渲染、不据此授权。
 */
export interface AiContextSummary {
  page: string
  entityType: string
  entityId: number
  label: string
  statusCode: number
  statusText: string
  capabilities: string[]
  summary: Record<string, string | number | null>
}

/**
 * 【业务功能】：按页面实体解析服务端摘要并校验归属
 * 【对应后端端点】：GET /copilot/context
 *
 * 必须带 `suppressErrorMessage: true`：`request.ts` 的 403 分支只透传证书门禁码，
 * 其余一律压成通用「无权限」，会把「无权读取其他企业的碳报告」这类关键信息抹掉。
 * 面板需要渲染后端原始 reason，因此这里关闭全局提示，由组件自己展示。
 */
export function getAiContext(params: {
  page: string
  entityType: string
  entityId: number
}): Promise<AiContextSummary> {
  return request.get('/copilot/context', { params, suppressErrorMessage: true })
}

/**
 * 【业务功能】：企业合规风险推断（监管侧）
 * 【对应后端端点】：GET /predict/enterprise/{enterpriseId}/inference
 *
 * 同样关闭全局提示：THIRD_PARTY 选择的企业若不属于可见范围，
 * 面板需要把原因展示在卡片里，而不是弹一个无处追溯的 toast。
 */
export function getEnterpriseInference(enterpriseId: number): Promise<EnterpriseInferenceResponse> {
  return request.get('/predict/enterprise/' + enterpriseId + '/inference', {
    suppressErrorMessage: true,
  })
}

/**
 * 【业务功能】：政策法规问答（薄封装）
 *
 * 不复用旧函数签名做改造：`askPolicyQa` 的入参形状被 CarbonFormulaCalculator
 * 及其测试锁定，改动会连带 11-04 的宿主页回归。这里只转调，不加工返回值。
 */
export function runPolicyQa(question: string, contextTopic?: string): Promise<PolicyQaResponse> {
  return askPolicyQa(question, contextTopic)
}

/** 【业务功能】：碳报告诊断（薄封装，同样只转调） */
export function runReportAnalysis(
  payload: Parameters<typeof getAiReportAnalysis>[0],
): Promise<AiReportAnalysisResponse> {
  return getAiReportAnalysis(payload)
}
