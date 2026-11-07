<script setup lang="ts">
/**
 * ==============================================================================
 * 【组件模块】：国标精确核算表单（Carbon Exact Calculator）
 * 【宿主】：views/enterprise/CarbonReportForm.vue 的 `exact`「精确核算」折叠组
 *   （per Phase 15 / D-15-13 第二步「再并」）
 * 【来源】：由 views/enterprise/CarbonFormulaCalculator.vue 的**表单能力**抽出。
 *   页面外壳（`PageHeader` / `StatStrip` / `PageHint` / `DataPanel` / 页面级 `el-tabs`）、
 *   四条统计卡（`resultStats`）、演示样本载入按钮（`loadPowerGenTemplate` /
 *   `loadPowerGridTemplate`）与 AI 政策问答抽屉（`askPolicyQa`）全部丢弃——
 *   AI 问答属 Phase 11 的 `AiAssistant`，不在填报页重复实现。
 * 【保留】：国标 25 参发电核算、9 参电网净电量核算、单据驱动推导行（CC/OF + 来源）、
 *   专业覆盖面板、灰渣反推碳氧化率助手（`openAshHelper`）。
 * 【对外契约】：
 *   props  = initialFuel / initialEnterpriseName / initialYear
 *   emits  = apply（载入 `emissionData` 载荷）/ change（父级实时摘要）
 * 【数据完整性】：**不写 localStorage、不调用 router**——计算结果同屏写回父级表单，
 *   跨页草稿键 `oaiss_prefilled_carbon_draft` 不再存在（判据 5）。
 * ==============================================================================
 *
 * ## 三个纯配置文件一行未改
 *
 * `config/fuelDocParams.ts` / `config/gbTable1.ts` / `config/carbonSourceHints.ts`
 * 是纯配置（映射表 + 国标表 1 + 出处文案），本组件直接消费（D-15-13）。
 * 严禁在此重写推导逻辑——两份实现正是本阶段要消灭的问题。
 */
import { onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import {
  calculateCoalOxidationRate,
  calculatePowerGeneration,
  calculatePowerGrid,
} from '../api/carbonFormula'
import { getProfile } from '../api/user'
import { getEnterpriseInfo } from '../api/enterprise'
import type { EnterpriseResponse, UserInfoResponse } from '../types'
import type {
  CoalOxidationRateRequest,
  PowerGenerationCalculationResponse,
  PowerGridCalculationResponse,
} from '../types/carbonFormula'
import TermTip from './TermTip.vue'
import { formatNumber } from '../utils/format'
import { toStandardCarbonContent, toStandardNcv } from '../utils/carbonUnit'
import {
  createEmptyFuelParams,
  fuelTableKey,
  isCoalCcReasonable,
  resolveFuelParams,
  type FuelDocParams,
} from '../config/fuelDocParams'

/** 五个煤种小节（界面前缀 → i18n 词条） */
const fuelSections = [
  { key: 'rawCoal' as const, labelKey: 'exactCalc.rawCoal' },
  { key: 'cleanedCoal' as const, labelKey: 'exactCalc.cleanedCoal' },
  { key: 'otherWashedCoal' as const, labelKey: 'exactCalc.otherWashedCoal' },
  { key: 'briquette' as const, labelKey: 'exactCalc.briquette' },
  { key: 'otherCoal' as const, labelKey: 'exactCalc.otherCoal' },
]

type FuelSectionKey = (typeof fuelSections)[number]['key']

const props = withDefaults(
  defineProps<{
    /** 父级实测层的化验单值；本组件据此同步五个煤种小节 */
    initialFuel?: Partial<Record<FuelSectionKey, FuelDocParams>> | null
    /** 父级已知企业名（企业档案只读层）；为空时组件自行两级回退加载 */
    initialEnterpriseName?: string
    /** 核算年度（父级 `formModel.periodYear`） */
    initialYear?: number | null
  }>(),
  { initialFuel: null, initialEnterpriseName: '', initialYear: null },
)

const emit = defineEmits<{
  (e: 'apply', payload: {
    emissionData: string
    totalEmission: number
    tab: 'powerGeneration' | 'powerGrid'
  }): void
  (e: 'change', payload: {
    tab: 'powerGeneration' | 'powerGrid'
    totalEmission: number | null
  }): void
}>()

const { t } = useI18n()

/**
 * 把「这个参数是什么」与「这个数从哪拿」合成一条提示。
 *
 * 界面上原本只有 glossary 的一句话解释（是什么），填报人仍然不知道该翻哪张单据。
 * 这里追加 carbonSource 词条回答「去哪拿」，不改变任何国标定义与参数口径。
 *
 * 注意：文案键在迁移时从 `carbonFormula.hintFromDoc` 改到 `exactCalc.hintFromDoc`——
 * 旧命名空间随计算器页面一起删除，保留半段命名空间只会让 i18n 目录变成两个来源。
 */
function hintWithSource(term: string): string {
  const what = t(`glossary.${term}`)
  const where = t(`carbonSource.${term === 'carbonOxidation' ? 'of' : term}`)
  const whatText = what.startsWith('glossary.') ? '' : what
  const whereText = where.startsWith('carbonSource.') ? '' : where
  if (whatText && whereText) return `${whatText} ${t('exactCalc.hintFromDoc', { hint: whereText })}`
  return whatText || whereText
}

const activeTab = ref<'powerGeneration' | 'powerGrid'>('powerGeneration')

/** 专业覆盖面板的展开状态（默认全部折叠，避免把专业参数推给普通用户） */
const overrideOpen = ref<Record<string, boolean>>({})

function toggleOverride(key: string): void {
  overrideOpen.value[key] = !overrideOpen.value[key]
}

/** 推导值展示：null 显示「—」而不是 0，避免误读成「算出来是 0」 */
function formatDerived(value: number | null | undefined, precision = 4): string {
  if (value === null || value === undefined || !Number.isFinite(value)) return '—'
  return String(Number(value.toFixed(precision)))
}

/** 推导来源的界面标签（不出现技术缩写） */
function derivedSourceLabel(source: string | undefined): string {
  switch (source) {
    case 'measured': return t('exactCalc.srcMeasured')
    case 'derived': return t('exactCalc.srcDerived')
    case 'table1': return t('exactCalc.srcTable1')
    case 'manual': return t('exactCalc.srcManual')
    case 'required': return t('exactCalc.srcRequired')
    default: return ''
  }
}

/**
 * 单个燃料的**单据驱动**表单状态。
 *
 *   fc            本月燃料消耗量 (t)          ← 台帐/过磅单
 *   carbonPercent 化验单元素碳含量 (%)        ← 化验单
 *   ncvMeasured   化验单低位发热量 (kJ/kg)    ← 化验单
 *   ashOf         灰渣反推碳氧化率（可选）     ← 灰渣化验
 *   ccManual      手工指定的 CC (tC/TJ)       ← 专业覆盖
 *   ofManual      手工指定的 OF (0~1)         ← 专业覆盖
 */
const pgForm = ref({
  rawCoal: createEmptyFuelParams(),
  cleanedCoal: createEmptyFuelParams(),
  otherWashedCoal: createEmptyFuelParams(),
  briquette: createEmptyFuelParams(),
  otherCoal: createEmptyFuelParams(),
  carbonateConsumed: null as number | null,
  desulfEmissionFactor: null as number | null,
  desulfConversionRate: null as number | null,
  /** 净购入电量 AD电 (MWh) —— 国标式第三项，属范围二 */
  purchasedElectricity: null as number | null,
  /** 区域电网年平均供电排放因子 EF电 (tCO2/MWh) */
  electricityEmissionFactor: null as number | null,
  reportingYear: new Date().getFullYear() as number | string,
  enterpriseName: '',
})
const pgLoading = ref(false)
const pgResult = ref<PowerGenerationCalculationResponse | null>(null)

/**
 * 电网表单（国标净电量式）。
 *
 * 公式：E = (上网 + 输入 − 输出 − 售电) × EF + SF6
 *
 * 旧线损模型（输配电量 × 线损率）在新口径下不参与计算，字段保留仅为兼容历史草稿，
 * 界面上不再让用户填写。
 */
const gridForm = ref({
  /** EL上网（MWh）—— 原「发电量」字段，语义已对齐国标 */
  generationVolume: null as number | null,
  /** EL输入（MWh） */
  importedElectricity: null as number | null,
  /** EL输出（MWh） */
  exportedElectricity: null as number | null,
  /** EL售电（MWh）—— 国标式第四项 */
  soldElectricity: null as number | null,
  /** EF电网 (tCO2/MWh) */
  gridEmissionFactor: null as number | null,
  /** SF6 四项 */
  recCapacity: null as number | null,
  recRecovery: null as number | null,
  repCapacity: null as number | null,
  repRecovery: null as number | null,
  reportingYear: new Date().getFullYear() as number | string,
  enterpriseName: '',
})
const gridLoading = ref(false)
const gridResult = ref<PowerGridCalculationResponse | null>(null)

function hasPowerGenerationInputs(): boolean {
  const f = pgForm.value
  const fuelHasValue = fuelSections.some(({ key }) => {
    const params = f[key]
    return [params.fc, params.carbonPercent, params.ncvMeasured, params.ccManual, params.ofManual]
      .some((value) => value !== null)
  })

  return fuelHasValue || [f.carbonateConsumed, f.desulfEmissionFactor, f.desulfConversionRate,
    f.purchasedElectricity, f.electricityEmissionFactor].some((value) => value !== null)
}

function hasPowerGridInputs(): boolean {
  const f = gridForm.value
  return [
    f.generationVolume,
    f.importedElectricity,
    f.exportedElectricity,
    f.soldElectricity,
    f.gridEmissionFactor,
    f.recCapacity,
    f.recRecovery,
    f.repCapacity,
    f.repRecovery,
  ].some((value) => value !== null)
}

function applyEnterpriseName(name: string) {
  if (!name) return
  pgForm.value.enterpriseName = name
  gridForm.value.enterpriseName = name
}

/**
 * 企业名两级回退（与迁移前一致）：企业档案 → 个人档案 company。
 *
 * 父级已给 `initialEnterpriseName` 时不再发请求——企业档案只读层已经查过一次，
 * 这里重复请求只会让打开填报弹窗时多两个并发请求。
 */
async function loadEnterpriseName() {
  try {
    const enterprise: EnterpriseResponse = await getEnterpriseInfo()
    const enterpriseName = String(enterprise.enterpriseName || '')
    if (enterpriseName) {
      applyEnterpriseName(enterpriseName)
      return
    }
  } catch {
    // Fall back to a weaker profile-based guess only if enterprise info is unavailable.
  }

  try {
    const profile: UserInfoResponse = await getProfile()
    const enterpriseName = String(profile.company || '')
    if (enterpriseName) applyEnterpriseName(enterpriseName)
  } catch {
    // Keep manual entry available if both prefill sources are unavailable.
  }
}

/**
 * 计算结果 → `emissionData` 载荷（键名逐字对齐后端 `EmissionDataMapper`）。
 *
 * ⚠️ scope 归属必须与核算口径一致，否则库里 `totalEmission` 与 `scope1+scope2+scope3`
 * 会永久对不上（分解数据失真，影响配额/评级口径）：
 *   - 发电：燃烧→scope1、**净购入电力→scope2**、脱硫→desulf（过程排放，不属三范围）
 *   - 电网：外购电→scope2、线损→transmissionLoss（过程排放）、SF6→sf6（过程排放），scope1 = 0
 *
 * 历史版本发电侧写死 `scope2: 0`：在总量只算「燃烧+脱硫」时自洽，
 * 补上净购入电力后若不改这里，净购电会进 total 却进不了 scope2。
 *
 * 电网侧 `transmissionLoss` 的键名**不得改**：存量报告都这么存，
 * 改键会让存量报告的构成清单与新报告口径分裂（语义由 i18n 文案改写说明）。
 */
function buildEmissionPayload(type: 'powerGeneration' | 'powerGrid'): {
  emissionData: string
  totalEmission: number
} | null {
  if (type === 'powerGeneration') {
    const res = pgResult.value
    if (!res) return null
    const total = Number(res.totalEmission) || 0
    return {
      totalEmission: total,
      emissionData: JSON.stringify({
        scope1: Number(res.combustionEmission) || 0,
        scope2: Number(res.purchasedElectricityEmission) || 0,
        desulf: Number(res.desulfurizationEmission) || 0,
        totalEmission: total,
      }, null, 2),
    }
  }

  const res = gridResult.value
  if (!res) return null
  const total = Number(res.totalEmission) || 0
  return {
    totalEmission: total,
    emissionData: JSON.stringify({
      scope1: 0,
      scope2: Number(res.importedEmission) || 0,
      transmissionLoss: Number(res.transmissionLossEmission) || 0,
      sf6: Number(res.sf6Emission) || 0,
      totalEmission: total,
    }, null, 2),
  }
}

/** 计算结果同屏写回父级表单：**不写 localStorage、不跳路由** */
function applyToForm(type: 'powerGeneration' | 'powerGrid') {
  const payload = buildEmissionPayload(type)
  if (!payload) return
  emit('apply', { ...payload, tab: type })
  emit('change', { tab: type, totalEmission: payload.totalEmission })
}

const onCalculatePowerGeneration = async () => {
  if (!hasPowerGenerationInputs()) {
    ElMessage.warning(t('exactCalc.incompleteForm'))
    return
  }

  try {
    pgLoading.value = true
    const f = pgForm.value
    // 单据值 → 国标参数：推导在这里完成，后端契约与公式完全不变。
    // 5 个煤炭小节全部映射到表 1 的「燃煤」行——国标表 1 只有一行「燃煤」，
    // 而燃料油/其他煤气是**完全不同的燃料**，套用它们的 NCV/CC 会静默算出错误排放量。
    const rRaw = resolveFuelParams(fuelTableKey('rawCoal'), f.rawCoal)
    const rCleaned = resolveFuelParams(fuelTableKey('cleanedCoal'), f.cleanedCoal)
    const rOtherWashed = resolveFuelParams(fuelTableKey('otherWashedCoal'), f.otherWashedCoal)
    const rBriquette = resolveFuelParams(fuelTableKey('briquette'), f.briquette)
    const rOtherCoal = resolveFuelParams(fuelTableKey('otherCoal'), f.otherCoal)

    const payload = {
      rawCoalFc: f.rawCoal.fc,
      rawCoalNcv: rRaw.ncv,
      rawCoalCc: rRaw.cc,
      rawCoalOf: rRaw.of,
      cleanedCoalFc: f.cleanedCoal.fc,
      cleanedCoalNcv: rCleaned.ncv,
      cleanedCoalCc: rCleaned.cc,
      cleanedCoalOf: rCleaned.of,
      otherWashedCoalFc: f.otherWashedCoal.fc,
      otherWashedCoalNcv: rOtherWashed.ncv,
      otherWashedCoalCc: rOtherWashed.cc,
      otherWashedCoalOf: rOtherWashed.of,
      briquetteFc: f.briquette.fc,
      briquetteNcv: rBriquette.ncv,
      briquetteCc: rBriquette.cc,
      briquetteOf: rBriquette.of,
      otherCoalFc: f.otherCoal.fc,
      otherCoalNcv: rOtherCoal.ncv,
      otherCoalCc: rOtherCoal.cc,
      otherCoalOf: rOtherCoal.of,
      carbonateConsumed: f.carbonateConsumed,
      desulfEmissionFactor: f.desulfEmissionFactor,
      desulfConversionRate: f.desulfConversionRate,
      purchasedElectricity: f.purchasedElectricity,
      electricityEmissionFactor: f.electricityEmissionFactor,
      reportingYear: typeof f.reportingYear === 'string'
        ? parseInt(f.reportingYear, 10)
        : f.reportingYear,
      enterpriseName: f.enterpriseName,
    }
    const res = await calculatePowerGeneration(payload)
    pgResult.value = res
    ElMessage.success(t('exactCalc.calcSuccess'))
    // 计算即写回：用户不必再找一个「带入表单」按钮
    applyToForm('powerGeneration')
  } catch {
    ElMessage.error(t('exactCalc.calcFailed'))
  } finally {
    pgLoading.value = false
  }
}

const onCalculatePowerGrid = async () => {
  if (!hasPowerGridInputs()) {
    ElMessage.warning(t('exactCalc.incompleteForm'))
    return
  }

  try {
    gridLoading.value = true
    const payload = {
      ...gridForm.value,
      gridEmissionFactor: gridForm.value.gridEmissionFactor ?? 0,
      reportingYear: typeof gridForm.value.reportingYear === 'string'
        ? parseInt(gridForm.value.reportingYear, 10)
        : gridForm.value.reportingYear,
    }
    const res = await calculatePowerGrid(payload)
    gridResult.value = res
    ElMessage.success(t('exactCalc.calcSuccess'))
    applyToForm('powerGrid')
  } catch {
    ElMessage.error(t('exactCalc.calcFailed'))
  } finally {
    gridLoading.value = false
  }
}

/* ==================== 灰渣反推助手（保留） ==================== */

const ashHelperVisible = ref(false)
const ashHelperTargetKey = ref<FuelSectionKey>('rawCoal')
const ashHelperLoading = ref(false)
const ashForm = ref({
  slagWeight: null as number | null,
  slagCarbonContent: 0.02,
  flyAshWeight: null as number | null,
  flyAshCarbonContent: 0.03,
  dustRemovalEfficiency: 0.99,
  coalConsumption: null as number | null,
  netCalorificValue: null as number | null,
  carbonContent: null as number | null,
})

/**
 * 打开「实测反推碳氧化率」弹窗。
 *
 * ⚠️ 单位陷阱（已发生过的真实故障）：
 * 计算器样本数据 `rawCoal.ncv=20.908` 是 **GJ/t** 口径、`cc=0.0263` 是 **tC/GJ** 口径，
 * 而 `POST /carbon/calculate/power-generation/oxidation-rate` 的 DTO 要的是
 * **kJ/kg** 与 **tC/TJ**（国标口径）。直接把 20.908 传进去会让分母小 1000² 倍，
 * 反推比值爆到 9×10³，`OF = 1 - 比值` 变成大负数并被后端钳制成 **0** ——
 * 用户点一次「实测反推」，碳氧化率就变成 0，燃烧排放归零。
 *
 * 归一逻辑集中在 `utils/carbonUnit.ts`（有单测覆盖量级判据与空值回退）。
 */
function openAshHelper(sectionKey: FuelSectionKey) {
  ashHelperTargetKey.value = sectionKey
  const fuel = pgForm.value[sectionKey] ?? createEmptyFuelParams()
  ashForm.value.coalConsumption = fuel.fc || 10000
  // 灰渣反推需要 kJ/kg 与 tC/TJ 两个国标口径输入。
  // 单据驱动下这两项可能是「用户填的化验单值」或「表 1 推荐值」，优先取化验单值。
  const resolved = resolveFuelParams(fuelTableKey(sectionKey), fuel)
  ashForm.value.netCalorificValue = toStandardNcv(resolved.ncv ?? fuel.ncvMeasured, 20000)
  ashForm.value.carbonContent = toStandardCarbonContent(resolved.cc ?? fuel.ccManual, 26.3)
  ashForm.value.slagWeight = 800
  ashForm.value.slagCarbonContent = 0.02
  ashForm.value.flyAshWeight = 1200
  ashForm.value.flyAshCarbonContent = 0.03
  ashForm.value.dustRemovalEfficiency = 0.99
  ashHelperVisible.value = true
}

async function onApplyAshHelper() {
  const f = ashForm.value
  if (!f.slagWeight || !f.flyAshWeight || !f.coalConsumption || !f.netCalorificValue || !f.carbonContent) {
    ElMessage.warning(t('exactCalc.incompleteForm'))
    return
  }

  try {
    ashHelperLoading.value = true
    const payload: CoalOxidationRateRequest = {
      slagWeight: f.slagWeight,
      slagCarbonContent: f.slagCarbonContent,
      flyAshWeight: f.flyAshWeight,
      flyAshCarbonContent: f.flyAshCarbonContent,
      dustRemovalEfficiency: f.dustRemovalEfficiency || 1.0,
      coalConsumption: f.coalConsumption,
      netCalorificValue: f.netCalorificValue,
      carbonContent: f.carbonContent,
    }
    const rate = await calculateCoalOxidationRate(payload)
    const target = pgForm.value[ashHelperTargetKey.value]
    if (target) target.ashOf = Number(rate)
    ElMessage.success(t('exactCalc.calcAshSuccess', { rate }))
    ashHelperVisible.value = false
  } catch {
    ElMessage.error(t('exactCalc.calcFailed'))
  } finally {
    ashHelperLoading.value = false
  }
}

/**
 * 本地即时预估（仅用于界面反馈，权威结果以后端为准）。
 *
 * 走的是与后端一致的国标式：FC × NCV(kJ/kg) × 10⁻⁶ × CC(tC/TJ) × OF × 44/12。
 * 单据驱动下 NCV/CC/OF 可能来自推导，因此先 resolveFuelParams 取到实际生效值。
 */
function getEstimatedFuelEmission(key: FuelSectionKey) {
  const p = pgForm.value[key]
  const r = resolveFuelParams(fuelTableKey(key), p)
  if (p.fc && r.ncv && r.cc && r.of) {
    const val = p.fc * r.ncv * 1e-6 * r.cc * r.of * (44 / 12)
    return Number(val.toFixed(2))
  }
  return null
}

/* ==================== 与父级实测层联动 ==================== */

/**
 * 上次从父级同步进来的值。
 *
 * 用于区分「组内值仍是父级给的」与「用户已在组内手工改过」：
 *   - 组内值 === 上次同步值 → 用户没动，跟随父级更新
 *   - 组内值 ≠ 上次同步值 → 用户已接管，父级更新不得覆盖（同屏两处不同数字更糟）
 */
type SyncedFuelFields = { fc: number | null; carbonPercent: number | null; ncvMeasured: number | null }
const parentSynced = ref<Record<string, SyncedFuelFields>>({})

function syncFromInitialFuel(next: Partial<Record<FuelSectionKey, FuelDocParams>> | null) {
  if (!next) return
  for (const { key } of fuelSections) {
    const src = next[key]
    if (!src) continue
    const target = pgForm.value[key]
    const prev: SyncedFuelFields = parentSynced.value[key]
      ?? { fc: null, carbonPercent: null, ncvMeasured: null }

    const fields = [
      ['fc', src.fc],
      ['carbonPercent', src.carbonPercent],
      ['ncvMeasured', src.ncvMeasured],
    ] as const

    for (const [field, incoming] of fields) {
      if (incoming === null || incoming === undefined) continue
      if (target[field] !== null && target[field] !== prev[field]) continue
      target[field] = incoming
      prev[field] = incoming
    }
    parentSynced.value = { ...parentSynced.value, [key]: prev }
  }
}

watch(
  () => props.initialFuel,
  (next) => syncFromInitialFuel(next ?? null),
  { deep: true, immediate: true },
)

/** 父级核算年度晚到（弹窗打开时 periodYear 可能仍为空）也要跟上 */
watch(
  () => props.initialYear,
  (year) => {
    if (year == null) return
    pgForm.value.reportingYear = year
    gridForm.value.reportingYear = year
  },
  { immediate: true },
)

watch(
  () => props.initialEnterpriseName,
  (name) => applyEnterpriseName(name || ''),
  { immediate: true },
)

onMounted(() => {
  // 父级已从企业档案只读层拿到企业名时不再请求（避免同一次打开发两遍）
  if (!props.initialEnterpriseName) void loadEnterpriseName()
})

defineExpose({
  // 表单状态（测试断言状态而非数 DOM）
  pgForm,
  gridForm,
  ashForm,
  ashHelperVisible,
  ashHelperTargetKey,
  activeTab,
  pgResult,
  gridResult,
  pgLoading,
  gridLoading,
  overrideOpen,
  // 动作
  toggleOverride,
  openAshHelper,
  onApplyAshHelper,
  onCalculatePowerGeneration,
  onCalculatePowerGrid,
  applyToForm,
  buildEmissionPayload,
  hasPowerGenerationInputs,
  hasPowerGridInputs,
  getEstimatedFuelEmission,
  formatDerived,
  derivedSourceLabel,
  hintWithSource,
  loadEnterpriseName,
  syncFromInitialFuel,
})
</script>

<template>
  <!-- 组件根节点：没有页面外壳（无 PageHeader / StatStrip / PageHint / DataPanel） -->
  <div class="exact-calc" data-testid="carbon-exact-calc">
    <el-tabs v-model="activeTab" class="exact-tabs">
      <el-tab-pane :label="t('exactCalc.tabPowerGeneration')" name="powerGeneration">
        <el-form label-width="160px" class="exact-form" data-testid="exact-form-powerGeneration">
          <el-row :gutter="20">
            <el-col :span="12">
              <el-form-item :label="t('exactCalc.reportingYear')">
                <el-date-picker
                  v-model="pgForm.reportingYear"
                  type="year"
                  value-format="YYYY"
                  :placeholder="t('exactCalc.selectYear')"
                  style="width: 100%"
                />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item :label="t('exactCalc.enterpriseName')">
                <el-input v-model="pgForm.enterpriseName" :placeholder="t('exactCalc.enterEnterpriseName')" />
              </el-form-item>
            </el-col>
          </el-row>

          <!-- 五煤种分组：国标表 1 只有一行「燃煤」，五小节共用同一映射 -->
          <el-collapse class="exact-fuels">
            <el-collapse-item
              v-for="section in fuelSections"
              :key="section.key"
              :name="section.key"
              :data-testid="`exact-fuel-${section.key}`"
            >
              <template #title>
                <span class="fuel-title">{{ t(section.labelKey) }}</span>
                <el-tag
                  v-if="getEstimatedFuelEmission(section.key)"
                  size="small"
                  type="success"
                  class="fuel-estimate"
                >
                  {{ t('exactCalc.estimateTag', { value: getEstimatedFuelEmission(section.key) }) }}
                </el-tag>
              </template>
              <p class="section-tip">{{ t('exactCalc.fillTip') }}</p>
              <!-- 单据驱动：只问化验单/台帐上真实印着的数，不出现 NCV/CC/OF 术语 -->
              <!-- label 必须置顶：三列布局每列仅约 222px，外层 label-width=160px
                   会把输入框压到 42px（实测内部可编辑区仅 12px），用户看不到自己填的数字（GUI-01）。 -->
              <el-row :gutter="20" class="fuel-row">
                <el-col :span="8">
                  <el-form-item label-position="top">
                    <template #label>
                      <span>{{ t('exactCalc.docFc') }}<TermTip term="fc" :text="hintWithSource('fc')" /></span>
                    </template>
                    <el-input-number
                      v-model="pgForm[section.key].fc"
                      :min="0"
                      :precision="4"
                      :controls="false"
                      :placeholder="t('exactCalc.fcUnit')"
                      style="width: 100%"
                      :data-testid="`exact-${section.key}-fc`"
                    />
                  </el-form-item>
                </el-col>
                <el-col :span="8">
                  <el-form-item label-position="top">
                    <template #label>
                      <span>{{ t('exactCalc.docCarbonPercent') }}<TermTip term="cc" :text="hintWithSource('cc')" /></span>
                    </template>
                    <el-input-number
                      v-model="pgForm[section.key].carbonPercent"
                      :min="0"
                      :max="100"
                      :precision="2"
                      :controls="false"
                      :placeholder="t('exactCalc.docCarbonPercentUnit')"
                      style="width: 100%"
                      :data-testid="`exact-${section.key}-carbon`"
                    />
                  </el-form-item>
                </el-col>
                <el-col :span="8">
                  <el-form-item label-position="top">
                    <template #label>
                      <span>{{ t('exactCalc.docNcv') }}<TermTip term="ncv" :text="hintWithSource('ncv')" /></span>
                    </template>
                    <el-input-number
                      v-model="pgForm[section.key].ncvMeasured"
                      :min="0"
                      :precision="2"
                      :controls="false"
                      :placeholder="t('exactCalc.ncvUnit')"
                      style="width: 100%"
                      :data-testid="`exact-${section.key}-ncv`"
                    />
                  </el-form-item>
                </el-col>
              </el-row>

              <!-- 系统推导结果：只读展示，附推导轨迹；专业用户可展开覆盖 -->
              <div class="derived-row" :data-testid="`exact-derived-${section.key}`">
                <span class="derived-row__label">{{ t('exactCalc.derivedTitle') }}</span>
                <span class="derived-row__item">
                  {{ t('exactCalc.derivedCc') }}:
                  <strong>{{ formatDerived(resolveFuelParams(fuelTableKey(section.key), pgForm[section.key]).cc, 4) }}</strong>
                  <em class="derived-row__src">{{ derivedSourceLabel(resolveFuelParams(fuelTableKey(section.key), pgForm[section.key]).sources.cc) }}</em>
                </span>
                <span class="derived-row__item">
                  {{ t('exactCalc.derivedOf') }}:
                  <strong>{{ formatDerived(resolveFuelParams(fuelTableKey(section.key), pgForm[section.key]).of, 4) }}</strong>
                  <em class="derived-row__src">{{ derivedSourceLabel(resolveFuelParams(fuelTableKey(section.key), pgForm[section.key]).sources.of) }}</em>
                </span>
                <el-button type="primary" link size="small" @click="toggleOverride(section.key)">
                  {{ t('exactCalc.overrideToggle') }}
                </el-button>
              </div>

              <p
                v-if="resolveFuelParams(fuelTableKey(section.key), pgForm[section.key]).derivedCc !== null
                  && !isCoalCcReasonable(fuelTableKey(section.key), resolveFuelParams(fuelTableKey(section.key), pgForm[section.key]).derivedCc)"
                class="derived-warn"
              >
                {{ t('exactCalc.derivedCcOutOfRange') }}
              </p>

              <!-- 专业覆盖面板：默认折叠 -->
              <el-collapse v-if="overrideOpen[section.key]" class="override-panel">
                <el-collapse-item :title="t('exactCalc.overrideTitle')" name="o">
                  <el-row :gutter="20">
                    <el-col :span="12">
                      <el-form-item :label="t('exactCalc.overrideCc')">
                        <el-input-number
                          v-model="pgForm[section.key].ccManual"
                          :min="0"
                          :precision="6"
                          :controls="false"
                          :placeholder="t('exactCalc.ccUnit')"
                          style="width: 100%"
                        />
                      </el-form-item>
                    </el-col>
                    <el-col :span="12">
                      <el-form-item :label="t('exactCalc.overrideOf')">
                        <div class="of-row">
                          <el-input-number
                            v-model="pgForm[section.key].ofManual"
                            :min="0"
                            :max="1"
                            :precision="4"
                            :step="0.01"
                            :controls="false"
                            :placeholder="t('exactCalc.ofUnit')"
                            style="flex: 1"
                          />
                          <el-button
                            type="primary"
                            link
                            :data-testid="`exact-ash-open-${section.key}`"
                            @click="openAshHelper(section.key)"
                          >{{ t('exactCalc.calcAshOf') }}</el-button>
                        </div>
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <p class="override-note">{{ t('exactCalc.overrideNote') }}</p>
                </el-collapse-item>
              </el-collapse>
            </el-collapse-item>
          </el-collapse>

          <div class="desulf-block">
            <div class="desulf-block__title">{{ t('exactCalc.desulfurization') }}</div>
            <el-row :gutter="20">
              <el-col :span="8">
                <el-form-item>
                  <template #label>
                    <span>{{ t('exactCalc.carbonateConsumed') }}<TermTip term="carbonateConsumed" :text="hintWithSource('carbonateConsumed')" /></span>
                  </template>
                  <el-input-number
                    v-model="pgForm.carbonateConsumed"
                    :min="0"
                    :precision="4"
                    :controls="false"
                    :placeholder="t('exactCalc.carbonateConsumedUnit')"
                    style="width: 100%"
                  />
                </el-form-item>
              </el-col>
              <el-col :span="8">
                <el-form-item>
                  <template #label>
                    <span>{{ t('exactCalc.desulfEmissionFactor') }}<TermTip term="desulfEmissionFactor" :text="hintWithSource('desulfEmissionFactor')" /></span>
                  </template>
                  <el-input-number
                    v-model="pgForm.desulfEmissionFactor"
                    :min="0"
                    :precision="6"
                    :controls="false"
                    :placeholder="t('exactCalc.desulfEmissionFactorUnit')"
                    style="width: 100%"
                  />
                </el-form-item>
              </el-col>
              <el-col :span="8">
                <el-form-item>
                  <template #label>
                    <span>{{ t('exactCalc.desulfConversionRate') }}<TermTip term="desulfConversionRate" :text="hintWithSource('desulfConversionRate')" /></span>
                  </template>
                  <el-input-number
                    v-model="pgForm.desulfConversionRate"
                    :min="0"
                    :max="1"
                    :precision="4"
                    :step="0.01"
                    :controls="false"
                    :placeholder="t('exactCalc.desulfConversionRateUnit')"
                    style="width: 100%"
                  />
                </el-form-item>
              </el-col>
            </el-row>

            <!-- 净购入电力（国标式第三项，属范围二间接排放） -->
            <div class="fuel-section" data-testid="exact-pg-net-purchase">
              <div class="fuel-section__title">{{ t('exactCalc.netPurchaseTitle') }}</div>
              <el-row :gutter="12">
                <el-col :span="8">
                  <el-form-item>
                    <template #label>
                      <span>{{ t('exactCalc.purchasedElectricity') }}<TermTip term="purchasedElectricity" :text="hintWithSource('purchasedElectricity')" /></span>
                    </template>
                    <el-input-number
                      v-model="pgForm.purchasedElectricity"
                      :min="0"
                      :precision="4"
                      :controls="false"
                      :placeholder="t('exactCalc.purchasedElectricityUnit')"
                      style="width: 100%"
                    />
                  </el-form-item>
                </el-col>
                <el-col :span="8">
                  <el-form-item>
                    <template #label>
                      <span>{{ t('exactCalc.electricityEmissionFactor') }}<TermTip term="electricityEmissionFactor" :text="hintWithSource('electricityEmissionFactor')" /></span>
                    </template>
                    <el-input-number
                      v-model="pgForm.electricityEmissionFactor"
                      :min="0"
                      :precision="6"
                      :controls="false"
                      :placeholder="t('exactCalc.electricityEmissionFactorUnit')"
                      style="width: 100%"
                    />
                  </el-form-item>
                </el-col>
              </el-row>
              <p class="fuel-section__hint">{{ t('exactCalc.netPurchaseHint') }}</p>
            </div>
          </div>

          <div class="calc-action">
            <el-button
              class="exact-calc-pg"
              type="primary"
              :loading="pgLoading"
              data-testid="exact-calc-powerGeneration"
              @click="onCalculatePowerGeneration"
            >{{ t('exactCalc.applyToForm') }}</el-button>
          </div>

          <p v-if="pgResult" class="exact-result" data-testid="exact-result-powerGeneration">
            {{ t('exactCalc.applied', { total: formatNumber(pgResult.totalEmission) }) }}
          </p>
        </el-form>
      </el-tab-pane>

      <el-tab-pane :label="t('exactCalc.tabPowerGrid')" name="powerGrid">
        <el-form label-width="180px" class="exact-form" data-testid="exact-form-powerGrid">
          <el-row :gutter="20">
            <el-col :span="12">
              <el-form-item :label="t('exactCalc.reportingYear')">
                <el-date-picker
                  v-model="gridForm.reportingYear"
                  type="year"
                  value-format="YYYY"
                  :placeholder="t('exactCalc.selectYear')"
                  style="width: 100%"
                />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item :label="t('exactCalc.enterpriseName')">
                <el-input v-model="gridForm.enterpriseName" :placeholder="t('exactCalc.enterEnterpriseName')" />
              </el-form-item>
            </el-col>
          </el-row>

          <!-- 国标净电量式：E = (上网 + 输入 − 输出 − 售电) × EF + SF6 -->
          <p class="section-tip">{{ t('exactCalc.gridNetFormulaTip') }}</p>

          <el-row :gutter="20">
            <el-col :span="12">
              <el-form-item>
                <template #label>
                  <span>{{ t('exactCalc.gridEmissionFactor') }}<TermTip term="gridEmissionFactor" :text="hintWithSource('gridEmissionFactor')" /></span>
                </template>
                <el-input-number
                  v-model="gridForm.gridEmissionFactor"
                  :min="0"
                  :precision="6"
                  :controls="false"
                  :placeholder="t('exactCalc.gridEmissionFactorUnit')"
                  style="width: 100%"
                />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item>
                <template #label>
                  <span>{{ t('exactCalc.generationVolume') }}<TermTip term="generationVolume" :text="hintWithSource('generationVolume')" /></span>
                </template>
                <el-input-number
                  v-model="gridForm.generationVolume"
                  :min="0"
                  :precision="4"
                  :controls="false"
                  :placeholder="t('exactCalc.generationVolumeUnit')"
                  style="width: 100%"
                  data-testid="exact-grid-generation"
                />
              </el-form-item>
            </el-col>
          </el-row>
          <el-row :gutter="20">
            <el-col :span="12">
              <el-form-item>
                <template #label>
                  <span>{{ t('exactCalc.importedElectricity') }}<TermTip term="importedElectricity" :text="hintWithSource('importedElectricity')" /></span>
                </template>
                <el-input-number
                  v-model="gridForm.importedElectricity"
                  :min="0"
                  :precision="4"
                  :controls="false"
                  :placeholder="t('exactCalc.importedElectricityUnit')"
                  style="width: 100%"
                />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item>
                <template #label>
                  <span>{{ t('exactCalc.exportedElectricity') }}<TermTip term="exportedElectricity" :text="hintWithSource('exportedElectricity')" /></span>
                </template>
                <el-input-number
                  v-model="gridForm.exportedElectricity"
                  :min="0"
                  :precision="4"
                  :controls="false"
                  :placeholder="t('exactCalc.exportedElectricityUnit')"
                  style="width: 100%"
                />
              </el-form-item>
            </el-col>
          </el-row>
          <el-row :gutter="20">
            <el-col :span="12">
              <el-form-item>
                <template #label>
                  <span>{{ t('exactCalc.soldElectricity') }}<TermTip term="soldElectricity" :text="hintWithSource('soldElectricity')" /></span>
                </template>
                <el-input-number
                  v-model="gridForm.soldElectricity"
                  :min="0"
                  :precision="4"
                  :controls="false"
                  :placeholder="t('exactCalc.soldElectricityUnit')"
                  style="width: 100%"
                />
              </el-form-item>
            </el-col>
          </el-row>

          <!-- SF6 绝缘设备泄漏：国标式独立项 -->
          <div class="fuel-section" data-testid="exact-grid-sf6">
            <div class="fuel-section__title">{{ t('exactCalc.sf6Title') }}</div>
            <el-row :gutter="20">
              <el-col :span="12">
                <el-form-item :label="t('exactCalc.recCapacity')">
                  <el-input-number v-model="gridForm.recCapacity" :min="0" :precision="2" :controls="false" :placeholder="t('exactCalc.sf6CapacityUnit')" style="width: 100%" />
                </el-form-item>
              </el-col>
              <el-col :span="12">
                <el-form-item :label="t('exactCalc.recRecovery')">
                  <el-input-number v-model="gridForm.recRecovery" :min="0" :precision="2" :controls="false" :placeholder="t('exactCalc.sf6CapacityUnit')" style="width: 100%" />
                </el-form-item>
              </el-col>
            </el-row>
            <el-row :gutter="20">
              <el-col :span="12">
                <el-form-item :label="t('exactCalc.repCapacity')">
                  <el-input-number v-model="gridForm.repCapacity" :min="0" :precision="2" :controls="false" :placeholder="t('exactCalc.sf6CapacityUnit')" style="width: 100%" />
                </el-form-item>
              </el-col>
              <el-col :span="12">
                <el-form-item :label="t('exactCalc.repRecovery')">
                  <el-input-number v-model="gridForm.repRecovery" :min="0" :precision="2" :controls="false" :placeholder="t('exactCalc.sf6CapacityUnit')" style="width: 100%" />
                </el-form-item>
              </el-col>
            </el-row>
            <p class="fuel-section__hint">{{ t('exactCalc.sf6Hint') }}</p>
          </div>

          <div class="calc-action">
            <el-button
              class="exact-calc-grid"
              type="primary"
              :loading="gridLoading"
              data-testid="exact-calc-powerGrid"
              @click="onCalculatePowerGrid"
            >{{ t('exactCalc.applyToForm') }}</el-button>
          </div>

          <p v-if="gridResult" class="exact-result" data-testid="exact-result-powerGrid">
            {{ t('exactCalc.applied', { total: formatNumber(gridResult.totalEmission) }) }}
          </p>
        </el-form>
      </el-tab-pane>
    </el-tabs>

    <!-- 实测碳氧化率反推助手对话框（保留：DL-15-13 明确不可丢） -->
    <el-dialog v-model="ashHelperVisible" :title="t('exactCalc.ashHelperTitle')" width="600px" destroy-on-close>
      <el-form :model="ashForm" label-width="180px" data-testid="exact-ash-helper">
        <el-form-item :label="t('exactCalc.slagWeight')" required>
          <el-input-number v-model="ashForm.slagWeight" :min="0" :precision="2" style="width: 100%" data-testid="exact-ash-slag-weight" />
        </el-form-item>
        <el-form-item :label="t('exactCalc.slagCarbonContent')" required>
          <el-input-number v-model="ashForm.slagCarbonContent" :min="0" :max="1" :step="0.005" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item :label="t('exactCalc.flyAshWeight')" required>
          <el-input-number v-model="ashForm.flyAshWeight" :min="0" :precision="2" style="width: 100%" data-testid="exact-ash-fly-ash-weight" />
        </el-form-item>
        <el-form-item :label="t('exactCalc.flyAshCarbonContent')" required>
          <el-input-number v-model="ashForm.flyAshCarbonContent" :min="0" :max="1" :step="0.005" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item>
          <template #label>
            <span>{{ t('exactCalc.dustRemovalEfficiency') }}<TermTip term="dustRemovalEfficiency" :text="hintWithSource('dustRemovalEfficiency')" /></span>
          </template>
          <el-input-number v-model="ashForm.dustRemovalEfficiency" :min="0.01" :max="1" :step="0.01" :precision="4" style="width: 100%" />
        </el-form-item>
        <el-form-item>
          <template #label>
            <span>{{ t('exactCalc.docFc') }}<TermTip term="fc" :text="hintWithSource('fc')" /></span>
          </template>
          <el-input-number v-model="ashForm.coalConsumption" :min="0.01" :precision="2" style="width: 100%" data-testid="exact-ash-coal-consumption" />
        </el-form-item>
        <el-form-item>
          <template #label>
            <span>{{ t('exactCalc.docNcv') }}<TermTip term="ncv" :text="hintWithSource('ncv')" /></span>
          </template>
          <el-input-number v-model="ashForm.netCalorificValue" :min="0.01" :precision="2" style="width: 100%" data-testid="exact-ash-ncv" />
        </el-form-item>
        <el-form-item>
          <template #label>
            <span>{{ t('exactCalc.overrideCc') }}<TermTip term="cc" :text="hintWithSource('cc')" /></span>
          </template>
          <el-input-number v-model="ashForm.carbonContent" :min="0.0001" :precision="4" style="width: 100%" data-testid="exact-ash-carbon-content" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="ashHelperVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button
          class="exact-ash-confirm"
          type="primary"
          :loading="ashHelperLoading"
          data-testid="exact-ash-confirm"
          @click="onApplyAshHelper"
        >{{ t('exactCalc.applyOxidationRate') }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
/* 只保留与本组件相关的片段；页面级类（.formula-page / .formula-tabs / .panel-pad /
   .template-note）不搬。令牌一律走 var(--pen-*)，不出现裸 hex。 */
.exact-calc {
  display: flex;
  flex-direction: column;
}

.exact-tabs {
  margin-bottom: calc(var(--space-2) * -1);
}

.exact-form {
  max-width: 900px;
}

.fuel-title {
  font-weight: 500;
}

.fuel-estimate {
  margin-left: var(--space-3);
}

.section-tip {
  margin: 0 0 var(--space-3);
  padding: var(--space-2) var(--space-3);
  border: 1px solid var(--pen-note-bd);
  border-radius: var(--radius-card);
  background: var(--pen-note-bg);
  color: var(--pen-muted);
  font-size: var(--fs-sub);
  line-height: 1.7;
}

.derived-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-3);
  padding: var(--space-2) var(--space-3);
  margin-bottom: var(--space-3);
  background: var(--pen-sunken);
  border-radius: var(--radius-sm, 4px);
  font-size: 12px;
}

