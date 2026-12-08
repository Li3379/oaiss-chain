<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：管理员端 - 平台底层系统参数与安全配置 (System Config)
 * 【路由地址】：/admin/system/config
 * 【访问权限】：ROLE_ADMIN (系统管理员)
 * 【界面可见功能】：
 *   1. 系统运行配置表格：展示区块链集成开关、最大上传限制、验证码开关（全部读自后端真实配置）
 *   2. 参数检索过滤栏：支持按参数名称或说明快速搜索
 *   3. 配置参数只读安全视图与规则释义（页头说明行，含「只读」标记）
 * 【对应后端 Controller & API】：
 *   - AdminController:
 *     * GET /api/v1/admin/config      -> getConfig() 获取系统运行配置
 *     * GET /api/v1/admin/permissions -> getPermissions() 获取权限清单
 * ==============================================================================
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { CircleCheck, CircleClose, Tickets } from '@element-plus/icons-vue'
import { getConfig } from '../../api/admin'
import type { AdminConfigResponse } from '../../types'
import PageHeader from '../../components/pen/PageHeader.vue'
import StatStrip from '../../components/pen/StatStrip.vue'
import FilterBar from '../../components/pen/FilterBar.vue'
import DataPanel from '../../components/pen/DataPanel.vue'

const { t } = useI18n()

type ConfigRow = {
  id: string
  description: string
  name: string
  /** 展示用文案（布尔值已渲染成「已启用 / 已停用」） */
  value: string
  /**
   * 原始布尔值，仅供统计条推导。
   *
   * <p>统计不能从 {@link value} 反推：展示文案一旦中文化或改写，
   * 按 'true' 比较就会恒为 0（实测曾因此让「已启用开关」显示 0 个而实际有 1 个）。
   * 状态是数据，文案是表现。</p>
   */
  booleanValue: boolean | null
  updatedBy: string
}

const searchForm = reactive({
  description: '',
  name: '',
})

const loading = ref(false)
const configList = ref<ConfigRow[]>([])
const page = ref(1)
const pageSize = ref(10)

function normalizeValue(value: unknown) {
  if (value === null || value === undefined || value === '') return '-'
  // 布尔配置是开关语义，直接渲染 true/false 用户还要在脑中翻译一次
  if (typeof value === 'boolean') {
    return value ? t('systemConfig.valueEnabled') : t('systemConfig.valueDisabled')
  }
  return String(value)
}

function buildRows(config: Partial<AdminConfigResponse>): ConfigRow[] {
  const mapping: Array<{ key: string; name: string; description: string }> = [
    { key: 'enableBlockChain', name: t('systemConfig.nameEnableBlockchain'), description: t('systemConfig.descEnableBlockchain') },
    { key: 'maxUploadSize', name: t('systemConfig.nameMaxUploadSize'), description: t('systemConfig.descMaxUploadSize') },
    { key: 'enableCaptcha', name: t('systemConfig.nameEnableCaptcha'), description: t('systemConfig.descEnableCaptcha') },
  ]

  return mapping
    .filter(({ key }) => key in config)
    .map(({ key, name, description }) => ({
      id: key,
      description,
      name,
      value: normalizeValue(config[key]),
      booleanValue: typeof config[key] === 'boolean' ? (config[key] as boolean) : null,
      updatedBy: t('systemConfig.updatedByBackend'),
    }))
}

const filteredData = computed(() => {
  const description = searchForm.description.trim().toLowerCase()
  const name = searchForm.name.trim().toLowerCase()

  return configList.value.filter((item) => {
    const descriptionMatch = !description || item.description.toLowerCase().includes(description)
    // 展示名已中文化，但运维习惯按后端键名检索（maxUploadSize），
    // 因此把 id 也纳入匹配范围——否则改名后原有检索习惯直接失效。
    const nameMatch =
      !name ||
      item.name.toLowerCase().includes(name) ||
      item.id.toLowerCase().includes(name)
    return descriptionMatch && nameMatch
  })
})

const total = computed(() => filteredData.value.length)

const pagedData = computed(() => {
  const start = (page.value - 1) * pageSize.value
  return filteredData.value.slice(start, start + pageSize.value)
})

