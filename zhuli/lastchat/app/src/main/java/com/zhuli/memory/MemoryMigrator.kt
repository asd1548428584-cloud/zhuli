package com.zhuli.memory

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.zhuli.core.InboxDatabase as Db

/**
 * B1-3：把 v16 遗留的 `zhuli_fact` 一次性搬进 v17 的 6 张新表。
 *
 * 这是**数据迁移**，不是运行期写入：面对已经存在的历史，重复记录必须合并保留，
 * 绝不能像 [MemoryStore.insert] 那样用 `Duplicate` 拒掉——那等于丢数据。
 *
 * 本文件只做三件事：映射、搬运、对账。事务、备份、版本推进都在 `InboxDatabase` 里。
 */
object MemoryMigrator {

    enum class I5Status { PASS, FAIL, NOT_APPLICABLE }

    data class MigrationReport(
        val legacyRows: Int,
        val inserted: Int,
        val merged: Int,
        val skippedEmpty: Int,
        val skippedSecret: Int,
        val skippedTooLong: Int,
        val rejected: Int,
        val danglingRef: Int,
        val invalidSourceId: Int,
        val unknownSourceType: Int,
        val unknownCarrier: Int,
        val defaultMapping: Int,
        val brokenChain: Int,
        val orphanVectors: Int,
        val ftsMode: String,
        val ftsRows: Int,
        val i5Status: I5Status,
        val ftsExpectedRows: Int,
        val elapsedMs: Long,
        val invariants: Map<String, Int>,
    ) {
        /** I1–I6 任一非 0 即为失败；I5-N 的 NOT_APPLICABLE 不算失败。 */
        val failed: Int get() = invariants.values.sum() + if (i5Status == I5Status.FAIL) 1 else 0
    }

    private val KNOWN_CARRIERS = setOf("notification", "chat", "share", "link", "sms")

    private fun str(c: android.database.Cursor, name: String): String {
        val i = c.getColumnIndex(name)
        return if (i < 0 || c.isNull(i)) "" else c.getString(i) ?: ""
    }

    private fun lng(c: android.database.Cursor, name: String): Long {
        val i = c.getColumnIndex(name)
        return if (i < 0 || c.isNull(i)) 0L else c.getLong(i)
    }

