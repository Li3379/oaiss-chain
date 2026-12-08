<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：管理员端 - 准入资质与专业执业证书管理 (Certificate Management)
 * 【路由地址】：/admin/certificates
 * 【访问权限】：ROLE_ADMIN (系统管理员)
 * 【界面可见功能】：
 *   1. 双 Tab 切换：企业准入证书 (Admission) / 核查员执业资格证 (Qualification)
 *   2. 证书签发对话框：选择候选企业/审核员，一键签发官方资质证书
 *   3. 证书吊销操作：针对违规主体执行吊销废止，阻断其市场操作权限
 *   4. 证书列表表格：展示持证主体、证书编号、签发时间、生效状态（有效/已吊销）
 *   5. 证书制度管理释义（页头说明行 / StatusTag）
 * 【对应后端 Controller & API】：
 *   - AdminController:
 *     * GET    /api/v1/admin/enterprise-admission              -> getEnterpriseAdmissionList()
 *     * POST   /api/v1/admin/enterprise-admission/{id}/issue   -> issueEnterpriseAdmission()
 *     * DELETE /api/v1/admin/enterprise-admission/{id}         -> revokeEnterpriseAdmission()
 *     * GET    /api/v1/admin/reviewer-qualification            -> getReviewerQualificationList()
 *     * POST   /api/v1/admin/reviewer-qualification/{id}/issue -> issueReviewerQualification()
 *     * DELETE /api/v1/admin/reviewer-qualification/{id}       -> revokeReviewerQualification()
 *   - CreditScoreController:
 *     * GET    /api/v1/credit/ranking                          -> getScoreRanking()
 * ==============================================================================
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { CircleCheck, CircleClose, Document, Stamp } from '@element-plus/icons-vue'
import {
  restoreUser,
  getEnterpriseAdmissionList,
  issueEnterpriseAdmission,
  revokeEnterpriseAdmission,
  getReviewerQualificationList,
  issueReviewerQualification,
  revokeReviewerQualification,
  getUserList,
} from '../../api/admin'
import type { EnterpriseAdmissionResponse, ReviewerQualificationResponse } from '../../types'
import { formatDateTime } from '../../utils/format'
import { creditLevelText } from '../../utils/creditLevel'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import { getRestrictedEnterprises, getScoreRanking } from '../../api/credit'
import type { CreditScoreResponse } from '../../types/credit'
import StatusTag from '../../components/StatusTag.vue'
import EmptyHint from '../../components/EmptyHint.vue'

const { t } = useI18n()

const activeTab = ref<'admission' | 'qualification' | 'restricted'>('admission')

const admissionList = ref<EnterpriseAdmissionResponse[]>([])
const admissionLoading = ref(false)
const admissionLoadFailed = ref(false)
const admissionPage = ref(1)
const admissionPageSize = ref(10)
const admissionTotal = ref(0)

const restrictedList = ref<CreditScoreResponse[]>([])
const restrictedLoading = ref(false)
const restrictedLoadFailed = ref(false)

const qualificationList = ref<ReviewerQualificationResponse[]>([])
const qualificationLoading = ref(false)
const qualificationLoadFailed = ref(false)
const qualificationPage = ref(1)
const qualificationPageSize = ref(10)
const qualificationTotal = ref(0)

const issueDialogVisible = ref(false)
const issueType = ref<'admission' | 'qualification'>('admission')
const issueForm = reactive({
  enterpriseId: '',
  reviewerId: '',
  // 企业类别随签发一并写入（D-20-01）；空串 = 不选，保持原有类别不变
  enterpriseCategory: '' as '' | 'POWER_GEN' | 'POWER_GRID',
})

/** 签发企业下拉：信誉排名提供企业名单（enterpriseId 直接可用于签发） */
const enterpriseOptions = ref<Array<{ enterpriseId: number; label: string }>>([])
const enterpriseOptionsLoading = ref(false)

