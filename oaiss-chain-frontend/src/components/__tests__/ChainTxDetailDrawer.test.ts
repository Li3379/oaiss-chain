import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const routerPushMock = vi.hoisted(() => vi.fn(() => Promise.resolve()))

vi.mock('../../api/blockchain', () => ({
  getTransactionByHash: vi.fn(),
}))

vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-router')>()
  return {
    ...actual,
    useRouter: () => ({ push: routerPushMock }),
  }
})

vi.mock('vue-i18n', async (importOriginal) => {
  const actual = await importOriginal<typeof import('vue-i18n')>()
  return {
    ...actual,
    useI18n: () => ({ t: (key: string) => key }),
  }
})

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

import ChainTxDetailDrawer from '../ChainTxDetailDrawer.vue'
import { getTransactionByHash } from '../../api/blockchain'
import { ROLE } from '../../config/menu'
import { useAppStore } from '../../store'
import { ElMessage } from 'element-plus'

const stubs = {
  'el-drawer': {
    template:
      '<div v-if="modelValue" class="el-drawer" :data-title="title">' +
      '<slot /><slot name="footer" />' +
      '</div>',
    props: ['modelValue', 'title', 'size', 'destroyOnClose'],
    emits: ['update:modelValue'],
  },
  'el-descriptions': {
    template: '<div class="el-descriptions"><slot /></div>',
    props: ['column', 'border', 'size'],
  },
  'el-descriptions-item': {
    template:
      '<div class="el-descriptions-item" :data-label="label">' +
      '<span class="desc-label">{{ label }}</span>' +
      '<span class="desc-value"><slot /></span>' +
      '</div>',
    props: ['label', 'span'],
  },
  'el-tag': {
    template: '<span class="el-tag" :data-type="type"><slot /></span>',
    props: ['type', 'size'],
  },
  'el-button': {
    template:
      '<button type="button" class="el-button" :disabled="loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['size', 'type', 'link', 'icon', 'loading'],
    emits: ['click'],
  },
  'el-alert': {
    template:
      '<div class="el-alert" :data-type="type"><slot name="title">{{ title }}</slot><slot /></div>',
    props: ['type', 'closable', 'showIcon', 'title'],
  },
  'el-table': {
    template: '<table><slot /></table>',
    props: ['data', 'size', 'border'],
    provide() {
      const vm = this as unknown as { data?: unknown[] }
      return { getTableRows: () => vm.data || [] }
    },
  },
  'el-table-column': {
    template:
      '<td :data-prop="prop" :data-label="label">' +
      '<div v-for="(r, i) in rows" :key="i" class="cell-row">' +
      '<slot :row="r" :$index="i">{{ prop ? r[prop] : "" }}</slot>' +
      '</div>' +
      '</td>',
    props: ['prop', 'label', 'minWidth', 'width', 'showOverflowTooltip'],
    inject: { getTableRows: { default: () => () => [] } },
    computed: {
      rows(): Record<string, unknown>[] {
        const getter = (this as unknown as { getTableRows: () => unknown[] }).getTableRows
        return (getter() as Record<string, unknown>[]) || []
      },
    },
  },
}

const sampleTxHash = 'a'.repeat(64)

function buildSampleDetail(overrides: Record<string, unknown> = {}) {
  return {
    txHash: sampleTxHash,
    txId: sampleTxHash,
    status: 'VALID',
    validationCode: 0,
    validationCodeName: 'VALID',
    blockNumber: 13,
    blockHash: 'b'.repeat(64),
    previousHash: 'c'.repeat(64),
    timestamp: '2026-12-01T10:00:00Z',
    timestampNanos: 123456789,
    channelId: 'mychannel',
    type: 3,
    typeName: 'ENDORSER_TRANSACTION',
    senderMsp: 'Org1MSP',
    senderCertSubjectCn: 'User1@org1.example.com',
    senderCertSha256: 'd'.repeat(64),
    endorsers: ['Org1MSP', 'Org2MSP'],
    endorsementDetails: [
      {
        mspId: 'Org1MSP',
        certSubjectCn: 'peer0.org1.example.com',
        signatureLength: 71,
        signatureSha256: 'e'.repeat(64),
      },
    ],
    chaincodeName: 'carbon-chaincode',
    chaincodeVersion: '2.0',
    function: 'CreateTradeRecord',
    chaincodeResponse: { status: 200, message: 'OK' },
    args: ['CreateTradeRecord', 'TR-2026-001', '{"totalAmount":"500.00"}'],
    rwSetReads: [{ namespace: 'carbon-chaincode', key: 'TRADE/TR-2026-001', blockNum: 12, txNum: 0 }],
    rwSetWrites: [
      {
        namespace: 'carbon-chaincode',
        key: 'TRADE/TR-2026-001',
        isDelete: false,
        valueBytes: 128,
        valuePreview: '{"tradeNo":"TR-2026-001"}',
      },
    ],
    businessType: 'TRADE',
    businessNo: 'TR-2026-001',
    businessRef: {
      entityType: 'TRADE',
      entityId: 88,
      businessNo: 'TR-2026-001',
      dbFound: true,
      dbStatus: 2,
      dbCurrentTxHash: sampleTxHash,
      dbCurrentTxHashMatches: true,
      source: 'CHAIN_RECORD',
    },
    ...overrides,
  }
}

