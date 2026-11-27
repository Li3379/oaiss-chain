<script setup lang="ts">
/**
 * ==============================================================================
 * 【复用组件】：冻结对账结论（L2 冻结守恒式 + L3 买入挂单剩余冻结 + 待审未结算额）
 * 【数据来源】：utils/freezeReconcile.ts 的两个纯函数结果
 * 【设计出处】：列结构与视觉语气沿用 components/pen/LedgerReconPanel.vue：
 *   「状态徽标 + 一段口径文字 + 数值并列 + 明细表」，颜色仍走既有的四类 tag 语气
 *   （success / warning / danger / info），不另造一套视觉语言。
 *
 * 【组件只做格式化】
 *   所有 +−× 折算都在 utils/freezeReconcile.ts 里完成；本组件只把已算好的数字
 *   渲染成文本。禁止在这里写 `frozenAmount − settled` 之类的第二份公式——
 *   那会让边界（撤单 / 差价退回 / 逐笔舍入）出现两套实现。
 *
 * 【差额一律显示】
 *   residual 为 0 时也渲染 0.00；为负时带符号原样显示。不夹取、不静默归零、
 *   不用 L2 的残差去冲抵 L3 的差额（两块独立）。
 * ==============================================================================
 */
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { formatNumber } from '../../utils/format'
import {
  FREEZE_STATUS_KEYS,
  freezeReconTagType,
  type FreezeConservationResult,
  type OrderFreezeLine,
  type OrderFreezeRecon,
} from '../../utils/freezeReconcile'

const props = defineProps<{
  /** L2：账户冻结 vs 8/9/10/11 求和；null = 该口径取数失败（不是「没有冻结」） */
  conservation: FreezeConservationResult | null
  /** L3：账户冻结 vs 买入挂单剩余冻结；null = 该口径取数失败 */
  orderFreeze: OrderFreezeRecon | null
  /** 数值单位文案，如「碳币」 */
  unit?: string
  /** 小数位：碳币 2 位 */
  fractionDigits?: number
}>()

const { t } = useI18n()

const digits = computed(() => props.fractionDigits ?? 2)

/** 缺值一律「—」：`—` 是「没取到」，与 0 严格区分 */
function formatValue(value: number | null): string {
  return value === null || value === undefined ? '—' : formatNumber(value, '—', digits.value)
}

/**
 * 差额/冻结额固定小数位：0 也要显示 `0.00`。
 * 只显示一个绿色「已平」而省掉数字，读者无法判断到底差多少。
 */
function formatFixed(value: number | null): string {
  if (value === null || value === undefined) return '—'
  return value.toLocaleString('zh-CN', {
    minimumFractionDigits: digits.value,
    maximumFractionDigits: digits.value,
  })
}

/** 带符号：正数补 +，负数保留 -，0 显示 0.00（不显示 +0.00） */
function formatSigned(value: number | null): string {
  if (value === null || value === undefined) return '—'
  const text = formatFixed(value)
  return value > 0 ? `+${text}` : text
}

// ==================== L2 呈现 ====================

const sumsText = computed(() => {
  const result = props.conservation
  if (!result) return ''
  return t('common.freezeRecon.sumsText', {
    freeze: formatValue(result.sums.freeze),
    unfreeze: formatValue(result.sums.unfreeze),
    settle: formatValue(result.sums.settle),
    transferOut: formatValue(result.sums.transferOut),
  })
})

/**
 * 无法判定的原因。顺序与纯函数的判定顺序一致：账户缺失 → 金额不可解析
 * → 分页未取全 → 历史区间。数字仍然渲染，只是不下结论。
 */
const conservationReason = computed<string>(() => {
  const result = props.conservation
  if (!result || result.status !== 'UNVERIFIABLE') return ''
  if (result.accountFrozen === null) return t('common.freezeRecon.accountMissing')
  if (result.invalidCount > 0) return t('common.freezeRecon.invalidNote', { count: result.invalidCount })
  if (result.reason === 'PARTIAL') {
    return t('common.freezeRecon.partialNote', {
      taken: result.fetchedCount,
      expected: result.expectedCount,
    })
  }
  if (result.reason === 'HISTORY') return t('common.freezeRecon.historyNote', { count: result.historyCount })
  return ''
})

/** 空账但和账户一致：必须显式说「没有冻结流水」，不能让 0 = 0 看起来像核过 */
const conservationEmptyNote = computed<string>(() => {
  const result = props.conservation
  return result && result.status === 'MATCHED' && result.auditedCount === 0
    ? t('common.freezeRecon.emptyNote')
    : ''
})

// ==================== L3 呈现 ====================

