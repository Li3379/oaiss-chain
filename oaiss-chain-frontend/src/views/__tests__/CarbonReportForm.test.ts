import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { h, cloneVNode, provide, inject } from 'vue'
import { createPinia } from 'pinia'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

vi.mock('../../api/carbon', () => ({
  getMyReports: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  createReport: vi.fn(() => Promise.resolve({ id: 1 })),
  updateReport: vi.fn(() => Promise.resolve({ id: 1 })),
  deleteReport: vi.fn(() => Promise.resolve()),
  submitReport: vi.fn(() => Promise.resolve()),
  getAiReportAnalysis: vi.fn(),
  getReport: vi.fn(),
  getPriorPeriodParams: vi.fn(),
  getIndustryBenchmarks: vi.fn(() => Promise.resolve([])),
}))

// 企业档案（企业名/行业）与基准值都要整体 mock：否则组件会 import 真实的
// request.ts 实例，测试随 axios 初始化漂移（且真实网络调用会静默超时）。
vi.mock('../../api/enterprise', () => ({
  getEnterpriseInfo: vi.fn(() =>
    Promise.resolve({ enterpriseName: '测试发电有限公司', industry: '电力生产' }),
  ),
}))

// 模板 API 必须整体 mock：否则组件会 import 真实的 request.ts 实例，
// 测试随 axios 初始化漂移（且真实网络调用会在 CI 里静默超时）。
vi.mock('../../api/carbonTemplate', () => ({
  downloadTemplate: vi.fn(() => Promise.resolve(new Blob(['x']))),
  importTemplate: vi.fn(),
}))

