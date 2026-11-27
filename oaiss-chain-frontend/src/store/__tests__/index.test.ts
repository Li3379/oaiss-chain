import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { ROLE } from '../../config/menu'
import { getAccessToken, setTokens, clearTokens } from '../../utils/auth'
import { useAppStore } from '../index'

function createJwt(payload: Record<string, unknown>, header: Record<string, unknown> = { alg: 'HS256' }) {
  const encode = (value: Record<string, unknown>) => Buffer.from(JSON.stringify(value)).toString('base64url')
  return `${encode(header)}.${encode(payload)}.signature`
}

describe('app store auth state', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
    sessionStorage.clear()
    clearTokens()
  })

  it('hydrates reviewer home path from roles claim', () => {
    const token = createJwt({ sub: 'reviewer01', roles: [ROLE.REVIEWER], userId: 2, exp: 9999999999 })
    setTokens(token, 'refresh-token')

    const store = useAppStore()

    expect(store.loggedIn).toBe(true)
    expect(store.role).toBe(ROLE.REVIEWER)
    expect(store.homePath).toBe('/auditor/audit/list')
  })

  it('falls back to userType when roles claim is missing', () => {
    const token = createJwt({ sub: 'reviewer02', userType: 2, userId: 3, exp: 9999999999 })
    setTokens(token, 'refresh-token')

    const store = useAppStore()

    expect(store.loggedIn).toBe(true)
    expect(store.role).toBe(ROLE.REVIEWER)
    expect(store.homePath).toBe('/auditor/audit/list')
  })

  it('treats tokens without a resolvable role as logged out', () => {
    const token = createJwt({ sub: 'unknown-role', userId: 9, exp: 9999999999 })
    setTokens(token, 'refresh-token')

    const store = useAppStore()

    expect(store.loggedIn).toBe(false)
    expect(store.role).toBeNull()
    expect(store.homePath).toBe('/official-home')
    expect(getAccessToken()).toBeNull()
  })

  it('rejects invalid login tokens and clears auth state', () => {
    const store = useAppStore()
    const token = createJwt({ sub: 'unknown-role', userId: 9, exp: 9999999999 })

    const loggedIn = store.login({ accessToken: token, refreshToken: 'refresh-token' })

    expect(loggedIn).toBe(false)
    expect(store.loggedIn).toBe(false)
    expect(store.role).toBeNull()
    expect(getAccessToken()).toBeNull()
  })
})

/* ==================== 顶栏系统名按角色区分（OBS-01 回归） ====================
 *
 * 历史缺陷：`systemTitle` 是全角色共用的常量 `layout.title = '碳资产监管后台'`，
 * 企业登录后自己的顶栏写着「碳资产监管后台 / 环保与低碳监管系统框架」，
 * 旁边还挂「监管模式」标签——企业是被监管方，不是监管方，信息架构错位。
 */
describe('app store 顶栏文案按角色区分', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
    sessionStorage.clear()
    clearTokens()
  })

  it('企业角色不得出现「监管后台 / 监管模式」那套监管方措辞', () => {
    const token = createJwt({ sub: 'enterprise002', roles: [ROLE.ENTERPRISE], userId: 3, exp: 9999999999 })
    setTokens(token, 'refresh-token')

    const store = useAppStore()

    expect(store.systemTitle).toBe('layout.titleEnterprise')
    expect(store.systemDesc).toBe('layout.systemDescEnterprise')
    // 这两条是缺陷本体：曾把监管方的名字发给企业
    expect(store.systemTitle).not.toBe('layout.title')
    expect(store.systemDesc).not.toBe('layout.systemDesc')
  })

  it('管理员沿用既有监管方文案（不能因为修企业端把管理员改坏）', () => {
    const token = createJwt({ sub: 'admin', roles: [ROLE.ADMIN], userId: 1, exp: 9999999999 })
    setTokens(token, 'refresh-token')

    const store = useAppStore()

    expect(store.systemTitle).toBe('layout.title')
    expect(store.systemDesc).toBe('layout.systemDesc')
  })

  it('审核员与第三方各用各的文案，互不复用', () => {
    const reviewerToken = createJwt({ sub: 'reviewer001', roles: [ROLE.REVIEWER], userId: 4, exp: 9999999999 })
    setTokens(reviewerToken, 'refresh-token')
    const reviewer = useAppStore()
    const reviewerTitle = reviewer.systemTitle
    const reviewerDesc = reviewer.systemDesc

    setActivePinia(createPinia())
    clearTokens()
    const thirdToken = createJwt({ sub: 'thirdparty001', roles: [ROLE.THIRD_PARTY], userId: 5, exp: 9999999999 })
    setTokens(thirdToken, 'refresh-token')
    const third = useAppStore()

    expect(reviewerTitle).toBe('layout.titleReviewer')
    expect(third.systemTitle).toBe('layout.titleThirdParty')
    expect(third.systemTitle).not.toBe(reviewerTitle)
    expect(third.systemDesc).not.toBe(reviewerDesc)
  })

  it('未登录时回退到通用文案（登录页/错误页不出现空标题）', () => {
    const store = useAppStore()

    expect(store.role).toBeNull()
    expect(store.systemTitle).toBe('layout.title')
    expect(store.systemDesc).toBe('layout.systemDesc')
  })
})
