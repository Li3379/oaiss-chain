/** 模板类型：发电企业（25 参）/ 电网企业（9 参） */
export type TemplateType = 'POWGEN_25' | 'POWERGRID_9'

/**
 * 模板的大小上限，与后端 `ImportFileGuard.MAX_TEMPLATE_BYTES` 对齐（同为 5MB）。
 *
 * <p>注意 Spring multipart 那一层是 50MB（`application.yml` 的 `max-file-size`），
 * 它只决定「请求能不能进 DispatcherServlet」，比这里宽得多。前端先拦在 5MB，
 * 是为了省掉一次注定被 `ImportFileGuard` 拒收的上传，而不是复刻那一层的阈值。</p>
 */
export const TEMPLATE_MAX_FILE_SIZE = 5 * 1024 * 1024

/**
 * 单条逐单元格校验错误。
 *
 * 后端只给机器可读的 `errorCode` 与期望范围，中文文案由前端
 * `carbonTemplate.err*` 映射生成（后端不拼中文，避免绕过 i18n 镜像门禁）。
 */
export interface ImportErrorItem {
  /** Excel 行号（1-based，与界面一致） */
  row: number
  /** 中文列名（定位辅助） */
  column: string
  /** Excel 原生单元格地址，如 "C5" */
  cell: string
  /**
   * 后端机器可读错误码，取值共 8 个：
   * `import.required` / `import.notNumber` / `import.belowMin` / `import.aboveMax` /
   * `import.notInteger` / `import.noDataRows` / `import.magnitudeOutOfRange` /
   * `import.allParametersBlank`（元数据齐全但核算参数全空，REQ-S5-01）
   */
  errorCode: string
  /** 期望值或取值范围（人读文本） */
  expected: string
  /** 文案插值参数 */
  args?: string[]
}

/**
 * 预览体带出的表单预填元数据。
 *
 * `outputQuantity` 由后端转成数值后放入；若后端仍返回字符串，
 * `onConfirmImport` 合并时会再 `Number(...)` 兜一层。
 */
export interface TemplateSuggestedMeta {
  accountingPeriod?: string
  title?: string
  calculationMethod?: string
  outputQuantity?: number | null
  enterpriseName?: string
  reportingYear?: number
  periodYear?: number
  periodQuarter?: number | null
  netElectricityNegative?: boolean
}

/** 导入预览响应（valid=false 也是 HTTP 200 的业务结果） */
export interface TemplatePreviewResponse {
  /** 解析与计算是否全部通过；false 时应展示错误清单而非预览明细 */
  valid: boolean
  templateType: TemplateType
  /** 解析到的非空数据行数 */
  rowCount: number
  /** 计算出的总排放量；valid=false 时为 null */
  totalEmission: number | null
  /** 逐单元格错误明细，最多 50 条 */
  errors: ImportErrorItem[]
  /** 真实错误总数（不受 50 条上限截断） */
  totalErrors: number
  /** 明细是否被 50 条上限截断 */
  truncated: boolean
  /** 可直接落库的 emissionData JSON；valid=false 时为 null */
  emissionData: string | null
  /** 表单预填元数据；valid=false 时为 null */
  suggestedMeta: TemplateSuggestedMeta | null
  /** 净电量为负（仅电网模板有意义） */
  netElectricityNegative?: boolean
}