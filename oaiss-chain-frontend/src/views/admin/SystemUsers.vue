<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：管理员端 - 全平台用户与角色权限管控 (System Users)
 * 【路由地址】：/admin/system/users
 * 【访问权限】：ROLE_ADMIN (系统管理员)
 * 【界面可见功能】：
 *   1. 用户筛选工具栏：按角色（企业/审核员/第三方/管理员）、状态（启用/禁用）检索
 *   2. 用户列表表格：展示用户ID、用户名、绑定邮箱、角色徽章、启用状态与注册时间
 *   3. 账号启停操作：点击【启用】或【禁用】开关，二次确认后控制账号登录权限
 *   4. 用户类型与安全策略说明（PageHint / StatusTag）
 * 【对应后端 Controller & API】：
 *   - AdminController:
 *     * GET /api/v1/admin/users                 -> getUserList() 分页查询全量用户
 *     * PUT /api/v1/admin/users/{userId}/status -> updateUserStatus() 修改账号启停状态
 * ==============================================================================
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { CircleCheck, CircleClose, Operation, User } from '@element-plus/icons-vue'
import { createUser, delistUser, deleteUser, getUserList, restoreUser, updateUserStatus } from '../../api/admin'
import { formatDateTime } from '../../utils/format'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import FilterBar from '../../components/pen/FilterBar.vue'
import DataPanel from '../../components/pen/DataPanel.vue'
import PageHint from '../../components/PageHint.vue'
import StatusTag from '../../components/StatusTag.vue'

const { t } = useI18n()

type UserRow = {
  id: number
  username?: string
  email?: string
  userType: number
  status: number
  createdAt?: string
  delisted?: boolean
}

const searchForm = reactive<{
  userType: '' | number
  status: '' | number
  keyword: string
}>({
  userType: '',
  status: '',
  keyword: '',
})

const userTypeOptions = computed(() => [
  { label: t('systemUsers.typeAll'), value: '' },
  { label: t('systemUsers.typeEnterprise'), value: 1 },
  { label: t('systemUsers.typeAuditor'), value: 2 },
  { label: t('systemUsers.typeThirdParty'), value: 3 },
  { label: t('systemUsers.typeAdmin'), value: 4 },
])

const statusOptions = computed(() => [
  { label: t('systemUsers.typeAll'), value: '' },
  { label: t('systemUsers.statusEnabled'), value: 1 },
  { label: t('systemUsers.statusDisabled'), value: 0 },
])

const userList = ref<UserRow[]>([])
const loading = ref(false)
const loadFailed = ref(false)
const currentPage = ref(1)
const pageSize = ref(10)
const total = ref(0)

const userTypeMap = computed<Record<number, string>>(() => ({
  1: t('systemUsers.typeEnterprise'),
  2: t('systemUsers.typeAuditor'),
  3: t('systemUsers.typeThirdParty'),
  4: t('systemUsers.typeAdmin'),
}))

const fetchData = async () => {
  loading.value = true
  loadFailed.value = false
  try {
    const params = {
      page: currentPage.value,
      size: pageSize.value,
      ...(searchForm.userType !== '' && { userType: searchForm.userType }),
      ...(searchForm.status !== '' && { status: searchForm.status }),
      ...(String(searchForm.keyword).trim() !== '' && { keyword: String(searchForm.keyword).trim() }),
    }
    const response = await getUserList(params)
    userList.value = response.items || []
    total.value = response.total || 0
  } catch {
    loadFailed.value = true
    ElMessage.error(t('systemUsers.loadFailed'))
  } finally {
    loading.value = false
  }
}

const showCreateDialog = ref(false)
const submitting = ref(false)

const createForm = reactive<{
  username: string
  password: string
  confirmPassword: string
  userType: number
  realName: string
  phone: string
  email: string
}>({
  username: '',
  password: '',
  confirmPassword: '',
  userType: 1,
  realName: '',
  phone: '',
  email: '',
})

