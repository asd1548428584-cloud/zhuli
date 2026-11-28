# 批次 C1-B1B 交付复核报告

> **性质**：复核 + 必要修正。**未改生产代码、未改 `DB_VERSION`、未实施 B1-2/B1-3/B4、未推送。**
> **基线**：代码 `dd5704f` / 文档 `6070d6c`
> **日期**：2026-11-28 22:2x
> **本轮只做三件事**：FTS 归属、D-7 延期核实、升级测试证明力。其余已通过项未重做。

---

## 0. 先说一件事：开工方案原版丢失（事故）

`zhuli/lastchat/docs/批次C1-B1B_开工方案.md` 在 **21:57** 被"正式开工授权"任务书内容覆盖，
而我在 **22:07** 提交文档时把被覆盖的版本一起提交了 —— **原版（含 §5.3 升级路径六问）没有进过任何提交，文本已丢失**。

| 项 | 事实 |
|---|---|
| 原版大小 | 约 20 KB（21:30–21:57 写成） |
| 覆盖后 | 2,150 B（授权书正文） |
| Git 中 | `6070d6c:…开工方案.md` = **被覆盖版 2,150 B**，不是原版 |
| 处理 | ① 授权书内容另存 `批次C1-B1B_开工授权.md`（不改一字）；② 开工方案按原结构**重建**（结论与数字已与 `dd5704f` 代码逐一核对） |

**影响**：D1 批准的"依据文件"现在是一份重建稿。结论无误，但**措辞与原始版本有差异**，若日后有争议，以本轮重建版 + 交付报告为准。

**根因**：该文件当时是未跟踪状态（`??`），既没进版本库也没有副本，覆盖即不可恢复。以后**任何待批的设计文档在写成后立刻 commit**，不要等批准。

---

## 1. FTS 阶段归属

### 1.1 事实

- 开工方案原 §5.2 第 5 步写的是"`MemorySchema.kt`：**7 段 DDL** + … + `ensureFts`"。
- `dd5704f` 实际只写了 **6 段基表 DDL**，没有 `ensureFts`，也没有 FTS 常量。
- 因此交付报告 §6.2 已注明"第 7 张表实际没建"，验收按 6 表 + 15 索引判。

### 1.2 为什么没实现（三条，都不是省事）

1. **入参不够**：`ensureFts` 需要 `prefs`（读 `ftsMode` 缓存），而 `onOpen` 只给 `db`。
   这正是第三轮 **B-1 裁定**要把 `ensureAll` 拆成三个函数的原因 —— 一个函数吃不下三种上下文。
2. **依赖探测结果**：第 7 张表建不建、怎么建，取决于 `FtsProbe` 的三档结论
   （`TRIGGER` / `APP_SYNC` / `NONE`）。没有探测结果就建 FTS，等于假设 `TRIGGER` 一定可用，
   而 C1-A 的教训正是"不能假设"。
3. **FTS 不是一个表**：它带 3 个触发器 + `FtsRebuild` + `FtsIntegrity` + 两条同步路径，
   方案 §9.3 把它们整体排在 B1-3。

### 1.3 归属裁定：**B1-3**

不是 B1-1B，也不是 B1-2。理由：
- **B1-2 是"运行时探测与同步"**，它的前置恰恰是"结构已就绪"；把建表塞进 B1-2 会让它同时承担 DDL 与探测。
- FTS 的创建与探测**必须同批**（探测要建临时表再清理），拆开就是两次实现。

### 1.4 最小修订（已落文档，待确认）

| 文件 | 改动 |
|---|---|
| 开工方案 §5.1 步 5 | "7 段 DDL + `ensureFts`" → "**6 段基表 DDL** + 12 普通 + 3 唯一索引 + `ensureStructure`/`ensureUniqueIndexes`/`tableExists`；FTS 归 B1-3" |
| 开工方案 §5.2（新增） | 专节说明归属与三条理由 |
| 开工方案 §6 判据 1 | "7 张表" → "**6 张基表 + 15 索引**；第 7 张 `zhuli_memory_fts` 属 B1-3，不在本批判定" |

