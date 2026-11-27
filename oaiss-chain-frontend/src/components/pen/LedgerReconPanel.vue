<script setup lang="ts">
/**
 * ==============================================================================
 * 【复用组件】：账本对账结论 + 差异表（碳币账户页 / 企业信息页配额账本共用）
 * 【数据来源】：utils/ledgerReconcile.ts 的纯函数结果（LedgerRecon）
 * 【设计出处】：列结构与视觉语气沿用 admin/ChainOps.vue 的「状态 / 涉及流水 / 应为 /
 *   实为 / 差额 / 说明」六列与四类标签色，只把语义从「本地 vs 链上」换成
 *   「期初 + 发生额 vs 期末」。共用的是视觉语言，不是链上对账能力。
 *
 * 【为什么抽成组件】：两页若各写一份差异表，就是同一套差异表达两份实现，
 * 文案与列结构必然分叉。状态色与文案键统一由 util 的 ledgerStatusTagType /
 * LEDGER_STATUS_KEYS 提供。
 *
 * 【组件不绑定页面词表】：恒等式标题与两句文案由页面按自己的 i18n 命名空间传入，
 * 组件只认 common.recon.*（跨页共用词表）。
 * ==============================================================================
 */
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { formatNumber } from '../../utils/format'
import {
  LEDGER_STATUS_KEYS,
  ledgerStatusTagType,
  type LedgerBreak,
  type LedgerIdentityResult,
  type LedgerRecon,
  type LedgerStatus,
} from '../../utils/ledgerReconcile'

const props = defineProps<{
  /** 对账结论（含断点明细） */
  recon: LedgerRecon
  /** 数值单位文案，如「碳币」/「tCO2e」 */
  unit?: string
  /** 期末差额的原因——BALANCE_GAP 必须写明来源，不能与真断裂同等语气 */
  breakCause?: string
  /** 每笔的显示名：流水 id → 「流水号 时间」。缺省回退 #id */
  labelOf?: Record<number, string>
  /** 小数位：碳币 2 位 / 配额 4 位 */
  fractionDigits?: number
  /** 恒等式校验结果（只有碳币账户有这个口径） */
  identity?: LedgerIdentityResult | null
  identityLabel?: string
  identityText?: string
  identityResidual?: string
  /**
   * 恒等式「不可判定」的原因（如：账户参与过 P2P 转让，存在口径外变动）。
   *
   * <p>刻意与 identity 分开：给一个绿的 MATCHED 是假绿，给 EQUATION_GAP 是假红，
   * 正确的表达是「这条口径在你这个账户上不适用」。
   */
  identityUnavailableReason?: string
}>()

const { t } = useI18n()

/** 状态 → 文案。表格行来自作用域插槽（any），这里统一收口成 LedgerStatus */
const statusText = (status: string) => t(LEDGER_STATUS_KEYS[status as LedgerStatus])

const digits = computed(() => props.fractionDigits ?? 2)

/** 名称解析：缺值用 -，缺映射用 #id——绝不猜 */
function nameOf(id: number | null): string {
  if (id === null) return '-'
  return props.labelOf?.[id] ?? `#${id}`
}

/** 带符号差额：+3 / -30；缺值不显示 0 */
function formatSigned(value: number | null): string {
  if (value === null || value === undefined) return '-'
  const formatted = formatNumber(value, '-', digits.value)
  return value > 0 ? `+${formatted}` : formatted
}

function formatValue(value: number | null): string {
  return value === null || value === undefined ? '-' : formatNumber(value, '-', digits.value)
}

interface BreakRow {
  key: string
  status: LedgerStatus
  pair: string
  expected: string
  actual: string
  delta: string
  note: string
}

/**
 * 断点 → 表格行。断点必须「指名道姓」：两笔的身份、期望、实际、差额全部摊开，
 * 而不是一句「数据异常」。
 */
const rows = computed<BreakRow[]>(() => props.recon.breaks.map((item: LedgerBreak) => {
  const newerName = nameOf(item.rowId)
  const olderName = nameOf(item.counterRowId)
  const pair = item.kind === 'CHAIN_BREAK' && item.counterRowId !== null
    ? `${olderName} → ${newerName}`
    : newerName

  let note: string
  if (item.kind === 'CHAIN_BREAK') {
    note = t('common.recon.chainBreakReason', {
      older: olderName,
      olderAfter: formatValue(item.expected),
      newer: newerName,
      newerBefore: formatValue(item.actual),
      delta: formatSigned(item.delta),
      unit: props.unit || '',
    })
  } else {
    note = t('common.recon.balanceGapReason', {
      delta: formatSigned(item.delta),
      unit: props.unit || '',
      cause: props.breakCause || '',
    })
  }

  return {
    key: `${item.kind}-${item.rowId ?? 'x'}-${item.counterRowId ?? 'x'}`,
    status: item.kind,
    pair,
    expected: formatValue(item.expected),
    actual: formatValue(item.actual),
    delta: formatSigned(item.delta),
    note,
  }
}))

