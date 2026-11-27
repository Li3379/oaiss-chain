<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：核查员工作台 - 碳排放申报数据初审 (Audit List)
 * 【路由地址】：/auditor/audit/list
 * 【访问权限】：ROLE_REVIEWER (第三方核查员)
 * 【界面可见功能】：
 *   1. 待审工单排队池：分页展示排碳企业提交的碳排放报告待审列表
 *   2. 报告审查详情抽屉：查阅范围一/二核算因子、能源消耗发票与检测佐证
 *   3. 数字签名在线验签：核验申报企业 RSA 私钥防伪签名的真实性与防篡改性
 *   4. 预置快捷驳回理由标签：一键填入“发票凭证缺失”、“核算参数自相矛盾”等标准理由
 *   5. 审核决议提交弹窗：录入专业核查建议，执行审核通过或驳回退改
 *   6. 个人核查绩效卡片：展示已审总数、初审通过率与平均审核时效
 * 【对应后端 Controller & API】：
 *   - CarbonController:
 *     * POST /api/v1/carbon/review             -> reviewReport() 提交初审结论（通过/驳回）
 *   - ReviewerController:
 *     * GET  /api/v1/reviewer/reports/pending  -> getPendingReports() 查询待审工单池
 *     * GET  /api/v1/reviewer/info             -> getReviewerInfo() 获取核查员档案
 *     * GET  /api/v1/reviewer/statistics       -> getStatistics() 获取核查绩效统计
 *     * GET  /api/v1/reviewer/qualification/my -> getMyReviewerQualification() 执业资质
 * ==============================================================================
 */
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { CircleCheck, CircleClose, Cpu, Key, Odometer, Warning } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { reviewReport, getReport } from '../../api/carbon'
import { getPresignedUrl } from '../../api/file'
import {
  getMyReviewerQualification,
  getPendingReports,
  getReviewHistory,
  getReviewerInfo,
  getStatistics,
} from '../../api/reviewer'
import type {
  CarbonReportResponse,
  ReviewerInfoResponse,
  ReviewerQualificationResponse,
  ReviewerStatisticsResponse,
} from '../../types'
import { formatAttachmentSize, formatDateTime, formatNumber } from '../../utils/format'
import {
  buildComparisonRows,
  hasNationalParams,
  REVIEWABLE_STATUSES,
  reviewRoundOf,
} from '../../utils/auditReviewScreen'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import PageHint from '../../components/PageHint.vue'
import StatusTag from '../../components/StatusTag.vue'
import TermTip from '../../components/TermTip.vue'
import EmissionDataPanel from '../../components/EmissionDataPanel.vue'
import AiAssistantFab from '../../components/AiAssistantFab.vue'
import { useAppStore } from '../../store'
import { useAiContext } from '../../composables/useAiContext'

const { t, te } = useI18n()
const appStore = useAppStore()
const { setAiContext, clearAiContext } = useAiContext()

type ReviewerTableRow = CarbonReportResponse & {
  enterprise?: string
}

type ReviewFormState = {
  reportId: number | null
  approved: boolean
  comment: string
}

const EMPTY_REVIEW_FORM: ReviewFormState = {
  reportId: null,
  approved: true,
  comment: '',
}

const tableData = ref<ReviewerTableRow[]>([])
const loading = ref(false)
/**
 * 列表加载失败标记。
 *
 * 为什么单独存一个布尔而不是只看 `tableData.length === 0`：
 * 请求失败与「确实没有待审报告」在数据上都是空数组，但 el-table 的空态文案是「暂无数据」——
 * 把故障渲染成业务结论，与资格证那个缺陷是同一个错误模式。
 * failed 时必须让用户看见「加载失败」，而不是以为今天真的没有工单。
 */
const loadFailed = ref(false)
const currentPage = ref(1)
const pageSize = ref(10)
const total = ref(0)
const activeTab = ref<'pending' | 'all'>('pending')
const statisticsData = ref<ReviewerStatisticsResponse | null>(null)
const reviewerInfoData = ref<ReviewerInfoResponse | null>(null)
const qualificationStatus = ref<ReviewerQualificationResponse | null>(null)
const isQualified = computed(() => qualificationStatus.value?.status === 1)
/**
 * 资质加载结果三态。
 *
 * 为什么必须区分：`getMyReviewerQualification` 失败（网络/超时/500）与「确实没有签发」
 * 在数据上都是空列表，但业务含义完全相反。曾把两者都渲染成「未签发」，
 * 一次网络故障就让界面断言「你没有资格证」，审核员据此去联系管理员——而实际只是接口没返回。
 * failed 态必须显示「暂不可用」，不得显示任何否定性业务结论。
 */
const qualificationLoadState = ref<'loading' | 'loaded' | 'failed'>('loading')

const reviewDialogVisible = ref(false)
const reviewForm = ref<ReviewFormState>({ ...EMPTY_REVIEW_FORM })
const reviewSubmitting = ref(false)

/**
 * 审核意见为空的行内校验标记（Task 3 的 UI 第一道，REQ-S3-04 / §S4）。
 *
 * 为什么是布尔而不是只在 toast 里说：toast 三秒就消失，而审核员此刻要看的是
 * 「哪里错了、改哪一个表单域」。行内文案留在 textarea 下方，直到他输入内容。
 * 提交按钮**不禁用**——禁用而不解释是死路，行内文案已经解释了原因。
 */
const commentError = ref(false)

/** 聚焦目标：校验失败时把光标送到真正要改的地方，而不是只弹一个 toast */
const commentInputRef = ref<{ focus?: () => void } | null>(null)

// 输入变化即清掉行内错误：留着一条「请填写」而用户已经在写，是界面在说谎
watch(() => reviewForm.value.comment, (value) => {
  if (commentError.value && value.trim()) commentError.value = false
})

const quickRejectReasons = [
  'quickReasons.voucherMismatch',
  'quickReasons.factorTooLow',
  'quickReasons.missingInvoices',
  'quickReasons.periodConflict',
] as const

function applyQuickRejectReason(reasonKey: string) {
  const text = t(reasonKey)
  if (!reviewForm.value.comment) {
    reviewForm.value.comment = text
  } else if (!reviewForm.value.comment.includes(text)) {
    reviewForm.value.comment = `${reviewForm.value.comment}；${text}`
  }
}
const reviewingRow = ref<ReviewerTableRow | null>(null)

/**
 * 强度评估加载态（判据 6 第二半 / REQ-P-09）。
 *
 * 待审列表走 getPendingReports，后端返回的是 CarbonReport 实体，**不含**
 * intensity* 字段；只有 getReport（单条详情）才计算强度。因此打开审核弹窗时
 * 必须补一次详情请求，否则提示块永远不会渲染。
 */
const intensityLoading = ref(false)
/** 请求序号：用户快速切换报告时丢弃旧响应，避免把上一张的强度写进新弹窗 */
let reviewRequestSeq = 0

// 审核前验签状态（服务端在待审列表中已完成验签）：
// 无签名 null → 未签名；验签失败 → 红色警示，通过前必须显式确认
const rowSignatureValid = computed<boolean | null | undefined>(() => reviewingRow.value?.signatureValid)
const rowHasSignature = computed(() => Boolean(reviewingRow.value?.signatureData))

