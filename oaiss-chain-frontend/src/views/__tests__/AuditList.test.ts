import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ref } from 'vue'

vi.mock('vue-i18n', () => ({
  useI18n: () => ({
    // 默认直出 key（既有 13 条用例依赖这个行为，不能改成返回真实文案）。
    // 但带插值的调用要能把参数拼进去：`formulaLine` / `factorNoteOfficial` /
    // `reasonBasis*` / `auditList.reviewRound` 的断言就是「参数到底有没有被填」，
    // 只拿到裸 key 等于什么都没验。
    t: (key: string, params?: Record<string, unknown>) => (
      params && Object.keys(params).length > 0
        ? `${key} ${Object.entries(params).map(([k, v]) => `${k}=${String(v)}`).join(' ')}`
        : key
    ),
    // reasonText 用 te() 判断插值参数是不是「可翻译的键」（WR-01 修复）。
    // 这里恒返回 true，于是 type 参数会被再 t() 一次——测试里表现为 `type=t(<键>)`，
    // 足以证明「参数不是裸键直出」，而无需加载真实语言包。
    te: () => true,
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
import EmissionDataPanel from '../../components/EmissionDataPanel.vue'
import { getReport, reviewReport } from '../../api/carbon'
import {
  getMyReviewerQualification,
  getPendingReports,
  getReviewHistory,
  getReviewerInfo,
  getStatistics,
} from '../../api/reviewer'
import { ElMessage, ElMessageBox } from 'element-plus'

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
    // 六列对照表在 stub 下只渲染 data[0]；逐行断言必须走 vm 计算属性
    // （comparisonRows），不能数 DOM 行——这是既有事实，不是本轮的妥协。
    // data-label 把列头键透出到 DOM：真实 el-table 渲染表头，stub 不渲染，
    // 于是「列头用的是哪个 i18n 键」这条只能靠它断言（否则无法证明列存在）。
    template: '<td :data-label="label"><slot :row="row ?? {}" :$index="0" /></td>',
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip', 'row', 'align', 'headerAlign'],
  },
  'el-tag': {
    template: '<span class="el-tag"><slot /></span>',
    props: ['type', 'effect', 'size', 'closable'],
  },
  'el-collapse': {
    template: '<div class="el-collapse"><slot /></div>',
    props: ['modelValue'],
    emits: ['update:modelValue'],
  },
  'el-collapse-item': {
    // 必须同时透出 #title 与默认插槽：折叠标题（auditList.emissionDetail）与
    // 折叠体（nationalDetailHint + EmissionDataPanel）都要能被断言看到。
    // 组件用的是 `:title` 属性而不是 #title 插槽，故 stub 把它渲染进标题行。
    template: '<div class="el-collapse-item"><div class="el-collapse-item__title">{{ title }}<slot name="title" /></div><div class="el-collapse-item__content"><slot /></div></div>',
    props: ['title', 'name'],
  },
  'el-descriptions': {
    template: '<div class="el-descriptions"><slot /></div>',
    props: ['column', 'border', 'size'],
  },
  'el-descriptions-item': {
    template: '<div class="el-descriptions-item"><span class="el-descriptions-item__label">{{ label }}</span><span class="el-descriptions-item__content"><slot /></span></div>',
    props: ['label'],
  },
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

  // ==================== 审核一屏四块（REQ-S3-01..04）====================

  it('两数报告：弹窗内不出现国标参数术语，也不挂载 EmissionDataPanel', async () => {
    // 两数载荷**确实带** nationalStandardInputs（含因子三要素），但没有 templateType。
    // 这是 REQ-S3-03 要防的真实误伤：若按「有没有该节点」判断就会误挂 25 参明细面板。
    const emissionData = JSON.stringify({
      scope1: 2000,
      scope2: [{ name: '净购入电量', activity_data: 12345, emission_factor: 0.5703 }],
      nationalStandardInputs: {
        purchasedElectricity: 12345,
        electricityEmissionFactor: 0.5703,
        gridEmissionFactor: 0.5703,
        gridFactorYear: 2022,
        gridFactorSource: '生态环境部 2023-02-04 通知（环办气候函）',
      },
      dataSource: { type: 'METERED', voucherNo: 'V-001', issuer: '某机构', issuedOn: '2026-03-15' },
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      showNationalDetail: boolean
    }
    vm.openReviewDialog({ ...baseReport, emissionData } as unknown as typeof baseReport)
    await flushPromises()

    // 判据落在 templateType 上：两数载荷 → false
    expect(vm.showNationalDetail).toBe(false)
    // 整块不渲染：不是「渲染一个空的折叠项」
    expect(wrapper.find('.el-collapse').exists()).toBe(false)
    expect(wrapper.findComponent(EmissionDataPanel).exists()).toBe(false)
    // 禁用词断言（UI-SPEC Forbidden Terms 的验收原文）
    expect(wrapper.html()).not.toMatch(/国标参数|NCV|碳氧化率|基准值|低位发热量/)

    wrapper.unmount()
  })

  it('历史 25 参报告：折叠区存在且默认收起（model-value 为空数组）', async () => {
    const emissionData = JSON.stringify({
      scope1: [{ name: '原煤', activity_data: 100, emission_factor: 2.5 }],
      nationalStandardInputs: { templateType: 'POWGEN_25', rawCoalNcv: 20000, rawCoalCc: 26.18 },
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      showNationalDetail: boolean
      nationalDetailExpanded: string[]
    }
    vm.openReviewDialog({ ...baseReport, emissionData } as unknown as typeof baseReport)
    await flushPromises()

    expect(vm.showNationalDetail).toBe(true)
    expect(wrapper.find('.el-collapse').exists()).toBe(true)
    // 默认收起：展开态数组为空，否则主信息会被挤出「一屏」
    expect(vm.nationalDetailExpanded).toEqual([])
    expect(wrapper.find('.el-collapse').text()).toContain('auditList.emissionDetail')
    expect(wrapper.find('.el-collapse').text()).toContain('auditReview.nationalDetailHint')
    // 历史载荷允许在折叠区内出现原始参数（Forbidden Terms 只约束两数报告的新增文案）
    expect(wrapper.findComponent(EmissionDataPanel).exists()).toBe(true)

    wrapper.unmount()
  })

  it('来源未声明：渲染中性 chip 与说明；判据是 type，不是 voucherNo', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      hasDeclaredSource: boolean
    }

    // 只有凭证编号、没有来源类型 → 未声明（不得因 voucherNo 非空就判成已声明）
    vm.openReviewDialog({
      ...baseReport,
      dataSource: { type: '', voucherNo: 'X-1' },
      emissionData: '{}',
    } as unknown as typeof baseReport)
    await flushPromises()

    expect(vm.hasDeclaredSource).toBe(false)
    const chip = wrapper.find('[data-testid="source-undeclared"]')
    expect(chip.exists()).toBe(true)
    expect(chip.text()).toBe('auditReview.sourceUndeclared')
    expect(wrapper.text()).toContain('auditReview.sourceEmptyHint')
    // 不得渲染成 warning / danger（未声明不是违规）
    expect(wrapper.find('[data-testid="source-undeclared"]').classes()).not.toContain('el-tag--danger')
    expect(wrapper.find('.el-descriptions').exists()).toBe(false)

    wrapper.unmount()
  })

  it('来源已声明：四行 el-descriptions 可见（凭证编号为空时渲染 —）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      hasDeclaredSource: boolean
      sourceTypeLabel: string
    }
    vm.openReviewDialog({
      ...baseReport,
      dataSource: { type: 'THIRD_PARTY_REPORT', voucherNo: '', issuer: '山西省生态环境厅', issuedOn: '2026-03-15' },
      emissionData: '{}',
    } as unknown as typeof baseReport)
    await flushPromises()

    expect(vm.hasDeclaredSource).toBe(true)
    expect(vm.sourceTypeLabel).toBe('twoNumber.sourceTypeThirdPartyReport')
    expect(wrapper.find('[data-testid="source-undeclared"]').exists()).toBe(false)
    const descriptions = wrapper.find('.el-descriptions')
    expect(descriptions.exists()).toBe(true)
    // 已声明但没填凭证号是合法状态：单元格渲染 —，而不是把整块判成「未声明」
    expect(descriptions.findAll('.el-descriptions-item')).toHaveLength(4)
    expect(descriptions.text()).toContain('—')

    wrapper.unmount()
  })

  it('对照表无上期：整列 priorMissing / consistentUncomparable / deltaNotApplicable', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      comparisonRows: Array<{ prior: number | null; consistency: string; deltaText: string | null; reason: { key: string | null; literal?: string } }>
    }
    vm.openReviewDialog({
      ...baseReport,
      emissionData: '{}',
      priorEmission: null,
    } as unknown as typeof baseReport)
    await flushPromises()

    // 逐行断言走 vm 计算属性：el-table stub 只渲染 data[0]，数 DOM 行会得出错误结论
    expect(vm.comparisonRows.length).toBeGreaterThanOrEqual(3)
    expect(vm.comparisonRows.every((r) => r.prior === null)).toBe(true)
    expect(vm.comparisonRows.every((r) => r.consistency === 'uncomparable')).toBe(true)
    expect(vm.comparisonRows.every((r) => r.deltaText === null)).toBe(true)
    // 本期有值 → R6「—」；本期 null → R5「本期未申报」（R5 优先于 R6）
    for (const row of vm.comparisonRows) {
      if (row.reason.key === null) {
        expect(row.reason.literal).toBe('—')
      } else {
        expect(row.reason.key).toBe('auditReview.reasonCurrentUndeclared')
      }
    }

    wrapper.unmount()
  })

  it('scope2 算式：三要素齐全时渲染算式行；缺电量或因子时渲染不可用文案', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      closeReviewDialog: () => void
      scope2Formula: { available: boolean; text: string }
      factorNote: { kind: string; text: string }
    }

    vm.openReviewDialog({
      ...baseReport,
      emissionData: '{}',
      purchasedElectricity: 12345,
      electricityEmissionFactor: 0.5703,
      scope2Emission: 7040.3637,
      gridFactorYear: 2022,
      gridFactorSource: '生态环境部 2023-02-04 通知（环办气候函）',
    } as unknown as typeof baseReport)
    await flushPromises()

    expect(vm.scope2Formula.available).toBe(true)
    // t() 在测试里被 mock 成「key + 参数」：断言的是参数真的被填进去了
    expect(vm.scope2Formula.text).toContain('electricity=12,345')
    expect(vm.scope2Formula.text).toContain('factor=0.5703')
    expect(vm.scope2Formula.text).toContain('scope2=7,040.36')
    expect(vm.factorNote.kind).toBe('official')
    expect(vm.factorNote.text).toContain('year=2022')

    vm.closeReviewDialog()
    await flushPromises()

    // 缺因子 → 不可用，**不用 0 代替缺失**
    vm.openReviewDialog({
      ...baseReport,
      emissionData: '{}',
      purchasedElectricity: 12345,
      electricityEmissionFactor: null,
      scope2Emission: null,
    } as unknown as typeof baseReport)
    await flushPromises()

    expect(vm.scope2Formula.available).toBe(false)
    expect(vm.scope2Formula.text).toBe('auditReview.formulaUnavailable')
    expect(vm.scope2Formula.text).not.toContain('0')

    wrapper.unmount()
  })

  it('轮次 chip 用 reviewRoundOf（status=4,last=1 → 第 1 次；status=1,last=1 → 第 2 次）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      showReviewRound: number
    }

    // 被驳回（status=4, last=1）→ 第 1 次（刚走完第 1 轮）
    vm.openReviewDialog({ ...baseReport, status: 4, lastReviewRound: 1 } as unknown as typeof baseReport)
    await flushPromises()
    expect(vm.showReviewRound).toBe(1)

    // 同一 lastReviewRound，但重提待审（status=1）→ 第 2 次
    vm.openReviewDialog({ ...baseReport, status: 1, lastReviewRound: 1 } as unknown as typeof baseReport)
    await flushPromises()
    expect(vm.showReviewRound).toBe(2)

    wrapper.unmount()
  })

  it('统计条「配置 A」：completedReviews 是事件数，与 passed+rejected 不等时不被派生覆盖', async () => {
    // UI-SPEC §S6 的判别用例：10 ≠ 6 + 3。若有人把 completedReviews 改回
    // passed+rejected（配置 B），本用例立刻红——这正是它存在的意义。
    vi.mocked(getStatistics).mockResolvedValueOnce({
      completedReviews: 10,
      passedCount: 6,
      rejectedCount: 3,
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      normalizedStatistics: { totalReviews: number; approvedCount: number; rejectedCount: number; approvalRate: string }
      overviewStats: Array<{ label: string; value: unknown; unit: string; delta: string }>
    }

    expect(vm.normalizedStatistics.totalReviews).toBe(10)
    expect(vm.normalizedStatistics.approvalRate).toBe('60.0%')

    // 第 1 张卡：事件数 + 单位「次」；第 4 张卡：{count} 与百分比同分母（10）
    expect(vm.overviewStats[0]).toMatchObject({
      label: 'auditList.statTotalReviews',
      value: 10,
      unit: 'auditList.statUnitTimes',
    })
    expect(vm.overviewStats[3].delta).toBe('auditList.statPassRateHint count=10')
    // 分母不得回落到 decided（6 + 3 = 9）：那会让句子里的 N 与百分比不同基
    expect(vm.overviewStats[3].delta).not.toContain('count=9')
    // 通过/驳回两张卡仍是报告口径 + 单位「份」
    expect(vm.overviewStats[1]).toMatchObject({ value: 6, unit: 'auditList.statUnitReports' })
    expect(vm.overviewStats[2]).toMatchObject({ value: 3, unit: 'auditList.statUnitReports' })

    wrapper.unmount()
  })

  it('列表「审核轮次」列：reviewRoundOf 只读 status + lastReviewRound，不读 activeTab', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [
        { ...baseReport, status: 1, lastReviewRound: 1 } as unknown as typeof baseReport,
        { ...baseReport, id: 11, reportNo: 'RPT-011', status: 4, lastReviewRound: 1 } as unknown as typeof baseReport,
      ],
      total: 2, page: 0, size: 10, totalPages: 1,
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      activeTab: string
      tableData: Array<{ status: number; lastReviewRound?: number | null }>
      reviewRoundOf: (row: { status: number; lastReviewRound?: number | null }) => number
    }

    const resubmitted = vm.tableData[0]
    const rejected = vm.tableData[1]

    // 同一输入在两个标签页里结果相同——这是「不读 activeTab」的可执行证据
    expect(vm.reviewRoundOf(resubmitted)).toBe(2)
    expect(vm.reviewRoundOf(rejected)).toBe(1)

    vm.activeTab = 'all'
    expect(vm.reviewRoundOf(resubmitted)).toBe(2)
    expect(vm.reviewRoundOf(rejected)).toBe(1)

    // 列头已落在模板里（stub 的 el-table 只渲染 data[0]，故断言列定义键而非 DOM 表头）
    expect(wrapper.html()).toContain('auditList.colReviewRound')

    wrapper.unmount()
  })

  // ==================== 两道必填校验 + 驳回确认 + 上链失败提示（REQ-S3-04 / §S4）====================
  it('空白意见 + 通过：不调用 reviewReport，渲染行内文案，toast 保留，按钮不禁用', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [baseReport], total: 1, page: 0, size: 10, totalPages: 1,
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewForm: { reportId: number | null; approved: boolean; comment: string }
      submitReview: () => Promise<void>
      commentError: boolean
    }
    vm.openReviewDialog(baseReport)
    await flushPromises()

    vm.reviewForm.comment = '   '
    await vm.submitReview()
    await flushPromises()

    expect(reviewReport).not.toHaveBeenCalled()
    expect(vm.commentError).toBe(true)
    expect(wrapper.find('[data-testid="comment-required-inline"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="comment-required-inline"]').text()).toBe('auditReview.commentRequiredInline')
    // 既有 toast 保留（只读屏用户与既有习惯依赖它）
    expect(ElMessage.warning).toHaveBeenCalledWith('auditList.commentRequired')
    // 提交按钮保持可点：禁用而不解释是死路，行内文案已经解释了原因
    const footerButtons = wrapper.findAll('.el-dialog button')
    expect(footerButtons.some((b) => b.attributes('disabled') !== undefined)).toBe(false)

    wrapper.unmount()
  })

  it('输入内容后行内错误自动清除（留着「请填写」而用户已在写，是界面在说谎）', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [baseReport], total: 1, page: 0, size: 10, totalPages: 1,
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewForm: { reportId: number | null; approved: boolean; comment: string }
      submitReview: () => Promise<void>
      commentError: boolean
    }
    vm.openReviewDialog(baseReport)
    await flushPromises()

    await vm.submitReview()
    await flushPromises()
    expect(vm.commentError).toBe(true)

    vm.reviewForm.comment = '有依据了'
    await flushPromises()
    expect(vm.commentError).toBe(false)
    expect(wrapper.find('[data-testid="comment-required-inline"]').exists()).toBe(false)

    wrapper.unmount()
  })

  it('驳回 + 有意见：ElMessageBox.confirm 调用一次；取消时不调用 reviewReport', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [baseReport], total: 1, page: 0, size: 10, totalPages: 1,
    })
    // 用户点「取消」：ElMessageBox 的 reject 会进 catch
    vi.mocked(ElMessageBox.confirm).mockRejectedValueOnce(new Error('cancel') as never)

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewForm: { reportId: number | null; approved: boolean; comment: string }
      submitReview: () => Promise<void>
    }
    vm.openReviewDialog(baseReport)
    await flushPromises()

    vm.reviewForm.approved = false
    vm.reviewForm.comment = '发票凭证与申报量不符'
    await vm.submitReview()
    await flushPromises()

    expect(ElMessageBox.confirm).toHaveBeenCalledTimes(1)
    expect(vi.mocked(ElMessageBox.confirm).mock.calls[0][0]).toBe('auditReview.rejectConfirmBody')
    expect(vi.mocked(ElMessageBox.confirm).mock.calls[0][1]).toBe('auditReview.rejectConfirmTitle')
    expect(reviewReport).not.toHaveBeenCalled()

    wrapper.unmount()
  })

  it('驳回 + 有意见 + 确认通过：reviewReport 被调用一次', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [baseReport], total: 1, page: 0, size: 10, totalPages: 1,
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewForm: { reportId: number | null; approved: boolean; comment: string }
      submitReview: () => Promise<void>
    }
    vm.openReviewDialog(baseReport)
    await flushPromises()

    vm.reviewForm.approved = false
    vm.reviewForm.comment = '发票凭证与申报量不符'
    await vm.submitReview()
    await flushPromises()

    expect(ElMessageBox.confirm).toHaveBeenCalledTimes(1)
    expect(reviewReport).toHaveBeenCalledWith({
      reportId: 10,
      approved: false,
      comment: '发票凭证与申报量不符',
    })

    wrapper.unmount()
  })

  it('通过 + 有意见：不弹确认框（验签未失败时 confirm 不被调用）', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [{ ...baseReport, signatureValid: true }], total: 1, page: 0, size: 10, totalPages: 1,
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewForm: { reportId: number | null; approved: boolean; comment: string }
      submitReview: () => Promise<void>
    }
    vm.openReviewDialog({ ...baseReport, signatureValid: true } as unknown as typeof baseReport)
    await flushPromises()

    vm.reviewForm.approved = true
    vm.reviewForm.comment = '数据与佐证一致'
    await vm.submitReview()
    await flushPromises()

    expect(ElMessageBox.confirm).not.toHaveBeenCalled()
    expect(reviewReport).toHaveBeenCalledTimes(1)

    wrapper.unmount()
  })

  it('提交失败且响应带 message：ElMessage.error 收到的是该 message 而不是通用文案', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [baseReport], total: 1, page: 0, size: 10, totalPages: 1,
    })
    // 后端新增的空白意见拦截返回可读文案——压成「提交审核失败」会让审核员不知道改什么
    vi.mocked(reviewReport).mockRejectedValueOnce({
      response: { data: { message: '审核意见不能为空：通过或驳回都必须写明依据' } },
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewForm: { reportId: number | null; approved: boolean; comment: string }
      submitReview: () => Promise<void>
    }
    vm.openReviewDialog(baseReport)
    await flushPromises()

    vm.reviewForm.comment = '看起来没问题'
    await vm.submitReview()
    await flushPromises()

    expect(ElMessage.error).toHaveBeenCalledWith('审核意见不能为空：通过或驳回都必须写明依据')
    expect(ElMessage.error).not.toHaveBeenCalledWith('auditList.submitFailed')

    wrapper.unmount()
  })

  it('提交失败且响应无 message：回退到 auditList.submitFailed', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [baseReport], total: 1, page: 0, size: 10, totalPages: 1,
    })
    vi.mocked(reviewReport).mockRejectedValueOnce(new Error('network error') as never)

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewForm: { reportId: number | null; approved: boolean; comment: string }
      submitReview: () => Promise<void>
    }
    vm.openReviewDialog(baseReport)
    await flushPromises()

    vm.reviewForm.comment = '看起来没问题'
    await vm.submitReview()
    await flushPromises()

    expect(ElMessage.error).toHaveBeenCalledWith('auditList.submitFailed')

    wrapper.unmount()
  })

  it('上链未成功：chainCommitted=false 时不弹成功提示，warning 含失败原因', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [baseReport], total: 1, page: 0, size: 10, totalPages: 1,
    })
    vi.mocked(reviewReport).mockResolvedValueOnce({
      chainCommitted: false,
      chainFailureReason: 'peers unavailable',
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewForm: { reportId: number | null; approved: boolean; comment: string }
      submitReview: () => Promise<void>
    }
    vm.openReviewDialog(baseReport)
    await flushPromises()

    vm.reviewForm.comment = '通过'
    await vm.submitReview()
    await flushPromises()

    // 关键断言：不得报「审核通过」——那份报告其实还没有链上存证
    expect(ElMessage.success).not.toHaveBeenCalled()
    expect(ElMessage.warning).toHaveBeenCalledWith(expect.stringContaining('peers unavailable'))
    expect(vi.mocked(ElMessage.warning).mock.calls.at(-1)?.[0]).toContain('auditReview.chainPendingNote')

    wrapper.unmount()
  })

  it('上链成功（chainCommitted=true）：仍走既有的成功提示', async () => {
    vi.mocked(getPendingReports).mockResolvedValue({
      items: [baseReport], total: 1, page: 0, size: 10, totalPages: 1,
    })
    vi.mocked(reviewReport).mockResolvedValueOnce({ chainCommitted: true } as never)

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      openReviewDialog: (row: typeof baseReport) => void
      reviewForm: { reportId: number | null; approved: boolean; comment: string }
      submitReview: () => Promise<void>
    }
    vm.openReviewDialog(baseReport)
    await flushPromises()

    vm.reviewForm.comment = '通过'
    await vm.submitReview()
    await flushPromises()

    expect(ElMessage.success).toHaveBeenCalledWith(expect.stringContaining('auditList.approveSuccess'))
    expect(ElMessage.warning).not.toHaveBeenCalled()

    wrapper.unmount()
  })
})
