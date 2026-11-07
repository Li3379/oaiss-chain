<script setup lang="ts">
/**
 * ==============================================================================
 * 【组件模块】：企业端 - 碳核算报告填报表单 (Carbon Report Form)
 * 【宿主页面】：views/enterprise/CarbonUpload.vue（/enterprise/carbon/upload）
 * 【拆分依据】：D-15-13 第一步「先拆、再并」——列表与送审编排留在宿主页，
 *              弹窗内的一切表单逻辑收拢到这里，后续分层 UI 才有唯一落点。
 * 【访问权限】：ROLE_ENTERPRISE（由宿主页面与后端 @PreAuthorize 双重把关）
 * 【职责边界】：
 *   1. 填报表单（核算周期、产量、机组类型、标题、报告类型、排放数据）
 *   2. 排放数据结构化编辑器（三列模型 + JSON 文本区，本次迁移原样保留）
 *   3. 模板导出 / 导入与导入预览弹窗、导入确认（立刻建草稿）
 *   4. 附件上传与 SHA-256 存证指纹
 *   5. 创建 / 更新两条提交分支
 * 【不负责】：列表、筛选、分页、统计、批量送审、删除、详情跳转、AI 分析
 * 【对外契约】：props = visible / mode / reportId / initial；events = update:visible / saved
 * ==============================================================================
 */
import { reactive, ref, computed, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Lock, Paperclip } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import { createReport, updateReport, getPriorPeriodParams } from '../../api/carbon'
import { downloadTemplate, importTemplate } from '../../api/carbonTemplate'
import { uploadFile } from '../../api/file'
import type { CarbonReportResponse, PriorPeriodParamsResponse } from '../../types'
import type { TemplatePreviewResponse, TemplateSuggestedMeta, TemplateType } from '../../types/carbonTemplate'
import { formatDateTime, formatNumber } from '../../utils/format'
import EmissionComposition from '../../components/EmissionComposition.vue'
import EmissionDataPanel from '../../components/EmissionDataPanel.vue'
import TermTip from '../../components/TermTip.vue'

const props = withDefaults(
  defineProps<{
    /** 双向：弹窗可见性 */
    visible: boolean
    /** 打开时的模式。编辑态由宿主页在详情兜底完成后置为 'edit' */
    mode?: 'create' | 'edit'
    /** 编辑态的报告主键；创建态为 null */
    reportId?: number | null
    /**
     * 初始数据。编辑态为已完成详情兜底的完整行；创建态可为空，
     * 也可为宿主页从 localStorage 读到的草稿（此时不含 id/reportNo）。
     */
    initial?: Partial<CarbonReportResponse> | null
  }>(),
  { mode: 'create', reportId: null, initial: null },
)

const emit = defineEmits<{
  (e: 'update:visible', value: boolean): void
  (e: 'saved', report: CarbonReportResponse): void
}>()

const { t } = useI18n()

/** 弹窗可见性：props 进、事件出，宿主页用 v-model:visible 绑定 */
const dialogVisible = computed({
  get: () => props.visible,
  set: (value: boolean) => emit('update:visible', value),
})

/** 非空时处于「修改已有报告」模式。导出写回宿主页不负责，宿主只关心列表刷新 */
const editingReportId = ref<number | null>(null)
const formRef = ref()
const submitting = ref(false)
const formModel = reactive({
  accountingPeriod: '',
  title: '',
  reportType: 1,
  emissionData: '',
  calculationMethod: '',
  attachments: '',
  // ===== 组件1：配额发放依据 =====
  // 核算周期拆结构化字段——accountingPeriod 是无格式约束的自由文本，
  // 无法承载「同企业同周期唯一」这条约束。accountingPeriod 降为展示值，
  // 由 periodYear + periodQuarter 自动拼出。
  periodYear: null as number | null,
  periodQuarter: null as number | null,
  outputQuantity: null as number | null,
  outputUnit: 'MWh',
  unitType: '' as string,
})

/* ---------- 附件：真实文件上传与 SHA-256 存证指纹计算 ---------- */
// objectName 是 MinIO 对象的真实主键，审核端凭它换取预签名链接；
// url 仍保留落库以兼容历史数据（未签名直连地址在私有桶下不可访问，仅作留档）
type UploadedAttachment = { name: string; objectName: string; url: string; size: number; hash?: string }
const attachmentList = ref<UploadedAttachment[]>([])
const attachmentUploading = ref(false)

async function computeFileSha256(file: File): Promise<string> {
  const buffer = await file.arrayBuffer()
  const hashBuffer = await crypto.subtle.digest('SHA-256', buffer)
  const hashArray = Array.from(new Uint8Array(hashBuffer))
  return hashArray.map(b => b.toString(16).padStart(2, '0')).join('')
}

const syncAttachments = () => {
  formModel.attachments = attachmentList.value.length > 0
    ? JSON.stringify(attachmentList.value.map(({ name, objectName, url, size, hash }) => ({ name, objectName, url, size, hash })))
    : ''
}

const onAttachmentUpload = async (options: { file: File }) => {
  try {
    attachmentUploading.value = true
    const [result, fileHash] = await Promise.all([
      uploadFile(options.file, 'reports'),
      computeFileSha256(options.file).catch(() => '')
    ])
    attachmentList.value.push({
      name: options.file.name,
      objectName: result.objectName,
      url: result.url,
      size: result.size,
      hash: fileHash,
    })
    syncAttachments()
    ElMessage.success(t('carbonUpload.attachmentUploadSuccess'))
  } catch {
    ElMessage.error(t('carbonUpload.attachmentUploadFailed'))
  } finally {
    attachmentUploading.value = false
  }
}

const removeAttachment = (index: number) => {
  attachmentList.value.splice(index, 1)
  syncAttachments()
}

const formatAttachmentSize = (size: number) => {
  if (size >= 1024 * 1024) return `${(size / 1024 / 1024).toFixed(1)} MB`
  if (size >= 1024) return `${(size / 1024).toFixed(0)} KB`
  return `${size} B`
}

/* ---------- 排放数据：结构化填写（ELI5 改造，替代纯 JSON 粘贴） ---------- */
type EmissionRow = { name: string; activity: number | null; factor: number | null }
type ScopeKey = 'scope1' | 'scope2' | 'scope3'

const emissionMode = ref<'structured' | 'json'>('structured')

function emptyScopeRows(): EmissionRow[] {
  return [{ name: '', activity: null, factor: null }]
}

const structuredScopes = reactive<Record<ScopeKey, EmissionRow[]>>({
  scope1: emptyScopeRows(),
  scope2: emptyScopeRows(),
  scope3: emptyScopeRows(),
})

