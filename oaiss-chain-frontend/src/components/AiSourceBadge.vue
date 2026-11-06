<script setup lang="ts">
/**
 * AI 结论来源徽标（三态）。
 *
 * 视觉与 `StatusTag` 同构：圆点 + 浅底胶囊 + 发丝线，颜色全部取自 pen 令牌：
 *   model             → --pen-pill-info-*（信息蓝，代表"模型产出"）
 *   rule              → --pen-pill-neu-*（中性灰，代表"规则产出"）
 *   insufficient_data → --pen-pill-warn-*（警示琥珀，与 ai-error--insufficientData 同色）
 *
 * 三态是**叠加信息**，不替换原始 modelVersion / model_used：调用方继续展示原始字段。
 * 文案一律走 i18n，组件内不写任何中英文。
 */
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import type { AiSource } from '../utils/aiSource'

const props = defineProps<{
  source: AiSource
  /** 数据不足时后端给出的业务原因；仅 insufficient_data 态展示 */
  reason?: string | null
}>()

const { t } = useI18n()

const TONE: Record<AiSource, { bg: string; bd: string; ink: string; labelKey: string }> = {
  model: {
    bg: 'var(--pen-pill-info-bg)',
    bd: 'var(--pen-pill-info-bd)',
    ink: 'var(--pen-pill-info-ink)',
    labelKey: 'aiSource.model',
  },
  rule: {
    bg: 'var(--pen-pill-neu-bg)',
    bd: 'var(--pen-pill-neu-bd)',
    ink: 'var(--pen-pill-neu-ink)',
    labelKey: 'aiSource.rule',
  },
  insufficient_data: {
    bg: 'var(--pen-pill-warn-bg)',
    bd: 'var(--pen-pill-warn-bd)',
    ink: 'var(--pen-pill-warn-ink)',
    labelKey: 'aiSource.insufficient',
  },
}

const tone = computed(() => TONE[props.source] ?? TONE.insufficient_data)
const label = computed(() => t(tone.value.labelKey))
const reasonText = computed(() =>
  props.source === 'insufficient_data' ? (props.reason ?? '').trim() : '',
)
</script>

<template>
  <span
    class="ai-source-badge"
    :class="`ai-source-badge--${source}`"
    data-testid="ai-source-badge"
    :data-source="source"
  >
    <span
      class="ai-source-badge__dot"
      aria-hidden="true"
      :style="{ background: tone.ink }"
    />
    <span class="ai-source-badge__text">{{ label }}</span>
    <span v-if="reasonText" class="ai-source-badge__reason">{{ reasonText }}</span>
  </span>
</template>

<style scoped>
.ai-source-badge {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1-5);
  height: 23px;
  padding: 0 var(--space-2);
  border-radius: var(--radius-pill);
  border: 1px solid;
  font-size: var(--fs-pill);
  font-weight: 500;
  line-height: 1;
  white-space: nowrap;
  vertical-align: middle;
}

.ai-source-badge--model {
  background: var(--pen-pill-info-bg);
  border-color: var(--pen-pill-info-bd);
  color: var(--pen-pill-info-ink);
}

.ai-source-badge--rule {
  background: var(--pen-pill-neu-bg);
  border-color: var(--pen-pill-neu-bd);
  color: var(--pen-pill-neu-ink);
}

.ai-source-badge--insufficient_data {
  background: var(--pen-pill-warn-bg);
  border-color: var(--pen-pill-warn-bd);
  color: var(--pen-pill-warn-ink);
}

.ai-source-badge__dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  flex-shrink: 0;
}

.ai-source-badge__text {
  line-height: 1;
}

.ai-source-badge__reason {
  padding-left: var(--space-1-5);
  margin-left: var(--space-0-5);
  border-left: 1px solid var(--pen-pill-warn-bd);
  font-size: var(--fs-caption);
  font-weight: 400;
  line-height: 1.3;
  white-space: normal;
}
</style>