async function loadEnterpriseOptions(): Promise<void> {
  enterpriseOptionsLoading.value = true
  try {
    const page = await getScoreRanking({ pageNum: 1, pageSize: 50 })
    enterpriseOptions.value = (page?.items ?? [])
      .filter((item) => item.enterpriseId)
      .map((item) => ({ enterpriseId: item.enterpriseId, label: item.enterpriseName }))
  } catch {
    enterpriseOptions.value = []
  } finally {
    enterpriseOptionsLoading.value = false
  }
}

/** 签发审核员下拉：显示姓名、所属机构与用户ID */
const reviewerOptions = ref<Array<{ reviewerId: number; label: string }>>([])
const reviewerOptionsLoading = ref(false)

async function loadReviewerOptions(): Promise<void> {
  if (typeof getUserList !== 'function') return
  reviewerOptionsLoading.value = true
  try {
    const page = await getUserList({ userType: 2, pageNum: 1, pageSize: 100 } as any)
    const list = page?.items ?? []
    reviewerOptions.value = list.map((user: any) => {
      const name = user.realName || user.username || `Reviewer #${user.id}`
      const org = user.company || user.organization || ''
      const label = org ? `${name} (${org}) - ID: ${user.id}` : `${name} - ID: ${user.id}`
      return {
        reviewerId: user.id,
        label,
      }
    })
  } catch {
    reviewerOptions.value = []
  } finally {
    reviewerOptionsLoading.value = false
  }
}

watch(issueType, () => {
  issueForm.enterpriseId = ''
  issueForm.reviewerId = ''
  issueForm.enterpriseCategory = ''
})

/** 每次打开签发弹窗都从干净状态开始，避免上一家的类别被带到下一家 */
watch(issueDialogVisible, (visible) => {
  if (visible) {
    issueForm.enterpriseCategory = ''
  }
})

async function fetchAdmissionData(): Promise<void> {
  admissionLoading.value = true
  admissionLoadFailed.value = false
  try {
    const res = await getEnterpriseAdmissionList({ pageNum: admissionPage.value, pageSize: admissionPageSize.value })
    admissionList.value = res.items
    admissionTotal.value = res.total
  } catch {
    admissionLoadFailed.value = true
    ElMessage.error(t('certificateManage.loadFailed'))
  } finally {
    admissionLoading.value = false
  }
}

async function fetchQualificationData(): Promise<void> {
  qualificationLoading.value = true
  qualificationLoadFailed.value = false
  try {
    const res = await getReviewerQualificationList({ pageNum: qualificationPage.value, pageSize: qualificationPageSize.value })
    qualificationList.value = res.items
    qualificationTotal.value = res.total
  } catch {
    qualificationLoadFailed.value = true
    ElMessage.error(t('certificateManage.loadFailed'))
  } finally {
    qualificationLoading.value = false
  }
}

function openIssueDialog(type: 'admission' | 'qualification'): void {
  issueType.value = type
  issueDialogVisible.value = true
  if (type === 'admission') {
    void loadEnterpriseOptions()
  } else {
    void loadReviewerOptions()
  }
}

function onTabChange(tab: 'admission' | 'qualification' | 'restricted'): void {
  if (tab === 'admission') {
    void fetchAdmissionData()
  } else if (tab === 'qualification') {
    void fetchQualificationData()
  } else {
    void fetchRestrictedData()
  }
}

/** 交易受限名单（R-03 公示载体）：含阈值自动限制与管理员下市企业 */
async function fetchRestrictedData(): Promise<void> {
  restrictedLoading.value = true
  restrictedLoadFailed.value = false
  try {
    restrictedList.value = await getRestrictedEnterprises() || []
  } catch {
    restrictedLoadFailed.value = true
    ElMessage.error(t('certificateManage.restrictedLoadFailed'))
  } finally {
    restrictedLoading.value = false
  }
}

/** 恢复上市：解除下市处罚 */
async function handleRestore(row: CreditScoreResponse): Promise<void> {
  if (!row.userId) {
    ElMessage.error(t('certificateManage.restrictedNoUser'))
    return
  }
  try {
    await ElMessageBox.confirm(
      t('certificateManage.restoreConfirm'),
      t('certificateManage.restoreTitle'),
      { confirmButtonText: t('common.confirm'), cancelButtonText: t('common.cancel'), type: 'warning' },
    )
    await restoreUser(row.userId)
    ElMessage.success(t('certificateManage.restoreSuccess'))
    await fetchRestrictedData()
  } catch (error) {
    if (error === 'cancel') {
      return
    }
    ElMessage.error(t('certificateManage.restoreFailed'))
    return
  }
}

