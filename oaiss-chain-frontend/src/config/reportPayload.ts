/**
 * 本期实测参数 → `emissionData` 载荷的唯一构造器（Phase 15 / REQ-P-01 / T-15-16）。
 *
 * ## 这是本阶段的地基
 *
 * 15-04 会删除 `CarbonUpload.vue` 里那个旧的 `buildEmissionJson`（三列「排放源 × 活动 ×
 * 因子」估算模型）。此后**只有**本文件能把企业填的实测值组装成后端可接受的载荷。
 * 没有它，用户填完四个实测值后 `emissionData` 为空，草稿根本存不了。
 *
 * ## 键名契约（逐字对齐 `EmissionDataMapper`）
 *
 * 顶层键固定为 `scope1` / `scope2` / `desulf` / `nationalStandardInputs`——
 * 不是 `scope_1`、不是 `scopeOne`。`nationalStandardInputs` 里 `templateType` 固定
 * `POWGEN_25`，五个煤种各有 `<prefix>Fc` / `<prefix>Ncv` / `<prefix>Cc` / `<prefix>Of`。
 *
 * ## 两条必须守住的量纲规则
 *
 * 1. **燃烧排放式的换算系数是 `1e-6`（÷ 1,000,000），不是 `÷1000`。**
 *    国标式：`E = FC(t) × NCV(kJ/kg) × 1e-6 × CC(tC/TJ) × OF × 44/12`。
 *    权威参照是 `CarbonFormulaCalculator.vue:442` 的
 *    `p.fc * r.ncv * 1e-6 * r.cc * r.of * (44 / 12)`。
 *    写成 `÷1000` 会让排放量整整大 1000 倍，而**没有任何下游门禁能拦住**：
 *    `EmissionDataValidator.calculateScopeTotal` 算的是
 *    `activity_data × emission_factor`，会把错误系数原样落库；15-06 也明确不对
 *    `emission_factor` 做量级校验。
 *
 * 2. **`CC` 由各煤种自己的化验数据推导，不能跨煤种复用。**
 *    `deriveCarbonContent(carbonPercent, ncv)` 的内部口径是
 *    `C% × 10⁶ / NCV`,并做 4 位小数取整（`gbTable1.ts` 的 `Number(cc.toFixed(4))`）。
 *    对 `58.2 / 20908` 得 `27.8362`——不是 58.2，也不是 27.84。
 *
 * ## 五个煤种都必须能进载荷
 *
 * `MeasuredInputs` 显式声明全部五个前缀。只实现 `rawCoal` 会让洗精煤/其他洗煤/型煤/
 * 其他煤的消耗量与排放**静默消失**，而 15-06 只校验 `nationalStandardInputs` 里
 * 已存在的键，发现不了缺失。
 *
 * ## 缺失值不写
 *
 * 算不出的键一律不写（既不是 `0` 也不是 `null`）。写 `0` 会让「未填」伪装成
 * 「本期无消耗」（违反 D-15-05），写 `null` 会让后端 `putDecimal` 之外的分支误判。
 */

import { deriveCarbonContent, resolveOxidationRate } from './gbTable1'
import { fuelTableKey } from './fuelDocParams'
import { GRID_FACTOR_SOURCE, GRID_FACTOR_YEAR, systemPresetValue } from './systemPresets'

/** 五个煤种小节的界面前缀，与后端 `nationalStandardInputs` 键前缀逐字一致 */
export type FuelPrefix = 'rawCoal' | 'cleanedCoal' | 'otherWashedCoal' | 'briquette' | 'otherCoal'

/** 界面前缀的固定顺序（与 `PowerGenerationFormulaService.buildFuelParamsList` 一致） */
export const FUEL_PREFIXES: FuelPrefix[] = [
  'rawCoal',
  'cleanedCoal',
  'otherWashedCoal',
  'briquette',
  'otherCoal',
]

/** 界面前缀 → 排放行展示名（与后端 `fuel("原煤", …)` 等逐字一致） */
export const FUEL_DISPLAY_NAME: Record<FuelPrefix, string> = {
  rawCoal: '原煤',
  cleanedCoal: '洗精煤',
  otherWashedCoal: '其他洗煤',
  briquette: '型煤',
  otherCoal: '其他煤',
}

