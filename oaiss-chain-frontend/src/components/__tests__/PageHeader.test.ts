/**
 * U1 回归：每页只能有一句「定位语」。
 *
 * 缺陷现象：26 个页面同时挂 `PageHeader:description` 与 `PageHint`，两套平行的
 * 定位语并排显示（AuditList 两处逐字相同），两个组件互不知道对方存在，文案密度
 * 翻倍。但 `PageHint` / `TermTip` 带 `role=note`，是 §6.3.1 脱敏与 §6.2 术语的
 * 合规承载物，不能靠「删组件」解决。
 *
 * 修法（方案 B）：页头内建 role=note 说明行，承载该页的白话定位语；
 * PageHint 从各页面退出。旧键留在语言包里不再引用（2609 基线不动）。
 *
 * 本文件同时钉住两件事：
 *   1) 页头说明行的无障碍语义（role=note）不随 PageHint 退出而丢失；
 *   2) 没有任何页面再同时出现「页头说明行 + PageHint」这对平行定位语。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync, readdirSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { mount } from '@vue/test-utils'
import PageHeader from '../pen/PageHeader.vue'

const root = process.cwd()

function readSource(rel: string): string {
  return readFileSync(join(root, rel), 'utf8')
}

function walkVue(dir: string, out: string[] = []): string[] {
  for (const entry of readdirSync(join(root, dir))) {
    const rel = `${dir}/${entry}`
    const st = statSync(join(root, rel))
    if (st.isDirectory()) walkVue(rel, out)
    else if (entry.endsWith('.vue')) out.push(rel)
  }
  return out
}

/** 取出 `<PageHeader ...>` 起始标签片段（含属性，到 `>` 或 `/>` 为止） */
function pageHeaderTag(src: string): string | null {
  const start = src.indexOf('<PageHeader')
  if (start < 0) return null
  const rest = src.slice(start)
  const end = rest.search(/\n\s*\/?>/)
  return end < 0 ? rest : rest.slice(0, end)
}

/**
 * 26 个「曾经两套定位语并存」的页面，以及它们唯一保留的那句白话定位语。
 * 表格是刻意的：合并时必须保住 PageHint 承载的白话/合规文案，而不是把页头那句
 * 近乎复述标题的 `*.description` 留下来（那才是文案密度的来源）。
 */
const PAGES: Array<{ file: string; hintKey: string }> = [
  { file: 'src/views/admin/AuctionMatching.vue', hintKey: 'pageHints.auctionMatching' },
  { file: 'src/views/admin/CertificateManage.vue', hintKey: 'pageHints.certificateManage' },
  // 链上数据管理与区块链浏览器已合并为同一页面（ChainData.vue），只保留一条
  { file: 'src/views/admin/ChainData.vue', hintKey: 'pageHints.chainOps' },
  { file: 'src/views/admin/CreditManage.vue', hintKey: 'creditManage.hint' },
  { file: 'src/views/admin/DataStatistics.vue', hintKey: 'pageHints.dataStatistics' },
  { file: 'src/views/admin/SystemCarbon.vue', hintKey: 'pageHints.systemCarbon' },
  { file: 'src/views/admin/SystemConfig.vue', hintKey: 'pageHints.systemConfig' },
  { file: 'src/views/admin/SystemUsers.vue', hintKey: 'pageHints.systemUsers' },
  { file: 'src/views/admin/VerifyList.vue', hintKey: 'pageHints.verifyList' },
  { file: 'src/views/auditor/AuditList.vue', hintKey: 'pageHints.auditList' },
  { file: 'src/views/auditor/ProjectReview.vue', hintKey: 'pageHints.projectReview' },
  { file: 'src/views/auditor/ReviewHistory.vue', hintKey: 'pageHints.reviewHistory' },
  { file: 'src/views/auditor/TradeAudit.vue', hintKey: 'tradeAudit.hint' },
  { file: 'src/views/enterprise/CarbonCoin.vue', hintKey: 'pageHints.carbonCoin' },
  { file: 'src/views/enterprise/CarbonNeutral.vue', hintKey: 'pageHints.carbonNeutral' },
  { file: 'src/views/enterprise/CompanyDashboard.vue', hintKey: 'pageHints.companyDashboard' },
  { file: 'src/views/enterprise/CreditScore.vue', hintKey: 'pageHints.creditScore' },
  { file: 'src/views/enterprise/EmissionData.vue', hintKey: 'pageHints.emissionData' },
  { file: 'src/views/enterprise/EnterpriseInfo.vue', hintKey: 'pageHints.enterpriseInfo' },
  { file: 'src/views/enterprise/OrdersManage.vue', hintKey: 'pageHints.ordersManage' },
  { file: 'src/views/enterprise/TradingMarket.vue', hintKey: 'pageHints.tradingMarket' },
  { file: 'src/views/enterprise/TradingP2P.vue', hintKey: 'pageHints.tradingP2P' },
  { file: 'src/views/enterprise/UserProfile.vue', hintKey: 'pageHints.userProfile' },
  { file: 'src/views/Search.vue', hintKey: 'pageHints.searchCenter' },
  { file: 'src/views/third-party/Monitor.vue', hintKey: 'pageHints.monitor' },
]

describe('PageHeader 页头说明行（role=note）', () => {
  it('说明行以 role="note" 暴露：PageHint 退出后合规语义仍由页头承载', () => {
    const wrapper = mount(PageHeader, { props: { title: '页面标题', description: '一句话定位' } })

    const note = wrapper.find('[role="note"]')
    expect(note.exists()).toBe(true)
    expect(note.text()).toContain('一句话定位')
    wrapper.unmount()
  })

  it('无说明且无 note 插槽时不渲染空 note 区域（避免每页多一条空提示条）', () => {
    const wrapper = mount(PageHeader, { props: { title: '页面标题' } })

    expect(wrapper.find('[role="note"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('note 插槽与说明文字同处一个 note 区域（SystemConfig 的「只读」标记不再依赖 PageHint）', () => {
    const wrapper = mount(PageHeader, {
      props: { title: '页面标题', description: '只读展示' },
      slots: { note: '<span class="read-only-tag">只读</span>' },
    })

    const note = wrapper.find('[role="note"]')
    expect(note.exists()).toBe(true)
    expect(note.find('.read-only-tag').exists()).toBe(true)
    expect(note.text()).toContain('只读展示')
    wrapper.unmount()
  })
})

describe('页面不得并存两套平行定位语（U1 根因门禁）', () => {
  it('没有页面同时挂 PageHeader 说明行与 PageHint', () => {
    const offenders = walkVue('src/views').filter((file) => {
      const src = readSource(file)
      const header = pageHeaderTag(src)
      const headerHasNote = !!header && /:description=/.test(header)
      return headerHasNote && src.includes('<PageHint')
    })

    expect(offenders).toEqual([])
  })

  it('26 个页面把白话定位语交给页头，作为唯一一句说明', () => {
    const missing = PAGES.filter(({ file, hintKey }) => {
      const src = readSource(file)
      const header = pageHeaderTag(src)
      if (!header) return true
      if (src.includes('<PageHint')) return true
      return !header.includes(`:description="t('${hintKey}')"`)
    }).map((p) => p.file)

    expect(missing).toEqual([])
  })
})
