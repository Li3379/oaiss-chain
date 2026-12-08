<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：管理员端 - 信誉管理与分级处置 (Credit Management)
 * 【路由地址】：/admin/credit/manage
 * 【访问权限】：ROLE_ADMIN (系统管理员)
 * 【界面可见功能】：
 *   1. 加分明细：选择企业、填写分值与该次加分的说明，二次确认后提交
 *   2. 重新评级：按企业履约行为重算信用分与等级，展示回写后的新分数
 *   3. 交易受限名单：展示被限制参与交易的企业（阈值判定在后端）
 *   4. 账户冻结名单：展示严重失信被冻结的企业
 *   5. 信誉明细：按企业分页查看历次奖惩事件流水
 * 【对应后端 Controller & API】（CreditScoreController，11 个端点一个不增一个不减）：
 *   - POST /api/v1/credit/bonus                       -> addBonus()
 *   - POST /api/v1/credit/evaluate/{id}               -> evaluateLevel()
 *   - GET  /api/v1/credit/restricted                  -> getRestrictedEnterprises()
 *   - GET  /api/v1/credit/frozen                      -> getFrozenEnterprises()
 *   - GET  /api/v1/credit/{id}/history                -> getEnterpriseCreditHistory()
 *   - GET  /api/v1/credit/ranking                     -> getScoreRanking()（企业下拉候选）
 * ==============================================================================
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { CircleCheck, Trophy, Warning } from '@element-plus/icons-vue'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import FilterBar from '../../components/pen/FilterBar.vue'
import EmptyHint from '../../components/EmptyHint.vue'
import { formatDateTime } from '../../utils/format'
import { creditLevelText } from '../../utils/creditLevel'
import {
  addBonus,
  evaluateLevel,
  getEnterpriseCreditHistory,
  getFrozenEnterprises,
  getRestrictedEnterprises,
  getScoreRanking,
} from '../../api/credit'
import type { CreditEventResponse, CreditScoreResponse } from '../../types'

const { t } = useI18n()

/** 五个能力区块各占一个 Tab；字面量联合让「新增/删除 Tab 却漏改类型」当场报错 */
const activeTab = ref<'bonus' | 'evaluate' | 'restricted' | 'frozen' | 'history'>('bonus')

/** 企业下拉候选：复用信誉排名当作企业名册，避免让管理员手输 enterpriseId */
const enterpriseOptions = ref<Array<{ enterpriseId: number; label: string }>>([])
const enterpriseOptionsLoading = ref(false)

/** 加分表单 */
const bonusForm = reactive({
  enterpriseId: '' as string | number,
  points: 1 as number,
  description: '',
})
const bonusSubmitting = ref(false)

/** 重新评级表单 */
const evaluateForm = reactive({ enterpriseId: '' as string | number })
const evaluateSubmitting = ref(false)

/** 两个处置名单 */
const restrictedList = ref<CreditScoreResponse[]>([])
const restrictedLoading = ref(false)
const restrictedLoadFailed = ref(false)
const frozenList = ref<CreditScoreResponse[]>([])
const frozenLoading = ref(false)
const frozenLoadFailed = ref(false)

/** 信誉明细分页 */
const historyList = ref<CreditEventResponse[]>([])
const historyLoading = ref(false)
const historyLoadFailed = ref(false)
const historyEnterpriseId = ref<string | number>('')
const page = ref(1)
const pageSize = ref(10)
const total = ref(0)

async function loadEnterpriseOptions(): Promise<void> {
  enterpriseOptionsLoading.value = true
  try {
    const ranking = await getScoreRanking({ pageNum: 1, pageSize: 50 })
    enterpriseOptions.value = (ranking?.items ?? [])
      .filter((item) => item.enterpriseId)
      .map((item) => ({ enterpriseId: item.enterpriseId, label: item.enterpriseName }))
  } catch {
    enterpriseOptions.value = []
    ElMessage.error(t('creditManage.optionsLoadFailed'))
  } finally {
    enterpriseOptionsLoading.value = false
  }
}

