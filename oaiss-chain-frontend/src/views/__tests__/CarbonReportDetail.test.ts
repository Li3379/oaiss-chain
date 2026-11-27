import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount } from '@vue/test-utils'
import { nextTick, h, cloneVNode, defineComponent, computed, provide, inject } from 'vue'
import type { ComputedRef, PropType } from 'vue'

vi.mock('../../api/carbon', () => ({
  getReport: vi.fn(),
  exportReportExcel: vi.fn(),
}))

vi.mock('../../api/file', () => ({
  getPresignedUrl: vi.fn(() => Promise.resolve('https://minio.example.com/presigned-download')),
}))

// 用 importOriginal 保留真实导出：本页新引入的 AiAssistantFab → api → request → router/index.ts
// 在模块加载期就调用 createRouter/createWebHistory，整体替换 vue-router 会把它打断。
vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  return {
    ...actual,
    useRoute: vi.fn(() => ({ params: { id: '42' } })),
    useRouter: vi.fn(() => ({ push: vi.fn() })),
  }
})

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as Record<string, unknown>)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
  }
})

import CarbonReportDetail from '../enterprise/CarbonReportDetail.vue'
import { getReport, exportReportExcel } from '../../api/carbon'
import { ElMessage } from 'element-plus'

const stubs = {
  'el-descriptions': {
    template: '<div class="el-descriptions"><slot /></div>',
    props: ['column', 'border', 'size'],
  },
  'el-descriptions-item': {
    template: '<div class="el-descriptions-item"><span class="label">{{ label }}</span><slot /></div>',
    props: ['label', 'span'],
  },
  'el-steps': {
    template: '<div class="el-steps"><slot /></div>',
    props: ['active', 'finishStatus', 'alignCenter'],
  },
  'el-step': {
    template: '<div class="el-step">{{ title }}|{{ description }}</div>',
    props: ['title', 'description', 'status'],
  },
  'el-empty': {
    template: '<div class="el-empty">{{ description }}<slot /></div>',
    props: ['description'],
  },
  'el-button': {
    template: '<button class="el-button" :disabled="disabled"><slot /></button>',
    props: ['type', 'size', 'link', 'plain', 'disabled', 'loading', 'icon'],
  },
  'el-tag': {
    template: '<span class="el-tag"><slot /></span>',
    props: ['type', 'size', 'effect'],
  },
  'el-alert': {
    template: '<div class="el-alert"><div class="alert-title">{{ title }}</div><div class="alert-desc">{{ description }}</div><slot /></div>',
    props: ['title', 'description', 'type', 'closable', 'showIcon'],
  },
  'el-table': {
    props: ['data', 'border', 'emptyText', 'size'],
    setup(
      props: { data?: Record<string, unknown>[] },
      { slots }: { slots: Record<string, (() => any[]) | undefined> },
    ) {
      return () =>
        h('table', { class: 'el-table' }, [
          h(
            'tbody',
            (props.data ?? []).map((row) =>
              h(
                'tr',
                (slots.default?.() ?? []).map((column: any) =>
                  h('td', cloneVNode(column, { row })),
                ),
              ),
            ),
          ),
          ...(slots.append?.() ?? []),
        ])
    },
  },
  'el-table-column': {
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'row', 'align'],
    setup(
      props: { prop?: string; row?: Record<string, unknown> },
      { slots }: { slots: Record<string, ((scope: { row: Record<string, unknown> }) => any) | undefined> },
    ) {
      return () =>
        slots.default?.({ row: props.row ?? {} }) ??
        (props.prop ? String(props.row?.[props.prop] ?? '') : '')
    },
  },
  'el-icon': {
    template: '<i class="el-icon"><slot /></i>',
  },
  /**
   * 折叠区 stub 必须**真的按 modelValue 决定是否渲染折叠体**。
   *
   * 若像 AuditList 的 stub 那样无条件渲染默认插槽，「收起时不渲染 hint / 不请求」
   * 这条断言就变成了空转——DOM 里永远有内容，测试却「通过」。
   * 用 provide/inject 把展开状态传给 el-collapse-item（这里用 defineComponent
   * 而不是对象字面量：`this` 在对象式 stub 里没有 props 类型，vue-tsc 会报错）。
   */
  'el-collapse': defineComponent({
    name: 'ElCollapseStub',
    props: { modelValue: { type: Array as PropType<string[]>, default: () => [] } },
    emits: ['update:modelValue', 'change'],
    setup(props, { slots }) {
      provide('collapseExpandedNames', computed(() => (props.modelValue ?? []) as string[]))
      return () => h('div', { class: 'el-collapse' }, slots.default?.())
    },
  }),
  'el-collapse-item': defineComponent({
    name: 'ElCollapseItemStub',
    props: { title: { type: String, default: '' }, name: { type: String, default: '' } },
    setup(props, { slots }) {
      const expandedNames = inject<ComputedRef<string[]>>(
        'collapseExpandedNames',
        computed(() => [] as string[]),
      )
      return () =>
        h('div', { class: 'el-collapse-item' }, [
          h('div', { class: 'el-collapse-item__title' }, [props.title, slots.title?.()]),
          expandedNames.value.includes(props.name)
            ? h('div', { class: 'el-collapse-item__content' }, slots.default?.())
            : null,
        ])
    },
  }),
  'el-skeleton': {
    template: '<div class="el-skeleton" data-testid="el-skeleton"></div>',
    props: ['rows', 'animated'],
  },
  // 悬浮球不是本文件被测对象（其行为由 AiContextHosts / AiAssistantFab 专测覆盖），
  // stub 掉避免整条 api → request → router 链被加载：本文件只 mock 了 useRoute/useRouter，
  // 而 router/index.ts 需要完整的 createRouter/createWebHistory 导出。
  AiAssistantFab: true,
}

