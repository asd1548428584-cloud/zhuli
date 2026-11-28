# 批次 C1-B1B 开工方案（B1-1B 结构层）

> ⚠️ **重建说明**：本文件原版写于 2026-11-28 21:30–21:57，含 §5.3 升级路径核对六问，
> 是 D1 批准的依据。21:57 该路径被"正式开工授权"任务书内容覆盖（已另存为
> `批次C1-B1B_开工授权.md`），且 22:07 提交时误将覆盖版一起提交，**原版文本已丢失**。
> 本文件按原结构与结论重建，措辞可能与原版有差异；**结论与数字均已与 `dd5704f` 的实际代码核对一致**。
>
> **状态**：D1 已批准（2026-11-28），B1-1B 已实施完毕（`dd5704f`），本文档转为存档与验收依据。
> **基线**：`master` @ `dd5704f`；`DB_VERSION = 17`

---

## 0. 结论

B1-1B 技术无阻断，范围锁定 11 个文件。开工前需定三条：D2（`sourceType` 用 `String`）、
D3（E-15 归 B1-3）、D4（版本拆 17/18）。三条均已获批准并落地。

## 1. 状态确认（实测）

| 项 | 值 |
|---|---|
| 生产代码基线（开工前） | `master` @ `9d887fe` |
| `DB_VERSION`（开工前 → 现在） | 16 → **17** |
| `MemorySchema` / `MemoryItem` / `MemoryText` / `MemoryStore` / `MemoryMigrator` / `MemoryGuard` | 开工前**全部不存在** |
| `zhuli_memory_item` 源码引用 | 开工前 **0** 次 |
| 旧 `SourceType` | **4 值枚举**（`MemoryTypes.kt`） |
| B1-1A 最终裁定 | 第三轮 PASS（有条件），B-1/B-2/B-3/B-4 全部闭合 |
| B1-1B / B1-2 / B1-3 | 开工前均未开工 |

## 2. 阻塞项与闭合

| # | 项 | 状态 |
|---|---|---|
| B-1 `ensureAll` 只建 FTS | ✅ 闭合（拆 `ensureStructure` / `ensureUniqueIndexes` / `ensureFts`） |
| B-2 `ref_table` 取错 | ✅ 闭合（载体决定 `'inbox'`；属 B1-3） |
| B-3 `invalidated_at` 边界 | ✅ 闭合（按状态分支；属 B1-3） |
| B-4 12 值词表 | ✅ 闭合（7 步优先级；语义已写入 C0.2 §2.3.1） |
| U-1 投影回落 | ⚠️ 规则已定、落地归 B1-3（E-15） |
| U-2 `CHAT_MESSAGE` 未定义 | ✅ 闭合（C0.2 §2.3.1） |
| U-5 载体分支零覆盖 | ⚠️ 阻断 B1-3 验收，不阻断编码 |
| U-6 `reinforce()` 覆盖来源 | ⚠️ 属 B4 禁止项 |

## 3. U-2 闭合内容（按真实写入路径）

| 概念 | 判定条件 |
|---|---|
| `CHAT_MESSAGE` | 旧 `USER` + `source_id > 0` + 该 `inbox` 行 `source='chat'`（`ZhuliAgentTools.kt:151-169` 先 insert 再传 id） |
| `USER_MESSAGE` | 旧 `USER` + `source_id = 0`，无载体 |
| `USER_CONFIRMATION` | 旧 `USER` + `source_id = 0` + `source_text` 以「用户纠正：」开头（`MemoryRepo.kt:110-112`，`confidence=1.0`） |

三者区别在**有无载体**与**是否纠正动作**，不在"谁说的"。对引用规则的影响：
`CHAT_MESSAGE` 的 `independent_key = CHAT_MESSAGE|inbox|<sid>`（按载体去重），
`USER_MESSAGE` / `USER_CONFIRMATION` 为 `…|-|<content_hash>`（按内容去重）。

## 4. 三条开工前裁定（均已批准）

