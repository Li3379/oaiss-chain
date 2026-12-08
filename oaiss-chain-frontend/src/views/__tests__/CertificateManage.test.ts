import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { ref } from 'vue'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

vi.mock('vue-i18n', () => ({
  useI18n: () => ({
    t: (key: string) => key,
    locale: ref('zh-CN'),
  }),
}))

vi.mock('../../api/credit', () => ({
  getRestrictedEnterprises: vi.fn(() => Promise.resolve([
    makeRestrictedRow(),
  ])),
  getScoreRanking: vi.fn(() => Promise.resolve([])),
}))
vi.mock('../../api/admin', () => ({
  restoreUser: vi.fn(() => Promise.resolve({ enterpriseId: 11, delisted: false })),
  getEnterpriseAdmissionList: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  issueEnterpriseAdmission: vi.fn(() => Promise.resolve()),
  revokeEnterpriseAdmission: vi.fn(() => Promise.resolve()),
  getReviewerQualificationList: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  issueReviewerQualification: vi.fn(() => Promise.resolve()),
  revokeReviewerQualification: vi.fn(() => Promise.resolve()),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: {
      confirm: vi.fn(() => Promise.resolve()),
      prompt: vi.fn(() => Promise.resolve({ value: '资质材料失效', action: 'confirm' })),
    },
  }
})

const makeRestrictedRow = () => ({
  id: 1, enterpriseId: 11, enterpriseName: 'Restricted Co A', score: 15,
  level: 'D', tradeRestricted: true, accountFrozen: true, delisted: true, userId: 7,
})

import CertificateManage from '../admin/CertificateManage.vue'
import { getRestrictedEnterprises } from '../../api/credit'
import {
  restoreUser,
  getEnterpriseAdmissionList,
  getReviewerQualificationList,
  issueEnterpriseAdmission,
  issueReviewerQualification,
  revokeEnterpriseAdmission,
  revokeReviewerQualification,
} from '../../api/admin'
import { ElMessage, ElMessageBox } from 'element-plus'

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /></div>' },
  'el-breadcrumb': { template: '<div class="el-breadcrumb"><slot /></div>' },
  'el-breadcrumb-item': { template: '<span class="el-breadcrumb-item"><slot /></span>' },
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
  'el-tabs': {
    template: '<div class="el-tabs"><slot /></div>',
    props: ['modelValue'],
    emits: ['update:modelValue', 'tab-change'],
  },
  'el-tab-pane': {
    template: '<div class="el-tab-pane"><slot /></div>',
    props: ['label', 'name'],
  },
  'el-form': { template: '<form @submit.prevent><slot /></form>' },
  'el-form-item': { template: '<div class="el-form-item"><slot /></div>', props: ['label'] },
  'el-input': {
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
    props: ['modelValue', 'placeholder'],
    emits: ['update:modelValue'],
  },
  'el-select': {
    template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><slot /></select>',
    props: ['modelValue', 'placeholder', 'clearable', 'filterable', 'loading'],
    emits: ['update:modelValue'],
  },
  'el-option': {
    template: '<option :value="value">{{ label }}</option>',
    props: ['label', 'value'],
  },
}

function mountComponent() {
  return mount(CertificateManage, {
    global: {
      stubs,
    },
  })
}

