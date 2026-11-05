<script setup lang="ts">
/**
 * ==============================================================================
 * 【页面模块】：企业端 - 碳核算报告详情 (Carbon Report Detail)
 * 【路由地址】：/enterprise/carbon/reports/:id
 * 【访问权限】：ROLE_ENTERPRISE (企业用户)
 * 【界面可见功能】：
 *   1. 核算结果概览：报告编号、企业、核算周期、排放总量、直接/间接排放、配额核发与判定
 *   2. 原始数据明细：国标多参数模型结构化呈现（发电28参/电网12参）或通用范围清单
 *   3. 数字签名与防篡改：签名算法、验签状态徽标、RSA签名串及复制
 *   4. 审核历史与意见：流转时间线（草稿→送审→初审→上链）及驳回修改意见
 *   5. 佐证材料附件：凭据清单、大小、SHA-256哈希与MinIO预签名安全下载
 *   6. 链上存证状态：存证生效状态与上链时间（严格遵守Phase 8 R1安全边界，HISTORICAL_MOCK告警）
 *   7. 报告双导出操作：导出Excel标准带参文件、导出PDF矢量打印
 * 【数据来源】：
 *   - CarbonController: GET /api/v1/carbon/reports/{id} -> getReport()
 *   - CarbonController: GET /api/v1/carbon/reports/{id}/export/excel -> exportReportExcel()
 *   - FileController: GET /api/v1/file/presigned-url -> getPresignedUrl()
 * 【刻意不展示】：严禁渲染 blockchainTxHash、区块高度、背书节点或区块浏览器跳转链接（Phase 8 R1 D-10-06 / T-10-03）。
 * ==============================================================================
 */
import { ref, computed, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { getReport } from '../../api/carbon'
import type { CarbonReportResponse } from '../../types'
import PageHeader from '../../components/pen/PageHeader.vue'

const { t } = useI18n()
const route = useRoute()

const reportId = computed(() => Number(route.params.id))
const loading = ref(false)
const report = ref<CarbonReportResponse | null>(null)

const loadReport = async () => {
  if (!reportId.value) {
    report.value = null
    return
  }
  try {
    loading.value = true
    report.value = await getReport(reportId.value)
  } catch {
    // 404/403 的提示由 axios 拦截器统一弹出，这里负责页面级空态呈现
    report.value = null
  } finally {
    loading.value = false
  }
}

// 路由复用同一组件实例时 detail→detail 导航不会重新挂载，监听 id 变化重新加载
watch(reportId, () => { void loadReport() }, { immediate: true })
</script>

<template>
  <section class="detail-page pen-enter" v-loading="loading">
    <PageHeader
      :title="report?.title || t('carbonReportDetail.title')"
      :description="t('carbonReportDetail.description')"
      :crumbs="[t('carbonReportDetail.breadcrumbCarbon'), t('carbonReportDetail.breadcrumbDetail')]"
    />

    <template v-if="report">
      <!-- 六大分区卡片流将在 Task 2 展开 -->
      <div class="detail-placeholder">
        <span>#{{ report.reportNo }}</span>
      </div>
    </template>

    <el-empty v-else-if="!loading" :description="t('carbonReportDetail.notFound')">
      <router-link to="/enterprise/carbon/upload">
        <el-button type="primary">{{ t('carbonReportDetail.backToList') }}</el-button>
      </router-link>
    </el-empty>
  </section>
</template>

<style scoped>
.detail-page {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.detail-placeholder {
  padding: var(--space-4);
}
</style>
