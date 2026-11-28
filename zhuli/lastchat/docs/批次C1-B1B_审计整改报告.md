# 批次 C1-B1B 审计整改报告

> **性质**：定点整改（R1 / R2 / R3）+ 收尾（R4 / R5 / R6）。**未实施 B1-2 / B1-3 / B4，未改 `MemoryRepo`，未改 `DB_VERSION`。**
> **整改前 HEAD**：`112082a31ce2439f129b2126aff405b36acac15b`
> **整改后 HEAD**：`83eeb13`（代码/测试）+ `4051078`（本报告）+ 本轮收尾提交（见 §12.1）
> **日期**：2026-11-28

---

## 1. 整改前 / 后 HEAD

| 项 | 值 |
|---|---|
| 整改前 HEAD | `112082a31ce2439f129b2126aff405b36acac15b` |
| 生产代码基线 | `dd5704f`（未变） |
| **生产代码整改提交** | **`83eeb135822c7b7019352ffb9b0fdf3fb8c1e392`** |
| **整改报告提交** | **`4051078eb8e988aacd7a42125e9261e67555c35d`** |
| **本轮收尾（R4/R5/R6）提交** | 本轮结束时产生，见 §12.1 |
| 整改期间 HEAD | `4051078` → 收尾后见 §12.1 |
| 远端 `master`（已核实） | 整改提交已推送，`83eeb13` / `4051078` 与本地 **SHA 完全相同** |
| 工作区 | 干净（仅 `?? Temp/`） |

提交关系已核对：`dd5704f`（结构层）→ `2cde2f6`（测试补强）→ `112082a`（复核文档）→ `83eeb13`（整改代码/测试）→ `4051078`（整改报告），五者是**线性祖先关系**，无 merge、无 amend、无 rebase，无他人新工作被覆盖。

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

> 注：本节是 **R1–R3 整改轮结束时的快照**（44 套件 / 372 例）。
> 收尾轮 R6 又新增 1 条列结构对照用例，**当前为 44 套件 / 373 例**，见 §12.4。

## 8. 未解决问题

| # | 问题 | 状态 |
|---|---|---|
| 1 | "事务生效"无法用行为测试证明 | **未解决，已如实记录**（§4.3）。只能靠代码结构保证；`lastMigrationError` 为 private 使替代判据不可行 |
| 2 | 无法构造"可写库 + beginTransaction 失败" | **环境限制**。Android/Robolectric 下该状态不可达；已用只读库近似替代并说明局限 |
| 3 | v4.2.1 §4.8.1 列数笔误（inbox 17 vs 21 等 7 处） | 已被第一轮报告记录；本轮未改（不在修改范围） |
| 4 | 真实库副本未进单测 | 有意为之：含真实短信，不能入库；用逐字导出 DDL 的合成夹具替代，并核对同构 |

## 9. F1 / F2 审批状态

> 2026-11-28 修正（R4）：本节原写"待负责人裁定"，与事实不符。负责人**已明确批准**两项调整。
> 现状是"**已批准，尚未实施**"——批准的是阶段边界，不是"现在已经做完"。

### F1｜FTS 阶段归属 —— **已批准调整，尚未实施，等 B1-3**

**负责人裁定**：同意将 FTS 整体移至 B1-3；B1-1B 不再承担 FTS 实现。

| 项 | 现状（当轮实测） |
|---|---|
| 阶段边界 | **已批准**：FTS 归 B1-3 |
| 是否实施 | **未实施**：未建 `zhuli_memory_fts`、未写 `ensureFts`、未新增任何触发器、未改动任何 FTS 相关实现 |
| B1-1B 结构完成度 | **6 张基表 + 15 个索引**；第 7 张表**缺失且已知** |
| 能否宣称"已满足原 7 张表要求" | **不能**。原授权写 7 张，现在交付 6 张，差额就是 FTS，须在 B1-3 补齐 |

**B1-3 的硬性验收要求（负责人指定，逐条核对用）**：

1. **FTS 模式探测** —— `FtsProbe` 三档结论（`TRIGGER` / `APP_SYNC` / `NONE`），缓存六道门逐条可验；
2. **FTS 索引结构** —— `zhuli_memory_fts` 虚拟表 + 影子表，列与源表映射正确；
3. **必要的触发器及同步机制** —— 3 个触发器的名称、挂载表、事件类型、定义归一化后全等；`APP_SYNC` 档不漏写；
4. **索引重建验证** —— `FtsRebuild` 全量重建 + V1–V5 内容校验，`COUNT(fts) == COUNT(item WHERE status<>'DELETED')`；
5. **FTS 不可用时的降级行为与验证** —— `NONE` 档走 `LIKE`，且 `sensitive` / `scope` / `status` / 生效区间四个约束不丢；`LIKE` 通配符已转义。

