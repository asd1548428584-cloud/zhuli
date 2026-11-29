package com.zhuli.memory

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase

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
        // —— P1 定点修复新增的计数（只记数，不记用户内容）——
        val invalidConfidence: Int = 0,
        val unknownStatus: Int = 0,
        val vectorMigrated: Int = 0,
        val vectorMerged: Int = 0,
        val unmappedVectors: Int = 0,
        val rebuildQueued: Int = 0,
    ) {
        val failed: Int get() = invariants.values.sum() + if (i5Status == I5Status.FAIL) 1 else 0
    }

    private data class VectorStats(
        val migrated: Int,
        val merged: Int,
        val unmapped: Int,
        val orphan: Int,
        val queued: Int,
    )

    private val KNOWN_CARRIERS = setOf("notification", "chat", "share", "link", "sms")
    private val KNOWN_LEGACY_TYPES = setOf("USER", "INBOX", "INFERRED", "SYSTEM")

    private fun str(c: Cursor, name: String): String {
        val i = c.getColumnIndex(name)
        return if (i < 0 || c.isNull(i)) "" else c.getString(i) ?: ""
    }

    private fun lng(c: Cursor, name: String): Long {
        val i = c.getColumnIndex(name)
        return if (i < 0 || c.isNull(i)) 0L else c.getLong(i)
    }

    /**
     * P1-1：SQLite 的实际存储类才是读取依据。confidence 旧列声明为 REAL，
     * 但历史上可能被写成 INTEGER/TEXT；绝不能先用 getLong() 再强转 Double。
     * null / NaN / Infinity / 非数字字符串 → 明确回落到 0.6 并计数。
     */
    private fun confidenceOf(c: Cursor, name: String): Double? {
        val i = c.getColumnIndex(name)
        if (i < 0 || c.isNull(i)) return null
        val value = when (c.getType(i)) {
            Cursor.FIELD_TYPE_INTEGER, Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
            Cursor.FIELD_TYPE_STRING -> c.getString(i)?.trim()?.toDoubleOrNull()
            else -> null
        } ?: return null
        return if (value.isNaN() || value.isInfinite()) null else value
    }

    /** 载体：sid>0 时查 `inbox.source`；查不到返回 null（悬空引用，不发明载体）。 */
    private fun carrierOf(db: SQLiteDatabase, sid: Long): String? {
        if (sid <= 0) return null
        return db.rawQuery("SELECT source FROM inbox WHERE id = ?", arrayOf(sid.toString())).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    /** 七步来源映射（方案 §3.1）。纯函数，便于 A 组 14 例逐条覆盖。 */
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

    /** P1-2：旧状态逐值映射；未知值落 REJECTED（明确且保守），绝不默认 ACTIVE。 */
    private fun statusOf(raw: String?): MemoryStatus = when (raw?.trim()?.uppercase()) {
        "ACTIVE" -> MemoryStatus.ACTIVE
        "UNCONFIRMED" -> MemoryStatus.CANDIDATE
        "SUPERSEDED" -> MemoryStatus.SUPERSEDED
        "DELETED" -> MemoryStatus.DELETED
        "EXPIRED" -> MemoryStatus.EXPIRED
        "REJECTED" -> MemoryStatus.REJECTED
        else -> MemoryStatus.REJECTED
    }

    private fun basisOf(legacy: String, text: String): ConfidenceBasis = when {
        text.startsWith("用户纠正：") -> ConfidenceBasis.USER_CONFIRMED
        legacy.equals("INFERRED", ignoreCase = true) -> ConfidenceBasis.MODEL_INFERRED
        legacy.equals("SYSTEM", ignoreCase = true) -> ConfidenceBasis.EXTERNAL_VERIFIED
        legacy.equals("USER", ignoreCase = true) -> ConfidenceBasis.USER_STATED
        else -> ConfidenceBasis.RULE_EXTRACTED
    }

    /**
     * 迁移主入口。必须在外层事务内调用（helper 的 onUpgrade 已经开了 EXCLUSIVE）。
     * [skippedForTest] 仅供账本自检注入"漏处理一行"，生产调用永远传默认值。
     */
    fun migrate(
        db: SQLiteDatabase,
        now: Long,
        mode: FtsMode,
        skippedForTest: Set<Long> = emptySet(),
    ): MigrationReport {
        val started = System.currentTimeMillis()
        require(db.inTransaction()) { "迁移必须在事务内执行" }
        val jm = db.rawQuery("PRAGMA journal_mode", null).use { if (it.moveToFirst()) it.getString(0) else "" }
            .trim().lowercase()
        // Robolectric 的 SQLite 垫片会返回 unsupported / memory（非 WAL），仅测试环境放行。
        require(jm in setOf("delete", "truncate", "persist", "unsupported", "memory")) {
            "journal_mode=$jm 不支持迁移（WAL 直接拒绝）"
        }
        require(MemorySchema.tableExists(db, "zhuli_fact")) { "源表 zhuli_fact 不存在" }
        require(!MemorySchema.tableExists(db, "zhuli_fact_v1")) { "zhuli_fact_v1 已存在，拒绝覆盖" }
        require(MemorySchema.existingBaseTableCount(db) == 6) { "6 张记忆基表未就绪" }

        // P1-3：账本基准来自旧表**实际行数**，不是后续分类计数的和。
        val legacyRowsBefore = scalar(db, "SELECT COUNT(*) FROM zhuli_fact")
        val oldFactIds = HashSet<Long>()

        MemorySchema.ensureFts(db, mode)
        val store = MemoryStore(db, mode)
        var inserted = 0
        var merged = 0
        var skippedEmpty = 0
        var skippedSecret = 0
        var skippedTooLong = 0
        var rejected = 0
        var invalidConfidence = 0
        var unknownStatus = 0
        var danglingRef = 0
        var invalidSourceId = 0
        var unknownSourceType = 0
        var unknownCarrier = 0
        var defaultMapping = 0
        val processedIds = HashSet<Long>()
        val idMap = HashMap<Long, Long>()
        val payloadMap = HashMap<Long, String>()
        val carrierCache = HashMap<Long, String?>()

        val rows = db.rawQuery("SELECT * FROM zhuli_fact ORDER BY id", null).use { c ->
            val out = ArrayList<Array<Any?>>()
            val names = c.columnNames
            while (c.moveToNext()) {
                val a = arrayOfNulls<Any?>(names.size)
                for (i in names.indices) {
                    a[i] = when {
                        names[i] == "confidence" -> confidenceOf(c, names[i])  // P1-1：按真实类型读
                        c.isNull(i) -> null
                        c.getType(i) == Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                        c.getType(i) == Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                        c.getType(i) == Cursor.FIELD_TYPE_STRING -> c.getString(i)
                        else -> c.getBlob(i)
                    }
                }
                oldFactIds += (a[names.indexOf("id")] as? Long) ?: 0L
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

            val oldId = l("id")
            if (oldId in skippedForTest) continue          // 人为制造漏处理，验证 I1
            require(processedIds.add(oldId)) { "旧记录 $oldId 被重复处理，账本不可信" }

            val subject = s("subject").trim()
            val predicate = s("predicate").trim()
            val value = s("value").trim()
            val sourceText = s("source_text")
            val legacy = s("source_type")
            val rawStatus = s("status")
            val status = statusOf(rawStatus)
            if (rawStatus.uppercase() !in setOf(
                    "ACTIVE", "UNCONFIRMED", "SUPERSEDED", "DELETED", "EXPIRED", "REJECTED",
                )
            ) unknownStatus++
            val validUntil = l("valid_to")                  // P1-2：原值原语义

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

            var sid = l("source_id")
            if (sid < 0) {
                invalidSourceId++; sid = 0
            }
            val carrier = if (sid > 0) carrierCache.getOrPut(sid) { carrierOf(db, sid) } else null
            if (sid > 0 && carrier == null) danglingRef++
            if (legacy.isNotEmpty() && legacy.uppercase() !in KNOWN_LEGACY_TYPES) unknownSourceType++
            if (sid > 0 && carrier !in KNOWN_CARRIERS) unknownCarrier++
            if (legacy.equals("INBOX", ignoreCase = true)) defaultMapping++

            val confidence = (a[names.indexOf("confidence")] as? Double).let { raw ->
                when {
                    raw == null || raw.isNaN() || raw.isInfinite() -> { invalidConfidence++; 0.6 }
                    else -> raw.coerceIn(0.0, 1.0)
                }
            }
            val type = mapSourceType(legacy, value, sid, carrier)
            val ref = if (sid > 0 && carrier != null) {
                SourceRef(type, "inbox", sid.toString())
            } else {
                SourceRef(type)
            }
            val payload = buildString {
                if (legacy.isNotEmpty() && legacy.uppercase() !in KNOWN_LEGACY_TYPES) {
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
                confidence = confidence,
                source = ref,
                excerpt = sourceText,
                worldFrom = l("valid_from"),
                eventStart = l("observed_at"),
                legacyKind = s("kind"),
            )
            val at = if (l("observed_at") > 0) l("observed_at") else now
            when (val r = store.migrateInsert(draft, at, status, validUntil)) {
                is InsertResult.Created -> { inserted++; idMap[oldId] = r.id }
                is InsertResult.Reinforced -> { merged++; idMap[oldId] = r.id }
                is InsertResult.Duplicate -> {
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

        // 替代链：只接指向真实新 id 的链；跳过/合并导致目标缺失时清 0 并记账。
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

        // P1-4：逐条处理旧向量，按 idMap 改挂新 memory id。
        val vectors = migrateVectors(db, idMap, oldFactIds, now)

        val ftsRows = if (mode == FtsMode.NONE) {
            -1
        } else {
            MemorySchema.rebuildFts(db)
            scalar(db, "SELECT COUNT(*) FROM $T_MEM_FTS")
        }
        val expected = scalar(db, "SELECT COUNT(*) FROM $T_MEM_ITEM WHERE status <> 'DELETED'")
        val i5 = if (mode == FtsMode.NONE) I5Status.NOT_APPLICABLE else
            if (ftsRows == expected) I5Status.PASS else I5Status.FAIL

        db.execSQL("ALTER TABLE zhuli_fact RENAME TO zhuli_fact_v1")

        // P1-3：I1 用独立基准 + 已处理 id 集合；I6 用改名后表的真实行数，与派生计数无关。
        val classified = inserted + merged + skippedEmpty + skippedSecret + skippedTooLong + rejected
        val invariants = linkedMapOf(
            "I1" to (legacyRowsBefore - processedIds.size),
            "I1b" to (legacyRowsBefore - classified),
            "I2" to (scalar(db, "SELECT COUNT(*) FROM $T_MEM_ITEM") - inserted),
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
            "I6" to (scalar(db, "SELECT COUNT(*) FROM zhuli_fact_v1") - legacyRowsBefore),
        )
        val report = MigrationReport(
            legacyRows = legacyRowsBefore,
            inserted = inserted, merged = merged,
            skippedEmpty = skippedEmpty, skippedSecret = skippedSecret,
            skippedTooLong = skippedTooLong, rejected = rejected,
            danglingRef = danglingRef, invalidSourceId = invalidSourceId,
            unknownSourceType = unknownSourceType, unknownCarrier = unknownCarrier,
            defaultMapping = defaultMapping, brokenChain = brokenChain,
            orphanVectors = vectors.orphan,
            ftsMode = mode.name, ftsRows = ftsRows, i5Status = i5,
            ftsExpectedRows = expected,
            elapsedMs = System.currentTimeMillis() - started,
            invariants = invariants,
            invalidConfidence = invalidConfidence, unknownStatus = unknownStatus,
            vectorMigrated = vectors.migrated, vectorMerged = vectors.merged,
            unmappedVectors = vectors.unmapped, rebuildQueued = vectors.queued,
        )
        if (report.failed != 0) {
            error("迁移账本不闭合（failed=${report.failed}）：$invariants")
        }
        return report
    }

    /** P1-4：向量与队列都按 idMap 迁移；只有确认孤儿才清理，无法映射的进重建队列。 */
    private fun migrateVectors(
        db: SQLiteDatabase,
        idMap: Map<Long, Long>,
        oldFactIds: Set<Long>,
        now: Long,
    ): VectorStats {
        if (!MemorySchema.tableExists(db, "zhuli_fact_vec")) {
            return VectorStats(0, 0, 0, 0, 0)
        }
        val rows = db.rawQuery(
            "SELECT fact_id, space, vec, at FROM zhuli_fact_vec ORDER BY at DESC, fact_id", null,
        ).use { c ->
            val out = ArrayList<Triple<Long, String, Long>>()
            while (c.moveToNext()) out += Triple(c.getLong(0), c.getString(1) ?: "", c.getLong(3))
            out
        }
        var migrated = 0
        var merged = 0
        var unmapped = 0
        var orphan = 0
        val claimed = HashSet<Long>()
        for ((oldId, space, _) in rows) {
            val newId = idMap[oldId]
            if (newId == null) {
                if (oldId !in oldFactIds) {
                    db.delete("zhuli_fact_vec", "fact_id=?", arrayOf(oldId.toString()))
                    orphan++
                } else {
                    // 旧行存在但没拿到可信新 ID：不当作有效向量，摘掉并排队重建。
                    db.delete("zhuli_fact_vec", "fact_id=?", arrayOf(oldId.toString()))
                    unmapped++
                }
                remapQueue(db, oldId, null)
                continue
            }
            // zhuli_fact_vec 的主键是 fact_id：同一新 ID 只能留一条，不能把别的 space 串进来。
            if (!claimed.add(newId)) {
                db.delete("zhuli_fact_vec", "fact_id=?", arrayOf(oldId.toString()))
                merged++
                remapQueue(db, oldId, null)
                continue
            }
            db.execSQL(
                "UPDATE zhuli_fact_vec SET fact_id=? WHERE fact_id=?",
                arrayOf<Any>(newId, oldId),
            )
            remapQueue(db, oldId, newId)
            migrated++
            if (space.isBlank()) merged++   // 空 space 不容忍：排队重建，不虚报有效
        }
        val queued = if (unmapped + merged > 0) enqueueActiveRebuild(db, now) else 0
        return VectorStats(migrated, merged, unmapped, orphan, queued)
    }

    private fun remapQueue(db: SQLiteDatabase, oldId: Long, newId: Long?) {
        if (!MemorySchema.tableExists(db, "zhuli_vec_queue")) return
        if (newId == null) {
            db.delete("zhuli_vec_queue", "fact_id=?", arrayOf(oldId.toString()))
        } else if (scalar(db, "SELECT COUNT(*) FROM zhuli_vec_queue WHERE fact_id=?", arrayOf(oldId.toString())) > 0) {
            if (scalar(db, "SELECT COUNT(*) FROM zhuli_vec_queue WHERE fact_id=?", arrayOf(newId.toString())) > 0) {
                db.delete("zhuli_vec_queue", "fact_id=?", arrayOf(oldId.toString()))
            } else {
                db.execSQL(
                    "UPDATE zhuli_vec_queue SET fact_id=? WHERE fact_id=?",
                    arrayOf<Any>(newId, oldId),
                )
            }
        }
    }

    private fun enqueueActiveRebuild(db: SQLiteDatabase, now: Long): Int {
        if (!MemorySchema.tableExists(db, "zhuli_vec_queue")) return 0
        val before = scalar(db, "SELECT COUNT(*) FROM zhuli_vec_queue")
        db.execSQL(
            "INSERT OR IGNORE INTO zhuli_vec_queue(fact_id, attempts, last_error, at) " +
                "SELECT id, 0, '', ? FROM $T_MEM_ITEM WHERE status='ACTIVE'",
            arrayOf<Any>(now),
        )
        return scalar(db, "SELECT COUNT(*) FROM zhuli_vec_queue") - before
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

    private fun scalar(db: SQLiteDatabase, sql: String, args: Array<String> = emptyArray()): Int =
        db.rawQuery(sql, args).use { if (it.moveToFirst()) it.getInt(0) else -1 }
}
