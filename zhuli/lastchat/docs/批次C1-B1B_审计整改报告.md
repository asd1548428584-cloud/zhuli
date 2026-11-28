# 批次 C1-B1B 审计整改报告

> **性质**：定点整改（R1 / R2 / R3）。**未实施 B1-2 / B1-3 / B4，未改 `MemoryRepo`，未改 `DB_VERSION`，未推送。**
> **整改前 HEAD**：`112082a31ce2439f129b2126aff405b36acac15b`
> **整改后 HEAD**：见本文提交后的 `git log --oneline -1`（整改前基线为 `112082a`）
> **日期**：2026-11-28

---

## 1. 整改前 / 后 HEAD

| 项 | 值 |
|---|---|
| 整改前 HEAD | `112082a31ce2439f129b2126aff405b36acac15b` |
| 生产代码基线 | `dd5704f`（未变） |
| 整改后 HEAD | 本文档提交后产生，`git log --oneline -1` 可查 |
| 工作区 | 整改开始时干净（仅 `?? Temp/`） |

提交关系已核对：`dd5704f`（结构层）→ `2cde2f6`（测试补强）→ `112082a`（复核文档），三者是线性祖先关系，与任务书描述一致，无他人新工作被覆盖。

## 2. 修改文件清单

| # | 文件 | 类型 | 理由 |
|---|---|---|---|
| 1 | `app/src/main/java/com/zhuli/core/InboxDatabase.kt` | 生产·修改 | **R1**：`onUpgrade` 事务保护 |
| 2 | `app/src/test/java/com/zhuli/memory/MemorySchemaTest.kt` | 测试·修改 | **R3**：类注释与 `zhuli_fact` 表述；现有用例全部保留 |
| 3 | `app/src/test/java/com/zhuli/memory/MemorySchemaUpgradeTest.kt` | 测试·**新增** 635 行 | **R1 事务失败测试 + R2 完整 v16 升级验证** |

**新增测试文件的必要性**：完整 v16 夹具需要 34 条 DDL（15 表 + 19 索引，280 余行）。
塞进 `MemorySchemaTest`（已 400+ 行）会到 1000 行，且"结构正确性/幂等"与"升级事务/完整旧库兼容"是两类关注点。
按任务书 §四 第 3 条允许新增"专门的数据库升级测试文件"。

**未改**：`MemoryRepo`、`MemoryStore`（未创建）、`MemoryMigrator`（未创建）、`DB_VERSION`（仍 17）、
Gradle、Manifest、`reports/`、FTS 相关、`createFactTableV15` 的调用（F2 冻结）。

## 3. R1：事务保护修复

### 3.1 修复前（缺陷确认，不是照抄审计）

```kotlin
var began = false
try {
    backupBeforeMigration(oldVersion)
    began = try { db.beginTransaction(); true } catch (t: Throwable) {
        Log.w(TAG, "beginTransaction failed, upgrade runs without transaction", t); false
    }
    upgradeSteps(db, oldVersion, newVersion)   // ← began=false 时仍在无事务状态下执行
    if (began) db.setTransactionSuccessful()
} catch (t: Throwable) { ...; throw t }
finally { if (began) try { db.endTransaction() } ... }
```

审计描述属实：`beginTransaction` 失败被吞掉后，`upgradeSteps` 继续执行。

### 3.2 修复后

```kotlin
backupBeforeMigration(oldVersion)
db.beginTransaction()          // 失败直接抛，不进 try/finally，不会 end 一个没开的事务
try {
    upgradeSteps(db, oldVersion, newVersion)
    db.setTransactionSuccessful()   // 只有全部成功才标记
} catch (t: Throwable) {
    lastMigrationError = "v$oldVersion→v$newVersion：${t.message ?: t.javaClass.simpleName}"
    Log.e(TAG, "迁移失败，已回滚（库仍为 v$oldVersion）", t)
    throw t
} finally {
    try { db.endTransaction() } catch (t: Throwable) { Log.w(TAG, "endTransaction", t) }
}
```

对应任务书 R1 的七条要求：

| # | 要求 | 落实 |
|---|---|---|
| 1 | 开事务失败立即抛出 | `beginTransaction` 移到 `try` 之外，异常直接冒泡 |
| 2 | 禁止无事务执行升级 | 结构上不可能：`upgradeSteps` 只在 `beginTransaction` 之后被调用 |
| 3 | 升级异常触发回滚 | 异常路径不调 `setTransactionSuccessful`，`finally` 里 `endTransaction` 回滚 |
| 4 | 全部成功才 setSuccessful | 唯一调用点在 `upgradeSteps` 之后、无分支 |
| 5 | 结束逻辑不重不漏 | `finally` 只有一处 `endTransaction`；开事务失败时不进入 `finally` |
| 6 | 不自行推进 user_version | 全方法无 `setVersion` / `PRAGMA user_version` |
| 7 | 不改版本边界与顺序 | `upgradeSteps` 一字未改（`if (oldVersion < N)` 序列原样） |

