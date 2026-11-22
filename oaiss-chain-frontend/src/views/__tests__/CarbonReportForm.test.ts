import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

vi.mock('../../api/carbon', () => ({
  getMyReports: vi.fn(() => Promise.resolve({ items: [], total: 0 })),
  createReport: vi.fn(() => Promise.resolve({ id: 1 })),
  updateReport: vi.fn(() => Promise.resolve({ id: 1 })),
  deleteReport: vi.fn(() => Promise.resolve()),
  submitReport: vi.fn(() => Promise.resolve()),
  getAiReportAnalysis: vi.fn(),
  getReport: vi.fn(),
  getPriorPeriodParams: vi.fn(),
  getIndustryBenchmarks: vi.fn(() => Promise.resolve([])),
}))

// 企业档案（企业名/行业）与基准值都要整体 mock：否则组件会 import 真实的
// request.ts 实例，测试随 axios 初始化漂移（且真实网络调用会静默超时）。
vi.mock('../../api/enterprise', () => ({
  getEnterpriseInfo: vi.fn(() =>
    Promise.resolve({ enterpriseName: '测试发电有限公司', industry: '电力生产' }),
  ),
}))

vi.mock('../../api/file', () => ({
  uploadFile: vi.fn(() => Promise.resolve({ objectName: 'obj-1', url: 'http://minio/obj-1', size: 2048 })),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
    ElMessageBox: { confirm: vi.fn(() => Promise.resolve()) },
  }
})

import CarbonReportForm from '../enterprise/CarbonReportForm.vue'
import TermTip from '../../components/TermTip.vue'
import { createReport, updateReport, getIndustryBenchmarks } from '../../api/carbon'
import { getEnterpriseInfo } from '../../api/enterprise'
import { ElMessage } from 'element-plus'

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /></div>' },
  'el-form': {
    template: '<form @submit.prevent><slot /></form>',
    methods: {
      validate() { return Promise.resolve(true) },
      resetFields() {},
    },
  },
  'el-form-item': { template: '<div class="el-form-item"><slot /></div>', props: ['label', 'prop'] },
  'el-input': {
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
    props: ['modelValue', 'type', 'placeholder', 'showPassword', 'clearable', 'rows', 'maxlength', 'showWordLimit'],
    emits: ['update:modelValue'],
  },
  'el-button': {
    template: '<button :disabled="loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'size', 'loading', 'link', 'plain', 'icon'],
    emits: ['click'],
  },
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type', 'closable'] },
  'el-input-number': {
    template: '<input class="el-input-number" :value="modelValue" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
    props: ['modelValue', 'min', 'max', 'step', 'precision', 'controls', 'placeholder', 'ariaLabel'],
    emits: ['update:modelValue', 'change'],
  },
  // 真实 el-tooltip 依赖 popper 定位；桩把 content 透成属性供断言
  'el-tooltip': {
    template: '<span class="el-tooltip" :data-content="content"><slot /></span>',
    props: ['content', 'placement', 'effect', 'showAfter', 'popperClass'],
  },
  // `data-width` 让「弹窗宽度未被拆分改动」可被直接断言（桩无组件 name，不能 findComponent）
  'el-dialog': {
    template: '<div class="el-dialog" v-if="modelValue" :data-width="width"><slot /><slot name="footer" /></div>',
    props: ['modelValue', 'title', 'width', 'destroyOnClose'],
    emits: ['update:modelValue'],
  },
  // clearable 的 el-select 被清空时 EP 会同时 emit update:modelValue('') 与 clear；
  // 桩复刻这两个事件，让「清空类型要连带清空凭证三字段」可被断言。
  'el-select': {
    template:
      '<select :value="modelValue" ' +
      '@change="$emit(\'update:modelValue\', $event.target.value); $event.target.value === \'\' && $emit(\'clear\')">' +
      '<slot /></select>',
    props: ['modelValue', 'placeholder', 'style', 'clearable'],
    emits: ['update:modelValue', 'change', 'clear'],
  },
  // 声明块的签发日期：value-format 原样透传，值仍由 v-model 双向绑定
  'el-date-picker': {
    template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
    props: ['modelValue', 'type', 'valueFormat', 'placeholder'],
    emits: ['update:modelValue'],
  },
  'el-option': {
    template: '<option :value="value"><slot /></option>',
    props: ['label', 'value'],
  },
  'el-alert': {
    // description 未给时不渲染分隔符，让「文案逐字等于」可以直接断言 DOM 文本
    template:
      '<div class="el-alert" :data-testid="$attrs[\'data-testid\']" :data-closable="String(closable)">' +
      '{{ description ? title + "|" + description : title }}</div>',
    props: ['title', 'description', 'type', 'closable', 'showIcon'],
    inheritAttrs: false,
  },
  'el-upload': {
    template: '<div class="el-upload"><slot /></div>',
    props: ['autoUpload', 'showFileList', 'accept', 'disabled', 'onChange'],
  },
  // 折叠组：桩必须把 `name` 渲染成属性，否则「默认展开项集合」无法从状态断言
  'el-collapse': {
    template: '<div class="el-collapse" :data-model-value="JSON.stringify(modelValue)"><slot /></div>',
    props: ['modelValue'],
    emits: ['update:modelValue'],
  },
  'el-collapse-item': {
    template: '<div class="el-collapse-item" :data-name="name"><slot name="title" /><slot /></div>',
    props: ['name', 'title'],
  },
}

/**
 * 挂载表单组件：直接给 props（不再经过列表页的「创建」按钮）。
 * `visible` 默认 true —— 表单模板只在 visible 为真时渲染弹窗内容。
 */
function mountForm(props: Record<string, unknown> = {}) {
  return mount(CarbonReportForm, {
    props: {
      visible: true,
      mode: 'create',
      reportId: null,
      initial: null,
      ...props,
    },
    global: {
      plugins: [createPinia()],
      stubs,
    },
  })
}

type ComponentVm = {
  onSubmitForm: () => Promise<void>
  onAttachmentUpload: (options: { file: File }) => Promise<void>
  formModel: Record<string, unknown>
  // 三个折叠项（断言状态而非数 DOM）
  activeGroups: string[]
  COLLAPSE_GROUPS: string[]
  badgedGroups: string[]
  // 本期两数
  fossilEmission: number | null
  scope2Emission: number | null
  twoNumberTouched: boolean
  gridFactor: number | undefined
  scope2Computed: number | null
  scope2Formula: string
  twoNumberEmissionData: string
  measuredFieldKeys: string[]
  resetMeasuredLayer: () => void
  // 数据来源声明（REQ-S2-02 / D-19-01）
  DATA_SOURCE_TYPE: Record<string, string>
  dataSourceType: string
  dataSourceVoucherNo: string
  dataSourceIssuer: string
  dataSourceIssuedOn: string
  dataSourceEditing: boolean
  dataSourceDeclaration: Record<string, unknown> | null
  resetDataSourceDeclaration: () => void
  // 企业档案 / 基准值
  enterpriseProfile: { enterpriseName: string; industry: string } | null
  enterpriseProfileUnavailable: boolean
  enterpriseCategory: string | null
  enterpriseCategoryMissing: boolean
  enterpriseCategoryLabel: string
  categoryMissingText: string
  intensityLine: string | null
  benchmarks: Array<Record<string, unknown>>
  benchmarksUnavailable: boolean
  benchmarkRows: Array<{ unitType: string; cells: Array<{ year: number; value: number | null; unit: string }> }>
  benchmarkNeedsUnitType: boolean
  BENCHMARK_YEARS: number[]
  unitTypeLabel: string
  // 口径（系统写入 + 只读反解）
  methodLabel: (raw: string | null | undefined) => string
  rawMethodText: string
  showLegacyRaw: boolean
  METHOD_CODE: Record<string, string>
}

const vmOf = (wrapper: ReturnType<typeof mountForm>) => wrapper.vm as unknown as ComponentVm

