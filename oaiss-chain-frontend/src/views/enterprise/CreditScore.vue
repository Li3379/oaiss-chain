<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 履约信用评级与信誉账户中心 (Credit Score)
 * 【路由地址】：/enterprise/credit/score
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 综合信誉分卡片：展示企业信用等级勋章（AAA~D级）、综合信用分与风控状态
 *   2. 履约事件历史表格：展示履约奖惩变动记录（扣分/加分原因、变更分值与发生时间）
 *   3. 行业信用排行榜：展示全行业企业信用总分、信用等级与排名天梯榜
 *   4. 你的信誉分影响：把分数与它的业务后果（挂单/成交准入、后端 4012）连起来，
 *      并提供「去交易」「查看受限原因」两个出口（D-16-03）
 *   5. 信用评级规则白话释义（PageHint / TermTip）
 * 【对应后端 Controller & API】：
 *   - CreditScoreController:
 *     * GET /api/v1/credit/my-score -> getMyScore() 获取企业信用分与等级
 *     * GET /api/v1/credit/history  -> getScoreHistory() 分页获取信誉事件变动流水
 *     * GET /api/v1/credit/ranking  -> getScoreRanking() 获取全行业企业信誉排行榜
 * ==============================================================================
 */
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Histogram, Odometer, Trophy, TrendCharts } from '@element-plus/icons-vue'
import { getMyScore, getScoreHistory, getScoreRanking } from '../../api/credit'
import type { CreditScoreResponse, CreditEventResponse } from '../../types'
import { formatDateTime } from '../../utils/format'
import { creditConsequence } from '../../utils/creditConsequence'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import TermTip from '../../components/TermTip.vue'
import PageHint from '../../components/PageHint.vue'

const { t } = useI18n()
const router = useRouter()

/** 数值缺省占位：与「0 分」严格区分——`—` 表示没取到，不是「分数清零」 */
const NO_DATA = '—'

const scoreData = ref<CreditScoreResponse | null>(null)
const scoreLoading = ref(false)
/**
 * 三个数据源各自的失败标记。
 * 「加载失败」与「确实没有数据」必须分开：前者渲染 `—` / 失败文案，
 * 后者才是「暂无评分数据」。把接口故障显示成 0 分或「暂无记录」，
 * 会让企业以为自己信誉清白或已被清零。
 */
const scoreLoadFailed = ref(false)
const historyLoadFailed = ref(false)
const rankingLoadFailed = ref(false)

const historyData = ref<CreditEventResponse[]>([])
const historyLoading = ref(false)
const currentPage = ref(1)
const pageSize = ref(10)
const total = ref(0)

const rankingData = ref<CreditScoreResponse[]>([])
const rankingLoading = ref(false)

const loadScore = async () => {
  try {
    scoreLoading.value = true
    const result = await getMyScore()
    scoreData.value = result
    scoreLoadFailed.value = false
  } catch {
    ElMessage.error(t('creditScore.loadScoreFailed'))
    scoreLoadFailed.value = true
  } finally {
    scoreLoading.value = false
  }
}

const loadHistory = async () => {
  try {
    historyLoading.value = true
    const result = await getScoreHistory({
      pageNum: currentPage.value,
      pageSize: pageSize.value,
    })
    historyData.value = result?.items || []
    total.value = result?.total || 0
    historyLoadFailed.value = false
  } catch {
    ElMessage.error(t('creditScore.loadHistoryFailed'))
    historyLoadFailed.value = true
  } finally {
    historyLoading.value = false
  }
}

const loadRanking = async () => {
  try {
    rankingLoading.value = true
    const result = await getScoreRanking({
      pageNum: 1,
      pageSize: 10,
    })
    rankingData.value = result?.items || []
    rankingLoadFailed.value = false
  } catch {
    ElMessage.error(t('creditScore.loadRankingFailed'))
    rankingLoadFailed.value = true
  } finally {
    rankingLoading.value = false
  }
}

const onSizeChange = (size: number) => {
  pageSize.value = size
  currentPage.value = 1
  loadHistory()
}

const onCurrentChange = (page: number) => {
  currentPage.value = page
  loadHistory()
}

const getScoreLevelType = (level?: string) => {
  const map: Record<string, string> = {
    EXCELLENT: 'success',
    GOOD: 'primary',
    WARNING: 'warning',
    DANGER: 'danger',
    FROZEN: 'danger',
  }
  return level ? (map[level] || 'info') : 'info'
}