/**
 * 强度偏离提示（判据 6 第二半 / REQ-P-09）。
 *
 * 只在 INTENSITY_OUT_OF_RANGE 时返回文案；INTENSITY_UNAVAILABLE（缺产量）与
 * INTENSITY_NO_BENCHMARK（缺基准值）都不渲染任何块——缺信息不是异常。
 *
 * 文案刻意写明「提示阈值，非核查判定」「不阻断审核」：官方核查靠
 * 「装机容量 × 运行小时 × 负荷系数」，系统没有这两个字段，所以这只是数量级哨兵。
 */
const intensityWarning = computed<string | null>(() => {
  const row = reviewingRow.value
  if (!row || row.intensityCode !== 'INTENSITY_OUT_OF_RANGE') return null
  const detail = row.intensityDetail?.trim()
  return detail || t('auditList.intensityOutOfRangeFallback')
})

/* ---------- 佐证附件：解析 attachments 并换取预签名链接 ---------- */
// 新数据落库为 [{ name, objectName, url, size, hash }]；历史数据只有 url（未签名直连地址），
// 因此 objectName 缺失时从 URL 的 /{bucket}/ 之后反推，推不出来则禁用下载并提示。
type ReviewAttachment = {
  name: string
  objectName: string
  size: number
  hash?: string
  downloadable: boolean
}

/** 从裸直连 URL 反推 MinIO objectName：MinIO 为 path-style，首段是桶名，其后均为对象键 */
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

const reviewAttachments = computed<ReviewAttachment[]>(() => {
  const raw = reviewingRow.value?.attachments
  if (!raw) return []

  let parsed: unknown
  try {
    parsed = JSON.parse(raw)
  } catch {
    return []
  }
  if (!Array.isArray(parsed)) return []

  return parsed.flatMap((item, index): ReviewAttachment[] => {
    // 兼容最早期的「纯 URL 字符串数组」形态，与对象形态走同一套反推逻辑
    const record: Record<string, unknown> = typeof item === 'string'
      ? { url: item }
      : item && typeof item === 'object'
        ? (item as Record<string, unknown>)
        : {}
    if (Object.keys(record).length === 0) return []
    const url = typeof record.url === 'string' ? record.url : ''
    const explicitObjectName = typeof record.objectName === 'string' ? record.objectName.trim() : ''
    const objectName = explicitObjectName || inferObjectNameFromUrl(url)
    const size = Number(record.size)

    return [{
      name: typeof record.name === 'string' && record.name.trim()
        ? record.name
        : objectName.split('/').pop() || `attachment-${index + 1}`,
      objectName,
      size: Number.isFinite(size) ? size : 0,
      hash: typeof record.hash === 'string' ? record.hash : undefined,
      downloadable: Boolean(objectName),
    }]
  })
})

const attachmentDownloading = ref('')

/** 下载走预签名链接：私有桶裸 URL 无签名必 403，只有临时签名地址可读 */
async function onDownloadAttachment(attachment: ReviewAttachment): Promise<void> {
  if (!attachment.downloadable || attachmentDownloading.value) return
  attachmentDownloading.value = attachment.objectName
  try {
    const signedUrl = await getPresignedUrl(attachment.objectName)
    const link = document.createElement('a')
    link.href = signedUrl
    link.target = '_blank'
    link.rel = 'noopener noreferrer'
    link.download = attachment.name
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
  } catch {
    ElMessage.error(t('auditList.attachmentDownloadFailed'))
  } finally {
    attachmentDownloading.value = ''
  }
}

// 规则预检（非 AI 模型）：仅根据「验签结果 + 排放量 + 佐证附件」三类确定性事实生成提示，
// 不做推断、不调用任何模型端点。审核结论必须由审核员自行判断。
// 验签结果是**三态**，不是布尔：后端对「无签名」返回 null（ReviewerService:156
// 明写「无签名 → null」）。早先这里写 `signatureValid !== false`，把 null 也判成
// 「通过」，于是完全没签过名的报告在预检卡上显示「签名核验通过、未发现报文篡改痕迹」——
// 审核员据此放行，而审计时无法解释。三态必须分开说，不能把「无法判断」说成「通过」。
type SignatureState = 'valid' | 'invalid' | 'missing'
const signatureState = computed<SignatureState>(() => {
  const v = reviewingRow.value?.signatureValid
  if (v === true) return 'valid'
  if (v === false) return 'invalid'
  return 'missing'
})

const rulePrecheck = computed(() => {
  if (!reviewingRow.value) return null
  const sig = signatureState.value
  const total = Number(reviewingRow.value.totalEmission) || 0
  const hasAttachments = reviewAttachments.value.length > 0

  // 只有「验签通过」算 CHECK_PASS；未签名与验签失败都必须是需要关注的状态
  const passed = sig === 'valid'
  const statusText = sig === 'valid'
    ? t('auditList.rulePrecheckPass')
    : sig === 'invalid'
      ? t('auditList.rulePrecheckAttention')
      : t('auditList.rulePrecheckUnsigned')
  const findingText = sig === 'valid'
    ? t('auditList.ruleFindingSignatureOk')
    : sig === 'invalid'
      ? t('auditList.ruleFindingSignatureInvalid')
      : t('auditList.ruleFindingSignatureMissing')
  const commentText = sig === 'valid'
    ? t('auditList.ruleCommentSignatureOk')
    : sig === 'invalid'
      ? t('auditList.ruleCommentSignatureInvalid')
      : t('auditList.ruleCommentSignatureMissing')

  return {
    status: passed ? 'CHECK_PASS' : 'CHECK_ATTENTION',
    statusText,
    statusType: (passed ? 'success' : 'warning') as 'success' | 'warning',
    findings: [
      findingText,
      total > 0
        ? t('auditList.ruleFindingTotalPresent', { total: total.toFixed(2) })
        : t('auditList.ruleFindingTotalMissing'),
      hasAttachments
        ? t('auditList.ruleFindingAttachmentsPresent', { count: reviewAttachments.value.length })
        : t('auditList.ruleFindingAttachmentsMissing'),
    ],
    recommendedComment: commentText,
  }
})

/** 仅把预检说明填入批注框，不代替审核员做通过/驳回的选择 */
const applyRulePrecheckComment = () => {
  if (!rulePrecheck.value) return
  reviewForm.value.comment = rulePrecheck.value.recommendedComment
  ElMessage.success(t('auditList.appliedRulePrecheckTip'))
}

/* ==================== 审核一屏四块（REQ-S3-01..04） ==================== */

/**
 * 本次审核的轮次（§S5 谓词 B）。
 *
 * 直接调 `reviewRoundOf`，只传 `status` 与 `lastReviewRound`——**刻意不传 activeTab**。
 * 轮次是报告自身属性，与审核员此刻在哪个队列里看它无关；把 tab 传进来就会让
 * 同一条重提报告在两个标签页显示两个值（§S5 的修正点）。
 */
const showReviewRound = computed(() => reviewRoundOf(reviewingRow.value))

/**
 * 面板形态分流（REQ-S3-03）：判据是 `templateType`，不是「有没有 nationalStandardInputs」。
 * 两数载荷也带 nationalStandardInputs（含因子三要素），按存在性判断会误挂 25 参明细。
 */
const showNationalDetail = computed(() => hasNationalParams(reviewingRow.value?.emissionData))

/** 历史明细折叠区默认收起（§S1：默认展开会把主信息挤出「一屏」） */
const nationalDetailExpanded = ref<string[]>([])

