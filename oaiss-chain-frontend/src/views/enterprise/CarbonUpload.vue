<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 碳核算填报与凭证管理 (Carbon Accounting Upload)
 * 【路由地址】：/enterprise/carbon/upload
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 历史填报报告列表：分页展示草稿、待初审、审核通过、已驳回、已上链状态
 *   2. 搜索与筛选、首屏统计条
 *   3. 批量送审（勾选草稿后循环提交）与单条送审确认弹窗
 *   4. 删除草稿、修改被驳回报告、详情页深链跳转
 *   5. AI 减排诊断分析弹窗：调用 Copilot 大模型生成报告诊断与减排建议
 *   6. 报表单弹窗委托给 CarbonReportForm.vue（D-15-13 第一步拆分）
 * 【对应后端 Controller & API】：
 *   - CarbonController:
 *     * GET    /api/v1/carbon/my-reports          -> getMyReports() 查询历史报告
 *     * POST   /api/v1/carbon/reports             -> createReport()（由表单组件调用）
 *     * POST   /api/v1/carbon/reports/{id}/submit -> submitReport() 提交报告进入初审
 *     * DELETE /api/v1/carbon/reports/{id}        -> deleteReport() 删除草稿
 *     * GET    /api/v1/carbon/reports/{id}        -> getReport() 获取报告详情
 *   - DigitalSignatureController:
 *     * GET    /api/v1/signature/keypair          -> getKeyPair() 查询RSA密钥状态
 * ==============================================================================
 */
import { reactive, ref, computed, onMounted, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowRight, Clock, DataAnalysis, Document, Key, Link, Warning } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import { getMyReports, deleteReport, submitReport, getReport } from '../../api/carbon'
import { getKeyPair } from '../../api/signature'
import { useCertificateStatus } from '../../composables/useCertificateStatus'
import type { CarbonReportResponse, RsaKeyPairResponse } from '../../types'
import { formatDateTime, formatNumber } from '../../utils/format'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import FilterBar from '../../components/pen/FilterBar.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import StatusTag from '../../components/StatusTag.vue'
import TermTip from '../../components/TermTip.vue'
import EmptyHint from '../../components/EmptyHint.vue'
import AiAssistantFab from '../../components/AiAssistantFab.vue'
import CarbonAiAnalysisDialog from '../../components/CarbonAiAnalysisDialog.vue'
import CarbonReportForm from './CarbonReportForm.vue'
import { useAppStore } from '../../store'
import { useAiContext } from '../../composables/useAiContext'

const { t } = useI18n()
const router = useRouter()
const route = useRoute()
const appStore = useAppStore()
const { setAiContext, clearAiContext } = useAiContext()

// 准入证书门禁：无有效证书时禁止提交送审（后端以 7001 拒绝），
// 创建草稿不拦——草稿不产生对外证据。
const { admitted, blockReason } = useCertificateStatus()

/* ---------- AI 诊断弹窗：状态留在列表页，渲染与请求归 CarbonAiAnalysisDialog ---------- */
const aiAnalysisDialogVisible = ref(false)
const aiReportTarget = ref<CarbonReportResponse | null>(null)

/**
 * 打开 AI 分析弹窗（宿主页唯一入口）。
 *
 * 请求体组装、兜底口径与四个渲染分支都搬到了子组件；这里只负责
 * 「选中哪张报告」与「弹窗置真」。子组件 watch visible 由假变真时发起请求，
 * 因此触发时机与拆分前逐字等价。
 */
const onGenerateAiAnalysis = (report: CarbonReportResponse | null) => {
  if (!report) return
  aiReportTarget.value = report
  aiAnalysisDialogVisible.value = true
}

const searchForm = reactive({ title: '', accountingPeriod: '' })
const tableData = ref<CarbonReportResponse[]>([])
const loading = ref(false)
const currentPage = ref(1)
const pageSize = ref(10)
const total = ref(0)

/* ---------- 报表单弹窗：状态归列表页，表单与提交逻辑归 CarbonReportForm ---------- */
const dialogVisible = ref(false)
/** 非空时表示当前对话框处于「修改已有报告」模式，而非新建 */
const editingReportId = ref<number | null>(null)
const formMode = ref<'create' | 'edit'>('create')
/** 传给表单的初始数据：创建态为可选草稿，编辑态为已完成详情兜底的报告 */
const formInitial = ref<Partial<CarbonReportResponse> | null>(null)

