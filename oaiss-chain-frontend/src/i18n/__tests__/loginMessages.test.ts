import { describe, expect, it } from 'vitest'
import zhCN from '../locales/zh-CN'
import enUS from '../locales/en-US'

/**
 * 登录文案护栏（zh/en 镜像 + 事实一致）。
 *
 * 背景：会话吊销（2019）的真实触发点只有三处 —— 登出 / 改密 / 管理员删除账号
 * （后端 revokeUserSessions 的三处调用）。用户文案只陈述「登录状态已失效」这一事实，
 * 不写原因、也不暗示账号在别处被使用。这里用「与批准文案逐字相等」钉住，
 * 而不是列举禁词 —— 禁词写进仓库本身就会污染全仓检索。
 */
describe('login i18n copy', () => {
  it('keeps the revoked-session copy generic: fact only, no source and no trigger', () => {
    expect(zhCN.login.sessionRevoked).toBe('登录状态已失效，请重新登录')
    expect(enUS.login.sessionRevoked).toBe('Your session is no longer valid. Please sign in again.')

    const forbiddenReasons = ['登出', '改密', '管理员', '设备',
      'sign out', 'signed out', 'password change', 'admin', 'device']
    for (const message of [zhCN.login.sessionRevoked, enUS.login.sessionRevoked]) {
      const lower = message.toLowerCase()
      for (const reason of forbiddenReasons) {
        expect(lower).not.toContain(reason)
      }
    }
  })

  it('states the remaining attempts, and the lock consequence when only one is left', () => {
    expect(zhCN.login.remainingAttempts).toContain('用户名或密码错误')
    expect(zhCN.login.remainingAttempts).toContain('{remaining}')
    expect(zhCN.login.lastAttempt).toContain('再错一次')
    expect(zhCN.login.lastAttempt).toContain('15 分钟')

    expect(enUS.login.remainingAttempts.toLowerCase()).toContain('invalid username or password')
    expect(enUS.login.remainingAttempts).toContain('{remaining}')
    expect(enUS.login.remainingAttempts.toLowerCase()).toContain('attempt(s) remaining')
    expect(enUS.login.lastAttempt).toContain('15 minutes')
  })

  /**
   * 三态可分辨的文案契约（Phase 10）。
   *
   * 后端把三种「进不去」分成三个业务码：2001 密码错（附剩余次数）、
   * 2018 被锁（附等待分钟）、2019 会话失效。前端拦截器按码取键，
   * 所以**键必须存在且带占位符** —— 少一个键，用户就退回一句笼统的
   * 「登录失败」，三态在界面上重新变成一态。
   */
  it('covers all three states with their placeholders, zh/en symmetric', () => {
    const keys = ['remainingAttempts', 'lastAttempt', 'lockedWait', 'sessionRevoked'] as const
    for (const key of keys) {
      expect(zhCN.login[key], `zh-CN 缺 login.${key}`).toBeTruthy()
      expect(enUS.login[key], `en-US 缺 login.${key}`).toBeTruthy()
    }

    // 占位符必须真的在 —— 否则「还需等待 {minutes} 分钟」会原样打印给用户
    expect(zhCN.login.remainingAttempts).toContain('{remaining}')
    expect(enUS.login.remainingAttempts).toContain('{remaining}')
    expect(zhCN.login.lockedWait).toContain('{minutes}')
    expect(enUS.login.lockedWait).toContain('{minutes}')

    // 锁定文案必须说清「等多久」与「15 分钟」这个事实，不能只说「被锁定」
    expect(zhCN.login.lockedWait).toContain('分钟')
    expect(enUS.login.lockedWait.toLowerCase()).toContain('minute')
  })
})
