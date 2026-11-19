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
  createReport: vi.fn(() => Promise.resolve({ id: 1 })),
  updateReport: vi.fn(() => Promise.resolve({ id: 1 })),
  deleteReport: vi.fn(() => Promise.resolve()),
  submitReport: vi.fn(() => Promise.resolve()),
  getAiReportAnalysis: vi.fn(),
  getReport: vi.fn(),
}))

// 模板 API 必须整体 mock：否则子组件会 import 真实的 request.ts 实例，
// 测试随 axios 初始化漂移（且真实网络调用会在 CI 里静默超时）。
vi.mock('../../api/carbonTemplate', () => ({
  downloadTemplate: vi.fn(() => Promise.resolve(new Blob(['x']))),
  importTemplate: vi.fn(),
}))

vi.mock('../../api/file', () => ({
  uploadFile: vi.fn(() => Promise.resolve({ objectName: 'obj-1', url: 'http://minio/obj-1', size: 2048 })),
}))

// 准入证书状态：批量送审入口受门禁前置拦截，需要一张有效证书才能走到 submitReport
vi.mock('../../api/enterprise', () => ({
  getMyEnterpriseAdmission: vi.fn(() =>
    Promise.resolve([
      {
        id: 1,
        enterpriseId: 1,
        certificateNo: 'CERT-1',
        issuedDate: '2020-01-01',
        expiryDate: '2099-12-31',
        status: 1,
        createdAt: '2020-01-01T00:00:00',
        updatedAt: '2020-01-01T00:00:00',
      },
    ]),
  ),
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
import CarbonReportForm from '../enterprise/CarbonReportForm.vue'
import CarbonAiAnalysisDialog from '../../components/CarbonAiAnalysisDialog.vue'
import { getMyReports, deleteReport, submitReport, getAiReportAnalysis } from '../../api/carbon'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useCertificateStatus } from '../../composables/useCertificateStatus'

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
  // 真实 el-table 需要布局测量才渲染行；替身按 data 逐行展开。
  // 空数据时渲染 empty 槽（与真实组件一致），否则空态文案无法被断言。
  'el-table': {
    props: ['data', 'border', 'emptyText'],
    setup(props: { data?: Record<string, unknown>[] }, { slots }: { slots: Record<string, (() => any[]) | undefined> }) {
      return () => {
        const rows = props.data ?? []
        return h('table', [
          h('tbody', rows.length === 0
            ? [h('tr', [h('td', slots.empty?.() ?? [])])]
            : rows.map((row) =>
                h('tr', (slots.default?.() ?? []).map((column: any) => h('td', cloneVNode(column, { row })))),
              )),
          ...(slots.append?.() ?? []),
        ])
      }
    },
  },
  'el-table-column': {
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip', 'row'],
    setup(
      props: { prop?: string; row?: Record<string, unknown> },
      { slots }: { slots: Record<string, ((scope: { row: Record<string, unknown> }) => any) | undefined> },
    ) {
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
    template: '<div class="el-radio-group"><slot /></div>',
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
  'el-upload': {
    template: '<div class="el-upload"><slot /></div>',
    props: ['autoUpload', 'showFileList', 'accept', 'disabled', 'onChange'],
  },
  // 模板下载下拉位于子组件 CarbonReportForm；真实 el-dropdown 会往 <span> 写
  // 对象型 aria 属性，happy-dom 抛 "Cannot convert object to primitive value"，
  // 故这里也要提供最小替身（全局 stubs 会一并作用于子组件）。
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
}

function mountComponent() {
  return mount(CarbonUpload, {
    global: {
      plugins: [createPinia()],
      stubs,
    },
  })
}

type ComponentVm = {
  viewDetail: (row: { id: number; status: number }) => Promise<void> | void
  dialogVisible: boolean
  editingReportId: number | null
  formMode: 'create' | 'edit'
  openAddDialog: (initial?: Record<string, unknown> | null) => void
  onDeleteReport: (row: Record<string, unknown>) => Promise<void>
  onBatchSubmit: () => Promise<void>
  toggleRowSelect: (id: number, checked: boolean) => void
  onSizeChange: (size: number) => void
  onCurrentChange: (page: number) => void
  onQuery: () => void
  onResetQuery: () => void
  onGenerateAiAnalysis: (report: Record<string, unknown> | null) => void
  searchForm: { title: string; accountingPeriod: string }
  currentPage: number
  pageSize: number
  selectedIds: number[]
  aiAnalysisDialogVisible: boolean
}

const vmOf = (wrapper: ReturnType<typeof mountComponent>) => wrapper.vm as unknown as ComponentVm

describe('CarbonUpload.vue（列表与送审编排）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
    mockRoute.query = {}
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
    expect(wrapper.text()).toContain('报告1')
    wrapper.unmount()
  })

  it('打开 AI 分析弹窗时把目标报告交给 CarbonAiAnalysisDialog（宿主只负责选中与置真）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    // 拆分后：列表页不再组装请求体，只把报告交给子组件并把弹窗置真
    vmOf(wrapper).onGenerateAiAnalysis({ id: 1, totalEmission: 0, emissionData: '' })
    await flushPromises()

    const vm = vmOf(wrapper)
    expect(vm.aiAnalysisDialogVisible).toBe(true)
    const dialog = wrapper.findComponent(CarbonAiAnalysisDialog)
    expect(dialog.exists()).toBe(true)
    expect(dialog.props('report')).toMatchObject({ id: 1 })
    wrapper.unmount()
  })

  it('onGenerateAiAnalysis 收到空报告时静默返回，不打开弹窗', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vmOf(wrapper).onGenerateAiAnalysis(null)
    await flushPromises()

    expect(vmOf(wrapper).aiAnalysisDialogVisible).toBe(false)
    wrapper.unmount()
  })

  it('点击查看详情触发 router.push 并携带对应的报告 ID 参数（深链跳转）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    vmOf(wrapper).viewDetail({ id: 9, status: 5 })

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

    vmOf(wrapper).viewDetail({ id: 42, status: 5 })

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
    const vm = vmOf(wrapper)
    expect(vm.dialogVisible).toBe(true)
    expect(vm.editingReportId).toBe(42)
    expect(vm.formMode).toBe('edit')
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

    expect(vmOf(wrapper).dialogVisible).toBe(false)

    mockRoute.query = {}
    wrapper.unmount()
  })

  it('「创建」按钮打开创建态表单，并把 props 传给 CarbonReportForm', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const createButton = wrapper.findAll('button').find((btn) => btn.text() === '创建')
    expect(createButton).toBeTruthy()
    await createButton!.trigger('click')
    await flushPromises()

    const vm = vmOf(wrapper)
    expect(vm.dialogVisible).toBe(true)
    expect(vm.formMode).toBe('create')
    expect(vm.editingReportId).toBeNull()

    const form = wrapper.findComponent(CarbonReportForm)
    expect(form.exists()).toBe(true)
    expect(form.props('visible')).toBe(true)
    expect(form.props('mode')).toBe('create')
    expect(form.props('reportId')).toBeNull()
    wrapper.unmount()
  })

  it('表单发出 saved 后刷新列表', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    expect(getMyReports).toHaveBeenCalledTimes(1)

    wrapper.findComponent(CarbonReportForm).vm.$emit('saved', { id: 1 })
    await flushPromises()

    expect(getMyReports).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('删除草稿后刷新列表', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    await vmOf(wrapper).onDeleteReport({ id: 3, reportNo: 'CR1' })
    await flushPromises()

    expect(ElMessageBox.confirm).toHaveBeenCalled()
    expect(deleteReport).toHaveBeenCalledWith(3)
    expect(getMyReports).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('未勾选任何草稿时批量送审给出警告且不提交', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    await vmOf(wrapper).onBatchSubmit()
    await flushPromises()

    expect(ElMessage.warning).toHaveBeenCalled()
    expect(submitReport).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('勾选后批量送审逐条提交并按成功数汇总', async () => {
    // 准入证书是全局单例状态，由 AdmissionStatusBanner 在真实应用里刷新；
    // 单测里直接调用同一 composable 的 refreshAdmission() 把它置为有证书。
    const cert = useCertificateStatus()
    cert.resetAdmission()
    await cert.refreshAdmission()

    const wrapper = mountComponent()
    await flushPromises()

    const vm = vmOf(wrapper)
    vm.toggleRowSelect(1, true)
    vm.toggleRowSelect(2, true)
    expect(vm.selectedIds).toEqual([1, 2])

    await vm.onBatchSubmit()
    await flushPromises()

    expect(submitReport).toHaveBeenCalledTimes(2)
    expect(submitReport).toHaveBeenCalledWith(1)
    expect(submitReport).toHaveBeenCalledWith(2)
    expect(ElMessage.success).toHaveBeenCalled()
    expect(vm.selectedIds).toEqual([])
    wrapper.unmount()
    cert.resetAdmission()
  })

  it('筛选与分页参数原样透传给 getMyReports', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = vmOf(wrapper)
    vm.searchForm.title = '季度'
    vm.searchForm.accountingPeriod = '2024-Q1'
    vm.onQuery()
    await flushPromises()

    const lastCall = vi.mocked(getMyReports).mock.calls.at(-1)?.[0] as Record<string, unknown>
    expect(lastCall.title).toBe('季度')
    expect(lastCall.accountingPeriod).toBe('2024-Q1')
    expect(lastCall.pageNum).toBe(1)

    vm.onSizeChange(50)
    await flushPromises()
    expect(vm.pageSize).toBe(50)
    expect(vm.currentPage).toBe(1)

    vm.onCurrentChange(3)
    await flushPromises()
    expect(vm.currentPage).toBe(3)

    vm.onResetQuery()
    await flushPromises()
    expect(vm.searchForm.title).toBe('')
    expect(vm.searchForm.accountingPeriod).toBe('')
    wrapper.unmount()
  })

  /**
   * 15-05 / D-15-13：计算器并入填报弹窗后，`oaiss_prefilled_carbon_draft`
   * 不再被写入，因此本页也不再有消费它的分支。
   *
   * 这条测试锁定「已死的通道不得复活」：即便用户浏览器里残留旧键，
   * 打开页面也不该凭空弹出一张草稿表单——那会让用户以为系统读到了一份
   * 他从未创建过的数据。
   */
  it('不再消费旧的计算器草稿键（精确核算改为同屏写回后该通道已删除）', async () => {
    localStorage.setItem(
      'oaiss_prefilled_carbon_draft',
      JSON.stringify({ title: '预填标题', accountingPeriod: '2024-Q3', emissionData: '{"scope1":[]}' }),
    )

    const wrapper = mountComponent()
    await flushPromises()

    const vm = vmOf(wrapper)
    expect(vm.dialogVisible).toBe(false)
    // 也不主动删除用户数据：既然不读，就什么都不做
    expect(localStorage.getItem('oaiss_prefilled_carbon_draft')).not.toBeNull()
    wrapper.unmount()
    localStorage.clear()
  })

  it('列表页不再承载表单逻辑（拆分边界回归）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    // 表单内部锚点必须只存在于子组件：可见时它们来自 CarbonReportForm 的模板，
    // 而不是宿主页自己渲染
    await vmOf(wrapper).openAddDialog()
    await flushPromises()

    const form = wrapper.findComponent(CarbonReportForm)
    expect(form.exists()).toBe(true)
    // 宿主页根节点不含 data-testid 为 create-period-year 的元素
    expect(wrapper.findAll('[data-testid="create-period-year"]').length).toBe(
      form.findAll('[data-testid="create-period-year"]').length,
    )
    wrapper.unmount()
    localStorage.clear()
  })

  /**
   * 判据 5 的可执行回归锚（15-04 Task 3，Phase 20 / D-20-05 改写）。
   *
   * 填报路径只剩折叠表单（主）。三列估算器与 25 参入口整体删除后，
   * 这条测试防止它们被「重新加回来」——一旦有人恢复 radio、三列区块、
   * JSON 文本区或模板导出/导入入口，这里立刻变红。
   *
   * 方向说明：模板导出/导入与裸 JSON 入口已按 D-20-05 移除，本条断言它们不复活
   * （断言 `toBe(false)` 而不是删掉用例——删断言等于删掉防线）。
   */
  it('填报路径收敛：无「按项目填写」、无三列估算、25 参入口不再可见', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    await vmOf(wrapper).openAddDialog()
    await flushPromises()

    const dialog = wrapper.find('.el-dialog')
    expect(dialog.exists()).toBe(true)

    // 1. 不出现「按项目填写（推荐）」这个默认选中项
    expect(dialog.text()).not.toContain('按项目填写')
    // 2. 三列估算容器不存在
    expect(wrapper.find('[data-testid="structured-emission"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="structured-total"]').exists()).toBe(false)
    // 3. 模板导出/导入入口已按 D-20-05 移除，不得复活
    expect(wrapper.find('[data-testid="template-export"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="template-import"]').exists()).toBe(false)
    // 4. 裸 JSON 文本区同样已移除
    expect(wrapper.find('[data-testid="create-emission"]').exists()).toBe(false)
    // 5. 正向上场：唯一排放录入面是两个数字
    expect(wrapper.find('[data-testid="two-number-scope1"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="two-number-scope2"]').exists()).toBe(true)

    wrapper.unmount()
    localStorage.clear()
  })

  // ==================== 工作台「去处理」落点：?status= 筛选消费（D-16-01） ====================

  describe('待处理筛选（工作台「去处理」落点）', () => {
    const draftRow = { id: 1, reportNo: 'R-DRAFT', title: '草稿报告', status: 0 }
    const rejectedRow = { id: 2, reportNo: 'R-REJ', title: '被驳回报告', status: 4 }
    const submittedRow = { id: 3, reportNo: 'R-SUB', title: '已提交报告', status: 1 }

    it('混合态：不带 status 请求一次，再由前端过滤，并显示筛选条', async () => {
      mockRoute.query = { status: 'draft,rejected' }
      vi.mocked(getMyReports).mockResolvedValueOnce({
        items: [draftRow, rejectedRow, submittedRow] as never,
        total: 3,
      } as never)

      const wrapper = mountComponent()
      await flushPromises()

      // 混合态后端收不了（只收单个 Integer）：不带 status 请求一次，再前端过滤
      expect(getMyReports).toHaveBeenCalledWith(
        expect.objectContaining({ status: undefined }),
      )
      expect(wrapper.find('.todo-filter-bar').exists()).toBe(true)
      expect(wrapper.text()).toContain('待处理：草稿 + 驳回')
      // 已提交的报告被过滤掉，只剩草稿 + 驳回
      expect(wrapper.text()).toContain('草稿报告')
      expect(wrapper.text()).toContain('被驳回报告')
      expect(wrapper.text()).not.toContain('已提交报告')

      wrapper.unmount()
    })

    it('单状态直接把 status 传给后端', async () => {
      mockRoute.query = { status: 'draft' }
      vi.mocked(getMyReports).mockResolvedValueOnce({ items: [draftRow] as never, total: 1 } as never)

      const wrapper = mountComponent()
      await flushPromises()

      expect(getMyReports).toHaveBeenCalledWith(
        expect.objectContaining({ status: 0 }),
      )
      expect(wrapper.find('.todo-filter-bar').exists()).toBe(true)

      wrapper.unmount()
    })

    it('未知 status 值退化为不过滤（不显示筛选条）', async () => {
      mockRoute.query = { status: 'nonsense' }
      vi.mocked(getMyReports).mockResolvedValueOnce({
        items: [draftRow, submittedRow] as never,
        total: 2,
      } as never)

      const wrapper = mountComponent()
      await flushPromises()

      expect(wrapper.find('.todo-filter-bar').exists()).toBe(false)
      expect(wrapper.text()).toContain('已提交报告')

      wrapper.unmount()
    })

    it('快捷切换「仅草稿」收窄到单态并同步 URL', async () => {
      mockRoute.query = { status: 'draft,rejected' }
      vi.mocked(getMyReports).mockResolvedValue({ items: [draftRow, rejectedRow] as never, total: 2 } as never)

      const wrapper = mountComponent()
      await flushPromises()

      const draftButton = wrapper.findAll('button').find((b) => b.text() === '仅草稿')
      expect(draftButton).toBeTruthy()
      await draftButton!.trigger('click')
      await flushPromises()

      expect(mockReplace).toHaveBeenCalledWith({
        path: '/enterprise/carbon/upload',
        query: { status: 'draft' },
      })
      // 单状态请求带上 status=0
      expect(getMyReports).toHaveBeenLastCalledWith(expect.objectContaining({ status: 0 }))

      wrapper.unmount()
    })

    it('清除筛选把模式置空、从 URL 移除 status 并重新查询', async () => {
      mockRoute.query = { status: 'draft,rejected' }
      vi.mocked(getMyReports).mockResolvedValue({ items: [draftRow] as never, total: 1 } as never)

      const wrapper = mountComponent()
      await flushPromises()

      const clearButton = wrapper.findAll('button').find((b) => b.text() === '清除筛选')
      expect(clearButton).toBeTruthy()
      await clearButton!.trigger('click')
      await flushPromises()

      expect(mockReplace).toHaveBeenCalledWith({
        path: '/enterprise/carbon/upload',
        query: {},
      })
      expect(getMyReports).toHaveBeenLastCalledWith(expect.objectContaining({ status: undefined }))
      expect(wrapper.find('.todo-filter-bar').exists()).toBe(false)

      wrapper.unmount()
    })

    it('待处理视图下空结果给白话空态，而不是「还没有报告，去创建」', async () => {
      mockRoute.query = { status: 'draft,rejected' }
      vi.mocked(getMyReports).mockResolvedValueOnce({ items: [submittedRow] as never, total: 1 } as never)

      const wrapper = mountComponent()
      await flushPromises()

      expect(wrapper.text()).toContain('当前没有待处理的报告')

      wrapper.unmount()
    })
  })
})

