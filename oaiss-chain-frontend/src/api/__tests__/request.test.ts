import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { AxiosResponse } from 'axios'

vi.mock('../../utils/auth', () => ({
  getAccessToken: vi.fn(() => null),
  getRefreshToken: vi.fn(() => null),
  clearTokens: vi.fn(),
  isTokenExpired: vi.fn(() => false),
}))

vi.mock('../../router', () => ({
  default: {
    push: vi.fn(),
    replace: vi.fn(),
  },
}))

const mockAppStore = vi.hoisted(() => ({
  login: vi.fn(() => true),
  logout: vi.fn(),
}))

vi.mock('../../store', () => ({
  pinia: {},
  useAppStore: vi.fn(() => mockAppStore),
}))

vi.mock('element-plus', () => ({
  ElMessage: {
    error: vi.fn(),
  },
}))

import request from '../request'
import { ElMessage } from 'element-plus'
import { clearTokens } from '../../utils/auth'
import router from '../../router'

function getResponseFulfilledHandler() {
  return (request.interceptors.response as unknown as {
    handlers: Array<{ fulfilled: (response: AxiosResponse) => unknown }>
  }).handlers[0].fulfilled
}

function getResponseRejectedHandler() {
  return (request.interceptors.response as unknown as {
    handlers: Array<{ rejected: (error: unknown) => unknown }>
  }).handlers[0].rejected
}