.derived-row__label {
  color: var(--pen-ink-2, var(--pen-ink));
  font-weight: 500;
}

.derived-row__item strong {
  font-weight: 600;
  margin: 0 2px;
}

.derived-row__src {
  color: var(--pen-ink-3, var(--pen-ink));
  font-style: normal;
  font-size: 11px;
}

/* 与项目既有提示条约定一致（PageHint / pen-theme 的 .note）：
   四边 1px 细边 + 浅底，不用侧边色条——那是 AI 生成 UI 的典型特征。 */
.derived-warn {
  margin: 0 0 var(--space-3);
  padding: var(--space-2) var(--space-3);
  font-size: 12px;
  line-height: 1.5;
  color: var(--pen-pill-warn-ink);
  background: var(--pen-pill-warn-bg);
  border: 1px solid var(--pen-pill-warn-bd);
  border-radius: var(--radius-sm, 4px);
}

.override-panel {
  margin-bottom: var(--space-3);
}

.override-note {
  margin: 0;
  font-size: 12px;
  color: var(--pen-ink-2, var(--pen-ink));
  line-height: 1.5;
}

.of-row {
  display: flex;
  gap: var(--space-2);
  width: 100%;
}

.desulf-block {
  margin-top: var(--space-4);
  padding: var(--space-3) var(--space-4) var(--space-1);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  background: var(--pen-sunken);
}

.desulf-block__title {
  margin-bottom: var(--space-3);
  font-size: var(--fs-caption);
  font-weight: 500;
  color: var(--pen-muted);
}

.fuel-section {
  margin-top: var(--space-3);
}

.fuel-section__title {
  margin-bottom: var(--space-2);
  font-size: var(--fs-caption);
  font-weight: 500;
  color: var(--pen-muted);
}

.fuel-section__hint {
  margin: var(--space-1) 0 0;
  color: var(--pen-faint);
  font-size: 12px;
  line-height: 1.6;
}

.calc-action {
  margin-top: var(--space-4);
}

.exact-result {
  margin: var(--space-2) 0 0;
  color: var(--pen-ink-2, var(--pen-ink));
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

@media (max-width: 768px) {
  .exact-form {
    max-width: 100%;
  }
}
</style>
