/**
 * 信誉等级 → 展示词表（**单一真相源**）。
 *
 * ## 为什么需要这个文件
 *
 * 后端 `CreditLevelEnum` 只下发枚举 code（`EXCELLENT` / `GOOD` / `WARNING` /
 * `DANGER` / `FROZEN`），中文描述留在 Java 侧且全仓无人读取。前端于是各写各的：
 * 企业端 `CreditScore.vue` 有一份页面内局部映射，管理员端
 * `CertificateManage.vue` / `CreditManage.vue` 干脆直接把 code 塞进表格
 * （`<el-table-column prop="level" />`）——同一个等级，企业看到「危险」，
 * 管理员看到的却是 `DANGER`，英文界面连翻译都没有。
 *
 * 因此「code → 词条」只在**本文件**出现，页面只能调用下面的函数。
 * 词条复用既有的 `creditScore.level*`（zh-CN / en-US 均已存在，**不新增键**）。
 *
 * ## 未知 code 不猜
 *
 * 历史数据里可能存在字母等级（`AAA` / `D`）或空值。这类值一律**不翻译**：
 * 函数返回 `undefined`，由调用方回退原始值或缺省占位符——把 `AAA` 硬映射成
 * 某个区间等级，等于伪造了一个后端从未下发的评级。
 */

import { CreditLevelEnum } from '../types/enums'

/** Element Plus 标签语义色（与企业端等级徽标/排行榜既有取值一致） */
export type CreditLevelTagType = 'success' | 'primary' | 'warning' | 'info' | 'danger'

export interface CreditLevelMeta {
  /** 标签语义色 */
  type: CreditLevelTagType
  /** 既有 i18n 词条键（`creditScore.level*`） */
  labelKey: string
}

/**
 * 枚举 code → 展示元数据。
 *
 * 值类型显式带上 `undefined`：查表命中是常态，未命中是**预期内**的情况
 * （旧数据 / 后端新增等级），类型系统必须如实反映，而不是假装总有值。
 */
export const CREDIT_LEVEL_META: Record<string, CreditLevelMeta | undefined> = {
  [CreditLevelEnum.EXCELLENT]: { type: 'success', labelKey: 'creditScore.levelExcellent' },
  [CreditLevelEnum.GOOD]: { type: 'primary', labelKey: 'creditScore.levelGood' },
  [CreditLevelEnum.WARNING]: { type: 'warning', labelKey: 'creditScore.levelWarning' },
  [CreditLevelEnum.DANGER]: { type: 'danger', labelKey: 'creditScore.levelDanger' },
  [CreditLevelEnum.FROZEN]: { type: 'danger', labelKey: 'creditScore.levelFrozen' },
}

/** 等级 code → 元数据；未知 code / 空值返回 undefined（不猜） */
export function creditLevelMeta(level?: string | null): CreditLevelMeta | undefined {
  return level ? CREDIT_LEVEL_META[level] : undefined
}

/** 等级 code → i18n 词条键；未知 code / 空值返回 undefined */
export function creditLevelLabelKey(level?: string | null): string | undefined {
  return creditLevelMeta(level)?.labelKey
}

/** 等级 code → 标签语义色；未知 code / 空值回退 `info` */
export function creditLevelType(level?: string | null): CreditLevelTagType {
  return creditLevelMeta(level)?.type ?? 'info'
}

/**
 * 等级 code → 可直接渲染的文案。
 *
 * @param level    后端下发的等级 code
 * @param t        i18n 的 `t`（组件内 `useI18n().t`，保证切换语言即时生效）
 * @param fallback 等级缺失时的占位符（默认 `-`）
 *
 * 已知等级走词条；未知等级回退原始 code（宁可显示 `AAA`，也不冒充某个等级）；
 * 空值回退 `fallback`。
 */
export function creditLevelText(
  level: string | null | undefined,
  t: (key: string) => string,
  fallback = '-',
): string {
  const meta = creditLevelMeta(level)
  if (meta) return t(meta.labelKey)
  return level ? level : fallback
}
