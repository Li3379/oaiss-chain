<script setup lang="ts">
/**
 * AI 智囊面板（跨角色复用）。
 *
 * 为什么是组件而不是页面的一部分：11-04 要在宿主页（碳报告详情 / 交易详情 / 拍卖挂单 /
 * 碳中和项目 / 成交审核 / 企业档案）以抽屉形式挂载同一套能力，复制一份必然走样。
 *
 * 能力列表的唯一来源是 `capabilitiesFor(role)`（11-01 矩阵），本组件不硬编码任何角色→能力映射，
 * 也不做授权判定——真正的拒绝由后端方法级 `@PreAuthorize` 完成。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ROLE, type RoleType } from '../config/menu'
import { capabilitiesFor, AI_CAPABILITY, type AiCapability } from '../config/aiCapabilities'
import { getAiContext, getEnterpriseInference, runPolicyQa, runReportAnalysis, type AiContextSummary } from '../api/aiAssistant'
import type { AiContext } from '../composables/useAiContext'
import { getProcurementAdvice, type ProcurementAdviceResponse } from '../api/auction'
import { getMarketTrend } from '../api/marketPrediction'
import { searchEnterprises } from '../api/enterprise'
import { getCarbonReports } from '../api/thirdParty'
import { createFindingFromInference, type RegulatoryFindingRecord } from '../api/regulatoryFinding'
import type { MarketForecastResponse, EnterpriseInferenceResponse } from '../types/ai'
import type { AiReportAnalysisResponse } from '../api/carbon'
import type { PolicyQaResponse } from '../api/carbonFormula'
import type { CarbonReport } from '../types/carbon'
import { defaultedFeatureLabelKeys, hasInferenceConclusion, inferenceConclusionKey, isPartialData, isRiskHit, riskFactorLabel, showsAnomalyAlarm } from '../utils/aiRisk'
import { deriveAiSource, sourceFromVersion, type AiSource } from '../utils/aiSource'
import { formatDateTime } from '../utils/format'
import AiContextChip from './AiContextChip.vue'
import AiSourceBadge from './AiSourceBadge.vue'

const props = defineProps<{
  role: RoleType
  context?: AiContext | null
  /**
   * 宿主页指定的初始能力（T2）。
   *
   * <p><b>为什么需要：</b>矩阵顺序把 POLICY_QA 排第一，于是「AI合规画像诊断」按钮
   * 打开抽屉后永远停在政策问答——监管点了一个叫诊断的按钮，看到的是问答框。
   * 入口必须直达它承诺的那项能力。</p>
   *
   * <p><b>为什么不信任这个值：</b>仍以 {@code capabilitiesFor(role)} 为准，
   * 传了角色不具备的能力会被忽略。它只是「初始选中项」，不是授权。</p>
   */
  initialCapability?: AiCapability | null
}>()

const { t } = useI18n()
const router = useRouter()

/* ==================== 能力列表（唯一来源：矩阵） ==================== */

const capabilities = computed<AiCapability[]>(() =>
  props.role ? capabilitiesFor(props.role) : [],
)

const selected = ref<AiCapability | null>(null)

/**
 * 落地能力：宿主页指定则用它，否则用矩阵第一项。
 *
 * <p>只认本角色确实具备的能力——传错了退回第一项，而不是渲染一个空舞台。
 * 抽成函数是因为它要在两处生效：能力列表变化时（挂载/角色切换），
 * 以及宿主页在同一抽屉里换了落地目标时（{@code open()} 被再次调用）。</p>
 */
function applyInitialCapability(list: AiCapability[]): void {
  if (!list.length) {
    selected.value = null
    return
  }
  if (props.initialCapability && list.includes(props.initialCapability)) {
    selected.value = props.initialCapability
    return
  }
  if (!selected.value || !list.includes(selected.value)) selected.value = list[0]
}

watch(capabilities, applyInitialCapability, { immediate: true })

/**
 * 宿主页在抽屉已打开的情况下换了落地目标（T2）。
 *
 * <p>场景：监管在报告表里连点两行的「AI合规画像诊断」——抽屉不关，
 * 第二次点击换了企业。若能力不重新应用，用户会停在上一次手动切换的位置。
 * 只在 {@code initialCapability} 真的变化时生效，避免覆盖用户自己的点击。</p>
 */
watch(
  () => props.initialCapability,
  () => applyInitialCapability(capabilities.value),
)

/** 卡片文案：用字面量键调用 t()，i18n 门禁才能反向校验到这些键 */
const capabilityMeta = computed<Record<AiCapability, { label: string; hint: string }>>(() => ({
  [AI_CAPABILITY.POLICY_QA]: {
    label: t('aiAssistant.capabilityPolicyQa'),
    hint: t('aiAssistant.capabilityHintPolicyQa'),
  },
  [AI_CAPABILITY.REPORT_ANALYSIS]: {
    label: t('aiAssistant.capabilityReportAnalysis'),
    hint: t('aiAssistant.capabilityHintReportAnalysis'),
  },
  [AI_CAPABILITY.PROCUREMENT_ADVICE]: {
    label: t('aiAssistant.capabilityProcurement'),
    hint: t('aiAssistant.capabilityHintProcurement'),
  },
  [AI_CAPABILITY.MARKET_FORECAST]: {
    label: t('aiAssistant.capabilityMarketForecast'),
    hint: t('aiAssistant.capabilityHintMarketForecast'),
  },
  [AI_CAPABILITY.ENTERPRISE_INFERENCE]: {
    label: t('aiAssistant.capabilityEnterpriseInference'),
    hint: t('aiAssistant.capabilityHintEnterpriseInference'),
  },
}))

/* ==================== 上下文校验 ==================== */

const resolved = ref<AiContextSummary | null>(null)
const contextLoading = ref(false)
const forbiddenReason = ref('')
const contextNotice = ref('')

watch(
  () => props.context,
  async (ctx) => {
    resolved.value = null
    forbiddenReason.value = ''
    contextNotice.value = ''
    if (!ctx) {
      contextLoading.value = false
      return
    }
    contextLoading.value = true
    try {
      resolved.value = await getAiContext({
        page: ctx.page,
        entityType: ctx.entityType,
        entityId: ctx.entityId,
      })
    } catch (err) {
      const status = httpStatus(err)
      if (status === 403) {
        // 保留上下文（不清空为「无选中实体」），并把后端原因原样展示
        forbiddenReason.value = errorMessageOf(err) || t('aiAssistant.contextForbidden')
      } else if (status === 404) {
        contextNotice.value = t('aiAssistant.contextNotFound')
      } else if (isRateLimited(err)) {
        // 频控不是故障：这里曾写 genericError（「操作失败，请稍后重试」），
        // 与后端原因「请求过于频繁」并列，等于告诉用户系统坏了。
        contextNotice.value = t('login.tooFrequent')
      } else {
        contextNotice.value = t('aiAssistant.genericError')
      }
    } finally {
      contextLoading.value = false
    }
  },
  { immediate: true },
)

