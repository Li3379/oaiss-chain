<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 碳核算报告详情 (Carbon Report Detail)
 * 【路由地址】：/enterprise/carbon/reports/:id
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 核算结果概览：报告编号、企业名称、核算周期、总排量、直接/间接排放、配额核发与判定
 *   2. 原始数据明细：国标多参数模型结构化表格（发电28参/电网12参）或通用范围清单优雅回退
 *   3. 数字签名与防篡改：签名算法、验签状态徽标、RSA签名串及复制
 *   4. 审核历史与意见：四步流转时间线（草稿→送审→初审→上链）及驳回修改意见
 *   5. 佐证材料附件：凭据清单、大小、SHA-256哈希与MinIO预签名安全下载
 *   6. 链上存证状态：存证生效状态与上链时间（严格遵守Phase 8 R1安全边界，HISTORICAL_MOCK告警）
 *   7. 报告双导出操作：导出Excel标准带参文件、导出PDF矢量打印
 * 【数据来源】：
 *   - CarbonController: GET /api/v1/carbon/reports/{id} -> getReport()
 *   - CarbonController: GET /api/v1/carbon/reports/{id}/export/excel -> exportReportExcel()
 *   - FileController: GET /api/v1/file/presigned-url -> getPresignedUrl()
 * 【刻意不展示】：严格遵守 Phase 8 R1 边界（D-10-06 / T-10-03），企业端视图仅呈现业务存证生效结论与上链时间。
 * ==============================================================================
 */
