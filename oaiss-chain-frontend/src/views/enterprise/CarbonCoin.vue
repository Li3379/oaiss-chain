<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 碳币资产代币钱包 (Carbon Coin Account)
 * 【路由地址】：/enterprise/carbon-coin/account
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 碳币钱包资产卡片：展示可用余额、冻结金额与账户累计流动性
 * *   2. 资金交易流水明细表：分页展示充值、扣减与交易结算明细
 *   3. 碳币经济模型白话释义（PageHint / TermTip）
 * 【对应后端 Controller & API】：
 *   - CarbonCoinController:
 *     * GET  /api/v1/carbon-coin/account      -> getMyAccount() 获取钱包资产与余额
 *     * GET  /api/v1/carbon-coin/transactions -> getTransactions() 查询资金交易流水
 * * ==============================================================================
 */
import { ref, reactive, computed, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { CircleCheck, ShoppingCart, TrendCharts, Wallet } from '@element-plus/icons-vue'
import { getMyAccount, getTransactions, redeemQuota } from '../../api/carbonCoin'
import TermTip from '../../components/TermTip.vue'
import PageHint from '../../components/PageHint.vue'
import { formatDateTime, formatNumber } from '../../utils/format'
import type { CarbonCoinAccountResponse, CarbonCoinTransaction } from '../../types'
import EmptyHint from '../../components/EmptyHint.vue'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import DataPanel from '../../components/pen/DataPanel.vue'

const { t } = useI18n()

/** 数值缺省占位：与「0」严格区分——0 是合法余额，`—` 是「没取到」 */
const NO_DATA = '—'

const accountData = ref<CarbonCoinAccountResponse | null>(null)
const accountLoading = ref(false)
/**
 * 账户是否取数失败。`accountData === null` 有两种含义：加载中/失败（不知道）
 * 与 响应确实为空。后端 getOrCreateAccount 会自动建户，所以成功响应必非空——
 * 也就是说「没数据」只可能是失败了，不能渲染成「0 余额 / 未激活 / 去赚取」。
 */
const accountLoadFailed = ref(false)

const transactionData = ref<CarbonCoinTransaction[]>([])
const transactionLoading = ref(false)
const transactionLoadFailed = ref(false)
const currentPage = ref(1)
const pageSize = ref(10)
const total = ref(0)

const loadAccount = async () => {
  try {
    accountLoading.value = true
    const result = await getMyAccount()
    accountData.value = result
    accountLoadFailed.value = false
  } catch (error) {
    ElMessage.error(t('carbonCoin.loadAccountFailed'))
    accountLoadFailed.value = true
  } finally {
    accountLoading.value = false
  }
}

const loadTransactions = async () => {
  try {
    transactionLoading.value = true
    transactionLoadFailed.value = false
    const result = await getTransactions({
      pageNum: currentPage.value,
      pageSize: pageSize.value,
    })
    transactionData.value = result?.items || []
    total.value = result?.total || 0
  } catch (error) {
    transactionLoadFailed.value = true
    ElMessage.error(t('carbonCoin.loadRecordFailed'))
  } finally {
    transactionLoading.value = false
  }
}

const onSizeChange = (size: number) => {
  pageSize.value = size
  currentPage.value = 1
  loadTransactions()
}
const onCurrentChange = (page: number) => {
  currentPage.value = page
  loadTransactions()
}

const getTransactionTypeTag = (type: number) => {
  const map: Record<number, string> = {
    1: 'success',
    2: 'danger',
    3: 'success',
    4: 'warning',
  }
  return map[type] || 'info'
}

const getTransactionTypeText = (type: number) => {
  const map: Record<number, string> = {
    1: t('carbonCoin.txTypeRecharge'),
    2: t('carbonCoin.txTypeBuy'),
    3: t('carbonCoin.txTypeSell'),
    4: t('carbonCoin.txTypeLegacy'),
    // 2026-11-03 碳币闭环新增：发放（减排成果）与回收（驳回冲减）
    5: t('carbonCoin.txTypeIssue'),
    6: t('carbonCoin.txTypeClawback'),
    7: t('carbonCoin.txTypeRedeem'),
  }
  return map[type] || t('common.status')
}

const getAccountStatusText = (status?: number) => (
  status === 1 ? t('carbonCoin.statusActive') : t('carbonCoin.statusInactive')
)

const getAmountClass = (type: number) => {
  // 5=发放（增加）、6=回收（减少）、7=兑换（减少），与 1/3 同属正向的只有 1/3/5
  const positiveTypes = [1, 3, 5]
  return positiveTypes.includes(type) ? 'amount-positive' : 'amount-negative'
}

const formatAmount = (type: number, amount: number) => {
  const positiveTypes = [1, 3, 5]
  const prefix = positiveTypes.includes(type) ? '+' : ''
  return prefix + amount
}

// ==================== 兑换配额 ====================

const redeemDialogVisible = ref(false)
const redeemAmount = ref<number | null>(null)
const redeemSubmitting = ref(false)

const openRedeemDialog = () => {
  redeemAmount.value = null
  redeemDialogVisible.value = true
}

const submitRedeem = async () => {
  const amount = Number(redeemAmount.value || 0)
  if (amount <= 0) {
    ElMessage.warning(t('carbonCoin.redeemAmountRequired'))
    return
  }
  if (accountData.value && amount > Number(accountData.value.balance)) {
    ElMessage.warning(t('carbonCoin.redeemExceedsBalance'))
    return
  }
  redeemSubmitting.value = true
  try {
    await redeemQuota(amount)
    ElMessage.success(t('carbonCoin.redeemSuccess'))
    redeemDialogVisible.value = false
    await loadAccount()
    await loadTransactions()
  } catch (error: unknown) {
    const backendMsg =
      error && typeof error === 'object' && 'response' in error
        ? (error as { response?: { data?: { message?: string } } }).response?.data?.message
        : undefined
    ElMessage.error(backendMsg || t('carbonCoin.redeemFailed'))
  } finally {
    redeemSubmitting.value = false
  }
}

onMounted(() => {
  loadAccount()
  loadTransactions()
})

/** 首屏统计条：全部取自已加载的账户数据，不新增接口请求；未取到一律渲染 `—` */
const accountStats = computed(() => {
  const acc = accountData.value
  const statusText = acc ? getAccountStatusText(acc.status) : NO_DATA

  return [
    {
      label: t('carbonCoin.balance'),
      value: acc ? Number((acc.balance || 0).toFixed(2)) : NO_DATA,
      unit: t('carbonCoin.unit'),
      delta: t('carbonCoin.statBalanceHint'),
      tone: 'neu' as const,
      icon: Wallet,
    },
    {
      label: t('carbonCoin.accountStatus'),
      value: statusText,
      unit: '',
      delta: t('carbonCoin.statStatusHint'),
      tone: acc?.status === 1 ? ('pos' as const) : acc ? ('neg' as const) : ('neu' as const),
      icon: CircleCheck,
    },
    {
      // 2026-11-03：充值端点已下线，「累计充值」永远停在历史值，
      // 换成本轮新增的「累计发放」——它才是碳币模型的真实来源指标。
      label: t('carbonCoin.totalIssued'),
      value: acc ? Number((acc.totalIssued || 0).toFixed(2)) : NO_DATA,
      unit: t('carbonCoin.unit'),
      delta: t('carbonCoin.statIssuedHint'),
      tone: 'pos' as const,
      icon: TrendCharts,
    },
    {
      label: t('carbonCoin.totalConsume'),
      value: acc ? Number((acc.totalSpent || 0).toFixed(2)) : NO_DATA,
      unit: t('carbonCoin.unit'),
      delta: t('carbonCoin.statConsumeHint'),
      tone: 'neu' as const,
      icon: ShoppingCart,
    },
  ]
})
</script>

<template>
  <section class="carbon-coin-page pen-enter">
    <PageHeader
      :title="t('carbonCoin.title')"
      :description="t('carbonCoin.description')"
      :crumbs="[t('menu.accountManage'), t('menu.carbonCoinAccount')]"
    />

    <PageHint :text="t('pageHints.carbonCoin')" />

    <div class="account-info" data-testid="carbon-coin-status-card">
      <p class="info-label">{{ t('carbonCoin.accountInfo') }}<TermTip term="carbonCoin" /></p>
      <StatStrip :items="accountStats" :loading="accountLoading" />
      <!-- 兑换配额：碳币的唯一出口。碳币不支持提现，只能换回配额用于履约或挂单。 -->
      <div class="redeem-action">
        <el-button
          type="primary"
          :icon="ShoppingCart"
          :disabled="!accountData || Number(accountData.balance) <= 0"
          data-testid="redeem-quota-btn"
          @click="openRedeemDialog"
        >
          {{ t('carbonCoin.redeemQuota') }}
        </el-button>
        <span class="field-hint">{{ t('carbonCoin.redeemQuotaHint') }}</span>
      </div>
    </div>

    <!-- 只在「确实没有账户数据」时引导去赚取；加载失败时不能给出这个业务结论 -->
    <EmptyHint
      v-if="!accountData && !accountLoading && !accountLoadFailed"
      :description="t('nextSteps.emptyCoinTip')"
      :action-text="t('nextSteps.emptyCoinAction')"
      to="/enterprise/trading/market"
    />

    <DataPanel :title="t('carbonCoin.txRecord')" :meta="t('common.total', { count: total })" :error="transactionLoadFailed" @retry="loadTransactions">

      <el-table :data="transactionData" v-loading="transactionLoading">
        <el-table-column :label="t('common.colIndex')" width="80">
          <template #default="scope">
            {{ (currentPage - 1) * pageSize + scope.$index + 1 }}
          </template>
        </el-table-column>
        <el-table-column prop="txNo" :label="t('carbonCoin.colTxNo')" min-width="180" />
        <el-table-column prop="txType" :label="t('carbonCoin.colTxType')" min-width="120">
          <template #default="{ row }">
            <el-tag :type="getTransactionTypeTag(row.txType)">
              {{ getTransactionTypeText(row.txType) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="amount" :label="t('carbonCoin.colAmount')" min-width="120">
          <template #default="{ row }">
            <span :class="getAmountClass(row.txType)">
              {{ formatAmount(row.txType, row.amount) }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="balanceAfter" :label="t('carbonCoin.colBalanceAfter')" min-width="120">
          <template #default="{ row }">{{ formatNumber(row.balanceAfter) }}</template>
        </el-table-column>
        <el-table-column prop="remark" :label="t('carbonCoin.colRemark')" min-width="200" show-overflow-tooltip />
        <el-table-column prop="createdAt" :label="t('carbonCoin.colTime')" min-width="170">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </el-table-column>
      </el-table>

      <template #footer>
        <el-pagination
          v-model:current-page="currentPage"
          v-model:page-size="pageSize"
          background
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next, jumper"
          :total="total"
          @size-change="onSizeChange"
          @current-change="onCurrentChange"
        />
      </template>
    </DataPanel>

    <!-- 兑换配额弹窗：碳币 → 配额（1 枚 = 1 吨） -->
    <el-dialog
      v-model="redeemDialogVisible"
      :title="t('carbonCoin.redeemQuota')"
      width="480px"
      destroy-on-close
      data-testid="redeem-quota-dialog"
    >
      <el-form label-width="110px">
        <el-form-item :label="t('carbonCoin.redeemAmount')">
          <el-input-number
            v-model="redeemAmount"
            :min="0.01"
            :precision="2"
            :step="10"
            style="width: 220px"
            data-testid="redeem-amount-input"
          />
          <span class="field-hint">{{ t('carbonCoin.redeemQuotaHint') }}</span>
        </el-form-item>
        <el-form-item :label="t('carbonCoin.redeemAvailable')">
          <span>{{ formatNumber(accountData?.balance ?? 0) }}</span>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="redeemDialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="redeemSubmitting" data-testid="redeem-confirm" @click="submitRedeem">
          {{ t('common.confirm') }}
        </el-button>
      </template>
    </el-dialog>

  </section>
</template>

<style scoped>
.carbon-coin-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.account-info {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}

.info-label {
  display: inline-flex;
  align-items: center;
  margin: 0;
  font-size: var(--fs-caption);
  font-weight: 500;
  line-height: 1.4;
  color: var(--pen-faint);
}

.amount-positive {
  color: var(--pen-success);
  font-weight: 600;
}

.amount-negative {
  color: var(--pen-danger);
  font-weight: 600;
}
</style>