/** 上下文可用：已校验通过且未被 403 拒绝 */
const contextReady = computed(() => Boolean(resolved.value) && !forbiddenReason.value)

/* ==================== 错误分四态 ==================== */

/**
 * 四态：服务不可用（可重试）/ 数据不足（原因）/ 频控（等一会儿）/ 其它。
 *
 * <p>频控必须独立成态（缺陷本体）：它既不是「服务挂了」，也不是「这条数据不够」，
 * 而是「你点得太快，系统本身没问题」。混进 genericError 就会渲染成
 * 「操作失败，请稍后重试」，把一次正常的限流说成故障。</p>
 */
type RunErrorKind = '' | 'serviceUnavailable' | 'insufficientData' | 'rateLimited' | 'genericError'

const errorState = ref<RunErrorKind>('')
const errorDetail = ref('')
const running = ref(false)

/**
 * AI 能力「样本不足」的业务码（REQ-AI-03 / PRO §8.3）。
 *
 * <p>6003 是 AI 域的定义；3004 是企业推断在改用 6003 之前借用的碳核算模块码，
 * 极旧后端仍可能返回。两者只在**企业推断**这一条路径上等价（见 runInference），
 * 不能在全局错误分流里把 3004 一律说成 AI 数据不足——
 * 该码在碳核算模块里表示「数据缺失 / 可用碳信用不足」，是另一回事。</p>
 */
const AI_INSUFFICIENT_DATA_CODE = 6003
const LEGACY_INFERENCE_INSUFFICIENT_DATA_CODE = 3004

function httpStatus(err: unknown): number | undefined {
  const response = (err as { response?: { status?: number } })?.response
  return response?.status
}

/**
 * 是否为频控（后端 {@code ErrorCode.REQUEST_TOO_FREQUENT = 1010}）。
 *
 * <p>以响应体业务码为准而不是 HTTP 400：400 同时承载参数错误，
 * 按状态码判会把「参数写错」也说成「点太快」。拦截器也会把判定结果挂到
 * {@code error.rateLimited}，这里两条路都认，避免调用方拿到的是被剥过壳的 error。</p>
 */
function isRateLimited(err: unknown): boolean {
  const tagged = (err as { rateLimited?: unknown })?.rateLimited
  if (tagged === true) return true
  const response = (err as { response?: { data?: { code?: unknown } } })?.response
  return Number(response?.data?.code) === 1010
}

/**
 * 取后端给出的业务原因。AxiosError 的 `.message` 是
 * "Request failed with status code 403" 这类英文传输层文案，
 * 真正的拒绝原因在 `response.data.message`。两者都要试，业务原因优先。
 */
function errorMessageOf(err: unknown): string {
  if (err && typeof err === 'object' && 'response' in err) {
    const response = (err as { response?: { data?: { message?: unknown } } }).response
    const backendMessage = response?.data?.message
    if (typeof backendMessage === 'string' && backendMessage.trim()) {
      return backendMessage.trim()
    }
  }
  if (err instanceof Error && err.message) return err.message
  return ''
}

function resetError(): void {
  errorState.value = ''
  errorDetail.value = ''
}

/**
 * 服务不可用与数据不足必须分开：前者让用户「重试」，后者要让用户知道
 * 「服务没问题，是这条数据本身不够」——混成一句话会让人反复重试徒劳。
 */
function captureError(err: unknown): void {
  const status = httpStatus(err)
  if (status === 502 || status === 503 || status === 504 || status === undefined) {
    errorState.value = 'serviceUnavailable'
    errorDetail.value = ''
    return
  }
  // 频控先于 genericError 判定：两者都是 4xx，但只有频控是「系统正常、请慢一点」。
  if (isRateLimited(err)) {
    errorState.value = 'rateLimited'
    // 不展示后端原因：它就是「请求过于频繁，请稍后再试」，与分态文案重复，
    // 且没有任何 retry 信息可给。宁可留空，也不编造等待时长。
    errorDetail.value = ''
    return
  }
  // AI 域的「样本不足」（6003 INSUFFICIENT_DATA，REQ-AI-03 的定义）必须**先于**
  // genericError 判定，否则会渲染成「操作失败，请稍后重试」并让人徒劳重试。
  //
  // 3004 不在这里：它是碳核算模块的「数据缺失」，同一号码在别的业务里
  // 表示完全不同的事（如「可用碳信用不足」）。企业推断在改用 6003 之前
  // 借用过它，那条路径在 runInference 里就地翻成 6003，再交给这里。
  if (isAiInsufficientData(err)) {
    errorState.value = 'insufficientData'
    errorDetail.value = errorMessageOf(err)
    return
  }
  errorState.value = 'genericError'
  errorDetail.value = errorMessageOf(err)
}

/**
 * 是否为 AI 能力的「数据不足」：只认 AI 域定义的 6003。
 *
 * <p>3004 刻意不在此列——它属于碳核算模块，在别的业务里表示「数据缺失 /
 * 可用碳信用不足」。企业推断的历史兼容（旧后端返回 3004）由
 * {@code runInference} 在调用点翻成 6003，语义边界因此收在那一条路径上，
 * 不会把别的模块的同号码语义一并吞成「AI 数据不足」。</p>
 */
function isAiInsufficientData(err: unknown): boolean {
  return businessCodeOf(err) === AI_INSUFFICIENT_DATA_CODE
}

/** 读后端业务码（拦截器把信封解包成 `response.data.code`） */
function businessCodeOf(err: unknown): number | undefined {
  const response = (err as { response?: { data?: { code?: unknown } } })?.response
  const code = Number(response?.data?.code)
  return Number.isFinite(code) ? code : undefined
}

async function withRun(work: () => Promise<void>): Promise<void> {
  if (running.value) return
  running.value = true
  resetError()
  try {
    await work()
  } catch (err) {
    captureError(err)
  } finally {
    running.value = false
  }
}

/* ==================== 政策问答 ==================== */

interface ChatMessage {
  role: 'user' | 'assistant'
  text: string
  standards?: string[]
  modelUsed?: string
}

const question = ref('')
const messages = ref<ChatMessage[]>([])

const canAsk = computed(() => question.value.trim().length > 0 && !running.value)