import { ref, computed, watch, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import {
  Download,
  Printer,
  Back,
  Document,
  CopyDocument,
} from '@element-plus/icons-vue'
import { getReport, exportReportExcel } from '../../api/carbon'
import { getPresignedUrl } from '../../api/file'
import type { CarbonReportResponse, ChainReportVersion } from '../../types'
import { formatAttachmentSize, formatChainTime, formatDateTime, formatNumber } from '../../utils/format'
import PageHeader, { type PageHeaderAction } from '../../components/pen/PageHeader.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import StatusTag from '../../components/StatusTag.vue'
import EmissionDataPanel from '../../components/EmissionDataPanel.vue'
import AiAssistantFab from '../../components/AiAssistantFab.vue'
import { useAppStore } from '../../store'
import { useAiContext } from '../../composables/useAiContext'
import { methodLabel, isUnlabeledMethod } from '../../config/reportMethod'

const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const appStore = useAppStore()
const { setAiContext, clearAiContext } = useAiContext()

const reportId = computed(() => Number(route.params.id))
const loading = ref(false)
const report = ref<CarbonReportResponse | null>(null)
/**
 * 是否是「没加载出来」而不是「确实没有这份报告」。
 * 网络中断或 5xx 时说「未找到该报告」等于替服务器下了结论。
 */
const loadFailed = ref(false)
const exportingExcel = ref(false)
const downloadingAttachment = ref('')

/**
 * 口径展示（REQ-P-10 / 判据 7）。
 *
 * 存量报告可能带自由文本口径或空值：空/未知一律显示「未标注口径」，
 * 并把原始文本附注出来——既不改写，也不包装成国标核算。
 */
const methodUnlabeled = computed(() => isUnlabeledMethod(report.value?.calculationMethod))
const legacyMethodRaw = computed(() => (report.value?.calculationMethod || '').trim())

/**
 * AC-1：这次验签命中的是不是「历史密钥」。
 *
 * 判据用后端验签结果里的 signatureKeyStatus（0=revoked / 2=expired），
 * **不**读 carbon_report.signature_key_id 列——列可能是 NULL（未回填）或过时。
 * 命中历史钥不等于异常：它证明的是「这份签名是轮换前那把钥产生的」，
 * 而原来那句「验签通过（防篡改有效）」在这里既不完整也不准确。
 */
const historicalKeyVersion = computed<number | null>(() => {
  const status = report.value?.signatureKeyStatus
  const version = report.value?.signatureKeyVersion
  if (status === 0 || status === 2) {
    return typeof version === 'number' ? version : null
  }
  return null
})

/**
 * AC-1：`signatureValid === false` 里「没法判」的那几种。
 *
 * 后端把密钥缺失/不可解码/校验异常也判 false（fail-closed，审核闸门依赖它），
 * 但它们不是篡改证据。不分开就会出现「钥被删了 → 页面指控用户篡改」——
 * 一句假陈述，和本方案要消灭的「列表与弹窗各说一套」是同一类问题。
 */
const signatureUnverifiable = computed(() => {
  if (report.value?.signatureValid !== false) return false
  return ['NO_KEY_FOR_USER', 'KEY_UNUSABLE', 'VERIFICATION_ERROR']
    .includes(report.value?.signatureVerificationReason || '')
})

/** 解析国标参数输入 */
interface NationalStandardInputs {
  templateType?: string
  // 发电 28 参
  rawCoalFc?: number
  rawCoalNcv?: number
  rawCoalCc?: number
  rawCoalOf?: number
  cleanedCoalFc?: number
  cleanedCoalNcv?: number
  cleanedCoalCc?: number
  cleanedCoalOf?: number
  otherWashedCoalFc?: number
  otherWashedCoalNcv?: number
  otherWashedCoalCc?: number
  otherWashedCoalOf?: number
  briquetteFc?: number
  briquetteNcv?: number
  briquetteCc?: number
  briquetteOf?: number
  otherCoalFc?: number
  otherCoalNcv?: number
  otherCoalCc?: number
  otherCoalOf?: number
  carbonateConsumed?: number
  desulfEmissionFactor?: number
  desulfConversionRate?: number
  purchasedElectricity?: number
  electricityEmissionFactor?: number
  // 电网 12 参
  gridEmissionFactor?: number
  generationVolume?: number
  importedElectricity?: number
  exportedElectricity?: number
  soldElectricity?: number
  recCapacity?: number
  recRecovery?: number
  repCapacity?: number
  repRecovery?: number
  // 通用
  reportingYear?: number
  enterpriseName?: string
  outputQuantity?: number
}

const nationalInputs = computed<NationalStandardInputs | null>(() => {
  const raw = report.value?.emissionData
  if (!raw) return null
  try {
    const parsed = JSON.parse(raw)
    if (parsed && typeof parsed === 'object' && parsed.nationalStandardInputs) {
      return parsed.nationalStandardInputs as NationalStandardInputs
    }
    return null
  } catch {
    return null
  }
})

/** 发电燃料明细表格数据 */
const powGenFuelRows = computed(() => {
  const inp = nationalInputs.value
  if (!inp || inp.templateType !== 'POWGEN_25') return []
  return [
    {
      name: '原煤',
      fc: inp.rawCoalFc,
      ncv: inp.rawCoalNcv,
      cc: inp.rawCoalCc,
      of: inp.rawCoalOf,
    },
    {
      name: '洗精煤',
      fc: inp.cleanedCoalFc,
      ncv: inp.cleanedCoalNcv,
      cc: inp.cleanedCoalCc,
      of: inp.cleanedCoalOf,
    },
    {
      name: '其他洗煤',
      fc: inp.otherWashedCoalFc,
      ncv: inp.otherWashedCoalNcv,
      cc: inp.otherWashedCoalCc,
      of: inp.otherWashedCoalOf,
    },
    {
      name: '型煤',
      fc: inp.briquetteFc,
      ncv: inp.briquetteNcv,
      cc: inp.briquetteCc,
      of: inp.briquetteOf,
    },
    {
      name: '其他燃料',
      fc: inp.otherCoalFc,
      ncv: inp.otherCoalNcv,
      cc: inp.otherCoalCc,
      of: inp.otherCoalOf,
    },
  ]
})

/** 佐证材料附件列表解析 */
interface ReportAttachment {
  name: string
  objectName: string
  size: number
  hash?: string
  downloadable: boolean
}

function inferObjectNameFromUrl(rawUrl: string): string {
  if (!rawUrl) return ''
  let pathname = ''
  try {
    pathname = new URL(rawUrl, window.location.origin).pathname
  } catch {
    return ''
  }
  const segments = pathname.split('/').filter(Boolean)
  if (segments.length < 2) return ''
  return segments
    .slice(1)
    .map((segment) => {
      try {
        return decodeURIComponent(segment)
      } catch {
        return segment
      }
    })
    .join('/')
}

const parsedAttachments = computed<ReportAttachment[]>(() => {
  const raw = report.value?.attachments
  if (!raw) return []
  let parsed: unknown
  try {
    parsed = JSON.parse(raw)
  } catch {
    return []
  }
  if (!Array.isArray(parsed)) return []
  return parsed.flatMap((item, index): ReportAttachment[] => {
    const record: Record<string, unknown> =
      typeof item === 'string'
        ? { url: item }
        : item && typeof item === 'object'
          ? (item as Record<string, unknown>)
          : {}
    if (Object.keys(record).length === 0) return []
    const url = typeof record.url === 'string' ? record.url : ''
    const explicitObjectName = typeof record.objectName === 'string' ? record.objectName.trim() : ''
    const objectName = explicitObjectName || inferObjectNameFromUrl(url)
    const size = Number(record.size)
    return [
      {
        name:
          typeof record.name === 'string' && record.name.trim()
            ? record.name
            : objectName.split('/').pop() || `attachment-${index + 1}`,
        objectName,
        size: Number.isFinite(size) ? size : 0,
        hash: typeof record.hash === 'string' ? record.hash : undefined,
        downloadable: Boolean(objectName),
      },
    ]
  })
})

/** 审核流转时间线 */
const timelineActive = computed(() => {
  const status = report.value?.status
  if (status === 5) return 4 // 已上链
  if (status === 3) return 3 // 已通过
  if (status === 4) return 2 // 已驳回
  if (status === 1 || status === 2) return 2 // 待审核/初审中
  return 1 // 草稿
})

/** 配额判定徽标颜色 */
const quotaTone = (judgement: string | null | undefined): 'success' | 'danger' | 'info' => {
  if (judgement === 'SURPLUS') return 'success'
  if (judgement === 'SHORTFALL') return 'danger'
  return 'info'
}

/** 复制签名摘要 */
const onCopySignature = async () => {
  if (!report.value?.signatureData) return
  try {
    await navigator.clipboard.writeText(report.value.signatureData)
    ElMessage.success(t('carbonReportDetail.copyDigestSuccess'))
  } catch {
    // 剪贴板异常回退
    ElMessage.info(report.value.signatureData)
  }
}

/** 下载附件 */
const onDownloadAttachment = async (item: ReportAttachment) => {
  if (!item.downloadable || downloadingAttachment.value) return
  downloadingAttachment.value = item.objectName
  try {
    const signedUrl = await getPresignedUrl(item.objectName)
    const link = document.createElement('a')
    link.href = signedUrl
    link.target = '_blank'
    link.rel = 'noopener noreferrer'
    link.download = item.name
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
  } catch {
    ElMessage.error(t('carbonReportDetail.downloadAttachmentFailed'))
  } finally {
    downloadingAttachment.value = ''
  }
}

/** 导出 Excel */
const onExportExcel = async () => {
  if (!report.value?.id || exportingExcel.value) return
  exportingExcel.value = true
  try {
    const blob = await exportReportExcel(report.value.id)
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `碳核算报告_${report.value.reportNo || report.value.id}.xlsx`
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    URL.revokeObjectURL(url)
    ElMessage.success(t('carbonReportDetail.exportExcelSuccess'))
  } catch (error) {
    // 后端对两数报告是**永久性拒绝**：
    // 「本报告未使用国标参数模板，不支持导出为国标核算参数表」。
    // 原实现只弹一句「导出 Excel 报告失败，请重试」——重试永远不会成功，
    // 等于把用户引向死循环。这里改为优先透传后端的真实原因，
    // 拿不到原因（网络层失败）时才用兜底文案。
    ElMessage.error(extractServerMessage(error) || t('carbonReportDetail.exportExcelFailed'))
  } finally {
    exportingExcel.value = false
  }
}

/** 从 axios 错误里尽量取出后端给的原因。
 *  优先读拦截器挂上的 serverMessage（blob 响应体已被消费，response.data 只剩 Blob），
 *  其次读 ApiResponse.message。 */
function extractServerMessage(error: unknown): string | null {
  const e = error as { serverMessage?: unknown; response?: { data?: unknown } }
  if (typeof e?.serverMessage === 'string' && e.serverMessage.trim()) return e.serverMessage
  const payload = e?.response?.data
  if (payload && typeof payload === 'object') {
    const msg = (payload as { message?: unknown }).message
    if (typeof msg === 'string' && msg.trim()) return msg
  }
  return null
}

/** 导出 PDF（@media print） */
const onPrintPdf = () => {
  window.print()
}

/** 页头操作按钮 */
const headerActions = computed<PageHeaderAction[]>(() => [
  {
    label: t('carbonReportDetail.btnExportExcel'),
    variant: 'primary',
    icon: Download,
    loading: exportingExcel.value,
  },
  {
    label: t('carbonReportDetail.btnExportPdf'),
    variant: 'default',
    icon: Printer,
  },
  {
    label: t('carbonReportDetail.backToList'),
    variant: 'default',
    icon: Back,
  },
])

const handleHeaderAction = (index: number) => {
  if (index === 0) void onExportExcel()
  else if (index === 1) onPrintPdf()
  else if (index === 2) router.push('/enterprise/carbon/upload')
}

function formatRatioPercent(val: unknown): string {
  if (val === null || val === undefined || val === '') return '-'
  const num = Number(val)
  if (isNaN(num)) return '-'
  const pct = num <= 1.0 ? num * 100 : num
  return `${pct.toFixed(2)}%`
}

function onReviseReport() {
  if (report.value) {
    router.push({
      path: '/enterprise/carbon/upload',
      query: { revise: String(report.value.id) },
    })
  }
}

const loadReport = async () => {
  if (!reportId.value) {
    report.value = null
    loadFailed.value = false
    return
  }
  try {
    loading.value = true
    report.value = await getReport(reportId.value)
    loadFailed.value = false
  } catch (error: unknown) {
    report.value = null
    // 有响应（4xx 业务错误）说明服务器明确答复了「没有/无权」；
    // 无响应（断网）或 5xx 只能说「没加载出来」。
    const status = (error as { response?: { status?: number } })?.response?.status
    loadFailed.value = status === undefined || status >= 500
  } finally {
    loading.value = false
  }
}

watch(reportId, () => { void loadReport() }, { immediate: true })

/* ==================== 上链履历（REQ-S4-05 / D-22-05 / §S5）==================== */

/**
 * 折叠区展开状态。初值空数组 = **默认收起**——这正是「不展开就不打 Fabric」的起点。
 */
const historyExpanded = ref<string[]>([])

/**
 * 是否已经拿到过履历结果（成功或失败都算）。
 *
 * 用途：区分「还没请求」与「请求过但结果为空」。没有它时，`versions === null`
 * 既可能是「尚未展开」也可能是「请求失败」，两者都要走 error 态就无法区分。
 */
const historyRequested = ref(false)
const historyLoading = ref(false)

/**
 * 履历版本。**类型必须是 `ChainReportVersion[] | null`，不能初始化为 `[]`**。
 *
 * <p>`null` → 「取不到」（请求失败 / 后端吞了 BlockchainException / 从未请求）；
 * `[]` → 「查到了，链上确实一个版本都没有」。</p>
 *
 * <p>若初始化为 `[]`，那么 `versions.length === 0` 在 Fabric 掉线时也恒成立，
 * 页面会显示中性的「链上暂无该报告的版本记录」——把「取不到」伪装成「确实没有」，
 * 正是 T-22-16 声称要消除的混同，而那时其余所有用例仍然全绿。</p>
 */
const chainVersions = ref<ChainReportVersion[] | null>(null)

/** 四态：loading → error → empty → populated（error 先于 empty 判定） */
const chainHistoryState = computed<'loading' | 'error' | 'empty' | 'populated'>(() => {
  if (historyLoading.value) return 'loading'
  const versions = chainVersions.value
  if (versions === null || versions === undefined) return 'error'
  return versions.length === 0 ? 'empty' : 'populated'
})

/** 版本数提示二选一（§S5：不并排、不加第三句计数） */
const chainVersionCount = computed(() => chainVersions.value?.length ?? 0)

/**
 * 倒序表格行：最新在第 1 行，版本号从总数递减到 1。
 *
 * 后端已按「最新在前」返回，这里只负责把绝对版本号配上——
 * 版本号是**位置事实**（第 n 版 = 第 n 次上链），不是数组下标。
 */
const chainHistoryRows = computed(() => {
  const versions = chainVersions.value ?? []
  const total = versions.length
  return versions.map((version, index) => ({ version, number: total - index }))
})

/** 快照版本 → 文案；未知值原样显示（§S5） */
function schemaVersionText(schemaVersion?: string | null): string {
  if (schemaVersion === 'v1') return t('chainHistory.schemaV1')
  if (schemaVersion === 'v2') return t('chainHistory.schemaV2')
  return schemaVersion || '—'
}

/**
 * 请求链上履历（只应在展开时调用）。
 *
 * <p><b>失败时把 chainVersions 置 null，不置空数组：</b>这是 error 态与 empty 态
 * 的唯一区分点。异常不能吞成 `[]`，否则前端无法把「Fabric 取不到」讲给用户。</p>
 */
async function loadChainHistory(): Promise<void> {
  if (!reportId.value) return
  historyLoading.value = true
  historyRequested.value = true
  try {
    const detail = await getReport(reportId.value, { includeChainHistory: true })
    // 后端在链码异常时把 chainVersions 留 null（详情主数据仍成功返回），
    // 因此「请求成功但没有字段」= 取不到，必须是 null 而不是 []
    chainVersions.value = detail?.chainVersions ?? null
  } catch {
    chainVersions.value = null
  } finally {
    historyLoading.value = false
  }
}

/**
 * 展开即请求，且只请求一次。
 *
 * <p>收起不发请求；重复展开不重复请求（用户点「刷新」才重试）。
 * 报告切换（路由参数变化）时清空，避免上一份报告的履历显示在下一份上。</p>
 *
 * <p>用 {@code watch} 而不是 {@code el-collapse} 的 {@code @change}：两者语义等价，
 * 但 watcher 让「展开 → 请求」这条链在测试里可以直接由 ref 赋值驱动，
 * 不必依赖组件库事件签名（那层一旦变化，测试会静默退化成不验任何东西）。</p>
 */
watch(historyExpanded, (names) => {
  if (!names || names.length === 0) return
  if (historyRequested.value) return
  void loadChainHistory()
})

watch(reportId, () => {
  historyExpanded.value = []
  historyRequested.value = false
  historyLoading.value = false
  chainVersions.value = null
})

/**
 * AI 上下文：本页是「当前实体」最完整的宿主——实体主键直接来自路由参数，
 * 不需要用户先选中某一行。报告加载成功才写入，避免把拼不出 / 不存在的 id 送进
 * `GET /copilot/context`（后端会按归属校验，无效 id 只会换来一次 404）。
 */
watch(report, (next) => {
  if (next?.id) {
    setAiContext({ page: 'carbon-report-detail', entityType: 'REPORT', entityId: next.id })
  } else {
    clearAiContext()
  }
})

onUnmounted(() => clearAiContext())
</script>

<template>
  <section class="detail-page pen-enter" v-loading="loading">
    <PageHeader
      :title="report?.title || t('carbonReportDetail.title')"
      :description="t('carbonReportDetail.description')"
      :crumbs="[t('carbonReportDetail.breadcrumbCarbon'), t('carbonReportDetail.breadcrumbDetail')]"
      :actions="headerActions"
      @action="handleHeaderAction"
    />

    <template v-if="report">
      <!-- 分区 1：核算结果概览 (Overview) -->
      <DataPanel :title="t('carbonReportDetail.sectionOverview')">
        <template #actions>
          <StatusTag domain="report" :status="report.status" size="large" />
        </template>
        <div class="detail-body">
          <!-- 核心排量指标大卡 -->
          <div class="metrics-grid">
            <div class="metric-card metric-card--total">
              <span class="metric-card__label">{{ t('carbonUpload.colTotalEmission') }}</span>
              <div class="metric-card__value">
                <strong>{{ formatNumber(report.totalEmission) }}</strong>
                <span class="metric-card__unit">tCO₂e</span>
              </div>
            </div>
            <div class="metric-card">
              <span class="metric-card__label">{{ t('carbonReportDetail.scope1Emission') }}</span>
              <div class="metric-card__value">
                <span>{{ formatNumber(report.scope1Emission) }}</span>
                <span class="metric-card__unit">tCO₂e</span>
              </div>
            </div>
            <div class="metric-card">
              <span class="metric-card__label">{{ t('carbonReportDetail.scope2Emission') }}</span>
              <div class="metric-card__value">
                <span>{{ formatNumber(report.scope2Emission) }}</span>
                <span class="metric-card__unit">tCO₂e</span>
              </div>
            </div>
          </div>

          <!-- 结构化信息网格 -->
          <el-descriptions :column="2" border class="overview-descriptions">
            <el-descriptions-item :label="t('carbonUpload.colReportNo')">
              {{ report.reportNo }}
            </el-descriptions-item>
            <el-descriptions-item :label="t('carbonReportDetail.enterpriseName')">
              {{ report.enterpriseName || '-' }}
            </el-descriptions-item>
            <el-descriptions-item :label="t('carbonUpload.colAccountingPeriod')">
              {{ report.accountingPeriod }}
            </el-descriptions-item>
            <el-descriptions-item :label="t('carbonReportDetail.submittedAt')">
              {{ formatDateTime(report.createdAt) }}
            </el-descriptions-item>
            <el-descriptions-item :label="t('carbonReportDetail.calculationMethod')" :span="2">
              <!--
                REQ-P-10 / 判据 7 / T-15-50：口径如实反解，**不得**再兜底成国标标准名。
                空值或未知自由文本一律显示「未标注口径」，下方附注原始内容（不改写）。
              -->
              <span data-testid="detail-calculation-method">{{ methodLabel(report.calculationMethod) }}</span>
              <p v-if="methodUnlabeled" class="method-legacy-note" data-testid="detail-method-legacy-note">
                {{ t('reportMethod.legacyNote', { raw: legacyMethodRaw || t('reportMethod.legacyEmpty') }) }}
              </p>
            </el-descriptions-item>

            <!-- 配额发放状态展示：审核通过或核发后呈现 -->
            <template v-if="report.quotaAllocatedAmount != null">
              <el-descriptions-item :label="t('carbonReportDetail.quotaAllocated')">
                <strong>{{ formatNumber(report.quotaAllocatedAmount) }}</strong> tCO₂e
              </el-descriptions-item>
              <el-descriptions-item :label="t('carbonReportDetail.quotaJudgement')">
                <el-tag :type="quotaTone(report.quotaJudgement)" size="small">
                  {{
                    report.quotaJudgement === 'SURPLUS'
                      ? t('carbonReportDetail.quotaSurplus')
                      : report.quotaJudgement === 'SHORTFALL'
                        ? t('carbonReportDetail.quotaShortfall')
                        : report.quotaJudgement
                  }}
                </el-tag>
                <template v-if="report.quotaSurplusOrGap != null">
                  <span class="quota-balance-text">
                    （{{ report.quotaSurplusOrGap >= 0 ? '+' : '' }}{{ formatNumber(report.quotaSurplusOrGap) }} tCO₂e）
                  </span>
                </template>
              </el-descriptions-item>
            </template>
          </el-descriptions>
        </div>
      </DataPanel>

      <!-- 分区 2：原始数据明细 (Raw Accounting Data) -->
      <DataPanel :title="t('carbonReportDetail.sectionRawData')">
        <div class="detail-body">
          <!-- 国标发电 28 参模型 -->
          <template v-if="nationalInputs?.templateType === 'POWGEN_25'">
            <div class="model-badge">
              <el-tag type="primary" effect="plain">{{ t('carbonReportDetail.modelPowGen') }}</el-tag>
            </div>

            <!-- 化石燃料燃烧 5 煤种明细表 -->
            <h4 class="sub-section-title">{{ t('carbonReportDetail.tabFossilFuel') }}</h4>
            <el-table :data="powGenFuelRows" size="small" border class="param-table">
              <el-table-column prop="name" label="燃料种类" min-width="120" />
              <el-table-column label="消耗量 (t)" min-width="120" align="right">
                <template #default="{ row }">{{ formatNumber(row?.fc, '-', 4) }}</template>
              </el-table-column>
              <el-table-column label="低位发热量 (kJ/kg)" min-width="140" align="right">
                <template #default="{ row }">{{ formatNumber(row?.ncv, '-', 2) }}</template>
              </el-table-column>
              <el-table-column label="单位热值含碳量 (tC/TJ)" min-width="160" align="right">
                <template #default="{ row }">{{ formatNumber(row?.cc, '-', 4) }}</template>
              </el-table-column>
              <el-table-column label="碳氧化率 (%)" min-width="120" align="right">
                <template #default="{ row }">{{ formatRatioPercent(row?.of) }}</template>
              </el-table-column>
            </el-table>

            <!-- 脱硫过程与电力信息 -->
            <div class="param-split-grid">
              <div>
                <h4 class="sub-section-title">{{ t('carbonReportDetail.tabDesulfurization') }}</h4>
                <el-descriptions :column="1" border size="small">
                  <el-descriptions-item label="脱硫剂消耗量 (t)">
                    {{ formatNumber(nationalInputs.carbonateConsumed, '-', 4) }}
                  </el-descriptions-item>
                  <el-descriptions-item label="脱硫剂排放因子 (tCO₂/t)">
                    {{ formatNumber(nationalInputs.desulfEmissionFactor, '-', 4) }}
                  </el-descriptions-item>
                  <el-descriptions-item label="脱硫转化率 (%)">
                    {{ formatRatioPercent(nationalInputs.desulfConversionRate) }}
                  </el-descriptions-item>
                </el-descriptions>
              </div>

              <div>
                <h4 class="sub-section-title">{{ t('carbonReportDetail.tabPurchasedElectricity') }}</h4>
                <el-descriptions :column="1" border size="small">
                  <el-descriptions-item label="净购入电量 (MWh)">
                    {{ formatNumber(nationalInputs.purchasedElectricity, '-', 2) }}
                  </el-descriptions-item>
                  <el-descriptions-item label="电网排放因子 (tCO₂/MWh)">
                    {{ formatNumber(nationalInputs.electricityEmissionFactor, '-', 4) }}
                  </el-descriptions-item>
                  <el-descriptions-item label="发电量 (MWh)">
                    {{ formatNumber(nationalInputs.outputQuantity, '-', 2) }}
                  </el-descriptions-item>
                </el-descriptions>
              </div>
            </div>
          </template>

          <!-- 国标电网 12 参模型 -->
          <template v-else-if="nationalInputs?.templateType === 'POWERGRID_9'">
            <div class="model-badge">
              <el-tag type="primary" effect="plain">{{ t('carbonReportDetail.modelPowerGrid') }}</el-tag>
            </div>

            <div class="param-split-grid">
              <div>
                <h4 class="sub-section-title">{{ t('carbonReportDetail.tabPowerGridLoss') }}</h4>
                <el-descriptions :column="1" border size="small">
                  <el-descriptions-item label="全国电网平均排放因子（2022 年度, tCO₂/MWh）">
                    {{ formatNumber(nationalInputs.gridEmissionFactor, '-', 4) }}
                  </el-descriptions-item>
                  <el-descriptions-item label="上网发电量 (MWh)">
                    {{ formatNumber(nationalInputs.generationVolume, '-', 2) }}
                  </el-descriptions-item>
                  <el-descriptions-item label="输入电量 (MWh)">
                    {{ formatNumber(nationalInputs.importedElectricity, '-', 2) }}
                  </el-descriptions-item>
                  <el-descriptions-item label="输出电量 (MWh)">
                    {{ formatNumber(nationalInputs.exportedElectricity, '-', 2) }}
                  </el-descriptions-item>
                  <el-descriptions-item label="售电量 (MWh)">
                    {{ formatNumber(nationalInputs.soldElectricity, '-', 2) }}
                  </el-descriptions-item>
                </el-descriptions>
              </div>

              <div>
                <h4 class="sub-section-title">{{ t('carbonReportDetail.tabSf6') }}</h4>
                <el-descriptions :column="1" border size="small">
                  <el-descriptions-item :label="t('carbonReportDetail.repCapacity')">
                    {{ formatNumber(nationalInputs.repCapacity, '-', 2) }} kg
                  </el-descriptions-item>
                  <el-descriptions-item :label="t('carbonReportDetail.repRecovery')">
                    {{ formatNumber(nationalInputs.repRecovery, '-', 2) }} kg
                  </el-descriptions-item>
                  <el-descriptions-item :label="t('carbonReportDetail.recCapacity')">
                    {{ formatNumber(nationalInputs.recCapacity, '-', 2) }} kg
                  </el-descriptions-item>
                  <el-descriptions-item :label="t('carbonReportDetail.recRecovery')">
                    {{ formatNumber(nationalInputs.recRecovery, '-', 2) }} kg
                  </el-descriptions-item>
                  <el-descriptions-item :label="t('carbonReportDetail.outputQuantityPower')">
                    {{ formatNumber(nationalInputs.outputQuantity, '-', 2) }}
                  </el-descriptions-item>
                </el-descriptions>
              </div>
            </div>
          </template>

          <!-- 通用/历史表单形态优雅回退 -->
          <template v-else>
            <EmissionDataPanel :data="report.emissionData" />
          </template>
        </div>
      </DataPanel>

      <!-- 分区 3：数字签名与防篡改 (Digital Signature) -->
      <DataPanel :title="t('carbonReportDetail.sectionSignature')">
        <template #actions>
          <!-- AC-1：历史钥命中与「当前钥命中」是两种事实，不能说成同一句 -->
          <el-tag v-if="report.signatureValid === true && historicalKeyVersion !== null" type="info">
            {{ t('carbonReportDetail.sigHistoricalKeyValid', { v: historicalKeyVersion }) }}
          </el-tag>
          <el-tag v-else-if="report.signatureValid === true" type="success">
            {{ t('carbonReportDetail.sigValid') }}
          </el-tag>
          <!-- 「没法判」不能用红色「防篡改异常」——那是对用户的假指控 -->
          <el-tag v-else-if="signatureUnverifiable" type="warning">
            {{ t('carbonReportDetail.sigUnverifiableNoKey') }}
          </el-tag>
          <el-tag v-else-if="report.signatureValid === false" type="danger">
            {{ t('carbonReportDetail.sigInvalid') }}
          </el-tag>
          <el-tag v-else-if="report.signatureData" type="info">
            {{ t('carbonUpload.signed') }}
          </el-tag>
          <el-tag v-else type="info">
            {{ t('carbonReportDetail.sigNone') }}
          </el-tag>
        </template>
        <div class="detail-body">
          <el-descriptions :column="2" border>
            <el-descriptions-item :label="t('carbonReportDetail.sigAlgorithm')">
              SHA256withRSA (2048-bit)
            </el-descriptions-item>
            <el-descriptions-item :label="t('carbonReportDetail.sigStatus')">
              {{
                report.signatureValid === true
                  ? historicalKeyVersion !== null
                    ? t('carbonReportDetail.sigHistoricalKeyValid', { v: historicalKeyVersion })
                    : t('carbonReportDetail.sigTamperProofPass')
                  : signatureUnverifiable
                    ? t('carbonReportDetail.sigUnverifiableNoKey')
                    : report.signatureValid === false
                      ? t('carbonReportDetail.sigInvalid')
                      : report.signatureData
                        ? t('carbonReportDetail.sigTamperProofAttention')
                        : t('carbonReportDetail.sigNone')
              }}
            </el-descriptions-item>
            <el-descriptions-item :label="t('carbonReportDetail.signedAt')" :span="2">
              {{ formatDateTime(report.reviewedAt || report.updatedAt || report.createdAt) }}
            </el-descriptions-item>
            <el-descriptions-item :label="t('carbonReportDetail.sigDigest')" :span="2">
              <div class="signature-box">
                <code class="signature-code">{{ report.signatureData || '-' }}</code>
                <el-button
                  v-if="report.signatureData"
                  size="small"
                  :icon="CopyDocument"
                  class="sig-copy-btn no-print"
                  @click="onCopySignature"
                >
                  {{ t('carbonReportDetail.copyDigest') }}
                </el-button>
              </div>
            </el-descriptions-item>
          </el-descriptions>
        </div>
      </DataPanel>

      <!-- 分区 4：审核历史与意见 (Review History) -->
      <DataPanel :title="t('carbonReportDetail.sectionReview')">
        <div class="detail-body">
          <el-steps :active="timelineActive" finish-status="success" align-center class="review-steps">
            <el-step :title="t('carbonReportDetail.reviewStepDraft')" :description="formatDateTime(report.createdAt)" />
            <el-step :title="t('carbonReportDetail.reviewStepSubmitted')" />
            <el-step
              :title="t('carbonReportDetail.reviewStepReviewed')"
              :status="report.status === 4 ? 'error' : undefined"
              :description="formatDateTime(report.reviewedAt)"
            />
            <el-step :title="t('carbonReportDetail.reviewStepOnChain')" :description="formatDateTime(report.onChainAt)" />
          </el-steps>

          <!-- 驳回修改意见展示 -->
          <div v-if="report.status === 4 || report.reviewComment" class="review-comment-card">
            <el-alert
              :type="report.status === 4 ? 'error' : 'info'"
              :closable="false"
              show-icon
              :title="report.status === 4 ? t('carbonReportDetail.rejectReasonTitle') : t('carbonReportDetail.reviewCommentLabel')"
            >
              <div class="comment-content">
                <p class="comment-text">{{ report.reviewComment || '-' }}</p>
                <div class="comment-meta">
                  <span>{{ t('carbonReportDetail.reviewerLabel') }}: {{ report.reviewerName || '-' }}</span>
                  <span v-if="report.reviewedAt"> | {{ formatDateTime(report.reviewedAt) }}</span>
                </div>
                <div v-if="report.status === 4" style="margin-top: 12px">
                  <el-button type="warning" size="small" @click="onReviseReport">
                    {{ t('carbonReportDetail.reviseAndResubmit') }}
                  </el-button>
                </div>
              </div>
            </el-alert>
          </div>
        </div>
      </DataPanel>

      <!-- 分区 5：佐证材料附件 (Attachments) -->
      <DataPanel :title="t('carbonReportDetail.sectionAttachments')">
        <div class="detail-body">
          <el-table
            v-if="parsedAttachments.length > 0"
            :data="parsedAttachments"
            size="small"
            border
            class="attachments-table"
          >
            <el-table-column :label="t('carbonReportDetail.attachmentName')" min-width="200">
              <template #default="{ row }">
                <div class="attachment-name-cell">
                  <el-icon class="attachment-icon"><Document /></el-icon>
                  <span>{{ row?.name }}</span>
                </div>
              </template>
            </el-table-column>
            <el-table-column :label="t('carbonReportDetail.attachmentSize')" width="120" align="right">
              <template #default="{ row }">
                {{ formatAttachmentSize(row?.size) }}
              </template>
            </el-table-column>
            <el-table-column :label="t('carbonReportDetail.attachmentHash')" min-width="240">
              <template #default="{ row }">
                <code class="hash-code">{{ row?.hash || '-' }}</code>
              </template>
            </el-table-column>
            <el-table-column :label="t('common.operation')" width="130" align="center" class-name="no-print">
              <template #default="{ row }">
                <el-button
                  link
                  type="primary"
                  :disabled="!row?.downloadable"
                  :loading="downloadingAttachment === row?.objectName"
                  @click="onDownloadAttachment(row)"
                >
                  {{ t('carbonReportDetail.btnDownload') }}
                </el-button>
              </template>
            </el-table-column>
          </el-table>

          <div v-else class="text-muted">
            {{ t('carbonReportDetail.noAttachments') }}
          </div>
        </div>
      </DataPanel>

      <!-- 分区 6：链上存证状态 (Blockchain Status) -->
      <!-- 遵循 Phase 8 R1 铁律：企业端仅保留存证有效性与时间戳 -->
      <DataPanel :title="t('carbonReportDetail.sectionBlockchain')">
        <div class="detail-body">
          <!-- 守卫必须包含 chainMark：HISTORICAL_MOCK 意味着哈希只在库里、链上没有，
               是最需要告警的情形；只按 status/onChainAt 判断会把它整块藏起来。 -->
          <div
            v-if="report.chainMark === 'HISTORICAL_MOCK' || report.status === 5 || report.onChainAt"
            class="onchain-card"
          >
            <div class="onchain-header">
              <el-tag
                :type="report.chainMark === 'HISTORICAL_MOCK' ? 'warning' : 'success'"
                size="large"
                effect="dark"
              >
                {{ report.chainMark === 'HISTORICAL_MOCK'
                  ? t('carbonReportDetail.chainMockNotVerifiable')
                  : t('carbonReportDetail.chainCertified') }}
              </el-tag>
              <span v-if="report.onChainAt" class="onchain-time">
                {{ t('carbonReportDetail.onChainAt') }}: {{ formatDateTime(report.onChainAt) }}
              </span>
            </div>

            <!-- 历史本地测试存证告警提示（T-10-04） -->
            <el-alert
              v-if="report.chainMark === 'HISTORICAL_MOCK'"
              type="warning"
              :closable="false"
              show-icon
              :title="t('carbonUpload.chainMarkHistoricalMockTitle')"
              :description="t('carbonUpload.chainMarkHistoricalMockBody')"
              class="historical-mock-alert"
            />
          </div>

          <div v-else class="text-muted">
            {{ t('carbonReportDetail.notOnChainYet') }}
          </div>

          <!-- ============ 上链履历（§S5：在同一分区内，不新增第 7 个 DataPanel）============ -->
          <!-- 默认收起；展开才请求（不展开不打 Fabric）。
               本页是企业（ENTERPRISE）唯一路由，Phase 8 R1（T-10-03）明令企业端不暴露
               任何交易哈希与外部浏览器链接；版本身份只用「第 N 版 + 时间 + 周期」表达。
               注意：连注释里也不写那两个被禁的词——DOM 断言是逐字扫描 html 的。 -->
          <el-collapse
            v-model="historyExpanded"
            class="chain-history"
            data-testid="chain-history"
          >
            <el-collapse-item name="history" :title="t('chainHistory.title')">
              <!-- 第一行恒为静态说明：与四态无关，也不触发任何请求 -->
              <p class="chain-history-hint">{{ t('chainHistory.hint') }}</p>

              <div v-if="chainHistoryState === 'loading'" class="chain-history-state">
                <el-skeleton :rows="1" animated />
                <span class="chain-history-muted">{{ t('chainHistory.loading') }}</span>
              </div>

              <!-- error 必须先于 empty：null（取不到）与 []（确实没有）是两种输入 -->
              <div v-else-if="chainHistoryState === 'error'" class="chain-history-state">
                <span class="chain-history-error">{{ t('chainHistory.error') }}</span>
                <el-button size="small" @click="loadChainHistory">{{ t('common.refresh') }}</el-button>
              </div>

              <div v-else-if="chainHistoryState === 'empty'" class="chain-history-state">
                <span class="chain-history-muted">{{ t('chainHistory.empty') }}</span>
              </div>

              <template v-else>
                <el-table :data="chainHistoryRows" size="small" class="chain-history-table">
                  <!-- 表头复用 versionLabel（「第 N 版」），单元格填真实序号：
                       §S5 规定 chainHistory 只有 14 键，col* 四个键各管一列，
                       版本列的文案由 versionLabel 承担，不新增第 15 个键。 -->
                  <el-table-column :label="t('chainHistory.versionLabel', { n: 'N' })" min-width="90">
                    <template #default="{ row }">
                      {{ t('chainHistory.versionLabel', { n: row.number }) }}
                    </template>
                  </el-table-column>
                  <el-table-column :label="t('chainHistory.colTime')" min-width="170">
                    <template #default="{ row }">{{ formatChainTime(row.version.createdAt) }}</template>
                  </el-table-column>
                  <el-table-column :label="t('chainHistory.colPeriod')" min-width="110">
                    <template #default="{ row }">{{ row.version.accountingPeriod || '—' }}</template>
                  </el-table-column>
                  <el-table-column :label="t('chainHistory.colTotal')" min-width="140" align="right">
                    <template #default="{ row }">
                      <span class="tabular-nums">
                        {{ row.version.totalEmission
                          ? `${formatNumber(Number(row.version.totalEmission))} tCO₂e`
                          : '—' }}
                      </span>
                    </template>
                  </el-table-column>
                  <el-table-column :label="t('chainHistory.colSchema')" min-width="130">
                    <template #default="{ row }">{{ schemaVersionText(row.version.schemaVersion) }}</template>
                  </el-table-column>
                </el-table>

                <!-- 版本数提示互斥二选一（§S5：不并排、不加第三句计数） -->
                <p class="chain-history-note">
                  {{ chainVersionCount > 1
                    ? t('chainHistory.overwrittenNote', { count: chainVersionCount })
                    : t('chainHistory.firstVersionNote') }}
                </p>
              </template>
            </el-collapse-item>
          </el-collapse>
        </div>
      </DataPanel>

      <!-- 底部返回列表按钮 -->
      <div class="detail-bottom-actions no-print">
        <router-link to="/enterprise/carbon/upload">
          <el-button>{{ t('carbonReportDetail.backToList') }}</el-button>
        </router-link>
      </div>
    </template>

    <!-- 404 / 空态：加载失败不能伪装成「报告不存在」 -->
    <el-empty
      v-else-if="!loading"
      :description="loadFailed ? t('carbonReportDetail.loadFailed') : t('carbonReportDetail.notFound')"
    >
      <router-link to="/enterprise/carbon/upload">
        <el-button type="primary">{{ t('carbonReportDetail.backToList') }}</el-button>
      </router-link>
    </el-empty>

    <AiAssistantFab :role="appStore.role" page="carbon-report-detail" entity-type="REPORT" />
  </section>
</template>

<style scoped>
.detail-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.detail-body {
  padding: var(--space-4) var(--space-4);
}

/* 存量口径附注：小字、不抢主信息，但必须可读 */
.method-legacy-note {
  margin: var(--space-1) 0 0;
  color: var(--el-text-color-secondary);
  font-size: var(--text-xs);
  line-height: 1.5;
  word-break: break-all;
}

.metrics-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: var(--space-4);
  margin-bottom: var(--space-5);
}

