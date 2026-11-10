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
import { isRiskHit, verdictLabelKey } from '../utils/aiRisk'
import { deriveAiSource, sourceFromVersion, type AiSource } from '../utils/aiSource'
import AiContextChip from './AiContextChip.vue'
import AiSourceBadge from './AiSourceBadge.vue'

const props = defineProps<{
  role: RoleType
  context?: AiContext | null
}>()

const { t } = useI18n()
const router = useRouter()

/* ==================== 能力列表（唯一来源：矩阵） ==================== */

const capabilities = computed<AiCapability[]>(() =>
  props.role ? capabilitiesFor(props.role) : [],
)

const selected = ref<AiCapability | null>(null)

watch(
  capabilities,
  (list) => {
    if (!list.length) {
      selected.value = null
      return
    }
    if (!selected.value || !list.includes(selected.value)) selected.value = list[0]
  },
  { immediate: true },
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

/* ==================== 错误分三态 ==================== */

type RunErrorKind = '' | 'serviceUnavailable' | 'insufficientData' | 'genericError'

const errorState = ref<RunErrorKind>('')
const errorDetail = ref('')
const running = ref(false)

function httpStatus(err: unknown): number | undefined {
  const response = (err as { response?: { status?: number } })?.response
  return response?.status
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
  errorState.value = 'genericError'
  errorDetail.value = errorMessageOf(err)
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

/** 企业推断：降级版本或 complianceStatus=unknown（熔断）都算不足（Pitfall 6） */
const inferenceSource = computed<AiSource>(() =>
  sourceFromVersion(
    inference.value?.modelVersion,
    Boolean(inference.value) && inference.value?.complianceStatus !== 'unknown',
    null,
  ),
)

/**
 * 主结论行的 i18n key（G-12-3）。
 *
 * <p>verdict 是后端唯一权威结论；缺失或非法（旧后端）时返回 null，
 * 模板据此回落到原始 `complianceStatus` 渲染——不让结论行变空。</p>
 */
const inferenceVerdictKey = computed<string | null>(() =>
  verdictLabelKey(inference.value?.verdict),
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

const enterpriseOptions = ref<EnterpriseOption[]>([])
const enterpriseKeyword = ref('')
const selectedEnterpriseId = ref<number | null>(null)
const inference = ref<EnterpriseInferenceResponse | null>(null)
const enterpriseLoading = ref(false)

const isRegulatory = computed(() => props.role === ROLE.THIRD_PARTY || props.role === ROLE.ADMIN)

/**
 * THIRD_PARTY 的企业候选只能走 `GET /third-party/carbon-reports`（类级 hasRole('THIRD_PARTY')），
 * 绝不调用 `/enterprise/search`——该端点不含 THIRD_PARTY，调用必然 403（D-08）。
 *
 * 只取一页（pageSize 100），不做多页拼全量：企业数超页时截断是已知取舍，
 * 换来的是挂载时一个请求而不是 N 个。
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
    enterpriseOptions.value = options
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
    enterpriseOptions.value = (result.items ?? []).map((item) => ({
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
    inference.value = await getEnterpriseInference(selectedEnterpriseId.value as number)
  })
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
          -->
          <p class="ai-result__text" data-testid="inference-verdict">
            {{ t('aiAssistant.complianceStatus') }}:
            {{ inferenceVerdictKey ? t(inferenceVerdictKey) : inference.complianceStatus }}
          </p>
          <p class="ai-result__meta">
            {{ t('aiAssistant.anomaly') }}: {{ inference.isAnomaly ? '⚠' : '—' }} ·
            {{ t('aiAssistant.modelVersion') }}: {{ inference.modelVersion }}
            <AiSourceBadge :source="inferenceSource" />
          </p>
          <div v-if="inference.riskFactors?.length" class="ai-result__block">
            <p class="ai-result__label">{{ t('aiAssistant.riskFactors') }}</p>
            <ul class="ai-list">
              <li v-for="(item, i) in inference.riskFactors" :key="i">{{ item }}</li>
            </ul>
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

      <!-- 错误三态：服务不可用（可重试） / 数据不足（原因） / 其它 -->
      <div v-if="errorState" class="ai-error" :class="`ai-error--${errorState}`" data-testid="ai-error">
        <p v-if="errorState === 'serviceUnavailable'" class="ai-error__text">
          {{ t('aiAssistant.serviceUnavailable') }}
        </p>
        <p v-else-if="errorState === 'insufficientData'" class="ai-error__text">
          {{ t('aiAssistant.insufficientData') }}
          <AiSourceBadge source="insufficient_data" :reason="errorDetail || null" />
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

.ai-error__text {
  margin: 0;
  font-size: var(--fs-sub);
  color: var(--pen-pill-neg-ink);
}

.ai-error--insufficientData .ai-error__text {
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
