// script-setup 组件不把绑定暴露进 vm 类型；测试断言用 any 视图访问。
import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const routerState = vi.hoisted(() => ({
  push: vi.fn(() => Promise.resolve()),
  replace: vi.fn(() => Promise.resolve()),
  route: null as null | { path: string; query: Record<string, string> },
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  const { reactive } = await import('vue')
  routerState.route = reactive({
    path: '/search',
    query: {} as Record<string, string>,
  })
  return {
    ...actual,
    useRouter: () => ({ push: routerState.push, replace: routerState.replace }),
    useRoute: () => routerState.route!,
  }
})

vi.mock('../../api/search', () => ({
  searchReports: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  searchTrades: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
}))

// /enterprise/search 的授权只有 ENTERPRISE/ADMIN，而搜索中心对四种角色都开放。
// 必须显式 mock，才能断言「哪些角色真的会去调它」——对 REVIEWER/THIRD_PARTY 调用会 403。
vi.mock('../../api/enterprise', () => ({
  searchEnterprises: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
}))

vi.mock('../../store', async (importOriginal) => {
  const actual = (await importOriginal() as Record<string, unknown>)
  return {
    ...actual,
    useAppStore: () => ({ role: (globalThis as Record<string, unknown>).__testRole }),
  }
})

vi.mock('vue-i18n', () => ({
  // 带参数时把参数拼进返回值，否则「下拉选项里到底有没有企业名和 ID」无法断言。
  // 不带参数的调用仍返回裸 key，既有断言口径不变。
  useI18n: () => ({
    t: (key: string, params?: Record<string, unknown>) =>
      params ? `${key}|${Object.values(params).join('|')}` : key,
  }),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as Record<string, unknown>)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

import Search from '../Search.vue'
import { searchReports, searchTrades } from '../../api/search'
import { searchEnterprises } from '../../api/enterprise'
import { ElMessage } from 'element-plus'

const stubs = {
  'page-header': {
    // 严格对齐真实 PageHeader.vue：无默认 <slot />，仅在 role="note" 容器内渲染 description 与 #note 插槽。
    // 若业务页误将 .mask-note 放进默认插槽而非 #note，真实组件会丢弃它，此处也会直接暴露为红灯。
    template:
      '<div class="page-header" :data-description="description">' +
      '<aside v-if="description || $slots.note" class="pen-page-head__note" role="note">' +
      '<p v-if="description" class="pen-page-head__desc">{{ description }}</p>' +
      '<slot name="note" />' +
      '</aside>' +
      '</div>',
    props: ['title', 'description', 'crumbs', 'actions'],
  },
  'page-hint': { template: '<div class="page-hint">{{ text }}</div>', props: ['text', 'icon'] },
  'filter-bar': { template: '<div class="filter-bar"><slot /></div>', props: ['ariaLabel'] },
  'data-panel': {
    template:
      '<div class="data-panel" :data-error="String(Boolean(error))">' +
      '<div v-if="error" class="data-panel__error"><button class="data-panel__retry" @click="$emit(\'retry\')">retry</button></div>' +
      '<slot name="actions" /><slot /><slot name="footer" />' +
      '</div>',
    props: ['title', 'meta', 'icon', 'error'],
    emits: ['retry'],
  },
  'status-tag': { template: '<span class="status-tag" :data-status="status" />', props: ['status', 'domain'] },
  'el-tag': { template: '<span class="el-tag" :data-type="type"><slot /></span>', props: ['type', 'size'] },
  'el-tabs': { template: '<div class="el-tabs"><slot /></div>', props: ['modelValue'], emits: ['update:modelValue'] },
  'el-tab-pane': { template: '<div class="el-tab-pane"><slot /></div>', props: ['label', 'name'] },
  'el-input': {
    template:
      '<input :value="modelValue" :placeholder="placeholder" ' +
      '@input="$emit(\'update:modelValue\', $event.target.value)" ' +
      '@keyup.enter="$emit(\'keyup.enter\')" />',
    props: ['modelValue', 'placeholder', 'clearable'],
    emits: ['update:modelValue', 'keyup.enter'],
  },
  'el-button': {
    template: '<button :disabled="loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'size', 'loading', 'plain', 'link', 'icon'],
    emits: ['click'],
  },
  'el-table': {
    template: '<table :data-empty-text="emptyText"><slot /></table>',
    props: ['data', 'emptyText'],
    // 用闭包而不是直接读 this.data：provide 求值早于 props 解析，
    // 直接读会拿到 undefined，列里就永远渲染不出行数据。
    provide() {
      const vm = this as unknown as { data?: unknown[] }
      return { getTableRows: () => vm.data || [] }
    },
  },
  'el-table-column': {
    // 遍历当前页全部行并把每行注入默认插槽，既兼容首行断言也支持多行状态断言；
    // 没有自定义插槽的列回退为渲染 row[prop]。
    template:
      '<td :data-prop="prop" :data-label="label">' +
      '<div v-for="(r, i) in rows" :key="i" class="cell-row">' +
      '<slot :row="r" :$index="i">{{ prop ? r[prop] : "" }}</slot>' +
      '</div>' +
      '</td>',
    props: ['prop', 'label', 'minWidth', 'width', 'fixed', 'showOverflowTooltip'],
    inject: { getTableRows: { default: () => () => [] } },
    computed: {
      rows(): Record<string, unknown>[] {
        const rows = (this as unknown as { getTableRows: () => unknown[] }).getTableRows()
        return (rows as Record<string, unknown>[]) || []
      },
    },
  },
  'el-pagination': {
    template: '<div class="el-pagination"></div>',
    props: ['currentPage', 'pageSize', 'background', 'pageSizes', 'layout', 'total'],
    emits: ['size-change', 'current-change', 'update:current-page', 'update:page-size'],
  },
  'el-select': {
    template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><slot /></select>',
    props: ['modelValue', 'placeholder', 'style', 'clearable', 'filterable', 'remote', 'reserveKeyword', 'remoteMethod', 'loading'],
    emits: ['update:modelValue'],
  },
  'el-option': { template: '<option :value="value"><slot /></option>', props: ['label', 'value'] },
}

function mountAs(role: string) {
  ;(globalThis as Record<string, unknown>).__testRole = role
  setActivePinia(createPinia())
  return mount(Search, {
    global: { plugins: [createPinia()], stubs },
  })
}

describe('Search.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    if (routerState.route) {
      routerState.route.path = '/search'
      routerState.route.query = {}
    }
  })

  it('loads both report and trade results on mount', async () => {
    const wrapper = mountAs('ENTERPRISE')
    await flushPromises()

    expect(searchReports).toHaveBeenCalledWith({
      pageNum: 1,
      pageSize: 10,
      keyword: undefined,
      enterpriseId: undefined,
      status: undefined,
    })
    expect(searchTrades).toHaveBeenCalledWith({
      pageNum: 1,
      pageSize: 10,
      tradeType: undefined,
      status: undefined,
    })
    wrapper.unmount()
  })

  it('shows the anonymization notice for enterprise and reviewer roles', async () => {
    for (const role of ['ENTERPRISE', 'REVIEWER']) {
      const wrapper = mountAs(role)
      await flushPromises()
      expect((wrapper.vm as unknown as { namesAreMasked: boolean }).namesAreMasked).toBe(true)
      expect(wrapper.find('.mask-note').text()).toContain('searchCenter.maskHint')
      wrapper.unmount()
    }
  })

  it('shows the real-name (regulator) notice for admin and third-party roles', async () => {
    for (const role of ['ADMIN', 'THIRD_PARTY']) {
      const wrapper = mountAs(role)
      await flushPromises()
      expect((wrapper.vm as unknown as { namesAreMasked: boolean }).namesAreMasked).toBe(false)
      expect(wrapper.find('.mask-note').text()).toContain('searchCenter.hintRegulator')
      wrapper.unmount()
    }
  })

  it('forwards the report filters to the backend query', async () => {
    vi.mocked(searchEnterprises).mockResolvedValue({
      items: [{
        enterpriseId: 12,
        userId: 9,
        enterpriseName: '绿源碳能有限公司',
        creditCode: '91330100MA2XXXXXXX',
        creditScore: 100,
      }],
      total: 1,
    } as never)

    const wrapper = mountAs('ADMIN')
    await flushPromises()

    const inputs = wrapper.findAll('input')
    await inputs[0].setValue('annual')
    // 管理员侧企业条件是企业选择器（按名称选，提交 ID）；其余角色仍是 ID 输入框。
    await (wrapper.vm as unknown as { reportEnterpriseSearch: (kw: string) => Promise<void> })
      .reportEnterpriseSearch('绿源')
    await flushPromises()
    const selects = wrapper.findAll('select')
    // selects[0] 是企业选择器（仅管理员），报告状态是 selects[1]
    await selects[0].setValue('12')
    await selects[1].setValue('3')
    ;(wrapper.vm as unknown as { onReportSearch: () => void }).onReportSearch()
    await flushPromises()

    expect(searchReports).toHaveBeenLastCalledWith({
      pageNum: 1,
      pageSize: 10,
      keyword: 'annual',
      enterpriseId: 12,
      status: '3',
    })
    wrapper.unmount()
  })

  it('keeps the plain enterprise-ID input for roles without the picker', async () => {
    // 非管理员没有企业选择器，ID 仍靠手输——这条守住原有能力不被选择器替换掉。
    const wrapper = mountAs('REVIEWER')
    await flushPromises()

    const inputs = wrapper.findAll('input')
    await inputs[0].setValue('annual')
    await inputs[1].setValue('12')
    const selects = wrapper.findAll('select')
    await selects[0].setValue('3')
    ;(wrapper.vm as unknown as { onReportSearch: () => void }).onReportSearch()
    await flushPromises()

    expect(searchReports).toHaveBeenLastCalledWith({
      pageNum: 1,
      pageSize: 10,
      keyword: 'annual',
      enterpriseId: 12,
      status: '3',
    })
    wrapper.unmount()
  })

  // ===== A3 回归：管理员无从得知企业 ID，检索结果必须同时给出企业名与 ID =====

  it('renders both enterprise name and enterprise ID in the report table (A3)', async () => {
    vi.mocked(searchReports).mockResolvedValueOnce({
      items: [{
        id: 7,
        reportNo: 'CR2024-007',
        enterpriseId: 42,
        enterpriseName: '绿源碳能有限公司',
        title: '2024 年度排放报告',
        accountingPeriod: '2024-Q1',
        totalEmission: 1000,
        status: 3,
        createdAt: '2024-02-01T00:00:00',
      }],
      total: 1,
    } as never)
    const wrapper = mountAs('ADMIN')
    await flushPromises()

    const columns = wrapper.findAll('td')
    const idColumn = columns.find((c) => c.attributes('data-prop') === 'enterpriseId')
    const nameColumn = columns.find((c) => c.attributes('data-prop') === 'enterpriseName')

    // 名称列必须真的存在——管理员靠它认出企业，靠 ID 列把 ID 抄进检索条件
    expect(nameColumn, '报告结果缺少「企业名称」列，管理员仍只能看到数字 ID').toBeTruthy()
    expect(nameColumn!.attributes('data-label')).toBe('certificateManage.colEnterpriseName')
    expect(nameColumn!.text()).toContain('绿源碳能有限公司')
    // ID 列保留，两列并排才构成「名称 ⇄ ID」的对照
    expect(idColumn, '报告结果缺少「企业 ID」列').toBeTruthy()
    expect(idColumn!.text()).toContain('42')
    wrapper.unmount()
  })

  it('lets ADMIN pick an enterprise by name instead of typing a raw ID (A3)', async () => {
    vi.mocked(searchEnterprises).mockResolvedValue({
      items: [{
        enterpriseId: 42,
        userId: 9,
        enterpriseName: '绿源碳能有限公司',
        creditCode: '91330100MA2XXXXXXX',
        creditScore: 100,
      }],
      total: 1,
    } as never)

    const wrapper = mountAs('ADMIN')
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      reportEnterpriseSearch: (kw: string) => Promise<void>
      reportEnterpriseOptions: Array<{ enterpriseId: number; label: string }>
      onReportSearch: () => void
    }

    await vm.reportEnterpriseSearch('绿源')
    await flushPromises()

    expect(searchEnterprises).toHaveBeenCalled()
    expect(vm.reportEnterpriseOptions).toHaveLength(1)
    // 选项文案必须同时含企业名与 ID，管理员才能把「看到的名字」和「提交的 ID」对上
    expect(vm.reportEnterpriseOptions[0].label).toContain('绿源碳能有限公司')
    expect(vm.reportEnterpriseOptions[0].label).toContain('42')
    expect(vm.reportEnterpriseOptions[0].enterpriseId).toBe(42)

    wrapper.unmount()
  })

  it('only offers the enterprise picker to ADMIN, and never calls the 403-prone endpoint otherwise (A3)', async () => {
    // /enterprise/search 的 @PreAuthorize 只有 ENTERPRISE/ADMIN；搜索中心对四角色开放。
    // REVIEWER/THIRD_PARTY 发起远程搜索会直接 403，因此选择器不得对他们出现。
    // ENTERPRISE 虽被授权，但后端会把其 enterpriseId 强制改写为本企业
    // （SearchService.searchCarbonReports），选择器对它是假的——只给 ADMIN。
    for (const role of ['REVIEWER', 'THIRD_PARTY', 'ENTERPRISE']) {
      const wrapper = mountAs(role)
      await flushPromises()
      expect((wrapper.vm as unknown as { canPickEnterprise: boolean }).canPickEnterprise).toBe(false)
      expect(wrapper.find('[data-testid="report-enterprise-select"]').exists()).toBe(false)
      wrapper.unmount()
    }
    expect(searchEnterprises).not.toHaveBeenCalled()

    const adminWrapper = mountAs('ADMIN')
    await flushPromises()
    expect((adminWrapper.vm as unknown as { canPickEnterprise: boolean }).canPickEnterprise).toBe(true)
    expect(adminWrapper.find('[data-testid="report-enterprise-select"]').exists()).toBe(true)
    adminWrapper.unmount()
  })

  it('forwards the trade filters and localizes trade types', async () => {
    const wrapper = mountAs('THIRD_PARTY')
    await flushPromises()

    const selects = wrapper.findAll('select')
    await selects[1].setValue('2')
    await selects[2].setValue('2')
    ;(wrapper.vm as unknown as { onTradeSearch: () => void }).onTradeSearch()
    await flushPromises()

    expect(searchTrades).toHaveBeenLastCalledWith({
      pageNum: 1,
      pageSize: 10,
      tradeType: '2',
      status: '2',
    })
    expect((wrapper.vm as unknown as { tradeTypeLabel: (t: number) => string }).tradeTypeLabel(1))
      .toBe('searchCenter.tradeTypeAuction')
    expect((wrapper.vm as unknown as { tradeTypeLabel: (t: number) => string }).tradeTypeLabel(3))
      .toBe('searchCenter.tradeTypeAllocation')
    wrapper.unmount()
  })

  it('reports an error message when either query fails', async () => {
    vi.mocked(searchReports).mockRejectedValueOnce(new Error('boom'))
    const wrapper = mountAs('ADMIN')
    await flushPromises()
    expect(ElMessage.error).toHaveBeenCalledWith('searchCenter.loadReportsFailed')
    wrapper.unmount()

    vi.mocked(searchTrades).mockRejectedValueOnce(new Error('boom'))
    const wrapper2 = mountAs('ADMIN')
    await flushPromises()
    expect(ElMessage.error).toHaveBeenCalledWith('searchCenter.loadTradesFailed')
    wrapper2.unmount()
  })

  it('is a read-only page (no write API wired)', async () => {
    const wrapper = mountAs('ENTERPRISE')
    await flushPromises()

    const vm = wrapper.vm as unknown as Record<string, unknown>
    expect(vm.createP2PTrade).toBeUndefined()
    expect(vm.cancelTrade).toBeUndefined()
    expect(vm.confirmTrade).toBeUndefined()
    wrapper.unmount()
  })

  // ==================== G-06 / Batch 4D 守卫回归 ====================

  it('places .mask-note in PageHeader #note slot without nested role="note" or PageHint', async () => {
    const wrapper = mountAs('ENTERPRISE')
    await flushPromises()

    const header = wrapper.find('.page-header')
    expect(header.exists()).toBe(true)
    expect(header.attributes('data-description')).toBe('pageHints.searchCenter')
    expect(header.find('[role="note"] .mask-note').exists()).toBe(true)
    expect(wrapper.findAll('[role="note"]')).toHaveLength(1)
    expect(wrapper.find('.mask-note').attributes('role')).toBeUndefined()
    expect(wrapper.find('.mask-note [role="note"]').exists()).toBe(false)
    expect(wrapper.find('.page-hint').exists()).toBe(false)

    wrapper.unmount()
  })

  it('never calls /enterprise/search for non-ADMIN even when invoked directly', async () => {
    for (const role of ['REVIEWER', 'THIRD_PARTY', 'ENTERPRISE']) {
      const wrapper = mountAs(role)
      await flushPromises()
      await (wrapper.vm as unknown as { reportEnterpriseSearch: (kw: string) => Promise<void> })
        .reportEnterpriseSearch('绿源')
      await flushPromises()
      wrapper.unmount()
    }
    expect(searchEnterprises).not.toHaveBeenCalled()
  })

  it('shows role-appropriate trade keyword placeholders and searches on Enter / reset', async () => {
    for (const role of ['ENTERPRISE', 'REVIEWER']) {
      const w = mountAs(role)
      await flushPromises()
      const input = w.find('[data-testid="trade-keyword-input"]')
      expect(input.exists()).toBe(true)
      expect(input.attributes('placeholder')).toBe('searchCenter.tradeKeywordTradeNoPlaceholder')
      w.unmount()
    }

    const wrapper = mountAs('ADMIN')
    await flushPromises()
    const input = wrapper.find('[data-testid="trade-keyword-input"]')
    expect(input.attributes('placeholder')).toBe('searchCenter.tradeKeywordPlaceholder')

    ;(wrapper.vm as unknown as { activeTab: 'reports' | 'trades' }).activeTab = 'trades'
    await flushPromises()
    await input.setValue('TR-2026-008')
    await input.trigger('keyup', { key: 'Enter' })
    await flushPromises()

    expect(searchTrades).toHaveBeenLastCalledWith({
      pageNum: 1,
      pageSize: 10,
      keyword: 'TR-2026-008',
      tradeType: undefined,
      status: undefined,
    })
    expect(routerState.replace).toHaveBeenLastCalledWith({
      path: '/search',
      query: { tab: 'trades', keyword: 'TR-2026-008' },
    })

    ;(wrapper.vm as unknown as { onTradeReset: () => void }).onTradeReset()
    await flushPromises()
    expect(searchTrades).toHaveBeenLastCalledWith({
      pageNum: 1,
      pageSize: 10,
      tradeType: undefined,
      status: undefined,
    })
    wrapper.unmount()
  })

  it('strictly hides credit codes, txHash, chain status, and chain/reconcile links from ENTERPRISE and REVIEWER', async () => {
    const sensitiveReports = {
      items: [{
        id: 1,
        reportNo: 'CR-SEC-1',
        enterpriseId: 10,
        enterpriseName: '保密企业',
        creditCode: '91330100MA2SECRET1',
        title: '排放报告',
        accountingPeriod: '2026-Q1',
        totalEmission: 120,
        status: 5,
        blockchainTxHash: '0xsecretreporttxhash',
        chainMark: 'HISTORICAL_MOCK',
        createdAt: '2026-01-01T00:00:00',
      }],
      total: 1,
    }
    const sensitiveTrades = {
      items: [{
        id: 2,
        tradeNo: 'TR-SEC-2',
        tradeType: 1,
        sellerId: 1,
        sellerName: '匿名企业-AAAA1111',
        sellerCreditCode: '91330100MA2SELLER1',
        buyerId: 2,
        buyerName: '匿名企业-BBBB2222',
        buyerCreditCode: '91330100MA2BUYER01',
        quantity: 10,
        unitPrice: 50,
        totalAmount: 500,
        status: 2,
        blockchainTxHash: '0xsecrettradetxhash',
        chainMark: null,
        createdAt: '2026-01-01T00:00:00',
      }],
      total: 1,
    }

    for (const role of ['ENTERPRISE', 'REVIEWER']) {
      vi.mocked(searchReports).mockResolvedValueOnce(sensitiveReports as never)
      vi.mocked(searchTrades).mockResolvedValueOnce(sensitiveTrades as never)

      const wrapper = mountAs(role)
      await flushPromises()

      const text = wrapper.text()
      expect(text).not.toContain('91330100MA2SECRET1')
      expect(text).not.toContain('91330100MA2SELLER1')
      expect(text).not.toContain('91330100MA2BUYER01')
      expect(text).not.toContain('0xsecretreporttxhash')
      expect(text).not.toContain('0xsecrettradetxhash')
      expect(text).not.toContain('searchCenter.chainStatusOnChain')
      expect(text).not.toContain('searchCenter.chainStatusUnchained')
      expect(text).not.toContain('searchCenter.chainStatusHistoricalMock')

      expect(wrapper.find('td[data-prop="creditCode"]').exists()).toBe(false)
      expect(wrapper.find('td[data-prop="sellerCreditCode"]').exists()).toBe(false)
      expect(wrapper.find('td[data-prop="chainStatus"]').exists()).toBe(false)
      expect(wrapper.find('td[data-prop="blockchainTxHash"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="report-view-chain-btn"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="trade-view-chain-btn"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="trade-browse-chain-btn"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="trade-caliber-note"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="report-go-reconcile-btn"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="trade-go-reconcile-btn"]').exists()).toBe(false)

      wrapper.unmount()
    }
  })

  it('renders credit codes, chain statuses, txHash and blockchain links for THIRD_PARTY while hiding reconcile buttons', async () => {
    vi.mocked(searchReports).mockResolvedValueOnce({
      items: [
        {
          id: 1,
          reportNo: 'CR-1',
          enterpriseId: 10,
          enterpriseName: '绿源碳能',
          creditCode: 'CC-R1',
          title: '报告一',
          accountingPeriod: '2026-Q1',
          totalEmission: 100,
          status: 5,
          blockchainTxHash: '0xrep1',
          chainMark: null,
          createdAt: '2026-01-01T00:00:00',
        },
        {
          id: 2,
          reportNo: 'CR-2',
          enterpriseId: 11,
          enterpriseName: '蓝天环保',
          creditCode: 'CC-R2',
          title: '报告二',
          accountingPeriod: '2026-Q1',
          totalEmission: 200,
          status: 3,
          blockchainTxHash: null,
          chainMark: null,
          createdAt: '2026-01-02T00:00:00',
        },
        {
          id: 3,
          reportNo: 'CR-3',
          enterpriseId: 12,
          enterpriseName: '青山新能源',
          creditCode: 'CC-R3',
          title: '报告三',
          accountingPeriod: '2026-Q1',
          totalEmission: 300,
          status: 5,
          blockchainTxHash: 'tx_mock_3',
          chainMark: 'HISTORICAL_MOCK',
          createdAt: '2026-01-03T00:00:00',
        },
      ],
      total: 3,
    } as never)
    vi.mocked(searchTrades).mockResolvedValueOnce({
      items: [
        {
          id: 11,
          tradeNo: 'TR-11',
          tradeType: 1,
          sellerId: 1,
          sellerName: '卖方甲',
          sellerCreditCode: 'CC-S1',
          buyerId: 2,
          buyerName: '买方乙',
          buyerCreditCode: 'CC-B1',
          quantity: 10,
          unitPrice: 50,
          totalAmount: 500,
          status: 2,
          blockchainTxHash: '0xtrd1',
          chainMark: null,
          createdAt: '2026-01-01T00:00:00',
        },
        {
          id: 12,
          tradeNo: 'TR-12',
          tradeType: 2,
          sellerId: 1,
          sellerName: '卖方甲',
          sellerCreditCode: 'CC-S1',
          buyerId: 0,
          buyerName: '待定',
          buyerCreditCode: null,
          quantity: 5,
          unitPrice: 40,
          totalAmount: 200,
          status: 0,
          blockchainTxHash: null,
          chainMark: null,
          createdAt: '2026-01-02T00:00:00',
        },
      ],
      total: 2,
    } as never)

    const wrapper = mountAs('THIRD_PARTY')
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('CC-R1')
    expect(text).toContain('CC-S1')
    expect(text).toContain('CC-B1')
    expect(text).toContain('0xrep1')
    expect(text).toContain('0xtrd1')
    expect(text).toContain('searchCenter.chainStatusOnChain')
    expect(text).toContain('searchCenter.chainStatusUnchained')
    expect(text).toContain('searchCenter.chainStatusHistoricalMock')
    expect(wrapper.find('[data-testid="trade-caliber-note"]').exists()).toBe(true)

    expect(wrapper.find('[data-testid="report-go-reconcile-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="trade-go-reconcile-btn"]').exists()).toBe(false)

    const reportViewBtns = wrapper.findAll('[data-testid="report-view-chain-btn"]')
    expect(reportViewBtns).toHaveLength(2)
    await reportViewBtns[0].trigger('click')
    expect(routerState.push).toHaveBeenLastCalledWith({
      path: '/enterprise/blockchain/browser',
      query: { tab: 'transactions', txHash: '0xrep1' },
    })

    const tradeViewBtn = wrapper.find('[data-testid="trade-view-chain-btn"]')
    expect(tradeViewBtn.exists()).toBe(true)
    await tradeViewBtn.trigger('click')
    expect(routerState.push).toHaveBeenLastCalledWith({
      path: '/enterprise/blockchain/browser',
      query: { tab: 'transactions', txHash: '0xtrd1' },
    })

    await wrapper.find('[data-testid="trade-browse-chain-btn"]').trigger('click')
    expect(routerState.push).toHaveBeenLastCalledWith({
      path: '/enterprise/blockchain/browser',
      // 交易记录页签已并入「最新区块」，深链不再带 function 过滤（该列表已删除）
      query: { tab: 'blocks' },
    })

    wrapper.unmount()
  })

  it('renders reconcile navigation buttons exclusively for ADMIN and routes with query', async () => {
    vi.mocked(searchReports).mockResolvedValueOnce({
      items: [{
        id: 1,
        reportNo: 'CR-ADMIN-1',
        enterpriseId: 10,
        enterpriseName: '绿源碳能',
        creditCode: 'CC-A1',
        title: '报告',
        accountingPeriod: '2026-Q1',
        totalEmission: 100,
        status: 5,
        blockchainTxHash: '0xadminrep1',
        chainMark: null,
        createdAt: '2026-01-01T00:00:00',
      }],
      total: 1,
    } as never)
    vi.mocked(searchTrades).mockResolvedValueOnce({
      items: [{
        id: 2,
        tradeNo: 'TR-ADMIN-2',
        tradeType: 1,
        sellerId: 1,
        sellerName: '卖方甲',
        sellerCreditCode: 'CC-S2',
        buyerId: 2,
        buyerName: '买方乙',
        buyerCreditCode: 'CC-B2',
        quantity: 10,
        unitPrice: 50,
        totalAmount: 500,
        status: 2,
        blockchainTxHash: '0xadmintrd2',
        chainMark: null,
        createdAt: '2026-01-01T00:00:00',
      }],
      total: 1,
    } as never)

    const wrapper = mountAs('ADMIN')
    await flushPromises()

    const reportReconcileBtn = wrapper.find('[data-testid="report-go-reconcile-btn"]')
    expect(reportReconcileBtn.exists()).toBe(true)
    await reportReconcileBtn.trigger('click')
    expect(routerState.push).toHaveBeenLastCalledWith({
      path: '/admin/blockchain',
      query: { tab: 'reconciliation', entityType: 'REPORT', keyword: 'CR-ADMIN-1' },
    })

    const tradeReconcileBtn = wrapper.find('[data-testid="trade-go-reconcile-btn"]')
    expect(tradeReconcileBtn.exists()).toBe(true)
    await tradeReconcileBtn.trigger('click')
    expect(routerState.push).toHaveBeenLastCalledWith({
      path: '/admin/blockchain',
      query: { tab: 'reconciliation', entityType: 'TRADE', keyword: 'TR-ADMIN-2' },
    })

    wrapper.unmount()
  })

  it('synchronizes route.query bidirectionally on mount, external watch, and user actions', async () => {
    routerState.route!.query = { tab: 'trades', keyword: 'TR-2026-009', status: '2' }
    const wrapper = mountAs('ADMIN')
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      activeTab: 'reports' | 'trades'
      reportForm: { keyword: string; enterpriseId: number | ''; status: '' | number }
      tradeForm: { keyword: string; tradeType: '' | number; status: '' | number }
    }
    expect(vm.activeTab).toBe('trades')
    expect(vm.tradeForm.keyword).toBe('TR-2026-009')
    expect(vm.tradeForm.status).toBe(2)
    expect(searchTrades).toHaveBeenCalledWith({
      pageNum: 1,
      pageSize: 10,
      keyword: 'TR-2026-009',
      tradeType: undefined,
      status: 2,
    })

    vi.clearAllMocks()
    routerState.route!.query = { tab: 'reports', keyword: 'CR-88', enterpriseId: '42', status: '5' }
    await flushPromises()

    expect(vm.activeTab).toBe('reports')
    expect(vm.reportForm.keyword).toBe('CR-88')
    expect(vm.reportForm.enterpriseId).toBe(42)
    expect(vm.reportForm.status).toBe(5)
    expect(searchReports).toHaveBeenCalledWith({
      pageNum: 1,
      pageSize: 10,
      keyword: 'CR-88',
      enterpriseId: 42,
      status: 5,
    })
    expect(routerState.replace).not.toHaveBeenCalled()

    vm.activeTab = 'trades'
    await flushPromises()
    expect(routerState.replace).toHaveBeenLastCalledWith({
      path: '/search',
      query: { tab: 'trades', keyword: 'TR-2026-009', status: '2' },
    })

    wrapper.unmount()
  })

  it('exposes DataPanel error state and retries loading when retry is clicked', async () => {
    vi.mocked(searchReports)
      .mockRejectedValueOnce(new Error('report boom'))
      .mockResolvedValueOnce({ items: [], total: 0 } as never)
    vi.mocked(searchTrades)
      .mockRejectedValueOnce(new Error('trade boom'))
      .mockResolvedValueOnce({ items: [], total: 0 } as never)

    const wrapper = mountAs('ADMIN')
    await flushPromises()

    const panels = wrapper.findAll('.data-panel')
    expect(panels).toHaveLength(2)
    expect(panels[0].attributes('data-error')).toBe('true')
    expect(panels[1].attributes('data-error')).toBe('true')

    const retryButtons = wrapper.findAll('.data-panel__retry')
    expect(retryButtons).toHaveLength(2)
    await retryButtons[0].trigger('click')
    await retryButtons[1].trigger('click')
    await flushPromises()

    expect(searchReports).toHaveBeenCalledTimes(2)
    expect(searchTrades).toHaveBeenCalledTimes(2)
    expect(panels[0].attributes('data-error')).toBe('false')
    expect(panels[1].attributes('data-error')).toBe('false')

    wrapper.unmount()
  })
})