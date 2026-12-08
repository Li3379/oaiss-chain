/**
 * 企业端 IA 契约（Phase 16 / 16-04 / D-16-06 / D-16-07）。
 *
 * ## 为什么断言源码而不是 import 路由表
 *
 * 与 `aiRoutes.test.ts` / `carbonFormulaRedirect.test.ts` 同因：路由表里全是动态
 * `import()`，在本测试环境里加载全部视图代价过高；源码切片能稳定锁住「路由的形态」。
 *
 * ## 真正要防的三件事
 *
 *   1. **企业端目录混入非企业页面**——`views/enterprise/` 是「这页属于谁」的第一手证据。
 *      Phase 16 之前 `Blockchain.vue` 躺在这里，但它的 `meta.roles` 是
 *      `[ADMIN, THIRD_PARTY]`：企业根本看不到全链账本。目录与角色的错位会误导后续
 *      权限审计（T-16-16）。
 *   2. **删页后留下无 name 的幽灵路由**——删掉 `MarketPrediction.vue` 后若把 redirect
 *      写成带 `name` / `component` / `meta` 的块，`router.push({ name })` 会继续编译
 *      通过，而落点语义已经不存在（T-16-17）。redirect 必须是**纯**的。
 *   3. **「每页至少一个指向下一步的出口」这一判据在代码里的落点**（判据 6 / D-16-07）。
 *      判据的原文是「用户能否在本页完成任务」，不是「每页都有跨页链接」——因此
 *      本页内动作充分的页面进 `EXEMPT` 并逐条写明理由，而不是硬塞一个「返回工作台」。
 *
 * ## 边界说明
 *
 * 条数断言写成精确值，不用 `>= 10` 这类模糊阈值——模糊阈值等于没断言。
 * 若实测数字变化，先判断是「路由被增删」还是「本文件数错」，不要为了让测试变绿
 * 就把期望值改成实际值。
 */
import { describe, expect, it } from 'vitest'
import { existsSync, readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'

const root = process.cwd()
const routerSource = readFileSync(join(root, 'src/router/index.ts'), 'utf8')

/** 取某条路由从 `path:` 开始、到该对象收尾 `},` 为止的源码片段 */
function routeBlock(routePath: string): string {
  const idx = routerSource.indexOf(`path: '${routePath}'`)
  if (idx < 0) return ''
  const rest = routerSource.slice(idx)
  const end = rest.search(/\n {6}\},/)
  return end < 0 ? rest : rest.slice(0, end)
}

/** 剥掉整行注释：注释里会提到 `name` / `component`，负向断言不该被它们绊倒 */
function stripCommentLines(block: string): string {
  return block
    .split(/\r?\n/)
    .filter((line) => !line.trim().startsWith('//'))
    .join('\n')
}

const ENTERPRISE_PREFIX = "path: 'enterprise/"

const ALL_ENTERPRISE_PATHS = [
  'enterprise/carbon/upload',
  'enterprise/carbon/reports/:id',
  'enterprise/orders/manage',
  'enterprise/trading/orders/:id',
  'enterprise/trading/market',
  'enterprise/trading/p2p',
  'enterprise/company/dashboard',
  'enterprise/credit/score',
  'enterprise/carbon-coin/account',
  'enterprise/blockchain/browser',
  'enterprise/carbon-neutral/projects',
  'enterprise/carbon-neutral/projects/:id',
  'enterprise/emission/data',
  'enterprise/user/profile',
  'enterprise/market-prediction',
  'enterprise/carbon-formula',
  'enterprise/info',
  'enterprise/ai-assistant',
]

/** 16 条带 component 的（两条纯 redirect 不算） */
const COMPONENT_ROUTES = ALL_ENTERPRISE_PATHS.filter(
  (p) => p !== 'enterprise/market-prediction' && p !== 'enterprise/carbon-formula',
)

/** 2 条纯 redirect */
const REDIRECT_ROUTES = ['enterprise/market-prediction', 'enterprise/carbon-formula']

/**
 * 非企业角色页面：路径前缀仍是 `enterprise/` 是历史包袱，已被显式决策保留
 * （改路径会让管理员书签与 6 处 e2e 硬编码失效）。这里逐字锁死 roles，
 * 防止下一位读者「顺手把 roles 放宽成 ENTERPRISE」。
 */