async function sendQuestion(): Promise<void> {
  const text = question.value.trim()
  if (!text) return
  messages.value.push({ role: 'user', text })
  question.value = ''
  await withRun(async () => {
    // 政策问答是无状态只读能力：无上下文时也可以发起（与其余四类能力不同）
    const answer: PolicyQaResponse = await runPolicyQa(text)
    messages.value.push({
      role: 'assistant',
      text: answer.answer,
      standards: Array.isArray(answer.relevant_standards) ? answer.relevant_standards : [],
      modelUsed: answer.model_used,
    })
  })
}

/* ==================== 报告诊断 ==================== */

const reportResult = ref<AiReportAnalysisResponse | null>(null)

const reportPayload = computed(() => {
  const summary = resolved.value?.summary ?? {}
  const entityId = props.context?.entityId
  return {
    report_id: props.context?.entityType === 'REPORT' ? entityId : undefined,
    total_emission: Number(summary.totalEmission ?? 0),
    enterprise_name: typeof summary.enterpriseName === 'string' ? summary.enterpriseName : undefined,
    accounting_period:
      typeof summary.accountingPeriod === 'string' ? summary.accountingPeriod : undefined,
  }
})

async function analyseReport(): Promise<void> {
  reportResult.value = null
  await withRun(async () => {
    const result = await runReportAnalysis(reportPayload.value)
    if (result.insufficient_data === true) {
      // 数据不足是「服务正常但报告没可用排放量」，与 502 完全不同
      errorState.value = 'insufficientData'
      errorDetail.value = result.insufficient_data_reason || ''
      return
    }
    reportResult.value = result
  })
}

/* ==================== 采购建议 ==================== */

const procurementResult = ref<ProcurementAdviceResponse | null>(null)
const currentEmission = ref('')
const currentQuota = ref('')

/**
 * 用上下文摘要预填两个数值：语义上确实来自服务端摘要（不是编造），
 * 摘要缺该键时保持空——空值比填一个假数字更诚实（Phase 5 假数据教训）。
 */
watch(
  resolved,
  (summary) => {
    if (!summary) return
    if (!currentEmission.value) {
      const emission = summary.summary.totalEmission
      if (emission !== null && emission !== undefined) currentEmission.value = String(emission)
    }
    if (!currentQuota.value) {
      const quota =
        summary.summary.remainingQuota ?? summary.summary.tradableQuota ?? summary.summary.currentQuota
      if (quota !== null && quota !== undefined) currentQuota.value = String(quota)
    }
  },
  { immediate: true },
)

/* ==================== 来源三态（五个能力分支各一枚徽标） ==================== */

/**
 * 判定顺序统一在 `deriveAiSource` 里写死，这里只负责把各端点字段喂进去。
 * 徽标是**叠加信息**：原始 modelUsed / modelVersion 行继续渲染（T-12-13）。
 */
const reportSource = computed<AiSource>(() =>
  deriveAiSource({ modelUsed: reportResult.value?.model_used, hasData: true }),
)

const procurementSource = computed<AiSource>(() =>
  deriveAiSource({ modelUsed: procurementResult.value?.model_used, hasData: true }),
)

const marketSource = computed<AiSource>(() =>
  sourceFromVersion(
    forecast.value?.modelVersion,
    (forecast.value?.forecastPrices?.length ?? 0) > 0,
    forecast.value?.trend,
  ),
)

/**
 * 企业推断来源三态：降级版本（熔断）、complianceStatus=unknown（Pitfall 6）、
 * 以及**数据不全**（关键特征多数取默认值）都算「算不出」。
 *
 * <p>数据不全必须并入这一条：此时模型仍会给出 at_risk / compliant，但那是
 * 常量推出来的。若徽标标成 model，界面就在把一个用默认值算出的结论
 * 说成「模型产出」——与真实数据算出的结论同形。</p>
 */
const inferenceSource = computed<AiSource>(() =>
  sourceFromVersion(
    inference.value?.modelVersion,
    hasInferenceConclusion(inference.value),
    null,
  ),
)

/**
 * 主结论行的 i18n key（G-12-3）。
 *
 * <p>verdict 是后端唯一权威结论；缺失或非法（旧后端）时返回 null，
 * 模板据此回落到原始 `complianceStatus` 渲染——不让结论行变空。</p>
 *
 * <p><b>数据不全例外（结果真实性）：</b>此时不回落、恒定「无法判定」。
 * 后端漏带 verdict 时界面也不能把由默认值推出来的 complianceStatus 当结论。</p>
 */
const inferenceVerdictKey = computed<string | null>(() =>
  inferenceConclusionKey(inference.value),
)

/**
 * 「异常: ⚠」是否显示（与结论行同源）。
 *
 * <p>verdict / complianceStatus / isAnomaly 来自不同模型，可能互不一致。
 * 结论行已按 verdict 收口，⚠ 若仍直读 isAnomaly，同一块结果就会并排出现
 * 「合规状态: 合规」与「异常: ⚠」。此处按 `showsAnomalyAlarm` 收口，
 * 让两个标记不会互相否证；异常/风险结论下的 ⚠ 照常保留。</p>
 */
const inferenceAnomalyAlarm = computed<boolean>(() =>
  showsAnomalyAlarm(inference.value),
)

/** 数据不全时点名的默认值特征（i18n key 列表，复用既有词条） */
const inferenceDefaultedFeatureKeys = computed<string[]>(() =>
  isPartialData(inference.value)
    ? defaultedFeatureLabelKeys(inference.value?.defaultedFeatures)
    : [],
)

/**
 * 徽标上的原因文本：把默认值特征拼成「信誉分 / 排放评级」。
 * 全部文案走既有 i18n 词条，组件内不写中英文。
 */
const inferenceDefaultedFeatureReason = computed<string>(() =>
  inferenceDefaultedFeatureKeys.value.map((key) => t(key)).join(' / '),
)

/** 气泡级来源：每条 assistant 消息各自带模型标识，不能共用一个 computed */
function bubbleSource(msg: ChatMessage): AiSource {
  return deriveAiSource({ modelUsed: msg.modelUsed, hasData: Boolean(msg.text) })
}

const canGenerateAdvice = computed(
  () =>
    contextReady.value &&
    !running.value &&
    currentEmission.value.trim() !== '' &&
    currentQuota.value.trim() !== '',
)

async function generateAdvice(): Promise<void> {
  procurementResult.value = null
  await withRun(async () => {
    procurementResult.value = await getProcurementAdvice({
      current_emission: Number(currentEmission.value),
      current_quota: Number(currentQuota.value),
    })
  })
}

/* ==================== 市场预测 ==================== */

const forecast = ref<MarketForecastResponse | null>(null)