/** 对照表行集（六列 × 七种取值状态全部由纯函数穷举，见 auditReviewScreen.test.ts） */
const comparisonRows = computed(() => buildComparisonRows(
  reviewingRow.value,
  reviewingRow.value?.priorEmission ?? null,
  reviewingRow.value?.dataSource ?? null,
))

/** 来源已声明：`dataSource` 非空且 type 非空（判据是 type，不是 voucherNo） */
const hasDeclaredSource = computed(() => {
  const ds = reviewingRow.value?.dataSource
  return Boolean(ds && (ds.type ?? '').trim())
})

/** 来源类型枚举 → i18n key（复用企业侧既有 twoNumber.sourceType*） */
const sourceTypeLabel = computed(() => {
  switch ((reviewingRow.value?.dataSource?.type ?? '').trim()) {
    case 'METERED':
      return t('twoNumber.sourceTypeMetered')
    case 'OFFICIAL_DEFAULT':
      return t('twoNumber.sourceTypeOfficialDefault')
    case 'THIRD_PARTY_REPORT':
      return t('twoNumber.sourceTypeThirdPartyReport')
    default:
      return reviewingRow.value?.dataSource?.type ?? '—'
  }
})

/**
 * scope2 算式行（REQ-S3-02 / §S2）。
 *
 * 三要素全部来自 DTO：电量、因子、结果。缺任一要素就返回 unavailable——
 * **永不以 0 代替缺失**，0 会被读成「本期无间接排放」，那是替企业背书。
 */
const scope2Formula = computed(() => {
  const row = reviewingRow.value
  const electricity = row?.purchasedElectricity
  const factor = row?.electricityEmissionFactor
  const scope2 = row?.scope2Emission
  if (electricity === null || electricity === undefined
    || factor === null || factor === undefined
    || scope2 === null || scope2 === undefined) {
    return { available: false as const, text: t('auditReview.formulaUnavailable') }
  }
  return {
    available: true as const,
    text: t('auditReview.formulaLine', {
      electricity: formatNumber(electricity, '—', 2),
      factor: formatNumber(factor, '—', 4),
      scope2: formatNumber(scope2, '—', 2),
    }),
  }
})

/**
 * 因子脚注三态（§S2，互斥且按此优先级）。
 *
 * 1. 后端下发了年度与出处 → 官方口径（年度/出处逐字取后端字段）；
 * 2. 历史载荷但后端未下发 → 企业填报口径（提示「非平台下发」）；
 * 3. 两数报告但后端未下发 → 无法核对（这一年度的哨兵，不是错误）。
 */
const factorNote = computed(() => {
  const year = reviewingRow.value?.gridFactorYear
  const source = (reviewingRow.value?.gridFactorSource ?? '').trim()
  if (year !== null && year !== undefined && source) {
    return { kind: 'official' as const, text: t('auditReview.factorNoteOfficial', { year, source }) }
  }
  if (showNationalDetail.value) {
    return { kind: 'enterprise' as const, text: t('auditReview.factorNoteEnterprise') }
  }
  return { kind: 'missing' as const, text: t('auditReview.factorYearMissing') }
})

/**
 * 差异原因格的渲染文本：`key` 为 null 时直接用 `literal`（`—`）。
 * `—` 是「无须解释」的占位符，不是一句话，故不进 i18n（见 auditReviewScreen 注释）。
 *
 * 入参做了空值兜底：el-table 在没有数据行时会以空对象渲染单元格。
 */
function reasonText(row: { reason?: { key: string | null; params?: Record<string, string>; literal?: string } } | null | undefined): string {
  const reason = row?.reason
  if (reason?.key) {
    // `params.type` 可能是 i18n **键名**（buildComparisonRows 的 sourceTypeKey 返回值），
    // 也可能本身就是文案。vue-i18n 的插值参数不会递归翻译，直接塞进去审核员会看到
    // 「本期依据：twoNumber.sourceTypeMetered」这种裸 key（WR-01）。
    // 用 te() 判存在再翻：是键就翻译，不是键（未知枚举或已是文案）原样保留。
    const params = reason.params
    const type = params?.type
    const translated = type && te(type) ? { ...params, type: t(type) } : params
    return t(reason.key, translated ?? {})
  }
  return reason?.literal ?? '—'
}

/** 一致性三态 → i18n key（**不着色**：一致/不可比用 muted，不一致用 ink+600） */
function consistencyText(consistency: 'consistent' | 'inconsistent' | 'uncomparable' | string | undefined): string {
  switch (consistency) {
    case 'consistent':
      return t('auditReview.consistentYes')
    case 'inconsistent':
      return t('auditReview.consistentNo')
    default:
      return t('auditReview.consistentUncomparable')
  }
}

/** 本期值：null → 「未申报」（**绝不渲染成 0**） */
function currentText(value: number | null | undefined): string {
  return value === null || value === undefined ? t('auditReview.undeclared') : formatNumber(value, '—', 2)
}

/** 上期值：null → 「无上期」（**绝不渲染成 0**） */
function priorText(value: number | null | undefined): string {
  return value === null || value === undefined ? t('auditReview.priorMissing') : formatNumber(value, '—', 2)
}

// REVIEWABLE_STATUSES 从 utils/auditReviewScreen 导入：轮次显示与弹窗闸门必须共用
// 同一份状态集定义，本地再写一份 Set([1,2]) 迟早会与轮次公式漂移（§S5 的两谓词分工）。
const STATUS_TEXT_FALLBACK: Record<number, string> = {
  0: 'Draft',
  1: 'Submitted',
  2: 'Reviewing',
  3: 'Approved',
  4: 'Rejected',
  5: 'On Chain',
}

const normalizedStatistics = computed(() => {
  const stats = statisticsData.value ?? {}
  const totalReviews = Number(stats.completedReviews ?? stats.totalReviews ?? 0)
  const approvedCount = Number(stats.passedCount ?? stats.approvedCount ?? 0)
  const rejectedCount = Number(stats.rejectedCount ?? 0)
  const approvalRate = totalReviews > 0
    ? `${((approvedCount / totalReviews) * 100).toFixed(1)}%`
    : '0%'

  return {
    totalReviews,
    approvedCount,
    rejectedCount,
    approvalRate: String(stats.approvalRate ?? approvalRate),
  }
})

const qualificationStatusType = computed(() => {
  if (qualificationLoadState.value === 'failed') return 'warning'
  if (!qualificationStatus.value) return 'info'
  return qualificationStatus.value.status === 1 ? 'success' : 'danger'
})

const qualificationStatusText = computed(() => {
  // failed 必须先于空值判断：加载失败时 qualificationStatus 也是 null，
  // 若先判空就会把「不知道」渲染成「未签发」——这正是要修的那个缺陷。
  if (qualificationLoadState.value === 'failed') return t('certificateManage.statusUnavailable')
  if (qualificationLoadState.value === 'loading') return t('common.loading')
  if (!qualificationStatus.value) return t('certificateManage.notIssued')
  return qualificationStatus.value.status === 1 ? t('certificateManage.active') : t('certificateManage.revoked')
})

const reviewerIdentityLine = computed(() => {
  const info = reviewerInfoData.value
  if (!info) return ''

  const parts = [
    info.name ? `${t('auditList.reviewerName')}: ${info.name}` : '',
    info.organization ? `${t('auditList.organizationLabel')}: ${info.organization}` : '',
    info.qualificationNo ? `${t('certificateManage.colCertificateNo')}: ${info.qualificationNo}` : '',
  ].filter(Boolean)

  return parts.join(' | ')
})

