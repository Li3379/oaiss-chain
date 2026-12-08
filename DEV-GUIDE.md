# OAISS CHAIN — 开发主控指南 (DEV-GUIDE)

> **单一真相源** | 最后同步: 2026-12-07 | 断言校验: `node scripts/doc-verify.mjs` + `node scripts/role-matrix-verify.mjs`
>
> 本文件是开发时唯一必读的权威文档。所有活文档经它引用；所有事实经断言脚本自动校验，与代码零漂移。
> **开发新功能前请先读本文件；改代码后运行断言，漂移由 AI 自修。**

---

## 1. 项目是什么

**双碳链动系统** — 基于区块链的可信碳核算与交易平台。企业上报碳排放 → 审核员审核 → 碳交易（P2P + 双向拍卖）→ 碳币经济 → 信用评分 → 数字签名 → 碳中和项目 → AI 预测 → Fabric 存证。

**四角色**: `ENTERPRISE`(企业) / `REVIEWER`(审核员) / `THIRD_PARTY`(第三方监管) / `ADMIN`(管理员)

## 2. 技术栈

| 层 | 技术 |
|----|------|
| 后端 | Java 17, Spring Boot 3.2.12, Spring Data JPA, Spring Security, MySQL 8, Redis 7, S3 对象存储 (LocalStack), Flyway, jjwt 0.12.5 |
| 前端 | Vue 3.5, TypeScript, Vite, Element Plus 2.13, Pinia 3, Vue Router 5, ECharts 6, vue-i18n 11 |
| ML | Python FastAPI (Prophet, scikit-learn, XGBoost) — 端口 8001 |
| 区块链 | Go Chaincode, Hyperledger Fabric Gateway SDK（可选，`fabric` profile 默认关） |
| 测试 | JUnit 5 + Testcontainers + JaCoCo(95%), Vitest, Playwright |

## 3. 仓库结构

```
├── oaiss-chain-backend/    Spring Boot 后端 (24 controllers / 53 services / 29 entities / 28 repos，纯净业务模块)
├── oaiss-chain-frontend/   Vue 3 SPA (25 api modules, views/ 按角色分，纯净前端模块)
├── oaiss-chain-ml-service/ FastAPI ML (4 routers: emission / enterprise / market / copilot，9 个业务端点)
├── oaiss-chain-chaincode/  Go Fabric 链码
├── deploy/                 统一基础设施与部署编排 (compose/k8s/monitoring/nginx/fabric)
├── docs/                   集中式活文档库（见 §7 文档体系）
├── scripts/                工程化脚本体系 (api/browser-qa/lifecycle/ops/gates/db/common + 顶层兼容转发桩)
└── tests/                  全局压测 (load) 与混沌工程 (chaos)
```

## 4. 关键入口点

| 入口 | 路径 |
|------|------|
| 后端主类 | `oaiss-chain-backend/.../OaissChainApplication.java` |
| 安全 | `config/SecurityConfig.java` + `security/JwtAuthenticationFilter.java` |
| 前端路由 | `oaiss-chain-frontend/src/router/index.ts`（角色守卫） |
| HTTP 客户端 | `oaiss-chain-frontend/src/api/request.ts`（JWT 注入 + 分页转换） |
| ML 入口 | `oaiss-chain-ml-service/app/main.py` |
| 链码 | `oaiss-chain-chaincode/chaincode.go` |

## 5. 请求生命周期（主排障轴）

```
Vue 组件 → api/*.ts (Axios) → request.ts 拦截器(JWT注入, pageNum→page转换)
  → /api/v1/*
    → JwtAuthenticationFilter → SecurityConfig (@PreAuthorize)
    → @RestController → @Service (@AuditLog/@RateLimit/@DataIsolation/@DistributedLock/@RequirePermission)
    → Repository (JPA) → MySQL
  → ApiResponse<T> { code, message, data, meta }
```

## 6. 核心约定

- **响应信封**: `ApiResponse<T>`；分页 `PageResponse<T>` `{ list, total, pageNum, pageSize, pages }`
- **分页转换**: 前端 `pageNum`(1-based) → `request.ts` 转 `page`(0-based) → 后端 Spring Page → 前端转回
- **软删除**: 实体继承 `BaseEntity`（`deleted`），查询用 `...AndDeletedFalse`
- **AOP 注解**: `@AuditLog` `@RateLimit` `@RequirePermission` `@DataIsolation` `@DistributedLock`
- **Fabric**: 默认关，仅 `fabric` profile 激活 `FabricBlockchainService`
- **Git**: Conventional commits (`feat|fix|docs|test|refactor|chore(scope):`)；由 `.githooks/commit-msg` 强制
- **分支**: 禁止直推 `main`，一个任务 = 一个分支 = 一个 worktree；并发作业见 `docs/开发手册/多Agent协作-Git契约.md`
- **版本**: `CHANGELOG.md` 为版本号唯一事实源，`pom.xml` / `package.json` 跟随，由 `scripts/gates/version-verify.mjs` 强制

