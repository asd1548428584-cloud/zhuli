# T14｜当前 Git 状态与代码基线核验结果

> **性质**：只读核验。未 push / commit / reset / rebase / checkout / stash。
> **时刻**：2026-11-28 21:0x（GMT+8）
> **工作区**：`C:\Users\a\Desktop\zhuli`

---

## 1. Git 状态快照

```
$ git status
On branch master
Untracked files:
  Temp/

$ git status --porcelain
?? Temp/

$ git rev-parse HEAD
f90d24b545c1301eec1d9260a4e80724ee50b33e

$ git log -1 --format='%H%n%ad%n%an%n%s'
f90d24b545c1301eec1d9260a4e80724ee50b33e
Sat Nov 28 20:49:55 2026 +0800
zhuli
docs(reports): B-2/B-4 round 3 — source semantics closed
```

| 项 | 值 |
|---|---|
| 当前分支 | `master` |
| HEAD | `f90d24b545c1301eec1d9260a4e80724ee50b33e` |
| 工作区 | **干净**，唯一未跟踪项 `Temp/` |
| 暂存区 | 空 |
| stash | 空（`git stash list` 无输出） |
| 已跟踪文件改动 | **0** |
| 提交身份 | `zhuli <dev@zhuli.local>`（仓库级占位身份，D-001） |

**结论：没有未提交的工作。** 这是本轮最干净的一个信号——不存在"改了没提交"的隐性丢失风险。

---

## 2. 全部 ref（本地）

```
refs/heads/master                    f90d24b
refs/heads/master-legacy             7288f2d
refs/heads/v16-integration           c53ade4
refs/remotes/origin/HEAD             f90d24b
refs/remotes/origin/master           f90d24b
refs/remotes/origin/v16-integration  c53ade4     ← 过期追踪引用
refs/tags/batch-a                    202f2c5     ← annotated tag 对象（指向 9555bab）
refs/tags/v16-baseline-20261124      394023c     ← lightweight（就是提交本身）
```

远端实际只有 `refs/heads/master`。`origin/v16-integration` 是**本地残留的追踪引用**，远端已无此分支（`GET /branches` 只返回 1 条）。

---

## 3. 分支拓扑与关系

### 3.1 两条历史

```
c44314b (2026-11-25 04:14, 无父节点)
   └─ 9555bab  security: 批次 A 隐私与基线硬化
      └─ 3dacb89  feat(agent): 批次 B Agent 可靠性
         └─ 3597904  fix(agent): 批次 B1 debug harness
            └─ b18e254 → 3106be9 → ace7cbc → a0e1d52   C0 / C0.1 / C0.2（文档）
               └─ 6a66c1e  test(c1a): FTS4 + trigger sync
                  └─ 90088f8 → ba2c2f0 → 664b818 → 926afd2 → eed25cd → 57bfbf6 → 08b17c1   C1-B 方案 v1→v4.2.1
                     └─ 6aa8d2e → f94017f → f90d24b   三份报告
```

**共 20 个提交，全部线性，无 merge、无 amend、无 rebase。**

另一条：`master-legacy` @ `7288f2d` 是 11-25 重建前的旧历史（96 提交），与 master **不同源**（`git rev-list --left-right --count master...master-legacy` = `20  96`）。

### 3.2 `v16-integration` 的判定

| 检查 | 结果 |
|---|---|
| `git merge-base --is-ancestor v16-integration master` | **NO（未合入）** |
| `git diff --stat v16-integration master -- app/src/main` | 31 files, **+1917 / −833** |
| 差异方向 | master **多**出 `PrivacyDecision.kt`（53 行）、`PrivacyPipeline.kt`（372 行）、`network_security_config.xml`（26 行）等批次 A 产物；`OutgoingGate.kt` 从 187 行收敛为纯逻辑 |
| v17 改动是否在 master | **在**：`ZhuliPersonaBootstrap.markUserRemoved`（`:51`）、`ChatPage.conversationInitialized`（`:700`）均存在 |

**判定**：`v16-integration` 是**已被 master 超越的历史旁支**，不能当基线，也不该合并（合并会把批次 A 的隐私管线回退掉）。

### 3.3 `master-legacy` 的判定

11-25 重建快照前的旧历史。`CURRENT_STATE.md:103-105` 曾记载"本地 `master` HEAD `861ec74` → force push"。该历史里的代码已被 `c44314b` 快照吸收。**仅考古用。**

---