| # | 裁定 | 原因 |
|---|---|---|
| **D2** | `MemorySource.sourceType` 用 **`String`**，不复用旧 4 值枚举 | 复用则 B1-3 写 12 值会编译失败或被迫 `toString()` 绕过 |
| **D3** | E-15（投影按 `confidence_basis` 反解）归 **B1-3** | 方案 §8.5.1 白名单 11 文件**不含 `MemoryRepo.kt`**；且 E-15 只在库里有 12 值后发作 |
| **D4** | 版本拆 **17（结构就绪）/ 18（数据就绪）** | 一批一版本，否则 `onUpgrade` 无法表达中间态 |

## 5. 实施范围（11 个文件）

| 类别 | 数量 | 文件 |
|---|---|---|
| 生产新增 | 4 | `MemoryItem.kt` / `MemoryText.kt` / `MemorySchema.kt` / `MemoryGuard.kt` |
| 生产修改 | 3 | `MemoryTypes.kt`（`FactStatus` 扩展）/ `MemoryRanker.kt`（`conflicts`）/ `InboxDatabase.kt`（版本 + 拆分 + 接线） |
| 测试新增 | 3 | `MemoryTextTest` / `MemorySchemaTest` / `MemoryFactStatusTest` |
| 测试修改 | 1 | `MemorySqliteTest`（版本断言 + v17 断言） |

**不得出现**：`MemoryStore.kt`（B4）、`MemoryMigrator.kt`（B1-3）。

### 5.1 八个步骤

1. `MemoryTypes.kt`：`FactStatus` → 6 业务值 + `UNKNOWN`，`of()` 兜底改 `UNKNOWN`，加 `isCurrent`/`isActionable`
2. `MemoryRanker.kt`：`conflicts` 按 `isActionable` 配对
3. `MemoryItem.kt`：枚举 + 数据类 + 3 个 sealed 结果类型（13 变体）
4. `MemoryText.kt`：6 个纯函数 + `LB_SQL`/`UB_SQL`/`MS_PER_DAY`
5. `MemorySchema.kt`：**6 段基表 DDL** + 12 普通索引 + 3 唯一索引 + `ensureStructure`/`ensureUniqueIndexes`/`tableExists`。**FTS 不在本批**（见 §5.2）
6. `MemoryGuard.kt`：`check`/`classify`/`classifyForMigration`/`excerpt`
7. `InboxDatabase.kt`：`DB_VERSION=17`、D-7 拆分、`onCreate` 与 `onUpgrade(16→17)` 双路接线（见 §5.3）
8. 验证：`MemorySchemaTest`（含 v16→v17 与 onUpgrade 独立证明）+ 全量回归

### 5.2 FTS 为什么不在 B1-1B（归属裁定）

**归属：B1-3，不是 B1-1B，也不是 B1-2。** 三条理由：

1. **依赖 `ftsMode`** —— 第 7 张表 `zhuli_memory_fts` 的建法与"要不要建"取决于三档探测结果
   （`TRIGGER` / `APP_SYNC` / `NONE`），探测由 `FtsProbe` 完成，而 `FtsProbe` 要读
   `SharedPreferences` 缓存（六道门）。**`onOpen` 只有 `db` 没有 `prefs`** —— 这正是第三轮 B-1
   把 `ensureAll` 拆成三个函数的原因：`ensureFts` 吃不下 `onOpen` 的入参。
2. **依赖触发器与重建** —— FTS 不是一张孤立的表，它带 3 个触发器 + `FtsRebuild` + `FtsIntegrity`，
   方案 §9.3 把它们整体排在 B1-3。
3. **B1-2 是"运行时探测与同步"，B1-1B 是"结构"。** 把建表放进 B1-2 会让 B1-2 同时承担
   DDL 与探测，而 B1-2 的前置是结构已就绪。

**因此本批的"7 张表"实际是 6 张基表 + 15 个索引**。原方案把 FTS 算进 B1-1B 的"7 段 DDL"，
是把"结构定义"与"结构创建"混为一谈了 —— DDL 常量可以提前写，但**创建动作**必须等 `ftsMode`。
本次只做创建，不写 FTS 常量，避免留下"有定义没人调"的死代码。

**最小修订**：把方案 §9.1 步 5 的"7 段 DDL + `ensureFts`"改为"6 段基表 DDL + 两个 ensure；
第 7 段与 `ensureFts` 归 B1-3"。验收判据按 6 表 + 15 索引判，FTS 的表数在 B1-3 单独验收。