describe('CertificateManage.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('loads admission certificates on mount with backend paging params', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(getEnterpriseAdmissionList).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10 })
    wrapper.unmount()
  })

  it('loads reviewer qualifications when switching tabs', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    ;(wrapper.vm as unknown as { onTabChange: (tab: 'qualification') => void }).onTabChange('qualification')
    await flushPromises()

    expect(getReviewerQualificationList).toHaveBeenCalledWith({ pageNum: 1, pageSize: 10 })
    wrapper.unmount()
  })

  it('validates enterprise id before issuing admission certificates', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    await (wrapper.vm as unknown as { handleIssueAdmission: () => Promise<void> }).handleIssueAdmission()
    await flushPromises()

    expect(issueEnterpriseAdmission).not.toHaveBeenCalled()
    expect(ElMessage.warning).toHaveBeenCalledWith('certificateManage.enterEnterpriseId')
    wrapper.unmount()
  })

  it('issues admission certificates and refreshes the backend list', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      issueForm: { enterpriseId: string; enterpriseCategory: string }
      handleIssueAdmission: () => Promise<void>
    }

    vm.issueForm.enterpriseId = '8'
    await vm.handleIssueAdmission()
    await flushPromises()

    // 未选类别 → 第二参数为 undefined（请求不带 body，服务端保持原有类别）
    expect(issueEnterpriseAdmission).toHaveBeenCalledWith(8, undefined)
    expect(ElMessage.success).toHaveBeenCalledWith('certificateManage.issueSuccess')
    expect(getEnterpriseAdmissionList).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('sends the selected enterprise category when issuing', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      issueForm: { enterpriseId: string; enterpriseCategory: string }
      handleIssueAdmission: () => Promise<void>
    }

    vm.issueForm.enterpriseId = '8'
    vm.issueForm.enterpriseCategory = 'POWER_GRID'
    await vm.handleIssueAdmission()
    await flushPromises()

    // issueForm.enterpriseId 是字符串，handleIssueAdmission 内已 Number(...)
    expect(issueEnterpriseAdmission).toHaveBeenCalledWith(8, 'POWER_GRID')
    wrapper.unmount()
  })

  it('clears the enterprise category when the issue dialog reopens', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      issueForm: { enterpriseId: string; enterpriseCategory: string }
      issueDialogVisible: boolean
    }

    vm.issueForm.enterpriseCategory = 'POWER_GEN'
    vm.issueDialogVisible = true
    await flushPromises()

    expect(vm.issueForm.enterpriseCategory).toBe('')
    wrapper.unmount()
  })

  it('issues reviewer qualifications and refreshes the qualification list', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      issueType: 'qualification'
      issueForm: { reviewerId: string }
      handleIssueQualification: () => Promise<void>
      onTabChange: (tab: 'qualification') => void
    }

    vm.onTabChange('qualification')
    await flushPromises()
    vm.issueForm.reviewerId = '12'
    await vm.handleIssueQualification()
    await flushPromises()

    expect(issueReviewerQualification).toHaveBeenCalledWith(12)
    expect(ElMessage.success).toHaveBeenCalledWith('certificateManage.issueSuccess')
    expect(getReviewerQualificationList).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('revokes admissions after confirmation and refreshes data', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    await (wrapper.vm as unknown as {
      handleRevokeAdmission: (row: { enterpriseId: number }) => Promise<void>
    }).handleRevokeAdmission({ enterpriseId: 5 })
    await flushPromises()

    // 吊销改为 prompt：必须给一次填写原因的机会，不能只问「确定吗」
    expect(ElMessageBox.prompt).toHaveBeenCalled()
    expect(revokeEnterpriseAdmission).toHaveBeenCalledWith(5, '资质材料失效')
    expect(ElMessage.success).toHaveBeenCalledWith('certificateManage.revokeSuccess')
    expect(getEnterpriseAdmissionList).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('revokes reviewer qualifications after confirmation and refreshes data', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    await (wrapper.vm as unknown as {
      handleRevokeQualification: (row: { reviewerId: number }) => Promise<void>
    }).handleRevokeQualification({ reviewerId: 9 })
    await flushPromises()

    expect(ElMessageBox.prompt).toHaveBeenCalled()
    expect(revokeReviewerQualification).toHaveBeenCalledWith(9, '资质材料失效')
    expect(ElMessage.success).toHaveBeenCalledWith('certificateManage.revokeSuccess')
    wrapper.unmount()
  })

  it('shows translated load failure when admission query fails', async () => {
    vi.mocked(getEnterpriseAdmissionList).mockRejectedValueOnce(new Error('network error'))

    const wrapper = mountComponent()
    await flushPromises()

    expect(ElMessage.error).toHaveBeenCalledWith('certificateManage.loadFailed')
    wrapper.unmount()
  })

  it('受限名单 Tab：加载受限企业并可恢复上市', async () => {
    vi.mocked(restoreUser).mockResolvedValueOnce({ enterpriseId: 11, delisted: false } as never)
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      onTabChange: (tab: string) => void
      restrictedList: Array<{ enterpriseName: string; delisted: boolean; userId: number }>
      fetchRestrictedData: () => Promise<void>
      handleRestore: (row: { enterpriseName: string; delisted: boolean; userId: number }) => Promise<void>
    }
    vm.onTabChange('restricted')
    await flushPromises()

    expect(vm.restrictedList.length).toBe(1)
    expect(vm.restrictedList[0].delisted).toBe(true)

    await vm.handleRestore(vm.restrictedList[0])
    await flushPromises()
    expect(restoreUser).toHaveBeenCalledWith(7)
    expect(ElMessage.success).toHaveBeenCalledWith('certificateManage.restoreSuccess')
    wrapper.unmount()
  })

  it('受限名单 Tab：无 userId 映射时拒绝恢复', async () => {
    vi.mocked(getRestrictedEnterprises).mockResolvedValueOnce([
      { id: 2, enterpriseId: 12, enterpriseName: '无映射企业B', score: 30, level: 'C', tradeRestricted: true, accountFrozen: false, delisted: true, userId: undefined } as never,
    ])
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      onTabChange: (tab: string) => void
      restrictedList: Array<{ userId?: number }>
      handleRestore: (row: { userId?: number }) => Promise<void>
    }
    vm.onTabChange('restricted')
    await flushPromises()

    await vm.handleRestore({ userId: undefined })
    await flushPromises()
    expect(restoreUser).not.toHaveBeenCalled()
    expect(ElMessage.error).toHaveBeenCalledWith('certificateManage.restrictedNoUser')
    wrapper.unmount()
  })

  /* ---------- A2 回归：等级列必须渲染词条，而不是后端枚举 code ---------- */
  it('受限名单 Tab：等级列渲染本地化文案，不直出 EXCELLENT/GOOD 这类 code', async () => {
    vi.mocked(getRestrictedEnterprises).mockResolvedValueOnce([
      { id: 3, enterpriseId: 13, enterpriseName: '危险企业C', score: 25, level: 'DANGER', tradeRestricted: true, accountFrozen: false, delisted: true, userId: 8 },
    ] as never)

    // 文件级 el-table 桩把 `data[0]` 塞给 el-table 的默认插槽，但 el-table-column 桩
    // 拿不到 row，插槽内容永远渲染空对象。这里局部换成「按 el-table 的 data 逐行渲染列」
    // 的桩，才能断言单元格真实文案（不改动文件级桩，既有用例行为不变）。
    const row = {
      id: 3, enterpriseId: 13, enterpriseName: '危险企业C', score: 25, level: 'DANGER',
      tradeRestricted: true, accountFrozen: false, delisted: true, userId: 8,
    }
    const rowStubs = {
      ...stubs,
      'el-table': {
        template: '<table><slot /></table>',
        props: ['data', 'border', 'emptyText'],
      },
      'el-table-column': {
        template: '<td><slot :row="row" :$index="0" /></td>',
        // 桩把固定行数据注入插槽作用域，模拟真实表格逐行渲染单个 column
        setup: () => ({ row }),
      },
    }

    const wrapper = mount(CertificateManage, { global: { stubs: rowStubs } })
    await flushPromises()

    ;(wrapper.vm as unknown as { onTabChange: (tab: string) => void }).onTabChange('restricted')
    await flushPromises()

    // 本文件把 t 桩成「原样返回 key」，所以断言 key 出现 = 文案取自词条。
    // 修复前该列是 `<el-table-column prop="level" />`，这里会是裸 'DANGER'。
    expect(wrapper.text()).toContain('creditScore.levelDanger')
    expect(wrapper.text()).not.toContain('DANGER')
    wrapper.unmount()
  })
})

