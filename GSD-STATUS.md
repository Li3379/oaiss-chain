# GSD 状态导出（GSD-STATUS.md）

> 本文件由运维在仓库治理时导出，原因：`.planning/` 被 `.gitignore:210` 忽略。
> 权威副本是 `.planning/STATE.md` / `.planning/PROJECT.md`；本文件是快照。

- 导出时间：2026-11-27T21:40:50.087Z
- 里程碑：v4.0 — 数据库重建与碳核算填报重构
- 分支：feat/v3.0-close-legacy-entries

## Phase 进度

| phase | name | plans/summaries | verification | phase_complete | next |
|---|---|---|---|---|---|
| 17 | database-baseline | 3/3 | stale | false | `/gsd-verify-work 17` |
| 18 | entity-adaptation | 6/6 | stale | false | `/gsd-verify-work 18` |
| 19 | payload-contract | 8/8 | stale | false | `/gsd-verify-work 19` |
| 20 | two-number-form | 4/4 | stale | false | `/gsd-verify-work 20` |
| 21 | export-downstream-compat | 3/3 | stale | false | `/gsd-verify-work 21` |
| 22 | review-screen-and-reject-resubmit | 3/3 | stale | false | `/gsd-verify-work 22` |
| 23 | gates-and-doc-normalization | 2/2 | stale | false | `/gsd-verify-work 23` |

## 门禁（本次实跑，exit code）

| gate | exit |
|---|---|
| scripts/gates/doc-verify.mjs | 0 |
| scripts/gates/i18n-verify.mjs | 0 |
| scripts/gates/jpa-schema-verify.mjs | 0 |
| scripts/gates/workflow-verify.mjs | 0 |
| 后端 mvn -q -B -DskipTests compile | 0 |
| 前端 npx vue-tsc --noEmit | 0 |

## 验证状态说明

- 7 个 phase 的 `verification_status` 仍为 `stale`：`VERIFICATION.md` 的
  `covered_digest` 覆盖的源文件在本轮提交中变更，摘要失配。
- `gsd-tools verify phase-completeness 17..23` 全部 `complete: true`、
  `incomplete_plans: []`、`orphan_summaries: []`。
- `/gsd-verify-work` 是**交互式 UAT** 工作流（逐条向用户确认），本会话无用户，
  未执行人审；因此**没有**改写任何 `covered_digest` 或把 stale 伪装成 passed。

## WINDOWS 摘要

- open=1（仅 #22）、waived=5、fixed=17、total=23。
- #17–#21 本次按实测证据（四道门禁全绿）标 fixed。
- #22 保持 open：当前 62.5%，根因=报告数÷事件数。

## NOT_REPRODUCIBLE（不可复现项，留证不伪造）

| 判据 | 现状 | 为什么不可复现 | 历史证据位置 |
| :--- | :--- | :--- | :--- |
| Phase 22 判据 8：`scripts/api/phase22-resubmit-chain.sh --negative-control` | **NOT_REPRODUCIBLE** | 该模式要求链码仍是 reject-on-exists 的 1.2/seq1；2026-11-27 当日实测为 `Version: 1.3, Sequence: 2`（覆盖写），2026-11-29 已升到 `1.4 / seq3`。复现需把旧码重新部署成 seq3 —— 那是共享账本上新的不可逆升级，不为验收回滚。 | `22-01-SUMMARY.md`（部署前跑出 18 检查 0 失败、status=3、txHash=null、1 个版本、peer 日志命中 `already exists`）；脚本 `--negative-control` 分支仍保留，可在独立网络复现。 |

> 记录口径：这行是**证据降级**，不是通过。任何「判据 8 已达成」的表述都不成立；达成的是判据 4 的正向路径（19/0，见 `22-VERIFICATION.md`）。

## 已知缺口（KNOWN_GAP，非缺陷回退）

