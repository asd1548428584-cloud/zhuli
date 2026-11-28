# T14｜GitHub 与工作区资料版本核对报告

> **性质**：只读核对。未 push、未 fetch 覆盖、未改远端任何内容。
> **核对时刻**：2026-11-28 21:0x（GMT+8）
> **工作区**：`C:\Users\a\Desktop\zhuli`
> **仓库**：`https://github.com/asd1548428584-cloud/zhuli`（**public**）

---

## 1. 结论摘要（先看这 5 条）

1. **工作区与 GitHub 当前没有版本差异**：本地 `master` 与远端 `master` 是**同一个 SHA** `f90d24b545c1301eec1d9260a4e80724ee50b33e`，树内 **1522 个 blob 两边一致**。所以"哪边更新"这个问题在本轮不成立——两边是同一样东西。
2. **真正的版本冲突在文档之间，不在两端之间**：至少 8 处旧文档与新报告口径不一致，其中 2 处会直接误导下一个执行者（详见 §5）。
3. **本地有 2 个 tag、2 个分支没有推到远端**；远端只有 `master` 一个分支，**0 个 tag**。
4. **远端没有本地缺的文件**，但**远端历史曾包含 31 个敏感文件**（11-25 隐私硬化时从最新树删除，历史提交里仍可回溯，仓库仍是 public）。
5. **报告与代码严重不同步**：`reports/` 里 9 份报告 + 1 份索引全部是 11-27/11-28 的审查产物，而它们审查的对象（C1-B 代码）**一行都没写**。

---

## 2. 连通性与权限实测

| 项 | 结果 | 证据 |
|---|---|---|
| `api.github.com` | ✅ 可用（200，速率 5000/h 认证 / 60/h 匿名） | 本轮全部 API 调用成功 |
| `github.com`（git 协议） | ❌ **不稳定**：`git ls-remote` 报 `OpenSSL SSL_read: unexpected eof` | 见下 |
| 代理缓存污染 | ⚠️ **实测到一次**：同一 URL 首次返回了**不相干的仓库** `lfandrh/indextts2-studio`，第二次才正确 | 因此本轮所有 API 读都加了 `full_name` 校验 + 重试 |
| 认证身份 | `asd1548428584-cloud`（User） | `GET /user` |
| 凭据类型 | 个人访问令牌（`ghp_` 前缀，40 字符），**scope = `repo`** | `git credential fill`（令牌全程只在内存，未落盘、未打印） |
| 仓库权限 | `admin / maintain / push / triage / pull` **全部为 true** | `GET /repos/...` 的 `permissions` |
| 仓库性质 | `private=false`、`fork=false`、`visibility=public`、`size=29104 KB` | 同上 |

**读结论**：这台机器**有完整读写权限**，但**写通道（git push）不可靠**，必须走 REST API（`PUT /contents/{path}`）。这条在 `.workbuddy/memory/MEMORY.md` 里已有记录，本轮复现一致。

**必须说清的一点**：上述凭据是**本机 git 凭据**，与 ChatGPT 连接器授权无关。ChatGPT 的 GitHub 连接器授权状态本轮**无法观测**（见第 3 份报告 T14-B）。

---

## 3. 远端事实清单

### 3.1 仓库与 HEAD

| 项 | 值 |
|---|---|
| 默认分支 | `master` |
| 远端 `refs/heads/master` | `f90d24b545c1` |
| 提交时间（UTC） | `2026-11-28T12:49:55Z`（本地 +0800 20:49:55） |
| 提交信息 | `docs(reports): B-2/B-4 round 3 — source semantics closed` |
| `pushed_at` | `2026-11-28T12:50:33Z` |
| 仓库创建 | `2026-11-22T15:23:23Z` |
| 分支总数 | **1**（只有 `master`） |
| tag 总数 | **0** |
| open issues | 0 |

### 3.2 提交序列（远端 master 全部 20 条，最新在上）