### 6.1 碳核算填报口径（Phase 15 / REQ-P-10 / 判据 5 & 7）

口径（`CarbonReport.calculationMethod`）**由系统按填数来源写入，用户不可手填**。
它曾经是一个 free-text textarea，于是任何报告都能自称「国标核算」；详情页又用
`|| 'GB/T 32150'` 兜底，让空口径被包装成国标核算。两处叠加构成对审核员的虚假陈述。

**三条填报路径各写入什么口径**

| 路径 | 界面位置 | 写入的 `calculationMethod` |
|------|---------|---------------------------|
| 折叠表单（主路径） | 弹窗内六层参数 + 实测层 | `METHOD_CODE.STANDARD_FORM` = `GB/T 32150-2015 国标参数法` |
| 模板导入 | 排放数据区顶部「导出/导入」按钮对 | 后端 `suggestedMeta.calculationMethod` 原样落库（带「（导入）」后缀）；为空时落 `METHOD_CODE.STANDARD_TEMPLATE` |
| 裸 JSON | 「高级：JSON」折叠组（默认不展开） | 不写口径：手改 JSON 时保留原值，不冒充任何方法 |

三列估算器（`排放源 × 活动 × 因子`）已整体删除（D-15-08）。它的默认因子无逐条出处、
与国标口径永远对不上，却曾经是「推荐」且默认选中的路径。

**界面只读 + 如实反解**

- 填报弹窗：`config/reportMethod.ts` 的 `methodLabel()` 反解为只读 `el-tag`，旁挂 ⓘ 说明；
  原 textarea（`data-testid="create-method"`）已删除。
- 详情页：原来的 `report.calculationMethod || 'GB/T 32150'` 已替换为 `methodLabel(...)`。
  空值或未知自由文本一律显示 `reportMethod.unlabeled`（「未标注口径」），
  并在下方附注原始内容（空则「无」），**不改写、不美化**。

**`methodLabel` 的白名单为什么必须含两种「（导入）」字符串**

`CarbonTemplateService.java:390-391` 在模板导入路径写入的是：

- `GB/T 32150-2015 发电企业25参数国标公式（导入）`
- `GB/T 32150-2015 电网企业9参数国标公式（导入）`

这是 Phase 9/10 已入库的存量导入报告的**真实**口径值。白名单必须逐字包含它们
（注意「25参数」「9参数」之间没有空格、后缀是全角括号），否则那些报告会被标成
「未标注口径」。识别必须是**显式白名单 + 精确匹配**：`startsWith('GB/T')` 之类的
前缀模糊匹配会把任意自称国标的自由文本也认成国标口径——那正是判据 7 要禁止的伪造。

**存量报告如何处理**

只读兼容，不做迁移、不做数据清洗：详情页与审核页仍完整展示其原始内容；
编辑态回填时**不覆盖**其 `calculationMethod`（T-15-51）。失去的只有图形化重建通道——
编辑态仍以 JSON 文本区原样回填，用户可继续手工修改载荷字符串。

## 7. 文档体系（活文档索引）

> ⚠️ **本节路径是「本地完整工作区」的相对路径（2026-12-08 起）**：仓库对外只交付
> **源码 + 数据库**，`docs/` 已退出版本控制（`.gitignore` 排除），但仍完整保留在
> 开发机的本地磁盘上。下表用于在本地定位活文档；从远程 clone 出来的仓库里没有
> `docs/`，技术事实以本文件（`DEV-GUIDE.md`）为唯一真相源。
>
> 依赖 `docs/` 的两道门禁（`closure-audit` / `evidence-manifest-verify`）在 docs/
> 不在版本控制内时**显式跳过并打印 SKIPPED**，不会假绿也不会假红；把 docs/ 重新
> 纳入跟踪后，原有判据立即恢复生效。

> 开发时只读**活文档**（`docs/` 分类目录）。历史取证与截图归档在 `docs/证据归档/`
> （`manifests/` 为唯一当前证据形态），**不参与决策**（仓库不另设 archive 归档目录）。

> ⚠️ **路径修正（2026-10-20）**：本节此前引用的 14 条活文档路径在仓库中全部不存在，
> 属于「自称 SSOT 但索引已失效」。下表已按 `docs/` 真实文件名逐条校正，
> 并新增自动化断言（`scripts/gates/doc-verify.mjs`）防止再次漂移。

