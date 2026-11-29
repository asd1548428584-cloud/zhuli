package com.zhuli.memory

import android.database.sqlite.SQLiteDatabase

/**
 * v17 记忆表的 DDL 与自愈入口（C0.2 §2、方案 §4）。
 *
 * **职责边界（第三轮 B-1 裁定）**：拆成三个入口，而不是一个 `ensureAll`。
 * v4.2.1 原文只有一个 `ensureAll(db, prefs, ...)`，但 `onOpen` 里只有 `db` 没有 `prefs`，
 * 且 `onCreate/onUpgrade` 的上下文各不相同 —— 一个函数吃不下，会写出
 * "只建 FTS 不建基表"这种半截实现。
 *
 * - [ensureStructure]：6 张基表 + 12 个普通索引。`onCreate` / `onUpgrade` / `onOpen` 都用它。
 * - [ensureUniqueIndexes]：3 个唯一索引。单独拆是因为**迁移时要先灌数据再建**（有唯一冲突要报错回滚），
 *   而新装和升级到 v17 的空表阶段可以直接建。
 * - FTS（建虚拟表 / 触发器 / 重建）不在本批 —— 它需要 `ftsMode` 与 `SharedPreferences`，
 *   属 B1-3，届时在本文件增补 `ensureFts`。
 *
 * 所有语句都是 `IF NOT EXISTS`：重复执行无副作用，中断后下次打开自动补齐。
 */

// ---------------------------------------------------------------- 表名 / 列名

const val T_MEM_ITEM = "zhuli_memory_item"
const val T_MEM_SOURCE = "zhuli_memory_source"
const val T_MEM_EVIDENCE = "zhuli_memory_evidence"
const val T_MEM_RELATION = "zhuli_memory_relation"
const val T_MEM_REVISION = "zhuli_memory_revision"
const val T_MEM_ENTITY = "zhuli_memory_entity"

// FTS（C1-B3）：只操作 zhuli_memory_fts 及其三个触发器，绝不触碰 inbox_fts。
const val T_MEM_FTS = "zhuli_memory_fts"
const val T_MEM_FTS_AI = "zhuli_memory_fts_ai"
const val T_MEM_FTS_AU = "zhuli_memory_fts_au"
const val T_MEM_FTS_AD = "zhuli_memory_fts_ad"

private const val FTS_DDL =
    "CREATE VIRTUAL TABLE IF NOT EXISTS $T_MEM_FTS USING fts4(search_text, tokenize=simple)"
private const val FTS_AI_DDL =
    "CREATE TRIGGER IF NOT EXISTS $T_MEM_FTS_AI AFTER INSERT ON $T_MEM_ITEM BEGIN " +
        "INSERT INTO $T_MEM_FTS(rowid, search_text) VALUES(new.id, new.search_text); END"
private const val FTS_AU_DDL =
    "CREATE TRIGGER IF NOT EXISTS $T_MEM_FTS_AU AFTER UPDATE OF search_text, status ON $T_MEM_ITEM BEGIN " +
        "DELETE FROM $T_MEM_FTS WHERE rowid = old.id; " +
        "INSERT INTO $T_MEM_FTS(rowid, search_text) " +
        "SELECT new.id, new.search_text WHERE new.status <> 'DELETED'; END"
private const val FTS_AD_DDL =
    "CREATE TRIGGER IF NOT EXISTS $T_MEM_FTS_AD AFTER DELETE ON $T_MEM_ITEM BEGIN " +
        "DELETE FROM $T_MEM_FTS WHERE rowid = old.id; END"

object MemorySchema {

    /** 6 张基表（FTS 表不在内，见类注释）。 */
    val BASE_TABLES: List<String> = listOf(
        T_MEM_ITEM, T_MEM_SOURCE, T_MEM_EVIDENCE, T_MEM_RELATION, T_MEM_REVISION, T_MEM_ENTITY,
    )

    /** 12 个普通索引。 */
    val NORMAL_INDEXES: List<String> = listOf(
        "idx_mi_slot", "idx_mi_scope", "idx_mi_type_time", "idx_mi_observed", "idx_mi_source",
        "idx_ms_ref",
        "idx_mev_source",
        "idx_mr_from", "idx_mr_to",
        "idx_mrev_mem", "idx_mrev_at",
        "idx_me_entity",
    )

