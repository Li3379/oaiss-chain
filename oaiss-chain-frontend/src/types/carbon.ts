/** 碳报告请求 */
export interface CarbonReportRequest {
  accountingPeriod: string
  title: string
  reportType: number
  emissionData: string
  calculationMethod?: string
  attachments?: string
  signatureData?: string
  // ===== 组件1：配额发放依据 =====
  /** 核算年份（唯一约束建在 periodYear + periodQuarter 上，不依赖 accountingPeriod 字符串） */
  periodYear?: number
  /** 核算季度 1-4；年度报告不传 */
  periodQuarter?: number
  /** 发电量（MWh）——配额公式的乘数因子 */
  outputQuantity?: number
  /** 发电量单位，固定 MWh */
  outputUnit?: string
  /** 机组类别 I/II/III/IV，决定查哪一行基准值 */
  unitType?: string
}

/**
 * 工作台「待办事项」计数（D-16-02）。
 *
 * 口径 = 草稿 + 被驳回，即「需要企业自己做点什么的报告」。
 * `count` 恒等于 `draftCount + rejectedCount`（服务端做加法，不是第三次查询）。
 *
 * 注意：本接口**没有**任何企业标识字段——统计哪家企业由登录态决定，
 * 前端无法也不应该指定（T-16-01）。
 */
export interface MyTodoCountResponse {
  /** 待办总数 = 草稿数 + 被驳回数 */
  count: number
  /** 草稿数量（status = DRAFT） */
  draftCount: number
  /** 被驳回数量（status = REJECTED） */
  rejectedCount: number
}

