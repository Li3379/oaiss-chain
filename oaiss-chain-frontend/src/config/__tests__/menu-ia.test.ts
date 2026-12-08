/**
 * 企业端信息架构门禁（IA gate）。
 *
 * ========================= 度量口径（唯一解释） =========================
 * 菜单项数 = 可点击的叶子目的地数量（不含分组标题、不含路由参数页）。
 * 度量对象 = `MENU_BY_ROLE[ENTERPRISE]`（`src/config/menu.ts`）。
 * 分组数   = `children` 非空的顶层项数。
 * ======================================================================
 *
 * 为什么这是一个门禁而不是一组「数据长什么样」的快照：
 *   1) 菜单是导航提示、不是授权。一个指向企业无权路由的菜单项会让用户反复撞
 *      403/回跳，而单测、类型检查都发现不了（roles 只是字符串数组）。
 *      本文件解析 `router/index.ts` 源码，逐条断言「菜单 path 存在 且 roles 含
 *      ROLE.ENTERPRISE」——把「菜单/权限漂移」变成一条会红的断言（T-16-06）。
 *   2) 图标栏从 12 项收敛到 6 项后，13 个叶子必须仍能全部到达。可达性由
 *      「叶子 = 工作台 ∪ 四组 children」的结构等式证明，不靠口头承诺（T-16-07）。
 *   3) e2e 的 rail 计数与菜单数据是两份手抄的数字，历来靠人记得同步。
 *      本文件解析 smoke spec 源码，漏改即红（T-16-09）。
 *
 * 解析路由的范式沿用 `src/layout/__tests__/menu-tabs.test.ts`：readFileSync + 正则，
 * 不 import 路由表——import 会触发所有视图的动态 import，把一个纯结构门禁变成
 * 需要完整组件环境的集成测试。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { MENU_BY_ROLE, RAIL_BY_ROLE, ROLE, groupChildrenFor, type MenuItem } from '../menu'
import zhCN from '../../i18n/locales/zh-CN'
import enUS from '../../i18n/locales/en-US'

const root = process.cwd()

function readSource(rel: string): string {
  return readFileSync(join(root, rel), 'utf8')
}

const enterpriseMenu: MenuItem[] = MENU_BY_ROLE[ROLE.ENTERPRISE]
const enterpriseRail = RAIL_BY_ROLE[ROLE.ENTERPRISE]

/** 顶层分组（children 非空） */
const groups: MenuItem[] = enterpriseMenu.filter((item) => (item.children?.length ?? 0) > 0)

/** 可点击叶子：无 children 的顶层项 + 所有分组的 children（与口径定义严格一致） */
const leafItems: MenuItem[] = enterpriseMenu.flatMap((item) =>
  item.children?.length ? item.children : item.path ? [item] : [],
)
const leafPaths: string[] = leafItems.map((item) => item.path as string)

/**
 * 解析 `layout/index.vue` 里的 `SECTION_ICONS`：label key → 图标组件名。
 *
 * 解析到 `const SECTION_ICONS` 之后第一个 `}` 为止——表里只有单行字面量，
 * 不存在嵌套对象，这个右边界是稳定的。两条图标门禁共用它，避免各写一份切片逻辑
 * 后两处对「哪些键算注册过」给出不同答案（那正是本缺陷被漏掉的原因之一）。
 */
function sectionIconsOf(layoutSrc: string): Record<string, string> {
  const start = layoutSrc.indexOf('const SECTION_ICONS')
  const sectionBlock = layoutSrc.slice(start, layoutSrc.indexOf('}', start))
  const sectionIcons: Record<string, string> = {}
  for (const m of sectionBlock.matchAll(/'([\w.]+)':\s*(\w+)/g)) sectionIcons[m[1]] = m[2]
  return sectionIcons
}