## 4. 代码基线判定

| 项 | 值 | 判定 |
|---|---|---|
| **唯一有效基线** | `master` @ `f90d24b` | ✅ |
| **C1-B 实施基线** | `08b17c1` | ✅ 仍成立（`git diff 08b17c1 f90d24b -- zhuli/` 为空） |
| 远端同步 | `origin/master` = `f90d24b` | ✅ 同一 SHA |
| 树一致性 | 本地 1522 blob / 远端 1522 blob | ✅ 一致 |
| `DB_VERSION` | **16**（`InboxDatabase.kt:50`） | ⚠️ 与"计划中的 17"不同，属**正常未实施**，不是缺陷 |

**为什么 `08b17c1` 和 `f90d24b` 都成立**：`08b17c1` 之后只有 3 个 `.md` 报告提交，`zhuli/` 目录零改动。所以无论引用哪个，代码内容相同。

---

## 5. 报告断言 vs 代码实际（逐条核验）

任务书要求"对照报告中的代码路径、类名、方法名、数据库版本和实际仓库内容，验证报告是否与代码一致"。下表是本轮的**逐条实测**，不是转述。

| # | 报告里的断言 | 报告给的位置 | 实测结果 | 一致？ |
|---|---|---|---|---|
| 1 | `DB_VERSION = 16` | `InboxDatabase.kt:50` | `private const val DB_VERSION = 16`（第 50 行） | ✅ 完全一致 |
| 2 | `MemoryRepo` 有 27 个公开成员 | A-3 核对 | 26 个 `fun` + 1 个 `var onIndexRequested` = **27** | ✅ |
| 3 | `inbox.source` 只有 4 个常量 | `InboxRecord.kt:34-38` | `SOURCE_SHARE="share"`(34) / `SOURCE_NOTIFICATION="notification"`(35) / `SOURCE_LINK="link"`(36) / `SOURCE_CHAT="chat"`(38) | ✅ 行号精确 |
| 4 | `LinkExtractor` 全仓库无调用方 | `LinkExtractor.kt:23` | `grep -rn "LinkExtractor" app/src/main` **只命中定义处 1 行** | ✅ |
| 5 | `USER + inbox id` 真实存在（先 insert 再传 id） | `ZhuliAgentTools.kt:151-169` | 实测：`db.insert(InboxRecord(source=SOURCE_CHAT, …))` → `memory.ingest(…, SourceType.USER, id, now)` | ✅ 完全一致 |
| 6 | `reinforce()` 覆盖 `source_type` / `source_id` | `MemoryRepo.kt:416-425` | `private fun reinforce(...)` 在 **416 行**，体内 `put(COL_F_STYPE, source.name)`(420) / `put(COL_F_SID, sourceId)`(421) | ✅ 行号精确 |
| 7 | 回填 SQL 不过滤 source | `InboxDatabase.kt:1103-1108` | `SELECT * FROM inbox WHERE received BETWEEN ? AND ? AND id > ? ORDER BY id ASC LIMIT n` —— **无 source 条件** | ✅ |
| 8 | 回填 UI 入口 30 / 90 天 | `ZhuliMemoryPage.kt:213,222` | "回填最近 30 天" / "最近 90 天" 两个按钮，分别调 `MemoryBackfill.start(now-30d, now)` / `(now-90d, now)` | ✅ 位置相符 |
| 9 | 表名是 `chat_log` / `skills` / `embeddings`（报告纠正过） | `InboxDatabase.kt:100/107/117` | `TABLE_CHAT="chat_log"`(100) / `TABLE_EMB="embeddings"`(107) / `TABLE_SKILL="skills"`(117) | ✅ |
| 10 | `MemorySchema.kt` 等 6 个文件不存在 | C1-B §8 文件清单 | `app/src/main/java/com/zhuli/memory/` 只有 8 个旧文件，`MemorySchema/MemoryItem/MemoryText/MemoryStore/MemoryMigrator/MemoryGuard` **全部不存在** | ✅ 与"未实施"一致 |
| 11 | `zhuli_memory_item` 表不存在 | C1-B | `grep -rn "zhuli_memory_item" app/src/main` **无输出** | ✅ |
| 12 | 单测基线 331（XML） | v4.2.1 §18.1 | 40 个 XML 汇总 `tests=331`，`failures=0 errors=0 skipped=0` | ✅ 数字精确 |
| 13 | C1-A 交付了 FTS 测试 | `6a66c1e` | `MemoryFtsRobolectricTest.kt`（9 `@Test`）+ `MemoryFtsInstrumentedTest.kt` 存在 | ✅ |
| 14 | 无 `@Ignore` | 退出条件 #3 | `grep -rn "@Ignore"` = **0** | ✅ |
| 15 | 输入框占位叠影未修 | `MinimalChatInput.kt:986-988` | 仍在用 `stringResource(R.string.minimal_chat_input_placeholder, assistant.name)`，未改自绘占位层 | ✅ 与 `README.md:21` 一致 |

