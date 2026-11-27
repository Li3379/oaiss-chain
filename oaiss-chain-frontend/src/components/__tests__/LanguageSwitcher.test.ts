import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount } from '@vue/test-utils'
import { ref } from 'vue'

const mockLocale = ref('zh-CN')

vi.mock('vue-i18n', () => ({
  useI18n: () => ({
    t: (key: string) => key,
    locale: mockLocale,
  }),
}))

import LanguageSwitcher from '../LanguageSwitcher.vue'

describe('LanguageSwitcher', () => {
  beforeEach(() => {
    mockLocale.value = 'zh-CN'
    localStorage.clear()
    vi.clearAllMocks()
  })

  it('切换语言时更新 locale 并持久化到 localStorage', async () => {
    const wrapper = mount(LanguageSwitcher, {
      global: {
        stubs: {
          'el-dropdown': {
            name: 'ElDropdown',
            template: '<div class="el-dropdown"><slot /><slot name="dropdown" /></div>',
            emits: ['command'],
          },
          'el-dropdown-menu': { template: '<div><slot /></div>' },
          'el-dropdown-item': { template: '<div><slot /></div>', props: ['command', 'disabled'] },
          'el-icon': { template: '<i><slot /></i>' },
        },
      },
    })

    expect(wrapper.find('.language-trigger').text()).toContain('中文')

    // 触发语言切换命令
    const dropdown = wrapper.findComponent({ name: 'ElDropdown' })
    await dropdown.vm.$emit('command', 'en-US')

    expect(mockLocale.value).toBe('en-US')
    expect(localStorage.getItem('locale')).toBe('en-US')

    await wrapper.vm.$nextTick()
    expect(wrapper.find('.language-trigger').text()).toContain('English')

    wrapper.unmount()
  })
})