| 分类 | 活文档 | 用途 |
|------|--------|------|
| 概览 | `docs/项目概览/系统设计与架构规格书.md` | 产品全貌 + 架构决策与权衡 |
| 接口 | `docs/接口参考/系统API接口参考规范.md` | 端点与模块完整清单 |
| 指南 | `docs/开发指南/全栈开发与技术规格指南.md` | 前后端开发规范（页面/API/路由/i18n） |
| 指南 | `docs/开发手册/多Agent协作-Git契约.md` | 多 Agent/多会话并发作业的强制 Git 契约 |
| 运维 | `docs/运维部署/系统部署与运维手册.md` | staging/prod 部署与生产配置 |
| 产品需求 (PRO) | `docs/产品规格/产品需求规格说明书(PRO).md` | **【单一权威需求基线】** 承接 01~05 原始愿景并对齐当前代码事实，后续研发与测试唯一准绳 |
| 产品 | `docs/产品规格/AI智能预测模块深度重塑与LLM融合升级说明.md` | AI/ML 模块设计 |
| 质保 | `docs/质量保证/质量保证与验收规范.md` | 质量门禁与验收标准 |
| 质保 | `docs/质量保证/开发规范-如何与AI协作.md` | **给需求方的协作规范**：怎么提需求、验收要哪些证据、怎么识别「假修好」 |
| 质保 | `docs/质量保证/交付验证经验库.md` | **经验 → 守卫索引**：每条踩过的坑对应一个会红的检查（测试/门禁/脚本断言）与现场复现步骤；新增规则需同 PR 提交一条会红的检查 |
| 索引 | `docs/文档索引.md` | 全量文档入口 |
| 证据 | `docs/证据归档/manifests/` | 实测证据归档（JSON 清单 + 运行日志） |
| 决策 | `docs/adr/ADR-001..003` | 架构决策记录 |

## 8. 开发流程（AI 主导 + 人工审批）

```
1. 读本文件 §1-7 了解现状
2. 定位需求 → 打开对应活文档（数据库/接口/指南）
3. 开发（遵循 §6 约定）
4. 改代码后运行: node scripts/doc-verify.mjs && node scripts/role-matrix-verify.mjs
   ← 结构断言 + 角色权限语义断言；漂移即 AI 自修文档
5. 同步活文档（新增 API → 后端接口.md；改表 → 数据库设计.md）
6. 人工审批关键决策
```

## 9. 环境变量

`DB_PASSWORD` `REDIS_PASSWORD` `JWT_SECRET` `MINIO_ACCESS_KEY` `MINIO_SECRET_KEY` `RSA_KEK` `ML_SERVICE_SECRET`
（前端: `VITE_API_BASE_URL` 相对 `/api/v1`，`VITE_APP_TITLE`）

**可选开关**（均有默认值，见 `.env.example`）：
- `SECURITY_CAPTCHA_ENABLED`（默认 `true`）：登录是否强制图形验证码。
  **运行 `scripts/api/*.sh` 集成测试时必须设为 `false`**——这些脚本不传验证码，
  在 `true` 下会全部以 `2006 验证码错误` 失败。生产环境保持 `true`。
  **唯一例外：`scripts/api/login-3state-test.sh` 必须以 `true` 运行**——它验证的正是
  「验证码 + 限流 + 锁定」三道闸同时在场的真实链路；该脚本自起实例并显式
  `export SECURITY_CAPTCHA_ENABLED=true`，从 Redis（DB 15）自取验证码，不依赖调用方环境。
- `AUCTION_AUTO_MATCHING_ENABLED`（默认 `true`）：双向拍卖 30s 自动出清。
- `CORS_ALLOWED_ORIGINS`：前端来源白名单。

## 10. 常用命令

```bash
# 文档结构断言（开发后必跑）
node scripts/doc-verify.mjs

# 角色/权限语义断言（开发后必跑）——防止「文档写的权限」与「@PreAuthorize 实际授权」漂移
node scripts/role-matrix-verify.mjs

# i18n 键引用断言（开发后必跑）——代码引用的键在 zh/en 均存在且两侧键集合一致
node scripts/i18n-verify.mjs

# GitHub Actions 工作流断言（改 .github/workflows/ 或移动 compose/脚本后必跑）
# 三类静默失效：YAML 结构损坏 / 触发分支写错 / 引用路径已不存在（改完不跑，CI 恒绿）
node scripts/gates/workflow-verify.mjs

# 基础设施凭据入库检查（改 scripts/、.github/、deploy/、resources 后必跑）
# 口令只允许来自环境变量或 .env；白名单每条必须写明理由
node scripts/gates/secrets-verify.mjs

# 验收证据清单校验（产出过一次验收证据后必跑）
# 清单字段自洽 + files 里的产物必须被 git 跟踪且 sha256 一致 + 证据目录不得有无人认领的文件
node scripts/gates/evidence-manifest-verify.mjs

# 测试
cd oaiss-chain-backend && mvn test          # 单元
cd oaiss-chain-backend && mvn verify        # 集成(含95% JaCoCo gate)
cd oaiss-chain-frontend && npm run verify   # 类型 + 样式 + 单测（一次跑完）
cd oaiss-chain-frontend && npm run test:e2e # Playwright

# API 集成测试（需先以 SECURITY_CAPTCHA_ENABLED=false 启动后端）
bash scripts/api/login-test.sh
bash scripts/api/double-auction-test.sh

# 运行
scripts\start-all.bat --with-fabric   # Windows 全栈
docker compose -f deploy/compose/docker-compose.infra.yml up -d  # 基础设施

# Fabric 单步（--with-fabric 内部调用的就是这两个）
bash scripts/bootstrap-fabric.sh          # 建通道 + 链码部署（幂等）
bash scripts/ops/deploy-chaincode.sh 1.4 3  # 手工升级链码：版本标签 + sequence（两个参数都必须给）

# 接手验证（第一件事）
bash ./scripts/stability-baseline.sh
```