```
f90d24b  2026-11-28  docs(reports): B-2/B-4 round 3 — source semantics closed
f94017f  2026-11-28  docs(reports): B1-1A round 2 — rulings on B-1/B-2/B-3, new B-4, 14 errata
6aa8d2e  2026-11-28  docs(reports): publish audited batch reports C1-B / C1-B1
08b17c1  2026-11-27  docs(c1b): v4.2.1 targeted revision — close quick-count exception path
57bfbf6  2026-11-27  docs(c1b): v4.2 targeted revision — 4 P1 findings, doc only
eed25cd  2026-11-27  docs(c1b): v4.1 targeted revision — 5 review findings, doc only
926afd2  2026-11-27  docs(c1b): v4 revision — 3 P0 + 7 P1 closed, plan only
664b818  2026-11-25  docs(c1b): v3 targeted revision, 7 P0 + 8 P1 + 5 acceptance + 12 self-check fixes
ba2c2f0  2026-11-25  docs(c1b): apply D-6/D-7 decisions to the implementation plan
90088f8  2026-11-25  docs(c1b): implementation plan for memory infrastructure
6a66c1e  2026-11-25  test(c1a): verify FTS4 + trigger sync on Android SQLiteDatabase
a0e1d52  2026-11-25  docs(c0.2): fix four data-lying defects in memory design
ace7cbc  2026-11-25  docs(c0.1): add memory architecture design revision
3106be9  2026-11-25  docs(c0): fix dedupe_key bucketing for STATE memory type
b18e254  2026-11-25  docs: add batch C0 memory architecture design report
3597904  2026-11-25  fix(agent): batch B1 debug test harness and resume budget fix
9c704c5  2026-11-25  docs: add batch B delivery and test report
3dacb89  2026-11-25  feat(agent): harden batch B agent reliability
9555bab  2026-11-25  security: complete batch A privacy and baseline hardening
c44314b  2026-11-25  chore: 初始化 zhuli 最新版本快照
```

**这 20 条的分层很清楚**：`c44314b` 是重建的起点快照，`9555bab`/`3dacb89`/`3597904` 是**代码**（批次 A、B、B1），`6a66c1e` 是**测试**（C1-A），其余 16 条**全是文档**。

也就是说：**从 2026-11-25 13:32（`6a66c1e`）到现在，三天里没有任何一行生产代码提交。**

### 3.3 `reports/` 目录（远端 vs 本地）

两边 **10 个文件、大小逐一相同**：

| 文件 | 大小 | 远端 blob |
|---|---|---|
| `C1-B1_B-2_B-4_第三轮最终裁定报告.md` | 45,447 | `96bb7b1118` |
| `C1-B1_B1-1A_Schema与迁移设计审查报告.md` | 80,960 | `939dddaa98` |
| `C1-B1_B1-1A_第二轮裁定与勘误报告.md` | 65,903 | `1364f4ad67` |
| `C1-B1_基线差异原始清单.md` | 178,167 | `df53ff753b` |
| `C1-B1_开工基线核验报告.md` | 8,453 | `8b79789963` |
| `C1-B1_本地与远端基线差异审计报告.md` | 25,155 | `ca5589332f` |
| `C1-B_A6_A7原始数据库证据.md` | 7,218 | `59876aec46` |
| `C1-B_A类核对第二阶段报告.md` | 43,920 | `c0addf2311` |
| `C1-B_A类核对门槛修订与证据补齐报告.md` | 31,737 | `d13dea7cc4` |
| `README.md` | 4,481 | `94602af145` |

**最新上传的报告就是 `f90d24b` 这条提交里的第三轮裁定报告**（20:49 写、20:50 推），与本轮核验只隔十几分钟。

---

## 4. 本地可见、远端不可见的项

