# 批次 C1-B3 FTS 完整实施设计

> 配套《批次C1-B3_实施方案》§6。F1 已批准：FTS 从 B1-1B 移至本批，且**必须完整**。
> 本文覆盖负责人指定的 9 项：探测 / 模式 / 索引 / 触发器 / 重建 / 一致性 / 不可用降级 / 后备检索 / 可观察性。
> **计划文档，未写生产代码。**

---

## 1. 先定一件事：不用 FTS5 trigram，用 FTS4 + bigram

项目里已经有一个 FTS：`inbox_fts`，用 **FTS5 + trigram**（`InboxDatabase.kt:296-302`），只服务收件箱。
记忆侧**不能照搬**，三个理由：

| 理由 | 事实 |
|---|---|
| **建不出来** | 部分 ROM（努比亚 MyOS）的 SQLite 没有 trigram tokenizer，`inbox_fts` 在这类机器上**根本不存在**（`InboxDatabase.kt:303-305` 的 try/catch 就是为它写的） |
| **中文分词不需要 trigram** | 记忆的 `search_text` 已在应用层做过 2 字滑窗（`MemoryText.searchText`），进 FTS 时已是空格分隔的双字串，`simple` tokenizer 足够 |
| **已被实测覆盖** | C1-A 的 `MemoryFtsRobolectricTest` 9 例验证过 FTS4 + 触发器的可行性，并分 `NATIVE`/`LEGACY` 两档跑出差异 |

所以记忆 FTS 用：**FTS4 + `tokenize=simple` + 应用层 bigram**。
两个 FTS 用不同方案是历史原因，**本批不统一**（统一属于 C2 的清理项）。

---

## 2. 能力探测（`FtsProbe`）

### 2.1 三档，不是布尔

| 档 | 判定 | 含义 |
|---|---|---|
| `TRIGGER` | FTS4 表能建 **且** 触发器能建 **且** 触发器能写入 | 最优，SQLite 自己同步 |
| `APP_SYNC` | FTS4 表能建，但触发器建不出/写不进（如 `trusted_schema=OFF`） | 表可用，**应用层手动同步** |
| `NONE` | FTS4 表都建不出来 | 只能 `LIKE` |

**为什么不能用布尔 `ftsReady`**：布尔表达不了 `APP_SYNC` 这一档 —— "表建得出来但触发器写不进" 是真实存在的状态
（C0.2 §2.6 已指出），布尔会把它误判成"可用"，结果写入静默丢失。

### 2.2 探测方法（`detect(db)`）

```
建临时表 tmp_fts_probe USING fts4(x, tokenize=simple)     -- 失败 → NONE
插一行 '杭州 州西'
SELECT ... WHERE tmp_fts_probe MATCH '杭州'                -- 查不回 → NONE
建临时触发器 tmp_trg AFTER INSERT ON <临时源表>            -- 失败 → APP_SYNC
插一行 → 检查 FTS 是否多一行                               -- 没同步 → APP_SYNC
清理：DROP TRIGGER / DROP TABLE / DROP 源表
→ TRIGGER
```

**清理必须放 `finally`**：探测失败会留下临时对象，下次进 `onCreate` 会撞名。

### 2.3 缓存与失效条件（第二轮修订：G3 与 G4 的组合）

缓存写到 `SharedPreferences`：`memory.fts.mode`、`memory.fts.failCount`、`memory.fts.stamp`（探测时刻）、
`memory.fts.dbv`（探测时的 `DB_VERSION`）、`memory.fts.sqlv`（探测时的 `sqlite_version()`）、
`memory.fts.vc`（探测时的 `versionCode`）。

**第一版的问题**：G3 写"上次是 `NONE`/`APP_SYNC` 就重探"，G4 写"连续失败 ≥3 次才认命"。
两条并列时，读者会问：到底是每次启动都探，还是 3 次后不探？**上一版没有回答，等于没定。**

### 2.3.1 明确的判定流程（先看这张，再看表）

```
读取缓存 → 没有缓存？            → 探测
        → G1/G2/G5/G6 任一失效？ → 探测（并重置 failCount = 0）
        → mode == TRIGGER？      → 直接用，不探测
        → mode == APP_SYNC/NONE 且 failCount < 3 → 探测（试探性）
        → mode == APP_SYNC/NONE 且 failCount >= 3 → 直接用缓存，不探测
```