**未编码**，只改文档。若你认可，这三处修订即生效。

---

## 2. D-7 新装库停建 `zhuli_fact` 的延期

### 2.1 `MemoryRepo` 对 `zhuli_fact` 的真实依赖（实测）

**写 6 处 / 4 个方法**：

| 方法 | 行 | 操作 |
|---|---|---|
| `insert` | 412 | `INSERT INTO zhuli_fact` |
| `reinforce` | 424 | `UPDATE zhuli_fact`（覆盖 `source_type`/`source_id`） |
| `supersede` | 434 | `UPDATE zhuli_fact` |
| `deleteFact` | 139 | `UPDATE zhuli_fact` |
| `confirmFact` | 165 | `UPDATE zhuli_fact` |
| `resolveConflict` | 212 | `UPDATE zhuli_fact`（drop 方） |

**读 4 处**：`activeCount`(186)、`pendingVectorFacts`(269, JOIN)、`enqueueAllActive`(326)、`query`(458，被 `activeOf`/`active`/`history`/`byId`/`unconfirmed`/`search` 共用)。

**调用方（生产代码）**：
`ZhuliAgentTools`（`ingest` ×2、`correct` ×1）、`ZhuliMemoryPage`（`correct`/`deleteFact` ×2/`confirmFact`/`resolveConflict`）、`ExtractPipeline`/`MemoryBackfill`（经 `ingest`）。

### 2.2 为什么"保留旧表"是当前功能可用的必要条件

`MemoryStore` 还不存在（B4），`MemoryRepo` 是**唯一**的记忆写入与查询路径。
停建 `zhuli_fact` 后，上表 10 处操作全部抛 `no such table`。

实测证据：按方案原样实现（`onCreate` 不建 fact）时，`MemorySqliteTest` **13 例全红**，
异常统一是 `SQLiteException: no such table: zhuli_fact`。

这不是"测试太脆"，是**产品路径真的断了** —— 备忘工具、提醒、抽取流水线、记忆页全会挂。

### 2.3 延期到 B4 的技术依赖

| # | 依赖 | 归属 |
|---|---|---|
| 1 | `MemoryStore` 落地（R0–R9 写入口，6 个写方法 + `touchUsed`） | B4 |
| 2 | `MemoryRepo` 27 签名不变地改为**投影层**（只读新表） | B4 |
| 3 | 删掉 `insert`/`reinforce`/`supersede`/`upsertEntity` 与 `query` 里的 `TABLE_FACT` | B4 |
| 4 | `MemoryMigrator` 把 `zhuli_fact` 改名为 `zhuli_fact_v1` | B1-3 |
| 5 | `grep -rn "TABLE_FACT" app/src/main` 只剩 `InboxDatabase.createFactTableV15` 与 `MemoryMigrator` | B1-3 + B4 完成时 |

### 2.4 验收条件（B4 结束时必须同时满足）

1. `onCreate` 里 `createFactTableV15(db)` 那一行**已删除**；
2. 新装库 `zhuli_fact` 不存在（`T-M42`），且**任何路径都不再尝试写入**；
3. `MemorySqliteTest` 15 例仍全绿 —— 这是"投影层有效"的最强证据（它原来全部读写 `zhuli_fact`）；
4. `grep TABLE_FACT app/src/main` ≤ 2 个文件；
5. 升级库 `zhuli_fact` 已改名 `zhuli_fact_v1` 且行数不变。

**本轮未改 `MemoryRepo`、未删旧表**，符合约束。

---

## 3. v16 升级测试的证明力

### 3.1 问题的确存在

