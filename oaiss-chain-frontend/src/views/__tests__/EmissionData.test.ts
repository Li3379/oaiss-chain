// script-setup 组件不把绑定暴露进 vm 类型；测试断言用 any 视图访问。
// 注意：行首勿用 "(wrapper.vm as any)"——与上行 await 组合会触发 ASI 解析陷阱。
function vmOf(w: { vm: unknown }): Record<string, any> {
  return w.vm as Record<string, any>
}

import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const { routerPush } = vi.hoisted(() => ({ routerPush: vi.fn() }))

vi.mock('../../api/emission', () => ({
  getMyRating: vi.fn(),
  getIndustryRankings: vi.fn(),
  predictEmission: vi.fn(),
  predictGapPlan: vi.fn(),
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  return {
    ...actual,
    useRouter: () => ({ push: routerPush }),
  }
})

vi.mock('../../api/enterprise', () => ({
  getEnterpriseInfo: vi.fn(),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import EmissionData from '../enterprise/EmissionData.vue'
import { getEnterpriseInfo } from '../../api/enterprise'
import {
  getIndustryRankings,
  getMyRating,
  predictEmission,
  predictGapPlan,
} from '../../api/emission'
import type { EmissionGapPlanResponse } from '../../types'
import { ElMessage } from 'element-plus'

/** 目标年按年相对生成，避免跨年后 fixture 过期（后端 D-01 同口径）。 */
const Y = new Date().getFullYear() + 1

const gapPlanFullCoverage: EmissionGapPlanResponse = {
  enterpriseId: 1001,
  forecastYear: Y,
  coverageDays: 365,
  windowDays: 365,
  annualized: false,
  predictedEmission: 5200,
  baselineYear: Y,
  baselineIsTarget: true,
  allocatedQuota: 4000,
  gap: 1200,
  hasShortfall: true,
  settledReportCount: 1,
  skippedUnsettledReports: 0,
  source: 'model',
  insufficientDataReason: null,
  modelVersion: '1.0.0',
  confidence: 0.9,
  generatedAt: '2026-05-31T09:30:00',
}

const gapPlanPartialCoverage: EmissionGapPlanResponse = {
  ...gapPlanFullCoverage,
  coverageDays: 164,
  windowDays: 365,
  annualized: true,
  predictedEmission: 4000,
  baselineYear: Y - 1,
  baselineIsTarget: false,
  allocatedQuota: 4300,
  gap: -300,
  hasShortfall: false,
}

const gapPlanInsufficient: EmissionGapPlanResponse = {
  ...gapPlanFullCoverage,
  predictedEmission: null,
  baselineYear: null,
  baselineIsTarget: false,
  allocatedQuota: null,
  gap: null,
  hasShortfall: false,
  annualized: false,
  settledReportCount: 0,
  skippedUnsettledReports: 2,
  source: 'insufficient_data',
  insufficientDataReason: `模型预测未覆盖 ${Y} 年度`,
  modelVersion: 'fallback',
  confidence: 0,
}

const ratingRows = [
  {
    id: 1,
    enterpriseId: 1001,
    ratingYear: '2026',
    totalEmission: 100,
    emissionIntensity: 1.2,
    ratingLevel: 'A',
    ratingScore: 95,
    percentileRank: 10,
    reductionRatio: 8,
    ratedBy: 3,
    remark: 'steady decline',
    createdAt: '2026-05-01T00:00:00',
    updatedAt: '2026-05-01T00:00:00',
    deleted: false,
  },
]

const rankingRows = [
  {
    ...ratingRows[0],
    id: 2,
    enterpriseId: 2002,
    enterpriseName: 'Ranked Corp',
  },
]

const predictionResponse = {
  enterpriseId: 1001,
  confidence: 91,
  message: 'Prediction generated successfully',
  generatedAt: '2026-05-31T09:30:00',
  predictions: [
    { period: '2026-06', predictedEmission: 88 },
    { period: '2026-07', predictedEmission: 84 },
  ],
}

const stubs = {
  PageContainer: { template: '<div><slot /></div>', props: ['title', 'description'] },
  'el-card': { template: '<div class="el-card"><slot /></div>' },
  'el-form': {
    template: '<form @submit.prevent><slot /></form>',
    methods: {
      validate() { return Promise.resolve(true) },
      resetFields() {},
    },
  },
  'el-form-item': { template: '<div class="el-form-item"><slot /></div>', props: ['label', 'prop'] },
  'el-input': {
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
    props: ['modelValue', 'type', 'placeholder', 'showPassword', 'clearable', 'rows'],
    emits: ['update:modelValue'],
  },
  'el-button': {
    template: '<button :disabled="loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'size', 'loading', 'link', 'plain'],
    emits: ['click'],
  },
  'el-table': {
    template: '<table><slot /><slot name="append" /></table>',
    props: ['data', 'border', 'emptyText'],
  },
  'el-table-column': {
    template: '<td><slot :row="row" :$index="0" /></td>',
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip'],
    data() {
      return { row: rankingRows[0] }
    },
  },
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type'] },
  'el-tabs': {
    template: '<div class="el-tabs"><slot /></div>',
    props: ['modelValue'],
    emits: ['update:modelValue'],
  },
  'el-tab-pane': { template: '<div class="el-tab-pane"><slot /></div>', props: ['label', 'name', 'disabled'] },
  'el-option': {
    template: '<option :value="value"><slot /></option>',
    props: ['label', 'value'],
  },
  'el-date-picker': {
    template: '<input class="date-picker" :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" @change="$emit(\'change\', $event.target.value)" />',
    props: ['modelValue', 'type', 'valueFormat', 'placeholder'],
    emits: ['update:modelValue', 'change'],
  },
  'el-input-number': {
    template: '<input role="spinbutton" :value="modelValue ?? \'\'" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
    props: ['modelValue', 'min', 'max'],
    emits: ['update:modelValue'],
  },
  'el-alert': { template: '<div class="el-alert">{{ title }}</div>', props: ['title', 'type', 'closable', 'showIcon'] },
  'el-descriptions': { template: '<div class="el-descriptions"><slot /></div>', props: ['title', 'column', 'border'] },
  'el-descriptions-item': { template: '<div class="el-descriptions-item"><slot /></div>', props: ['label', 'span'] },
}

function mountComponent() {
  return mount(EmissionData, {
    global: {
      plugins: [createPinia()],
      stubs,
    },
  })
}

describe('EmissionData.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
    vi.mocked(getEnterpriseInfo).mockResolvedValue({ id: 1001 } as never)
    vi.mocked(getMyRating).mockResolvedValue(ratingRows)
    vi.mocked(getIndustryRankings).mockResolvedValue(rankingRows)
    vi.mocked(predictEmission).mockResolvedValue(predictionResponse as never)
    vi.mocked(predictGapPlan).mockResolvedValue(gapPlanFullCoverage)
    routerPush.mockReset()
  })

  it('loads ratings, rankings, and enterprise context on mount', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(getEnterpriseInfo).toHaveBeenCalledTimes(1)
    expect(getMyRating).toHaveBeenCalledTimes(1)
    expect(getIndustryRankings).toHaveBeenCalledWith(new Date().getFullYear())
    expect(vmOf(wrapper).predictForm.enterpriseId).toBe('1001')
    expect(vmOf(wrapper).ratings).toEqual(ratingRows)
    expect(vmOf(wrapper).rankings).toEqual(rankingRows)

    wrapper.unmount()
  })

  it('reloads rankings from the backend when the year changes', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vmOf(wrapper).rankingsYear = '2025'
    await vmOf(wrapper).loadRankings()
    await flushPromises()

    expect(getIndustryRankings).toHaveBeenLastCalledWith(2025)
    wrapper.unmount()
  })

  it('submits a prediction request using the typed enterprise ID and months', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vmOf(wrapper).predictForm.predictMonths = 9
    await vmOf(wrapper).onPredict()
    await flushPromises()

    expect(predictEmission).toHaveBeenCalledWith({
      enterpriseId: 1001,
      predictMonths: 9,
    })
    expect(vmOf(wrapper).predictResult).toEqual(predictionResponse)
    expect(ElMessage.success).toHaveBeenCalledWith('预测完成')

    wrapper.unmount()
  })

  // ==================== 年度缺口卡（REQ-R3-04 / D-05 / D-06） ====================

  it('fires predictEmission and predictGapPlan in parallel, clamping months to 12', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    // 页面允许 1-24，缺口端点 @Max(12)：必须钳制后再发。
    vmOf(wrapper).predictForm.predictMonths = 24
    await vmOf(wrapper).onPredict()
    await flushPromises()

    expect(predictEmission).toHaveBeenCalledWith({ enterpriseId: 1001, predictMonths: 24 })
    expect(predictGapPlan).toHaveBeenCalledWith({ predictMonths: 12 })
    expect(vmOf(wrapper).gapPlan).toEqual(gapPlanFullCoverage)
    wrapper.unmount()
  })

  it('renders forecastYear, predictedEmission, allocatedQuota and gap in the gap card', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain(String(Y))
    expect(text).toContain('5200')
    expect(text).toContain('4000')
    expect(text).toContain('1200')
    wrapper.unmount()
  })

  it('partial coverage stays on model source, shows numbers and the coverage note (D-05)', async () => {
    vi.mocked(predictGapPlan).mockResolvedValue(gapPlanPartialCoverage)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    const text = wrapper.text()
    // 数值照常显示——绝不因 coverageDays < windowDays 降级成 '—'
    expect(text).toContain('4000')
    expect(text).not.toContain('模型预测未覆盖')
    // 「部分覆盖（164/365 天）」：断言两个数字与「部分覆盖」，不锁整句措辞
    expect(text).toContain('部分覆盖')
    expect(text).toContain('164')
    expect(text).toContain('365')
    wrapper.unmount()
  })

  it('does not show the partial coverage note when annualized=false', async () => {
    vi.mocked(predictGapPlan).mockResolvedValue(gapPlanFullCoverage)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    expect(wrapper.text()).not.toContain('部分覆盖')
    wrapper.unmount()
  })

  it('annotates the quota row when baseline year falls back (D-06)', async () => {
    vi.mocked(predictGapPlan).mockResolvedValue(gapPlanPartialCoverage)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain(`基准年 ${Y - 1}`)
    expect(text).toContain('最近已结算年')
    wrapper.unmount()
  })

  it('does not annotate the baseline year when baselineIsTarget=true', async () => {
    vi.mocked(predictGapPlan).mockResolvedValue(gapPlanFullCoverage)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    expect(wrapper.text()).not.toContain('最近已结算年')
    wrapper.unmount()
  })

  it('buy-quota button pushes the gap to the trading market with direction 1', async () => {
    vi.mocked(predictGapPlan).mockResolvedValue(gapPlanFullCoverage)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    vmOf(wrapper).buyQuota()

    expect(routerPush).toHaveBeenCalledWith({
      path: '/enterprise/trading/market',
      query: { quantity: '1200', direction: '1' },
    })
    wrapper.unmount()
  })

  it('surplus (hasShortfall=false) shows surplus copy and no buy button', async () => {
    vi.mocked(predictGapPlan).mockResolvedValue(gapPlanPartialCoverage)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('盈余')
    expect(text).not.toContain('购买配额')
    wrapper.unmount()
  })

  it('credit-offset button navigates to the carbon-neutral projects page (D-03)', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    vmOf(wrapper).viewCreditOffset()

    expect(routerPush).toHaveBeenCalledWith('/enterprise/carbon-neutral/projects')
    wrapper.unmount()
  })

  it('insufficient_data shows dashes and the backend reason, never 0', async () => {
    vi.mocked(predictGapPlan).mockResolvedValue(gapPlanInsufficient)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('—')
    expect(text).toContain(`模型预测未覆盖 ${Y} 年度`)
    expect(wrapper.text()).not.toContain('购买配额')
    // baselineYear 为 null 时不得渲染基线注记（否则会出现「最近已结算年 null」）
    expect(wrapper.findAll('.gap-note').length).toBe(0)
    wrapper.unmount()
  })

  it('insufficientGapPlan_rendersNoSurplusConclusion', async () => {
    // G-12-1 闭环钉：后端在可信度不足时降级为 insufficient_data，
    // 前端必须只呈现原因，绝不渲染「配额盈余」这类采购结论。
    // 复用既有 gapPlanInsufficient（不重新声明同名 const），仅在本用例内覆盖原因文案。
    const insufficientReason = `基线年 ${Y} 仅 1 份已结算报告（最少需要 2 份），不足以支撑模型缺口结论`
    vi.mocked(predictGapPlan).mockResolvedValue({
      ...gapPlanInsufficient,
      insufficientDataReason: insufficientReason,
    })

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    expect(wrapper.find('.gap-surplus').exists()).toBe(false)
    expect(wrapper.text()).toContain(insufficientReason)
    expect(wrapper.text()).not.toContain('盈余')
    wrapper.unmount()
  })

  it('guards prediction when the enterprise ID is invalid', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vmOf(wrapper).predictForm.enterpriseId = ''
    await vmOf(wrapper).onPredict()

    expect(predictEmission).not.toHaveBeenCalled()
    expect(ElMessage.error).toHaveBeenCalledWith('企业ID不能为空')
    wrapper.unmount()
  })

  // ==================== 来源徽标 + 置信度口径（REQ-R3-04 / Pitfall 12） ====================

  it('gap card shows the model source badge when the backend reports source=model', async () => {
    vi.mocked(predictGapPlan).mockResolvedValue(gapPlanFullCoverage)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    const badge = wrapper.find('[data-testid="ai-source-badge"][data-source="model"]')
    expect(badge.exists()).toBe(true)
    wrapper.unmount()
  })

  it('gap card shows insufficient_data plus the backend reason, without fabricated numbers', async () => {
    vi.mocked(predictGapPlan).mockResolvedValue(gapPlanInsufficient)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    const badge = wrapper.find('[data-testid="ai-source-badge"][data-source="insufficient_data"]')
    expect(badge.exists()).toBe(true)
    // 后端原因在徽标文本区内，且不是 0 / 编造数值
    expect(badge.text()).toContain(`模型预测未覆盖 ${Y} 年度`)
    expect(badge.text()).not.toContain('0 tCO2e')
    wrapper.unmount()
  })

  it('renders confidence 0.85 as 85.0%, not 0.85% (0-1 contract)', async () => {
    vi.mocked(predictEmission).mockResolvedValue({
      ...predictionResponse,
      confidence: 0.85,
    } as never)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('85.0%')
    expect(text).not.toContain('0.85%')
    wrapper.unmount()
  })

  it('keeps legacy 0-100 confidence (91) from being amplified to 9100%', async () => {
    // beforeEach 的 fixture 就是 91
    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('91.0%')
    expect(text).not.toContain('9100')
    wrapper.unmount()
  })

  it('forecast block shows its own model badge, independent from the gap card', async () => {
    vi.mocked(predictGapPlan).mockResolvedValue(gapPlanInsufficient)

    const wrapper = mountComponent()
    await flushPromises()
    await vmOf(wrapper).onPredict()
    await flushPromises()

    // 预测有数据 => 预测徽标 model；缺口算不出 => 缺口徽标 insufficient_data。两张卡各说各的。
    expect(wrapper.find('[data-testid="ai-source-badge"][data-source="model"]').exists()).toBe(true)
    expect(
      wrapper.find('[data-testid="ai-source-badge"][data-source="insufficient_data"]').exists(),
    ).toBe(true)
    wrapper.unmount()
  })

  it('shows an error when rating loading fails', async () => {
    vi.mocked(getMyRating).mockRejectedValueOnce(new Error('network error'))

    const wrapper = mountComponent()
    await flushPromises()

    expect(ElMessage.error).toHaveBeenCalledWith('加载评级数据失败')
    wrapper.unmount()
  })
})