async function handleIssueAdmission(): Promise<void> {
  const id = Number(issueForm.enterpriseId)
  if (!id || id <= 0) {
    ElMessage.warning(t('certificateManage.enterEnterpriseId'))
    return
  }

  try {
    await issueEnterpriseAdmission(id, issueForm.enterpriseCategory || undefined)
    ElMessage.success(t('certificateManage.issueSuccess'))
    issueDialogVisible.value = false
    issueForm.enterpriseCategory = ''
    await fetchAdmissionData()
  } catch {
    ElMessage.error(t('certificateManage.issueFailed'))
  }
}

async function handleIssueQualification(): Promise<void> {
  const id = Number(issueForm.reviewerId)
  if (!id || id <= 0) {
    ElMessage.warning(t('certificateManage.enterReviewerId'))
    return
  }

  try {
    await issueReviewerQualification(id)
    ElMessage.success(t('certificateManage.issueSuccess'))
    issueDialogVisible.value = false
    await fetchQualificationData()
  } catch {
    ElMessage.error(t('certificateManage.issueFailed'))
  }
}

/**
 * 吊销二次确认：把「为什么吊销」一并收集。
 *
 * 原先前端只弹一个「确定吗」，后端也只写 status，事后无法回答
 * 「这张证书因何被吊销」。原因可选（允许空），但必须给一次填写机会——
 * 吊销是不可逆操作，此刻不记，以后就永远记不上了。
 */
async function promptRevokeReason(): Promise<string | undefined> {
  const { value } = await ElMessageBox.prompt(
    t('certificateManage.confirmRevoke'),
    t('certificateManage.revokeTitle'),
    {
      confirmButtonText: t('common.confirm'),
      cancelButtonText: t('common.cancel'),
      type: 'warning',
      inputType: 'textarea',
      inputPlaceholder: t('certificateManage.revokeReasonPlaceholder'),
      inputValidator: (input: string) => !input || input.length <= 200
        ? true
        : t('certificateManage.revokeReasonTooLong'),
    },
  )
  const trimmed = (value || '').trim()
  return trimmed === '' ? undefined : trimmed
}

async function handleRevokeAdmission(row: EnterpriseAdmissionResponse): Promise<void> {
  try {
    const reason = await promptRevokeReason()
    await revokeEnterpriseAdmission(row.enterpriseId, reason)
    ElMessage.success(t('certificateManage.revokeSuccess'))
    await fetchAdmissionData()
  } catch (error) {
    if (error !== 'cancel') ElMessage.error(t('certificateManage.revokeFailed'))
  }
}

async function handleRevokeQualification(row: ReviewerQualificationResponse): Promise<void> {
  try {
    const reason = await promptRevokeReason()
    await revokeReviewerQualification(row.reviewerId, reason)
    ElMessage.success(t('certificateManage.revokeSuccess'))
    await fetchQualificationData()
  } catch (error) {
    if (error !== 'cancel') ElMessage.error(t('certificateManage.revokeFailed'))
  }
}

const getStatusType = (status: number) => (status === 1 ? 'success' : 'danger')
const getStatusText = (status: number) => (
  status === 1 ? t('certificateManage.active') : t('certificateManage.revoked')
)