/** 分类徽标：EQUATION_GAP 时按差额方向给更具体的词，其余直接用既有状态词 */
const orderBadgeText = computed<string>(() => {
  const result = props.orderFreeze
  if (!result) return t(FREEZE_STATUS_KEYS.UNVERIFIABLE)
  if (result.kind === 'DOC_OVERSTATED') return t('common.freezeRecon.badgeDocOverstated')
  if (result.kind === 'ORPHAN_FROZEN') return t('common.freezeRecon.badgeOrphanFrozen')
  return t(FREEZE_STATUS_KEYS[result.status])
})

/** 原因列表：已分类时给出来源，无法判定时逐条摊开缺什么 */
const orderCauses = computed<string[]>(() => {
  const result = props.orderFreeze
  if (!result) return []
  const list: string[] = []

  if (result.status === 'MATCHED') {
    list.push(t('common.freezeRecon.matchedNote'))
    return list
  }
  if (result.status === 'EQUATION_GAP') {
    if (result.kind === 'DOC_OVERSTATED') list.push(t('common.freezeRecon.docOverstatedCause'))
    if (result.kind === 'ORPHAN_FROZEN') list.push(t('common.freezeRecon.orphanFrozenCause'))
    return list
  }

  if (result.accountFrozen === null) list.push(t('common.freezeRecon.accountMissing'))
  if (!result.ordersComplete) {
    list.push(t('common.freezeRecon.ordersPartial', {
      taken: result.buyOrderCount,
      expected: result.ordersExpected,
    }))
  }
  if (!result.matchesComplete) {
    list.push(t('common.freezeRecon.matchesPartial', {
      taken: result.matchCount,
      expected: result.matchesExpected,
    }))
  }
  if (result.orphanMatchCount > 0) {
    list.push(t('common.freezeRecon.orphanMatches', { count: result.orphanMatchCount }))
  }
  // 待审项取不全 / 无法精确归属：P 与 D 已置 null，这里必须说明是哪一种
  if (!result.pendingComplete) {
    list.push(t('common.freezeRecon.pendingPartial', {
      taken: result.pendingTradeCount,
      expected: result.pendingExpected,
    }))
  } else if (result.pendingUnsettled === null) {
    list.push(t('common.freezeRecon.pendingInvalid'))
  }
  if (result.missingFrozenOrderNos.length > 0) {
    list.push(t('common.freezeRecon.missingFrozen', { orders: result.missingFrozenOrderNos.join(', ') }))
  }
  if (result.incompleteOrderNos.length > 0) {
    list.push(t('common.freezeRecon.incompleteDetail', { orders: result.incompleteOrderNos.join(', ') }))
  }
  return list
})

/** 历史注记独立于分类：历史窗口内一律不判定，必须说明原因 */
const orderHistoryNote = computed<string>(() => {
  const result = props.orderFreeze
  return result && result.historyCount > 0
    ? t('common.freezeRecon.orderHistoryNote', { count: result.historyCount })
    : ''
})

/**
 * 僵尸单提示：历史上存在「完全匹配但关联成交已驳回」的挂单时无法在不回写的前提下
 * 可靠枚举，只能让人工逐单核对；本提示只在存在历史窗口时出现。
 */
const legacyZombieNote = computed<string>(() => {
  const result = props.orderFreeze
  return result && result.historyCount > 0
    ? t('common.freezeRecon.legacyZombieNote')
    : ''
})

interface LineRow {
  key: number
  orderNo: string
  frozenAmount: string
  settled: string
  refund: string
  remaining: string
  pending: string
  note: string
  negative: boolean
}

/** 逐单明细：remaining 为负时原样显示并标红，不 clamp、不用别的单摊平 */
const lineRows = computed<LineRow[]>(() => (props.orderFreeze?.lines ?? []).map((line: OrderFreezeLine) => {
  let note = t('common.freezeRecon.lineOk')
  if (line.detailIncomplete) note = t('common.freezeRecon.lineIncomplete')
  else if (line.legacy) note = t('common.freezeRecon.lineLegacy')
  else if (line.status === 3) note = t('common.freezeRecon.lineCancelled')
  else if (line.overReleased) note = t('common.freezeRecon.lineOverReleased')

  return {
    key: line.orderId,
    orderNo: line.orderNo,
    frozenAmount: formatValue(line.frozenAmount),
    settled: formatValue(line.settled),
    refund: formatValue(line.refund),
    remaining: formatValue(line.remaining),
    pending: formatValue(line.pending),
    note,
    negative: line.remaining !== null && line.remaining < 0,
  }
}))