const NON_ENTERPRISE_ROLE_ROUTES: Record<string, { component: string; roles: string[] }> = {
  'enterprise/blockchain/browser': {
    // 2026-12-07 合并：区块链浏览器与链上管理合并为 ChainData.vue（同一组件挂在两个路由上）
    component: "import('../views/admin/ChainData.vue')",
    roles: ['ROLE.ADMIN', 'ROLE.THIRD_PARTY'],
  },
}

/**
 * 企业路由可以指向目录之外的组件——每一条都必须在这里写明理由。
 * 若不登记，下面的「每条企业路由的组件都在 enterprise 目录」断言会拦住它们。
 */
const EXTERNAL_COMPONENTS: Record<string, string> = {
  'views/admin/ChainData.vue': '链上数据管理（原 Blockchain + ChainOps 合并），ADMIN / THIRD_PARTY 共用',
  'views/ai/AiAssistant.vue': '四角色共用的 AI 助手壳，能力矩阵在 config/aiCapabilities（D-02）',
}

/**
 * `views/enterprise/` 下不是「页面」的文件：它们不承担路由，自然也不需要出口。
 */
const NON_PAGE_FILES: Record<string, string> = {
  'CarbonReportForm.vue':
    '报表单弹窗子组件（D-15-13 第一步从 CarbonUpload 拆出），由列表页以 <CarbonReportForm> 挂载，不是路由页面',
}

/**
 * 判据 6 的「或」分支：三项出口信号（`router.push` / `router-link` / `:actions=`）
 * 皆为 0，但本页内动作已充分完成任务的页面。
 *
 * D-16-07 的原话：判据是「用户能否在本页完成任务」，不是「是否存在跨页链接」。
 * 下列页面用零跨页跳转换来的是「不把用户从任务流里踢走」，这是设计，不是遗漏。
 * 每条都必须写清理由与证据动作——「无理由豁免」在这张表里是不可接受的。
 *
 * 注意 `TradingMarket.vue` **不在**本表：它的 `PageHeader :actions` 已是第三种出口信号，
 * 三项非全 0 就无需豁免。D-16-07 对它「本页内动作充分」的复核结论记在 SUMMARY 的盘点表里，
 * 不占用豁免额度——豁免表只装真正三项皆 0 的页面，否则它就成了橡皮图章。
 *
 * `CarbonCoin.vue` 也已移出本表：流水表新增「关联单据」列，`<router-link>` 指向
 * 报告详情 / 成交详情（`link` 信号非 0），按同一判据不再需要豁免。
 */
const EXEMPT: Record<string, string> = {
  'TradingP2P.vue':
    '三项出口皆 0，但本页即 P2P 任务终点：发单/确认成交/撤销/查询共 6 处 @click 就地完成，对手方与成交状态都在本页表格内呈现（D-16-07）',
  'UserProfile.vue':
    '三项出口皆 0，但本页即个人中心任务终点：改资料/改密码/生成与吊销签名密钥共 5 处 @click 就地完成，任务在此闭环（D-16-07）',
}