/** 净购入电力的展示名（与 `EmissionDataMapper.NET_PURCHASED_ELECTRICITY` 一致） */
export const NET_PURCHASED_ELECTRICITY_NAME = '净购入电力'

/** 与后端 `EmissionDataMapper.FACTOR_SCALE` 同精度：因子保留 10 位小数 */
export const FACTOR_SCALE = 10

/** 燃烧排放式的换算系数。必须是 1e-6，写成 1e-3 会让排放量大 1000 倍。 */
export const BURN_COEFFICIENT = 1e-6

/** 碳 → 二氧化碳的分子量比 44/12 */
export const CO2_PER_C = 44 / 12

/** 发电企业模板类型标识（与 `EmissionDataMapper.TEMPLATE_POWGEN` 一致） */
export const TEMPLATE_POWGEN_25 = 'POWGEN_25'

/**
 * 数据来源声明的固定枚举（D-19-01）。
 *
 * 只接受这三个值：自由文本无法聚合统计，审核员也就无法机器判定「这数据凭什么可信」。
 * 新增枚举值必须先有可对应的凭证能力，不得凭空臆造。
 */
export const DATA_SOURCE_TYPE = {
  /** 仪表/化验单实测 */
  METERED: 'METERED',
  /** 采用官方公布缺省值（国标表 1、电网因子等） */
  OFFICIAL_DEFAULT: 'OFFICIAL_DEFAULT',
  /** 第三方核查报告引用 */
  THIRD_PARTY_REPORT: 'THIRD_PARTY_REPORT',
} as const

export type DataSourceType = (typeof DATA_SOURCE_TYPE)[keyof typeof DATA_SOURCE_TYPE]

/**
 * 数据来源声明（载荷顶层 `emissionData.dataSource`）。
 *
 * 凭证三字段扁平放置而非嵌套 `voucher: {}`：少一层嵌套，后端 `ObjectMapper`
 * 读取更直接，也与 `nationalStandardInputs` 的扁平风格一致。
 *
 * **`voucherNo` 不做格式校验**（D-19-01）：官方编号格式五花八门
 * （`晋环核告〔2026〕-0123`、`京环核〔2025〕第 087 号`），任何正则都会误拒。
 */
export interface DataSourceDeclaration {
  type: DataSourceType
  voucherNo?: string | null
  issuer?: string | null
  issuedOn?: string | null
}

const isDataSourceType = (value: unknown): value is DataSourceType =>
  typeof value === 'string' && (Object.values(DATA_SOURCE_TYPE) as string[]).includes(value)

/**
 * 把来源声明转成载荷里的 `dataSource` 对象；**未声明时返回 `null`**。
 *
 * 返回 `null`（而不是空对象）是签名兼容的前提：`signaturePayload` 只在能解出
 * 非空 `dataSource` 时才把键追加进签名载荷，空对象同样会改变载荷格式，让已经
 * 签过的报告无法再验签。
 *
 * 键序固定 `type → voucherNo → issuer → issuedOn`：后端用 `JsonNode.toString()`
 * 取对象文本，键序即签名载荷的键序，同一份数据必须永远产出同一个字符串。
 *
 * 凭证字段只在「字符串且 trim 后非空」时写入——空串与纯空白都视为未提供，
 * 不做任何格式校验（见 D-19-01「禁止 voucherNo 正则」）。
 */
export function buildDataSource(
  declaration: DataSourceDeclaration | null | undefined,
): Record<string, unknown> | null {
  if (!declaration) return null
  if (!isDataSourceType(declaration.type)) return null

  const result: Record<string, unknown> = { type: declaration.type }
  const optionalKeys = ['voucherNo', 'issuer', 'issuedOn'] as const
  for (const key of optionalKeys) {
    const value = declaration[key]
    if (typeof value === 'string' && value.trim() !== '') {
      result[key] = value.trim()
    }
  }
  return result
}

