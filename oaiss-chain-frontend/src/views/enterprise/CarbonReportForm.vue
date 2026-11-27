<script setup lang="ts">
/**
 * ==============================================================================
 * 【组件模块】：企业端 - 碳核算报告填报表单 (Carbon Report Form)
 * 【宿主页面】：views/enterprise/CarbonUpload.vue（/enterprise/carbon/upload）
 * 【拆分依据】：D-15-13 第一步「先拆、再并」——列表与送审编排留在宿主页，
 *              弹窗内的一切表单逻辑收拢到这里，后续分层 UI 才有唯一落点。
 * 【访问权限】：ROLE_ENTERPRISE（由宿主页面与后端 @PreAuthorize 双重把关）
 * 【职责边界】：
 *   1. 填报表单（报告标题、报告类型、核算周期、本期两数）
 *   2. 三个折叠项（Phase 20 / D-20-05：本期两数 / 企业档案 / 配额参数）
 *   3. 本期两数 → emissionData 的唯一接线点（`config/reportPayload.ts`）
 *   4. 类别缺失横幅与核算口径只读行（D-20-00 / D-20-01）
 *   5. 附件上传与 SHA-256 存证指纹
 *   6. 创建 / 更新两条提交分支
 * 【不负责】：列表、筛选、分页、统计、批量送审、删除、详情跳转、AI 分析
 * 【对外契约】：props = visible / mode / reportId / initial；events = update:visible / saved
 * ==============================================================================
 *
 * ## 三个折叠项（Phase 20 / D-20-05：25 参入口整层不渲染，不是折叠）
 *
 *   measured（本期两数，默认展开）→ enterpriseProfile（企业档案，只读）
 *   → quotaOptional（配额参数，可选）
 *
 * `carriedOver` / `systemPreset` / `derived` / `exact` / `json` 五层**整层不再渲染**：
 * 「折叠收起」在视觉上仍是「存在但被藏起来」，用户展开就能看到 25 参，
 * 没达到「两数表单」的目的。`CarbonExactCalc.vue` / `DerivationChain.vue` /
 * `carbonFormula.ts` 保留不删：门禁统计组件数与端点引用，删除会让计数变红；
 * Phase 21 的导出/下游可能复用其国标公式实现。挂载点已于 Phase 20 移除。
 */
import { reactive, ref, computed, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Lock, Paperclip } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import { createReport, updateReport, getIndustryBenchmarks } from '../../api/carbon'
import { getEnterpriseInfo } from '../../api/enterprise'
import { uploadFile } from '../../api/file'
import type { CarbonReportResponse, IndustryBenchmarkResponse } from '../../types'
import { formatAttachmentSize, formatNumber } from '../../utils/format'
import EmissionComposition from '../../components/EmissionComposition.vue'
import TermTip from '../../components/TermTip.vue'
import ParameterSourceTag from '../../components/ParameterSourceTag.vue'
import { PARAM_LAYER, systemPresetValue, type ParamLayer } from '../../config/systemPresets'
import {
  DATA_SOURCE_TYPE,
  buildTwoNumberEmissionData,
  parseTwoNumberEmissionData,
  type DataSourceDeclaration,
  type DataSourceType,
} from '../../config/reportPayload'
import { METHOD_CODE, isUnlabeledMethod, methodLabel } from '../../config/reportMethod'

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
    /** 是否启用配额分配校验（年度/季度报告时要求正数发电量与机组类型） */
    quotaAllocationEnabled?: boolean
  }>(),
  { mode: 'create', reportId: null, initial: null, quotaAllocationEnabled: undefined },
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

/* ==================== 三个折叠项（D-20-05） ==================== */

/**
 * 本表单只剩 3 个折叠项，全部是 `PARAM_LAYER` 成员。
 *
 * 数量本身就是「减法生效」的可执行证据：8 → 3，且每一层都对应一个真实的
 * 信息责任（本期两数 / 我是谁 / 配额依据），没有第四个位置留给 25 参工具。
 */
const COLLAPSE_GROUPS: ParamLayer[] = [
  PARAM_LAYER.measured,
  PARAM_LAYER.enterpriseProfile,
  PARAM_LAYER.quotaOptional,
]

/** 当前展开的组。默认只展开「本期两数」（D-15-02 的默认展开态刻意保持不变） */
const activeGroups = ref<ParamLayer[]>([PARAM_LAYER.measured])

/** 有层徽标的组：三个折叠项都是参数层，故与 COLLAPSE_GROUPS 等长 */
const badgedGroups = computed<ParamLayer[]>(() => [...COLLAPSE_GROUPS])

/** 组标题文案：全部走 `paramLayer.*`（exact / json 两个非参数层已不存在） */
const groupTitle = (group: ParamLayer): string => t(`paramLayer.${group}`)

/* ==================== 企业档案（只读层，REQ-P-01 / REQ-P-02） ==================== */

const enterpriseProfile = ref<{
  enterpriseName: string
  industry: string
  enterpriseCategory: string | null
} | null>(null)
const enterpriseProfileLoading = ref(false)
const enterpriseProfileUnavailable = ref(false)

/**
 * 企业类别（D-20-00 / D-20-01）。
 *
 * 唯一来源是企业档案响应里的 `enterpriseCategory`（管理员签发准入证书时写入）。
 * `null` 分两种语义——制造业「不适用」与未分类「待补全」——但两者走
 * **同一条**降级路径（不阻断 + 顶部横幅），只有文案不同。
 */
const enterpriseCategory = computed<string | null>(
  () => enterpriseProfile.value?.enterpriseCategory ?? null,
)

/**
 * 类别缺失 = 档案可用但类别未标注。
 *
 * 档案接口失败时不渲染横幅：档案层自己的 alert 已经说了「档案暂不可用」，
 * 再叠一条「未标注类别」就是两条互相矛盾的提示（一条说不知道你是谁，
 * 另一条却断言你没标类别）。
 */
const enterpriseCategoryMissing = computed(
  () => !enterpriseProfileUnavailable.value && !enterpriseCategory.value,
)

/**
 * 横幅文案按 `industry` 是否含「制造」分叉（D-20-00）。
 *
 * 判据只用一个子串，**不引入行业白名单或枚举**：`industry` 是自由文本
 * （实测值「新能源 / 制造业 / 清洁能源」），白名单会在任何一条新数据上误判。
 * `includes` 对空串安全返回 false，自然落到「未分类」分支。
 */
const categoryMissingText = computed(() => {
  const industry = enterpriseProfile.value?.industry ?? ''
  return industry.includes('制造')
    ? t('twoNumber.categoryMissingManufacturing')
    : t('twoNumber.categoryMissingUnclassified')
})

/** 核算口径的只读文案（POWER_GEN / POWER_GRID / 未标注为空串，由 v-if 控制渲染） */
const enterpriseCategoryLabel = computed(() => {
  if (enterpriseCategory.value === 'POWER_GRID') return t('twoNumber.categoryPowerGrid')
  if (enterpriseCategory.value === 'POWER_GEN') return t('twoNumber.categoryPowerGen')
  return ''
})