const onQuery = () => {
  currentPage.value = 1
  fetchData()
}

const onSizeChange = (size: number) => {
  pageSize.value = size
  currentPage.value = 1
  fetchData()
}

const onCurrentChange = (page: number) => {
  currentPage.value = page
  fetchData()
}

const beforeStatusChange = async (row: UserRow): Promise<boolean> => {
  const newStatus = row.status === 1 ? 0 : 1

  try {
    await ElMessageBox.confirm(
      newStatus === 1 ? t('systemUsers.confirmEnable') : t('systemUsers.confirmDisable'),
      newStatus === 1 ? t('systemUsers.enableUser') : t('systemUsers.disableUser'),
      {
        confirmButtonText: t('common.confirm'),
        cancelButtonText: t('common.cancel'),
        type: 'warning',
      },
    )

    await updateUserStatus(row.id, newStatus)
    ElMessage.success(newStatus === 1 ? t('systemUsers.enableSuccess') : t('systemUsers.disableSuccess'))
    row.status = newStatus
    await fetchData()
    return true
  } catch (error) {
    if (error === 'cancel') {
      return false
    }
    return false
  }
}

const handleStatusToggle = async (row: UserRow) => {
  await beforeStatusChange(row)
}

const getStatusType = (status: number) => (status === 1 ? 'success' : 'danger')

const getStatusText = (status: number) => (
  status === 1 ? t('systemUsers.statusEnabled') : t('systemUsers.statusDisabled')
)

/** 新增用户弹窗：审核员/管理员不可自助注册，本表单是审核员账号的唯一创建通道 */
const openCreateDialog = () => {
  createForm.username = ''
  createForm.password = ''
  createForm.confirmPassword = ''
  createForm.userType = 1
  createForm.realName = ''
  createForm.phone = ''
  createForm.email = ''
  showCreateDialog.value = true
}

const submitCreate = async () => {
  if (!createForm.username || createForm.username.length < 3) {
    ElMessage.error(t('systemUsers.usernameTooShort'))
    return
  }
  if (createForm.password.length < 6) {
    ElMessage.error(t('systemUsers.passwordTooShort'))
    return
  }
  if (createForm.password !== createForm.confirmPassword) {
    ElMessage.error(t('systemUsers.passwordMismatch'))
    return
  }
  submitting.value = true
  try {
    await createUser({
      username: createForm.username.trim(),
      password: createForm.password,
      userType: createForm.userType,
      realName: createForm.realName,
      phone: createForm.phone,
      email: createForm.email,
    })
    ElMessage.success(t('systemUsers.createSuccess'))
    showCreateDialog.value = false
    currentPage.value = 1
    await fetchData()
  } catch {
    ElMessage.error(t('systemUsers.createFailed'))
  } finally {
    submitting.value = false
  }
}

/** 删除=下线语义（原始需求：信誉分不足用户暂时退出系统）；管理员账号前后端双重拒绝 */
const handleDelete = async (row: UserRow) => {
  if (row.userType === 4) {
    ElMessage.warning(t('systemUsers.deleteAdminGuard'))
    return
  }
  try {
    await ElMessageBox.confirm(
      t('systemUsers.deleteConfirm'),
      t('systemUsers.deleteConfirmTitle'),
      {
        confirmButtonText: t('common.confirm'),
        cancelButtonText: t('common.cancel'),
        type: 'warning',
      },
    )
    await deleteUser(row.id)
    ElMessage.success(t('systemUsers.deleteSuccess'))
    await fetchData()
  } catch (error) {
    if (error === 'cancel') {
      return
    }
    ElMessage.error(t('systemUsers.deleteFailed'))
    return
  }
}

