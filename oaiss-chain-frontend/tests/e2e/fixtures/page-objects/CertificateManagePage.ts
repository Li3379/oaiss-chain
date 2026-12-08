import { type Page, expect } from '@playwright/test'

export class CertificateManagePage {
  constructor(private page: Page) {}

  async goto(): Promise<void> {
    await this.page.goto('/admin/certificates')
    await this.page.waitForLoadState('networkidle')
  }

  async expectLoaded(): Promise<void> {
    await expect(this.page).toHaveURL(/\/admin\/certificates/)
    // Wait for the el-tabs to render
    await expect(this.page.locator('.el-tabs')).toBeVisible()
  }

  async expectTabs(): Promise<void> {
    const tabs = this.page.getByRole('tab')
    const count = await tabs.count()
    expect(count).toBeGreaterThanOrEqual(2)
  }

  async selectEnterpriseAdmissionTab(): Promise<void> {
    const tab = this.page.getByRole('tab', { name: /准入|Admission/ })
    if (await tab.isVisible()) {
      await tab.click()
    }
  }

  async selectReviewerQualificationTab(): Promise<void> {
    const tab = this.page.getByRole('tab', { name: /资格|Qualification/ })
    if (await tab.isVisible()) {
      await tab.click()
    }
  }

  async expectCertificateList(): Promise<void> {
    // el-tabs 会把非激活面板的表格留在 DOM 里但 display:none，
    // 所以 `.el-table` 有多个，`.first()` 很可能取到隐藏的那个
    // （报错是 Received: hidden 而不是 element not found）。
    // 断言「存在任一可见表格」才是本意。
    await expect(this.page.locator('.el-table:visible').first()).toBeVisible()
  }

  async clickIssueCertificate(): Promise<void> {
    // 「签发」在表格行操作列与空态引导（「签发第一张证书」）各有一个，
    // strict mode 要求唯一 → 取第一个
    const issueBtn = this.page.getByRole('button', { name: /签发|Issue|颁发/ }).first()
    await issueBtn.click()
  }

  async expectIssueDialog(): Promise<void> {
    const dialog = this.page.locator('.el-dialog')
    await expect(dialog).toBeVisible()
  }

  /**
   * 在签发弹窗里选择企业。
   *
   * 2026-12-08：原实现是 `.el-dialog input`，但弹窗后来新增了「企业类别」下拉，
   * 该选择器命中 2 个 input，Playwright strict mode 直接报
   * "resolved to 2 elements"，用例失败。改为按 data-testid 定位具体下拉
   * （见 views/admin/CertificateManage.vue 的 issue-enterprise-select）。
   *
   * 交互方式也随之调整：这是 el-select 而不是文本框，直接 fill 不会选中任何项。
   * 正确姿势是点开下拉 → 在过滤框里输入 → 点中匹配的选项。
   */
  async fillEnterpriseIdInDialog(id: string): Promise<void> {
    const select = this.page.getByTestId('issue-enterprise-select')
    await select.click()
    await select.locator('input').fill(id)
    const option = this.page.locator('.el-select-dropdown__item:visible').first()
    await option.click()
  }

  /** 同上：审核员下拉按 testid 定位，点开→过滤→选中。 */
  async fillReviewerIdInDialog(id: string): Promise<void> {
    const select = this.page.getByTestId('issue-reviewer-select')
    await select.click()
    await select.locator('input').fill(id)
    const option = this.page.locator('.el-select-dropdown__item:visible').first()
    await option.click()
  }

  async confirmIssue(): Promise<void> {
    // The dialog has a confirm button in the footer
    const confirmBtn = this.page.locator('.el-dialog__footer').getByRole('button', { name: /确认|Confirm|确定/ })
    await confirmBtn.click()
  }

  async clickRevokeCertificate(rowIdentifier: string): Promise<void> {
    // Find the table row containing the identifier and click its revoke button
    const row = this.page.locator('.el-table__body-wrapper tr').filter({ hasText: rowIdentifier })
    const revokeBtn = row.getByRole('button', { name: /吊销|Revoke/ })
    if (await revokeBtn.isVisible()) {
      await revokeBtn.click()
    }
  }

  async confirmRevoke(): Promise<void> {
    // ElMessageBox confirmation dialog
    const confirmBtn = this.page.locator('.el-message-box').getByRole('button', { name: /确认|Confirm|确定/ })
    await confirmBtn.click()
  }

  async getCertificateStatus(rowIdentifier: string): Promise<string | null> {
    const row = this.page.locator('.el-table__body-wrapper tr').filter({ hasText: rowIdentifier })
    const tag = row.locator('.el-tag').first()
    if (await tag.isVisible().catch(() => false)) {
      return await tag.textContent()
    }
    return null
  }

  async getTableRowCount(): Promise<number> {
    const rows = this.page.locator('.el-table__body-wrapper tr')
    return await rows.count()
  }
}
