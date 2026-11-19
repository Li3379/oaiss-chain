import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ref } from 'vue'

vi.mock('vue-i18n', () => ({
  useI18n: () => ({
    t: (key: string) => key,
    locale: ref('zh-CN'),
  }),
}))

vi.mock('../../api/carbon', () => ({
  reviewReport: vi.fn(() => Promise.resolve()),
  getReport: vi.fn(() => Promise.resolve({})),
}))

vi.mock('../../api/reviewer', () => ({
  getPendingReports: vi.fn(() => Promise.resolve({ items: [], total: 0, page: 0, size: 10, totalPages: 0 })),
  getReviewHistory: vi.fn(() => Promise.resolve({ items: [], total: 0, page: 0, size: 10, totalPages: 0 })),
  getMyReviewerQualification: vi.fn(() => Promise.resolve([])),
  getReviewerInfo: vi.fn(() => Promise.resolve(null)),
  getStatistics: vi.fn(() => Promise.resolve(null)),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import AuditList from '../auditor/AuditList.vue'
import { getReport, reviewReport } from '../../api/carbon'
import {
  getMyReviewerQualification,
  getPendingReports,
  getReviewHistory,
  getReviewerInfo,
  getStatistics,
} from '../../api/reviewer'
import { ElMessage } from 'element-plus'

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /></div>' },
  'el-space': { template: '<div class="el-space"><slot /></div>', props: ['size'] },
  'el-breadcrumb': { template: '<div class="el-breadcrumb"><slot /></div>' },
  'el-breadcrumb-item': { template: '<span class="el-breadcrumb-item"><slot /></span>' },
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
    template: '<table><slot /><slot :row="data[0] || {}" :$index="0" /><slot name="append" /></table>',
    props: ['data', 'border', 'emptyText'],
  },
  'el-table-column': {
    template: '<td><slot :row="row ?? {}" :$index="0" /></td>',
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip', 'row'],
  },
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type'] },
  'el-pagination': {
    template: '<div class="el-pagination"></div>',
    props: ['currentPage', 'pageSize', 'background', 'pageSizes', 'layout', 'total'],
    emits: ['size-change', 'current-change', 'update:current-page', 'update:page-size'],
  },
  'el-dialog': {
    template: '<div class="el-dialog" v-if="modelValue"><slot /><slot name="footer" /></div>',
    props: ['modelValue', 'title', 'width', 'destroyOnClose'],
    emits: ['update:modelValue'],
  },
  'el-radio-group': {
    template: '<div class="el-radio-group"><slot /></div>',
    props: ['modelValue'],
    emits: ['update:modelValue'],
  },
  'el-radio': {
    template: '<label class="el-radio"><slot /></label>',
    props: ['label', 'value'],
  },
  'el-tabs': {
    template: '<div class="el-tabs"><slot /></div>',
    props: ['modelValue'],
    emits: ['update:modelValue', 'tab-change'],
  },
  'el-tab-pane': {
    template: '<div class="el-tab-pane"><slot /></div>',
    props: ['label', 'name'],
  },
  'el-alert': {
    template: '<div class="el-alert" data-testid="el-alert"><slot name="title" /><slot /></div>',
    props: ['type', 'closable', 'showIcon', 'title'],
  },
  'el-skeleton': {
    template: '<div class="el-skeleton" data-testid="el-skeleton"></div>',
    props: ['rows', 'animated'],
  },
}

function mountComponent() {
  return mount(AuditList, {
    global: {
      plugins: [createPinia()],
      stubs,
    },
  })
}

const baseReport = {
  id: 10,
  reportNo: 'RPT-010',
  enterpriseId: 5,
  enterpriseName: '',
  accountingPeriod: '2026-Q1',
  title: 'Emission Report',
  reportType: 1,
  emissionData: '{}',
  totalEmission: 78,
  scope1Emission: 20,
  scope2Emission: 30,
  scope3Emission: 28,
  calculationMethod: 'GB/T',
  status: 1,
  statusText: '',
  reviewerId: 7,
  reviewerName: 'Auditor',
  reviewComment: '',
  reviewedAt: '',
  signatureData: '',
  blockchainTxHash: '',
  onChainAt: '',
  attachments: '',
  createdAt: '2026-05-31 09:00:00',
  updatedAt: '2026-05-31 09:30:00',
}

describe('AuditList.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
  })

  it('renders successfully', () => {
    const wrapper = mountComponent()
    expect(wrapper.exists()).toBe(true)
    wrapper.unmount()
  })

  it('loads pending reports and reviewer summary data on mount', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(getPendingReports).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10 })
    expect(getMyReviewerQualification).toHaveBeenCalled()
    expect(getReviewerInfo).toHaveBeenCalled()
    expect(getStatistics).toHaveBeenCalled()

    wrapper.unmount()
  })

  it('normalizes reviewer rows, statistics, and identity metadata from backend responses', async () => {
    vi.mocked(getPendingReports).mockResolvedValueOnce({
      items: [{ ...baseReport, status: '1' } as unknown as typeof baseReport],
      total: 12,
      page: 0,
      size: 10,
      totalPages: 2,
    })
    vi.mocked(getMyReviewerQualification).mockResolvedValueOnce([
      {
        id: 3,
        reviewerId: 7,
        qualificationType: 'Carbon Audit',
        certificateNo: 'QUAL-001',
        issuingAuthority: 'Board',
        issuedDate: '2025-01-01',
        expiryDate: '2027-01-01',
        status: 1,
        createdAt: '2025-01-01',
        updatedAt: '2025-01-01',
      },
    ])
    vi.mocked(getReviewerInfo).mockResolvedValueOnce({
      id: 7,
      userId: 9,
      qualificationNo: 'RV-001',
      level: 2,
      organization: 'Climate Org',
      reviewableIndustries: '[]',
      completedReviews: 5,
      status: 1,
      name: 'Li Reviewer',
    })
    vi.mocked(getStatistics).mockResolvedValueOnce({
      completedReviews: 8,
      passedCount: 6,
      rejectedCount: 2,
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      tableData: Array<{ enterpriseName: string; status: number; statusText: string }>
      total: number
      qualificationStatus: { certificateNo: string } | null
      reviewerIdentityLine: string
      normalizedStatistics: { totalReviews: number; approvedCount: number; rejectedCount: number; approvalRate: string }
    }

    expect(vm.tableData[0]).toMatchObject({
      enterpriseName: 'Enterprise #5',
      status: 1,
      statusText: 'Submitted',
    })
    expect(vm.total).toBe(12)
    expect(vm.qualificationStatus?.certificateNo).toBe('QUAL-001')
    expect(vm.reviewerIdentityLine).toContain('Li Reviewer')
    expect(vm.reviewerIdentityLine).toContain('Climate Org')
    expect(vm.normalizedStatistics).toMatchObject({
      totalReviews: 8,
      approvedCount: 6,
      rejectedCount: 2,
      approvalRate: '75.0%',
    })
    wrapper.unmount()
  })

  it('shows an error message when pending report loading fails', async () => {
    vi.mocked(getPendingReports).mockRejectedValueOnce(new Error('network error'))

    const wrapper = mountComponent()
    await flushPromises()

    expect(ElMessage.error).toHaveBeenCalledWith('auditList.loadFailed')
    // 失败必须留下可见痕迹：空表格不等于「今天没有工单」
    expect((wrapper.vm as unknown as { loadFailed: boolean }).loadFailed).toBe(true)
    expect(wrapper.find('.load-failed-alert').exists()).toBe(true)
    wrapper.unmount()
  })

  it('加载资质失败时显示「暂不可用」而不是「未签发」', async () => {
    vi.mocked(getMyReviewerQualification).mockRejectedValueOnce(new Error('network error'))

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      qualificationLoadState: string
      qualificationStatus: unknown
      qualificationStatusText: string
      qualificationStatusType: string
    }

    expect(getMyReviewerQualification).toHaveBeenCalled()
    expect(vm.qualificationLoadState).toBe('failed')
    expect(vm.qualificationStatus).toBeNull()
    // 核心断言：不知道 ≠ 没有。失败态绝不得渲染成「未签发」。
    expect(vm.qualificationStatusText).toBe('certificateManage.statusUnavailable')
    expect(vm.qualificationStatusText).not.toBe('certificateManage.notIssued')
    expect(vm.qualificationStatusType).toBe('warning')
    expect(wrapper.text()).not.toContain('certificateManage.notIssued')
    wrapper.unmount()
  })

  it('资质接口返回空列表时才显示「未签发」', async () => {
    vi.mocked(getMyReviewerQualification).mockResolvedValueOnce([])

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      qualificationLoadState: string
      qualificationStatusText: string
      qualificationStatusType: string
    }

    expect(vm.qualificationLoadState).toBe('loaded')
    expect(vm.qualificationStatusText).toBe('certificateManage.notIssued')
    expect(vm.qualificationStatusType).toBe('info')
    wrapper.unmount()
  })

  it('loads review history when the tab switches to all reports', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    ;(wrapper.vm as unknown as { activeTab: string }).activeTab = 'all'
    ;(wrapper.vm as unknown as { onTabChange: () => void }).onTabChange()
    await flushPromises()

    expect(getReviewHistory).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10 })
    wrapper.unmount()
  })

  it('展示规则预检卡片，且文案明确标注非 AI 模型', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [{ ...baseReport, signatureValid: true } as unknown as typeof baseReport],
      total: 1,
      page: 0,
      size: 10,
      totalPages: 1,
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      rulePrecheck: { status: string; statusText: string; findings: string[] }
    }
    vm.openReviewDialog({ ...baseReport, signatureValid: true } as unknown as typeof baseReport)
    await flushPromises()

    const card = wrapper.find('[data-testid="rule-precheck"]')
    expect(card.exists()).toBe(true)
    // i18n 在测试里被 mock 成返回 key：标题必须是 rulePrecheckTitle 而不是任何 AI 文案
    expect(card.text()).toContain('auditList.rulePrecheckTitle')
    expect(card.text()).not.toContain('aiPreAuditTitle')
    expect(vm.rulePrecheck.status).toBe('CHECK_PASS')
    expect(vm.rulePrecheck.findings).toHaveLength(3)

    wrapper.unmount()
  })

  it('submits reviews and refreshes pending data plus statistics', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [baseReport],
      total: 1,
      page: 0,
      size: 10,
      totalPages: 1,
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewForm: { reportId: number | null; approved: boolean; comment: string }
      submitReview: () => Promise<void>
    }

    vm.openReviewDialog(baseReport)
    vm.reviewForm.comment = 'Looks good'
    await vm.submitReview()
    await flushPromises()

    expect(reviewReport).toHaveBeenCalledWith({
      reportId: 10,
      approved: true,
      comment: 'Looks good',
    })
    expect(ElMessage.success).toHaveBeenCalledWith(expect.stringContaining('auditList.approveSuccess'))
    expect(getPendingReports).toHaveBeenCalledTimes(2)
    expect(getStatistics).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  // ==================== 排放强度合理性提示（判据 6 第二半 / REQ-P-09）====================

  it('打开审核弹窗时用 getReport(row.id) 取详情并合并进 reviewingRow（强度字段来自详情响应）', async () => {
    vi.mocked(getReport).mockResolvedValueOnce({
      id: 10,
      intensityAssessable: true,
      intensityCode: 'INTENSITY_OUT_OF_RANGE',
      intensityDetail: '本报告强度 10.000000 tCO2/MWh，该机组类型年度基准 0.7894 tCO2/MWh，偏差 12.7 倍',
      intensityTco2PerMwh: 10,
    } as unknown as Awaited<ReturnType<typeof getReport>>)

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewingRow: Record<string, unknown> | null
    }
    vm.openReviewDialog(baseReport)
    await flushPromises()

    // 列表路径不含强度：必须显式取详情
    expect(getReport).toHaveBeenCalledTimes(1)
    expect(getReport).toHaveBeenCalledWith(10)
    expect(vm.reviewingRow?.intensityCode).toBe('INTENSITY_OUT_OF_RANGE')
    expect(vm.reviewingRow?.intensityAssessable).toBe(true)
    // 列表行字段仍在（合并而非替换）
    expect(vm.reviewingRow?.reportNo).toBe('RPT-010')

    wrapper.unmount()
  })

  it('getReport 加载中显示 loading，失败时回退列表行并提示且不阻塞审核按钮', async () => {
    let rejectDetail: (reason?: unknown) => void = () => {}
    vi.mocked(getReport).mockImplementationOnce(() => new Promise((_resolve, reject) => {
      rejectDetail = reject
    }) as ReturnType<typeof getReport>)

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewingRow: Record<string, unknown> | null
      reviewForm: { reportId: number | null; approved: boolean; comment: string }
    }
    vm.openReviewDialog(baseReport)
    await flushPromises()

    // 加载中：抽屉顶部有 loading 块
    expect(wrapper.find('[data-testid="intensity-loading"]').exists()).toBe(true)
    // 列表行数据已经可用（抽屉秒开）
    expect(vm.reviewingRow?.reportNo).toBe('RPT-010')

    rejectDetail(new Error('detail failed'))
    await flushPromises()

    expect(ElMessage.warning).toHaveBeenCalledWith('auditList.intensityLoadFailed')
    // 回退到列表行：审核表单仍然可用
    expect(vm.reviewingRow?.reportNo).toBe('RPT-010')
    expect(vm.reviewForm.reportId).toBe(10)
    expect(wrapper.find('[data-testid="intensity-loading"]').exists()).toBe(false)

    wrapper.unmount()
  })

  it('仅在 INTENSITY_OUT_OF_RANGE 时渲染提示块，UNAVAILABLE / NO_BENCHMARK 不渲染', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      closeReviewDialog: () => void
    }

    // 1) OUT_OF_RANGE → 渲染，文案含「不阻断审核」与「提示阈值」
    vi.mocked(getReport).mockResolvedValueOnce({
      id: 10,
      intensityAssessable: true,
      intensityCode: 'INTENSITY_OUT_OF_RANGE',
      intensityDetail: '本报告强度 10.000000 tCO2/MWh，该机组类型年度基准 0.7894 tCO2/MWh，偏差 12.7 倍',
    } as unknown as Awaited<ReturnType<typeof getReport>>)

    vm.openReviewDialog(baseReport)
    await flushPromises()

    const alert = wrapper.find('[data-testid="intensity-alert"]')
    expect(alert.exists()).toBe(true)
    expect(alert.text()).toContain('auditList.intensityAlertTitle')
    expect(alert.text()).toContain('10.000000')
    expect(alert.text()).toContain('auditList.intensityAlertNote')

    vm.closeReviewDialog()
    await flushPromises()

    // 2) INTENSITY_UNAVAILABLE（缺产量）→ 不渲染
    vi.mocked(getReport).mockResolvedValueOnce({
      id: 10,
      intensityAssessable: false,
      intensityCode: 'INTENSITY_UNAVAILABLE',
      intensityDetail: null,
    } as unknown as Awaited<ReturnType<typeof getReport>>)

    vm.openReviewDialog(baseReport)
    await flushPromises()
    expect(wrapper.find('[data-testid="intensity-alert"]').exists()).toBe(false)

    vm.closeReviewDialog()
    await flushPromises()

    // 3) INTENSITY_NO_BENCHMARK（缺基准值）→ 不渲染
    vi.mocked(getReport).mockResolvedValueOnce({
      id: 10,
      intensityAssessable: false,
      intensityCode: 'INTENSITY_NO_BENCHMARK',
      intensityDetail: null,
    } as unknown as Awaited<ReturnType<typeof getReport>>)

    vm.openReviewDialog(baseReport)
    await flushPromises()
    expect(wrapper.find('[data-testid="intensity-alert"]').exists()).toBe(false)

    wrapper.unmount()
  })

  it('快速切换报告时丢弃过期详情响应（reviewRequestSeq 序号比对）', async () => {
    const deferreds: Array<(value: unknown) => void> = []
    vi.mocked(getReport).mockImplementation(() => new Promise((resolve) => {
      deferreds.push(resolve as (value: unknown) => void)
    }) as ReturnType<typeof getReport>)

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewingRow: Record<string, unknown> | null
    }

    // 先打开报告 10，再立刻打开报告 11（第二个请求后到先返回）
    vm.openReviewDialog(baseReport)
    vm.openReviewDialog({ ...baseReport, id: 11, reportNo: 'RPT-011' })
    await flushPromises()

    expect(deferreds).toHaveLength(2)

    // 旧响应迟到：必须被丢弃，不得覆盖当前弹窗
    deferreds[0]({ id: 10, intensityCode: 'INTENSITY_OUT_OF_RANGE', intensityDetail: 'stale' })
    await flushPromises()
    expect(vm.reviewingRow?.reportNo).toBe('RPT-011')
    expect(vm.reviewingRow?.intensityCode).toBeUndefined()

    // 新响应到达：正常写入
    deferreds[1]({ id: 11, intensityCode: 'INTENSITY_NORMAL' })
    await flushPromises()
    expect(vm.reviewingRow?.reportNo).toBe('RPT-011')
    expect(vm.reviewingRow?.intensityCode).toBe('INTENSITY_NORMAL')

    wrapper.unmount()
  })
})