.metric-card {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding: var(--space-4);
  background: var(--el-fill-color-light);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--el-border-radius-base);
}

.metric-card--total {
  background: var(--el-color-primary-light-9);
  border-color: var(--el-color-primary-light-7);
}

.metric-card__label {
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.metric-card__value {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  font-size: 24px;
  color: var(--el-text-color-primary);
}

.metric-card__unit {
  font-size: 13px;
  color: var(--el-text-color-secondary);
  font-weight: normal;
}

.overview-descriptions {
  margin-top: var(--space-2);
}

.quota-balance-text {
  font-size: 13px;
  color: var(--el-text-color-secondary);
  margin-left: var(--space-2);
}

.model-badge {
  margin-bottom: var(--space-4);
}

.sub-section-title {
  margin: var(--space-4) 0 var(--space-2) 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.param-table {
  margin-bottom: var(--space-4);
}

.param-split-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(320px, 1fr));
  gap: var(--space-4);
  margin-top: var(--space-2);
}

.signature-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  padding: var(--space-2) var(--space-3);
  background: var(--el-fill-color-light);
  border-radius: var(--el-border-radius-small);
}

.signature-code {
  font-family: var(--el-font-family-monospace, monospace);
  font-size: 12px;
  word-break: break-all;
  max-height: 80px;
  overflow-y: auto;
  flex: 1;
}