| ID | 缺口 | 影响 | 为什么本轮不修 | 登记位置 |
| :--- | :--- | :--- | :--- | :--- |
| KG-01 | **P2P 买方货款未在挂单时托管**：P2P 只冻结卖方配额，买方碳币在审核通过时才从可用余额扣（`TradeAuditService#approve` 的 P2P 分支 + `isAuctionTrade` 注释）。 | 买方在「挂单 → 审核通过」之间花掉碳币 → 通过时余额不足、结算失败；界面只报「碳币余额不足」，而充值端点仅 ADMIN 可操作。 | 根治需在挂单阶段托管买方货款，牵动账本恒等式 `total = used + tradable + frozen`、驳回解冻路径与全部冻结相关测试，属独立一轮。当前已把 `TradeAuditService` javadoc 更正为与代码一致（此前写着"买方的碳币一直保持挂单冻结态"，与 P2P 分支相反）。 | 本条 + `TradeAuditService#approve` javadoc |

## 2026-11-28 · 7 个 phase 重新验证（stale 清零）

`gsd-tools query init.progress` 前后对比：由 `completed_count: 0`、7 个 phase 全 `stale`
转为 **`completed_count: 7`、7 个 phase 全 `passed` / `phase_complete: true`**。

| phase | 名称 | score | superseded | 备注 |
| :--- | :--- | :--- | :---: | :--- |
| 17 | database-baseline | 24/28 | 4 | 4 条被 V3/V4/D-19-04/D-23-01 改写，已注明来源 |
| 18 | entity-adaptation | 35/47 | 12 | 口径由旧报告 14 条压缩改为 6 份 PLAN 的 47 条 truths |
| 19 | payload-contract | 40/42 | 2 | 含一次真负向验证（注入 0.581 → 门禁 exit 1 → 回滚 exit 0） |
| 20 | two-number-form | 26/26 | 0 | 唯一零 superseded 的 phase |
| 21 | export-downstream-compat | 10/10 | 0 | 旧报告 frontmatter `passed` 与正文 `human_needed` 自相矛盾，已修正 |
| 22 | review-screen-and-reject-resubmit | 20/21 + 1 NOT_REPRODUCIBLE | 1 | 判据 8 单列，不进分子也不判失败 |
| 23 | gates-and-doc-normalization | 10/12 | 2 | 含 5 次门禁非空转注入实验 |

**合计**：21 条 `SUPERSEDED`（全部注明改写来源）、1 条 `NOT_REPRODUCIBLE`（判据 8）、
0 条 `FAILED`、0 条 `UNVERIFIED`。

### 门禁非空转的证据（Phase 23 实做 5 次，全部「注入→红→逐字节回滚→绿」）

| 门禁 | 注入 | 结果 |
| :--- | :--- | :--- |
| doc-verify（归档集合） | `V30 → V31_probe_renamed.sql`（文件数仍 27） | 计数仍绿、集合断言「缺 V30；多 V31」exit 1 |
| doc-verify（PROJECT 同源） | `PROJECT.md` 端点 174 → 999 | 「实际=999 文档期望=174」exit 1 |
| jpa-schema-verify | `MIN_MAPPED_COLUMNS` 360 → 400 | 「实测 370 < 下界 400」exit 1 |
| version-verify | `package.json` 1.7.1 → 9.9.9 | 「9.9.9 ≠ CHANGELOG 1.7.1」exit 1 |
| i18n-verify | 删 `zh-CN.ts` 的 `usernameRequired` | 「缺 zh」exit 1 |

### 重新验证的副产品（**不算已闭环**，如实登记）

