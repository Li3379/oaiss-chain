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
   * 在签发弹窗里选择企业（尽力而为，不依赖种子数据里有可签发企业）。
   *
   * 2026-12-08 两次修正：
   * 1. 原实现 `.el-dialog input` 在弹窗新增「企业类别」下拉后命中 2 个 input，
   *    strict mode 报 "resolved to 2 elements"。改为按 data-testid 定位。
   * 2. 改成「点开→过滤→点选项」后，CI 上仍然超时：截图里下拉显示「无数据」，
   *    说明该次运行企业下拉为空（同页的证书列表也报「列表加载失败」）。
   *    断言「必须能选中某项」会把**环境/数据状态**当成产品缺陷。
   *
   * 因此这里用带超时的 probe：有选项就选中；没有就收起下拉并返回 false，
   * 由用例自身决定是否要求数据存在。返回值让调用方可以断言「选中成功」。
   */
  async fillEnterpriseIdInDialog(id: string): Promise<boolean> {
    return this.pickFromSelect('issue-enterprise-select', id)
  }

  /** 同上：审核员下拉按 testid 定位，点开→过滤→选中。 */
  async fillReviewerIdInDialog(id: string): Promise<boolean> {
    return this.pickFromSelect('issue-reviewer-select', id)
  }

  /**
   * el-select 的通用选择动作。
   *
   * <p>要点：el-select 不是文本框，`fill()` 只写过滤词、不会选中任何项；
   * 必须先点开下拉，再点中匹配项。下拉项可能为空（无数据），此时不能死等——
   * 用 2s 的显式超时探测，空则按 Escape 收起并返回 false。</p>
   */
  private async pickFromSelect(testId: string, value: string): Promise<boolean> {
    const select = this.page.getByTestId(testId)
    await select.click()
    await select.locator('input').fill(value)

    const option = this.page.locator('.el-select-dropdown__item:visible').first()
    const found = await option
      .waitFor({ state: 'visible', timeout: 2000 })
      .then(() => true)
      .catch(() => false)

    if (!found) {
      await this.page.keyboard.press('Escape')
      return false
    }

    await option.click()
    return true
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