.sig-copy-btn {
  flex-shrink: 0;
}

.review-steps {
  margin: var(--space-4) 0;
}

.review-comment-card {
  margin-top: var(--space-4);
}

.comment-content {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  margin-top: var(--space-2);
}

.comment-text {
  margin: 0;
  font-size: 14px;
  line-height: 1.6;
}

.comment-meta {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.attachment-name-cell {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

.attachment-icon {
  font-size: 16px;
  color: var(--el-color-primary);
}

.hash-code {
  font-family: var(--el-font-family-monospace, monospace);
  font-size: 12px;
  word-break: break-all;
}

.onchain-card {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.onchain-header {
  display: flex;
  align-items: center;
  gap: var(--space-4);
}

.onchain-time {
  font-size: 14px;
  color: var(--el-text-color-secondary);
}

.historical-mock-alert {
  margin-top: var(--space-2);
}

.text-muted {
  font-size: 14px;
  color: var(--el-text-color-placeholder);
  padding: var(--space-2) 0;
}

/* ==================== 上链履历（§S5）==================== */
/* 只用既有令牌：零裸 hex、零 gradient、零 box-shadow、零新字号。 */
.chain-history {
  margin-top: var(--space-4);
  border-top: 1px solid var(--pen-border);
}

.chain-history-hint {
  margin: 0 0 var(--space-3);
  font-size: var(--fs-sub);
  font-weight: 400;
  color: var(--pen-muted);
}

.chain-history-state {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  padding: var(--space-2) 0;
}

.chain-history-muted {
  font-size: var(--fs-sub);
  color: var(--pen-muted);
}

.chain-history-error {
  font-size: var(--fs-sub);
  color: var(--el-color-warning);
}

.chain-history-note {
  margin: var(--space-3) 0 0;
  font-size: var(--fs-sub);
  color: var(--pen-muted);
}

.chain-history-table .tabular-nums {
  font-variant-numeric: tabular-nums;
}

.detail-bottom-actions {
  display: flex;
  justify-content: flex-end;
  padding-top: var(--space-2);
}

/* 打印矢量样式 (@media print) */
@media print {
  .app-sidebar,
  .app-header,
  .pen-crumbs,
  .pen-page-head__right,
  .detail-bottom-actions,
  .no-print,
  .el-button {
    display: none !important;
  }

  body,
  .detail-page,
  .pen-panel {
    background: var(--pen-surface) !important;
    color: var(--pen-ink) !important;
    box-shadow: none !important;
    border: none !important;
    padding: 0 !important;
    margin: 0 !important;
  }

  .pen-panel,
  .el-descriptions,
  .el-table {
    break-inside: avoid !important;
    page-break-inside: avoid !important;
  }
}
</style>