    /** 3 个唯一索引。迁移路径上必须先灌数据、预检、再建。 */
    val UNIQUE_INDEXES: List<String> = listOf(
        "idx_mi_dedupe", "idx_ms_dedupe", "idx_mev_primary",
    )

    /**
     * 建 6 张基表 + 普通索引；`withUnique` 为真时连唯一索引一起建。
     *
     * 新装（`onCreate`）与 v16 升 v17 的空表阶段用 `withUnique = true`；
     * 迁移路径（B1-3）用 `false`，灌完数据再单独调 [ensureUniqueIndexes]。
     */
    fun createAll(db: SQLiteDatabase, withUnique: Boolean = true) {
        ensureStructure(db)
        if (withUnique) ensureUniqueIndexes(db)
    }

    /**
     * 6 张基表 + 12 个普通索引。**纯增量**：不 DROP、不 ALTER 任何已有表。
     *
     * 老库（v16）调用它只会多出 6 张空表，`inbox` / `zhuli_fact` 等一概不动。
     */
    fun ensureStructure(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $T_MEM_ITEM (
                id                  INTEGER PRIMARY KEY AUTOINCREMENT,
                memory_type         TEXT    NOT NULL,
                subject             TEXT    NOT NULL,
                subject_key         TEXT    NOT NULL,
                predicate           TEXT    NOT NULL,
                qualifier_key       TEXT    NOT NULL DEFAULT '',
                value               TEXT    NOT NULL,
                content             TEXT    NOT NULL,
                normalized_content  TEXT    NOT NULL,
                dedupe_key          TEXT    NOT NULL,
                slot_hash           TEXT    NOT NULL DEFAULT '',
                search_text         TEXT    NOT NULL DEFAULT '',
                status              TEXT    NOT NULL,
                cardinality         TEXT    NOT NULL DEFAULT 'SINGLE',
                confidence          REAL    NOT NULL DEFAULT 0.5,
                confidence_basis    TEXT    NOT NULL,
                source_id           INTEGER NOT NULL DEFAULT 0,
                scope_type          TEXT    NOT NULL,
                scope_id            TEXT    NOT NULL DEFAULT '',
                sensitivity         INTEGER NOT NULL DEFAULT 0,
                event_start         INTEGER NOT NULL DEFAULT 0,
                event_end           INTEGER NOT NULL DEFAULT 0,
                valid_from          INTEGER NOT NULL DEFAULT 0,
                valid_until         INTEGER NOT NULL DEFAULT 0,
                observed_at         INTEGER NOT NULL,
                recorded_at         INTEGER NOT NULL,
                updated_at          INTEGER NOT NULL,
                last_confirmed_at   INTEGER NOT NULL DEFAULT 0,
                invalidated_at      INTEGER NOT NULL DEFAULT 0,
                time_confidence     TEXT    NOT NULL DEFAULT 'NONE',
                superseded_by       INTEGER NOT NULL DEFAULT 0,
                revision            INTEGER NOT NULL DEFAULT 1,
                extractor           TEXT    NOT NULL DEFAULT '',
                legacy_kind         TEXT    NOT NULL DEFAULT '',
                payload_json        TEXT    NOT NULL DEFAULT '',
                deleted_at          INTEGER NOT NULL DEFAULT 0,
                pre_delete_status   TEXT    NOT NULL DEFAULT '',
                times_reinforced    INTEGER NOT NULL DEFAULT 0,
                times_retrieved     INTEGER NOT NULL DEFAULT 0,
                last_used_at        INTEGER NOT NULL DEFAULT 0
            )
            """
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $T_MEM_SOURCE (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                source_type     TEXT    NOT NULL,
                ref_table       TEXT    NOT NULL DEFAULT '',
                ref_id          TEXT    NOT NULL DEFAULT '',
                ref_sub_id      TEXT    NOT NULL DEFAULT '',
                independent_key TEXT    NOT NULL,
                excerpt         TEXT    NOT NULL DEFAULT '',
                content_hash    TEXT    NOT NULL DEFAULT '',
                trust           INTEGER NOT NULL DEFAULT 1,
                captured_at     INTEGER NOT NULL,
                created_at      INTEGER NOT NULL,
                purged_at       INTEGER NOT NULL DEFAULT 0
            )
            """
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $T_MEM_EVIDENCE (
                memory_id     INTEGER NOT NULL,
                source_id     INTEGER NOT NULL,
                role          TEXT    NOT NULL DEFAULT 'SUPPORTING',
                first_seen_at INTEGER NOT NULL,
                last_seen_at  INTEGER NOT NULL,
                seen_count    INTEGER NOT NULL DEFAULT 1,
                PRIMARY KEY(memory_id, source_id)
            )
            """
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $T_MEM_RELATION (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                from_id    INTEGER NOT NULL,
                to_id      INTEGER NOT NULL,
                relation   TEXT    NOT NULL,
                note       TEXT    NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                UNIQUE(from_id, to_id, relation)
            )
            """
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $T_MEM_REVISION (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                memory_id   INTEGER NOT NULL,
                revision_no INTEGER NOT NULL,
                change_kind TEXT    NOT NULL,
                before_json TEXT    NOT NULL DEFAULT '',
                after_json  TEXT    NOT NULL DEFAULT '',
                reason      TEXT    NOT NULL DEFAULT '',
                source_id   INTEGER NOT NULL DEFAULT 0,
                actor       TEXT    NOT NULL,
                created_at  INTEGER NOT NULL,
                UNIQUE(memory_id, revision_no)
            )
            """
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $T_MEM_ENTITY (
                memory_id INTEGER NOT NULL,
                entity_id INTEGER NOT NULL,
                role      TEXT    NOT NULL DEFAULT 'SUBJECT',
                PRIMARY KEY(memory_id, entity_id, role)
            )
            """
        )

        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mi_slot ON $T_MEM_ITEM(subject_key, predicate, qualifier_key, status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mi_scope ON $T_MEM_ITEM(scope_type, scope_id, status, memory_type)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mi_type_time ON $T_MEM_ITEM(memory_type, status, valid_until, event_start)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mi_observed ON $T_MEM_ITEM(status, observed_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mi_source ON $T_MEM_ITEM(source_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ms_ref ON $T_MEM_SOURCE(source_type, ref_table, ref_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mev_source ON $T_MEM_EVIDENCE(source_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mr_from ON $T_MEM_RELATION(from_id, relation)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mr_to ON $T_MEM_RELATION(to_id, relation)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mrev_mem ON $T_MEM_REVISION(memory_id, revision_no)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mrev_at ON $T_MEM_REVISION(created_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_me_entity ON $T_MEM_ENTITY(entity_id)")
    }

    /**
     * 3 个唯一索引。
     *
     * 都是 `CREATE UNIQUE INDEX`，不是表内 `UNIQUE(...)` 子句 —— 因为
     * `idx_mi_dedupe` / `idx_mev_primary` 带 `WHERE`，表内约束表达不了部分唯一性。
     *
     * 在已有数据的库上建这三个索引可能抛 `SQLiteConstraintException`
     * （有重复值）。迁移路径必须先预检、再建，冲突时整体回滚 —— 这属 B1-3。
     */
    fun ensureUniqueIndexes(db: SQLiteDatabase) {
        // 只约束"仍然活着"的重复值；历史版本不参与，
        // 否则用户删掉一条后再提一次同样的值会被数据库挡住。
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_mi_dedupe ON $T_MEM_ITEM(dedupe_key) " +
                "WHERE status IN ('ACTIVE', 'CANDIDATE')"
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_ms_dedupe ON $T_MEM_SOURCE" +
                "(source_type, ref_table, ref_id, ref_sub_id, content_hash)"
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_mev_primary ON $T_MEM_EVIDENCE(memory_id) " +
                "WHERE role = 'PRIMARY'"
        )
    }

    /** 表是否存在（含视图/虚拟表，`type IN ('table','view')`）。 */
    fun tableExists(db: SQLiteDatabase, name: String): Boolean {
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name = ? LIMIT 1",
            arrayOf(name),
        ).use { c -> return c.moveToFirst() }
    }

    /** 索引是否存在。 */
    fun indexExists(db: SQLiteDatabase, name: String): Boolean {
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ? LIMIT 1",
            arrayOf(name),
        ).use { c -> return c.moveToFirst() }
    }

    /** 已存在的基表数量（0..6）。自检与测试用。 */
    fun existingBaseTableCount(db: SQLiteDatabase): Int =
        BASE_TABLES.count { tableExists(db, it) }

    // ------------------------------------------------------------ FTS（C1-B3）
    // 顶层函数与成员入口等价，便于调用方按风格选用。

    const val T_MEM_FTS = com.zhuli.memory.T_MEM_FTS

    fun ensureFts(db: SQLiteDatabase, mode: FtsMode) = com.zhuli.memory.ensureFts(db, mode)

    fun rebuildFts(db: SQLiteDatabase) = com.zhuli.memory.rebuildFts(db)

    fun verifyFts(db: SQLiteDatabase): Boolean = com.zhuli.memory.verifyFts(db)
}

// ---------------------------------------------------------------- FTS（C1-B3）

/**
 * 按档位把 FTS 对象调整到目标状态：
 * - [FtsMode.TRIGGER]：建虚拟表 + 三个触发器；
 * - [FtsMode.APP_SYNC]：只建虚拟表（先摘掉可能残留的三个触发器，应用层自己同步）；
 * - [FtsMode.NONE]：不建任何 `zhuli_memory_fts%` 对象，只清本模块自己的表和三个触发器。
 *
 * 全部使用 IF NOT EXISTS / IF EXISTS，重复执行无副作用；不碰 inbox_fts。
 */
fun ensureFts(db: SQLiteDatabase, mode: FtsMode) {
    when (mode) {
        FtsMode.TRIGGER -> {
            db.execSQL(FTS_DDL)
            db.execSQL(FTS_AI_DDL)
            db.execSQL(FTS_AU_DDL)
            db.execSQL(FTS_AD_DDL)
        }
        FtsMode.APP_SYNC -> {
            db.execSQL("DROP TRIGGER IF EXISTS $T_MEM_FTS_AI")
            db.execSQL("DROP TRIGGER IF EXISTS $T_MEM_FTS_AU")
            db.execSQL("DROP TRIGGER IF EXISTS $T_MEM_FTS_AD")
            db.execSQL(FTS_DDL)
        }
        FtsMode.NONE -> {
            db.execSQL("DROP TRIGGER IF EXISTS $T_MEM_FTS_AI")
            db.execSQL("DROP TRIGGER IF EXISTS $T_MEM_FTS_AU")
            db.execSQL("DROP TRIGGER IF EXISTS $T_MEM_FTS_AD")
            db.execSQL("DROP TABLE IF EXISTS $T_MEM_FTS")
        }
    }
}

/** 全量重建：清空后一次性灌入未删除的记忆，行数不一致时抛异常。 */
fun rebuildFts(db: SQLiteDatabase) {
    db.execSQL("DELETE FROM $T_MEM_FTS")
    db.execSQL(
        "INSERT INTO $T_MEM_FTS(rowid, search_text) " +
            "SELECT id, search_text FROM $T_MEM_ITEM WHERE status <> 'DELETED'"
    )
    val ftsCount = countFts(db, "SELECT COUNT(*) FROM $T_MEM_FTS")
    val srcCount = countFts(db, "SELECT COUNT(*) FROM $T_MEM_ITEM WHERE status <> 'DELETED'")
    if (ftsCount != srcCount) {
        throw IllegalStateException(
            "zhuli_memory_fts rebuild mismatch: fts=$ftsCount source=$srcCount"
        )
    }
}

/** FTS 表不存在返回 false；存在则比对行数。 */
fun verifyFts(db: SQLiteDatabase): Boolean {
    if (!MemorySchema.tableExists(db, T_MEM_FTS)) return false
    return runCatching {
        countFts(db, "SELECT COUNT(*) FROM $T_MEM_FTS") ==
            countFts(db, "SELECT COUNT(*) FROM $T_MEM_ITEM WHERE status <> 'DELETED'")
    }.getOrDefault(false)
}

private fun countFts(db: SQLiteDatabase, sql: String): Long =
    db.rawQuery(sql, null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