/**
 * 本期实测输入。
 *
 * 五个煤种前缀各四个字段——全部显式声明，不允许「按前缀扩展」的含糊约定：
 * 本函数是载荷的唯一构造点，入参里没有的煤种永远不会进入 `emissionData`。
 *
 * - `<prefix>Fc`            本期消耗量 (t)，来自台帐/过磅单
 * - `<prefix>Ncv`           低位发热量 (kJ/kg)，来自化验单
 * - `<prefix>CarbonPercent` 元素碳含量 (%)，来自化验单（如 58.2）
 * - `<prefix>AshOf`         灰渣反推的碳氧化率 (0~1)，可空
 */
export interface MeasuredInputs {
  rawCoalFc?: number | null
  rawCoalNcv?: number | null
  rawCoalCarbonPercent?: number | null
  rawCoalAshOf?: number | null

  cleanedCoalFc?: number | null
  cleanedCoalNcv?: number | null
  cleanedCoalCarbonPercent?: number | null
  cleanedCoalAshOf?: number | null

  otherWashedCoalFc?: number | null
  otherWashedCoalNcv?: number | null
  otherWashedCoalCarbonPercent?: number | null
  otherWashedCoalAshOf?: number | null

  briquetteFc?: number | null
  briquetteNcv?: number | null
  briquetteCarbonPercent?: number | null
  briquetteAshOf?: number | null

  otherCoalFc?: number | null
  otherCoalNcv?: number | null
  otherCoalCarbonPercent?: number | null
  otherCoalAshOf?: number | null

  /** 净购入电量 (MWh)，来自电费结算单 */
  purchasedElectricity?: number | null
  /** 电网排放因子 (tCO2/MWh)；缺省用系统预置的 2022 年度全国因子（`systemPresetValue`） */
  electricityEmissionFactor?: number | null
  /**
   * 数据来源声明（可选）。
   *
   * **未声明时不得写入载荷**：`buildEmissionData` 走 `buildDataSource`，返回 `null`
   * 时整把 `dataSource` 键都不出现——键一旦带非空 `type` 就会被后端追加进签名载荷，
   * 改变格式会让已签报告无法验签。
   */
  dataSource?: DataSourceDeclaration | null
}

/** 单个煤种从入参中解出的四个原始值 */
interface FuelInputValues {
  prefix: FuelPrefix
  fc: number | null
  ncv: number | null
  carbonPercent: number | null
  ashOf: number | null
}

const isNum = (value: number | null | undefined): value is number =>
  typeof value === 'number' && Number.isFinite(value)

/** 归一为「有效数值或 null」：null / undefined / NaN / Infinity 一律视为未填 */
function asNumber(value: number | null | undefined): number | null {
  return isNum(value) ? value : null
}

/** 取出某个煤种前缀的四个字段（避免五行重复的取值样板） */
function readFuelInputs(inputs: MeasuredInputs, prefix: FuelPrefix): FuelInputValues {
  // 键名拼装在 TS 里无法靠索引签名保证类型安全，用一张显式表替代 `inputs[`${prefix}Fc`]`
  const extract = (): { fc: number | null; ncv: number | null; carbonPercent: number | null; ashOf: number | null } => {
    switch (prefix) {
      case 'rawCoal':
        return {
          fc: asNumber(inputs.rawCoalFc),
          ncv: asNumber(inputs.rawCoalNcv),
          carbonPercent: asNumber(inputs.rawCoalCarbonPercent),
          ashOf: asNumber(inputs.rawCoalAshOf),
        }
      case 'cleanedCoal':
        return {
          fc: asNumber(inputs.cleanedCoalFc),
          ncv: asNumber(inputs.cleanedCoalNcv),
          carbonPercent: asNumber(inputs.cleanedCoalCarbonPercent),
          ashOf: asNumber(inputs.cleanedCoalAshOf),
        }
      case 'otherWashedCoal':
        return {
          fc: asNumber(inputs.otherWashedCoalFc),
          ncv: asNumber(inputs.otherWashedCoalNcv),
          carbonPercent: asNumber(inputs.otherWashedCoalCarbonPercent),
          ashOf: asNumber(inputs.otherWashedCoalAshOf),
        }
      case 'briquette':
        return {
          fc: asNumber(inputs.briquetteFc),
          ncv: asNumber(inputs.briquetteNcv),
          carbonPercent: asNumber(inputs.briquetteCarbonPercent),
          ashOf: asNumber(inputs.briquetteAshOf),
        }
      case 'otherCoal':
      default:
        return {
          fc: asNumber(inputs.otherCoalFc),
          ncv: asNumber(inputs.otherCoalNcv),
          carbonPercent: asNumber(inputs.otherCoalCarbonPercent),
          ashOf: asNumber(inputs.otherCoalAshOf),
        }
    }
  }
  return { prefix, ...extract() }
}