/** 碳报告响应 */
export interface CarbonReportResponse {
  id: number
  reportNo: string
  enterpriseId: number
  enterpriseName: string
  accountingPeriod: string
  title: string
  reportType: number
  emissionData: string
  totalEmission: number
  scope1Emission: number
  scope2Emission: number
  scope3Emission: number
  calculationMethod: string
  status: number
  statusText: string
  reviewerId: number
  reviewerName: string
  reviewComment: string
  reviewedAt: string
  signatureData: string
  /** 签名验证结果：true=有效 false=无效(可能被篡改) null=无签名或未验证 */
  signatureValid?: boolean | null
  /**
   * AC-1：本次验签实际命中的密钥（只读，来自验签结果而非列值）。
   * 有它才能在「密钥已轮换」时说清是 v 几验过的，而不是笼统一句「防篡改有效」。
   */
  signatureKeyId?: number | null
  /** 命中钥的版本（同一用户内唯一）；未命中为 null */
  signatureKeyVersion?: number | null
  /** 命中钥状态：0=revoked（历史钥）/1=active/2=expired；未命中为 null */
  signatureKeyStatus?: number | null
  /**
   * AC-1：验签判定理由。`signatureValid=false` 只有 NO_KEY_MATCH_ALL 才等于
   * 「有钥但都验不过」（篡改证据）；NO_KEY_FOR_USER / KEY_UNUSABLE /
   * VERIFICATION_ERROR 是「没法判」，UI 不得渲染成「防篡改异常」。
   */
  signatureVerificationReason?: string | null
  blockchainTxHash: string
  onChainAt: string
  /** 链上存证标记：HISTORICAL_MOCK 表示该哈希仅存于本地库，链上并不存在 */
  chainMark?: string | null
  chainMarkReason?: string | null
  chainMarkedAt?: string | null
  attachments: string
  createdAt: string
  updatedAt: string
  // ===== 组件1：配额发放结果（只读，由审核流程写入）=====
  /** 本报告发放的配额量（吨）；未发放为 null */
  quotaAllocatedAmount?: number | null
  /** 发放状态机：NONE/ALLOCATED/REVOKED/PENDING_RETRY/REVOKE_FAILED；未发放为 null */
  allocationState?: string | null
  /** 盈余（正）或缺口（负），单位吨；judgement 为 UNDETERMINED 时为 null */
  quotaSurplusOrGap?: number | null
  /** 判定：SURPLUS/SHORTFALL/UNDETERMINED；未发放为 null */
  quotaJudgement?: string | null
  // ===== 排放强度合理性提示（判据 6 第二半 / REQ-P-09）=====
  // 注意：这四个 intensity* 字段**只有 getReport（详情）**会填。
  // 待审列表走 getPendingReports，返回的是实体（Page<CarbonReport>），
  // 因此列表行上 intensityCode 恒为 undefined —— 审核弹窗必须显式取详情。
  /** 报告产量/发电量（MWh）；配额开关关闭时通常为 null */
  outputQuantity?: number | null
  /** 产量单位，本轮固定 MWh */
  outputUnit?: string | null
  /** 机组类别 I/II/III/IV，决定查哪一行基准值 */
  unitType?: string | null
  /** 核算年份（基准值按该年度查） */
  periodYear?: number | null
  /** 核算季度 1-4；年度报告为 null */
  periodQuarter?: number | null
  /** 强度是否可评估；false 表示缺产量或缺基准值，不渲染任何提示 */
  intensityAssessable?: boolean | null
  /** 强度 tCO2/MWh（排放量 ÷ 产量，6 位小数）；不可评估时为 null */
  intensityTco2PerMwh?: number | null
  /** INTENSITY_NORMAL / INTENSITY_OUT_OF_RANGE / INTENSITY_UNAVAILABLE / INTENSITY_NO_BENCHMARK */
  intensityCode?: string | null
  /** 给审核员看的可解释文案；仅 INTENSITY_OUT_OF_RANGE 时非空 */
  intensityDetail?: string | null
  // ===== 审核一屏的只读事实（Phase 22 / REQ-S3-01..04，只有详情与审核返回会填）=====
  //
  // 这一组全部由**服务端**从载荷解析后下发，前端不得自行解析 emissionData，
  // 也不得回退到 systemPresets 的 GRID_FACTOR_* 常量（D-22-07 / D-22-10）。
  /** 数据来源声明；未声明为 null（判据是 type 为空，不是 voucherNo 为空） */
  dataSource?: DataSourceDeclaration | null
  /** 后端确认的电网排放因子年度；载荷未带该键为 null */
  gridFactorYear?: number | null
  /** 因子权威出处字符串；载荷未带该键为 null */
  gridFactorSource?: string | null
  /** 本期净购入电量（MWh）；载荷未带该键为 null */
  purchasedElectricity?: number | null
  /** 本期实际应用的电网排放因子；载荷未带该键为 null */
  electricityEmissionFactor?: number | null
  /** 该企业上一期非驳回报告的同一组排放项；无上期为 null（不得补 0） */
  priorEmission?: PriorEmission | null
  /** 最近一次审核轮次 = MAX(round_no)；无审核历史为 null（不是 0） */
  lastReviewRound?: number | null
  /** 本次审核是否已成功上链（只在审核响应里被赋值） */
  chainCommitted?: boolean | null
  /** 上链失败的可读原因；chainCommitted 为 true 时为 null */
  chainFailureReason?: string | null
  /**
   * 链上全部版本（「上链履历」）。**只有 `includeChainHistory=true` 时才下发**。
   *
   * 三种取值语义完全不同，页面必须分开渲染（T-22-16）：
   * - `undefined` / `null`：未请求或请求失败 → error 态 + 刷新；
   * - `[]`：请求成功且链上确实没有版本 → 中性空态；
   * - 非空：按「最新在前」排列。
   */
  chainVersions?: ChainReportVersion[] | null
}

/**
 * 链上某一版快照的最低披露字段（后端 `ChainReportVersionDto`）。
 *
 * **刻意不含任何哈希字段**：企业端不得看到交易哈希（Phase 8 R1 / T-10-03），
 * 后端在类型层面就不下发，前端也没有可渲染的字段。
 */
export interface ChainReportVersion {
  /** 上链时间（RFC3339，链码写入） */
  createdAt: string
  /** 核算周期，如 2026-Q1；v1 老记录没有 */
  accountingPeriod: string
  /** 总排放量（tCO2e，字符串保精度）；v1 老记录没有 */
  totalEmission: string
  scope1Emission?: string
  scope2Emission?: string
  scope3Emission?: string
  /** 快照版本：'v1' | 'v2'；未知值原样显示 */
  schemaVersion: string
}

/**
 * 数据来源声明（后端 `DataSourceDeclarationDto`）。
 *
 * 未声明时整个对象为 null：判据是 `type` 为空——只填了凭证编号而没有来源类型的
 * 对象不是可判定的声明（D-22-08）。已声明但没填凭证号是合法状态，必须区分开。
 */
export interface DataSourceDeclaration {
  /** METERED / OFFICIAL_DEFAULT / THIRD_PARTY_REPORT */
  type: string
  voucherNo?: string | null
  issuer?: string | null
  issuedOn?: string | null
}