/* ==================== OBS-03 回归：签发下拉必须同时显示名称与 ID ====================
 *
 * 历史缺陷：`el-form-item` 标签写「企业 ID」，而 `el-option` 只绑定企业名称，
 * 标签与内容语义对不上；同名企业也无法区分。修法是选项文本用
 * `{name}（#{id}）` 形态，既不喧宾夺主又能精确指认。
 */
describe('certificateManage 签发弹窗：企业下拉的可见文本', () => {
  it('选项文本同时包含企业名称与 ID（标签「企业 ID」与内容一致）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      issueType: string
      issueDialogVisible: boolean
      enterpriseOptions: Array<{ enterpriseId: number; label: string }>
      openIssueDialog: (type: string) => void
    }

    vm.openIssueDialog('admission')
    await flushPromises()

    // 直接注入选项数据：本文件未 mock getScoreRanking（不为此新增全局 mock），
    // 这里要验的是「选项文本形态」，不是取数链路。
    vm.enterpriseOptions = [{ enterpriseId: 8, label: '低碳制造股份有限公司' }]
    await flushPromises()

    // 桩把 el-option 渲染成 <option :value="value">{{ label }}</option>，
    // label 现在走 i18n 插值，文本应形如「某公司（#8）」。
    const optionTexts = Array.from(wrapper.findAll('option')).map(o => o.text())
    // 本文件的 vue-i18n 桩是 `t: (key) => key`（不插值），所以这里断言的是
    // 「选项文本由 enterpriseOptionLabel 这个 key 驱动」——即标签与内容同源。
    // 若退回直接绑定 option.label，这里会变成公司名而非该 key，断言即红。
    expect(optionTexts).toContain('certificateManage.enterpriseOptionLabel')

    // 同时锁住 key 本身带两个插值参数：少了 {id} 就等于又回到「只显示名称」。
    const zhSource = readFileSync(
      join(process.cwd(), 'src/i18n/locales/zh-CN.ts'),
      'utf-8',
    )
    const keyLine = zhSource.split(String.fromCharCode(10)).find(l => l.includes('enterpriseOptionLabel:'))
    expect(keyLine).toBeDefined()
    expect(keyLine).toContain('{name}')
    expect(keyLine).toContain('{id}')

    wrapper.unmount()
  })
})