/** 下市处罚（R-03）：暂停企业碳交易资格，与禁用/删除互不替代 */
const handleDelist = async (row: UserRow, restore = false) => {
  if (row.userType !== 1) {
    ElMessage.warning(t('systemUsers.delistEnterpriseOnly'))
    return
  }
  try {
    await ElMessageBox.confirm(
      restore ? t('systemUsers.restoreConfirm') : t('systemUsers.delistConfirm'),
      restore ? t('systemUsers.restoreTitle') : t('systemUsers.delistTitle'),
      {
        confirmButtonText: t('common.confirm'),
        cancelButtonText: t('common.cancel'),
        type: 'warning',
      },
    )
    if (restore) {
      await restoreUser(row.id)
      ElMessage.success(t('systemUsers.restoreSuccess'))
    } else {
      await delistUser(row.id)
      ElMessage.success(t('systemUsers.delistSuccess'))
    }
    await fetchData()
  } catch (error) {
    if (error === 'cancel') {
      return
    }
    ElMessage.error(restore ? t('systemUsers.restoreFailed') : t('systemUsers.delistFailed'))
    return
  }
}

/** 首屏统计条：全部由已加载的本页用户数据推导，不新增接口请求 */
const overviewStats = computed(() => {
  const rows = userList.value
  const enabled = rows.filter((row) => row.status === 1).length
  const disabled = rows.filter((row) => row.status !== 1).length
  const enterprises = rows.filter((row) => row.userType === 1).length
  const privileged = rows.filter((row) => row.userType === 3 || row.userType === 4).length

  return [
    {
      label: t('systemUsers.statTotalUsers'),
      value: total.value,
      unit: t('systemUsers.statUnitUsers'),
      delta: t('systemUsers.statTotalUsersHint', { count: rows.length }),
      tone: 'neu' as const,
      icon: User,
    },
    {
      label: t('systemUsers.statEnabled'),
      value: enabled,
      unit: t('systemUsers.statUnitUsers'),
      delta: t('systemUsers.statEnabledHint'),
      tone: enabled > 0 ? ('pos' as const) : ('neu' as const),
      icon: CircleCheck,
    },
    {
      label: t('systemUsers.statDisabled'),
      value: disabled,
      unit: t('systemUsers.statUnitUsers'),
      delta: t('systemUsers.statDisabledHint'),
      tone: disabled > 0 ? ('neg' as const) : ('neu' as const),
      icon: CircleClose,
    },
    {
      label: t('systemUsers.statEnterprises'),
      value: enterprises,
      unit: t('systemUsers.statUnitEnterprises'),
      delta: t('systemUsers.statEnterprisesHint', { count: privileged }),
      tone: 'neu' as const,
      icon: Operation,
    },
  ]
})

onMounted(() => {
  fetchData()
})
</script>