/** 递归收集菜单树里出现的所有 label key（用于「旧项已退场」断言） */
function collectLabels(items: MenuItem[]): string[] {
  return items.flatMap((item) => [
    item.label,
    ...(item.children?.length ? collectLabels(item.children) : []),
  ])
}
const allMenuLabels: string[] = collectLabels(enterpriseMenu)

/**
 * 从 router 源码里取某条 path 的路由块文本。
 *
 * path 写法有两种：顶层路由带前导 `/`，`children` 内的相对路由不带。菜单里存的是
 * 绝对路径，因此两种写法都要试。
 *
 * 路由块的右边界取「下一条 `path: '`」而不是固定 500 字符——`enterprise/carbon-formula`
 * 这类纯重定向路由没有 meta，固定窗口会把下一条路由的 roles 误读成自己的。
 */
function routeBlockFor(menuPath: string): string | null {
  const src = readSource('src/router/index.ts')
  const bare = menuPath.startsWith('/') ? menuPath.slice(1) : menuPath
  const needles = [`path: '${menuPath}'`, `path: '${bare}'`]
  for (const needle of needles) {
    const at = src.indexOf(needle)
    if (at < 0) continue
    const rest = src.slice(at + needle.length)
    const next = rest.indexOf("path: '")
    return next >= 0 ? rest.slice(0, next) : rest
  }
  return null
}

function rolesOf(menuPath: string): string[] | null {
  const block = routeBlockFor(menuPath)
  if (block === null) return null
  const m = block.match(/roles:\s*\[([^\]]*)\]/)
  if (!m) return null
  // 源码里写的是 `ROLE.ENTERPRISE`，而 ROLE.ENTERPRISE 的值是 'ENTERPRISE'。
  // 这里剥掉前缀再比较，避免门禁因为「写法不同」而误报。
  return m[1]
    .split(',')
    .map((s) => s.trim().replace(/^ROLE\./, ''))
    .filter(Boolean)
}

/** 按点号路径读 i18n 对象 */
function hasKey(bundle: Record<string, unknown>, dotted: string): boolean {
  return dotted.split('.').reduce<unknown>(
    (node, part) =>
      node && typeof node === 'object' ? (node as Record<string, unknown>)[part] : undefined,
    bundle,
  ) !== undefined
}

function valueOf(bundle: Record<string, unknown>, dotted: string): unknown {
  return dotted.split('.').reduce<unknown>(
    (node, part) =>
      node && typeof node === 'object' ? (node as Record<string, unknown>)[part] : undefined,
    bundle,
  )
}

const zh = zhCN as unknown as Record<string, unknown>
const en = enUS as unknown as Record<string, unknown>

// 旧的四组容器名与已合并页面：改回任何一条都会让分组重新变冗余。
const RETIRED_LABELS = [
  'menu.dataVisualization',
  'menu.marketPrediction',
  'menu.aiPrediction',
  'menu.carbonTrading',
  'menu.companyInfo',
  'menu.carbonNeutral',
]

describe('企业端菜单：4 组 + 首页叶子', () => {
  it('分组恰为 4 个', () => {
    expect(
      groups.map((g) => g.label),
      '企业端菜单的分组标题必须恰为四个业务组（D-16-04）',
    ).toEqual(['menu.groupCarbon', 'menu.groupTrade', 'menu.groupAsset', 'menu.groupMine'])
  })

  it('顶层项恰为 5 个：4 组 + 1 个「首页工作台」叶子', () => {
    expect(enterpriseMenu).toHaveLength(5)
    const leaves = enterpriseMenu.filter((item) => !item.children?.length)
    expect(leaves).toHaveLength(1)
    expect(leaves[0].path).toBe('/enterprise/company/dashboard')
    expect(leaves[0].label).toBe('menu.workbench')
  })

  it('可点击叶子恰为 13 个、路径互不重复，且 ≤ 14', () => {
    expect(leafPaths).toHaveLength(13)
    expect(new Set(leafPaths).size).toBe(13)
    // 判据 6 的上限就写在这里；放宽到 16 就等于放弃了这条判据。
    expect(leafPaths.length).toBeLessThanOrEqual(14)
  })

  it('四角色菜单都不再声明 tab / rail 字段（顶栏页签是第二套一级导航，属于冗余）', () => {
    // 字段本身已从 MenuItem 接口上删除，这里再对源码做一次文本门禁：
    // 重新加回任何一端的 `tab:` 都会让顶栏冒出第二套一级导航，
    // 而类型检查只在接口上拦得住——有人重新加字段就一起漂移了。
    const src = readSource('src/config/menu.ts')
    const offenders = [...src.matchAll(/^\s*(tab|rail):/gm)].map((m) => m[0].trim())
    expect(offenders, '菜单项不得声明 tab / rail；页签与分组是两套并行的一级导航').toEqual([])
  })

  it('已退场的菜单项不再残留', () => {
    const leftovers = RETIRED_LABELS.filter((label) => allMenuLabels.includes(label))
    expect(leftovers, '这些容器/页面已被四组取代，残留在菜单里会让分组重新变冗余').toEqual([])
  })
})