type ParsedTwoNumber = {
  scope1?: number
  scope2?: Array<{ name: string; activity_data: number; emission_factor: number }>
  nationalStandardInputs?: Record<string, unknown>
  dataSource?: Record<string, unknown>
}

const parsePayload = (vm: ComponentVm): ParsedTwoNumber =>
  JSON.parse(vm.formModel.emissionData as string) as ParsedTwoNumber

describe('CarbonReportForm.vue（Phase 20 两数表单）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(getIndustryBenchmarks).mockResolvedValue([] as never)
    vi.mocked(getEnterpriseInfo).mockResolvedValue({
      enterpriseName: '测试发电有限公司',
      industry: '电力生产',
    } as never)
  })

  it('组件正确渲染，弹窗宽度逐字保留 760px（拆分不改变宽度契约）', async () => {
    const wrapper = mountForm()
    await flushPromises()
    expect(wrapper.exists()).toBe(true)
    expect(wrapper.find('.el-dialog').attributes('data-width')).toBe('760px')
    wrapper.unmount()
  })

  it('收敛后：25 参入口全部不可见，两个数字输入是唯一排放录入面（判据 1 / D-20-05）', async () => {
    const wrapper = mountForm()
    await flushPromises()

    const dialog = wrapper.find('.el-dialog')
    expect(dialog.exists()).toBe(true)
    // 三列估算器（更早的阶段已删）与 25 参入口都不得复活
    expect(dialog.find('[data-testid="structured-emission"]').exists()).toBe(false)
    expect(dialog.find('[data-testid="structured-total"]').exists()).toBe(false)
    expect(dialog.html()).not.toContain('按项目填写')
    for (const id of ['json-emission-editor', 'create-emission', 'template-export', 'template-import']) {
      expect(dialog.find(`[data-testid="${id}"]`).exists()).toBe(false)
    }

    // 唯一排放录入面：两个数字
    expect(dialog.find('[data-testid="two-number-scope1"]').exists()).toBe(true)
    expect(dialog.find('[data-testid="two-number-scope2"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('两数填数后自动生成 JSON 载荷（buildTwoNumberEmissionData 是唯一构造器）', async () => {
    const wrapper = mountForm()
    await flushPromises()

    const vm = vmOf(wrapper)
    vm.formModel.title = '2026-Q1 报告'
    vm.formModel.periodYear = 2026
    vm.formModel.periodQuarter = 1
    vm.formModel.accountingPeriod = '2026-Q1'
    vm.fossilEmission = 2000
    vm.scope2Emission = 42083.1142
    await flushPromises()
    await wrapper.vm.$nextTick()

    const parsed = parsePayload(vm)
    // 标量 scope1（不是数组）+ 一行 scope2 + 因子三要素
    expect(parsed.scope1).toBe(2000)
    expect(parsed.scope2?.[0].activity_data).toBe(42083.1142)
    expect(parsed.scope2?.[0].emission_factor).toBe(0.5703)
    expect(parsed.nationalStandardInputs?.gridFactorYear).toBe(2022)
    // 25 参形状的模板类型不得复活
    expect(parsed.nationalStandardInputs?.templateType).toBeUndefined()
    wrapper.unmount()
  })

  it('提交只走 createReport({ emissionData: 两数构造的 JSON })', async () => {
    vi.mocked(createReport).mockResolvedValueOnce({ id: 88 } as never)
    const wrapper = mountForm()
    await flushPromises()

    const vm = vmOf(wrapper)
    vm.formModel.title = 'R1'
    vm.formModel.periodYear = 2026
    vm.formModel.periodQuarter = 1
    vm.formModel.accountingPeriod = '2026-Q1'
    vm.fossilEmission = 2000
    vm.scope2Emission = 100
    await flushPromises()

    await vm.onSubmitForm()
    await flushPromises()

    expect(createReport).toHaveBeenCalled()
    const payload = vi.mocked(createReport).mock.calls[0][0] as { emissionData: string }
    const parsed = JSON.parse(payload.emissionData) as ParsedTwoNumber
    expect(parsed.scope1).toBe(2000)
    wrapper.unmount()
  })

  /* ==================== 两个数字块（判据 1 / 判据 2 / D-20-03 / D-20-04） ==================== */

  describe('两个数字块（D-20-03 / D-20-04）', () => {
    it('D-20-03 计数：排放与配额类可编辑输入恰好 4 个，元信息不计入', async () => {
      const wrapper = mountForm()
      await flushPromises()

      // 计数口径（D-20-03）：排放两项 + 配额两项。逐个 testid 计数而不是合并成一个
      // grep——合并只能给出「至少一个匹配」，无法表达「每一类各恰好一次」。
      const counted = [
        'two-number-scope1',
        'two-number-scope2',
        'create-output-quantity',
        'create-unit-type',
      ]
      let total = 0
      for (const id of counted) {
        const hits = wrapper.findAll(`[data-testid="${id}"]`)
        expect(hits).toHaveLength(1)
        total += hits.length
      }
      expect(total).toBe(4)

      // 元信息三项必须存在，但明确不在计数口径内
      for (const id of ['create-title', 'create-report-type', 'create-period-year', 'create-period-quarter']) {
        expect(wrapper.find(`[data-testid="${id}"]`).exists()).toBe(true)
        expect(counted).not.toContain(id)
      }
      wrapper.unmount()
    })

    it('两个数字各带一张单据徽标，且中间有解释「为什么不同源」的横向说明带', async () => {
      const wrapper = mountForm()
      await flushPromises()

      // 单据徽标必须是表单内局部 span（ParameterSourceTag 的 layer 必须是 PARAM_LAYER 成员）
      expect(wrapper.findAll('.doc-chip--report')).toHaveLength(1)
      expect(wrapper.findAll('.doc-chip--bill')).toHaveLength(1)
      expect(wrapper.find('.doc-chip--report').text()).toBe('《核查报告》')
      expect(wrapper.find('.doc-chip--bill').text()).toBe('电费结算单')

      // 出处提示各自逐字到位
      expect(wrapper.text()).toContain('抄《核查报告》→「核查结论 2. 排放量确认」→「化石燃料燃烧排放量」')
      expect(wrapper.text()).toContain('从电费结算单的「本期购电量」取')

      // 横向说明带：D-20-04 的核心解释
      const gapNote = wrapper.find('[data-testid="two-number-gap-note"]')
      expect(gapNote.exists()).toBe(true)
      expect(gapNote.text()).toContain('核查报告里没有净购入电力这一项')
      wrapper.unmount()
    })

    it('五层的 testid 与 25 参锚点在 DOM 中全部不存在（D-20-05 整层不渲染）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      for (const id of [
        'layer-carriedOver',
        'layer-systemPreset',
        'layer-derived',
        'layer-exact',
        'layer-json',
        'json-emission-editor',
        'json-manually-edited',
        'create-emission',
        'template-export',
        'template-import',
        'measured-fuel-rawCoal',
        'measured-rawCoal-fc',
        'measured-rawCoal-carbon',
        'measured-rawCoal-ncv',
        'measured-electricity-factor',
        'derived-layer',
        'system-preset-layer',
        'prior-source-section',
        'exact-layer',
      ]) {
        expect(wrapper.find(`[data-testid="${id}"]`).exists()).toBe(false)
      }
      // 三个折叠项仍在
      expect(wrapper.find('[data-testid="layer-measured"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('算式行三态：待填写 / 有值 / 永不显示「= 0」', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
      const formula = () => wrapper.find('[data-testid="two-number-formula"]').text()

      // 电量为空 → 待填写（不是「= 0」）
      expect(formula()).toContain('待填写')
      expect(formula()).toContain('0.5703')
      expect(formula()).not.toContain('= 0')

      // 有电量 → 算式给出因子与格式化后的范围二
      vm.fossilEmission = 2000
      vm.scope2Emission = 42083.1142
      await flushPromises()
      await wrapper.vm.$nextTick()
      expect(formula()).toContain('0.5703')
      expect(formula()).toContain('24,000')
      expect(formula()).not.toContain('待填写')
      expect(formula()).not.toContain('= 0')
      // 因子出处脚注同屏在列
      expect(wrapper.find('[data-testid="two-number-factor-note"]').text()).toContain('2022 年度全国电网平均排放因子')
      wrapper.unmount()
    })

    it('禁用术语在表单内零出现（NCV / CC / 碳氧化率 / 基准值 / 收到基 / 干燥基 / 低位发热量）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.html()).not.toMatch(/NCV|碳氧化率|基准值|收到基|干燥基|低位发热量/)
      // `CC` 不做裸串断言（易误伤），改断言表单内不存在对应术语的 TermTip
      const terms = wrapper.findAllComponents(TermTip).map((tip) => tip.props('term'))
      expect(terms).not.toContain('cc')
      expect(terms).not.toContain('ncv')
      expect(terms).not.toContain('of')
      wrapper.unmount()
    })

    it('measuredFieldKeys 只声明排放两项（配额两项在 DOM 计数里单独断言）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(vmOf(wrapper).measuredFieldKeys).toEqual(['fossilEmission', 'purchasedElectricity'])
      wrapper.unmount()
    })
  })

  /* ==================== 数据来源声明（REQ-S2-02 / D-19-01） ==================== */

  describe('数据来源声明（REQ-S2-02 / D-19-01）', () => {
    const setScope1 = async (wrapper: ReturnType<typeof mountForm>, value: number) => {
      vmOf(wrapper).fossilEmission = value
      await flushPromises()
      await wrapper.vm.$nextTick()
    }

    it('初始只渲染一个来源类型下拉，凭证三字段全部不存在', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="two-number-datasource"]').exists()).toBe(true)
      expect(wrapper.findAll('[data-testid="source-type"]')).toHaveLength(1)
      expect(wrapper.find('[data-testid="source-voucher-no"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="source-issuer"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="source-issued-on"]').exists()).toBe(false)
      // 提示行默认可见（说明「不填也能保存草稿」）
      expect(wrapper.find('[data-testid="source-hint"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('数据来源块是普通块而不是折叠项：COLLAPSE_GROUPS 仍是 3 项', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(vmOf(wrapper).COLLAPSE_GROUPS).toHaveLength(3)
      // 折叠项容器内不含数据来源块（它在 el-collapse 之外）
      expect(wrapper.find('.el-collapse [data-testid="two-number-datasource"]').exists()).toBe(false)
      wrapper.unmount()
    })

    it('D-20-03 计数防线：来源下拉存在但不计入「排放与配额 4 项」', async () => {
      const wrapper = mountForm()
      await flushPromises()

      // 声明不是测量值（D-20-03），所以 source-type 虽是可编辑控件，也不进这个集合
      const counted = [
        'two-number-scope1',
        'two-number-scope2',
        'create-output-quantity',
        'create-unit-type',
      ]
      expect(wrapper.find('[data-testid="source-type"]').exists()).toBe(true)
      expect(counted).not.toContain('source-type')
      expect(counted).toHaveLength(4)
      wrapper.unmount()
    })

    it('选来源类型后凭证三字段出现，dataSource 只有 type 一键', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      await setScope1(wrapper, 2000)
      vm.dataSourceType = 'THIRD_PARTY_REPORT'
      await wrapper.vm.$nextTick()

      expect(vm.dataSourceEditing).toBe(true)
      expect(wrapper.find('[data-testid="source-voucher-no"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="source-issuer"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="source-issued-on"]').exists()).toBe(true)

      // 只选了类型：载荷里的 dataSource 就是 {"type": ...}
      expect(parsePayload(vm).dataSource).toEqual({ type: 'THIRD_PARTY_REPORT' })
      wrapper.unmount()
    })

    it('凭证编号不做任何格式校验：晋环核告〔2026〕-0123 原样通过且键序固定', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      await setScope1(wrapper, 2000)
      vm.dataSourceType = 'THIRD_PARTY_REPORT'
      vm.dataSourceVoucherNo = '晋环核告〔2026〕-0123'
      vm.dataSourceIssuer = '山西省生态环境厅'
      vm.dataSourceIssuedOn = '2026-03-15'
      await wrapper.vm.$nextTick()

      const dataSource = parsePayload(vm).dataSource!
      // 全角括号与连字符原样通过——任何正则都会误拒这种真实编号（D-19-01）
      expect(dataSource.voucherNo).toBe('晋环核告〔2026〕-0123')
      expect(dataSource.issuer).toBe('山西省生态环境厅')
      expect(dataSource.issuedOn).toBe('2026-03-15')
      // 键序即签名载荷键序（后端 JsonNode.toString()）
      expect(Object.keys(dataSource)).toEqual(['type', 'voucherNo', 'issuer', 'issuedOn'])
      wrapper.unmount()
    })

    it('清空来源类型：dataSource 键从载荷消失，凭证三字段从 DOM 消失', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      await setScope1(wrapper, 2000)
      vm.dataSourceType = 'THIRD_PARTY_REPORT'
      vm.dataSourceVoucherNo = '晋环核告〔2026〕-0123'
      await wrapper.vm.$nextTick()
      expect(Object.prototype.hasOwnProperty.call(parsePayload(vm), 'dataSource')).toBe(true)

      // 走 el-select 的 @clear（clearable 清空）：四个字段必须同批清空
      vm.dataSourceType = ''
      vm.resetDataSourceDeclaration()
      await wrapper.vm.$nextTick()

      expect(Object.prototype.hasOwnProperty.call(parsePayload(vm), 'dataSource')).toBe(false)
      expect(vm.dataSourceVoucherNo).toBe('')
      expect(wrapper.find('[data-testid="source-voucher-no"]').exists()).toBe(false)
      wrapper.unmount()
    })

    it('只填凭证不选类型：dataSource 键完全不出现（buildDataSource 返回 null）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      await setScope1(wrapper, 2000)
      vm.dataSourceVoucherNo = '晋环核告〔2026〕-0123'
      vm.dataSourceIssuer = '山西省生态环境厅'
      await wrapper.vm.$nextTick()

      expect(vm.dataSourceDeclaration).toBeNull()
      expect(Object.prototype.hasOwnProperty.call(parsePayload(vm), 'dataSource')).toBe(false)
      wrapper.unmount()
    })

    it('未声明来源时载荷键集与 20-02 完全相同（dataSource 是唯一增量的键）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.fossilEmission = 2000
      vm.scope2Emission = 42083.1142
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(Object.keys(parsePayload(vm))).toEqual(['scope1', 'scope2', 'nationalStandardInputs'])
      wrapper.unmount()
    })

    it('声明随提交进入后端：createReport 收到的 dataSource.type 与实际选择一致', async () => {
      vi.mocked(createReport).mockResolvedValueOnce({ id: 91 } as never)
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.title = 'R-来源'
      vm.formModel.periodYear = 2026
      vm.formModel.periodQuarter = 1
      vm.formModel.accountingPeriod = '2026-Q1'
      vm.fossilEmission = 2000
      vm.dataSourceType = 'METERED'
      await flushPromises()
      await wrapper.vm.$nextTick()

      await vm.onSubmitForm()
      await flushPromises()

      expect(createReport).toHaveBeenCalled()
      const payload = vi.mocked(createReport).mock.calls[0][0] as { emissionData: string }
      const parsed = JSON.parse(payload.emissionData) as ParsedTwoNumber
      expect(parsed.dataSource?.type).toBe('METERED')
      wrapper.unmount()
    })
  })

  /* ==================== 两数块 → emissionData 接线 ==================== */

  describe('两数块接线到 emissionData（REQ-S2-01 / T-20-05）', () => {
    it('填两个数后载荷可 parse：scope1 是标量、scope2 带 activity_data 与因子', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.fossilEmission = 2000
      vm.scope2Emission = 42083.1142
      await flushPromises()
      await wrapper.vm.$nextTick()

      const parsed = parsePayload(vm)
      expect(parsed.scope1).toBe(2000)
      expect(Array.isArray(parsed.scope1)).toBe(false)
      expect(parsed.scope2).toHaveLength(1)
      expect(parsed.scope2?.[0].name).toBe('净购入电力')
      expect(parsed.scope2?.[0].activity_data).toBe(42083.1142)
      expect(parsed.scope2?.[0].emission_factor).toBe(0.5703)
      expect(parsed.nationalStandardInputs?.gridFactorYear).toBe(2022)
      expect(parsed.nationalStandardInputs?.gridFactorSource).toBeTruthy()
      wrapper.unmount()
    })

    it('只填范围一、不填电量时载荷没有 scope2 键与 purchasedElectricity', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.fossilEmission = 2000
      await flushPromises()
      await wrapper.vm.$nextTick()

      const parsed = parsePayload(vm)
      expect(parsed.scope1).toBe(2000)
      expect(parsed.scope2).toBeUndefined()
      expect(parsed.nationalStandardInputs?.purchasedElectricity).toBeUndefined()
      wrapper.unmount()
    })

    it('清空电量后 scope2 键随之消失，不残留上一次的行', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.fossilEmission = 2000
      vm.scope2Emission = 500
      await flushPromises()
      await wrapper.vm.$nextTick()
      expect(parsePayload(vm).scope2).toHaveLength(1)

      vm.scope2Emission = null
      await flushPromises()
      await wrapper.vm.$nextTick()
      expect(parsePayload(vm).scope2).toBeUndefined()
      wrapper.unmount()
    })

    it('范围一为 0 时 emissionData 是空串（不写 scope1: 0，不产零排放草稿）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.fossilEmission = 0
      vm.scope2Emission = 500
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(vm.formModel.emissionData).toBe('')
      wrapper.unmount()
    })

    it('范围一为 0 时提交被拦截：不调用 createReport，并提示 scope1Required（T-20-05）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.title = 'R1'
      vm.formModel.periodYear = 2026
    vm.formModel.periodQuarter = 1
    vm.formModel.accountingPeriod = '2026-Q1'
      vm.fossilEmission = 0
      await flushPromises()

      await vm.onSubmitForm()
      await flushPromises()

      expect(createReport).not.toHaveBeenCalled()
      expect(ElMessage.error).toHaveBeenCalledWith('请填写大于 0 的化石燃料燃烧排放量')
      wrapper.unmount()
    })
  })

  /* ==================== 组件契约 ==================== */

  describe('拆分后的组件契约', () => {
    it('既有 data-testid 保留，25 参锚点已移除', async () => {
      const wrapper = mountForm()
      await flushPromises()

      for (const id of [
        'create-period-year',
        'create-period-quarter',
        'create-output-quantity',
        'create-unit-type',
        'create-title',
        'create-report-type',
        'two-number-scope1',
        'two-number-scope2',
        'two-number-formula',
        'two-number-gap-note',
        'create-attachments',
        'calc-method-readonly',
      ]) {
        expect(wrapper.find(`[data-testid="${id}"]`).exists()).toBe(true)
      }
      // 口径输入框已删除，只剩只读标签
      expect(wrapper.find('[data-testid="create-method"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="calc-method-tag"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('创建态提交走 POST（createReport），并发出 saved 与 update:visible=false', async () => {
      vi.mocked(createReport).mockResolvedValueOnce({ id: 77 } as never)
      const wrapper = mountForm()
      await flushPromises()

      const vm = vmOf(wrapper)
      vm.formModel.title = 'R1'
      vm.formModel.periodYear = 2026
    vm.formModel.periodQuarter = 1
    vm.formModel.accountingPeriod = '2026-Q1'
      vm.fossilEmission = 2000
      await flushPromises()

      await vm.onSubmitForm()
      await flushPromises()

      expect(createReport).toHaveBeenCalledTimes(1)
      expect(updateReport).not.toHaveBeenCalled()
      expect(wrapper.emitted('saved')?.[0]?.[0]).toEqual({ id: 77 })
      expect(wrapper.emitted('update:visible')?.[0]?.[0]).toBe(false)
      wrapper.unmount()
    })

    it('编辑态提交走 PUT（updateReport），reportId 从 props 取得', async () => {
      vi.mocked(updateReport).mockResolvedValueOnce({ id: 5 } as never)
      const wrapper = mountForm({
        mode: 'edit',
        reportId: 5,
        initial: { id: 5, title: '旧报告', accountingPeriod: '2024-Q1', reportType: 1 },
      })
      await flushPromises()

      const vm = vmOf(wrapper)
      // 编辑态未触碰两数时，存量载荷（此处为空）不被清空规则误伤；补一个合法载荷后提交
      vm.fossilEmission = 1500
      vm.twoNumberTouched = true
      await flushPromises()

      await vm.onSubmitForm()
      await flushPromises()

      expect(updateReport).toHaveBeenCalledTimes(1)
      expect(vi.mocked(updateReport).mock.calls[0][0]).toBe(5)
      expect(createReport).not.toHaveBeenCalled()
      // 编辑态标题来自 initial，而不是被 openAddDialog 的清空逻辑覆盖
      const payload = vi.mocked(updateReport).mock.calls[0][1] as { title: string }
      expect(payload.title).toBe('旧报告')
      wrapper.unmount()
    })

    it('创建态收到草稿 initial 时原样保留 emissionData（localStorage 消费路径）', async () => {
      const wrapper = mountForm({
        mode: 'create',
        initial: { title: '缓存的草稿', accountingPeriod: '2024-Q2', emissionData: '{"scope1":[]}' },
      })
      await flushPromises()

      const vm = vmOf(wrapper)
      expect(vm.formModel.title).toBe('缓存的草稿')
      expect(vm.formModel.accountingPeriod).toBe('2024-Q2')
      // 草稿载荷原样保留：两数未触碰前不覆盖
      expect(vm.formModel.emissionData).toBe('{"scope1":[]}')
      wrapper.unmount()
    })

    it('附件上传写入 attachments JSON 并保留 SHA-256 指纹', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const file = new File(['hello'], 'invoice.pdf')
      await vmOf(wrapper).onAttachmentUpload({ file })
      await flushPromises()

      const vm = vmOf(wrapper)
      const attachments = JSON.parse(vm.formModel.attachments as string) as Array<Record<string, unknown>>
      expect(attachments).toHaveLength(1)
      expect(attachments[0].name).toBe('invoice.pdf')
      expect(attachments[0].objectName).toBe('obj-1')
      expect(typeof attachments[0].hash).toBe('string')
      wrapper.unmount()
    })
  })

  /* ==================== 三个折叠项（D-20-05） ==================== */

  describe('三个折叠项（D-20-05）', () => {
    it('恰好 3 个折叠项，全部是参数层：measured → enterpriseProfile → quotaOptional', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.COLLAPSE_GROUPS).toHaveLength(3)
      expect(vm.COLLAPSE_GROUPS).toEqual(['measured', 'enterpriseProfile', 'quotaOptional'])
      // 三个折叠项都是参数层，都带层徽标
      expect(vm.badgedGroups).toHaveLength(3)
      expect(vm.badgedGroups).toEqual(['measured', 'enterpriseProfile', 'quotaOptional'])
      wrapper.unmount()
    })

    it('默认只展开本期两数（D-15-02 的默认展开态刻意保持不变）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(vmOf(wrapper).activeGroups).toEqual(['measured'])
      wrapper.unmount()
    })

    it('选定核算周期后展开集合仍是 [measured]（不再有 carriedOver 自动展开）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.periodYear = 2026
      vm.formModel.periodQuarter = 1
      await flushPromises()
      await wrapper.vm.$nextTick()
      await flushPromises()

      expect(vm.activeGroups).toEqual(['measured'])
      wrapper.unmount()
    })

    it('下标断言：enterpriseProfile 在第二、quotaOptional 在第三，无 exact / json 位', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.COLLAPSE_GROUPS[0]).toBe('measured')
      // enterpriseProfile 必须留在第二位（REQ-P-01 / REQ-P-02：企业档案与三年强度参考表）
      expect(vm.COLLAPSE_GROUPS[1]).toBe('enterpriseProfile')
      expect(vm.COLLAPSE_GROUPS[2]).toBe('quotaOptional')
      expect(vm.COLLAPSE_GROUPS).not.toContain('exact')
      expect(vm.COLLAPSE_GROUPS).not.toContain('json')
      wrapper.unmount()
    })

    it('企业档案仍是折叠项（不是普通只读块），三个 item 都渲染 title 槽', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const items = wrapper.findAll('.el-collapse-item')
      expect(items).toHaveLength(3)
      expect(items.map((item) => item.attributes('data-name'))).toEqual([
        'measured',
        'enterpriseProfile',
        'quotaOptional',
      ])
      wrapper.unmount()
    })
  })

  /* ==================== 报告类型 ↔ 核算周期（REQ-S2-03 / UI-SPEC §5） ==================== */

  describe('报告类型 ↔ 核算周期（REQ-S2-03）', () => {
    it('季度 → 年度：季度 select 移除、同槽位渲染「全年」chip、periodQuarter 置 0', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      // 初始（类型=季度）：季度下拉可见，选项只有 Q1..Q4（不含 value 0）
      expect(wrapper.find('[data-testid="create-period-quarter"]').exists()).toBe(true)
      const quarterValues = wrapper
        .findAll('[data-testid="create-period-quarter"] option')
        .map((option) => (option.element as HTMLOptionElement).value)
      expect(quarterValues).toEqual(['1', '2', '3', '4'])
      expect(quarterValues).not.toContain('0')

      vm.formModel.reportType = 2
      await flushPromises()
      await wrapper.vm.$nextTick()

      // v-if 移除，不是 disabled —— 控件根本不存在
      expect(wrapper.find('[data-testid="create-period-quarter"]').exists()).toBe(false)
      const chip = wrapper.find('[data-testid="quarter-annual-chip"]')
      expect(chip.exists()).toBe(true)
      expect(chip.text()).toBe('全年')
      expect(vm.formModel.periodQuarter).toBe(0)
      // 年度模式只清季度、不动年份
      expect(vm.formModel.periodYear).toBeNull()
      wrapper.unmount()
    })

    it('年度 → 季度：季度下拉重新渲染，periodQuarter 清空为 null（不恢复上一次的 Q）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.periodYear = 2026
      vm.formModel.periodQuarter = 3
      await flushPromises()

      vm.formModel.reportType = 2
      await flushPromises()
      expect(vm.formModel.periodQuarter).toBe(0)
      expect(vm.formModel.accountingPeriod).toBe('2026')

      vm.formModel.reportType = 1
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(vm.formModel.periodQuarter).toBeNull()
      expect(vm.formModel.accountingPeriod).toBe('')
      expect(wrapper.find('[data-testid="create-period-quarter"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="quarter-annual-chip"]').exists()).toBe(false)
      wrapper.unmount()
    })

    it('年度 + 年份：accountingPeriod 拼成 2026（syncAccountingPeriod 的年度分支）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.periodYear = 2026
      vm.formModel.periodQuarter = 3
      await flushPromises()
      expect(vm.formModel.accountingPeriod).toBe('')

      // 切到年度：watcher 置 quarter=0 并调 syncAccountingPeriod，产出纯年份
      vm.formModel.reportType = 2
      await flushPromises()

      expect(vm.formModel.periodQuarter).toBe(0)
      expect(vm.formModel.accountingPeriod).toBe('2026')
      wrapper.unmount()
    })

    it('「年度 + Q2」不可达：手工把 periodQuarter 置 2 后提交被拦截', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.title = 'R1'
      vm.formModel.reportType = 2
      await flushPromises()
      vm.formModel.periodYear = 2026
      vm.formModel.accountingPeriod = '2026'
      vm.fossilEmission = 2000
      await flushPromises()

      // 绕过 UI 直接造非法组合（模拟草稿回填/未来快捷入口）
      vm.formModel.periodQuarter = 2
      await flushPromises()

      await vm.onSubmitForm()
      await flushPromises()

      expect(createReport).not.toHaveBeenCalled()
      expect(ElMessage.error).toHaveBeenCalledWith('请输入核算周期')
      wrapper.unmount()
    })

    it('「季度 + 全年」不可达：季度下拉的选项集合里没有 value=0', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const values = wrapper
        .findAll('[data-testid="create-period-quarter"] option')
        .map((option) => (option.element as HTMLOptionElement).value)
      expect(values).not.toContain('0')
      expect(values).toHaveLength(4)
      wrapper.unmount()
    })

    it('季度 + 未选季度时提交被拦截（accountingPeriod 与 periodQuarter 双层口径一致）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.title = 'R1'
      vm.formModel.reportType = 1
      vm.formModel.periodYear = 2026
      vm.formModel.accountingPeriod = '2026'
      vm.formModel.periodQuarter = null
      vm.fossilEmission = 2000
      await flushPromises()

      await vm.onSubmitForm()
      await flushPromises()

      expect(createReport).not.toHaveBeenCalled()
      expect(ElMessage.error).toHaveBeenCalledWith('请输入核算周期')
      wrapper.unmount()
    })
  })

  /* ==================== 类别缺失横幅与核算口径（D-20-00 / D-20-01） ==================== */

  describe('类别缺失横幅与核算口径（D-20-00 / D-20-01）', () => {
    it('未标注类别 + industry 不含「制造」→ 未分类文案，档案层不出口径行', async () => {
      vi.mocked(getEnterpriseInfo).mockResolvedValueOnce({
        enterpriseName: '某发电公司',
        industry: '电力生产',
        enterpriseCategory: null,
      } as never)

      const wrapper = mountForm()
      await flushPromises()

      const banner = wrapper.find('[data-testid="two-number-category-missing"]')
      expect(banner.exists()).toBe(true)
      expect(banner.text()).toBe('未标注企业类别，暂按发电口径；请联系管理员在签发准入证书时补全')
      // 不可关闭（closable=false）：关掉后用户再也看不到口径来源
      expect(banner.attributes('data-closable')).toBe('false')
      // 未标注时档案层不出口径行（顶层横幅已经解释了降级，两处同说会重复）
      expect(wrapper.find('[data-testid="profile-enterprise-category"]').exists()).toBe(false)
      wrapper.unmount()
    })

    it('未标注类别 + industry 含「制造」→ 制造业文案，且同一降级路径仍可提交', async () => {
      vi.mocked(getEnterpriseInfo).mockResolvedValueOnce({
        enterpriseName: '某制造公司',
        industry: '制造业',
        enterpriseCategory: null,
      } as never)
      vi.mocked(createReport).mockResolvedValueOnce({ id: 95 } as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      const banner = wrapper.find('[data-testid="two-number-category-missing"]')
      expect(banner.exists()).toBe(true)
      expect(banner.text()).toBe('当前行业不在发电 / 电网两套口径内，两数填报可能不适用；如需调整请联系管理员')

      // 同一降级路径：不阻断。两数填上后提交照常发生
      vm.formModel.title = 'R1'
      vm.formModel.periodYear = 2026
      vm.formModel.periodQuarter = 1
      vm.formModel.accountingPeriod = '2026-Q1'
      vm.fossilEmission = 2000
      await flushPromises()
      await vm.onSubmitForm()
      await flushPromises()

      expect(createReport).toHaveBeenCalledTimes(1)
      wrapper.unmount()
    })

    it('已标注 POWER_GRID → 横幅消失，档案层口径行显示「电网企业」', async () => {
      vi.mocked(getEnterpriseInfo).mockResolvedValueOnce({
        enterpriseName: '某电网公司',
        industry: '电网',
        enterpriseCategory: 'POWER_GRID',
      } as never)

      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="two-number-category-missing"]').exists()).toBe(false)
      const row = wrapper.find('[data-testid="profile-enterprise-category"]')
      expect(row.exists()).toBe(true)
      expect(row.text()).toBe('电网企业')
      wrapper.unmount()
    })

    it('已标注 POWER_GEN → 口径行显示「发电企业」', async () => {
      vi.mocked(getEnterpriseInfo).mockResolvedValueOnce({
        enterpriseName: '某发电公司',
        industry: '电力生产',
        enterpriseCategory: 'POWER_GEN',
      } as never)

      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="two-number-category-missing"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="profile-enterprise-category"]').text()).toBe('发电企业')
      wrapper.unmount()
    })

    it('档案接口失败时不渲染横幅（避免与「档案暂不可用」互相矛盾）', async () => {
      vi.mocked(getEnterpriseInfo).mockRejectedValueOnce(new Error('boom'))

      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="profile-unavailable"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="two-number-category-missing"]').exists()).toBe(false)
      wrapper.unmount()
    })

    it('横幅位于 el-form 之前（口径说明在表单上方，不在表单内）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const banner = wrapper.find('[data-testid="two-number-category-missing"]')
      const form = wrapper.find('form')
      expect(banner.exists()).toBe(true)
      expect(form.exists()).toBe(true)
      // DOM 顺序：横幅节点不能出现在 form 内部
      expect(banner.element.closest('form')).toBeNull()
      wrapper.unmount()
    })
  })

  /* ==================== 强度参考前移（UI-SPEC §7） ==================== */

  describe('配额层强度参考（UI-SPEC §7）', () => {
    const bench = (unitType: string, year: number, value: number) => ({
      industryCode: 'POWER',
      unitType,
      benchmarkYear: year,
      benchmarkKind: 'GENERATION_BENCHMARK',
      benchmarkValue: value,
      benchmarkUnit: 'tCO2/MWh',
    })

    it('未选机组类型 → 引导语（不渲染空表/空串）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const line = wrapper.find('[data-testid="quota-intensity-line"]')
      expect(line.exists()).toBe(true)
      expect(line.text()).toBe('选择机组类型后显示同类机组平均排放强度')
      wrapper.unmount()
    })

    it('已选机组类型且该年度有值 → 含机型、年度、数值与 tCO₂/MWh', async () => {
      vi.mocked(getIndustryBenchmarks).mockResolvedValueOnce([
        bench('I', 2026, 0.7902),
      ] as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.periodYear = 2026
      vm.formModel.unitType = 'I'
      await flushPromises()
      await wrapper.vm.$nextTick()

      const line = wrapper.find('[data-testid="quota-intensity-line"]')
      expect(line.exists()).toBe(true)
      expect(line.text()).toContain('I')
      expect(line.text()).toContain('2026')
      expect(line.text()).toContain('0.7902')
      expect(line.text()).toContain('tCO₂/MWh')
      wrapper.unmount()
    })

    it('强度参考接口失败 → 「强度参考暂不可用」，不阻塞填报', async () => {
      vi.mocked(getIndustryBenchmarks).mockRejectedValueOnce(new Error('boom'))

      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="quota-intensity-line"]').text()).toBe('强度参考暂不可用')
      // 其余表单照常可用
      expect(wrapper.find('[data-testid="two-number-scope1"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('该年度无值 → 整行不渲染（不显示「未录入」噪声）', async () => {
      vi.mocked(getIndustryBenchmarks).mockResolvedValueOnce([
        bench('I', 2025, 0.78),
      ] as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.periodYear = 2026
      vm.formModel.unitType = 'I'
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(wrapper.find('[data-testid="quota-intensity-line"]').exists()).toBe(false)
      wrapper.unmount()
    })

    it('强度行位于机组类型之下（配额层内，不是企业档案层）', async () => {
      const source = readFileSync(
        resolve(process.cwd(), 'src/views/enterprise/CarbonReportForm.vue'),
        'utf-8',
      )
      const lines = source.split('\n')
      const unitTypeLine = lines.findIndex((line) => line.includes('data-testid="create-unit-type"'))
      const intensityLineNo = lines.findIndex((line) => line.includes('data-testid="quota-intensity-line"'))
      expect(unitTypeLine).toBeGreaterThan(-1)
      expect(intensityLineNo).toBeGreaterThan(unitTypeLine)
    })
  })

  /* ==================== 企业档案层（只读） ==================== */

  describe('企业档案只读层（REQ-P-01 / REQ-P-02 / D-15-10）', () => {
    it('渲染企业名与行业（来自 getEnterpriseInfo）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(getEnterpriseInfo).toHaveBeenCalled()
      expect(wrapper.find('[data-testid="profile-enterprise-name"]').text()).toContain('测试发电有限公司')
      expect(wrapper.find('[data-testid="profile-industry"]').text()).toContain('电力生产')
      wrapper.unmount()
    })

    it('行业为空时显示「未填写」，不显示空白', async () => {
      vi.mocked(getEnterpriseInfo).mockResolvedValueOnce({
        enterpriseName: '某公司',
        industry: '',
      } as never)

      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="profile-industry"]').text()).toContain('未填写')
      wrapper.unmount()
    })

    it('企业档案接口失败时显示「暂不可用」，不打断表单', async () => {
      vi.mocked(getEnterpriseInfo).mockRejectedValueOnce(new Error('boom'))

      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="profile-unavailable"]').exists()).toBe(true)
      // 表单其余部分照常可用
      expect(wrapper.find('[data-testid="create-title"]').exists()).toBe(true)
      expect(ElMessage.error).not.toHaveBeenCalled()
      wrapper.unmount()
    })

    it('机组类型来源是 formModel.unitType（CarbonReport.unitType 沿用），未选时给补填指引', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(wrapper.find('[data-testid="profile-unit-type"]').text()).toContain('未选择')

      vm.formModel.unitType = 'II'
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(wrapper.find('[data-testid="profile-unit-type"]').text()).toContain(vm.unitTypeLabel)
      wrapper.unmount()
    })

    it('组件内不存在对 Enterprise 机组类型字段的读取（D-15-10 结构性防线）', async () => {
      const source = readFileSync(
        resolve(process.cwd(), 'src/views/enterprise/CarbonReportForm.vue'),
        'utf-8',
      )
      // Enterprise 响应里没有机组类型字段；若未来有人新增并读取，这条会失败。
      expect(source).not.toMatch(/enterpriseProfile\??\.\s*unitType/)
      expect(source).not.toMatch(/info\??\.\s*unitType/)
      expect(source).not.toMatch(/EnterpriseResponse/)
    })

    it('企业档案组内不含任何可编辑输入元素', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const profile = wrapper.find('[data-testid="enterprise-profile-layer"]')
      expect(profile.exists()).toBe(true)
      expect(profile.find('input').exists()).toBe(false)
      expect(profile.find('textarea').exists()).toBe(false)
      expect(profile.find('select').exists()).toBe(false)
      wrapper.unmount()
    })
  })

  /* ==================== 同类机组强度参考 4×3 表（REQ-P-02） ==================== */

  describe('强度参考只读表（REQ-P-02 / T-15-13）', () => {
    const bench = (unitType: string, year: number, value: number) => ({
      industryCode: 'POWER',
      unitType,
      benchmarkYear: year,
      benchmarkKind: 'GENERATION_BENCHMARK',
      benchmarkValue: value,
      benchmarkUnit: 'tCO2/MWh',
    })

    it('已选机组类型时只渲染该机型一行 × 3 列（2024/2025/2026）', async () => {
      vi.mocked(getIndustryBenchmarks).mockResolvedValueOnce([
        bench('I', 2024, 0.79),
        bench('I', 2025, 0.78),
        bench('I', 2026, 0.75),
        bench('II', 2024, 0.85),
        bench('III', 2024, 0.9),
        bench('IV', 2024, 0.39),
      ] as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)
      vm.formModel.unitType = 'I'
      await flushPromises()

      // 只显示选中机型：其余三类数值与该企业无关，铺满四行正是被修掉的信息噪音
      expect(vm.benchmarkRows).toHaveLength(1)
      expect(vm.benchmarkRows[0].unitType).toBe('I')
      expect(vm.BENCHMARK_YEARS).toEqual([2024, 2025, 2026])
      expect(vm.benchmarkRows[0].cells).toHaveLength(3)
      expect(wrapper.findAll('[data-testid="benchmark-table"] tbody tr')).toHaveLength(1)
      expect(wrapper.find('[data-testid="benchmark-row-I"]').text()).toContain('0.75')
      expect(wrapper.find('[data-testid="benchmark-row-II"]').exists()).toBe(false)
      wrapper.unmount()
    })

    it('未选机组类型时不铺四行，改显示引导语', async () => {
      vi.mocked(getIndustryBenchmarks).mockResolvedValueOnce([
        bench('I', 2024, 0.79),
        bench('II', 2024, 0.85),
        bench('III', 2024, 0.9),
        bench('IV', 2024, 0.39),
      ] as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.formModel.unitType).toBeFalsy()
      expect(vm.benchmarkRows).toHaveLength(0)
      expect(vm.benchmarkNeedsUnitType).toBe(true)
      expect(wrapper.find('[data-testid="benchmark-table"]').exists()).toBe(false)
      const hint = wrapper.find('[data-testid="benchmarks-need-unit-type"]')
      expect(hint.exists()).toBe(true)
      expect(hint.text()).toContain('机组类型')
      wrapper.unmount()
    })

    it('某年缺失时该格显示「该年度强度值未录入」，不是空白或 0', async () => {
      vi.mocked(getIndustryBenchmarks).mockResolvedValueOnce([
        bench('I', 2026, 0.75),
      ] as never)

      const wrapper = mountForm()
      await flushPromises()
      vmOf(wrapper).formModel.unitType = 'I'
      await flushPromises()

      // I 机组 2024 缺失
      const missing = wrapper.find('[data-testid="benchmark-missing-I-2024"]')
      expect(missing.exists()).toBe(true)
      expect(missing.text()).toContain('该年度强度值未录入')
      // 缺失格不得渲染 0：该行三个单元格里只有 2026 有值
      const row = wrapper.find('[data-testid="benchmark-row-I"]')
      expect(row.findAll('.benchmark-missing')).toHaveLength(2)
      expect(row.findAll('.benchmark-value')).toHaveLength(1)
      wrapper.unmount()
    })

    it('强度参考接口失败时显示「暂不可用」，不阻塞表单其余部分、不影响提交', async () => {
      vi.mocked(getIndustryBenchmarks).mockRejectedValueOnce(new Error('boom'))
      vi.mocked(createReport).mockResolvedValueOnce({ id: 90 } as never)

      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(wrapper.find('[data-testid="benchmarks-unavailable"]').exists()).toBe(true)
      expect(vm.benchmarksUnavailable).toBe(true)

      // 提交照常可用（两数即全部排放输入）
      vm.formModel.title = '测试报告'
      vm.formModel.periodYear = 2026
    vm.formModel.periodQuarter = 1
    vm.formModel.accountingPeriod = '2026-Q1'
      vm.fossilEmission = 2000
      vm.scope2Emission = 100
      await flushPromises()

      await vm.onSubmitForm()
      await flushPromises()
      expect(createReport).toHaveBeenCalled()
      wrapper.unmount()
    })

    it('一次请求拿全部年度（不传 year），避免三次异步分支', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(getIndustryBenchmarks).toHaveBeenCalled()
      const args = vi.mocked(getIndustryBenchmarks).mock.calls[0]
      expect(args[0]).toBeUndefined()
      wrapper.unmount()
    })
  })

  /* ==================== 配额参数与校验（D-15-09 / REQ-S2-05） ==================== */

  describe('配额参数不阻塞（D-15-09 / REQ-S2-05）', () => {
    it('formRules 中不存在 outputQuantity / unitType 的 required', async () => {
      const source = readFileSync(
        resolve(process.cwd(), 'src/views/enterprise/CarbonReportForm.vue'),
        'utf-8',
      )
      const rulesBlock = source.slice(source.indexOf('const formRules'), source.indexOf('\n}', source.indexOf('const formRules')))
      expect(rulesBlock).not.toMatch(/outputQuantity:\s*\[\{\s*required:\s*true/)
      expect(rulesBlock).not.toMatch(/unitType:\s*\[\{\s*required:\s*true/)
    })

    it('配额组折叠时，仅填两数即可通过校验并提交', async () => {
      vi.mocked(createReport).mockResolvedValueOnce({ id: 92 } as never)
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.title = '2026 Q1 报告'
      vm.formModel.periodYear = 2026
    vm.formModel.periodQuarter = 1
    vm.formModel.accountingPeriod = '2026-Q1'
      vm.fossilEmission = 2000
      vm.scope2Emission = 42083.1142
      await flushPromises()

      // 目标字段确实存在，避免「桩返回 true 前没断言目标」的假绿
      expect(vm.formModel.title).toBe('2026 Q1 报告')
      expect(vm.fossilEmission).toBe(2000)
      // 配额参数全空
      expect(vm.formModel.outputQuantity).toBeNull()
      expect(vm.formModel.unitType).toBe('')

      await vm.onSubmitForm()
      await flushPromises()
      expect(createReport).toHaveBeenCalledTimes(1)
      wrapper.unmount()
    })

    it('机组类型有值时提交载荷带上，无值时是 undefined', async () => {
      vi.mocked(createReport).mockResolvedValue({ id: 91 } as never)
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      vm.formModel.title = 'R1'
      vm.formModel.periodYear = 2026
    vm.formModel.periodQuarter = 1
    vm.formModel.accountingPeriod = '2026-Q1'
      vm.fossilEmission = 2000
      await flushPromises()

      await vm.onSubmitForm()
      await flushPromises()
      let payload = vi.mocked(createReport).mock.calls[0][0] as unknown as Record<string, unknown>
      expect(payload.unitType).toBeUndefined()

      vm.formModel.unitType = 'IV'
      await vm.onSubmitForm()
      await flushPromises()
      payload = vi.mocked(createReport).mock.calls[1][0] as unknown as Record<string, unknown>
      expect(payload.unitType).toBe('IV')
      wrapper.unmount()
    })
  })

  /* ==================== 报告口径由系统写入、界面只读（REQ-P-10 / 判据 7） ==================== */

  describe('核算口径系统写入 + 只读展示（REQ-P-10 / 判据 7 / T-15-50 / T-15-51）', () => {
    it('METHOD_CODE 三项都短于后端 100 字符列约束', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const codes = vmOf(wrapper).METHOD_CODE
      for (const value of Object.values(codes)) {
        expect(value.length).toBeLessThan(100)
      }
      wrapper.unmount()
    })

    it('创建态填两数后 calculationMethod === METHOD_CODE.STANDARD_FORM', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.formModel.calculationMethod).toBe('')
      vm.fossilEmission = 2000
      await flushPromises()
      await wrapper.vm.$nextTick()

      expect(vm.formModel.calculationMethod).toBe(vm.METHOD_CODE.STANDARD_FORM)
      wrapper.unmount()
    })

    it('编辑态回填自由文本口径时不被覆盖（T-15-51）', async () => {
      const wrapper = mountForm({
        mode: 'edit',
        reportId: 7,
        initial: {
          id: 7,
          title: '存量报告',
          accountingPeriod: '2024-Q4',
          reportType: 1,
          calculationMethod: '按老板要求估的',
          emissionData: '{"scope1":1200}',
        },
      })
      await flushPromises()

      const vm = vmOf(wrapper)
      // 原文保留，不改写、不补成国标口径（两数未触碰）
      expect(vm.formModel.calculationMethod).toBe('按老板要求估的')
      // 存量载荷同样原样保留（不因两数为空而被清成空串）
      expect(vm.formModel.emissionData).toBe('{"scope1":1200}')
      // 只读标签如实说「未标注口径」，原始内容附注出来
      expect(vm.methodLabel(vm.formModel.calculationMethod as string)).toBe('未标注口径')
      expect(vm.showLegacyRaw).toBe(true)
      expect(vm.rawMethodText).toBe('按老板要求估的')
      wrapper.unmount()
    })

    it('表单不再渲染 data-testid="create-method" 的 textarea（口径不可手填）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="create-method"]').exists()).toBe(false)
      // 只剩只读标签
      expect(wrapper.find('[data-testid="calc-method-readonly"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="calc-method-tag"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('表单里的口径标签对空值显示「未标注口径」而不是国标核算', async () => {
      const wrapper = mountForm()
      await flushPromises()

      const tag = wrapper.find('[data-testid="calc-method-tag"]')
      expect(tag.text()).toBe('未标注口径')
      wrapper.unmount()
    })

    it('创建态不渲染存量口径提示（尚未创建的报告不可能「创建于规范之前」）', async () => {
      const wrapper = mountForm()
      await flushPromises()

      expect(wrapper.find('[data-testid="calc-method-raw"]').exists()).toBe(false)
      expect(vmOf(wrapper).showLegacyRaw).toBe(false)
      wrapper.unmount()
    })

    it('编辑态口径未标注时才渲染存量原文（回归锚点）', async () => {
      const wrapper = mountForm({
        visible: true,
        mode: 'edit',
        reportId: 7,
        initial: {
          id: 7,
          title: '存量报告',
          accountingPeriod: '2024-Q4',
          reportType: 1,
          calculationMethod: '按老板要求估的',
          emissionData: '{"scope1":[{"activity_data":10,"emission_factor":2}]}',
        },
      })
      await flushPromises()

      const raw = wrapper.find('[data-testid="calc-method-raw"]')
      expect(raw.exists()).toBe(true)
      expect(raw.text()).toContain('按老板要求估的')
      wrapper.unmount()
    })

    it('口径反解覆盖后端两种真实导入字符串（Phase 9/10 存量不被误标）', async () => {
      const wrapper = mountForm()
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.methodLabel('GB/T 32150-2015 发电企业25参数国标公式（导入）')).toBe('国标模板参数法')
      expect(vm.methodLabel('GB/T 32150-2015 电网企业9参数国标公式（导入）')).toBe('国标模板参数法')
      wrapper.unmount()
    })
  })

  /* ==================== 编辑/驳回重提：两数回填（BUG-QA-04 回归） ====================
   *
   * 历史缺陷：`applyInitial` 只把 `emissionData` 原文塞进 formModel，
   * 两个 el-input-number 绑定的 ref 仍是 resetMeasuredLayer() 清出的 null，
   * 于是「修改重提」打开后标题/周期都在、两个排放数却是空的，公式条显示
   * 「= 待填写」。企业看不到审核员指出的原值，只能凭记忆重填。
   */
  describe('编辑态两数回填（BUG-QA-04 回归）', () => {
    it('两数载荷在编辑态被反解回两个输入框，公式条不再是「待填写」', async () => {
      const wrapper = mountForm({
        mode: 'edit',
        reportId: 11,
        initial: {
          id: 11,
          title: '被驳回的报告',
          accountingPeriod: '2026-Q3',
          reportType: 1,
          emissionData: JSON.stringify({
            scope1: 1200,
            scope2: [{ name: '净购入电力', activity_data: 5000, emission_factor: 0.5703 }],
            nationalStandardInputs: {
              purchasedElectricity: 5000,
              electricityEmissionFactor: 0.5703,
              gridEmissionFactor: 0.5703,
            },
          }),
        },
      })
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.fossilEmission).toBe(1200)
      expect(vm.scope2Emission).toBe(5000)
      // 公式条用 v-model 的 ref 现算，回填后应给出实算值而非「待填写」
      expect(wrapper.find('[data-testid="two-number-formula"]').text()).not.toContain('待填写')
      wrapper.unmount()
    })

    it('25 参历史载荷不反解：两个输入框保持空，存量 emissionData 原文不被改写', async () => {
      const legacy = '{"scope1":[{"activity_data":10,"emission_factor":2}]}'
      const wrapper = mountForm({
        mode: 'edit',
        reportId: 12,
        initial: { id: 12, title: '历史报告', accountingPeriod: '2024-Q4', reportType: 1, emissionData: legacy },
      })
      await flushPromises()
      const vm = vmOf(wrapper)

      // 不猜值：留空比填一个错误数字安全
      expect(vm.fossilEmission).toBeNull()
      expect(vm.scope2Emission).toBeNull()
      // 原文必须原样保留（ROADMAP「不得引入改一次即清空」）
      expect(vm.formModel.emissionData).toBe(legacy)
      wrapper.unmount()
    })
  })

  /* ==================== REQ-S4-02 编辑态四字段回填（回归锁定） ====================
   *
   * 【本组只加断言，不改实现】
   * `CarbonReportForm.vue:693-708` 的编辑态回填（periodYear / periodQuarter /
   * outputQuantity / unitType，含 parseAccountingPeriod 兜底与年度季度归一）
   * Phase 20 已交付并锁定。本阶段（Phase 22）的职责是**防止它被后续重构改坏**，
   * 不是重写一遍。若某条断言与既有实现不符，按「既有行为为准」修断言，
   * 并把差异记进 SUMMARY——不得为了让断言变绿去改这段实现。
   */
  describe('REQ-S4-02 编辑态四字段回填（Phase 20 已交付，本阶段仅锁定）', () => {
    it('四字段齐全时原样回填，不被任何兜底逻辑覆盖', async () => {
      const wrapper = mountForm({
        mode: 'edit',
        reportId: 88,
        initial: {
          id: 88,
          title: '2026 年二季度报告',
          periodYear: 2026,
          periodQuarter: 2,
          outputQuantity: 800,
          unitType: 'II',
          accountingPeriod: '2026-Q2',
          reportType: 1,
        },
      })
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.formModel.periodYear).toBe(2026)
      expect(vm.formModel.periodQuarter).toBe(2)
      expect(vm.formModel.outputQuantity).toBe(800)
      expect(vm.formModel.unitType).toBe('II')
      wrapper.unmount()
    })

    it('periodYear / periodQuarter 为 null 的旧报告：从 accountingPeriod 反解出 2025 / 2', async () => {
      // 历史数据（或经 API 直建未传）的这四列可能是 NULL；
      // accountingPeriod（如 2025-Q2）里本来就带着年与季度，反解即可，不必让用户重选。
      const wrapper = mountForm({
        mode: 'edit',
        reportId: 89,
        initial: {
          id: 89,
          title: '旧报告',
          periodYear: null,
          periodQuarter: null,
          accountingPeriod: '2025-Q2',
          reportType: 1,
        },
      })
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.formModel.periodYear).toBe(2025)
      expect(vm.formModel.periodQuarter).toBe(2)
      wrapper.unmount()
    })

    it('年度报告（reportType=2）且 periodQuarter 缺失：归一到 0 而不是 null', async () => {
      // 年度报告的存量行往往 periodQuarter 为 NULL（后端按 quarter <= 0 归一）。
      // 回填时不归一，打开编辑弹窗就带着「年度 + null」的非法组合，
      // 用户什么都没动却会在提交时被 periodQuarter 校验拦住。
      const wrapper = mountForm({
        mode: 'edit',
        reportId: 90,
        initial: {
          id: 90,
          title: '2025 年度报告',
          periodYear: 2025,
          periodQuarter: null,
          accountingPeriod: '2025',
          reportType: 2,
        },
      })
      await flushPromises()
      const vm = vmOf(wrapper)

      expect(vm.formModel.periodYear).toBe(2025)
      expect(vm.formModel.periodQuarter).toBe(0)
      wrapper.unmount()
    })
  })
})