const scopeMeta = computed(() => [
  { key: 'scope1' as ScopeKey, title: t('structuredForm.scope1Title'), tip: 'scope1' },
  { key: 'scope2' as ScopeKey, title: t('structuredForm.scope2Title'), tip: 'scope2' },
  { key: 'scope3' as ScopeKey, title: t('structuredForm.scope3Title'), tip: 'scope3' },
])

function addRow(scope: ScopeKey) {
  structuredScopes[scope].push({ name: '', activity: null, factor: null })
}

function removeRow(scope: ScopeKey, index: number) {
  structuredScopes[scope].splice(index, 1)
}

const validRows = (rows: EmissionRow[]) =>
  rows.filter(
    (row) =>
      typeof row.activity === 'number' &&
      typeof row.factor === 'number' &&
      row.activity >= 0 &&
      row.factor >= 0,
  )

const scopeSubtotal = (rows: EmissionRow[]) =>
  validRows(rows).reduce((sum, row) => sum + (row.activity as number) * (row.factor as number), 0)

const structuredRowCount = computed(() =>
  scopeMeta.value.reduce((sum, scope) => sum + validRows(structuredScopes[scope.key]).length, 0),
)

const grandTotal = computed(() =>
  scopeMeta.value.reduce((sum, scope) => sum + scopeSubtotal(structuredScopes[scope.key]), 0),
)

function formatEmissionNumber(value: number): string {
  return value.toLocaleString('zh-CN', { maximumFractionDigits: 4 })
}

function buildEmissionJson(): string {
  const payload: Record<string, Array<Record<string, unknown>>> = {}
  for (const scope of scopeMeta.value) {
    const rows = validRows(structuredScopes[scope.key]).map((row) => {
      const item: Record<string, unknown> = {
        activity_data: row.activity,
        emission_factor: row.factor,
      }
      const name = row.name.trim()
      if (name) item.name = name
      return item
    })
    if (rows.length > 0) payload[scope.key] = rows
  }
  return Object.keys(payload).length > 0 ? JSON.stringify(payload, null, 2) : ''
}

watch(
  () => JSON.stringify(structuredScopes),
  () => {
    if (emissionMode.value === 'structured') {
      formModel.emissionData = buildEmissionJson()
    }
  },
  { immediate: true },
)

function resetStructuredScopes() {
  structuredScopes.scope1 = emptyScopeRows()
  structuredScopes.scope2 = emptyScopeRows()
  structuredScopes.scope3 = emptyScopeRows()
  formModel.emissionData = ''
}

// 常见排放源国家推荐因子下拉预设
const presetSources = computed<Record<string, Array<{ name: string; factor: number; unit: string }>>>(() => ({
  scope1: [
    { name: t('presetEmissions.coalAnthracite'), factor: 2.77, unit: 'tCO2/t' },
    { name: t('presetEmissions.coalBituminous'), factor: 2.49, unit: 'tCO2/t' },
    { name: t('presetEmissions.naturalGas'), factor: 2.16, unit: 'tCO2/万m³' },
    { name: t('presetEmissions.gasoline'), factor: 2.98, unit: 'tCO2/t' },
    { name: t('presetEmissions.diesel'), factor: 3.10, unit: 'tCO2/t' },
  ],
  scope2: [
    { name: t('presetEmissions.gridEast'), factor: 0.70, unit: 'tCO2/MWh' },
    { name: t('presetEmissions.gridNorth'), factor: 0.88, unit: 'tCO2/MWh' },
    { name: t('presetEmissions.gridNational'), factor: 0.58, unit: 'tCO2/MWh' },
  ],
  scope3: [
    { name: t('presetEmissions.commute'), factor: 0.15, unit: 'tCO2/人次' },
    { name: t('presetEmissions.flightEconomy'), factor: 0.11, unit: 'tCO2/千人公里' },
  ],
}))

function onSelectPreset(scopeKey: 'scope1' | 'scope2' | 'scope3', index: number, presetName: string) {
  const list = presetSources.value[scopeKey] || []
  const match = list.find((p) => p.name === presetName)
  if (match && structuredScopes[scopeKey][index]) {
    structuredScopes[scopeKey][index].name = match.name
    structuredScopes[scopeKey][index].factor = match.factor
  }
}

/* ---------- 模板驱动填报：导出模板 / 导入数据（D-02 / D-08，与既有编辑器并存） ---------- */
const TEMPLATE_FILE_NAMES: Record<TemplateType, string> = {
  POWGEN_25: 'OAISS_发电企业碳核算模板',
  POWERGRID_9: 'OAISS_电网企业碳核算模板',
}

const importing = ref(false)
const importPreview = ref<TemplatePreviewResponse | null>(null)
const importDialogVisible = ref(false)

/**
 * 导出模板：Blob → object URL → <a download> → 立即 revoke。
 *
 * 不 revoke 会把每次下载的 Blob 一直留在内存里；中文文件名依赖 <a download>，
 * 不能把 object URL 直接当链接文案。
 */
const onDownloadTemplate = async (type: unknown) => {
  if (type !== 'POWGEN_25' && type !== 'POWERGRID_9') return
  const templateType: TemplateType = type
  let objectUrl = ''
  try {
    const blob = await downloadTemplate(templateType)
    objectUrl = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = objectUrl
    link.download = `${TEMPLATE_FILE_NAMES[templateType]}_${new Date().getFullYear()}.xlsx`
    document.body.appendChild(link)
    link.click()
    document.body.removeChild(link)
  } catch {
    ElMessage.error(t('carbonTemplate.downloadFailed'))
  } finally {
    if (objectUrl) URL.revokeObjectURL(objectUrl)
  }
}

/**
 * 上传模板：valid=false 也是 HTTP 200 的业务结果，因此同样打开弹窗，
 * 由弹窗按 valid 分支渲染「预览明细」或「逐单元格错误清单」。
 */
const onImportFile = async (file: File) => {
  if (!file || importing.value) return
  importing.value = true
  try {
    importPreview.value = await importTemplate(file)
    importDialogVisible.value = true
  } catch {
    // 失败提示由 request.ts 响应拦截器统一弹出：它拿到的是后端原文
    // （如「模板只支持一份报告，检出第 5 行仍有多余数据」）。
    // 这里再弹一条通用「请检查文件格式与大小」只会盖掉那条更准确的信息，
    // 而且在多行被拒时那句话本身是错的 —— 格式和大小都没有问题。
  } finally {
    importing.value = false
  }
}