vi.mock('../../api/file', () => ({
  uploadFile: vi.fn(() => Promise.resolve({ objectName: 'obj-1', url: 'http://minio/obj-1', size: 2048 })),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import CarbonReportForm from '../enterprise/CarbonReportForm.vue'
import { createReport, updateReport, getPriorPeriodParams, getIndustryBenchmarks } from '../../api/carbon'
import { getEnterpriseInfo } from '../../api/enterprise'
import { downloadTemplate, importTemplate } from '../../api/carbonTemplate'
import { ElMessage } from 'element-plus'

/** el-dropdown 替身用 inject 把 command 传回父级（自定义事件不跨组件冒泡） */
const DROPDOWN_COMMAND = Symbol('dropdown-command')

const stubs = {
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
    props: ['type', 'size', 'loading', 'link', 'plain', 'icon'],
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
  // 真实 el-tooltip 依赖 popper 定位；桩把 content 透成属性供断言
  'el-tooltip': {
    template: '<span class="el-tooltip" :data-content="content"><slot /></span>',
    props: ['content', 'placement', 'effect', 'showAfter', 'popperClass'],
  },
  // `data-width` 让「弹窗宽度未被拆分改动」可被直接断言（桩无组件 name，不能 findComponent）
  'el-dialog': {
    template: '<div class="el-dialog" v-if="modelValue" :data-width="width"><slot /><slot name="footer" /></div>',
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
  // 折叠组：桩必须把 `name` 渲染成属性，否则「默认展开项集合」无法从状态断言
  'el-collapse': {
    template: '<div class="el-collapse" :data-model-value="JSON.stringify(modelValue)"><slot /></div>',
    props: ['modelValue'],
    emits: ['update:modelValue'],
  },
  'el-collapse-item': {
    template: '<div class="el-collapse-item" :data-name="name"><slot name="title" /><slot /></div>',
    props: ['name', 'title'],
  },
  // 精确核算组内部的 Element Plus 组件（CarbonExactCalc 真实挂载，不整体 stub 掉组件本身）
  'el-tabs': { template: '<div class="el-tabs"><slot /></div>', props: ['modelValue'] },
  'el-tab-pane': {
    template: '<div class="el-tab-pane" :data-name="name" :data-label="label"><slot /></div>',
    props: ['label', 'name'],
  },
  'el-row': { template: '<div class="el-row"><slot /></div>', props: ['gutter'] },
  'el-col': { template: '<div class="el-col"><slot /></div>', props: ['span'] },
  'el-date-picker': {
    template: '<input class="date-picker" :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
    props: ['modelValue', 'type', 'valueFormat', 'placeholder'],
    emits: ['update:modelValue'],
  },
}

/**
 * 挂载表单组件：直接给 props（不再经过列表页的「创建」按钮）。
 * `visible` 默认 true —— 表单模板只在 visible 为真时渲染弹窗内容。
 */
function mountForm(props: Record<string, unknown> = {}) {
  return mount(CarbonReportForm, {
    props: {
      visible: true,
      mode: 'create',
      reportId: null,
      initial: null,
      ...props,
    },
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
  onSubmitForm: () => Promise<void>
  onAttachmentUpload: (options: { file: File }) => Promise<void>
  errorText: (code: string) => string
  formModel: Record<string, unknown>
  // 六层折叠结构（断言状态而非数 DOM）
  activeGroups: string[]
  COLLAPSE_GROUPS: string[]
  badgedGroups: string[]
  measuredFuels: Record<string, { state: string | null; fc: number | null; carbonPercent: number | null; ncv: number | null }>
  activeFuelPrefixes: string[]
  measuredFieldKeys: string[]
  purchasedElectricity: number | null
  validateFuelStates: () => boolean
  addFuelSection: () => void
  removeFuelSection: (prefix: string) => void
  // 企业档案 / 基准值
  enterpriseProfile: { enterpriseName: string; industry: string } | null
  enterpriseProfileUnavailable: boolean
  benchmarks: Array<Record<string, unknown>>
  benchmarksUnavailable: boolean
  benchmarkRows: Array<{ unitType: string; cells: Array<{ year: number; value: number | null; unit: string }> }>
  benchmarkNeedsUnitType: boolean
  BENCHMARK_YEARS: number[]
  unitTypeLabel: string
  // 系统预置
  SYSTEM_PRESETS: Array<{ key: string; value: number }>
  presetOverrides: Record<string, boolean>
  presetOverrideValues: Record<string, number | null>
  togglePresetOverride: (key: string) => void
  // 载荷
  syncEmissionData: () => void
  regenerateEmissionData: () => void
  jsonManuallyEdited: boolean
  // 口径（系统写入 + 只读反解）
  methodLabel: (raw: string | null | undefined) => string
  rawMethodText: string
  showLegacyRaw: boolean
  METHOD_CODE: Record<string, string>
  // 精确核算组（15-05）
  exactSummary: { total: number; tab: string } | null
  exactInitialFuel: Record<string, Record<string, number | null>>
  exactEnterpriseName: string
  onExactApply: (payload: { emissionData: string; totalEmission: number; tab: 'powerGeneration' | 'powerGrid' }) => void
}

const vmOf = (wrapper: ReturnType<typeof mountForm>) => wrapper.vm as unknown as ComponentVm

describe('CarbonReportForm.vue（D-15-13 拆分后的报表单）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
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

  it('组件正确渲染，弹窗宽度逐字保留 760px（拆分不改变宽度契约）', async () => {
    const wrapper = mountForm()
    await flushPromises()
    expect(wrapper.exists()).toBe(true)
    expect(wrapper.find('.el-dialog').attributes('data-width')).toBe('760px')
    wrapper.unmount()
  })

  it('收敛后：三列估算是器已移除，JSON 文本区是唯一直接编辑入口（判据 5 / D-15-08）', async () => {
    const wrapper = mountForm()
    await flushPromises()

    const dialog = wrapper.find('.el-dialog')
    expect(dialog.exists()).toBe(true)
    // 三列估算容器与默认选中项都不存在
    expect(dialog.find('[data-testid="structured-emission"]').exists()).toBe(false)
    expect(dialog.find('[data-testid="structured-total"]').exists()).toBe(false)
    expect(dialog.html()).not.toContain('按项目填写')

    // JSON 文本区（高级组内）是唯一直接编辑入口
    expect(dialog.find('[data-testid="create-emission"]').exists()).toBe(true)
    // 顶部模板导出/导入按钮仍是唯一批量入口
    expect(dialog.find('[data-testid="template-export"]').exists()).toBe(true)
    expect(dialog.find('[data-testid="template-import"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('实测层填数后自动生成 JSON 载荷（reportPayload 是唯一构造器）', async () => {
    const wrapper = mountForm()
    await flushPromises()

    const vm = vmOf(wrapper)
    vm.formModel.title = '2026-Q1 报告'
    vm.formModel.accountingPeriod = '2026-Q1'
    vm.measuredFuels.rawCoal.state = 'on'
    vm.measuredFuels.rawCoal.fc = 1000
    vm.measuredFuels.rawCoal.carbonPercent = 58.2
    vm.measuredFuels.rawCoal.ncv = 20908
    vm.purchasedElectricity = 42000
    await flushPromises()
    await wrapper.vm.$nextTick()

    // 载荷由 buildEmissionData 生成，含国标模板形状（不是三列估算形状）
    const parsed = JSON.parse(vm.formModel.emissionData as string) as {
      scope1: Array<{ name: string; activity_data: number; emission_factor: number }>
      nationalStandardInputs: Record<string, unknown>
    }
    expect(Array.isArray(parsed.scope1)).toBe(true)
    expect(parsed.scope1.length).toBeGreaterThan(0)
    expect(parsed.scope1[0]).toHaveProperty('name')
    expect(parsed.nationalStandardInputs.templateType).toBe('POWGEN_25')
    wrapper.unmount()
  })

  it('提交只走 createReport({ emissionData: 实测层生成的 JSON })', async () => {
    vi.mocked(createReport).mockResolvedValueOnce({ id: 88 } as never)
    const wrapper = mountForm()
    await flushPromises()

    const vm = vmOf(wrapper)
    vm.formModel.title = 'R1'
    vm.formModel.accountingPeriod = '2026-Q1'
    vm.measuredFuels.rawCoal.state = 'on'
    vm.measuredFuels.rawCoal.fc = 100
    vm.measuredFuels.rawCoal.carbonPercent = 50
    vm.measuredFuels.rawCoal.ncv = 20000
    await flushPromises()

    await vm.onSubmitForm()
    await flushPromises()

    expect(createReport).toHaveBeenCalled()
    const payload = vi.mocked(createReport).mock.calls[0][0] as { emissionData: string }
    const parsed = JSON.parse(payload.emissionData)
    expect(parsed.nationalStandardInputs).toBeDefined()
    wrapper.unmount()
  })

  describe('模板驱动填报入口（D-02 / D-08）', () => {
    it('两个按钮与高级 JSON 入口并存（三列估算已移除）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="template-export"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="template-import"]').exists()).toBe(true)
      // 判据 5：路径收敛为「折叠表单 / 模板导入 / 裸 JSON」，三列估算不存在
      expect(wrapper.find('[data-testid="structured-emission"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="create-emission"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('导出模板：点下拉项触发下载，创建 object URL 并在 finally 中释放', async () => {
      const wrapper = mountForm()
      await flushPromises()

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
      const wrapper = mountForm()
      await flushPromises()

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

      const wrapper = mountForm()
      await flushPromises()
      // 机组类型模板里没有，必须由用户选 —— 先补齐这个既有必填项
      await wrapper.find('[data-testid="create-unit-type"]').setValue('I')

      const vm = vmOf(wrapper)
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

      const wrapper = mountForm()
      await flushPromises()
      await wrapper.find('[data-testid="create-unit-type"]').setValue('I')

      const vm = vmOf(wrapper)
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

      const wrapper = mountForm()
      await flushPromises()
      await wrapper.find('[data-testid="create-unit-type"]').setValue('I')
      await wrapper.find('[data-testid="create-output-quantity"]').setValue('777')

      const vm = vmOf(wrapper)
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

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()

      expect(wrapper.find('[data-testid="import-net-negative"]').exists()).toBe(true)
      expect(wrapper.text()).toContain('净电量为负')
      wrapper.unmount()
    })

    it('valid=false：错误表格渲染单元格地址，确认按钮禁用且不建草稿', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce(invalidPreview as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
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
      const wrapper = mountForm()

      // 通过公开的错误映射间接断言：模板必须完整覆盖七个码
      const vm = vmOf(wrapper)
      expect(vm.errorText('import.magnitudeOutOfRange')).toContain('数值量级与列单位不符')
      expect(vm.errorText('import.required')).toContain('不能为空')
      // 未知码原样显示码本身 —— 不许抹平成「未知错误」而丢失可诊断性
      expect(vm.errorText('import.someNewCode')).toContain('import.someNewCode')
      expect(vm.errorText('import.someNewCode')).not.toBe(vm.errorText('import.otherNewCode'))
      wrapper.unmount()
    })

    it('unitType 为空时确认导入照常发请求，且请求体不含 unitType（D-15-09 解耦）', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce(validPreview as never)
      vi.mocked(createReport).mockResolvedValueOnce({ id: 46 } as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
      // 刻意不选机组类型：配额参数不再阻塞草稿创建
      expect(vm.formModel.unitType).toBe('')

      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()
      await vm.onConfirmImport()
      await flushPromises()

      // 不再被「请先选择机组类型」拦截
      expect(createReport).toHaveBeenCalledTimes(1)
      const payload = vi.mocked(createReport).mock.calls[0][0] as unknown as Record<string, unknown>
      expect(payload.unitType).toBeUndefined()
      // 也不该弹「请选择机组类型」错误
      expect(ElMessage.error).not.toHaveBeenCalled()
      wrapper.unmount()
    })

    it('unitType 有值时请求体照常带上（解耦不是丢弃）', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce(validPreview as never)
      vi.mocked(createReport).mockResolvedValueOnce({ id: 47 } as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
      vm.formModel.unitType = 'III'

      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()
      await vm.onConfirmImport()
      await flushPromises()

      const payload = vi.mocked(createReport).mock.calls[0][0] as unknown as Record<string, unknown>
      expect(payload.unitType).toBe('III')
      wrapper.unmount()
    })
  })

  describe('拆分后的组件契约', () => {
    it('既有 data-testid 全部保留（e2e 与单测锚点），create-method 已随口径只读化移除', async () => {
      const wrapper = mountForm()
      await flushPromises()

      // 弹窗内可见的锚点（三列估算的 structured-emission 已删除，换为 json-emission-editor）
      for (const id of [
        'create-period-year',
        'create-period-quarter',
        'create-output-quantity',
        'create-unit-type',
        'create-title',
        'template-export',
        'template-import',
        'json-emission-editor',
        'create-emission',
        'create-attachments',
        'calc-method-readonly',
      ]) {
        expect(wrapper.find(`[data-testid="${id}"]`).exists()).toBe(true)
      }
      // 口径输入框已删除，只剩只读标签
      expect(wrapper.find('[data-testid="create-method"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="calc-method-tag"]').exists()).toBe(true)

      // 导入预览弹窗的 4 个锚点
      vi.mocked(importTemplate).mockResolvedValueOnce({
        ...validPreview,
        netElectricityNegative: true,
        truncated: true,
      } as never)
      const vm = vmOf(wrapper)
      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()
      expect(wrapper.find('[data-testid="import-preview-dialog"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="import-net-negative"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('创建态提交走 POST（createReport），并发出 saved 与 update:visible=false', async () => {
      vi.mocked(createReport).mockResolvedValueOnce({ id: 77 } as never)
      const wrapper = mountForm()
      await flushPromises()

      await vmOf(wrapper).onSubmitForm()
      await flushPromises()

      expect(createReport).toHaveBeenCalledTimes(1)
      expect(updateReport).not.toHaveBeenCalled()
      expect(wrapper.emitted('saved')?.[0]?.[0]).toEqual({ id: 77 })
      expect(wrapper.emitted('update:visible')?.[0]?.[0]).toBe(false)
      wrapper.unmount()
    })

    it('编辑态提交走 PUT（updateReport），reportId 从 props 取得', async () => {
      vi.mocked(updateReport).mockResolvedValueOnce({ id: 5 } as never)
      const wrapper = mountForm({
        mode: 'edit',
        reportId: 5,
        initial: { id: 5, title: '旧报告', accountingPeriod: '2024-Q1', reportType: 1 },
      })
      await flushPromises()

      await vmOf(wrapper).onSubmitForm()
      await flushPromises()

      expect(updateReport).toHaveBeenCalledTimes(1)
      expect(vi.mocked(updateReport).mock.calls[0][0]).toBe(5)
      expect(createReport).not.toHaveBeenCalled()
      // 编辑态标题来自 initial，而不是被 openAddDialog 的清空逻辑覆盖
      const payload = vi.mocked(updateReport).mock.calls[0][1] as { title: string }
      expect(payload.title).toBe('旧报告')
      wrapper.unmount()
    })

    it('创建态收到草稿 initial 时回填标题与排放数据（localStorage 消费路径）', async () => {
      const wrapper = mountForm({
        mode: 'create',
        initial: { title: '缓存的草稿', accountingPeriod: '2024-Q2', emissionData: '{"scope1":[]}' },
      })
      await flushPromises()

      const vm = vmOf(wrapper)
      expect(vm.formModel.title).toBe('缓存的草稿')
      expect(vm.formModel.accountingPeriod).toBe('2024-Q2')
      expect(vm.formModel.emissionData).toBe('{"scope1":[]}')
      // 草稿带 emissionData 时原样回填 JSON 文本区，实测层不得覆盖它
      expect(wrapper.find('[data-testid="create-emission"]').exists()).toBe(true)
      expect(vm.jsonManuallyEdited).toBe(true)
      wrapper.unmount()
    })

    it('附件上传写入 attachments JSON 并保留 SHA-256 指纹', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const file = new File(['hello'], 'invoice.pdf')
      await vmOf(wrapper).onAttachmentUpload({ file })
      await flushPromises()

      const vm = vmOf(wrapper)
      const attachments = JSON.parse(vm.formModel.attachments as string) as Array<Record<string, unknown>>
      expect(attachments).toHaveLength(1)
      expect(attachments[0].name).toBe('invoice.pdf')
      expect(attachments[0].objectName).toBe('obj-1')
      expect(typeof attachments[0].hash).toBe('string')
      wrapper.unmount()
    })
  })

  describe('沿用上期稳定参数（REQ-P-04 / REQ-P-05）', () => {
    /** 让表单处于「已选定 2026-Q1」的创建态，从而触发沿用查询 */
    const openWithPeriod = async (response: unknown) => {
      vi.mocked(getPriorPeriodParams).mockResolvedValue(response as never)
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
      vm.formModel.periodYear = 2026
      vm.formModel.periodQuarter = 1
      await flushPromises()
      await wrapper.vm.$nextTick()
      await flushPromises()
      return wrapper
    }

    const foundResponse = {
      found: true,
      reason: null,
      priorReportId: 88,
      priorReportNo: 'CR2025Q4001',
      periodYear: 2025,
      periodQuarter: 4,
      status: 3,
      statusText: '审核通过',
      updatedAt: '2026-01-05T10:30:00',
      // 刻意是「提交人」而非「修改人」：实体无 updatedBy 列（D-15-06 登记偏差）
      submitterName: '张三',
      templateType: 'POWGEN_25',
      params: {
        rawCoalCarbonPercent: 58.21,
        rawCoalNcvKjPerKg: 20908,
        briquetteCarbonPercent: 23.9,
        briquetteNcvKjPerKg: 17000,
        desulfEmissionFactor: 0.5,
        desulfConversionRate: 0.9,
        gridEmissionFactor: 0.5703,
      },
      derivedKeys: ['rawCoalCarbonPercent', 'briquetteCarbonPercent'],
      skippedRejectedPeriods: [],
    }

    it('创建态选定周期后按 year/quarter 调接口，且只传这两个参数（不传企业 ID）', async () => {
      const wrapper = await openWithPeriod(foundResponse)

      expect(getPriorPeriodParams).toHaveBeenCalledTimes(1)
      const args = vi.mocked(getPriorPeriodParams).mock.calls[0][0] as Record<string, unknown>
      expect(args.year).toBe(2026)
      expect(args.quarter).toBe(1)
      // 前端不存在「传企业标识」的通道——这是 T-15-02 的结构性防线
      expect(Object.keys(args).sort()).toEqual(['quarter', 'year'])
      wrapper.unmount()
    })

    it('found=true 时参数写入对应煤种小节（含碳量% 与发热量 kJ/kg）', async () => {
      const wrapper = await openWithPeriod(foundResponse)
      const vm = vmOf(wrapper) as unknown as {
        priorFuels: Record<string, { carbonPercent: number | null; ncvKjPerKg: number | null }>
      }

      expect(vm.priorFuels.rawCoal).toEqual({ carbonPercent: 58.21, ncvKjPerKg: 20908 })
      expect(vm.priorFuels.briquette).toEqual({ carbonPercent: 23.9, ncvKjPerKg: 17000 })
      // 未被预填的煤种保持 null，不写 0 也不猜值
      expect(vm.priorFuels.cleanedCoal).toEqual({ carbonPercent: null, ncvKjPerKg: null })
      wrapper.unmount()
    })

    it('来源浮层含报告编号、期间、审核状态、提交人、最后更新时间五项', async () => {
      const wrapper = await openWithPeriod(foundResponse)
      const vm = vmOf(wrapper) as unknown as { priorTipText: string }

      expect(vm.priorTipText).toContain('CR2025Q4001')
      expect(vm.priorTipText).toContain('2025')
      expect(vm.priorTipText).toContain('审核通过')
      expect(vm.priorTipText).toContain('张三')
      expect(vm.priorTipText).toContain('2026')
      // 标签必须是「提交人」，不得写「修改人」
      expect(vm.priorTipText).toContain('提交人')
      expect(vm.priorTipText).not.toContain('修改人')
      // 反算值必须在出处里明示「反算」
      expect(vm.priorTipText).toContain('反算')
      wrapper.unmount()
    })

    it('found=true 时渲染来源说明并展示上期报告入口', async () => {
      const wrapper = await openWithPeriod(foundResponse)

      expect(wrapper.find('[data-testid="prior-source-section"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="prior-view-report"]').exists()).toBe(true)
      // 找到时不得出现「未找到」提示
      expect(wrapper.find('[data-testid="prior-not-found"]').exists()).toBe(false)
      wrapper.unmount()
    })

    it('「查看上期报告」用 window.open 打开详情路由（新标签页，不用路由跳转）', async () => {
      const openSpy = vi.spyOn(window, 'open').mockImplementation(() => null)
      const wrapper = await openWithPeriod(foundResponse)
      const vm = vmOf(wrapper) as unknown as { viewPriorReport: () => void }

      vm.viewPriorReport()

      expect(openSpy).toHaveBeenCalledTimes(1)
      const [url, target] = openSpy.mock.calls[0]
      expect(url).toBe('/enterprise/carbon/reports/88')
      expect(target).toBe('_blank')
      // 表单里有未保存状态：走路由跳转会卸载组件、丢掉已填内容。
      // 本组件根本没有注入路由（源码里不出现 useRouter），
      // 这里用「源码不含路由注入与 push 调用」把这条契约钉住。
      const source = readFileSync(
        resolve(process.cwd(), 'src/views/enterprise/CarbonReportForm.vue'),
        'utf-8',
      )
      expect(source).not.toContain('useRouter')
      expect(source).not.toMatch(/\brouter\s*\.\s*push\s*\(/)
      openSpy.mockRestore()
      wrapper.unmount()
    })

    it('skippedRejectedPeriods 非空时渲染「已跳过被驳回的 {期间}」', async () => {
      const wrapper = await openWithPeriod({ ...foundResponse, skippedRejectedPeriods: ['2025-Q4'] })

      const el = wrapper.find('[data-testid="prior-skipped-rejected"]')
      expect(el.exists()).toBe(true)
      expect(el.text()).toContain('2025-Q4')
      wrapper.unmount()
    })

    it('跳过提示归属于「沿用上期」组，而不是「本期实测」组', async () => {
      const wrapper = await openWithPeriod({ ...foundResponse, skippedRejectedPeriods: ['2025-Q4'] })

      // 位置即语义：它解释的是「为什么没沿用上期」，放进实测组会被读成「实测被跳过」
      const carriedOver = wrapper.find('[data-testid="layer-carriedOver"]')
      const measured = wrapper.find('[data-testid="layer-measured"]')
      expect(carriedOver.find('[data-testid="prior-skipped-rejected"]').exists()).toBe(true)
      expect(measured.find('[data-testid="prior-skipped-rejected"]').exists()).toBe(false)
      wrapper.unmount()
    })

    it('上期被驳回且无可用时渲染原因说明，且不预填任何值', async () => {
      const wrapper = await openWithPeriod({
        found: false,
        reason: '上期报告被驳回，无可用参数',
        params: {},
        derivedKeys: [],
        skippedRejectedPeriods: ['2025-Q4'],
      })

      const alert = wrapper.find('[data-testid="prior-not-found"]')
      expect(alert.exists()).toBe(true)
      expect(alert.text()).toContain('被驳回')

      const vm = vmOf(wrapper) as unknown as {
        priorFuels: Record<string, { carbonPercent: number | null; ncvKjPerKg: number | null }>
      }
      // 绝不静默沿用被驳回的参数
      for (const fuel of Object.values(vm.priorFuels)) {
        expect(fuel).toEqual({ carbonPercent: null, ncvKjPerKg: null })
      }
      expect(wrapper.find('[data-testid="prior-view-report"]').exists()).toBe(false)
      wrapper.unmount()
    })

    it('无上期报告时只显示一行说明，不弹错误、不打断', async () => {
      const wrapper = await openWithPeriod({
        found: false,
        reason: '无上期报告',
        params: {},
        derivedKeys: [],
        skippedRejectedPeriods: [],
      })

      expect(wrapper.find('[data-testid="prior-not-found"]').text()).toContain('无上期')
      expect(ElMessage.error).not.toHaveBeenCalled()
      wrapper.unmount()
    })

    it('接口失败时静默降级为「没有上期」，不塞演示值', async () => {
      vi.mocked(getPriorPeriodParams).mockRejectedValue(new Error('boom'))
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
      vm.formModel.periodYear = 2026
      vm.formModel.periodQuarter = 1
      await flushPromises()

      expect(ElMessage.error).not.toHaveBeenCalled()
      const priorState = vm as unknown as {
        priorFuels: Record<string, { carbonPercent: number | null; ncvKjPerKg: number | null }>
      }
      expect(priorState.priorFuels.rawCoal).toEqual({ carbonPercent: null, ncvKjPerKg: null })
      wrapper.unmount()
    })

    it('编辑态不查询沿用上期（会覆盖正在修改的化验单值）', async () => {
      const wrapper = mountForm({
        mode: 'edit',
        reportId: 5,
        initial: { id: 5, title: '旧报告', accountingPeriod: '2024-Q1' },
      })
      await flushPromises()

      expect(getPriorPeriodParams).not.toHaveBeenCalled()
      wrapper.unmount()
    })
  })

  /* ==================== Phase 15 / 15-03：六层折叠结构 ==================== */

  describe('八组折叠结构（D-15-01 / D-15-02 / D-15-03 / D-15-13）', () => {
    it('恰好 8 个折叠项：6 个 PARAM_LAYER 键 + exact + json（15-05 插入 exact 后）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.COLLAPSE_GROUPS).toHaveLength(8)
      expect(vm.COLLAPSE_GROUPS).toEqual([
        'measured',
        'enterpriseProfile',
        'carriedOver',
        'systemPreset',
        'derived',
        'exact',
        'quotaOptional',
        'json',
      ])
      // 6 个带层徽标：exact 是工具组、json 是「高级」入口，都不是参数层
      expect(vm.badgedGroups).toHaveLength(6)
      expect(vm.badgedGroups).not.toContain('json')
      expect(vm.badgedGroups).not.toContain('exact')

      // exact 组真的渲染出来了，且内部承载的是 CarbonExactCalc（不是空壳）
      const exactLayer = wrapper.find('[data-testid="layer-exact"]')
      expect(exactLayer.exists()).toBe(true)
      expect(exactLayer.find('[data-testid="carbon-exact-calc"]').exists()).toBe(true)
      expect(exactLayer.find('[data-testid="exact-layer"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('默认只展开本期实测（D-15-02）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(vmOf(wrapper).activeGroups).toEqual(['measured'])
      wrapper.unmount()
    })

    it('找到上期数据时展开 measured + carriedOver；未找到时仍只有 measured', async () => {
      vi.mocked(getPriorPeriodParams).mockResolvedValue({
        found: true,
        priorReportId: 88,
        priorReportNo: 'CR2025Q4001',
        periodYear: 2025,
        periodQuarter: 4,
        params: { rawCoalCarbonPercent: 58.2, rawCoalNcvKjPerKg: 20908 },
        derivedKeys: [],
        skippedRejectedPeriods: [],
      } as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
      vm.formModel.periodYear = 2026
      vm.formModel.periodQuarter = 1
      await flushPromises()
      await wrapper.vm.$nextTick()
      await flushPromises()

      expect(vm.activeGroups).toEqual(['measured', 'carriedOver'])
      wrapper.unmount()

      // 未找到 → 只有 measured
      vi.mocked(getPriorPeriodParams).mockResolvedValue({
        found: false,
        reason: '无上期报告',
        params: {},
        derivedKeys: [],
        skippedRejectedPeriods: [],
      } as never)

      const wrapper2 = mountForm()
      await flushPromises()
      const vm2 = vmOf(wrapper2)
      vm2.formModel.periodYear = 2026
      await flushPromises()
      await wrapper2.vm.$nextTick()
      await flushPromises()

      expect(vm2.activeGroups).toEqual(['measured'])
      wrapper2.unmount()
    })

    it('六个层徽标与 PARAM_LAYER 一一对应，且顺序为 measured 在前、exact 在 derived 之后、quotaOptional 倒数第二', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      // measured → enterpriseProfile → carriedOver → systemPreset → derived → exact → quotaOptional → json
      expect(vm.COLLAPSE_GROUPS[0]).toBe('measured')
      // enterpriseProfile 必须留在第二位（REQ-P-01 / REQ-P-02：企业档案与三年基准值表）
      expect(vm.COLLAPSE_GROUPS[1]).toBe('enterpriseProfile')
      expect(vm.COLLAPSE_GROUPS[5]).toBe('exact')
      expect(vm.COLLAPSE_GROUPS[6]).toBe('quotaOptional')
      expect(vm.COLLAPSE_GROUPS[7]).toBe('json')
      wrapper.unmount()
    })
  })

  /* ==================== 精确核算组（15-05 / D-15-13 第二步「再并」） ==================== */

  describe('精确核算组（15-05 / D-15-13 / REQ-P-07）', () => {
    it('exact 组默认不展开；有上期时展开集合仍是 measured + carriedOver', async () => {
      const wrapper = mountForm()
      await flushPromises()
      expect(vmOf(wrapper).activeGroups).toEqual(['measured'])
      expect(vmOf(wrapper).activeGroups).not.toContain('exact')
      wrapper.unmount()

      vi.mocked(getPriorPeriodParams).mockResolvedValue({
        found: true,
        priorReportId: 88,
        priorReportNo: 'CR2025Q4001',
        periodYear: 2025,
        periodQuarter: 4,
        params: { rawCoalCarbonPercent: 58.2, rawCoalNcvKjPerKg: 20908 },
        derivedKeys: [],
        skippedRejectedPeriods: [],
      } as never)

      const wrapper2 = mountForm()
      await flushPromises()
      const vm2 = vmOf(wrapper2)
      vm2.formModel.periodYear = 2026
      await flushPromises()
      await wrapper2.vm.$nextTick()
      await flushPromises()

      expect(vm2.activeGroups).toEqual(['measured', 'carriedOver'])
      expect(vm2.activeGroups).not.toContain('exact')
      wrapper2.unmount()
    })

    it('apply 后 formModel.emissionData 与载荷逐字相同，且口径变为 STANDARD_FORM', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      // 先让实测层产出一份载荷，再被精确核算覆盖——验证「覆盖」而不是「追加」
      vm.measuredFuels.rawCoal.state = 'on'
      vm.measuredFuels.rawCoal.fc = 1000
      vm.measuredFuels.rawCoal.carbonPercent = 58.2
      vm.measuredFuels.rawCoal.ncv = 20908
      await flushPromises()
      await wrapper.vm.$nextTick()
      expect(vm.formModel.emissionData).not.toBe('')

      const payload = {
        emissionData: '{"scope1":80,"scope2":0,"desulf":20,"totalEmission":100}',
        totalEmission: 100,
        tab: 'powerGeneration' as const,
      }
      vm.onExactApply(payload)
      await flushPromises()

      // 逐字相同：不重新序列化、不补字段
      expect(vm.formModel.emissionData).toBe(payload.emissionData)
      expect(vm.formModel.calculationMethod).toBe(vm.METHOD_CODE.STANDARD_FORM)
      expect(vm.exactSummary).toEqual({ total: 100, tab: 'powerGeneration' })
      wrapper.unmount()
    })

    it('精确核算接管后，实测层变化不再静默覆盖它的载荷（jsonManuallyEdited 保护）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      const applied = '{"scope1":0,"scope2":30,"transmissionLoss":50,"sf6":7,"totalEmission":87}'
      vm.onExactApply({ emissionData: applied, totalEmission: 87, tab: 'powerGrid' })
      await flushPromises()

      expect(vm.jsonManuallyEdited).toBe(true)

      // 实测层改数 → 不得覆盖精确核算写入的载荷
      vm.measuredFuels.rawCoal.state = 'on'
      vm.measuredFuels.rawCoal.fc = 2000
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(vm.formModel.emissionData).toBe(applied)
      wrapper.unmount()
    })

    it('exactInitialFuel 由实测层组装（碳含量/发热量/消耗量带进精确核算组）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.measuredFuels.rawCoal.state = 'on'
      vm.measuredFuels.rawCoal.fc = 1000
      vm.measuredFuels.rawCoal.carbonPercent = 58.2
      vm.measuredFuels.rawCoal.ncv = 20908
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(vm.exactInitialFuel.rawCoal).toMatchObject({
        fc: 1000,
        carbonPercent: 58.2,
        ncvMeasured: 20908,
      })
      // 未填的煤种不编造值
      expect(vm.exactInitialFuel.cleanedCoal).toMatchObject({
        fc: null,
        carbonPercent: null,
        ncvMeasured: null,
      })
      wrapper.unmount()
    })

    it('「本期实测」组在 emissionData 非空时渲染构成清单（保存前核对）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      // 空载荷时不渲染（不制造空壳）
      expect(wrapper.find('[data-testid="measured-composition"]').exists()).toBe(false)

      const vm = vmOf(wrapper)
      vm.measuredFuels.rawCoal.state = 'on'
      vm.measuredFuels.rawCoal.fc = 1000
      vm.measuredFuels.rawCoal.carbonPercent = 58.2
      vm.measuredFuels.rawCoal.ncv = 20908
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(wrapper.find('[data-testid="measured-composition"]').exists()).toBe(true)
      // 构成清单来自 EmissionComposition（组件内部根类）
      expect(wrapper.find('[data-testid="measured-composition"]').html()).toContain('composition')
      wrapper.unmount()
    })
  })

  /* ==================== 本期实测层 → emissionData 接线（本阶段地基） ==================== */

  describe('实测层接线到 emissionData（T-15-16 / 判据 2）', () => {
    /** 在实测层填入四个值 */
    async function fillMeasured(wrapper: ReturnType<typeof mountForm>) {
      const vm = vmOf(wrapper)
      vm.measuredFuels.rawCoal.state = 'on'
      vm.measuredFuels.rawCoal.fc = 1000
      vm.measuredFuels.rawCoal.carbonPercent = 58.2
      vm.measuredFuels.rawCoal.ncv = 20908
      vm.purchasedElectricity = 42000
      await flushPromises()
      await wrapper.vm.$nextTick()
      return vm
    }

    it('填四个实测值后 emissionData 非空、可 parse，rawCoalCc === 27.8362', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = await fillMeasured(wrapper)

      const raw = vm.formModel.emissionData as string
      expect(raw.length).toBeGreaterThan(0)

      const parsed = JSON.parse(raw) as {
        scope1: Array<{ activity_data: number; emission_factor: number }>
        nationalStandardInputs: Record<string, unknown>
      }
      expect(parsed.nationalStandardInputs.rawCoalCc).toBe(27.8362)
      expect(parsed.nationalStandardInputs.rawCoalFc).toBe(1000)
      expect(parsed.nationalStandardInputs.rawCoalNcv).toBe(20908)
      expect(parsed.nationalStandardInputs.rawCoalOf).toBe(0.98)
      expect(parsed.nationalStandardInputs.purchasedElectricity).toBe(42000)
      expect(parsed.nationalStandardInputs.templateType).toBe('POWGEN_25')
      expect(parsed.scope1[0].activity_data).toBe(1000)
      wrapper.unmount()
    })

    it('emission_factor ≈ 2.0913（÷1000 回归会变 2091.3，此断言直接失败）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = await fillMeasured(wrapper)

      const parsed = JSON.parse(vm.formModel.emissionData as string) as {
        scope1: Array<{ activity_data: number; emission_factor: number }>
      }
      const row = parsed.scope1[0]
      expect(row.emission_factor).toBeCloseTo(2.0913, 3)
      // 量级护栏：因子超过 100 说明换算系数写成了 ÷1000
      expect(row.emission_factor).toBeLessThan(100)
      expect(row.activity_data * row.emission_factor).toBeCloseTo(2091.32, 0)
      wrapper.unmount()
    })

    it('清空某个实测值时 emissionData 随之重算，不残留上一次的旧值', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = await fillMeasured(wrapper)

      const before = vm.formModel.emissionData as string
      expect(before).toContain('20908')

      vm.measuredFuels.rawCoal.ncv = 18000
      await flushPromises()
      await wrapper.vm.$nextTick()

      const after = vm.formModel.emissionData as string
      expect(after).not.toBe(before)
      const parsed = JSON.parse(after) as { nationalStandardInputs: Record<string, unknown> }
      expect(parsed.nationalStandardInputs.rawCoalNcv).toBe(18000)
      // CC 随 NCV 变化重算（不复用旧值）
      expect(parsed.nationalStandardInputs.rawCoalCc).not.toBe(27.8362)
      wrapper.unmount()
    })

    it('清空全部实测值时 emissionData 回到空串（不写 {}，避免零排放草稿）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = await fillMeasured(wrapper)
      expect((vm.formModel.emissionData as string).length).toBeGreaterThan(0)

      vm.measuredFuels.rawCoal.state = null
      vm.measuredFuels.rawCoal.fc = null
      vm.measuredFuels.rawCoal.carbonPercent = null
      vm.measuredFuels.rawCoal.ncv = null
      vm.purchasedElectricity = null
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(vm.formModel.emissionData).toBe('')
      wrapper.unmount()
    })

    it('实测层只暴露四类输入（消耗量 / 净购入电量 / 碳含量% / 低位发热量），无第五类', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      // 单煤种、无上期：rawCoalFc + rawCoalCarbonPercent + rawCoalNcv + purchasedElectricity
      expect(vm.measuredFieldKeys.sort()).toEqual(
        ['purchasedElectricity', 'rawCoalCarbonPercent', 'rawCoalFc', 'rawCoalNcv'].sort(),
      )
      expect(vm.measuredFieldKeys).toHaveLength(4)
      wrapper.unmount()
    })

    it('有上期数据时需填字段 ≤ 3（碳含量与发热量已从化验单带出）', async () => {
      vi.mocked(getPriorPeriodParams).mockResolvedValue({
        found: true,
        priorReportId: 88,
        periodYear: 2025,
        periodQuarter: 4,
        params: { rawCoalCarbonPercent: 58.21, rawCoalNcvKjPerKg: 20908 },
        derivedKeys: ['rawCoalCarbonPercent'],
        skippedRejectedPeriods: [],
      } as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
      vm.formModel.periodYear = 2026
      vm.formModel.periodQuarter = 1
      await flushPromises()
      await wrapper.vm.$nextTick()
      await flushPromises()

      expect(vm.measuredFieldKeys.length).toBeLessThanOrEqual(3)
      wrapper.unmount()
    })

    it('手工编辑 JSON 后实测层变化不静默覆盖（jsonManuallyEdited 保护）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = await fillMeasured(wrapper)

      // 模拟用户在 JSON 文本区手工输入
      vm.formModel.emissionData = '{"scope1":[{"activity_data":1,"emission_factor":1}]}'
      ;(wrapper.vm as unknown as { jsonManuallyEdited: boolean }).jsonManuallyEdited = true
      await flushPromises()

      vm.measuredFuels.rawCoal.fc = 2000
      await flushPromises()
      await wrapper.vm.$nextTick()

      // 手工内容被保留，未被实测层覆盖
      expect(vm.formModel.emissionData).toBe('{"scope1":[{"activity_data":1,"emission_factor":1}]}')
      wrapper.unmount()
    })

    it('点「重新生成」后实测层重新接管', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = await fillMeasured(wrapper)

      vm.formModel.emissionData = '{"manual":true}'
      vm.jsonManuallyEdited = true
      await flushPromises()

      vm.regenerateEmissionData()
      await flushPromises()

      expect(vm.jsonManuallyEdited).toBe(false)
      expect(vm.formModel.emissionData).toContain('nationalStandardInputs')
      wrapper.unmount()
    })
  })

  /* ==================== 企业档案层（只读，REQ-P-01 / REQ-P-02 / T-15-17） ==================== */

  describe('企业档案只读层（REQ-P-01 / REQ-P-02 / D-15-10）', () => {
    it('渲染企业名与行业（来自 getEnterpriseInfo）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(getEnterpriseInfo).toHaveBeenCalled()
      expect(wrapper.find('[data-testid="profile-enterprise-name"]').text()).toContain('测试发电有限公司')
      expect(wrapper.find('[data-testid="profile-industry"]').text()).toContain('电力生产')
      wrapper.unmount()
    })

    it('行业为空时显示「未填写」，不显示空白', async () => {
      vi.mocked(getEnterpriseInfo).mockResolvedValueOnce({
        enterpriseName: '某公司',
        industry: '',
      } as never)

      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="profile-industry"]').text()).toContain('未填写')
      wrapper.unmount()
    })

    it('企业档案接口失败时显示「暂不可用」，不打断表单', async () => {
      vi.mocked(getEnterpriseInfo).mockRejectedValueOnce(new Error('boom'))

      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="profile-unavailable"]').exists()).toBe(true)
      // 表单其余部分照常可用
      expect(wrapper.find('[data-testid="create-title"]').exists()).toBe(true)
      expect(ElMessage.error).not.toHaveBeenCalled()
      wrapper.unmount()
    })

    it('机组类型来源是 formModel.unitType（CarbonReport.unitType 沿用），未选时给补填指引', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(wrapper.find('[data-testid="profile-unit-type"]').text()).toContain('未选择')

      vm.formModel.unitType = 'II'
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(wrapper.find('[data-testid="profile-unit-type"]').text()).toContain(vm.unitTypeLabel)
      wrapper.unmount()
    })

    it('组件内不存在对 Enterprise 机组类型字段的读取（D-15-10 结构性防线）', async () => {
      const source = readFileSync(
        resolve(process.cwd(), 'src/views/enterprise/CarbonReportForm.vue'),
        'utf-8',
      )
      // Enterprise 响应里没有机组类型字段；若未来有人新增并读取，这条会失败。
      // 只匹配「从 Enterprise 数据对象上取 unitType」的形态——`paramLayer.enterprise.unitType`
      // 是 i18n 词条名，不是数据读取，不能误判。
      expect(source).not.toMatch(/enterpriseProfile\??\.\s*unitType/)
      expect(source).not.toMatch(/info\??\.\s*unitType/)
      expect(source).not.toMatch(/EnterpriseResponse/)
    })

    it('企业档案组内不含任何可编辑输入元素', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const profile = wrapper.find('[data-testid="enterprise-profile-layer"]')
      expect(profile.exists()).toBe(true)
      expect(profile.find('input').exists()).toBe(false)
      expect(profile.find('textarea').exists()).toBe(false)
      expect(profile.find('el-select').exists()).toBe(false)
      expect(profile.find('el-input-number').exists()).toBe(false)
      wrapper.unmount()
    })
  })

  /* ==================== 行业基准值 4×3 表（REQ-P-02） ==================== */

  describe('行业基准值只读表（REQ-P-02 / T-15-13）', () => {
    const bench = (unitType: string, year: number, value: number) => ({
      industryCode: 'POWER',
      unitType,
      benchmarkYear: year,
      benchmarkKind: 'GENERATION_BENCHMARK',
      benchmarkValue: value,
      benchmarkUnit: 'tCO2/MWh',
    })

    it('已选机组类型时只渲染该机型一行 × 3 列（2024/2025/2026）', async () => {
      vi.mocked(getIndustryBenchmarks).mockResolvedValueOnce([
        bench('I', 2024, 0.79),
        bench('I', 2025, 0.78),
        bench('I', 2026, 0.75),
        bench('II', 2024, 0.85),
        bench('III', 2024, 0.9),
        bench('IV', 2024, 0.39),
      ] as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
      vm.formModel.unitType = 'I'
      await flushPromises()

      // 只显示选中机型：其余三类数值与该企业无关，铺满四行正是被修掉的信息噪音
      expect(vm.benchmarkRows).toHaveLength(1)
      expect(vm.benchmarkRows[0].unitType).toBe('I')
      expect(vm.BENCHMARK_YEARS).toEqual([2024, 2025, 2026])
      expect(vm.benchmarkRows[0].cells).toHaveLength(3)
      expect(wrapper.findAll('[data-testid="benchmark-table"] tbody tr')).toHaveLength(1)
      expect(wrapper.find('[data-testid="benchmark-row-I"]').text()).toContain('0.75')
      expect(wrapper.find('[data-testid="benchmark-row-II"]').exists()).toBe(false)
      wrapper.unmount()
    })

    it('未选机组类型时不铺四行，改显示引导语', async () => {
      vi.mocked(getIndustryBenchmarks).mockResolvedValueOnce([
        bench('I', 2024, 0.79),
        bench('II', 2024, 0.85),
        bench('III', 2024, 0.9),
        bench('IV', 2024, 0.39),
      ] as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.formModel.unitType).toBeFalsy()
      expect(vm.benchmarkRows).toHaveLength(0)
      expect(vm.benchmarkNeedsUnitType).toBe(true)
      expect(wrapper.find('[data-testid="benchmark-table"]').exists()).toBe(false)
      const hint = wrapper.find('[data-testid="benchmarks-need-unit-type"]')
      expect(hint.exists()).toBe(true)
      expect(hint.text()).toContain('机组类型')
      wrapper.unmount()
    })

    it('某年缺失时该格显示「该年度基准值未录入」，不是空白或 0', async () => {
      vi.mocked(getIndustryBenchmarks).mockResolvedValueOnce([
        bench('I', 2026, 0.75),
      ] as never)

      const wrapper = mountForm()
      await flushPromises()
      vmOf(wrapper).formModel.unitType = 'I'
      await flushPromises()

      // I 机组 2024 缺失
      const missing = wrapper.find('[data-testid="benchmark-missing-I-2024"]')
      expect(missing.exists()).toBe(true)
      expect(missing.text()).toContain('该年度基准值未录入')
      // 缺失格不得渲染 0：该行三个单元格里只有 2026 有值，
      // 2024 / 2025 必须都是「未录入」文案而不是 0
      const row = wrapper.find('[data-testid="benchmark-row-I"]')
      expect(row.findAll('.benchmark-missing')).toHaveLength(2)
      expect(row.findAll('.benchmark-value')).toHaveLength(1)
      wrapper.unmount()
    })

    it('基准值接口失败时显示「暂不可用」，不阻塞表单其余部分、不影响提交', async () => {
      vi.mocked(getIndustryBenchmarks).mockRejectedValueOnce(new Error('boom'))
      vi.mocked(createReport).mockResolvedValueOnce({ id: 90 } as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(wrapper.find('[data-testid="benchmarks-unavailable"]').exists()).toBe(true)
      expect(vm.benchmarksUnavailable).toBe(true)

      // 提交照常可用
      vm.formModel.title = '测试报告'
      vm.formModel.accountingPeriod = '2026-Q1'
      vm.measuredFuels.rawCoal.state = 'on'
      vm.measuredFuels.rawCoal.fc = 100
      vm.measuredFuels.rawCoal.carbonPercent = 50
      vm.measuredFuels.rawCoal.ncv = 20000
      await flushPromises()

      await vm.onSubmitForm()
      await flushPromises()
      expect(createReport).toHaveBeenCalled()
      wrapper.unmount()
    })

    it('一次请求拿全部年度（不传 year），避免三次异步分支', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(getIndustryBenchmarks).toHaveBeenCalled()
      const args = vi.mocked(getIndustryBenchmarks).mock.calls[0]
      expect(args[0]).toBeUndefined()
      wrapper.unmount()
    })
  })

  /* ==================== 系统预置层（只读 + 可改路径） ==================== */

  describe('系统预置只读层（REQ-P-02 / T-15-10）', () => {
    it('渲染四项只读值，默认不含可编辑输入元素', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.SYSTEM_PRESETS).toHaveLength(4)
      for (const preset of vm.SYSTEM_PRESETS) {
        const row = wrapper.find(`[data-testid="preset-${preset.key}"]`)
        expect(row.exists()).toBe(true)
        expect(row.find('[data-testid="preset-value-' + preset.key + '"]').exists()).toBe(true)
        expect(row.find('el-input-number').exists()).toBe(false)
      }
      wrapper.unmount()
    })

    it('四项都显示法规/国标出处', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const layer = wrapper.find('[data-testid="system-preset-layer"]')
      expect(layer.text()).toContain('生态环境部')
      expect(layer.text()).toContain('GB/T 32150-2015')
      wrapper.unmount()
    })

    it('「改为本期实测」把只读值转成输入（转换动作在界面上可见）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.presetOverrides.gridEmissionFactor).toBe(false)

      vm.togglePresetOverride('gridEmissionFactor')
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(vm.presetOverrides.gridEmissionFactor).toBe(true)
      expect(vm.presetOverrideValues.gridEmissionFactor).toBe(0.5703)
      expect(wrapper.find('[data-testid="preset-override-gridEmissionFactor"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('再点一次回到预置值（可逆，不留「看起来像实测」的残留）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.togglePresetOverride('coalOxidationRate')
      await flushPromises()
      expect(vm.presetOverrides.coalOxidationRate).toBe(true)

      vm.togglePresetOverride('coalOxidationRate')
      await flushPromises()
      expect(vm.presetOverrides.coalOxidationRate).toBe(false)
      expect(vm.presetOverrideValues.coalOxidationRate).toBeNull()
      wrapper.unmount()
    })
  })

  /* ==================== 专业推导层（只读，D-15-07 / REQ-P-03） ==================== */

  describe('专业推导只读层（D-15-07 / REQ-P-03 / T-15-11）', () => {
    it('渲染 NCV / CC / OF 三条推导链，且组内不含可编辑输入元素', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const derived = wrapper.find('[data-testid="derived-layer"]')
      expect(derived.exists()).toBe(true)
      const chains = derived.findAll('.derivation-chain')
      expect(chains.length).toBeGreaterThanOrEqual(3)
      expect(derived.find('input').exists()).toBe(false)
      expect(derived.find('textarea').exists()).toBe(false)
      expect(derived.find('el-input-number').exists()).toBe(false)
      wrapper.unmount()
    })

    it('推导链数字与表单输入实时联动（同一实现，不做第二套计算）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.measuredFuels.rawCoal.state = 'on'
      vm.measuredFuels.rawCoal.carbonPercent = 58.2
      vm.measuredFuels.rawCoal.ncv = 20908
      await flushPromises()
      await wrapper.vm.$nextTick()

      const derived = wrapper.find('[data-testid="derived-rawCoal"]')
      expect(derived.exists()).toBe(true)
      // 界面显示的 CC 与 deriveCarbonContent 的返回值逐字一致（27.8362，不是 27.84）
      expect(derived.text()).toContain('27.8362')
      expect(derived.text()).not.toContain('27.84')
      wrapper.unmount()
    })
  })

  /* ==================== 配额参数与校验（D-15-05 / D-15-09） ==================== */

  describe('配额参数不阻塞 + 煤种二态约束（D-15-05 / D-15-09）', () => {
    it('formRules 中不存在 outputQuantity / unitType 的 required', async () => {
      const source = readFileSync(
        resolve(process.cwd(), 'src/views/enterprise/CarbonReportForm.vue'),
        'utf-8',
      )
      const rulesBlock = source.slice(source.indexOf('const formRules'), source.indexOf('}', source.indexOf('const formRules')))
      // 整个 formRules 里不得再出现这两条的 required 定义
      expect(rulesBlock).not.toMatch(/outputQuantity:\s*\[\{\s*required:\s*true/)
      expect(rulesBlock).not.toMatch(/unitType:\s*\[\{\s*required:\s*true/)
    })

    it('配额组折叠时，仅填本期实测字段即可通过校验', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.title = '2026 Q1 报告'
      vm.formModel.accountingPeriod = '2026-Q1'
      vm.measuredFuels.rawCoal.state = 'on'
      vm.measuredFuels.rawCoal.fc = 1000
      vm.measuredFuels.rawCoal.carbonPercent = 58.2
      vm.measuredFuels.rawCoal.ncv = 20908
      vm.purchasedElectricity = 42000
      await flushPromises()

      // 目标字段确实存在，避免「桩返回 true 前没断言目标」的假绿
      expect(vm.formModel.title).toBe('2026 Q1 报告')
      expect(vm.measuredFuels.rawCoal.fc).toBe(1000)
      // 配额参数全空
      expect(vm.formModel.outputQuantity).toBeNull()
      expect(vm.formModel.unitType).toBe('')

      expect(vm.validateFuelStates()).toBe(true)
      wrapper.unmount()
    })

    it('填了实测值却没声明「有/无消耗」时校验不通过（D-15-05）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      // 什么都没填、也没声明 → 不阻断（否则空白表单连草稿都存不了）
      expect(vm.measuredFuels.rawCoal.state).toBeNull()
      expect(vm.validateFuelStates()).toBe(true)

      // 填了消耗量却没说「本期有/无消耗」→ 漏填，必须阻断
      vm.measuredFuels.rawCoal.fc = 1000
      expect(vm.validateFuelStates()).toBe(false)

      vm.measuredFuels.rawCoal.state = 'off'
      expect(vm.validateFuelStates()).toBe(true)

      vm.measuredFuels.rawCoal.state = 'on'
      expect(vm.validateFuelStates()).toBe(true)
      wrapper.unmount()
    })

    it('实测层已启用时，其余展示中的煤种也必须声明状态', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.addFuelSection() // 展开洗精煤小节
      await flushPromises()

      vm.measuredFuels.rawCoal.state = 'on'
      vm.measuredFuels.rawCoal.fc = 1000
      // 洗精煤小节还没声明 → 阻断
      expect(vm.validateFuelStates()).toBe(false)

      vm.measuredFuels.cleanedCoal.state = 'off'
      expect(vm.validateFuelStates()).toBe(true)
      wrapper.unmount()
    })

    it('「本期无消耗」时该煤种不产出行，也不写非零消耗量', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.measuredFuels.rawCoal.state = 'off'
      vm.measuredFuels.rawCoal.carbonPercent = 58.2
      vm.measuredFuels.rawCoal.ncv = 20908
      vm.purchasedElectricity = 100
      await flushPromises()
      await wrapper.vm.$nextTick()

      const parsed = JSON.parse(vm.formModel.emissionData as string) as {
        scope1?: unknown[]
        nationalStandardInputs: Record<string, unknown>
      }
      // 消耗量按 0 提交（如实申报零消耗），但 scope1 不写该行
      expect(parsed.nationalStandardInputs.rawCoalFc).toBe(0)
      expect(parsed.scope1).toBeUndefined()
      wrapper.unmount()
    })

    it('机组类型有值时提交载荷带上，无值时是 undefined', async () => {
      vi.mocked(createReport).mockResolvedValue({ id: 91 } as never)
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.title = 'R1'
      vm.formModel.accountingPeriod = '2026-Q1'
      vm.measuredFuels.rawCoal.state = 'on'
      vm.measuredFuels.rawCoal.fc = 100
      vm.measuredFuels.rawCoal.carbonPercent = 50
      vm.measuredFuels.rawCoal.ncv = 20000
      await flushPromises()

      await vm.onSubmitForm()
      await flushPromises()
      let payload = vi.mocked(createReport).mock.calls[0][0] as unknown as Record<string, unknown>
      expect(payload.unitType).toBeUndefined()

      vm.formModel.unitType = 'IV'
      await vm.onSubmitForm()
      await flushPromises()
      payload = vi.mocked(createReport).mock.calls[1][0] as unknown as Record<string, unknown>
      expect(payload.unitType).toBe('IV')
      wrapper.unmount()
    })

    it('多煤种小节可增删，默认只显示原煤（单煤种企业可见项最少）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.activeFuelPrefixes).toEqual(['rawCoal'])

      vm.addFuelSection()
      await flushPromises()
      expect(vm.activeFuelPrefixes).toHaveLength(2)
      expect(vm.activeFuelPrefixes[1]).toBe('cleanedCoal')

      vm.removeFuelSection('cleanedCoal')
      await flushPromises()
      expect(vm.activeFuelPrefixes).toEqual(['rawCoal'])
      // 原煤小节不可移除（否则表单会变成空的）
      vm.removeFuelSection('rawCoal')
      await flushPromises()
      expect(vm.activeFuelPrefixes).toEqual(['rawCoal'])
      wrapper.unmount()
    })

    it('五个煤种都能单独进入载荷（只填非原煤煤种时不静默丢失）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      // 展开型煤小节并只填它
      vm.addFuelSection()
      vm.addFuelSection()
      vm.addFuelSection() // rawCoal, cleanedCoal, otherWashedCoal, briquette
      await flushPromises()

      vm.measuredFuels.briquette.state = 'on'
      vm.measuredFuels.briquette.fc = 500
      vm.measuredFuels.briquette.carbonPercent = 23.9
      vm.measuredFuels.briquette.ncv = 17000
      await flushPromises()
      await wrapper.vm.$nextTick()

      const parsed = JSON.parse(vm.formModel.emissionData as string) as {
        scope1: Array<{ name: string; emission_factor: number }>
        nationalStandardInputs: Record<string, unknown>
      }
      const names = parsed.scope1.map((r) => r.name)
      expect(names).toContain('型煤')
      // 型煤的 OF 经 fuelTableKey 归一后为 0.98，不是 undefined
      expect(parsed.nationalStandardInputs.briquetteOf).toBe(0.98)
      wrapper.unmount()
    })
  })

  /* ==================== 报告口径由系统写入、界面只读（REQ-P-10 / 判据 7） ==================== */

  describe('核算口径系统写入 + 只读展示（REQ-P-10 / 判据 7 / T-15-50 / T-15-51）', () => {
    it('METHOD_CODE 三项都短于后端 100 字符列约束', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const codes = vmOf(wrapper).METHOD_CODE
      for (const value of Object.values(codes)) {
        expect(value.length).toBeLessThan(100)
      }
      wrapper.unmount()
    })

    it('创建态填数后 calculationMethod === METHOD_CODE.STANDARD_FORM', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.formModel.calculationMethod).toBe('')
      vm.measuredFuels.rawCoal.state = 'on'
      vm.measuredFuels.rawCoal.fc = 100
      vm.measuredFuels.rawCoal.carbonPercent = 50
      vm.measuredFuels.rawCoal.ncv = 20000
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(vm.formModel.calculationMethod).toBe(vm.METHOD_CODE.STANDARD_FORM)
      wrapper.unmount()
    })

    it('导入确认后 calculationMethod 等于预览体给出的值（后端带「（导入）」的既有口径）', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce(validPreview as never)
      vi.mocked(createReport).mockResolvedValueOnce({ id: 61 } as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()
      await vm.onConfirmImport()
      await flushPromises()

      expect(vm.formModel.calculationMethod).toBe(validPreview.suggestedMeta.calculationMethod)
      const payload = vi.mocked(createReport).mock.calls[0][0] as { calculationMethod?: string }
      expect(payload.calculationMethod).toBe(validPreview.suggestedMeta.calculationMethod)
      wrapper.unmount()
    })

    it('导入预览体没有口径时落 STANDARD_TEMPLATE，不回落到国标标准名', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce({
        ...validPreview,
        suggestedMeta: { ...validPreview.suggestedMeta, calculationMethod: null },
      } as never)
      vi.mocked(createReport).mockResolvedValueOnce({ id: 62 } as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      await vm.onImportFile(new File(['x'], 'a.xlsx'))
      await flushPromises()
      await vm.onConfirmImport()
      await flushPromises()

      expect(vm.formModel.calculationMethod).toBe(vm.METHOD_CODE.STANDARD_TEMPLATE)
      expect(vm.formModel.calculationMethod).not.toBe('GB/T 32150')
      wrapper.unmount()
    })

    it('编辑态回填自由文本口径时不被覆盖（T-15-51）', async () => {
      const wrapper = mountForm({
        mode: 'edit',
        reportId: 7,
        initial: {
          id: 7,
          title: '存量报告',
          accountingPeriod: '2024-Q4',
          reportType: 1,
          calculationMethod: '按老板要求估的',
          emissionData: '{"scope1":[{"activity_data":10,"emission_factor":2}]}',
        },
      })
      await flushPromises()

      const vm = vmOf(wrapper)
      // 原文保留，不改写、不补成国标口径
      expect(vm.formModel.calculationMethod).toBe('按老板要求估的')
      // 只读标签如实说「未标注口径」，原始内容附注出来
      expect(vm.methodLabel(vm.formModel.calculationMethod as string)).toBe('未标注口径')
      expect(vm.showLegacyRaw).toBe(true)
      expect(vm.rawMethodText).toBe('按老板要求估的')
      wrapper.unmount()
    })

    it('表单不再渲染 data-testid="create-method" 的 textarea（口径不可手填）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="create-method"]').exists()).toBe(false)
      // 只剩只读标签
      expect(wrapper.find('[data-testid="calc-method-readonly"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="calc-method-tag"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('表单里的口径标签对空值显示「未标注口径」而不是国标核算', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const tag = wrapper.find('[data-testid="calc-method-tag"]')
      expect(tag.text()).toBe('未标注口径')
      wrapper.unmount()
    })

    it('创建态不渲染存量口径提示（尚未创建的报告不可能「创建于规范之前」）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      // 创建态 calculationMethod 为空是正常初始值，不是「未标注的存量值」
      expect(wrapper.find('[data-testid="calc-method-raw"]').exists()).toBe(false)
      expect(vmOf(wrapper).showLegacyRaw).toBe(false)
      wrapper.unmount()
    })

    it('编辑态口径未标注时才渲染存量原文（回归锚点）', async () => {
      const wrapper = mountForm({
        visible: true,
        mode: 'edit',
        reportId: 7,
        initial: {
          id: 7,
          title: '存量报告',
          accountingPeriod: '2024-Q4',
          reportType: 1,
          calculationMethod: '按老板要求估的',
          emissionData: '{"scope1":[{"activity_data":10,"emission_factor":2}]}',
        },
      })
      await flushPromises()

      const raw = wrapper.find('[data-testid="calc-method-raw"]')
      expect(raw.exists()).toBe(true)
      expect(raw.text()).toContain('按老板要求估的')
      wrapper.unmount()
    })

    it('口径反解覆盖后端两种真实导入字符串（Phase 9/10 存量不被误标）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.methodLabel('GB/T 32150-2015 发电企业25参数国标公式（导入）')).toBe('国标模板参数法')
      expect(vm.methodLabel('GB/T 32150-2015 电网企业9参数国标公式（导入）')).toBe('国标模板参数法')
      wrapper.unmount()
    })
  })
})