> **链码版本政策（2026-11-22 修正）**：`FABRIC_CHAINCODE_VERSION` 只是版本**标签**，
> 包内容始终打包自 `oaiss-chain-chaincode/` 挂载源码。`scripts/ops/deploy-chaincode.sh`
> 的第二个位置参数是 **`CC_SEQUENCE`，脚本默认值为 `1`**（`CC_SEQUENCE="${2:-1}"`），
> **不会**自动递增——`bootstrap-fabric.sh` 中没有任何 sequence 推导逻辑
> （旧版本文档称其「依网络已提交值自动 +1」，与代码不符，已更正）。
>
> **因此升级链码必须显式给两个参数**，且 sequence 必须严格大于网络已提交值：
>
> ```bash
> # 先读回当前已提交值（唯一权威，别信脚本回显）
> peer lifecycle chaincode querycommitted -C mychannel -n carbon-chaincode
> # 再按 当前值 + 1 提交
> bash scripts/ops/deploy-chaincode.sh <新版本标签> <当前 sequence + 1>
> ```
>
> 省略第二个参数会用 `seq=1` 重提，Fabric 以 *sequence must be strictly increasing* 拒绝，
> **升级静默不发生**（脚本仍打印成功横幅）。当前网络实测值：`Version: 1.4, Sequence: 3`
> （2026-11-29，O-03 链码读错误上报修复上线；上一版为 2026-11-22 的 1.3/seq2 覆盖写）。
>
> 冒烟测试：`bash scripts/ops/test-bootstrap-fabric.sh`（6 例，含版本判定/升级/幂等）。

> ⚠️ **`scripts/api/aop-test.sh` 会执行 `git checkout --` 回退**
> `CarbonController` / `DoubleAuctionController`。运行前必须备份工作区改动，
> 或在干净分支上运行。

## 11. 核心系统结构事实（权威断言锚点）

