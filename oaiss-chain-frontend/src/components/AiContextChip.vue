<script setup lang="ts">
/**
 * AI 上下文卡片：把「当前页面上选中的是哪一条业务实体」讲清楚。
 *
 * 四种渲染态（互斥）：
 *   1. 无上下文          → 提示去页面里选一条实体
 *   2. 校验中            → 骨架/文案
 *   3. 403 越权          → 保留上下文原文 + 后端 reason（不静默清空，D-04）
 *   4. 校验成功          → label + statusText + 至多四个标量摘要
 *
 * 第 3 条是有意为之：清空上下文会让用户以为「没选中任何东西」，
 * 而真实情况是他选了一条无权读取的实体——两者的下一步操作完全不同。
 */
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import type { AiContextSummary } from '../api/aiAssistant'
import type { AiContext } from '../composables/useAiContext'

const props = defineProps<{
  context: AiContext | null
  resolved: AiContextSummary | null
  loading: boolean
  /** 403 时后端返回的原始原因；有值即进入 forbidden 态 */
  forbiddenReason: string
}>()

const { t } = useI18n()

const STATE = {
  NONE: 'none',
  LOADING: 'loading',
  FORBIDDEN: 'forbidden',
  RESOLVED: 'resolved',
} as const

type ChipState = (typeof STATE)[keyof typeof STATE]

const state = computed<ChipState>(() => {
  if (!props.context) return STATE.NONE
  if (props.forbiddenReason) return STATE.FORBIDDEN
  if (props.loading) return STATE.LOADING
  if (props.resolved) return STATE.RESOLVED
  return STATE.LOADING
})

/**
 * 摘要只展示标量、至多四条。
 * 后端 summary 里可能有 reportNo / 排放量 / 状态等多个键，全量铺开会把卡片撑成表格，
 * 在浮层里尤其不可用。超出部分刻意丢弃而不是折叠——折叠需要额外交互，收益不值。
 */
/**
 * 摘要字段名 → 词条。
 *
 * <p>{@code summary} 的键是后端驼峰字段名（{@code enterpriseName}、
 * {@code accountingPeriod}…），直接渲染就是英文标识符，用户看不懂。
 * 未收录的键退回原文而不是丢弃——少一行好过藏掉一个事实。</p>
 */
const SUMMARY_KEY_I18N: Readonly<Record<string, string>> = {
  reportNo: 'aiAssistant.ctxReportNo',
  title: 'aiAssistant.ctxTitle',
  accountingPeriod: 'aiAssistant.ctxAccountingPeriod',
  totalEmission: 'aiAssistant.ctxTotalEmission',
  scope1Emission: 'aiAssistant.ctxScope1Emission',
  scope2Emission: 'aiAssistant.ctxScope2Emission',
  desulfEmission: 'aiAssistant.ctxDesulfEmission',
  enterpriseName: 'aiAssistant.ctxEnterpriseName',
  status: 'aiAssistant.ctxStatus',
  tradeNo: 'aiAssistant.ctxTradeNo',
  quantity: 'aiAssistant.ctxQuantity',
  unitPrice: 'aiAssistant.ctxUnitPrice',
  totalAmount: 'aiAssistant.ctxTotalAmount',
  tradeType: 'aiAssistant.ctxTradeType',
  orderNo: 'aiAssistant.ctxOrderNo',
  direction: 'aiAssistant.ctxDirection',
  price: 'aiAssistant.ctxPrice',
  matchedQuantity: 'aiAssistant.ctxMatchedQuantity',
  remainingQuantity: 'aiAssistant.ctxRemainingQuantity',
  projectNo: 'aiAssistant.ctxProjectNo',
  projectName: 'aiAssistant.ctxProjectName',
  expectedReduction: 'aiAssistant.ctxExpectedReduction',
  actualReduction: 'aiAssistant.ctxActualReduction',
  verificationStatus: 'aiAssistant.ctxVerificationStatus',
  tradeId: 'aiAssistant.ctxTradeId',
  auditStatus: 'aiAssistant.ctxAuditStatus',
  riskReasons: 'aiAssistant.ctxRiskReasons',
  industry: 'aiAssistant.ctxIndustry',
  scale: 'aiAssistant.ctxScale',
  certStatus: 'aiAssistant.ctxCertStatus',
}