/** 交易受限名单（阈值判定在后端，前端只呈现 tradeRestricted 布尔字段） */
async function fetchRestricted(): Promise<void> {
  restrictedLoading.value = true
  restrictedLoadFailed.value = false
  try {
    restrictedList.value = await getRestrictedEnterprises() || []
  } catch {
    restrictedLoadFailed.value = true
    ElMessage.error(t('creditManage.loadFailed'))
  } finally {
    restrictedLoading.value = false
  }
}

/** 账户冻结名单 */
async function fetchFrozen(): Promise<void> {
  frozenLoading.value = true
  frozenLoadFailed.value = false
  try {
    frozenList.value = await getFrozenEnterprises() || []
  } catch {
    frozenLoadFailed.value = true
    ElMessage.error(t('creditManage.loadFailed'))
  } finally {
    frozenLoading.value = false
  }
}

async function submitBonus(): Promise<void> {
  const enterpriseId = Number(bonusForm.enterpriseId)
  const points = Number(bonusForm.points)
  const description = bonusForm.description.trim()

  if (!enterpriseId || !points || points <= 0 || !description) {
    ElMessage.warning(t('creditManage.bonusValidation'))
    return
  }

  try {
    await ElMessageBox.confirm(
      t('creditManage.bonusConfirm'),
      t('creditManage.bonusConfirmTitle'),
      { type: 'warning' },
    )
  } catch {
    return
  }

  try {
    bonusSubmitting.value = true
    const result = await addBonus({ enterpriseId, points, description })
    ElMessage.success(
      t('creditManage.bonusSuccess', {
        name: result?.enterpriseName ?? '',
        score: result?.score ?? '-',
      }),
    )
    bonusForm.enterpriseId = ''
    bonusForm.points = 1
    bonusForm.description = ''
    await Promise.all([fetchRestricted(), fetchFrozen()])
  } catch {
    ElMessage.error(t('creditManage.bonusFailed'))
  } finally {
    bonusSubmitting.value = false
  }
}

/**
 * 重新评级：按企业履约行为重算分数与等级，成功后回显新分数并刷新两个名单。
 */
async function submitEvaluate(): Promise<void> {
  const enterpriseId = Number(evaluateForm.enterpriseId)
  if (!enterpriseId) {
    ElMessage.warning(t('creditManage.bonusValidation'))
    return
  }

  try {
    await ElMessageBox.confirm(
      t('creditManage.evaluateConfirm'),
      t('creditManage.evaluateConfirmTitle'),
      { type: 'info' },
    )
  } catch {
    return
  }

  try {
    evaluateSubmitting.value = true
    const result = await evaluateLevel(enterpriseId)
    ElMessage.success(
      t('creditManage.evaluateSuccess', {
        name: result?.enterpriseName ?? '',
        score: result?.score ?? '-',
        level: creditLevelText(result?.level, t),
      }),
    )
    await Promise.all([fetchRestricted(), fetchFrozen()])
  } catch {
    ElMessage.error(t('creditManage.evaluateFailed'))
  } finally {
    evaluateSubmitting.value = false
  }
}

async function loadHistory(): Promise<void> {
  const enterpriseId = Number(historyEnterpriseId.value)
  if (!enterpriseId) return

  historyLoading.value = true
  historyLoadFailed.value = false
  try {
    const res = await getEnterpriseCreditHistory(enterpriseId, {
      pageNum: page.value,
      pageSize: pageSize.value,
    })
    historyList.value = res?.items ?? []
    total.value = res?.total ?? 0
  } catch {
    historyLoadFailed.value = true
    ElMessage.error(t('creditManage.historyLoadFailed'))
  } finally {
    historyLoading.value = false
  }
}

function onHistorySearch(): void {
  // 未选企业时 loadHistory 会直接返回，按钮点击就成了没有任何反馈的「死按钮」。
  // 这里显式提示，让「查询」始终给出前端可见的准确反馈。
  if (!Number(historyEnterpriseId.value)) {
    ElMessage.warning(t('creditManage.historySelectHint'))
    return
  }
  page.value = 1
  void loadHistory()
}

/** 「刷新」在未选企业时刷新企业下拉列表（真实后端往返），选了企业则刷新其奖惩流水 */
function onHistoryRefresh(): void {
  if (!Number(historyEnterpriseId.value)) {
    void loadEnterpriseOptions()
    return
  }
  page.value = 1
  void loadHistory()
}

