import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'

/**
 * CarbonExactCalc 的契约测试。
 *
 * 3 条用例由 `views/__tests__/CarbonFormulaCalculator.test.ts` 迁移而来
 * （企业名预填、发电提交、电网提交），5 条为「并入折叠组」新增：
 * 五煤种分组、推导行、灰渣助手、`apply` 载荷键集、无页面外壳 / 无跨页副作用。
 *
 * ## 为什么「无外壳」用渲染断言而不是源码 grep
 *
 * 本组件的 `<script>` 必然要在注释里点名被丢弃的组件与 API（说明保留了什么、丢了什么），
 * 源码级负向 grep 会与注释自相矛盾（#429）。渲染断言只看用户实际能看到的东西。
 */

vi.mock('vue-i18n', () => ({
  useI18n: () => ({ t: (key: string, params?: Record<string, unknown>) => (params ? `${key}:${JSON.stringify(params)}` : key) }),
}))

// 显式注入 router 桩：本组件**不得**调用 router.push（跨页副作用已随页面外壳一起删除）
const mockPush = vi.fn()
vi.mock('vue-router', async (importOriginal) => {
  const actual = await importOriginal<Record<string, unknown>>()
  return {
    ...actual,
    useRouter: vi.fn(() => ({ push: mockPush, replace: vi.fn() })),
  }
})

vi.mock('../../api/user', () => ({
  getProfile: vi.fn(() => Promise.resolve({
    username: 'enterprise001',
    realName: 'Green Energy Co',
    company: 'Green Energy Co',
  })),
}))

vi.mock('../../api/enterprise', () => ({
  getEnterpriseInfo: vi.fn(() => Promise.resolve({
    id: 1,
    enterpriseName: 'Green Energy Co',
  })),
}))

vi.mock('../../api/carbonFormula', () => ({
  calculatePowerGeneration: vi.fn(() => Promise.resolve({
    totalEmission: 100,
    combustionEmission: 80,
    desulfurizationEmission: 20,
    purchasedElectricityEmission: 0,
    fuelDetails: [],
    reportingYear: '2026',
    enterpriseName: 'Green Energy Co',
    formulaReference: 'GB/T 32150-2015',
    calculatedAt: '2026-05-22T00:00:00Z',
  })),
  calculatePowerGrid: vi.fn(() => Promise.resolve({
    totalEmission: 80,
    transmissionLossEmission: 50,
    importedEmission: 30,
    transmissionLoss: 10,
    sf6Emission: 7,
    formulaReference: 'GB/T 32150-2015',
    reportingYear: '2026',
    enterpriseName: 'Green Energy Co',
    calculatedAt: '2026-05-22T00:00:00Z',
  })),
  calculateCoalOxidationRate: vi.fn(() => Promise.resolve(0.9923)),
}))

