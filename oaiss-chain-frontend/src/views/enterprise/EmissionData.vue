<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 碳效评级码与行业减排对标 (Emission Data & Ratings)
 * 【路由地址】：/enterprise/emission/data
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 企业自身碳效码等级面板：展示 A~E 级能效等级徽章与万元产值碳强度得分
 *   2. 行业能效排行榜单：按年份切换查看全行业企业碳排放强度与对标排名
 *   3. AI 未来排碳趋势预测：选择预测月数（未来6/12个月），通过回归模型推演排碳总量
 *   4. 碳效评级标准与计算依据释义（PageHint / TermTip）
 * 【对应后端 Controller & API】：
 *   - EmissionController:
 *     * GET  /api/v1/emission/my-rating      -> getMyRating() 查询当前企业碳效码
 *     * GET  /api/v1/emission/rankings/{year}-> getIndustryRankings() 查询年度行业排名
 *     * POST /api/v1/emission/predict        -> predictEmission() 时序AI排放预测
 *   - EnterpriseController:
 *     * GET  /api/v1/enterprise/info         -> getEnterpriseInfo() 获取企业信息
 * ==============================================================================
 */
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { Files, Medal, Odometer, Trophy } from '@element-plus/icons-vue'
import { getIndustryRankings, getMyRating, predictEmission, predictGapPlan } from '../../api/emission'
import { getEnterpriseInfo } from '../../api/enterprise'
import type {
  CarbonPredictionResponse,
  EmissionGapPlanResponse,
  EmissionRating,
  EnterpriseResponse,
} from '../../types'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import FilterBar from '../../components/pen/FilterBar.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import TermTip from '../../components/TermTip.vue'
import PageHint from '../../components/PageHint.vue'
import AiSourceBadge from '../../components/AiSourceBadge.vue'
import { sourceFromVersion, type AiSource } from '../../utils/aiSource'

const { t } = useI18n()
const router = useRouter()

const activeTab = ref('ratings')

const ratings = ref<EmissionRating[]>([])
const ratingsLoading = ref(false)
const ratingsLoadFailed = ref(false)

type RankingRow = EmissionRating & { enterpriseName?: string }

const rankings = ref<RankingRow[]>([])
const rankingsLoading = ref(false)
const rankingsLoadFailed = ref(false)
const rankingsYear = ref(String(new Date().getFullYear()))

const predictLoading = ref(false)
const predictResult = ref<CarbonPredictionResponse | null>(null)
const predictForm = ref({
  enterpriseId: '',
  predictMonths: 6,
})

const gapPlan = ref<EmissionGapPlanResponse | null>(null)
const gapPlanLoading = ref(false)

const enterpriseIdNumber = computed(() => {
  const value = Number(predictForm.value.enterpriseId)
  return Number.isFinite(value) && value > 0 ? value : null
})

const latestPrediction = computed(() => {
  const predictions = predictResult.value?.predictions || []
  return predictions.length > 0 ? predictions[predictions.length - 1] : null
})

const predictionHint = computed(() => t('emissionData.description'))

/** 首屏统计条：全部由已加载的评级 / 排名数据推导，不新增接口请求 */
const overviewStats = computed(() => {
  const ratingRows = ratings.value
  const rankingRows = rankings.value
  const latest = ratingRows[0]
  const avgScore = ratingRows.length
    ? ratingRows.reduce((sum, row) => sum + (Number(row.ratingScore) || 0), 0) / ratingRows.length
    : 0
  const highLevel = latest?.ratingLevel === 'A' || latest?.ratingLevel === 'B'

  return [
    {
      label: t('emissionData.statLatestLevel'),
      value: latest?.ratingLevel || '-',
      delta: latest
        ? t('emissionData.statRatingYear', { year: latest.ratingYear })
        : t('emissionData.statNoRating'),
      tone: (latest ? (highLevel ? 'pos' : 'neu') : 'neu') as 'pos' | 'neu',
      icon: Medal,
    },
    {
      label: t('emissionData.statLatestScore'),
      value: latest ? Number(latest.ratingScore) : 0,
      unit: t('emissionData.statScoreUnit'),
      delta: t('emissionData.statScoreHint'),
      tone: 'neu' as const,
      icon: Odometer,
    },
    {
      label: t('emissionData.statAvgScore'),
      value: Number(avgScore.toFixed(1)),
      unit: t('emissionData.statScoreUnit'),
      delta: t('emissionData.statRecordCount', { count: ratingRows.length }),
      tone: 'neu' as const,
      icon: Files,
    },
    {
      label: t('emissionData.statRankingCount'),
      value: rankingRows.length,
      unit: t('emissionData.statUnitEnterprise'),
      delta: t('emissionData.statRankingYear', { year: rankingsYear.value }),
      tone: 'neu' as const,
      icon: Trophy,
    },
  ]
})

