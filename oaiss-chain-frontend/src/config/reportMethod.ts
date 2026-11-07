/**
 * 报告核算口径（`CarbonReport.calculationMethod`）的落库值与如实反解。
 *
 * ## 为什么要集中在这里
 *
 * 口径曾经是用户手填的自由文本（填报弹窗里一个 textarea），于是任何报告都能
 * 自称「国标核算」——而实际可能是三列估算器里随手填的因子。详情页又用逻辑或
 * 默认字符串兜底，让空口径也被包装成国标核算。两处叠加构成对审核员的
 * 虚假陈述（判据 7 / REQ-P-10 / T-15-50）。
 *
 * 现在口径只能由系统按「填数来源」写入，界面只读展示；空值或未知文本一律
 * 显示「未标注口径」，**绝不**回落到国标标准名。
 *
 * ## 白名单必须包含后端既有落库值（T-15-52）
 *
 * `CarbonTemplateService` 在模板导入路径写入的是两种带「（导入）」后缀的字符串
 * （`CarbonTemplateService.java:332-334`）：
 *
 *   - `GB/T 32150-2015 发电企业25参数国标公式（导入）`
 *   - `GB/T 32150-2015 电网企业9参数国标公式（导入）`
 *
 * 这是 Phase 9/10 已入库的存量导入报告的真实口径值。白名单必须**逐字**包含它们，
 * 否则那些报告会被标成「未标注口径」。
 *
 * 识别方式刻意用**显式白名单 + 精确匹配**：`startsWith('GB/T')` 之类的模糊匹配
 * 会把任意自称国标的自由文本也认成国标口径，而这正是判据 7 要禁止的伪造。
 */
import { t } from '../i18n'

/**
 * 系统写入的口径标识（`as const`，落库值即展示来源）。
 *
 * 三项都短于后端 `CarbonReport.calculationMethod` 的 100 字符列约束。
 * `LEGACY_FREE_TEXT` 仅用于「识别历史自由文本」这一概念，**永不写入**。
 */
export const METHOD_CODE = {
  /** 表单主路径：本期实测层 → 国标公式构造器 */
  STANDARD_FORM: 'GB/T 32150-2015 国标参数法',
  /** 模板导入路径（后端建议值为空时的缺省落库值） */
  STANDARD_TEMPLATE: 'GB/T 32150-2015 国标模板参数法',
  /** 历史自由文本哨兵：只用于识别，不写入任何请求体 */
  LEGACY_FREE_TEXT: 'legacy:free-text',
} as const

export type MethodCode = (typeof METHOD_CODE)[keyof typeof METHOD_CODE]

/**
 * 后端模板导入实际落库的两种口径字符串（逐字对齐
 * `CarbonTemplateService.java:332-334`，注意「25参数」「9参数」之间没有空格）。
 */
const BACKEND_IMPORT_METHODS = [
  'GB/T 32150-2015 发电企业25参数国标公式（导入）',
  'GB/T 32150-2015 电网企业9参数国标公式（导入）',
] as const

/**
 * 已知值 → i18n 标签键。
 *
 * 用字面量键（不拼模板字符串），i18n-verify 才能把它当成「被引用」反向校验。
 */
const LABEL_KEY_BY_VALUE: Record<string, string> = {
  [METHOD_CODE.STANDARD_FORM]: 'reportMethod.standardForm',
  [METHOD_CODE.STANDARD_TEMPLATE]: 'reportMethod.standardTemplate',
  [BACKEND_IMPORT_METHODS[0]]: 'reportMethod.standardTemplate',
  [BACKEND_IMPORT_METHODS[1]]: 'reportMethod.standardTemplate',
}

/** 「未标注口径」的展示文案（详情页与表单共用，避免两处措辞分叉） */
export const unlabeledMethodLabel = (): string => t('reportMethod.unlabeled')

/**
 * 把落库口径反解为人读标签。
 *
 * - 白名单命中 → 对应标签（表单=国标参数法 / 导入=国标模板参数法）
 * - 空值、未知自由文本 → 「未标注口径」
 *
 * 返回值集合中**永不**包含裸标准名作为兜底。
 */
export function methodLabel(raw: string | null | undefined): string {
  if (typeof raw !== 'string') return unlabeledMethodLabel()
  const key = LABEL_KEY_BY_VALUE[raw.trim()]
  return key ? t(key) : unlabeledMethodLabel()
}

/** 该口径是否属于「未标注」（空 / 未知文本）——详情页据此附注原始内容 */
export function isUnlabeledMethod(raw: string | null | undefined): boolean {
  if (typeof raw !== 'string') return true
  const trimmed = raw.trim()
  if (!trimmed) return true
  return LABEL_KEY_BY_VALUE[trimmed] === undefined
}

/** 已知落库值的只读列表（测试与文档同步用） */
export const KNOWN_METHOD_VALUES: readonly string[] = [
  METHOD_CODE.STANDARD_FORM,
  METHOD_CODE.STANDARD_TEMPLATE,
  ...BACKEND_IMPORT_METHODS,
]