const forecastRange = computed(() => {
  const dates = Array.isArray(forecast.value?.forecastDates) ? forecast.value!.forecastDates : []
  const prices = Array.isArray(forecast.value?.forecastPrices) ? forecast.value!.forecastPrices : []
  if (!dates.length || !prices.length) return ''
  const first = `${dates[0]} / ${prices[0]}`
  const last = `${dates[dates.length - 1]} / ${prices[prices.length - 1]}`
  return `${first} → ${last}`
})

async function loadForecast(): Promise<void> {
  forecast.value = null
  await withRun(async () => {
    forecast.value = await getMarketTrend(30)
  })
}

/** 「重试」只对市场预测有意义（其余能力的重试等价于再点一次主按钮） */
function retryLastAction(): void {
  if (selected.value === AI_CAPABILITY.MARKET_FORECAST) {
    void loadForecast()
    return
  }
  resetError()
}

/* ==================== 企业推断 ==================== */

interface EnterpriseOption {
  id: number
  name: string
}

const enterpriseBaseOptions = ref<EnterpriseOption[]>([])
const enterpriseKeyword = ref('')
const selectedEnterpriseId = ref<number | null>(null)
const inference = ref<EnterpriseInferenceResponse | null>(null)
const enterpriseLoading = ref(false)

/**
 * 上下文带入、但**不在**基础候选里的企业。
 *
 * <p><b>为什么需要（断点）</b>：监管从碳报告行点「AI合规画像诊断」时带入的是
 * 该行的 {@code enterpriseId}，而 THIRD_PARTY 的基础候选只有
 * {@code /third-party/carbon-reports} 第一页（pageSize 100）派生的企业。
 * 企业数超过一页时，被点的那家常常不在其中——下拉框里没有它，
 * el-select 拿到一个不在 options 里的值就渲染成空框，监管看到的是
 * 「没选企业」或「选了别人」，入口实际失效。</p>
 *
 * <p><b>为什么是「并入」而不是「全量拉取」</b>：多页拼全量会让挂载时发出 N 个请求，
 * 而且仍然不是全序（翻页期间新增报告会错位）。入口只需要保证「用户明确点的那一家」
 * 可选；其余企业留给分页/筛选，代价与收益成正比。</p>
 *
 * <p><b>名称来源</b>：优先取 {@code /copilot/context} 摘要的 {@code label}
 * （ENTERPRISE 分支返回 enterpriseName，且已做角色归属校验）；摘要尚未返回或
 * 主键不匹配时回退为 ID 文本——与提请凭证的回退口径一致，不编造名称。
 * 绝不调用 {@code /enterprise/search}：其 @PreAuthorize 不含 THIRD_PARTY（D-08）。</p>
 */
const contextEnterpriseOption = computed<EnterpriseOption | null>(() => {
  const ctx = props.context
  if (!ctx || ctx.entityType !== 'ENTERPRISE') return null
  if (!Number.isFinite(ctx.entityId) || ctx.entityId <= 0) return null
  const id = ctx.entityId
  // 基础候选已包含它：合并会让下拉出现两个同名项
  if (enterpriseBaseOptions.value.some((opt) => opt.id === id)) return null
  const summary = resolved.value
  const name =
    summary && summary.entityId === id && typeof summary.label === 'string' && summary.label.trim()
      ? summary.label
      : String(id)
  return { id, name }
})

/**
 * 下拉候选 = 基础候选 ∪ 上下文企业。
 *
 * <p>上下文企业在首位：它正是宿主页点名要诊断的那一家，也是当前预选项，
 * 让人一眼确认「诊断的是不是这一家」，而不用在几十项里找。</p>
 */
const enterpriseOptions = computed<EnterpriseOption[]>(() => {
  const ctxOption = contextEnterpriseOption.value
  if (!ctxOption) return enterpriseBaseOptions.value
  return [ctxOption, ...enterpriseBaseOptions.value]
})

/**
 * 上下文指向某家企业时，把它预选成企业推断的对象（T2）。
 *
 * <p>不预选的后果：宿主页的「AI合规画像诊断」把能力切对了，下拉框却仍空着，
 * 「开始推断」保持禁用——监管还得在几十家企业里再挑一遍，入口只做了一半。</p>
 *
 * <p><b>只认 ENTERPRISE：</b>REPORT / TRADE / AUCTION_ORDER 等的 {@code entityId}
 * 是另一张表的主键，写进这里会去推断一家毫不相干的企业。</p>
 */
watch(
  () => props.context,
  (ctx) => {
    if (ctx && ctx.entityType === 'ENTERPRISE'
        && Number.isFinite(ctx.entityId) && ctx.entityId > 0) {
      selectedEnterpriseId.value = ctx.entityId
    }
  },
  { immediate: true },
)

const isRegulatory = computed(() => props.role === ROLE.THIRD_PARTY || props.role === ROLE.ADMIN)

/**
 * THIRD_PARTY 的**基础**企业候选只能走 `GET /third-party/carbon-reports`
 * （类级 hasRole('THIRD_PARTY')），绝不调用 `/enterprise/search`——
 * 该端点不含 THIRD_PARTY，调用必然 403（D-08）。
 *
 * 只取一页（pageSize 100），不做多页拼全量：企业数超页时截断是已知取舍，
 * 换来的是挂载时一个请求而不是 N 个。
 *
 * <p><b>截断不再让入口失效</b>：上下文点名的企业由
 * {@link contextEnterpriseOption} 并入 {@link enterpriseOptions}，
 * 因此「从碳报告行内点 AI 诊断」这条路径不受第一页限制。</p>
 */
async function loadThirdPartyEnterprises(): Promise<void> {
  enterpriseLoading.value = true
  try {
    const page = await getCarbonReports({ pageNum: 1, pageSize: 100 })
    const seen = new Set<number>()
    const options: EnterpriseOption[] = []
    for (const row of page.items ?? []) {
      if (seen.has(row.enterpriseId)) continue
      seen.add(row.enterpriseId)
      // enterpriseName 是后端实体的 @Transient 字段：运行期在 JSON 里，前端类型未声明。
      // 改写 src/types/carbon.ts 会波及 Monitor.vue / Search.vue，因此就地取。
      const name = (row as CarbonReport & { enterpriseName?: string }).enterpriseName
      options.push({ id: row.enterpriseId, name: name || String(row.enterpriseId) })
    }
    enterpriseBaseOptions.value = options
  } catch (err) {
    captureError(err)
  } finally {
    enterpriseLoading.value = false
  }
}