<template>
  <section class="users-page pen-enter">
    <PageHeader
      :title="t('menu.userManage')"
      :description="t('systemUsers.pageDescription')"
      :crumbs="[t('systemUsers.breadcrumbSystem'), t('systemUsers.breadcrumbUsers')]"
    />

    <PageHint :text="t('pageHints.systemUsers')" />

    <StatStrip :items="overviewStats" :loading="loading" />

    <FilterBar :aria-label="t('systemUsers.filterLabel')">
      <label class="pen-field">
        <span class="pen-field__label">{{ t('systemUsers.keywordPlaceholder') }}</span>
        <el-input
          v-model="searchForm.keyword"
          :placeholder="t('systemUsers.keywordPlaceholder')"
          :maxlength="50"
          clearable
          style="width: 180px"
        />
      </label>

      <label class="pen-field">
        <span class="pen-field__label">{{ t('systemUsers.colUserType') }}</span>
        <el-select v-model="searchForm.userType" :placeholder="t('systemUsers.typeAll')" style="width: 140px" clearable>
          <el-option v-for="item in userTypeOptions" :key="item.value" :label="item.label" :value="item.value" />
        </el-select>
      </label>

      <label class="pen-field">
        <span class="pen-field__label">{{ t('common.status') }}</span>
        <el-select v-model="searchForm.status" :placeholder="t('systemUsers.typeAll')" style="width: 140px" clearable>
          <el-option v-for="item in statusOptions" :key="item.value" :label="item.label" :value="item.value" />
        </el-select>
      </label>

      <el-button type="primary" @click="onQuery">{{ t('common.search') }}</el-button>

      <el-button @click="openCreateDialog">{{ t('systemUsers.createUser') }}</el-button>
    </FilterBar>

    <el-dialog
      v-model="showCreateDialog"
      :title="t('systemUsers.createUserTitle')"
      width="520px"
      :close-on-click-modal="false"
    >
      <el-form :model="createForm" label-width="96px">
        <el-form-item :label="t('systemUsers.formUsername')">
          <el-input v-model="createForm.username" :maxlength="50" :placeholder="t('systemUsers.formUsernamePlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('systemUsers.formPassword')">
          <el-input v-model="createForm.password" type="password" show-password :maxlength="100" :placeholder="t('systemUsers.formPasswordPlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('systemUsers.formConfirmPassword')">
          <el-input v-model="createForm.confirmPassword" type="password" show-password :maxlength="100" :placeholder="t('systemUsers.formConfirmPasswordPlaceholder')" />
        </el-form-item>
        <el-form-item :label="t('systemUsers.colUserType')">
          <el-select v-model="createForm.userType" style="width: 100%">
            <el-option :label="t('systemUsers.typeEnterprise')" :value="1" />
            <el-option :label="t('systemUsers.typeAuditor')" :value="2" />
            <el-option :label="t('systemUsers.typeThirdParty')" :value="3" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('systemUsers.formRealName')">
          <el-input v-model="createForm.realName" :maxlength="50" />
        </el-form-item>
        <el-form-item :label="t('systemUsers.formPhone')">
          <el-input v-model="createForm.phone" :maxlength="20" />
        </el-form-item>
        <el-form-item :label="t('systemUsers.formEmail')">
          <el-input v-model="createForm.email" :maxlength="100" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="showCreateDialog = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="submitting" @click="submitCreate">{{ t('common.confirm') }}</el-button>
      </template>
    </el-dialog>

    <DataPanel
      :title="t('systemUsers.panelTitle')"
      :meta="t('systemUsers.panelMeta', { total })"
      :error="loadFailed"
      @retry="fetchData"
    >
      <el-table :data="userList" v-loading="loading">
        <el-table-column prop="username" :label="t('systemUsers.colUsername')" min-width="120" />
        <el-table-column prop="email" :label="t('systemUsers.colEmail')" min-width="180" />
        <el-table-column prop="userType" :label="t('systemUsers.colUserType')" min-width="120">
          <template #default="{ row }">
            {{ userTypeMap[row.userType] || '-' }}
          </template>
        </el-table-column>
        <el-table-column prop="status" :label="t('common.status')" min-width="100">
          <template #default="{ row }">
            <StatusTag :type="getStatusType(row.status)" :text="getStatusText(row.status)" />
          </template>
        </el-table-column>
        <el-table-column prop="createdAt" :label="t('common.createTime')" min-width="170">
          <template #default="{ row }">
            {{ formatDateTime(row.createdAt) }}
          </template>
        </el-table-column>
        <el-table-column :label="t('common.operation')" width="180" fixed="right">
          <template #default="{ row }">
            <el-switch
              :model-value="row.status === 1"
              :before-change="() => beforeStatusChange(row)"
              inline-prompt
              :active-text="t('systemUsers.statusEnabled')"
              :inactive-text="t('systemUsers.statusDisabled')"
              style="--el-switch-on-color: var(--color-accent);"
            />
            <el-button
              v-if="row.userType === 1"
              link
              type="warning"
              @click="handleDelist(row, false)"
            >{{ t('systemUsers.delistUser') }}</el-button>
            <el-button
              v-if="row.userType !== 4"
              link
              type="danger"
              @click="handleDelete(row)"
            >{{ t('systemUsers.deleteUser') }}</el-button>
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
  </section>
</template>

<style scoped>
.users-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
}
</style>
