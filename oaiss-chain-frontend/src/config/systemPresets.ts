/**
 * 参数分层模型与「系统预置」常量（Phase 15 / D-15-03 / REQ-P-02）。
 *
 * ## 为什么需要这个文件
 *
 * 「创建碳核算报告」原先要求企业自己填 13 个专业参数，其中相当一部分根本不该由
 * 企业提供——区域电网排放因子、脱硫排放因子、脱硫转化率、碳氧化率缺省值都是
 * 国家主管部门公布或国标给定的**预置值**。用户反复查找、抄错、抄成旧年份，
 * 是这类参数最主要的错误来源。
 *
 * 本文件把「谁该提供」显式化：
 *
 *   1. 企业档案（enterpriseProfile）——我是谁：企业名、行业、机组类型、行业基准值
 *   2. 系统预置（systemPreset）  —— 国家/国标已给定，不必手填
 *   3. 沿用上期（carriedOver）   —— 上期报告已核验过的稳定参数
 *   4. 本期实测（measured）      —— 只有这一类必须由企业本期填写
 *   5. 专业推导（derived）       —— 由实测值按国标式算出，不给输入框
 *   6. 配额参数（quotaOptional） —— 发电量、机组类型，缺省不填也能存草稿（D-15-09）
 *
 * ## 口径约束（不可漂移）
 *
 * 碳氧化率**必须**从 `GB_TABLE1.rawCoal.oxidationRate` 取值引用，不得在本文件写
 * `0.98` 字面量。两个数字源一旦漂移，界面显示 98% 而后端按另一个值复算，
 * 审核员复算结果就会对不上（T-15-10）。
 *
 * 其余三项与 `TemplateFieldRegistry` 的示例值、`CarbonFormulaCalculator.vue`
 * 的载入模板保持同一口径。四项全部「可改」——用户点击即转为本期实测输入。
 *
 * 电网因子唯一数字源是 `SYSTEM_PRESETS` 中 `gridEmissionFactor` 项的 `value`；
 * 年度与出处由 `GRID_FACTOR_YEAR` / `GRID_FACTOR_SOURCE` 承载。其它文件（含
 * `reportPayload.ts`）不得写 `0.5703` 字面量，必须 import 或经 `systemPresetValue` 取值，
 * 否则又会出现「两处口径」——正是本阶段要消灭的缺陷。
 */

import { GB_TABLE1 } from './gbTable1'

/**
 * 六个参数层（判据 1 的五层 + D-15-03 追加的配额可选层）。
 *
 * 键名同时是 i18n `paramLayer.<key>` 的词条名与 `el-collapse-item` 的 `name`。
 */
export const PARAM_LAYER = {
  /** 企业档案：企业名/行业/机组类型/行业基准值，只读 */
  enterpriseProfile: 'enterpriseProfile',
  /** 系统预置：国标/主管部门给定值，只读 */
  systemPreset: 'systemPreset',
  /** 沿用上期：上期报告已核验的稳定参数 */
  carriedOver: 'carriedOver',
  /** 本期实测：唯一必须本期填写的层 */
  measured: 'measured',
  /** 专业推导：由实测值按国标式算出，只读 */
  derived: 'derived',
  /** 配额参数（可选）：发电量、机组类型，缺省不填也能存草稿 */
  quotaOptional: 'quotaOptional',
} as const

export type ParamLayer = (typeof PARAM_LAYER)[keyof typeof PARAM_LAYER]

/** 全部层键的固定顺序，供界面按此渲染徽标与折叠组 */
export const PARAM_LAYER_ORDER: ParamLayer[] = [
  PARAM_LAYER.measured,
  PARAM_LAYER.enterpriseProfile,
  PARAM_LAYER.carriedOver,
  PARAM_LAYER.systemPreset,
  PARAM_LAYER.derived,
  PARAM_LAYER.quotaOptional,
]

/** 系统预置四项的稳定键名 */
export type SystemPresetKey =
  | 'gridEmissionFactor'
  | 'desulfEmissionFactor'
  | 'desulfConversionRate'
  | 'coalOxidationRate'