| ID | 问题 | 来源 | 严重度 |
| :--- | :--- | :--- | :--- |
| RV-01 | ~~去掉 `db == null` 合取项后 27/27 仍绿~~ **已关闭**：新增守卫 `reconcile_declaredNonZeroVersusChainZero_isStillMismatch`（库侧 99.5 / 链侧 0 必须判差异）。**变异实测**：删掉 `db == null` → 28 跑 1 失败（正是该用例）→ 复原 → 28/0 | Phase 21 变异复核 | **已修** |
| RV-02 | ~~`smoke-validate-startup.sh` 的 cleanup 按端口反查杀进程，端口被占用分支会杀占用者~~ **已关闭（`7bd98cf`）**：改为只杀 `BACKEND_PID` 进程树（`taskkill /T /F`），不再按端口猜归属；负向实测占用者同 PID 仍在监听 | Phase 18 | **已修** |
| RV-03 | ~~`QuotaAccountRepository` 两个方法零生产调用~~ **已关闭（2026-11-29）**：`findByEnterpriseIdInAndDeletedFalse`（批量查询，0 调用方）与 `existsByEnterpriseIdAndDeletedFalse`（只有自己的测试在调）已删除，对应 2 条用例同步移除；同时修掉仓库注释里「18-02/18-03 直接调用下列方法」这句对该两法不成立的假话。`mvn -o -Dtest=QuotaAccountRepositoryTest test` → 3/3 通过，编译零错误。留着它们的唯一理由是「注释说下游锁定了签名」，而那句话本身就是错的 | Phase 18 | **已修** |
| RV-04 | ~~ML 把 null 复原成 0.0~~ **已修**：`schemas/copilot.py` 三个范围字段 `default=None`（未提供），service 侧 `_line()` 写「未提供（不可当作 0）」、未知不参与百分比；兜底解析只在真解析出数值时覆盖。ML 55 passed（含两条分项缺失守卫，变异各验证一次）| Phase 21 | **已修** |
| RV-05 | ~~导出拒绝文案失真~~ **已修**：改为「该报告不是通过国标参数模板填报的，无法导出为国标核算参数表；如需归档请使用打印 / 导出 PDF」。原句对精确核算存量报告是半句假话（它们确实用了 25 参，只是非模板填报），且没给替代路径。两处断言同步 | Phase 21 | **已修** |
| RV-06 | ~~参数「填了但全非法」时哨兵追加第二条原因~~ **撤回：这是误判，不是缺陷（2026-11-29 复核）**：`TemplateParserTest` 的 10 条断言（年份填错、参数一个没填）锁的是**刻意契约**——哨兵句的首要职责是「说明这一行为什么不能核算」，与行内错误同现不构成矛盾，「有效」二字也已被哨兵覆盖`填了但不合法`。当初的改法被既有契约挡住，说明改法错而不是契约错；代码保持原样（当时已还原），不再作为待办 | Phase 21 | **非缺陷（撤回）** |
| RV-07 | ~~端点数 174 → 176 未回填基线~~ **已关闭（`cb6f444`）**：DEV-GUIDE / PROJECT / 第三方 API 规范三处均 176，`doc-verify` 报「实际=176 文档期望=176」精确相等；另修掉 API 规范 allowlist 盲区与 DEV-GUIDE:239 单元格自相矛盾 | Phase 20 | **已修** |

### 文档数字归一：端点 174 → 176 全仓收口（2026-11-29，`fc1b2b3`）

> 下表里的「认知手册 / 证据索引」随后已按唯一标准件原则合并删除（教学内容并入开发手册 §11.8，
> 证据统一到 `docs/证据归档/`），此处保留当时记录。

RV-07 关闭了三处「权威基线」，但旁支文档仍有 9 处把 174 当**当前事实**（不是历史快照）。本轮按实测逐处纠正，并把容易再飘的手抄明细改成源码生成：