function mountDrawer(
  role: (typeof ROLE)[keyof typeof ROLE],
  props: Record<string, unknown> = {},
) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const appStore = useAppStore()
  appStore.role = role
  appStore.loggedIn = true
  appStore.username = role === ROLE.ADMIN ? 'admin' : 'regulator'

  return mount(ChainTxDetailDrawer, {
    props: {
      modelValue: true,
      txHash: sampleTxHash,
      ...props,
    },
    global: {
      plugins: [pinia],
      stubs,
    },
  })
}

describe('ChainTxDetailDrawer.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('does not fetch when drawer is closed', async () => {
    const wrapper = mountDrawer(ROLE.ADMIN, { modelValue: false })
    await flushPromises()

    expect(getTransactionByHash).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="chain-tx-detail-drawer"]').exists()).toBe(false)
    wrapper.unmount()
  })

  /**
   * 2026-12-07 合并精简：抽屉只保留 3 块业务信息。
   * 背书/证书/读写集/链码响应属于技术细节，已从 UI 移除（数据仍在后端，需要时再开）。
   */
  it('fetches transaction details with suppressErrorMessage: true and renders the 3 business sections', async () => {
    vi.mocked(getTransactionByHash).mockResolvedValueOnce(buildSampleDetail() as never)

    const wrapper = mountDrawer(ROLE.ADMIN, { showLocateButton: true })
    await flushPromises()

    expect(getTransactionByHash).toHaveBeenCalledWith(sampleTxHash, { suppressErrorMessage: true })
    expect(wrapper.find('[data-testid="tx-section-basic"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="tx-section-business"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="tx-section-local-check"]').exists()).toBe(true)
    // 技术细节块不得复活
    expect(wrapper.find('[data-testid="tx-section-identity"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="tx-section-chaincode"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="tx-section-rwset"]').exists()).toBe(false)

    const text = wrapper.text()
    expect(text).toContain(sampleTxHash)
    expect(text).toContain('CreateTradeRecord')
    expect(text).toContain('TR-2026-001')
    // 已删除的技术字段文本
    expect(text).not.toContain('User1@org1.example.com')
    expect(text).not.toContain('SHA-256')
    expect(text).not.toContain('Namespace')
    wrapper.unmount()
  })

  it('shows /admin/blockchain reconcile button only to ROLE.ADMIN and navigates with query', async () => {
    vi.mocked(getTransactionByHash).mockResolvedValueOnce(buildSampleDetail() as never)

    const wrapper = mountDrawer(ROLE.ADMIN)
    await flushPromises()

    const reconcileBtn = wrapper.find('[data-testid="tx-drawer-go-reconcile"]')
    expect(reconcileBtn.exists()).toBe(true)

    await reconcileBtn.trigger('click')
    expect(routerPushMock).toHaveBeenCalledWith({
      path: '/admin/blockchain',
      query: {
        tab: 'reconciliation',
        entityType: 'TRADE',
        keyword: 'TR-2026-001',
      },
    })
    expect(wrapper.emitted('update:modelValue')?.[0]).toEqual([false])
    wrapper.unmount()
  })

  it('hides /admin/blockchain reconcile button for ROLE.THIRD_PARTY while keeping search navigation', async () => {
    vi.mocked(getTransactionByHash).mockResolvedValueOnce(buildSampleDetail() as never)

    const wrapper = mountDrawer(ROLE.THIRD_PARTY)
    await flushPromises()

    expect(wrapper.find('[data-testid="tx-drawer-go-reconcile"]').exists()).toBe(false)

    const searchBtn = wrapper.find('[data-testid="tx-drawer-go-search"]')
    expect(searchBtn.exists()).toBe(true)
    await searchBtn.trigger('click')
    expect(routerPushMock).toHaveBeenCalledWith({
      path: '/search',
      query: {
        tab: 'trades',
        keyword: 'TR-2026-001',
      },
    })
    wrapper.unmount()
  })

  it('emits view-block and locate-tx actions cleanly', async () => {
    vi.mocked(getTransactionByHash).mockResolvedValueOnce(buildSampleDetail() as never)

    const wrapper = mountDrawer(ROLE.THIRD_PARTY, { showLocateButton: true })
    await flushPromises()

    await wrapper.find('[data-testid="tx-drawer-view-block"]').trigger('click')
    expect(wrapper.emitted('view-block')).toEqual([[13]])

    await wrapper.find('[data-testid="tx-drawer-locate-tx"]').trigger('click')
    expect(wrapper.emitted('locate-tx')).toEqual([[sampleTxHash]])
    wrapper.unmount()
  })

  it('renders honest notice when backend returns null (Mock mode or missing tx)', async () => {
    vi.mocked(getTransactionByHash).mockResolvedValueOnce(null)

    const wrapper = mountDrawer(ROLE.ADMIN)
    await flushPromises()

    expect(wrapper.find('[data-testid="tx-drawer-empty-or-mock"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('blockchain.txNotFoundOrMock')
    expect(wrapper.find('[data-testid="tx-section-basic"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('supports retry when loading transaction detail fails', async () => {
    vi.mocked(getTransactionByHash)
      .mockRejectedValueOnce(new Error('network error'))
      .mockResolvedValueOnce(buildSampleDetail() as never)

    const wrapper = mountDrawer(ROLE.ADMIN)
    await flushPromises()

    expect(wrapper.find('[data-testid="tx-drawer-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="tx-drawer-retry"]').exists()).toBe(true)

    await wrapper.find('[data-testid="tx-drawer-retry"]').trigger('click')
    await flushPromises()

    expect(getTransactionByHash).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="tx-drawer-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="tx-section-basic"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('renders missing optional fields as em-dash instead of zero', async () => {
    vi.mocked(getTransactionByHash).mockResolvedValueOnce(
      buildSampleDetail({
        blockNumber: undefined,
        timestampNanos: undefined,
        senderMsp: undefined,
        senderCertSubjectCn: undefined,
        senderCertSha256: undefined,
        endorsers: [],
        endorsementDetails: [],
        chaincodeResponse: undefined,
        args: [],
        rwSetReads: [],
        rwSetWrites: [],
        businessType: undefined,
        businessNo: undefined,
        businessRef: {
          entityType: null,
          entityId: null,
          businessNo: null,
          dbFound: false,
          dbStatus: null,
          dbCurrentTxHash: null,
          dbCurrentTxHashMatches: false,
          source: 'NONE',
        },
      }) as never,
    )

    const wrapper = mountDrawer(ROLE.ADMIN)
    await flushPromises()

    expect(wrapper.find('[data-testid="tx-drawer-view-block"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="tx-drawer-go-search"]').exists()).toBe(false)
    // 可选字段缺失一律渲染破折号，不填 0（0 是「确实是 0」）
    expect(wrapper.text()).toContain('—')
    wrapper.unmount()
  })

  it('copies transaction hash and shows success message', async () => {
    const writeText = vi.fn(() => Promise.resolve())
    const originalClipboardDesc = Object.getOwnPropertyDescriptor(navigator, 'clipboard')
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText },
      configurable: true,
    })
    vi.mocked(getTransactionByHash).mockResolvedValueOnce(buildSampleDetail() as never)

    const wrapper = mountDrawer(ROLE.ADMIN)
    try {
      await flushPromises()

      await wrapper.find('[data-testid="tx-drawer-copy-hash"]').trigger('click')
      await flushPromises()

      expect(writeText).toHaveBeenCalledWith(sampleTxHash)
      expect(ElMessage.success).toHaveBeenCalledWith('searchCenter.copySuccess')
    } finally {
      wrapper.unmount()
      if (originalClipboardDesc) {
        Object.defineProperty(navigator, 'clipboard', originalClipboardDesc)
      } else {
        Reflect.deleteProperty(navigator, 'clipboard')
      }
    }
  })
})