function getStatusText(status?: number, statusText?: string): string {
  if (statusText) return statusText
  if (typeof status === 'number') return STATUS_TEXT_FALLBACK[status] || String(status)
  return '-'
}

function normalizeRow(row: CarbonReportResponse): ReviewerTableRow {
  const status = Number(row.status ?? 0)
  const enterpriseName = row.enterpriseName || (row.enterpriseId ? `Enterprise #${row.enterpriseId}` : '-')

  return {
    ...row,
    enterpriseName,
    status,
    statusText: getStatusText(status, row.statusText),
  }
}

async function fetchData(): Promise<void> {
  loading.value = true
  loadFailed.value = false
  try {
    const params = {
      pageNum: currentPage.value,
      pageSize: pageSize.value,
    }
    const response = activeTab.value === 'pending'
      ? await getPendingReports(params)
      : await getReviewHistory(params)

    tableData.value = response.items.map(normalizeRow)
    total.value = response.total
  } catch {
    tableData.value = []
    total.value = 0
    loadFailed.value = true
    ElMessage.error(t('auditList.loadFailed'))
  } finally {
    loading.value = false
  }
}

function onSizeChange(size: number): void {
  pageSize.value = size
  currentPage.value = 1
  void fetchData()
}

function onCurrentChange(page: number): void {
  currentPage.value = page
  void fetchData()
}

function canReviewRow(row: ReviewerTableRow): boolean {
  return activeTab.value === 'pending' && REVIEWABLE_STATUSES.has(Number(row.status))
}

function openReviewDialog(row: ReviewerTableRow): void {
  if (!canReviewRow(row)) return

  // 先落列表行：抽屉秒开，不等网络。强度字段此刻还没有（列表是实体，不含强度）。
  reviewingRow.value = row
  // 审核对象就是当前上下文实体：打开弹窗即锁定，关闭即释放。
  setAiContext({ page: 'audit-list', entityType: 'REPORT', entityId: row.id })
  reviewForm.value = {
    reportId: row.id,
    approved: true,
    comment: '',
  }
  commentError.value = false
  reviewDialogVisible.value = true

  // 再异步补详情：强度只在 getReport（单条）里计算。
  void loadReportDetail(row)
}

/**
 * 用详情响应补全审核弹窗数据（判据 6 第二半 / REQ-P-09）。
 *
 * <p>为什么必须这一步：`getPendingReports` 后端返回 `Page<CarbonReport>` 实体，
 * 不含 `intensityCode`；不补详情，提示块的条件永远为 false。</p>
 *
 * <p>失败**不阻断审核**：保留列表行数据，只给一条 warning。审核动作的可用性
 * 不能依赖强度评估这种辅助信息。</p>
 */
async function loadReportDetail(row: ReviewerTableRow): Promise<void> {
  const seq = ++reviewRequestSeq
  intensityLoading.value = true
  try {
    const detail = await getReport(row.id)
    // 用户已在响应返回前切到别的报告/关闭弹窗：丢弃这次结果
    if (seq !== reviewRequestSeq || !reviewDialogVisible.value) return
    reviewingRow.value = { ...row, ...detail }
  } catch {
    if (seq !== reviewRequestSeq) return
    // 回退到列表行数据：审核按钮仍然可用，只是没有强度提示
    ElMessage.warning(t('auditList.intensityLoadFailed'))
  } finally {
    if (seq === reviewRequestSeq) intensityLoading.value = false
  }
}

function closeReviewDialog(): void {
  reviewDialogVisible.value = false
  reviewingRow.value = null
  // 作废在途详情请求：否则迟到的响应会写进下一张报告的弹窗
  reviewRequestSeq += 1
  intensityLoading.value = false
  // 关闭弹窗必须清空：否则下一张报告会沿用上一张的主键去请求 /copilot/context。
  clearAiContext()
  reviewSubmitting.value = false
  reviewForm.value = { ...EMPTY_REVIEW_FORM }
  commentError.value = false
}

async function submitReview(): Promise<void> {
  if (!reviewForm.value.reportId || reviewSubmitting.value) return

  // ===== UI 第一道：审核意见必填（通过/驳回一视同仁，REQ-S3-04 / §S4）=====
  //
  // 三件事一起做，缺一件都是半成品：
  //   ① 行内文案（commentError → auditReview.commentRequiredInline）：toast 三秒就消失，
  //      而审核员要看的是「哪里错了、改哪一个表单域」；
  //   ② 聚焦 textarea：光标送到真正要改的地方；
  //   ③ 保留既有 toast：只读屏用户与既有习惯依赖它。
  // 提交按钮**不禁用**——禁用而不解释是死路，行内文案已经解释了原因。
  if (!reviewForm.value.comment.trim()) {
    commentError.value = true
    ElMessage.warning(t('auditList.commentRequired'))
    await nextTick()
    commentInputRef.value?.focus?.()
    return
  }

  // ===== UI 第二道之一：驳回提交前确认（不可逆动作，§S4）=====
  //
  // 顺序固定为「必填 → 驳回确认 → 验签确认」：先让审核员写完依据，
  // 再确认不可逆后果，最后才是验签这个数据完整性提示。反过来会让他
  // 先被两次弹窗拦住，才发现自己根本没写意见。
  // 通过**不需要**确认；验签失败的既有 invalidApproveConfirm 逻辑保持不动。
  if (!reviewForm.value.approved) {
    try {
      await ElMessageBox.confirm(
        t('auditReview.rejectConfirmBody'),
        t('auditReview.rejectConfirmTitle'),
        {
          type: 'warning',
          confirmButtonText: t('common.confirm'),
          cancelButtonText: t('common.cancel'),
        },
      )
    } catch {
      return
    }
  }

  // 验签失败（数据可能被篡改）：通过前必须显式二次确认，杜绝无意识放行
  const approvingTampered = reviewForm.value.approved && rowSignatureValid.value === false
  if (approvingTampered) {
    try {
      await ElMessageBox.confirm(t('auditList.invalidApproveConfirm'), t('common.confirm'), {
        type: 'warning',
        confirmButtonText: t('auditList.approve'),
        cancelButtonText: t('common.cancel'),
      })
    } catch {
      return
    }
  }

  reviewSubmitting.value = true
  try {
    const resp = await reviewReport({
      reportId: reviewForm.value.reportId,
      approved: reviewForm.value.approved,
      comment: reviewForm.value.comment,
    })

    // ===== 上链未成功的可见提示（消费 22-01 的 chainCommitted / §S4）=====
    //
    // 语义边界在 22-01 已定：审核结论已记录、报告停在「审核通过」，
    // **不回滚也不重试**审核动作。旧实现只写一行后端日志，审核员看到的是
    // 「审核通过」的成功提示——那份报告其实还没有链上存证。
    // 因此这里必须换成 warning，并带失败原因与补救页指引（`verifyList.title`
    // 指向既有的「上链补救」页）。
    if (resp?.chainCommitted === false) {
      ElMessage.warning(t('auditReview.chainPendingNote', {
        reason: resp.chainFailureReason || t('auditList.submitFailed'),
      }))
      closeReviewDialog()
      await Promise.all([fetchData(), fetchStatistics()])
      return
    }

    // 决策后仅展示一条结果消息（不再叠加签名提示与结论双 toast）
    if (reviewForm.value.approved) {
      if (resp?.signatureValid === false) {
        ElMessage.warning(t('auditList.invalidApproveWarn'))
      } else {
        ElMessage.success(`${t('auditList.approveSuccess')} ${t('nextSteps.afterReviewDone')}`)
      }
    } else {
      ElMessage.success(`${t('auditList.rejectSuccess')} ${t('nextSteps.afterReviewDone')}`)
    }
    closeReviewDialog()
    await Promise.all([fetchData(), fetchStatistics()])
  } catch (error) {
    // ===== 后端 message 优先原样透出（§S4 的 Error state 规定）=====
    //
    // 后端新增的空白意见拦截/状态不可审等返回的都是**可读文案**
    // （"审核意见不能为空：通过或驳回都必须写明依据"），压成「提交审核失败」
    // 会让审核员不知道该改什么。取值写法沿用 CarbonReportForm 的
    // `response.data.message` 优先模式（同类问题的既有解法，不另造一套）。
    const backendMessage = extractErrorMessage(error)
    ElMessage.error(backendMessage || t('auditList.submitFailed'))
  } finally {
    reviewSubmitting.value = false
  }
}