| 位置 | 原 | 现 |
| :--- | :--- | :--- |
| PRO §8.1 | 新拓扑树之后还留着旧的 `Total: 174` 整棵树（31 行，域小计 42/48/35/25/24） | 删除旧树，与新树、§8.1 标题、闸门声明一并 176 |
| 开发手册 §11.2 | 手抄明细：只覆盖 22 个控制器、CopilotController 出现两次（3 与 5 矛盾）、表头括号合计 144 与实际不符、缺 RegulatoryFinding/TradeAudit | **改为解析 `controller/*.java` 的类级 + 方法级映射注解生成**：24 个控制器 / 176 端点逐条列出，逐类计数与 §11.1、PRO §8.1 相等 |
| 开发手册 §11.4 | Service 主包 49 / ml 3 / 合计 52 | 50 / 3 / **53**（`doc-verify` 实测值） |
| 认知手册 §1.3、证据索引、架构规格书 ×3、毕业设计选题、AI 预测模块说明 | 174 | 176 |
| 文档索引 ×2 | 「174 端点白盒测试」 | 「端点级白盒测试」（不再引用已不存在的端点数） |
| 认知手册 / 文档索引 / 架构规格书 / 选题 / AI 说明 | i18n 2,474（架构规格书写 2,463） | **2,609** |
| 认知手册（11）/ 选题（7） | ML 业务端点 | **9**（FastAPI 路由表实测：emission 1 / enterprise 1 / market 3 / copilot 4） |
| 开发手册 §11.1 表、架构规格书表 4.38.38 | `RegulatoryFindingController`=/regulatory/findings、`TradeAuditController`=/trade/audits | `/regulatory`、`/trade-audit`（按类级 `@RequestMapping` 实测） |

**交付物同步**：手册 docx 按 md 重新编译（`scripts/common/convert_dev_manual_docx.py`；24 章 / 65 表结构不变，可见文本 174 归零、176 出现 14 次）。两处毕业设计 docx 的「174」命中经逐处查证是 `w:rsid` / `w:color` 等 XML 属性值，可见文本无端点数，未改。

**仍含「174」的地方（全部是历史记录，已逐处标注性质，不再当作当前事实）**：PRO 修订历史 v2.0.0 行（2026-10-21）、`GSD-STATUS.md` 本表的上方「注入实测」行、`DEV-GUIDE.md` §11 端点数单元格内的变更日志、`docs/质量保证/交付验证经验库.md` 的 2026-11-28 快照行（已加注「文档侧已回填 176，容差盲区本身仍在」，O-05 继续留在观察池）。

**门禁**：当日 10 道全部 exit 0；`doc-verify` 报「实际=176 文档期望=176」「i18n: 实际=2609 文档期望=2609」。同日后续又新增 `secrets-verify` 与 `evidence-manifest-verify`，当前共 **13 道**（见下方「观察池清零」节）。

**顺带暴露的判据教训**：`doc-verify` 的端点判据是「下界 170 + 与 §11 偏差 ≤10」，所以「文档 174 / 实测 176」长期是绿的——数字要精确相等，只能靠文档回填，门禁本身不会替你发现。该判据已在 2026-11-29 改回**精确相等**（O-05 关闭，升级为规则 V-10）。


### Requirements 漂移（已就地更正）

- `REQ-D3-05`：~~`region_code`~~ 已按 D-19-04 删除（2022 年度全国电网因子 0.5703 单源、不按区域），标 SUPERSEDED。
- `REQ-D3-06`：原称三张权限字典表「不可删」，实际只有 `account_permission_list` 是活数据源；`entry_permission` 与 `user_type_list` 已于 2026-11-19 删除。
- `archive-flyway/README.md`：「`db/migration/` 恰好 3 个 .sql」→ 4 个（V4 = `signature_key_id`）。

### 账本校正（2026-11-29）：两处「账本说一套、现实另一套」

| 位置 | 账本原状 | 现实（实测） | 处置 |
| :--- | :--- | :--- | :--- |
| Phase 23 `deferred-items.md` 第 1 项 | 「`workflow-verify` exits 1 —— 7 个 .sh 缺可执行位」，计为未结债务 | `.auto/` 已删；点名的 `phase22-resubmit-chain.sh`、`apply-baseline-scratch.sh`、`assert-fk-behavior.sh` 均 `100755`；`git ls-files -s '*.sh' \| awk '$1!="100755"'` 计数 **0**；门禁 **exit 0** | 移入存档节并写明闭环证据；`## Deferred Items` 置空 → `audit-uat` 当前里程碑债务 **0** |
| `.planning/debug/BUG-06-拍卖待审买方冻结锁死.md` | 头部标 `状态：OPEN` | 已修复 `068eb4c`，3 条回归见 `QA-REPORT-2026-11-18.md` | 标 `CLOSED`，连同另外 3 份验收记录一并移入 `.planning/debug/archive/` → 活跃调试会话 **0** |

