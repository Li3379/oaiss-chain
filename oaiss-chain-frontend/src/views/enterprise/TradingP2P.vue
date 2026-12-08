<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 点对点（P2P）定向协议转让 (P2P Carbon Trading)
 * 【路由地址】：/enterprise/trading/p2p
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 定向转让发起面板：选择对手方企业（下拉搜索带信用等级）、录入配额数量与单价
 *   2. 身份视图筛选（买方/卖方/全部）：快速定位我发起的出让或收到的待承接订单
 *   3. 待确认订单承接操作：买方在受让订单卡片上点击【确认承接/支付】，触发交割
 *   4. 待确认订单撤回操作：卖方在对方未确认前可点击【撤单】释放配额锁定
 *   5. 交易对手方企业信用画像联动：穿透展示买卖双方信誉分值与信用等级
 * 【对应后端 Controller & API】：
 *   - TradeController:
 *     * POST /api/v1/trade/p2p          -> createP2PTrade() 发起定向转让
 *     * GET  /api/v1/trade/my-trades    -> getMyTrades() 查询P2P转让记录
 *     * POST /api/v1/trade/{id}/confirm -> confirmTrade() 确认承接订单
 *     * POST /api/v1/trade/{id}/cancel  -> cancelTrade() 撤销待确认订单
 *   - EnterpriseController:
 *     * GET  /api/v1/enterprise/search  -> searchEnterprises() 按企业名/信用码远程搜索交易对手
 * ==============================================================================
 */
import { computed, reactive, ref, onMounted } from "vue"
import { useI18n } from "vue-i18n"
import { ElMessage, ElMessageBox } from "element-plus"
import { CircleCheck, Clock, Coin, Histogram } from "@element-plus/icons-vue"
import { getMyTrades, createP2PTrade, cancelTrade, confirmTrade } from "../../api/trade"
import { useCertificateStatus } from '../../composables/useCertificateStatus'
import { searchEnterprises, type EnterpriseSearchItem } from "../../api/enterprise"
import type { TradeIdentityFilter, TradeResponse } from "../../types"
import { formatDateTime } from "../../utils/format"
import { formatNumber } from '../../utils/format'
import { useAppStore } from "../../store"
import StatusTag from '../../components/StatusTag.vue'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import FilterBar from '../../components/pen/FilterBar.vue'
import DataPanel from '../../components/pen/DataPanel.vue'

const { t } = useI18n()

// 准入证书门禁：无有效证书时不得发起 P2P 转让（后端以 7001 拒绝）
const { admitted, blockReason } = useCertificateStatus()
const appStore = useAppStore()

const loading = ref(false)
const loadFailed = ref(false)
/**
 * 首屏是否已出过结果。
 *
 * 统计条的骨架只服务于「第一次进来还没有任何数字」；后续换筛选条件时
 * 数值就在眼前，再闪一次骨架看起来像整页刷新。故骨架只跟随首屏。
 */
const hasLoadedOnce = ref(false)
const searchForm = reactive<{
  keyword: string
  identity: TradeIdentityFilter | ""
  tradeNo: string
}>({
  keyword: "",
  identity: "",
  tradeNo: "",
})

// "全部"选项：一旦选过身份，用户可一键恢复全量视图（clearable 仅悬停可见，可发现性弱）
const identityOptions: Array<{ label: string; value: TradeIdentityFilter | "" }> = [
  { label: "tradingP2P.identityAll", value: "" },
  { label: "tradingP2P.identityBuyer", value: "buyer" },
  { label: "tradingP2P.identitySeller", value: "seller" },
]

const page = ref(1)
const pageSize = ref(10)
const total = ref(0)

const tableData = ref<TradeResponse[]>([])

const dialogVisible = ref(false)
const dialogFormRef = ref()
const dialogForm = reactive({
  buyerId: null as number | null,
  quantity: null as number | null,
  // 2026-11-03：P2P 改为「碳币换碳币」，无单价维度
  remark: "",
})