/**
 * 从 axios 错误里取后端可读 message（`response.data.message` 优先）。
 *
 * 返回 null 时调用方退回既有通用文案——**不把 `undefined` 当字符串渲染**，
 * 那会在界面上出现 "undefined"。
 */
function extractErrorMessage(error: unknown): string | null {
  const message = (error as { response?: { data?: { message?: unknown } } } | null)
    ?.response?.data?.message
  if (typeof message !== 'string') return null
  const trimmed = message.trim()
  return trimmed ? trimmed : null
}

async function fetchStatistics(): Promise<void> {
  try {
    statisticsData.value = await getStatistics()
  } catch {
    statisticsData.value = null
  }
}

async function fetchReviewerInfo(): Promise<void> {
  try {
    reviewerInfoData.value = await getReviewerInfo()
  } catch {
    reviewerInfoData.value = null
  }
}

function onTabChange(): void {
  currentPage.value = 1
  void fetchData()
}

async function fetchQualificationStatus(): Promise<void> {
  qualificationLoadState.value = 'loading'
  try {
    const list = await getMyReviewerQualification()
    qualificationStatus.value = list[0] ?? null
    qualificationLoadState.value = 'loaded'
  } catch {
    qualificationStatus.value = null
    qualificationLoadState.value = 'failed'
  }
}

/** 首屏统计条：全部由已加载的核查绩效与本页工单推导，不新增接口请求 */
const overviewStats = computed(() => {
  const rows = tableData.value
  const pendingRows = rows.filter((row) => REVIEWABLE_STATUSES.has(Number(row.status))).length
  const stats = normalizedStatistics.value
  // `decided` 只决定第 4 张卡是否着色（有没有已办结工单）。它是「报告数之和」，
  // 而通过率的分母是「审核事件数」——两者不是同一个量，因此 decided
  // **不得**再进入 statPassRateHint 的插值（§S6 / Gate Impact :598）。
  const decided = stats.approvedCount + stats.rejectedCount

  return [
    {
      label: t('auditList.statTotalReviews'),
      value: stats.totalReviews,
      // 事件计数，单位「次」：与下面两张卡的报告口径（份）刻意不同
      unit: t('auditList.statUnitTimes'),
      delta: t('auditList.statTotalReviewsHint', { count: pendingRows }),
      tone: 'neu' as const,
      icon: Odometer,
    },
    {
      label: t('auditList.statApproved'),
      value: stats.approvedCount,
      unit: t('auditList.statUnitReports'),
      delta: t('auditList.statApprovedHint'),
      tone: stats.approvedCount > 0 ? ('pos' as const) : ('neu' as const),
      icon: CircleCheck,
    },
    {
      label: t('auditList.statRejected'),
      value: stats.rejectedCount,
      unit: t('auditList.statUnitReports'),
      delta: t('auditList.statRejectedHint'),
      tone: stats.rejectedCount > 0 ? ('neg' as const) : ('neu' as const),
      icon: CircleClose,
    },
    {
      label: t('auditList.statPassRate'),
      value: stats.approvalRate,
      // {count} 必须就是产生该比值的分母（stats.totalReviews，:597 的 value 用它算出），
      // 否则「已办结 N …」与旁边的百分比可以互相矛盾（§S6 的核心修复）
      delta: t('auditList.statPassRateHint', { count: stats.totalReviews }),
      tone: decided > 0 ? ('pos' as const) : ('neu' as const),
      icon: Key,
    },
  ]
})

onMounted(() => {
  void fetchData()
  void fetchQualificationStatus()
  void fetchStatistics()
  void fetchReviewerInfo()
})

onUnmounted(() => clearAiContext())
</script>