const getScoreLevelText = (level?: string) => {
  const map: Record<string, string> = {
    EXCELLENT: 'creditScore.levelExcellent',
    GOOD: 'creditScore.levelGood',
    WARNING: 'creditScore.levelWarning',
    DANGER: 'creditScore.levelDanger',
    FROZEN: 'creditScore.levelFrozen',
  }
  return level ? (map[level] ? t(map[level]) : level) : 'N/A'
}

const getEventTypeTag = (type?: number) => {
  const map: Record<number, string> = {
    1: 'danger',
    2: 'warning',
    3: 'warning',
    4: 'danger',
    5: 'success',
  }
  return typeof type === 'number' ? (map[type] || 'info') : 'info'
}

// 事件类型按语言渲染：后端 eventTypeName 固定中文，英文界面需按枚举码翻译；未知码回退后端文案
const EVENT_TYPE_KEYS: Record<number, string> = {
  1: 'creditScore.eventTypeDataFalsification',
  2: 'creditScore.eventTypeLateSubmission',
  3: 'creditScore.eventTypeMinorViolation',
  4: 'creditScore.eventTypeMajorViolation',
  5: 'creditScore.eventTypeBonusGoodBehavior',
}

const getEventTypeLabel = (row: { eventType?: number; eventTypeName?: string }) => {
  const key = typeof row.eventType === 'number' ? EVENT_TYPE_KEYS[row.eventType] : undefined
  return key ? t(key) : (row.eventTypeName || '-')
}

/** 首屏统计条：全部由已加载的信用分 / 事件流水 / 排行数据推导，不新增接口请求 */
const overviewStats = computed(() => {
  const history = historyData.value
  const ranking = rankingData.value
  const totalChange = history.reduce((sum, row) => sum + (Number(row.pointsChanged) || 0), 0)
  const bonus = history.filter((row) => Number(row.pointsChanged) > 0).length
  const topScore = ranking.length
    ? Number(ranking[0].score) || 0
    : Number(scoreData.value?.score) || 0
  const restricted = ranking.filter((row) => row.tradeRestricted).length

  return [
    {
      label: t('creditScore.statCurrentScore'),
      value: scoreData.value ? Number(scoreData.value.score ?? 0) : NO_DATA,
      unit: t('creditScore.statScoreUnit'),
      delta: scoreData.value
        ? t('creditScore.updateTime') + ': ' + (formatDateTime(scoreData.value.lastEvaluatedAt) || '-')
        : scoreLoadFailed.value
          ? t('creditScore.loadScoreFailed')
          : t('creditScore.emptyText'),
      tone: 'neu' as const,
      icon: Odometer,
    },
    {
      label: t('creditScore.statLevel'),
      value: scoreData.value ? getScoreLevelText(scoreData.value.level) : NO_DATA,
      delta: scoreData.value?.accountFrozen
        ? t('creditScore.statAccountFrozen')
        : t('creditScore.statLevelHint'),
      tone: scoreData.value?.accountFrozen ? ('neg' as const) : ('neu' as const),
      icon: Histogram,
    },
    {
      label: t('creditScore.statHistoryChange'),
      value: historyLoadFailed.value ? NO_DATA : totalChange > 0 ? `+${totalChange}` : String(totalChange),
      unit: t('creditScore.statScoreUnit'),
      delta: historyLoadFailed.value
        ? t('creditScore.loadHistoryFailed')
        : t('creditScore.statHistoryHint', { total: total.value, bonus }),
      tone: historyLoadFailed.value
        ? ('neu' as const)
        : totalChange > 0 ? ('pos' as const) : totalChange < 0 ? ('neg' as const) : ('neu' as const),
      icon: TrendCharts,
    },
    {
      label: t('creditScore.statTopScore'),
      value: rankingLoadFailed.value ? NO_DATA : topScore,
      unit: t('creditScore.statScoreUnit'),
      delta: rankingLoadFailed.value
        ? t('creditScore.loadRankingFailed')
        : t('creditScore.statRankingHint', { count: ranking.length, restricted }),
      tone: 'neu' as const,
      icon: Trophy,
    },
  ]
})

onMounted(() => {
  loadScore()
  loadHistory()
  loadRanking()
})

// ---------- 你的信誉分影响（D-16-03） ----------

