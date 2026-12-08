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
 *
 * 【三态，不是两态】
 *   每块只有三种状态：取数中 / 已出结论 / 取数失败。`result === null` 同时是
 *   「尚未加载」的初值，单看它无法区分后两者——`loading` 为真时一律渲染 `—`
 *   （§6.3.2），只有加载结束后仍为 null 才是「该口径取数失败」。
 *
 * 【口径说明默认收起】
 *   健康态（MATCHED）把公式与口径文字收进 el-collapse（沿用 EmissionComposition
 *   的既有交互），有差额 / 无法判定时自动展开——那时它就是判定依据。
 * ==============================================================================
 */
import { computed, ref, watch } from 'vue'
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
  /**
   * L2：账户冻结 vs 8/9/10/11 求和。
   *
   * <p>null 有两种含义，必须由 {@link loading} 区分：取数中（尚未加载）与取数失败。
   * 把「尚未加载」渲染成「取数失败」是把加载态误报成错误态（§6.3.2）。
   */
  conservation: FreezeConservationResult | null
  /** L3：账户冻结 vs 买入挂单剩余冻结；null 的两种含义同上 */
  orderFreeze: OrderFreezeRecon | null
  /** 数值单位文案，如「碳币」 */
  unit?: string
  /** 小数位：碳币 2 位 */
  fractionDigits?: number
  /** 取数中：此时 null 只表示「尚未加载」，不是「该口径取数失败」 */
  loading?: boolean
}>()

const { t } = useI18n()

const digits = computed(() => props.fractionDigits ?? 2)

/** 缺值占位：`—` 是「没取到 / 还没加载」，与 0 严格区分 */
const NO_DATA = '—'

const isLoading = computed(() => props.loading === true)

/**
 * 单块的三态：加载中 / 已出结论 / 取数失败。
 *
 * <p>`result === null` 本身不足以区分后两者——它同时是「尚未加载」的初值。
 * 因此先看 loading：加载中一律渲染 `—`（§6.3.2 对加载态的规定，刷新时也不展示旧快照）；
 * 加载结束后，null 才是「该口径取数失败」。
 */
type BlockState = 'loading' | 'ready' | 'failed'
const blockState = (result: unknown): BlockState => {
  if (isLoading.value) return 'loading'
  return result ? 'ready' : 'failed'
}
const conservationState = computed(() => blockState(props.conservation))
const orderFreezeState = computed(() => blockState(props.orderFreeze))

/** 口径说明默认收起：健康态不常驻整段灰字，需要时再展开（沿用 el-collapse 既有交互） */
const BASIS = 'basis'
const DETAIL = 'detail'
const conservationOpen = ref<string[]>([])
const orderOpen = ref<string[]>([])
const detailOpen = ref<string[]>([])

/**
 * 何时需要把说明/明细摊开。
 *
 * <p>不是「不一致才展开」——`≈`（数字对得上但不可认证）也不需要展开：
 * 数字已经自洽，读者不需要在这一眼去读历史口径的解释。
 * 只有<b>真的说不清</b>时才摊开：有差额（≠）、或者连差额都算不出（`?`/取数失败）。
 * 那时说明就是判定依据，藏起来等于让人只看结论不看理由。</p>
 */
const needsExplanation = (status: string | undefined, residual: number | null) => {
  if (!status) return true // 取数失败
  if (status === 'EQUATION_GAP') return true
  if (status === 'MATCHED') return false
  return residual === null || residual !== 0 // UNVERIFIABLE：≈ 收起，? 展开
}

watch(
  () => needsExplanation(props.conservation?.status, props.conservation?.residual ?? null),
  (needs) => {
    conservationOpen.value = needs ? [BASIS] : []
  },
  { immediate: true },
)
watch(
  () => needsExplanation(props.orderFreeze?.status, props.orderFreeze?.residual ?? null),
  (needs) => {
    orderOpen.value = needs ? [BASIS] : []
    detailOpen.value = needs ? [DETAIL] : []
  },
  { immediate: true },
)

/** 缺值一律「—」：`—` 是「没取到」，与 0 严格区分 */
function formatValue(value: number | null): string {
  return value === null || value === undefined ? '—' : formatNumber(value, '—', digits.value)
}

/* ==================== 等式运算符（结论由布局承载） ==================== */

