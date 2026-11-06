import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { h, cloneVNode, provide, inject } from 'vue'
import { createPinia, setActivePinia } from 'pinia'

const mockPush = vi.fn()
const mockReplace = vi.fn()
const mockRoute = { query: {} as Record<string, unknown>, path: '/enterprise/carbon/upload' }
vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<Record<string, unknown>>()
  return {
    ...actual,
    useRouter: vi.fn(() => ({ push: mockPush, replace: mockReplace })),
    useRoute: vi.fn(() => mockRoute),
  }
})

vi.mock('../../api/carbon', () => ({
  getMyReports: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  createReport: vi.fn(() => Promise.resolve()),
  deleteReport: vi.fn(() => Promise.resolve()),
  submitReport: vi.fn(() => Promise.resolve()),
  getAiReportAnalysis: vi.fn(),
  getReport: vi.fn(),
}))

// 模板 API 必须整体 mock：否则组件会 import 真实的 request.ts 实例，
// 测试随 axios 初始化漂移（且真实网络调用会在 CI 里静默超时）。
vi.mock('../../api/carbonTemplate', () => ({
  downloadTemplate: vi.fn(() => Promise.resolve(new Blob(['x']))),
  importTemplate: vi.fn(),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import CarbonUpload from '../enterprise/CarbonUpload.vue'
import { getMyReports, createReport, deleteReport, submitReport, getAiReportAnalysis, getReport } from '../../api/carbon'
import { downloadTemplate, importTemplate } from '../../api/carbonTemplate'
import { ElMessage, ElMessageBox } from 'element-plus'

/** el-dropdown 替身用 inject 把 command 传回父级（自定义事件不跨组件冒泡） */
const DROPDOWN_COMMAND = Symbol('dropdown-command')

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /></div>' },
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
  // 真实 el-table 需要布局测量才渲染行；替身按 data 逐行展开，把每个 cell 的
  // 作用域插槽真正喂到 el-table-column 替身里，否则错误坐标/映射文案无法断言。
  'el-table': {
    props: ['data', 'border', 'emptyText'],
    setup(props: { data?: Record<string, unknown>[] }, { slots }: { slots: Record<string, (() => any[]) | undefined> }) {
      return () =>
        h('table', [
          h('tbody', (props.data ?? []).map((row) =>
            h('tr', (slots.default?.() ?? []).map((column: any) => h('td', cloneVNode(column, { row })))),
          )),
          ...(slots.append?.() ?? []),
        ])
    },
  },
  'el-table-column': {
    // `row` 由上面的 cloneVNode 注入（真实 el-table 走作用域插槽，这里等价地走 prop）
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip', 'row'],
    setup(
      props: { prop?: string; row?: Record<string, unknown> },
      { slots }: { slots: Record<string, ((scope: { row: Record<string, unknown> }) => any) | undefined> },
    ) {
      // 与 el-table-column 一致：有默认作用域插槽就用它，否则渲染 prop 值
      return () =>
        slots.default?.({ row: props.row ?? {} }) ?? (props.prop ? String(props.row?.[props.prop] ?? '') : '')
    },
  },
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type'] },
  'el-input-number': {
    template: '<input class="el-input-number" :value="modelValue" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
    props: ['modelValue', 'min', 'max', 'step', 'precision', 'controls', 'placeholder', 'ariaLabel'],
    emits: ['update:modelValue'],
  },
  'el-radio-group': {
    template:
      '<div class="el-radio-group">' +
      '<button class="mode-structured" @click="$emit(\'update:modelValue\', \'structured\')">structured</button>' +
      '<button class="mode-json" @click="$emit(\'update:modelValue\', \'json\')">json</button>' +
      '<slot />' +
      '</div>',
    props: ['modelValue', 'size'],
    emits: ['update:modelValue'],
  },
  'el-radio-button': { template: '<span class="el-radio-button"><slot /></span>', props: ['value'] },
  'el-tooltip': { template: '<span class="el-tooltip"><slot /></span>', props: ['content', 'placement', 'effect'] },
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
  'el-select': {
    template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><slot /></select>',
    props: ['modelValue', 'placeholder', 'style'],
    emits: ['update:modelValue'],
  },
  'el-option': {
    template: '<option :value="value"><slot /></option>',
    props: ['label', 'value'],
  },
  'el-alert': {
    template: '<div class="el-alert" :data-testid="$attrs[\'data-testid\']">{{ title }}|{{ description }}</div>',
    props: ['title', 'description', 'type', 'closable', 'showIcon'],
    inheritAttrs: false,
  },
  // 模板下载下拉：真实 el-dropdown 会往 <span> 写对象型 aria 属性，
  // happy-dom 抛 "Cannot convert object to primitive value"，故用最小替身。
  // 自定义事件不会跨组件冒泡，用 provide/inject 把 command 回传给 el-dropdown。
  'el-dropdown': {
    props: ['trigger'],
    emits: ['command'],
    setup(_props: unknown, { slots, emit }: { slots: Record<string, (() => any) | undefined>; emit: (e: string, v: unknown) => void }) {
      provide(DROPDOWN_COMMAND, (command: unknown) => emit('command', command))
      return () => h('div', { class: 'el-dropdown' }, [slots.default?.(), slots.dropdown?.()])
    },
  },
  'el-dropdown-menu': { template: '<div class="el-dropdown-menu"><slot /></div>' },
  'el-dropdown-item': {
    props: ['command'],
    setup(props: { command?: unknown }, { slots }: { slots: Record<string, (() => any) | undefined> }) {
      const dispatch = inject<(command: unknown) => void>(DROPDOWN_COMMAND, () => {})
      return () => h('div', { class: 'el-dropdown-item', onClick: () => dispatch(props.command) }, slots.default?.())
    },
  },
  'el-upload': {
    template: '<div class="el-upload"><slot /></div>',
    props: ['autoUpload', 'showFileList', 'accept', 'disabled', 'onChange'],
  },
}

function mountComponent() {
  return mount(CarbonUpload, {
    global: {
      plugins: [createPinia()],
      stubs,
    },
  })
}

const validPreview = {
  valid: true,
  templateType: 'POWGEN_25',
  rowCount: 2,
  totalEmission: 1234.5678,
  errors: [],
  totalErrors: 0,
  truncated: false,
  emissionData: '{"scope1":[{"activity_data":100,"emission_factor":2.5}],"totalEmission":250}',
  suggestedMeta: {
    accountingPeriod: '2024-Q4',
    title: '2024 年第四季度排放报告',
    calculationMethod: 'GB/T 32150-2015（导入）',
    outputQuantity: 50000,
    periodYear: 2024,
    periodQuarter: 4,
  },
  netElectricityNegative: false,
}

const invalidPreview = {
  valid: false,
  templateType: 'POWGEN_25',
  rowCount: 3,
  totalEmission: null,
  errors: [
    { row: 4, column: '原煤消耗量', cell: 'C4', errorCode: 'import.magnitudeOutOfRange', expected: '100 - 100000', args: [] },
    { row: 5, column: '低位发热量', cell: 'D5', errorCode: 'import.notNumber', expected: '数值', args: [] },
  ],
  totalErrors: 2,
  truncated: false,
  emissionData: null,
  suggestedMeta: null,
  netElectricityNegative: false,
}

type ComponentVm = {
  onImportFile: (file: File) => Promise<void>
  onConfirmImport: () => Promise<void>
  onDownloadTemplate: (type: string) => Promise<void>
}

async function openCreateDialog() {
  const wrapper = mountComponent()
  await flushPromises()
  const createButton = wrapper.findAll('button').find((btn) => btn.text() === '创建')
  await createButton!.trigger('click')
  await flushPromises()
  return wrapper
}

describe('CarbonUpload.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
    // happy-dom 不保证实现 object URL；下载用例需要断言「确实被创建并立刻释放」
    Object.defineProperty(URL, 'createObjectURL', {
      value: vi.fn(() => 'blob:mock-object-url'),
      writable: true,
      configurable: true,
    })
    Object.defineProperty(URL, 'revokeObjectURL', {
      value: vi.fn(),
      writable: true,
      configurable: true,
    })
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
  })

  it('组件正确渲染', () => {
    const wrapper = mountComponent()
    expect(wrapper.exists()).toBe(true)
    wrapper.unmount()
  })

  it('页面加载时获取碳核算报告列表', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    expect(getMyReports).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('获取报告失败显示错误消息', async () => {
    vi.mocked(getMyReports).mockRejectedValueOnce(new Error('network error'))
    const wrapper = mountComponent()
    await flushPromises()
    expect(ElMessage.error).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('组件渲染报告列表数据', async () => {
    vi.mocked(getMyReports).mockResolvedValueOnce({
      items: [{ id: 1, title: '报告1', status: 0 }] as never,
      total: 1,
    } as never)
    const wrapper = mountComponent()
    await flushPromises()
    expect(getMyReports).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('结构化填写排放数据：自动生成 JSON 与合计（ELI5 改造回归）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    // 打开创建对话框（搜索栏的「创建」按钮）
    const createButton = wrapper.findAll('button').find((btn) => btn.text() === '创建')
    expect(createButton).toBeTruthy()
    await createButton!.trigger('click')
    await flushPromises()

    const dialog = wrapper.find('.el-dialog')
    expect(dialog.exists()).toBe(true)
    expect(dialog.find('[data-testid="structured-emission"]').exists()).toBe(true)

    // 填写范围一一行：100 t x 2.5 = 250
    //
    // 不能用 findAll('.el-input-number')[0]/[1] 定位——组件 1 在表单里新增了
    // 「发电量」输入框（同样是 el-input-number），会把索引挤位。
    // 改为在排放编辑器内部按索引找，与该区域之外的字段解耦。
    const emissionEditor = dialog.find('[data-testid="structured-emission"]')
    const numbers = emissionEditor.findAll('.el-input-number')
    expect(numbers.length).toBeGreaterThanOrEqual(2)
    await numbers[0].setValue('100')
    await numbers[1].setValue('2.5')
    await flushPromises()

    expect(dialog.find('[data-testid="structured-total"]').text()).toContain('250')

    // 提交仍走既有契约 createReport({ emissionData: 结构化生成的 JSON })
    const dialogCreate = dialog.findAll('button').filter((btn) => btn.text() === '创建')[0]
    await dialogCreate.trigger('click')
    await flushPromises()

    expect(createReport).toHaveBeenCalled()
    const payload = vi.mocked(createReport).mock.calls[0][0] as { emissionData: string }
    const parsed = JSON.parse(payload.emissionData)
    expect(parsed.scope1).toEqual([{ activity_data: 100, emission_factor: 2.5 }])
    wrapper.unmount()
  })

  it('切换到高级模式：JSON 文本框可直接填写', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const createButton = wrapper.findAll('button').find((btn) => btn.text() === '创建')
    await createButton!.trigger('click')
    await flushPromises()

    // 默认结构化模式
    expect(wrapper.find('[data-testid="structured-emission"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="create-emission"]').exists()).toBe(false)

    // 切到 JSON 模式 → 出现高级文本框
    await wrapper.find('.mode-json').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="create-emission"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="structured-emission"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('排放量为 0 时不再伪造基准值，并渲染「数据不足」提示', async () => {
    vi.mocked(getAiReportAnalysis).mockResolvedValueOnce({
      report_id: 1,
      summary: '报告（1）没有可用的排放量数据',
      key_findings: [],
      reduction_suggestions: [],
      full_text: '【数据不足，无法生成诊断】',
      analysis_hash: 'a'.repeat(64),
      model_used: 'builtin-rule-engine',
      insufficient_data: true,
      insufficient_data_reason: '报告（1）没有可用的排放量数据：排放总量与 emission_details 均为空或为 0',
    })

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      onGenerateAiAnalysis: (report: Record<string, unknown>) => Promise<void>
    }
    await vm.onGenerateAiAnalysis({ id: 1, totalEmission: 0, emissionData: '' })
    await flushPromises()

    // 绝不再把 370.5 / 250.5 / 120.0 作为兜底发给模型
    const payload = vi.mocked(getAiReportAnalysis).mock.calls[0][0]
    expect(payload.total_emission).toBe(0)
    expect(payload.scope1_emission).toBe(0)
    expect(payload.scope2_emission).toBe(0)
    expect(payload.desulf_emission).toBe(0)

    await flushPromises()
    expect(wrapper.find('[data-testid="ai-insufficient-data"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('模型调用失败时显示错误提示而不是空报告', async () => {
    vi.mocked(getAiReportAnalysis).mockRejectedValueOnce(new Error('ml down'))

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      onGenerateAiAnalysis: (report: Record<string, unknown>) => Promise<void>
    }
    await vm.onGenerateAiAnalysis({ id: 2, totalEmission: 100, emissionData: '' })
    await flushPromises()

    expect(ElMessage.error).toHaveBeenCalled()
    expect(wrapper.find('[data-testid="ai-analysis-error"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('点击查看详情触发 router.push 并携带对应的报告 ID 参数（深链跳转）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    await (wrapper.vm as unknown as { viewDetail: (row: { id: number; status: number }) => void })
      .viewDetail({ id: 9, status: 5 })

    expect(mockPush).toHaveBeenCalledWith('/enterprise/carbon/reports/9')
    wrapper.unmount()
  })

  it('表格行双击或列表行操作统一调用 viewDetail 导航至深链路由', async () => {
    vi.mocked(getMyReports).mockResolvedValueOnce({
      items: [{ id: 42, title: '测试报告', status: 5 }] as never,
      total: 1,
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    await (wrapper.vm as unknown as { viewDetail: (row: { id: number; status: number }) => void })
      .viewDetail({ id: 42, status: 5 })

    expect(mockPush).toHaveBeenCalledWith('/enterprise/carbon/reports/42')
    wrapper.unmount()
  })

  it('带 revise 查询参数进入时直接打开对应报告的编辑弹窗', async () => {
    mockRoute.query = { revise: '42' }
    vi.mocked(getMyReports).mockResolvedValueOnce({
      items: [{ id: 42, title: '待修改报告', status: 4, accountingPeriod: '2024-Q4' }] as never,
      total: 1,
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    // 弹窗已打开且处于编辑态
    const vm = wrapper.vm as unknown as { dialogVisible: boolean; editingReportId: number | null }
    expect(vm.dialogVisible).toBe(true)
    expect(vm.editingReportId).toBe(42)
    // 参数被消费后清掉，避免刷新重复弹窗
    expect(mockReplace).toHaveBeenCalled()

    mockRoute.query = {}
    wrapper.unmount()
  })

  it('revise 指向不存在的报告时静默降级，不打开弹窗', async () => {
    mockRoute.query = { revise: '999' }
    vi.mocked(getMyReports).mockResolvedValueOnce({
      items: [{ id: 42, title: '报告', status: 0 }] as never,
      total: 1,
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as { dialogVisible: boolean }
    expect(vm.dialogVisible).toBe(false)

    mockRoute.query = {}
    wrapper.unmount()
  })

  describe('模板驱动填报入口（D-02 / D-08）', () => {
    it('两个按钮与既有结构化编辑器并存', async () => {
      const wrapper = await openCreateDialog()

      expect(wrapper.find('[data-testid="template-export"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="template-import"]').exists()).toBe(true)
      // D-08 是并存不是替换：既有编辑器一个不少
      expect(wrapper.find('[data-testid="structured-emission"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('导出模板：点下拉项触发下载，创建 object URL 并在 finally 中释放', async () => {
      const wrapper = await openCreateDialog()

      const powgenItem = wrapper.findAll('.el-dropdown-item').find((item) => item.text().includes('发电企业'))
      expect(powgenItem).toBeTruthy()
      await powgenItem!.trigger('click')
      await flushPromises()

      expect(downloadTemplate).toHaveBeenCalledWith('POWGEN_25')
      expect(URL.createObjectURL).toHaveBeenCalled()
      expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:mock-object-url')
      wrapper.unmount()
    })

    it('导出模板：下载失败时提示且不泄漏 object URL', async () => {
      vi.mocked(downloadTemplate).mockRejectedValueOnce(new Error('boom'))
      const wrapper = await openCreateDialog()

      const item = wrapper.findAll('.el-dropdown-item').find((el) => el.text().includes('电网企业'))
      await item!.trigger('click')
      await flushPromises()

      expect(ElMessage.error).toHaveBeenCalled()
      // 失败路径没有创建 URL，也就没有可释放的对象
      expect(URL.createObjectURL).not.toHaveBeenCalled()
      wrapper.unmount()
    })

    it('valid=true：确认导入后 createReport 收到与预览逐字相同的 emissionData', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce(validPreview as never)
      vi.mocked(createReport).mockResolvedValueOnce({ id: 42 } as never)
      vi.mocked(getReport).mockResolvedValue(validPreview as never)

      const wrapper = await openCreateDialog()
      // 机组类型模板里没有，必须由用户选 —— 先补齐这个既有必填项
      await wrapper.find('[data-testid="create-unit-type"]').setValue('I')

      const vm = wrapper.vm as unknown as ComponentVm
      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()

      expect(wrapper.find('[data-testid="import-preview-dialog"]').exists()).toBe(true)

      await wrapper.find('[data-testid="import-confirm"]').trigger('click')
      await flushPromises()

      expect(createReport).toHaveBeenCalledTimes(1)
      const payload = vi.mocked(createReport).mock.calls[0][0] as { emissionData: string }
      // 原样透传：前端不得改写服务端算好的 emissionData
      expect(payload.emissionData).toBe(validPreview.emissionData)
      wrapper.unmount()
    })

    it('valid=true：outputQuantity 从 suggestedMeta 进来时是 number', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce(validPreview as never)
      vi.mocked(createReport).mockResolvedValueOnce({ id: 43 } as never)

      const wrapper = await openCreateDialog()
      await wrapper.find('[data-testid="create-unit-type"]').setValue('I')

      const vm = wrapper.vm as unknown as ComponentVm
      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()
      await vm.onConfirmImport()
      await flushPromises()

      const payload = vi.mocked(createReport).mock.calls[0][0] as { outputQuantity: unknown }
      expect(typeof payload.outputQuantity).toBe('number')
      expect(payload.outputQuantity).toBe(50000)
      wrapper.unmount()
    })

    it('valid=true：outputQuantity 缺失时回落到表单已有值', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce({
        ...validPreview,
        suggestedMeta: { ...validPreview.suggestedMeta, outputQuantity: null },
      } as never)
      vi.mocked(createReport).mockResolvedValueOnce({ id: 44 } as never)

      const wrapper = await openCreateDialog()
      await wrapper.find('[data-testid="create-unit-type"]').setValue('I')
      await wrapper.find('[data-testid="create-output-quantity"]').setValue('777')

      const vm = wrapper.vm as unknown as ComponentVm
      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()
      await vm.onConfirmImport()
      await flushPromises()

      const payload = vi.mocked(createReport).mock.calls[0][0] as { outputQuantity: unknown }
      expect(payload.outputQuantity).toBe(777)
      wrapper.unmount()
    })

    it('valid=true：netElectricityNegative 渲染可见警告', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce({ ...validPreview, netElectricityNegative: true } as never)

      const wrapper = await openCreateDialog()
      const vm = wrapper.vm as unknown as ComponentVm
      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()

      expect(wrapper.find('[data-testid="import-net-negative"]').exists()).toBe(true)
      expect(wrapper.text()).toContain('净电量为负')
      wrapper.unmount()
    })

    it('valid=false：错误表格渲染单元格地址，确认按钮禁用且不建草稿', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce(invalidPreview as never)

      const wrapper = await openCreateDialog()
      const vm = wrapper.vm as unknown as ComponentVm
      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()

      expect(wrapper.find('[data-testid="import-preview-dialog"]').exists()).toBe(true)
      // 错误必须能定位到单元格：坐标、列名、映射后的原因与期望范围都要渲染出来
      expect(wrapper.find('.import-cell-address').text()).toBe('C4')
      expect(wrapper.text()).toContain('原煤消耗量')
      expect(wrapper.text()).toContain('D5')
      expect(wrapper.text()).toContain('数值量级与列单位不符')
      expect(wrapper.text()).toContain('必须是数字')
      expect(wrapper.text()).toContain('100 - 100000')
      // 正确路径的明细面板不得同时出现（valid=false 只渲染错误清单）
      expect(wrapper.find('.emission-panel').exists()).toBe(false)

      const confirm = wrapper.find('[data-testid="import-confirm"]')
      expect(confirm.attributes('disabled')).toBeDefined()

      await vm.onConfirmImport()
      await flushPromises()
      expect(createReport).not.toHaveBeenCalled()
      wrapper.unmount()
    })

    it('import.magnitudeOutOfRange 映射为专属文案（且不存在 errNegativeNotAllowed）', async () => {
      const wrapper = mountComponent()

      // 通过公开的错误映射间接断言：模板必须完整覆盖七个码
      const vm = wrapper.vm as unknown as { errorText: (code: string) => string }
      expect(vm.errorText('import.magnitudeOutOfRange')).toContain('数值量级与列单位不符')
      expect(vm.errorText('import.required')).toContain('不能为空')
      // 未知码原样显示码本身 —— 不许抹平成「未知错误」而丢失可诊断性
      expect(vm.errorText('import.someNewCode')).toContain('import.someNewCode')
      expect(vm.errorText('import.someNewCode')).not.toBe(vm.errorText('import.otherNewCode'))
      wrapper.unmount()
    })

    it('unitType 为空时确认导入不发请求', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce(validPreview as never)

      const wrapper = await openCreateDialog()
      const vm = wrapper.vm as unknown as ComponentVm
      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()
      await vm.onConfirmImport()
      await flushPromises()

      // 配额字段必填的既有约束不能被导入路径绕过
      expect(createReport).not.toHaveBeenCalled()
      expect(ElMessage.error).toHaveBeenCalled()
      wrapper.unmount()
    })
  })

  it('详情弹窗不渲染区块链哈希（D-02）', async () => {
    vi.mocked(getReport).mockResolvedValueOnce({
      id: 11,
      status: 5,
      blockchainTxHash: 'tx-should-never-render',
      onChainAt: '2026-10-01T10:00:00',
    } as never)

    const wrapper = mountComponent()
    await flushPromises()

    await (wrapper.vm as unknown as { viewDetail: (row: { id: number; status: number }) => Promise<void> })
      .viewDetail({ id: 11, status: 5 })
    await flushPromises()

    // 即便后端仍返回 blockchainTxHash，企业端详情也不得出现该值
    expect(wrapper.text()).not.toContain('tx-should-never-render')
    wrapper.unmount()
  })
})