/** 信誉明细选中企业即加载第一页：可见明细 Tab 时不必再点一次查询 */
function onHistoryEnterpriseChange(): void {
  page.value = 1
  historyList.value = []
  total.value = 0
  void loadHistory()
}

/** 分值变化带符号展示（加分显示 +N，扣分显示 -N） */
function formatPointsChanged(points: number | undefined): string {
  const value = Number(points ?? 0)
  return value > 0 ? `+${value}` : String(value)
}

/** 分值变化的语义色：增加为 success，减少为 danger */
function pointsTone(points: number | undefined): 'success' | 'danger' {
  const value = Number(points ?? 0)
  return value > 0 ? 'success' : 'danger'
}

function onHistorySizeChange(size: number): void {
  pageSize.value = size
  page.value = 1
  void loadHistory()
}

function onHistoryCurrentChange(current: number): void {
  page.value = current
  void loadHistory()
}

function onTabChange(tab: 'bonus' | 'evaluate' | 'restricted' | 'frozen' | 'history'): void {
  if (tab === 'restricted' && restrictedList.value.length === 0) {
    void fetchRestricted()
  } else if (tab === 'frozen' && frozenList.value.length === 0) {
    void fetchFrozen()
  } else if (tab === 'history' && historyEnterpriseId.value && historyList.value.length === 0) {
    void loadHistory()
  }
}

/** 首屏统计条：三项全部由已加载数据派生，不新增请求 */
const overviewStats = computed(() => [
  {
    label: t('creditManage.statRestricted'),
    value: restrictedList.value.length,
    unit: t('creditManage.statUnitEnterprises'),
    delta: t('creditManage.statRestrictedHint'),
    tone: restrictedList.value.length > 0 ? ('neg' as const) : ('neu' as const),
    icon: Warning,
  },
  {
    label: t('creditManage.statFrozen'),
    value: frozenList.value.length,
    unit: t('creditManage.statUnitEnterprises'),
    delta: t('creditManage.statFrozenHint'),
    tone: frozenList.value.length > 0 ? ('neg' as const) : ('neu' as const),
    icon: CircleCheck,
  },
  {
    label: t('creditManage.statCandidates'),
    value: enterpriseOptions.value.length,
    unit: t('creditManage.statUnitCandidates'),
    delta: t('creditManage.statCandidatesHint'),
    tone: 'neu' as const,
    icon: Trophy,
  },
])

onMounted(() => {
  void loadEnterpriseOptions()
  void fetchRestricted()
  void fetchFrozen()
})
</script>