<template>
  <section class="audit-page pen-enter">
    <PageHeader
      :title="t('menu.carbonEmissionData')"
      :description="t('auditList.pageDescription')"
      :crumbs="[t('auditList.breadcrumbAudit'), t('auditList.breadcrumbData')]"
    />

    <PageHint :text="t('pageHints.auditList')" />

    <div class="reviewer-strip">
      <el-space>
        <span>{{ t('certificateManage.myQualification') }}:</span>
        <el-tag :type="qualificationStatusType">{{ qualificationStatusText }}</el-tag>
        <span v-if="qualificationStatus" class="identity-sub">
          {{ qualificationStatus.certificateNo }}
        </span>
        <span v-else-if="qualificationLoadState === 'failed'" class="identity-sub">
          {{ t('certificateManage.statusUnavailableHint') }}
        </span>
      </el-space>
      <div v-if="reviewerIdentityLine" class="identity-line">
        {{ reviewerIdentityLine }}
      </div>
    </div>

    <StatStrip :items="overviewStats" :loading="loading" />

    <el-tabs v-model="activeTab" @tab-change="onTabChange">
      <el-tab-pane :label="t('auditList.tabPending')" name="pending" />
      <el-tab-pane :label="t('auditList.tabAllReports')" name="all" />
    </el-tabs>

    <DataPanel
      :title="t('auditList.panelTitle')"
      :meta="t('auditList.panelMeta', { total })"
    >
      <!--
        不要给 el-alert 传 #default 插槽：Element Plus 里 default 插槽**取代** description
        的渲染位置，实测会让整句说明消失，只剩标题和按钮——而这句说明正是
        「暂无数据 ≠ 没有工单」的唯一解释。刷新按钮因此放到标题行内。
      -->
      <el-alert
        v-if="loadFailed"
        type="error"
        :closable="false"
        show-icon
        class="load-failed-alert"
        :title="t('auditList.loadFailed')"
        :description="t('auditList.loadFailedHint')"
      >
        <template #title>
          <span class="load-failed-alert__title">
            {{ t('auditList.loadFailed') }}
            <el-button size="small" @click="fetchData">{{ t('common.refresh') }}</el-button>
          </span>
        </template>
      </el-alert>
      <el-table :data="tableData" v-loading="loading">
        <el-table-column prop="reportNo" :label="t('auditList.colReportNo')" min-width="180" show-overflow-tooltip />
        <el-table-column prop="enterpriseName" :label="t('auditList.colEnterpriseName')" min-width="180" />
        <el-table-column prop="title" :label="t('auditList.colReportTitle')" min-width="200" show-overflow-tooltip />
        <el-table-column prop="totalEmission" :label="t('auditList.colTotalEmission')" min-width="130">
          <template #header>
            <span>{{ t('auditList.colTotalEmission') }}<TermTip term="tco2e" /></span>
          </template>
          <template #default="{ row }">{{ formatNumber(row.totalEmission) }} tCO2e</template>
        </el-table-column>
        <el-table-column prop="statusText" :label="t('auditList.colStatus')" min-width="100">
          <template #default="{ row }">
            <StatusTag domain="report" :status="row.status" />
          </template>
        </el-table-column>
        <!-- 审核轮次紧跟状态列：轮次是报告事实（§S5 谓词 B），只读 status + lastReviewRound，
             与 activeTab 无关，因此同一行在两个标签页里显示同一个值。 -->
        <el-table-column :label="t('auditList.colReviewRound')" min-width="110">
          <template #default="{ row }">
            <el-tag type="info" effect="plain" size="small">
              {{ t('auditList.reviewRound', { n: reviewRoundOf(row) }) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column :label="t('auditList.colSignature')" min-width="110" align="center">
          <template #header>
            <span>{{ t('auditList.colSignature') }}<TermTip term="verifySignature" /></span>
          </template>
          <template #default="{ row }">
            <el-tag v-if="row.signatureValid === true" type="success"><el-icon><CircleCheck /></el-icon> {{ t('auditList.sigValid') }}</el-tag>
            <el-tag v-else-if="row.signatureValid === false" type="danger"><el-icon><CircleClose /></el-icon> {{ t('auditList.sigInvalid') }}</el-tag>
            <el-tag v-else-if="row.signatureData" type="info"><el-icon><Key /></el-icon> {{ t('auditList.sigSigned') }}</el-tag>
            <el-tag v-else type="info">— {{ t('auditList.sigUnsigned') }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="createdAt" :label="t('auditList.colCreateTime')" min-width="170">
          <template #default="{ row }">{{ formatDateTime(row.reviewedAt || row.createdAt) }}</template>
        </el-table-column>
        <el-table-column :label="t('auditList.colOperation')" width="110" fixed="right">
          <template #default="{ row }">
            <template v-if="canReviewRow(row)">
              <el-tooltip
                :disabled="isQualified"
                content="当前执业资格证无效或已吊销，无法执行审核操作"
                placement="top"
              >
                <span>
                  <el-button
                    link
                    type="primary"
                    :disabled="!isQualified"
                    @click="openReviewDialog(row)"
                  >
                    {{ t('auditList.reviewAction') }}
                  </el-button>
                </span>
              </el-tooltip>
            </template>
            <span v-else class="empty-op">-</span>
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

    <el-dialog v-model="reviewDialogVisible" :title="t('auditList.dialogTitle')" width="880px" destroy-on-close>
      <!-- 强度评估加载态：详情请求在途时给一行明确提示，不让审核员以为界面卡住 -->
      <div v-if="intensityLoading" class="intensity-loading" data-testid="intensity-loading">
        <el-skeleton :rows="1" animated />
        <p class="intensity-loading__text">{{ t('auditList.intensityLoading') }}</p>
      </div>

      <!--
        排放强度合理性提示（判据 6 第二半 / REQ-P-09）。
        仅 INTENSITY_OUT_OF_RANGE 渲染；UNAVAILABLE / NO_BENCHMARK 都不渲染（缺信息不是异常）。
        这是「提示阈值」不是「核查判定」，且**不阻断**审核。
      -->
      <el-alert
        v-if="intensityWarning"
        type="warning"
        :closable="false"
        show-icon
        class="intensity-alert"
        data-testid="intensity-alert"
      >
        <template #title>{{ t('auditList.intensityAlertTitle') }}</template>
        <p class="intensity-alert__detail">{{ intensityWarning }}</p>
        <p class="intensity-alert__note">{{ t('auditList.intensityAlertNote') }}</p>
      </el-alert>

      <!-- ============================================================
           [A] 待审两数（只读）—— REQ-S3-01(a) + REQ-S3-02 + REQ-S3-03
           结构铁律：只读区**不得**包在 el-form / el-form-item 里。
           六列对照表在 label-width=110px 的 form-item 内装不下，层次也读不出来。
           ============================================================ -->
      <section class="review-block" data-testid="review-block-two-number">
        <div class="review-block__head">
          <h3 class="review-block__title">{{ t('auditReview.sectionTwoNumber') }}</h3>
          <div class="review-block__chips">
            <el-tag type="info" effect="plain" size="small" data-testid="review-round-chip">
              {{ t('auditList.reviewRound', { n: showReviewRound }) }}
            </el-tag>
            <el-tag
              :type="rowSignatureValid === false ? 'danger' : rowSignatureValid === true ? 'success' : 'info'"
              size="small"
            >
              <template v-if="rowSignatureValid === true">{{ t('auditList.sigValid') }}</template>
              <template v-else-if="rowSignatureValid === false">{{ t('auditList.sigInvalid') }}</template>
              <template v-else-if="rowHasSignature">{{ t('auditList.sigSigned') }}</template>
              <template v-else>{{ t('auditList.sigUnsigned') }}</template>
            </el-tag>
          </div>
        </div>
        <p v-if="rowSignatureValid === false" class="signature-warn">{{ t('auditList.invalidApproveHint') }}</p>

        <!-- 六列对照表：表头逐字对齐官方《核查结果数据表》。
             「是否一致」只靠字重与墨色区分，**不着色**（不一致不是错误）。 -->
        <el-table :data="comparisonRows" size="small" border class="comparison-table" data-testid="comparison-table">
          <el-table-column
            :label="t('auditReview.colItem')"
            min-width="180"
          >
            <template #default="{ row }">{{ t(row.itemKey) }}</template>
          </el-table-column>
          <el-table-column :label="t('auditReview.colPrior')" min-width="110" align="right">
            <template #default="{ row }"><span class="num">{{ priorText(row.prior) }}</span></template>
          </el-table-column>
          <el-table-column :label="t('auditReview.colCurrent')" min-width="110" align="right">
            <template #default="{ row }"><span class="num">{{ currentText(row.current) }}</span></template>
          </el-table-column>
          <el-table-column :label="t('auditReview.colConsistent')" min-width="110">
            <template #default="{ row }">
              <span :class="['consistency', `consistency--${row.consistency}`]">{{ consistencyText(row.consistency) }}</span>
            </template>
          </el-table-column>
          <el-table-column :label="t('auditReview.colDelta')" min-width="110" align="right">
            <template #default="{ row }">
              <span class="num">{{ row.deltaText ?? t('auditReview.deltaNotApplicable') }}</span>
            </template>
          </el-table-column>
          <el-table-column :label="t('auditReview.colReason')" min-width="110">
            <template #default="{ row }">{{ reasonText(row) }}</template>
          </el-table-column>
        </el-table>

        <!-- 范围二算式行 + 因子脚注（全部来自后端 DTO，前端不解析载荷、不回退常量） -->
        <p class="formula-line" :class="{ 'formula-line--unavailable': !scope2Formula.available }" data-testid="scope2-formula">
          {{ scope2Formula.text }}
        </p>
        <p class="factor-note" :data-factor-note="factorNote.kind">{{ factorNote.text }}</p>

        <!-- 表下口径说明：本系统不逐项采集文字理由，理由整单记入审核意见 -->
        <p class="table-footnote">{{ t('auditReview.tableFootnote') }}</p>

        <!-- 形态分流：只有历史 25 参报告（templateType 非空）才渲染折叠区，且默认收起。
             两数报告整块不渲染，也不挂载 EmissionDataPanel（REQ-S3-03 原文）。 -->
        <el-collapse v-if="showNationalDetail" v-model="nationalDetailExpanded" class="national-detail">
          <el-collapse-item :title="t('auditList.emissionDetail')" name="national">
            <p class="national-detail__hint">{{ t('auditReview.nationalDetailHint') }}</p>
            <EmissionDataPanel :data="reviewingRow?.emissionData" />
          </el-collapse-item>
        </el-collapse>
      </section>

      <!-- [B] 数据来源声明 —— REQ-S3-01(b) / REQ-S3-04 / D-22-08 -->
      <section class="review-block" data-testid="review-block-source">
        <div class="review-block__head">
          <h3 class="review-block__title">{{ t('auditReview.sectionSource') }}</h3>
        </div>
        <el-descriptions v-if="hasDeclaredSource" :column="2" border size="small">
          <el-descriptions-item :label="t('twoNumber.sourceTypeLabel')">{{ sourceTypeLabel }}</el-descriptions-item>
          <el-descriptions-item :label="t('twoNumber.sourceVoucherNo')">
            <span class="voucher-no">{{ reviewingRow?.dataSource?.voucherNo || '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item :label="t('twoNumber.sourceIssuer')">{{ reviewingRow?.dataSource?.issuer || '—' }}</el-descriptions-item>
          <el-descriptions-item :label="t('twoNumber.sourceIssuedOn')">{{ reviewingRow?.dataSource?.issuedOn || '—' }}</el-descriptions-item>
        </el-descriptions>
        <template v-else>
          <el-tag type="info" effect="plain" size="small" data-testid="source-undeclared">
            {{ t('auditReview.sourceUndeclared') }}
          </el-tag>
          <p class="source-hint">{{ t('auditReview.sourceEmptyHint') }}</p>
        </template>
      </section>

      <!-- [C] 佐证附件 —— REQ-S3-01(c)，既有区块原样搬入，不重写下载链路 -->
      <section class="review-block" data-testid="review-block-attachments">
        <div class="review-block__head">
          <h3 class="review-block__title">{{ t('auditList.labelAttachments') }}</h3>
        </div>
        <div class="review-attachments" data-testid="review-attachments">
            <div v-if="reviewAttachments.length === 0" class="review-attachments__empty">
              {{ t('auditList.attachmentsEmpty') }}
            </div>
            <ul v-else class="review-attachments__list">
              <li v-for="(item, index) in reviewAttachments" :key="item.objectName || index" class="review-attachments__item">
                <div class="review-attachments__meta">
                  <span class="review-attachments__name" :title="item.name">{{ item.name }}</span>
                  <span class="review-attachments__size">{{ formatAttachmentSize(item.size) }}</span>
                  <span v-if="item.hash" class="review-attachments__hash" :title="item.hash">
                    SHA-256: {{ item.hash.slice(0, 12) }}…{{ item.hash.slice(-8) }}
                  </span>
                </div>
                <el-button
                  link
                  type="primary"
                  :loading="attachmentDownloading === item.objectName"
                  :disabled="!item.downloadable"
                  @click="onDownloadAttachment(item)"
                >
                  {{ t('auditList.attachmentDownload') }}
                </el-button>
              </li>
            </ul>
            <p v-if="reviewAttachments.some((item) => !item.downloadable)" class="review-attachments__warn">
              {{ t('auditList.attachmentUnresolvable') }}
            </p>
        </div>
      </section>

      <!-- [P] 规则预检卡片（既有，非 AI 模型）——支撑区，视觉权重低于 [D]。
           两处内联字号随搬迁归一：13.5px → scoped 13/600、12px → scoped 12.5/400。
           13.5px 不在 ALLOWED_FONT_SIZES 白名单里，也不在唯一字号集内。 -->
      <div v-if="rulePrecheck" class="ai-preaudit-card" data-testid="rule-precheck">
        <div class="rule-precheck-head">
          <div class="rule-precheck-head__left">
            <div class="rule-precheck-title-row">
              <el-icon color="var(--color-chart-1)" :size="15"><Cpu /></el-icon>
              <strong class="rule-precheck-title">{{ t('auditList.rulePrecheckTitle') }}</strong>
            </div>
            <el-tag :type="rulePrecheck.statusType" size="small">{{ rulePrecheck.statusText }}</el-tag>
          </div>
          <el-button size="small" type="primary" link @click="applyRulePrecheckComment">
            {{ t('auditList.btnAdoptRuleComment') }}
          </el-button>
        </div>
        <p class="rule-precheck-note">{{ t('auditList.rulePrecheckNote') }}</p>
        <div class="rule-precheck-findings">
          <div v-for="(f, idx) in rulePrecheck.findings" :key="idx" class="rule-precheck-findings__item">
            • {{ f }}
          </div>
        </div>
      </div>

      <!-- [D] 审核结论 / 审核意见 —— REQ-S3-01(d) + REQ-S3-04。
           el-form **只包这一块**：它是唯一的输入区，只有它有 label 宽度与校验语义。 -->
      <section class="review-block review-block--last" data-testid="review-block-decision">
        <div class="review-block__head">
          <h3 class="review-block__title">{{ t('auditReview.sectionDecision') }}</h3>
        </div>
        <el-form label-width="110px">
          <el-form-item :label="t('auditList.labelResult')">
            <el-radio-group v-model="reviewForm.approved">
              <el-radio :value="true">{{ t('auditList.approve') }}</el-radio>
              <el-radio :value="false">{{ t('auditList.reject') }}</el-radio>
            </el-radio-group>
            <div v-if="!reviewForm.approved" class="reject-credit-notice">
              <span class="reject-credit-notice__inner">
                <el-icon color="var(--color-status-warning)"><Warning /></el-icon>
                {{ t('quickReasons.creditNotice') }}
              </span>
            </div>
          </el-form-item>

          <el-form-item :label="t('auditList.labelComment')">
            <div v-if="!reviewForm.approved" class="quick-reasons-panel">
              <span class="quick-reasons-title">{{ t('quickReasons.title') }}:</span>
              <div class="quick-reasons-tags">
                <el-tag
                  v-for="rKey in quickRejectReasons"
                  :key="rKey"
                  size="small"
                  class="quick-reason-tag"
                  effect="plain"
                  type="warning"
                  @click="applyQuickRejectReason(rKey)"
                >
                  + {{ t(rKey) }}
                </el-tag>
              </div>
            </div>
            <el-input
              ref="commentInputRef"
              v-model="reviewForm.comment"
              type="textarea"
              :rows="4"
              :placeholder="t('auditList.enterComment')"
            />
            <!-- 行内校验文案位（Task 3 接 commentError）；--pen-danger + Label 档 -->
            <p v-if="commentError" class="comment-error" data-testid="comment-required-inline">
              {{ t('auditReview.commentRequiredInline') }}
            </p>
          </el-form-item>
        </el-form>
      </section>

      <template #footer>
        <el-button @click="closeReviewDialog" :disabled="reviewSubmitting">{{ t('common.cancel') }}</el-button>
        <el-tooltip
          :disabled="isQualified"
          content="当前执业资格证无效或已吊销，无法执行审核操作"
          placement="top"
        >
          <span>
            <el-button
              type="primary"
              :loading="reviewSubmitting"
              :disabled="!isQualified"
              @click="submitReview"
            >{{ t('auditReview.submitDecision') }}</el-button>
          </span>
        </el-tooltip>
      </template>
    </el-dialog>

    <!-- 角色取 store 而不是写死 REVIEWER：路由 meta.roles 含 ADMIN，
         写死会让管理员看到一张空面板（ADMIN 在矩阵里同样拥有 REPORT_ANALYSIS）。 -->
    <AiAssistantFab :role="appStore.role" page="audit-list" entity-type="REPORT" />
  </section>
</template>

<style scoped>
.audit-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
}

.reviewer-strip {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  font-size: var(--fs-sub);
  color: var(--pen-muted);
}

.load-failed-alert {
  margin-bottom: var(--space-3);
}

/* ==================== 审核一屏四块（§S1 结构铁律） ==================== */

/* 块与块之间 --space-4；只读块加发丝线 + 下内边距，[D] 是终点不加。
   不加背景色、不加阴影、不加圆角容器——分隔靠发丝线，与 pen 全站一致。 */
.review-block {
  margin-bottom: var(--space-4);
  padding-bottom: var(--space-3);
  border-bottom: 1px solid var(--pen-border);
}

.review-block--last {
  margin-bottom: 0;
  padding-bottom: 0;
  border-bottom: none;
}

.review-block__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  margin-bottom: var(--space-2);
}

/* Heading 档：16px / 600（唯一字重集 {400,600}） */
.review-block__title {
  margin: 0;
  font-size: var(--text-md);
  font-weight: 600;
  line-height: 1.3;
  color: var(--pen-ink);
}

.review-block__chips {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1);
}

/* 数字统一等宽，避免上下行位数不同时抖动 */
.num {
  font-variant-numeric: tabular-nums;
}

/* 一致性三态：**只用字重与墨色区分**（不一致不是错误，禁止 danger/warning/success） */
.consistency--consistent,
.consistency--uncomparable {
  color: var(--pen-muted);
  font-weight: 400;
}

.consistency--inconsistent {
  color: var(--pen-ink);
  font-weight: 600;
}

/* Display 档（16/400）+ tabular-nums：scope2 算式行的结果值 */
.formula-line {
  margin: var(--space-2) 0 0;
  font-size: var(--text-md);
  font-weight: 400;
  font-variant-numeric: tabular-nums;
  color: var(--pen-ink);
}

.formula-line--unavailable {
  font-size: var(--fs-sub);
  color: var(--pen-muted);
}

/* Label 档：因子脚注 / 表下口径说明 / 来源未声明说明 */
.factor-note,
.table-footnote,
.source-hint {
  margin: var(--space-1) 0 0;
  font-size: var(--fs-sub);
  line-height: 1.5;
  color: var(--pen-muted);
}

.table-footnote {
  margin-top: var(--space-2);
}

.national-detail {
  margin-top: var(--space-3);
}

.national-detail__hint {
  margin: 0 0 var(--space-2);
  font-size: var(--fs-sub);
  color: var(--pen-muted);
}

/* 凭证编号零格式校验，可任意长：单行 break-all 折行，不截断不加省略号 */
.voucher-no {
  word-break: break-all;
}

.comment-error {
  margin: var(--space-1) 0 0;
  font-size: var(--fs-sub);
  line-height: 1.5;
  white-space: normal;
  color: var(--pen-danger);
}

.load-failed-alert__title {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3);
}

.identity-line,
.identity-sub {
  color: var(--pen-muted);
  font-size: var(--fs-sub);
}

.empty-op {
  color: var(--pen-faint);
}

.signature-warn {
  margin-left: var(--space-2-5);
  color: var(--pen-danger);
  font-size: var(--fs-sub);
}

.reject-credit-notice {
  margin-top: var(--space-1-5);
  font-size: var(--fs-sub);
  color: var(--pen-danger);
}

.reject-credit-notice__inner {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1);
}

