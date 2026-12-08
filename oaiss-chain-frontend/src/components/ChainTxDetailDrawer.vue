<script setup lang="ts">
/**
 * ==============================================================================
 * 【复用组件】：链上交易完整解码详情抽屉 (Chain Transaction Detail Drawer)
 * 【数据来源】：api/blockchain.ts -> getTransactionByHash(txHash)
 *   对应后端 GET /api/v1/blockchain/transactions/{txHash}
 * 【权限边界】：
 *   - 供 ADMIN 与 THIRD_PARTY 在 Blockchain.vue / ChainOps.vue 下钻消费；
 *   - 「去对账 (/admin/blockchain)」按钮严格仅对 ROLE.ADMIN 渲染，
 *     对 THIRD_PARTY 隐藏（避免触发路由守卫回跳，符合最小权限原则）。
 * 【数据诚信】：
 *   - Mock 模式（接口返回 null）或查无记录时诚实提示，不编造伪造数值；
 *   - 缺失字段统一渲染 `—`，不以 `0` 替代缺失；
 *   - 请求失败支持原地重试，并自带序号防护避免快速切换产生竞态覆盖。
 * ==============================================================================
 */
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { CopyDocument, Refresh } from '@element-plus/icons-vue'
import { getTransactionByHash } from '../api/blockchain'
import { ROLE } from '../config/menu'
import { useAppStore } from '../store'
import { formatChainTime } from '../utils/format'
import type {
  BlockchainTransactionResponse,
  BlockchainTxDetailResponse,
} from '../types'

const EMPTY = '—'

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    txHash: string | null | undefined
    /** 可选初始行摘要（用于抽屉打开瞬间展示标题/基础标识；完整详情仍实时拉取） */
    initialTx?: BlockchainTransactionResponse | null
    /** 是否显示「定位到交易列表」按钮（如从区块下钻弹窗打开时） */
    showLocateButton?: boolean
  }>(),
  {
    initialTx: null,
    showLocateButton: false,
  },
)

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  'view-block': [blockNumber: number]
  'locate-tx': [txHash: string]
}>()

const { t } = useI18n()
const router = useRouter()
const appStore = useAppStore()

const isAdmin = computed(() => appStore.role === ROLE.ADMIN)

const loading = ref(false)
const loadFailed = ref(false)
const detail = ref<BlockchainTxDetailResponse | null>(null)
let fetchSeq = 0

const activeTxHash = computed(() => (props.txHash || '').trim())

const drawerVisible = computed({
  get: () => props.modelValue,
  set: (val: boolean) => emit('update:modelValue', val),
})

const displayTx = computed<BlockchainTxDetailResponse | null>(() => {
  if (detail.value) return detail.value
  if (loading.value && props.initialTx) return props.initialTx
  return null
})

const hasRealDetail = computed(() => !loading.value && !loadFailed.value && detail.value !== null)
const isEmptyOrMock = computed(() => !loading.value && !loadFailed.value && detail.value === null)

const resolvedBusinessRef = computed(() => detail.value?.businessRef ?? null)

const resolvedBusinessType = computed<'REPORT' | 'TRADE' | null>(() => {
  const refType = resolvedBusinessRef.value?.entityType
  if (refType === 'REPORT' || refType === 'TRADE') return refType
  const rawType = displayTx.value?.businessType
  if (rawType === 'REPORT' || rawType === 'TRADE') return rawType
  return null
})

const resolvedBusinessNo = computed(() => {
  const refNo = resolvedBusinessRef.value?.businessNo
  if (refNo) return refNo
  return displayTx.value?.businessNo || null
})

/**
 * 本地记录的状态码 → 人话。
 *
 * <p>后端 `businessRef.dbStatus` 是原始状态码（交易 0-4 / 报告 0-5）。直接显示数字
 * 等于把解码工作丢给读者——「状态 2」看不出是已完成还是已取消。</p>
 */
const TRADE_STATUS_KEYS: Readonly<Record<number, string>> = {
  0: 'statusMeta.tradePending',
  1: 'statusMeta.tradeProcessing',
  2: 'statusMeta.tradeCompleted',
  3: 'statusMeta.tradeCancelled',
  4: 'statusMeta.tradeFailed',
}
const REPORT_STATUS_KEYS: Readonly<Record<number, string>> = {
  0: 'statusMeta.draft',
  1: 'statusMeta.submitted',
  2: 'statusMeta.underReview',
  3: 'statusMeta.approved',
  4: 'statusMeta.rejected',
  5: 'statusMeta.onChain',
}

const localStatusText = computed<string>(() => {
  const code = resolvedBusinessRef.value?.dbStatus
  if (code === null || code === undefined) return '—'
  const table = resolvedBusinessType.value === 'TRADE' ? TRADE_STATUS_KEYS : REPORT_STATUS_KEYS
  const key = table[Number(code)]
  return key ? t(key) : String(code)
})