const dialogRules = {
  buyerId: [
    { required: true, message: t("tradingP2P.enterBuyerId"), trigger: "blur" },
  ],
  quantity: [
    { required: true, message: t("tradingP2P.enterQuantity"), trigger: "blur" },
    { type: "number", min: 0.01, message: t("tradingP2P.quantityPositive"), trigger: "blur" }
  ],
}

/**
 * 转让总量 = 数量本身。
 *
 * 2026-11-03：P2P 是「碳币换碳币」，1 枚换 1 枚，没有单价维度。
 * 保留这个 computed 只是为了让模板不必内联算式。
 */
const estimatedTotal = computed(() => {
  const q = Number(dialogForm.quantity || 0)
  return Number.isFinite(q) && q > 0 ? q.toFixed(2) : '0.00'
})

const buildTradeQuery = () => ({
  pageNum: page.value,
  pageSize: pageSize.value,
  tradeType: 2,
  tradeNo: searchForm.tradeNo.trim() || undefined,
  keyword: searchForm.keyword.trim() || undefined,
  identity: searchForm.identity || undefined,
})

/** 上一次发出（或已取回）的请求参数序列化结果，用来判断「同参不重发」 */
let lastQuerySignature: string | null = null

const loadTrades = async () => {
  loading.value = true
  loadFailed.value = false
  const signature = JSON.stringify(buildTradeQuery())
  // 发出时就记账：请求在途期间再触发一次（回车 + 失焦会连着来）不应再排一个相同请求
  lastQuerySignature = signature
  try {
    const result = await getMyTrades(buildTradeQuery())
    tableData.value = result?.items || []
    total.value = result?.total || 0
  } catch (error) {
    // 失败要把账销掉：参数并没有真的取回来，用户再点「查询」必须真的重试
    if (lastQuerySignature === signature) lastQuerySignature = null
    loadFailed.value = true
    ElMessage.error(t("tradingP2P.loadFailed"))
    tableData.value = []
    total.value = 0
  } finally {
    loading.value = false
    hasLoadedOnce.value = true
  }
}

/**
 * 参数没变就不发请求——首屏已用同一组参数拉过，再发只是白跑一趟网络，
 * 回来还要整表重绘并叠遮罩，观感就是「点了刷新」。
 */
const queryIfChanged = () => {
  if (JSON.stringify(buildTradeQuery()) === lastQuerySignature) return
  loadTrades()
}

/**
 * 查询按钮：现在是「手动重试」，不再是筛选项唯一的生效闸门。
 *
 * <p>三个筛选项已改为变更即查询（见模板 @change / @keyup.enter）——
 * 旧实现里改了下拉或输入框却看不到列表变化，用户会以为控件坏了；
 * 而首屏已用同一组参数拉过，按钮发出的请求逐字节相同。故此按钮保留语义
 * 但复用同参去重：参数确实变了才发，没变就什么也不做。</p>
 */
const onQuery = () => {
  page.value = 1
  queryIfChanged()
}

/**
 * 筛选项变化后自动查询（筛选即时生效）。
 */
const onFilterChange = () => {
  page.value = 1
  queryIfChanged()
}

const onSizeChange = (size: number) => {
  pageSize.value = size
  page.value = 1
  loadTrades()
}

const onPageChange = (val: number) => {
  page.value = val
  loadTrades()
}

const resetDialogForm = () => {
  dialogForm.buyerId = null
  dialogForm.quantity = null
  // unitPrice 已移除：P2P 无价格维度
  dialogForm.remark = ""
}

/** 18位统一社会信用代码校验正则：GB 32100-2015（0-9与排除I, O, Z, S, V的英文字符） */
const USCC_PATTERN = /^[0-9A-HJ-NP-RT-UW-Y]{18}$/i