const openAddDialog = (initial?: Partial<CarbonReportResponse> | null) => {
  editingReportId.value = null
  formMode.value = 'create'
  formInitial.value = initial ?? null
  dialogVisible.value = true
}

/* ---------- 送审弹窗与数字证书状态 ---------- */
const submitConfirmVisible = ref(false)
const pendingSubmitReport = ref<CarbonReportResponse | null>(null)
const enterpriseKeyPair = ref<RsaKeyPairResponse | null>(null)
const keyPairLoading = ref(false)
const submitProcessing = ref(false)

const openSubmitConfirm = async (row: CarbonReportResponse) => {
  pendingSubmitReport.value = row
  submitConfirmVisible.value = true
  keyPairLoading.value = true
  try {
    enterpriseKeyPair.value = await getKeyPair()
  } catch {
    enterpriseKeyPair.value = null
  } finally {
    keyPairLoading.value = false
  }
}

const confirmExecuteSubmit = async () => {
  if (!pendingSubmitReport.value || submitProcessing.value) return
  submitProcessing.value = true
  try {
    if (!ensureAdmitted()) {
      return
    }
    await submitReport(pendingSubmitReport.value.id)
    ElMessage.success(`${t('carbonUpload.submitSuccess')} ${t('nextSteps.afterSubmitReport')}`)
    submitConfirmVisible.value = false
    pendingSubmitReport.value = null
    await fetchData()
  } catch {
    ElMessage.error(t('carbonUpload.submitFailed'))
  } finally {
    submitProcessing.value = false
  }
}

const fetchData = async () => {
  loading.value = true
  try {
    const data = await getMyReports({
      pageNum: currentPage.value,
      pageSize: pageSize.value,
      title: searchForm.title || undefined,
      accountingPeriod: searchForm.accountingPeriod || undefined,
    })
    tableData.value = data.items || []
    total.value = data.total || 0
  } catch {
    ElMessage.error(t('carbonUpload.loadFailed'))
  } finally {
    loading.value = false
  }
}

const onQuery = () => { currentPage.value = 1; fetchData() }

const onResetQuery = () => {
  searchForm.title = ''
  searchForm.accountingPeriod = ''
  currentPage.value = 1
  fetchData()
}

/* ---------- 批量送审：勾选草稿报告后一次性提交 ---------- */
const selectedIds = ref<number[]>([])
const batchSubmitting = ref(false)

function toggleRowSelect(id: number, checked: boolean) {
  if (checked) {
    if (!selectedIds.value.includes(id)) selectedIds.value.push(id)
  } else {
    selectedIds.value = selectedIds.value.filter((x) => x !== id)
  }
}

/** 页头右上角按钮：索引 0 = 批量送审（索引 1 = 创建，由页面内按钮承担） */
async function onHeaderAction(index: number) {
  if (index === 0) await onBatchSubmit()
  else openAddDialog()
}

async function onBatchSubmit() {
  if (batchSubmitting.value) return
  if (selectedIds.value.length === 0) {
    ElMessage.warning(t('carbonUpload.batchNoneSelected'))
    return
  }
  try {
    await ElMessageBox.confirm(
      t('carbonUpload.batchConfirm', { count: selectedIds.value.length }),
      t('common.confirm'),
      { type: 'warning' },
    )
  } catch {
    return
  }
  if (!ensureAdmitted()) return
  batchSubmitting.value = true
  let ok = 0
  for (const id of [...selectedIds.value]) {
    try {
      await submitReport(id)
      ok += 1
    } catch {
      // 单条失败不阻断其余条目，最终按成功数汇总提示
    }
  }
  batchSubmitting.value = false
  selectedIds.value = []
  if (ok > 0) ElMessage.success(t('carbonUpload.batchSuccess', { count: ok }))
  if (ok < 1) ElMessage.error(t('carbonUpload.batchFailed'))
  await fetchData()
}
const onSizeChange = (size: number) => { pageSize.value = size; currentPage.value = 1; fetchData() }
const onCurrentChange = (page: number) => { currentPage.value = page; fetchData() }

/**
 * D13：打开编辑对话框，预填已有报告内容。
 *
 * 仅 DRAFT / REJECTED 可进入（后端也会二次校验）。
 * emissionData 原文直接回填并切到 JSON 模式——避免把已存的 JSON 强行解析成结构化行。
 *
 * ## 为什么还要再取一次详情
 *
 * 列表行（`my-reports`）理论上带 emissionData，但它同时服务看板、统计等多处，
 * 随时可能被裁剪字段，也可能因为列宽/分页策略只取摘要。
 * 编辑是「覆盖写」：一旦回填到空串，用户随手保存就会把原报告数据清空（GUI-03）。
 * 因此这里以详情接口为准，列表值只作为渲染前的兜底占位。
 *
 * 详情兜底留在列表页，因为它依赖 `getReport` 与列表数据；表单只接收 `initial`。
 */
