# WINDOWS 账本导出（WINDOWS-EXPORT.md）

> 本文件由运维在仓库治理时导出，原因：`.planning/` 被 `.gitignore:210` 忽略，
> 账本不随仓库走。权威副本仍是 `.planning/WINDOWS.md`；本文件是只读快照。
>
> 导出时间：2026-11-27T21:42:40.622Z
> 导出口径：`gsd-tools windows fixed 17..21` 后，`windows status` 为 open=1 / waived=5 / fixed=17 / total=23。

---

# Broken Windows Ledger

> Cross-phase defect register. With `workflow.windows_enforce` enabled, `/gsd-ship` blocks while `open_count > 0`.
> Waive with `gsd-tools windows waive <id> "<reason>"` (reason required).
> Mark fixed with `gsd-tools windows fixed <id>`.

| id | phase | kind | file | line | description | status | reason | recorded_at | resolved_at |
|----|-------|------|------|------|-------------|--------|--------|-------------|-------------|
| 1 | 8 | stub | oaiss-chain-frontend/src/views/enterprise/TradeDetail.vue | 134 | 核算关联链接指向碳报告列表而非按 reportId 深链，Phase 10 全页化后替换 | fixed |  | 2026-11-04T14:00:16.662Z | 2026-11-05T18:28:59.000Z |
| 2 | 8 | deviation | oaiss-chain-frontend/src/views/OfficialHome.vue | 82 | 企业端区块链浏览器 CTA 已失效（Trap 7），按 CONTEXT 边界本阶段不修，后续跟进 | fixed |  | 2026-11-04T14:00:24.974Z | 2026-11-09T00:00:00.000Z |
| 3 | 8 | unrun-verify | oaiss-chain-frontend/tests/e2e/smoke/enterprise.smoke.spec.ts |  | Playwright smoke 未实机运行（需独立测试环境），仅做静态断言 | fixed |  | 2026-11-04T14:00:26.645Z | 2026-11-10T03:08:47.396Z |
| 4 | 11 | unrun-verify | oaiss-chain-frontend/tests/e2e/v1.1/ai-prediction-flow.spec.ts |  | AI 预测 e2e 未实机运行（需 ML + 后端全栈），11-02 仅把 inference 用例改为 thirdParty 凭据 | fixed |  | 2026-11-06T00:00:00.000Z | 2026-11-10T03:10:16.404Z |
| 5 | 11 | deviation | DEV-GUIDE.md |  | doc-verify 端点 173/服务 52 与文档 172/51 漂移，属 11-02 中间态，由 11-05 同步 | fixed |  | 2026-11-06T00:00:00.000Z | 2026-11-06T08:27:30.788Z |
| 6 | 11 | lint-warning | oaiss-chain-frontend/tests/e2e/fixtures/auth.ts |  | reviewer/third-party smoke 的 user info displayed 在 pristine HEAD 上即失败（页头找不到 reviewer001/thirdparty001），属既有账号名/种子数据口径问题 | fixed |  | 2026-11-06T08:27:37.918Z | 2026-11-10T03:08:56.629Z |
| 7 | 11 | unrun-verify | oaiss-chain-frontend/tests/e2e/smoke/admin.verify.smoke.spec.ts |  | 本地 SECURITY_CAPTCHA_ENABLED=true 导致 loginViaApi 验证码失败（CI 已设 false），该规格本地无法跑通 | fixed |  | 2026-11-06T08:27:39.254Z | 2026-11-10T03:08:57.154Z |
| 8 | 12 | deviation | DEV-GUIDE.md |  | doc-verify REST 端点 170/文档 169、Services 51/文档 50、i18n 2298/文档 2285 漂移，属 12-01 中间态，由 12-06 同步 | fixed |  | 2026-11-06T14:38:20.772Z | 2026-11-06T16:39:04.000Z |
| 9 | 12 | deviation | oaiss-chain-backend/src/main/java/com/oaiss/chain/service/CarbonPredictionService.java |  | dailyForecast 沿用全历史口径（含草稿/驳回）进入趋势拟合（T-12-22 accept）；如需收口应独立改 predict 取数口径并同步基线测试 | waived | D-12 已裁定取舍：dailyForecast 沿用全历史口径（含草稿/驳回）进入趋势拟合，T-12-22 已 accept。收口需独立改 predict 取数口径并同步 ML 契约，超出 v2.0 范围；非缺陷。 | 2026-11-06T14:38:30.143Z | 2026-11-10T03:10:26.227Z |
| 10 | 12 | deviation | oaiss-chain-backend/src/test/java/com/oaiss/chain/repository/RegulatoryFindingDedupeConcurrencyTest.java |  | 并发测试 setup 改用 TransactionTemplate(REQUIRES_NEW)+saveAndFlush（TestEntityManager 在 NOT_SUPPORTED 下不可用） | waived | 测试基建取舍：并发测试 setup 改用 TransactionTemplate(REQUIRES_NEW)+saveAndFlush，属 TestEntityManager 与真实事务边界的实现选择，不影响产品行为。 | 2026-11-06T15:33:05.517Z | 2026-11-10T03:10:37.096Z |
| 11 | 12 | unrun-verify | DEV-GUIDE.md |  | doc-verify 预期红：REST 端点 175 vs 文档 173、i18n 2477 vs 2445，按计划留给 12-06 收口 | fixed |  | 2026-11-06T15:33:12.981Z | 2026-11-06T16:39:04.000Z |
| 12 | 12 | deviation | oaiss-chain-frontend/src/views/enterprise/EmissionData.vue |  | 「购买碳信用」按 D-03 降级为「查看碳信用抵扣」（跳碳中和项目页）；系统无碳信用购买/挂单/撮合实体与端点，仅 `POST /carbon-neutral/{id}/use-credits` 的抵扣语义，采购通道待后续里程碑定义 | waived | D-03 已裁定降级：「购买碳信用」改为「查看碳信用抵扣」（跳碳中和项目页）。系统无碳信用购买/挂单/撮合实体与端点，属范围裁决而非缺陷。 | 2026-11-06T16:39:04.000Z | 2026-11-10T03:10:37.611Z |
| 13 | 12 | deviation | oaiss-chain-frontend/src/views/auditor/AuditList.vue |  | REQ-R3-07（审核预检升级为 ML）显式延后：现有三条规则预检为纯客户端零延迟，改用 `/copilot/report-analysis` 会引入最长 30s 阻塞（`CopilotController` 的 `block(Duration.ofSeconds(30))`），且 ML 收益与既有 report-analysis 重复 | waived | REQ-R3-07 显式延后：现有三条规则预检为纯客户端零延迟，改用 /copilot/report-analysis 会引入网络往返与 ML 依赖，收益未证。已在 REQUIREMENTS 标 PENDING。 | 2026-11-06T16:39:04.000Z | 2026-11-10T03:10:38.144Z |
| 14 | 12 | stub | oaiss-chain-frontend/src/views/enterprise/MarketPrediction.vue |  | 仍存在同类假数据：`spotBasePrice=58.20`、`spotPriceChange='+1.35%'`、拟合优度硬编码 `'91.2'`；`companyDashboard.briefingDesc` 仍写死 58.20 元/吨与 7.2 万元。本阶段只把 95% 置信口径更正为 80%，数字部分未动 | fixed |  | 2026-11-06T16:39:04.000Z | 2026-11-07T00:00:00.000Z |
| 15 | 12 | deviation | oaiss-chain-frontend/src/views/enterprise/TradingMarket.vue |  | 采购建议输入口径的残余偏差：原实现用 `current_emission: 50000` / `current_quota: 38000` 两个编造值喂 AI；本阶段按 D-07 改为真实来源（当年权威状态报告排放合计 + `carbonTradable`），但**跨年可比性未处理**——若企业当年尚无已结算报告，缺口建议会以「输入不足」呈现而非用上年排放外推；外推口径与配额年际对比待后续定义 | fixed |  | 2026-11-06T16:39:04.000Z | 2026-11-09T00:00:00.000Z |
| 16 | 18 | deviation | oaiss-chain-backend/src/main/java/com/oaiss/chain/service/QuotaLedgerService.java | 107 | revokeAllocation 在删除 revokeForReport 后已零生产调用方（只剩 4 个单测）；按 REQ-D4-03 / D-18-01 显式要求保留，去留归 Phase 21。若 Phase 21 判定不用，应连同其单测一并删除 | fixed |  | 2026-11-17T18:45:58.513Z | 2026-11-20T12:56:06.383Z |
| 17 | 18 | unrun-verify | scripts/gates/doc-verify.mjs |  | 预期红：Flyway 区间断言仍声明 V1-V30（实际 V1/V2 归档），REST 端点期望 176 实际 175（18-05 删了 revoke-retry）—— Phase 23 收口（REQ-D5-01） | fixed |  | 2026-11-18T05:05:28.228Z | 2026-11-27T21:34:56.490Z |
| 18 | 18 | unrun-verify | scripts/gates/jpa-schema-verify.mjs |  | 预期红：基准依赖迁移里的『最终类型』，Phase 17 归档后失去基准 —— Phase 23 收口（REQ-D5-03） | fixed |  | 2026-11-18T05:05:36.232Z | 2026-11-27T21:35:02.129Z |
| 19 | 21 | deviation | DEV-GUIDE.md | 226 | i18n key count 2401 -> 2402 after errAllParametersBlank; DEV-GUIDE §11 rebaseline deferred to Phase 23 (that line is concurrently edited) | fixed |  | 2026-11-20T11:01:04.426Z | 2026-11-27T21:35:06.845Z |
| 20 | 21 | deviation | DEV-GUIDE.md | 226 | i18n 2402 vs DEV-GUIDE 2400 after priorSource.notFoundTwoNumber (+1, 21-03); rebaseline deferred to Phase 23 because DEV-GUIDE §11 is concurrently edited | fixed |  | 2026-11-20T12:56:21.437Z | 2026-11-27T21:35:12.271Z |
| 21 | 22 | deviation | DEV-GUIDE.md |  | DEV-GUIDE §11 i18n 词条数已按 Phase 22 实测更新至 2456；WINDOWS #19/#20 的前提（2400/2402）已失效，是否关闭由 Phase 23 收口；本条同时是对 UI-SPEC Gate Impact『该行不要改』的显式覆盖记录 | fixed |  | 2026-11-21T17:56:15.834Z | 2026-11-27T21:35:16.313Z |
| 22 | 22 | deviation | oaiss-chain-backend/src/main/java/com/oaiss/chain/service/ReviewerService.java |  | 存量报告无审核事件行：实测同一审核员 5 份通过报告 / 2 份驳回报告但只有 4 条 report_review_history 事件（4 份终态报告在任何事件行之前已审结）。按 D-22-03 换事件口径后，该审核员的通过率会算成 5/4 = 125%。D-22-02 明确不把 reviewer_* 快照回填历史表，故本阶段不追赶补齐、也不在前端夹到 100%（夹取会掩盖真实缺口）；待 Phase 23 决定是回填一次性事件还是对「无事件的历史终态报告」显式排除 | open | 当前 62.5%，根因=报告数÷事件数（通过率按报告份数除以审核事件行数；存量终态报告缺事件行，分子为报告数、分母为事件数，口径不一致，故不能当真实通过率）。待 Phase 23 决定回填一次性事件或对「无事件的历史终态报告」显式排除 | 2026-11-21T18:12:02.748Z |  |
| 23 | 10 | unrun-verify | scripts/browser-qa/login-lockout-verify.mjs |  | 登录三态的用户层浏览器验收是**一次性证据**，不进 CI：CI 的 e2e 夹具与全部 workflow 以 `SECURITY_CAPTCHA_ENABLED=false` + `OAISS_RATELIMIT_ENABLED=false` 运行，真实取码与 1010 分支在 CI 里不可能出现。因此该验收只能手动触发（`cd scripts && node browser-qa/login-lockout-verify.mjs`），2026-11-27 已在本机真实浏览器跑通并留档 `.reports/login-lockout-*.png`；API 层证据由 `scripts/api/login-3state-test.sh` 承担（真验证码/真 Redis DB15，26/26）。 | waived | 载体在 CI 里不可达（验证码与限流均被关闭），非缺陷；纳入 CI 需新增 Docker/job，成本另算 | 2026-11-27T15:05:00.000Z |  |

