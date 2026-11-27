export const ROLE = {
  ENTERPRISE: 'ENTERPRISE',
  REVIEWER: 'REVIEWER',
  THIRD_PARTY: 'THIRD_PARTY',
  ADMIN: 'ADMIN',
} as const
export type RoleType = (typeof ROLE)[keyof typeof ROLE]

export const ROLE_LABEL: Record<RoleType, string> = {
  [ROLE.ENTERPRISE]: 'menu.enterprise',  [ROLE.REVIEWER]: 'menu.reviewer',
  [ROLE.THIRD_PARTY]: 'menu.thirdParty',
  [ROLE.ADMIN]: 'menu.admin',
}

/**
 * 角色落地页（D-16-01）。
 *
 * 企业端从「填报页」改为「工作台」：登录后第一屏要回答「今天该做什么」，
 * 而不是直接把用户丢进一张填报表单——用户还没想好要填哪一期，先看到
 * 本期排放/待办/碳资产才知道自己该不该动手。
 *
 * 注意：本行与 `views/Login.vue` 的兜底字符串必须一致；两者不同步时，
 * 登录后会出现「偶发落到填报页」的间歇性 bug（`appStore.homePath` 为假值时
 * 才走兜底，因此本地可能测不出来）。
 */
export const ROLE_HOME: Record<RoleType, string> = {
  [ROLE.ENTERPRISE]: '/enterprise/company/dashboard',
  [ROLE.REVIEWER]: '/auditor/audit/list',
  [ROLE.THIRD_PARTY]: '/third-party/monitor',
  [ROLE.ADMIN]: '/admin/system/users',
}

/**
 * 顶栏系统名（i18n key），按角色区分。
 *
 * 为什么不能全角色共用一个名字：企业是被监管方，顶栏写「碳资产监管后台」
 * 属于角色错位——企业登录后看到自己在「监管后台」里，信息架构就是错的。
 * 这里给每个角色一个与其身份相符的名字，与 `ROLE_LABEL` 一一对应。
 */
export const SYSTEM_TITLE: Record<RoleType, string> = {
  [ROLE.ENTERPRISE]: 'layout.titleEnterprise',
  [ROLE.REVIEWER]: 'layout.titleReviewer',
  [ROLE.THIRD_PARTY]: 'layout.titleThirdParty',
  [ROLE.ADMIN]: 'layout.title',
}

/** 顶栏副标题（i18n key），与 `SYSTEM_TITLE` 同源按角色取用。 */
export const SYSTEM_DESC: Record<RoleType, string> = {
  [ROLE.ENTERPRISE]: 'layout.systemDescEnterprise',
  [ROLE.REVIEWER]: 'layout.systemDescReviewer',
  [ROLE.THIRD_PARTY]: 'layout.systemDescThirdParty',
  [ROLE.ADMIN]: 'layout.systemDesc',
}

export interface MenuItem {
  label: string
  path?: string
  children?: MenuItem[]
  /**
   * 分组覆盖的路由前缀（仅分组项使用）。
   *
   * 为什么需要它：`/enterprise/trading/orders/42` 这类**参数详情路由**没有对应的菜单叶子
   * ——叶子是 `/enterprise/orders/manage`，前缀对不上。若不额外声明，用户在详情页会看到
   * 二级导航消失（深链分享后整页没有导航）。因此分组的覆盖范围由菜单树自己声明，
   * `RAIL_BY_ROLE` 的 `match[]` 只是它的投影（门禁断言两者集合相等，防漂移）。
   */
  match?: string[]
}

/**
 * 72px 图标栏条目（对照 pen 设计稿 Rail：64×56，图标 18px + 短标签 9.5px）。
 *
 * 设计约束（这条曾经把导航做塌过，别退化）：
 *   - `rail` 条目必须同时具备 `icon` 与 `railLabel`，否则图标栏会渲染成空白方块；
 *   - `label` 是完整菜单名，同时作为 aria-label —— e2e 的 menuitem 可访问名依赖它；
 *   - 带 `children` 的分组只落一个图标入口，其余叶子由顶栏的分组二级导航进入
 *     （`groupChildrenFor` + `.sub-nav`）。因此图标栏条目数收敛为 6 个高频入口，
 *     而不是叶子路由的数量——后者会让图标栏重新变成一条竖向菜单。
 */