### 3.3 ⚠️ 危害评估：必须说准确（不夸大）

**这个缺陷在真实运行中不会造成"半套结构"。** 原因是第一轮审查报告已指出的一个事实：

> `SQLiteOpenHelper` 调用 `onUpgrade` 时**外层已经开了一个事务**，`onUpgrade` 里的 `beginTransaction()`
> 是**纯嵌套**（不产生 SAVEPOINT），因此 `began` 分支**永远为 true**。

也就是说：原代码那个"失败继续跑"的分支，在经 helper 调用的正常路径上**不可达**。
所以它的危害不是"数据损坏"，而是：

1. **语义错误**：注释承诺"整个升级在一个事务里"，代码却允许无事务路径；
2. **依赖未文档化的实现细节**：把正确性寄托在"helper 会包事务"这个非 API 契约上；
3. **直接调用时真会踩到**：本次 R1 的测试就是直接调 `onUpgrade`（绕开 helper），
   在只读库上 `beginTransaction` 确实失败 —— 该分支可达。

修复仍然必要（防御性 + 语义自洽），但**不应被描述成"修复了一个会造成数据损坏的 bug"**。

## 4. 事务失败测试证据（含能力边界）

新增 2 条，**都不能单独证明"本方法的事务生效"**，原因如下，如实记录。

### 4.1 `事务开启失败时升级不留任何副作用`

- 手法：`SQLiteDatabase.openDatabase(path, null, OPEN_READONLY)` 拿只读连接，
  直接调 `helper.onUpgrade(ro, 16, 17)`。只读库上 `beginTransaction()` 必抛（真实行为，非 mock）。
- 断言：抛异常 + 6 张新表一张不存在 + `inbox`/`zhuli_fact` 仍在。
- **能力边界**：无法区分修复前后。因为在只读库上，即便实现退回"失败继续跑"，
  `upgradeSteps` 里的 `CREATE TABLE` 同样会失败，外部观测仍是"抛异常 + 没有表"。
- 为什么无法区分：Android/Robolectric 无法构造"库可写但 `beginTransaction` 失败"的状态；
  而"开事务失败"的场景（只读 / 连接已关闭）必然连带让升级步骤也写不进去。
- 已尝试过 `lastMigrationError` 作为区分判据（修复后应保持 null、修复前会被赋值），
  但该字段是 `companion object` 里的 `private var`，测试不可访问；改为 `internal` 属于扩大生产改动，未做。

### 4.2 `升级中途 DDL 失败时整体回滚 版本仍为 16 且旧数据完好`

- 失败注入：预先建一张**残缺的** `zhuli_memory_item`（只有 id 列）。
  `CREATE TABLE IF NOT EXISTS` 跳过它，随后的
  `CREATE INDEX idx_mi_slot ON zhuli_memory_item(subject_key, …)` 真实失败。
- **已实测失败点**：异常为 `no such column: subject_key (code 1 SQLITE_ERROR)`，
  说明此前 6 张表的 `CREATE TABLE` 都已执行 —— 注入是有效的。
- 断言：版本仍 16、`source`/`evidence`/`relation`/`revision`/`entity` 一个不剩、
  所有新普通索引不剩、15 张旧表行数不变、`zhuli_fact` 值逐一相等。
- **能力边界（重要）**：**把本方法的 `beginTransaction` 临时去掉后，这条用例仍然通过。**
  原因是 `SQLiteOpenHelper` 的外层事务把残留回滚掉了（§3.3）。所以它守护的是**结果**
  （失败不留半套结构），不是**手段**（事务由谁开）。这个结论是在本轮真机验证中实测到的，
  不是推断：临时移除事务 → 跑该用例 → 仍然 BUILD SUCCESSFUL → 恢复代码。

### 4.3 那"事务生效"靠什么保证

只能靠**代码结构**，无法用本环境的行为测试证明：

- `beginTransaction()` 位于 `try` 之外且无 try/catch 包裹 → 失败必抛出；
- `upgradeSteps` 唯一调用点在 `beginTransaction` 之后 → 无事务路径不存在；
- `setTransactionSuccessful()` 唯一调用点在 `upgradeSteps` 之后、无分支；
- `endTransaction()` 唯一调用点在 `finally`，且开事务失败时不进入 `finally`。