/** 基准值三年 × 四类机组（REQ-P-02）；接口失败时只影响本组，不阻塞表单 */
const benchmarks = ref<IndustryBenchmarkResponse[]>([])
const benchmarksUnavailable = ref(false)
const BENCHMARK_YEARS = [2024, 2025, 2026] as const
const BENCHMARK_UNIT_TYPES = ['I', 'II', 'III', 'IV'] as const

/**
 * 基准值行，按当前机组类型过滤。
 *
 * 已选机组类型时只给该机型一行——其余三个机型的数值与该企业无关，铺满四行
 * 只会把用户真正要看的那一行埋在噪音里。未选时返回空数组，由界面提示
 * 「先选机组类型」，而不是默认铺四行。
 *
 * 缺失格为 null，由界面渲染「该年度强度值未录入」——这是数据缺失，
 * 与「机型未选」是两回事，不合并。
 */
const benchmarkRows = computed(() => {
  const selected = (formModel.unitType || '').trim()
  if (!selected) return []
  const visible = BENCHMARK_UNIT_TYPES.filter((unitType) => unitType === selected)
  return visible.map((unitType) => ({
    unitType,
    cells: BENCHMARK_YEARS.map((year) => {
      const hit = benchmarks.value.find(
        (b) => b.unitType === unitType && b.benchmarkYear === year,
      )
      return {
        year,
        value: typeof hit?.benchmarkValue === 'number' ? hit.benchmarkValue : null,
        unit: hit?.benchmarkUnit ?? '',
      }
    }),
  }))
})

/** 机组类型未选时，基准值区显示引导语而不是空表 */
const benchmarkNeedsUnitType = computed(
  () => !(formModel.unitType || '').trim() && !benchmarksUnavailable.value,
)

/** 机组类型标签（复用 `unitTypeOptions`，只读展示 `CarbonReport.unitType`） */
const unitTypeLabel = computed(
  () => unitTypeOptions.value.find((u) => u.value === formModel.unitType)?.label ?? '',
)

/**
 * 「同类机组平均排放强度」一行（UI-SPEC §7：强度参考前移到配额参数层）。
 *
 * 这一行是本阶段唯一回答「我排得算不算多」的地方——它必须与机组类型下拉
 * 同屏，而不是埋在一个默认收起的只读层里。
 *
 * 四态（顺序即判定优先级）：
 *   1. 基准值接口失败 → 「强度参考暂不可用」（不阻塞填报）；
 *   2. 未选机组类型 → 引导语（绝不渲染空表/空串）；
 *   3. 命中该机型 × 该年度 → 完整一行（含 I/II/III/IV 原文、年度、数值）；
 *   4. 该年度无值 / 年度未选 → `null`，整行不渲染（避免「未录入」噪声）。
 *
 * 数据源沿用既有 `benchmarks` ref（不新增接口）；完整的 4×3 表仍留在企业档案层。
 */
const intensityLine = computed<string | null>(() => {
  if (benchmarksUnavailable.value) return t('twoNumber.intensityUnavailable')

  const unitType = (formModel.unitType || '').trim()
  if (!unitType) return t('twoNumber.intensityPending')

  const year = formModel.periodYear
  if (!year) return null

  const hit = benchmarks.value.find(
    (b) => b.unitType === unitType && b.benchmarkYear === year,
  )
  if (!hit || typeof hit.benchmarkValue !== 'number') return null

  return t('twoNumber.intensityLine', {
    unitType,
    year: hit.benchmarkYear,
    value: formatNumber(hit.benchmarkValue, '-', 4),
  })
})

/**
 * 加载企业档案。
 *
 * 只取 `enterpriseName` / `industry`——机组类型**必须**来自
 * `formModel.unitType`（`CarbonReport.unitType`），不新增 Enterprise 字段（D-15-10）。
 * 失败不打断表单：企业档案是参考信息，缺了不影响填报。
 */
async function fetchEnterpriseProfile() {
  enterpriseProfileLoading.value = true
  try {
    const info = await getEnterpriseInfo()
    enterpriseProfile.value = {
      enterpriseName: info?.enterpriseName ?? '',
      industry: info?.industry ?? '',
      // 未标注为 null（不是空串）：横幅判断与口径行都用真值判定，
      // 空串会让「已标注但值为空」与「未标注」看起来一样。
      enterpriseCategory: info?.enterpriseCategory ?? null,
    }
    enterpriseProfileUnavailable.value = false
  } catch {
    enterpriseProfile.value = null
    enterpriseProfileUnavailable.value = true
  } finally {
    enterpriseProfileLoading.value = false
  }
}

/** 加载行业基准值（一次拿全部年度；不传 year 让后端返回全部） */
async function fetchBenchmarks() {
  try {
    const list = await getIndustryBenchmarks()
    benchmarks.value = Array.isArray(list) ? list : []
    benchmarksUnavailable.value = false
  } catch {
    // 基准值只是参考，接口失败不能让整张表单一并失效
    benchmarks.value = []
    benchmarksUnavailable.value = true
  }
}

/* ==================== 本期两数（measured 层，判据 1 / 判据 2） ==================== */

/**
 * 范围一：化石燃料燃烧排放量 (tCO₂e)。
 *
 * 企业从《核查报告》抄一个数，不再逐煤种录消耗量/碳含量/发热量——
 * 那些是核查机构的取证工作，不是企业填报的输入（D-20-04）。
 */
const fossilEmission = ref<number | null>(null)

/** 净购入电量 (MWh)——来自电费结算单，与核查报告不是同一张凭证 */
const scope2Emission = ref<number | null>(null)

/**
 * 编辑态守卫：用户动过任一数字后才允许覆盖存量载荷。
 *
 * ROADMAP 明令「本阶段不得引入改一次即清空」——打开编辑弹窗时若两数为空，
 * 存量 `emissionData`（可能是 25 参形状的历史报告）必须原样保留到用户真的改数为止。
 */
const twoNumberTouched = ref(false)

/** 电网因子唯一数字源（D-19-04）：经 systemPresetValue 取，不在标记里写字面量 */
const gridFactor = computed(() => systemPresetValue('gridEmissionFactor'))

/** 净购入电力的估算排放量：电量 × 因子，4 位小数；任一无效即为 null（不编造 0） */
const scope2Computed = computed<number | null>(() => {
  const quantity = scope2Emission.value
  const factor = gridFactor.value
  if (typeof quantity !== 'number' || !Number.isFinite(quantity) || quantity <= 0) return null
  if (typeof factor !== 'number' || !Number.isFinite(factor)) return null
  return Number((quantity * factor).toFixed(4))
})

/**
 * 同屏算式（判据 2 的硬要求）。
 *
 * 电量为空时显示「待填写」而不是 `= 0`：0 会被读成「本期无间接排放」，
 * 那是替企业申报。因子取不到时同样不编造数字。
 */