/** 企业名称脱敏展示：首尾保留部分字符，中间以星号掩盖 */
function maskEnterpriseName(name: string): string {
  if (!name) return ''
  const trimmed = name.trim()
  if (trimmed.length <= 2) {
    return trimmed.length === 1 ? '*' : `${trimmed[0]}*`
  }
  if (trimmed.length <= 4) {
    return `${trimmed[0]}**${trimmed.slice(-1)}`
  }
  return `${trimmed.slice(0, 2)}***${trimmed.slice(-2)}`
}

/** 交易对手下拉：信誉排名提供企业名单，逐个取详情映射出 userId（后端 P2P 以用户 ID 定位买方） */
const buyerOptions = ref<Array<{ userId: number; label: string }>>([])
const buyerOptionsLoading = ref(false)
/** 请求序号：用于丢弃过期响应（连续输入时只认最后一次） */
let buyerSearchSeq = 0

/**
 * 交易对手远程搜索。
 *
 * 防商业刺探与精确匹配：
 *  - 强制 18 位统一社会信用代码校验，未输满 18 位不发请求并清空下拉
 *  - 下拉只展示「脱敏企业名（信用码后 6 位）」，不展示 userId
 *  - 内部仍以 userId 提交（后端 P2P 契约如此），只是不渲染给用户
 */
async function buyerSearch(keyword: string): Promise<void> {
  const kw = (keyword || '').trim()
  if (kw.length < 2 || kw.length !== 18 || !USCC_PATTERN.test(kw)) {
    buyerOptions.value = []
    return
  }
  const seq = ++buyerSearchSeq
  buyerOptionsLoading.value = true
  try {
    const result = await searchEnterprises(kw, 1, 20)
    if (seq !== buyerSearchSeq) return
    const items = result?.items ?? []
    buyerOptions.value = items.map((item: EnterpriseSearchItem) => ({
      userId: item.userId,
      label: `${maskEnterpriseName(item.enterpriseName)}（${(item.creditCode || '').slice(-6)}）`,
    }))
  } catch {
    if (seq === buyerSearchSeq) buyerOptions.value = []
  } finally {
    if (seq === buyerSearchSeq) buyerOptionsLoading.value = false
  }
}

const openAddDialog = () => {
  // 兜底拦截：无有效准入证书时后端会以 7001 拒绝，
  // 前端在此拦住，避免用户填完表单才被拒。
  if (!admitted.value) {
    ElMessage.warning(admissionBlockMessage.value)
    return
  }
  resetDialogForm()
  dialogVisible.value = true
}

/** 无证书时的提示文案，按「未签发 / 已吊销 / 已过期」区分 */
const admissionBlockMessage = computed(() => {
  if (blockReason.value === 'expired') return t('admissionBanner.bodyExpired', { date: '-' })
  if (blockReason.value === 'revoked') return t('admissionBanner.bodyRevoked')
  return t('tradingP2P.confirmAdmissionBlocked') || t('admissionBanner.bodyNone')
})

const onCancel = () => {
  dialogVisible.value = false
  ElMessage.info(t("tradingP2P.cancelled"))
}

const onSave = async () => {
  const valid = await dialogFormRef.value.validate().catch(() => false)
  if (!valid) {
    ElMessage.warning(t("tradingP2P.incompleteForm"))
    return
  }

  try {
    await createP2PTrade({
      tradeType: 2,
      buyerId: Number(dialogForm.buyerId),
      quantity: Number(dialogForm.quantity),
      // 2026-11-03：P2P 无单价维度，后端按 1 处理。不传，避免误以为它在生效。
      remark: dialogForm.remark || "",
    })

    dialogVisible.value = false
    ElMessage.success(`${t('tradingP2P.createSuccess')} ${t('nextSteps.afterTradeCreated')}`)
    await loadTrades()
  } catch (error) {
    ElMessage.error(t("tradingP2P.createFailed") + ": " + ((error as Error).message || ""))
  }
}

