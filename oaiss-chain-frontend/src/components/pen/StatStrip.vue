<script setup lang="ts">
/**
 * 统计条：对照 pen 设计稿行 Row > frame Stat 结构
 * ─ 每卡：标签(10.5px/500, 弱色) + 图标 → 数值(25px/500) + 单位(11px) → 增量行(11px)
 * ─ 卡片：白底 + 1px 发丝线 + 2px 圆角 + 内边距 13/15、纵向 gap 4
 *
 * 数值支持自动千分位；增量 tone 决定颜色（正向绿/负向红/中性灰）。
 */
import { computed, type Component } from 'vue'
import { formatNumber } from '../../utils/format'

export interface StatItem {
  /** 卡片标签（已 i18n 化） */
  label: string
  /** 主数值，数字会自动千分位；字符串原样输出 */
  value: number | string
  /** 单位后缀，如 tCO2e / 份 / 碳币 */
  unit?: string
  /** 底部增量说明，如「同比 -4.2%」 */
  delta?: string
  /** 增量语义色：pos 绿 / neg 红 / neu 灰（默认 neu） */
  tone?: 'pos' | 'neg' | 'neu'
  /** 头部右侧线性图标 */
  icon?: Component
  /**
   * 可选分段开关：放在数值下方，用于「就地筛选」而不是再写一句解释。
   * 例：碳报告数 → 全部 19 / 已上链 12 / 未上链 7，点哪段就筛哪段。
   */
  segments?: StatSegment[]
}

/** 分段开关的一段：value 由页面解释，label/count 用于展示 */
export interface StatSegment {
  value: string
  label: string
  count?: number
}

const props = defineProps<{
  items: StatItem[]
  /** 各卡片当前选中的分段值（key 为卡片下标；未设置则不高亮任何段） */
  segmentValues?: Record<number, string>
  /** 分段开关是否禁用（加载中） */
  segmentsDisabled?: boolean
  /** 加载中显示骨架，避免数值闪跳 */
  loading?: boolean
  /** 可选列数覆盖（如 9 卡分 5+4 两行展示）；防 <= 0 时至少为 1 */
  columns?: number
}>()

const emit = defineEmits<{
  (e: 'segment-change', payload: { index: number; value: string }): void
}>()

const displayValue = (v: number | string): string =>
  typeof v === 'number' ? formatNumber(v) : v

const toneClass = (tone?: StatItem['tone']): string => {
  if (tone === 'pos') return 'is-pos'
  if (tone === 'neg') return 'is-neg'
  return 'is-neu'
}

const cols = computed(() => {
  const target =
    typeof props.columns === 'number' && Number.isFinite(props.columns)
      ? Math.trunc(props.columns)
      : props.items.length
  return Math.max(1, target)
})
</script>

<template>
  <div class="pen-stat-strip" :style="{ '--stat-cols': cols }">
    <div v-for="(item, i) in items" :key="i" class="pen-stat">
      <div class="pen-stat__top">
        <span class="pen-stat__label">{{ item.label }}</span>
        <el-icon v-if="item.icon" :size="15" class="pen-stat__icon" aria-hidden="true">
          <component :is="item.icon" />
        </el-icon>
      </div>

      <div v-if="loading" class="pen-stat__skeleton" aria-hidden="true" />
      <div v-else class="pen-stat__valrow">
        <span class="pen-stat__value">{{ displayValue(item.value) }}</span>
        <span v-if="item.unit" class="pen-stat__unit">{{ item.unit }}</span>
      </div>

      <p v-if="item.delta && !loading" class="pen-stat__delta" :class="toneClass(item.tone)">
        {{ item.delta }}
      </p>

      <div v-if="item.segments?.length && !loading" class="pen-stat__segments" role="group">
        <button
          v-for="seg in item.segments"
          :key="seg.value"
          type="button"
          class="pen-stat__segment"
          :class="{ 'is-active': (segmentValues?.[i] ?? 'all') === seg.value }"
          :disabled="segmentsDisabled"
          :data-segment="seg.value"
          @click="emit('segment-change', { index: i, value: seg.value })"
        >
          {{ seg.label }}<span v-if="typeof seg.count === 'number'" class="pen-stat__segment-count">{{ formatNumber(seg.count) }}</span>
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.pen-stat-strip {
  display: grid;
  grid-template-columns: repeat(var(--stat-cols, 4), minmax(0, 1fr));
  gap: var(--space-3);
  margin-bottom: var(--space-5);
}

.pen-stat {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  padding: 13px 15px;
  background: var(--pen-surface);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  transition: border-color var(--motion-base) var(--motion-ease);
}

.pen-stat:hover {
  border-color: var(--pen-muted);
}

.pen-stat__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}

.pen-stat__label {
  font-size: var(--fs-caption);
  font-weight: 500;
  line-height: 1.4;
  color: var(--pen-faint);
}

.pen-stat__icon {
  color: var(--pen-faint);
  flex-shrink: 0;
}

.pen-stat__valrow {
  display: flex;
  align-items: baseline;
  gap: var(--space-1-5);
  min-width: 0;
}

.pen-stat__value {
  font-size: var(--fs-stat);
  font-weight: 500;
  line-height: 1.2;
  letter-spacing: -0.02em;
  color: var(--pen-ink);
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}

.pen-stat__unit {
  font-size: 11px;
  color: var(--pen-faint);
  flex-shrink: 0;
}

.pen-stat__delta {
  margin: 0;
  font-size: 11px;
  line-height: 1.5;
}

.pen-stat__delta.is-pos {
  color: var(--pen-success);
}

.pen-stat__delta.is-neg {
  color: var(--pen-danger);
}

.pen-stat__delta.is-neu {
  color: var(--pen-faint);
}

.pen-stat__segments {
  display: flex;
  flex-wrap: wrap;
  gap: 2px;
  margin-top: var(--space-1);
}

.pen-stat__segment {
  padding: 2px 7px;
  font-size: 11px;
  line-height: 1.6;
  color: var(--pen-muted);
  background: transparent;
  border: 1px solid transparent;
  border-radius: var(--radius-control);
  cursor: pointer;
  transition: background var(--motion-base) var(--motion-ease), color var(--motion-base) var(--motion-ease);
}

.pen-stat__segment:hover:not(:disabled) {
  background: var(--pen-raised);
  color: var(--pen-text);
}

.pen-stat__segment.is-active {
  color: var(--pen-ink);
  background: var(--pen-raised);
  border-color: var(--pen-border);
  font-weight: 500;
}

.pen-stat__segment:disabled {
  cursor: default;
  opacity: 0.6;
}

.pen-stat__segment-count {
  margin-left: 4px;
  font-variant-numeric: tabular-nums;
}

.pen-stat__skeleton {
  height: 26px;
  width: 60%;
  border-radius: var(--radius-control);
  background: var(--pen-raised);
  animation: pen-pulse 1.2s ease-in-out infinite;
}

@keyframes pen-pulse {
  0%,
  100% {
    opacity: 0.55;
  }
  50% {
    opacity: 1;
  }
}

@media (max-width: 1280px) {
  .pen-stat-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 768px) {
  .pen-stat-strip {
    grid-template-columns: 1fr;
  }
}
</style>