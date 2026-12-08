import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { nextTick } from 'vue'
import { createPinia } from 'pinia'

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

vi.mock('vue-router', () => ({
  useRouter: vi.fn(() => ({ push: vi.fn() })),
  useRoute: vi.fn(() => ({ hash: '' })),
}))

vi.mock('../config/images', () => ({
  HERO_BG: '',
  INTRO_BG: '',
  GALLERY_IMAGES: [],
}))

vi.mock('../../api/blockchain', () => ({
  getStatus: vi.fn(() => Promise.resolve({ connected: false, mode: 'STANDBY', channel: 'mychannel', chaincode: 'carbon-chaincode' })),
  getLatestBlocks: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
}))

vi.mock('../../api/search', () => ({
  getMarketOverview: vi.fn(() => Promise.resolve({
    totalEnterprises: 5800,
    totalCarbonReports: 12400,
    totalTransactions: 98600,
    totalTradingVolume: 450000,
    networkAvailability: '99.98%',
    avgLatencyMs: 14,
    chainOnline: true,
    chainMode: 'FABRIC',
    channelName: 'carbon-channel',
    chaincode: 'carbon-chaincode',
    blockHeight: 12050,
  })),
}))

// 只覆盖 getAccessToken，其余导出保留真实实现——Pinia store 初始化会用到
// clearTokens / isTokenExpired / parseJwtPayload
vi.mock('../../utils/auth', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../utils/auth')>()
  return { ...actual, getAccessToken: vi.fn(() => null) }
})

import OfficialHome from '../OfficialHome.vue'
import { useRouter } from 'vue-router'
import { getMarketOverview } from '../../api/search'
import { getLatestBlocks } from '../../api/blockchain'
import { getAccessToken } from '../../utils/auth'

/** 造一个结构合法、未过期的 JWT（前端只解码 payload，不验签） */
function fakeJwt(roles: string[]): string {
  const header = btoa(JSON.stringify({ alg: 'HS256', typ: 'JWT' }))
  const payload = btoa(JSON.stringify({
    sub: 'tester',
    roles,
    exp: Math.floor(Date.now() / 1000) + 3600,
  }))
  return `${header}.${payload}.signature`
}

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /></div>' },
  'el-breadcrumb': { template: '<div class="el-breadcrumb"><slot /></div>' },
  'el-breadcrumb-item': { template: '<span class="el-breadcrumb-item"><slot /></span>' },
  'el-button': {
    template: '<button :disabled="loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'size', 'loading', 'link', 'plain'],
    emits: ['click'],
  },
  'el-icon': { template: '<span class="el-icon"><slot /></span>' },
  'el-tabs': { template: '<div class="el-tabs"><slot /></div>', props: ['modelValue'] },
  'el-tab-pane': { template: '<div class="el-tab-pane"><slot /></div>', props: ['label', 'name'] },
  'el-progress': { template: '<div class="el-progress"></div>', props: ['percentage', 'color', 'strokeWidth'] },
}

function mountOfficialHome() {
  return mount(OfficialHome, {
    global: { plugins: [createPinia()], stubs },
    attachTo: document.body,
  })
}