/** `nationalStandardInputs` 的键前缀，与 `MeasuredInputs` 字段前缀一致 */
function inputKey(prefix: FuelPrefix, suffix: 'Fc' | 'Ncv' | 'Cc' | 'Of'): string {
  return `${prefix}${suffix}`
}

type JsonRecord = Record<string, unknown>

/**
 * 由本期实测输入构造 `emissionData` JSON 字符串。
 *
 * 行为：
 *   1. 对每个**有任意实测值**的煤种前缀，用 `deriveCarbonContent` 求 `cc`、
 *      用 `resolveOxidationRate(fuelTableKey(prefix), ashOf)` 求 `of`。
 *      **必须经 `fuelTableKey()` 归一**：`GB_TABLE1` 只有 `rawCoal` 一行燃煤，
 *      没有 `cleanedCoal` / `otherWashedCoal` / `briquette` / `otherCoal`。
 *      直接把界面小节名当表 1 键传进去，这四个煤种拿到的 `of` 恒为 `null`，
 *      其 `scope1` 行会被「算不出就不写」规则**静默丢弃**。
 *   2. `scope1`：每个可算出的煤种一行 `{ name, activity_data, emission_factor }`。
 *      `emission_factor = FC × NCV × 1e-6 × CC × OF × 44/12 ÷ FC`，保留 10 位小数。
 *   3. `scope2`：仅在 `purchasedElectricity > 0` 时写净购入电力一行。
 *   4. `desulf`：本期实测层不含脱硫剂消耗，写 `0`（不猜）。
 *   5. `nationalStandardInputs`：逐键写入已填的原始值；缺失的键不写。
 *   6. 全部为空时返回空字符串 `''`，让 `validateEmissionData` 报「请填写排放数据」。
 *
 * @returns `emissionData` JSON 字符串；无任何有效数据时为空串
 */