/**
 * 等式运算符与语气。
 *
 * <p><b>为什么用符号而不是一句话</b>：此前每个块都要一段文字解释
 * 「两条口径是否一致」，用户要读完才知道结论。等式布局把结论压进
 * `=` / `≠` 两个字符里——左边是账户事实，右边是来源构成，
 * 中间一眼可见对没对上；差额数字紧跟在等式右侧，说明差多少。</p>
 *
 * <p>四态：一致 `=`（绿）、有差额 `≠`（告警）、数字对得上但不可认证 `≈`（灰）、
 * 无法比较 `?`（灰）。</p>
 *
 * <p><b>为什么需要 `≈`</b>：历史窗口内的数据不参与判定，但两边金额可能完全相等。
 * 这时既不能说 `=`（没核过），也不该说 `?`（看起来像算错了）。`≈` 表达的正是
 * 「数字对得上，但这一笔不能盖章认证」——比补一段解释更省读者的力。
 * 只有「差额非 0 且无法判定」才落到 `?`：那时确实说不清差在哪。</p>
 */
type EqTone = 'ok' | 'gap' | 'approx' | 'unknown' | 'loading'

const eqView = (status: string | undefined, residual: number | null) => {
  if (isLoading.value) return { operator: '—', tone: 'loading' as EqTone }
  if (!status) return { operator: '—', tone: 'loading' as EqTone }
  if (status === 'MATCHED') return { operator: '=', tone: 'ok' as EqTone }
  if (status === 'EQUATION_GAP') return { operator: '≠', tone: 'gap' as EqTone }
  if (residual !== null && residual === 0) return { operator: '≈', tone: 'approx' as EqTone }
  return { operator: '?', tone: 'unknown' as EqTone }
}

/** L2：账户冻结 vs 冻结记录合计 */
const conservationHasGap = computed(
  () => (props.conservation?.residual ?? null) !== null && props.conservation?.residual !== 0,
)
const conservationEq = computed(
  () => eqView(props.conservation?.status, props.conservation?.residual ?? null),
)
const conservationOperator = computed(() => conservationEq.value.operator)
const conservationOpTone = computed(() => conservationEq.value.tone)

/** L3：账户冻结 vs 挂单算出合计 */
const orderHasGap = computed(
  () => (props.orderFreeze?.residual ?? null) !== null && props.orderFreeze?.residual !== 0,
)
const orderEq = computed(() => eqView(props.orderFreeze?.status, props.orderFreeze?.residual ?? null))
const orderOperator = computed(() => orderEq.value.operator)
const orderOpTone = computed(() => orderEq.value.tone)

/**
 * 空账态：账户与单据两侧都是 0，且差额为 0。
 *
 * <p>此时 `0 ≈ (0 + 0 = 0)` 是一段没有信息量的等式——三个 0 之间的关系不需要读者去数。
 * 整块收敛成一行。判据用<b>金额</b>而不是「有没有挂单」：历史挂单可能还剩 0 冻结，
 * 那也仍然是「没有冻结」，不该因为挂单条数不为 0 就把等式摆出来。
 * 逐单明细仍在下方折叠区，需要核对的读者照样能展开。</p>
 */
const orderIsEmpty = computed(() => {
  const result = props.orderFreeze
  if (!result) return false
  if (result.residual === null || result.residual !== 0) return false
  return result.accountFrozen === 0 && result.documentFrozen === 0
})

/**
 * 整个面板都是空的：两笔账的金额与差额全是 0。
 *
 * <p>此时两个小节各自说一遍「没有冻结」是把同一件事说两遍。
 * 读者只需要一句「没有冻结，不用核对」，以及（可选）逐单明细备查。</p>
 */
const wholeEmpty = computed(() => {
  if (conservationState.value !== 'ready' || orderFreezeState.value !== 'ready') return false
  if (!conservationIsEmpty.value || !orderIsEmpty.value) return false
  // 有异常计数时不能合并——那是有内容要说，不是空
  return overReleasedCount.value === 0
})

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

/**
 * L2 徽标：与运算符同一套语言。加载中不给结论（「无法判定」本身也是一个结论）；
 * 取数失败仍显示「无法判定」；`≈`（数字相符但历史区间不参与认证）用更准确的词，
 * 不让徽标与运算符互相矛盾。
 */
const conservationBadgeText = computed<string>(() => {
  if (conservationState.value === 'loading') return NO_DATA
  if (conservationOperator.value === '≈') return t('common.freezeRecon.badgeApprox')
  return t(FREEZE_STATUS_KEYS[props.conservation?.status ?? 'UNVERIFIABLE'])
})