/**
 * AI 弹窗的请求口径用例。
 *
 * 请求体组装随 D-15-13 一起搬到 CarbonAiAnalysisDialog；「不得用基准值兜底」
 * 与「失败不渲染空报告」这两条判据必须跟着请求走，否则它们会在宿主页
 * 变成「断言一个不再存在的函数」的假绿。
 */
describe('CarbonAiAnalysisDialog.vue（AI 分析弹窗）', () => {
  const mountDialog = (report: Record<string, unknown> | null) =>
    mount(CarbonAiAnalysisDialog, {
      props: { visible: true, report: report as never },
      global: { plugins: [createPinia()], stubs },
    })

  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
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

    const wrapper = mountDialog({ id: 1, totalEmission: 0, emissionData: '' })
    await flushPromises()

    // 绝不再把 370.5 / 250.5 / 120.0 作为兜底发给模型
    const payload = vi.mocked(getAiReportAnalysis).mock.calls[0][0]
    expect(payload.total_emission).toBe(0)
    expect(payload.scope1_emission).toBe(0)
    expect(payload.scope2_emission).toBe(0)
    expect(payload.desulf_emission).toBe(0)

    expect(wrapper.find('[data-testid="ai-insufficient-data"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('模型调用失败时显示错误提示而不是空报告', async () => {
    vi.mocked(getAiReportAnalysis).mockRejectedValueOnce(new Error('ml down'))

    const wrapper = mountDialog({ id: 2, totalEmission: 100, emissionData: '' })
    await flushPromises()

    expect(ElMessage.error).toHaveBeenCalled()
    expect(wrapper.find('[data-testid="ai-analysis-error"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('report 为空时「重试」按钮禁用且不发请求', async () => {
    const wrapper = mountDialog(null)
    await flushPromises()

    expect(getAiReportAnalysis).not.toHaveBeenCalled()
    const retry = wrapper.findAll('button').find((btn) => btn.attributes('disabled') !== undefined)
    expect(retry).toBeTruthy()
    wrapper.unmount()
  })
})