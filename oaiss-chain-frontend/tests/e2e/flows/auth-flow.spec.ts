import { test, expect } from '@playwright/test'
import { TEST_USERS, loginViaApi } from '../fixtures/auth'

const API_BASE = process.env.API_BASE_URL || 'http://localhost:8080/api/v1'

test.describe('Auth Flow', () => {
  test.describe('Login', () => {
    test('enterprise user can login and reach dashboard', async ({ page }) => {
      await loginViaApi(page, TEST_USERS.enterprise.username, TEST_USERS.enterprise.password)
      await page.goto('/enterprise/carbon/upload')
      await page.waitForLoadState('networkidle')

      await expect(page).toHaveURL(/\/enterprise\/carbon\/upload/)
    })

    test('admin user can login and reach admin panel', async ({ page }) => {
      await loginViaApi(page, TEST_USERS.admin.username, TEST_USERS.admin.password)
      await page.goto('/admin/system/users')
      await page.waitForLoadState('networkidle')

      await expect(page).toHaveURL(/\/admin\/system\/users/)
    })

    test('reviewer can login and reach audit list', async ({ page }) => {
      await loginViaApi(page, TEST_USERS.reviewer.username, TEST_USERS.reviewer.password)
      await page.goto('/auditor/audit/list')
      await page.waitForLoadState('networkidle')

      await expect(page).toHaveURL(/\/auditor\/audit\/list/)
    })

    test('admin can login and reach verify list', async ({ page }) => {
      await loginViaApi(page, TEST_USERS.admin.username, TEST_USERS.admin.password)
      await page.goto('/auditor/verify/list')
      await page.waitForLoadState('networkidle')

      await expect(page).toHaveURL(/\/auditor\/verify\/list/)
    })

    test('third-party can login and reach monitor page', async ({ page }) => {
      await loginViaApi(page, TEST_USERS.thirdParty.username, TEST_USERS.thirdParty.password)
      await page.goto('/third-party/monitor')
      await page.waitForLoadState('networkidle')

      await expect(page).toHaveURL(/\/third-party\/monitor/)
    })
  })

  test.describe('Wrong password', () => {
    /**
     * 改前：只断言 `status >= 400`，且塞了假验证码 `captcha:'1234'`。
     * 真跑起来它拿到的是 2006（验证码错），根本不是 2001 —— 一个连「密码错」
     * 与「验证码错」都分不出来的断言，等于没测（2026-11-27 复验时发现）。
     *
     * 改后：断言业务码 2001 + 剩余次数存在，并换成**不存在的用户名**。
     * `login_fail:<user>` 按用户名计数：用真实账号每跑一次就 +1，
     * 五分钟内跑五次会把种子账号锁 15 分钟，连坐整个 e2e 套件。
     * 不存在用户名的响应与真实账号逐字段一致（防枚举），断言强度不降。
     *
     * 前置：后端须以 SECURITY_CAPTCHA_ENABLED=false 运行（见 e2e 夹具说明）。
     */
    test('login fails with business code 2001 for a nonexistent user', async ({ page }) => {
      const response = await page.request.post(`${API_BASE}/auth/login`, {
        data: {
          username: '__e2e_no_such_user__',
          password: 'wrong-password',
        },
      })

      expect(response.status()).toBe(401)
      const body = await response.json()
      expect(body.code).toBe(2001)
      expect(typeof body.data?.remainingAttempts).toBe('number')
      // 防枚举：不得暴露账号是否存在
      expect(body.data).not.toHaveProperty('username')
      expect(body.data).not.toHaveProperty('userId')
    })
  })

  test.describe('Logout', () => {
    test('enterprise user can logout', async ({ page }) => {
      const token = await loginViaApi(page, TEST_USERS.enterprise.username, TEST_USERS.enterprise.password)

      const response = await page.request.post(`${API_BASE}/auth/logout`, {
        headers: { Authorization: `Bearer ${token}` },
      })

      expect(response.status()).toBeLessThan(500)
    })
  })

  test.describe('Permission checks', () => {
    test('unauthenticated user is redirected to login', async ({ page }) => {
      await page.goto('/enterprise/carbon/upload')
      await page.waitForLoadState('networkidle')

      await expect(page).toHaveURL(/\/login/)
    })

    test('unauthenticated user cannot access admin panel', async ({ page }) => {
      await page.goto('/admin/system/users')
      await page.waitForLoadState('networkidle')

      await expect(page).toHaveURL(/\/login/)
    })

    test('enterprise user cannot access admin panel', async ({ page }) => {
      await loginViaApi(page, TEST_USERS.enterprise.username, TEST_USERS.enterprise.password)
      await page.goto('/admin/system/users')
      await page.waitForLoadState('networkidle')

      await expect(page).not.toHaveURL(/\/admin\/system\/users/)
    })

    test('enterprise user cannot access reviewer audit list', async ({ page }) => {
      await loginViaApi(page, TEST_USERS.enterprise.username, TEST_USERS.enterprise.password)
      await page.goto('/auditor/audit/list')
      await page.waitForLoadState('networkidle')

      await expect(page).not.toHaveURL(/\/auditor\/audit\/list/)
    })

    test('enterprise user cannot access third-party monitor', async ({ page }) => {
      await loginViaApi(page, TEST_USERS.enterprise.username, TEST_USERS.enterprise.password)
      await page.goto('/third-party/monitor')
      await page.waitForLoadState('networkidle')

      await expect(page).not.toHaveURL(/\/third-party\/monitor/)
    })
  })
})