| 事实 | 值 | 说明 |
|------|-----|------|
| Controllers | 24 | `controller/*.java` 数（2026-10-31 新增 RegulatoryFindingController、TradeAuditController；**2026-11-19 死重切除：删 WebVitalsController——前端唯一调用方 `src/utils/webVitals.ts` 已同时删除，该端点零引用，−1**） |
| REST 端点 | 178 | `@Mapping` 注解总数（2026-11-03 Phase 7 恢复碳中和 7 个生命周期端点：+7；碳币闭环 +1 `POST /carbon-coin/redeem-quota`；+1 `GET /regulatory/shortfalls`；2026-11-05 Phase 9 模板导入 +2：`GET /carbon/templates/{type}`、`POST /carbon/reports/import`；2026-11-05 Phase 10 全页化 +1：`GET /carbon/reports/{id}/export/excel`；2026-11-06 Phase 11 AI 角色入口 +1：`GET /copilot/context`；2026-11-06 Phase 12 闭环打通 +2：`POST /emission/gap-plan`、`POST /regulatory/findings/from-inference`；2026-11-07 Phase 15 沿用上期读取 +1：`GET /carbon/prior-params`；2026-11-07 Phase 15 基准值只读端点 +1：`GET /carbon/benchmarks`；2026-11-07 Phase 13 L1 缺口补齐 +2：`POST /auction/orders/{orderId}/cancel`（撤单解冻）、`PUT /auction/orders/{orderId}`（原子改单）；市场预测新注册用户数走响应增强不加端点；2026-11-07 Phase 16 工作台待办计数 +1：`GET /carbon/my-todo-count`；**2026-11-09 Phase 14 范围收敛：删除四个零前端引用的端点（数字签名信封加解密 2 个、验证码短信/邮箱发送 2 个，−4），180 → 176**；**2026-11-19 死重切除：删 `POST /web-vitals/report`（唯一调用方随前端 webVitals.ts 一并删除），−1 → 174**；**2026-11-28 回填 +2：`31e2824` 新增 `GET /enterprise/quota/transactions`、`dde2930` 新增 `GET /copilot/status`，174 → 176**；**2026-12-07 区块链浏览器与搜索 PRO 闭环 +2**：`BlockchainController` 新增 `GET /blockchain/transactions/{txHash}` 与 `GET /blockchain/ledger-summary`（5 → 7），176 → 178） |
| Services | 53 | 50 主包 + 3 ml/（2026-11-02 组件 1：QuotaAllocationService、IndustryBenchmarkService；2026-11-05 Phase 9 模板导入 +CarbonTemplateService；2026-11-06 Phase 11 上下文校验 +CopilotContextService；2026-11-06 Phase 12 新增 EmissionGapPlanService；**2026-11-19 死重切除：删 WebSocketNotificationService（全仓零注入、零 @MessageMapping、前端无 STOMP 客户端）与 CachePreloadService（写的 4 个 Redis key 全仓零读取），−2**；**2026-11-27 Phase 22 读侧闭环 +ReportLedgerRef（链上报告身份对 id+reportNo，值对象放 service 包）**） |
| Entities | 29 | `entity/*.java` 数 = 28 个 @Entity + BaseEntity（@MappedSuperclass）。**2026-11-19 死重切除**：删除 `UserTypeList` / `ReportReviewHistory` / `EntryPermission` 三个实体，由 30 个 @Entity 降为 27；**2026-11-21 Phase 22**：按 REQ-S6-03 重建 `ReportReviewHistory`（审核事件事实源，见 V3），回到 28 个 @Entity / 目录 29 个文件 |
| Tables | 28 | 现存 28 张（`EntityTableMappingGuardTest` 双向锁死 28 表 ↔ 28 实体）。**2026-11-19 死重切除**：`user_type_list` / `report_review_history` / `entry_permission` 三张零访问表已从 V1 基线删除，数据库已按新基线重建；同时删除 10 个死字段与 2 个仅为死列存在的唯一键。**2026-11-21 Phase 22**：`report_review_history` 由 V3 重建（REQ-S6-03，一事件一行 + `(report_id, round_no)` 唯一键），外键总数因此从 24 补回 25（CASCADE 15 → 16）（详见提交记录 3a780d9 与 CHANGELOG）。 |
| Repositories | 28 | `repository/*.java` 数，与 @Entity 一一对应（`doc-verify` 以目录文件数为准）。**2026-11-19 修正**：本节此前写 28；同年删三个死实体后为 27；**2026-11-21 Phase 22** 随 `ReportReviewHistory` 重建回到 28 |
| Flyway 迁移 | V1-V5 | `db/migration/` 仅存 V1（终态基线，V1 建成时 30 张表 25 外键；Schema 现为 28 张表 / 25 条外键（V1 的 27 张 / 24 条 + V3 重建的 `report_review_history` 与其 `fk_rrh_report`），与 V1 建成时 30 张的差额即当时一并删掉的死表与其外键）+ V2（种子数据）+ V3（`report_review_history`，Phase 22 依据 REQ-S6-03 重建）+ V4（`carbon_report.signature_key_id`，AC-1 验签信任链）+ V5（`trade_audit` 唯一键 `uk_trade_audit_trade_status`，A4 防重复建单）。V4–V30 及 V29_1 等 27 个历史脚本已并入 V1 终态并整体归档至 `db/archive-flyway/`（**不参与执行**：`spring.flyway.locations=classpath:db/migration`，archive 为同级目录，`FlywayBaselineContractTest` 锁死目录恰为 V1/V2/V3/V4/V5 且归档 hasSize(27) 与同级路径）。**归档里另有一个 `V4__enterprise_admission.sql`，与新 V4 版本号相同但目录不同；两者能共存的前提就是 locations 只扫 `db/migration`——把 archive 挪进去会让 Flyway 因版本 4 重复直接拒绝启动。** 2026-11-19 修正：本节此前写「V1-V30 共 29 个版本」与真实执行面不符；2026-11-21 Phase 22 修正：V3 不再是归档脚本，新的 V3 在 `db/migration/` 里生效；2026-11-22 Phase 23 修正：本节此前写「27 张 / 24 条」，遗漏 V3 重建的 `report_review_history` 与其外键，实测为 28 张 / 25 条；2026-11-28 AC-1 新增 V4（可空列 `signature_key_id`，幂等写法：information_schema 判存 + PREPARE/EXECUTE）；2026-12-01 A4 新增 V5（`trade_audit(trade_id, audit_status, is_deleted)` 唯一键，同一手法幂等加索引） |
| i18n 词条 | 2793 | zh-CN 与 en-US 严格镜像（`scripts/gates/i18n-verify.mjs` 实测；2026-11-04 Phase 8 交易详情页新增 tradeDetail ＋19、清理详情弹窗/链上快照 −6；2026-11-05 Phase 9 模板导入新增 carbonTemplate 命名空间 +28；2026-11-05 Phase 10 报告详情全页化新增 carbonReportDetail 命名空间 +74；2026-11-06 Phase 11 新增 `aiAssistant` 命名空间与两个菜单键；2026-11-06 Phase 12 闭环打通 +39；2026-11-07 Phase 15 沿用上期新增 `priorSource` 命名空间 +26，实测 2512；2026-11-07 Phase 15 参数分层新增 `derivation` 与 `paramLayer` 命名空间，实测 2573；2026-11-07 Phase 15 填报路径收敛：删除三列估算器专属 `structuredForm.*` 18 项与 `presetEmissions.*` 11 项（−29），新增 `paramLayer.jsonDirectHint` 1 项与 `reportMethod.*` 6 项（+7），实测 2551；2026-11-07 Phase 15 精确核算并入：删除整段 `carbonFormula.*` 130 项与 `menu.carbonFormula` / `pageHints.carbonFormula` / `carbonUpload.prefillLoadedTip` 3 项（−133），新增 `exactCalc.*` 81 项与 `paramLayer.exact`/`hintExact`/`exactSummary`/`exactApplied`/`measuredLabels.compositionHint` 5 项（+86），实测 2504；2026-11-07 Phase 15 审核侧强度提示新增 `auditList.intensity*` 5 项（intensityLoading / intensityLoadFailed / intensityAlertTitle / intensityAlertNote / intensityOutOfRangeFallback），实测 2509；2026-11-07 Phase 15 建议条 6 键（`suggestBarTitle`/`suggestBarApply`/`suggestBarApplied`/`suggestBarRange`/`suggestBarForecastDate`/`suggestBarUnavailable`）与行情走势折叠区 4 键（`trendSectionTitle`/`trendSectionMeta`/`trendSectionToggle`/`trendSectionUnavailable`），`creditScore` 信誉分影响 20 键（`impact*`），实测 2573**）；**2026-11-08 Phase 15 UAT 修复 +2/语言：`paramLayer.enterprise.benchmarksNeedUnitType`（未选机组类型时的基准值引导）、`derivation.needMeasured`（推导链缺实测值时回填引导），实测 2575**）；**2026-11-08 Phase 13 UAT 修复 +3/语言：`tradingMarket.notOwnOrder`（他人挂单标识）、`tradingMarket.orderAlreadyFinal`（本人挂单已终结标识）、`tradingMarket.suggestBarRejected`（推荐价被限价拒绝的说明），实测 2578**）；**2026-11-09 Phase 14 范围收敛：删除数字签名信封加解密与验证码短信/邮箱发送四个零前端引用的端点（−4）；新增 `creditManage` 命名空间与 `menu.creditManage`、`systemConfig.readOnlyTag`（i18n 数字以脚本实测为准），实测 2638**；2026-11-10 Phase 12 G-12-3 推断结论收敛：`aiAssistant` 新增 5 键（`verdictCompliant`/`verdictAnomalous`/`verdictAtRisk`/`verdictNonCompliant`/`verdictUnknown`），实测 2643**；2026-11-16 导航对齐：审核/监管/管理员三端摘除顶栏一级页签（`menu` 命名空间删除 13 个 `tabXXX` 键，顶栏只渲染分组内二级导航 `.sub-nav`，消除与图标栏重复及 1280px 溢出裁切），实测 2630**；**2026-11-19 死重切除：静态扫描（`t()` 字面量 + 模板字面量动态前缀双向排除）定位 279 个零引用词条并双语同步删除，2634 → 2355。删后 `i18n-verify` 确认代码引用的 2168 个键全部存在、zh/en 仍严格对称**；**2026-11-20 P2P 定向转让剔除死键 unitPricePerTon，双语实测 2400**；**2026-11-20 Phase 21 新增 carbonTemplate.errAllParametersBlank（zh/en 镜像 +2），双语实测 2402**；**2026-11-21 Phase 22 新增 `auditReview` 36 键 + `auditList.reviewRound` 1 键，双侧镜像，双语实测 2439**；**2026-11-22 Phase 22 追加 `auditReview.chainPendingNote` 1 键（上链失败的可操作提示，UI-SPEC 的 53 键之外），含 chainPendingNote，双语实测 2440**；**2026-11-21 Phase 22 合计新增 54 键（22-02 的 auditReview 36 + auditList.reviewRound 1 + auditReview.chainPendingNote 1 = 38；22-03 的 auditList 2：colReviewRound / statUnitTimes + chainHistory 14 = 16），另改值 2 键（auditList.statTotalReviews 改累计审核次数、statPassRateHint 改「次审核」且 {count} 改绑 totalReviews），双语实测 2456**；**2026-11-22 QA 联调修复：顶栏按角色区分新增 layout.titleEnterprise/titleReviewer/titleThirdParty 与 systemDescEnterprise/systemDescReviewer/systemDescThirdParty 6 键（zh/en 镜像），双语实测 2462**；**2026-11-22 QA 联调追加 certificateManage.enterpriseOptionLabel 1 键（签发弹窗企业下拉显示名称+ID），双语实测 2463**；**2026-11-24 Phase 3-4 闭环：补齐 CarbonReportForm.vue 的 outputQuantityPositiveRequired 与 unitTypeRequired 2 键（zh/en 镜像），双语实测 2465**；**2026-11-24 Phase 4 闭环：新增 CCER 抵消弹窗、审核员防呆、P2P 准入防呆与监管 AI 穿透 9 键（carbonNeutralDetail 6 键 + projectReview.qualificationRevokedTooltip + tradingP2P.confirmAdmissionBlocked + monitor.btnAiInference，zh/en 镜像），双语实测 2474**；**2026-11-26 资产账本闭环 +8/语言：`carbonCoin` 补 `txTypeFreeze`/`txTypeUnfreeze`/`txTypeSettleFrozen`/`txTypeTransferOut` 4 键（对应碳币 tx_type 8-11 四类冻结语义）与 `reconcileMetaAudited`/`equationP2PExcluded` 2 键（审计起点切段、P2P 口径外变动不判定），`common.recon` 补 `reasonHistory`/`historyNote` 2 键（历史区间不可对账），zh/en 严格镜像，双语实测 2550**；**2026-11-26 Phase 9C/9D 对账面板闭环 +51/语言：三项对账（挂单剩余锁定 + 待审未结算）、差额分类（单据多冻 / 无主冻结）与历史区间披露文案，zh/en 严格镜像，双语实测 2601**；**2026-11-27 登录失败提示 +2/语言：`login.remainingAttempts`（「用户名或密码错误，还可再试 N 次」）与 `login.lastAttempt`（N=1 时说明再错即锁定 15 分钟）；`login.sessionRevoked` 改为事实表述（只陈述登录状态失效，不含系统并不存在的多端触发点），zh/en 严格镜像；双语实测 2607（含工作区既有的 recon/freezeRecon 词条）**）；**2026-11-28 AC-1 新增 `carbonReportDetail.sigHistoricalKeyValid`（命中历史密钥时说明「密钥 v{v}」，不再笼统写「防篡改有效」）与 `carbonReportDetail.sigUnverifiableNoKey`（密钥缺失/不可解码/校验异常 → 说「无法验证」，不得指控篡改）2 键，zh/en 镜像，双语实测 2609**）；**2026-12-02 命中理由中文化 +5/语言：`aiAssistant.riskFactorLowCredit`/`riskFactorComplianceFlags`/`riskFactorReportingGap`/`riskFactorEmissionAnomaly`/`riskFactorHighAverageEmission`（ML 返回的 5 条判据标识在展示层映射为双语，ML 侧与监管线索 evidence 保持原样），zh/en 严格镜像，双语实测 2614**）；**2026-12-02 前端英文残留清零 +47/语言：AI 上下文卡片的实体类型与 summary 字段名（entity* 6 + ctx* 30）、监管线索严重度 severity* 4、系统配置项名 name* 3、预测说明 predictionSummary 1、区块链离线 blockchainOffline 1 与运行模式 mode* 2（MOCK/FABRIC）全部映射为双语；EmissionData 的硬编码 Enterprise ID / Prediction Summary 改用既有词条。zh/en 严格镜像，双语实测 2661**）；**2026-12-02 系统配置布尔值 +2/语言：`systemConfig.valueEnabled`/`valueDisabled`（配置项是开关语义，裸 true/false 需用户脑内翻译），zh/en 镜像，双语实测 2663**）；**2026-12-03 冻结对账改用等式布局 +5/语言：`common.freezeRecon` 新增 `badgeApprox`/`detailTitle`/`panelEmptyNote`/`conservationEmptyNote`/`orderEmptyNote`（原 `emptyNote` 更名）。企业用户反馈「功能意义不明确，不要更多说明文字，让布局本身发挥作用」，于是撤销上一版的三段式白话总述（`plain*` 7 键已删），改为 `账户冻结 = 来源合计`（差额跟随）的等式布局：结论由 `=`/`≠`/`≈`/`?` 与颜色承载；`≈` 表示数字对得上但不参与认证（历史窗口），避免全零时显示 `?` 像算错，且徽标同义写「金额相符·未认证」；两笔账全为 0 时整块收敛成一行，不再分两小节各说一遍「没有冻结」；逐单明细与口径说明收进 el-collapse，仅在有差额或无法判定时自动展开。zh/en 严格镜像，双语实测 2668**）；**2026-12-07 区块链浏览器与搜索 PRO 闭环 +90/语言**：修改既有 5 键（`menu.railChain`/`menu.railChainOps`/`menu.chainOps`/`blockchain.panelStatusMeta`/`pageHints.searchCenter`），新增 `blockchain.*` 49 键、`chainOps.*` 27 键（含 `statCheckedTrade`/`statCheckedTradeHint`/`reconciliationTradeEmpty`）、`searchCenter.*` 14 键（共 +90 键，严格单行闭合），zh/en 严格镜像，双语实测 2758（`i18n-verify.mjs` 实测代码引用 2381 键）；**2026-12-07 链上数据管理合并 +17/语言**：新增 `chainData` 命名空间 17 键（4 页签 + 4 统计卡 + 连接状态/已上链副标题 + 本地库核对 5 键），删除前端对快照/Mock 标记的引用；zh/en 严格镜像，双语实测 2775（引用键 2308） |
| 前端 API 模块 | 25 | `src/api/*.ts`（不含 request.ts 与 index.ts；2026-11-01 新增 tradeAudit / regulatoryFinding；2026-11-05 Phase 9 新增 carbonTemplate；2026-11-06 Phase 11 新增 `aiAssistant`） |
| 枚举 | 10 | `enums/*.java`（含新增 AllocationStateEnum；`doc-verify.mjs` 的 expectEnums 已同步） |
| 角色 | 4 | ENTERPRISE/REVIEWER/THIRD_PARTY/ADMIN |
| JaCoCo 门槛 | 95% | PACKAGE 级 |
| 上链触发者 | REVIEWER（系统自动） | 方案 A：审核通过即自动上链，见 §12 |