### 5.3 升级路径（D1 的核对前提）

**结论：按方案原样（只改 `DB_VERSION` + `onCreate`）会坏，且是静默地坏。**

实测链路：`onUpgrade(db, 16, 17)` → `backupBeforeMigration(16)` → `beginTransaction` →
`upgradeSteps(16, 17)`（**原最后一个分支是 `oldVersion < 16`，16→17 无分支命中**）→
`setTransactionSuccessful` → helper `setVersion(17)`。

结果：`user_version` 变 17，7 张表一张没有；且 B1-3 的迁移挂在 `onUpgrade` 上，
那时 `oldVersion == 17` 不再小于 17，**永不触发**。全程零报错。

六问：

| 问题 | 回答 |
|---|---|
| v16→v17 走哪个回调 | `onUpgrade(db,16,17)` → 备份 → 单事务 → `upgradeSteps` → `setVersion(17)`；必须补 `if (oldVersion < 17)` |
| 不跑 Migrator 怎么建表 | `ensureStructure` + `ensureUniqueIndexes`，全 `CREATE ... IF NOT EXISTS`：纯增量、幂等、包在现有事务里，失败整体回滚 |
| 旧表/数据/索引 | 全部不动；`zhuli_fact` 不删不改名（改名/迁移是 B1-3） |
| 中途异常/重复打开 | 事务回滚版本留 16，下次重试；`IF NOT EXISTS` 防重复；已在 17 的库走 `onOpen` 兜底 |
| 真实 v16→v17 测试 | `MemorySchemaTest` 三条 + 一条**绕开 `onOpen`** 的独立证明（见 §6） |
| 新装 / 升级两条路径 | `onCreate` vs `onUpgrade(16,17)`，新表结构一致；差异只有 `zhuli_fact`（见交付报告 §6.1） |

**白名单未扩**：两处接线都在 `InboxDatabase.kt`，测试在 `MemorySchemaTest.kt`。

## 6. 验收判据

1. 新装库：**6 张基表 + 15 个显式索引 + 4 个自动索引**，`user_version=17`；`zhuli_fact` 过渡期保留且为空（B4 停建）；`zhuli_fact_v1` 不存在。**第 7 张表 `zhuli_memory_fts` 属 B1-3，不在本批判定**。
2. **v16→v17 升级库**：同样 6 表 + 15 索引，`zhuli_fact` 保留、数据逐一相等，旧表行数不变。
3. **`onUpgrade` 分支独立可证**：绕开 `onOpen` 直接调 `onUpgrade(16,17)`，表必须出现，且 `user_version` 仍为 16（版本推进由 helper 负责）。
4. 重复 `onOpen` 三次，对象数不变。
5. `MemoryTextTest` 五类样本全绿；`FactStatus` 七值解析全对。
6. `git diff` 只含上述 11 个文件。
7. 既有 331 例不退化。

## 7. B1-3 为什么仍然锁定

技术方案已闭合（7 步优先级、12 值表、14 组合、13 组键样例、伪代码、真实库最小断言）。
锁定的是授权与依赖：

| # | 缺什么 | 性质 |
|---|---|---|
| 1 | B1-1B 完成 | 技术依赖（`MemoryMigrator` 要用新文件）— **现已完成** |
| 2 | E-13 / E-16 / E-18 的正式确认 | 程序 |
| 3 | E-15 与迁移同批落地的排期 | 已定归 B1-3（D3） |
| 4 | 正式批准本身 | 程序 |
| 5 | U-5 的合成夹具（14 组合） | 验收依赖 |

**目标版本**：B1-3 落地时 17 → **18**，迁移挂 `if (oldVersion < 18)`。

## 8. 决定项状态

| # | 决定 | 状态 |
|---|---|---|
| D1 | B1-1B 批准开工 | ✅ **已批准**（2026-11-28），已实施 `dd5704f` |
| D2 | `sourceType` 用 `String` | ✅ 已批准 |
| D3 | E-15 归 B1-3 | ✅ 已批准 |
| D4 | 版本 17/18 拆分 | ✅ 已批准 |

## 9. 边界

未修改 `MemoryStore` / `MemoryMigrator`；未执行数据库迁移；未改 Gradle / reports；
未提前实施 B1-2 / B1-3 / B4。