/** 首屏统计条：全部由已加载的各 Tab 列表推导，不新增接口请求 */
const overviewStats = computed(() => {
  const admission = admissionList.value
  const activeAdmission = admission.filter((row) => Number(row.status) === 1).length
  const revokedAdmission = admission.filter((row) => Number(row.status) !== 1).length

  return [
    {
      label: t('certificateManage.statAdmission'),
      value: admissionTotal.value,
      unit: t('certificateManage.statUnitCerts'),
      delta: t('certificateManage.statAdmissionHint', { count: admission.length }),
      tone: 'neu' as const,
      icon: Document,
    },
    {
      label: t('certificateManage.statAdmissionActive'),
      value: activeAdmission,
      unit: t('certificateManage.statUnitCerts'),
      delta: t('certificateManage.statAdmissionActiveHint'),
      tone: 'pos' as const,
      icon: CircleCheck,
    },
    {
      label: t('certificateManage.statAdmissionRevoked'),
      value: revokedAdmission,
      unit: t('certificateManage.statUnitCerts'),
      delta: t('certificateManage.statAdmissionRevokedHint'),
      tone: revokedAdmission > 0 ? ('neg' as const) : ('neu' as const),
      icon: CircleClose,
    },
    {
      label: t('certificateManage.statQualification'),
      value: qualificationTotal.value,
      unit: t('certificateManage.statUnitCerts'),
      delta: t('certificateManage.statQualificationHint', { count: qualificationList.value.length }),
      tone: 'neu' as const,
      icon: Stamp,
    },
  ]
})

function onAdmissionSizeChange(size: number): void {
  admissionPageSize.value = size
  admissionPage.value = 1
  void fetchAdmissionData()
}

function onAdmissionCurrentChange(page: number): void {
  admissionPage.value = page
  void fetchAdmissionData()
}

function onQualificationSizeChange(size: number): void {
  qualificationPageSize.value = size
  qualificationPage.value = 1
  void fetchQualificationData()
}

function onQualificationCurrentChange(page: number): void {
  qualificationPage.value = page
  void fetchQualificationData()
}

/**
 * 企业 ID → 企业名称。
 *
 * 准入证书列表接口只回 enterpriseId，表格此前直接展示裸 ID，
 * 管理员无法一眼看出「这张证书是谁的」。企业名单本来就要为签发弹窗加载，
 * 这里首屏顺带加载一次并复用，把 ID 翻译成名称（映射缺失时回退显示 #ID）。
 */
const enterpriseNameById = computed(() => {
  const map = new Map<number, string>()
  for (const option of enterpriseOptions.value) {
    map.set(Number(option.enterpriseId), option.label)
  }
  return map
})

onMounted(() => {
  void fetchAdmissionData()
  void loadEnterpriseOptions()
})
</script>

