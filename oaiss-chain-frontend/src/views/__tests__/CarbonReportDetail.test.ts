import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount } from '@vue/test-utils'
import { nextTick, h, cloneVNode } from 'vue'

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

  it('用例 4 (REQ-R2-08 导出交互): 触发 Excel 导出与 PDF 打印', async () => {
    vi.mocked(getReport).mockResolvedValueOnce(mockReport as never)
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
})
