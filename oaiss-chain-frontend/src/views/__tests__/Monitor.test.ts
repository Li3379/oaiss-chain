import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h } from 'vue'

vi.mock('vue-i18n', () => ({
  useI18n: () => ({
    t: (key: string) => key,
  }),
}))

vi.mock('../../api/thirdParty', () => ({
  getCarbonReports: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  getStatistics: vi.fn(() => Promise.resolve({
    totalReports: 0,
    pendingReports: 0,
    approvedReports: 0,
    rejectedReports: 0,
  })),
  getOrgInfo: vi.fn(() => Promise.resolve({
    orgName: '监管机构A',
    accessLevel: 2,
    address: 'Shanghai',
    contactPerson: 'Alice',
    contactPhone: '13800138000',
  })),
}))

vi.mock('../../api/trade', () => ({
  listTrades: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
}))

vi.mock('../../api/regulatoryFinding', () => ({
  FINDING_SEVERITY: { LOW: 'LOW', MEDIUM: 'MEDIUM', HIGH: 'HIGH', CRITICAL: 'CRITICAL' },
  FINDING_RULES: {
    REPEATED_REJECTION: 'REPEATED_REJECTION',
    QUOTA_OVERDRAFT: 'QUOTA_OVERDRAFT',
    CREDIT_PLUNGE: 'CREDIT_PLUNGE',
    WASH_TRADING_BLOCKED: 'WASH_TRADING_BLOCKED',
  },
  listFindings: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  resolveFinding: vi.fn(() => Promise.resolve({})),
}))

/**
 * AI 抽屉里的面板在挂载时会校验上下文。这里只为「抽屉直达企业推断」两条用例准备桩：
 * 真实 request 会打到不存在的后端，403/网络错误会把断言埋进噪声里。
 */
vi.mock('../../api/aiAssistant', () => ({
  getAiContext: vi.fn(() => Promise.resolve({
    page: 'monitor',
    entityType: 'ENTERPRISE',
    entityId: 10,
    label: '华能发电有限公司',
    statusCode: 1,
    statusText: '已认证',
    capabilities: ['POLICY_QA', 'ENTERPRISE_INFERENCE'],
    summary: { enterpriseName: '华能发电有限公司' },
  })),
  getEnterpriseInference: vi.fn(() => Promise.resolve({})),
  runPolicyQa: vi.fn(() => Promise.resolve({ answer: '', relevant_standards: [], model_used: '' })),
  runReportAnalysis: vi.fn(() => Promise.resolve({ summary: '' })),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    /**
     * 处置留痕必须走 prompt（要监管写下处置说明），不能再用 confirm——
     * 只点「确认」的处置在台账里留下一条空备注，回看时回答不了「凭什么处置」。
     * 这里给出确认/取消两条路径的默认值，用例按需 mockResolvedValueOnce 覆盖。
     */
    ElMessageBox: {
      prompt: vi.fn(() => Promise.resolve({ value: '已电话核实，企业承认超排' })),
      confirm: vi.fn(() => Promise.resolve('confirm')),
    },
  }
})

import Monitor from '../third-party/Monitor.vue'
import { getCarbonReports, getOrgInfo, getStatistics } from '../../api/thirdParty'
import { listTrades } from '../../api/trade'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAppStore } from '../../store'
import { ROLE } from '../../config/menu'

const stubs = {
  'page-container': { template: '<div class="page-container"><slot /></div>', props: ['title', 'description'] },
  'el-card': { template: '<div class="el-card"><slot /><slot name="header" /></div>' },
  'el-form': { template: '<form @submit.prevent><slot /></form>' },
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
    template: '<td><slot :row="{}" :$index="0" /></td>',
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip'],
  },
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type'] },
  'el-pagination': {
    template: '<div class="el-pagination"></div>',
    props: ['currentPage', 'pageSize', 'background', 'pageSizes', 'layout', 'total'],
    emits: ['size-change', 'current-change', 'update:current-page', 'update:page-size'],
  },
  'el-select': {
    template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><slot /></select>',
    props: ['modelValue', 'placeholder', 'style', 'clearable'],
    emits: ['update:modelValue'],
  },
  'el-option': {
    template: '<option :value="value"><slot /></option>',
    props: ['label', 'value'],
  },
}

function mountComponent() {
  return mount(Monitor, {
    global: {
      plugins: [createPinia()],
      stubs,
    },
  })
}

