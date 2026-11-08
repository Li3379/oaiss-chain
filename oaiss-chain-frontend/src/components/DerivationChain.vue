<script setup lang="ts">
/**
 * 专业推导链（Phase 15 / D-15-07 / REQ-P-03 / T-15-11）。
 *
 * ## 只读，且只有一套计算
 *
 * 界面上显示的每一个推导结果都必须直接取 `deriveCarbonContent` /
 * `resolveOxidationRate` 的返回值——**组件内不做第二套计算，也不做二次取整**。
 * 一旦这里把 `27.8362` 格式化到两位小数，界面显示 27.84 而提交值是 27.8362，
 * 就出现了第二个数字来源，审核员复算永远对不上。
 *
 * ## 三种模式
 *
 * - `cc`：CC(tC/TJ) = 碳含量(%) × 10⁶ ÷ NCV(kJ/kg)，国标 GB/T 32150-2015 表 1
 * - `of`：OF 取灰渣实测反推 > 国标表 1 推荐值 > 要求实测，说明文本直接用
 *         `resolveOxidationRate(...).note`（不另写一份文案）
 * - `ncv`：低位发热量取化验单实测值，GB/T 213-2008 要求每日至少一次
 *
 * ## `fuelKey` 的语义
 *
 * 与 `reportPayload.buildEmissionData` **完全一致**：调用方传界面小节名
 * （`rawCoal` / `cleanedCoal` / `otherWashedCoal` / `briquette` / `otherCoal`），
 * 组件内部自己调 `fuelTableKey()` 归一。两处若采用不同入参约定，会出现
 * 「推导链显示 98% 而载荷里 `Of` 为 null」的分裂。
 *
 * ## 无输入元素
 *
 * 本组件是只读展示层。覆盖入口属于「精确核算」组（15-05），这里不提供。
 * 测试以 `find('input').exists() === false` 机械化保证。
 */