export interface SystemPreset {
  /** 稳定键名，同时用于 `paramLayer.preset.<key>` 找词条 */
  key: SystemPresetKey
  /**
   * i18n 词条名（普通字符串常量）。
   *
   * 只在本文件定义字符串、**不在此调 `t()` 解析**——`paramLayer.*` 的实际词条
   * 由表单层（Task 2）落地。这样配置层与展示层靠同一个常量对齐，不会各写一份字面量。
   */
  labelKey: string
  /** 预置值（已在计算口径上） */
  value: number
  /** 展示单位 */
  unit: string
  /** 法规/国标出处（强制非空，界面必须显示） */
  sourceRef: string
  /** 一句话补充说明（强制非空） */
  sourceNote: string
}

/** 预置词条的命名空间前缀，避免每处各写一遍字面量 */
export const SYSTEM_PRESET_LABEL_PREFIX = 'paramLayer.preset.'

/**
 * 电网因子的**发布年度**（D-19-04）。
 *
 * 这是「2022 年度」——因子对应的统计年度，也是生态环境部该次通知的发布对象年度，
 * **不是报告年度**。报告年度可以是 2026，因子仍绑定 2022。
 *
 * 载荷 `nationalStandardInputs.gridFactorYear` 取此值；不要在别处再写 `2022`。
 */
export const GRID_FACTOR_YEAR = 2022

/**
 * 电网因子的权威出处字符串。
 *
 * 载荷 `nationalStandardInputs.gridFactorSource` 的**唯一取值来源**——
 * `reportPayload.ts` 必须 import 这个常量，不得各写一份字符串。
 */
export const GRID_FACTOR_SOURCE = '生态环境部 2023-02-04 通知（环办气候函）'

/**
 * 系统预置四值。
 *
 * 顺序即界面展示顺序：电网因子 → 脱硫因子 → 脱硫转化率 → 碳氧化率。
 */
export const SYSTEM_PRESETS: SystemPreset[] = [
  {
    key: 'gridEmissionFactor',
    labelKey: `${SYSTEM_PRESET_LABEL_PREFIX}gridEmissionFactor`,
    // 唯一数字源：2022 年度全国电网平均排放因子。禁止在别处写 0.5703 字面量。
    value: 0.5703,
    unit: 'tCO2/MWh',
    sourceRef:
      '生态环境部 2023-02-04 通知（环办气候函）：2022 年度全国电网平均排放因子 0.5703 tCO₂/MWh；官方尚未发布 2023 年度以后的履约口径因子',
    sourceNote:
      '2024-12-20 公告另给 0.5366 / 0.5856 / 0.8325 kgCO₂/kWh，属「参考使用」口径，不可用于履约核算——误取 0.5366 会让范围二偏低约 6%。因子绑定发布年度，跨年度不混用',
  },
  {
    key: 'desulfEmissionFactor',
    labelKey: `${SYSTEM_PRESET_LABEL_PREFIX}desulfEmissionFactor`,
    value: 0.44,
    unit: 'tCO2/t',
    sourceRef: 'GB/T 32150-2015 脱硫过程排放核算',
    sourceNote: '石灰石完全转化时的排放因子；白云石约 0.477，按实际脱硫剂种类取',
  },
  {
    key: 'desulfConversionRate',
    labelKey: `${SYSTEM_PRESET_LABEL_PREFIX}desulfConversionRate`,
    value: 0.95,
    unit: '—',
    sourceRef: 'GB/T 32150-2015 脱硫过程排放核算',
    // 不得只写「国标默认按 100% 转化」——那会与取值 0.95 自相矛盾。
    sourceNote: '国标默认按 100% 转化；示例取 0.95，有检测报告时按报告改',
  },
  {
    key: 'coalOxidationRate',
    labelKey: `${SYSTEM_PRESET_LABEL_PREFIX}coalOxidationRate`,
    // 唯一数字源：与国标表 1 燃煤行严格相等，禁止在本文件写 0.98 字面量
    value: GB_TABLE1.rawCoal.oxidationRate as number,
    unit: '—',
    sourceRef: 'GB/T 32150-2015 表 1',
    sourceNote: '国标表 1 燃煤行推荐值；有灰渣化验数据时可按实测反推覆盖',
  },
]

/** 按稳定键名取一项预置；未知键返回 undefined（不编造） */
export function systemPreset(key: SystemPresetKey): SystemPreset | undefined {
  return SYSTEM_PRESETS.find((item) => item.key === key)
}

/** 按稳定键名取预置值；未知键返回 undefined */
export function systemPresetValue(key: SystemPresetKey): number | undefined {
  return systemPreset(key)?.value
}