| 项 | 类型 | 说明 | 风险 |
|---|---|---|---|
| `refs/tags/batch-a` → `9555bab`（annotated tag，tag 对象 `202f2c5`） | 本地 tag | 远端 **0 tag** | 换机器后 `batch-a` 这个名字会消失，批次 A 的"命名锚点"丢失 |
| `refs/tags/v16-baseline-20261124` → `394023c`（lightweight） | 本地 tag | 同上 | 同上；`394023c` 甚至不在 master 历史里 |
| `refs/heads/master-legacy` → `7288f2d` | 本地分支 | 11-25 重建前的旧历史（96 提交） | 只在 `.git` 里；冷备有 bundle |
| `refs/heads/v16-integration` → `c53ade4` | 本地分支 | v16 + v17 WIP，**缺批次 A/B 整改** | 有被误当基线的风险（见 §6.3） |
| `Temp/`（约 20 个文件 + 6 个子目录） | 未跟踪 | 真实数据库副本、审计证据、合订本 | **`git status` 显示 `?? Temp/`，`.gitignore` 未忽略它**，有误提交风险 |
| `zhuli_v16_patch_2026-11-24.zip`、`v16_*.log`、`tmp_*.png` | 未跟踪？ | 根目录 | 需确认是否已 ignore |

> 待核实项：`Temp/` 与根目录的 `tmp_*.png` / `v16_*.log`，`git status --porcelain` 只报了 `?? Temp/`，说明其余文件**已被 `.gitignore` 覆盖**；但 `Temp/` 本身没有。

**远端独有、本地缺的**：**无**。两边 blob 数都是 1522，同一 SHA。

---

## 5. 版本对照表（工作区 vs GitHub vs 采用版本）

### 5.1 已跟踪文件

因为两边同 SHA，`git` 层面**没有任何一个文件**存在"版本不同"。下表的意义是：确认采用哪一版、依据是什么。

| 资料 | 工作区版本 | GitHub 版本 | 采用版本 | 判断依据 |
|---|---|---|---|---|
| 根 `README.md` | 11-25 12:13，3,622 B | 同 | 工作区 = GitHub | 同 blob |
| `CURRENT_STATE.md` | 11-25 12:13，22,695 B | 同 | 工作区 = GitHub，**但内容滞后**（见 §6.1） | 同 blob；内容与 11-28 报告冲突 |
| `DECISIONS.md` | 11-25 12:13，25,118 B | 同 | 工作区 = GitHub，**编号有冲突**（见 §6.2） | 同 blob；文件内部自相矛盾 |
| `reports/README.md` | 11-28 20:49，4,481 B | 同（blob `94602af145`） | **采用**：它是当前阶段的唯一索引 | 最后更新，且与第三轮报告一致 |
| `reports/C1-B1_B-2_B-4_第三轮最终裁定报告.md` | 11-28 20:49，45,447 B | 同（blob `96bb7b1118`） | **采用**：最新裁定 | 提交 `f90d24b`，晚于其余全部报告 |
| `zhuli/lastchat/docs/批次C1-B_记忆系统基础设施实施方案.md` | 11-27 13:0x，421,560 B，5,223 行 | 同（提交 `08b17c1`） | **采用 v4.2.1** | 提交信息与 §18.1 自我声明一致 |
| 批次 C1-B 方案 v1/v2/v3/v4/v4.1 修订记录（5 个 md） | 均在 | 同 | **仅作沿革参考** | 正文已并入 v4.2.1，修订记录保留"为什么改" |
| `docs/规划/03_进度与待办.md` | 11-24 18:59，13,472 B | 同 | **不采用为现状**（见 §6.4） | 内含 v14 / 119 例 / 91 commits 等旧数字 |
| `docs/批次A_交付报告.md` / `docs/批次B_交付报告.md` | 11-25 | 同 | **采用** | 与提交 `9555bab` / `3dacb89` 对应 |
| `zhuli/lastchat/docs/批次B1_交付报告.md` | 11-25 | 同 | **采用** | 对应 `3597904` |

### 5.2 文档内部冲突（同一套资料里两个说法）

这一节是本次核对的**主要产出**：GitHub 与工作区不冲突，但**资料之间有 8 处冲突**。