const mockReport = {
  id: 42,
  reportNo: 'REP-2026-000042',
  enterpriseId: 8,
  enterpriseName: '测试火电厂',
  accountingPeriod: '2026-Q1',
  title: '2026年第一季度碳排放核算报告',
  reportType: 1,
  totalEmission: 12500,
  scope1Emission: 10000,
  scope2Emission: 2500,
  calculationMethod: 'GB/T 32150',
  status: 5,
  statusText: '已上链',
  reviewerId: 2,
  reviewerName: '张核查员',
  reviewComment: '数据核实无误，符合国家核算规范',
  reviewedAt: '2026-04-10T10:00:00',
  signatureData: 'MEQCIGv7Vb2n9zW8...mockRSA2048SignatureDigestString...',
  signatureValid: true,
  blockchainTxHash: '0x9a8b7c6d5e4f3a2b1c0d_secret_tx_should_never_render',
  onChainAt: '2026-04-15T16:30:00',
  chainMark: null,
  attachments: JSON.stringify([
    {
      name: '燃料化验单.pdf',
      objectName: 'carbon-docs/test-enterprise/fuel-analysis.pdf',
      size: 1048576,
      hash: 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855',
    },
  ]),
  quotaAllocatedAmount: 13000,
  quotaJudgement: 'SURPLUS',
  quotaSurplusOrGap: 500,
  createdAt: '2026-04-01T09:00:00',
  updatedAt: '2026-04-15T16:30:00',
  emissionData: JSON.stringify({
    scope1: [{ name: '燃煤锅炉', activity_data: 5000, emission_factor: 2 }],
    scope2: [{ name: '网购电', activity_data: 2500, emission_factor: 1 }],
  }),
}

function mountDetail() {
  return mount(CarbonReportDetail, {
    global: { stubs },
    attachTo: document.body,
  })
}

async function flush() {
  await nextTick()
  await nextTick()
}