const scope2Formula = computed<string>(() => {
  const factor = gridFactor.value
  if (typeof factor !== 'number' || !Number.isFinite(factor)) {
    return t('twoNumber.factorUnavailable')
  }
  if (scope2Computed.value === null) {
    return t('twoNumber.formulaPending', { factor })
  }
  return t('twoNumber.formula', {
    factor,
    scope2: formatNumber(scope2Computed.value, '-', 2),
  })
})

/* ---------- 数据来源声明（D-19-01 / REQ-S2-02） ---------- */

/**
 * 来源类型。空串 = 未声明（`el-select` clearable 的清空态）。
 *
 * 声明不是测量值（D-20-03），因此本块**不计入**「≤ 4 个排放与配额输入」；
 * 它也是普通块而不是第四个折叠项——`COLLAPSE_GROUPS` 必须保持 3 项。
 */
const dataSourceType = ref<DataSourceType | ''>('')

/**
 * 凭证三字段。**不做任何格式校验**（D-19-01）：官方编号格式五花八门
 * （`晋环核告〔2026〕-0123`、`京环核〔2025〕第 087 号`），任何正则都会误拒。
 */
const dataSourceVoucherNo = ref('')
const dataSourceIssuer = ref('')
const dataSourceIssuedOn = ref('')

/** 选了来源类型才渲染凭证三字段：未选类型时只显示一个下拉（UI-SPEC §8） */
const dataSourceEditing = computed<boolean>(() => dataSourceType.value !== '')

/**
 * 声明对象。未选类型时是 `null`——`buildDataSource` 收到 `null` 返回 `null`，
 * 载荷里整把键都不出现（键一旦带非空 `type` 就会被后端追加进签名载荷）。
 *
 * 键序固定 `type → voucherNo → issuer → issuedOn`（D-19-01 的签名载荷键序）。
 */
const dataSourceDeclaration = computed<DataSourceDeclaration | null>(() => {
  if (dataSourceType.value === '') return null
  return {
    type: dataSourceType.value as DataSourceType,
    voucherNo: dataSourceVoucherNo.value || null,
    issuer: dataSourceIssuer.value || null,
    issuedOn: dataSourceIssuedOn.value || null,
  }
})

/** 清空来源声明：类型与凭证三字段必须同批清空，否则换一种类型会带出上一次的凭证号 */
function resetDataSourceDeclaration() {
  dataSourceType.value = ''
  dataSourceVoucherNo.value = ''
  dataSourceIssuer.value = ''
  dataSourceIssuedOn.value = ''
}

/**
 * 提交载荷（唯一构造器）。
 *
 * 构造器在 `fossilEmission <= 0` 时返回空串——
 * 提交前必须拦成行内错误（见 `onSubmitForm`），不得把空串 POST 出去（T-20-05）。
 *
 * `dataSource` 传的是 `dataSourceDeclaration`（声明），不是手拼对象：
 * 只有 `buildDataSource` 知道「未声明返回 null、键缺席」与固定键序这两条签名契约。
 */
const twoNumberEmissionData = computed<string>(() =>
  buildTwoNumberEmissionData({
    fossilEmission: fossilEmission.value,
    purchasedElectricity: scope2Emission.value,
    electricityEmissionFactor: gridFactor.value,
    dataSource: dataSourceDeclaration.value,
  }),
)

/**
 * 两数 → `formModel.emissionData` 的唯一写入点。
 *
 * 守卫口径（三条）：
 *   1. **编辑态未触碰两数 → 直接返回**：打开编辑弹窗时若两数为空，存量
 *      `emissionData`（可能是 25 参形状的历史报告）必须原样保留到用户真的改数为止。
 *      这是 ROADMAP 明令「本阶段不得引入改一次即清空」的落点。
 *   2. 创建态（含 localStorage 草稿）由 `hydrateFromProps` 直接写 `formModel.emissionData`；
 *      本 watcher 只依赖 `twoNumberEmissionData`，写 `formModel.emissionData` 不会回触发它。
 *   3. 无有效两数时不产出 `scope1: 0`——空串让提交被拦截，而不是替企业声明零排放。
 */
watch(
  twoNumberEmissionData,
  (value) => {
    if (props.mode === 'edit' && !twoNumberTouched.value) return
    formModel.emissionData = value
    formModel.calculationMethod = value ? METHOD_CODE.STANDARD_FORM : ''
  },
  { immediate: true },
)

/**
 * 「本期仍需用户本次填写」的字段清单（D-20-03 计数口径的机械化版本）。
 *
 * D-20-03：报告元信息（标题/类型/年份/季度）与数据来源声明**不计数**；
 * 排放与配额数据字段计数。本 computed 只说计数范围内的排放两项——
 * 配额两项（发电量 / 机组类型）在验收断言里单独列入，避免把两类混成一个
 * 数组而无法区分「收了哪些」。
 */
const measuredFieldKeys = computed<string[]>(() => ['fossilEmission', 'purchasedElectricity'])

/** 重置本期两数：换周期 / 关弹窗后必须清空，避免上一周期的值粘在新周期上 */
function resetMeasuredLayer() {
  fossilEmission.value = null
  scope2Emission.value = null
  twoNumberTouched.value = false
  resetDataSourceDeclaration()
  formModel.emissionData = ''
}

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

/**
 * emissionData 校验器。
 *
 * 只判「非空 + 可解析」——载荷来自两数构造器，已是合法 JSON。
 * 判空不判「谁生成的」，避免把新增的构造路径挡在门外。
 */