describe('企业端图标栏：6 项', () => {
  it('恰为 6 项，顺序为 workbench / carbon / trade / asset / mine / ai', () => {
    expect(enterpriseRail).toHaveLength(6)
    expect(enterpriseRail.map((item) => item.path)).toEqual([
      '/enterprise/company/dashboard',
      '/enterprise/carbon/upload',
      '/enterprise/trading/market',
      '/enterprise/carbon-coin/account',
      '/enterprise/info',
      '/enterprise/ai-assistant',
    ])
  })

  it('两个 AI 入口已合并：只剩一个 Cpu 图标入口', () => {
    const aiEntries = enterpriseRail.filter((item) =>
      ['menu.aiAssistant', 'menu.aiPrediction', 'menu.marketPrediction'].includes(item.label),
    )
    expect(aiEntries).toHaveLength(1)
    expect(aiEntries[0].label).toBe('menu.aiAssistant')
  })

  it('每个图标入口的 path 都是一个真实叶子目的地', () => {
    const strays = enterpriseRail.filter((item) => !leafPaths.includes(item.path)).map((i) => i.path)
    expect(strays, '图标入口必须落在菜单叶子上，否则点进去没有任何菜单项是选中的').toEqual([])
  })

  it('每个图标入口的 match[] 恰好等于「分组子项 + 分组声明的参数前缀」（无漏、无冗余）', () => {
    // 「AI 智囊」在文字菜单里属于「我的」组，却有自己独立的图标入口（D-16-04 的核心收益：
    // 合并后只剩一枚 AI 图标）。这类子项的高亮由该入口的精确 path 命中承担
    // （activeRail 先查 path 相等，再查 match），因此从分组 match[] 里排除。
    const dedicatedPaths = new Set(enterpriseRail.map((item) => item.path))
    for (const rail of enterpriseRail) {
      const group = groups.find((g) => g.label === rail.label)
      const children = group?.children ?? [{ label: rail.label, path: rail.path }]
      const expected = new Set([
        ...children.map((c) => c.path as string),
        ...(group?.match ?? []),
      ])
      // 归属别的图标入口的子项从本组 match[] 里排除：`activeRail` 先按 path 精确命中，
      // 所以那些子页的高亮已经由它们自己的入口负责（D-16-04 后「我的」组里的 AI 智囊即此例）。
      // 本组自己的落点 path 必须保留，否则点进分组首页时高亮不亮。
      if (group) {
        for (const p of dedicatedPaths) {
          if (p !== rail.path) expected.delete(p)
        }
      }
      expect(
        [...rail.match].sort(),
        `图标入口 ${rail.label} 的 match[] 与菜单树不一致（子页高亮会丢或多一条死前缀）`,
      ).toEqual([...expected].sort())
    }
  })

  it('参数路由前缀已登记在 match[]（详情页高亮依赖它）', () => {
    const carbon = enterpriseRail.find((i) => i.label === 'menu.groupCarbon')
    const trade = enterpriseRail.find((i) => i.label === 'menu.groupTrade')
    expect(carbon?.match).toContain('/enterprise/carbon/reports')
    expect(trade?.match).toContain('/enterprise/trading/orders')
  })
})