const loadEnterpriseContext = async () => {
  try {
    const enterprise: EnterpriseResponse = await getEnterpriseInfo()
    if (enterprise.id) {
      predictForm.value.enterpriseId = String(enterprise.id)
    }
  } catch {
    // Keep manual input available if enterprise context is unavailable.
  }
}

const loadRatings = async () => {
  try {
    ratingsLoading.value = true
    ratingsLoadFailed.value = false
    ratings.value = await getMyRating()
  } catch {
    ratingsLoadFailed.value = true
    ElMessage.error(t('emissionData.loadRatingFailed'))
    ratings.value = []
  } finally {
    ratingsLoading.value = false
  }
}

const loadRankings = async () => {
  try {
    rankingsLoading.value = true
    rankingsLoadFailed.value = false
    rankings.value = await getIndustryRankings(Number(rankingsYear.value))
  } catch {
    rankingsLoadFailed.value = true
    ElMessage.error(t('emissionData.loadRankingFailed'))
    rankings.value = []
  } finally {
    rankingsLoading.value = false
  }
}

const onPredict = async () => {
  if (!enterpriseIdNumber.value) {
    ElMessage.error(t('emissionData.enterpriseIdRequired'))
    return
  }

  predictLoading.value = true
  gapPlanLoading.value = true

  // 两个请求并行发起：缺口测算失败不得阻断预测展示，反之亦然。
  // 缺口端点 @Max(12)，而本页输入框允许 1-24，故必须钳制后再发。
  const [predictionResult, gapPlanResult] = await Promise.allSettled([
    predictEmission({
      enterpriseId: enterpriseIdNumber.value,
      predictMonths: predictForm.value.predictMonths,
    }),
    predictGapPlan({ predictMonths: Math.min(predictForm.value.predictMonths, 12) }),
  ])

  if (predictionResult.status === 'fulfilled') {
    predictResult.value = predictionResult.value
    ElMessage.success(t('emissionData.predictionComplete'))
  } else {
    ElMessage.error(t('emissionData.predictionFailed'))
  }

  if (gapPlanResult.status === 'fulfilled') {
    gapPlan.value = gapPlanResult.value
  } else {
    gapPlan.value = null
    ElMessage.error(t('emissionData.gapPlanFailed'))
  }

  predictLoading.value = false
  gapPlanLoading.value = false
}

/** 缺口值展示：不足时显示 '—'，绝不把 null 渲染成 0。 */
const gapCell = (value: number | null | undefined) => (value == null ? '—' : `${value} tCO2e`)

const isGapInsufficient = computed(() => gapPlan.value?.source === 'insufficient_data')

/**
 * 缺口卡来源：后端已给出 `source`，直接采信，**不**走 deriveAiSource 再判一次。
 * 后端是唯一真相源（它同时持有年总量与配额），前端二次判定只会制造分歧。
 * 无响应时显示「不足」而不是「模型」——没有结论时不能声称有结论。
 */
const gapPlanSource = computed<AiSource>(() =>
  gapPlan.value ? (gapPlan.value.source as AiSource) : 'insufficient_data',
)

/**
 * 预测结果来源：与缺口卡各自独立——一张卡说「预测序列有没有数据」，
 * 另一张说「缺口能不能算」。两者可能同时不同（预测有值但缺口年化不出）。
 */