const onCancelTrade = async (row: TradeResponse) => {
  if (row.status !== 0) {
    ElMessage.warning(t("tradingP2P.canOnlyCancelPending"))
    return
  }

  try {
    await ElMessageBox.confirm(t("ordersManage.confirmCancel"), t("ordersManage.cancelTrade"), {
      confirmButtonText: t("common.confirm"),
      cancelButtonText: t("common.cancel"),
      type: "warning",
    })

    await cancelTrade(row.id)
    ElMessage.success(t("tradingP2P.cancelSuccess"))
    await loadTrades()
  } catch (error) {
    if (error !== "cancel") {
      ElMessage.error(t("tradingP2P.cancelFailed") + ": " + ((error as Error).message || ""))
    } else {
      ElMessage.info(t("common.cancelled"))
    }
  }
}

const onConfirmTrade = async (row: TradeResponse) => {
  if (!admitted.value) {
    ElMessage.warning(admissionBlockMessage.value)
    return
  }

  if (row.status !== 0) {
    ElMessage.warning(t("tradingP2P.canOnlyConfirmPending"))
    return
  }

  try {
    await ElMessageBox.confirm(t("tradingP2P.confirmTradePrompt"), t("common.confirm"), {
      confirmButtonText: t("common.confirm"),
      cancelButtonText: t("common.cancel"),
      type: "warning",
    })

    // W3：命中风控时交易停在待审核、资产仍在冻结态。
    // 必须据此区分提示语——否则用户看到「交易完成」会以为配额与碳币已到账。
    const result = await confirmTrade(row.id)
    if (result?.auditStatus === 1) {
      ElMessage.warning(t("tradingP2P.confirmPendingAudit"))
    } else {
      ElMessage.success(t("tradingP2P.confirmSuccess"))
    }
    await loadTrades()
  } catch (error) {
    if (error !== "cancel") {
      ElMessage.error(t("tradingP2P.confirmFailed") + ": " + ((error as Error).message || ""))
    } else {
      ElMessage.info(t("common.cancelled"))
    }
  }
}

onMounted(() => {
  loadTrades()
})

/** 首屏统计条：仅由已加载的本页交易列表推导，不新增接口请求 */
const p2pStats = computed(() => {
  const rows = tableData.value
  const pending = rows.filter((r) => r.status === 0).length
  const completed = rows.filter((r) => r.status === 2).length
  const volume = rows.reduce((sum, r) => sum + (Number(r.quantity) || 0), 0)
  // 2026-11-03 起 P2P 无单价维度（1 枚碳币换 1 吨，后端按 1 结算），
  // 原「本页最高单价」恒为 1，对用户没有信息量；改为平均单笔数量。
  const avgSize = rows.length > 0 ? volume / rows.length : 0

  return [
    {
      label: t('tradingP2P.statTotal'),
      value: total.value,
      unit: t('tradingP2P.unitDeals'),
      delta: t('tradingP2P.statTotalHint'),
      tone: 'neu' as const,
      icon: CircleCheck,
    },
    {
      label: t('tradingP2P.statPending'),
      value: pending,
      unit: t('tradingP2P.unitDeals'),
      delta: t('tradingP2P.statPendingHint'),
      tone: pending > 0 ? ('neu' as const) : ('pos' as const),
      icon: Clock,
    },
    {
      label: t('tradingP2P.statVolume'),
      value: Number(volume.toFixed(2)),
      unit: t('common.unit_ton'),
      delta: t('tradingP2P.statVolumeHint', { count: completed }),
      tone: 'neu' as const,
      icon: Histogram,
    },
    {
      label: t('tradingP2P.statAvgSize'),
      value: Number(avgSize.toFixed(2)),
      unit: t('common.unit_ton'),
      delta: t('tradingP2P.statAvgSizeHint'),
      tone: 'neu' as const,
      icon: Coin,
    },
  ]
})