**结论：R1 的修复可验证的是"结果正确"，不可验证的是"过程受事务保护"。没有伪造测试通过。**

## 5. R2：完整 v16 升级夹具

### 5.1 夹具来源

| 项 | 值 |
|---|---|
| 来源库 | `Temp/c01/zhuli_inbox_v16_real.db`（真机导出） |
| 大小 / SHA-256 | 274,432 B / `5936d12efcb1bd99f10aea15fa5d24ecd56d294825156ce630fbbec4b9f75660` |
| `user_version` | 16 |
| 表 / 索引 | 17 张表（含 `android_metadata`、`sqlite_sequence` 两张系统表）、19 个显式索引 |
| 提取方式 | `SELECT type,name,sql FROM sqlite_master WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%' AND name <> 'android_metadata'` |
| 落入测试 | `MemorySchemaUpgradeTest.V16_SCHEMA`，**15 张业务表 + 19 个索引的 DDL 逐字导出**，共 34 条、280 余行 |
| 数据 | **不含任何真实数据**。样本行全部由测试自行插入（8 张表各 1–2 行，内容为构造值） |

### 5.2 验证结果

`完整 v16 库升级到 v17 旧表旧索引与存量数据全部保留`：

| 检查 | 结果 |
|---|---|
| 15 张旧表全部存在 | ✅ |
| 19 个旧索引全部存在 | ✅ |
| 15 张表行数逐一相等（含 7 张空表仍为 0） | ✅ |
| `inbox.text` 逐行相等 | ✅ |
| `zhuli_fact.value` 逐行相等 | ✅ |
| `reminders.title` 逐行相等 | ✅ |
| `ledger.amount` 逐行相等（浮点用 `assertEquals(exp, act, 1e-9)`，不用 `List.equals`） | ✅ |

`完整 v16 库升级后 6 张新表齐全且全空`：

| 检查 | 结果 |
|---|---|
| 6 张 `zhuli_memory_*` 表存在 | ✅ |
| 15 个新索引存在 | ✅ |
| 6 张新表行数**全为 0**（未提前执行 B1-3 迁移） | ✅ |
| 升级后 `inbox` / `zhuli_fact` 仍非空 | ✅ |

### 5.3 保留的既有测试（未删未改语义）

- `onUpgrade 的 17 分支独立建表 不依赖 onOpen 自愈`（绕开 `onOpen`）—— 保留；
- `onOpen 自愈也会建结构 故打开后对比无法证明 onUpgrade 生效`（盲区断言）—— 保留；
- `连续打开三次 表与索引数量不变`（幂等）—— 保留；
- 新装库结构、40 列、唯一索引部分性 —— 保留。

### 5.4 R2 的副产品：v4.2.1 的一处列数笔误已实证

真实 v16 库的 `inbox` 是 **17 列**，而 v4.2.1 §4.8.1 写 21 列。
这与 B1-1A 第一轮报告列出的 7 处列数笔误一致（该报告已记录，此处只是再次实证）。
本轮未改方案文档 —— 它不在允许修改范围内，且属已记录的勘误。

## 6. R3：注释修复

| 位置 | 修复前 | 修复后 |
|---|---|---|
| `MemorySchemaTest` 类注释第 1 条 | "6 表 + 15 索引，且**没有** `zhuli_fact`（D-7）" | "6 表 + 15 索引；`zhuli_fact` 在过渡期**仍会被创建且为空**——原 D-7 的停建已延期到 B4（负责人 2026-11-28 裁定 F2）" |
| 同注释"覆盖三条路径" | 3 条 | 4 条（补"`onUpgrade` 分支独立可证"） |
| 同注释末段 | 只解释 onUpgrade 缺失 | 补"`onOpen` 自愈会盖住它，所以必须绕开 onOpen 验" |
| 同注释末尾 | 无 | 补与 `MemorySchemaUpgradeTest` 的分工说明 |

**`zhuli_fact` 的创建行为未改**（`onCreate` 仍调 `createFactTableV15`）。
注释改写没有把"延期"写成"已批准的新规范"，只写"负责人裁定 F2"这一事实来源。

## 7. 测试实际执行

命令与结果（均为真实执行，非静态检查）：

```
cd zhuli/lastchat
JAVA_HOME="C:/Program Files/Android/Android Studio/jbr" ./gradlew --no-daemon \
  :app:testDevDebugUnitTest -x :app:buildWebUi -x :speech:downloadSherpaOnnxAar
```

| 指标 | 值 |
|---|---|
| 套件 | **44**（整改前 43） |
| tests | **372**（整改前 367） |
| failures / errors / skipped | **0 / 0 / 0** |
| `BUILD` | **SUCCESSFUL** |

