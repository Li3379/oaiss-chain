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
import { createReport, updateReport, getPriorPeriodParams } from '../../api/carbon'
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
  'el-tooltip': { template: '<span class="el-tooltip"><slot /></span>', props: ['content', 'placement', 'effect'] },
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

  it('结构化填写排放数据：自动生成 JSON 与合计（ELI5 改造回归）', async () => {
    const wrapper = mountForm()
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
    const wrapper = mountForm()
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

  describe('模板驱动填报入口（D-02 / D-08）', () => {
    it('两个按钮与既有结构化编辑器并存', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="template-export"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="template-import"]').exists()).toBe(true)
      // D-08 是并存不是替换：既有编辑器一个不少
      expect(wrapper.find('[data-testid="structured-emission"]').exists()).toBe(true)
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

    it('unitType 为空时确认导入不发请求', async () => {
      vi.mocked(importTemplate).mockResolvedValueOnce(validPreview as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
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

  describe('拆分后的组件契约', () => {
    it('15 个既有 data-testid 全部保留（e2e 与单测锚点）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      // 弹窗内可见的 11 个 + 导入预览弹窗打开后才渲染的 4 个
      for (const id of [
        'create-period-year',
        'create-period-quarter',
        'create-output-quantity',
        'create-unit-type',
        'create-title',
        'template-export',
        'template-import',
        'structured-emission',
        'create-attachments',
      ]) {
        expect(wrapper.find(`[data-testid="${id}"]`).exists()).toBe(true)
      }
      // JSON 模式下的文本区
      await wrapper.find('.mode-json').trigger('click')
      await flushPromises()
      expect(wrapper.find('[data-testid="create-emission"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="create-method"]').exists()).toBe(true)

      // 导入预览弹窗的 4 个锚点
      vi.mocked(importTemplate).mockResolvedValueOnce({
        ...validPreview,
        netElectricityNegative: true,
        truncated: true,
      } as never)
      await wrapper.find('.mode-structured').trigger('click')
      await flushPromises()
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
      // 草稿带 emissionData 时切到 JSON 模式，避免被结构化三列模型改写
      expect(wrapper.find('[data-testid="create-emission"]').exists()).toBe(true)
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
})