const loadDetail = async () => {
  const hash = activeTxHash.value
  if (!props.modelValue || !hash) {
    detail.value = null
    loadFailed.value = false
    loading.value = false
    return
  }

  const seq = ++fetchSeq
  loading.value = true
  loadFailed.value = false
  detail.value = null

  try {
    const res = await getTransactionByHash(hash, { suppressErrorMessage: true })
    if (seq !== fetchSeq) return
    detail.value = res ?? null
  } catch {
    if (seq !== fetchSeq) return
    loadFailed.value = true
    detail.value = null
  } finally {
    if (seq === fetchSeq) {
      loading.value = false
    }
  }
}

watch(
  [() => props.modelValue, () => props.txHash],
  ([visible, hash]) => {
    if (visible && hash && hash.trim()) {
      void loadDetail()
    } else {
      fetchSeq++
      loading.value = false
      loadFailed.value = false
      detail.value = null
    }
  },
  { immediate: true },
)

const closeDrawer = () => {
  emit('update:modelValue', false)
}

const statusTagType = (status?: string) => {
  switch (status) {
    case 'VALID':
    case 'CONFIRMED':
      return 'success'
    case 'INVALID':
    case 'FAILED':
      return 'danger'
    case 'PENDING':
      return 'warning'
    default:
      return 'info'
  }
}

const statusText = (status?: string) => {
  switch (status) {
    case 'VALID':
      return t('blockchain.txStatusValidated')
    case 'INVALID':
      return t('blockchain.txStatusInvalid')
    case 'CONFIRMED':
      return t('blockchain.txStatusConfirmed')
    case 'PENDING':
      return t('blockchain.txStatusPending')
    case 'FAILED':
      return t('blockchain.txStatusFailed')
    default:
      return status || EMPTY
  }
}

const functionSemanticLabel = (tx: BlockchainTxDetailResponse | null): string => {
  if (!tx) return ''
  if (tx.function === 'CreateCarbonReportV2') return t('blockchain.fnReportV2')
  if (tx.function === 'CreateTradeRecord') return t('blockchain.fnTradeRecord')
  if (tx.chaincodeName === '_lifecycle' || tx.function === '_lifecycle') return t('blockchain.fnLifecycle')
  if (tx.typeName === 'CONFIG' || tx.type === 1) return t('blockchain.fnConfig')
  return ''
}

const formatEnvelopeType = (tx: BlockchainTxDetailResponse | null): string => {
  if (!tx) return EMPTY
  const hasTypeName = Boolean(tx.typeName)
  const hasTypeNum = tx.type !== null && tx.type !== undefined && tx.type !== ''
  if (hasTypeName && hasTypeNum) return `${tx.typeName} (${tx.type})`
  if (hasTypeName) return String(tx.typeName)
  if (hasTypeNum) return String(tx.type)
  return EMPTY
}

const formatValidationCode = (tx: BlockchainTxDetailResponse | null): string => {
  if (!tx) return EMPTY
  const hasCode = typeof tx.validationCode === 'number'
  const hasName = Boolean(tx.validationCodeName)
  if (hasCode && hasName) return `${tx.validationCode} (${tx.validationCodeName})`
  if (hasCode) return String(tx.validationCode)
  if (hasName) return String(tx.validationCodeName)
  return EMPTY
}

const formatChaincode = (tx: BlockchainTxDetailResponse | null): string => {
  if (!tx || !tx.chaincodeName) return EMPTY
  return tx.chaincodeVersion ? `${tx.chaincodeName} (${tx.chaincodeVersion})` : tx.chaincodeName
}

const formatResponse = (tx: BlockchainTxDetailResponse | null): string => {
  const resp = tx?.chaincodeResponse
  if (!resp || (resp.status === undefined && !resp.message)) return EMPTY
  const statusPart = typeof resp.status === 'number' ? String(resp.status) : EMPTY
  return resp.message ? `${statusPart} · ${resp.message}` : statusPart
}

const formatTimestamp = (value?: string): string => {
  if (!value) return EMPTY
  return formatChainTime(value) || EMPTY
}

const formatOrEmpty = (value: unknown): string => {
  if (value === null || value === undefined || value === '') return EMPTY
  return String(value)
}

const formatArgDisplay = (arg: string): string => {
  const trimmed = arg.trim()
  if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
    try {
      return JSON.stringify(JSON.parse(trimmed), null, 2)
    } catch {
      return arg
    }
  }
  return arg
}

const formatEntityType = (entityType?: string | null): string => {
  if (entityType === 'REPORT') return t('chainOps.reconEntityReport')
  if (entityType === 'TRADE') return t('chainOps.reconEntityTrade')
  return entityType || EMPTY
}