/**
 * 图标栏可用的 Element Plus 图标名（单一真相源）。
 *
 * 为什么要把它变成联合类型：`layout/index.vue` 的 `RAIL_ICONS` 是一张手工注册表，
 * 图标名写错时模板的 `v-if="railIcon(item)"` 只会**静默**渲染成空白方块 ——
 * 没有报错、没有警告，线上才发现。收窄成联合类型后，写错名在 `vue-tsc --noEmit`
 * 阶段就红；同时 `Record<RailIconName, Component>` 也保证注册表不漏项。
 *
 * 新增图标时：先加到这里，再在 `layout/index.vue` 的 `RAIL_ICONS` 里注册组件。
 */
export type RailIconName =
  | 'Aim'
  | 'Coin'
  | 'Cpu'
  | 'DataAnalysis'
  | 'DataBoard'
  | 'Document'
  | 'Files'
  | 'Histogram'
  | 'Key'
  | 'Link'
  | 'Medal'
  | 'Monitor'
  | 'Search'
  | 'Setting'
  | 'Stamp'
  | 'Switch'
  | 'Tickets'
  | 'TrendCharts'
  | 'User'
  | 'Wallet'

export interface RailItem {
  /** 完整菜单名 i18n 键（aria-label 与悬浮提示用） */
  label: string
  /** 图标栏短标签 i18n 键（9.5px，2~3 字） */
  railLabel: string
  /** 点击后进入的路由（分组的首叶子） */
  path: string
  /** Element Plus 图标组件名，由 layout 的图标注册表解析 */
  icon: RailIconName
  /** 该入口覆盖的叶子路由，用于高亮判定（分组入口需要覆盖所有子页） */
  match: string[]
}

/**
 * 企业端菜单（D-16-04：四个业务组 + 一个顶层工作台叶子）。
 *
 * 度量口径（门禁 `src/config/__tests__/menu-ia.test.ts` 同样以此为准）：
 *   菜单项数 = 可点击的叶子目的地数量（不含分组标题、不含路由参数页）；
 *   分组数   = `children` 非空的顶层项数。
 * 当前 4 组 / 5 个顶层项 / 13 个叶子。
 *
 * 四个分组已经承担分组导航，再叠一层顶栏页签就是两套并行的一级导航
 * （「无多余内容」要清掉的正是这个）。**四个角色共用这一模型**：叶子上不再有
 * `tab` 字段，顶栏只渲染「当前分组内的二级导航」（`.sub-nav`），不渲染一级页签。
 *
 * 历史：审核/监管/管理员三端曾给每个叶子声明 `tab`，于是顶栏渲染 6~7 个页签——
 * 与左侧图标栏一一重复，且在 1280px 下溢出裁切（leftScroll 885 > client 835），
 * 选中态出现「页签下划线 + 二级导航下划线」双高亮。三端于导航对齐时一并摘除。
 */