/** 统计三种「指向下一步」的信号 */
function countExits(source: string): { push: number; link: number; actions: number } {
  return {
    push: (source.match(/router\.push\s*\(/g) ?? []).length,
    link: (source.match(/<router-link\b/g) ?? []).length,
    actions: (source.match(/:actions\s*=/g) ?? []).length,
  }
}

/** 本页内动作（用于豁免理由的证据，不参与判定） */
function countInPageActions(source: string): number {
  return (source.match(/@click\s*=/g) ?? []).length
}

const enterpriseDir = join(root, 'src/views/enterprise')
const enterpriseFiles = existsSync(enterpriseDir)
  ? readdirSync(enterpriseDir).filter((f) => f.endsWith('.vue')).sort()
  : []

describe('企业端路由形态', () => {
  it('断言 A：enterprise/ 前缀下共 18 个 path 块，其中 16 条带 component、2 条纯 redirect', () => {
    const occurrences = routerSource.split(ENTERPRISE_PREFIX).length - 1
    expect(occurrences).toBe(18)

    // 逐条列出，这样新增/删除一条路由时失败信息会直接点名
    expect(ALL_ENTERPRISE_PATHS).toHaveLength(18)
    expect(COMPONENT_ROUTES).toHaveLength(16)
    expect(REDIRECT_ROUTES).toHaveLength(2)

    for (const path of ALL_ENTERPRISE_PATHS) {
      expect(routeBlock(path), `路由块缺失：${path}`).not.toBe('')
    }
  })

  it('断言 A2：每条带 component 的路由确实有 component，每条 redirect 确实没有', () => {
    for (const path of COMPONENT_ROUTES) {
      const code = stripCommentLines(routeBlock(path))
      expect(code, `${path} 应带 component`).toMatch(/\bcomponent:/)
      expect(code, `${path} 应有 import(`).toContain('import(')
    }
    for (const path of REDIRECT_ROUTES) {
      const code = stripCommentLines(routeBlock(path))
      expect(code, `${path} 不该有 component`).not.toMatch(/\bcomponent:/)
    }
  })

  it('断言 B：除 blockchain/browser 外，每条企业路由的 roles 都只含 ROLE.ENTERPRISE', () => {
    for (const path of COMPONENT_ROUTES) {
      if (path in NON_ENTERPRISE_ROLE_ROUTES) continue
      const rolesMatch = /roles:\s*\[([^\]]*)\]/.exec(stripCommentLines(routeBlock(path)))
      expect(rolesMatch, `${path} 缺少 meta.roles`).not.toBeNull()
      const roles = rolesMatch![1]
        .split(',')
        .map((item) => item.trim())
        .filter(Boolean)
      expect(roles, `${path} 的 roles 应只含 ROLE.ENTERPRISE`).toEqual(['ROLE.ENTERPRISE'])
    }
  })

  it('断言 C：blockchain/browser 指向 views/admin/ChainData.vue，roles 为 ADMIN + THIRD_PARTY，路径前缀仍是 enterprise/', () => {
    const block = routeBlock('enterprise/blockchain/browser')
    const code = stripCommentLines(block)

    // 组件归属：文件在 admin 目录
    expect(code).toContain(NON_ENTERPRISE_ROLE_ROUTES['enterprise/blockchain/browser'].component)
    // roles 逐字锁死（不得被放宽成 ENTERPRISE —— T-16-16）
    expect(code).toContain('roles: [ROLE.ADMIN, ROLE.THIRD_PARTY]')
    // 路径前缀是显式保留的历史包袱，这里断言它「确实是 enterprise/」
    // —— 若有人改了路径，本行会失败，提醒他那 6 处 e2e 硬编码要一起改
    expect(routerSource).toContain("path: 'enterprise/blockchain/browser'")
    // name 不得改名（否则 router.push({ name: 'EnterpriseBlockchain' }) 失效）
    expect(code).toContain("name: 'EnterpriseBlockchain'")
    // 企业端目录里不该再有这个文件
    expect(existsSync(join(enterpriseDir, 'Blockchain.vue'))).toBe(false)
    expect(existsSync(join(root, 'src/views/admin/ChainData.vue'))).toBe(true)
    // 旧的两个页面文件不得复活（合并后只允许一个组件）
    expect(existsSync(join(root, 'src/views/admin/Blockchain.vue'))).toBe(false)
    expect(existsSync(join(root, 'src/views/admin/ChainOps.vue'))).toBe(false)
  })

  it('断言 D：market-prediction 是纯 redirect（无 name / component / meta）到交易页', () => {
    const block = routeBlock('enterprise/market-prediction')
    const code = stripCommentLines(block)

    // 定界有效：片段只描述这一条
    expect((block.match(/path:/g) ?? []).length).toBe(1)
    expect(code).toContain("redirect: '/enterprise/trading/market'")
    expect(code).not.toMatch(/\bname:\s*'/)
    expect(code).not.toMatch(/\bcomponent:/)
    expect(code).not.toMatch(/\bmeta:\s*\{/)
    expect(code).not.toContain('import(')

    // 页面与它的单向测试必须真的从磁盘上消失
    expect(existsSync(join(enterpriseDir, 'MarketPrediction.vue'))).toBe(false)
    expect(existsSync(join(root, 'src/views/__tests__/MarketPrediction.test.ts'))).toBe(false)
    // 幽灵 name 不得残留（router.push({ name: 'EnterpriseMarketPrediction' }) 会编译通过）
    expect(routerSource).not.toContain('EnterpriseMarketPrediction')
    expect(routerSource).not.toContain('enterprise/MarketPrediction.vue')
  })

  it('断言 D2：carbon-formula 仍为纯 redirect（既有保护的回归）', () => {
    const code = stripCommentLines(routeBlock('enterprise/carbon-formula'))
    expect(code).toContain("redirect: '/enterprise/carbon/upload'")
    expect(code).not.toMatch(/\bname:\s*'/)
    expect(code).not.toMatch(/\bcomponent:/)
    expect(code).not.toMatch(/\bmeta:\s*\{/)
  })
})

describe('企业端目录与路由一一对应', () => {
  it('views/enterprise/ 下每个页面文件都被至少一条路由引用（无孤儿页面）', () => {
    const orphans = enterpriseFiles.filter(
      (file) => !(file in NON_PAGE_FILES) && !routerSource.includes(`../views/enterprise/${file}`),
    )
    expect(orphans, `孤儿页面（没有任何路由引用）：${orphans.join(', ')}`).toEqual([])
  })

  it('每条企业路由的组件都在该目录，或在 EXTERNAL_COMPONENTS 里写明理由', () => {
    const outside = COMPONENT_ROUTES.map((path) => stripCommentLines(routeBlock(path)))
      .map((code) => /import\('\.\.\/([^']+)'\)/.exec(code)?.[1])
      .filter((p): p is string => typeof p === 'string' && !p.startsWith('views/enterprise/'))

    expect(outside.length, '应只有两条企业前缀路由指向目录外').toBe(2)
    for (const component of outside) {
      expect(EXTERNAL_COMPONENTS, `目录外组件未登记理由：${component}`).toHaveProperty(component)
    }
  })

  it('NON_PAGE_FILES 里每个登记项确实存在于目录中（防登记表变成垃圾桶）', () => {
    for (const file of Object.keys(NON_PAGE_FILES)) {
      expect(enterpriseFiles, `${file} 已不存在，清理登记表`).toContain(file)
    }
  })
})

describe('企业端页面出口盘点（判据 6 / D-16-07）', () => {
  it('每个页面至少命中一种出口，或以「本页可完成任务」被显式豁免并写明理由', () => {
    const pageFiles = enterpriseFiles.filter((file) => !(file in NON_PAGE_FILES))
    const violations: string[] = []

    for (const file of pageFiles) {
      const source = readFileSync(join(enterpriseDir, file), 'utf8')
      const { push, link, actions } = countExits(source)
      const hasExit = push > 0 || link > 0 || actions > 0

      if (!hasExit && !(file in EXEMPT)) {
        violations.push(`${file}（push=${push} link=${link} actions=${actions}）`)
      }
      if (hasExit && file in EXEMPT) {
        // 豁免表与实测不符时也要报：说明页面结构变了，登记表已过期
        violations.push(`${file} 已有出口却仍在豁免表中，请清理豁免表`)
      }
    }

    expect(violations, `未登记的无出口页面：${violations.join('; ')}`).toEqual([])
  })

  it('豁免表里每条理由都不是空话（长度 + 提到具体动作或决策号）', () => {
    for (const [file, reason] of Object.entries(EXEMPT)) {
      expect(enterpriseFiles, `豁免了不存在的页面：${file}`).toContain(file)
      expect(reason.length, `${file} 的豁免理由过短`).toBeGreaterThan(30)
      expect(reason, `${file} 的豁免理由需引用 D-16-07 或具体动作`).toMatch(/D-16-07|@click|就地/)
    }
  })

  it('豁免页面的本页动作确实充分（@click ≥ 3，把「本页可完成任务」变成可核对的数字）', () => {
    for (const file of Object.keys(EXEMPT)) {
      const source = readFileSync(join(enterpriseDir, file), 'utf8')
      const inPage = countInPageActions(source)
      expect(inPage, `${file} 本页动作不足（${inPage}），不该被豁免`).toBeGreaterThanOrEqual(3)
    }
  })

  it('目录内 .vue 文件数 = 15（原 17 个，Blockchain 与 MarketPrediction 已移出/删除）', () => {
    // 17 → 15：Blockchain.vue 移到 admin、MarketPrediction.vue 物理删除
    expect(enterpriseFiles).toHaveLength(15)
    // 其中 1 个是弹窗子组件（CarbonReportForm），14 个是路由可达页面
    expect(enterpriseFiles.filter((file) => !(file in NON_PAGE_FILES))).toHaveLength(14)
  })
})