/** ADMIN 用 /enterprise/search（@PreAuthorize 含 ADMIN）；只展示 enterpriseName，不展示 userId */
async function loadAdminEnterprises(): Promise<void> {
  enterpriseLoading.value = true
  try {
    const result = await searchEnterprises(enterpriseKeyword.value.trim())
    enterpriseBaseOptions.value = (result.items ?? []).map((item) => ({
      id: item.enterpriseId,
      name: item.enterpriseName,
    }))
  } catch (err) {
    captureError(err)
  } finally {
    enterpriseLoading.value = false
  }
}

/**
 * 候选列表在挂载时一次备好，与当前选中哪张能力卡片无关。
 * 「企业推断」交互区里的下拉框只是展示控件，数据不该等到用户点开卡片才去拉。
 */
onMounted(() => {
  if (props.role === ROLE.THIRD_PARTY) void loadThirdPartyEnterprises()
  if (props.role === ROLE.ADMIN) void loadAdminEnterprises()
})

async function runInference(): Promise<void> {
  if (!selectedEnterpriseId.value) return
  inference.value = null
  createdFinding.value = null
  await withRun(async () => {
    try {
      inference.value = await getEnterpriseInference(selectedEnterpriseId.value as number)
    } catch (err) {
      // 企业推断的历史口径用 3004、新口径用 6003，含义都是「这条企业的样本不足」
      // （REQ-AI-03）。把这个码就地翻成 6003 后交给统一分流，
      // 避免「改了一个模块的错误码，界面就把它说成操作失败」。
      // 只在**本调用路径**上做这层映射：3004 在其它模块是另一回事。
      if (businessCodeOf(err) === LEGACY_INFERENCE_INSUFFICIENT_DATA_CODE) {
        throw withBusinessCode(err, AI_INSUFFICIENT_DATA_CODE)
      }
      throw err
    }
  })
}

/** 复制一份错误并替换业务码（不改原对象：同一 error 可能被别处读取） */
function withBusinessCode(err: unknown, code: number): unknown {
  const source = err as { response?: { data?: Record<string, unknown> } }
  const data = { ...(source?.response?.data ?? {}), code }
  return { ...(err as Record<string, unknown>), response: { ...(source?.response ?? {}), data } }
}

/* ==================== 生成监管线索（仅 ADMIN；D-02） ==================== */

/**
 * 命中风险的判定与后端 `recordFromInference` 同口径（含降级排除）。
 * 未命中时**不渲染**生成按钮——disabled 也不行：不命中就没有入口。
 */
const riskHit = computed(() => isRiskHit(inference.value))

const createdFinding = ref<RegulatoryFindingRecord | null>(null)

/**
 * ADMIN 才有写入口（D-02）。THIRD_PARTY 侧只读结论 + 跳转线索列表，见模板分支。
 */
const canCreateFinding = computed(
  () => props.role === ROLE.ADMIN && riskHit.value && !running.value,
)

/**
 * 成功反馈用 `ElMessage.success`，不用 `contextNotice`。
 * 后者的语义是「上下文不可用」，拿来做成功反馈会误导用户去排查一个并不存在的问题。
 */
async function createFinding(): Promise<void> {
  if (!selectedEnterpriseId.value) return
  await withRun(async () => {
    createdFinding.value = await createFindingFromInference(selectedEnterpriseId.value as number)
    ElMessage.success(t('aiAssistant.findingCreated'))
  })
}

/** THIRD_PARTY 的只读出口：去看监管线索列表 */
function goToFindings(): void {
  void router.push('/third-party/monitor')
}

/* ==================== 监管闭环凭证（THIRD_PARTY 提请依据） ==================== */

/**
 * THIRD_PARTY 不能生成线索（D-02：写权限仅 ADMIN，且
 * {@code POST /regulatory/findings/from-inference} 的路径含 {@code /findings}，
 * 会被 role-matrix 门禁的子串白名单**静默豁免**——所以更不能放宽授权）。
 *
 * <p>但「不能写」不等于「无事可做」：监管的职责是把风险**提请**给管理员处置。
 * 没有企业名称、结论、置信度、命中理由、推断时间与模型版本同屏可见，
 * 监管就无法把这一屏当作提请凭证，看到风险后既不能写、也不知道该找谁——
 * 闭环断在这里。</p>
 *
 * <p>本区块只读：不调用任何写接口，只在命中风险时渲染，ADMIN 不渲染
 * （管理员直接生成线索，不需要向自己提请）。</p>
 */
const showEscalationVoucher = computed(
  () => props.role === ROLE.THIRD_PARTY && Boolean(inference.value) && riskHit.value,
)

/**
 * 提请凭证上的企业名称：来自企业候选列表，缺失时回退企业ID。
 *
 * <p>凭证不能因为查不到名字就空着——名称是「哪家企业」的第一标识，
 * 但回退到 ID 仍然可追溯（线索表本身就是按 ID 关联的）。</p>
 */
const voucherEnterpriseLabel = computed<string>(() => {
  const id = inference.value?.enterpriseId ?? selectedEnterpriseId.value
  const match = enterpriseOptions.value.find((opt) => opt.id === id)
  return match?.name || (id === null || id === undefined ? '—' : String(id))
})

/**
 * 置信度按 0-1 契约渲染成百分比，兼容后端历史遗留的 0-100 口径。
 *
 * <p>与 {@code views/enterprise/EmissionData.vue} 同口径：直接拼 `%` 会把
 * 0.7 渲染成「0.7%」（RESEARCH Pitfall 12）。非数字返回 `—`，不编造。</p>
 */
const voucherConfidence = computed<string>(() => {
  const c = inference.value?.confidence
  if (typeof c !== 'number' || !Number.isFinite(c)) return '—'
  const pct = c <= 1 ? c * 100 : c
  return `${pct.toFixed(1)}%`
})

/**
 * 推断时刻：只展示服务端回传的 `inferredAt`。
 *
 * <p>旧后端不返回该字段 → 返回空串，模板渲染 `—`。绝不拿渲染时刻顶替：
 * 那会让凭证上的「推断时间」变成「页面打开时间」，是可追溯性上的伪造。</p>
 */
const voucherInferredAt = computed<string>(() =>
  formatDateTime(inference.value?.inferredAt ?? null),
)

/** 命中理由：riskFactors 原样展示（模型给出的可追溯依据） */
const voucherRiskFactors = computed<string[]>(() =>
  Array.isArray(inference.value?.riskFactors) ? inference.value!.riskFactors : [],
)
</script>