/** 无法判定的原因：筛成子集 / 只核了本页 / 空账 / 只有历史区间流水 */
const reasonText = computed<string>(() => {
  switch (props.recon.reason) {
    case 'FILTERED':
      return t('common.recon.reasonFiltered')
    case 'PARTIAL':
      return t('common.recon.reasonPartial', { count: props.recon.checked })
    case 'EMPTY':
      return t('common.recon.reasonEmpty')
    case 'HISTORY':
      return t('common.recon.reasonHistory', { count: props.recon.historyCount })
    default:
      return ''
  }
})

/**
 * 历史区间的补充说明：只要本页存在审计起点之前的笔，就把笔数说出来。
 * 状态是 MATCHED 时也不能省——那是「audited 段接得上」，不是「整本账都对」。
 */
const historyNote = computed<string>(() => {
  const count = props.recon.historyCount ?? 0
  if (count <= 0) return ''
  // 纯历史场景由 reasonText 表达，避免同一句话说两遍
  if (props.recon.reason === 'HISTORY') return ''
  return t('common.recon.historyNote', { count })
})
</script>

<template>
  <div class="ledger-recon" data-testid="ledger-recon">
    <div class="ledger-recon__head">
      <el-tag :type="ledgerStatusTagType(recon.status)" data-testid="ledger-recon-status">
        {{ t(LEDGER_STATUS_KEYS[recon.status]) }}
      </el-tag>
      <span v-if="reasonText" class="ledger-recon__reason">{{ reasonText }}</span>
      <span v-else-if="historyNote" class="ledger-recon__reason">{{ historyNote }}</span>
    </div>

    <!-- 恒等式口径：只对「纯发放/回收/兑换」账户严格成立，残差给出解释项而非判红 -->
    <div v-if="identity" class="ledger-recon__identity" data-testid="ledger-identity">
      <div class="ledger-recon__identity-head">
        <span class="ledger-recon__identity-label">{{ identityLabel }}</span>
        <el-tag :type="ledgerStatusTagType(identity.status)" size="small">
          {{ t(LEDGER_STATUS_KEYS[identity.status]) }}
        </el-tag>
      </div>
      <p class="ledger-recon__identity-text">{{ identityText }}</p>
      <p v-if="identity.status !== 'MATCHED' && identityResidual" class="ledger-recon__identity-residual">
        {{ identityResidual }}
      </p>
    </div>

    <!--
      口径不适用：明确说「这条口径不适用」，既不显示绿色的「一致」，也不显示红色的「口径差额」。
      典型场景是账户参与过 P2P 转让——那类变动不进累计发放/消费，残差是口径问题不是账的问题。
    -->
    <div v-else-if="identityUnavailableReason" class="ledger-recon__identity ledger-recon__identity--na"
      data-testid="ledger-identity-unavailable">
      <span class="ledger-recon__identity-label">{{ identityLabel }}</span>
      <p class="ledger-recon__identity-text">{{ identityUnavailableReason }}</p>
    </div>

    <el-table v-if="rows.length" :data="rows" class="ledger-recon__table">
      <el-table-column prop="status" :label="t('common.status')" min-width="120">
        <template #default="{ row }">
          <el-tag :type="ledgerStatusTagType(row.status)" size="small">
            {{ statusText(row.status) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="pair" :label="t('common.recon.colPair')" min-width="260" show-overflow-tooltip />
      <el-table-column prop="expected" :label="t('common.recon.colExpected')" min-width="110" />
      <el-table-column prop="actual" :label="t('common.recon.colActual')" min-width="110" />
      <el-table-column prop="delta" :label="t('common.recon.colDelta')" min-width="110" />
      <el-table-column prop="note" :label="t('common.recon.colNote')" min-width="280" show-overflow-tooltip />
    </el-table>
  </div>
</template>

<style scoped>
.ledger-recon {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  padding: var(--space-3) var(--space-4) var(--space-4);
}

.ledger-recon__head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-2);
  font-size: var(--fs-caption);
  color: var(--pen-muted);
}

.ledger-recon__reason {
  color: var(--pen-faint);
}

.ledger-recon__identity {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  padding: var(--space-3);
  background: var(--pen-ground);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-control);
}

.ledger-recon__identity-head {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

.ledger-recon__identity-label {
  font-size: var(--fs-caption);
  font-weight: 500;
  color: var(--pen-muted);
}

.ledger-recon__identity-text,
.ledger-recon__identity-residual {
  margin: 0;
  font-size: var(--fs-caption);
  line-height: 1.6;
  color: var(--pen-muted);
}

.ledger-recon__identity-residual {
  color: var(--pen-warning);
}

/* 口径不适用：中性底色，既不是缺陷也不是通过对 */
.ledger-recon__identity--na {
  flex-direction: column;
  gap: var(--space-1);
}
</style>
