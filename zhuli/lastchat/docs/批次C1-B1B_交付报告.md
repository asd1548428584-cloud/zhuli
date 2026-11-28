# 批次 C1-B1B（结构层）交付报告

> **授权**：D1 批准（2026-11-28）。D2 = `String`、D3 = E-15 归 B1-3、D4 = 一批一版本（17/18）。
> **基线**：`master` @ `9d887fe` → 本批提交后见 §1。
> **范围**：严格 11 个文件，无扩展。**未推送 GitHub。**

---

## 1. commit 与 HEAD

| 提交 | 内容 |
|---|---|
| **`dd5704f`** | `feat(memory): B1-1B 结构层` —— **11 个代码文件**（4 新增生产 + 3 修改生产 + 3 新增测试 + 1 修改测试） |
| 其后一条 | `docs(c1b): B1-1B 开工方案、交付报告与版本语义勘误` —— 4 个文档（开工方案、交付报告、C1-B 方案 §4.7 勘误、C1-B1B 报告） |

代码提交为 `dd5704f`；文档提交在本文件落到 Git 之后产生，`HEAD` 以 `git log --oneline -1` 为准。

## 2. 实际修改文件清单

### 生产新增（4）

| 文件 | 行数 | 内容 |
|---|---|---|
| `memory/MemoryItem.kt` | ~330 | 五枚举 + `SourceTypes` 常量表 + `MemoryScope` / `SourceRef` / `MemoryItem`(40 字段) / `MemorySource` / `MemoryEvidence` / `MemoryDraft` + 3 个 sealed 结果类型（13 变体） |
| `memory/MemoryText.kt` | ~200 | `norm` / `searchText` / `queryExpr` / `likeEscape` / `dedupeKey` / `slotHash` / `bucketOf` / `sha256Hex` + `LB_SQL` / `UB_SQL` / `MS_PER_DAY` |
| `memory/MemorySchema.kt` | ~230 | 6 张基表 DDL + 12 普通索引 + 3 唯一索引 + `ensureStructure` / `ensureUniqueIndexes` / `createAll` / `tableExists` / `indexExists` |
| `memory/MemoryGuard.kt` | ~100 | `classify` / `classifyForMigration` / `excerpt` / `check`，全部委托 `SensitiveGuard`，不另建词表 |

### 生产修改（3）

| 文件 | 改动 |
|---|---|
| `core/InboxDatabase.kt` | `DB_VERSION 16→17`；`createCoreTables` 拆为 `createCoreTablesV15` + `createFactTableV15`；`onCreate` / `onOpen` / `onUpgrade` 三处接线；新增 `if (oldVersion < 17)` 分支 |
| `memory/MemoryTypes.kt` | `FactStatus` 4 值 → 6 业务值 + `UNKNOWN`；`of()` 兜底 `ACTIVE`→`UNKNOWN`；新增 `isCurrent` / `isActionable` |
| `memory/MemoryRanker.kt` | `conflicts` 参与配对的状态由 `== ACTIVE` 改为 `isActionable`；新增"1 ACTIVE + N 候选 → N 对"分支 |

### 测试（4）

| 文件 | 类型 |
|---|---|
| `MemoryFactStatusTest.kt` | 新增，6 例 |
| `MemoryTextTest.kt` | 新增，18 例 |
| `MemorySchemaTest.kt` | 新增，10 例（含 v16→v17 三条） |
| `MemorySqliteTest.kt` | 修改：v15 用例改名 + 加 v17 断言（仅版本号与断言，未改业务断言） |

## 3. 新装与 v16 升级测试结果

**43 套件 / 365 例 / 0 失败 / 0 错误 / 0 跳过**（`app/build/test-results/testDevDebugUnitTest/`）。

| 路径 | 用例 | 结果 |
|---|---|---|
| **新装** | `新装库建出 6 张记忆表与 15 个索引且 fact 过渡期保留` | ✅ 6 表 + 15 索引 + `user_version=17` |
| | `item 表是 40 列且关键列存在` | ✅ 40 列 |
| | `其余五张表列数正确` | ✅ 12 / 6 / 6 / 10 / 3 |
| | `唯一索引是部分索引 只约束活着的行` | ✅ `idx_mi_dedupe` / `idx_mev_primary` 含 `UNIQUE` + `WHERE` |
| **v16 → v17 升级** | `v16 库升级到 v17 建出全部结构` | ✅ 6 表 + 15 索引 + `user_version=17` |
| | `v16 库升级到 v17 保留 zhuli_fact 与存量数据` | ✅ `inbox` 2 行、`zhuli_fact` 2 行、值逐一核对 `["旧地址 A","旧地址 B"]`；6 张新表**全空** |
| **幂等** | `连续打开三次 表与索引数量不变` | ✅ 对象数恒定、版本恒 17 |
| | `自愈能补回被手工删掉的表` | ✅ `onOpen` 补回 `zhuli_memory_relation` |