export function buildEmissionData(inputs: MeasuredInputs): string {
  const root: JsonRecord = {}
  const scope1: JsonRecord[] = []
  const nationalStandardInputs: JsonRecord = { templateType: TEMPLATE_POWGEN_25 }
  /** 是否收到过任何一个真实的用户输入（决定「全空」时是否返回空串） */
  let hasAnyInput = false

  for (const prefix of FUEL_PREFIXES) {
    const values = readFuelInputs(inputs, prefix)
    const { fc, ncv, carbonPercent, ashOf } = values

    const hasAnyValue = fc !== null || ncv !== null || carbonPercent !== null || ashOf !== null
    if (!hasAnyValue) continue
    hasAnyInput = true

    // CC 只由该煤种自己的碳含量与发热量推导（逐煤种不同，不可跨煤种复用）
    const cc = deriveCarbonContent(carbonPercent, ncv)
    // OF 的查表键必须归一：五个界面小节共用国标表 1 的「燃煤」行
    const oxidation = resolveOxidationRate(fuelTableKey(prefix), ashOf)
    const of = oxidation.value

    // 原始值进 nationalStandardInputs：缺失的键不写，绝不写 0 / null
    if (fc !== null) nationalStandardInputs[inputKey(prefix, 'Fc')] = fc
    if (ncv !== null) nationalStandardInputs[inputKey(prefix, 'Ncv')] = ncv
    if (cc !== null) nationalStandardInputs[inputKey(prefix, 'Cc')] = cc
    if (of !== null) nationalStandardInputs[inputKey(prefix, 'Of')] = of

    // scope1 行要求四项齐全且消耗量为正；否则不写该行（不编造因子）
    if (fc === null || fc <= 0 || ncv === null || cc === null || of === null) continue

    const emission = fc * ncv * BURN_COEFFICIENT * cc * of * CO2_PER_C
    if (!Number.isFinite(emission) || emission < 0) continue

    const factor = Number((emission / fc).toFixed(FACTOR_SCALE))
    scope1.push({
      name: FUEL_DISPLAY_NAME[prefix],
      activity_data: fc,
      emission_factor: factor,
    })
  }

  if (scope1.length > 0) root.scope1 = scope1

  const purchasedElectricity = asNumber(inputs.purchasedElectricity)
  if (purchasedElectricity !== null && purchasedElectricity > 0) {
    hasAnyInput = true
    // 未显式给出电网因子时用系统预置值（2022 年度全国因子），与「系统预置」层同源
    const electricityEmissionFactor =
      asNumber(inputs.electricityEmissionFactor) ?? systemPresetValue('gridEmissionFactor') ?? null
    if (electricityEmissionFactor !== null) {
      root.scope2 = [
        {
          name: NET_PURCHASED_ELECTRICITY_NAME,
          activity_data: purchasedElectricity,
          emission_factor: electricityEmissionFactor,
        },
      ]
      nationalStandardInputs.electricityEmissionFactor = electricityEmissionFactor
      // 因子三要素（D-19-04）：值 + 年度 + 出处必须同源写入。
      // 年度/出处来自 systemPresets 的常量，本文件不写第二份字面量。
      nationalStandardInputs.gridEmissionFactor = electricityEmissionFactor
      nationalStandardInputs.gridFactorYear = GRID_FACTOR_YEAR
      nationalStandardInputs.gridFactorSource = GRID_FACTOR_SOURCE
    }
    nationalStandardInputs.purchasedElectricity = purchasedElectricity
  }

  // 本期实测层不含脱硫剂消耗：如实写 0，不做任何猜测
  root.desulf = 0

  // 来源声明：只有 buildDataSource 返回非 null 时才写键。
  // 未声明（或 type 非法）时载荷键集/键序与改造前逐字一致。
  const dataSource = buildDataSource(inputs.dataSource)
  if (dataSource !== null) root.dataSource = dataSource

  root.nationalStandardInputs = nationalStandardInputs

  // 「无任何有效数据」与「有数据但算不出排放行」是两件事：
  // 前者返回空串（让校验器报「请填写排放数据」），后者仍保留原始值供审核追溯。
  // 销判断只看真实输入，不看 prefill 的 templateType——否则空表单会产出一份零排放草稿。
  if (!hasAnyInput) return ''

  return JSON.stringify(root, null, 2)
}

/**
 * 两数收敛表单的入参（Phase 20 的简化流程消费；与 25 参路径**并列**存在）。
 *
 * 与 `MeasuredInputs` 的区别不是「参数多少」而是「谁负责算」：这里企业只给
 * 两个排放量，煤种与化验数据不再逐个录入，直接排放量由企业自行核算后填报。
 */
export interface TwoNumberInputs {
  /** 化石燃料燃烧（范围一）排放量，吨 CO₂e */
  fossilEmission?: number | null
  /** 净购入电量，MWh */
  purchasedElectricity?: number | null
  /** 电网排放因子；缺省取系统预置的 2022 年度全国因子 */
  electricityEmissionFactor?: number | null
  /** 数据来源声明；未声明时载荷不出现该键 */
  dataSource?: DataSourceDeclaration | null
}

/**
 * 由「两个排放量」构造 `emissionData` JSON 字符串。
 *
 * 形状是 REQ-S1-01 的裸载荷：标量 `scope1` + 一行 `scope2`，**不带** `templateType`。
 *
 * 与 `buildEmissionData` 并列而非替换——25 参路径仍是向导的默认构造器，两者互不调用。
 *
 * 行为（顺序即载荷键序）：
 *   1. `fossilEmission` 非有限数或 `<= 0` → 返回空串。**不写 `scope1: 0`**：
 *      0 正是后端 19-02 要拒绝的形态，前端不该生产它，也不该替企业声明
 *      「本期无直接排放」。
 *   2. `root.scope1 = fossilEmission`（标量，不是数组）。
 *   3. `purchasedElectricity` 有限且 `> 0` 时写 `scope2` 一行与因子三要素；
 *      因子取不到时不写 scope2 行（不编造）。
 *   4. `nationalStandardInputs` 只在确实写了至少一个键时才挂到载荷上。
 *   5. `dataSource` 经 `buildDataSource` 处理，非 null 才写键。
 *   6. 不写 `desulf` / `totalEmission` / `scope3`：缺省即 0 由后端
 *      `parsePositiveOrZero` 处理，写 0 等于替企业声明「本期无过程排放」。
 *
 * @returns `emissionData` JSON 字符串；`fossilEmission` 缺失或非正时为空串
 */