/** 卖单排除数 / 超额释放数（null 结果时按 0 处理，不渲染该行） */
const excludedSellCount = computed(() => props.orderFreeze?.excludedSellCount ?? 0)
const overReleasedCount = computed(() => props.orderFreeze?.overReleasedCount ?? 0)
</script>

<template>
  <div class="freeze-recon" data-testid="freeze-recon">
    <!-- L2：账户冻结 vs 冻结类流水求和 -->
    <section class="freeze-recon__block" data-testid="freeze-conservation">
      <div class="freeze-recon__head">
        <span class="freeze-recon__title">{{ t('common.freezeRecon.conservationTitle') }}</span>
        <el-tag
          :type="freezeReconTagType(conservation?.status ?? 'UNVERIFIABLE')"
          data-testid="freeze-conservation-status"
        >
          {{ t(FREEZE_STATUS_KEYS[conservation?.status ?? 'UNVERIFIABLE']) }}
        </el-tag>
        <span v-if="conservationReason" class="freeze-recon__reason">{{ conservationReason }}</span>
      </div>

      <template v-if="conservation">
        <p class="freeze-recon__formula">{{ t('common.freezeRecon.sumsFormula') }}</p>
        <p class="freeze-recon__sums" data-testid="freeze-conservation-sums">{{ sumsText }}</p>

        <!-- 三值常显：账户 / 流水合计 / 差额（差额 0 也显示 0.00） -->
        <div class="freeze-recon__values">
          <div class="freeze-recon__value">
            <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelAccount') }}</span>
            <span class="freeze-recon__value-num" data-testid="freeze-conservation-account">
              {{ formatValue(conservation.accountFrozen) }}
            </span>
          </div>
          <div class="freeze-recon__value">
            <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelComputed') }}</span>
            <span class="freeze-recon__value-num" data-testid="freeze-conservation-computed">
              {{ formatValue(conservation.computedFrozen) }}
            </span>
          </div>
          <div class="freeze-recon__value">
            <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelResidual') }}</span>
            <span
              class="freeze-recon__value-num"
              :class="{ 'freeze-recon__value-num--gap': conservation.residual !== null && conservation.residual !== 0 }"
              data-testid="freeze-conservation-residual"
            >{{ formatSigned(conservation.residual) }}</span>
          </div>
        </div>

        <p v-if="conservationEmptyNote" class="freeze-recon__note">{{ conservationEmptyNote }}</p>
      </template>
      <!-- 取数失败：只说「取不到」，不伪造 0，也不影响账户 / 流水 / L1 -->
      <p v-else class="freeze-recon__note" data-testid="freeze-conservation-failed">
        {{ t('common.freezeRecon.fetchFailed') }}
      </p>
    </section>

    <!-- L3：账户冻结 vs 买入挂单剩余冻结 -->
    <section class="freeze-recon__block" data-testid="freeze-order">
      <div class="freeze-recon__head">
        <span class="freeze-recon__title">{{ t('common.freezeRecon.orderTitle') }}</span>
        <el-tag
          :type="freezeReconTagType(orderFreeze?.status ?? 'UNVERIFIABLE', orderFreeze?.kind ?? null)"
          data-testid="freeze-order-status"
        >
          {{ orderBadgeText }}
        </el-tag>
      </div>

      <template v-if="orderFreeze">
        <div class="freeze-recon__values">
          <div class="freeze-recon__value">
            <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelAccount') }}</span>
            <span class="freeze-recon__value-num" data-testid="freeze-order-account">
              {{ formatValue(orderFreeze.accountFrozen) }}
            </span>
          </div>
          <div class="freeze-recon__value">
            <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelSettled') }}</span>
            <span class="freeze-recon__value-num" data-testid="freeze-order-settled">
              {{ formatValue(orderFreeze.settledAmount) }}
            </span>
          </div>
          <div class="freeze-recon__value">
            <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelRemainingTotal') }}</span>
            <span class="freeze-recon__value-num" data-testid="freeze-order-remaining-total">
              {{ formatValue(orderFreeze.remainingTotal) }}
            </span>
          </div>
          <div class="freeze-recon__value">
            <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelPending') }}</span>
            <span class="freeze-recon__value-num" data-testid="freeze-order-pending">
              {{ formatValue(orderFreeze.pendingUnsettled) }}
            </span>
          </div>
          <div class="freeze-recon__value">
            <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelDocument') }}</span>
            <span class="freeze-recon__value-num" data-testid="freeze-order-document">
              {{ formatValue(orderFreeze.documentFrozen) }}
            </span>
          </div>
          <div class="freeze-recon__value">
            <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelResidual') }}</span>
            <span
              class="freeze-recon__value-num"
              :class="{ 'freeze-recon__value-num--gap': orderFreeze.residual !== null && orderFreeze.residual !== 0 }"
              data-testid="freeze-order-residual"
            >{{ formatSigned(orderFreeze.residual) }}</span>
          </div>
        </div>

        <!-- 口径说明：frozenAmount 建单后不递减，所以必须减已结算额（公式实现只在 util 里） -->
        <p class="freeze-recon__formula">{{ t('common.freezeRecon.settledFormula') }}</p>
        <!-- 待审项：D 只按 R+P 汇总一次，P 单独一行，不在这里再加一次 documentFrozen -->
        <p class="freeze-recon__formula" data-testid="freeze-pending-formula">
          {{ t('common.freezeRecon.pendingFormula') }}
        </p>
        <p class="freeze-recon__note" data-testid="freeze-pending-column-note">
          {{ t('common.freezeRecon.colPendingNote') }}
        </p>

        <p v-if="excludedSellCount > 0" class="freeze-recon__note">
          {{ t('common.freezeRecon.excludedSell', { count: excludedSellCount }) }}
        </p>
        <p v-if="orderHistoryNote" class="freeze-recon__note">{{ orderHistoryNote }}</p>
        <p v-if="legacyZombieNote" class="freeze-recon__note" data-testid="freeze-legacy-zombie">
          {{ legacyZombieNote }}
        </p>

        <el-table v-if="lineRows.length" :data="lineRows" class="freeze-recon__table" size="small">
          <el-table-column prop="orderNo" :label="t('common.freezeRecon.colOrderNo')" min-width="150" />
          <el-table-column prop="frozenAmount" :label="t('common.freezeRecon.colFrozenAmount')" min-width="110" />
          <el-table-column prop="settled" :label="t('common.freezeRecon.colSettled')" min-width="110" />
          <el-table-column prop="refund" :label="t('common.freezeRecon.colRefund')" min-width="110" />
          <el-table-column prop="remaining" :label="t('common.freezeRecon.colRemaining')" min-width="120">
            <template #default="{ row }">
              <span :class="{ 'freeze-recon__negative': row.negative }">{{ row.remaining }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="pending" :label="t('common.freezeRecon.colPending')" min-width="120" />
          <el-table-column prop="note" :label="t('common.freezeRecon.colLineNote')" min-width="200" />
        </el-table>

        <!-- 单笔负剩余必须单独计数，不能用净差额掩盖 -->
        <p v-if="overReleasedCount > 0" class="freeze-recon__over-released" data-testid="freeze-over-released">
          {{ t('common.freezeRecon.overReleased', { count: overReleasedCount }) }}
        </p>

        <ul v-if="orderCauses.length" class="freeze-recon__causes">
          <li v-for="cause in orderCauses" :key="cause">{{ cause }}</li>
        </ul>
      </template>
      <p v-else class="freeze-recon__note" data-testid="freeze-order-failed">
        {{ t('common.freezeRecon.fetchFailed') }}
      </p>
    </section>
  </div>
</template>

<style scoped>
.freeze-recon {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  padding: var(--space-3) var(--space-4) var(--space-4);
}

.freeze-recon__block {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding: var(--space-3);
  background: var(--pen-ground);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-control);
}