## 12. 角色职责定稿（方案 A · 2026-10-21）

以 PRO 为唯一现行需求依据（原始 01~05 文档已随归档清理移除，git 历史可回溯），消除历史多重表述：

| 角色 | 核心职责 | **不做什么** |
|------|---------|-------------|
| ENTERPRISE | 填报核算、RSA 签名、发起交易与挂单 | 不审核、不上链 |
| REVIEWER | 审核碳报告与项目；**审核通过即触发系统自动上链** | 不管理用户、不签发证书 |
| THIRD_PARTY | 宏观监管大屏、**穿透式只读核查**、定期核查、下市处罚 | **不参与上链审批**、无任何业务写权限 |
| ADMIN | 用户管理、准入/资格证**签发与吊销**、系统配置、网络运维、**链上对账与死信重放** | 不代行上链（仅保留兜底补救）；**不修改链上数据**（账本不可改） |

**依据**：
- L1 原始需求：「当数据审核员点击提交碳排放报告后，**系统后台自动将该报告进行上链**」
- L1 原始需求：第三方监管「作为特殊的参与者角色，**进行数据的定期核查**」
- L2 设计规格书 §3.1：第三方监管＝「监管碳报告和交易数据，**查看**统计信息，**定期核查**」

**端点归属**：
- `POST /carbon/review`（REVIEWER）：审核通过 → 自动上链（主路径）
- `POST /carbon/certify`（REVIEWER|ADMIN）：**幂等补救入口**，处理自动上链失败的重试与审核后驳回