/**
 * 上期同一组排放项（后端 `PriorEmissionDto`）。
 *
 * 缺字段时该行的「排放报告(核查前)」格渲染「无上期」，**不得补 0**：
 * 0 表示「上期确实没有这项排放」，与「没有上期报告」是两件事。
 */
export interface PriorEmission {
  reportNo?: string | null
  accountingPeriod?: string | null
  scope1Emission?: number | null
  scope2Emission?: number | null
  scope3Emission?: number | null
  totalEmission?: number | null
}

/** 审核请求 */
export interface ReviewRequest {
  reportId: number
  reviewResult: number
  reviewComment: string
}

export interface BatchCertifyRequest {
  reportIds: number[]
  reviewResult: number
  reviewComment?: string
}

export interface BatchCertifyResponse {
  totalCount: number
  successCount: number
  failureCount: number
  successReportIds: number[]
  errorMessages: string[]
}

/**
 * 上一期可沿用的稳定参数与来源（REQ-P-04 / REQ-P-05）。
 *
 * <p><b>键名与持久化口径显式区分</b>：`nationalStandardInputs` 里的 `*Cc` 是 tC/TJ、
 * `*Ncv` 是国标口径，而这里 `*CarbonPercent` 是百分数、`*NcvKjPerKg` 是 kJ/kg。
 * 同名键会让两套量纲混成一套（27.84 与 58.2 都是「碳含量」，差着 100 倍）。</p>
 *
 * <p><b>这里没有消耗量</b>：`*Fc`、净购入电量、发电量是本期实测值，
 * 沿用上期等于「忘改旧值就提交」。后端返回体里根本没有这些键。</p>
 */
export interface PriorPeriodParamsResponse {
  found: boolean
  /** 未找到时的原因：「无上期报告」/「无可用上期参数」/「上期参数格式不可解析」/「上期报告被驳回，无可用参数」 */
  reason?: string | null
  priorReportId?: number | null
  priorReportNo?: string | null
  periodYear?: number | null
  periodQuarter?: number | null
  status?: number | null
  statusText?: string | null
  /** 上期报告最后更新时间（实体真实列） */
  updatedAt?: string | null
  /** 提交人姓名——注意是「提交人」不是「修改人」：实体无 updatedBy 列 */
  submitterName?: string | null
  templateType?: string | null
  /** 稳定参数：10 个 `*CarbonPercent`/`*NcvKjPerKg` + 脱硫 2 + 电网 1 */
  params: Record<string, number | undefined>
  /** 由其他量反算而非原样留存的键（当前为五个 `*CarbonPercent`） */
  derivedKeys?: string[]
  /** 被跳过的「已驳回」期次，如 `["2025-Q4"]` */
  skippedRejectedPeriods?: string[]
}

/**
 * 行业发电基准值（REQ-P-02）。
 *
 * <p>生态环境部公开发布的行业缺省值（`V26__seed_power_benchmarks.sql` 三源交叉验证），
 * 不是任何企业的私有数据。企业填报时在「企业档案」只读层按
 * `unitType` × `benchmarkYear` 组 4 行 × 3 列展示。</p>
 *
 * <p>字段与后端 `IndustryBenchmark` 实体逐字一致；`benchmarkValue` 是
 * tCO2/MWh，精度 6 位以容纳官方原始精度。</p>
 */
export interface IndustryBenchmarkResponse {
  /** 行业代码，本轮固定 `POWER` */
  industryCode: string
  /** 机组类别：I / II / III / IV */
  unitType: string
  /** 基准年度 */
  benchmarkYear: number
  /** 基准值类别，本轮固定 `GENERATION_BENCHMARK` */
  benchmarkKind: string
  /** 基准值（tCO2/MWh） */
  benchmarkValue: number
  /** 基准值单位，本轮固定 `tCO2/MWh` */
  benchmarkUnit: string
}

/** 碳报告实体 (ThirdParty接口返回) */
export interface CarbonReport {
  id: number
  reportNo: string
  enterpriseId: number
  submitterId: number
  accountingPeriod: string
  title: string
  reportType: number
  emissionData: string
  totalEmission: number
  scope1Emission: number
  scope2Emission: number
  scope3Emission: number
  calculationMethod: string
  status: number
  reviewerId: number
  reviewComment: string
  reviewedAt: string
  signatureData: string
  blockchainTxHash: string
  onChainAt: string
  attachments: string
  createdAt: string
  updatedAt: string
  deleted: boolean
}
