<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 企业主体档案与基本信息维护 (Enterprise Info)
 * 【路由地址】：/enterprise/info
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 企业工商主体档案展示：企业名称、统一社会信用代码、法定代表人与注册时间
 *   2. 法定配额资产概览：初始核定配额、可用结余配额与当前配额使用百分比
 *   3. 碳币钱包资金余额：展示平台内可用虚拟代币资产余额
 *   4. 应急联系人维护表单：更新企业法定联系人姓名与联系电话
 * 【对应后端 Controller & API】：
 *   - EnterpriseController:
 *     * GET /api/v1/enterprise/info    -> getEnterpriseInfo() 获取企业主体档案
 *     * GET /api/v1/enterprise/quota   -> getQuotaInfo() 获取法定配额使用详情
 *     * PUT /api/v1/enterprise/contact -> updateContact() 更新企业联系人信息
 *   - CarbonCoinController:
 *     * GET /api/v1/carbon-coin/account -> getMyAccount() 获取碳币钱包资产
 * ==============================================================================
 */
import { computed, ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { Coin, DataAnalysis, TrendCharts, Wallet } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import { getEnterpriseInfo, getQuotaInfo, getQuotaTransactions, updateContact } from '../../api/enterprise'
import { getMyAccount } from '../../api/carbonCoin'
import type { EnterpriseQuotaResponse, EnterpriseResponse, QuotaTransactionRow } from '../../types'
import { formatDateTime, formatNumber } from '../../utils/format'
import { LEDGER_EPSILON_QUOTA, ledgerBreakRowIds, reconcileLedger } from '../../utils/ledgerReconcile'
import { QUOTA_LEDGER_AUDIT_FROM } from '../../config/ledger'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import LedgerReconPanel from '../../components/pen/LedgerReconPanel.vue'
import PageHint from '../../components/PageHint.vue'
import TermTip from '../../components/TermTip.vue'

const { t } = useI18n()

const loading = ref(false)
const enterpriseInfo = ref<EnterpriseResponse | null>(null)
const quotaInfo = ref<EnterpriseQuotaResponse | null>(null)
const carbonCoinBalance = ref<number | null>(null)

const enterpriseName = computed(() => {
  return (enterpriseInfo.value?.enterpriseName as string) || '-'
})

const registrationTime = computed(() => {
  return formatDateTime(enterpriseInfo.value?.createdAt as string) || '-'
})

const remainingQuota = computed(() => {
  const value = quotaInfo.value?.remainingQuota
  return value === null || value === undefined ? '-' : formatNumber(value)
})

const usageRate = computed(() => {
  const value = Number(quotaInfo.value?.usageRate)
  return Number.isFinite(value) ? `${value.toFixed(2)}%` : '-'
})

/** 统计条：全部由已加载的本页数据推导，不新增接口请求 */
const overviewStats = computed(() => {
  const totalQuota = Number(quotaInfo.value?.totalQuota) || 0
  const usedQuota = Number(quotaInfo.value?.usedQuota) || 0
  const remaining = Number(quotaInfo.value?.remainingQuota) || 0
  const tradable = formatNumber(quotaInfo.value?.tradableQuota)
  const coin = Number(carbonCoinBalance.value) || 0

  return [
    {
      label: t('enterpriseInfo.totalQuota'),
      value: totalQuota,
      unit: 'tCO2e',
      delta: t('enterpriseInfo.statQuotaHint'),
      tone: 'neu' as const,
      icon: DataAnalysis,
    },
    {
      label: t('enterpriseInfo.usedQuota'),
      value: usedQuota,
      unit: 'tCO2e',
      delta: t('enterpriseInfo.statUsedHint', { rate: usageRate.value }),
      tone: 'neu' as const,
      icon: TrendCharts,
    },
    {
      label: t('enterpriseInfo.remainingQuota'),
      value: remaining,
      unit: 'tCO2e',
      delta: t('enterpriseInfo.statRemainingHint', { tradable }),
      tone: remaining > 0 ? ('pos' as const) : ('neg' as const),
      icon: Wallet,
    },
    {
      label: t('carbonCoin.balance'),
      value: coin,
      unit: t('common.unit_coin'),
      delta: t('enterpriseInfo.statCoinHint'),
      tone: coin > 0 ? ('pos' as const) : ('neu' as const),
      icon: Coin,
    },
  ]
})

const contactDialogVisible = ref(false)
const contactForm = ref({ contactPerson: '', contactPhone: '' })
const contactLoading = ref(false)

const fetchInfo = async () => {
  loading.value = true
  try {
    const [info, quota, account] = await Promise.all([
      getEnterpriseInfo(),
      getQuotaInfo(),
      getMyAccount(),
    ])
    enterpriseInfo.value = info
    quotaInfo.value = quota
    carbonCoinBalance.value = Number((account as { balance?: number })?.balance || 0)
    if (info.contactPerson) {
      contactForm.value.contactPerson = info.contactPerson
    }
    if (info.contactPhone) {
      contactForm.value.contactPhone = info.contactPhone
    }
  } catch {
    ElMessage.error(t('enterpriseInfo.loadFailed'))
  } finally {
    loading.value = false
  }
}

// ==================== 配额账本（只读） ====================
/**
 * 独立于 fetchInfo 加载：失败只让账本面板落到 DataPanel 的 error 占位，
 * 不影响企业档案、配额卡片与联系人主体。
 *
 * 【诚实的边界】FREEZE/UNFREEZE/TRANSFER 三种写入此前直接内联在 TradeService /
 * DoubleAuctionService / TradeAuditService 里改 quota_account 的四列，卖方那一半
 * **根本没有流水**。本轮已把这 8 个写点 / 16 次 setter 全部收口到 QuotaLedgerService，
 * 但**历史区间不迁移、不重算**——那些行缺席就是缺席，重算等于伪造平账。
 *
 * 因此判定按审计起点切段：只有 cutover 之后的流水参与链式与期末校验，
 * 更早的笔数由面板如实报出（「N 笔更早流水属历史区间，不可对账」）。
 * 只有 cutover 之后的段首尾相接时，才允许出现「一致」。
 */
const quotaRows = ref<QuotaTransactionRow[]>([])
const quotaLoading = ref(false)
const quotaLoadFailed = ref(false)
const quotaPage = ref(1)
const quotaPageSize = ref(10)
const quotaTotal = ref(0)

const loadQuotaTransactions = async () => {
  try {
    quotaLoading.value = true
    quotaLoadFailed.value = false
    const result = await getQuotaTransactions(quotaPage.value, quotaPageSize.value)
    quotaRows.value = result?.items || []
    quotaTotal.value = result?.total || 0
  } catch {
    quotaLoadFailed.value = true
    quotaRows.value = []
    quotaTotal.value = 0
  } finally {
    quotaLoading.value = false
  }
}

const onQuotaSizeChange = (size: number) => {
  quotaPageSize.value = size
  quotaPage.value = 1
  loadQuotaTransactions()
}
const onQuotaCurrentChange = (page: number) => {
  quotaPage.value = page
  loadQuotaTransactions()
}

/** 配额 epsilon 取列精度（4 位小数）的半分位，与碳币侧共用同一套判定 */
const quotaRecon = computed(() => reconcileLedger(
  quotaRows.value.map((row) => ({
    id: row.id,
    before: Number(row.tradableBefore),
    after: Number(row.tradableAfter),
    at: row.createdAt,
    label: row.txNo,
  })),
  {
    currentBalance: quotaInfo.value ? Number(quotaInfo.value.tradableQuota) : null,
    isNewestPage: quotaPage.value === 1,
    hasOlderRows: quotaTotal.value > quotaPage.value * quotaPageSize.value,
    // 与碳币侧同一套切段：cutover 之前的内联写点没有完整流水，不参与判定
    auditFrom: QUOTA_LEDGER_AUDIT_FROM,
    epsilon: LEDGER_EPSILON_QUOTA,
  },
))

const quotaLabelOf = computed<Record<number, string>>(() => {
  const map: Record<number, string> = {}
  for (const row of quotaRows.value) {
    map[row.id] = `${row.txNo} ${formatDateTime(row.createdAt)}`
  }
  return map
})

const quotaBreakRowIds = computed(() => ledgerBreakRowIds(quotaRecon.value))
const quotaRowClass = ({ row }: { row: QuotaTransactionRow }) => (
  quotaBreakRowIds.value.has(row.id) ? 'ledger-break-row' : ''
)

const CHANGE_TYPE_LABEL: Record<string, string> = {
  INCREASE: 'enterpriseInfo.changeIncrease',
  FREEZE: 'enterpriseInfo.changeFreeze',
  UNFREEZE: 'enterpriseInfo.changeUnfreeze',
  TRANSFER: 'enterpriseInfo.changeTransfer',
  ROLLBACK: 'enterpriseInfo.changeRollback',
}
const CHANGE_TYPE_TAG: Record<string, string> = {
  INCREASE: 'success',
  FREEZE: 'warning',
  UNFREEZE: 'info',
  TRANSFER: 'danger',
  ROLLBACK: 'warning',
}
const changeTypeLabel = (type: string) => t(CHANGE_TYPE_LABEL[type] || 'enterpriseInfo.changeUnknown')
const changeTypeTag = (type: string) => CHANGE_TYPE_TAG[type] || 'info'

/** 关联成交：只认结构化 relatedTradeId，不猜备注 */
const tradePath = (id: number) => `/enterprise/trading/orders/${id}`

const openContactDialog = () => {
  contactDialogVisible.value = true
}

/** 页头右上角主操作：编辑联系方式 */
const onHeaderAction = () => {
  openContactDialog()
}

const submitContact = async () => {
  contactLoading.value = true
  try {
    await updateContact({
      contactPerson: contactForm.value.contactPerson.trim(),
      contactPhone: contactForm.value.contactPhone.trim(),
    })
    ElMessage.success(t('enterpriseInfo.contactUpdated'))
    contactDialogVisible.value = false
    await fetchInfo()
  } catch {
    ElMessage.error(t('enterpriseInfo.contactUpdateFailed'))
  } finally {
    contactLoading.value = false
  }
}

onMounted(() => {
  fetchInfo()
  // 配额账本独立加载：失败不影响主体档案与配额卡片
  loadQuotaTransactions()
})
</script>

<template>
  <section class="info-page pen-enter">
    <PageHeader
      :title="t('enterpriseInfo.enterpriseInfoTitle')"
      :description="t('enterpriseInfo.pageDescription')"
      :crumbs="[t('enterpriseInfo.breadcrumbEnterprise'), t('enterpriseInfo.breadcrumbInfo')]"
      :actions="[{ label: t('enterpriseInfo.editContact'), variant: 'primary' }]"
      @action="onHeaderAction"
    />

    <PageHint :text="t('pageHints.enterpriseInfo')" />

    <StatStrip :items="overviewStats" :loading="loading" />

    <DataPanel
      :title="t('enterpriseInfo.panelBasicTitle')"
      :meta="t('enterpriseInfo.panelBasicMeta')"
    >
      <div v-loading="loading" class="panel-pad">
        <el-descriptions v-if="enterpriseInfo" :column="2" border>
          <el-descriptions-item :label="t('enterpriseInfo.companyName')">{{ enterpriseName }}</el-descriptions-item>
          <el-descriptions-item :label="t('enterpriseInfo.industry')">{{ enterpriseInfo.industry || '-' }}</el-descriptions-item>
          <el-descriptions-item :label="t('enterpriseInfo.contactPerson')">{{ enterpriseInfo.contactPerson || '-' }}</el-descriptions-item>
          <el-descriptions-item :label="t('enterpriseInfo.contactPhone')">{{ enterpriseInfo.contactPhone || '-' }}</el-descriptions-item>
          <el-descriptions-item :label="t('enterpriseInfo.registrationDate')">{{ registrationTime }}</el-descriptions-item>
          <el-descriptions-item :label="t('enterpriseInfo.address')">{{ enterpriseInfo.address || '-' }}</el-descriptions-item>
        </el-descriptions>
      </div>
    </DataPanel>

    <DataPanel
      :title="t('enterpriseInfo.quotaInfoTitle')"
      :meta="t('enterpriseInfo.panelQuotaMeta', { rate: usageRate })"
    >
      <div v-loading="loading" class="panel-pad">
        <el-descriptions v-if="quotaInfo" :column="2" border>
          <el-descriptions-item>
            <template #label><span>{{ t('enterpriseInfo.totalQuota') }}<TermTip term="carbonQuota" /></span></template>
            {{ formatNumber(quotaInfo.totalQuota) }}
          </el-descriptions-item>
          <el-descriptions-item :label="t('enterpriseInfo.usedQuota')">{{ formatNumber(quotaInfo.usedQuota) }}</el-descriptions-item>
          <el-descriptions-item :label="t('enterpriseInfo.tradableQuota')">{{ formatNumber(quotaInfo.tradableQuota) }}</el-descriptions-item>
          <el-descriptions-item :label="t('enterpriseInfo.remainingQuota')">{{ remainingQuota }}</el-descriptions-item>
          <el-descriptions-item :label="t('enterpriseInfo.usageRate')">{{ usageRate }}</el-descriptions-item>
          <el-descriptions-item :label="t('carbonCoin.balance')">{{ formatNumber(carbonCoinBalance) }}</el-descriptions-item>
        </el-descriptions>
      </div>
    </DataPanel>

    <!-- 配额账本：只读、逐笔前后可交易余额。历史区间只报笔数，cutover 之后才允许「一致」 -->
    <DataPanel
      :title="t('enterpriseInfo.quotaLedgerTitle')"
      :meta="t('enterpriseInfo.quotaLedgerMeta', { count: quotaTotal })"
      :error="quotaLoadFailed"
      :error-title="t('enterpriseInfo.quotaLedgerLoadFailed')"
      data-testid="quota-ledger-panel"
      @retry="loadQuotaTransactions"
    >
      <p class="ledger-hint">{{ t('enterpriseInfo.quotaLedgerHint') }}</p>

      <LedgerReconPanel
        :recon="quotaRecon"
        unit="tCO2e"
        :break-cause="t('enterpriseInfo.breakCause')"
        :label-of="quotaLabelOf"
        :fraction-digits="4"
      />

      <el-table
        :data="quotaRows"
        v-loading="quotaLoading"
        :empty-text="t('enterpriseInfo.quotaLedgerEmpty')"
        :row-class-name="quotaRowClass"
      >
        <el-table-column prop="createdAt" :label="t('enterpriseInfo.ledgerColTime')" min-width="170">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column prop="changeType" :label="t('enterpriseInfo.ledgerColChangeType')" min-width="130">
          <template #default="{ row }">
            <el-tag :type="changeTypeTag(row.changeType)">{{ changeTypeLabel(row.changeType) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="amount" :label="t('enterpriseInfo.ledgerColAmount')" min-width="130">
          <template #default="{ row }">{{ formatNumber(row.amount, '-', 4) }}</template>
        </el-table-column>
        <!-- 配额是 4 位小数：金额一律 formatNumber(v, '-', 4)，不用碳币的 2 位口径 -->
        <el-table-column prop="tradableBefore" :label="t('enterpriseInfo.ledgerColBefore')" min-width="140">
          <template #default="{ row }">{{ formatNumber(row.tradableBefore, '-', 4) }}</template>
        </el-table-column>
        <el-table-column prop="tradableAfter" :label="t('enterpriseInfo.ledgerColAfter')" min-width="140">
          <template #default="{ row }">{{ formatNumber(row.tradableAfter, '-', 4) }}</template>
        </el-table-column>
        <el-table-column prop="relatedTradeId" :label="t('enterpriseInfo.ledgerColTrade')" min-width="120">
          <template #default="{ row }">
            <router-link v-if="row.relatedTradeId" class="ledger-link" :to="tradePath(row.relatedTradeId)">
              #{{ row.relatedTradeId }}
            </router-link>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column prop="remark" :label="t('enterpriseInfo.ledgerColRemark')" min-width="200" show-overflow-tooltip />
      </el-table>

      <template #footer>
        <el-pagination
          v-model:current-page="quotaPage"
          v-model:page-size="quotaPageSize"
          background
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next, jumper"
          :total="quotaTotal"
          @size-change="onQuotaSizeChange"
          @current-change="onQuotaCurrentChange"
        />
      </template>
    </DataPanel>

    <el-dialog v-model="contactDialogVisible" :title="t('enterpriseInfo.editContactTitle')" width="500px" destroy-on-close>
      <el-form label-width="100px">
        <el-form-item :label="t('enterpriseInfo.contactPerson')">
          <el-input v-model="contactForm.contactPerson" :placeholder="t('enterpriseInfo.enterContactPerson')" />
        </el-form-item>
        <el-form-item :label="t('enterpriseInfo.contactPhone')">
          <el-input v-model="contactForm.contactPhone" :placeholder="t('enterpriseInfo.enterContactPhone')" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="contactDialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="contactLoading" @click="submitContact">{{ t('common.save') }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.info-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.panel-pad {
  padding: var(--space-4) var(--space-4) var(--space-5);
}

.ledger-hint {
  margin: 0;
  padding: var(--space-3) var(--space-4) 0;
  font-size: var(--fs-caption);
  line-height: 1.6;
  color: var(--pen-faint);
}

.ledger-link {
  color: var(--pen-chart);
  text-decoration: none;
}

.ledger-link:hover {
  text-decoration: underline;
}

/* 对账断点命中的两行（较新一笔 + 配对的较旧一笔）同底色，与碳币页同一视觉语言 */
:deep(.el-table__row.ledger-break-row > td.el-table__cell) {
  background-color: var(--pen-warning-soft) !important;
}
</style>