### 12.1 证书门禁（2026-10-31）

准入证书与审核资格证**不再是展示字段**，而是真正生效的业务约束：

- 唯一判定点：`CertificateGateService`（有效 = `status=1` 且有效期为空或 >= 今天；**无证书即拒绝**）。
- 已接入：P2P 成交确认（双方）、拍卖挂单与撮合结算、碳报告提交、审核员审核、碳币充值。
- 错误码：`7001 ADMISSION_REQUIRED` / `7002 QUALIFICATION_REQUIRED`。
- 吊销留痕：`revoked_at` + `revoke_reason`（V1 终态基线已含这两列；历史 V19 已归档，可选 `?reason=` ≤200 字）。
- **不阻断登录与只读浏览**：吊销后果应当让人看见（横幅 + 写操作被拒），而不是把人锁在门外看不到原因。

**前端表现**（2026-11-02 补齐）：

| 层 | 实现 |
|---|---|
| 状态源 | `composables/useCertificateStatus.ts`（模块级单例，判定口径与后端一致：`status=1` 且有效期为空或 ≥ 今天，含当天） |
| 全局横幅 | `components/AdmissionStatusBanner.vue`，挂在 `layout/index.vue` 的 `el-main` 内、`router-view` 之前，仅 ENTERPRISE 角色、且无有效证书时显示；区分「从未签发 / 已吊销 / 已过期」三种文案，已吊销时展示证书编号、吊销时间、吊销原因 |
| 写操作禁用 | 交易大厅「发起挂单」、P2P「发起转让」按钮 `:disabled="!admitted"` + tooltip 说明原因 |
| 提交拦截 | 填报页三条提交路径（单条提交 / 批量送审 / 表单提交）前置 `ensureAdmitted()`；**创建草稿不拦**（草稿不产生对外证据） |
| 错误码透传 | `api/request.ts` 对 403 中的 `7001/7002` 透传后端文案，其余 403 仍用通用「无权限」，避免用户只看到笼统提示 |

