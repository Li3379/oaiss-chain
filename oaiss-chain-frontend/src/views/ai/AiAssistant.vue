<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：四角色共享 - AI 双碳智囊 (AI Assistant)
 * 【路由地址】：/enterprise/ai-assistant · /auditor/ai-assistant
 *                /third-party/ai-assistant · /admin/ai-assistant
 * 【访问权限】：ENTERPRISE / REVIEWER / THIRD_PARTY / ADMIN 各一条路由，meta.roles 只含本角色
 * 【界面可见功能】：
 *   1. 能力概览条：按 capabilitiesFor(role) 列出的能力标签（矩阵唯一来源，D-02/D-05）
 *   2. 能力面板：政策问答 / 报告诊断 / 采购建议 / 市场预测 / 企业推断
 *   3. 上下文卡片：从 URL query 恢复上下文并做服务端归属校验
 * 【对应后端 Controller & API】：
 *   - CopilotController: GET /copilot/context、POST /copilot/policy-qa、
 *     POST /copilot/report-analysis、POST /copilot/procurement-advice
 *   - EnterpriseInferenceController: GET /predict/enterprise/{id}/inference
 *   - MarketPredictionController: POST /ai/market/trend
 * ==============================================================================
 *
 * 四个角色共用本组件而不是各复制一份：能力差异完全由矩阵表达，
 * 复制四份页面必然出现「某个角色的卡片忘了同步」的漂移（D-02）。
 */
import { computed, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { useAppStore } from '../../store'
import { capabilitiesFor, AI_CAPABILITY, type AiCapability } from '../../config/aiCapabilities'
import type { RoleType } from '../../config/menu'
import { useAiContext, type AiContext, type AiContextEntityType } from '../../composables/useAiContext'
import PageHeader from '../../components/pen/PageHeader.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import AiAssistantPanel from '../../components/AiAssistantPanel.vue'

const { t } = useI18n()
const route = useRoute()
const appStore = useAppStore()
const { context, setAiContext } = useAiContext()

const role = computed<RoleType | null>(() => (appStore.role as RoleType | null) ?? null)

const capabilities = computed<AiCapability[]>(() => (role.value ? capabilitiesFor(role.value) : []))

const overviewLabels = computed(() =>
  capabilities.value.map((cap) => t(capabilityLabelKey(cap))),
)

function capabilityLabelKey(cap: AiCapability): string {
  switch (cap) {
    case AI_CAPABILITY.POLICY_QA:
      return 'aiAssistant.capabilityPolicyQa'
    case AI_CAPABILITY.REPORT_ANALYSIS:
      return 'aiAssistant.capabilityReportAnalysis'
    case AI_CAPABILITY.PROCUREMENT_ADVICE:
      return 'aiAssistant.capabilityProcurement'
    case AI_CAPABILITY.MARKET_FORECAST:
      return 'aiAssistant.capabilityMarketForecast'
    case AI_CAPABILITY.ENTERPRISE_INFERENCE:
      return 'aiAssistant.capabilityEnterpriseInference'
    default:
      return 'aiAssistant.title'
  }
}

/**
 * 深链：?page=...&entityType=...&entityId=...
 *
 * 三件缺一就不写上下文——半截上下文比没有更糟：面板会请求一个
 * 拼不出主键的实体，用户看到的是「实体不存在」而不是「参数不全」。
 */
function readContextFromQuery(): AiContext | null {
  const page = typeof route.query.page === 'string' ? route.query.page : ''
  const entityType = typeof route.query.entityType === 'string' ? route.query.entityType : ''
  const rawId = typeof route.query.entityId === 'string' ? route.query.entityId : ''
  if (!page || !entityType || !rawId) return null
  const entityId = Number(rawId)
  return { page, entityType: entityType as AiContextEntityType, entityId }
}

onMounted(() => {
  const fromQuery = readContextFromQuery()
  if (fromQuery) setAiContext(fromQuery)
})
</script>

<template>
  <div class="ai-page">
    <PageHeader
      :title="t('aiAssistant.title')"
      :description="t('aiAssistant.description')"
      :crumbs="[t('aiAssistant.breadcrumb')]"
    />

    <!-- role 为空时（未登录残留/异常态）渲染空态而不是把 undefined 传进矩阵 -->
    <p v-if="!role" class="ai-page__empty">{{ t('aiAssistant.emptyState') }}</p>

    <template v-else>
      <div class="ai-page__overview" data-testid="capability-overview">
        <span v-for="label in overviewLabels" :key="label" class="ai-page__pill">{{ label }}</span>
      </div>

      <DataPanel :title="t('aiAssistant.title')" :meta="t('aiAssistant.description')">
        <AiAssistantPanel :role="role" :context="context" />
      </DataPanel>
    </template>
  </div>
</template>

<style scoped>
.ai-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  padding: var(--space-4);
}

.ai-page__empty {
  margin: 0;
  padding: var(--space-6) 0;
  text-align: center;
  font-size: var(--fs-sub);
  color: var(--pen-faint);
}

.ai-page__overview {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}

.ai-page__pill {
  padding: 2px var(--space-2);
  font-size: var(--fs-caption);
  color: var(--pen-muted);
  background: var(--pen-pill-info-bg);
  border: 1px solid var(--pen-pill-info-bd);
  border-radius: var(--radius-pill);
  white-space: nowrap;
}
</style>