const validateEmissionData = (_rule: unknown, value: string, callback: (error?: Error) => void) => {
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
 * 机组类别。四类对应官方四种强度参考：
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

/**
 * 回填期间抑制「报告类型 → 核算周期」状态转移。
 *
 * 没有这个守卫时，编辑态回填会互相踩：先打开一份年度报告（reportType=2），
 * 再打开一份季度报告（reportType=1）——回填刚写好 `periodQuarter`，
 * 同步 watcher 就会把它清成 null，用户看到自己填过的季度凭空消失。
 * watcher 用 `flush: 'sync'`（状态转移必须在当次赋值内完成，不能等渲染前），
 * 因此这个布尔值足以覆盖整个 `hydrateFromProps` 的执行窗口。
 */
let hydrating = false

/**
 * 报告类型 → 核算周期的可见状态转移（REQ-S2-03 / UI-SPEC §5）。
 *
 * 年度模式下 `periodQuarter` 被强制置 0（季度控件同时被 `v-if` 移除），
 * 因此「年度 + Q2」在 UI 与校验两层都不可达。季度模式切回来时清空为 null
 * 而不是恢复上一次的 Q——用户必须重选，避免「看起来选过了」的假状态。
 *
 * 年度模式只清季度、不动年份：`syncAccountingPeriod` 会把它拼成 `2026`。
 */
watch(() => formModel.reportType, (type) => {
  if (hydrating) return
  if (type === 2) {
    formModel.periodQuarter = 0
    syncAccountingPeriod()
    return
  }
  formModel.periodQuarter = null
  formModel.accountingPeriod = ''
}, { flush: 'sync' })

/**
 * 核算周期与报告类型的组合校验（兜底 watcher 之上再兜一次）。
 *
 * 控件被移除不等于数据不可能错——程序化赋值（测试、草稿回填、未来快捷入口）
 * 仍可能造出「年度 + Q2」。这里把它变成一条可解释的行内错误，而不是
 * 让非法组合静默提交。
 */
const validatePeriodQuarter = (_rule: unknown, value: unknown, callback: (error?: Error) => void) => {
  const quarter = typeof value === 'number' ? value : Number(value)
  if (formModel.reportType === 2) {
    if (quarter === 0) {
      callback()
      return
    }
    callback(new Error(t('carbonUpload.enterAccountingPeriod')))
    return
  }
  if (Number.isInteger(quarter) && quarter >= 1 && quarter <= 4) {
    callback()
    return
  }
  callback(new Error(t('carbonUpload.enterAccountingPeriod')))
}

const formRules = {
  accountingPeriod: [{ required: true, message: t('carbonUpload.enterAccountingPeriod'), trigger: 'change' }],
  title: [{ required: true, message: t('carbonUpload.enterReportTitle'), trigger: 'blur' }],
  reportType: [{ required: true, message: t('carbonUpload.selectReportType'), trigger: 'change' }],
  emissionData: [{ validator: validateEmissionData, trigger: 'blur' }],
  periodQuarter: [{ validator: validatePeriodQuarter, trigger: 'change' }],
  // D-15-09：outputQuantity / unitType 不是必填——配额参数不阻塞草稿。
  // 配额算不出来是审核阶段的事，不该让企业在填报阶段就被拦住。
}

/**
 * 打开弹窗时按宿主传入的 props 灌装表单。
 *
 * - 创建态：清空全部字段后，若有草稿 initial 再回填（草稿来自 localStorage）；
 * - 编辑态：回填 openEditDialog 当时回填的字段（已存 JSON 原样保留，
 *   两数 watcher 的 `twoNumberTouched` 守卫保证它不被空两数清掉）。
 *
 * **口径不被覆盖**（T-15-51）：编辑态保留 `init.calculationMethod` 原文
 * （存量可能是自由文本），仅当用户真的动了两数时由两数 watcher 按来源置位。
 */
function hydrateFromProps() {
  editingReportId.value = props.mode === 'edit' ? props.reportId ?? null : null
  const init = props.initial

  // 每次打开都重置分层 UI 状态，避免上一次的展开项/数值残留
  activeGroups.value = [PARAM_LAYER.measured]
  resetMeasuredLayer()

  // 整个回填窗口内屏蔽「类型 → 周期」状态转移：回填的是既有值，
  // 不是用户对类型的切换，不该触发「年度置 0 / 季度清空」。
  hydrating = true
  try {
    applyInitial(init)
  } finally {
    hydrating = false
  }
}

/** 回填本体（不含重置逻辑），与 `hydrateFromProps` 拆开只为让抑制窗口边界清晰 */
function applyInitial(init: Partial<CarbonReportResponse> | null | undefined) {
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
    formModel.emissionData = ''
    attachmentList.value = []

    if (init) {
      // localStorage 草稿：只回填宿主页原本回填的三项 + 排放数据
      formModel.title = init.title || ''
      formModel.accountingPeriod = init.accountingPeriod || ''
      formModel.calculationMethod = init.calculationMethod || ''
      // 已存草稿的载荷原样保留：两数 watcher 的 untouched 守卫会让它存活
      if (init.emissionData) formModel.emissionData = init.emissionData
    }
    return
  }

  // 编辑态：等价原 openEditDialog 的字段回填（口径原文照留，不改写）
  formModel.accountingPeriod = init?.accountingPeriod || ''
  formModel.title = init?.title || ''
  formModel.reportType = init?.reportType ?? 1
  formModel.calculationMethod = init?.calculationMethod || ''
  formModel.attachments = init?.attachments || ''
  attachmentList.value = []
  formModel.emissionData = init?.emissionData || ''

  // 两数回填：编辑/驳回重提时把已存载荷反解回两个输入框。
  //
  // 为什么必须做：`resetMeasuredLayer()` 在上面把两个 ref 清成 null，而
  // `formModel.emissionData` 只是原文字符串，不会反向驱动 v-model。
  // 不回填的话，「修改重提」打开后标题和周期都在、两个排放数却是空的，
  // 公式条显示「= 待填写」——审核员指出的原值企业看不见，只能凭记忆重填。
  //
  // 只反解本系统两数形状；25 参历史载荷返回 null，保持原样不猜值。
  // 不置 `twoNumberTouched`：这不是用户改数，而是既有值装填，
  // 让两数 watcher 的守卫继续放行存量 `emissionData`。
  const parsedTwoNumber = parseTwoNumberEmissionData(init?.emissionData)
  if (parsedTwoNumber !== null) {
    fossilEmission.value = parsedTwoNumber.fossilEmission
    scope2Emission.value = parsedTwoNumber.purchasedElectricity
  }

  // 核算周期与配额参数回填。
  //
  // 兜底：老报告的这四列可能是 NULL（历史数据，或经 API 直建未传），
  // 而 accountingPeriod（如 2025-Q2）里本来就带着年与季度，
  // 用同一个 parseAccountingPeriod 反解即可，不必要求用户重选。
  const derivedPeriod = parseAccountingPeriod(init?.accountingPeriod)
  formModel.periodYear = init?.periodYear ?? derivedPeriod.year
  formModel.periodQuarter = init?.periodQuarter ?? derivedPeriod.quarter
  // 年度报告的存量行往往 periodQuarter 为 NULL（后端按 quarter <= 0 归一）。
  // 回填时必须把它归一到 0，否则打开编辑弹窗就带着一个「年度 + null」的
  // 非法组合，用户什么都没动却会在提交时被 periodQuarter 校验拦住。
  if (formModel.reportType === 2 && !(typeof formModel.periodQuarter === 'number' && formModel.periodQuarter > 0)) {
    formModel.periodQuarter = 0
  }
  formModel.outputQuantity = init?.outputQuantity ?? null
  formModel.outputUnit = init?.outputUnit || 'MWh'
  formModel.unitType = init?.unitType || ''
}

/** 从 `YYYY-Qn` / `YYYY` 反解核算周期（编辑态回填兜底） */
function parseAccountingPeriod(value: string | undefined): { year: number | null; quarter: number | null } {
  if (!value) return { year: null, quarter: null }
  const quarterMatch = /^(\d{4})-Q([1-4])$/.exec(value.trim())
  if (quarterMatch) return { year: Number(quarterMatch[1]), quarter: Number(quarterMatch[2]) }
  const yearMatch = /^(\d{4})$/.exec(value.trim())
  return { year: yearMatch ? Number(yearMatch[1]) : null, quarter: null }
}

watch(
  () => props.visible,
  (visible) => {
    if (visible) hydrateFromProps()
  },
  { immediate: true },
)

/** 打开弹窗时加载企业档案与基准值（两者互不阻塞，任一失败只影响自己的组） */
watch(
  () => props.visible,
  (visible) => {
    if (!visible) return
    void fetchEnterpriseProfile()
    void fetchBenchmarks()
  },
  { immediate: true },
)