vi.mock('element-plus', async (importOriginal) => {
  const actual = (await importOriginal() as any)
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

import CarbonExactCalc from '../CarbonExactCalc.vue'
import { getProfile } from '../../api/user'
import { getEnterpriseInfo } from '../../api/enterprise'
import {
  calculateCoalOxidationRate,
  calculatePowerGeneration,
  calculatePowerGrid,
} from '../../api/carbonFormula'

const stubs = {
  'el-card': { template: '<div class="el-card"><slot /><slot name="header" /></div>' },
  'el-tabs': {
    template: '<div class="el-tabs"><slot /></div>',
    props: ['modelValue'],
    emits: ['update:modelValue'],
  },
  // `name` 与 `label` 落到属性上：既能让默认 pane 全渲染，也能断言两个 tab 的文案
  'el-tab-pane': {
    template: '<div class="el-tab-pane" :data-name="name" :data-label="label"><slot /></div>',
    props: ['label', 'name'],
  },
  'el-form': { template: '<form><slot /></form>', props: ['labelWidth', 'model'] },
  'el-form-item': { template: '<div class="el-form-item"><slot name="label" /><slot /></div>', props: ['label'] },
  'el-row': { template: '<div class="el-row"><slot /></div>', props: ['gutter'] },
  'el-col': { template: '<div class="el-col"><slot /></div>', props: ['span'] },
  // 折叠组默认展开，否则五个煤种小节的输入框在测试里不可见
  'el-collapse': { template: '<div class="el-collapse"><slot /></div>', props: ['modelValue'] },
  'el-collapse-item': {
    template: '<div class="el-collapse-item" :data-name="name"><slot name="title" /><slot /></div>',
    props: ['title', 'name'],
  },
  'el-input': {
    template: '<input :value="modelValue" :placeholder="placeholder" @input="$emit(\'update:modelValue\', $event.target.value)" />',
    props: ['modelValue', 'placeholder'],
    emits: ['update:modelValue'],
  },
  'el-input-number': {
    template: '<input role="spinbutton" :value="modelValue ?? \'\'" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
    props: ['modelValue', 'min', 'max', 'step', 'precision', 'controls', 'placeholder'],
    emits: ['update:modelValue'],
  },
  'el-date-picker': {
    template: '<input class="date-picker" :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
    props: ['modelValue', 'type', 'valueFormat', 'placeholder'],
    emits: ['update:modelValue'],
  },
  'el-button': {
    template: '<button :disabled="loading" @click="$emit(\'click\')"><slot /></button>',
    props: ['type', 'loading', 'link', 'size'],
    emits: ['click'],
  },
  'el-tag': { template: '<span class="el-tag"><slot /></span>', props: ['type', 'size'] },
  'el-dialog': {
    template: '<div class="el-dialog" :data-title="title"><slot /><slot name="footer" /></div>',
    props: ['modelValue', 'title', 'width', 'destroyOnClose'],
    emits: ['update:modelValue'],
  },
  'el-tooltip': { template: '<span class="el-tooltip"><slot /></span>', props: ['content', 'placement', 'effect', 'showAfter', 'popperClass'] },
}

function mountComponent(props: Record<string, unknown> = {}) {
  return mount(CarbonExactCalc, {
    props,
    global: { stubs },
  })
}

type ComponentVm = {
  pgForm: Record<string, any>
  gridForm: Record<string, any>
  ashForm: Record<string, any>
  ashHelperVisible: boolean
  ashHelperTargetKey: string
  pgResult: Record<string, unknown> | null
  gridResult: Record<string, unknown> | null
  overrideOpen: Record<string, boolean>
  activeTab: string
  toggleOverride: (key: string) => void
  openAshHelper: (key: string) => void
  onApplyAshHelper: () => Promise<void>
  onCalculatePowerGeneration: () => Promise<void>
  onCalculatePowerGrid: () => Promise<void>
  applyToForm: (tab: string) => void
  hasPowerGenerationInputs: () => boolean
}

const vmOf = (wrapper: ReturnType<typeof mountComponent>) => wrapper.vm as unknown as ComponentVm

describe('CarbonExactCalc.vue（从计算器页面抽出的精确核算组件）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  /* ---------- 迁移自 CarbonFormulaCalculator.test.ts 的 3 条 ---------- */

  it('企业档案可用时把企业名灌进两个 tab（不查个人档案）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    expect(getEnterpriseInfo).toHaveBeenCalled()
    expect(getProfile).not.toHaveBeenCalled()

    const vm = vmOf(wrapper)
    expect(vm.pgForm.enterpriseName).toBe('Green Energy Co')
    expect(vm.gridForm.enterpriseName).toBe('Green Energy Co')
    wrapper.unmount()
  })

  it('企业档案失败时才回落到个人档案的 company', async () => {
    vi.mocked(getEnterpriseInfo).mockRejectedValueOnce(new Error('boom'))
    const wrapper = mountComponent()
    await flushPromises()

    expect(getProfile).toHaveBeenCalled()
    expect(vmOf(wrapper).pgForm.enterpriseName).toBe('Green Energy Co')
    wrapper.unmount()
  })

  it('发电核算按预算填好的企业名提交，并带 derived 的 NCV/CC/OF', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = vmOf(wrapper)
    vm.pgForm.rawCoal.fc = 10000
    vm.pgForm.rawCoal.carbonPercent = 58.2
    vm.pgForm.rawCoal.ncvMeasured = 20908

    await wrapper.find('[data-testid="exact-calc-powerGeneration"]').trigger('click')
    await flushPromises()

    expect(calculatePowerGeneration).toHaveBeenCalledWith(
      expect.objectContaining({
        enterpriseName: 'Green Energy Co',
        rawCoalFc: 10000,
        rawCoalNcv: 20908,
        // CC = 58.2 × 10⁶ / 20908 / 100 = 27.8362
        rawCoalCc: 27.8362,
        rawCoalOf: 0.98,
      }),
    )
    wrapper.unmount()
  })

  it('电网核算提交净电量式的四项电量与电网因子', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = vmOf(wrapper)
    vm.gridForm.generationVolume = 42000
    vm.gridForm.importedElectricity = 8000
    vm.gridForm.exportedElectricity = 3000
    vm.gridForm.soldElectricity = 2000
    vm.gridForm.gridEmissionFactor = 0.5703

    await wrapper.find('[data-testid="exact-calc-powerGrid"]').trigger('click')
    await flushPromises()

    expect(calculatePowerGrid).toHaveBeenCalledWith(
      expect.objectContaining({
        generationVolume: 42000,
        importedElectricity: 8000,
        exportedElectricity: 3000,
        soldElectricity: 2000,
        gridEmissionFactor: 0.5703,
        enterpriseName: 'Green Energy Co',
      }),
    )
    wrapper.unmount()
  })

  /* ---------- 新增：并入折叠组后的契约 ---------- */

  it('五个煤种分组都存在（国标表 1 只有一行燃煤，五小节共用映射）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    for (const key of ['rawCoal', 'cleanedCoal', 'otherWashedCoal', 'briquette', 'otherCoal']) {
      expect(wrapper.find(`[data-testid="exact-fuel-${key}"]`).exists(), key).toBe(true)
    }
    wrapper.unmount()
  })

  it('推导行渲染 CC/OF 与来源标签（实测/系统推导/国标推荐值）', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = vmOf(wrapper)
    vm.pgForm.rawCoal.carbonPercent = 58.2
    vm.pgForm.rawCoal.ncvMeasured = 20908
    await wrapper.vm.$nextTick()

    const derived = wrapper.find('[data-testid="exact-derived-rawCoal"]')
    expect(derived.exists()).toBe(true)
    // CC 27.8362 由实测推导；OF 0.98 来自国标表 1
    expect(derived.text()).toContain('27.8362')
    expect(derived.text()).toContain('0.98')
    expect(derived.text()).toContain('exactCalc.srcDerived')
    expect(derived.text()).toContain('exactCalc.srcTable1')
    wrapper.unmount()
  })

  it('灰渣助手反推成功后把 ashOf 写入目标煤种小节', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = vmOf(wrapper)
    vm.openAshHelper('cleanedCoal')
    await wrapper.vm.$nextTick()

    expect(vm.ashHelperVisible).toBe(true)
    expect(vm.ashHelperTargetKey).toBe('cleanedCoal')

    vm.ashForm.slagWeight = 800
    vm.ashForm.flyAshWeight = 1200
    vm.ashForm.coalConsumption = 10000
    vm.ashForm.netCalorificValue = 20908
    vm.ashForm.carbonContent = 27.84

    await vm.onApplyAshHelper()
    await flushPromises()

    expect(calculateCoalOxidationRate).toHaveBeenCalled()
    expect(vm.pgForm.cleanedCoal.ashOf).toBeCloseTo(0.9923, 4)
    expect(vm.ashHelperVisible).toBe(false)
    wrapper.unmount()
  })

  it('apply 载荷键名与 EmissionDataMapper 一致：发电含 desulf，电网含 sf6 / transmissionLoss', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const vm = vmOf(wrapper)

    // 发电
    vm.pgForm.rawCoal.fc = 10000
    await vm.onCalculatePowerGeneration()
    await flushPromises()

    const applyEvents = wrapper.emitted('apply') as Array<[{ emissionData: string; totalEmission: number; tab: string }]>
    expect(applyEvents.length).toBe(1)
    const pgPayload = JSON.parse(applyEvents[0][0].emissionData)
    expect(Object.keys(pgPayload).sort()).toEqual(['desulf', 'scope1', 'scope2', 'totalEmission'])
    expect(applyEvents[0][0]).toMatchObject({ tab: 'powerGeneration', totalEmission: 100 })

    // 电网
    vm.gridForm.generationVolume = 42000
    await vm.onCalculatePowerGrid()
    await flushPromises()

    const gridPayload = JSON.parse((wrapper.emitted('apply') as any)[1][0].emissionData)
    expect(Object.keys(gridPayload).sort()).toEqual([
      'scope1',
      'scope2',
      'sf6',
      'totalEmission',
      'transmissionLoss',
    ])
    expect(gridPayload.scope1).toBe(0)
    expect((wrapper.emitted('apply') as any)[1][0].tab).toBe('powerGrid')
    wrapper.unmount()
  })

  it('无页面外壳：不渲染 PageHeader / StatStrip / PageHint / DataPanel，也不含政策问答抽屉', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const html = wrapper.html()
    // 页面级容器的根类（PageHeader / StatStrip / DataPanel 各自的根节点）
    expect(wrapper.find('.formula-page').exists()).toBe(false)
    expect(wrapper.find('.panel-pad').exists()).toBe(false)
    // 政策问答抽屉的标题文案与「载入样本」按钮文案都不得出现
    expect(html).not.toContain('exactCalc.copilotDrawerTitle')
    expect(html).not.toContain('carbonFormula.copilotDrawerTitle')
    expect(html).not.toContain('polyqa')
    expect(wrapper.find('.el-drawer').exists()).toBe(false)
    // 演示样本载入按钮一并删除（T-15-21：虚构数值不得写入待提交表单）
    expect(html).not.toContain('btnLoadPowerGenTemplate')
    expect(html).not.toContain('btnLoadPowerGridTemplate')
    wrapper.unmount()
  })

  it('无跨页副作用：apply 后 localStorage 不变，router.push 零调用', async () => {
    const wrapper = mountComponent()
    await flushPromises()

    const before = window.localStorage.length
    const vm = vmOf(wrapper)
    vm.pgForm.rawCoal.fc = 10000

    await vm.onCalculatePowerGeneration()
    await flushPromises()

    expect(wrapper.emitted('apply')).toBeTruthy()
    expect(window.localStorage.length).toBe(before)
    expect(window.localStorage.getItem('oaiss_prefilled_carbon_draft')).toBeNull()
    expect(mockPush).not.toHaveBeenCalled()

    // 电网分支同样不得有跨页副作用
    vm.gridForm.generationVolume = 42000
    await vm.onCalculatePowerGrid()
    await flushPromises()

    expect(window.localStorage.length).toBe(before)
    expect(mockPush).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('父级实测层更新时同步进对应煤种小节；用户已手工改过则不被覆盖', async () => {
    const wrapper = mountComponent({
      initialFuel: {
        rawCoal: { fc: 1000, carbonPercent: 58.2, ncvMeasured: 20908, ashOf: null, ccManual: null, ofManual: null },
      },
    })
    await flushPromises()

    const vm = vmOf(wrapper)
    expect(vm.pgForm.rawCoal.fc).toBe(1000)
    expect(vm.pgForm.rawCoal.carbonPercent).toBe(58.2)

    // 父级改碳含量 → 组内跟上
    await wrapper.setProps({
      initialFuel: {
        rawCoal: { fc: 1000, carbonPercent: 60.1, ncvMeasured: 20908, ashOf: null, ccManual: null, ofManual: null },
      },
    })
    await flushPromises()
    expect(vm.pgForm.rawCoal.carbonPercent).toBe(60.1)

    // 用户组内手工改 → 父级再改不得覆盖
    vm.pgForm.rawCoal.carbonPercent = 55.5
    await wrapper.setProps({
      initialFuel: {
        rawCoal: { fc: 1000, carbonPercent: 61.7, ncvMeasured: 20908, ashOf: null, ccManual: null, ofManual: null },
      },
    })
    await flushPromises()
    expect(vm.pgForm.rawCoal.carbonPercent).toBe(55.5)
    wrapper.unmount()
  })

  it('父级已给企业名时不再发起企业档案请求（同一次打开只查一次）', async () => {
    const wrapper = mountComponent({ initialEnterpriseName: '预置企业' })
    await flushPromises()

    expect(vmOf(wrapper).pgForm.enterpriseName).toBe('预置企业')
    expect(getEnterpriseInfo).not.toHaveBeenCalled()
    expect(getProfile).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})