原测试 `v16 库升级到 v17 建出全部结构` 的做法是"用 helper 打开 → 检查有 6 张表"。
但 `onOpen` 里也会 `ensureStructure`，所以**即使 `upgradeSteps` 漏了 `oldVersion < 17` 分支，这条测试照样绿**。

换句话说：原测试证明的是"打开之后有表"，不是"onUpgrade 建了表"。而真正会出事的正是后者
（版本跳到 17、表没有、B1-3 再也触发不了升级）。

### 3.2 补的两条测试（在 `MemorySchemaTest` 内，未扩白名单）

**① 独立证明 `onUpgrade` 分支**

```
buildV16Db()                          // user_version=16，无任何 v17 表
raw = ctx.openOrCreateDatabase(...)   // 直接拿句柄，不经 helper → 不触发任何回调
assertFalse(tableExists(raw, t))      // 前置：此刻确实没有 v17 表
helper.onUpgrade(raw, 16, 17)         // 只跑升级分支
assertTrue(tableExists(raw, t))       // 表出现 → 只能是 onUpgrade 建的
assertEquals(16, userVersion(raw))    // onUpgrade 不自己推进版本（helper 负责）
```

关键在**用 `openOrCreateDatabase` 绕开 helper**：`onOpen` 根本没被调用，所以这条测试
对"17 分支缺失"是**必红**的。最后那条 `userVersion == 16` 还顺带钉住了
"版本推进是 helper 的职责"，防止有人在 `onUpgrade` 里手写 `setVersion`。

**② 把盲区本身写成测试**

`onOpen 自愈也会建结构 故打开后对比无法证明 onUpgrade 生效`：只调 `onOpen`、不调 `onUpgrade`，
断言表照样出现、版本仍是 16。作用有两个：解释①为什么必要；将来若有人删掉 `onOpen` 自愈，
这条会红，提醒重新评估判据。

### 3.3 结果

**43 套件 / 367 例 / 0 失败 / 0 错误 / 0 跳过**（原 365 + 新增 2）。
生产代码零改动，仅 `MemorySchemaTest.kt` 新增两个 `@Test`。

---

## 4. 偏离与待裁定

### 4.1 本轮偏离

| # | 偏离 | 说明 |
|---|---|---|
| 1 | 开工方案是**重建稿** | 原版被覆盖丢失（§0）；结论与数字已核对，措辞可能有差异 |
| 2 | 交付报告的"7 张表"表述 | 已在开工方案 §5.2/§6 修正为 6 表；交付报告 §6.2 原本也已说明，未改 |
| 3 | FTS 未实现 | 属 B1-3，见 §1 |

无白名单扩大、无生产代码改动、无 `DB_VERSION` 改动。

### 4.2 需要你裁定（3 项）

| # | 事项 | 我的建议 |
|---|---|---|
| **A1** | FTS 归属 B1-3，并按 §1.4 修订开工方案三处表述 | **认可**。它是唯一能同时满足"依赖 ftsMode"与"探测创建同批"的排法 |
| **A2** | D-7 停建 `zhuli_fact` 延期到 B4，**退出条件 #13 的验收时点由 B1-1B 移到 B4** | **认可**。不停建不是妥协，是当前唯一能跑的选择；条件已列在 §2.4 |
| **A3** | 接受重建版开工方案作为 D1 的存档依据 | 若要求原版，我只能提供本重建稿 —— 原文已不可恢复 |

裁定 A1/A2 后，C1-B1B 可正式结项；B1-3 仍锁，需独立批准。

---

## 5. 边界自证

| 项 | 状态 |
|---|---|
| 生产代码 | **零改动**（`git diff dd5704f -- app/src/main` 为空） |
| `DB_VERSION` | 仍 **17**，未改 |
| 测试 | 仅 `MemorySchemaTest.kt` +2 例；367 全绿，`@Ignore` 0 |
| B1-2 / B1-3 / B4 | 未开始 |
| `MemoryRepo` / `zhuli_fact` | 未改、未删 |
| 推送 | **未推送** |
