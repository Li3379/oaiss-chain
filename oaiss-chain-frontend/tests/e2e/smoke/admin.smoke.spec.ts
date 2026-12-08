import { test, expect } from '@playwright/test'
import { loginViaToken } from '../fixtures/auth'
import { setupSmokeMock } from '../fixtures/api-mock'
import { Layout } from '../fixtures/page-objects/Layout'
import { AdminUsersPage } from '../fixtures/page-objects/AdminUsersPage'

test.describe('Role: Admin - Smoke', () => {
  test.beforeEach(async ({ page }) => {
    setupSmokeMock(page, 'ADMIN')
    await loginViaToken(page, 'ADMIN')
  })

  test('sidebar menu complete', async ({ page }) => {
    await page.goto('/admin/system/users')
    await page.waitForLoadState('networkidle')
    const layout = new Layout(page)

    // 管理端所有叶子都是图标入口，侧栏二级项本来就是空的，
    // 所以不能断言 role=menuitem——那样永远失败。真正可见的是两处：
    //   1. 72px 图标栏（8 个入口：「系统/数据/撮合/成交审核/链上数据/证书/智囊/搜索」）
    //   2. 顶栏分组二级导航（当前在「系统管理」组，4 个子项）
    //
    // 2026-12-08：原为 9 项。原「链上管理」(ChainOps) 与「区块链浏览器」
    // (Blockchain) 合并为单一「链上数据」(ChainData) 页——两个页面此前各自
    // 渲染同一批链上状态，一处改了另一处漏改。入口合并后 9 → 8。
    await layout.expectRailCount(8)
    await layout.expectNoTopTabs()
    await layout.expectSubNavCount(4)
  })

  test('user info displayed', async ({ page }) => {
    await page.goto('/admin/system/users')
    await page.waitForLoadState('networkidle')
    const layout = new Layout(page)
    await layout.expectUserInfo('admin', '管理员')
  })

  test.describe('User Management', () => {
    test('page loads with table', async ({ page }) => {
      const po = new AdminUsersPage(page)
      await po.goto()
      await po.expectLoaded()
      await po.expectUserTable()
    })

    test('breadcrumb correct', async ({ page }) => {
      await page.goto('/admin/system/users')
      await page.waitForLoadState('networkidle')
      const layout = new Layout(page)
      await layout.expectBreadcrumb('系统管理', '用户管理')
    })
  })

  test.describe('Carbon Report Management', () => {
    test('page loads', async ({ page }) => {
      await page.goto('/admin/system/carbon')
      await page.waitForLoadState('networkidle')
      await expect(page).toHaveURL(/\/admin\/system\/carbon/)
    })
  })

  test.describe('System Config', () => {
    test('page loads', async ({ page }) => {
      await page.goto('/admin/system/config')
      await page.waitForLoadState('networkidle')
      await expect(page).toHaveURL(/\/admin\/system\/config/)
    })
  })

  test.describe('Statistics', () => {
    test('page loads', async ({ page }) => {
      await page.goto('/admin/data/statistics')
      await page.waitForLoadState('networkidle')
      await expect(page).toHaveURL(/\/admin\/data\/statistics/)
    })
  })

  test.describe('Blockchain Browser', () => {
    test('page loads', async ({ page }) => {
      await page.goto('/enterprise/blockchain/browser')
      await page.waitForLoadState('networkidle')
      await expect(page).toHaveURL(/\/enterprise\/blockchain\/browser/)
    })
  })
})