**不能只创建一张 FTS 表就宣布完成。** 以上五条缺一条即视为 B1-3 未完成。

### F2｜`zhuli_fact` 停建延期 —— **已批准延期，尚未实施停建，兼容逻辑继续保留**

**负责人裁定**：新装库暂时保留空 `zhuli_fact`；真正停止创建推迟到 B4；当前不修改
`createFactTableV15`，不修改 `MemoryRepo`。

| 项 | 现状（当轮实测） |
|---|---|
| 阶段边界 | **已批准**：停建推迟到 B4 |
| 是否实施停建 | **未实施**：`onCreate` 仍调 `createFactTableV15(db)`，新装库仍建这张空表 |
| `MemoryRepo` | **未动**：仍读写 `zhuli_fact`（写 6 处 / 读 4 处） |
| 旧表 | **未删、未改名**；旧库升级行为未改 |
| 能否解读为"现在可以删旧表" | **绝对不能**。批准的是"延期停建"，不是"允许提前删除" |

**B4 停建的硬性条件（负责人指定，逐条核对用）**：

1. **所有生产写入路径已迁移** —— `MemoryRepo` 的 `insert` / `reinforce` / `supersede` / `deleteFact` / `confirmFact` / `resolveConflict` 全部改走 `MemoryStore`；
2. **旧数据迁移经过验证** —— `MemoryMigrator` 迁移完成，账本闭合、不变量全 0、`integrity_check=ok`；
3. **旧数据查询兼容性经过验证** —— `MemoryRepo` 的读路径（`activeOf` / `active` / `activeCount` / `history` / `byId` / `unconfirmed` / `search`）改读新表且结果与旧表一致；
4. **不再有生产代码依赖旧表写入** —— `grep -rn "TABLE_FACT" app/src/main` 只剩 `InboxDatabase.createFactTableV15` 与 `MemoryMigrator`；
5. **完成相关回归测试** —— 尤其 `MemorySqliteTest` 的 15 例（它们原本全部读写 `zhuli_fact`）必须仍绿，这是"投影层有效"的最强证据。

**F1 / F2 与 R1–R6 严格分开**：R1 只碰 `onUpgrade` 的事务结构，R2 / R3 / R6 只碰测试文件，R4 / R5 只碰本报告。
F1 / F2 相关生产代码**一行未动**。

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
| 推送状态 | **已推送**：`83eeb13` / `4051078` 已在远端 `master`，且与本地 **SHA 完全相同**（见 §12.2） |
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

## 12. 收尾轮记录（R4 / R5 / R6）

### 12.1 本轮 HEAD

| 项 | 值 |
|---|---|
| 本轮开始 HEAD | `4051078eb8e988aacd7a42125e9261e67555c35d` |
| 本轮开始工作区 | 干净（仅 `?? Temp/`） |
| 远端 `master`（开始时实测） | `4051078eb8e988aacd7a42125e9261e67555c35d`，本地追踪引用一致 |
| 本轮结束 HEAD | **`826396fb8dd6fa5babc3b98ec98a3db433357ba8`**（`docs(c1b): B1-1B 整改收尾 R4/R5/R6`） |
| 本轮是否改动生产代码 | **否**（详见 §12.7） |

### 12.2 Git 提交与推送状态（R5 核实结果）

以下为**实测**，不是照抄任务书：

| 提交 | 完整 SHA | 说明 | 本地 | 远端 |
|---|---|---|---|---|
| 生产代码整改 | `83eeb135822c7b7019352ffb9b0fdf3fb8c1e392` | R1 事务保护 + R2 完整 v16 夹具 + R3 注释（3 文件） | ✅ | ✅ **SHA 相同** |
| 整改报告 | `4051078eb8e988aacd7a42125e9261e67555c35d` | 本文件 | ✅ | ✅ **SHA 相同** |

- **祖先关系**：`4051078` 的父是 `83eeb13`，`83eeb13` 的父是 `112082a`，线性、无 merge / amend / rebase；
- **推送方式**：`git push` 当时连试 4 次全失败（`SSL_read: unexpected eof`），`git fetch` 同样 4 次失败；
  改用 Git Data API **逐字节复刻**两个提交（blob 用 `git cat-file blob` 的字节而非工作区文件，
  tree 以父提交 tree 为 base，commit 沿用原文 author/committer + 带偏移时间戳），
  结果 **tree 与 commit SHA 均与本地完全一致**，因此本地无需 reset / rebase，无历史改写；