// 企业档案与基准值只由上面的 `watch(props.visible, …, { immediate: true })` 拉取。
// 不要再加 onMounted 兜底：两个入口会让每次打开都发两遍请求。

/** 存量口径原文（未标注时详情/表单要如实展示，不改写） */
const rawMethodText = computed(() => (formModel.calculationMethod || '').trim())

/**
 * 是否展示「存量报告口径原文」。
 *
 * 必须同时满足两个条件：
 * 1. **编辑态**——创建态还没有任何落库口径，`calculationMethod` 为空是正常初始值；
 * 2. **口径未标注**——避免未标注的存量值看起来像国标。
 */
const showLegacyRaw = computed(
  () => props.mode === 'edit' && isUnlabeledMethod(formModel.calculationMethod),
)

/** 是否启用配额分配校验（显式传入 props.quotaAllocationEnabled） */
const isQuotaAllocationEnabled = computed(() => props.quotaAllocationEnabled === true)

const onSubmitForm = async () => {
  if (submitting.value) return
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return
  // 两数构造器在 fossilEmission <= 0 时返回空串（T-20-05）：
  // 空串绝不能 POST 出去，必须在提交前拦成一条明确的提示。
  if (!formModel.emissionData) {
    ElMessage.error(t('twoNumber.scope1Required'))
    return
  }
  // 「年度 + Q2」「季度 + 全年」的兜底拦截（REQ-S2-03）。
  //
  // 控件被 v-if 移除只防住用户点击，防不住程序化赋值（草稿回填、测试、未来
  // 快捷入口）。这里在提交前再判一次，让非法组合永远到不了后端——与
  // formRules 的 periodQuarter 校验器是同一口径的两道防线。
  const quarter = formModel.periodQuarter
  const illegalAnnual = formModel.reportType === 2 && quarter !== 0
  const illegalQuarterly =
    formModel.reportType === 1 && !(typeof quarter === 'number' && quarter >= 1 && quarter <= 4)
  if (illegalAnnual || illegalQuarterly) {
    ElMessage.error(t('carbonUpload.enterAccountingPeriod'))
    return
  }
  // 配额参数校验（REQ-PRO REQ-TRADE-01 / TASK-01）：
  // 当 reportType 为年度或季度报告且启用了配额分配时，校验 outputQuantity 必须为大于0的正数且 unitType 必选；
  // 若缺失则展开配额参数折叠层并弹出阻断提示，禁止向后端提交不完备的配额报告。
  const isAnnualOrQuarterly = formModel.reportType === 1 || formModel.reportType === 2
  if (isAnnualOrQuarterly && isQuotaAllocationEnabled.value) {
    if (
      formModel.outputQuantity === null ||
      formModel.outputQuantity === undefined ||
      formModel.outputQuantity <= 0
    ) {
      if (!activeGroups.value.includes(PARAM_LAYER.quotaOptional)) {
        activeGroups.value = [...activeGroups.value, PARAM_LAYER.quotaOptional]
      }
      ElMessage.error(t('carbonUpload.outputQuantityPositiveRequired', '发电量必须为大于0的正数'))
      return
    }
    if (!formModel.unitType || !formModel.unitType.trim()) {
      if (!activeGroups.value.includes(PARAM_LAYER.quotaOptional)) {
        activeGroups.value = [...activeGroups.value, PARAM_LAYER.quotaOptional]
      }
      ElMessage.error(t('carbonUpload.unitTypeRequired', '请选择机组类型'))
      return
    }
  }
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
      // 发电量与机组类型决定配额量。D-15-09：两者都可缺省。
      periodYear: formModel.periodYear ?? undefined,
      periodQuarter:
        formModel.periodQuarter && formModel.periodQuarter > 0 ? formModel.periodQuarter : undefined,
      outputQuantity: formModel.outputQuantity ?? undefined,
      outputUnit: formModel.outputUnit,
      // 有值就带，无值就是 undefined（不再被前端强制要求）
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
  onAttachmentUpload,
  formModel,
  // 三个折叠项（测试断言状态而非数 DOM）
  activeGroups,
  COLLAPSE_GROUPS,
  badgedGroups,
  groupTitle,
  // 本期两数（判据 1 / 判据 2 的可执行口径）
  fossilEmission,
  scope2Emission,
  twoNumberTouched,
  gridFactor,
  scope2Computed,
  scope2Formula,
  twoNumberEmissionData,
  measuredFieldKeys,
  resetMeasuredLayer,
  // 数据来源声明（REQ-S2-02 / D-19-01）
  DATA_SOURCE_TYPE,
  dataSourceType,
  dataSourceVoucherNo,
  dataSourceIssuer,
  dataSourceIssuedOn,
  dataSourceEditing,
  dataSourceDeclaration,
  resetDataSourceDeclaration,
  // 企业档案 / 基准值 / 类别
  enterpriseProfile,
  enterpriseProfileLoading,
  enterpriseProfileUnavailable,
  enterpriseCategory,
  enterpriseCategoryMissing,
  enterpriseCategoryLabel,
  categoryMissingText,
  intensityLine,
  benchmarks,
  benchmarksUnavailable,
  benchmarkRows,
  benchmarkNeedsUnitType,
  BENCHMARK_YEARS,
  unitTypeLabel,
  isQuotaAllocationEnabled,
  fetchEnterpriseProfile,
  fetchBenchmarks,
  // 口径（系统写入 + 只读反解）
  methodLabel,
  rawMethodText,
  showLegacyRaw,
  METHOD_CODE,
  PARAM_LAYER,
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
    <!--
      [1] 类别缺失横幅（D-20-00 / D-20-01）：在 el-form 之前、弹窗 body 的第一个子元素。
      不可关闭——它解释的是「本次提交按哪套口径」，关掉后用户再也看不到口径来源。
    -->
    <el-alert
      v-if="enterpriseCategoryMissing"
      data-testid="two-number-category-missing"
      class="two-number-category-alert"
      type="warning"
      show-icon
      :closable="false"
      :title="categoryMissingText"
    />

    <el-form ref="formRef" :model="formModel" :rules="formRules" label-width="120px" scroll-to-error>
      <!-- ============ [2] 报告信息（元信息，不计入 ≤4） ============ -->
      <p class="block-title">{{ t('twoNumber.metadataSection') }}</p>

      <!-- 顺序铁律（UI-SPEC §1）：标题 → 类型 → 周期 -->
      <el-form-item :label="t('carbonUpload.labelReportTitle')" prop="title">
        <el-input v-model="formModel.title" :placeholder="t('carbonUpload.enterReportTitle')" :maxlength="200" show-word-limit data-testid="create-title" />
      </el-form-item>
      <el-form-item :label="t('carbonUpload.labelReportType')" prop="reportType">
        <el-select v-model="formModel.reportType" style="width:100%" data-testid="create-report-type">
          <el-option v-for="item in reportTypeOptions" :key="item.value" :label="item.label" :value="item.value" />
        </el-select>
      </el-form-item>
      <el-form-item :label="t('carbonUpload.labelAccountingPeriod')" prop="accountingPeriod">
        <div class="period-row">
          <el-select v-model="formModel.periodYear" :placeholder="t('carbonUpload.placeholderYear')" style="width:120px" data-testid="create-period-year" @change="syncAccountingPeriod">
            <el-option v-for="y in periodYearOptions" :key="y" :label="String(y)" :value="y" />
          </el-select>
          <!--
            季度控件与「全年」chip 同槽位（都占 .period-slot），切换时行高不跳动。
            年度模式下是 v-if 移除而不是 disabled——「可见但灰掉」仍会让人以为能选。
            选项集里没有 value: 0，因此「季度 + 全年」从此不可达（REQ-S2-03）。
          -->
          <span class="period-slot" data-testid="period-slot">
            <el-select
              v-if="formModel.reportType === 1"
              v-model="formModel.periodQuarter"
              :placeholder="t('carbonUpload.placeholderQuarter')"
              class="period-slot__control"
              data-testid="create-period-quarter"
              @change="syncAccountingPeriod"
            >
              <el-option v-for="q in [1, 2, 3, 4]" :key="q" :label="`Q${q}`" :value="q" />
            </el-select>
            <span v-else class="quarter-annual-chip period-slot__control" data-testid="quarter-annual-chip">
              {{ t('twoNumber.quarterForcedAnnual') }}
            </span>
          </span>
          <span class="period-preview">{{ formModel.accountingPeriod || t('carbonUpload.periodNotSelected') }}</span>
        </div>
      </el-form-item>

      <!-- ============ 三个折叠项（D-20-05：五层整层不渲染） ============ -->
      <el-collapse v-model="activeGroups" class="param-layers" data-testid="param-layers">
        <!-- [3] 本期两数：默认展开、排第一，是用户唯一必须动手的一层 -->
        <el-collapse-item :name="PARAM_LAYER.measured" :data-testid="`layer-${PARAM_LAYER.measured}`">
          <template #title>
            <span class="layer-head">
              <ParameterSourceTag :layer="PARAM_LAYER.measured" :label="t('paramLayer.measured')" />
              <span class="layer-head__hint">{{ t('paramLayer.hintMeasured') }}</span>
            </span>
          </template>

          <!-- 外层沿用 measured-layer 锚点，内层承载 two-number-section 新锚点 -->
          <div class="measured-layer" data-testid="measured-layer">
            <div class="two-number-section" data-testid="two-number-section">
              <p class="block-title">{{ t('twoNumber.measuredSection') }}</p>

              <!--
                这两格指向两张不同单据（D-20-04）：
                核查报告的「核查结论 2. 排放量确认」只有直接排放两行，没有净购入电力。
              -->
              <div class="two-number-block">
                <div class="two-number-block__head">
                  <span class="two-number-block__name">{{ t('twoNumber.scope1Label') }}</span>
                  <span class="doc-chip doc-chip--report">{{ t('twoNumber.scope1Source') }}</span>
                </div>
                <p class="field-hint">{{ t('twoNumber.scope1Hint') }}</p>
                <el-input-number
                  v-model="fossilEmission"
                  :min="0"
                  :precision="4"
                  :controls="false"
                  style="width:220px"
                  data-testid="two-number-scope1"
                  @change="twoNumberTouched = true"
                />
              </div>

              <!-- 单据差异说明带：跨满块宽，解释「为什么两格不同源」 -->
              <p class="two-number-gap-note" data-testid="two-number-gap-note">
                {{ t('twoNumber.documentGapNote') }}
              </p>

              <div class="two-number-block two-number-block--bill">
                <div class="two-number-block__head">
                  <span class="two-number-block__name">{{ t('twoNumber.scope2Label') }}</span>
                  <span class="doc-chip doc-chip--bill">{{ t('twoNumber.scope2Source') }}</span>
                </div>
                <p class="field-hint">{{ t('twoNumber.scope2Hint') }}</p>
                <el-input-number
                  v-model="scope2Emission"
                  :min="0"
                  :precision="4"
                  :controls="false"
                  style="width:220px"
                  data-testid="two-number-scope2"
                  @change="twoNumberTouched = true"
                />
                <!-- 算式行：电量空时是「待填写」，永不是「= 0」 -->
                <p class="two-number-formula" data-testid="two-number-formula">{{ scope2Formula }}</p>
                <p class="two-number-factor-note" data-testid="two-number-factor-note">
                  {{ t('twoNumber.factorNote') }}
                </p>
              </div>

              <!--
                保存前的最终核对（15-05）：总量构成清单保留在两数块底部。
                `authoritative-total` 刻意不传——组件按载荷自身解析即可，
                传一个前端算出的值只会让清单自我印证，失去核对意义。
              -->
              <div
                v-if="formModel.emissionData"
                class="measured-composition"
                data-testid="measured-composition"
              >
                <p class="measured-composition__hint">{{ t('paramLayer.measuredLabels.compositionHint') }}</p>
                <EmissionComposition :data="formModel.emissionData" />
              </div>
            </div>
          </div>
        </el-collapse-item>

        <!-- [4] 企业档案：只读，无任何输入元素（REQ-P-01 / D-15-10 / T-15-17） -->
        <el-collapse-item :name="PARAM_LAYER.enterpriseProfile" :data-testid="`layer-${PARAM_LAYER.enterpriseProfile}`">
          <template #title>
            <span class="layer-head">
              <ParameterSourceTag :layer="PARAM_LAYER.enterpriseProfile" :label="t('paramLayer.enterpriseProfile')" />
              <span class="layer-head__hint">{{ t('paramLayer.hintEnterpriseProfile') }}</span>
            </span>
          </template>

          <div class="profile-layer" data-testid="enterprise-profile-layer">
            <el-alert
              v-if="enterpriseProfileUnavailable"
              data-testid="profile-unavailable"
              type="info"
              :closable="false"
              show-icon
              :title="t('paramLayer.enterprise.unavailable')"
            />
            <template v-else>
              <div class="profile-row">
                <span class="profile-row__label">{{ t('paramLayer.enterprise.name') }}</span>
                <span class="profile-row__value" data-testid="profile-enterprise-name">
                  {{ enterpriseProfile?.enterpriseName || '-' }}
                </span>
              </div>
              <div class="profile-row">
                <span class="profile-row__label">{{ t('paramLayer.enterprise.industry') }}</span>
                <span class="profile-row__value" data-testid="profile-industry">
                  {{ enterpriseProfile?.industry || t('paramLayer.enterprise.industryUnfilled') }}
                </span>
              </div>
            </template>

            <!-- 机组类型只读 formModel.unitType（CarbonReport.unitType 沿用），
                 不从 Enterprise 读——D-15-10 明确不新增 Enterprise 字段 -->
            <div class="profile-row">
              <span class="profile-row__label">{{ t('paramLayer.enterprise.unitType') }}</span>
              <span class="profile-row__value" data-testid="profile-unit-type">
                {{ unitTypeLabel || t('paramLayer.enterprise.unitTypeUnselected') }}
              </span>
            </div>

            <!--
              核算口径（D-20-01）：已标注时在档案层可见，未标注时不出这一行
              （顶层横幅已经解释了「暂按发电口径」，两处同时说会重复）。
            -->
            <div v-if="enterpriseCategory" class="profile-row">
              <span class="profile-row__label">{{ t('twoNumber.categoryLabel') }}</span>
              <span class="profile-row__value" data-testid="profile-enterprise-category">
                {{ enterpriseCategoryLabel }}
              </span>
            </div>

            <div class="benchmark-block">
              <p class="benchmark-block__title">{{ t('paramLayer.enterprise.benchmarksTitle') }}</p>
              <el-alert
                v-if="benchmarksUnavailable"
                data-testid="benchmarks-unavailable"
                type="info"
                :closable="false"
                show-icon
                :title="t('paramLayer.enterprise.benchmarksUnavailable')"
              />
              <!-- 未选机组类型：三行无关机型的数值没有参考价值，改为引导选择 -->
              <el-alert
                v-else-if="benchmarkNeedsUnitType"
                data-testid="benchmarks-need-unit-type"
                type="info"
                :closable="false"
                show-icon
                :title="t('paramLayer.enterprise.benchmarksNeedUnitType')"
              />
              <table v-else class="benchmark-table" data-testid="benchmark-table">
                <thead>
                  <tr>
                    <th>{{ t('paramLayer.enterprise.colUnitType') }}</th>
                    <th v-for="year in BENCHMARK_YEARS" :key="year">{{ year }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in benchmarkRows" :key="row.unitType" :data-testid="`benchmark-row-${row.unitType}`">
                    <td>{{ row.unitType }}</td>
                    <td v-for="cell in row.cells" :key="cell.year">
                      <span v-if="cell.value !== null" class="benchmark-value">
                        {{ formatNumber(cell.value, '-', 6) }} {{ cell.unit }}
                      </span>
                      <!-- 缺失年度必须明说「未录入」，不能空白或 0 -->
                      <span v-else class="benchmark-missing" :data-testid="`benchmark-missing-${row.unitType}-${cell.year}`">
                        {{ t('paramLayer.enterprise.benchmarkMissing') }}
                      </span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </el-collapse-item>

        <!-- [5] 配额参数（可选）：默认折叠，不阻塞草稿（D-15-09 / D-15-10 / 判据 5） -->
        <el-collapse-item :name="PARAM_LAYER.quotaOptional" :data-testid="`layer-${PARAM_LAYER.quotaOptional}`">
          <template #title>
            <span class="layer-head">
              <ParameterSourceTag :layer="PARAM_LAYER.quotaOptional" :label="t('paramLayer.quotaOptional')" />
              <span class="layer-head__hint">{{ t('paramLayer.hintQuotaOptional') }}</span>
            </span>
          </template>

          <div class="quota-layer" data-testid="quota-layer">
            <el-form-item :label="t('carbonUpload.labelOutputQuantity')" prop="outputQuantity">
              <el-input-number v-model="formModel.outputQuantity" :min="0.0001" :precision="4" :step="100" style="width:220px" data-testid="create-output-quantity" />
              <span class="field-hint">{{ t('carbonUpload.outputQuantityHint') }}</span>
            </el-form-item>
            <el-form-item :label="t('carbonUpload.labelUnitType')" prop="unitType">
              <el-select v-model="formModel.unitType" :placeholder="t('carbonUpload.placeholderUnitType')" style="width:280px" data-testid="create-unit-type">
                <el-option v-for="u in unitTypeOptions" :key="u.value" :label="u.label" :value="u.value" />
              </el-select>
            </el-form-item>
            <!--
              强度参考（UI-SPEC §7）：机组类型正下方一行，回答「我排得算不算多」。
              该年度无值时整行不渲染，而不是显示「未录入」噪声。
            -->
            <p
              v-if="intensityLine !== null"
              class="intensity-line"
              data-testid="quota-intensity-line"
            >{{ intensityLine }}</p>
          </div>
        </el-collapse-item>
      </el-collapse>

      <!--
        数据来源声明（UI-SPEC §8 / REQ-S2-02）：普通块，不是折叠项。
        做成第四个折叠项会让 `COLLAPSE_GROUPS` 变 4，破坏 D-20-05 的判据。
        默认只渲染一个 clearable 的来源类型下拉；未选类型时凭证三字段不渲染。
      -->
      <div class="data-source-block" data-testid="two-number-datasource">
        <p class="data-source-block__title">{{ t('twoNumber.sourceSection') }}</p>

        <el-form-item :label="t('twoNumber.sourceTypeLabel')">
          <el-select
            v-model="dataSourceType"
            clearable
            style="width: 320px"
            data-testid="source-type"
            @clear="resetDataSourceDeclaration"
          >
            <el-option :label="t('twoNumber.sourceTypeMetered')" :value="DATA_SOURCE_TYPE.METERED" />
            <el-option :label="t('twoNumber.sourceTypeOfficialDefault')" :value="DATA_SOURCE_TYPE.OFFICIAL_DEFAULT" />
            <el-option :label="t('twoNumber.sourceTypeThirdPartyReport')" :value="DATA_SOURCE_TYPE.THIRD_PARTY_REPORT" />
          </el-select>
        </el-form-item>

        <!-- 凭证三字段：只决定「凭什么可信」，不参与任何格式校验（D-19-01） -->
        <template v-if="dataSourceEditing">
          <el-form-item :label="t('twoNumber.sourceVoucherNo')">
            <el-input v-model="dataSourceVoucherNo" style="width: 320px" data-testid="source-voucher-no" />
          </el-form-item>
          <el-form-item :label="t('twoNumber.sourceIssuer')">
            <el-input v-model="dataSourceIssuer" style="width: 320px" data-testid="source-issuer" />
          </el-form-item>
          <el-form-item :label="t('twoNumber.sourceIssuedOn')">
            <el-date-picker
              v-model="dataSourceIssuedOn"
              type="date"
              value-format="YYYY-MM-DD"
              style="width: 320px"
              data-testid="source-issued-on"
            />
          </el-form-item>
        </template>

        <p class="field-hint" data-testid="source-hint">{{ t('twoNumber.sourceHint') }}</p>
      </div>

      <!--
        报告口径：只读标签，不可手填（REQ-P-10 / 判据 7 / T-15-50）。
        口径由系统按「填数来源」写入：两数路径 = 国标参数法。
        原 textarea（data-testid="create-method"）已删除，用户不能再自称任何标准。
      -->
      <el-form-item :label="t('carbonUpload.labelMethod')" data-testid="calc-method-readonly">
        <div class="method-readonly">
          <el-tag size="small" type="info" data-testid="calc-method-tag">{{ methodLabel(formModel.calculationMethod) }}</el-tag>
          <TermTip :text="t('reportMethod.readonlyHint')" />
        </div>
        <p v-if="showLegacyRaw" class="method-raw" data-testid="calc-method-raw">
          {{ t('reportMethod.legacyNote', { raw: rawMethodText || t('reportMethod.legacyEmpty') }) }}
        </p>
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
            <div v-for="(item, index) in attachmentList" :key="item.url" class="attachment-item">
              <el-tag closable type="info" @close="removeAttachment(index)">
                {{ item.name }} ({{ formatAttachmentSize(item.size) }})
              </el-tag>
              <div v-if="item.hash" class="attachment-hash">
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
</template>

<style scoped>
/* ---------- 三个折叠项 ---------- */
.param-layers {
  margin: 4px 0 16px;
}

.layer-head {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 10px;
}

.layer-head__hint {
  color: var(--color-text-muted);
  font-size: var(--text-xs);
  font-weight: 400;
}

/* 块标题（报告信息 / 本期两数）：16px + 600，是该块唯一的层级 */
.block-title {
  margin: 0 0 8px;
  color: var(--pen-ink);
  font-size: var(--text-md);
  font-weight: 600;
  line-height: 1.3;
}

.measured-layer {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

/* ---------- 报告元信息：年份 + 季度 + 预览三者一行，窄屏换行 ---------- */
.period-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

/* 季度槽位：下拉与「全年」chip 共用同一 140×34 的盒子，切换时行高不跳动 */
.period-slot {
  display: inline-flex;
  align-items: center;
  width: 140px;
  height: 34px;
}

.period-slot__control {
  width: 140px;
}

/* 年度模式下的静态 chip：不是可交互控件，故不加边框强调 */
.quarter-annual-chip {
  display: inline-flex;
  align-items: center;
  padding: 0 12px;
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  background: var(--pen-sunken);
  color: var(--pen-muted);
  font-size: var(--fs-body);
  line-height: 32px;
}

.period-preview {
  color: var(--pen-muted);
  font-size: var(--fs-sub);
  font-variant-numeric: tabular-nums;
}

/* ---------- 本期两数：两个数字、两张单据、视觉可分离 ---------- */
.two-number-section {
  padding: 12px 16px;
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  background: var(--pen-sunken);
}

/* 每个数字段一条 3px 左竖条：核查报告用 info 色、电费单用 warn 色 */
.two-number-block {
  padding: 8px 0 8px 12px;
  border-left: 3px solid var(--pen-pill-info-bd);
}

.two-number-block--bill {
  border-left-color: var(--pen-pill-warn-bd);
}

.two-number-block__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 4px;
}

.two-number-block__name {
  color: var(--pen-ink);
  font-size: var(--text-md);
  font-weight: 600;
  line-height: 1.3;
}

/* 单据徽标：不是参数层徽标，故不用 ParameterSourceTag（其 layer 必须是 PARAM_LAYER 成员） */
.doc-chip {
  padding: 2px 8px;
  border: 1px solid transparent;
  border-radius: 999px;
  font-size: var(--fs-sub);
  white-space: nowrap;
}

.doc-chip--report {
  border-color: var(--pen-pill-info-bd);
  background: var(--pen-pill-info-bg);
  color: var(--pen-pill-info-ink);
}

.doc-chip--bill {
  border-color: var(--pen-pill-warn-bd);
  background: var(--pen-pill-warn-bg);
  color: var(--pen-pill-warn-ink);
}

/* 单据差异说明带：跨满块宽的横向条带 */
.two-number-gap-note {
  margin: 0;
  padding: 8px 12px;
  border-top: 1px solid var(--pen-note-bd);
  border-bottom: 1px solid var(--pen-note-bd);
  background: var(--pen-note-bg);
  color: var(--pen-muted);
  font-size: var(--fs-sub);
  line-height: 1.6;
  white-space: normal;
}

.two-number-formula,
.two-number-factor-note {
  margin: 6px 0 0;
  color: var(--pen-muted);
  font-size: var(--fs-sub);
  font-variant-numeric: tabular-nums;
  line-height: 1.6;
}

.two-number-factor-note {
  margin-top: 2px;
  color: var(--pen-muted);
}

/* 类别缺失横幅：warning 语义，不截断长句 */
.two-number-category-alert {
  margin-bottom: 12px;
  white-space: normal;
}

/* ---------- 数据来源声明块（普通块，不是折叠项） ---------- */
.data-source-block {
  margin: 16px 0;
  padding-top: 12px;
  border-top: 1px solid var(--pen-border);
}

.data-source-block__title {
  margin: 0 0 8px;
  color: var(--pen-ink);
  font-size: var(--text-md);
  font-weight: 600;
  line-height: 1.3;
}

.field-hint {
  margin: 4px 0 0;
  color: var(--color-text-muted);
  font-size: var(--text-xs);
  line-height: 1.6;
}

/* ---------- 企业档案（只读层） ---------- */
.profile-layer {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.profile-row {
  display: flex;
  align-items: baseline;
  gap: 10px;
  font-size: var(--text-sm);
}

.profile-row__label {
  color: var(--color-text-muted);
  min-width: 88px;
}

.profile-row__value {
  color: var(--color-text);
  font-weight: 600;
}

.benchmark-block {
  margin-top: 8px;
}

.benchmark-block__title {
  margin: 0 0 6px;
  color: var(--color-text-muted);
  font-size: var(--text-sm);
}

.benchmark-table {
  width: 100%;
  border-collapse: collapse;
  font-size: var(--text-xs);
}

.benchmark-table th,
.benchmark-table td {
  padding: 6px 8px;
  border: 1px solid var(--color-border);
  text-align: left;
}

.benchmark-table th {
  background: var(--pen-sunken);
  color: var(--color-text-muted);
  font-weight: 600;
}

.benchmark-value {
  color: var(--color-text);
  font-variant-numeric: tabular-nums;
}

.benchmark-missing {
  color: var(--color-status-warning);
}

/* ---------- 配额参数 ---------- */
.quota-layer {
  display: flex;
  flex-direction: column;
}

/* 强度参考：机组类型正下方的一行只读 Label，数值等宽对齐 */
.intensity-line {
  margin: 0;
  padding-left: 120px;
  color: var(--pen-muted);
  font-size: var(--fs-sub);
  font-variant-numeric: tabular-nums;
  line-height: 1.6;
}

/* 实测层底部的构成清单：保存前最终核对 */
.measured-composition {
  margin-top: 10px;
  padding-top: 8px;
  border-top: 1px solid var(--pen-note-bd);
}

.measured-composition__hint {
  margin: 0 0 6px;
  color: var(--color-text-muted);
  font-size: var(--text-sm);
}

/* 口径只读展示：标签 + ⓘ，下方附注存量原文（未标注时） */
.method-readonly {
  display: flex;
  align-items: center;
  gap: 6px;
}

.method-raw {
  margin: 4px 0 0;
  color: var(--color-text-muted);
  font-size: var(--text-xs);
  line-height: 1.5;
  word-break: break-all;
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

.attachment-item {
  margin-bottom: 6px;
}

.attachment-hash {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-top: 2px;
  font-size: 11px;
  color: var(--color-text-muted);
}
</style>