分项：

| 组 | 用例数 | 结果 |
|---|---|---|
| 新增 `MemorySchemaUpgradeTest` | **5** | 全绿 |
| `MemorySchemaTest`（含保留的 12 条） | 12 | 全绿 |
| 记忆模块其余（`MemoryTextTest` 18 / `MemoryFactStatusTest` 6 / `MemorySqliteTest` 15 / `MemoryFtsRobolectric*` 等） | — | 全绿 |
| 全仓其余套件 | — | 全绿 |

**原 331 例零退化**：367 → 372 全部为新增，无一条原用例被删或改语义。

## 8. 未解决问题

| # | 问题 | 状态 |
|---|---|---|
| 1 | "事务生效"无法用行为测试证明 | **未解决，已如实记录**（§4.3）。只能靠代码结构保证；`lastMigrationError` 为 private 使替代判据不可行 |
| 2 | 无法构造"可写库 + beginTransaction 失败" | **环境限制**。Android/Robolectric 下该状态不可达；已用只读库近似替代并说明局限 |
| 3 | v4.2.1 §4.8.1 列数笔误（inbox 17 vs 21 等 7 处） | 已被第一轮报告记录；本轮未改（不在修改范围） |
| 4 | 真实库副本未进单测 | 有意为之：含真实短信，不能入库；用逐字导出 DDL 的合成夹具替代，并核对同构 |

## 9. F1 / F2 冻结事项状态

### F1｜FTS 阶段归属 —— **待负责人裁定（本轮未动）**

- 负责人已表态"同意调整：整体移至 B1-3"，并把两条硬约束写进本轮任务书。
- **本报告不宣布该调整已生效**。当前状态：
  - 未新增 FTS 表、未写 `ensureFts`、未改动任何 FTS 相关实现；
  - 现有实现仍是 **6 张基表**，**不得**被解释为"已满足原 7 张表要求"；
  - 交付口径：B1-1B 的结构层完成度 = 6 表 + 15 索引，第 7 张表**缺失且已知**。
- 记录在案的硬约束（供 B1-3 验收时核对）：B1-3 必须完整实现 FTS —— 模式探测、索引、触发器、重建验证，不能只补一张表。

### F2｜`zhuli_fact` 停建延期 —— **待负责人裁定（本轮未动）**

- 负责人已表态"同意延期：新装库暂时保留空表，真正停止创建推迟到 B4"。
- **本报告不宣布该调整已生效**。当前状态：
  - `createFactTableV15(db)` 在 `onCreate` 中的调用**原样保留**；
  - `MemoryRepo` 未改、旧表未删未改名、旧库升级行为未改。
- 记录在案的硬约束：B4 停建前必须证明**所有生产写入路径已迁移**，且**旧数据迁移与查询兼容性均通过验证**。

**两项冻结与 R1/R2/R3 严格分开实施**：R1 只碰 `onUpgrade` 的事务结构，R2/R3 只碰测试文件；
F1/F2 相关代码一行未动。

## 10. 修改范围自查

| 约束 | 状态 |
|---|---|
| 只改 `InboxDatabase.kt` + `MemorySchemaTest.kt` + 新增升级测试文件 | ✅ 正好这 3 个 |
| 未改 `MemoryRepo` | ✅ |
| 未新增 `MemoryStore` / `MemoryMigrator` | ✅（memory 目录仍只有 12 个文件，无这两个） |
| 未实施 B1-3 数据迁移 / E-15 投影修正 | ✅ |
| 未改 Gradle / 无关生产代码 | ✅ |
| 未扩大 11 文件生产白名单 | ✅（生产侧只有 `InboxDatabase.kt` 一个文件变动） |
| 未执行 B1-2 / B1-3 / B4 | ✅ |
| 未改/重写 Git 历史 | ✅（新增提交，无 amend/rebase） |
| 未 push | ✅ |
| `DB_VERSION` | 仍 **17**，未改 |
| 数据库迁移 | 未执行（仅测试内的内存库升级） |
| 真实 v16 库 | 只读打开核对 schema（`immutable=1`），SHA-256 未变 |

## 11. 自证命令

```
git diff --stat 112082a -- zhuli/lastchat/app
# 应只有 3 个文件（1 生产 + 2 测试）

grep -rn "MemoryStore\|MemoryMigrator" zhuli/lastchat/app/src/main
# 应无结果

grep -n "DB_VERSION = " zhuli/lastchat/app/src/main/java/com/zhuli/core/InboxDatabase.kt
# 应为 17
```

---

**本报告不代表 B1-1B 最终验收通过，也不授权进入 B1-2 / B1-3 / B4。等待负责人独立复核。**