**关键点**：`TRIGGER` 档**永不主动重探**（它已经是最优，重探没有收益，只浪费）；
只有降级档才"试探 3 次"，3 次都失败就认命，之后只能靠 G1/G2/G5/G6 翻案。

### 2.3.2 六道门的准确定义

| 门 | 失效条件 | 触发后 | 为什么 |
|---|---|---|---|
| **G1** | `DB_VERSION` ≠ 缓存里的 `dbv` | 重探 + `failCount=0` | 结构变了，上次结论不作数 |
| **G2** | `sqlite_version()` ≠ 缓存里的 `sqlv` | 重探 + `failCount=0` | ROM 升级会换 SQLite |
| **G3** | `mode ∈ {APP_SYNC, NONE}` 且 `failCount < 3` | 重探（**试探性**，失败则 `failCount++`） | 降级可能是临时的（磁盘满/库被锁），给 3 次机会 |
| **G4** | `mode ∈ {APP_SYNC, NONE}` 且 `failCount >= 3` | **不重探**，直接用缓存 | 连续 3 次都降级，认命，别每次启动都建删临时对象 |
| **G5** | 距 `stamp` > 7 天 | 重探 + `failCount=0` | 兜底：万一是 ROM 静默升级 |
| **G6** | `versionCode` ≠ 缓存里的 `vc` | 重探 + `failCount=0` | 发版可能带新逻辑 |

**G3 与 G4 是同一个条件的两个分支**（`failCount < 3` vs `>= 3`），不是两道独立的门。
上一版把它们并列成"任一道失效就重探"，逻辑上会让 G4 永远被 G3 抢先命中 —— 这就是问题所在。

### 2.3.3 三档在缓存上的行为差异

| 档 | 首次 | 后续启动 | `failCount` 变化 | 何时能翻案 |
|---|---|---|---|---|
| `TRIGGER` | 探测得到 | **不探测**，直接读缓存 | 保持不变（0） | G1 / G2 / G5 / G6 |
| `APP_SYNC` | 探测得到 | `failCount < 3` 时重探 | 每次重探仍是降级则 +1 | 重探成功 → 升 `TRIGGER`；3 次后同 `NONE` |
| `NONE` | 探测得到 | `failCount < 3` 时重探 | 同上 | 同上 |

**探测失败的定义**：`detect()` 抛异常，或返回的档位比缓存更低。
返回更高档（`NONE → APP_SYNC`）时 `failCount` 归零 —— 说明环境修好了，重新开始计数。

### 2.3.4 可观测性

每次探测（不论成败）记一条 `Log.i`：`fts detect -> <mode> (failCount=<n>, sqlv=<v>)`。
**不记任何用户内容。** 这样真机排查时，日志里能直接看出"探了几次、每次什么结论"。

---


## 3. 表与触发器（照 C0.2 §2.6，逐字实现）

```sql
CREATE VIRTUAL TABLE IF NOT EXISTS zhuli_memory_fts
  USING fts4(search_text, tokenize=simple);

CREATE TRIGGER IF NOT EXISTS zhuli_memory_fts_ai
AFTER INSERT ON zhuli_memory_item BEGIN
  INSERT INTO zhuli_memory_fts(rowid, search_text) VALUES (new.id, new.search_text);
END;

CREATE TRIGGER IF NOT EXISTS zhuli_memory_fts_au
AFTER UPDATE OF search_text, status ON zhuli_memory_item BEGIN
  DELETE FROM zhuli_memory_fts WHERE rowid = old.id;
  INSERT INTO zhuli_memory_fts(rowid, search_text)
    SELECT new.id, new.search_text WHERE new.status <> 'DELETED';
END;

CREATE TRIGGER IF NOT EXISTS zhuli_memory_fts_ad
AFTER DELETE ON zhuli_memory_item BEGIN
  DELETE FROM zhuli_memory_fts WHERE rowid = old.id;
END;
```

**两个必须照做的点**（都是实测逼出来的）：

1. **不用 `'delete'` 特殊命令**。在普通 FTS4 表上执行
   `INSERT INTO fts(fts,rowid,search_text) VALUES('delete', old.id, ...)` 会报 `SQL logic error`。
   改用 `DELETE FROM fts WHERE rowid=?`。
2. **`AFTER UPDATE OF search_text, status`**，不是 `AFTER UPDATE`。
   否则每次 `times_retrieved++`、`confidence` 微调都触发一次 FTS 删+插，白烧 IO。