<template>
  <section class="ai-panel" data-testid="ai-assistant-panel">
    <AiContextChip
      :context="context ?? null"
      :resolved="resolved"
      :loading="contextLoading"
      :forbidden-reason="forbiddenReason"
    />
    <p v-if="contextNotice" class="ai-panel__notice">{{ contextNotice }}</p>

    <!-- 能力卡片：数量与顺序完全由矩阵决定 -->
    <div v-if="capabilities.length" class="ai-panel__caps">
      <button
        v-for="cap in capabilities"
        :key="cap"
        type="button"
        class="ai-cap"
        :class="{ 'is-active': selected === cap }"
        data-testid="capability-card"
        @click="selected = cap"
      >
        <span class="ai-cap__label">{{ capabilityMeta[cap].label }}</span>
        <span class="ai-cap__hint">{{ capabilityMeta[cap].hint }}</span>
      </button>
    </div>

    <p v-else class="ai-panel__empty">{{ t('aiAssistant.emptyCapability') }}</p>

    <div v-if="capabilities.length" class="ai-panel__stage">
      <!-- ========== 政策问答：无上下文也可用 ========== -->
      <template v-if="selected === AI_CAPABILITY.POLICY_QA">
        <div class="ai-chat">
          <p v-if="!messages.length" class="ai-muted">{{ t('aiAssistant.emptyState') }}</p>
          <div v-for="(msg, i) in messages" :key="i" class="ai-bubble" :class="`ai-bubble--${msg.role}`">
            <p class="ai-bubble__text">{{ msg.text }}</p>
            <p v-if="msg.standards?.length" class="ai-bubble__meta">
              {{ t('aiAssistant.relevantStandards') }}: {{ msg.standards.join(' / ') }}
            </p>
            <p v-if="msg.modelUsed" class="ai-bubble__meta">
              {{ t('aiAssistant.modelUsed') }}: {{ msg.modelUsed }}
              <AiSourceBadge v-if="msg.role === 'assistant'" :source="bubbleSource(msg)" />
            </p>
          </div>
        </div>
        <div class="ai-row">
          <el-input
            v-model="question"
            :placeholder="t('aiAssistant.placeholder')"
            @keyup.enter="canAsk && sendQuestion()"
          />
          <el-button type="primary" :disabled="!canAsk" :loading="running" @click="sendQuestion">
            {{ t('aiAssistant.send') }}
          </el-button>
        </div>
      </template>

      <!-- ========== 报告诊断：必须先有上下文 ========== -->
      <template v-else-if="selected === AI_CAPABILITY.REPORT_ANALYSIS">
        <div class="ai-row">
          <el-button type="primary" data-testid="analyse-report" :disabled="!contextReady || running" :loading="running" @click="analyseReport">
            {{ t('aiAssistant.runOnContext') }}
          </el-button>
          <span v-if="!contextReady" class="ai-muted">{{ t('aiAssistant.selectEntityFirst') }}</span>
        </div>
        <div v-if="reportResult" class="ai-result">
          <p class="ai-result__text">{{ reportResult.summary }}</p>
          <div v-if="reportResult.key_findings?.length" class="ai-result__block">
            <p class="ai-result__label">{{ t('aiAssistant.keyFindings') }}</p>
            <ul class="ai-list">
              <li v-for="(item, i) in reportResult.key_findings" :key="i">{{ item }}</li>
            </ul>
          </div>
          <div v-if="reportResult.reduction_suggestions?.length" class="ai-result__block">
            <p class="ai-result__label">{{ t('aiAssistant.reductionSuggestions') }}</p>
            <ul class="ai-list">
              <li v-for="(item, i) in reportResult.reduction_suggestions" :key="i">{{ item }}</li>
            </ul>
          </div>
          <p class="ai-result__meta">
            {{ t('aiAssistant.modelUsed') }}: {{ reportResult.model_used }}
            <AiSourceBadge :source="reportSource" />
          </p>
        </div>
      </template>

      <!-- ========== 采购建议：需要上下文（服务端按真实履约数据生成） ========== -->
      <template v-else-if="selected === AI_CAPABILITY.PROCUREMENT_ADVICE">
        <div class="ai-field-grid">
          <label class="ai-field">
            <span class="ai-field__label">{{ t('aiAssistant.emissionField') }}</span>
            <el-input v-model="currentEmission" type="number" />
          </label>
          <label class="ai-field">
            <span class="ai-field__label">{{ t('aiAssistant.quotaField') }}</span>
            <el-input v-model="currentQuota" type="number" />
          </label>
        </div>
        <div class="ai-row">
          <el-button type="primary" :disabled="!canGenerateAdvice" :loading="running" @click="generateAdvice">
            {{ t('aiAssistant.generateAdvice') }}
          </el-button>
          <span v-if="!contextReady" class="ai-muted">{{ t('aiAssistant.selectEntityFirst') }}</span>
        </div>
        <div v-if="procurementResult" class="ai-result">
          <p class="ai-result__text">{{ procurementResult.advice }}</p>
          <p class="ai-result__meta">
            {{ t('aiAssistant.riskLevel') }}: {{ procurementResult.risk_level }} ·
            {{ t('aiAssistant.shortfallTons') }}: {{ procurementResult.shortfall_tons }}
          </p>
          <div v-if="procurementResult.action_items?.length" class="ai-result__block">
            <p class="ai-result__label">{{ t('aiAssistant.actionItems') }}</p>
            <ol class="ai-list">
              <li v-for="(item, i) in procurementResult.action_items" :key="i">{{ item }}</li>
            </ol>
          </div>
          <p class="ai-result__meta">
            {{ t('aiAssistant.modelUsed') }}: {{ procurementResult.model_used }}
            <AiSourceBadge :source="procurementSource" />
          </p>
        </div>
      </template>

      <!-- ========== 市场预测：只呈现既有预测结果，不生成下单建议（Phase 12 边界） ========== -->
      <template v-else-if="selected === AI_CAPABILITY.MARKET_FORECAST">
        <div class="ai-row">
          <el-button type="primary" :disabled="running" :loading="running" @click="loadForecast">
            {{ t('aiAssistant.viewMarketTrend') }}
          </el-button>
        </div>
        <div v-if="forecast" class="ai-result">
          <p class="ai-result__text">
            {{ t('aiAssistant.marketTrend') }}: {{ forecast.trend }}
          </p>
          <p v-if="forecastRange" class="ai-result__meta">
            {{ t('aiAssistant.forecastRange') }}: {{ forecastRange }}
          </p>
          <p v-else class="ai-muted">{{ t('aiAssistant.fallbackNotice') }}</p>
          <p class="ai-result__meta">
            {{ t('aiAssistant.modelUsed') }}: {{ forecast.modelVersion }}
            <AiSourceBadge
              :source="marketSource"
              :reason="marketSource === 'insufficient_data' ? t('aiAssistant.insufficientData') : null"
            />
          </p>
        </div>
      </template>

      <!-- ========== 企业推断：仅监管侧可见（矩阵已限定 THIRD_PARTY / ADMIN） ========== -->
      <template v-else-if="selected === AI_CAPABILITY.ENTERPRISE_INFERENCE && isRegulatory">
        <div class="ai-row">
          <el-input
            v-if="role === ROLE.ADMIN"
            v-model="enterpriseKeyword"
            :placeholder="t('aiAssistant.enterpriseSearchPlaceholder')"
            class="ai-row__grow"
            @keyup.enter="loadAdminEnterprises"
          />
          <el-select
            v-model="selectedEnterpriseId"
            :placeholder="t('aiAssistant.selectEnterprise')"
            class="ai-row__grow"
            filterable
            :loading="enterpriseLoading"
          >
            <el-option
              v-for="opt in enterpriseOptions"
              :key="opt.id"
              :label="opt.name"
              :value="opt.id"
            />
          </el-select>
          <el-button
            v-if="role === ROLE.ADMIN"
            :loading="enterpriseLoading"
            @click="loadAdminEnterprises"
          >
            {{ t('aiAssistant.searchEnterprise') }}
          </el-button>
          <el-button
            type="primary"
            :disabled="!selectedEnterpriseId || running"
            :loading="running"
            @click="runInference"
          >
            {{ t('aiAssistant.startInference') }}
          </el-button>
        </div>
        <p v-if="!enterpriseOptions.length && !enterpriseLoading" class="ai-muted">
          {{ t('aiAssistant.emptyState') }}
        </p>
        <div v-if="inference" class="ai-result">
          <!--
            主结论行（G-12-3）：只渲染后端权威 verdict，用户不再同时看到
            「compliant」与「⚠」两个互相矛盾的结论。verdict 缺失（旧后端）时
            回落到原始 complianceStatus，绝不出现空白结论。

            数据不全（关键特征多数取默认值）例外：inferenceVerdictKey 恒为
            「无法判定」，绝不回落到 complianceStatus——那条状态是由常量推出来的。
          -->
          <p class="ai-result__text" data-testid="inference-verdict">
            {{ t('aiAssistant.complianceStatus') }}:
            {{ inferenceVerdictKey ? t(inferenceVerdictKey) : inference.complianceStatus }}
          </p>
          <!--
            「异常」一栏与结论行同源（showsAnomalyAlarm）：verdict / complianceStatus /
            isAnomaly 来自不同模型，直接读 isAnomaly 会让本块同时出现
            「合规」与「⚠」。无结论（数据不全/降级）时不亮；异常/风险结论下保留。
          -->
          <p class="ai-result__meta">
            {{ t('aiAssistant.anomaly') }}: {{ inferenceAnomalyAlarm ? '⚠' : '—' }} ·
            {{ t('aiAssistant.modelVersion') }}: {{ inference.modelVersion }}
            <!-- 数据不全时的「哪几项用了默认值」见下方点名行，徽标本身不重复原因 -->
            <AiSourceBadge :source="inferenceSource" />
          </p>
          <!--
            默认值特征点名行：与徽标分开成一行，长文本换行时不挤压徽标。
            只用既有词条（aiSource.insufficient + 各特征的既有标签）。
          -->
          <p
            v-if="inferenceDefaultedFeatureKeys.length"
            class="ai-result__meta"
            data-testid="inference-defaulted-features"
          >
            {{ t('aiSource.insufficient') }}: {{ inferenceDefaultedFeatureReason }}
          </p>
          <!--
            命中理由：THIRD_PARTY 命中风险时并入下方「提请凭证」，避免同一份依据渲染两遍。
          -->
          <div v-if="inference.riskFactors?.length && !showEscalationVoucher" class="ai-result__block">
            <p class="ai-result__label">{{ t('aiAssistant.riskFactors') }}</p>
            <ul class="ai-list">
              <li v-for="(item, i) in inference.riskFactors" :key="i">{{ riskFactorLabel(item, t) }}</li>
            </ul>
          </div>

          <!--
            监管闭环出口（THIRD_PARTY 只读）：监管不能生成线索（写权限仅 ADMIN，D-02），
            但它可以把这一屏作为「向管理员提请处置」的凭证。凭证必须自足：
            企业名称 / 结论 / 置信度 / 命中理由 / 推断时间 / 模型版本同屏可见，
            并明确写出「线索入档由管理员执行」。只读区块，不调用任何写接口。
          -->
          <div v-if="showEscalationVoucher" class="ai-voucher" data-testid="escalation-voucher">
            <p class="ai-result__label">{{ t('monitor.colFindingEvidence') }}</p>
            <dl class="ai-voucher__grid">
              <dt>{{ t('monitor.colEnterpriseName') }}</dt>
              <dd data-testid="voucher-enterprise">{{ voucherEnterpriseLabel }}</dd>

              <dt>{{ t('aiAssistant.complianceStatus') }}</dt>
              <dd data-testid="voucher-verdict">
                {{ inferenceVerdictKey ? t(inferenceVerdictKey) : inference?.complianceStatus }}
              </dd>

              <dt>{{ t('emissionData.confidence') }}</dt>
              <dd data-testid="voucher-confidence">{{ voucherConfidence }}</dd>

              <dt>{{ t('creditManage.colLastEvaluated') }}</dt>
              <dd data-testid="voucher-inferred-at">{{ voucherInferredAt || '—' }}</dd>

              <dt>{{ t('aiAssistant.modelVersion') }}</dt>
              <dd data-testid="voucher-model-version">{{ inference?.modelVersion }}</dd>

              <!-- 职责边界：线索入档是管理员动作，监管只负责发现与提请 -->
              <dt>{{ t('aiAssistant.createFinding') }}</dt>
              <dd data-testid="voucher-admin-only">{{ t('menu.admin') }}</dd>
            </dl>

            <div v-if="voucherRiskFactors.length" class="ai-result__block">
              <p class="ai-result__label">{{ t('aiAssistant.riskFactors') }}</p>
              <ul class="ai-list">
                <li v-for="(item, i) in voucherRiskFactors" :key="i">{{ riskFactorLabel(item, t) }}</li>
              </ul>
            </div>

            <p class="ai-result__meta">{{ t('monitor.findingBoundaryNote') }}</p>
          </div>

          <!-- 生成线索入口：只有 ADMIN 且命中风险时出现；THIRD_PARTY 只读 + 跳转 -->
          <div v-if="canCreateFinding" class="ai-row">
            <el-button
              type="primary"
              data-testid="create-finding"
              :loading="running"
              @click="createFinding"
            >
              {{ t('aiAssistant.createFinding') }}
            </el-button>
          </div>
          <div v-else-if="props.role === ROLE.THIRD_PARTY" class="ai-row">
            <el-button link type="primary" data-testid="view-findings" @click="goToFindings">
              {{ t('aiAssistant.viewFindings') }}
            </el-button>
          </div>

          <p v-if="createdFinding" class="ai-result__meta" data-testid="finding-created">
            {{ t('aiAssistant.findingCreatedDetail', {
              rule: createdFinding.ruleCode,
              severity: createdFinding.severity,
            }) }}
          </p>
        </div>
      </template>

      <!-- 错误四态：服务不可用（可重试） / 数据不足（原因） / 频控（等一会儿） / 其它 -->
      <div v-if="errorState" class="ai-error" :class="`ai-error--${errorState}`" data-testid="ai-error">
        <p v-if="errorState === 'serviceUnavailable'" class="ai-error__text">
          {{ t('aiAssistant.serviceUnavailable') }}
        </p>
        <p v-else-if="errorState === 'insufficientData'" class="ai-error__text">
          {{ t('aiAssistant.insufficientData') }}
          <AiSourceBadge source="insufficient_data" :reason="errorDetail || null" />
        </p>
        <p v-else-if="errorState === 'rateLimited'" class="ai-error__text">
          {{ t('login.tooFrequent') }}
        </p>
        <p v-else class="ai-error__text">{{ t('aiAssistant.genericError') }}</p>
        <p v-if="errorDetail" class="ai-error__detail">
          {{ t('aiAssistant.insufficientDataReason') }}: {{ errorDetail }}
        </p>
        <el-button
          v-if="errorState === 'serviceUnavailable'"
          size="small"
          :loading="running"
          @click="retryLastAction"
        >
          {{ t('aiAssistant.retry') }}
        </el-button>
      </div>
    </div>

    <p class="ai-panel__disclaimer">{{ t('aiAssistant.disclaimer') }}</p>
  </section>