describe('OfficialHome.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('点击登录入口触发路由跳转', async () => {
    const mockPush = vi.fn()
    vi.mocked(useRouter).mockReturnValue({ push: mockPush } as never)

    const wrapper = mountOfficialHome()
    const loginBtn = wrapper.find('.nav-btn--ghost')
    expect(loginBtn.exists()).toBe(true)
    await loginBtn.trigger('click')
    expect(mockPush).toHaveBeenCalledWith('/login')
    wrapper.unmount()
  })

  it('组件挂载时调用 getMarketOverview 并成功渲染真实大盘指标', async () => {
    const wrapper = mountOfficialHome()
    expect(getMarketOverview).toHaveBeenCalled()

    await flushPromises()
    await nextTick()

    const text = wrapper.text()
    // 断言大盘宏观指标正确完成千分位格式化渲染
    expect(text).toContain('5,800')
    expect(text).toContain('12,400')
    expect(text).toContain('98,600')
    expect(text).toContain('450,000')
    expect(text).toContain('99.98% / 14ms')
    expect(wrapper.find('.pulse-value').text()).toBe('FABRIC · ONLINE')
    wrapper.unmount()
  })

  it('大盘返回 MOCK 模式时脉搏条动态展示 MOCK · ONLINE', async () => {
    vi.mocked(getMarketOverview).mockResolvedValueOnce({
      totalEnterprises: 5800,
      totalCarbonReports: 12400,
      totalTransactions: 98600,
      totalTradingVolume: 450000,
      networkAvailability: '99.98%',
      avgLatencyMs: 14,
      chainOnline: true,
      chainMode: 'MOCK',
      channelName: 'carbon-channel',
      chaincode: 'carbon-chaincode',
      blockHeight: 12050,
    })

    const wrapper = mountOfficialHome()
    await flushPromises()
    await nextTick()

    expect(wrapper.find('.pulse-value').text()).toBe('MOCK · ONLINE')
    wrapper.unmount()
  })

  it('企业登录态不请求区块流，避免 403 轮询', async () => {
    vi.mocked(getAccessToken).mockReturnValueOnce(fakeJwt(['ENTERPRISE']))

    const wrapper = mountOfficialHome()
    await flushPromises()

    // /blockchain/blocks/latest 对 ENTERPRISE 已关闭（Phase 8 D-06），
    // 拦截器会对 403 弹「无权限」，所以首页必须按角色跳过请求
    expect(getLatestBlocks).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('监管登录态正常拉取区块流', async () => {
    vi.mocked(getAccessToken).mockReturnValueOnce(fakeJwt(['THIRD_PARTY']))

    const wrapper = mountOfficialHome()
    await flushPromises()

    expect(getLatestBlocks).toHaveBeenCalled()
    wrapper.unmount()
  })

  // A1 回归：后端没给 txCount 时，区块流不得把它写成「0 tx」。
  // 改前 `${block.txCount ?? 0} tx` 会把「字段缺失」渲染成一个确定的业务结论；
  // Mock 模式（无账本）与字段缺失的真实 Fabric 响应都会走到这一支。
  it('区块流不把缺失的 txCount 渲染成「0 tx」（A1 回归）', async () => {
    vi.mocked(getAccessToken).mockReturnValueOnce(fakeJwt(['THIRD_PARTY']))
    vi.mocked(getLatestBlocks).mockResolvedValueOnce({
      items: [{ blockNumber: 7, blockHash: '0xabcdef1234567890', timestamp: new Date().toISOString() }],
      total: 1,
    } as never)

    const wrapper = mountOfficialHome()
    await flushPromises()
    await nextTick()

    const detail = wrapper.find('.stream-row__detail')
    expect(detail.exists()).toBe(true)
    expect(detail.text()).not.toContain('0 tx')
    expect(detail.text()).toContain('0xabcdef12')

    wrapper.unmount()
  })

  it('区块流在 txCount 存在时照常展示交易数', async () => {
    vi.mocked(getAccessToken).mockReturnValueOnce(fakeJwt(['THIRD_PARTY']))
    vi.mocked(getLatestBlocks).mockResolvedValueOnce({
      items: [{ blockNumber: 8, blockHash: '0xdeadbeef', txCount: 3, timestamp: new Date().toISOString() }],
      total: 1,
    } as never)

    const wrapper = mountOfficialHome()
    await flushPromises()
    await nextTick()

    expect(wrapper.find('.stream-row__detail').text()).toContain('3 tx')

    wrapper.unmount()
  })

  it('getMarketOverview 接口异常时优雅降级展示兜底数据且脉搏条展示待接入', async () => {
    vi.mocked(getMarketOverview).mockRejectedValueOnce(new Error('Network error'))

    const wrapper = mountOfficialHome()
    expect(getMarketOverview).toHaveBeenCalled()

    await flushPromises()
    await nextTick()

    const text = wrapper.text()
    // 断言降级为兜底静态指标展示，不崩溃
    expect(text).toContain('3,248')
    expect(text).toContain('1,560')
    expect(text).toContain('24,892')
    expect(text).toContain('186,500')
    expect(text).toContain('99.96% / 11ms')
    expect(wrapper.find('.pulse-value').text()).toContain('待接入')
    wrapper.unmount()
  })
})
