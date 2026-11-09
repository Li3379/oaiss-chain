import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { ref } from 'vue'

vi.mock('vue-i18n', () => ({
  useI18n: () => ({
    t: (key: string) => key,
    locale: ref('zh-CN'),
  }),
}))

vi.mock('../../api/credit', () => ({
  addBonus: vi.fn(() => Promise.resolve({ enterpriseName: 'A', score: 90, level: 'AAA' })),
  evaluateLevel: vi.fn(() => Promise.resolve({ enterpriseName: 'A', score: 91, level: 'AAA' })),
  getEnterpriseCreditHistory: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  getFrozenEnterprises: vi.fn(() => Promise.resolve([])),
  getRestrictedEnterprises: vi.fn(() => Promise.resolve([])),
  getScoreRanking: vi.fn(() => Promise.resolve({
    items: [{ enterpriseId: 11, enterpriseName: 'Alpha Co' }],
    total: 1,
  })),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import CreditManage from '../admin/CreditManage.vue'
import {
  addBonus,
  evaluateLevel,
  getEnterpriseCreditHistory,
  getFrozenEnterprises,
  getRestrictedEnterprises,
  getScoreRanking,
} from '../../api/credit'
import { ElMessage } from 'element-plus'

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
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type', 'size'] },
  'el-empty': { template: '<div class="el-empty"><slot /></div>', props: ['description'] },
  'el-pagination': {
    template: '<div class="el-pagination"></div>',
    props: ['currentPage', 'pageSize', 'background', 'pageSizes', 'layout', 'total'],
    emits: ['size-change', 'current-change', 'update:current-page', 'update:page-size'],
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
  'el-select': {
    template: '<select><slot /></select>',
    props: ['modelValue', 'filterable', 'placeholder'],
    emits: ['update:modelValue', 'change'],
  },
  'el-option': { template: '<option />', props: ['label', 'value'] },
  'el-input': {
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
    props: ['modelValue', 'type', 'rows', 'placeholder'],
    emits: ['update:modelValue'],
  },
  'el-input-number': {
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
    props: ['modelValue', 'min', 'max'],
    emits: ['update:modelValue'],
  },
}

function mountComponent() {
  return mount(CreditManage, { global: { stubs } })
}

describe('CreditManage.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('挂载后加载企业候选与两个名单', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(getScoreRanking).toHaveBeenCalledTimes(1)
    expect(getRestrictedEnterprises).toHaveBeenCalledTimes(1)
    expect(getFrozenEnterprises).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('加分提交把去空白后的说明传给 addBonus', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      bonusForm: { enterpriseId: string | number; points: number; description: string }
      submitBonus: () => Promise<void>
    }
    vm.bonusForm.enterpriseId = 11
    vm.bonusForm.points = 5
    vm.bonusForm.description = '  按时履约  '
    await vm.submitBonus()
    await flushPromises()

    expect(addBonus).toHaveBeenCalledWith({ enterpriseId: 11, points: 5, description: '按时履约' })
    expect(ElMessage.success).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('加分缺少说明时拒绝提交并给出警告', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      bonusForm: { enterpriseId: string | number; points: number; description: string }
      submitBonus: () => Promise<void>
    }
    vm.bonusForm.enterpriseId = 11
    vm.bonusForm.points = 5
    vm.bonusForm.description = '   '
    await vm.submitBonus()
    await flushPromises()

    expect(addBonus).not.toHaveBeenCalled()
    expect(ElMessage.warning).toHaveBeenCalledWith('creditManage.bonusValidation')
    wrapper.unmount()
  })

  it('重新评级把企业 id 传给 evaluateLevel', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      evaluateForm: { enterpriseId: string | number }
      submitEvaluate: () => Promise<void>
    }
    vm.evaluateForm.enterpriseId = 11
    await vm.submitEvaluate()
    await flushPromises()

    expect(evaluateLevel).toHaveBeenCalledWith(11)
    wrapper.unmount()
  })

  it('信誉明细按所选企业分页拉取', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      historyEnterpriseId: string | number
      loadHistory: () => Promise<void>
    }
    vm.historyEnterpriseId = 11
    await vm.loadHistory()
    await flushPromises()

    expect(getEnterpriseCreditHistory).toHaveBeenCalledWith(11, { pageNum: 1, pageSize: 10 })
    wrapper.unmount()
  })
})