**第三处偏差：Git 钩子没有安装。** `core.hooksPath` 原为默认的 `.git/hooks`（空），
而 `DEV-GUIDE.md:68` 与《多Agent协作-Git契约》都写着「由 `.githooks/commit-msg` / `pre-commit` / `pre-push` 强制」——
在这台机器上三条护栏**从未运行过**（README §安装 里那句 `git config core.hooksPath .githooks` 没被执行）。
已执行 `git config core.hooksPath .githooks`，钩子现在真实生效（本地配置，不随仓库分发——新克隆需重跑该命令）。

**仍保留可见的归档债务（不强行清零）**：Phase 09 有 6 条（`WR-08` 键名决策已定、仅剩展示文案；`IN-02/03/04/10/14` 属低危卫生项），
Phase 13 有 1 条（撮合锁无 watch-dog 续租，**已接受残余风险**，已补 2026-11-29 复核注记）。
这些是「已归档里程碑里仍开着」的真实条目，`audit-uat` 的设计就是让它们保持可见。

### 观察池清零：O-01~O-07 全部升级为会红的门禁（2026-11-29）

`docs/质量保证/交付验证经验库.md` 的观察池此前 7 项认账列全是「待定」。本轮逐项处置，没有一项留在「待定」：

| 项 | 处置 | 会红的检查（负向实测） |
| :--- | :--- | :--- |
| O-01 | 升级为 V-11 | `preflight` 检查 5：class 比进程新 → BLOCK（三态实测）；顺带新增 `ZERO_BYTE_CLASS`（**本轮自己踩出来的**：一个 0 字节 `*.class` 让 `mvn spring-boot:run` 崩在 `ClassReader.readShort`，报 `Index 6 out of bounds for length 0`） |
| O-02 | 升级为 V-11（第二半） | `test-helpers.sh` source 即校验构建新鲜度，命中 `exit 3`（8080 torn 时实测 3；`SKIP_BUILD_FRESHNESS=1` 显式跳过） |
| O-03 | **修复并上线** | 链码 `QueryReportsByEnterprise` 读错误改为 `return error`（`state == nil` 仍跳过）；`MockStub.FailGetState` + 2 条边界测试；变异回退即红；已部署 `Version: 1.4, Sequence: 3`，实机读回 18 条 |
| O-04 | 升级为 V-13 | `.gitignore` 反白 + 27 张证据图与 `_raw-extract` 入库 + `LEGACY.md` 逐目录登记；`evidence-manifest-verify` 负向五连全红 |
| O-05 | 升级为 V-10 | `doc-verify` 端点改精确相等（§11 写 174 → exit 1）；`PROJECT.md` 端点并入「等于实测」 |
| O-06 | 升级为 V-12 | 8 处口令去硬编码（`redis-env.mjs` / `redis-cli.sh` 两个唯一入口）；`secrets-verify` 负向三连全红 |
| O-07 | 升级为 V-15 | `fabric-outage-verify.sh` 实机 4/4：200 → 停 peer → **400 + 5001**（明确不可用，不是 200 + 空）→ 起 peer → 200 |

**closure-audit 的读数也换了来源**：它此前解析 `docs/运维部署/上线闸门.md`——该文件**从不存在**，于是每次运行都落到硬编码的 9 项常量上，「open 3」既不是文档事实也不是代码事实。现在读真实清单（20 已完成 / 8 external execution），并要求 8 项外部执行逐条登记*未执行原因 + 关闭所需证据 + 责任人 + 豁免日期 + 复审日期*（`docs/运维部署/上线闸门豁免.md`）；条目名对不上清单、理由过短、复审日过期、试图豁免仓库侧工作 → 全部 exit 1。

**仍是「未执行」而非「已完成」**：8 项 external execution（GHCR 发布 / staging/production Secrets / 三次演练 / 生产部署与观察窗口）需要仓库 owner 的凭据与真实主机，本地无法代替执行，台账已按此写明，复审日 2026-12-31。