/**
 * 准入判定全部来自 `creditConsequence()`（`utils/creditConsequence.ts`）。
 *
 * 页面**不写 40 / 20 这两个数字**：阈值只在纯函数里出现一次，与后端
 * `CreditScoreService#checkThresholds` 对齐。若在这里再写一遍，改一处忘另一处，
 * 用户就会看到「页面说可交易、点了被 4012 拒绝」（T-16-14）。
 *
 * 分数缺失时 `band === 'unknown'`，界面如实说「无法判断」，不猜成可交易。
 */
const consequence = computed(() => creditConsequence(scoreData.value?.score ?? null))

const consequenceStatusText = computed(() => {
  switch (consequence.value.band) {
    case 'frozen':
      return t('creditScore.impactStatusFrozen')
    case 'restricted':
      return t('creditScore.impactStatusRestricted')
    case 'normal':
      return t('creditScore.impactStatusNormal')
    default:
      return t('creditScore.impactEmptyText')
  }
})

const consequenceBandText = computed(() => {
  switch (consequence.value.band) {
    case 'frozen':
      return t('creditScore.impactBandFrozen')
    case 'restricted':
      return t('creditScore.impactBandRestricted')
    case 'normal':
      return t('creditScore.impactBandNormal')
    default:
      return t('creditScore.impactEmptyText')
  }
})

/** 命中的那一条后果（只展示一条，避免用户在一堆规则里猜自己犯了哪条） */
const consequenceHitText = computed(() => {
  switch (consequence.value.band) {
    case 'frozen':
      return t('creditScore.impactRuleFrozen')
    case 'restricted':
      return t('creditScore.impactRuleRestricted')
    case 'normal':
      return t('creditScore.impactRuleTrade')
    default:
      return t('creditScore.impactEmptyText')
  }
})

/** 状态标签色调：与页面既有 level 标签同一套 EP 语义色 */
const consequenceTone = computed(() => {
  switch (consequence.value.band) {
    case 'frozen':
      return 'danger'
    case 'restricted':
      return 'warning'
    case 'normal':
      return 'success'
    default:
      return 'info'
  }
})

const lastEvaluatedText = computed(() => {
  const time = formatDateTime(scoreData.value?.lastEvaluatedAt)
  return time ? t('creditScore.impactLastEvaluated', { time }) : ''
})

/** 「查看受限原因」展开态：默认收起，点击展开 */
const reasonVisible = ref(false)

const toggleReason = () => {
  reasonVisible.value = !reasonVisible.value
}

/**
 * 「去交易」：与工作台卡片 ③ 同一目的地（`/enterprise/trading/market`）。
 * 这是业务出口（去看盘口/挂单），不是「返回工作台」这类通用返回链。
 */
const goToTrading = () => {
  router.push('/enterprise/trading/market')
}
</script>