/**
 * 后端逐单元格错误码 → i18n 键。
 *
 * 后端只给码（`import.required` 等）不拼中文：码是稳定契约，文案由前端按语言渲染。
 * 负值走 `errBelowMin`（`import.negativeNotAllowed` 已随校验口径删除，不留映射分支）。
 */
const IMPORT_ERROR_KEYS: Record<string, string> = {
  'import.required': 'carbonTemplate.errRequired',
  'import.notNumber': 'carbonTemplate.errNotNumber',
  'import.belowMin': 'carbonTemplate.errBelowMin',
  'import.aboveMax': 'carbonTemplate.errAboveMax',
  'import.notInteger': 'carbonTemplate.errNotInteger',
  'import.noDataRows': 'carbonTemplate.errNoDataRows',
  'import.magnitudeOutOfRange': 'carbonTemplate.errMagnitudeOutOfRange',
}

/**
 * 未知码原样显示（`未识别 + 码`）而不是统一「未知错误」：
 * 后端新增码时若被抹平，界面上就无法诊断。
 */
function errorText(code: string): string {
  const key = IMPORT_ERROR_KEYS[code]
  return key ? t(key) : `${t('carbonTemplate.errUnknown')} (${code})`
}

/** 模板类型 → 人读文案（复用「导出模板」下拉的同一套措辞） */
function templateTypeLabel(type: TemplateType): string {
  return t(type === 'POWGEN_25' ? 'carbonTemplate.exportPowgen' : 'carbonTemplate.exportPowergrid')
}

/** 从 `YYYY-Qn` 反解核算周期（suggestedMeta 缺 periodYear/periodQuarter 时兜底） */
function parseAccountingPeriod(value: string | undefined): { year: number | null; quarter: number | null } {
  if (!value) return { year: null, quarter: null }
  const quarterMatch = /^(\d{4})-Q([1-4])$/.exec(value.trim())
  if (quarterMatch) return { year: Number(quarterMatch[1]), quarter: Number(quarterMatch[2]) }
  const yearMatch = /^(\d{4})$/.exec(value.trim())
  return { year: yearMatch ? Number(yearMatch[1]) : null, quarter: null }
}

/**
 * D-04：确认导入 → 立刻建草稿。
 *
 * emissionData 原样来自预览体，落库复用既有 POST /carbon/reports；
 * 服务端会重跑 EmissionDataValidator，预览与落库因此不可能分裂。
 * 不把结果反填 structuredScopes —— 国标 25 参不是「排放源 × 活动 × 因子」三列模型。
 *
 * 建好的草稿直接切到编辑态继续修改（原宿主页 openEditDialog 的等价行为），
 * 列表刷新交给宿主页的 `saved` 处理。
 */
async function onConfirmImport() {
  const preview = importPreview.value
  if (!preview || !preview.valid || importing.value) return
  if (!formModel.unitType) {
    // 机组类型模板里没有，必须由用户选；配额算不出来时审核必失败
    ElMessage.error(t('carbonUpload.selectUnitType'))
    return
  }

  const suggestedMeta: TemplateSuggestedMeta = preview.suggestedMeta ?? {}
  const derivedPeriod = parseAccountingPeriod(suggestedMeta.accountingPeriod)
  const rawOutputQuantity = formModel.outputQuantity ?? suggestedMeta.outputQuantity
  // 统一 Number(...) 归一：避免 JSON 反序列化口径差异把字符串送进后端数值字段
  const outputQuantity = rawOutputQuantity == null ? undefined : Number(rawOutputQuantity)
  const periodYear = suggestedMeta.periodYear ?? derivedPeriod.year ?? undefined
  const periodQuarter = suggestedMeta.periodQuarter ?? derivedPeriod.quarter ?? undefined

  importing.value = true
  try {
    formModel.emissionData = preview.emissionData || ''
    formModel.accountingPeriod = suggestedMeta.accountingPeriod ?? formModel.accountingPeriod
    formModel.title = suggestedMeta.title ?? formModel.title
    formModel.calculationMethod = suggestedMeta.calculationMethod ?? formModel.calculationMethod
    formModel.periodYear = periodYear ?? null
    formModel.periodQuarter = periodQuarter ?? null
    formModel.outputQuantity = outputQuantity ?? null
    emissionMode.value = 'json'

    const report = await createReport({
      accountingPeriod: formModel.accountingPeriod.trim(),
      title: formModel.title.trim(),
      reportType: formModel.reportType,
      emissionData: preview.emissionData || '',
      calculationMethod: formModel.calculationMethod || undefined,
      attachments: formModel.attachments || undefined,
      periodYear,
      periodQuarter,
      outputQuantity,
      outputUnit: formModel.outputUnit,
      unitType: formModel.unitType || undefined,
    })

    importDialogVisible.value = false
    ElMessage.success(t('carbonTemplate.importApplied'))
    emit('saved', report)
    // 打开既有编辑弹窗：草稿仍可继续修改（D-04 / D-07）
    if (report) editingReportId.value = report.id
  } catch (error: unknown) {
    // 失败不关弹窗，用户可修正后重试
    const backendMsg =
      error && typeof error === 'object' && 'response' in error
        ? (error as { response?: { data?: { message?: string } } }).response?.data?.message
        : undefined
    ElMessage.error(backendMsg || t('carbonTemplate.importFailed'))
  } finally {
    importing.value = false
  }
}

const validateEmissionData = (_rule: unknown, value: string, callback: (error?: Error) => void) => {
  if (emissionMode.value === 'structured') {
    if (structuredRowCount.value === 0) {
      callback(new Error(t('structuredForm.needRow')))
      return
    }
    callback()
    return
  }
  if (!value) {
    callback(new Error(t('carbonUpload.enterEmissionData')))
    return
  }
  try {
    JSON.parse(value)
    callback()
  } catch {
    callback(new Error(t('structuredForm.jsonHint')))
  }
}

const reportTypeOptions = [
  { label: t('carbonUpload.reportTypeQuarterly'), value: 1 },
  { label: t('carbonUpload.reportTypeAnnual'), value: 2 },
]

/* ---------- 组件1：配额发放依据 ---------- */

/** 可选年度：当前年往前 5 年到往后 1 年（覆盖补报与预填） */
const periodYearOptions = computed(() => {
  const now = new Date().getFullYear()
  return Array.from({ length: 7 }, (_, i) => now - 5 + i)
})

/**
 * 机组类别。四类对应官方四种基准值：
 * 300MW 以上常规燃煤 / 及以下常规燃煤 / 非常规燃煤 / 燃气。
 * 本轮由企业自选（项目无装机容量字段，无法自动判定）。
 */