const openEditDialog = async (row: CarbonReportResponse) => {
  const initial: Partial<CarbonReportResponse> = { ...row }
  if (!initial.emissionData) {
    try {
      const detail = await getReport(row.id)
      if (detail) {
        initial.accountingPeriod = initial.accountingPeriod || detail.accountingPeriod || ''
        initial.title = initial.title || detail.title || ''
        initial.calculationMethod = initial.calculationMethod || detail.calculationMethod || ''
        initial.attachments = initial.attachments || detail.attachments || ''
        initial.emissionData = detail.emissionData || ''
      }
    } catch (e) {
      console.warn('[carbon] 加载报告详情失败，编辑将基于列表数据', e)
    }
  }
  editingReportId.value = row.id
  formMode.value = 'edit'
  formInitial.value = initial
  dialogVisible.value = true
}

/** 表单保存成功（创建或更新）后刷新列表；弹窗关闭由表单自己发出 update:visible */
const onFormSaved = async (_report: CarbonReportResponse) => {
  await fetchData()
}

/**
 * 准入证书门禁前置检查。
 *
 * 后端对「无有效准入证书的企业提交报告」返回 7001。前端在三个提交入口
 * （单条提交 / 批量送审 / 表单提交）统一前置拦截，避免用户填完再被拒。
 * 注意：**创建草稿不拦**——草稿不产生对外证据，允许先起草。
 */
const ensureAdmitted = (): boolean => {
  if (admitted.value) return true
  ElMessage.warning(admissionBlockMessage.value)
  return false
}

const admissionBlockMessage = computed(() => {
  if (blockReason.value === 'expired') return t('admissionBanner.bodyExpired', { date: '-' })
  if (blockReason.value === 'revoked') return t('admissionBanner.bodyRevoked')
  return t('admissionBanner.bodyNone')
})

const onSubmitReport = async (row: CarbonReportResponse) => {
  if (!ensureAdmitted()) return
  try {
    await ElMessageBox.confirm(t('carbonUpload.confirmSubmit') + ' ' + row.reportNo + '？', t('common.confirm'), { type: 'warning' })
    await submitReport(row.id)
    ElMessage.success(`${t('carbonUpload.submitSuccess')} ${t('nextSteps.afterSubmitReport')}`)
    await fetchData()
  } catch (e) {
    if (e !== 'cancel') ElMessage.error(t('carbonUpload.submitFailed'))
  }
}

/**
 * D13：被驳回报告的「修改重提」入口。
 *
 * 后端只允许 DRAFT/REJECTED 编辑，修改后会重算四列并清空旧签名，
 * 提交时按最新内容重新签名。这里给用户一个轻量确认，主体编辑仍在详情抽屉完成。
 */
const openReviseDialog = async (row: CarbonReportResponse) => {
  try {
    await ElMessageBox.confirm(
      t('carbonUpload.reviseConfirm', { reportNo: row.reportNo }),
      t('carbonUpload.reviseTitle'),
      { type: 'warning', confirmButtonText: t('common.confirm'), cancelButtonText: t('common.cancel') },
    )
  } catch {
    return
  }
  // 打开编辑弹窗，预填该报告内容
  await openEditDialog(row)
}

const onDeleteReport = async (row: CarbonReportResponse) => {
  try {
    await ElMessageBox.confirm(t('carbonUpload.confirmDelete') + ' ' + row.reportNo + '？', t('common.confirm'), { type: 'warning' })
    await deleteReport(row.id)
    ElMessage.success(t('carbonUpload.deleteSuccess'))
    await fetchData()
  } catch (e) {
    if (e !== 'cancel') ElMessage.error(t('carbonUpload.deleteFailed'))
  }
}