---

## 4. 三档行为差异（写清楚，别让实现者猜）

| 动作 | `TRIGGER` | `APP_SYNC` | `NONE` |
|---|---|---|---|
| 插入记忆 | 触发器自动 | `MemoryStore.insert` 事务内手动 `INSERT INTO fts` | 不写 FTS |
| 更新 | 触发器自动（仅 search_text/status） | Store 内手动 `DELETE` + `INSERT` | 不写 |
| 软删 | 触发器自动摘掉 | 手动 `DELETE` | 不写 |
| 恢复 | 触发器自动挂回 | 手动 `INSERT` | 不写 |
| 检索 | `MATCH` | `MATCH` | `LIKE` |

**`APP_SYNC` 的同步必须与主写入同一个事务** —— 分两个事务会出现"记忆写进去了、索引没写"的裂口。

---

## 5. 存量重建（迁移期专用路径）

**迁移期不靠触发器**：2 万行逐行触发 FTS 写入，比一次性灌慢一个数量级（C0.2 §2.6 已实测）。

```
1. 不建触发器（此时 ftsMode 已探测，但先不建 TRIGGER）
2. 灌 item（迁移主体）
3. 一次性：INSERT INTO zhuli_memory_fts(rowid, search_text)
           SELECT id, search_text FROM zhuli_memory_item WHERE status <> 'DELETED'
4. 校验：COUNT(fts) == COUNT(item WHERE status<>'DELETED')
5. 建触发器
```

**顺序不能反**：先建触发器再灌数据，每行都会触发一次 FTS 写入，2 万行 = 2 万次 × 2（删+插）。

### 5.1 运行期重建（`rebuildFts`）

用于"索引与数据失配"的修复：

```
DELETE FROM zhuli_memory_fts;                              -- 清空
INSERT INTO zhuli_memory_fts(rowid, search_text)
  SELECT id, search_text FROM zhuli_memory_item WHERE status <> 'DELETED';
SELECT COUNT(*) ... 与源表比对
```

**重建期间必须挡住写入**（Store 的写方法加锁），否则重建会丢掉期间新增的行。

---

## 6. 一致性验证（三道）

| # | 检查 | SQL / 方法 | 频率 |
|---|---|---|---|
| V1 | 行数一致 | `COUNT(fts) == COUNT(item WHERE status<>'DELETED')` | 迁移末尾 + 每次自检 |
| V2 | 抽样内容一致 | 随机 20 行，比对 `fts.search_text` 与 `item.search_text` | 自检 |
| V3 | 检索可用 | 取一条记忆的 2 字词做 `MATCH`，必须命中它自己 | 自检 |

**V3 是最有说服力的**：行数对得上但索引全是空的（`search_text=''`），V1/V2 可能漏，V3 一定露。

---

## 7. 检索衔接（FTS 与 LIKE 怎么统一）

### 7.1 查询构造

```
用户输入 "杭州西湖"
  → MemoryText.norm       → "杭州西湖"
  → MemoryText.queryExpr  → "\"杭州\" OR \"州西\" OR \"西湖\""
  → TRIGGER/APP_SYNC 档：WHERE zhuli_memory_item.id IN (
        SELECT rowid FROM zhuli_memory_fts WHERE zhuli_memory_fts MATCH ?
    )
  → NONE 档：WHERE search_text LIKE '%' || ? || '%' ESCAPE '\'   （likeEscape 已实现）
```

### 7.2 四个约束不能丢

无论哪一档，检索都必须同时带：

1. `status IN ('ACTIVE','CANDIDATE')`（不搜已删/已过期）
2. `scope_type/scope_id IN (允许的 scope)`（作用域隔离）
3. `sensitivity <= 1`（SECRET 不落库，这里只是防御）
4. 生效区间：`(LB) <= now AND ((UB) = 0 OR now < (UB))`（`MemoryText.LB_SQL` / `UB_SQL`）

**FTS 只负责"字面命中"，不负责过滤**。把过滤写进 FTS 查询会漏掉 `NONE` 档。

### 7.3 排序

`MemoryRanker` 的排序规则不变（字面/实体/语义/近期加权）。
FTS 只提供 `match` 信号（是否命中），分值与 B1-1B 前一致。

---

## 8. 不可用时的降级（`NONE`）