describe('Monitor.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
  })

  it('loads reports, statistics, and org info on mount', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(getCarbonReports).toHaveBeenCalledWith({
      pageNum: 1,
      pageSize: 10,
      enterpriseId: undefined,
      keyword: undefined,
      status: undefined,
    })
    expect(getStatistics).toHaveBeenCalled()
    expect(getOrgInfo).toHaveBeenCalled()
    expect(listTrades).toHaveBeenCalledWith({
      page: 1,
      size: 10,
      status: undefined,
      tradeType: undefined,
    })
    wrapper.unmount()
  })

  it('forwards filter params to the backend report query', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    // 联系人编辑表单移除后，筛选栏成为页面上**唯一**的输入区，
    // 企业ID 与关键词分别是第 1、第 2 个输入框（此前是第 3、第 4 个）。
    const inputs = wrapper.findAll('input')
    await inputs[0].setValue('12')
    await inputs[1].setValue('annual')
    await wrapper.find('select').setValue('3')
    ;(wrapper.vm as unknown as { onSearch: () => void }).onSearch()
    await flushPromises()

    expect(getCarbonReports).toHaveBeenNthCalledWith(2, {
      pageNum: 1,
      pageSize: 10,
      enterpriseId: 12,
      keyword: 'annual',
      status: '3',
    })
    wrapper.unmount()
  })

  it('hydrates org info and statistics into the page state', async () => {
    vi.mocked(getStatistics).mockResolvedValueOnce({
      totalReports: 20,
      pendingReports: 5,
      approvedReports: 12,
      rejectedReports: 3,
      orgName: '监管机构A',
      accessLevel: 2,
    })

    const wrapper = mountComponent()
    await flushPromises()

    expect((wrapper.vm as unknown as { statistics: { totalReports: number } }).statistics.totalReports).toBe(20)
    expect((wrapper.vm as unknown as { orgInfo: { orgName: string } | null }).orgInfo?.orgName).toBe('监管机构A')
    wrapper.unmount()
  })

  it('shows an error message when report loading fails', async () => {
    vi.mocked(getCarbonReports).mockRejectedValueOnce(new Error('network error'))
    const wrapper = mountComponent()
    await flushPromises()
    expect(ElMessage.error).toHaveBeenCalledWith('monitor.loadFailed')
    wrapper.unmount()
  })


  it('renders the regulator trade ledger with full trade detail columns', async () => {
    vi.mocked(listTrades).mockResolvedValueOnce({
      items: [
        {
          id: 1,
          tradeNo: 'TX-2024-001',
          tradeType: 2,
          tradeTypeText: 'P2P交易',
          sellerId: 1,
          sellerName: '华能发电有限公司',
          buyerId: 2,
          buyerName: '国网能源有限公司',
          quantity: 100,
          unitPrice: 50,
          totalAmount: 5000,
          reportId: 1,
          status: 2,
          statusText: '已完成',
          remark: '',
          blockchainTxHash: 'abc123',
          completedAt: '2026-01-02T10:00:00',
          createdAt: '2026-01-01T10:00:00',
        },
      ],
      total: 1,
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    expect((wrapper.vm as unknown as { trades: unknown[] }).trades).toHaveLength(1)
    expect((wrapper.vm as unknown as { tradeTotal: number }).tradeTotal).toBe(1)
    // 交易类型文案走前端 i18n（en 界面不会混入后端中文）
    expect((wrapper.vm as unknown as { tradeTypeLabel: (t: number) => string }).tradeTypeLabel(2))
      .toBe('monitor.tradeTypeP2P')
    wrapper.unmount()
  })

  it('forwards the status/trade-type filters to the trade ledger query', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const selects = wrapper.findAll('select')
    await selects[1].setValue('2')
    await selects[2].setValue('1')
    ;(wrapper.vm as unknown as { onTradeSearch: () => void }).onTradeSearch()
    await flushPromises()

    expect(listTrades).toHaveBeenLastCalledWith({
      page: 1,
      size: 10,
      status: '2',
      tradeType: '1',
    })
    wrapper.unmount()
  })

  it('keeps the trade ledger read-only (no create/cancel/confirm actions)', async () => {
    vi.mocked(getStatistics).mockResolvedValueOnce({
      totalReports: 1,
      pendingReports: 0,
      approvedReports: 1,
      rejectedReports: 0,
      totalTrades: 1,
      totalTradeQuantity: 100,
      totalTradeAmount: 5000,
      orgName: '监管机构A',
      accessLevel: 2,
    })
    const wrapper = mountComponent()
    await flushPromises()

    const tradeApi = wrapper.vm as unknown as Record<string, unknown>
    expect(tradeApi.createP2PTrade).toBeUndefined()
    expect(tradeApi.cancelTrade).toBeUndefined()
    expect(tradeApi.confirmTrade).toBeUndefined()
    // 页面只调用了统计与交易列表这两个读接口
    expect(listTrades).toHaveBeenCalled()
    expect((wrapper.vm as unknown as { statistics: { totalTrades?: number } }).statistics.totalTrades).toBe(1)
    wrapper.unmount()
  })

  it('监管线索区加载未处置线索（只呈现，不改业务状态）', async () => {
    const findingApi = await import('../../api/regulatoryFinding')
    const mockedListFindings = vi.mocked(findingApi.listFindings)
    mockedListFindings.mockResolvedValue({
      items: [
        {
          id: 1,
          enterpriseId: 10,
          ruleCode: 'REPEATED_REJECTION',
          severity: 'HIGH',
          evidence: '近 30 日成交被驳回 5 次（阈值 3 次）',
          resolved: false,
        },
      ],
      total: 1,
      page: 1,
      size: 10,
      totalPages: 1,
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    expect(mockedListFindings).toHaveBeenCalled()
    const vm = wrapper.vm as unknown as { findings: Array<Record<string, unknown>>; findingTotal: number }
    expect(vm.findings).toHaveLength(1)
    expect(vm.findings[0].ruleCode).toBe('REPEATED_REJECTION')
    expect(vm.findingTotal).toBe(1)
    wrapper.unmount()
  })

  it('线索区不提供任何影响企业状态的写操作（监管只发现不处置企业）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as Record<string, unknown>
    // 冻结/扣分/下市这些动作不应出现在监管页面
    expect(vm.freezeAccount).toBeUndefined()
    expect(vm.deductCredit).toBeUndefined()
    expect(vm.delistEnterprise).toBeUndefined()
    wrapper.unmount()
  })

  it('线索区企业列显示企业名称（而非企业ID），无名称时才回退到ID', async () => {
    const findingApi = await import('../../api/regulatoryFinding')
    const rows = [
      {
        id: 1,
        enterpriseId: 10,
        enterpriseName: '华能发电有限公司',
        ruleCode: 'REPEATED_REJECTION',
        severity: 'HIGH',
        evidence: '近 7 日成交被驳回 5 次（阈值 3 次）',
        resolved: false,
      },
      {
        id: 2,
        // 企业已不存在/名称缺失：仍要能看出是哪家企业
        enterpriseId: 20,
        ruleCode: 'CREDIT_PLUNGE',
        severity: 'HIGH',
        evidence: '近 7 日信誉分骤降',
        resolved: false,
      },
    ]
    vi.mocked(findingApi.listFindings).mockResolvedValueOnce({
      items: rows,
      total: 2,
      page: 1,
      size: 10,
      totalPages: 1,
    } as never)

    // 用能拿到行数据的列桩：把两条线索逐行喂进默认插槽，
    // 这样断言的是「单元格里到底显示了什么」，而不是列配置本身。
    const tableColumnStub = defineComponent({
      props: {
        prop: String,
        label: String,
        minWidth: [String, Number],
        width: [String, Number],
        fixed: [String, Boolean],
        showOverflowTooltip: Boolean,
      },
      setup(props, { slots }) {
        return () => rows.map((row, index) => {
          const children = slots.default
            ? slots.default({ row, $index: index })
            // 无插槽的列（如报告表的企业名称列）按 prop 取值，避免与本条混淆
            : [String((row as Record<string, unknown>)[props.prop ?? ''] ?? '')]
          return h('td', { 'data-label': props.label, 'data-row': index }, children)
        })
      },
    })

    const wrapper = mount(Monitor, {
      global: {
        plugins: [createPinia()],
        stubs: { ...stubs, 'el-table-column': tableColumnStub },
      },
    })
    await flushPromises()

    // 线索表是页面上最后一个表格（报告表 → 交易流水表 → 线索表）
    const tables = wrapper.findAll('table')
    const findingTable = tables[tables.length - 1]
    // 表头必须是「企业名称」这一既有键——修复前写死的是 colFindingEnterprise（企业ID）
    const enterpriseCells = findingTable.findAll('td[data-label="monitor.colEnterpriseName"]')
    expect(enterpriseCells.length, '线索表应有「企业名称」列').toBeGreaterThan(0)

    const text = enterpriseCells.map((cell) => cell.text()).join('|')
    expect(text).toContain('华能发电有限公司')
    // 回退分支：名称缺失时显示企业ID，而不是空白
    expect(text).toContain('20')
    wrapper.unmount()
  })

  it('AI 推断线索显示本地化规则标签，而不是裸 AI_COMPLIANCE_RISK', async () => {
    const findingApi = await import('../../api/regulatoryFinding')
    vi.mocked(findingApi.listFindings).mockResolvedValueOnce({
      items: [
        {
          id: 2,
          enterpriseId: 10,
          ruleCode: 'AI_COMPLIANCE_RISK',
          severity: 'HIGH',
          evidence: '[AI_INFERENCE period=2026] complianceStatus=at_risk',
          resolved: false,
        },
      ],
      total: 1,
      page: 1,
      size: 10,
      totalPages: 1,
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    const ruleLabel = (wrapper.vm as unknown as { ruleLabel: (code: string) => string }).ruleLabel
    // 本文件 i18n mock 原样返回 key——「不等于裸规则代码」就是标签已本地化的证据
    expect(ruleLabel('AI_COMPLIANCE_RISK')).toBe('monitor.ruleAiComplianceRisk')
    expect(ruleLabel('AI_COMPLIANCE_RISK')).not.toBe('AI_COMPLIANCE_RISK')
    // 未映射的规则代码仍原样透出（不静默吞掉）
    expect(ruleLabel('SOME_FUTURE_RULE')).toBe('SOME_FUTURE_RULE')
    wrapper.unmount()
  })

  // ==================== T2：规则标签必须覆盖全部 5 类 ====================

  /**
   * 回归（T2 / REQ-QUERY-02）：第 5 类线索补齐后，规则标签必须覆盖 5 条规则。
   *
   * <p><b>缺陷</b>：{@code ruleLabel} 的映射表漏了 {@code QUOTA_SHORTFALL}——
   * 而它正是规则 2 真正会产出的代码（{@code QUOTA_OVERDRAFT} 判据失效后已不再触发）。
   * 结果是监管界面上超排缺口线索裸显示英文 {@code QUOTA_SHORTFALL}，
   * 与同一列里其余中文标签混排。</p>
   *
   * <p>这条同时是「5 类全覆盖」的守门用例：映射表少任何一条，这里立刻红。</p>
   */
  it('T2: 5 类监管线索的规则标签全部本地化（含 QUOTA_SHORTFALL）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const ruleLabel = (wrapper.vm as unknown as { ruleLabel: (code: string) => string }).ruleLabel
    // 本文件 i18n mock 原样返回 key——「等于某个 key」即「已本地化、非裸代码」。
    // 标签复用既有词条（本任务禁止新增 i18n 键）：缺口一词来自报告详情的同名词条。
    const expected: Record<string, string> = {
      REPEATED_REJECTION: 'monitor.ruleRepeatedRejection',
      QUOTA_SHORTFALL: 'carbonReportDetail.quotaShortfall',
      CREDIT_PLUNGE: 'monitor.ruleCreditPlunge',
      WASH_TRADING_BLOCKED: 'monitor.ruleWashTrading',
      AI_COMPLIANCE_RISK: 'monitor.ruleAiComplianceRisk',
    }
    for (const [code, key] of Object.entries(expected)) {
      expect(ruleLabel(code), `${code} 必须有本地化标签，不能裸显示`).toBe(key)
      expect(ruleLabel(code)).not.toBe(code)
    }
    wrapper.unmount()
  })

  // ==================== T2：抽屉直达企业推断 ====================

  /**
   * 挂载带角色与抽屉的 Monitor：抽屉内容只在真实 `el-drawer` 打开时渲染，
   * 而抽屉的 `v-if="role"` 要求 store 里有角色——两者缺一，面板根本不存在，
   * 断言会退化成「找不到组件」的假失败。
   */
  function mountForDrawer() {
    const pinia = createPinia()
    setActivePinia(pinia)
    useAppStore().role = ROLE.THIRD_PARTY
    return mount(Monitor, {
      global: {
        plugins: [pinia],
        stubs: {
          ...stubs,
          'el-drawer': {
            template: '<div v-if="modelValue" class="el-drawer"><slot /></div>',
            props: ['modelValue', 'title', 'direction', 'size', 'appendToBody'],
            emits: ['update:modelValue'],
          },
        },
      },
    })
  }

  /**
   * 回归（T2 / REQ-AI-02）：点「AI合规画像诊断」必须直接落到企业推断能力。
   *
   * <p><b>缺陷</b>：按钮只做了 {@code setAiContext} + 打开抽屉，抽屉里的面板
   * 没有 initialCapability 参数，于是永远停在矩阵第一项「政策问答」。
   * 监管点了一个叫「AI合规画像诊断」的按钮，看到的是政策问答输入框——
   * 入口是空壳，还得自己在抽屉里再切一次能力、再选一次企业。</p>
   */
  it('T2: 点 AI 诊断按钮后，抽屉面板以 ENTERPRISE_INFERENCE 作为初始能力', async () => {
    const wrapper = mountForDrawer()
    await flushPromises()

    ;(wrapper.vm as unknown as { onDiagnoseEnterprise: (row: { enterpriseId: number }) => void })
      .onDiagnoseEnterprise({ enterpriseId: 10 })
    await flushPromises()

    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    expect(panel.exists(), '抽屉里必须挂载 AI 面板').toBe(true)
    expect(panel.props('initialCapability'), '入口必须直达企业推断，而不是停在政策问答')
      .toBe('ENTERPRISE_INFERENCE')
    wrapper.unmount()
  })

  /**
   * 回归（T2）：抽屉必须把 entityId 带进「企业推断」已选企业，监管不必再选一次。
   *
   * <p><b>缺陷</b>：{@code watch(props.context)} 只拿上下文去调
   * {@code /copilot/context} 做校验，从不把 {@code entityId} 写进
   * {@code selectedEnterpriseId}。于是即便能力切对了，下拉框仍是空的，
   * 「开始推断」按钮保持禁用——监管还得在几十家企业里再挑一遍。</p>
   */
  it('T2: 抽屉面板把上下文 entityId 预填为企业推断的已选企业', async () => {
    const wrapper = mountForDrawer()
    await flushPromises()

    ;(wrapper.vm as unknown as { onDiagnoseEnterprise: (row: { enterpriseId: number }) => void })
      .onDiagnoseEnterprise({ enterpriseId: 10 })
    await flushPromises()

    const panel = wrapper.findComponent({ name: 'AiAssistantPanel' })
    expect((panel.vm as unknown as { selectedEnterpriseId: number | null }).selectedEnterpriseId,
      '上下文里的企业必须被预选，否则监管要重新找企业').toBe(10)
    wrapper.unmount()
  })

  // ==================== T2：已处置可回看 ====================

  /**
   * 回归（T2）：监管必须能回看已处置线索，否则处置动作没有任何留痕入口。
   *
   * <p><b>缺陷</b>：页面只调 {@code listFindings({pageNum,pageSize})}，后端也只查
   * {@code resolved=false}。点下「标记已处置」后那条线索从系统里彻底消失——
   * 审计要回答「这条谁在什么时候处理的」时找不到任何地方。</p>
   */
  it('T2: 线索区可切换到已处置视图（处置留痕可回看）', async () => {
    const findingApi = await import('../../api/regulatoryFinding')
    const wrapper = mountComponent()
    await flushPromises()

    // 默认仍只看待处置
    expect(vi.mocked(findingApi.listFindings)).toHaveBeenLastCalledWith({
      pageNum: 1,
      pageSize: 10,
      resolved: false,
    })

    await (wrapper.vm as unknown as { onFindingStatusChange: (v: boolean) => Promise<void> })
      .onFindingStatusChange(true)
    await flushPromises()

    expect(vi.mocked(findingApi.listFindings)).toHaveBeenLastCalledWith({
      pageNum: 1,
      pageSize: 10,
      resolved: true,
    })
    wrapper.unmount()
  })

  /**
   * 回归（T2）：线索行必须能看出「处置状态 + 处置时间」。
   *
   * <p>回看视图若只有规则与依据、没有处置痕迹，那和待处置视图没有区别——
   * 「已处置可回看」要回答的正是「这条处理过没有、什么时候处理的」。</p>
   */
  it('T2: 线索行显示处置状态与处置时间（回看时能看出何时处理）', async () => {
    const tableColumnStub = defineComponent({
      props: {
        prop: String,
        label: String,
        minWidth: [String, Number],
        width: [String, Number],
        fixed: [String, Boolean],
        showOverflowTooltip: Boolean,
      },
      setup(props, { slots }) {
        return () => (props.label === 'creditManage.colRestrictTypes'
          ? [h('td', { 'data-label': props.label }, slots.default
            ? slots.default({
              row: {
                id: 9,
                resolved: true,
                resolvedAt: '2026-11-30T09:00:00',
                resolveNote: '已核实并归档',
              },
              $index: 0,
            })
            : [])]
          : [])
      },
    })

    const wrapper = mount(Monitor, {
      global: {
        plugins: [createPinia()],
        stubs: { ...stubs, 'el-table-column': tableColumnStub },
      },
    })
    await flushPromises()

    const cell = wrapper.find('td[data-label="creditManage.colRestrictTypes"]')
    expect(cell.exists(), '线索表必须有「处置状态」列，否则回看时看不出是否已处理').toBe(true)
    expect(cell.text(), '已处置行必须带处置时间').toContain('2026-11-30')
    wrapper.unmount()
  })

  // ==================== 处置留痕（③ 处置能力对 THIRD_PARTY 可达且能留痕） ====================

  /**
   * 回归（处置只点一下、不留痕）：{@code onResolveFinding} 此前用
   * {@code ElMessageBox.confirm}，监管点「确认」即处置，{@code resolveFinding(row.id)}
   * 的 note 恒为空。回看视图里的「处置说明」列于是永远是「-」——
   * 处置闭环只有「谁、何时」，没有「凭什么」，审计仍回答不了处置依据。
   *
   * <p><b>为什么这是根因</b>：后端 {@code PUT /regulatory/findings/{id}/resolve}
   * 早已接收 {@code ResolveRequest.note} 并写入 {@code resolveNote}
   * （见 {@code RegulatoryFindingService#resolve}），缺口只在前端——它从未把 note 传上去。
   * 因此修法是前端改用 prompt 收集处置说明并透传，而不是新增后端端点。</p>
   *
   * <p><b>权限口径不变</b>：本端点仍是 {@code hasAnyRole('THIRD_PARTY','ADMIN')}
   * （处置只打处理标记，不改业务状态），不涉及任何授权放宽。</p>
   */
  it('THIRD_PARTY 标记已处置：弹出处置说明输入框，并把说明作为 note 传给后端', async () => {
    const findingApi = await import('../../api/regulatoryFinding')
    const row = {
      id: 9,
      enterpriseId: 10,
      enterpriseName: '华能发电有限公司',
      ruleCode: 'QUOTA_SHORTFALL',
      severity: 'CRITICAL',
      evidence: '1 份报告排放超出配额，累计缺口 120.00 吨',
      resolved: false,
    }

    const wrapper = mountComponent()
    await flushPromises()

    await (wrapper.vm as unknown as { onResolveFinding: (r: typeof row) => Promise<void> })
      .onResolveFinding(row)
    await flushPromises()

    // 必须收集处置说明，而不是只点一下确认
    expect(ElMessageBox.prompt).toHaveBeenCalled()
    // 说明必须随处置请求上传，否则 resolveNote 仍是空
    expect(vi.mocked(findingApi.resolveFinding)).toHaveBeenCalledWith(
      9,
      '已电话核实，企业承认超排',
    )
    expect(ElMessage.success).toHaveBeenCalledWith('monitor.findingResolveSuccess')
    wrapper.unmount()
  })

  it('THIRD_PARTY 取消处置说明：不调用处置接口（不留半截状态）', async () => {
    const findingApi = await import('../../api/regulatoryFinding')
    vi.mocked(ElMessageBox.prompt).mockRejectedValueOnce('cancel')
    vi.mocked(findingApi.resolveFinding).mockClear()

    const wrapper = mountComponent()
    await flushPromises()

    await (wrapper.vm as unknown as { onResolveFinding: (r: { id: number }) => Promise<void> })
      .onResolveFinding({ id: 9 })
    await flushPromises()

    expect(vi.mocked(findingApi.resolveFinding)).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})