/** 首屏统计条：全部由已加载的本页数据推导，不新增接口请求 */
const overviewStats = computed(() => {
  const rows = tableData.value
  const totalEmission = rows.reduce((sum, r) => sum + (Number(r.totalEmission) || 0), 0)
  const pending = rows.filter((r) => r.status === 1 || r.status === 2).length
  const onChain = rows.filter((r) => r.status === 5).length
  const signed = rows.filter((r) => !!r.signatureData).length

  return [
    {
      label: t('carbonUpload.statTotalEmission'),
      value: Number(totalEmission.toFixed(1)),
      unit: 'tCO2e',
      delta: t('carbonUpload.statRowsCount', { count: total.value }),
      tone: 'neu' as const,
      icon: DataAnalysis,
    },
    {
      label: t('carbonUpload.statPending'),
      value: pending,
      unit: t('carbonUpload.statUnitReports'),
      delta: t('carbonUpload.statPendingHint'),
      tone: pending > 0 ? ('neu' as const) : ('pos' as const),
      icon: Clock,
    },
    {
      label: t('carbonUpload.statOnChain'),
      value: onChain,
      unit: t('carbonUpload.statUnitReports'),
      delta: t('carbonUpload.statOnChainHint'),
      tone: 'pos' as const,
      icon: Link,
    },
    {
      label: t('carbonUpload.statSigned'),
      value: `${signed}/${rows.length || 0}`,
      unit: '',
      delta: t('carbonUpload.statSignedHint'),
      tone: signed > 0 ? ('pos' as const) : ('neu' as const),
      icon: Key,
    },
  ]
})

const viewDetail = (row: CarbonReportResponse) => {
  // 进详情前也写一次上下文：详情页返回列表后浮层仍能就当前报告提问。
  setAiContext({ page: 'carbon-upload', entityType: 'REPORT', entityId: row.id })
  router.push(`/enterprise/carbon/reports/${row.id}`)
}

/**
 * 报告详情页「修改并重新提交」会带 `?revise=<reportId>` 跳回本页。
 * 列表数据到位后按 id 找到该报告并直接打开编辑弹窗，省掉用户再找一次的步骤。
 * 找不到（已删除 / 权限变化）时静默降级为普通列表页，不弹错误。
 */
const applyReviseQuery = async () => {
  const raw = route.query.revise
  const reviseId = Number(Array.isArray(raw) ? raw[0] : raw)
  if (!Number.isFinite(reviseId) || reviseId <= 0) return
  const target = tableData.value.find((item) => item.id === reviseId)
  if (!target) return
  await openEditDialog(target)
  // 消费后清掉参数，避免刷新页面时反复弹窗
  const { revise: _revise, ...rest } = route.query
  await router.replace({ path: route.path, query: rest })
}

onMounted(async () => {
  await fetchData()
  await applyReviseQuery()
  // 由 15-05 删除：计算器并入后该键不再被写入
  // （本计划刻意保留这段：15-04 恒早于 15-05，此刻 CarbonFormulaCalculator.vue 仍存在，
  //  写「若计算器不存在则删除」的分支永远是死代码。删除责任显式移交 15-05 Task 2。）
  const cachedDraft = localStorage.getItem('oaiss_prefilled_carbon_draft')
  if (cachedDraft) {
    try {
      const parsed = JSON.parse(cachedDraft)
      localStorage.removeItem('oaiss_prefilled_carbon_draft')
      // 草稿原样转交给表单（表单内部按 JSON 原样回填，不做结构化重建）
      openAddDialog(parsed)
      ElMessage.success(t('carbonUpload.prefillLoadedTip'))
    } catch {
      // ignore
    }
  }
})

// 离开页面时清掉上下文：否则下一个进入的页面（或同一浏览器会话里的另一角色）
// 会带着上一张报告的主键去请求 /copilot/context。
onUnmounted(() => clearAiContext())
</script>