**v16 夹具的来源**：`inbox` 与 `zhuli_fact` 的 DDL **逐字取自真实 v16 库**
（`Temp/c01/zhuli_inbox_v16_real.db`，274,432 B，sha256 `5936d12e…f75660`，17 表，`zhuli_fact` 2 行 16 列），
只加了 `user_version = 16` 与样本行。真实库本身不入库、也不在单测里读（含真实短信数据）。

## 4. 331 例回归结果

**331 → 365，零退化，零失败。**

原 331 例全部保留并通过；`MemorySqliteTest` 的 v15 用例从"升到 v16"改为"升到 v17"，
断言从"新表 2 张"扩展为"6 张新表 + `zhuli_fact` 保留"，业务断言一字未改。

## 5. DB_VERSION 与旧表数据保留

| 项 | 值 |
|---|---|
| `DB_VERSION` | **16 → 17**（`InboxDatabase.kt:50`） |
| v17 含义 | **结构就绪**（6 表 + 15 索引，全空）。数据迁移归 B1-3，届时升 18 |
| `inbox` / `reminders` / `ledger` / `chat_log` / `embeddings` / `skill` / `source_rule` / `cloud_log` | 不动 |
| `zhuli_entity` / `zhuli_fact` / `zhuli_fact_vec` / `zhuli_agent_task` / `zhuli_agent_step` / `zhuli_vec_queue` / `zhuli_tool_exec` | 不动，行数与内容逐一核对通过 |
| 现有索引 | 不动 |

## 6. 未通过项与偏离说明

### 6.1 一处有意的偏离：D-7 的"停建 `zhuli_fact`"推迟到 B4

方案 §4.7 要求 `onCreate` 不建 `zhuli_fact`。**本批没有照做**，`onCreate` 仍建这张空表。

**理由**：D-7 的两层保证是一体的 —— 结构层（表不存在，fail-loud）+ 代码层（`MemoryRepo` 不再写它）。
B1-1B 还没重写 `MemoryRepo`，此时停建会让新装库的每一次 `ingest` 直接抛
`SQLiteException: no such table: zhuli_fact`。实测确认过：按方案原样实现后
`MemorySqliteTest` **13 例全红**，全是这个异常。

所以本批只完成 D-7 的**上半截**（`createCoreTablesV15` / `createFactTableV15` 拆开、新装与升级两条路径结构一致），
"停建 + 删旧写路径"整体留给 B4（届时只删 `onCreate` 里的一行 + 重写 `MemoryRepo`）。

**这不算违反白名单**（没有多改文件），但**是对方案 §4.7 / 退出条件 #13 的时序调整**，需要记录在案。
退出条件 #13 的验收时点因此从 B1-1B 移到 B4。

### 6.2 未完成（按授权本就不该做）

- `MemoryStore` / `MemoryMigrator`：未创建，一行未写。
- E-15 投影修正：未做（D3 归 B1-3）。
- FTS（`zhuli_memory_fts` 虚拟表 + 5 影子表 + 3 触发器）：未建。它是第 7 张表，需要 `ftsMode` 与
  `SharedPreferences`，属 B1-3。**因此本批的"7 张表"实际是 6 张基表**，验收按 6 表 + 15 索引判。
- B1-2 / B1-3 / C2：未开始。

### 6.3 已知风险

**B1-1B 的产物不可单独发版。** `DB_VERSION` 已到 17，但 `MemoryRepo` 仍读写 `zhuli_fact`；
旧数据（真机的 2 条事实）不会出现在新表里。这是设计上的中间态，必须等 B1-3（迁移）+ B4（投影重写）
才能对外。在此期间真机不要升级到此版本做验收。

## 7. 边界自证

| 项 | 状态 |
|---|---|
| 生产代码改动 | 11 个文件，与白名单逐一对应 |
| `MemoryStore` / `MemoryMigrator` | 不存在 |
| Gradle / Manifest / resources | 零改动 |
| `reports/` | 零改动 |
| 数据库迁移 | 未执行 |
| 真实 v16 库 | 只读打开核对结构（`immutable=1`），sha256 未变 |
| 测试 | 365 例全绿，`@Ignore` 0、`Assume` 未新增 |
| 推送 | **未推送** |
