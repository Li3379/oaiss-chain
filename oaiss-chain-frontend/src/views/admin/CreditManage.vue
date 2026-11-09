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
import PageHint from '../../components/PageHint.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import FilterBar from '../../components/pen/FilterBar.vue'
import EmptyHint from '../../components/EmptyHint.vue'
import { formatDateTime } from '../../utils/format'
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
const frozenList = ref<CreditScoreResponse[]>([])
const frozenLoading = ref(false)

/** 信誉明细分页 */
const historyList = ref<CreditEventResponse[]>([])
const historyLoading = ref(false)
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
  try {
    restrictedList.value = await getRestrictedEnterprises() || []
  } catch {
    ElMessage.error(t('creditManage.loadFailed'))
  } finally {
    restrictedLoading.value = false
  }
}

/** 账户冻结名单 */
async function fetchFrozen(): Promise<void> {
  frozenLoading.value = true
  try {
    frozenList.value = await getFrozenEnterprises() || []
  } catch {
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
 * 重新评级的完整交互（二次确认 + 新分数回显）在 Task 2 接线时补齐；
 * 本任务先落声明与前置校验，保证模板侧标识符先于引用存在。
 */
async function submitEvaluate(): Promise<void> {
  const enterpriseId = Number(evaluateForm.enterpriseId)
  if (!enterpriseId) {
    ElMessage.warning(t('creditManage.bonusValidation'))
    return
  }
  evaluateSubmitting.value = false
}

async function loadHistory(): Promise<void> {
  const enterpriseId = Number(historyEnterpriseId.value)
  if (!enterpriseId) return

  historyLoading.value = true
  try {
    const res = await getEnterpriseCreditHistory(enterpriseId, {
      pageNum: page.value,
      pageSize: pageSize.value,
    })
    historyList.value = res?.items ?? []
    total.value = res?.total ?? 0
  } catch {
    ElMessage.error(t('creditManage.historyLoadFailed'))
  } finally {
    historyLoading.value = false
  }
}

function onHistorySearch(): void {
  page.value = 1
  void loadHistory()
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
      :description="t('creditManage.description')"
      :crumbs="[t('creditManage.breadcrumbAdmin'), t('creditManage.breadcrumbCredit')]"
    />

    <PageHint :text="t('creditManage.hint')" />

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
          <EmptyHint :description="t('creditManage.tabEvaluate')" />
        </DataPanel>
      </el-tab-pane>

      <el-tab-pane :label="t('creditManage.tabRestricted')" name="restricted">
        <DataPanel :title="t('creditManage.panelRestrictedTitle')">
          <EmptyHint :description="t('creditManage.restrictedEmpty')" />
        </DataPanel>
      </el-tab-pane>

      <el-tab-pane :label="t('creditManage.tabFrozen')" name="frozen">
        <DataPanel :title="t('creditManage.panelFrozenTitle')">
          <EmptyHint :description="t('creditManage.frozenEmpty')" />
        </DataPanel>
      </el-tab-pane>

      <el-tab-pane :label="t('creditManage.tabHistory')" name="history">
        <DataPanel :title="t('creditManage.panelHistoryTitle')">
          <EmptyHint :description="t('creditManage.historySelectHint')" />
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
</style>