<template>
  <section class="certificate-page pen-enter">
    <PageHeader
      :title="t('certificateManage.title')"
      :description="t('pageHints.certificateManage')"
      :crumbs="[t('certificateManage.breadcrumbAdmin'), t('certificateManage.breadcrumbCertificate')]"
    />

    <StatStrip :items="overviewStats" :loading="admissionLoading || qualificationLoading" />

    <el-tabs v-model="activeTab" class="certificate-tabs" @tab-change="onTabChange">
      <el-tab-pane :label="t('certificateManage.tabAdmission')" name="admission">
        <DataPanel
          :title="t('certificateManage.panelAdmissionTitle')"
          :meta="t('certificateManage.panelAdmissionMeta', { total: admissionTotal })"
          :error="admissionLoadFailed"
          @retry="fetchAdmissionData"
        >
          <template #actions>
            <el-button type="primary" @click="openIssueDialog('admission')">
              {{ t('certificateManage.issue') }}
            </el-button>
          </template>

          <el-table :data="admissionList" v-loading="admissionLoading">
            <template #empty>
              <EmptyHint
                :description="t('nextSteps.emptyCertificatesTip')"
                :action-text="t('nextSteps.emptyCertificatesAction')"
                @action="openIssueDialog('admission')"
              />
            </template>
            <el-table-column prop="id" :label="t('certificateManage.colId')" width="80" />
            <el-table-column :label="t('certificateManage.colEnterpriseName')" min-width="200">
              <template #default="{ row }">
                {{ enterpriseNameById.get(Number(row.enterpriseId)) || `#${row.enterpriseId}` }}
              </template>
            </el-table-column>
            <el-table-column prop="certificateNo" :label="t('certificateManage.colCertificateNo')" min-width="180" />
            <el-table-column prop="issuedDate" :label="t('certificateManage.colIssuedDate')" min-width="120" />
            <el-table-column prop="status" :label="t('certificateManage.colStatus')" min-width="100">
              <template #default="{ row }">
                <StatusTag :type="getStatusType(row.status)" :text="getStatusText(row.status)" />
              </template>
            </el-table-column>
            <el-table-column prop="createdAt" :label="t('certificateManage.colCreateTime')" min-width="170">
              <template #default="{ row }">
                {{ formatDateTime(row.createdAt) }}
              </template>
            </el-table-column>
            <el-table-column :label="t('certificateManage.colOperation')" width="120" fixed="right">
              <template #default="{ row }">
                <el-button v-if="row.status === 1" link type="danger" @click="handleRevokeAdmission(row)">
                  {{ t('certificateManage.revoke') }}
                </el-button>
              </template>
            </el-table-column>
          </el-table>

          <template #footer>
            <el-pagination
              v-model:current-page="admissionPage"
              v-model:page-size="admissionPageSize"
              background
              :page-sizes="[10, 20, 50]"
              layout="total, sizes, prev, pager, next, jumper"
              :total="admissionTotal"
              @size-change="onAdmissionSizeChange"
              @current-change="onAdmissionCurrentChange"
            />
          </template>
        </DataPanel>
      </el-tab-pane>

      <el-tab-pane :label="t('certificateManage.tabQualification')" name="qualification">
        <DataPanel
          :title="t('certificateManage.panelQualificationTitle')"
          :meta="t('certificateManage.panelQualificationMeta', { total: qualificationTotal })"
          :error="qualificationLoadFailed"
          @retry="fetchQualificationData"
        >
          <template #actions>
            <el-button type="primary" @click="openIssueDialog('qualification')">
              {{ t('certificateManage.issue') }}
            </el-button>
          </template>

          <el-table :data="qualificationList" v-loading="qualificationLoading">
            <template #empty>
              <EmptyHint
                :description="t('nextSteps.emptyCertificatesTip')"
                :action-text="t('nextSteps.emptyCertificatesAction')"
                @action="openIssueDialog('qualification')"
              />
            </template>
            <el-table-column prop="id" :label="t('certificateManage.colId')" width="80" />
            <el-table-column prop="reviewerId" :label="t('certificateManage.colReviewerId')" min-width="120" />
            <el-table-column prop="certificateNo" :label="t('certificateManage.colCertificateNo')" min-width="180" />
            <el-table-column prop="qualificationType" :label="t('certificateManage.colQualificationType')" min-width="150" />
            <el-table-column prop="issuedDate" :label="t('certificateManage.colIssuedDate')" min-width="120" />
            <el-table-column prop="status" :label="t('certificateManage.colStatus')" min-width="100">
              <template #default="{ row }">
                <StatusTag :type="getStatusType(row.status)" :text="getStatusText(row.status)" />
              </template>
            </el-table-column>
            <el-table-column prop="createdAt" :label="t('certificateManage.colCreateTime')" min-width="170">
              <template #default="{ row }">
                {{ formatDateTime(row.createdAt) }}
              </template>
            </el-table-column>
            <el-table-column :label="t('certificateManage.colOperation')" width="120" fixed="right">
              <template #default="{ row }">
                <el-button v-if="row.status === 1" link type="danger" @click="handleRevokeQualification(row)">
                  {{ t('certificateManage.revoke') }}
                </el-button>
              </template>
            </el-table-column>
          </el-table>

          <template #footer>
            <el-pagination
              v-model:current-page="qualificationPage"
              v-model:page-size="qualificationPageSize"
              background
              :page-sizes="[10, 20, 50]"
              layout="total, sizes, prev, pager, next, jumper"
              :total="qualificationTotal"
              @size-change="onQualificationSizeChange"
              @current-change="onQualificationCurrentChange"
            />
          </template>
        </DataPanel>
      </el-tab-pane>

      <el-tab-pane :label="t('certificateManage.tabRestricted')" name="restricted">
        <DataPanel
          :title="t('certificateManage.panelRestrictedTitle')"
          :meta="t('certificateManage.panelRestrictedMeta', { total: restrictedList.length })"
          :error="restrictedLoadFailed"
          @retry="fetchRestrictedData"
        >
          <el-table :data="restrictedList" v-loading="restrictedLoading">
            <el-table-column prop="enterpriseName" :label="t('certificateManage.colEnterpriseName')" min-width="140" />
            <el-table-column prop="score" :label="t('certificateManage.colScore')" width="90" />
            <el-table-column :label="t('certificateManage.colLevel')" width="110">
              <template #default="{ row }">{{ creditLevelText(row.level, t) }}</template>
            </el-table-column>
            <el-table-column :label="t('certificateManage.colRestrictTypes')" min-width="200">
              <template #default="{ row }">
                <el-tag v-if="row.tradeRestricted" type="warning" size="small" class="mr8">{{ t('certificateManage.restrictLowScore') }}</el-tag>
                <el-tag v-if="row.accountFrozen" type="danger" size="small" class="mr8">{{ t('certificateManage.restrictFrozen') }}</el-tag>
                <el-tag v-if="row.delisted" type="danger" size="small" class="mr8">{{ t('certificateManage.restrictDelisted') }}</el-tag>
                <span v-if="!row.tradeRestricted && !row.accountFrozen && !row.delisted">-</span>
          </template>
            </el-table-column>
            <el-table-column :label="t('common.operation')" width="140" fixed="right">
              <template #default="{ row }">
                <el-button
                  v-if="row.delisted"
                  link
                  type="primary"
                  @click="handleRestore(row)"
                >{{ t('certificateManage.restoreAction') }}</el-button>
                <span v-else>-</span>
              </template>
            </el-table-column>
          </el-table>
          <EmptyHint
            v-if="!restrictedLoading && restrictedList.length === 0"
            :description="t('certificateManage.restrictedEmpty')"
          />
        </DataPanel>
      </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="issueDialogVisible" :title="t('certificateManage.issue')" width="400px">
      <el-form v-if="issueType === 'admission'">
        <el-form-item :label="t('certificateManage.colEnterpriseId')">
          <el-select
            v-model="issueForm.enterpriseId"
            filterable
            :loading="enterpriseOptionsLoading"
            :placeholder="t('certificateManage.enterpriseSelectPlaceholder')"
            style="width: 100%"
            data-testid="issue-enterprise-select"
          >
            <el-option
              v-for="option in enterpriseOptions"
              :key="option.enterpriseId"
              :label="t('certificateManage.enterpriseOptionLabel', { name: option.label, id: option.enterpriseId })"
              :value="option.enterpriseId"
            />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('certificateManage.categoryLabel')">
          <el-select
            v-model="issueForm.enterpriseCategory"
            clearable
            :placeholder="t('certificateManage.categoryPlaceholder')"
            style="width: 100%"
            data-testid="issue-enterprise-category"
          >
            <el-option :label="t('certificateManage.categoryPowerGen')" value="POWER_GEN" />
            <el-option :label="t('certificateManage.categoryPowerGrid')" value="POWER_GRID" />
          </el-select>
          <div class="field-hint">{{ t('certificateManage.categoryHint') }}</div>
        </el-form-item>
      </el-form>
      <el-form v-else>
        <el-form-item :label="t('certificateManage.colReviewerId')">
          <el-select
            v-model="issueForm.reviewerId"
            filterable
            :loading="reviewerOptionsLoading"
            :placeholder="t('certificateManage.enterReviewerId')"
            style="width: 100%"
            data-testid="issue-reviewer-select"
          >
            <el-option
              v-for="opt in reviewerOptions"
              :key="opt.reviewerId"
              :label="opt.label"
              :value="opt.reviewerId"
            />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="issueDialogVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" @click="issueType === 'admission' ? handleIssueAdmission() : handleIssueQualification()">
          {{ t('common.confirm') }}
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.certificate-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.certificate-tabs :deep(.el-tabs__header) {
  margin-bottom: var(--space-4);
}

/* 签发弹窗内下拉的说明行（与 CarbonReportForm 的 field-hint 同形） */
.field-hint {
  margin: 4px 0 0;
  color: var(--color-text-muted);
  font-size: var(--text-xs);
  line-height: 1.6;
}
</style>