/** L2 徽标语气：加载中走中性 info，不要提前给「无法判定」的灰 */
const conservationBadgeType = computed(() => (
  conservationState.value === 'ready'
    ? freezeReconTagType(props.conservation?.status ?? 'UNVERIFIABLE')
    : 'info'
))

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

/**
 * L2 空账态：没有一笔冻结流水、账户冻结也是 0。
 *
 * <p>`0 = 0` 加一句「两者一致」是自证同义反复——等式已经把结论说完了。
 * 收敛成一行，与 L3 的空态同构。</p>
 */
const conservationIsEmpty = computed(() => {
  const result = props.conservation
  if (!result) return false
  if (result.residual === null || result.residual !== 0) return false
  return result.accountFrozen === 0 && result.computedFrozen === 0
})

// ==================== L3 呈现 ====================

/**
 * 分类徽标：加载中不给结论；EQUATION_GAP 时按差额方向给更具体的词，其余直接用既有状态词。
 *
 * <p>与运算符保持同一套语言：`≈`（数字相符但不参与认证）时徽标不能还写「无法判定」——
 * 那是同一个结论说成两句互相矛盾的话。</p>
 */
const orderBadgeText = computed<string>(() => {
  if (orderFreezeState.value === 'loading') return NO_DATA
  const result = props.orderFreeze
  if (!result) return t(FREEZE_STATUS_KEYS.UNVERIFIABLE)
  if (result.kind === 'DOC_OVERSTATED') return t('common.freezeRecon.badgeDocOverstated')
  if (result.kind === 'ORPHAN_FROZEN') return t('common.freezeRecon.badgeOrphanFrozen')
  if (orderOperator.value === '≈') return t('common.freezeRecon.badgeApprox')
  return t(FREEZE_STATUS_KEYS[result.status])
})