const unitTypeOptions = computed(() => [
  { label: t('carbonUpload.unitTypeI'), value: 'I' },
  { label: t('carbonUpload.unitTypeII'), value: 'II' },
  { label: t('carbonUpload.unitTypeIII'), value: 'III' },
  { label: t('carbonUpload.unitTypeIV'), value: 'IV' },
])

/**
 * 由年 + 季拼出展示用的 accountingPeriod。
 *
 * 后端唯一约束建在 (period_year, period_quarter) 上，不依赖这个字符串；
 * 这里只是保持既有字段的展示连续性（列表、详情、导出都在读它）。
 */
const syncAccountingPeriod = () => {
  const y = formModel.periodYear
  const q = formModel.periodQuarter
  if (!y) {
    formModel.accountingPeriod = ''
    return
  }
  formModel.accountingPeriod = q && q > 0 ? `${y}-Q${q}` : String(y)
}

const reportTypeLabel = (value: number | string | null | undefined) =>
  reportTypeOptions.find((option) => option.value === Number(value))?.label ?? String(value ?? '-')

/**
 * 配额盈余判定的标签语气。
 *
 * 盈余用 success、缺口用 danger、无法判定用 info——「判不出来」不该被渲染成
 * 红色警报，那会让企业以为出了事故，实际只是范围一排放缺失。
 */
const quotaTone = (judgement: string | null | undefined): 'success' | 'danger' | 'info' => {
  if (judgement === 'SURPLUS') return 'success'
  if (judgement === 'SHORTFALL') return 'danger'
  return 'info'
}

const formRules = {
  accountingPeriod: [{ required: true, message: t('carbonUpload.enterAccountingPeriod'), trigger: 'change' }],
  title: [{ required: true, message: t('carbonUpload.enterReportTitle'), trigger: 'blur' }],
  reportType: [{ required: true, message: t('carbonUpload.selectReportType'), trigger: 'change' }],
  emissionData: [{ validator: validateEmissionData, trigger: 'blur' }],
  // 组件1：配额发放依据。这三项不填，审核会失败（配额算不出来），
  // 所以在提交期就拦住，而不是等审核员点了「通过」才报错。
  // 注意：15-01 是纯搬迁，此处的 required 保持原样；解耦在 15-03 处理。
  outputQuantity: [{ required: true, message: t('carbonUpload.enterOutputQuantity'), trigger: 'blur' }],
  unitType: [{ required: true, message: t('carbonUpload.selectUnitType'), trigger: 'change' }],
}

/**
 * 打开弹窗时按宿主传入的 props 灌装表单。
 *
 * 等价于原宿主页的 `openAddDialog()` / `openEditDialog(row)` 两段状态赋值：
 * - 创建态：清空全部字段后，若有草稿 initial 再回填（草稿来自 localStorage）；
 * - 编辑态：回填 openEditDialog 当时回填的六个字段，并切到 JSON 模式
 *   （已存 JSON 不强行解析成结构化行，避免覆盖写把数据改形）。
 *
 * 编辑态**不重置** periodYear/periodQuarter/outputQuantity/unitType：
 * 原实现同样不回填这四项（响应 DTO 没有这些字段），此处保持等价。
 */
function hydrateFromProps() {
  editingReportId.value = props.mode === 'edit' ? props.reportId ?? null : null
  const init = props.initial

  if (editingReportId.value === null) {
    // 创建态：先做 openAddDialog 的全量清空
    formModel.accountingPeriod = ''
    formModel.title = ''
    formModel.reportType = 1
    formModel.calculationMethod = ''
    formModel.attachments = ''
    formModel.periodYear = null
    formModel.periodQuarter = null
    formModel.outputQuantity = null
    formModel.outputUnit = 'MWh'
    formModel.unitType = ''
    attachmentList.value = []
    emissionMode.value = 'structured'
    resetStructuredScopes()

    if (init) {
      // localStorage 草稿：只回填宿主页原本回填的三项 + 排放数据
      formModel.title = init.title || ''
      formModel.accountingPeriod = init.accountingPeriod || ''
      formModel.calculationMethod = init.calculationMethod || ''
      if (init.emissionData) {
        emissionMode.value = 'json'
        formModel.emissionData = init.emissionData
      }
    }
    return
  }

  // 编辑态：等价原 openEditDialog 的字段回填
  formModel.accountingPeriod = init?.accountingPeriod || ''
  formModel.title = init?.title || ''
  formModel.reportType = init?.reportType ?? 1
  formModel.calculationMethod = init?.calculationMethod || ''
  formModel.attachments = init?.attachments || ''
  attachmentList.value = []
  formModel.emissionData = init?.emissionData || ''
  emissionMode.value = 'json'
  resetStructuredScopes()
}

watch(
  () => props.visible,
  (visible) => {
    if (visible) hydrateFromProps()
  },
  { immediate: true },
)

/* ==================== 沿用上期稳定参数（REQ-P-04 / REQ-P-05） ==================== */

/** 五个煤种小节前缀，与后端 PriorPeriodParamsResponse.params 的键前缀逐字一致 */
const FUEL_SECTION_PREFIXES = ['rawCoal', 'cleanedCoal', 'otherWashedCoal', 'briquette', 'otherCoal'] as const
type FuelSectionPrefix = (typeof FUEL_SECTION_PREFIXES)[number]

/**
 * 每个煤种小节的化验单字段。**只有稳定参数**——没有消耗量（`Fc`）、
 * 没有净购入电量、没有发电量：后端返回体里根本没有这些键，
 * 这里也不给它们留位置，物理上不可能「忘改旧值就提交」（D-15-04）。
 */
type PriorFuelParams = { carbonPercent: number | null; ncvKjPerKg: number | null }

const emptyPriorFuels = (): Record<FuelSectionPrefix, PriorFuelParams> =>
  Object.fromEntries(FUEL_SECTION_PREFIXES.map((p) => [p, { carbonPercent: null, ncvKjPerKg: null }])) as
    Record<FuelSectionPrefix, PriorFuelParams>

/** 预填到各煤种小节的稳定参数（来自上期报告；未找到时全为 null，不做任何兜底） */
const priorFuels = reactive<Record<FuelSectionPrefix, PriorFuelParams>>(emptyPriorFuels())

/** 最近一次查询的原始返回体，供来源浮层如实渲染（前端不补写任何字段） */
const priorParams = ref<PriorPeriodParamsResponse | null>(null)
const priorLoading = ref(false)

/** 沿用区是否要显示（创建态 + 已选定核算年度才查询） */
const priorVisible = computed(() => props.mode === 'create' && !!formModel.periodYear)