</template>

<style scoped>
.ai-panel {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  padding: var(--space-4);
}

.ai-panel__notice {
  margin: 0;
  font-size: var(--fs-caption);
  color: var(--pen-pill-warn-ink);
}

.ai-panel__empty {
  margin: 0;
  padding: var(--space-4) 0;
  text-align: center;
  font-size: var(--fs-sub);
  color: var(--pen-faint);
}

.ai-panel__caps {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: var(--space-2);
}

.ai-cap {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  padding: var(--space-2) var(--space-3);
  min-width: 0;
  text-align: left;
  background: var(--pen-surface);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  cursor: pointer;
  transition: border-color 120ms ease;
}

.ai-cap:hover {
  border-color: var(--pen-action);
}

.ai-cap.is-active {
  border-color: var(--pen-action);
  background: var(--pen-raised);
}

.ai-cap__label {
  font-size: var(--fs-sub);
  font-weight: 500;
  color: var(--pen-ink);
}

.ai-cap__hint {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
  line-height: 1.4;
}

.ai-panel__stage {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  padding-top: var(--space-2);
  border-top: 1px solid var(--pen-border);
}

.ai-row {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex-wrap: wrap;
}

.ai-row__grow {
  flex: 1 1 220px;
  min-width: 0;
}

.ai-field-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
  gap: var(--space-2);
}