| # | 冲突点 | 说法 A | 说法 B | 采用 | 依据 |
|---|---|---|---|---|---|
| **V-1** | 数据库版本 | `CURRENT_STATE.md:5,10` 与 `README.md:10`：**v16** | `CURRENT_STATE.md:116`（"版本（新壳·2026-11-23 核实）"表）：**v15** | **v16** | 源码 `InboxDatabase.kt:50` = `DB_VERSION = 16`；真实库 `user_version=16` |
| **V-2** | 单测数 | `README.md:17`：**27 套件 / 219 例** | XML 实测（11-25 21:41）：**40 套件 / 331 例** | **331（40 套件）** | 直接读 `app/build/test-results/testDevDebugUnitTest/*.xml`；219 是 11-24 v16 验收时的数，批次 A/B 后已变 |
| **V-3** | 当前阶段 | `NEXT_STEP.md:9-19`：v16 接入后的下一步（提交 `v16-integration`） | `reports/README.md:37-45`：C1-B1 停在 B1-1A | **以 `reports/README.md` 为准** | `NEXT_STEP.md` 自述"2026-11-23 起下一步由 docs/规划 维护"，且 v16-integration 已被 master 超越 |
| **V-4** | 进度看板 | `docs/规划/03_进度与待办.md`：v14 / 119 例 / 91 commits / HEAD `340624d` | 实际：v16 / 331 例 / 20 commits / HEAD `f90d24b` | **文件作废，不得引用** | 该文件最后更新 11-24 18:59；`docs/README.md:8` 仍称它是"进度看板"（索引本身也过期） |
| **V-5** | `DECISIONS.md` 编号 | 表格里 `D-019`＝v16 补丁接入、`D-023`＝工具执行恢复粒度、`D-025`＝直接真机验收、`D-026`＝logcat 为空 | 正文小节里 `D-019`＝schema 漂移、`D-023`＝提醒通知带依据、`D-025`＝取件码提醒、`D-026`＝记忆核心 | **两套并存，均需保留，引用时必须写"表格 D-0xx"或"正文 D-0xx"** | 表格 D-019…D-028 是 11-24 追加的；正文 D-019…D-028 是 11-21 写的，编号撞车未重排 |
| **V-6** | 第三套 D 编号 | C1-B 方案 / 审查报告里的 `D-1`…`D-8`、`D-6`/`D-7` | 与 `DECISIONS.md` 的 `D-0xx` **不是同一套** | **必须以"D-6/D-7（C1-B 方案内）"限定** | C1-B 方案 §18.1 明确 D-6/D-7 是方案内部决策编号 |
| **V-7** | 报告索引结构 | `reports/README.md:37-43` 小标题写"C1-B1 停在 **B1-1A 第二轮结束**" | 同一文件 `:45` 又写"第三轮更新：B-2/B-4 已闭合" | **第三轮为准**，`:39` 的小标题过时 | 第三轮报告 `f90d24b` 晚于第二轮 `f94017f` |
| **V-8** | C1-B 方案自述状态 | §1.1 表："已推送：**否**（本地仓库）"、"`HEAD_NOW` = `664b818`" | 实际：已推送，HEAD `f90d24b` | **以实际为准**，§1.1 属写作时快照 | v4.2.1 的提交本身就是 `08b17c1`，早已推送 |

### 5.3 索引断链（不是冲突，是缺失）

| 问题 | 位置 | 后果 |
|---|---|---|
| 根 `README.md` 的"目录"节只列到 `docs/`，**没有提到 `zhuli/lastchat/docs/`** | `README.md:27-38` | 新人找不到 C0.2 / C1-A / C1-B 方案这三层最重要的设计文档 |
| `docs/README.md` 索引**缺 3 个实际存在的文件** | `docs/README.md` 未列 `批次A_交付报告.md`、`批次B_交付报告.md`、`zhuli_隐私与数据分级.md` | 索引与内容不一致 |
| `docs/README.md` 把 `规划/03_进度与待办.md` 称为"进度看板" | `docs/README.md:8` | 该文件已作废（V-4），索引会把人引到旧数字上 |
| `reports/README.md` 说"产品设计文档仍在 `zhuli/lastchat/docs/`" | `reports/README.md:3` | **唯一一处正确指向**，但它是报告目录的说明，不是主索引 |