/** 未找到时的说明文案；找到时为 null（由浮层承担来源说明） */
const priorNotFoundText = computed(() => {
  const res = priorParams.value
  if (!res || res.found) return null
  switch (res.reason) {
    case '无上期报告':
      return t('priorSource.notFoundNoReport')
    case '上期参数格式不可解析':
      return t('priorSource.notFoundUnparsable')
    case '上期报告被驳回，无可用参数':
      return t('priorSource.notFoundRejected')
    case '无可用上期参数':
    default:
      // 未知原因也按「无可用上期参数」呈现：宁可说「本期需重新录入」，
      // 也不能把后端新增的原因码直接甩给用户，或反过来静默当成功。
      return t('priorSource.notFoundNoParams')
  }
})

/** 期间的人读形式：2025-Q4 / 2025（年度） */
const formatPriorPeriod = (year?: number | null, quarter?: number | null): string => {
  if (year == null) return ''
  if (quarter == null || quarter <= 0) return `${year}${t('priorSource.periodSeparator')}${t('priorSource.annualLabel')}`
  return `${year}${t('priorSource.periodSeparator')}${t('priorSource.quarterSuffix')}${quarter}`
}

/** 来源浮层文本：五要素 + 反算括注，全部取自服务端字段 */
const priorTipText = computed(() => {
  const res = priorParams.value
  if (!res || !res.found) return ''
  const lines = [
    `${t('priorSource.tipReportNo')}：${res.priorReportNo ?? '-'}`,
    `${t('priorSource.tipPeriod')}：${formatPriorPeriod(res.periodYear, res.periodQuarter) || '-'}`,
    `${t('priorSource.tipStatus')}：${res.statusText ?? '-'}`,
    // 「提交人」而非「修改人」：实体无 updatedBy 列（D-15-06 登记偏差）
    `${t('priorSource.tipSubmitter')}：${res.submitterName || t('priorSource.submitterUnknown')}`,
    `${t('priorSource.tipUpdatedAt')}：${res.updatedAt ? formatDateTime(res.updatedAt) : '-'}`,
  ]
  if ((res.derivedKeys?.length ?? 0) > 0) {
    lines.push(t('priorSource.tipDerived'))
  }
  return lines.join('\n')
})

/** 「已跳过被驳回的 2025-Q4」；无跳过时为空 */
const skippedRejectedText = computed(() => {
  const periods = priorParams.value?.skippedRejectedPeriods ?? []
  if (periods.length === 0) return ''
  return t('priorSource.skippedRejected', { period: periods.join('、') })
})

/** 某个煤种小节是否真的被预填（至少一项有值） */
const isFuelPrefilled = (prefix: FuelSectionPrefix): boolean => {
  const fuel = priorFuels[prefix]
  return fuel.carbonPercent != null || fuel.ncvKjPerKg != null
}

/** 重置沿用状态：换周期 / 关弹窗后必须清空，避免上一周期的值粘在新周期上 */
const resetPriorState = () => {
  priorParams.value = null
  Object.assign(priorFuels, emptyPriorFuels())
}

/**
 * 按当前选定的核算周期拉取上一期稳定参数。
 *
 * <p>只传 year / quarter——企业身份由后端从登录凭据派生。前端没有、
 * 也不该有「传企业 ID」的通道（T-15-01 / T-15-02）。</p>
 *
 * <p>失败时静默（沿用是增益功能，不该把「查不到上期」变成阻断）：不报错、
 * 不弹消息，只把状态留在「未找到」，用户按正常流程录入即可。</p>
 */
const fetchPriorParams = async () => {
  const year = formModel.periodYear
  if (props.mode !== 'create' || !year) {
    resetPriorState()
    return
  }
  priorLoading.value = true
  try {
    const res = await getPriorPeriodParams({
      year,
      // 0 是「年度报告」选项，后端把它归一为「不限定季度」；这里照传，语义由后端统一
      quarter: formModel.periodQuarter,
    })
    priorParams.value = res
    if (!res?.found || !res.params) {
      Object.assign(priorFuels, emptyPriorFuels())
      return
    }
    const next = emptyPriorFuels()
    for (const prefix of FUEL_SECTION_PREFIXES) {
      const percent = res.params[`${prefix}CarbonPercent`]
      const ncv = res.params[`${prefix}NcvKjPerKg`]
      next[prefix] = {
        carbonPercent: typeof percent === 'number' ? percent : null,
        ncvKjPerKg: typeof ncv === 'number' ? ncv : null,
      }
    }
    Object.assign(priorFuels, next)
  } catch {
    // 逆向兜底：查不到就当「没有上期」，绝不塞演示值
    resetPriorState()
  } finally {
    priorLoading.value = false
  }
}

/**
 * 周期变化（年或季）或弹窗重开时重新查询。
 *
 * 只在创建态查询：编辑态的上期参数没有意义（用户在改已存的报告），
 * 而且会覆盖正在修改的化验单值。
 */
watch(
  () => [props.visible, props.mode, formModel.periodYear, formModel.periodQuarter] as const,
  ([visible]) => {
    if (!visible) {
      resetPriorState()
      return
    }
    void fetchPriorParams()
  },
)

/**
 * 打开上期报告详情。
 *
 * **必须**用 `window.open` 新标签页打开：当前表单里有未保存的输入，
 * `router.push` 会卸载这个组件、把用户填了一半的内容丢掉。
 */
const viewPriorReport = () => {
  const id = priorParams.value?.priorReportId
  if (!id) return
  window.open(`/enterprise/carbon/reports/${id}`, '_blank', 'noopener,noreferrer')
}

const onSubmitForm = async () => {
  if (submitting.value) return
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return
  submitting.value = true
  try {
    const payload = {
      accountingPeriod: formModel.accountingPeriod.trim(),
      title: formModel.title.trim(),
      reportType: formModel.reportType,
      emissionData: formModel.emissionData,
      calculationMethod: formModel.calculationMethod || undefined,
      attachments: formModel.attachments || undefined,
      // 组件1：配额发放依据。核算周期拆结构化字段（唯一约束建在它们上面），
      // 发电量与机组类型决定配额量。
      periodYear: formModel.periodYear ?? undefined,
      periodQuarter:
        formModel.periodQuarter && formModel.periodQuarter > 0 ? formModel.periodQuarter : undefined,
      outputQuantity: formModel.outputQuantity ?? undefined,
      outputUnit: formModel.outputUnit,
      unitType: formModel.unitType || undefined,
    }
    let saved: CarbonReportResponse
    if (editingReportId.value !== null) {
      // D13：修改模式——走 PUT，后端会重算四列并在提交时重新签名
      saved = await updateReport(editingReportId.value, payload)
      ElMessage.success(t('carbonUpload.reviseSuccess'))
    } else {
      saved = await createReport(payload)
      ElMessage.success(`${t('carbonUpload.createSuccess')} ${t('nextSteps.afterCreateReport')}`)
    }
    dialogVisible.value = false
    emit('saved', saved)
  } catch (error: unknown) {
    // D13：修改失败的原因往往很具体（如「需重新数字签名」「状态不允许修改」），
    // 不能统一显示成「创建失败」——用户会不知道该去做什么。
    const backendMsg =
      error && typeof error === 'object' && 'response' in error
        ? (error as { response?: { data?: { message?: string } } }).response?.data?.message
        : undefined
    ElMessage.error(
      backendMsg ||
        (editingReportId.value !== null
          ? t('carbonUpload.reviseFailed')
          : t('carbonUpload.createFailed')),
    )
  } finally {
    submitting.value = false
  }
}

