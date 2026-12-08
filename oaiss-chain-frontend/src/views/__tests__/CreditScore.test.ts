import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const mockPush = vi.fn()

vi.mock('vue-router', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    useRouter: vi.fn(() => ({ push: mockPush, replace: vi.fn() })),
  }
})

vi.mock('../../api/credit', () => ({
  getMyScore: vi.fn(() => Promise.resolve({ score: 85 })),
  getScoreHistory: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  getScoreRanking: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import CreditScore from '../enterprise/CreditScore.vue'
import { getMyScore, getScoreHistory, getScoreRanking } from '../../api/credit'
import { ElMessage } from 'element-plus'
import { creditConsequence } from '../../utils/creditConsequence'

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
  'el-dialog': {
    template: '<div class="el-dialog" v-if="modelValue"><slot /><slot name="footer" /></div>',
    props: ['modelValue', 'title', 'width', 'destroyOnClose'],
    emits: ['update:modelValue'],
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
  return mount(CreditScore, {
    global: {
      plugins: [createPinia()],
      stubs,
    },
  })
}

describe('CreditScore.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
  })

  it('页面加载时调用API', async () => {
    const wrapper = mountComponent()
    await flushPromises()
    expect(getMyScore).toHaveBeenCalled()
    expect(getScoreHistory).toHaveBeenCalled()
    expect(getScoreRanking).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('API调用失败显示错误消息', async () => {
    vi.mocked(getMyScore).mockRejectedValueOnce(new Error('network error'))
    const wrapper = mountComponent()
    await flushPromises()
    expect(ElMessage.error).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('加载失败时统计条显示 — 并给出失败文案，而不是「暂无评分数据」', async () => {
    vi.mocked(getMyScore).mockRejectedValueOnce(new Error('500'))
    vi.mocked(getScoreHistory).mockRejectedValueOnce(new Error('500'))
    vi.mocked(getScoreRanking).mockRejectedValueOnce(new Error('500'))

    const wrapper = mountComponent()
    await flushPromises()

    const stats = wrapper.findAll('.pen-stat')
    expect(stats).toHaveLength(4)
    // 综合信誉分 / 信用等级 / 本页净变动 / 榜首得分：都应是「不知道」而不是 0
    stats.forEach((stat) => expect(stat.find('.pen-stat__value').text()).toBe('—'))
    expect(wrapper.text()).toContain('加载信誉评分失败')
    expect(wrapper.text()).not.toContain('暂无评分数据')
    wrapper.unmount()
  })

  it('组件渲染数据', async () => {
    vi.mocked(getMyScore).mockResolvedValueOnce({ score: 85 } as never)
    const wrapper = mountComponent()
    await flushPromises()
    expect(getMyScore).toHaveBeenCalled()
    wrapper.unmount()
  })

  // ---------- D-16-03：你的信誉分影响 ----------

  it('渲染「你的信誉分影响」区块，含两个出口按钮（不止一个）', async () => {
    vi.mocked(getMyScore).mockResolvedValueOnce({ score: 85 } as never)
    const wrapper = mountComponent()
    await flushPromises()

    const section = wrapper.find('[data-testid="credit-impact-section"]')
    expect(section.exists()).toBe(true)
    // 区块标题在 DataPanel 面板头里（不在 .impact 内部），断言整页文本更稳
    expect(wrapper.text()).toContain('你的信誉分影响')

    // 两个业务出口：去交易 / 查看受限原因
    expect(wrapper.find('[data-testid="credit-impact-go-trading"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="credit-impact-toggle-reason"]').exists()).toBe(true)

    // 四行规则全部渲染
    const rules = section.findAll('.impact__rule')
    expect(rules.length).toBe(4)

    // 「不得少于两个出口」显式断言（计划 acceptance_criteria）
    const buttons = section.findAll('button')
    expect(buttons.length).toBeGreaterThanOrEqual(2)

    wrapper.unmount()
  })

  it('点「去交易」跳转 /enterprise/trading/market', async () => {
    vi.mocked(getMyScore).mockResolvedValueOnce({ score: 85 } as never)
    const wrapper = mountComponent()
    await flushPromises()

    await wrapper.find('[data-testid="credit-impact-go-trading"]').trigger('click')

    expect(mockPush).toHaveBeenCalledWith('/enterprise/trading/market')

    wrapper.unmount()
  })

  it('点「查看受限原因」展开说明，含当前分数与所处区间（score=85 → 正常）', async () => {
    vi.mocked(getMyScore).mockResolvedValueOnce({ score: 85 } as never)
    const wrapper = mountComponent()
    await flushPromises()

    expect(wrapper.find('[data-testid="credit-impact-reason"]').exists()).toBe(false)

    await wrapper.find('[data-testid="credit-impact-toggle-reason"]').trigger('click')

    const reason = wrapper.find('[data-testid="credit-impact-reason"]')
    expect(reason.exists()).toBe(true)
    expect(reason.text()).toContain('85')
    expect(reason.text()).toContain('40 分及以上')

    wrapper.unmount()
  })

  it('score=35 → 限制交易区间', async () => {
    vi.mocked(getMyScore).mockResolvedValueOnce({ score: 35 } as never)
    const wrapper = mountComponent()
    await flushPromises()

    expect(wrapper.find('[data-testid="credit-impact-status"]').text()).toContain('当前限制交易')
    await wrapper.find('[data-testid="credit-impact-toggle-reason"]').trigger('click')
    expect(wrapper.find('[data-testid="credit-impact-reason"]').text()).toContain('35')

    wrapper.unmount()
  })

  it('score=15 → 冻结账户区间', async () => {
    vi.mocked(getMyScore).mockResolvedValueOnce({ score: 15 } as never)
    const wrapper = mountComponent()
    await flushPromises()

    expect(wrapper.find('[data-testid="credit-impact-status"]').text()).toContain('当前账户冻结')

    wrapper.unmount()
  })

  it('阈值判定集中在 creditConsequence，四个边界逐条断言', () => {
    // 19 → frozen / 20 → restricted / 39 → restricted / 40 → normal
    expect(creditConsequence(19).band).toBe('frozen')
    expect(creditConsequence(20).band).toBe('restricted')
    expect(creditConsequence(39).band).toBe('restricted')
    expect(creditConsequence(40).band).toBe('normal')

    // tradeAllowed 与 band 同口径：frozen / restricted 都不许交易
    expect(creditConsequence(19).tradeAllowed).toBe(false)
    expect(creditConsequence(20).tradeAllowed).toBe(false)
    expect(creditConsequence(39).tradeAllowed).toBe(false)
    expect(creditConsequence(40).tradeAllowed).toBe(true)
  })

  it('页面源码不重复写阈值数字：20 / 40 只在 creditConsequence.ts 出现', async () => {
    const { readFileSync } = await import('node:fs')
    const { dirname, join } = await import('node:path')
    const { fileURLToPath } = await import('node:url')
    const here = dirname(fileURLToPath(import.meta.url))

    const pageSrc = readFileSync(join(here, '../enterprise/CreditScore.vue'), 'utf8')
    // 剥掉注释：JSDoc 里说明「与后端 20/40 对齐」是允许的，阈值比较不允许
    const code = pageSrc
      .replace(/<!--[\s\S]*?-->/g, '')
      .replace(/\/\*[\s\S]*?\*\//g, '')
      .replace(/^\s*\/\/.*$/gm, '')

    // 不得出现 < 40 / < 20 / <= 39 这类比较
    expect(code).not.toMatch(/[<>]=?\s*(?:20|40)\b/)
    expect(code).not.toMatch(/\b(?:20|40)\s*[<>]=?/)

    // 必须走纯函数
    expect(code).toContain('creditConsequence')
  })

  /* ---------- A2 回归：等级徽标/排行榜必须复用共享词表 ---------- */
  it('等级徽标与排行榜等级列均来自 utils/creditLevel（不再是页面内局部映射）', async () => {
    const { readFileSync } = await import('node:fs')
    const { dirname, join } = await import('node:path')
    const { fileURLToPath } = await import('node:url')
    const here = dirname(fileURLToPath(import.meta.url))

    const pageSrc = readFileSync(join(here, '../enterprise/CreditScore.vue'), 'utf8')
    const code = pageSrc
      .replace(/<!--[\s\S]*?-->/g, '')
      .replace(/\/\*[\s\S]*?\*\//g, '')
      .replace(/^\s*\/\/.*$/gm, '')

    // 共享词表是唯一来源：页面必须 import 它
    expect(code).toContain("from '../../utils/creditLevel'")
    // 页面自己不得再持有 code→词条的映射（修复前 getScoreLevelText 内就是这份 map）
    expect(code).not.toMatch(/levelExcellent/)
    // 排行榜等级列必须走插槽渲染译文（允许保留 prop 作列标识，但裸 prop 单标签不行）
    expect(code).toMatch(/<el-table-column prop="level"[\s\S]{0,300}?<template #default/)
  })

  it('等级徽标渲染中文文案：level=WARNING → 「警告」，不是 WARNING', async () => {
    vi.mocked(getMyScore).mockResolvedValueOnce({ score: 50, level: 'WARNING' } as never)
    const wrapper = mountComponent()
    await flushPromises()

    const tag = wrapper.find('.score-level')
    expect(tag.exists()).toBe(true)
    expect(tag.text()).toBe('警告')
    wrapper.unmount()
  })
})