**建议**（本轮不执行，等负责人确认）：在根 `README.md` 的目录节加一行 `zhuli/lastchat/docs/`；在 `docs/README.md` 补 3 个文件；把 `03_进度与待办.md` 标注"已作废，见 reports/README.md"。

---

## 6. 报告与代码的关系核查

任务书要求"特别检查是否存在报告已经上传，但对应代码尚未实施的情况"。答案是：**这是当前项目的主要状态，不是个别情况。**

| 报告 | 声称的对象 | 代码实际状态 | 判定 |
|---|---|---|---|
| C1-B 方案 v4.2.1（`08b17c1`） | 7 个新生产文件 + 4 个改文件；`DB_VERSION=17` | `MemorySchema.kt` 等 6 个文件**不存在**；`DB_VERSION=16` | **设计已定稿，代码 0%** |
| C1-B1 第一轮审查（`6aa8d2e`） | 审查 v4.2.1 的 DDL/索引/迁移 | 审查对象是**文档**，不是代码 | 审查的是设计，不是实现 |
| C1-B1 第二轮（`f94017f`） | 三项裁定 + 14 条 errata | 同上 | 同上 |
| C1-B1 第三轮（`f90d24b`） | 来源语义 7 步优先级、12 值词表、13 组键样例 | 同上；伪代码在报告 §8 | 同上 |
| A 类核对（两阶段 + 门槛修订） | 七项开工门槛 | A-1/A-4A/A-5A 是**设计层** PASS；A-4B/A-5B 明确留到 B1 之后 | 口径正确，未虚报 |
| C1-A FTS 验证（`6a66c1e`） | FTS4 + 触发器同步实测 | `MemoryFtsRobolectricTest.kt`（9 例）+ `MemoryFtsInstrumentedTest.kt`（9 例）**存在** | **报告与代码一致** ✅ |

**唯一"报告说的东西真实存在"的是 C1-A**；其余 8 份报告对应的都是"未来要写的代码"。这不违反纪律（报告都明确写了"只读核查、未修改生产代码"），但**交接时极易被误读**。

---

## 7. 远端历史里的敏感残留

`docs/批次A_交付报告.md` 与 `.workbuddy/memory/2026-11-28.md` 记载：11-25 的 `9555bab` 做隐私硬化时，从**最新树**删除了 31 个文件（`fixtures/realdev_20261121/`、`docs/archive/交接_2026-11-19/screenshots` 等真实短信截图与设备 dump）。

**但仓库是 public，历史提交里这些文件仍可检出。** 本轮未做任何清理（任务书禁止改历史），仅记录事实：

- 仓库 `visibility=public`；
- 31 个文件在 `c44314b` 树内存在；
- 若要彻底清除，需要 rewrite history + force push（**属禁止操作**），或重建仓库。

**这是本项目当前最需要负责人拍板的安全事项之一**，与代码无关，但与"仓库公开"直接相关。

---

## 8. 本轮核对方式（可复现）

```
git rev-parse HEAD                                  # f90d24b5...
git status --porcelain                              # ?? Temp/
git for-each-ref --format='%(refname) %(objectname:short)'
git ls-tree -r master --name-only | wc -l           # 1522
git diff --stat v16-integration master -- zhuli/lastchat/app/src/main
GET  /repos/{owner}/{repo}                          # permissions / default_branch
GET  /repos/{owner}/{repo}/branches                 # 1 条
GET  /repos/{owner}/{repo}/tags                     # 0 条
GET  /repos/{owner}/{repo}/commits?per_page=30      # 20 条
GET  /repos/{owner}/{repo}/git/trees/master?recursive=1   # 1522 blob，未截断
GET  /repos/{owner}/{repo}/contents/reports?ref=master    # 10 条
```

探针脚本在 `Temp/t14/gh.py`（工作区内，按既有规则不入库），只读、令牌不落盘。
