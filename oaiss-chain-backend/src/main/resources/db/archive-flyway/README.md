# Flyway 归档迁移（只读留档，禁止移回）

本目录内的 27 个 SQL 文件是 2026-11 数据库基线重写之前的**历史迁移**，
已从 Flyway 的生效路径 `db/migration/` 中移出，**不再参与任何迁移执行**。

保留它们只有一个目的：可追溯性（谁、何时、为何改过某张表）。

## 四条硬规则

1. **此目录内文件已废弃，仅供参考，仅供追溯。** 它们不代表当前数据库结构。
   当前结构的唯一权威来源是 `db/migration/V1__init_schema.sql`。

2. **不得把任何文件移回 `db/migration/`。**
   `spring.flyway.locations` 为 `classpath:db/migration`，移回即会被解析并执行，
   在已经跑过 V1/V2 的库上会产生 `Table already exists` 或 checksum mismatch。
   如需参考某条历史 DDL，请复制内容到新的高版本迁移里，而不是移回文件。

3. **本目录必须保持为 `db/migration/` 的兄弟目录，不能是它的子目录。**
   Flyway 会**递归**扫描 `locations` 下的所有非隐藏子目录。实测：
   把同样的 27 个文件放进 `db/migration/_archived/` 后，
   Flyway 报告 `resolved=28, executed=28` —— 27 条旧迁移被全部执行。
   点号前缀（`.archive/`）在 Windows 上不算隐藏目录，同样会被扫描。
   只有兄弟目录（`db/archive-flyway/`）在 filesystem 与 JAR 两种模式下都是 `resolved=2`。

4. **文件名是历史记录，不得重命名。**
   包括 `V29_1__dedupe_cert_no_before_unique_index.sql` 中的 `29_1`（语义上是 29.1，
   是给 V30 唯一索引补数据前置的补丁），以及 V3 与 V22 这两个**历史空号**
   （曾存在后因故删除，空号本身是留档信息）。
   改文件名会毁掉与 git 历史、`flyway_schema_history` 旧记录的对应关系。

## 归档清单（27 条）

`V4`、`V5`、`V6`、`V7`、`V8`、`V9`、`V10`、`V11`、`V12`、`V13`、`V14`、`V15`、
`V16`、`V17`、`V18`、`V19`、`V20`、`V21`、`V23`、`V24`、`V25`、`V26`、`V27`、
`V28`、`V29`、`V29_1`、`V30`

## 校验

`oaiss-chain-backend/src/test/java/com/oaiss/chain/config/FlywayBaselineContractTest.java`
把这些约束做成了可执行断言：`db/migration/` 恰好 5 个 `.sql`（V1–V5；V4 为 2026-11-28 的
`signature_key_id` 迁移，由 AC-1 引入；V5 为 2026-12-01 的 `trade_audit` 唯一键，
由 A4 引入）、本目录恰好 27 个 `.sql`、
且本目录的规范化绝对路径不是 `db/migration/` 的子路径。

`scripts/gates/doc-verify.mjs` 也断言本目录（27 个文件 + 版本集合精确匹配），
与 `FlywayBaselineContractTest` 同源——改一处必须同时改另一处，否则两处断言互相打脸。
