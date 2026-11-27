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