| 项 | 行为 |
|---|---|
| 写入 | 完全不受影响（不写 FTS） |
| 检索 | `LIKE '%kw%'`，`MemoryText.likeEscape` 转义 `% _ \` |
| 性能 | 2 万行全表扫描，实测预计 20–40ms（可接受，因为 `idx_mi_slot` 会先缩小范围） |
| **可观察性** | 见下方"降级提示的落地方案"：记忆页顶部提示 + 自检面板一项，二者都读同一个 `ftsMode` |
| 日志 | 每次降级探测记一条 `Log.w`，**不记用户内容** |

**用户要求"FTS 故障时不能假装检索成功"**：所以 `NONE` 档必须**在 UI 上可见**，
而不是悄悄换成 LIKE 让用户以为全文检索还正常。**不得为绕过白名单而删除该提示。**

#### 8.1 降级提示的落地方案（审批前定点明确，第四处口径）

| # | 落地点 | 具体组件 | 是否需要改 | 显示内容 |
|---|---|---|---|---|
| 1 | 记忆页顶部横幅 | `bridge/ZhuliMemoryPage.kt`（已有文件） | **需要修改**：在列表顶部渲染横幅，仅在 `ftsMode == NONE` 时出现；以 `Modifier.testTag(FtsProbe.BANNER_TEST_TAG)` 标记，文案只取 `FtsProbe.degradedBannerText(context)` | 默认文案"当前为简化检索（关键词精确匹配）"，最终措辞由 P-02 决定；**UI 内不得内联第二份文案** |
| 2 | 自检面板状态项 | `bridge/ZhuliSelfCheckData.kt`（已有文件） | **需要修改**：在 `collect()` 里增加一条 `ZhuliSelfCheck.Item`（记忆组，label=`FTS`，按档位给 OK/WARN），状态文本只取 `FtsProbe.modeStatusText(context, mode)` | `TRIGGER`=正常 / `APP_SYNC`=应用同步 / `NONE`=不可用，走 LIKE；**不得另写文案** |
| 3 | 自检页/自检屏渲染 | `ZhuliSelfCheckPage.kt` / `ZhuliSelfCheckScreen.kt` | **不改**：它们按 `List<Item>` 泛型渲染，新增一条数据即可显示 | — |
| 4 | 档位与文案来源 | `memory/FtsProbe.kt`（A-01 已列新增） | 不新增文件；提供 `cachedMode(context)`、`degradedBannerText(context)`、`modeStatusText(context, mode)` 与 `BANNER_TEST_TAG`，供 1/2/测试共用 | 与迁移报告 `ftsMode` 同源，禁止 UI 自行猜；P-02 定稿只改这里的文案常量 |

**回答 P0-1 的四个问题**：① 提示在**记忆页顶部横幅**（不是新建页面）；② **需要**改 `ZhuliMemoryPage.kt`（仅为此横幅；E-15 显示来源不需要改它）；③ **需要**改 `ZhuliSelfCheckData.kt`，不需要改 `ZhuliSelfCheckPage/Screen`；④ **需要**扩展 A-01 生产白名单，从 10 改为 **12**（4 新增 + 8 修改），这 2 个都是**已有文件、不是新增文件**。

**测试与验收（第九轮定点补充：UI 可见性闭环）**：

- **不能冒充 UI 测试的证据**：`ZhuliMemoryPage` 横幅与自检状态是 Compose 渲染结果。`app/src/test` 没有
  `androidx.ui.test.junit4`，`SelfCheckTest` 只验数据项、D-13 / `MemoryFtsModeTest` 只验文案纯函数，
  三者都**不能证明横幅真的显示**。不得再用"纯函数通过"代替 A-06 验收。
- **真正的显示断言并入现有 E-01，不新增编号**：`app/src/androidTest` 已具备 `androidx.ui.test.junit4`、
  Espresso、Compose BOM 与 `ui-test-manifest`；用 `createComposeRule()` 直接渲染
  `ZhuliMemoryScreen()` / `ZhuliSelfCheckPage()`，通过写入 `memory.fts.*` 缓存键固定档位
  （`failCount>=3` + 新鲜 `stamp` + 匹配的 `dbv/sqlv/vc`，不 mock `detect()`），断言：
  ① `NONE` → 带 `FtsProbe.BANNER_TEST_TAG` 的横幅 `assertIsDisplayed()` 且文本等于
  `FtsProbe.degradedBannerText(context)`；② `TRIGGER` → 该 tag `assertDoesNotExist()`；
  ③ `APP_SYNC` → 无 NONE 专属横幅，自检页显示 `FtsProbe.modeStatusText(context, APP_SYNC)`。
  三档断言与"记忆列表可读 + E-15 来源正确"同属 **E-01**（层从 `Robo` 改为 **Instrumented 自动**）。
- **分类口径**：测试总数仍 **98**（A14+B36+C17+D19+E12）；自动化总数仍 **93**，
  但细分为 **纯 JVM/Robolectric 92 + 设备 instrumented 自动 1（E-01）**，真机人工仍 **5**。
- **P-02 文案唯一来源**：`degradedBannerText/modeStatusText` 是 `FtsProbe` 的纯函数；
  UI 只调用、不内联，测试用同一函数取期望值，P-02 定稿只改函数内常量。
- **真机人工**：D-14 的 D2 在设备上目视核对"档位 ↔ 横幅 ↔ 自检状态"，见 §10。

---

## 9. 性能与体积

| 指标 | 预估值 | 依据 |
|---|---|---|
| FTS 表体积 | 约 0.6–0.9 × `search_text` 总长 | FTS4 的倒排索引 ≈ 原文 × 0.7 |
| 2 万行增量 | 约 8–12 MB | `search_text` 平均 60 字符 × 2 万 |
| 插入开销 | +0.2ms/行（TRIGGER 档） | 一次额外 INSERT |
| 检索开销 | 2–5ms（MATCH）vs 20–40ms（LIKE） | 预估，需设备实测 |

**体积结论**：可接受，但必须在 C1-B 验收时记录实测值 —— 如果超过 20MB，考虑只索引 `subject` + `value` 而非整个 `content`。

---

## 10. 设备验证清单（Robolectric 不能代替）

Robolectric 用自己打包的 SQLite，与目标 ROM 的 `libsqlite.so` **不是同一个二进制**
（`MemoryFtsRobolectricTest` 类注释已自述）。所以以下必须在真机跑：

| # | 项 | 判定 |
|---|---|---|
| D1 | `fts4` 模块存在 | `SELECT 1 FROM pragma_compile_options WHERE compile_options LIKE '%FTS4%'` |
| D2 | `detect()` 返回的档位 + UI 一致性目视 | 记录实际值（努比亚 Z70 Ultra 预期 `NONE` 或 `APP_SYNC`）；同时肉眼核对记忆页横幅有无、自检状态文字与档位一致（`NONE` 必须有横幅，`TRIGGER`/`APP_SYNC` 不得有 NONE 横幅） |
| D3 | 触发器能否建 | 建 3 个触发器后 `sqlite_master` 有 3 行 |
| D4 | 插入后 FTS 是否多一行 | `TRIGGER` 档必须同步 |
| D5 | 中文检索命中 | 造一条"杭州西湖"，搜"西湖"必须命中 |
| D6 | `NONE` 档 LIKE 命中 | 同上，走 LIKE 路径 |
| D7 | 2 万行迁移耗时 | 记录秒数 |
| D8 | 库体积变化 | 记录迁移前后文件大小 |

**D2 是关键**：努比亚 ROM 连 FTS5 trigram 都建不出来，FTS4 也可能 `NONE`。
如果真机是 `NONE`，那么"FTS 完整实现"在用户设备上的实际收益是 **0** —— 这一点必须在批准前说清楚，
不能让负责人以为做完就有全文检索。

---

## 11. 与 `inbox_fts` 的关系（别搞混）

| | `inbox_fts` | `zhuli_memory_fts` |
|---|---|---|
| 服务对象 | 收件箱原始消息 | 记忆条目 |
| 技术 | FTS5 + trigram | FTS4 + simple + bigram |
| 内容列 | `title` + `text`（原文） | `search_text`（预处理后的双字串） |
| 建不出时 | 静默放弃，走 LIKE（`InboxDatabase.kt:294-305`） | 走 `NONE` 档，**UI 可见提示** |
| 本批是否改 | **否** | 新建 |

两者**共存但不互相引用**。`inbox_fts` 的建表失败处理不需要改。

---

## 12. 本批不做

- 不统一两个 FTS 的技术方案（属 C2）；
- 不做 FTS 的增量重建/差异修复（`rebuildFts` 是全量）；
- 不做多语言分词（`simple` tokenizer + bigram 已覆盖中英文的字符级匹配）；
- 不把 FTS 用于向量检索（那是 `MemoryEmbedding` 的职责）。
