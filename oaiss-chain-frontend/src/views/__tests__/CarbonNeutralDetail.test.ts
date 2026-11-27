import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'

vi.mock('../../api/carbonNeutral', () => ({
  getProject: vi.fn(() => Promise.resolve({ projectName: '测试项目', status: 'DRAFT', expectedReduction: 100 })),
  updateProject: vi.fn(),
  submitProject: vi.fn(() => Promise.resolve()),
  startProject: vi.fn(() => Promise.resolve()),
  submitVerification: vi.fn(() => Promise.resolve()),
  updateMonitoring: vi.fn(() => Promise.resolve()),
  applyCertification: vi.fn(() => Promise.resolve()),
  terminateProject: vi.fn(() => Promise.resolve()),
  useCredits: vi.fn(() => Promise.resolve()),
}))

vi.mock('../../api/carbon', () => ({
  getMyReports: vi.fn(() => Promise.resolve({ items: [], total: 0, page: 1, size: 100, totalPages: 0 })),
}))

vi.mock('vue-router', () => ({
  useRoute: vi.fn(() => ({ params: { id: '1' } })),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

vi.mock('../../components/PageContainer.vue', () => ({
  default: {
    template: '<div class="page-container"><slot /></div>',
    props: ['title', 'description'],
  },
}))

import CarbonNeutralDetail from '../enterprise/CarbonNeutralDetail.vue'
import { getProject, useCredits } from '../../api/carbonNeutral'
import { getMyReports } from '../../api/carbon'
import { ElMessage } from 'element-plus'

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /><slot name="header" /></div>' },  'el-breadcrumb': { template: '<div class="el-breadcrumb"><slot /></div>' },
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
    props: ['modelValue', 'type', 'placeholder', 'showPassword', 'clearable', 'rows', 'min', 'max'],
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
  'el-descriptions': { template: '<div class="el-descriptions"><slot /></div>', props: ['column', 'border'] },
  'el-descriptions-item': { template: '<div class="el-descriptions-item"><slot /></div>', props: ['label'] },
  'el-tabs': { template: '<div class="el-tabs"><slot /></div>', props: ['modelValue'] },
  'el-tab-pane': { template: '<div class="el-tab-pane"><slot /></div>', props: ['label', 'name'] },
  'el-dialog': {
    template: '<div class="el-dialog" v-if="modelValue"><slot /><slot name="footer" /></div>',
    props: ['modelValue', 'title', 'width', 'destroyOnClose'],
    emits: ['update:modelValue'],
  },
  'el-select': {
    template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', Number($event.target.value))"><slot /></select>',
    props: ['modelValue', 'placeholder', 'loading', 'clearable'],
    emits: ['update:modelValue'],
  },
  'el-option': {
    template: '<option :value="value"><slot /></option>',
    props: ['label', 'value'],
  },
}

function mountDetail() {
  return mount(CarbonNeutralDetail, {
    global: { stubs },
    attachTo: document.body,
  })
}

async function flush() {
  await nextTick()
  await nextTick()
}

describe('CarbonNeutralDetail.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('根据路由参数加载数据', async () => {
    const wrapper = mountDetail()
    await flush()
    expect(getProject).toHaveBeenCalledWith(1)
    wrapper.unmount()
  })

  /**
   * ===== 防误判回归锁（16-03 / D-16-03）=====
   *
   * 上下文曾判定本页是「零操作页」（静态 grep `@click` 命中 0 次）。实测并非如此：
   * 页头动作以 `:actions` 数组传给 `PageHeader`，由 `lifecycleActions` 计算属性按
   * 六个状态条件推导（申请审核 / 启动实施 / 申请核证 / 追加监测 / 申请认证 / 终止）。
   *
   * 这两条断言把「本页不是死页」这个事实写死在测试里，避免下一轮 IA 审计
   * 又把它当零操作页重做一遍（重做会与 Phase 7 已接通的端点重复）。
   */
  it('status=3 且 verificationStatus=0 时页头渲染「申请核证」（状态机驱动的动作存在）', async () => {
    vi.mocked(getProject).mockResolvedValueOnce({
      projectName: '测试项目',
      status: 3, // IMPLEMENTING
      verificationStatus: 0, // NONE
      certStatus: 0,
      expectedReduction: 100,
    } as never)

    const wrapper = mountDetail()
    await flush()

    const text = wrapper.text()
    expect(text).toContain('申请核证')
    expect(text).toContain('追加监测数据')

    wrapper.unmount()
  })

  it('verificationStatus=2 且 certStatus=0 时页头渲染「申请认证」', async () => {
    vi.mocked(getProject).mockResolvedValueOnce({
      projectName: '测试项目',
      status: 3,
      verificationStatus: 2, // VERIFIED
      certStatus: 0, // NONE
      expectedReduction: 100,
    } as never)

    const wrapper = mountDetail()
    await flush()

    expect(wrapper.text()).toContain('申请认证')

    wrapper.unmount()
  })

  it('页面源码通过 :actions 交付生命周期动作（记录「静态 @click grep 会误判」的分辨依据）', async () => {
    const { readFileSync } = await import('node:fs')
    const { dirname, join } = await import('node:path')
    const { fileURLToPath } = await import('node:url')
    const here = dirname(fileURLToPath(import.meta.url))
    const src = readFileSync(join(here, '../enterprise/CarbonNeutralDetail.vue'), 'utf8')

    // 六个动作的 i18n 键必须都在
    for (const key of [
      'actionSubmitReview',
      'actionStartImplement',
      'actionSubmitVerification',
      'actionUpdateMonitoring',
      'actionApplyCertification',
      'actionTerminate',
    ]) {
      expect(src).toContain(key)
    }
    // 页头以数组 prop 交付动作——这正是静态 @click 扫描漏掉它们的原因
    expect(src).toContain(':actions="lifecycleActions"')
  })

  it('availableCredits > 0 时提供碳信用抵消动作，弹窗选择超排报告并调用 useCredits', async () => {
    vi.mocked(getProject).mockResolvedValueOnce({
      id: 1,
      projectName: '测试项目',
      status: 4,
      availableCredits: 50,
      issuedCredits: 100,
      usedCredits: 50,
      expectedReduction: 100,
    } as never)

    vi.mocked(getMyReports).mockResolvedValueOnce({
      items: [
        { id: 101, title: '2025Q4碳报告', reportNo: 'R2025-01', quotaJudgement: 'SHORTFALL', quotaSurplusOrGap: -20 },
        { id: 102, title: '2025Q3碳报告', reportNo: 'R2025-02', quotaJudgement: 'SURPLUS', quotaSurplusOrGap: 15 },
      ],
      total: 2,
      page: 1,
      size: 100,
      totalPages: 1,
    } as never)

    const wrapper = mountDetail()
    await flush()

    expect(wrapper.text()).toContain('碳信用抵消')

    const offsetBtn = wrapper.find('[data-testid="offset-credits-btn"]')
    expect(offsetBtn.exists()).toBe(true)
    await offsetBtn.trigger('click')
    await flush()

    expect(getMyReports).toHaveBeenCalled()
    expect(wrapper.find('.el-dialog').exists()).toBe(true)

    const vm = wrapper.vm as any
    vm.offsetForm.amount = 10
    vm.offsetForm.relatedReportId = 101
    await vm.submitOffset()
    await flush()

    expect(useCredits).toHaveBeenCalledWith(1, { amount: 10, relatedReportId: 101 })
    expect(ElMessage.success).toHaveBeenCalledWith('碳信用抵消成功')

    wrapper.unmount()
  })
})