defineExpose({
  onSubmitForm,
  onConfirmImport,
  onImportFile,
  onDownloadTemplate,
  onAttachmentUpload,
  errorText,
  formModel,
  // 沿用上期：测试与后续分层 UI 需要读这些状态（断言组件状态而非数 DOM）
  priorFuels,
  priorParams,
  priorNotFoundText,
  skippedRejectedText,
  priorTipText,
  fetchPriorParams,
  viewPriorReport,
})
</script>

<template>
  <!-- 弹窗宽度 760px 逐字保留：既有 e2e 与视觉基线的锚点 -->
  <el-dialog
    v-model="dialogVisible"
    :title="editingReportId !== null ? t('carbonUpload.dialogEdit') : t('carbonUpload.dialogCreate')"
    width="760px"
    destroy-on-close
  >
    <el-form ref="formRef" :model="formModel" :rules="formRules" label-width="120px" scroll-to-error>
      <el-form-item :label="t('carbonUpload.labelAccountingPeriod')" prop="accountingPeriod">
        <div class="period-row">
          <el-select v-model="formModel.periodYear" :placeholder="t('carbonUpload.placeholderYear')" style="width:120px" data-testid="create-period-year" @change="syncAccountingPeriod">
            <el-option v-for="y in periodYearOptions" :key="y" :label="String(y)" :value="y" />
          </el-select>
          <el-select v-model="formModel.periodQuarter" :placeholder="t('carbonUpload.placeholderQuarter')" style="width:140px" data-testid="create-period-quarter" @change="syncAccountingPeriod">
            <el-option :label="t('carbonUpload.quarterAnnual')" :value="0" />
            <el-option v-for="q in [1, 2, 3, 4]" :key="q" :label="`Q${q}`" :value="q" />
          </el-select>
          <span class="period-preview">{{ formModel.accountingPeriod || t('carbonUpload.periodNotSelected') }}</span>
        </div>
      </el-form-item>

      <!-- 沿用上期：只预填稳定参数（化验单口径），消耗量/电量/发电量一律留空（D-15-04） -->
      <el-form-item v-if="priorVisible" :label="t('priorSource.sectionTitle')">
        <div class="prior-section" data-testid="prior-source-section">
          <p class="prior-hint">{{ t('priorSource.sectionHint') }}</p>

          <!-- 未找到：给出原因，不预填任何值，也不弹窗打断 -->
          <el-alert
            v-if="priorNotFoundText"
            data-testid="prior-not-found"
            type="info"
            :closable="false"
            show-icon
            :title="priorNotFoundText"
          />
          <!-- 有被驳回的期次被跳过：让「跳过」本身可见，而不是无声发生 -->
          <p v-if="skippedRejectedText" class="prior-skipped" data-testid="prior-skipped-rejected">
            {{ skippedRejectedText }}
          </p>

          <div v-if="priorParams?.found" class="prior-fuels">
            <div
              v-for="prefix in FUEL_SECTION_PREFIXES"
              :key="prefix"
              class="prior-fuel"
              :data-testid="`prior-fuel-${prefix}`"
            >
              <template v-if="isFuelPrefilled(prefix)">
                <span class="prior-fuel__name">{{ t(`priorSource.fuel${prefix.charAt(0).toUpperCase()}${prefix.slice(1)}`) }}</span>
                <span class="prior-fuel__pair">
                  {{ t('priorSource.labelCarbonPercent') }}:
                  <strong>{{ priorFuels[prefix].carbonPercent ?? '-' }}</strong>
                  <TermTip :text="priorTipText" />
                </span>
                <span class="prior-fuel__pair">
                  {{ t('priorSource.labelNcv') }}:
                  <strong>{{ priorFuels[prefix].ncvKjPerKg ?? '-' }}</strong>
                  <TermTip :text="priorTipText" />
                </span>
              </template>
            </div>
            <el-button link type="primary" data-testid="prior-view-report" @click="viewPriorReport">
              {{ t('priorSource.viewPriorReport') }}
            </el-button>
          </div>
        </div>
      </el-form-item>

      <el-form-item :label="t('carbonUpload.labelOutputQuantity')" prop="outputQuantity">
        <el-input-number v-model="formModel.outputQuantity" :min="0.0001" :precision="4" :step="100" style="width:220px" data-testid="create-output-quantity" />
        <span class="field-hint">{{ t('carbonUpload.outputQuantityHint') }}</span>
      </el-form-item>
      <el-form-item :label="t('carbonUpload.labelUnitType')" prop="unitType">
        <el-select v-model="formModel.unitType" :placeholder="t('carbonUpload.placeholderUnitType')" style="width:280px" data-testid="create-unit-type">
          <el-option v-for="u in unitTypeOptions" :key="u.value" :label="u.label" :value="u.value" />
        </el-select>
      </el-form-item>
      <el-form-item :label="t('carbonUpload.labelReportTitle')" prop="title">
        <el-input v-model="formModel.title" :placeholder="t('carbonUpload.enterReportTitle')" :maxlength="200" show-word-limit data-testid="create-title" />
      </el-form-item>
      <el-form-item :label="t('carbonUpload.labelReportType')" prop="reportType">
        <el-select v-model="formModel.reportType" style="width:100%">
          <el-option v-for="item in reportTypeOptions" :key="item.value" :label="item.label" :value="item.value" />
        </el-select>
      </el-form-item>
      <el-form-item :label="t('carbonUpload.labelEmissionData')" prop="emissionData">
        <div class="emission-editor">
          <!-- D-08：两个模板入口在既有编辑器旁并存，不替换任何既有录入方式 -->
          <div class="template-toolbar">
            <el-dropdown trigger="click" @command="onDownloadTemplate">
              <el-button size="small" data-testid="template-export">
                {{ t('carbonTemplate.btnExport') }}
              </el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="POWGEN_25">{{ t('carbonTemplate.exportPowgen') }}</el-dropdown-item>
                  <el-dropdown-item command="POWERGRID_9">{{ t('carbonTemplate.exportPowergrid') }}</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
            <el-upload
              :auto-upload="false"
              :show-file-list="false"
              accept=".xlsx"
              :disabled="importing"
              :on-change="(file: { raw: File }) => onImportFile(file.raw)"
            >
              <el-button size="small" :loading="importing" data-testid="template-import">
                {{ t('carbonTemplate.btnImport') }}
              </el-button>
            </el-upload>
          </div>
          <el-radio-group v-model="emissionMode" size="small" class="emission-mode">
            <el-radio-button value="structured">{{ t('structuredForm.modeStructured') }}</el-radio-button>
            <el-radio-button value="json">{{ t('structuredForm.modeJson') }}</el-radio-button>
          </el-radio-group>

          <div v-if="emissionMode === 'structured'" class="scope-list" data-testid="structured-emission">
            <p class="structured-intro">{{ t('carbonUpload.placeholderEmissionData') }}</p>
            <div v-for="scope in scopeMeta" :key="scope.key" class="scope-block">
              <div class="scope-head">
                <span class="scope-title">
                  {{ scope.title }}<TermTip :term="scope.tip" />
                </span>
                <span class="scope-subtotal">
                  {{ t('structuredForm.subtotal') }}: {{ formatEmissionNumber(scopeSubtotal(structuredScopes[scope.key])) }} tCO2e
                </span>
              </div>

              <div v-for="(row, index) in structuredScopes[scope.key]" :key="index" class="scope-row">
                <el-select
                  v-if="presetSources[scope.key]?.length"
                  placeholder="常见预设"
                  style="width: 140px;"
                  @change="(val: string) => onSelectPreset(scope.key, index, val)"
                >
                  <el-option
                    v-for="item in presetSources[scope.key]"
                    :key="item.name"
                    :label="item.name"
                    :value="item.name"
                  >
                    <span>{{ item.name }}</span>
                    <small style="color: var(--color-text-muted); margin-left: 8px;">({{ item.factor }} {{ item.unit }})</small>
                  </el-option>
                </el-select>
                <el-input
                  v-model="row.name"
                  class="row-name"
                  :placeholder="t('structuredForm.namePlaceholder')"
                  :aria-label="t('structuredForm.colName')"
                />
                <el-input-number
                  v-model="row.activity"
                  class="row-num"
                  :min="0"
                  :controls="false"
                  :aria-label="t('structuredForm.colActivity')"
                  :placeholder="t('structuredForm.colActivity')"
                />
                <span class="row-times">×</span>
                <el-input-number
                  v-model="row.factor"
                  class="row-num"
                  :min="0"
                  :step="0.01"
                  :controls="false"
                  :aria-label="t('structuredForm.colFactor')"
                  :placeholder="t('structuredForm.colFactor')"
                />
                <el-button link type="danger" class="row-remove" @click="removeRow(scope.key, index)">
                  {{ t('structuredForm.removeRow') }}
                </el-button>
              </div>
              <p v-if="structuredScopes[scope.key].length === 0" class="scope-empty">
                {{ t('structuredForm.emptyScope') }}
              </p>
              <el-button link type="primary" class="add-row" @click="addRow(scope.key)">
                ＋ {{ t('structuredForm.addRow') }}
              </el-button>
            </div>

            <div class="scope-total">
              <span>{{ t('structuredForm.totalLabel') }}</span>
              <strong data-testid="structured-total">{{ formatEmissionNumber(grandTotal) }}</strong>
              <span>tCO2e</span>
            </div>

            <!-- D0：总量构成清单——用户填完就能逐项核对总量怎么加出来的 -->
            <EmissionComposition :data="formModel.emissionData" :authoritative-total="grandTotal" />
          </div>

          <template v-else>
            <el-input
              v-model="formModel.emissionData"
              type="textarea"
              :rows="6"
              :placeholder="t('carbonUpload.placeholderEmissionData')"
              data-testid="create-emission"
            />
            <p class="json-hint">{{ t('structuredForm.jsonHint') }}</p>
          </template>
        </div>
      </el-form-item>
      <el-form-item :label="t('carbonUpload.labelMethod')">
        <el-input v-model="formModel.calculationMethod" type="textarea" :rows="2" :placeholder="t('carbonUpload.placeholderMethod')" data-testid="create-method" />
      </el-form-item>
      <el-form-item :label="t('carbonUpload.labelAttachments')">
        <div class="attachment-field" data-testid="create-attachments">
          <el-upload
            :auto-upload="false"
            :show-file-list="false"
            :on-change="(file: { raw: File }) => onAttachmentUpload({ file: file.raw })"
            :disabled="attachmentUploading"
          >
            <el-button :loading="attachmentUploading" :icon="Paperclip">
              {{ t('carbonUpload.uploadAttachment') }}
            </el-button>
          </el-upload>
          <span class="attachment-hint">{{ t('carbonUpload.attachmentHint') }}</span>
          <div v-if="attachmentList.length > 0" class="attachment-list">
            <div
              v-for="(item, index) in attachmentList"
              :key="item.url"
              style="margin-bottom: 6px;"
            >
              <el-tag
                closable
                type="info"
                @close="removeAttachment(index)"
              >
                {{ item.name }} ({{ formatAttachmentSize(item.size) }})
              </el-tag>
              <div v-if="item.hash" style="font-size: 11px; color: var(--color-text-muted); margin-top: 2px; display: inline-flex; align-items: center; gap: 4px;">
                <el-icon :size="12"><Lock /></el-icon>
                <span>SHA-256 存证指纹: <code>{{ item.hash.slice(0, 16) }}...{{ item.hash.slice(-8) }}</code></span>
              </div>
            </div>
          </div>
        </div>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="dialogVisible = false" :disabled="submitting">{{ t('common.cancel') }}</el-button>
      <el-button type="primary" :loading="submitting" @click="onSubmitForm">
        {{ editingReportId !== null ? t('carbonUpload.dialogSaveEdit') : t('common.create') }}
      </el-button>
    </template>
  </el-dialog>

  <!-- 导入预览弹窗：valid=true 展示「算出的排放量」，valid=false 只展示错误清单（D-04 / D-05） -->
  <el-dialog
    v-model="importDialogVisible"
    :title="importPreview?.valid ? t('carbonTemplate.previewTitle') : t('carbonTemplate.previewInvalidTitle')"
    width="900px"
    destroy-on-close
    data-testid="import-preview-dialog"
  >
    <template v-if="importPreview">
      <!-- 解析成功：小计 + 逐行明细 + 净电量为负提示 -->
      <template v-if="importPreview.valid">
        <div class="import-summary">
          <span>{{ t('carbonTemplate.importTitle') }}: <strong>{{ templateTypeLabel(importPreview.templateType) }}</strong></span>
          <span>{{ t('carbonTemplate.previewRows') }}: <strong>{{ importPreview.rowCount }}</strong></span>
          <span>
            {{ t('carbonTemplate.previewTotal') }}:
            <strong>{{ formatNumber(importPreview.totalEmission, '-', 4) }} tCO2e</strong>
          </span>
        </div>
        <el-alert
          v-if="importPreview.netElectricityNegative"
          data-testid="import-net-negative"
          type="warning"
          :closable="false"
          show-icon
          :title="t('carbonTemplate.previewNetNegative')"
        />
        <EmissionDataPanel :data="importPreview.emissionData" />
      </template>

      <!-- 解析失败：错误能定位到单元格；50 条上限与真实总数都要说清楚 -->
      <template v-else>
        <el-alert
          v-if="importPreview.truncated"
          data-testid="import-errors-truncated"
          type="error"
          :closable="false"
          show-icon
          :title="t('carbonTemplate.errorsTruncated', { shown: importPreview.errors.length, total: importPreview.totalErrors })"
        />
        <el-table :data="importPreview.errors" border size="small">
          <el-table-column prop="row" :label="t('carbonTemplate.colRow')" width="70" />
          <el-table-column prop="column" :label="t('carbonTemplate.colColumn')" min-width="130" />
          <el-table-column prop="cell" :label="t('carbonTemplate.colCell')" width="90">
            <template #default="{ row }">
              <span class="import-cell-address">{{ row.cell }}</span>
            </template>
          </el-table-column>
          <el-table-column :label="t('carbonTemplate.colReason')" min-width="180">
            <template #default="{ row }">{{ errorText(row.errorCode) }}</template>
          </el-table-column>
          <el-table-column prop="expected" :label="t('carbonTemplate.colExpected')" min-width="140" />
        </el-table>
      </template>
    </template>
    <template #footer>
      <el-button @click="importDialogVisible = false" :disabled="importing">{{ t('common.cancel') }}</el-button>
      <el-button
        type="primary"
        data-testid="import-confirm"
        :loading="importing"
        :disabled="!importPreview?.valid"
        @click="onConfirmImport"
      >{{ t('carbonTemplate.btnConfirmImport') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
/* ---------- 排放数据结构化编辑器 ---------- */
.emission-editor {
  width: 100%;
}

.template-toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
}

.import-summary {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  margin-bottom: 12px;
  color: var(--color-text-muted);
}

.import-summary strong {
  color: var(--color-text);
}

/* 单元格地址用等宽字体：C4 / AA12 这类坐标在比例字体下容易读错 */
.import-cell-address {
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
}

.emission-mode {
  margin-bottom: 10px;
}

.structured-intro {
  margin: 0 0 10px;
  color: var(--color-text-muted);
  font-size: var(--text-sm);
  line-height: 1.6;
}

.scope-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.scope-block {
  padding: 10px 12px;
  border: 1px solid var(--color-border);
  border-radius: 10px;
  background: var(--color-surface-elevated);
}

.scope-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  margin-bottom: 8px;
}

