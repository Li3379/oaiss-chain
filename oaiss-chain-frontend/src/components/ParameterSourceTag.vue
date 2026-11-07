<script setup lang="ts">
/**
 * 参数来源标签：层徽标 + ⓘ 出处 + 可选动作。
 *
 * ## 为什么统一到一个组件
 *
 * 六层结构里每个值旁边都要说明「这个数是谁提供的、从哪来」——如果每层各写一套，
 * 五处的措辞、图标、颜色就会慢慢分裂，用户看到的「来源」会互相矛盾。
 * 这里把三种展示元素收成一套契约：
 *
 *   1. 左侧小徽标：层名（measured / systemPreset / carriedOver / derived …）
 *   2. 可选 ⓘ：直接复用 `TermTip` 的 `text` 版本（内容由数据拼装，不是静态词条）
 *   3. 可选动作按钮：如「查看上期报告」「改为本期实测」
 *
 * ## 层名词条的解析口径
 *
 * `label` 有值时直接用它（调用方给了具体文案）；无值时按 `paramLayer.<layer>`
 * 动态拼接键取词条。动态键在源码里不是字面量，`i18n-verify.mjs` 的静态正则扫不到
 * ——因此 `paramLayer.*` 的词条由表单层统一落地，本组件只按约定取用。
 *
 * ## 未知 layer 不抛异常
 *
 * 传进来的值可能来自后端字段或历史数据，不认识的层名渲染为空（徽标消失），
 * 而不是让整个表单崩掉。测试锁定这一行为。
 */
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import TermTip from './TermTip.vue'
import { PARAM_LAYER, type ParamLayer } from '../config/systemPresets'

/** 一次可执行动作；`run` 由调用方提供（本组件不关心它做什么） */
export interface SourceTagAction {
  key: string
  label: string
  run: () => void
  /** 可选的 data-testid；省略时用 `source-tag-action-<key>` */
  testId?: string
}

const props = defineProps<{
  layer: ParamLayer | string
  /** 覆盖徽标文案；省略时按 `paramLayer.<layer>` 取词条 */
  label?: string
  /** 出处引用，如「GB/T 32150-2015 表 1」 */
  sourceRef?: string
  /** 补充说明，渲染进 ⓘ */
  sourceNote?: string
  /** 可选动作按钮 */
  actions?: SourceTagAction[]
  /** 徽标语气：默认按层推导 */
  tone?: 'neutral' | 'measured' | 'derived' | 'preset'
}>()

const { t } = useI18n()

/** 合法层名集合：未知值一律视为「不是一层」，不渲染徽标 */
const KNOWN_LAYERS = new Set<string>(Object.values(PARAM_LAYER))

const isKnownLayer = computed(() => KNOWN_LAYERS.has(String(props.layer)))

/** 徽标文案：显式 label 优先，否则按动态键取词条 */
const badgeLabel = computed(() => {
  if (!isKnownLayer.value) return ''
  if (props.label) return props.label
  return t(`paramLayer.${props.layer}`)
})

/**
 * 徽标语气。
 *
 * 语义分工：本期实测是「用户亲手填的」、专业推导是「系统算的」、系统预置是
 * 「国标给定」——三者混淆会让用户以为系统算的数也是自己填的。
 */
const toneClass = computed(() => {
  if (props.tone) return `source-tag--${props.tone}`
  switch (props.layer) {
    case PARAM_LAYER.measured:
      return 'source-tag--measured'
    case PARAM_LAYER.derived:
      return 'source-tag--derived'
    case PARAM_LAYER.systemPreset:
      return 'source-tag--preset'
    default:
      return 'source-tag--neutral'
  }
})

/** ⓘ 内容：出处 + 补充说明拼成一段（TermTip 的 text 形态） */
const tipText = computed(() => {
  const parts: string[] = []
  if (props.sourceRef) parts.push(props.sourceRef)
  if (props.sourceNote) parts.push(props.sourceNote)
  return parts.join('｜')
})

const visibleActions = computed(() => (props.actions ?? []).filter((a) => !!a.label))
</script>

<template>
  <span v-if="isKnownLayer" class="source-tag" :class="toneClass" :data-layer="layer">
    <span class="source-tag__badge">{{ badgeLabel }}</span>
    <span v-if="sourceRef" class="source-tag__ref">{{ sourceRef }}</span>
    <TermTip v-if="tipText" :text="tipText" />
    <button
      v-for="action in visibleActions"
      :key="action.key"
      type="button"
      class="source-tag__action"
      :data-action="action.key"
      :data-testid="action.testId || `source-tag-action-${action.key}`"
      @click.stop="action.run()"
    >
      {{ action.label }}
    </button>
  </span>
</template>

<style scoped>
.source-tag {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 6px;
  font-size: var(--text-xs);
  line-height: 1.5;
}

.source-tag__badge {
  display: inline-block;
  padding: 0 6px;
  border-radius: 999px;
  border: 1px solid var(--pen-border);
  background: var(--pen-sunken);
  color: var(--pen-muted);
  font-size: var(--text-xs);
  white-space: nowrap;
}

.source-tag--measured .source-tag__badge {
  border-color: var(--pen-pill-pos-bd);
  background: var(--pen-pill-pos-bg);
  color: var(--pen-pill-pos-ink);
}

.source-tag--derived .source-tag__badge {
  border-color: var(--pen-pill-info-bd);
  background: var(--pen-pill-info-bg);
  color: var(--pen-pill-info-ink);
}

.source-tag--preset .source-tag__badge {
  border-color: var(--pen-pill-neu-bd);
  background: var(--pen-pill-neu-bg);
  color: var(--pen-pill-neu-ink);
}

.source-tag__ref {
  color: var(--pen-muted);
  font-size: var(--text-xs);
}

.source-tag__action {
  padding: 0;
  border: none;
  background: none;
  color: var(--pen-action);
  font-size: var(--text-xs);
  cursor: pointer;
  text-decoration: underline;
}

.source-tag__action:hover {
  color: var(--pen-action-hover);
}
</style>
