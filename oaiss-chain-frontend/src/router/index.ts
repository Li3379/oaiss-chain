import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { pinia, useAppStore } from '../store'
import { ROLE } from '../config/menu'

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    redirect: () => {
      const appStore = useAppStore(pinia)
      if (appStore.loggedIn && appStore.homePath) {
        return appStore.homePath
      }
      return '/official-home'
    },
  },
  {
    path: '/official-home',
    name: 'OfficialHome',
    component: () => import('../views/OfficialHome.vue'),
    meta: { public: true, keepWhenLoggedIn: true, title: '官方网站首页' },
  },
  {
    path: '/login',
    name: 'Login',
    component: () => import('../views/Login.vue'),
    meta: { public: true, title: '登录' },
  },
  {
    path: '/',
    component: () => import('../layout/index.vue'),
    children: [
      {
        path: 'enterprise/carbon/upload',
        name: 'EnterpriseCarbonUpload',
        component: () => import('../views/enterprise/CarbonUpload.vue'),
        meta: { title: '上传审核', roles: [ROLE.ENTERPRISE] },
      },
      {
        // 报告详情由弹窗改为独立页面：链接可直接分享与深链访问（per D-10-01, REQ-R2-06）
        path: 'enterprise/carbon/reports/:id',
        name: 'EnterpriseCarbonReportDetail',
        component: () => import('../views/enterprise/CarbonReportDetail.vue'),
        meta: { title: '碳核算报告详情', roles: [ROLE.ENTERPRISE] },
      },
      {
        path: 'enterprise/orders/manage',
        name: 'EnterpriseOrdersManage',
        component: () => import('../views/enterprise/OrdersManage.vue'),
        meta: { title: '订单管理', roles: [ROLE.ENTERPRISE] },
      },
      {
        // 交易详情由弹窗改为独立页面：链接可直接分享，且不再在列表页堆叠详情态。
        path: 'enterprise/trading/orders/:id',
        name: 'EnterpriseTradeDetail',
        component: () => import('../views/enterprise/TradeDetail.vue'),
        meta: { title: '交易详情', roles: [ROLE.ENTERPRISE] },
      },
      {
        path: 'enterprise/trading/market',
        name: 'EnterpriseTradingMarket',
        component: () => import('../views/enterprise/TradingMarket.vue'),
        meta: { title: '双向拍卖', roles: [ROLE.ENTERPRISE] },
      },
      {
        path: 'enterprise/trading/p2p',
        name: 'EnterpriseTradingP2P',
        component: () => import('../views/enterprise/TradingP2P.vue'),
        meta: { title: 'P2P交易', roles: [ROLE.ENTERPRISE] },
      },
      {
        path: 'enterprise/company/dashboard',
        name: 'EnterpriseCompanyDashboard',
        component: () => import('../views/enterprise/CompanyDashboard.vue'),
        meta: { title: '数据可视化', roles: [ROLE.ENTERPRISE] },
      },
      {
        path: 'enterprise/credit/score',
        name: 'EnterpriseCreditScore',
        component: () => import('../views/enterprise/CreditScore.vue'),
        meta: { title: '信誉评分', roles: [ROLE.ENTERPRISE] },
      },
      {
        path: 'enterprise/carbon-coin/account',
        name: 'EnterpriseCarbonCoin',
        component: () => import('../views/enterprise/CarbonCoin.vue'),
        meta: { title: '碳币账户', roles: [ROLE.ENTERPRISE] },
      },
      {
        // 链上数据管理（第三方监管入口）：与 /admin/blockchain 指向**同一个**合并页面，
        // 页面内按角色收敛内容——监管只看到「最新区块」，对账与死信仅管理员可见。
        // **路径刻意保留 `enterprise/` 前缀不改**——改路径会让管理员书签、
        // `BlockchainExplorerPage` fixture 与 blockchain-flow 等 6 处 e2e 硬编码同时失效，
        // 收益仅为语义美观。这是显式一次门决策，已被 enterpriseIaRoutes.test.ts 断言锁定。
        path: 'enterprise/blockchain/browser',
        name: 'EnterpriseBlockchain',
        component: () => import('../views/admin/ChainData.vue'),
        meta: { title: '链上数据管理', roles: [ROLE.ADMIN, ROLE.THIRD_PARTY] },
      },
      {
        path: 'enterprise/carbon-neutral/projects',
        name: 'EnterpriseCarbonNeutral',
        component: () => import('../views/enterprise/CarbonNeutral.vue'),
        meta: { title: '碳中和项目', roles: [ROLE.ENTERPRISE] },
      },
      {
        path: 'enterprise/carbon-neutral/projects/:id',
        name: 'EnterpriseCarbonNeutralDetail',
        component: () => import('../views/enterprise/CarbonNeutralDetail.vue'),
        meta: { title: '项目详情', roles: [ROLE.ENTERPRISE] },
      },
      {
        path: 'enterprise/emission/data',
        name: 'EnterpriseEmissionData',
        component: () => import('../views/enterprise/EmissionData.vue'),
        meta: { title: '排放数据', roles: [ROLE.ENTERPRISE] },
      },
      {
        path: 'enterprise/user/profile',
        name: 'EnterpriseUserProfile',
        component: () => import('../views/enterprise/UserProfile.vue'),
        meta: { title: '个人中心', roles: [ROLE.ENTERPRISE] },
      },
      {
        // 16-04 / D-16-05：市场预测页已删除，能力并入交易页（建议价提示条 MarketSuggestionBar
        // + 行情走势折叠区 MarketTrendSection）。这里保留**纯重定向**（无 name / 无 component /
        // 无 meta）：历史深链与外部引用不会 404，但没有任何代码能 `router.push({ name })`
        // 到这里——带 name 会让「按名字跳转」继续编译通过而语义已不存在。
        // 不带 meta.roles 亦刻意为之一：重定向本身不需要授权，落点页面自己校验。
        path: 'enterprise/market-prediction',
        redirect: '/enterprise/trading/market',
      },
      {
        // 15-05 / D-15-13：计算器页面已删除，其表单能力并入填报弹窗的「精确核算」组。
        // 这里保留**纯重定向**（无 name / 无 component / 无 meta）：历史收藏与外部
        // 引用不会 404，但没有任何代码能 `router.push({ name })` 到这里——
        // 带 name 会让「按名字跳转」继续编译通过而语义已不存在。
        // 不带 meta.roles 也刻意为之一：重定向本身不需要授权，落点页面自己校验。
        path: 'enterprise/carbon-formula',
        redirect: '/enterprise/carbon/upload',
      },
      {
        path: 'enterprise/info',
        name: 'EnterpriseInfo',
        component: () => import('../views/enterprise/EnterpriseInfo.vue'),
        meta: { title: '企业信息', roles: [ROLE.ENTERPRISE] },
      },
      {
        // 四角色 AI 助手共用同一组件，能力差异由 config/aiCapabilities 矩阵表达（D-02）。
        // meta.roles 各自只含一个角色：前端守卫只是导航层，真正授权在后端方法级注解。
        path: 'enterprise/ai-assistant',
        name: 'EnterpriseAiAssistant',
        component: () => import('../views/ai/AiAssistant.vue'),
        meta: { title: '智能助手', roles: [ROLE.ENTERPRISE] },
      },
      {
        path: 'auditor/audit/list',
        name: 'AuditorAuditList',
        component: () => import('../views/auditor/AuditList.vue'),
        meta: { title: '碳排放数据', roles: [ROLE.REVIEWER] },
      },
      {
        path: 'auditor/review/history',
        name: 'AuditorReviewHistory',
        component: () => import('../views/auditor/ReviewHistory.vue'),
        meta: { title: '审核历史', roles: [ROLE.REVIEWER] },
      },
      {
        path: 'auditor/project/review',
        name: 'AuditorProjectReview',
        component: () => import('../views/auditor/ProjectReview.vue'),
        meta: { title: '项目审核', roles: [ROLE.REVIEWER] },
      },
      {
        // 成交审核：审核员主审，管理员兜底（与后端 TradeAuditController 授权一致）。
        // 待审成交在审核通过前不结算、不上链，因此本页是资金与额度真正落地的关口。
        path: 'auditor/trade/audit',
        name: 'AuditorTradeAudit',
        component: () => import('../views/auditor/TradeAudit.vue'),
        meta: { title: '成交审核', roles: [ROLE.REVIEWER, ROLE.ADMIN] },
      },
      {
        // 方案 A：上链触发者 = 审核员审核通过（系统自动上链）。
        // 本页面是「自动上链失败的幂等补救」的**唯一入口**（ADMIN 仅保留直接 URL 兜底，
        // 不再提供独立的管理员页面，避免同一组件出现两个功能重复的菜单项）。
        path: 'auditor/verify/list',
        name: 'AuditorVerifyList',
        component: () => import('../views/admin/VerifyList.vue'),
        meta: { title: '上链补救', roles: [ROLE.REVIEWER, ROLE.ADMIN] },
      },
      {
        // 审核员 AI 助手：能力 = 政策问答 + 报告诊断（矩阵 REVIEWER 行）
        path: 'auditor/ai-assistant',
        name: 'AuditorAiAssistant',
        component: () => import('../views/ai/AiAssistant.vue'),
        meta: { title: '智能助手', roles: [ROLE.REVIEWER] },
      },
      {
        path: 'third-party/monitor',
        name: 'ThirdPartyMonitor',
        component: () => import('../views/third-party/Monitor.vue'),
        meta: { title: '监管面板', roles: [ROLE.THIRD_PARTY] },
      },
      {
        // 监管侧 AI 助手：能力 = 政策问答 + 企业推断（REQ-R3-08）
        path: 'third-party/ai-assistant',
        name: 'ThirdPartyAiAssistant',
        component: () => import('../views/ai/AiAssistant.vue'),
        meta: { title: '智能助手', roles: [ROLE.THIRD_PARTY] },
      },
      {
        // 需求 3.3.2 市场信息查询入口：四角色共用，企业/审核员检索到匿名交易记录，
        // 管理员/第三方监管可按真实主体穿透核查（脱敏口径由后端按角色决定）。
        path: 'search',
        name: 'Search',
        component: () => import('../views/Search.vue'),
        meta: { title: '搜索查询', roles: [ROLE.ENTERPRISE, ROLE.REVIEWER, ROLE.THIRD_PARTY, ROLE.ADMIN] },
      },
      {
        path: 'admin/system/users',
        name: 'AdminSystemUsers',
        component: () => import('../views/admin/SystemUsers.vue'),
        meta: { title: '用户管理', roles: [ROLE.ADMIN] },
      },
      {
        path: 'admin/system/carbon',
        name: 'AdminSystemCarbon',
        component: () => import('../views/admin/SystemCarbon.vue'),
        meta: { title: '碳核算管理', roles: [ROLE.ADMIN] },
      },
      {
        path: 'admin/system/config',
        name: 'AdminSystemConfig',
        component: () => import('../views/admin/SystemConfig.vue'),
        meta: { title: '系统配置', roles: [ROLE.ADMIN] },
      },
      {
        // 信誉管理：加分 / 重新评级 / 受限名单 / 冻结名单 / 信誉明细
        // 后端五个端点均带 @PreAuthorize("hasRole('ADMIN')")，前端路由守卫只是 UX。
        path: 'admin/credit/manage',
        name: 'AdminCreditManage',
        component: () => import('../views/admin/CreditManage.vue'),
        meta: { title: '信誉管理', roles: [ROLE.ADMIN] },
      },
      {
        path: 'admin/data/statistics',
        name: 'AdminDataStatistics',
        component: () => import('../views/admin/DataStatistics.vue'),
        meta: { title: '统计数据', roles: [ROLE.ADMIN] },
      },
      {
        path: 'admin/certificates',
        name: 'AdminCertificates',
        component: () => import('../views/admin/CertificateManage.vue'),
        meta: { title: '证书管理', roles: [ROLE.ADMIN] },
      },
      {
        // 链上数据管理（管理员入口）：与 /enterprise/blockchain/browser 是同一组件。
        // 对账 + 死信重放 + 只读区块；刻意不提供任何改链操作（账本不可改）。
        path: 'admin/blockchain',
        name: 'AdminChainOps',
        component: () => import('../views/admin/ChainData.vue'),
        meta: { title: '链上数据管理', roles: [ROLE.ADMIN] },
      },
      {
        // 撮合控制台：平台默认每 30 秒自动撮合，本页面用于观察运行态 + 手动立即出清一轮。
        path: 'admin/trading/matching',
        name: 'AdminAuctionMatching',
        component: () => import('../views/admin/AuctionMatching.vue'),
        meta: { title: '撮合控制台', roles: [ROLE.ADMIN] },
      },
      {
        // 管理员 AI 助手：超管全矩阵，五项能力齐全（D-05）
        path: 'admin/ai-assistant',
        name: 'AdminAiAssistant',
        component: () => import('../views/ai/AiAssistant.vue'),
        meta: { title: '智能助手', roles: [ROLE.ADMIN] },
      },
    ],
  },
  { path: '/:pathMatch(.*)*', name: 'NotFound', component: () => import('../views/NotFound.vue'), meta: { title: '页面未找到' } },
]

const router = createRouter({ history: createWebHistory(), routes })

router.beforeEach((to) => {
  const appStore = useAppStore(pinia)

  if (to.name === 'NotFound') return true
  if (appStore.loggedIn && !appStore.role) {
    appStore.logout()
    if (to.meta.public) return true
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  if (to.meta.public && appStore.loggedIn && !to.meta.keepWhenLoggedIn) {
    return appStore.homePath
  }
  if (to.meta.public) return true
  if (!appStore.loggedIn) return { path: '/login', query: { redirect: to.fullPath } }
  if (Array.isArray(to.meta.roles) && to.meta.roles.length > 0) {
    if (!to.meta.roles.includes(appStore.role)) return appStore.homePath
  }
  return true
})

export default router