<template>
  <section class="credit-score-page pen-enter">
    <PageHeader
      :title="t('creditScore.title')"
      :description="t('creditScore.description')"
      :crumbs="[t('creditScore.breadcrumbAsset'), t('creditScore.breadcrumbCredit')]"
    />

    <PageHint :text="t('pageHints.creditScore')" />

    <StatStrip :items="overviewStats" :loading="scoreLoading || historyLoading" />

    <DataPanel
      :title="t('creditScore.currentScore')"
      :meta="t('creditScore.panelScoreMeta')"
    >
      <div class="score-display" v-loading="scoreLoading">
        <div v-if="scoreData" class="score-main">
          <div class="score-value">{{ scoreData.score || 0 }}</div>
          <el-tag :type="getScoreLevelType(scoreData.level)" size="large" class="score-level">
            {{ getScoreLevelText(scoreData.level) }}
          </el-tag>
          <span class="score-term"><TermTip term="creditScore" /></span>
        </div>
        <div v-if="scoreData" class="score-meta">
          <span>{{ t('creditScore.updateTime') }}: {{ formatDateTime(scoreData.lastEvaluatedAt) || '-' }}</span>
        </div>
        <el-empty v-else :description="scoreLoadFailed ? t('creditScore.loadScoreFailed') : t('creditScore.emptyText')" />
      </div>
    </DataPanel>

    <DataPanel
      :title="t('creditScore.scoreHistory')"
      :meta="historyLoadFailed ? t('creditScore.loadHistoryFailed') : t('creditScore.panelHistoryMeta', { total })"
      :error="historyLoadFailed"
      @retry="loadHistory"
    >
      <el-table
        :data="historyData"
        :empty-text="historyLoadFailed ? t('creditScore.loadHistoryFailed') : undefined"
        v-loading="historyLoading"
      >
        <el-table-column :label="t('common.colIndex')" width="80">
          <template #default="scope">
            {{ (currentPage - 1) * pageSize + scope.$index + 1 }}
          </template>
        </el-table-column>
        <el-table-column prop="eventType" :label="t('creditScore.colEventType')" min-width="140">
          <template #default="{ row }">
            <el-tag :type="getEventTypeTag(row.eventType)">
              {{ getEventTypeLabel(row) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="pointsChanged" :label="t('creditScore.colChangeValue')" min-width="100">
          <template #default="{ row }">
            <span :class="row.pointsChanged >= 0 ? 'positive' : 'negative'">
              {{ row.pointsChanged >= 0 ? '+' : '' }}{{ row.pointsChanged }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="eventDescription" :label="t('creditScore.colReason')" min-width="200" show-overflow-tooltip />
        <el-table-column prop="triggeredAt" :label="t('creditScore.colTime')" min-width="170">
          <template #default="{ row }">
            {{ formatDateTime(row.triggeredAt) }}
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

    <DataPanel
      :title="t('creditScore.scoreRanking')"
      :meta="rankingLoadFailed ? t('creditScore.loadRankingFailed') : t('creditScore.panelRankingMeta', { count: rankingData.length })"
      :error="rankingLoadFailed"
      @retry="loadRanking"
    >
      <el-table
        :data="rankingData"
        v-loading="rankingLoading"
        :empty-text="rankingLoadFailed ? t('creditScore.loadRankingFailed') : undefined"
        data-testid="credit-ranking-table"
      >
        <el-table-column :label="t('common.colIndex')" width="80">
          <template #default="scope">
            {{ scope.$index + 1 }}
          </template>
        </el-table-column>
        <el-table-column prop="enterpriseName" :label="t('creditScore.colEnterpriseName')" min-width="180" show-overflow-tooltip />
        <el-table-column prop="score" :label="t('creditScore.colRankingScore')" min-width="100" />
        <el-table-column prop="level" :label="t('creditScore.colRankingLevel')" min-width="120">
          <template #default="{ row }">
            <el-tag :type="getScoreLevelType(row.level)">
              {{ getScoreLevelText(row.level) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="tradeRestricted" :label="t('creditScore.colTradePermission')" min-width="120">
          <template #default="{ row }">
            <el-tag :type="row.tradeRestricted ? 'danger' : 'success'">
              {{ row.tradeRestricted ? t('creditScore.tradeRestricted') : t('creditScore.tradeAllowed') }}
            </el-tag>
          </template>
        </el-table-column>
      </el-table>
    </DataPanel>

    <!--
      你的信誉分影响（D-16-03）：把分数与它的后果连起来。
      四行规则里，「命中的那一条」单独成块强调；其余规则以列表常驻，
      用户不必先犯一次才知道规则存在。
    -->
    <DataPanel
      :title="t('creditScore.impactTitle')"
      :meta="consequenceStatusText"
    >
      <div class="impact" data-testid="credit-impact-section">
        <div class="impact__status">
          <span class="impact__status-label">{{ t('creditScore.impactStatusLabel') }}</span>
          <el-tag :type="consequenceTone" size="large" data-testid="credit-impact-status">
            {{ consequenceStatusText }}
          </el-tag>
          <span v-if="lastEvaluatedText" class="impact__status-time">{{ lastEvaluatedText }}</span>
        </div>

        <ul class="impact__rules">
          <li class="impact__rule">{{ t('creditScore.impactRuleTrade') }}</li>
          <li class="impact__rule">{{ t('creditScore.impactRuleRestricted') }}</li>
          <li class="impact__rule">{{ t('creditScore.impactRuleFrozen') }}</li>
          <li class="impact__rule impact__rule--recover">{{ t('creditScore.impactRuleRecover') }}</li>
        </ul>

        <!-- 命中后果：只展示当前区间对应的一条 -->
        <div class="impact__hit" :class="`impact__hit--${consequence.band}`" data-testid="credit-impact-hit">
          <span class="impact__hit-label">{{ t('creditScore.impactConsequenceLabel') }}</span>
          <span class="impact__hit-text">{{ consequenceHitText }}</span>
        </div>

        <div class="impact__actions">
          <el-button type="primary" data-testid="credit-impact-go-trading" @click="goToTrading">
            {{ t('creditScore.impactBtnTrade') }}
          </el-button>
          <el-button data-testid="credit-impact-toggle-reason" @click="toggleReason">
            {{ t('creditScore.impactBtnReason') }}
          </el-button>
        </div>

        <!-- 查看受限原因：当前分数 / 所处区间 / 命中后果 / 恢复方式，全部来自 getMyScore() -->
        <section v-if="reasonVisible" class="impact__reason" data-testid="credit-impact-reason">
          <h4 class="impact__reason-title">{{ t('creditScore.impactReasonTitle') }}</h4>
          <dl class="impact__reason-list">
            <div class="impact__reason-row">
              <dt>{{ t('creditScore.statCurrentScore') }}</dt>
              <dd>{{ scoreData?.score ?? '—' }}</dd>
            </div>
            <div class="impact__reason-row">
              <dt>{{ t('creditScore.impactBandLabel') }}</dt>
              <dd>{{ consequenceBandText }}</dd>
            </div>
            <div class="impact__reason-row">
              <dt>{{ t('creditScore.impactConsequenceLabel') }}</dt>
              <dd>{{ consequenceHitText }}</dd>
            </div>
            <div class="impact__reason-row">
              <dt>{{ t('creditScore.impactRecoverLabel') }}</dt>
              <dd>{{ t('creditScore.impactRuleRecover') }}</dd>
            </div>
          </dl>
        </section>
      </div>
    </DataPanel>
  </section>
</template>

<style scoped>
.credit-score-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.score-display {
  padding: var(--space-5) var(--space-4);
}

.score-main {
  display: flex;
  align-items: center;
  gap: var(--space-5);
  margin-bottom: var(--space-4);
}

.score-value {
  font-size: var(--fs-stat);
  font-weight: 500;
  letter-spacing: -0.02em;
  color: var(--pen-ink);
  line-height: 1;
  font-variant-numeric: tabular-nums;
}

.score-level {
  font-size: var(--fs-body);
  padding: var(--space-1) var(--space-3);
}

.score-term {
  display: inline-flex;
  align-items: center;
}

.score-meta {
  color: var(--pen-muted);
  font-size: var(--fs-sub);
}

.positive {
  color: var(--pen-success);
  font-weight: 600;
}

.negative {
  color: var(--pen-danger);
  font-weight: 600;
}

/* ---------- 你的信誉分影响 ---------- */
.impact {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  padding: var(--space-4);
}

.impact__status {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.impact__status-label {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.impact__status-time {
  font-size: var(--fs-caption);
  color: var(--pen-faint);
}

.impact__rules {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  margin: 0;
  padding: 0;
  list-style: none;
}

.impact__rule {
  position: relative;
  padding-left: var(--space-4);
  font-size: var(--fs-body);
  line-height: 1.6;
  color: var(--pen-muted);
}

.impact__rule::before {
  position: absolute;
  top: 7px;
  left: 0;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--pen-border);
  content: '';
}

.impact__rule--recover::before {
  background: var(--pen-chart);
}

.impact__hit {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  padding: var(--space-3) var(--space-4);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  background: var(--pen-sunken);
}

.impact__hit--frozen {
  background: var(--pen-danger-soft);
  border-color: var(--pen-danger-soft);
}

.impact__hit--restricted {
  background: var(--pen-warning-soft);
  border-color: var(--pen-warning-soft);
}

.impact__hit--normal {
  background: var(--pen-success-soft);
  border-color: var(--pen-success-soft);
}

.impact__hit-label {
  font-size: var(--fs-caption);
  font-weight: 500;
  letter-spacing: 0.02em;
  color: var(--pen-faint);
}

.impact__hit-text {
  font-size: var(--fs-body);
  line-height: 1.6;
  color: var(--pen-ink);
}

.impact__actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}

.impact__reason {
  padding: var(--space-3) var(--space-4);
  border: 1px solid var(--pen-border);
  border-radius: var(--radius-card);
  background: var(--pen-surface);
}

.impact__reason-title {
  margin: 0 0 var(--space-2);
  font-size: var(--fs-body);
  font-weight: 500;
  color: var(--pen-ink);
}

.impact__reason-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  margin: 0;
}

.impact__reason-row {
  display: grid;
  grid-template-columns: 110px minmax(0, 1fr);
  gap: var(--space-3);
  font-size: var(--fs-sub);
  line-height: 1.6;
}

.impact__reason-row dt {
  color: var(--pen-faint);
}

.impact__reason-row dd {
  margin: 0;
  color: var(--pen-ink);
}
</style>