**实机验证**（2026-11-02，真实后端 + 真实 Fabric）：吊销后横幅显示「准入证书已被吊销 / 证书编号 EA-20261102-511625 / 吊销时间 2026-11-02 11:23:12 / 吊销原因 连续三期报告数据不合规」，交易大厅与 P2P 创建按钮 `disabled=true`，填报页横幅可见；重新签发后横幅消失、按钮恢复可用。

### 12.2 链上「还原」的边界

Fabric 账本只读追加，系统**不提供任何改写链上数据的操作**。所谓「还原」只有两种：

| 层级 | 含义 | 入口 |
|------|------|------|
| L1 补偿 | 死信重放，让本该上链却没上的记录重新投递 | `POST /admin/outbox/{id}/replay` |
| L2 对账 | 读回链上快照与本地记录比对，输出差异分类 | `GET /admin/blockchain/reconciliation` |
| L3 更正 | 追加一条 CORRECTION 记录（需链码升级） | **未实现**，需 chaincode v3 + sequence bump |

> ⚠️ 角色权限语义由 `node scripts/role-matrix-verify.mjs` 自动断言，改代码后必跑。

> ⚠️ 以上数字由 `scripts/doc-verify.mjs` 自动断言。**改代码后数字变化 → 先跑断言 → 同步本表与对应活文档 → 再提交。**
