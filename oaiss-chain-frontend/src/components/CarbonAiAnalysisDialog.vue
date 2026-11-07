<script setup lang="ts">
/**
 * ==============================================================================
 * 【组件模块】：企业端 - AI 智能碳盘查与排放归因分析弹窗 (AI Report Analysis Dialog)
 * 【宿主页面】：views/enterprise/CarbonUpload.vue（/enterprise/carbon/upload）
 * 【拆分依据】：D-15-13「先拆、再并」的同一思路——宿主页只保留列表与送审编排。
 *              本弹窗是纯展示 + 一次读取请求，与列表/表单无共享状态，
 *              留在宿主页会把列表页撑过计划的 700 行上限。
 * 【行为零变化】：请求参数、兜底口径、四个渲染分支（数据不足 / 请求失败 / 正常 / 加载中）
 *              与拆分前逐字等价，不新增也不删除任何判据。
 * 【对外契约】：props = visible（双向）/ report（被分析的报告）；events = update:visible
 * ==============================================================================
 */
import { ref, computed, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { CopyDocument, Cpu, Document, Lock, Search, TrendCharts } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import { getAiReportAnalysis, type AiReportAnalysisResponse } from '../api/carbon'
import type { CarbonReportResponse } from '../types'
import { useAiContext } from '../composables/useAiContext'

const props = defineProps<{
  visible: boolean
  /** 被分析的报告；为空时「重试」按钮禁用 */
  report: CarbonReportResponse | null
}>()

const emit = defineEmits<{
  (e: 'update:visible', value: boolean): void
}>()

const { t } = useI18n()
const { setAiContext } = useAiContext()

const aiAnalysisDialogVisible = computed({
  get: () => props.visible,
  set: (value: boolean) => emit('update:visible', value),
})
const aiAnalysisLoading = ref(false)
const aiAnalysisData = ref<AiReportAnalysisResponse | null>(null)
const aiAnalysisError = ref('')

const onGenerateAiAnalysis = async () => {
  const report = props.report
  if (!report) return
  // 本页表格只有 row-dblclick，没有 selection-change：上下文只挂在这两条既有操作路径上，
  // 不为了 AI 而新增选择列（会改变列结构并波及既有页面测试）。
  setAiContext({ page: 'carbon-upload', entityType: 'REPORT', entityId: report.id })
  aiAnalysisDialogVisible.value = true
  aiAnalysisLoading.value = true
  aiAnalysisData.value = null
  aiAnalysisError.value = ''

  let totalEm = Number(report.totalEmission) || 0
  let s1 = Number(report.scope1Emission) || 0
  let s2 = Number(report.scope2Emission) || 0
  let desulf = 0

  // 深度解析：若表字段为0，从结构化 emissionData 中反向提取真实排放量
  if (totalEm === 0 && report.emissionData) {
    try {
      const ed = JSON.parse(report.emissionData)
      if (typeof ed.totalEmission === 'number' && ed.totalEmission > 0) totalEm = ed.totalEmission
      if (typeof ed.scope1 === 'number' && ed.scope1 > 0) s1 = ed.scope1
      if (typeof ed.scope2 === 'number' && ed.scope2 > 0) s2 = ed.scope2
      if (typeof ed.desulf === 'number' && ed.desulf > 0) desulf = ed.desulf
      if (Array.isArray(ed.scope1)) {
        s1 = ed.scope1.reduce((sum: number, it: any) => sum + (Number(it.activity_data) || 0) * (Number(it.emission_factor) || 0), 0)
      }
      if (Array.isArray(ed.scope2)) {
        s2 = ed.scope2.reduce((sum: number, it: any) => sum + (Number(it.activity_data) || 0) * (Number(it.emission_factor) || 0), 0)
      }
      if (totalEm === 0 && (s1 > 0 || s2 > 0)) totalEm = s1 + s2
    } catch {
      // ignore
    }
  }

  // 不再用基准值兜底：没有排放量就如实上报 0，由 ML 服务返回「数据不足，无法生成诊断」
  if (totalEm === 0) {
    s1 = 0
    s2 = 0
    desulf = 0
  }

  try {
    const res = await getAiReportAnalysis({
      report_id: report.id,
      // 企业名/周期缺失时如实传空，不再用虚构的企业名与周期填充诊断文本
      enterprise_name: report.enterpriseName || '',
      accounting_period: report.accountingPeriod || '',
      total_emission: totalEm,
      scope1_emission: s1,
      scope2_emission: s2,
      desulf_emission: desulf,
      emission_details: report.emissionData,
    })
    aiAnalysisData.value = res
  } catch {
    aiAnalysisError.value = t('carbonUpload.aiAnalysisFailed')
    ElMessage.error(t('carbonUpload.aiAnalysisFailed'))
  } finally {
    aiAnalysisLoading.value = false
  }
}

const copyAiAnalysisText = () => {
  // 数据不足时不提供可复制的「报告全文」，避免把说明文字当成诊断结论传播
  if (aiAnalysisData.value?.full_text && !aiAnalysisData.value.insufficient_data) {
    navigator.clipboard.writeText(aiAnalysisData.value.full_text)
    ElMessage.success(t('carbonUpload.copiedAiAnalysis'))
  }
}

/**
 * 宿主页只需把 `visible` 置真并给出 `report`，本组件随即发起分析。
 *
 * 拆分前是宿主页 `onGenerateAiAnalysis(report)` 一个函数同时做「置真 + 请求」；
 * 拆开后若把请求留在宿主页，宿主就得反过来读本组件内部状态，等号式的双向耦合
 * 比多一次 watch 更糟。这里保持触发时机等价：
 * - `immediate: true` 覆盖「组件已挂载且 visible 一开始就是真」的情形；
 * - 由假变真时再请求；重复点「重试」走 onGenerateAiAnalysis，不依赖 visible 变化。
 */
watch(
  () => props.visible,
  (visible) => {
    if (visible && props.report) void onGenerateAiAnalysis()
  },
  { immediate: true },
)

defineExpose({ onGenerateAiAnalysis, copyAiAnalysisText })
</script>

<template>
  <el-dialog
    v-model="aiAnalysisDialogVisible"
    :title="t('carbonUpload.aiAnalysisTitle')"
    width="780px"
    destroy-on-close
  >
    <div v-loading="aiAnalysisLoading" style="min-height: 200px;">
      <!-- 数据不足：明确告知无法诊断，不渲染空报告 -->
      <el-alert
        v-if="aiAnalysisData?.insufficient_data"
        data-testid="ai-insufficient-data"
        type="warning"
        :closable="false"
        show-icon
        :title="t('carbonUpload.aiInsufficientTitle')"
        :description="aiAnalysisData.insufficient_data_reason || aiAnalysisData.summary"
      />

      <!-- 请求失败：给出可重试的提示 -->
      <el-alert
        v-else-if="aiAnalysisError"
        data-testid="ai-analysis-error"
        type="error"
        :closable="false"
        show-icon
        :title="aiAnalysisError"
      />

      <template v-else-if="aiAnalysisData">
        <div style="display: flex; align-items: center; justify-content: space-between; margin-bottom: 16px; padding: 10px 14px; background: var(--color-status-info-soft); border: 1px solid var(--color-status-info-soft); border-radius: 6px;">
          <span style="font-size: 13px; color: var(--color-chart-1); display: inline-flex; align-items: center; gap: 6px;">
            <el-icon><Cpu /></el-icon>
            <span>{{ t('carbonUpload.aiModelUsed') }}: <strong>{{ aiAnalysisData.model_used }}</strong></span>
          </span>
          <el-tag type="success" effect="plain" round>GB/T 32150-2015 准则</el-tag>
        </div>

        <!-- 执行概要 -->
        <el-card shadow="never" style="margin-bottom: 14px; border-radius: 8px;">
          <template #header>
            <div style="display: inline-flex; align-items: center; gap: 6px;">
              <el-icon color="var(--color-chart-1)" :size="15"><Document /></el-icon>
              <strong style="color: var(--color-text);">{{ t('carbonUpload.aiSummaryTitle') }}</strong>
            </div>
          </template>
          <p style="font-size: 13.5px; line-height: 1.8; color: var(--color-text-muted); margin: 0;">
            {{ aiAnalysisData.summary }}
          </p>
        </el-card>

        <!-- 关键诊断发现 -->
        <el-card shadow="never" style="margin-bottom: 14px; border-radius: 8px;">
          <template #header>
            <div style="display: inline-flex; align-items: center; gap: 6px;">
              <el-icon color="var(--color-accent)" :size="15"><Search /></el-icon>
              <strong style="color: var(--color-text);">{{ t('carbonUpload.aiKeyFindingsTitle') }}</strong>
            </div>
          </template>
          <ul style="padding-left: 20px; margin: 0; font-size: 13.5px; line-height: 1.8; color: var(--color-text-muted);">
            <li v-for="(finding, i) in aiAnalysisData.key_findings" :key="i">
              {{ finding }}
            </li>
          </ul>
        </el-card>

        <!-- 节能减排落地建议 -->
        <el-card shadow="never" style="margin-bottom: 14px; border-radius: 8px;">
          <template #header>
            <div style="display: inline-flex; align-items: center; gap: 6px;">
              <el-icon color="var(--color-status-warning)" :size="15"><TrendCharts /></el-icon>
              <strong style="color: var(--color-text);">{{ t('carbonUpload.aiSuggestionsTitle') }}</strong>
            </div>
          </template>
          <ul style="padding-left: 20px; margin: 0; font-size: 13.5px; line-height: 1.8; color: var(--color-text-muted);">
            <li v-for="(sug, i) in aiAnalysisData.reduction_suggestions" :key="i">
              {{ sug }}
            </li>
          </ul>
        </el-card>

        <!-- 区块链存证摘要哈希 -->
        <div style="padding: 10px 14px; background: var(--color-status-warning-soft); border: 1px solid var(--color-status-warning-soft); border-radius: 6px; font-size: 12px; color: var(--color-status-warning); word-break: break-all;">
          <span style="display: inline-flex; align-items: center; gap: 4px;"><el-icon><Lock /></el-icon>{{ t('carbonUpload.aiHashTip') }}: </span>
          <code>{{ aiAnalysisData.analysis_hash }}</code>
        </div>
      </template>
    </div>
    <template #footer>
      <el-button @click="aiAnalysisDialogVisible = false">{{ t('common.close') }}</el-button>
      <el-button @click="onGenerateAiAnalysis()" :loading="aiAnalysisLoading" :disabled="!report">
        {{ t('carbonUpload.retryAiAnalysis') }}
      </el-button>
      <el-button
        type="primary"
        :icon="CopyDocument"
        :disabled="!aiAnalysisData || aiAnalysisData.insufficient_data"
        @click="copyAiAnalysisText"
      >
        {{ t('carbonUpload.btnCopyAiAnalysis') }}
      </el-button>
    </template>
  </el-dialog>
</template>