export function buildTwoNumberEmissionData(inputs: TwoNumberInputs): string {
  const fossilEmission = asNumber(inputs.fossilEmission)
  if (fossilEmission === null || fossilEmission <= 0) return ''

  const root: JsonRecord = { scope1: fossilEmission }
  const nationalStandardInputs: JsonRecord = {}

  const purchasedElectricity = asNumber(inputs.purchasedElectricity)
  if (purchasedElectricity !== null && purchasedElectricity > 0) {
    const electricityEmissionFactor =
      asNumber(inputs.electricityEmissionFactor) ?? systemPresetValue('gridEmissionFactor') ?? null

    nationalStandardInputs.purchasedElectricity = purchasedElectricity

    // 因子三要素与 scope2 行同源写入；因子取不到时只留电量，不编造排放行
    if (electricityEmissionFactor !== null) {
      root.scope2 = [
        {
          name: NET_PURCHASED_ELECTRICITY_NAME,
          activity_data: purchasedElectricity,
          emission_factor: electricityEmissionFactor,
        },
      ]
      nationalStandardInputs.electricityEmissionFactor = electricityEmissionFactor
      nationalStandardInputs.gridEmissionFactor = electricityEmissionFactor
      nationalStandardInputs.gridFactorYear = GRID_FACTOR_YEAR
      nationalStandardInputs.gridFactorSource = GRID_FACTOR_SOURCE
    }
  }

  // 只有确实写了键才挂载：空对象同样会改变载荷键集
  if (Object.keys(nationalStandardInputs).length > 0) {
    root.nationalStandardInputs = nationalStandardInputs
  }

  const dataSource = buildDataSource(inputs.dataSource)
  if (dataSource !== null) root.dataSource = dataSource

  return JSON.stringify(root, null, 2)
}

/**
 * `buildTwoNumberEmissionData` 的**对偶**：把已存的两数载荷反解回表单的两个输入框。
 *
 * <p>为什么必须有它：编辑/驳回重提时表单要显示「原来填的是什么」。此前
 * `applyInitial` 只把 `emissionData` 原文塞进 `formModel.emissionData`，两个
 * `el-input-number` 绑定的 `fossilEmission` / `scope2Emission` 仍是 null，
 * 于是「修改重提」打开后标题和周期都在、两个排放数却是空的，公式条显示
 * 「= 待填写」。企业看不到审核员指出的原值，只能凭记忆重填——驳回整改
 * 会退化成二次错误。</p>
 *
 * <p>只认本构造器产出的裸载荷形状（标量 `scope1` + `nationalStandardInputs`
 * 里的 `purchasedElectricity`）。25 参历史载荷（`scope1` 是数组）**不反解**，
 * 返回 null，由调用方保留原文——那些报告的两数本来就无从对应，
 * 猜一个值填进去比留空更危险。</p>
 *
 * @returns 命中两数形状时返回两个数；形状不符（含解析失败）返回 null
 */
export function parseTwoNumberEmissionData(
  raw: string | null | undefined,
): { fossilEmission: number | null; purchasedElectricity: number | null } | null {
  if (!raw) return null

  let root: unknown
  try {
    root = JSON.parse(raw)
  } catch {
    return null
  }
  if (root === null || typeof root !== 'object' || Array.isArray(root)) return null

  const record = root as JsonRecord
  const scope1 = record.scope1
  // 两数载荷的 scope1 是标量；数组是 25 参历史形状，不属于本函数的管辖范围
  if (typeof scope1 !== 'number' || !Number.isFinite(scope1)) return null

  const nsi = record.nationalStandardInputs
  const purchasedElectricity =
    nsi !== null && typeof nsi === 'object' && !Array.isArray(nsi)
      ? asNumber((nsi as JsonRecord).purchasedElectricity as number | null | undefined)
      : null

  return { fossilEmission: scope1, purchasedElectricity }
}