describe('CarbonReportDetail.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    window.print = vi.fn()
    window.URL.createObjectURL = vi.fn(() => 'blob:mock-url')
    window.URL.revokeObjectURL = vi.fn()
  })

  it('用例 1 (REQ-R2-06 & REQ-R2-07): 根据路由参数加载报告并渲染六大分区与指标', async () => {
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)

    const wrapper = mountDetail()
    await flush()

    expect(getReport).toHaveBeenCalledWith(42)
    const text = wrapper.text()
    // 断言六大分区标题
    expect(text).toContain('核算结果概览')
    expect(text).toContain('原始数据明细')
    expect(text).toContain('数字签名与防篡改')
    expect(text).toContain('审核历史与意见')
    expect(text).toContain('佐证材料附件')
    expect(text).toContain('链上存证状态')

    // 断言核算总排量、直接与间接排放
    expect(text).toContain('REP-2026-000042')
    expect(text).toContain('12,500')
    expect(text).toContain('10,000')
    expect(text).toContain('2,500')

    // 断言配额发放判定结果
    expect(text).toContain('13,000')
    expect(text).toContain('盈余')
    expect(text).toContain('+500')

    // 断言验签通过
    expect(text).toContain('验签通过')

    wrapper.unmount()
  })

  it('用例 2 (REQ-R1-01 边界防护，T-10-03): 页面 DOM 绝不包含任何 txHash、blockchainTxHash 或区块浏览器链接', async () => {
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)

    const wrapper = mountDetail()
    await flush()

    const text = wrapper.text()
    const html = wrapper.html()

    expect(text).not.toContain('0x9a8b7c6d5e4f3a2b1c0d_secret_tx_should_never_render')
    expect(html).not.toContain('blockchainTxHash')
    expect(html).not.toContain('区块浏览器')
    expect(html).not.toContain('背书节点')

    wrapper.unmount()
  })

  it('用例 3 (历史存证警示，T-10-04): 当 chainMark === HISTORICAL_MOCK 时渲染警告提示框', async () => {
    vi.mocked(getReport).mockResolvedValueOnce({
      ...mockReport,
      chainMark: 'HISTORICAL_MOCK',
    } as never)

    const wrapper = mountDetail()
    await flush()

    expect(wrapper.find('.historical-mock-alert').exists()).toBe(true)
    const text = wrapper.text()
    expect(text).toContain('这条存证的链上记录不可核验')

    wrapper.unmount()
  })

  // Phase 10 重构时这条用例随弹窗一起被删过，导致守卫退化为 status/onChainAt，
  // 「库里写着哈希、链上并没有」的最危险情形被整块藏起。此用例锁定该边界。
  it('用例 3b: HISTORICAL_MOCK 在既非 status 5 也无 onChainAt 时仍必须告警', async () => {
    vi.mocked(getReport).mockResolvedValueOnce({
      ...mockReport,
      status: 4,
      chainMark: 'HISTORICAL_MOCK',
      onChainAt: null,
    } as never)

    const wrapper = mountDetail()
    await flush()

    expect(wrapper.find('.historical-mock-alert').exists()).toBe(true)
    expect(wrapper.text()).toContain('这条存证的链上记录不可核验')
    // 不能一边告警一边挂绿色「存证已生效」徽标
    expect(wrapper.text()).not.toContain('区块链存证已生效')

    wrapper.unmount()
  })

  // ==================== 上链履历（REQ-S4-05 / D-22-05 / §S5 / T-22-16）====================

  it('履历默认收起：只请求一次详情且不带 includeChainHistory（不展开不打 Fabric）', async () => {
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)

    const wrapper = mountDetail()
    await flush()

    // 首次详情请求不带第二参：请求形态与 Phase 22 之前完全一致
    expect(getReport).toHaveBeenCalledTimes(1)
    expect(getReport).toHaveBeenCalledWith(42)

    // 折叠体不渲染 → hint 与四态都不可见
    expect(wrapper.find('.chain-history-hint').exists()).toBe(false)
    expect(wrapper.text()).toContain('上链履历')
    expect(wrapper.text()).not.toContain('正在读取链上版本')

    wrapper.unmount()
  })

  it('展开后才发起第二次请求，且显式带 includeChainHistory: true', async () => {
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)
    vi.mocked(getReport).mockResolvedValueOnce({
      ...mockReport,
      chainVersions: [
        { createdAt: '2026-09-01T00:00:00', accountingPeriod: '2026-Q3', totalEmission: '12500', schemaVersion: 'v2' },
        { createdAt: '2026-03-01T00:00:00', accountingPeriod: '2026-Q1', totalEmission: '11000', schemaVersion: 'v2' },
      ],
    } as never)

    const wrapper = mountDetail()
    await flush()

    const vm = wrapper.vm as unknown as { historyExpanded: string[] }
    vm.historyExpanded = ['history']
    await flush()

    expect(getReport).toHaveBeenCalledTimes(2)
    expect(getReport).toHaveBeenLastCalledWith(42, { includeChainHistory: true })

    // 展开后才渲染静态说明
    expect(wrapper.find('.chain-history-hint').exists()).toBe(true)

    // 倒序：第 1 行是「第 2 版」（最新一版）
    const text = wrapper.text()
    expect(text).toContain('第 2 版')
    expect(text).toContain('第 1 版')
    expect(text.indexOf('第 2 版')).toBeLessThan(text.indexOf('第 1 版'))
    // 多版本 → overwrittenNote 带 count=2
    expect(text).toContain('链上保留')
    expect(text).not.toContain('尚未发生覆盖写')

    wrapper.unmount()
  })

  it('单版本渲染 firstVersionNote，且不渲染 overwrittenNote', async () => {
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)
    vi.mocked(getReport).mockResolvedValueOnce({
      ...mockReport,
      chainVersions: [
        { createdAt: '2026-09-01T00:00:00', accountingPeriod: '2026-Q3', totalEmission: '12500', schemaVersion: 'v2' },
      ],
    } as never)

    const wrapper = mountDetail()
    await flush()
    ;(wrapper.vm as unknown as { historyExpanded: string[] }).historyExpanded = ['history']
    await flush()

    const text = wrapper.text()
    expect(text).toContain('仅一个版本，尚未发生覆盖写')
    expect(text).not.toContain('链上保留')

    wrapper.unmount()
  })

  it('空列表渲染中性空态，不当作错误（链上确实没有版本）', async () => {
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)
    vi.mocked(getReport).mockResolvedValueOnce({ ...mockReport, chainVersions: [] } as never)

    const wrapper = mountDetail()
    await flush()
    ;(wrapper.vm as unknown as { historyExpanded: string[] }).historyExpanded = ['history']
    await flush()

    const text = wrapper.text()
    expect(text).toContain('链上暂无该报告的版本记录')
    expect(text).not.toContain('上链履历暂不可用')

    wrapper.unmount()
  })

  it('T-22-16 关键一条：详情成功但 chainVersions 为 null → error 态，绝不是 empty', async () => {
    // 这是后端吞掉 BlockchainException 的形态（Task 2 六的取舍）：请求整体 200，
    // 但 chainVersions 留 null。若实现把本地 versions 初始化为 []，
    // `length === 0` 恒成立 → 渲染中性的「链上暂无」，把「取不到」伪装成「确实没有」。
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)
    vi.mocked(getReport).mockResolvedValueOnce({ ...mockReport, chainVersions: null } as never)

    const wrapper = mountDetail()
    await flush()
    ;(wrapper.vm as unknown as { historyExpanded: string[] }).historyExpanded = ['history']
    await flush()

    const text = wrapper.text()
    expect(text).toContain('上链履历暂不可用')
    expect(text).not.toContain('链上暂无该报告的版本记录')

    // error 态必须带重试入口：用户要有办法把「暂时」变成「拿到」
    expect(wrapper.find('.chain-history-error').exists()).toBe(true)
    const refreshBtn = wrapper.findAll('button').find((b) => b.text().includes('刷新'))
    expect(refreshBtn).toBeDefined()

    wrapper.unmount()
  })

  it('请求失败渲染 error 态 + 刷新按钮（HTTP 层失败，与上一条是不同输入）', async () => {
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)
    vi.mocked(getReport).mockRejectedValueOnce(new Error('Network Error'))

    const wrapper = mountDetail()
    await flush()
    ;(wrapper.vm as unknown as { historyExpanded: string[] }).historyExpanded = ['history']
    await flush()

    const text = wrapper.text()
    expect(text).toContain('上链履历暂不可用')
    expect(text).not.toContain('链上暂无该报告的版本记录')

    wrapper.unmount()
  })

  it('履历 DOM 永不含 txHash / 交易哈希 / 区块浏览器，即使 fixture 塞了假哈希字段', async () => {
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)
    vi.mocked(getReport).mockResolvedValueOnce({
      ...mockReport,
      chainVersions: [
        {
          createdAt: '2026-09-01T00:00:00',
          accountingPeriod: '2026-Q3',
          totalEmission: '12500',
          schemaVersion: 'v2',
          // 后端 DTO 不含该字段；这里刻意硬塞，验证前端也不透传未知字段
          txHash: 'FAKE-HASH-SHOULD-NEVER-RENDER',
        },
      ],
    } as never)

    const wrapper = mountDetail()
    await flush()
    ;(wrapper.vm as unknown as { historyExpanded: string[] }).historyExpanded = ['history']
    await flush()

    const html = wrapper.html()
    expect(html).not.toContain('FAKE-HASH-SHOULD-NEVER-RENDER')
    expect(html).not.toContain('txHash')
    expect(html).not.toContain('transactionHash')
    expect(wrapper.text()).not.toContain('区块浏览器')

    wrapper.unmount()
  })

  it('用例 4 (REQ-R2-08 导出交互): 触发 Excel 导出与 PDF 打印', async () => {    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)
    vi.mocked(exportReportExcel).mockResolvedValueOnce(new Blob(['mock-excel']))

    const wrapper = mountDetail()
    await flush()

    // PageHeader 渲染的动作按钮
    const buttons = wrapper.findAll('.pen-btn')
    expect(buttons.length).toBeGreaterThanOrEqual(2)

    // 点击「导出 Excel 数据」
    const excelBtn = buttons.find((btn) => btn.text().includes('导出 Excel 数据'))
    expect(excelBtn).toBeDefined()
    await excelBtn!.trigger('click')
    await flush()

    expect(exportReportExcel).toHaveBeenCalledWith(42)

    // 点击「导出 PDF 报告」
    const pdfBtn = buttons.find((btn) => btn.text().includes('导出 PDF 报告'))
    expect(pdfBtn).toBeDefined()
    await pdfBtn!.trigger('click')
    await flush()

    expect(window.print).toHaveBeenCalled()

    wrapper.unmount()
  })

  it('用例 4b (REQ-S5-01): 导出被后端永久拒绝时，提示真实原因而不是「请重试」', async () => {
    // 后端对两数报告抛 3003「本报告未使用国标参数模板，不支持导出为国标核算参数表」。
    // 拦截器把解包后的原因挂在 error.serverMessage 上（blob 体只能读一次）。
    const rejection = Object.assign(new Error('Request failed with status code 400'), {
      serverMessage: '本报告未使用国标参数模板，不支持导出为国标核算参数表',
      response: { status: 400 },
    })
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)
    vi.mocked(exportReportExcel).mockRejectedValueOnce(rejection)

    const wrapper = mountDetail()
    await flush()

    const excelBtn = wrapper.findAll('.pen-btn').find((b) => b.text().includes('导出 Excel 数据'))
    expect(excelBtn).toBeDefined()
    await excelBtn!.trigger('click')
    await flush()

    // 必须透传后端原因
    expect(ElMessage.error).toHaveBeenCalledWith(
      '本报告未使用国标参数模板，不支持导出为国标核算参数表'
    )
    // 且绝不能再追一句导向「重试」的兜底文案——那是永久拒绝，重试永远不会成功
    const calls = vi.mocked(ElMessage.error).mock.calls.map((c) => String(c[0]))
    expect(calls.some((m) => m.includes('请重试'))).toBe(false)

    wrapper.unmount()
  })

  it('用例 4c: 导出遇到网络层失败（无后端原因）时仍给出兜底提示', async () => {
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)
    vi.mocked(exportReportExcel).mockRejectedValueOnce(
      Object.assign(new Error('Network Error'), { code: 'ERR_NETWORK' })
    )

    const wrapper = mountDetail()
    await flush()

    const excelBtn = wrapper.findAll('.pen-btn').find((b) => b.text().includes('导出 Excel 数据'))
    await excelBtn!.trigger('click')
    await flush()

    // 拿不到原因时才用兜底文案（避免静默失败）
    const calls = vi.mocked(ElMessage.error).mock.calls.map((c) => String(c[0]))
    expect(calls.length).toBeGreaterThan(0)

    wrapper.unmount()
  })

  it('用例 5 (空态处理): 当报告接口报错或不存在时展示 el-empty 空态及返回按钮', async () => {
    // 4xx：服务器明确答复「没有 / 无权查看」
    vi.mocked(getReport).mockRejectedValueOnce(Object.assign(new Error('Report not found'), {
      response: { status: 400 },
    }))

    const wrapper = mountDetail()
    await flush()

    expect(wrapper.find('.el-empty').exists()).toBe(true)
    expect(wrapper.text()).toContain('未找到该报告')
    expect(wrapper.text()).not.toContain('核算结果概览')

    wrapper.unmount()
  })

  it('网络类失败不冒充「报告不存在」，而是提示加载失败', async () => {
    vi.mocked(getReport).mockRejectedValueOnce(new Error('Network Error'))

    const wrapper = mountDetail()
    await flush()

    expect(wrapper.find('.el-empty').exists()).toBe(true)
    expect(wrapper.text()).toContain('报告加载失败')
    expect(wrapper.text()).not.toContain('未找到该报告')

    wrapper.unmount()
  })

  it('用例 6 (国标发电28参模型表格): 当包含 POWGEN_25 参数时解析 5 煤种明细', async () => {
    const powGenReport = {
      ...mockReport,
      emissionData: JSON.stringify({
        nationalStandardInputs: {
          templateType: 'POWGEN_25',
          rawCoalFc: 12000.5,
          rawCoalNcv: 20500,
          rawCoalCc: 26.8,
          rawCoalOf: 98.5,
          cleanedCoalFc: 3000,
          cleanedCoalNcv: 25000,
          cleanedCoalCc: 28.5,
          cleanedCoalOf: 99.0,
          carbonateConsumed: 150,
          desulfEmissionFactor: 0.44,
          desulfConversionRate: 90,
          purchasedElectricity: 1200,
          electricityEmissionFactor: 0.5703,
          outputQuantity: 45000,
        },
      }),
    }
    vi.mocked(getReport).mockResolvedValueOnce(powGenReport as never)

    const wrapper = mountDetail()
    await flush()

    const text = wrapper.text()
    expect(text).toContain('GB/T 32150 发电企业碳排放核算模型（28参）')
    expect(text).toContain('原煤')
    expect(text).toContain('洗精煤')
    expect(text).toContain('化石燃料燃烧排放')
    expect(text).toContain('脱硫过程排放')

    wrapper.unmount()
  })

  it('用例 6b (D-19-04): POWERGRID_9 详情显示「全国电网平均排放因子（2022 年度）」标签', async () => {
    const powerGridReport = {
      ...mockReport,
      emissionData: JSON.stringify({
        nationalStandardInputs: {
          templateType: 'POWERGRID_9',
          gridEmissionFactor: 0.5703,
          generationVolume: 42000,
          importedElectricity: 8000,
          exportedElectricity: 3000,
          soldElectricity: 2000,
          outputQuantity: 45000,
        },
      }),
    }
    vi.mocked(getReport).mockResolvedValueOnce(powerGridReport as never)

    const wrapper = mountDetail()
    await flush()

    const text = wrapper.text()
    // 标签必须写明年度口径：因子绑定发布年度，并称「全国」而非「区域」
    expect(text).toContain('全国电网平均排放因子')
    expect(text).toContain('2022 年度')
    expect(text).not.toContain('区域电网')
    // 值确实按四位小数渲染，证明标签与数值同行可取
    expect(text).toContain('0.5703')

    wrapper.unmount()
  })

  /* ==================== 报告口径如实反解（REQ-P-10 / 判据 7） ==================== */

  describe('核算口径不得兜底伪造（REQ-P-10 / 判据 7 / T-15-50）', () => {
    it('存量自由文本口径原样展示其反解结果，不被改写成别的说法', async () => {
      // fixture 里的存量口径是 'GB/T 32150'（不在白名单）→ 如实显示「未标注口径」
      // 并附注原始内容，绝不包装成国标核算。
      vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)

      const wrapper = mountDetail()
      await flush()

      const cell = wrapper.find('[data-testid="detail-calculation-method"]')
      expect(cell.exists()).toBe(true)
      expect(cell.text()).toBe('未标注口径')

      // 原始内容如实附注（不改写）
      const note = wrapper.find('[data-testid="detail-method-legacy-note"]')
      expect(note.exists()).toBe(true)
      expect(note.text()).toContain('GB/T 32150')

      wrapper.unmount()
    })

    it('calculationMethod 为空时不兜底成国标核算，渲染「未标注口径」且全文不含裸标准名', async () => {
      vi.mocked(getReport).mockResolvedValueOnce({
        ...mockReport,
        calculationMethod: '',
      } as never)

      const wrapper = mountDetail()
      await flush()

      expect(wrapper.text()).toContain('未标注口径')
      // 这条断言写在测试里而不是对生产源码做内容 grep（见计划 #429 的说明）
      expect(wrapper.text()).not.toContain('GB/T 32150')

      // 空值时附注写「无」而不是空白
      const note = wrapper.find('[data-testid="detail-method-legacy-note"]')
      expect(note.exists()).toBe(true)
      expect(note.text()).toContain('无')

      wrapper.unmount()
    })

    it('system 写入的两种口径都能正确反解（表单=国标参数法 / 导入=国标模板参数法）', async () => {
      for (const [raw, expected] of [
        ['GB/T 32150-2015 国标参数法', '国标参数法'],
        ['GB/T 32150-2015 国标模板参数法', '国标模板参数法'],
        // Phase 9/10 存量导入报告的真实落库值（CarbonTemplateService:332-334）
        ['GB/T 32150-2015 发电企业25参数国标公式（导入）', '国标模板参数法'],
        ['GB/T 32150-2015 电网企业9参数国标公式（导入）', '国标模板参数法'],
      ] as const) {
        vi.mocked(getReport).mockResolvedValueOnce({
          ...mockReport,
          calculationMethod: raw,
        } as never)

        const wrapper = mountDetail()
        await flush()

        const cell = wrapper.find('[data-testid="detail-calculation-method"]')
        expect(cell.text()).toBe(expected)
        // 已知口径不再附注「未标注」说明
        expect(wrapper.find('[data-testid="detail-method-legacy-note"]').exists()).toBe(false)

        wrapper.unmount()
      }
    })
  })

  // ==================== AC-1：验签三态（历史钥 / 篡改 / 无法验证）====================
  //
  // 三条一起才完整：
  //   1) 历史钥命中 → 说清「历史密钥 vN」，不说「防篡改有效」（完整但会误导）
  //   2) 真篡改 → 必须保留红色「验签失败（防篡改异常）」（负向对照）
  //   3) 钥缺失 → 说「无法验证」，**不能**说篡改（admission of ignorance ≠ accusation）
  // 只写 (1) 时，一个「永远显示历史钥文案」的实现也会绿——那等于把告警永久静音。
  describe('AC-1 验签三态', () => {
    it('命中已轮换的历史密钥 → 显示「历史密钥 vN」，不显示「验签失败」', async () => {
      vi.mocked(getReport).mockResolvedValueOnce({
        ...mockReport,
        signatureValid: true,
        signatureKeyId: 15,
        signatureKeyVersion: 13,
        signatureKeyStatus: 0, // revoked = 历史钥
        signatureVerificationReason: 'MATCHED',
      } as never)

      const wrapper = mountDetail()
      await flush()
      const text = wrapper.text()

      expect(text).toContain('历史密钥')
      expect(text).toContain('v13')
      expect(text).not.toContain('验签失败（防篡改异常）')
      // 也不该退化成笼统的「防篡改有效」——那会把「旧钥验过」说成「当前钥验过」
      expect(text).not.toContain('验签通过（防篡改有效）')

      wrapper.unmount()
    })

    it('真篡改（有钥但都验不过）→ 仍然显示红色「验签失败（防篡改异常）」', async () => {
      vi.mocked(getReport).mockResolvedValueOnce({
        ...mockReport,
        signatureValid: false,
        signatureKeyId: null,
        signatureKeyVersion: null,
        signatureKeyStatus: null,
        signatureVerificationReason: 'NO_KEY_MATCH_ALL',
      } as never)

      const wrapper = mountDetail()
      await flush()
      const text = wrapper.text()

      expect(text).toContain('验签失败（防篡改异常）')
      expect(text).not.toContain('历史密钥')
      expect(text).not.toContain('无法验证')

      wrapper.unmount()
    })

    it('密钥缺失（无法验证）→ 说「无法验证」，绝不说篡改', async () => {
      vi.mocked(getReport).mockResolvedValueOnce({
        ...mockReport,
        signatureValid: false,
        signatureKeyId: null,
        signatureKeyVersion: null,
        signatureKeyStatus: null,
        signatureVerificationReason: 'NO_KEY_FOR_USER',
      } as never)

      const wrapper = mountDetail()
      await flush()
      const text = wrapper.text()

      expect(text).toContain('无法验证')
      expect(text).not.toContain('验签失败（防篡改异常）')
      expect(text).not.toContain('历史密钥')

      wrapper.unmount()
    })
  })
})