/** 实体类型标识（后端 entityType）→ 词条 */
const ENTITY_TYPE_I18N: Readonly<Record<string, string>> = {
  REPORT: 'aiAssistant.entityReport',
  TRADE: 'aiAssistant.entityTrade',
  AUCTION_ORDER: 'aiAssistant.entityAuctionOrder',
  CARBON_NEUTRAL_PROJECT: 'aiAssistant.entityCarbonNeutralProject',
  TRADE_AUDIT: 'aiAssistant.entityTradeAudit',
  ENTERPRISE: 'aiAssistant.entityEnterprise',
}

const summaryEntries = computed<{ key: string; label: string; value: string }[]>(() => {
  const summary = props.resolved?.summary
  if (!summary) return []
  return Object.entries(summary)
    .filter(([, value]) => value !== null && value !== undefined && typeof value !== 'object')
    .slice(0, 4)
    .map(([key, value]) => {
      const i18nKey = SUMMARY_KEY_I18N[key]
      return { key, label: i18nKey ? t(i18nKey) : key, value: String(value) }
    })
})

/** 状态名不做 i18n 二次映射：后端已按角色语境给出中文 statusText */
const entityLabel = computed(() => props.resolved?.label || '')

/** 实体类型标识 → 中文；未收录的类型退回原文，不显示空白 */
const entityTypeLabel = computed(() => {
  const raw = props.context?.entityType
  if (!raw) return ''
  const i18nKey = ENTITY_TYPE_I18N[raw]
  return i18nKey ? t(i18nKey) : raw
})
</script>

<template>
  <section class="ai-chip" :class="`ai-chip--${state}`" data-testid="ai-context-chip">
    <header class="ai-chip__head">
      <span class="ai-chip__title">{{ t('aiAssistant.contextTitle') }}</span>
      <span v-if="context" class="ai-chip__entity">{{ entityTypeLabel }}</span>
    </header>

    <p v-if="state === STATE.NONE" class="ai-chip__text ai-chip__text--muted">
      {{ t('aiAssistant.contextNone') }}
    </p>

    <p v-else-if="state === STATE.LOADING" class="ai-chip__text ai-chip__text--muted">
      {{ t('aiAssistant.contextLoading') }}
    </p>

    <div v-else-if="state === STATE.FORBIDDEN" class="ai-chip__body">
      <p class="ai-chip__text ai-chip__text--warn">{{ t('aiAssistant.contextForbidden') }}</p>
      <p class="ai-chip__reason">{{ forbiddenReason }}</p>
    </div>

    <div v-else class="ai-chip__body">
      <p class="ai-chip__label">{{ entityLabel }}</p>
      <p v-if="resolved?.statusText" class="ai-chip__status">{{ resolved.statusText }}</p>
      <dl v-if="summaryEntries.length" class="ai-chip__summary">
        <div v-for="entry in summaryEntries" :key="entry.key" class="ai-chip__row">
          <dt class="ai-chip__key">{{ entry.label }}</dt>
          <dd class="ai-chip__value">{{ entry.value }}</dd>
        </div>
      </dl>
    </div>
  </section>
</template>

<style scoped>
.ai-chip {
  display: flex;
  flex-direction: column;
  gap: var(--space-1-5);
  padding: var(--space-3);
  background: var(--pen-sunken);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

.ai-chip--forbidden {
  background: var(--pen-pill-warn-bg);
  border-color: var(--pen-pill-warn-bd);
}

.ai-chip__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}

.ai-chip__title {
  font-size: var(--fs-caption);
  font-weight: 500;
  letter-spacing: 0.02em;
  color: var(--pen-muted);
}

.ai-chip__entity {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
  text-transform: lowercase;
}

.ai-chip__text {
  margin: 0;
  font-size: var(--fs-sub);
  line-height: 1.5;
}

.ai-chip__text--muted {
  color: var(--pen-faint);
}

.ai-chip__text--warn {
  color: var(--pen-pill-warn-ink);
  font-weight: 500;
}

.ai-chip__body {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
}

.ai-chip__reason {
  margin: 0;
  font-size: var(--fs-caption);
  color: var(--pen-pill-warn-ink);
}

.ai-chip__label {
  margin: 0;
  font-size: var(--fs-body);
  color: var(--pen-ink);
  font-weight: 500;
}

.ai-chip__status {
  margin: 0;
  font-size: var(--fs-caption);
  color: var(--pen-muted);
}

.ai-chip__summary {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-1) var(--space-3);
  margin: var(--space-1) 0 0;
}

.ai-chip__row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-2);
  min-width: 0;
}

.ai-chip__key {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ai-chip__value {
  margin: 0;
  font-size: var(--fs-caption);
  color: var(--pen-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