.quick-reasons-panel {
  width: 100%;
  margin-bottom: var(--space-2);
}

.quick-reasons-title {
  font-size: var(--fs-sub);
  color: var(--pen-muted);
  margin-right: var(--space-2);
}

.quick-reasons-tags {
  display: inline-flex;
  flex-wrap: wrap;
  gap: var(--space-1-5);
  margin-top: var(--space-1);
}

/* ---------- 佐证附件区块 ---------- */
.review-attachments {
  width: 100%;
}

.review-attachments__empty {
  color: var(--pen-muted);
  font-size: var(--fs-sub);
}

.review-attachments__list {
  list-style: none;
  margin: 0;
  padding: 0;
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: var(--space-1-5);
}

.review-attachments__item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  padding: var(--space-2) var(--space-2-5);
  background: var(--pen-raised);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

.review-attachments__meta {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.review-attachments__name {
  color: var(--color-text);
  font-size: var(--fs-sub);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.review-attachments__size,
.review-attachments__hash {
  color: var(--pen-muted);
  font-size: var(--fs-sub);
}

.review-attachments__warn {
  margin: var(--space-1-5) 0 0;
  color: var(--pen-danger);
  font-size: var(--fs-sub);
}

/* [P] 规则预检卡片：不再有 110px 左缩进——它已离开 el-form，缩进只会让它
   看起来像某个 form-item 的附属品，而它汇总的是前三块的事实。
   底色（--pen-raised）、发丝线、圆角都不动。 */
.ai-preaudit-card {
  margin: 0 0 var(--space-4);
  padding: var(--space-3);
  background: var(--pen-raised);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

.rule-precheck-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: var(--space-2);
}

.rule-precheck-head__left {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

.rule-precheck-title-row {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1-5);
}

/* 字号归一（唯一一处既有内联字号整改）：内联 13.5px → 13px / 600。
   13.5px 既不在唯一字号集 {16,13,12.5}，也不在 ALLOWED_FONT_SIZES 白名单里。
   视觉权重仍低于四个块的 Heading 16/600——同字重、小字号，排序自然成立。 */
.rule-precheck-title {
  color: var(--color-text);
  font-size: var(--fs-body);
  font-weight: 600;
}

/* 字号归一：内联 12px → 12.5px / 400（Label 档）。
   12px 虽在 ALLOWED_FONT_SIZES 白名单内，但不在唯一字号集，故随搬迁收敛到 12.5。 */
.rule-precheck-findings {
  font-size: var(--fs-sub);
  font-weight: 400;
  line-height: 1.6;
  color: var(--color-text-muted);
}

.rule-precheck-findings__item {
  margin-bottom: 2px;
}

.rule-precheck-note {
  margin: 0 0 var(--space-2);
  font-size: var(--fs-sub);
  color: var(--pen-muted);
}

.quick-reason-tag {
  cursor: pointer;
  transition: all 0.2s ease;
}

.quick-reason-tag:hover {
  transform: translateY(-1px);
}

/* 强度评估加载态：与表单对齐，避免抽屉顶部元素跳动 */
.intensity-loading {
  margin-bottom: var(--space-3);
}

.intensity-loading__text {
  margin: var(--space-1) 0 0;
  font-size: var(--fs-sub);
  color: var(--pen-muted);
}

/* 强度偏离提示：非阻断，视觉上低于验签失败告警 */
.intensity-alert {
  margin-bottom: var(--space-3);
}

.intensity-alert__detail {
  margin: var(--space-1) 0 0;
  font-size: var(--fs-sub);
  line-height: 1.6;
}

.intensity-alert__note {
  margin: var(--space-1) 0 0;
  font-size: var(--fs-sub);
  color: var(--pen-muted);
}
</style>