describe('菜单 ↔ 路由 ↔ 角色（菜单/权限漂移门禁）', () => {
  it.each(leafPaths)('%s 在 router/index.ts 中存在且对企业开放', (path) => {
    const block = routeBlockFor(path)
    expect(block, `菜单指向的路径在路由表里找不到：${path}`).not.toBeNull()
    const roles = rolesOf(path)
    expect(roles, `路由 ${path} 缺少 meta.roles`).not.toBeNull()
    expect(roles, `菜单指向企业无权访问的路由：${path}`).toContain(ROLE.ENTERPRISE)
  })

  it('/search 由四个角色共享，企业必须在其中（不断言「只含企业」）', () => {
    const roles = rolesOf('/search')
    expect(roles).not.toBeNull()
    expect(roles).toContain(ROLE.ENTERPRISE)
    expect((roles as string[]).length).toBeGreaterThan(1)
  })

  it('每个分组的 rail 入口都在菜单分组首叶子上（点图标 = 进组）', () => {
    for (const group of groups) {
      const rail = enterpriseRail.find((item) => item.label === group.label)
      expect(rail, `分组 ${group.label} 缺少图标入口`).toBeDefined()
      expect(rail?.path).toBe(group.children?.[0].path)
    }
  })
})

describe('i18n 键完整性', () => {
  const referenced: string[] = [
    ...allMenuLabels,
    ...enterpriseRail.flatMap((item) => [item.label, item.railLabel]),
  ]
  const unique = [...new Set(referenced)]

  it.each(unique)('%s 在 zh-CN 与 en-US 都存在且非空', (key) => {
    expect(hasKey(zh, key), `zh-CN 缺少 ${key}`).toBe(true)
    expect(hasKey(en, key), `en-US 缺少 ${key}`).toBe(true)
    expect(String(valueOf(zh, key)).length).toBeGreaterThan(0)
    expect(String(valueOf(en, key)).length).toBeGreaterThan(0)
  })

  it('zh-CN 与 en-US 的键集合相同（单侧删键即红）', () => {
    const flat = (bundle: Record<string, unknown>, prefix = ''): string[] =>
      Object.entries(bundle).flatMap(([k, v]) => {
        const key = prefix ? `${prefix}.${k}` : k
        return v && typeof v === 'object' ? flat(v as Record<string, unknown>, key) : [key]
      })
    const zhKeys = new Set(flat(zh))
    const enKeys = new Set(flat(en))
    expect([...zhKeys].filter((k) => !enKeys.has(k))).toEqual([])
    expect([...enKeys].filter((k) => !zhKeys.has(k))).toEqual([])
  })
})