defineExpose({
  buyerSearch,
  buyerOptions,
  maskEnterpriseName,
})
</script>

<template>
  <section class="p2p-page pen-enter">
    <PageHeader
      :title="t('menu.p2pTrading')"
      :description="t('pageHints.tradingP2P')"
      :crumbs="[t('tradingP2P.breadcrumbTrading'), t('tradingP2P.breadcrumbP2P')]"
    />

    <StatStrip :items="p2pStats" :loading="loading && !hasLoadedOnce" />

    <FilterBar :aria-label="t('tradingP2P.filterLabel')">
      <label class="pen-field">
        <span class="pen-field__label">{{ t('tradingP2P.colCounterpartyName') }}</span>
        <el-input
          v-model="searchForm.keyword"
          :placeholder="t('aiAssistant.enterpriseSearchPlaceholder')"
          clearable
          @change="onFilterChange"
          @keyup.enter="onFilterChange"
        />
      </label>

      <label class="pen-field">
        <span class="pen-field__label">{{ t('tradingP2P.identityFilterLabel') }}</span>
        <el-select
          v-model="searchForm.identity"
          :placeholder="t('tradingP2P.identityFilterPlaceholder')"
          clearable
          @change="onFilterChange"
        >
          <el-option v-for="item in identityOptions" :key="item.value" :label="t(item.label)" :value="item.value" />
        </el-select>
      </label>

      <label class="pen-field">
        <span class="pen-field__label">{{ t('tradingP2P.colTradeNo') }}</span>
        <el-input
          v-model="searchForm.tradeNo"
          :placeholder="t('common.enterKeyword')"
          clearable
          @change="onFilterChange"
          @keyup.enter="onFilterChange"
          @clear="onFilterChange"
        />
      </label>

      <el-button type="primary" @click="onQuery">{{ t('common.search') }}</el-button>
      <el-tooltip :disabled="admitted" :content="admissionBlockMessage" placement="top">
        <span>
          <el-button
            type="primary"
            :disabled="!admitted"
            data-testid="p2p-create-trade"
            @click="openAddDialog"
          >
            {{ t('tradingP2P.dialogCreate') }}
          </el-button>
        </span>
      </el-tooltip>
    </FilterBar>

    <DataPanel :title="t('tradingP2P.panelTitle')" :meta="t('common.total', { count: total })" :error="loadFailed" @retry="loadTrades">
      <el-table :data="tableData" v-loading="loading" :empty-text="t('tradingP2P.emptyText')">
        <el-table-column :label="t('tradingMarket.colIndex')" width="80">
          <template #default="scope">
            {{ (page - 1) * pageSize + scope.$index + 1 }}
          </template>
        </el-table-column>
        <el-table-column prop="tradeNo" :label="t('tradingP2P.colTradeNo')" min-width="160" />
        <el-table-column prop="buyerName" :label="t('tradingP2P.colBuyerName')" min-width="140" />
        <el-table-column prop="sellerName" :label="t('tradingP2P.colSellerName')" min-width="140" />
        <el-table-column prop="quantity" :label="t('tradingP2P.colQuantity')" min-width="110">
          <template #default="{ row }">{{ formatNumber(row.quantity) }}</template>
        </el-table-column>
        <el-table-column prop="unitPrice" :label="t('tradingP2P.colUnitPrice')" min-width="110">
          <template #default="{ row }">{{ formatNumber(row.unitPrice) }}</template>
        </el-table-column>
        <el-table-column prop="totalAmount" :label="t('tradingP2P.colTotalAmount')" min-width="120">
          <template #default="{ row }">{{ formatNumber(row.totalAmount) }}</template>
        </el-table-column>
        <el-table-column prop="statusText" :label="t('tradingP2P.colStatus')" min-width="100">
          <template #default="{ row }">
            <StatusTag domain="trade" :status="row.status" />
          </template>
        </el-table-column>
        <el-table-column prop="createdAt" :label="t('tradingP2P.colCreateTime')" min-width="170">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column :label="t('tradingP2P.colOperation')" width="140" fixed="right">
          <template #default="{ row }">
            <div v-if="row.status === 0" class="action-buttons">
              <el-tooltip :disabled="admitted" :content="admissionBlockMessage" placement="top">
                <span>
                  <el-button link type="primary" :disabled="!admitted" @click="onConfirmTrade(row)">{{ t('common.confirm') }}</el-button>
                </span>
              </el-tooltip>
              <el-button link type="danger" @click="onCancelTrade(row)">{{ t('ordersManage.btnCancel') }}</el-button>
            </div>
            <span v-else class="action-placeholder">-</span>
          </template>
        </el-table-column>
      </el-table>

      <template #footer>
        <el-pagination
          v-model:current-page="page"
          v-model:page-size="pageSize"
          background
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next, jumper"
          :total="total"
          @size-change="onSizeChange"
          @current-change="onPageChange"
        />
      </template>
    </DataPanel>

    <el-dialog v-model="dialogVisible" :title="t('tradingP2P.dialogCreate')" width="520px" destroy-on-close>
      <el-form ref="dialogFormRef" :model="dialogForm" :rules="dialogRules" label-width="100px" scroll-to-error>
        <el-form-item :label="t('tradingP2P.colBuyerId')" prop="buyerId">
          <el-select
            v-model="dialogForm.buyerId"
            filterable
            remote
            reserve-keyword
            :remote-method="buyerSearch"
            :loading="buyerOptionsLoading"
            :placeholder="t('tradingP2P.buyerSelectPlaceholder')"
            maxlength="18"
            style="width: 100%"
          >
            <el-option
              v-for="option in buyerOptions"
              :key="option.userId"
              :label="option.label"
              :value="option.userId"
            />
          </el-select>
        </el-form-item>

        <el-form-item :label="t('tradingP2P.colQuantity')" prop="quantity">
          <el-input-number v-model="dialogForm.quantity" :min="0.01" :precision="2" :step="1" style="width: 100%" :placeholder="t('tradingP2P.enterQuantity')" />
          <span class="field-hint">{{ t('tradingP2P.quantityHintCoin') }}</span>
        </el-form-item>

        <!-- 2026-11-03：P2P 改为「碳币换碳币」，1 枚换 1 枚，无价格维度。
             单价输入已移除——填了后端也按 1 处理，展示它只会误导。 -->

        <div v-if="Number(dialogForm.quantity) > 0" class="p2p-estimate-card">
          <div class="p2p-estimate-label">{{ t('tradingP2P.estimatedTotal') }}</div>
          <div class="p2p-estimate-val">{{ formatNumber(Number(dialogForm.quantity)) }} <small>{{ t('common.unit_coin') || '碳币' }}</small></div>
        </div>

        <el-form-item :label="t('ordersManage.labelRemark')" prop="remark">
          <el-input v-model="dialogForm.remark" type="textarea" :rows="3" :placeholder="t('ordersManage.labelRemark') + ' (' + t('common.optional') + ')'" />
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="onCancel">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" @click="onSave">{{ t('common.create') }}</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.p2p-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.action-buttons {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}

.action-placeholder {
  color: var(--pen-faint);
  font-size: var(--fs-caption);
}

.p2p-estimate-card {
  margin: calc(-1 * var(--space-1)) 0 var(--space-4) 100px;
  padding: var(--space-2) var(--space-3);
  background: var(--pen-sunken);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.p2p-estimate-label {
  font-size: var(--fs-sub);
  color: var(--pen-muted);
}

.p2p-estimate-val {
  font-size: var(--fs-h1);
  font-weight: 500;
  color: var(--pen-ink);
  font-variant-numeric: tabular-nums;
}
</style>