- **本报告上一版写的"未推送"已失效**，本版已更正（§ 首部注释与 §10 表）。
- 当前 `master` 提交总数：远端 29（本轮结束前）。

### 12.3 本轮修改文件

| # | 文件 | 改动 |
|---|---|---|
| 1 | `app/src/test/java/com/zhuli/memory/MemorySchemaUpgradeTest.kt` | **R6**：新增 1 条列结构对照测试 + `ColumnInfo` 数据类 + `columnsOf()` 工具。既有 5 条测试**一字未改** |
| 2 | `docs/批次C1-B1B_审计整改报告.md` | **R4** 修正 F1/F2 审批状态；**R5** 修正 Git/推送状态；**§12** 收尾记录 |

**未新增测试辅助文件**（任务书允许但未必要）：`ColumnInfo` 只有 30 行，放在同一文件内即可，单独建文件反而增加维护点。

### 12.4 R6：v16 旧表列结构对照

**方法**（`升级前后 15 张旧表的列结构逐一不变`，2026-11-28 修正为**直接调 `onUpgrade`**）：

```
buildFullV16Db()                                  // 真实 v16 DDL 建库，version=16
raw = openOrCreateDatabase(...)                   // 普通可写连接，不经 helper → 不触发任何回调
before = 15 张表 × PRAGMA table_info               // 升级前快照（cid/name/type/notnull/dflt_value/pk）
assert 前置 user_version == 16
InboxDatabase(ctx).onUpgrade(raw, 16, 17)         // 只调 onUpgrade，不经 helper 打开
after = 15 张表 × PRAGMA table_info                // 在同一个连接上重读
逐表比列数 → 逐列比 6 个字段，失败信息带表名+列序号+前后值
assert onUpgrade 后 user_version 仍为 16           // 版本推进是 helper 的职责
raw.close()
```

**为什么必须绕开 `onOpen`（本项修正的原因）**：`onOpen` 里的 `ensureColumns` 会给旧表自动补列。
若用 `InboxDatabase(ctx).readableDatabase` 打开，"升级时漏建了某列"这个缺陷会被 `ensureColumns`
悄悄补上，测出来反而是"结构一致"——**等于用结论证明结论**。
现在全程不进入 helper 的生命周期，看到的只有 `onUpgrade` 自己做的事。

**附属断言的作用**：`onUpgrade` 跑完后 `user_version` 仍是 16，既证明版本推进归 helper，
也反向确认"上面读到的结构确实来自 `onUpgrade`"，而不是某个 helper 回调顺手补的。

**保留的对照关系**：完整 helper 升级流程（`完整 v16 库升级到 v17 …` 两条）**原样保留**，
它们验的是"真实用户升级路径"（`onUpgrade` + `onOpen` 都参与）；本条验的是"`onUpgrade` 单独的效果"。
两条互补，不互相替代。

**为什么单独一条而不并进现有用例**：行数与索引只能证明"数据还在、索引还在"，证明不了"列没被改过"。
例如给 `inbox` 加了一列又忘了给默认值，行数照样对得上，结构已经漂移。

**覆盖的 15 张旧表**（一张不漏）：
`inbox`、`chat_log`、`reminders`、`ledger`、`cloud_log`、`skills`、`embeddings`、`source_rule`、
`zhuli_entity`、`zhuli_fact`、`zhuli_fact_vec`、`zhuli_agent_task`、`zhuli_agent_step`、
`zhuli_vec_queue`、`zhuli_tool_exec`。

**结果**：15 张表全部列数相等、逐列 6 字段完全一致，**通过**。新建的 6 张 `zhuli_memory_*` 不在对照范围。

### 12.5 测试执行（真实命令与结果）

```
cd zhuli/lastchat
JAVA_HOME="C:/Program Files/Android/Android Studio/jbr" ./gradlew --no-daemon \
  :app:testDevDebugUnitTest -x :app:buildWebUi -x :speech:downloadSherpaOnnxAar
```

| 指标 | 值 |
|---|---|
| 套件 | **44** |
| tests | **373**（R1–R3 轮 372 + R6 新增 1） |
| failures / errors / skipped | **0 / 0 / 0** |
| `BUILD` | **SUCCESSFUL** |
| `MemorySchemaUpgradeTest` 用例数 | **6**（R2 两条 + R6 一条 + R1 三条） |
| 原 331 例 | **零退化**，无一条被删或改语义 |