/** 首屏统计条：全部由已加载的配置项推导，不新增接口请求 */
const overviewStats = computed(() => {
  const rows = configList.value
  // 按原始布尔值统计，不按展示文案——文案中文化后按 'true' 比较会恒为 0
  const enabled = rows.filter((row) => row.booleanValue === true).length
  const disabled = rows.filter((row) => row.booleanValue === false).length

  return [
    {
      label: t('systemConfig.statTotalConfigs'),
      value: rows.length,
      unit: t('systemConfig.statUnitItems'),
      delta: t('systemConfig.statTotalHint'),
      tone: 'neu' as const,
      icon: Tickets,
    },
    {
      label: t('systemConfig.statEnabledSwitches'),
      value: enabled,
      unit: t('systemConfig.statUnitSwitches'),
      delta: t('systemConfig.statEnabledHint'),
      tone: enabled > 0 ? ('pos' as const) : ('neu' as const),
      icon: CircleCheck,
    },
    {
      label: t('systemConfig.statDisabledSwitches'),
      value: disabled,
      unit: t('systemConfig.statUnitSwitches'),
      delta: t('systemConfig.statDisabledHint'),
      tone: disabled > 0 ? ('neg' as const) : ('neu' as const),
      icon: CircleClose,
    },
  ]
})

const loadConfigs = async () => {
  try {
    loading.value = true
    const result = await getConfig()
    configList.value = buildRows(result)
  } catch {
    ElMessage.error(t('systemConfig.loadFailed'))
    configList.value = []
  } finally {
    loading.value = false
  }
}

const onQuery = () => {
  page.value = 1
  // 过滤本身是 computed 实时生效的，但「查询」按钮若只重置页码，
  // 在没有输入过滤条件时就是个无反馈的空按钮（点击后页面与接口都不动）。
  // 这里让它同时拉取一次最新配置：语义上是「按当前条件查询最新值」，
  // 也保证按钮始终有真实的后端数据往返。
  void loadConfigs()
}

const onSizeChange = (size: number) => {
  pageSize.value = size
  page.value = 1
}

const onCurrentChange = (current: number) => {
  page.value = current
}

onMounted(() => {
  loadConfigs()
})
</script>

<template>
  <section class="config-page pen-enter">
    <PageHeader
      :title="t('systemConfig.title')"
      :description="t('pageHints.systemConfig')"
      :crumbs="[t('systemConfig.breadcrumbSystem'), t('systemConfig.breadcrumbConfig')]"
    >
      <template #note>
        <el-tag type="info" size="small">{{ t('systemConfig.readOnlyTag') }}</el-tag>
      </template>
    </PageHeader>

    <StatStrip :items="overviewStats" :loading="loading" />

    <FilterBar :aria-label="t('systemConfig.filterLabel')">
      <label class="pen-field">
        <span class="pen-field__label">{{ t('systemConfig.searchDesc') }}</span>
        <el-input v-model="searchForm.description" :placeholder="t('systemConfig.enterDesc')" clearable @keyup.enter="onQuery" />
      </label>

      <label class="pen-field">
        <span class="pen-field__label">{{ t('systemConfig.searchName') }}</span>
        <el-input v-model="searchForm.name" :placeholder="t('systemConfig.enterName')" clearable @keyup.enter="onQuery" />
      </label>

      <el-button type="primary" @click="onQuery">{{ t('common.search') }}</el-button>
      <el-button @click="loadConfigs">{{ t('common.refresh') }}</el-button>
    </FilterBar>

    <DataPanel
      :title="t('systemConfig.panelTitle')"
      :meta="t('common.total', { count: total })"
    >
      <el-table :data="pagedData" v-loading="loading">
        <el-table-column prop="description" :label="t('systemConfig.searchDesc')" min-width="220" />
        <el-table-column prop="name" :label="t('systemConfig.searchName')" min-width="180" />
        <el-table-column prop="value" :label="t('systemConfig.colConfigValue')" min-width="220" show-overflow-tooltip />
        <el-table-column prop="updatedBy" :label="t('systemConfig.colUpdatedBy')" min-width="120" />
      </el-table>

      <template #footer>
        <el-pagination
          v-model:current-page="page"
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
.config-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}
</style>