const forecastSource = computed<AiSource>(() =>
  sourceFromVersion(
    predictResult.value?.modelVersion,
    (predictResult.value?.predictions?.length ?? 0) > 0,
  ),
)

/**
 * 置信度按 0-1 契约渲染为百分比；兼容后端历史遗留的 0-100 口径。
 * 直接拼 `%` 会把 0.85 渲染成「0.85%」（RESEARCH Pitfall 12）。
 */
const confidencePercent = computed<string>(() => {
  const c = predictResult.value?.confidence
  if (typeof c !== 'number' || !Number.isFinite(c)) return '—'
  const pct = c <= 1 ? c * 100 : c
  return `${pct.toFixed(1)}%`
})

const hasGapShortfall = computed(() => gapPlan.value?.hasShortfall === true)

const buyQuota = () => {
  if (!gapPlan.value || gapPlan.value.gap == null) return
  router.push({
    path: '/enterprise/trading/market',
    query: { quantity: String(Number(gapPlan.value.gap)), direction: '1' },
  })
}

/** D-03：系统无碳信用采购通道，此出口只指向「抵扣 / 碳中和项目」，不含购买语义。 */
const viewCreditOffset = () => {
  router.push('/enterprise/carbon-neutral/projects')
}

const getRatingTag = (level?: string) => {
  const map: Record<string, string> = { A: 'success', B: 'primary', C: 'warning', D: 'danger' }
  return level ? (map[level] || 'info') : 'info'
}

function getRankingEnterpriseLabel(row: RankingRow) {
  if (row.enterpriseName) return row.enterpriseName
  return `Enterprise ID ${row.enterpriseId}`
}

onMounted(() => {
  loadEnterpriseContext()
  loadRatings()
  loadRankings()
})
</script>