<template>
  <section class="credit-manage-page pen-enter">
    <PageHeader
      :title="t('creditManage.title')"
      :description="t('creditManage.hint')"
      :crumbs="[t('creditManage.breadcrumbAdmin'), t('creditManage.breadcrumbCredit')]"
    />

    <StatStrip :items="overviewStats" :loading="restrictedLoading || frozenLoading" />

    <el-tabs v-model="activeTab" @tab-change="onTabChange">
      <el-tab-pane :label="t('creditManage.tabBonus')" name="bonus">
        <DataPanel :title="t('creditManage.panelBonusTitle')">
          <el-form label-position="top">
            <el-form-item :label="t('creditManage.selectEnterprise')">
              <el-select
                v-model="bonusForm.enterpriseId"
                filterable
                v-loading="enterpriseOptionsLoading"
                :placeholder="t('creditManage.selectEnterprise')"
                style="width: 100%"
              >
                <el-option
                  v-for="option in enterpriseOptions"
                  :key="option.enterpriseId"
                  :label="option.label"
                  :value="option.enterpriseId"
                />
              </el-select>
            </el-form-item>
            <el-form-item :label="t('creditManage.pointsLabel')">
              <el-input-number v-model="bonusForm.points" :min="1" :max="100" />
            </el-form-item>
            <el-form-item :label="t('creditManage.descriptionLabel')">
              <el-input
                v-model="bonusForm.description"
                type="textarea"
                :rows="3"
                :placeholder="t('creditManage.descriptionPlaceholder')"
              />
            </el-form-item>
            <el-button type="primary" :loading="bonusSubmitting" @click="submitBonus">
              {{ t('creditManage.bonusSubmit') }}
            </el-button>
          </el-form>
        </DataPanel>
      </el-tab-pane>

      <el-tab-pane :label="t('creditManage.tabEvaluate')" name="evaluate">
        <DataPanel :title="t('creditManage.panelEvaluateTitle')">
          <el-form label-position="top">
            <el-form-item :label="t('creditManage.selectEnterprise')">
              <el-select
                v-model="evaluateForm.enterpriseId"
                filterable
                v-loading="enterpriseOptionsLoading"
                :placeholder="t('creditManage.selectEnterprise')"
                style="width: 100%"
              >
                <el-option
                  v-for="option in enterpriseOptions"
                  :key="option.enterpriseId"
                  :label="option.label"
                  :value="option.enterpriseId"
                />
              </el-select>
            </el-form-item>
            <el-button type="primary" :loading="evaluateSubmitting" @click="submitEvaluate">
              {{ t('creditManage.evaluateSubmit') }}
            </el-button>
          </el-form>
        </DataPanel>
      </el-tab-pane>

      <el-tab-pane :label="t('creditManage.tabRestricted')" name="restricted">
        <DataPanel
          :title="t('creditManage.panelRestrictedTitle')"
          :meta="t('creditManage.panelMeta', { total: restrictedList.length })"
          :error="restrictedLoadFailed"
          @retry="fetchRestricted"
        >
          <el-table :data="restrictedList" v-loading="restrictedLoading">
            <template #empty>
              <EmptyHint :description="t('creditManage.restrictedEmpty')" />
            </template>
            <el-table-column prop="enterpriseId" :label="t('creditManage.colEnterpriseId')" min-width="120" />
            <el-table-column prop="enterpriseName" :label="t('creditManage.colEnterpriseName')" min-width="160" />
            <el-table-column prop="score" :label="t('creditManage.colScore')" width="90" />
            <el-table-column :label="t('creditManage.colLevel')" width="110">
              <template #default="{ row }">{{ creditLevelText(row.level, t) }}</template>
            </el-table-column>
            <el-table-column :label="t('creditManage.colRestrictTypes')" min-width="220">
              <template #default="{ row }">
                <el-tag v-if="row.tradeRestricted" type="warning" size="small" class="restrict-tag">
                  {{ t('creditManage.restrictLowScore') }}
                </el-tag>
                <el-tag v-if="row.accountFrozen" type="danger" size="small" class="restrict-tag">
                  {{ t('creditManage.restrictFrozen') }}
                </el-tag>
                <el-tag v-if="row.delisted" type="danger" size="small" class="restrict-tag">
                  {{ t('creditManage.restrictDelisted') }}
                </el-tag>
                <span v-if="!row.tradeRestricted && !row.accountFrozen && !row.delisted">-</span>
              </template>
            </el-table-column>
            <el-table-column :label="t('creditManage.colLastEvaluated')" min-width="170">
              <template #default="{ row }">{{ formatDateTime(row.lastEvaluatedAt) }}</template>
            </el-table-column>
          </el-table>
        </DataPanel>
      </el-tab-pane>

      <el-tab-pane :label="t('creditManage.tabFrozen')" name="frozen">
        <DataPanel
          :title="t('creditManage.panelFrozenTitle')"
          :meta="t('creditManage.panelMeta', { total: frozenList.length })"
          :error="frozenLoadFailed"
          @retry="fetchFrozen"
        >
          <el-table :data="frozenList" v-loading="frozenLoading">
            <template #empty>
              <EmptyHint :description="t('creditManage.frozenEmpty')" />
            </template>
            <el-table-column prop="enterpriseId" :label="t('creditManage.colEnterpriseId')" min-width="120" />
            <el-table-column prop="enterpriseName" :label="t('creditManage.colEnterpriseName')" min-width="160" />
            <el-table-column prop="score" :label="t('creditManage.colScore')" width="90" />
            <el-table-column :label="t('creditManage.colLevel')" width="110">
              <template #default="{ row }">{{ creditLevelText(row.level, t) }}</template>
            </el-table-column>
            <el-table-column :label="t('creditManage.colRestrictTypes')" min-width="220">
              <template #default="{ row }">
                <el-tag v-if="row.tradeRestricted" type="warning" size="small" class="restrict-tag">
                  {{ t('creditManage.restrictLowScore') }}
                </el-tag>
                <el-tag v-if="row.accountFrozen" type="danger" size="small" class="restrict-tag">
                  {{ t('creditManage.restrictFrozen') }}
                </el-tag>
                <el-tag v-if="row.delisted" type="danger" size="small" class="restrict-tag">
                  {{ t('creditManage.restrictDelisted') }}
                </el-tag>
                <span v-if="!row.tradeRestricted && !row.accountFrozen && !row.delisted">-</span>
              </template>
            </el-table-column>
            <el-table-column :label="t('creditManage.colLastEvaluated')" min-width="170">
              <template #default="{ row }">{{ formatDateTime(row.lastEvaluatedAt) }}</template>
            </el-table-column>
          </el-table>
        </DataPanel>
      </el-tab-pane>

      <el-tab-pane :label="t('creditManage.tabHistory')" name="history">
        <DataPanel
          :title="t('creditManage.panelHistoryTitle')"
          :meta="t('creditManage.panelMeta', { total })"
          :error="historyLoadFailed"
          @retry="loadHistory"
        >
          <FilterBar :aria-label="t('creditManage.filterLabel')">
            <label class="pen-field">
              <span class="pen-field__label">{{ t('creditManage.selectEnterprise') }}</span>
              <el-select
                v-model="historyEnterpriseId"
                filterable
                v-loading="enterpriseOptionsLoading"
                :placeholder="t('creditManage.selectEnterprise')"
                style="width: 240px"
                @change="onHistoryEnterpriseChange"
              >
                <el-option
                  v-for="option in enterpriseOptions"
                  :key="option.enterpriseId"
                  :label="option.label"
                  :value="option.enterpriseId"
                />
              </el-select>
            </label>
            <el-button type="primary" @click="onHistorySearch">{{ t('common.search') }}</el-button>
            <el-button @click="onHistoryRefresh">{{ t('common.refresh') }}</el-button>
          </FilterBar>

          <el-table v-if="historyEnterpriseId" :data="historyList" v-loading="historyLoading">
            <template #empty>
              <EmptyHint :description="t('creditManage.historyEmpty')" />
            </template>
            <el-table-column prop="eventTypeName" :label="t('creditManage.colEventType')" min-width="130" />
            <el-table-column prop="eventDescription" :label="t('creditManage.colEventDescription')" min-width="220" show-overflow-tooltip />
            <el-table-column :label="t('creditManage.colPointsChanged')" width="120">
              <template #default="{ row }">
                <el-tag :type="pointsTone(row.pointsChanged)" size="small">
                  {{ formatPointsChanged(row.pointsChanged) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="scoreBefore" :label="t('creditManage.colScoreBefore')" width="110" />
            <el-table-column prop="scoreAfter" :label="t('creditManage.colScoreAfter')" width="110" />
            <el-table-column prop="triggeredByName" :label="t('creditManage.colTriggeredBy')" min-width="130" />
            <el-table-column :label="t('creditManage.colTriggeredAt')" min-width="170">
              <template #default="{ row }">{{ formatDateTime(row.triggeredAt) }}</template>
            </el-table-column>
          </el-table>
          <EmptyHint v-else :description="t('creditManage.historySelectHint')" />

          <template #footer>
            <el-pagination
              v-model:current-page="page"
              v-model:page-size="pageSize"
              background
              :page-sizes="[10, 20, 50]"
              layout="total, sizes, prev, pager, next, jumper"
              :total="total"
              @size-change="onHistorySizeChange"
              @current-change="onHistoryCurrentChange"
            />
          </template>
        </DataPanel>
      </el-tab-pane>
    </el-tabs>
  </section>
</template>

<style scoped>
.credit-manage-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

/* 同一单元格内的多个处置徽标之间留出间距 */
.restrict-tag + .restrict-tag {
  margin-left: var(--space-1);
}
</style>