import { computed, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { deriveCarbonContent, resolveOxidationRate } from '../config/gbTable1'
import { fuelTableKey } from '../config/fuelDocParams'

export type DerivationMode = 'cc' | 'of' | 'ncv'

const props = withDefaults(
  defineProps<{
    mode: DerivationMode
    /** 元素碳含量 (%)，化验单口径 */
    carbonPercent?: number | null
    /** 低位发热量 (kJ/kg)，化验单口径 */
    ncvKjPerKg?: number | null
    /** 灰渣反推的碳氧化率 (0~1) */
    ashOf?: number | null
    /** 界面小节名（rawCoal / cleanedCoal / …）；组件内部归一，调用方不预归一 */
    fuelKey?: string
    /** 外部已算好的值（可选）；省略时组件按 mode 自行调用推导函数 */
    result?: number | null
  }>(),
  { carbonPercent: null, ncvKjPerKg: null, ashOf: null, fuelKey: 'rawCoal', result: null },
)

const { t } = useI18n()

/** 算式明细默认收起：一行摘要才是常态，展开是「想看依据」时才做的事（D-15-07） */
const expanded = ref(false)

const toggleLabel = computed(() => (expanded.value ? t('derivation.collapse') : t('derivation.expand')))

const isNum = (value: number | null | undefined): value is number =>
  typeof value === 'number' && Number.isFinite(value)

/**
 * cc 模式的结果：外部给了 `result` 就用它，否则直接调 `deriveCarbonContent`。
 *
 * 该函数内部已做 4 位小数取整（`Number(cc.toFixed(4))`），故 58.2 / 20908 得
 * `27.8362`。本组件**不得**再格式化。
 */
const derivedCc = computed<number | null>(() => {
  if (isNum(props.result)) return props.result
  return deriveCarbonContent(props.carbonPercent, props.ncvKjPerKg)
})

/** of 模式：查表键必须归一，否则洗精煤/型煤等四个煤种恒为 null */
const oxidation = computed(() => resolveOxidationRate(fuelTableKey(props.fuelKey), props.ashOf))

/** 取 OF 的数值（`oxidation.value` 是结果对象，真正的值在它的 `.value` 上） */
const derivedOf = computed<number | null>(() => (isNum(props.result) ? props.result : oxidation.value.value))

/** 当前模式下的最终结果值（渲染用；null 表示「还算不出」，不编造） */
const resultValue = computed<number | null>(() => {
  switch (props.mode) {
    case 'cc':
      return derivedCc.value
    case 'of':
      return derivedOf.value
    case 'ncv':
    default:
      return isNum(props.result) ? props.result : (isNum(props.ncvKjPerKg) ? props.ncvKjPerKg : null)
  }
})

/** 结果文本：直接 String(value)，不做任何二次格式化 */
const resultText = computed(() => (resultValue.value === null ? t('derivation.pending') : String(resultValue.value)))

/**
 * 本模式依赖的输入是否齐备。
 *
 * 不齐时不再逐字段铺「待填写」——那会在一条链上连出四个「待填写」，用户看不出
 * 到底缺什么、也不知道去哪里补。改为整行一句引导，指明回「本期实测」填写。
 *
 * `of` 模式恒为齐备：它有国标表 1 推荐值兜底，本来就不需要用户输入。
 */
const inputsMissing = computed(() => {
  if (props.mode === 'of') return false
  if (isNum(props.result)) return false
  if (props.mode === 'ncv') return !isNum(props.ncvKjPerKg)
  return !isNum(props.carbonPercent) || !isNum(props.ncvKjPerKg)
})

/** 摘要行：每模式一句人话，数字全部来自真实推导 */
const summaryText = computed(() => {
  switch (props.mode) {
    case 'cc':
      return t('derivation.cc.summary', {
        carbon: props.carbonPercent ?? t('derivation.pending'),
        ncv: props.ncvKjPerKg ?? t('derivation.pending'),
        result: resultText.value,
      })
    case 'of':
      // 优先用 resolveOxidationRate 的 note，本组件不另写一套文案
      return oxidation.value.note || t('derivation.of.summary', { result: resultText.value })
    case 'ncv':
    default:
      return t('derivation.ncv.summary', { ncv: resultText.value })
  }
})

/** 展开后的完整算式 */
const formulaText = computed(() => {
  switch (props.mode) {
    case 'cc':
      return t('derivation.cc.formula')
    case 'of':
      return t('derivation.of.formula')
    case 'ncv':
    default:
      return t('derivation.ncv.formula')
  }
})

/** 展开后的国标条款号 */
const standardText = computed(() => {
  switch (props.mode) {
    case 'cc':
      return [t('derivation.clause.table1'), t('derivation.clause.cc'), t('derivation.clause.ncv')].join('｜')
    case 'of':
      return [t('derivation.clause.table1'), t('derivation.clause.of')].join('｜')
    case 'ncv':
    default:
      return t('derivation.clause.ncv')
  }
})
</script>

<template>
  <div class="derivation-chain" :data-mode="mode" :data-fuel="fuelKey">
    <!-- 输入缺失：整行一句引导，不再逐字段铺「待填写」 -->
    <div
      v-if="inputsMissing"
      class="derivation-chain__empty"
      :data-testid="`derivation-missing-${mode}`"
    >
      {{ t('derivation.needMeasured') }}
    </div>
    <div v-else class="derivation-chain__row">
      <span class="derivation-chain__text">{{ summaryText }}</span>
      <span class="derivation-chain__value">{{ resultText }}</span>
      <button
        type="button"
        class="derivation-chain__toggle"
        :aria-expanded="expanded"
        :data-testid="`derivation-toggle-${mode}`"
        @click="expanded = !expanded"
      >
        {{ expanded ? '▾' : '▸' }} {{ toggleLabel }}
      </button>
    </div>
    <div
      v-if="expanded && !inputsMissing"
      class="derivation-chain__detail"
      :data-testid="`derivation-detail-${mode}`"
    >
      <p class="derivation-chain__formula">{{ formulaText }}</p>
      <p class="derivation-chain__standard">{{ standardText }}</p>
    </div>
  </div>
</template>

<style scoped>
.derivation-chain {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 4px 0;
  font-size: var(--text-xs);
  color: var(--pen-muted);
}

.derivation-chain__row {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 8px;
}

/* 输入缺失时的整行引导：比结果行更轻，因为它不是结论 */
.derivation-chain__empty {
  padding: 4px 8px;
  border-left: 2px solid var(--pen-border);
  border-radius: 0 6px 6px 0;
  background: var(--pen-sunken);
  color: var(--pen-muted);
  font-size: var(--text-xs);
  line-height: 1.6;
}

.derivation-chain__text {
  color: var(--pen-muted);
}

.derivation-chain__value {
  color: var(--pen-ink);
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

.derivation-chain__toggle {
  padding: 0;
  border: none;
  background: none;
  color: var(--pen-action);
  font-size: var(--text-xs);
  cursor: pointer;
}

.derivation-chain__toggle:hover {
  color: var(--pen-action-hover);
}

.derivation-chain__detail {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin-top: 2px;
  padding: 6px 8px;
  border-left: 2px solid var(--pen-border);
  background: var(--pen-sunken);
  border-radius: 0 6px 6px 0;
}

.derivation-chain__formula {
  margin: 0;
  font-family: var(--font-mono);
  color: var(--pen-ink);
  font-size: var(--text-xs);
  line-height: 1.6;
  word-break: break-word;
}

.derivation-chain__standard {
  margin: 0;
  color: var(--pen-muted);
  font-size: var(--text-xs);
  line-height: 1.6;
}
</style>
