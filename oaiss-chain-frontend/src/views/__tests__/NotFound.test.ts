import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount } from '@vue/test-utils'

const mockPush = vi.fn()
const mockBack = vi.fn()

vi.mock('vue-router', () => ({
  useRouter: vi.fn(() => ({ push: mockPush, back: mockBack })),
}))

import NotFound from '../NotFound.vue'

const stubs = {
  'el-button': {
    template: '<button :disabled="loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'size', 'loading', 'link', 'plain'],
    emits: ['click'],
  },
}

function mountNotFound() {
  return mount(NotFound, {
    global: { stubs },
    attachTo: document.body,
  })
}

describe('NotFound.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('显示404状态并响应返回首页与返回上一页交互', async () => {
    const wrapper = mountNotFound()
    expect(wrapper.find('.code').text()).toBe('404')

    const buttons = wrapper.findAll('button')
    expect(buttons).toHaveLength(2)

    await buttons[0].trigger('click')
    expect(mockPush).toHaveBeenCalledWith('/official-home')

    await buttons[1].trigger('click')
    expect(mockBack).toHaveBeenCalled()

    wrapper.unmount()
  })
})
