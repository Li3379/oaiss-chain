<script setup lang="ts">
/**
 * 建议挂单价提示条（纯展示组件，**零请求**）。
 *
 * ## 为什么是零请求
 *
 * 建议价的唯一来源是父页面 `TradingMarket.loadAiReferencePrice()` 里那次
 * 市场预测请求（`POST /ai/market/price`）。若提示条自己再取一次，一次页面加载就有
 * 两个请求、两套 loading、两个可能不同的响应——用户会看到统计卡与提示条给出不同价格。
 * 因此本组件只接收 `suggestion` 作为 prop，`apply` 事件回抛给父组件写表单。
 *
 * ## 不可用时必须整句说「暂无建议」
 *
 * `suggestion === null` 覆盖了六条不可用判据（见 `utils/aiOrderSuggestion.ts`）：
 * 响应为空 / 序列非数组 / 空序列 / `trend === 'insufficient-data'` / 降级 modelVersion /
 * 区间倒挂。此时**不渲染任何数字**，也不显示 `0` 或 `—` 当「建议价」——
 * 那会让用户以为平台给了一个极低的建议价（判据 3）。
 *
 * ## 三态来源徽标
 *
 * 复用 `AiSourceBadge`：模型 / 规则 / 数据不足的判定顺序写死在 `utils/aiSource.ts`，
 * 本组件不自造文案，也不重新判定。
 */
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { PriceTag } from '@element-plus/icons-vue'
import AiSourceBadge from './AiSourceBadge.vue'
import type { AiSource } from '../utils/aiSource'
import type { OrderSuggestion } from '../utils/aiOrderSuggestion'

const props = defineProps<{
  /** `deriveOrderSuggestion()` 的结果；null = 不可用 */
  suggestion: OrderSuggestion | null
  /** 父页面的取数中标记，仅用于弱化展示，不改变可用性判定 */
  loading?: boolean
  /** 来源三态（由父页面用 `sourceFromVersion` 判定） */
  source: AiSource
  /** 最近预测日（`forecastDates[0]`），无则不展示 */
  forecastDate?: string | null
  /** 数据不足时后端给出的业务原因 */
  reason?: string | null
  /**
   * 该推荐价已被平台限价拒绝过。
   *
   * 推荐价来自 ML 预测，限价来自「近 30 日均价 ±20%」，两者不同源；
   * 市场刚建立、均价极低时预测价可能远超偏离带，一键采用必然失败。
   * 置真后禁用按钮并说明原因，不让用户反复点一个注定失败的入口。
   */
  rejected?: boolean
}>()

const emit = defineEmits<{ apply: [] }>()

const { t } = useI18n()

const available = computed(() => props.suggestion !== null)

/** 区间文案：low–high（中值 mid），全部来自 prop，不在此收敛价格 */
const rangeText = computed(() => {
  const s = props.suggestion
  if (!s) return ''
  return t('tradingMarket.suggestBarRange', {
    low: s.low.toFixed(2),
    high: s.high.toFixed(2),
    mid: s.mid.toFixed(2),
  })
})

const dateText = computed(() => {
  const date = (props.forecastDate ?? '').trim()
  return date ? t('tradingMarket.suggestBarForecastDate', { date }) : ''
})

const onApply = () => {
  // 双保险：按钮已 disabled，这里再拦一次，避免程序化触发绕过
  if (!available.value || props.rejected) return
  emit('apply')
}
</script>

<template>
  <aside class="suggest-bar" data-testid="market-suggestion-bar" role="note">
    <div class="suggest-bar__main">
      <span class="suggest-bar__title">
        <el-icon :size="14" class="suggest-bar__icon" aria-hidden="true"><PriceTag /></el-icon>
        {{ t('tradingMarket.suggestBarTitle') }}
      </span>

      <template v-if="available">
        <strong class="suggest-bar__range" data-testid="market-suggestion-range">{{ rangeText }}</strong>
        <span v-if="dateText" class="suggest-bar__date">{{ dateText }}</span>
        <el-tag size="small" effect="plain" type="info">{{ t('marketPrediction.orderSuggestBand') }}</el-tag>
      </template>

      <!-- 不可用：整句说明，不带任何数字 -->
      <span v-else-if="!loading" class="suggest-bar__unavailable" data-testid="market-suggestion-unavailable">
        {{ t('tradingMarket.suggestBarUnavailable') }}
      </span>
      <span v-else class="suggest-bar__loading" aria-hidden="true">…</span>
    </div>

    <div class="suggest-bar__side">
      <AiSourceBadge :source="source" :reason="rejected ? t('tradingMarket.suggestBarRejected') : reason" />
      <el-button
        type="primary"
        size="small"
        :disabled="!available || rejected"
        :title="rejected ? t('tradingMarket.suggestBarRejected') : undefined"
        data-testid="market-suggestion-apply"
        @click="onApply"
      >
        {{ t('tradingMarket.suggestBarApply') }}
      </el-button>
    </div>
  </aside>
</template>

<style scoped>
.suggest-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  padding: var(--space-3) var(--space-4);
  background: var(--pen-note-bg);
  border: 1px solid var(--pen-note-bd);
  border-radius: var(--radius-card);
}

.suggest-bar__main {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: var(--space-2);
  min-width: 0;
}

.suggest-bar__title {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1-5);
  font-size: var(--fs-caption);
  font-weight: 500;
  letter-spacing: 0.02em;
  color: var(--pen-muted);
  white-space: nowrap;
}

.suggest-bar__icon {
  color: var(--pen-faint);
}

.suggest-bar__range {
  font-size: var(--fs-sub);
  font-weight: 500;
  color: var(--pen-ink);
  font-variant-numeric: tabular-nums;
}

.suggest-bar__date {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.suggest-bar__unavailable {
  font-size: var(--fs-sub);
  color: var(--pen-muted);
  line-height: 1.5;
}

.suggest-bar__loading {
  font-size: var(--fs-sub);
  color: var(--pen-faint);
}

.suggest-bar__side {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  flex-shrink: 0;
}
</style>