### 12.6 未解决问题与本轮限制

| # | 项 | 说明 |
|---|---|---|
| 1 | 列结构对照只证明"本次升级不改列" | 不能证明"未来任何升级都不会改列"；那需要每次升级都跑这条 |
| 2 | `dflt_value` 的字符串格式依赖 SQLite 版本 | 同一库前后读取格式稳定，但跨 SQLite 版本可能不同；本测试是"同库前后比"，不受影响 |
| 3 | "事务生效"仍无法用行为测试证明 | 见 §4.3，未变化。只能靠代码结构保证 |
| 4 | 真实 v16 库副本仍未进单测 | 含真实短信，不能入库；用逐字导出 DDL 的合成夹具替代 |
| 5 | 本报告 §7 的数字是 R1–R3 轮快照（372） | 当前为 373，已在 §7 加注、§12.5 给出现值 |

### 12.7 生产代码变化：无

```
git diff --stat 4051078 -- zhuli/lastchat/app/src/main
# 空
```

本轮只改 1 个测试文件 + 1 个文档。`InboxDatabase.kt` / `MemoryRepo` / `DB_VERSION`（仍 17）/
`createFactTableV15` / FTS 相关 / Gradle / Manifest 全部未动。

---

## 13. R6 测试路径修正（最终定点修正）

### 13.1 改了什么

| 项 | 修正前 | 修正后 |
|---|---|---|
| 打开方式 | `InboxDatabase(ctx).readableDatabase` | `ctx.openOrCreateDatabase(...)` 普通可写连接 |
| 生命周期 | 触发 `onUpgrade` **和** `onOpen` | **只调 `onUpgrade(raw, 16, 17)`**，全程不进入 helper 生命周期 |
| `ensureColumns` | 可能自动补列，把漂移掩盖成"一致" | 不参与本测试 |
| 版本断言 | 无 | 新增：`onUpgrade` 后 `user_version` **仍为 16** |

**原因**：原实现走 helper 打开，`onUpgrade` 与 `onOpen` 都会跑。虽然"列被改/列被补"都能测出来，
但**无法区分是 `onUpgrade` 改的还是 `onOpen` 补的** —— 而任务要求的是"只看 `onUpgrade` 做了什么"。
本轮按此修正。

### 13.2 保留的测试

`MemorySchemaUpgradeTest.kt` 当前共有 **6 条** `@Test`，与源码逐一对应如下（本轮已按源码重新核对）：

| # | 方法名 | 验的是什么 |
|---|---|---|
| 1 | `完整 v16 库升级到 v17 旧表旧索引与存量数据全部保留` | 15 表 / 19 索引 / 行数 / 关键列取值 |
| 2 | `完整 v16 库升级后 6 张新表齐全且全空` | 6 表 + 15 索引存在，且新表 0 行（未提前迁移） |
| 3 | `升级前后 15 张旧表的列结构逐一不变` | `PRAGMA table_info` 六字段逐列对照（**R6**） |
| 4 | `事务开启失败时升级不留任何副作用` | 只读库上 `onUpgrade` 必抛、不留新表 |
| 5 | `升级中途 DDL 失败时整体回滚 版本仍为 16 且旧数据完好` | 残缺表触发建索引失败 → 回滚 |
| 6 | `升级成功后版本由 helper 正常推进到 17` | 版本由 `SQLiteOpenHelper` 推进，关再开仍 17 |

**另注**：`onUpgrade 的 17 分支独立建表 不依赖 onOpen 自愈`、`onOpen 自愈也会建结构 故打开后对比无法证明 onUpgrade 生效`
这两条**不在本文件**，它们在 `MemorySchemaTest.kt`（该文件共 10 条）。上一版本报告把它们混进了本清单，
且漏掉了第 3、6 条 —— 本轮已修正。

**六条断言语义均未改动**，本轮只改本报告。

### 13.3 测试结果

```
JAVA_HOME="C:/Program Files/Android/Android Studio/jbr" ./gradlew --no-daemon \
  :app:testDevDebugUnitTest -x :app:buildWebUi -x :speech:downloadSherpaOnnxAar
```

**44 套件 / 373 例 / 0 失败 / 0 错误 / 0 跳过 / BUILD SUCCESSFUL**；
`MemorySchemaUpgradeTest` 仍 6 条。