export const MENU_BY_ROLE: Record<RoleType, MenuItem[]> = {
  [ROLE.ENTERPRISE]: [
    // 工作台是顶层叶子而非分组：它是登录落地页，任何分组归类都会让它多一次点击。
    { label: 'menu.workbench', path: '/enterprise/company/dashboard' },
    {
      label: 'menu.groupCarbon',
      // match 是「超出叶子集合」的前缀：报告详情 `/enterprise/carbon/reports/:id` 不是菜单叶子。
      match: ['/enterprise/carbon/reports'],
      children: [
        { label: 'menu.carbonAccounting', path: '/enterprise/carbon/upload' },
        { label: 'menu.carbonNeutralProject', path: '/enterprise/carbon-neutral/projects' },
        { label: 'menu.emissionData', path: '/enterprise/emission/data' },
      ],
    },
    {
      label: 'menu.groupTrade',
      // 交易详情 `/enterprise/trading/orders/:id` 同理：列表页在「我的订单」，详情页不在菜单里。
      match: ['/enterprise/trading/orders'],
      children: [
        { label: 'menu.doubleAuction', path: '/enterprise/trading/market' },
        { label: 'menu.p2pTrading', path: '/enterprise/trading/p2p' },
        { label: 'menu.p2pOrderManage', path: '/enterprise/orders/manage' },
      ],
    },
    {
      label: 'menu.groupAsset',
      children: [
        { label: 'menu.carbonCoinAccount', path: '/enterprise/carbon-coin/account' },
        { label: 'menu.creditScore', path: '/enterprise/credit/score' },
      ],
    },
    {
      label: 'menu.groupMine',
      children: [
        { label: 'menu.enterpriseInfo', path: '/enterprise/info' },
        { label: 'menu.personalCenter', path: '/enterprise/user/profile' },
        { label: 'menu.aiAssistant', path: '/enterprise/ai-assistant' },
        { label: 'menu.searchCenter', path: '/search' },
      ],
    },
    // 已摘除的旧条目与原因（改回任何一条都会让分组重新变得冗余）：
    //   menu.dataVisualization —— 工作台取代「数据可视化」，同一 path 已由 menu.workbench 承担；
    //   menu.carbonTrading / menu.companyInfo —— 容器名被新的四组取代；
    //   menu.aiPrediction —— 容器只剩一个叶子，容器本身没有信息量；
    //   menu.marketPrediction —— 页面在 16-03 并入交易页，此处先摘掉入口，16-03 完成后本页退场。
    // 15-05 / D-15-13：「碳核算公式」菜单项已删除，计算器的能力并入填报弹窗的「精确核算」折叠组
    // ——企业端只保留一条录入路径。路由重定向仍保留，历史收藏不会 404。
  ],
  [ROLE.REVIEWER]: [
    {
      label: 'menu.auditMaterial',
      children: [
        { label: 'menu.carbonEmissionData', path: '/auditor/audit/list' },
        { label: 'menu.reviewHistory', path: '/auditor/review/history' },
      ],
    },
    { label: 'menu.projectReview', path: '/auditor/project/review' },
    { label: 'menu.tradeAudit', path: '/auditor/trade/audit' },
    { label: 'menu.certificationManage', path: '/auditor/verify/list' },
    { label: 'menu.aiAssistant', path: '/auditor/ai-assistant' },
    { label: 'menu.searchCenter', path: '/search' },
  ],
  [ROLE.THIRD_PARTY]: [
    { label: 'menu.monitoringCenter', path: '/third-party/monitor' },
    { label: 'menu.blockchain', path: '/enterprise/blockchain/browser' },
    { label: 'menu.aiAssistant', path: '/third-party/ai-assistant' },
    { label: 'menu.searchCenter', path: '/search' },
  ],
  [ROLE.ADMIN]: [
    {
      label: 'menu.systemManage',
      children: [
        { label: 'menu.userManage', path: '/admin/system/users' },
        { label: 'menu.carbonManage', path: '/admin/system/carbon' },
        { label: 'menu.systemConfig', path: '/admin/system/config' },
        // 信誉管理：管理员侧唯一的加分/重评级入口，归入「系统管理」分组。
        { label: 'menu.creditManage', path: '/admin/credit/manage' },
      ],
    },
    { label: 'menu.dataManage', path: '/admin/data/statistics' },
    { label: 'menu.auctionMatching', path: '/admin/trading/matching' },
    // 成交审核的管理员兜底入口：审核员是主审，管理员只在卡单时补救。
    // 与审核员端指向同一组件，路由允许 REVIEWER|ADMIN（与后端授权一致）。
    { label: 'menu.tradeAudit', path: '/auditor/trade/audit' },
    { label: 'menu.chainOps', path: '/admin/blockchain' },
    // 区块浏览器（区块列表 / 块内交易 / MSP / 背书节点）——与「链上管理」是两个页面，
    // 因此沿用 menu.blockchain 而非 menu.chainOps，避免同一 label 在菜单里出现两次。
    { label: 'menu.blockchain', path: '/enterprise/blockchain/browser' },
    // 上链补救统一由审核员端「上链补救」承担，管理员端不再保留功能重复的「认证列表」入口。
    { label: 'menu.certificateManage', path: '/admin/certificates' },
    { label: 'menu.aiAssistant', path: '/admin/ai-assistant' },
    { label: 'menu.searchCenter', path: '/search' },
  ],
}