describe('request response interceptor', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('suppresses business error toasts when requested and keeps the business code on the rejection', async () => {
    const handler = getResponseFulfilledHandler()
    const response = {
      data: {
        code: 5015,
        message: 'No active key pair',
        data: null,
      },
      config: {
        suppressErrorMessage: true,
      },
    } as AxiosResponse

    await expect(handler(response)).rejects.toMatchObject({
      businessCode: 5015,
      response: {
        data: {
          code: 5015,
        },
      },
    })
    expect(ElMessage.error).not.toHaveBeenCalled()
  })

  it('returns the raw Blob for blob responses instead of treating it as an envelope', () => {
    const handler = getResponseFulfilledHandler()
    const blob = new Blob(['x'])
    const response = {
      data: blob,
      config: { responseType: 'blob' },
    } as AxiosResponse

    const result = handler(response)

    expect(result).toBe(blob)
    expect(ElMessage.error).not.toHaveBeenCalled()
  })

  it('reads the JSON envelope out of a Blob error body so the backend message survives', async () => {
    // 二进制请求失败时 axios 把 JSON 错误信封也包成 Blob。不解包就只能弹通用「服务器错误」，
    // 后端给出的具体原因（如「模板只支持一份报告」）会全部丢失。
    const handler = getResponseRejectedHandler()
    const body = new Blob([
      JSON.stringify({ code: 3003, message: '模板只支持一份报告，检出第 5 行仍有多余数据', data: null }),
    ])
    const error = {
      config: { responseType: 'blob' },
      response: { status: 400, data: body },
    }

    await expect(handler(error)).rejects.toBe(error)

    expect(ElMessage.error).toHaveBeenCalledWith(
      expect.stringContaining('模板只支持一份报告'),
    )
  })

  it('falls back to the generic message when a blob error body is not JSON', async () => {
    const handler = getResponseRejectedHandler()
    const error = {
      config: { responseType: 'blob' },
      response: { status: 500, data: new Blob(['<html>oops</html>']) },
    }

    await expect(handler(error)).rejects.toBe(error)

    expect(ElMessage.error).toHaveBeenCalledWith(expect.stringContaining('Server error'))
  })

  it('still shows business error toasts by default', async () => {
    const handler = getResponseFulfilledHandler()
    const response = {
      data: {
        code: 4001,
        message: 'Request failed',
        data: null,
      },
      config: {},
    } as AxiosResponse

    await expect(handler(response)).rejects.toMatchObject({
      businessCode: 4001,
    })
    expect(ElMessage.error).toHaveBeenCalledWith('Request failed')
  })

  it('uses stable fallback messages for common transport failures', async () => {
    const rejected = getResponseRejectedHandler()

    await expect(rejected({
      response: {
        status: 404,
        data: { code: 404, message: '' },
      },
      config: {},
    })).rejects.toBeTruthy()
    expect(ElMessage.error).toHaveBeenCalledWith('Requested resource was not found')

    vi.clearAllMocks()

    await expect(rejected({
      response: {
        status: 403,
        data: { code: 403, message: '' },
      },
      config: {},
    })).rejects.toBeTruthy()
    expect(ElMessage.error).toHaveBeenCalledWith('You do not have permission to perform this action')

    // 证书门禁（7001/7002）虽然也返回 HTTP 403，但它是**业务原因**而非「无权限」。
    // 后端已返回可读的中文说明（含吊销原因），前端必须透传，
    // 否则用户只看到笼统的「无权限」，不知道是证书被吊销。
    vi.clearAllMocks()
    await expect(rejected({
      response: {
        status: 403,
        data: { code: 7001, message: '该企业没有有效的准入证书（未签发、已吊销或已过期），暂不可提交碳报告或参与碳交易，请联系平台管理员' },
      },
      config: {},
    })).rejects.toBeTruthy()
    expect(ElMessage.error).toHaveBeenCalledWith(
      '该企业没有有效的准入证书（未签发、已吊销或已过期），暂不可提交碳报告或参与碳交易，请联系平台管理员',
    )

    vi.clearAllMocks()
    await expect(rejected({
      response: {
        status: 403,
        data: { code: 7002, message: '该审核员没有有效的审核资格证（未签发、已吊销或已过期），暂不可执行审核，请联系平台管理员' },
      },
      config: {},
    })).rejects.toBeTruthy()
    expect(ElMessage.error).toHaveBeenCalledWith(
      '该审核员没有有效的审核资格证（未签发、已吊销或已过期），暂不可执行审核，请联系平台管理员',
    )

    vi.clearAllMocks()
    await expect(rejected({
      response: {
        status: 403,
        data: { code: 4012, message: '企业信誉过低或已被下市，已被系统限制发起交易' },
      },
      config: {},
    })).rejects.toBeTruthy()
    expect(ElMessage.error).toHaveBeenCalledWith(
      '企业信誉过低或已被下市，已被系统限制发起交易',
    )

    // 调用方声明 suppressErrorMessage 时，403 也不得弹全局 toast——
    // 否则 AI 面板「把后端拒绝原因渲染到就近位置」的设计会被一条浮层盖掉。
    vi.clearAllMocks()
    await expect(rejected({
      response: {
        status: 403,
        data: { code: 2004, message: '无权读取其他企业的碳报告' },
      },
      config: { suppressErrorMessage: true },
    })).rejects.toBeTruthy()
    expect(ElMessage.error).not.toHaveBeenCalled()

    vi.clearAllMocks()

    await expect(rejected({
      response: {
        status: 500,
        data: { code: 500, message: '' },
      },
      config: {},
    })).rejects.toBeTruthy()
    expect(ElMessage.error).toHaveBeenCalledWith('Server error')

    vi.clearAllMocks()

    await expect(rejected({
      message: 'Network Error',
      code: 'ERR_NETWORK',
      config: { __retryCount: 2 },
    })).rejects.toBeTruthy()
    expect(ElMessage.error).toHaveBeenCalledWith('Network error, please check your connection')
  })

  // ==================== 认证类错误码分级（2018 / 2019 / 2003 / 1010） ====================

  it('shows the remaining lock minutes and exposes retryAfterMinutes for 2018 (HTTP 429)', async () => {
    const rejected = getResponseRejectedHandler()
    const error = {
      config: { url: '/auth/login' },
      response: {
        status: 429,
        data: {
          code: 2018,
          message: '密码错误次数过多，请在 7 分钟后重试',
          data: { retryAfterMinutes: 7 },
        },
      },
    }

    await expect(rejected(error)).rejects.toBe(error)

    // 必须把分钟数说出来：只说「请求失败」用户只会继续点
    expect(ElMessage.error).toHaveBeenCalledWith(expect.stringContaining('7'))
    expect((error as { retryAfterMinutes?: number }).retryAfterMinutes).toBe(7)
  })

  it('uses the revoked-session copy for 401/2019 and still performs the full logout flow', async () => {
    const rejected = getResponseRejectedHandler()

    await expect(
      rejected({
        config: { url: '/api/v1/reports' },
        response: { status: 401, data: { code: 2019, message: '登录状态已失效，请重新登录' } },
      }),
    ).rejects.toBeTruthy()

    expect(ElMessage.error).toHaveBeenCalledWith(expect.stringContaining('登录状态已失效'))
    // 既有登出动作不得被文案改动影响
    expect(clearTokens).toHaveBeenCalled()
    expect(mockAppStore.logout).toHaveBeenCalled()
    expect(router.push).toHaveBeenCalledWith('/login')
  })

  it('uses the expired-session copy for 401/2003', async () => {
    const rejected = getResponseRejectedHandler()

    await expect(
      rejected({
        config: { url: '/api/v1/reports' },
        response: { status: 401, data: { code: 2003, message: 'Token已过期，请重新登录' } },
      }),
    ).rejects.toBeTruthy()

    expect(ElMessage.error).toHaveBeenCalledWith(expect.stringContaining('登录已过期'))
  })

  it('keeps the generic invalid-session copy for 401/2000 (no credential)', async () => {
    const rejected = getResponseRejectedHandler()

    await expect(
      rejected({
        config: { url: '/api/v1/reports' },
        response: { status: 401, data: { code: 2000, message: '用户未登录或Token已过期，请重新登录' } },
      }),
    ).rejects.toBeTruthy()

    expect(ElMessage.error).toHaveBeenCalledWith(expect.stringContaining('登录状态异常'))
  })

  it('reports rate limiting (1010) on login separately from lockout (2018)', async () => {
    const rejected = getResponseRejectedHandler()

    await expect(
      rejected({
        config: { url: '/auth/login' },
        response: { status: 400, data: { code: 1010, message: '请求过于频繁，请稍后重试' } },
      }),
    ).rejects.toBeTruthy()

    const shown = vi.mocked(ElMessage.error).mock.calls.at(-1)?.[0] as string
    expect(shown).toContain('过于频繁')
    // 限流没有「分钟数」，不得串到锁定的文案
    expect(shown).not.toContain('分钟')
  })

  // ==================== 登录失败（2001）：把「还可再试 N 次」说出来 ====================

  it('tells the user how many attempts remain on a 2001 login failure', async () => {
    const rejected = getResponseRejectedHandler()
    const error = {
      config: { url: '/auth/login' },
      response: {
        status: 401,
        data: {
          code: 2001,
          message: '用户名或密码错误，还可再试 3 次',
          data: { remainingAttempts: 3 },
        },
      },
    }

    await expect(rejected(error)).rejects.toBe(error)

    const shown = vi.mocked(ElMessage.error).mock.calls.at(-1)?.[0] as string
    expect(shown).toContain('用户名或密码错误')
    expect(shown).toContain('3')
    expect(shown).toContain('次')
    // 结构化字段一并挂到 error 上，调用方可自行渲染
    expect((error as { remainingAttempts?: number }).remainingAttempts).toBe(3)
  })

  it('warns that the next failure locks the account when only one attempt remains', async () => {
    const rejected = getResponseRejectedHandler()

    await expect(
      rejected({
        config: { url: '/auth/login' },
        response: {
          status: 401,
          data: {
            code: 2001,
            message: '用户名或密码错误，还可再试 1 次；再错一次账号将锁定 15 分钟',
            data: { remainingAttempts: 1 },
          },
        },
      }),
    ).rejects.toBeTruthy()

    const shown = vi.mocked(ElMessage.error).mock.calls.at(-1)?.[0] as string
    expect(shown).toContain('再错一次')
    expect(shown).toContain('15 分钟')
  })

  it('keeps the backend message on a 2001 without remainingAttempts instead of inventing a count', async () => {
    const rejected = getResponseRejectedHandler()

    await expect(
      rejected({
        config: { url: '/auth/login' },
        response: { status: 401, data: { code: 2001, message: '用户名或密码错误', data: null } },
      }),
    ).rejects.toBeTruthy()

    const shown = vi.mocked(ElMessage.error).mock.calls.at(-1)?.[0] as string
    expect(shown).toBe('用户名或密码错误')
  })
})