/** L3 徽标语气：加载中中性，不预支「无法判定」的灰 */
const orderBadgeType = computed(() => (
  orderFreezeState.value === 'ready'
    ? freezeReconTagType(props.orderFreeze?.status ?? 'UNVERIFIABLE', props.orderFreeze?.kind ?? null)
    : 'info'
))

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
    <!--
      整块空账：两笔账的金额都是 0 且差额都是 0。
      此时「第一笔 / 第二笔」两个小节各说一句「没有冻结」，等于把同一件事说两遍，
      而读者真正需要知道的只有一句：没有冻结，不用核对。所以整体收敛成一行。
    -->
    <div v-if="wholeEmpty" class="freeze-recon__empty-line" data-testid="freeze-recon-empty">
      <span class="freeze-recon__eq-label">{{ t('common.freezeRecon.labelAccount') }}</span>
      <span class="freeze-recon__eq-num" data-testid="freeze-recon-empty-amount">
        {{ formatValue(conservation?.accountFrozen ?? null) }}
      </span>
      <span v-if="unit" class="freeze-recon__unit">{{ unit }}</span>
      <span class="freeze-recon__empty-sep">·</span>
      <span class="freeze-recon__empty-text">{{ t('common.freezeRecon.panelEmptyNote') }}</span>
      <el-collapse v-if="lineRows.length" v-model="detailOpen" class="freeze-recon__basis freeze-recon__basis--inline">
        <el-collapse-item
          :title="t('common.freezeRecon.detailTitle', { count: lineRows.length })"
          :name="DETAIL"
          data-testid="freeze-order-detail"
        >
          <el-table :data="lineRows" class="freeze-recon__table" size="small">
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
        </el-collapse-item>
      </el-collapse>
    </div>

    <template v-else>
    <!-- L2：账户冻结 vs 冻结类流水求和 -->
    <section class="freeze-recon__block" data-testid="freeze-conservation">
      <div class="freeze-recon__head">
        <span class="freeze-recon__title">{{ t('common.freezeRecon.conservationTitle') }}</span>
        <span v-if="unit" class="freeze-recon__unit" data-testid="freeze-conservation-unit">{{ unit }}</span>
        <el-tag :type="conservationBadgeType" data-testid="freeze-conservation-status">
          {{ conservationBadgeText }}
        </el-tag>
        <span v-if="conservationReason" class="freeze-recon__reason">{{ conservationReason }}</span>
      </div>

      <template v-if="conservationState === 'ready'">
        <!-- 空账态：0 = 0 已把结论说完，不再补一句同义反复的说明 -->
        <div v-if="conservationIsEmpty" class="freeze-recon__empty" data-testid="freeze-conservation-empty">
          <span class="freeze-recon__eq-label">{{ t('common.freezeRecon.labelAccount') }}</span>
          <span class="freeze-recon__eq-num">{{ formatValue(conservation?.accountFrozen ?? null) }}</span>
          <span class="freeze-recon__empty-sep">·</span>
          <span class="freeze-recon__empty-text">{{ t('common.freezeRecon.conservationEmptyNote') }}</span>
        </div>

        <!--
          等式布局：账户冻结 【= 或 ≠】 冻结记录合计 = 差额
          结论由运算符与颜色承载，不再靠一段话解释「两条口径是否一致」。
        -->
        <template v-else>
          <div class="freeze-recon__equation" data-testid="freeze-conservation-equation">
            <div class="freeze-recon__eq-side">
              <span class="freeze-recon__eq-label">{{ t('common.freezeRecon.labelAccount') }}</span>
              <span class="freeze-recon__eq-num" data-testid="freeze-conservation-account">
                {{ formatValue(conservation?.accountFrozen ?? null) }}
              </span>
            </div>

            <span
              class="freeze-recon__eq-op"
              :class="`freeze-recon__eq-op--${conservationOpTone}`"
              data-testid="freeze-conservation-operator"
              :aria-label="conservationBadgeText"
            >{{ conservationOperator }}</span>

            <div class="freeze-recon__eq-side">
              <span class="freeze-recon__eq-label">{{ t('common.freezeRecon.labelComputed') }}</span>
              <span class="freeze-recon__eq-num" data-testid="freeze-conservation-computed">
                {{ formatValue(conservation?.computedFrozen ?? null) }}
              </span>
            </div>

            <div class="freeze-recon__eq-delta">
              <span class="freeze-recon__eq-label">{{ t('common.freezeRecon.labelResidual') }}</span>
              <span
                class="freeze-recon__eq-num"
                :class="{ 'freeze-recon__eq-num--gap': conservationHasGap }"
                data-testid="freeze-conservation-residual"
              >{{ formatSigned(conservation?.residual ?? null) }}</span>
            </div>
          </div>
        </template>

        <!-- 口径说明：默认收起（健康态不常驻整段灰字），有差额/无法判定时自动展开 -->
        <el-collapse v-model="conservationOpen" class="freeze-recon__basis">
          <el-collapse-item
            :title="t('common.recon.colNote')"
            :name="BASIS"
            data-testid="freeze-conservation-explanation"
          >
            <p class="freeze-recon__formula">{{ t('common.freezeRecon.sumsFormula') }}</p>
            <p class="freeze-recon__sums" data-testid="freeze-conservation-sums">{{ sumsText }}</p>
          </el-collapse-item>
        </el-collapse>
      </template>
      <!-- 取数中：null 只是「尚未加载」，统一渲染 —（§6.3.2），不是取数失败 -->
      <div v-else-if="conservationState === 'loading'" class="freeze-recon__values">
        <div class="freeze-recon__value">
          <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelAccount') }}</span>
          <span class="freeze-recon__value-num" data-testid="freeze-conservation-account">{{ NO_DATA }}</span>
        </div>
        <div class="freeze-recon__value">
          <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelComputed') }}</span>
          <span class="freeze-recon__value-num" data-testid="freeze-conservation-computed">{{ NO_DATA }}</span>
        </div>
        <div class="freeze-recon__value">
          <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelResidual') }}</span>
          <span class="freeze-recon__value-num" data-testid="freeze-conservation-residual">{{ NO_DATA }}</span>
        </div>
      </div>
      <!-- 取数失败：只说「取不到」，不伪造 0，也不影响账户 / 流水 / L1 -->
      <p v-else class="freeze-recon__note" data-testid="freeze-conservation-failed">
        {{ t('common.freezeRecon.fetchFailed') }}
      </p>
    </section>

    <!-- L3：账户冻结 vs 买入挂单剩余冻结 -->
    <section class="freeze-recon__block" data-testid="freeze-order">
      <div class="freeze-recon__head">
        <span class="freeze-recon__title">{{ t('common.freezeRecon.orderTitle') }}</span>
        <span v-if="unit" class="freeze-recon__unit" data-testid="freeze-order-unit">{{ unit }}</span>
        <el-tag :type="orderBadgeType" data-testid="freeze-order-status">
          {{ orderBadgeText }}
        </el-tag>
      </div>

      <template v-if="orderFreezeState === 'ready'">
        <!--
          空账态：没有任何挂单/成交/待审/历史时，`0 = (0 + 0 = 0)` 不含信息量。
          整块收敛成一行，读者不必去数三个 0 之间的关系。
        -->
        <div v-if="orderIsEmpty" class="freeze-recon__empty" data-testid="freeze-order-empty">
          <span class="freeze-recon__eq-label">{{ t('common.freezeRecon.labelAccount') }}</span>
          <span class="freeze-recon__eq-num">{{ formatValue(orderFreeze?.accountFrozen ?? null) }}</span>
          <span class="freeze-recon__empty-sep">·</span>
          <span class="freeze-recon__empty-text">{{ t('common.freezeRecon.orderEmptyNote') }}</span>
        </div>

        <!--
          等式布局：账户冻结 【= 或 ≠】 (挂单仍锁定 + 待审未扣划) = 挂单算出合计
          左侧是账户事实，右侧是挂单侧的构成，中间用运算符给结论。
          「已结算额」不再单列一格——它是中间量，用户关心的是还锁着多少。
        -->
        <template v-else>
          <div class="freeze-recon__equation freeze-recon__equation--order" data-testid="freeze-order-equation">
            <div class="freeze-recon__eq-side">
              <span class="freeze-recon__eq-label">{{ t('common.freezeRecon.labelAccount') }}</span>
              <span class="freeze-recon__eq-num" data-testid="freeze-order-account">
                {{ formatValue(orderFreeze?.accountFrozen ?? null) }}
              </span>
            </div>

            <span
              class="freeze-recon__eq-op"
              :class="`freeze-recon__eq-op--${orderOpTone}`"
              data-testid="freeze-order-operator"
              :aria-label="orderBadgeText"
            >{{ orderOperator }}</span>

            <div class="freeze-recon__eq-group">
              <div class="freeze-recon__eq-side">
                <span class="freeze-recon__eq-label">{{ t('common.freezeRecon.labelRemainingTotal') }}</span>
                <span class="freeze-recon__eq-num" data-testid="freeze-order-remaining-total">
                  {{ formatValue(orderFreeze?.remainingTotal ?? null) }}
                </span>
              </div>
              <span class="freeze-recon__eq-plus">+</span>
              <div class="freeze-recon__eq-side">
                <span class="freeze-recon__eq-label">{{ t('common.freezeRecon.labelPending') }}</span>
                <span class="freeze-recon__eq-num" data-testid="freeze-order-pending">
                  {{ formatValue(orderFreeze?.pendingUnsettled ?? null) }}
                </span>
              </div>
              <span class="freeze-recon__eq-plus">=</span>
              <div class="freeze-recon__eq-side">
                <span class="freeze-recon__eq-label">{{ t('common.freezeRecon.labelDocument') }}</span>
                <span class="freeze-recon__eq-num" data-testid="freeze-order-document">
                  {{ formatValue(orderFreeze?.documentFrozen ?? null) }}
                </span>
              </div>
            </div>

            <div class="freeze-recon__eq-delta">
              <span class="freeze-recon__eq-label">{{ t('common.freezeRecon.labelResidual') }}</span>
              <span
                class="freeze-recon__eq-num"
                :class="{ 'freeze-recon__eq-num--gap': orderHasGap }"
                data-testid="freeze-order-residual"
              >{{ formatSigned(orderFreeze?.residual ?? null) }}</span>
            </div>
          </div>

          <!-- 已结算额是构成挂单算出的中间量，收进说明里而不是占一格 -->
          <p class="freeze-recon__meta" data-testid="freeze-order-settled">
            {{ t('common.freezeRecon.settledMeta', { amount: formatValue(orderFreeze?.settledAmount ?? null) }) }}
          </p>
        </template>

        <!-- 单笔负剩余必须单独计数，不能用净差额掩盖（异常计数不折叠） -->
        <p v-if="overReleasedCount > 0" class="freeze-recon__over-released" data-testid="freeze-over-released">
          {{ t('common.freezeRecon.overReleased', { count: overReleasedCount }) }}
        </p>

        <!-- 逐单明细：默认收起。异常时（有差额/无法判定）自动展开，那时它就是证据 -->
        <el-collapse v-if="lineRows.length" v-model="detailOpen" class="freeze-recon__basis">
          <el-collapse-item
            :title="t('common.freezeRecon.detailTitle', { count: lineRows.length })"
            :name="DETAIL"
            data-testid="freeze-order-detail"
          >
            <el-table :data="lineRows" class="freeze-recon__table" size="small">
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
          </el-collapse-item>
        </el-collapse>

        <!--
          口径说明：默认收起，有差额/无法判定时自动展开（此时它就是判定依据）。
          历史注记与僵尸单提示也放在这里——它们是「为什么不下结论」的解释，
          健康态不该占版面；而不下结论时本折叠区自动展开，读者照样看得到。
        -->
        <el-collapse v-model="orderOpen" class="freeze-recon__basis">
          <el-collapse-item
            :title="t('common.recon.colNote')"
            :name="BASIS"
            data-testid="freeze-order-explanation"
          >
            <!-- 口径说明：frozenAmount 建单后不递减，所以必须减已结算额（公式实现只在 util 里） -->
            <p class="freeze-recon__formula">{{ t('common.freezeRecon.settledFormula') }}</p>
            <!-- 待审项：D 只按 R+P 汇总一次，P 单独一行，不在这里再加一次 documentFrozen -->
            <p class="freeze-recon__formula" data-testid="freeze-pending-formula">
              {{ t('common.freezeRecon.pendingFormula') }}
            </p>
            <p class="freeze-recon__note" data-testid="freeze-pending-column-note">
              {{ t('common.freezeRecon.colPendingNote') }}
            </p>
            <ul v-if="orderCauses.length" class="freeze-recon__causes">
              <li v-for="cause in orderCauses" :key="cause">{{ cause }}</li>
            </ul>
            <p v-if="excludedSellCount > 0" class="freeze-recon__note">
              {{ t('common.freezeRecon.excludedSell', { count: excludedSellCount }) }}
            </p>
            <p v-if="orderHistoryNote" class="freeze-recon__note">{{ orderHistoryNote }}</p>
            <p v-if="legacyZombieNote" class="freeze-recon__note" data-testid="freeze-legacy-zombie">
              {{ legacyZombieNote }}
            </p>
          </el-collapse-item>
        </el-collapse>
      </template>
      <!-- 取数中：同 L2，null 只表示「尚未加载」 -->
      <div v-else-if="orderFreezeState === 'loading'" class="freeze-recon__values">
        <div class="freeze-recon__value">
          <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelAccount') }}</span>
          <span class="freeze-recon__value-num" data-testid="freeze-order-account">{{ NO_DATA }}</span>
        </div>
        <div class="freeze-recon__value">
          <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelSettled') }}</span>
          <span class="freeze-recon__value-num" data-testid="freeze-order-settled">{{ NO_DATA }}</span>
        </div>
        <div class="freeze-recon__value">
          <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelRemainingTotal') }}</span>
          <span class="freeze-recon__value-num" data-testid="freeze-order-remaining-total">{{ NO_DATA }}</span>
        </div>
        <div class="freeze-recon__value">
          <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelPending') }}</span>
          <span class="freeze-recon__value-num" data-testid="freeze-order-pending">{{ NO_DATA }}</span>
        </div>
        <div class="freeze-recon__value">
          <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelDocument') }}</span>
          <span class="freeze-recon__value-num" data-testid="freeze-order-document">{{ NO_DATA }}</span>
        </div>
        <div class="freeze-recon__value">
          <span class="freeze-recon__value-label">{{ t('common.freezeRecon.labelResidual') }}</span>
          <span class="freeze-recon__value-num" data-testid="freeze-order-residual">{{ NO_DATA }}</span>
        </div>
      </div>
      <p v-else class="freeze-recon__note" data-testid="freeze-order-failed">
        {{ t('common.freezeRecon.fetchFailed') }}
      </p>
    </section>
    </template>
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