const copyTxHash = async (hash?: string | null) => {
  if (!hash) return
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(hash)
    }
    ElMessage.success(t('searchCenter.copySuccess'))
  } catch {
    // 浏览器剪贴板不可用时静默忽略
  }
}

const onViewBlock = () => {
  const bn = displayTx.value?.blockNumber
  if (typeof bn !== 'number') return
  closeDrawer()
  emit('view-block', bn)
}

const onLocateInTxs = () => {
  const hash = displayTx.value?.txHash || activeTxHash.value
  if (!hash) return
  closeDrawer()
  emit('locate-tx', hash)
}

const onGoSearch = () => {
  const businessNo = resolvedBusinessNo.value
  if (!businessNo) return
  const tab = resolvedBusinessType.value === 'TRADE' ? 'trades' : 'reports'
  closeDrawer()
  void router.push({
    path: '/search',
    query: { tab, keyword: businessNo },
  })
}

const onGoReconcile = () => {
  if (!isAdmin.value) return
  const entityType = resolvedBusinessType.value === 'TRADE' ? 'TRADE' : 'REPORT'
  const keyword = resolvedBusinessNo.value || activeTxHash.value || undefined
  closeDrawer()
  void router.push({
    path: '/admin/blockchain',
    query: {
      tab: 'reconciliation',
      entityType,
      ...(keyword ? { keyword } : {}),
    },
  })
}
</script>

<template>
  <el-drawer
    v-model="drawerVisible"
    :title="t('blockchain.txDetailTitle')"
    size="680px"
    destroy-on-close
    class="chain-tx-drawer"
    data-testid="chain-tx-detail-drawer"
  >
    <div v-loading="loading" class="tx-drawer__body">
      <!-- 错误重试态 -->
      <el-alert
        v-if="loadFailed"
        type="error"
        :closable="false"
        show-icon
        class="tx-drawer__alert"
        :title="t('blockchain.loadTxDetailFailed')"
        data-testid="tx-drawer-error"
      >
        <template #title>
          <span class="tx-drawer__alert-row">
            <span>{{ t('blockchain.loadTxDetailFailed') }}</span>
            <el-button
              size="small"
              :icon="Refresh"
              data-testid="tx-drawer-retry"
              @click="loadDetail"
            >
              {{ t('common.refresh') }}
            </el-button>
          </span>
        </template>
      </el-alert>

      <!-- Mock 模式或未在账本找到（诚实提示，不编造数据） -->
      <el-alert
        v-else-if="isEmptyOrMock"
        type="info"
        :closable="false"
        show-icon
        class="tx-drawer__alert"
        :title="t('blockchain.txNotFoundOrMock')"
        data-testid="tx-drawer-empty-or-mock"
      />

      <!-- 5 大详情区 -->
      <template v-if="hasRealDetail && displayTx">
        <!-- 顶部快捷联动条 -->
        <div class="tx-drawer__toolbar">
          <el-button
            v-if="typeof displayTx.blockNumber === 'number'"
            size="small"
            data-testid="tx-drawer-view-block"
            @click="onViewBlock"
          >
            {{ t('blockchain.btnViewBlock') }} (#{{ displayTx.blockNumber }})
          </el-button>
          <el-button
            v-if="showLocateButton"
            size="small"
            data-testid="tx-drawer-locate-tx"
            @click="onLocateInTxs"
          >
            {{ t('blockchain.btnLocateInTxs') }}
          </el-button>
          <el-button
            v-if="resolvedBusinessNo"
            size="small"
            data-testid="tx-drawer-go-search"
            @click="onGoSearch"
          >
            {{ t('blockchain.btnSearchBusiness') }}
          </el-button>
          <el-button
            v-if="isAdmin"
            size="small"
            type="primary"
            data-testid="tx-drawer-go-reconcile"
            @click="onGoReconcile"
          >
            {{ t('searchCenter.btnGoReconcile') }}
          </el-button>
        </div>

        <!-- 1. 基本信息（只留业务需要的四项） -->
        <section class="tx-section" data-testid="tx-section-basic">
          <h3 class="tx-section__title">{{ t('blockchain.txDetailBasicSection') }}</h3>
          <el-descriptions :column="2" border size="small" class="tx-desc">
            <el-descriptions-item :label="t('blockchain.fieldTxId')" :span="2">
              <div class="tx-hash-row">
                <code class="tx-mono">{{ displayTx.txId || displayTx.txHash || EMPTY }}</code>
                <el-button
                  v-if="displayTx.txHash || displayTx.txId"
                  link
                  size="small"
                  :icon="CopyDocument"
                  :aria-label="t('blockchain.fieldTxId')"
                  data-testid="tx-drawer-copy-hash"
                  @click="copyTxHash(displayTx.txId || displayTx.txHash)"
                />
              </div>
            </el-descriptions-item>
            <el-descriptions-item :label="t('blockchain.colBlockHeight')">
              {{ typeof displayTx.blockNumber === 'number' ? displayTx.blockNumber : EMPTY }}
            </el-descriptions-item>
            <el-descriptions-item :label="t('blockchain.colTimestamp')">
              {{ formatTimestamp(displayTx.timestamp) }}
            </el-descriptions-item>
            <el-descriptions-item :label="t('blockchain.fieldFunction')" :span="2">
              <span class="tx-fn-cell">
                <code class="tx-mono">{{ formatOrEmpty(displayTx.function) }}</code>
                <el-tag v-if="functionSemanticLabel(displayTx)" size="small" type="info">
                  {{ functionSemanticLabel(displayTx) }}
                </el-tag>
              </span>
            </el-descriptions-item>
          </el-descriptions>
        </section>

        <!-- 2. 业务单据 -->
        <section class="tx-section" data-testid="tx-section-business">
          <h3 class="tx-section__title">{{ t('blockchain.txDetailBusinessSection') }}</h3>
          <el-descriptions :column="2" border size="small" class="tx-desc">
            <el-descriptions-item :label="t('blockchain.fieldBusinessRef')" :span="2">
              <span>{{ formatEntityType(resolvedBusinessType) }}</span>
              <span v-if="resolvedBusinessNo"> · {{ resolvedBusinessNo }}</span>
            </el-descriptions-item>
          </el-descriptions>
        </section>

        <!-- 3. 本地库核对 -->
        <section class="tx-section" data-testid="tx-section-local-check">
          <h3 class="tx-section__title">{{ t('chainData.localCheckSection') }}</h3>
          <el-descriptions :column="2" border size="small" class="tx-desc">
            <el-descriptions-item :label="t('chainData.fieldLocalRecord')">
              <el-tag
                size="small"
                :type="resolvedBusinessRef?.dbFound ? 'success' : 'info'"
              >
                {{ resolvedBusinessRef?.dbFound ? t('chainData.localRecordFound') : t('chainData.localRecordMissing') }}
              </el-tag>
            </el-descriptions-item>
            <el-descriptions-item :label="t('common.status')">
              <span>{{ localStatusText }}</span>
            </el-descriptions-item>
            <el-descriptions-item :label="t('chainData.fieldHashMatch')" :span="2">
              <el-tag
                v-if="resolvedBusinessRef?.dbFound"
                size="small"
                :type="resolvedBusinessRef.dbCurrentTxHashMatches ? 'success' : 'danger'"
              >
                {{
                  resolvedBusinessRef.dbCurrentTxHashMatches
                    ? t('chainOps.hashVerifiedYes')
                    : t('chainOps.hashVerifiedNo')
                }}
              </el-tag>
              <span v-else>{{ EMPTY }}</span>
            </el-descriptions-item>
          </el-descriptions>
        </section>
      </template>
    </div>

    <template #footer>
      <el-button @click="closeDrawer">{{ t('common.close') }}</el-button>
    </template>
  </el-drawer>
</template>

<style scoped>
.tx-drawer__body {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  min-height: 160px;
}

.tx-drawer__alert {
  margin-bottom: var(--space-1);
}

.tx-drawer__alert-row {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3);
}