.scope-title {
  font-weight: 600;
  color: var(--color-text);
  font-size: var(--text-base);
}

.scope-subtotal {
  color: var(--color-text-muted);
  font-size: var(--text-sm);
}

/* 排放行：用 flex 而非固定列数的 grid——"常见预设"下拉是可选渲染的，
   写死 5 条轨道时第 6 个子元素会掉到第二行，把删除按钮挤到错误位置 */
.scope-row {
  display: flex;
  flex-wrap: nowrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.scope-row .el-select {
  flex: 0 0 140px;
  width: 140px;
}

.scope-row .row-name {
  flex: 1 1 120px;
  min-width: 0;
}

/* Element Plus 给 el-input-number 写死了 width:150px，会撑破轨道并压住 × */
.scope-row .row-num {
  flex: 1 1 110px;
  width: auto;
  min-width: 0;
}

.row-times {
  flex: 0 0 auto;
  text-align: center;
  color: var(--color-text-muted);
}

.row-remove {
  flex: 0 0 auto;
  margin-left: auto;
  white-space: nowrap;
}

.scope-empty {
  margin: 4px 0 8px;
  color: var(--color-text-muted);
  font-size: var(--text-sm);
}

.add-row {
  padding-left: 0;
}

.scope-total {
  display: flex;
  align-items: baseline;
  justify-content: flex-end;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 10px;
  background: rgba(20, 167, 154, 0.08);
  color: var(--color-text);
  font-size: var(--text-base);
}

.scope-total strong {
  font-size: 18px;
  color: var(--el-color-primary);
}

.json-hint {
  margin: 8px 0 0;
  color: var(--color-text-muted);
  font-size: var(--text-sm);
  line-height: 1.6;
}

@media (max-width: 768px) {
  .scope-row {
    flex-wrap: wrap;
  }

  .scope-row .el-select,
  .scope-row .row-name,
  .scope-row .row-num {
    flex: 1 1 100%;
    width: 100%;
  }

  .row-times {
    display: none;
  }
}

.attachment-field {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
}

.attachment-hint {
  color: var(--el-text-color-secondary);
  font-size: var(--text-xs);
}

.attachment-list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

/* ---------- 沿用上期：稳定参数与可核验来源 ---------- */
.prior-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
}

.prior-hint {
  margin: 0;
  color: var(--color-text-muted);
  font-size: var(--text-sm);
  line-height: 1.6;
}

.prior-skipped {
  margin: 0;
  color: var(--color-status-warning);
  font-size: var(--text-sm);
}

.prior-fuels {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

/* 每个煤种一行：名称 + 两个化验单值，值旁各挂一个 ⓘ 来源浮层 */
.prior-fuel {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 8px 16px;
  padding: 6px 10px;
  border: 1px solid var(--color-border);
  border-radius: 8px;
  background: var(--color-surface-elevated);
  font-size: var(--text-sm);
  color: var(--color-text);
}

/* 未被预填的煤种不占视觉空间，但仍保留节点让后续分层 UI 可复用 */
.prior-fuel:empty {
  display: none;
}

.prior-fuel__name {
  font-weight: 600;
  min-width: 96px;
}

.prior-fuel__pair {
  color: var(--color-text-muted);
  white-space: nowrap;
}

.prior-fuel__pair strong {
  color: var(--color-text);
  font-variant-numeric: tabular-nums;
}
</style>