<template>
  <section class="emission-page pen-enter">
    <PageHeader
      :title="t('emissionData.title')"
      :description="t('emissionData.description')"
      :crumbs="[t('emissionData.breadcrumbCategory'), t('emissionData.breadcrumbEmission')]"
    />

    <PageHint :text="t('pageHints.emissionData')" />

    <StatStrip :items="overviewStats" :loading="ratingsLoading || rankingsLoading" />

    <el-tabs v-model="activeTab" class="emission-tabs">
      <el-tab-pane :label="t('emissionData.tabRating')" name="ratings">
        <DataPanel
          :title="t('emissionData.panelRatingTitle')"
          :meta="t('emissionData.panelRatingMeta', { total: ratings.length })"
          :error="ratingsLoadFailed"
          @retry="loadRatings"
        >
          <el-table :data="ratings" v-loading="ratingsLoading">
            <el-table-column :label="t('common.operation')" width="80">
              <template #default="scope">{{ scope.$index + 1 }}</template>
            </el-table-column>
            <el-table-column prop="ratingLevel" min-width="100">
              <template #header><span>{{ t('emissionData.colRating') }}<TermTip term="emissionRating" /></span></template>
              <template #default="{ row }">
                <el-tag :type="getRatingTag(row.ratingLevel)">{{ row.ratingLevel }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="totalEmission" :label="t('emissionData.colTotalEmission')" min-width="140" />
            <el-table-column prop="emissionIntensity" :label="t('emissionData.colIndustryAvg')" min-width="140">
              <template #default="{ row }">{{ row.emissionIntensity ?? '-' }}</template>
            </el-table-column>
            <el-table-column prop="ratingScore" :label="t('emissionData.colScore')" min-width="100" />
            <el-table-column prop="ratingYear" :label="t('emissionData.colRatingTime')" min-width="170" />
          </el-table>
        </DataPanel>
      </el-tab-pane>

      <el-tab-pane :label="t('emissionData.tabRanking')" name="rankings">
        <FilterBar :aria-label="t('emissionData.filterLabel')">
          <label class="pen-field">
            <span class="pen-field__label">{{ t('emissionData.yearPicker') }}</span>
            <el-date-picker
              v-model="rankingsYear"
              type="year"
              value-format="YYYY"
              :placeholder="t('emissionData.selectYear')"
              @change="loadRankings"
            />
          </label>
        </FilterBar>
        <DataPanel
          :title="t('emissionData.panelRankingTitle')"
          :meta="t('emissionData.panelRankingMeta', { total: rankings.length })"
          :error="rankingsLoadFailed"
          @retry="loadRankings"
        >
          <el-table :data="rankings" v-loading="rankingsLoading">
            <el-table-column :label="t('emissionData.colRank')" width="80">
              <template #default="scope">{{ scope.$index + 1 }}</template>
            </el-table-column>
            <el-table-column prop="enterpriseId" :label="t('emissionData.colEnterpriseName')" min-width="200">
              <template #default="{ row }">{{ getRankingEnterpriseLabel(row) }}</template>
            </el-table-column>
            <el-table-column prop="totalEmission" :label="t('emissionData.colTotalEmission')" min-width="140" />
            <el-table-column prop="ratingLevel" min-width="80">
              <template #header><span>{{ t('emissionData.colRating') }}<TermTip term="emissionRating" /></span></template>
              <template #default="{ row }">
                <el-tag :type="getRatingTag(row.ratingLevel)">{{ row.ratingLevel }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="ratingScore" :label="t('emissionData.colScore')" min-width="100" />
          </el-table>
        </DataPanel>
      </el-tab-pane>

      <el-tab-pane :label="t('emissionData.tabPrediction')" name="predict">
        <DataPanel
          :title="t('emissionData.panelPredictionTitle')"
          :meta="t('emissionData.panelPredictionMeta', { total: predictResult?.predictions?.length || 0 })"
        >
          <div class="predict-panel">
            <el-form label-width="140px">
              <el-form-item :label="t('emissionData.enterpriseIdLabel')">
                <el-input v-model="predictForm.enterpriseId" :placeholder="t('emissionData.enterpriseIdPlaceholder')" />
              </el-form-item>
              <el-form-item :label="t('emissionData.predictionMonths')">
                <el-input-number v-model="predictForm.predictMonths" :min="1" :max="24" />
              </el-form-item>
              <el-form-item>
                <el-button type="primary" :loading="predictLoading" @click="onPredict">{{ t('emissionData.tabPrediction') }}</el-button>
              </el-form-item>
            </el-form>

            <el-alert
              :title="predictionHint"
              type="info"
              :closable="false"
              show-icon
              class="prediction-alert"
            />

            <div v-if="predictResult" class="forecast-heading">
              <span class="forecast-heading__title">{{ t('emissionData.predictionResult') }}</span>
              <AiSourceBadge :source="forecastSource" />
            </div>
            <el-descriptions
              v-if="predictResult"
              :column="2"
              border
              class="prediction-result"
            >
              <el-descriptions-item label="Enterprise ID">{{ predictResult.enterpriseId }}</el-descriptions-item>
              <el-descriptions-item :label="t('emissionData.confidence')">{{ confidencePercent }}</el-descriptions-item>
              <el-descriptions-item label="Prediction Summary" :span="2">
                {{ predictResult.message || '-' }}
              </el-descriptions-item>
              <el-descriptions-item :label="t('emissionData.predictedEmission')">
                {{ latestPrediction ? `${latestPrediction.predictedEmission} tCO2e` : '-' }}
              </el-descriptions-item>
              <el-descriptions-item label="Generated At">
                {{ predictResult.generatedAt || '-' }}
              </el-descriptions-item>
            </el-descriptions>

            <section v-if="gapPlan" class="gap-plan-panel" v-loading="gapPlanLoading">
              <h3 class="gap-plan-title">
                <span>{{ t('emissionData.gapPlanTitle', { year: gapPlan.forecastYear }) }}</span>
                <AiSourceBadge
                  :source="gapPlanSource"
                  :reason="gapPlan?.insufficientDataReason ?? null"
                />
              </h3>
              <div class="gap-plan">
                <el-descriptions :column="2" border class="gap-plan-result">
                  <el-descriptions-item :label="t('emissionData.gapPredictedEmission')">
                    {{ gapCell(gapPlan.predictedEmission) }}
                  </el-descriptions-item>
                  <el-descriptions-item :label="t('emissionData.gapAllocatedQuota')">
                    <span>{{ gapCell(gapPlan.allocatedQuota) }}</span>
                    <span
                      v-if="gapPlan.baselineIsTarget === false && gapPlan.baselineYear != null"
                      class="gap-note"
                    >
                      {{ t('emissionData.gapBaselineFallback', { year: gapPlan.baselineYear }) }}
                    </span>
                  </el-descriptions-item>
                  <el-descriptions-item :label="t('emissionData.gapValue')">
                    <span>{{ gapCell(gapPlan.gap) }}</span>
                    <span
                      v-if="gapPlan.source === 'model' && gapPlan.annualized === true"
                      class="gap-note"
                    >
                      {{ t('emissionData.gapCoverageNote', { covered: gapPlan.coverageDays, total: gapPlan.windowDays }) }}
                    </span>
                  </el-descriptions-item>
                  <el-descriptions-item :label="t('emissionData.gapCoverage')">
                    {{ gapPlan.coverageDays }} / {{ gapPlan.windowDays }}
                  </el-descriptions-item>
                </el-descriptions>

                <el-alert
                  v-if="isGapInsufficient"
                  :title="gapPlan.insufficientDataReason || t('emissionData.gapInsufficient')"
                  type="warning"
                  :closable="false"
                  show-icon
                  class="gap-plan-alert"
                />

                <div v-if="hasGapShortfall" class="gap-plan-actions">
                  <el-button type="primary" :loading="gapPlanLoading" @click="buyQuota">
                    {{ t('emissionData.gapBuyQuota') }}
                  </el-button>
                </div>
                <p v-else-if="gapPlan.source === 'model'" class="gap-surplus">
                  {{ t('emissionData.gapSurplus', { tons: Math.abs(Number(gapPlan.gap)) }) }}
                </p>

                <div class="gap-plan-actions">
                  <el-button :loading="gapPlanLoading" @click="viewCreditOffset">
                    {{ t('emissionData.gapViewCreditOffset') }}
                  </el-button>
                </div>
              </div>
            </section>

            <el-table
              v-if="predictResult?.predictions?.length"
              :data="predictResult.predictions"
              class="prediction-table"
            >
              <el-table-column prop="period" label="Prediction Period" min-width="140" />
              <el-table-column prop="predictedEmission" :label="t('emissionData.predictedEmission')" min-width="180">
                <template #default="{ row }">{{ row.predictedEmission }} tCO2e</template>
              </el-table-column>
            </el-table>
          </div>
        </DataPanel>
      </el-tab-pane>
    </el-tabs>
  </section>
</template>

<style scoped>
.emission-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.emission-tabs :deep(.el-tabs__header) {
  margin-bottom: var(--space-4);
}

.predict-panel {
  max-width: 720px;
  padding: var(--space-5) var(--space-4);
}

.prediction-alert {
  margin-top: var(--space-2);
}

.prediction-result {
  margin-top: var(--space-2);
}

.prediction-table {
  margin-top: var(--space-4);
}

.gap-plan-panel {
  margin-top: var(--space-5);
  padding: var(--space-4) 0;
  border-top: 1px solid var(--border-subtle, rgba(0, 0, 0, 0.08));
}

.gap-plan-title {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin: 0 0 var(--space-3);
  font-size: 1rem;
  font-weight: 600;
}

.forecast-heading {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-5);
}

.forecast-heading__title {
  font-size: 1rem;
  font-weight: 600;
  color: var(--pen-ink);
}

.gap-note {
  margin-left: var(--space-2);
  color: var(--pen-muted);
  font-size: 0.85em;
}

.gap-plan-alert {
  margin-top: var(--space-3);
}

.gap-plan-actions {
  display: flex;
  gap: var(--space-2);
  margin-top: var(--space-3);
}

.gap-surplus {
  margin: var(--space-3) 0 0;
  color: var(--pen-muted);
}
</style>