**15 条全部一致，0 条不符。** 这份报告链（C1-B1 三轮 + A 类核对）的引用精确度是可信的——行号、类名、SQL 条件都能对得上，不是"看起来像"的复述。

这是本轮核验最有价值的正面结论：**报告没有撒谎，问题只在于"报告写的是设计，代码还没跟上"。**

---

## 6. 未提交 / 未推送 / 本地独有 / 远端独有

| 类别 | 项 | 说明 | 处置建议 |
|---|---|---|---|
| **未提交** | 无 | 工作区干净 | — |
| **未推送·标签** | `batch-a`、`v16-baseline-20261124` | 远端 0 tag | 建议 `git push --tags`（需负责人批准） |
| **未推送·分支** | `master-legacy`、`v16-integration` | 远端无 | **不建议推**（v16-integration 缺批次 A，推上去易误导） |
| **本地独有·文件** | `Temp/`（未跟踪，未 ignore） | 含真实数据库副本、审计证据、合订本 | **建议加进 `.gitignore`**，防止误提交 |
| **本地独有·产物** | `app/build/`、`web-ui/node_modules/` | 构建产物 | 已在 `.gitignore` |
| **远端独有** | **无** | 1522 blob 完全对应 | — |
| **远端历史残留** | 31 个敏感文件（`fixtures/realdev_20261121/` 等） | 最新树已删，历史仍可检出；仓库 public | **需负责人决策**（禁止本轮处理） |

---

## 7. 与历史任务书的一致性判定

任务书要求："如果代码基线与历史任务书不一致，立即停止并报告。"

逐条比对结果：

| 检查项 | 历史任务书/报告的说法 | 代码实际 | 是否构成"必须停止" |
|---|---|---|---|
| 数据库版本 | C1-B 方案要求 v17 | 16 | ❌ **不构成**。方案明确写的是"计划"，尚未实施，属正常待办 |
| 生产代码改动 | C1-B 方案 §8.5.1 白名单 11 个文件 | 0 个文件改动 | ❌ 不构成。方案是计划，不是已完成记录 |
| 实施基线 | 第三轮报告：`08b17c1` | HEAD `f90d24b`，代码同 | ❌ 不构成。报告已说明基线是 `08b17c1`，之后只有文档提交 |
| 单测数 | `README.md` 说 219 | XML 331 | ⚠️ **文档口径滞后**，不构成停止条件，但必须在交接时更正 |
| 分支基线 | `CURRENT_STATE.md` 说 `v16-integration` | 实际基线是 `master` | ⚠️ 文档滞后。`CURRENT_STATE.md:12` 的"分支/基线"节已过时 |
| 表数量 | C0.2 设计 7 张新表 | 0 张新建 | ❌ 不构成（设计 vs 现状） |

**总判定：不构成"必须立即停止"的情形。**

代码基线本身是自洽的：**v16 的代码 + v16 的库 + 331 例全绿 + 零改动**。所有"不一致"都发生在**文档描述 vs 现状**这一层，而不是**代码 vs 任务书给定的基线**这一层。

但必须明确：**文档层的滞后是真实存在的**（至少 8 处，见第 2 份报告 §5.2），下一个执行者如果只读 `README.md` + `CURRENT_STATE.md` + `docs/规划/03_进度与待办.md`，会得出**三个错误结论**：

1. DB 是 v15（实际 v16）；
2. 单测是 219（实际 331）；
3. 当前阶段是"v16 接入后待提交 v16-integration"（实际是 C1-B1 待批准）。

---

## 8. 本轮零改动的自证

```
$ git status --porcelain
?? Temp/
```

执行前后一致。本轮新增的 5 份报告 + `reports/README.md` 索引行是在核验结束后写入的，**下一轮开工前应先确认它们是否入库**（本轮按任务书要求未 commit、未 push）。

除上述文档外，未产生任何其他写入。