describe('可达性：6 个图标下 13 个叶子全部可达', () => {
  it('叶子 = 工作台 ∪ 四组 children，无重复、无遗漏', () => {
    const workbench = enterpriseMenu.filter((item) => !item.children?.length).map((i) => i.path as string)
    const grouped = groups.flatMap((group) => (group.children ?? []).map((c) => c.path as string))
    const union = [...workbench, ...grouped]
    expect(new Set(union).size).toBe(union.length)
    expect([...union].sort()).toEqual([...leafPaths].sort())
  })

  it('每个分组叶子都能在 `groupChildrenFor` 中找到自己的分组', () => {
    for (const group of groups) {
      for (const child of group.children ?? []) {
        const siblings = groupChildrenFor(ROLE.ENTERPRISE, child.path as string)
        expect(siblings, `${child.path} 的二级导航为空，折叠态下不可达`).toBe(group.children)
      }
    }
  })

  it('工作台叶子不属于任何分组（它是 rail 直达项）', () => {
    expect(groupChildrenFor(ROLE.ENTERPRISE, '/enterprise/company/dashboard')).toEqual([])
  })

  it.each([
    ['/enterprise/emission/data', 'menu.groupCarbon'],
    ['/enterprise/carbon/reports/7', 'menu.groupCarbon'],
    ['/enterprise/trading/orders/42', 'menu.groupTrade'],
    ['/enterprise/trading/p2p', 'menu.groupTrade'],
    ['/enterprise/credit/score', 'menu.groupAsset'],
    ['/search', 'menu.groupMine'],
    ['/enterprise/ai-assistant', 'menu.groupMine'],
  ])('%s 的二级导航归入 %s（参数路由靠前缀命中）', (path, groupLabel) => {
    const expected = groups.find((g) => g.label === groupLabel)?.children ?? []
    expect(groupChildrenFor(ROLE.ENTERPRISE, path)).toBe(expected)
  })

  it('未知路径返回空数组且不抛异常', () => {
    expect(() => groupChildrenFor(ROLE.ENTERPRISE, '/nope/nowhere')).not.toThrow()
    expect(groupChildrenFor(ROLE.ENTERPRISE, '/nope/nowhere')).toEqual([])
  })

  it('其他角色的图标入口同样落在真实叶子上（导航对齐后不得有孤儿入口）', () => {
    expect(RAIL_BY_ROLE[ROLE.REVIEWER]).toHaveLength(6)
    expect(RAIL_BY_ROLE[ROLE.ADMIN].length).toBeGreaterThan(0)
    for (const role of [ROLE.REVIEWER, ROLE.THIRD_PARTY, ROLE.ADMIN]) {
      const paths = new Set(
        MENU_BY_ROLE[role].flatMap((item) =>
          item.children?.length ? item.children.map((c) => c.path) : item.path ? [item.path] : [],
        ),
      )
      const strays = RAIL_BY_ROLE[role].filter((item) => !paths.has(item.path)).map((i) => i.path)
      expect(strays, `${role} 的图标入口必须落在菜单叶子上`).toEqual([])
    }
  })

  it('三端每个叶子都能在 groupChildrenFor 中找到二级导航（折叠态可达）', () => {
    for (const role of [ROLE.REVIEWER, ROLE.THIRD_PARTY, ROLE.ADMIN]) {
      const grouped = MENU_BY_ROLE[role].flatMap((item) => item.children ?? [])
      // 顶层叶子由图标栏直达；只有分组叶子依赖二级导航。
      for (const leaf of grouped) {
        const siblings = groupChildrenFor(role, leaf.path as string)
        expect(siblings.length, `${role} ${leaf.path} 的二级导航为空，折叠态下不可达`).toBeGreaterThan(0)
      }
    }
  })
})

describe('壳层二级导航已接线（不是只写在数据里）', () => {
  const layoutSrc = readSource('src/layout/index.vue')

  it('模板存在 .sub-nav 容器，且渲染条件是 groupChildren 非空', () => {
    expect(layoutSrc).toContain('class="sub-nav"')
    expect(layoutSrc).toMatch(/v-if="groupChildren\.length"/)
    expect(layoutSrc).toContain('v-for="item in groupChildren"')
  })

  it('二级导航的点击复用 onSelectMenu（不另写一套跳转实现）', () => {
    const block = layoutSrc.slice(layoutSrc.indexOf('class="sub-nav"'))
    const navBlock = block.slice(0, block.indexOf('</nav>'))
    expect(navBlock).toContain('onSelectMenu(item.path')
  })

  it('二级导航在折叠态与展开态都渲染（不按 sidebarCollapsed 分叉）', () => {
    const block = layoutSrc.slice(layoutSrc.indexOf('class="sub-nav"'))
    const navBlock = block.slice(0, block.indexOf('</nav>'))
    expect(navBlock).not.toContain('sidebarCollapsed')
  })

  it('死的 tabSubItems 计算属性已移除（留着会让人以为二级导航已实现）', () => {
    expect(layoutSrc).not.toContain('tabSubItems')
  })

  it('SECTION_ICONS 已覆盖四个分组标题与工作台叶子', () => {
    for (const label of ['menu.workbench', 'menu.groupCarbon', 'menu.groupTrade', 'menu.groupAsset', 'menu.groupMine']) {
      expect(layoutSrc, `SECTION_ICONS 缺少 ${label}，展开态会渲染成无图标的纯文字项`).toContain(`'${label}':`)
    }
  })

  it('SECTION_ICONS 不再残留已退场容器（死映射）', () => {
    for (const label of ['menu.carbonTrading', 'menu.companyInfo', 'menu.aiPrediction']) {
      expect(layoutSrc).not.toContain(`'${label}':`)
    }
  })
})