.freeze-recon__head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-2);
  font-size: var(--fs-caption);
  color: var(--pen-muted);
}

.freeze-recon__title {
  font-weight: 500;
  color: var(--pen-text);
}

.freeze-recon__reason {
  color: var(--pen-faint);
}

.freeze-recon__formula,
.freeze-recon__sums,
.freeze-recon__note,
.freeze-recon__over-released {
  margin: 0;
  font-size: var(--fs-caption);
  line-height: 1.6;
  color: var(--pen-muted);
}

.freeze-recon__sums {
  font-variant-numeric: tabular-nums;
}

.freeze-recon__values {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-5);
}

.freeze-recon__value {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.freeze-recon__value-label {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.freeze-recon__value-num {
  font-size: var(--fs-body);
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  color: var(--pen-text);
}

/* 差额非 0：与「已平」区分开，但不用全屏红 */
.freeze-recon__value-num--gap {
  color: var(--pen-warning);
}

.freeze-recon__negative {
  color: var(--pen-danger);
  font-weight: 600;
}

.freeze-recon__over-released {
  color: var(--pen-danger);
  font-weight: 600;
}

.freeze-recon__causes {
  margin: 0;
  padding-left: var(--space-4);
  font-size: var(--fs-caption);
  line-height: 1.6;
  color: var(--pen-faint);
}

.freeze-recon__table {
  width: 100%;
}
</style>