/**
 * 取某角色下「路径所属分组」的全部子项。
 *
 * 这是折叠态可达性的唯一依据：图标栏只有 6 个入口，分组的其余叶子必须靠
 * 顶栏二级导航进入。分组归属的唯一真相源是文本菜单树（`MENU_BY_ROLE`），
 * **不读 `RAIL_BY_ROLE`**——rail 只是菜单树的投影，反向依赖会让两处各自漂移。
 *
 * 匹配规则：子项 `path` 精确相等，或 `path` 以「子项 path + '/'」开头
 * （报告详情 `/enterprise/carbon/reports/7`、交易详情 `/enterprise/trading/orders/42`
 * 这类参数路由靠前缀命中）。
 *
 * @returns 命中分组的 `children`；未命中（或在顶层叶子上）返回空数组，不抛异常。
 */
export function groupChildrenFor(role: RoleType, path: string): MenuItem[] {
  const rows = MENU_BY_ROLE[role] || []
  for (const item of rows) {
    if (!item.children?.length) continue
    const hit = item.children.some(
      (child) => child.path === path || (path && path.startsWith(child.path + '/')),
    )
    // `match[]` 声明的是「没有叶子对应的路由」（详情页等）；两处命中任一即归属该组。
    const prefixed = (item.match ?? []).some(
      (prefix) => path === prefix || path.startsWith(prefix + '/'),
    )
    if (hit || prefixed) return item.children
  }
  return []
}

/**
 * 图标栏条目表：与 MENU_BY_ROLE 的叶子路由一一对应，但按 pen 稿收敛为图标入口。
 * 条目数（企业 6 / 审核 6 / 监管 4 / 管理 9）即设计稿的图标栏规模。
 * 企业端 6 项是 D-16-04 的决策：13 个叶子靠分组二级导航补足可达性，
 * 不要为了「少一次点击」把叶子塞回图标栏。
 */