/* 白话总述：与审计块视觉上分开，用提示条语气（同 PageHint）而非数据卡语气 */
.freeze-recon__plain {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding: var(--space-3);
  border: 1px solid var(--pen-note-bd);
  border-radius: var(--radius-card);
  background: var(--pen-note-bg);
  color: var(--pen-text);
  font-size: var(--fs-sub);
  line-height: 1.7;
}

.freeze-recon__plain-head {
  margin: 0;
  font-weight: 500;
}

.freeze-recon__plain-list {
  margin: 0;
  padding-left: 1.2em;
  color: var(--pen-muted);
}

.freeze-recon__plain-action {
  margin: 0;
  color: var(--pen-muted);
}

/* 空账态：一行说完，不再摆三个 0 的等式 */
.freeze-recon__empty {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: var(--space-2);
  padding: var(--space-1) 0;
}

/*
 * 整块空账的一行：与数据块同一张卡片底，但不分成两个小节。
 * 数值与标签同基线，中间用发丝点分隔，读起来是一句话而不是两个字段。
 */
.freeze-recon__empty-line {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: var(--space-2);
  padding: var(--space-3);
  background: var(--pen-ground);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-control);
}

.freeze-recon__basis--inline {
  flex-basis: 100%;
  margin-top: var(--space-1);
}