.ai-field {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
}

.ai-field__label {
  font-size: var(--fs-caption);
  color: var(--pen-muted);
}

.ai-chat {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  max-height: 320px;
  overflow-y: auto;
}

.ai-bubble {
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-card);
  background: var(--pen-sunken);
  border: 1px solid var(--pen-border);
}

.ai-bubble--user {
  background: var(--pen-raised);
}

.ai-bubble__text {
  margin: 0;
  font-size: var(--fs-sub);
  color: var(--pen-ink);
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-word;
}

.ai-bubble__meta {
  margin: var(--space-1) 0 0;
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.ai-result {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding: var(--space-3);
  background: var(--pen-sunken);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

.ai-result__text {
  margin: 0;
  font-size: var(--fs-sub);
  color: var(--pen-ink);
  line-height: 1.6;
  white-space: pre-wrap;
}

.ai-result__block {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
}

.ai-result__label {
  margin: 0;
  font-size: var(--fs-caption);
  font-weight: 500;
  color: var(--pen-muted);
}

.ai-result__meta {
  margin: 0;
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.ai-list {
  margin: 0;
  padding-left: var(--space-4);
  font-size: var(--fs-caption);
  color: var(--pen-muted);
  line-height: 1.6;
}

/**
 * 提请凭证（THIRD_PARTY 只读）：把推断依据排成「字段 → 值」的清单。
 * 用 dl/dt/dd 而不是表格：这是名词解释，不是可排序数据集；
 * 语义上也让读屏器把「置信度 70.0%」读成一对。
 */
.ai-voucher {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding: var(--space-3);
  background: var(--pen-raised);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
}

.ai-voucher__grid {
  display: grid;
  grid-template-columns: max-content 1fr;
  gap: var(--space-1) var(--space-3);
  margin: 0;
  font-size: var(--fs-caption);
}

.ai-voucher__grid dt {
  color: var(--pen-faint);
}

.ai-voucher__grid dd {
  margin: 0;
  color: var(--pen-ink);
  word-break: break-word;
}

.ai-muted {
  margin: 0;
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.ai-error {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--space-1);
  padding: var(--space-2) var(--space-3);
  background: var(--pen-pill-neg-bg);
  border: 1px solid var(--pen-pill-neg-bd);
  border-radius: var(--radius-card);
}

.ai-error--insufficientData {
  background: var(--pen-pill-warn-bg);
  border-color: var(--pen-pill-warn-bd);
}

/**
 * 频控沿用「提示」色而非「故障」红：系统没坏，只是请求太密。
 * 用错误色会让用户继续以为出了事故——这正是本条要修的观感。
 */
.ai-error--rateLimited {
  background: var(--pen-pill-warn-bg);
  border-color: var(--pen-pill-warn-bd);
}

.ai-error__text {
  margin: 0;
  font-size: var(--fs-sub);
  color: var(--pen-pill-neg-ink);
}

.ai-error--insufficientData .ai-error__text,
.ai-error--rateLimited .ai-error__text {
  color: var(--pen-pill-warn-ink);
}

.ai-error__detail {
  margin: 0;
  font-size: var(--fs-caption);
  color: var(--pen-muted);
}

.ai-panel__disclaimer {
  margin: 0;
  padding-top: var(--space-2);
  border-top: 1px solid var(--pen-border);
  font-size: var(--fs-caption);
  color: var(--pen-faint);
  line-height: 1.5;
}
</style>
