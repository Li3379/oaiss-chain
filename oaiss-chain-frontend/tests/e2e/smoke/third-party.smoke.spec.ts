import { test, expect } from '@playwright/test'
import { loginViaToken } from '../fixtures/auth'
import { setupSmokeMock } from '../fixtures/api-mock'
import { Layout } from '../fixtures/page-objects/Layout'
import { MonitorPage } from '../fixtures/page-objects/MonitorPage'

test.describe('Role: Third Party - Smoke', () => {
  test.beforeEach(async ({ page }) => {
    setupSmokeMock(page, 'THIRD_PARTY')
    await loginViaToken(page, 'THIRD_PARTY')
  })

  test('sidebar menu complete', async ({ page }) => {
    await page.goto('/third-party/monitor')
    await page.waitForLoadState('networkidle')
    const layout = new Layout(page)
    // Phase 11 新增「智能助手」入口，按 menu.ts 声明顺序位于「区块链」之后、「搜索查询」之前。
    await layout.expectSidebar(['监管中心', '区块链', '智能助手', '搜索查询'])
    await layout.expectRailCount(4)
    // 监管端没有分组，顶栏二级导航为空、一级页签也已随导航对齐删除。
    await layout.expectNoTopTabs()
    await layout.expectSubNavCount(0)
  })

  test('user info displayed', async ({ page }) => {
    await page.goto('/third-party/monitor')
    await page.waitForLoadState('networkidle')
    const layout = new Layout(page)
    await layout.expectUserInfo('thirdparty001', '第三方监管')
  })

  test.describe('Monitor Panel', () => {
    test('page loads with org info', async ({ page }) => {
      const po = new MonitorPage(page)
      await po.goto()
      await po.expectLoaded()
      await po.expectOrgInfo()
    })

    test('statistics section visible', async ({ page }) => {
      const po = new MonitorPage(page)
      await po.goto()
      await po.expectStatistics()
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
