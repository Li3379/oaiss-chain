/**
 * AI 智囊悬浮入口的行为契约。
 *
 * 五条要说清楚的事：
 *   (a) 无上下文但角色有 POLICY_QA 时入口可见（「没选行也能问政策」）
 *   (b) 点击后抽屉打开
 *   (c) 有上下文时「打开完整助手」把 page/entityType/entityId 带进 query
 *   (d) 无上下文时不带 entityId（半截 query 会让 AI 页请求不存在的实体）
 *   (e) 角色在矩阵里没有 POLICY_QA 且无上下文时，入口整体不渲染
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'

const mockPush = vi.fn()
vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<Record<string, unknown>>()
  return {
    ...actual,
    useRouter: () => ({ push: mockPush }),
  }
})

// 只替换 capabilitiesFor，其余常量（AI_CAPABILITY 等）必须是真值：
// 组件用 AI_CAPABILITY.POLICY_QA 做比较，换成另一个对象会让判定永远为假。
vi.mock('../../config/aiCapabilities', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../config/aiCapabilities')>()
  return {
    ...actual,
    capabilitiesFor: vi.fn(actual.capabilitiesFor),
  }
})

// 面板自己会发请求；这里只验证入口与跳转，不验证面板内部能力。
vi.mock('../AiAssistantPanel.vue', () => ({
  default: {
    name: 'AiAssistantPanel',
    props: ['role', 'context'],
    template: '<div data-testid="panel-stub">{{ role }}</div>',
  },
}))

import AiAssistantFab from '../AiAssistantFab.vue'
import { capabilitiesFor, AI_CAPABILITY } from '../../config/aiCapabilities'
import { ROLE } from '../../config/menu'
import { useAiContext } from '../../composables/useAiContext'

const stubs = {
  'el-drawer': {
    template: '<div v-if="modelValue" class="el-drawer-stub"><slot /></div>',
    props: ['modelValue', 'title', 'direction', 'size', 'appendToBody'],
    emits: ['update:modelValue'],
  },
  'el-button': {
    template: '<button v-bind="$attrs" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'link'],
    emits: ['click'],
    inheritAttrs: true,
  },
}

function mountFab(props: Partial<Record<string, unknown>> = {}) {
  return mount(AiAssistantFab, {
    props: {
      role: ROLE.ENTERPRISE,
      page: 'carbon-upload',
      entityType: 'REPORT',
      ...props,
    },
    global: { stubs },
  })
}

const { context, setAiContext, clearAiContext } = useAiContext()

describe('AiAssistantFab.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    clearAiContext()
  })

  afterEach(() => {
    clearAiContext()
  })

  it('(a) 无上下文但角色具备 POLICY_QA 时渲染悬浮入口', () => {
    const wrapper = mountFab()
    expect(context.value).toBeNull()
    expect(wrapper.find('[data-testid="ai-fab"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('(b) 点击悬浮入口后抽屉可见', async () => {
    const wrapper = mountFab()
    expect(wrapper.find('.el-drawer-stub').exists()).toBe(false)

    await wrapper.find('[data-testid="ai-fab"]').trigger('click')

    expect(wrapper.find('.el-drawer-stub').exists()).toBe(true)
    expect(wrapper.find('[data-testid="panel-stub"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('(c) 有上下文时「打开完整助手」带上 page/entityType/entityId', async () => {
    setAiContext({ page: 'carbon-upload', entityType: 'REPORT', entityId: 42 })
    const wrapper = mountFab()

    await wrapper.find('[data-testid="ai-fab"]').trigger('click')
    await wrapper.find('[data-testid="ai-open-full"]').trigger('click')

    expect(mockPush).toHaveBeenCalledWith({
      path: '/enterprise/ai-assistant',
      query: { page: 'carbon-upload', entityType: 'REPORT', entityId: '42' },
    })
    wrapper.unmount()
  })

  it('(d) 无上下文时「打开完整助手」不带 query', async () => {
    const wrapper = mountFab()

    await wrapper.find('[data-testid="ai-fab"]').trigger('click')
    await wrapper.find('[data-testid="ai-open-full"]').trigger('click')

    expect(mockPush).toHaveBeenCalledWith({ path: '/enterprise/ai-assistant', query: {} })
    wrapper.unmount()
  })

  it('(e) 角色无 POLICY_QA 且无上下文时不渲染入口', () => {
    vi.mocked(capabilitiesFor).mockReturnValueOnce([AI_CAPABILITY.ENTERPRISE_INFERENCE])

    const wrapper = mountFab()

    expect(wrapper.find('[data-testid="ai-fab"]').exists()).toBe(false)
    wrapper.unmount()
  })
})