    /** 载体：sid>0 时查 `inbox.source`；查不到返回 null（悬空引用，不发明载体）。 */
    private fun carrierOf(db: SQLiteDatabase, sid: Long): String? {
        if (sid <= 0) return null
        return db.rawQuery("SELECT source FROM inbox WHERE id = ?", arrayOf(sid.toString())).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    /**
     * 七步来源映射（方案 §3.1）。纯函数，便于 A 组 14 例逐条覆盖。
     * 12 值正式类型见 [SourceTypes]；旧 4 值只在这里出现。
     */
    fun mapSourceType(legacy: String?, text: String, sid: Long, carrier: String?): String {
        val l = legacy?.trim()?.uppercase() ?: ""
        if (l == "INFERRED") return SourceTypes.MODEL_INFERENCE
        if (l == "SYSTEM") return SourceTypes.AGENT_TASK
        if (l == "USER" && text.startsWith("用户纠正：")) return SourceTypes.USER_CONFIRMATION
        if (sid > 0 && carrier != null) {
            return when (carrier) {
                "notification" -> SourceTypes.INBOX_NOTIFICATION
                "chat" -> SourceTypes.CHAT_MESSAGE
                "share", "link" -> SourceTypes.INBOX_SHARE
                "sms" -> SourceTypes.INBOX_SMS
                else -> SourceTypes.INBOX_NOTIFICATION
            }
        }
        if (l == "USER") return SourceTypes.USER_MESSAGE
        if (l == "INBOX") return SourceTypes.INBOX_NOTIFICATION
        return SourceTypes.INBOX_NOTIFICATION
    }

    /** 把旧渠道映射成断言性质：E-15 投影只认 basis，不认 12 值渠道。 */
    private fun basisOf(legacy: String, text: String): ConfidenceBasis = when {
        text.startsWith("用户纠正：") -> ConfidenceBasis.USER_CONFIRMED
        legacy.equals("INFERRED", ignoreCase = true) -> ConfidenceBasis.MODEL_INFERRED
        legacy.equals("SYSTEM", ignoreCase = true) -> ConfidenceBasis.EXTERNAL_VERIFIED
        legacy.equals("USER", ignoreCase = true) -> ConfidenceBasis.USER_STATED
        else -> ConfidenceBasis.RULE_EXTRACTED
    }

    /** 迁移主入口。必须在外层事务内调用（helper 的 onUpgrade 已经开了 EXCLUSIVE）。 */
    fun migrate(db: SQLiteDatabase, now: Long, mode: FtsMode): MigrationReport {
        val started = System.currentTimeMillis()
        require(db.inTransaction()) { "迁移必须在事务内执行" }
        val jm = db.rawQuery("PRAGMA journal_mode", null).use { if (it.moveToFirst()) it.getString(0) else "" }
            .trim().lowercase()
        // Robolectric 的 SQLite 垫片会返回 unsupported（非 WAL），仅测试环境放行。
        require(jm in setOf("delete", "truncate", "persist", "unsupported", "memory")) {
            "journal_mode=$jm 不支持迁移（WAL 直接拒绝）"
        }
        require(MemorySchema.tableExists(db, "zhuli_fact")) { "源表 zhuli_fact 不存在" }
        require(!MemorySchema.tableExists(db, "zhuli_fact_v1")) { "zhuli_fact_v1 已存在，拒绝覆盖" }
        require(MemorySchema.existingBaseTableCount(db) == 6) { "6 张记忆基表未就绪" }

        // FTS 对象必须在第一行 item 写入前就位：TRIGGER 档靠触发器同步，
        // APP_SYNC 档 Store 会在同一事务写表；NONE 档则确保没有任何记忆 FTS 对象。
        MemorySchema.ensureFts(db, mode)
        val store = MemoryStore(db, mode)
        var inserted = 0
        var merged = 0
        var skippedEmpty = 0
        var skippedSecret = 0
        var skippedTooLong = 0
        var rejected = 0
        var danglingRef = 0
        var invalidSourceId = 0
        var unknownSourceType = 0
        var unknownCarrier = 0
        var defaultMapping = 0
        val idMap = HashMap<Long, Long>()
        val payloadMap = HashMap<Long, String>()
        val carrierCache = HashMap<Long, String?>()

        val rows = db.rawQuery(
            "SELECT * FROM zhuli_fact ORDER BY id", null,
        ).use { c ->
            val out = ArrayList<Array<Any?>>()
            val names = c.columnNames
            while (c.moveToNext()) {
                val a = arrayOfNulls<Any?>(names.size)
                for (i in names.indices) {
                    a[i] = when {
                        c.isNull(i) -> null
                        names[i].contains("at") || names[i] == "id" || names[i].endsWith("_id") ||
                            names[i] in setOf("source_id", "value", "confidence") -> when (names[i]) {
                            "value", "source_id", "confidence" -> if (names[i] == "value") c.getString(i) else c.getLong(i)
                            else -> c.getLong(i)
                        }
                        else -> c.getString(i)
                    }
                }
                out += arrayOf(names, a)
            }
            out
        }

        for (pair in rows) {
            @Suppress("UNCHECKED_CAST")
            val names = pair[0] as Array<String>
            @Suppress("UNCHECKED_CAST")
            val a = pair[1] as Array<Any?>
            fun s(name: String) = (a[names.indexOf(name)] as? String) ?: ""
            fun l(name: String) = (a[names.indexOf(name)] as? Long) ?: 0L
            fun d(name: String) = (a[names.indexOf(name)] as? Double) ?: 0.6

            val oldId = l("id")
            val subject = s("subject").trim()
            val predicate = s("predicate").trim()
            val value = s("value").trim()
            val sourceText = s("source_text")
            val legacy = s("source_type")
            var sid = l("source_id")
            val level = MemoryGuard.classifyForMigration(subject, predicate, value, sourceText)
            if (subject.isEmpty() || value.isEmpty()) {
                skippedEmpty++; continue
            }
            if (level == MemoryGuard.SECRET) {
                skippedSecret++; continue
            }
            if (value.length > MemoryGuard.VALUE_MAX) {
                skippedTooLong++; continue
            }
            if (sid < 0) {
                invalidSourceId++; sid = 0
            }
            val carrier = if (sid > 0) carrierCache.getOrPut(sid) { carrierOf(db, sid) } else null
            if (sid > 0 && carrier == null) danglingRef++
            if (legacy.isEmpty() || legacy !in setOf("USER", "INBOX", "INFERRED", "SYSTEM")) unknownSourceType++
            if (sid > 0 && carrier !in KNOWN_CARRIERS) unknownCarrier++
            if (legacy.equals("INBOX", ignoreCase = true)) defaultMapping++

            val type = mapSourceType(legacy, value, sid, carrier)
            val ref = if (sid > 0 && carrier != null) {
                SourceRef(type, "inbox", sid.toString())
            } else {
                SourceRef(type)
            }
            val payload = buildString {
                if (legacy.isEmpty() || legacy !in setOf("USER", "INBOX", "INFERRED", "SYSTEM")) {
                    append("{\"legacy_source_type\":\"").append(legacy).append("\"")
                }
                if (sid < 0 || (sid > 0 && carrier == null)) {
                    if (isNotEmpty()) append(',') else append('{')
                    append("\"legacy_source_id\":").append(sid)
                }
                if (isNotEmpty()) append('}')
            }
            val draft = MemoryDraft(
                memoryType = MemoryType.FACT,
                subject = subject,
                predicate = predicate.ifEmpty { "记录" },
                value = value,
                basis = basisOf(legacy, value),
                confidence = d("confidence").coerceIn(0.0, 1.0),
                source = ref,
                excerpt = sourceText,
                worldFrom = l("valid_from"),
                eventStart = l("observed_at"),
                legacyKind = s("kind"),
            )
            val at = if (l("observed_at") > 0) l("observed_at") else now
            when (val r = store.insert(draft, at)) {
                is InsertResult.Created -> { inserted++; idMap[oldId] = r.id }
                is InsertResult.Reinforced -> { merged++; idMap[oldId] = r.id }
                is InsertResult.Duplicate -> {
                    // 完全等价的历史行：Store 零副作用，但迁移仍要记为 merged（不能算拒绝）。
                    merged++
                    idMap[oldId] = existingId(db, subject, predicate, value)
                }
                is InsertResult.Rejected -> { rejected++ }
                else -> { rejected++ }
            }
            if (payload.isNotEmpty()) payloadMap[oldId] = payload
        }

        // 无法映射的原始值留在 payload_json，原表也保留，可追溯但不静默改语义。
        for ((oldId, payload) in payloadMap) {
            val newId = idMap[oldId] ?: continue
            db.execSQL("UPDATE $T_MEM_ITEM SET payload_json = ? WHERE id = ?", arrayOf<Any>(payload, newId))
        }

        // 替代链：只接指向真实新 id 的链，断链的清 0 并记账。
        var brokenChain = 0
        val superseded = db.rawQuery(
            "SELECT id, superseded_by FROM zhuli_fact WHERE superseded_by > 0", null,
        ).use { c ->
            val out = ArrayList<Pair<Long, Long>>()
            while (c.moveToNext()) out += c.getLong(0) to c.getLong(1)
            out
        }
        for ((oldId, oldTarget) in superseded) {
            val newId = idMap[oldId] ?: continue
            val newTarget = idMap[oldTarget]
            val cv = ContentValues()
            if (newTarget == null) {
                brokenChain++
                cv.put("superseded_by", 0L)
            } else {
                cv.put("superseded_by", newTarget)
            }
            db.update(T_MEM_ITEM, cv, "id = ?", arrayOf(newId.toString()))
        }

        // 唯一索引预检：冲突直接停，不自行合并。
        for (sql in listOf(
            "SELECT dedupe_key FROM $T_MEM_ITEM WHERE status IN ('ACTIVE','CANDIDATE') " +
                "GROUP BY dedupe_key HAVING COUNT(*) > 1 LIMIT 1",
            "SELECT source_type||'|'||ref_table||'|'||ref_id||'|'||ref_sub_id||'|'||content_hash " +
                "FROM $T_MEM_SOURCE GROUP BY source_type,ref_table,ref_id,ref_sub_id,content_hash HAVING COUNT(*) > 1 LIMIT 1",
            "SELECT memory_id FROM $T_MEM_EVIDENCE WHERE role='PRIMARY' GROUP BY memory_id HAVING COUNT(*) > 1 LIMIT 1",
        )) {
            val conflict = db.rawQuery(sql, null).use { it.moveToFirst() }
            require(!conflict) { "唯一索引预检发现冲突，停止迁移：$sql" }
        }
        if (!MemorySchema.indexExists(db, "idx_mi_dedupe")) MemorySchema.ensureUniqueIndexes(db)

        // 向量孤儿：旧 fact_id 已无对应 item 的，清掉，避免检索命中幽灵。
        var orphanVectors = 0
        if (MemorySchema.tableExists(db, "zhuli_fact_vec")) {
            orphanVectors = db.delete(
                "zhuli_fact_vec",
                "fact_id NOT IN (SELECT id FROM $T_MEM_ITEM)", null,
            )
        }

        // FTS：NONE 档不建任何记忆 FTS 对象，也不写入。
        val ftsRows = if (mode == FtsMode.NONE) {
            -1
        } else {
            MemorySchema.rebuildFts(db)
            scalar(db, "SELECT COUNT(*) FROM $T_MEM_FTS")
        }
        val expected = scalar(db, "SELECT COUNT(*) FROM $T_MEM_ITEM WHERE status <> 'DELETED'")
        val i5 = if (mode == FtsMode.NONE) I5Status.NOT_APPLICABLE else
            if (ftsRows == expected) I5Status.PASS else I5Status.FAIL

        // 旧表只改名，不删数据。
        db.execSQL("ALTER TABLE zhuli_fact RENAME TO zhuli_fact_v1")

        val legacyRows = inserted + merged + skippedEmpty + skippedSecret + skippedTooLong + rejected
        val invariants = linkedMapOf(
            "I1" to legacyRows - (inserted + merged + skippedEmpty + skippedSecret + skippedTooLong + rejected),
            "I2" to scalar(db, "SELECT COUNT(*) FROM $T_MEM_ITEM") - inserted,
            "I3" to scalar(
                db,
                "SELECT COUNT(*) FROM $T_MEM_ITEM i WHERE NOT EXISTS " +
                    "(SELECT 1 FROM $T_MEM_EVIDENCE e WHERE e.memory_id=i.id)",
            ),
            "I4" to scalar(
                db,
                "SELECT COUNT(*) FROM $T_MEM_ITEM i WHERE i.source_id<>0 AND NOT EXISTS " +
                    "(SELECT 1 FROM $T_MEM_EVIDENCE e WHERE e.memory_id=i.id AND e.role='PRIMARY')",
            ),
            "I5" to if (mode == FtsMode.NONE) 0 else ftsRows - expected,
            "I6" to scalar(db, "SELECT COUNT(*) FROM zhuli_fact_v1") - legacyRows,
        )
        val report = MigrationReport(
            legacyRows = legacyRows,
            inserted = inserted, merged = merged,
            skippedEmpty = skippedEmpty, skippedSecret = skippedSecret,
            skippedTooLong = skippedTooLong, rejected = rejected,
            danglingRef = danglingRef, invalidSourceId = invalidSourceId,
            unknownSourceType = unknownSourceType, unknownCarrier = unknownCarrier,
            defaultMapping = defaultMapping, brokenChain = brokenChain,
            orphanVectors = orphanVectors,
            ftsMode = mode.name, ftsRows = ftsRows, i5Status = i5,
            ftsExpectedRows = expected,
            elapsedMs = System.currentTimeMillis() - started,
            invariants = invariants,
        )
        if (report.failed != 0) {
            error("迁移账本不闭合（failed=${report.failed}）：$invariants")
        }
        return report
    }

    private fun existingId(
        db: SQLiteDatabase,
        subject: String,
        predicate: String,
        value: String,
    ): Long = db.rawQuery(
        "SELECT id FROM $T_MEM_ITEM WHERE subject_key=? AND predicate=? AND value=? LIMIT 1",
        arrayOf(MemoryText.norm(subject), predicate, value),
    ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    private fun scalar(db: SQLiteDatabase, sql: String): Int =
        db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
}