### 13.4 本轮 HEAD 与范围

| 项 | 值 |
|---|---|
| 本轮（R6 路径修正）开始 HEAD | `826396fb8dd6fa5babc3b98ec98a3db433357ba8` |
| 本轮（R6 路径修正）结束 HEAD | **`39e125b9f4346214b28398631c6bf9ac31abcc1b`**（`fix(test): R6 列结构对照改为直接调 onUpgrade，绕开 onOpen`） |
| 修改文件 | **2 个**：`MemorySchemaUpgradeTest.kt`、本报告 |
| 生产代码变化 | **无**（`git diff 826396f -- app/src/main` 为空） |
| `DB_VERSION` | 仍 **17** |

> 该结束 SHA 是 R6 修正轮**已存在**的提交，不是自引用：本报告的这一节写在其后一次文档提交里，
> 因此可以如实记录它。两轮的关系是 `826396f` → `39e125b` → 本轮文档提交。

---

## 14. 报告一致性修正（最终文档定点修正）

### 14.1 改了什么

本轮**只改本报告一个文件**，不碰任何测试与生产代码。

| 章节 | 修正内容 |
|---|---|
| §13.2 | 原清单把 `MemorySchemaTest` 的两条（`onUpgrade 的 17 分支独立建表…`、`onOpen 自愈也会建结构…`）误列为本文件的测试，同时**漏掉** `升级前后 15 张旧表的列结构逐一不变`（R6）与 `升级成功后版本由 helper 正常推进到 17`。现按源码 `@Test` 重新逐一核对并重列 |
| §13.4 | 结束 HEAD 由"`git log` 可查"改为明确写出 `39e125b9f…`，并注明它是**已存在**的提交、不构成自引用 |
| §13.2 附注 | 明确标出那两条所属文件是 `MemorySchemaTest.kt`（10 条），避免下次再混 |

### 14.2 六条测试与源码的对应（核对方式）

```
grep -n "fun `" app/src/test/java/com/zhuli/memory/MemorySchemaUpgradeTest.kt
```

输出恰好 6 条，与 §13.2 表格**逐字一致**（第 76 / 113 / 152 / 216 / 264 / 314 行）。
`MemorySchemaTest.kt` 另有 10 条，**不并入本清单**。

### 14.3 本轮 HEAD

| 项 | 值 |
|---|---|
| 本轮开始 HEAD | `39e125b9f4346214b28398631c6bf9ac31abcc1b`（开工前已核对：本地、`origin/master`、远端三方一致） |
| 本轮结束 HEAD | **由本轮新建的 Git 提交确定** |
| 为什么不写具体 SHA | 提交内容**无法自引用自身 SHA**。本轮结束提交的完整 SHA 由交付记录提供，并以推送后远端 `master` 的实际核对结果为准 —— 不写占位符，也不推算 |
| 修改文件 | **1 个**：本报告 |
| 生产代码 / 测试代码变化 | **无** |
| `DB_VERSION` | 仍 **17** |

### 14.4 一致性核对结果

| 检查项 | 结果 |
|---|---|
| §12.5 与 §13.3 的测试数字 | 均为 **44 套件 / 373 例 / 0 失败 / 0 错误 / 0 跳过** —— 一致 |
| §13.2 与源码 | 6 条逐字对应 —— 一致（本轮修正后） |
| §13.4 修改文件数 | **2 个**（R6 修正轮：测试 + 报告）—— 准确 |
| 生产代码零改动 | 仍成立（`git diff 39e125b -- app/src/main` 为空） |
| F1 / F2 阶段边界 | **未改动**：FTS 仍归 B1-3（已批准、未实施）；`zhuli_fact` 停建仍延期 B4（已批准、未实施） |

### 14.5 本轮是否重新运行测试

**没有。** 本轮只改文档，未触碰任何 `.kt` 文件，因此不存在"需要重跑"的变更。
§12.5 / §13.3 的 44 套件 / 373 例是 **`39e125b` 那次提交时的真实执行结果**，
不是本轮实测，也不冒充本轮实测。若需复核，命令为：

```
JAVA_HOME="C:/Program Files/Android/Android Studio/jbr" ./gradlew --no-daemon \
  :app:testDevDebugUnitTest -x :app:buildWebUi -x :speech:downloadSherpaOnnxAar
```

---

**本报告不代表 B1-1B 最终验收通过，也不授权进入 B1-2 / B1-3 / B4。等待负责人独立复核。**
