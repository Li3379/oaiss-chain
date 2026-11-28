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
| Phase 22 判据 8：`scripts/api/phase22-resubmit-chain.sh --negative-control` | **NOT_REPRODUCIBLE** | 该模式要求链码仍是 reject-on-exists 的 1.2/seq1；当前网络实测 `Version: 1.3, Sequence: 2`（覆盖写）。复现需把旧码重新部署成 seq3 —— 那是共享账本上新的不可逆升级，不为验收回滚。 | `22-01-SUMMARY.md`（部署前跑出 18 检查 0 失败、status=3、txHash=null、1 个版本、peer 日志命中 `already exists`）；脚本 `--negative-control` 分支仍保留，可在独立网络复现。 |

> 记录口径：这行是**证据降级**，不是通过。任何「判据 8 已达成」的表述都不成立；达成的是判据 4 的正向路径（19/0，见 `22-VERIFICATION.md`）。

## 已知缺口（KNOWN_GAP，非缺陷回退）

| ID | 缺口 | 影响 | 为什么本轮不修 | 登记位置 |
| :--- | :--- | :--- | :--- | :--- |
| KG-01 | **P2P 买方货款未在挂单时托管**：P2P 只冻结卖方配额，买方碳币在审核通过时才从可用余额扣（`TradeAuditService#approve` 的 P2P 分支 + `isAuctionTrade` 注释）。 | 买方在「挂单 → 审核通过」之间花掉碳币 → 通过时余额不足、结算失败；界面只报「碳币余额不足」，而充值端点仅 ADMIN 可操作。 | 根治需在挂单阶段托管买方货款，牵动账本恒等式 `total = used + tradable + frozen`、驳回解冻路径与全部冻结相关测试，属独立一轮。当前已把 `TradeAuditService` javadoc 更正为与代码一致（此前写着"买方的碳币一直保持挂单冻结态"，与 P2P 分支相反）。 | 本条 + `TradeAuditService#approve` javadoc |