<template>
  <section class="upload-page pen-enter">
    <PageHeader
      :title="t('carbonUpload.pageTitle')"
      :description="t('pageHints.carbonUpload')"
      :crumbs="[t('carbonUpload.breadcrumbAccounting'), t('carbonUpload.breadcrumbUpload')]"
      :actions="[
        { label: t('carbonUpload.btnBatchSubmit'), variant: 'default', icon: Document, disabled: batchSubmitting },
        { label: t('common.create'), variant: 'primary' },
      ]"
      @action="onHeaderAction"
    />

    <StatStrip :items="overviewStats" :loading="loading" />

    <FilterBar :aria-label="t('carbonUpload.filterLabel')">
      <label class="pen-field">
        <span class="pen-field__label">{{ t('carbonUpload.colReportTitle') }}</span>
        <el-input v-model="searchForm.title" :placeholder="t('carbonUpload.enterReportTitle')" clearable @keyup.enter="onQuery" />
      </label>
      <label class="pen-field">
        <span class="pen-field__label">{{ t('carbonUpload.colAccountingPeriod') }}</span>
        <el-input v-model="searchForm.accountingPeriod" :placeholder="t('carbonUpload.enterAccountingPeriod')" clearable @keyup.enter="onQuery" />
      </label>
      <el-button type="primary" @click="onQuery">{{ t('common.search') }}</el-button>
      <el-button @click="onResetQuery">{{ t('common.reset') }}</el-button>
    </FilterBar>

    <DataPanel
      :title="t('carbonUpload.panelTitle')"
      :meta="t('carbonUpload.panelMeta', { total })"
    >
      <el-table :data="tableData" v-loading="loading" @row-dblclick="viewDetail">
        <template #empty>
          <EmptyHint
            :description="t('carbonUpload.emptyText')"
            :action-text="t('common.create')"
            @action="openAddDialog"
          />
        </template>
        <el-table-column prop="reportNo" :label="t('carbonUpload.colReportNo')" min-width="180" />
        <el-table-column prop="title" :label="t('carbonUpload.colReportTitle')" min-width="200" />
        <el-table-column prop="accountingPeriod" :label="t('carbonUpload.colAccountingPeriod')" min-width="120" />
        <el-table-column prop="totalEmission" :label="t('carbonUpload.colTotalEmission')" min-width="140">
          <template #header>
            <span>{{ t('carbonUpload.colTotalEmission') }}<TermTip term="tco2e" /></span>
          </template>
          <template #default="{ row }">{{ formatNumber(row.totalEmission) }}</template>
        </el-table-column>
        <el-table-column prop="statusText" :label="t('common.status')" min-width="100">
          <template #default="{ row }">
            <StatusTag domain="report" :status="row.status" />
          </template>
        </el-table-column>
        <el-table-column :label="t('carbonUpload.colSignature')" min-width="110">
          <template #header>
            <span>{{ t('carbonUpload.colSignature') }}<TermTip term="digitalSignature" /></span>
          </template>
          <template #default="{ row }">
            <el-tag v-if="row.signatureData" type="success"><el-icon><Key /></el-icon> {{ t('carbonUpload.signed') }}</el-tag>
            <el-tag v-else type="info">— {{ t('carbonUpload.unsigned') }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="reviewerName" :label="t('carbonUpload.colReviewer')" min-width="120" />
        <el-table-column prop="createdAt" :label="t('common.createTime')" min-width="180">
          <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column :label="t('common.operation')" width="200" fixed="right">
          <template #default="{ row }">
            <span v-if="selectedIds.includes(row.id)" class="row-selected-mark" aria-hidden="true" />
            <el-checkbox
              v-if="row.status === 0"
              :model-value="selectedIds.includes(row.id)"
              :aria-label="`${t('carbonUpload.selectRow')} ${row.reportNo}`"
              @change="(v: boolean) => toggleRowSelect(row.id, v)"
            />
            <span v-else class="row-selected-placeholder" aria-hidden="true" />
            <el-button link type="primary" @click="viewDetail(row)">{{ t('carbonUpload.viewDetail') }}</el-button>
            <!-- 提交入口：草稿(0) 与 已驳回(4) 都可提交。
                 后端 ReportStatusEnum.isSubmittable() 本就允许 REJECTED，
                 早前后端写死 status===0，导致被驳回报告改完无处送审（GUI-04）。 -->
            <el-button
              v-if="row.status === 0 || row.status === 4"
              link
              type="primary"
              @click="openSubmitConfirm(row)"
            >{{ t('common.submit') }}</el-button>
            <!-- D13：被驳回的报告可「修改重提」，不再只能删除重建 -->
            <el-button
              v-if="row.status === 4"
              link
              type="warning"
              @click="openReviseDialog(row)"
            >{{ t('carbonUpload.reviseAndResubmit') }}</el-button>
            <el-button v-if="row.status === 0" link type="danger" @click="onDeleteReport(row)">{{ t('common.delete') }}</el-button>
          </template>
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

    <!-- 报表单弹窗：表单状态与提交逻辑全部在 CarbonReportForm 内部（D-15-13 第一步） -->
    <CarbonReportForm
      v-model:visible="dialogVisible"
      :mode="formMode"
      :report-id="editingReportId"
      :initial="formInitial"
      @saved="onFormSaved"
    />

    <!-- AI 智能碳盘查与排放归因分析弹窗：渲染与请求在 CarbonAiAnalysisDialog -->
    <CarbonAiAnalysisDialog
      v-model:visible="aiAnalysisDialogVisible"
      :report="aiReportTarget"
    />

    <!-- 送审与数字签名确认弹窗 (ELI5 可视化签名确认) -->
    <el-dialog
      v-model="submitConfirmVisible"
      :title="t('submitConfirm.dialogTitle')"
      width="560px"
      destroy-on-close
    >
      <div v-loading="keyPairLoading" class="submit-confirm-body">
        <p class="submit-confirm-text">
          {{ t('submitConfirm.confirmText', { title: pendingSubmitReport?.title || '' }) }}
        </p>

        <!-- 证书状态卡片：有私钥证书 -->
        <div v-if="enterpriseKeyPair" class="cert-status-card cert-status-card--active">
          <div class="cert-status-header">
            <span class="cert-icon"><el-icon><Key /></el-icon></span>
            <strong>{{ t('submitConfirm.hasKeyTitle') }}</strong>
          </div>
          <p class="cert-desc">{{ t('submitConfirm.hasKeyDesc') }}</p>
          <div class="cert-meta">
            <div><span>{{ t('submitConfirm.certAlgorithm') }}:</span> <code>RSA-2048 / SHA256</code></div>
            <div><span>{{ t('submitConfirm.certKeyId') }}:</span> <code>#{{ enterpriseKeyPair.id }}</code></div>
          </div>
        </div>

        <!-- 证书状态卡片：尚未生成私钥证书 -->
        <div v-else class="cert-status-card cert-status-card--warning">
          <div class="cert-status-header">
            <span class="cert-icon"><el-icon><Warning /></el-icon></span>
            <strong>{{ t('submitConfirm.noKeyTitle') }}</strong>
          </div>
          <p class="cert-desc">{{ t('submitConfirm.noKeyDesc') }}</p>
          <router-link to="/enterprise/user/profile" class="cert-link" style="display: inline-flex; align-items: center; gap: 4px;">
            <span>{{ t('submitConfirm.noKeyAction') }}</span>
            <el-icon :size="12"><ArrowRight /></el-icon>
          </router-link>
        </div>
      </div>

      <template #footer>
        <el-button @click="submitConfirmVisible = false" :disabled="submitProcessing">
          {{ t('common.cancel') }}
        </el-button>
        <el-button
          type="primary"
          :loading="submitProcessing"
          @click="confirmExecuteSubmit"
        >
          {{ t('submitConfirm.confirmBtn') }}
        </el-button>
      </template>
    </el-dialog>

    <AiAssistantFab :role="appStore.role" page="carbon-upload" entity-type="REPORT" />
  </section>
</template>

<style scoped>
.upload-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.section-card {
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

/* 操作列：勾选框与操作链接同一行基线对齐 */
.row-selected-mark {
  display: none;
}

.row-selected-placeholder {
  display: inline-block;
  width: 14px;
}

@media (max-width: 768px) {
  .upload-page {
    gap: 12px;
  }

  .search-form :deep(.el-input) {
    width: 100%;
  }
}

/* ---------- 送审数字签名确认卡片 ---------- */
.submit-confirm-body {
  padding: 4px 0;
}

.submit-confirm-text {
  margin: 0 0 14px;
  font-size: var(--text-base);
  color: var(--color-text);
  line-height: 1.6;
}

.cert-status-card {
  padding: 14px 16px;
  border-radius: 10px;
  margin-bottom: 8px;
}

.cert-status-card--active {
  background: rgba(20, 167, 154, 0.08);
  border: 1px solid rgba(20, 167, 154, 0.35);
}

.cert-status-card--warning {
  background: rgba(230, 162, 60, 0.08);
  border: 1px solid rgba(230, 162, 60, 0.35);
}

.cert-status-header {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 15px;
  margin-bottom: 6px;
}

.cert-desc {
  margin: 0 0 10px;
  font-size: var(--text-sm);
  color: var(--color-text-muted);
  line-height: 1.6;
}

.cert-meta {
  display: flex;
  gap: 16px;
  font-size: var(--text-sm);
  color: var(--color-text-muted);
}

.cert-meta code {
  background: rgba(0, 0, 0, 0.06);
  padding: 2px 6px;
  border-radius: 4px;
  color: var(--el-color-primary);
}

.cert-link {
  display: inline-block;
  color: var(--el-color-primary);
  font-weight: 500;
  text-decoration: none;
  font-size: var(--text-sm);
}

.cert-link:hover {
  text-decoration: underline;
}
</style>