.freeze-recon__empty-sep {
  color: var(--pen-faint);
}

.freeze-recon__empty-text {
  font-size: var(--fs-caption);
  color: var(--pen-muted);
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

/* 块级单位：数值同一口径，只声明一次，弱化到标签语气 */
.freeze-recon__unit {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

/* 折叠的口径说明：去掉 Element 默认边框，贴合面板内嵌卡片的发丝线语气 */
.freeze-recon__basis {
  border: none;
}

.freeze-recon__basis :deep(.el-collapse-item__header) {
  height: 24px;
  line-height: 24px;
  font-size: var(--fs-caption);
  color: var(--pen-faint);
  background: transparent;
  border-bottom: none;
}

.freeze-recon__basis :deep(.el-collapse-item__wrap) {
  background: transparent;
  border-bottom: none;
}

.freeze-recon__basis :deep(.el-collapse-item__content) {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding-bottom: 0;
}

.freeze-recon__values {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-5);
}

/* ==================== 等式布局 ==================== */
/*
 * 「账户冻结 = 来源合计」用一行等号摆出来，结论靠符号与颜色，不靠解释文字。
 * 数值用 tabular-nums 对齐，让两组数字的位数差异不破坏视觉平衡。
 */
.freeze-recon__equation {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: var(--space-3);
  padding: var(--space-1) 0;
}

.freeze-recon__equation--order {
  /* 右侧构成更长（R + P = D），允许换行但保持运算符贴在同一行 */
  row-gap: var(--space-3);
}

.freeze-recon__eq-side {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.freeze-recon__eq-label {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
  white-space: nowrap;
}

.freeze-recon__eq-num {
  font-size: var(--fs-body);
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  color: var(--pen-text);
}

/* 差额非 0：只有这一格上色，等式本体保持中性，避免整块变红 */
.freeze-recon__eq-num--gap {
  color: var(--pen-warning);
}

/* 运算符：等式里唯一的语义承载物，字号放大以形成视觉锚点 */
.freeze-recon__eq-op {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 1.4em;
  padding: 0 2px 4px;
  font-size: calc(var(--fs-body) + 6px);
  font-weight: 700;
  line-height: 1;
  font-variant-numeric: tabular-nums;
}

.freeze-recon__eq-op--ok {
  color: var(--pen-success);
}

.freeze-recon__eq-op--gap {
  color: var(--pen-warning);
}

.freeze-recon__eq-op--unknown,
.freeze-recon__eq-op--loading {
  color: var(--pen-faint);
}

/* `≈`：数字对得上但不可认证。灰但不弱化到看不见——它是一个结论，不是缺失 */
.freeze-recon__eq-op--approx {
  color: var(--pen-muted);
}

/* 右侧构成组：R + P = D，组内运算符用中性灰，不抢主运算符 */
.freeze-recon__eq-group {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: var(--space-2);
}

.freeze-recon__eq-plus {
  padding-bottom: 2px;
  color: var(--pen-faint);
  font-size: var(--fs-body);
}

/* 差额紧跟等式右侧，用左边框轻微分隔，读作「结果」而非又一个来源。
 * 不用 margin-left:auto —— 那会把它推到卡片边缘，读者会当成并列的第四项。 */
.freeze-recon__eq-delta {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding-left: var(--space-3);
  border-left: 1px solid var(--pen-border);
}

.freeze-recon__meta {
  margin: 0;
  font-size: var(--fs-caption);
  color: var(--pen-faint);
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