````json
[
  {
    "id": 1,
    "kind": "stub",
    "phase": "8",
    "file": "oaiss-chain-frontend/src/views/enterprise/TradeDetail.vue",
    "line": 134,
    "description": "核算关联链接指向碳报告列表而非按 reportId 深链，Phase 10 全页化后替换",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-04T14:00:16.662Z",
    "resolved_at": "2026-11-05T18:28:59.000Z",
    "milestone": "v2.0"
  },
  {
    "id": 2,
    "kind": "deviation",
    "phase": "8",
    "file": "oaiss-chain-frontend/src/views/OfficialHome.vue",
    "line": 82,
    "description": "企业端区块链浏览器 CTA 已失效（Trap 7），按 CONTEXT 边界本阶段不修，后续跟进",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-04T14:00:24.974Z",
    "resolved_at": "2026-11-09T00:00:00.000Z",
    "milestone": "v2.0"
  },
  {
    "id": 3,
    "kind": "unrun-verify",
    "phase": "8",
    "file": "oaiss-chain-frontend/tests/e2e/smoke/enterprise.smoke.spec.ts",
    "line": null,
    "description": "Playwright smoke 未实机运行（需独立测试环境），仅做静态断言",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-04T14:00:26.645Z",
    "resolved_at": "2026-11-10T03:08:47.396Z",
    "milestone": "v2.0"
  },
  {
    "id": 4,
    "kind": "unrun-verify",
    "phase": "11",
    "file": "oaiss-chain-frontend/tests/e2e/v1.1/ai-prediction-flow.spec.ts",
    "line": null,
    "description": "AI 预测 e2e 未实机运行（需 ML + 后端全栈），11-02 仅把 inference 用例改为 thirdParty 凭据",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-06T00:00:00.000Z",
    "resolved_at": "2026-11-10T03:10:16.404Z",
    "milestone": "v2.0"
  },
  {
    "id": 5,
    "kind": "deviation",
    "phase": "11",
    "file": "DEV-GUIDE.md",
    "line": null,
    "description": "doc-verify 端点 173/服务 52 与文档 172/51 漂移，属 11-02 中间态，由 11-05 同步",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-06T00:00:00.000Z",
    "resolved_at": "2026-11-06T08:27:30.788Z",
    "milestone": "v2.0"
  },
  {
    "id": 6,
    "kind": "lint-warning",
    "phase": "11",
    "file": "oaiss-chain-frontend/tests/e2e/fixtures/auth.ts",
    "line": null,
    "description": "reviewer/third-party smoke 的 user info displayed 在 pristine HEAD 上即失败（页头找不到 reviewer001/thirdparty001），属既有账号名/种子数据口径问题",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-06T08:27:37.918Z",
    "resolved_at": "2026-11-10T03:08:56.629Z",
    "milestone": "v2.0"
  },
  {
    "id": 7,
    "kind": "unrun-verify",
    "phase": "11",
    "file": "oaiss-chain-frontend/tests/e2e/smoke/admin.verify.smoke.spec.ts",
    "line": null,
    "description": "本地 SECURITY_CAPTCHA_ENABLED=true 导致 loginViaApi 验证码失败（CI 已设 false），该规格本地无法跑通",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-06T08:27:39.254Z",
    "resolved_at": "2026-11-10T03:08:57.154Z",
    "milestone": "v2.0"
  },
  {
    "id": 8,
    "kind": "deviation",
    "phase": "12",
    "file": "DEV-GUIDE.md",
    "line": null,
    "description": "doc-verify REST 端点 170/文档 169、Services 51/文档 50、i18n 2298/文档 2285 漂移，属 12-01 中间态，由 12-06 同步",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-06T14:38:20.772Z",
    "resolved_at": "2026-11-06T16:39:04.000Z",
    "milestone": "v2.0"
  },
  {
    "id": 9,
    "kind": "deviation",
    "phase": "12",
    "file": "oaiss-chain-backend/src/main/java/com/oaiss/chain/service/CarbonPredictionService.java",
    "line": null,
    "description": "dailyForecast 沿用全历史口径（含草稿/驳回）进入趋势拟合（T-12-22 accept）；如需收口应独立改 predict 取数口径并同步基线测试",
    "status": "waived",
    "reason": "D-12 已裁定取舍：dailyForecast 沿用全历史口径（含草稿/驳回）进入趋势拟合，T-12-22 已 accept。收口需独立改 predict 取数口径并同步 ML 契约，超出 v2.0 范围；非缺陷。",
    "recorded_at": "2026-11-06T14:38:30.143Z",
    "resolved_at": "2026-11-10T03:10:26.227Z",
    "milestone": "v2.0"
  },
  {
    "id": 10,
    "kind": "deviation",
    "phase": "12",
    "file": "oaiss-chain-backend/src/test/java/com/oaiss/chain/repository/RegulatoryFindingDedupeConcurrencyTest.java",
    "line": null,
    "description": "并发测试 setup 改用 TransactionTemplate(REQUIRES_NEW)+saveAndFlush（TestEntityManager 在 NOT_SUPPORTED 下不可用）",
    "status": "waived",
    "reason": "测试基建取舍：并发测试 setup 改用 TransactionTemplate(REQUIRES_NEW)+saveAndFlush，属 TestEntityManager 与真实事务边界的实现选择，不影响产品行为。",
    "recorded_at": "2026-11-06T15:33:05.517Z",
    "resolved_at": "2026-11-10T03:10:37.096Z",
    "milestone": "v2.0"
  },
  {
    "id": 11,
    "kind": "unrun-verify",
    "phase": "12",
    "file": "DEV-GUIDE.md",
    "line": null,
    "description": "doc-verify 预期红：REST 端点 175 vs 文档 173、i18n 2477 vs 2445，按计划留给 12-06 收口",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-06T15:33:12.981Z",
    "resolved_at": "2026-11-06T16:39:04.000Z",
    "milestone": "v2.0"
  },
  {
    "id": 12,
    "kind": "deviation",
    "phase": "12",
    "file": "oaiss-chain-frontend/src/views/enterprise/EmissionData.vue",
    "line": null,
    "description": "「购买碳信用」按 D-03 降级为「查看碳信用抵扣」（跳碳中和项目页）；系统无碳信用购买/挂单/撮合实体与端点，仅 `POST /carbon-neutral/{id}/use-credits` 的抵扣语义，采购通道待后续里程碑定义",
    "status": "waived",
    "reason": "D-03 已裁定降级：「购买碳信用」改为「查看碳信用抵扣」（跳碳中和项目页）。系统无碳信用购买/挂单/撮合实体与端点，属范围裁决而非缺陷。",
    "recorded_at": "2026-11-06T16:39:04.000Z",
    "resolved_at": "2026-11-10T03:10:37.611Z",
    "milestone": "v2.0"
  },
  {
    "id": 13,
    "kind": "deviation",
    "phase": "12",
    "file": "oaiss-chain-frontend/src/views/auditor/AuditList.vue",
    "line": null,
    "description": "REQ-R3-07（审核预检升级为 ML）显式延后：现有三条规则预检为纯客户端零延迟，改用 `/copilot/report-analysis` 会引入最长 30s 阻塞（`CopilotController` 的 `block(Duration.ofSeconds(30))`），且 ML 收益与既有 report-analysis 重复",
    "status": "waived",
    "reason": "REQ-R3-07 显式延后：现有三条规则预检为纯客户端零延迟，改用 /copilot/report-analysis 会引入网络往返与 ML 依赖，收益未证。已在 REQUIREMENTS 标 PENDING。",
    "recorded_at": "2026-11-06T16:39:04.000Z",
    "resolved_at": "2026-11-10T03:10:38.144Z",
    "milestone": "v2.0"
  },
  {
    "id": 14,
    "kind": "stub",
    "phase": "12",
    "file": "oaiss-chain-frontend/src/views/enterprise/MarketPrediction.vue",
    "line": null,
    "description": "仍存在同类假数据：`spotBasePrice=58.20`、`spotPriceChange='+1.35%'`、拟合优度硬编码 `'91.2'`；`companyDashboard.briefingDesc` 仍写死 58.20 元/吨与 7.2 万元。本阶段只把 95% 置信口径更正为 80%，数字部分未动",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-06T16:39:04.000Z",
    "resolved_at": "2026-11-07T00:00:00.000Z",
    "milestone": "v2.0"
  },
  {
    "id": 15,
    "kind": "deviation",
    "phase": "12",
    "file": "oaiss-chain-frontend/src/views/enterprise/TradingMarket.vue",
    "line": null,
    "description": "采购建议输入口径的残余偏差：原实现用 `current_emission: 50000` / `current_quota: 38000` 两个编造值喂 AI；本阶段按 D-07 改为真实来源（当年权威状态报告排放合计 + `carbonTradable`），但**跨年可比性未处理**——若企业当年尚无已结算报告，缺口建议会以「输入不足」呈现而非用上年排放外推；外推口径与配额年际对比待后续定义",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-06T16:39:04.000Z",
    "resolved_at": "2026-11-09T00:00:00.000Z",
    "milestone": "v2.0"
  },
  {
    "id": 16,
    "kind": "deviation",
    "phase": "18",
    "file": "oaiss-chain-backend/src/main/java/com/oaiss/chain/service/QuotaLedgerService.java",
    "line": 107,
    "description": "revokeAllocation 在删除 revokeForReport 后已零生产调用方（只剩 4 个单测）；按 REQ-D4-03 / D-18-01 显式要求保留，去留归 Phase 21。若 Phase 21 判定不用，应连同其单测一并删除",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-17T18:45:58.513Z",
    "resolved_at": "2026-11-20T12:56:06.383Z",
    "milestone": "v4.0"
  },
  {
    "id": 17,
    "kind": "unrun-verify",
    "phase": "18",
    "file": "scripts/gates/doc-verify.mjs",
    "line": null,
    "description": "预期红：Flyway 区间断言仍声明 V1-V30（实际 V1/V2 归档），REST 端点期望 176 实际 175（18-05 删了 revoke-retry）—— Phase 23 收口（REQ-D5-01）",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-18T05:05:28.228Z",
    "resolved_at": "2026-11-27T21:34:56.490Z",
    "milestone": "v4.0"
  },
  {
    "id": 18,
    "kind": "unrun-verify",
    "phase": "18",
    "file": "scripts/gates/jpa-schema-verify.mjs",
    "line": null,
    "description": "预期红：基准依赖迁移里的『最终类型』，Phase 17 归档后失去基准 —— Phase 23 收口（REQ-D5-03）",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-18T05:05:36.232Z",
    "resolved_at": "2026-11-27T21:35:02.129Z",
    "milestone": "v4.0"
  },
  {
    "id": 19,
    "kind": "deviation",
    "phase": "21",
    "file": "DEV-GUIDE.md",
    "line": 226,
    "description": "i18n key count 2401 -> 2402 after errAllParametersBlank; DEV-GUIDE §11 rebaseline deferred to Phase 23 (that line is concurrently edited)",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-20T11:01:04.426Z",
    "resolved_at": "2026-11-27T21:35:06.845Z",
    "milestone": "v4.0"
  },
  {
    "id": 20,
    "kind": "deviation",
    "phase": "21",
    "file": "DEV-GUIDE.md",
    "line": 226,
    "description": "i18n 2402 vs DEV-GUIDE 2400 after priorSource.notFoundTwoNumber (+1, 21-03); rebaseline deferred to Phase 23 because DEV-GUIDE §11 is concurrently edited",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-20T12:56:21.437Z",
    "resolved_at": "2026-11-27T21:35:12.271Z",
    "milestone": "v4.0"
  },
  {
    "id": 21,
    "kind": "deviation",
    "phase": "22",
    "file": "DEV-GUIDE.md",
    "line": null,
    "description": "DEV-GUIDE §11 i18n 词条数已按 Phase 22 实测更新至 2456；WINDOWS #19/#20 的前提（2400/2402）已失效，是否关闭由 Phase 23 收口；本条同时是对 UI-SPEC Gate Impact『该行不要改』的显式覆盖记录",
    "status": "fixed",
    "reason": "",
    "recorded_at": "2026-11-21T17:56:15.834Z",
    "resolved_at": "2026-11-27T21:35:16.313Z",
    "milestone": "v4.0"
  },
  {
    "id": 22,
    "kind": "deviation",
    "phase": "22",
    "file": "oaiss-chain-backend/src/main/java/com/oaiss/chain/service/ReviewerService.java",
    "line": null,
    "description": "存量报告无审核事件行：实测同一审核员 5 份通过报告 / 2 份驳回报告但只有 4 条 report_review_history 事件（4 份终态报告在任何事件行之前已审结）。按 D-22-03 换事件口径后，该审核员的通过率会算成 5/4 = 125%。D-22-02 明确不把 reviewer_* 快照回填历史表，故本阶段不追赶补齐、也不在前端夹到 100%（夹取会掩盖真实缺口）；待 Phase 23 决定是回填一次性事件还是对「无事件的历史终态报告」显式排除",
    "status": "open",
    "reason": "当前 62.5%，根因=报告数÷事件数（通过率按报告份数除以审核事件行数；存量终态报告缺事件行，分子为报告数、分母为事件数，口径不一致，故不能当真实通过率）。待 Phase 23 决定回填一次性事件或对「无事件的历史终态报告」显式排除",
    "recorded_at": "2026-11-21T18:12:02.748Z",
    "resolved_at": null,
    "milestone": "v4.0"
  },
  {
    "id": 23,
    "kind": "unrun-verify",
    "phase": "10",
    "file": "scripts/browser-qa/login-lockout-verify.mjs",
    "line": null,
    "description": "登录三态的用户层浏览器验收是**一次性证据**，不进 CI：CI 的 e2e 夹具与全部 workflow 以 `SECURITY_CAPTCHA_ENABLED=false` + `OAISS_RATELIMIT_ENABLED=false` 运行，真实取码与 1010 分支在 CI 里不可能出现。因此该验收只能手动触发（`cd scripts && node browser-qa/login-lockout-verify.mjs`），2026-11-27 已在本机真实浏览器跑通并留档 `.reports/login-lockout-*.png`；API 层证据由 `scripts/api/login-3state-test.sh` 承担（真验证码/真 Redis DB15，26/26）。",
    "status": "waived",
    "reason": "载体在 CI 里不可达（验证码与限流均被关闭），非缺陷；纳入 CI 需新增 Docker/job，成本另算",
    "recorded_at": "2026-11-27T15:05:00.000Z",
    "resolved_at": null,
    "milestone": "v4.0"
  }
]
````