describe('图标注册表守卫（防空白方块）', () => {
  const layoutSrc = readSource('src/layout/index.vue')

  it('RAIL_ICONS 声明为 Record<RailIconName, Component>（少注册即编译失败）', () => {
    // 类型层面已由 vue-tsc 保证，这条断言是给「绕过类型」的改动上的第二道锁：
    // 若有人把 Record<RailIconName, ...> 改回 Record<string, ...>，类型守卫就静默失效，
    // 而图标写错只会渲染成空白方块——没有报错、没有警告。
    expect(layoutSrc).toContain('Record<RailIconName, Component>')
    expect(layoutSrc, 'RAIL_ICONS 退回 Record<string, ...> 会让错名图标静默变空白').not.toMatch(
      /const RAIL_ICONS: Record<string, Component>/,
    )
  })

  it('layout 从 config/menu 导入 RailIconName 类型', () => {
    expect(layoutSrc).toContain('type RailIconName')
  })

  it('每个角色的每个图标入口都有非空且已注册的图标名', () => {
    // 运行时兜底：类型只能约束「RailItem.icon 是已知名字」，
    // 约束不了「RAIL_ICONS 真的注册了它」（两者靠 Record<RailIconName, ...> 对齐）。
    // 这条断言把两者钉在一起，并覆盖全部四个角色，而非只有企业端。
    const registered = new Set(
      [...layoutSrc.matchAll(/^\s{2}([A-Z]\w+),$/gm)].map((m) => m[1]),
    )
    for (const role of Object.values(ROLE)) {
      for (const item of RAIL_BY_ROLE[role]) {
        expect(item.icon, `${role} 的 ${item.label} 缺少图标名`).toBeTruthy()
        expect(
          registered.has(item.icon),
          `${role} 的 ${item.label} 使用了未注册的图标 ${item.icon}，图标栏会渲染成空白方块`,
        ).toBe(true)
      }
    }
  })

  it('同一菜单项在展开态与图标栏使用同一枚图标', () => {
    // 两个注册表分别驱动展开态菜单（SECTION_ICONS）与 72px 图标栏（RAIL_ICONS），
    // 但同一个菜单项在两种形态下必须是同一枚图标——否则折叠/展开时图标会跳变。
    // 实测曾有两处漂移：certificationManage（Stamp vs Key）、certificateManage（Key vs Files）。
    const sectionIcons = sectionIconsOf(layoutSrc)

    const railIcons: Record<string, string> = {}
    for (const role of Object.values(ROLE)) {
      for (const item of RAIL_BY_ROLE[role]) {
        railIcons[item.label] = item.icon
      }
    }

    // 先查漏：`label in sectionIcons` 曾把未注册项从断言里过滤掉，
    // 于是「图标栏有、展开态没有」的项静默渲染成无图标文字行（菜单文字左移 26px）。
    const missing = Object.keys(railIcons).filter((label) => !(label in sectionIcons))

    const mismatched = Object.entries(railIcons)
      .filter(([label]) => label in sectionIcons)
      .filter(([label, icon]) => sectionIcons[label] !== icon)
      .map(([label, icon]) => `${label}: 展开态 ${sectionIcons[label]} vs 图标栏 ${icon}`)

    expect(missing, `展开态注册表缺项，展开菜单会渲染成无图标行：\n${missing.join('\n')}`).toEqual([])
    expect(mismatched, `同一菜单项两套图标，折叠/展开会跳变：\n${mismatched.join('\n')}`).toEqual([])
  })

  it('展开态图标注册表与菜单顶层项集合相等（少一项、多一项都会红）', () => {
    // 根因不是「漏了 4 个键」，而是这张表声明为 `Record<string, Component>`：
    // 缺键在类型层面完全合法，模板 `v-if="sectionIcon(item.label)"` 未命中即静默不渲染，
    // 菜单行失去 18px 图标 + 8px 间距、整体左移，且没有任何报错。
    // 实测 7 行空白：监管端 aiAssistant；审核端 tradeAudit / aiAssistant；
    // 管理端 auctionMatching / tradeAudit / chainOps / aiAssistant。
    //
    // 因此这里断言「集合相等」而不是「取交集」：注册表必须恰好等于四端菜单的顶层项
    // label 集合——展开态只给顶层项渲染图标（子项是纯文字），所以：
    //   少一项 → 该菜单行无图标（本缺陷）；
    //   多一项 → 死映射，改菜单名后没人清理，下一个人会以为图标还在接线。
    const sectionIcons = sectionIconsOf(layoutSrc)
    const topLevelLabels = new Set(
      Object.values(ROLE).flatMap((role) => (MENU_BY_ROLE[role] ?? []).map((item) => item.label)),
    )

    const missing = [...topLevelLabels].filter((label) => !(label in sectionIcons)).sort()
    const unused = Object.keys(sectionIcons)
      .filter((label) => !topLevelLabels.has(label))
      .sort()

    expect(missing, `SECTION_ICONS 缺少顶层项，展开态该行没有图标：\n${missing.join('\n')}`).toEqual([])
    expect(unused, `SECTION_ICONS 含菜单里不存在的死映射（子项不渲染图标）：\n${unused.join('\n')}`).toEqual([])
  })

  it('同一角色内图标不重复（语义区分度）', () => {
    // 例外：管理员端的 chainOps 与 blockchain 是同一业务概念的两个面（运维入口 vs 浏览器），
    // 允许共用 Link —— 这是刻意的视觉关联，不是撞车。
    const allowedDuplicates: Record<string, string[]> = {
      [ROLE.ADMIN]: ['Link'],
    }
    for (const role of Object.values(ROLE)) {
      const icons = RAIL_BY_ROLE[role].map((item) => item.icon)
      const allowed = new Set(allowedDuplicates[role] ?? [])
      const duplicated = icons.filter(
        (icon, index) => icons.indexOf(icon) !== index && !allowed.has(icon),
      )
      expect(
        duplicated,
        `${role} 角色内图标重复：${duplicated.join(', ')}。同一图标指向不同业务模块会削弱扫读辨识度`,
      ).toEqual([])
    }
  })
})

describe('e2e smoke 断言与菜单数据同步（T-16-09）', () => {
  const spec = readSource('tests/e2e/smoke/enterprise.smoke.spec.ts')

  it('rail 计数断言为 6', () => {
    expect(spec).toContain('expectRailCount(6)')
    expect(spec, '旧的 12 项断言必须同步改掉，否则 e2e 永远红').not.toContain('expectRailCount(12)')
  })

  it('expectSidebar 的名单恰为 6 个完整菜单名（不含叶子名）', () => {
    const at = spec.indexOf('expectSidebar([')
    expect(at, 'smoke spec 缺少 expectSidebar 断言').toBeGreaterThan(-1)
    const body = spec.slice(at + 'expectSidebar('.length)
    const listText = body.slice(0, body.indexOf('])'))
    const names = [...listText.matchAll(/'([^']+)'/g)].map((m) => m[1])
    expect(names).toEqual(['工作台', '碳排放', '碳交易', '碳资产', '我的', '智能助手'])
  })
})