export const RAIL_BY_ROLE: Record<RoleType, RailItem[]> = {
  [ROLE.ENTERPRISE]: [
    { label: 'menu.workbench', railLabel: 'menu.railWorkbench', path: '/enterprise/company/dashboard', icon: 'DataBoard', match: ['/enterprise/company/dashboard'] },
    // match[] 必须带参数路由的前缀（reports / trading/orders），否则详情页高亮凭空消失。
    { label: 'menu.groupCarbon', railLabel: 'menu.railCarbon', path: '/enterprise/carbon/upload', icon: 'DataAnalysis', match: ['/enterprise/carbon/upload', '/enterprise/carbon/reports', '/enterprise/carbon-neutral/projects', '/enterprise/emission/data'] },
    { label: 'menu.groupTrade', railLabel: 'menu.railTrade', path: '/enterprise/trading/market', icon: 'Coin', match: ['/enterprise/trading/market', '/enterprise/trading/p2p', '/enterprise/trading/orders', '/enterprise/orders/manage'] },
    { label: 'menu.groupAsset', railLabel: 'menu.railAsset', path: '/enterprise/carbon-coin/account', icon: 'Wallet', match: ['/enterprise/carbon-coin/account', '/enterprise/credit/score'] },
    { label: 'menu.groupMine', railLabel: 'menu.railMine', path: '/enterprise/info', icon: 'User', match: ['/enterprise/info', '/enterprise/user/profile', '/search'] },
    // 单一 AI 入口：市场预测已并入交易页（D-16-04），railAI 随之一并消失，只剩这一枚 Cpu 图标。
    { label: 'menu.aiAssistant', railLabel: 'menu.railAiAssistant', path: '/enterprise/ai-assistant', icon: 'Cpu', match: ['/enterprise/ai-assistant'] },
  ],
  [ROLE.REVIEWER]: [
    { label: 'menu.auditMaterial', railLabel: 'menu.railAudit', path: '/auditor/audit/list', icon: 'Document', match: ['/auditor/audit/list', '/auditor/review/history'] },
    { label: 'menu.projectReview', railLabel: 'menu.railProject', path: '/auditor/project/review', icon: 'Stamp', match: ['/auditor/project/review'] },
    { label: 'menu.tradeAudit', railLabel: 'menu.railTradeAudit', path: '/auditor/trade/audit', icon: 'Wallet', match: ['/auditor/trade/audit'] },
    { label: 'menu.certificationManage', railLabel: 'menu.railCert', path: '/auditor/verify/list', icon: 'Key', match: ['/auditor/verify/list'] },
    { label: 'menu.aiAssistant', railLabel: 'menu.railAiAssistant', path: '/auditor/ai-assistant', icon: 'Cpu', match: ['/auditor/ai-assistant'] },
    { label: 'menu.searchCenter', railLabel: 'menu.railSearch', path: '/search', icon: 'Search', match: ['/search'] },
  ],
  [ROLE.THIRD_PARTY]: [
    { label: 'menu.monitoringCenter', railLabel: 'menu.railMonitor', path: '/third-party/monitor', icon: 'Monitor', match: ['/third-party/monitor'] },
    { label: 'menu.blockchain', railLabel: 'menu.railChain', path: '/enterprise/blockchain/browser', icon: 'Link', match: ['/enterprise/blockchain/browser'] },
    { label: 'menu.aiAssistant', railLabel: 'menu.railAiAssistant', path: '/third-party/ai-assistant', icon: 'Cpu', match: ['/third-party/ai-assistant'] },
    { label: 'menu.searchCenter', railLabel: 'menu.railSearch', path: '/search', icon: 'Search', match: ['/search'] },
  ],
  [ROLE.ADMIN]: [
    { label: 'menu.systemManage', railLabel: 'menu.railSystem', path: '/admin/system/users', icon: 'Setting', match: ['/admin/system/users', '/admin/system/carbon', '/admin/system/config', '/admin/credit/manage'] },
    { label: 'menu.dataManage', railLabel: 'menu.railData', path: '/admin/data/statistics', icon: 'DataBoard', match: ['/admin/data/statistics'] },
    { label: 'menu.auctionMatching', railLabel: 'menu.railMatching', path: '/admin/trading/matching', icon: 'Histogram', match: ['/admin/trading/matching'] },
    // 成交审核的管理员兜底入口（审核员是主审）。此前它只是菜单里的顶层叶子、
    // 没有任何图标入口——顶栏页签只跳到「交易市场」首叶，到不了这里。
    // 导航对齐删掉页签后，这里必须自带入口，否则页面只能靠 URL 直达。
    { label: 'menu.tradeAudit', railLabel: 'menu.railTradeAudit', path: '/auditor/trade/audit', icon: 'Wallet', match: ['/auditor/trade/audit'] },
    { label: 'menu.chainOps', railLabel: 'menu.railChainOps', path: '/admin/blockchain', icon: 'Link', match: ['/admin/blockchain'] },
    { label: 'menu.blockchain', railLabel: 'menu.railChain', path: '/enterprise/blockchain/browser', icon: 'Link', match: ['/enterprise/blockchain/browser'] },
    { label: 'menu.certificateManage', railLabel: 'menu.railCertAdmin', path: '/admin/certificates', icon: 'Files', match: ['/admin/certificates'] },
    { label: 'menu.aiAssistant', railLabel: 'menu.railAiAssistant', path: '/admin/ai-assistant', icon: 'Cpu', match: ['/admin/ai-assistant'] },
    { label: 'menu.searchCenter', railLabel: 'menu.railSearch', path: '/search', icon: 'Search', match: ['/search'] },
  ],
}