.tx-drawer__toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-2-5) var(--space-3);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  background: var(--pen-raised);
}

.tx-section {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}

.tx-section__title {
  margin: 0;
  font-size: var(--fs-caption);
  font-weight: 600;
  letter-spacing: 0.02em;
  color: var(--pen-muted);
}

.tx-hash-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}

.tx-mono {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--pen-ink);
}

.tx-break {
  overflow-wrap: anywhere;
  word-break: break-all;
}

.tx-sub {
  display: block;
  margin-top: 2px;
  font-size: 11px;
  color: var(--pen-faint);
}

.tx-cert-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.tx-tag-list {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-1);
}

.tx-fn-cell {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-1-5);
}

.tx-subblock {
  display: flex;
  flex-direction: column;
  gap: var(--space-1-5);
}

.tx-subblock__label {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.tx-empty-line {
  padding: var(--space-2) var(--space-3);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-control);
  background: var(--pen-sunken);
  color: var(--pen-faint);
  font-size: var(--fs-sub);
}

.tx-args-list {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: var(--space-1-5);
}

.tx-arg-item {
  display: flex;
  align-items: flex-start;
  gap: var(--space-2);
  padding: var(--space-2);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-control);
  background: var(--pen-sunken);
}

.tx-arg-idx {
  flex-shrink: 0;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--pen-faint);
}

.tx-arg-val {
  margin: 0;
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--pen-ink);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  flex: 1 1 auto;
  min-width: 0;
}
</style>
