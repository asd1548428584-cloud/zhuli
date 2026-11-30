package com.zhuli.memory

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
/**
 * v17 记忆的唯一写入口。旧 `MemoryRepo` 的写方法全部转发到这里。
 *
 * 三张表（`zhuli_memory_item` / `zhuli_memory_source` / `zhuli_memory_evidence`）
 * 只由本类写入；`zhuli_fact` 与 FTS 表的 DDL 一概不碰。
 * FTS 的写入职责按档位分流：TRIGGER 由触发器自动同步、APP_SYNC 在同一事务内手写、
 * NONE 一次都不访问 FTS 表。
 */
class MemoryStore(private val db: SQLiteDatabase) {

    /**
     * 档位覆盖。生产路径可由调用方传入与 `FtsProbe.cachedMode` 同源的档位；
     * 不传时按库内 FTS 对象推断（无表 → NONE，有表无触发器 → APP_SYNC，三者齐全 → TRIGGER），
     * 这样 MemoryStore 不依赖 Context，也不与 FtsProbe 形成编译环。
     */
    private var modeOverride: FtsMode? = null

    constructor(db: SQLiteDatabase, mode: FtsMode) : this(db) {
        this.modeOverride = mode
    }

    /** 当前写路径档位，供自检与测试观察。 */
    val ftsMode: FtsMode
        get() = modeOverride ?: inferMode()

    private fun inferMode(): FtsMode {
        val d = db
        if (!MemorySchema.tableExists(d, T_MEM_FTS)) return FtsMode.NONE
        val complete = listOf(T_MEM_FTS_AI, T_MEM_FTS_AU, T_MEM_FTS_AD).all { name ->
            d.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='trigger' AND name=? LIMIT 1",
                arrayOf(name),
            ).use { it.moveToFirst() }
        }
        return if (complete) FtsMode.TRIGGER else FtsMode.APP_SYNC
    }

    /**
     * 每个写方法一个事务。外层已有事务时 [beginTransaction] 自动变成嵌套事务（savepoint），
     * 这里的 setTransactionSuccessful 只标记本层，不会替外层提交。
     */
    private inline fun <T> write(body: (SQLiteDatabase) -> T): T {
        val d = db
        d.beginTransaction()
        try {
            val result = body(d)
            d.setTransactionSuccessful()
            return result
        } finally {
            d.endTransaction()
        }
    }

    // ---------------------------------------------------------------- FTS 同步

    /**
     * APP_SYNC 档在同一事务内同步；[searchText] 为 null 表示只摘除索引。
     * TRIGGER 档由 `zhuli_memory_fts_ai/au` 自动同步；NONE 档零 FTS 写入。
     * 全类只有这一处 `DELETE FROM zhuli_memory_fts`，防止绕过档位分支。
     */
    private fun syncFts(d: SQLiteDatabase, id: Long, searchText: String?) {
        if (ftsMode != FtsMode.APP_SYNC) return
        d.execSQL("DELETE FROM $T_MEM_FTS WHERE rowid = ?", arrayOf<Any>(id))
        if (searchText != null) {
            d.execSQL(
                "INSERT INTO $T_MEM_FTS(rowid, search_text) VALUES(?, ?)",
                arrayOf<Any>(id, searchText),
            )
        }
    }

    // ---------------------------------------------------------------- 修订历史（C4-4）

    /**
     * 写一条修订记录到 `zhuli_memory_revision`（**此前该表建了却从未写入**）。
     *
     * 设计取舍：
     * - `revision_no` 用「同记忆内 MAX+1」在 SQL 里算，天然与事务一致；
     * - `before_json`/`after_json` 只存**关键字段**（status/confidence/basis/rev），
     *   不整行 dump —— 避免把敏感原文反复复制进历史表；
     * - 历史表只增不改不删：去重、清理、过期都不会碰它。
     */
    private fun recordRevision(
        d: SQLiteDatabase,
        memoryId: Long,
        changeKind: String,
        before: String,
        after: String,
        reason: String,
        sourceId: Long,
        actor: String,
        now: Long,
    ) {
        if (memoryId <= 0L) return
        // B1 修复（P1）：**不再吞异常**。所有调用点都在 write{...} 事务内 ——
        // 这里抛出的异常会让外层事务回滚，主状态变更与历史记录要么一起成功、
        // 要么一起失败，绝不允许"主操作成功但历史丢失"。写入幂等，失败可安全重试。
        d.execSQL(
            "INSERT INTO $T_MEM_REVISION(memory_id, revision_no, change_kind, before_json, " +
                "after_json, reason, source_id, actor, created_at) VALUES(" +
                "?, (SELECT COALESCE(MAX(revision_no),0)+1 FROM $T_MEM_REVISION WHERE memory_id=?), " +
                "?,?,?,?,?,?,?)",
            arrayOf<Any?>(memoryId, memoryId, changeKind, before, after, reason, sourceId, actor, now),
        )
        d.execSQL("UPDATE $T_MEM_ITEM SET revision = revision + 1 WHERE id=?", arrayOf<Any>(memoryId))
    }

    /** 关键字段快照（不含原文，避免敏感内容进历史表）。 */
    private fun snapshot(item: MemoryItem, status: MemoryStatus = item.status): String =
        "{\"status\":\"${status.name}\",\"confidence\":${item.confidence}," +
            "\"basis\":\"${item.confidenceBasis.name}\",\"rev\":${item.revision}}"

    // ---------------------------------------------------------------- 公共写入

    /**
     * R0 校验 → 去重键 → 已存在则 Duplicate / Reinforced，否则新建 item + source + PRIMARY evidence。
     * Rejected 零写入；Duplicate 零副作用。
     */
    fun insert(draft: MemoryDraft, now: Long): InsertResult = write { d ->
        insertInternal(d, draft, now, null, null)
    }

    /**
     * 迁移专用入口（P1-2）：运行期写入永远由 R 规则决定状态，
     * 但历史行的 ACTIVE/SUPERSEDED/DELETED/EXPIRED/REJECTED 是既成事实，必须原样保留。
     * 仍走 MemoryGuard、去重、证据与事务，不绕过任何约束。
     */
    fun migrateInsert(
        draft: MemoryDraft,
        now: Long,
        status: MemoryStatus,
        validUntil: Long,
    ): InsertResult = write { d ->
        val result = insertInternal(d, draft, now, status, validUntil)
        if (result is InsertResult.Created) {
            val extra = android.content.ContentValues().apply {
                when (status) {
                    MemoryStatus.DELETED -> {
                        put("deleted_at", now)
                        put("invalidated_at", now)
                        put("pre_delete_status", "ACTIVE")
                    }
                    MemoryStatus.EXPIRED -> {
                        put("invalidated_at", if (validUntil > 0) validUntil else now)
                    }
                    MemoryStatus.REJECTED, MemoryStatus.SUPERSEDED -> {
                        put("invalidated_at", now)
                    }
                    else -> Unit
                }
            }
            if (extra.size() > 0) d.update(T_MEM_ITEM, extra, "id=?", arrayOf(result.id.toString()))
        }
        result
    }

    private fun insertInternal(
        d: SQLiteDatabase,
        draft: MemoryDraft,
        now: Long,
        forcedStatus: MemoryStatus?,
        forcedValidUntil: Long?,
    ): InsertResult {
        MemoryGuard.check(draft)?.let { return InsertResult.Rejected(it) }

        val subjectKey = MemoryText.norm(draft.subject)
        val normValue = MemoryText.norm(draft.value)
        val bucket = MemoryText.bucketOf(draft.memoryType, draft.eventStart, draft.worldFrom, now)
        val dedupeKey = MemoryText.dedupeKey(
            draft.scope.type, draft.scope.id, draft.memoryType, subjectKey,
            draft.predicate, draft.qualifierKey, normValue, bucket,
        )
        val slotHash = MemoryText.slotHash(
            draft.scope.type, draft.scope.id, draft.memoryType,
            subjectKey, draft.predicate, draft.qualifierKey,
        )
        val content = "${draft.subject}｜${draft.predicate}｜${draft.value}"
        val searchText = MemoryText.searchText(content)
        val rawText = draft.excerpt.ifBlank { draft.value }
        val hash = MemoryText.sha256Hex(MemoryText.norm(rawText))
        // 有载体用载体标识，无载体用规范化原文哈希（C0.2 §5.2）。
        val independentKey = if (draft.source.refId.isNotBlank()) {
            "${draft.source.type}|${draft.source.refTable}|${draft.source.refId}"
        } else {
            "${draft.source.type}|-|${hash.take(32)}"
        }
        // SECRET 已被 check 挡下，这里只可能是 NORMAL(0) / SENSITIVE(1)。
        val sensitivity = MemoryGuard.classify(
            MemoryGuard.joinAll(draft.subject, draft.predicate, draft.value, draft.excerpt)
        ).coerceAtMost(MemoryGuard.SENSITIVE)

        // P1-5：运行期按"占用槽位的活状态"去重；迁移期必须按**同一历史状态**去重，
        // 否则 DELETED 会合并进 ACTIVE，已删除记忆被复活。
        val (dedupeWhere, dedupeArgs) = if (forcedStatus != null) {
            "dedupe_key=? AND status=?" to arrayOf(dedupeKey, forcedStatus.name)
        } else {
            "dedupe_key=? AND status IN ('ACTIVE','CANDIDATE')" to arrayOf(dedupeKey)
        }
        // C2 墓碑检查（仅运行期）：同 dedupe_key 的 DELETED/REJECTED 行是用户的终局决定，
        // 自动抽取（通知/短信/推断/系统）重抽不得复活新候选 —— 直接抑制。
        // 迁移路径（forcedStatus）不查：历史行按既成状态原样落库。
        //
        // 例外：**用户主动陈述/纠错**（USER_MESSAGE / USER_CONFIRMATION）不受墓碑拦截 ——
        // 用户重新表态是新的明确意图，不能被旧 REJECTED 永久封锁；走 [restore] 也是同理。
        // 不同来源的自动抽取仍按 dedupe_key（内容级）抑制：拒绝的是这件事，不是某个通知。
        val fromUser = draft.source.type == SourceTypes.USER_MESSAGE ||
            draft.source.type == SourceTypes.USER_CONFIRMATION
        if (forcedStatus == null && !fromUser) {
            val rejected = d.rawQuery(
                "SELECT 1 FROM $T_MEM_ITEM WHERE dedupe_key=? AND status='REJECTED' LIMIT 1",
                arrayOf(dedupeKey),
            ).use { it.moveToFirst() }
            if (rejected) return InsertResult.Suppressed(SuppressReason.REJECTED_WITHOUT_RESTORE)
            val deleted = d.rawQuery(
                "SELECT 1 FROM $T_MEM_ITEM WHERE dedupe_key=? AND status='DELETED' LIMIT 1",
                arrayOf(dedupeKey),
            ).use { it.moveToFirst() }
            if (deleted) return InsertResult.Suppressed(SuppressReason.DELETED_WITHOUT_RESTORE)
        }
        val existing = d.rawQuery(
            "SELECT id FROM $T_MEM_ITEM WHERE $dedupeWhere LIMIT 1", dedupeArgs,
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }

        if (existing != null) {
            val sameSource = d.rawQuery(
                "SELECT 1 FROM $T_MEM_EVIDENCE e JOIN $T_MEM_SOURCE s ON s.id=e.source_id " +
                    "WHERE e.memory_id=? AND s.independent_key=? LIMIT 1",
                arrayOf(existing.toString(), independentKey),
            ).use { it.moveToFirst() }
            if (sameSource) {
                // B1 修复：Duplicate **不等于"什么都没发生"**。
                // 同一条消息被重复抽取/重复扫描是常态，必须把这"又看到一次"记进证据
                // （seen_count+1 / last_seen_at），否则"出现次数、最近观察时间"永远是 1。
                // addEvidence 对 (memory_id, source_id) 是幂等 upsert，不会新增行。
                val seenSourceId = insertSource(d, draft.source, draft.excerpt, rawText, now)
                addEvidence(d, existing, seenSourceId, EvidenceRole.SUPPORTING, now)
                return InsertResult.Duplicate(existing)
            }

            val sourceId = insertSource(d, draft.source, draft.excerpt, rawText, now)
            addEvidence(d, existing, sourceId, EvidenceRole.SUPPORTING, now)
            // 确实新增了一个独立来源（sameSource=false 分支）→ 置信度 +固定增量
            refreshReinforced(d, existing, now, gainedNewSource = true)
            // B1：多来源互证时**有界**提升置信度（见 refreshReinforced）
            return InsertResult.Reinforced(existing, independentCount(d, existing))
        }

        val sourceId = insertSource(d, draft.source, draft.excerpt, rawText, now)
        val status = forcedStatus ?: if (draft.forceCandidate) MemoryStatus.CANDIDATE else MemoryStatus.ACTIVE
        val values = itemValues(
            memoryType = draft.memoryType,
            subject = draft.subject,
            subjectKey = subjectKey,
            predicate = draft.predicate,
            qualifierKey = draft.qualifierKey,
            value = draft.value,
            content = content,
            normalizedContent = MemoryText.norm(content),
            dedupeKey = dedupeKey,
            slotHash = slotHash,
            searchText = searchText,
            status = status,
            cardinality = draft.cardinality ?: Cardinality.SINGLE,
            confidence = draft.confidence,
            basis = draft.basis,
            sourceId = sourceId,
            scopeType = draft.scope.type,
            scopeId = draft.scope.id,
            sensitivity = sensitivity,
            eventStart = draft.eventStart,
            eventEnd = draft.eventEnd,
            validFrom = draft.worldFrom,
            validUntil = forcedValidUntil ?: draft.worldUntil,
            observedAt = now,
            recordedAt = now,
            updatedAt = now,
            timeConfidence = draft.timeConfidence,
            legacyKind = draft.legacyKind,
        )
        val id = d.insertOrThrow(T_MEM_ITEM, null, values)
        addEvidence(d, id, sourceId, EvidenceRole.PRIMARY, now)
        syncFts(d, id, if (status.isActionable) searchText else null)
        return InsertResult.Created(id, status)
    }

    /** 新值 ACTIVE（USER_CONFIRMED / 1.0）；旧值 SUPERSEDED + CORRECTS（新 → 旧）。 */
    fun correct(id: Long, newValue: String, now: Long): Long? = write { d ->
        val old = readItemInternal(d, id) ?: return@write null
        val normValue = MemoryText.norm(newValue)
        val bucket = MemoryText.bucketOf(old.memoryType, old.eventStart, old.validFrom, now)
        val dedupeKey = MemoryText.dedupeKey(
            old.scopeType, old.scopeId, old.memoryType, old.subjectKey,
            old.predicate, old.qualifierKey, normValue, bucket,
        )
        val occupied = d.rawQuery(
            "SELECT 1 FROM $T_MEM_ITEM WHERE dedupe_key=? AND status IN ('ACTIVE','CANDIDATE') AND id<>? LIMIT 1",
            arrayOf(dedupeKey, id.toString()),
        ).use { it.moveToFirst() }
        if (occupied) return@write null

        val content = "${old.subject}｜${old.predicate}｜$newValue"
        val searchText = MemoryText.searchText(content)
        val ref = SourceRef(SourceTypes.USER_CONFIRMATION)
        val sourceId = insertSource(d, ref, "", newValue, now)
        val newId = d.insertOrThrow(
            T_MEM_ITEM, null,
            itemValues(
                memoryType = old.memoryType,
                subject = old.subject,
                subjectKey = old.subjectKey,
                predicate = old.predicate,
                qualifierKey = old.qualifierKey,
                value = newValue,
                content = content,
                normalizedContent = MemoryText.norm(content),
                dedupeKey = dedupeKey,
                slotHash = old.slotHash,
                searchText = searchText,
                status = MemoryStatus.ACTIVE,
                cardinality = old.cardinality,
                confidence = 1.0,
                basis = ConfidenceBasis.USER_CONFIRMED,
                sourceId = sourceId,
                scopeType = old.scopeType,
                scopeId = old.scopeId,
                sensitivity = old.sensitivity,
                eventStart = old.eventStart,
                eventEnd = old.eventEnd,
                validFrom = old.validFrom,
                validUntil = 0L,
                observedAt = now,
                recordedAt = now,
                updatedAt = now,
                timeConfidence = old.timeConfidence,
                legacyKind = old.legacyKind,
            ),
        )
        addEvidence(d, newId, sourceId, EvidenceRole.PRIMARY, now)

        val oldUntil = if (old.validFrom > 0) old.validFrom else old.validUntil
        d.execSQL(
            "UPDATE $T_MEM_ITEM SET status='SUPERSEDED', superseded_by=?, updated_at=?, " +
                "invalidated_at=?, valid_until=? WHERE id=?",
            arrayOf<Any>(newId, now, now, oldUntil, id),
        )
        d.execSQL(
            "INSERT OR IGNORE INTO $T_MEM_RELATION(from_id,to_id,relation,note,created_at) " +
                "VALUES(?,?,'CORRECTS','',?)",
            arrayOf<Any>(newId, id, now),
        )
        // C4-4：纠错留痕（旧值被新值取代，可追溯）
        recordRevision(
            d, id, "CORRECT", snapshot(old), snapshot(old, MemoryStatus.SUPERSEDED),
            "用户纠正为新值（新记忆 #$newId）", sourceId, "user", now,
        )
        syncFts(d, id, null)
        syncFts(d, newId, searchText)
        newId
    }

    /** 用户裁决冲突：保留 keepId，dropId 标 SUPERSEDED 并写 SUPERSEDES 关系。 */
    /**
     * 用户裁决冲突：保留 keepId，dropId 标 SUPERSEDED。
     *
     * **批次2 状态守卫（P1）**：此前对 drop 行**无任何前置校验** ——
     * DELETED/REJECTED/EXPIRED 的行会被裁决成 SUPERSEDED，产出
     * "deleted_at>0 但 status=SUPERSEDED" 的僵尸行（墓碑与取代语义互相矛盾）。
     * 现在：
     * - drop 行必须是 **isActionable**（ACTIVE 或 CANDIDATE）—— 已删除/拒绝/过期的
     *   记忆不该再被"裁决"成 SUPERSEDED（那是僵尸行：deleted_at>0 但 status=SUPERSEDED）；
     * - keep 行同样必须是 **isActionable**（用户裁决"保留候选、取代旧值"是合法场景，
     *   keep 可以是尚未确认的 CANDIDATE）；
     * - keepId 与 dropId 相同：拒绝（没有意义的裁决）。
     */
    fun resolveConflict(keepId: Long, dropId: Long, now: Long): Boolean = write { d ->
        if (keepId == dropId) return@write false
        val drop = readItemInternal(d, dropId) ?: return@write false
        if (!drop.status.isActionable) return@write false
        val keep = readItemInternal(d, keepId) ?: return@write false
        if (!keep.status.isActionable) return@write false

        d.execSQL(
            "UPDATE $T_MEM_ITEM SET status='SUPERSEDED', superseded_by=?, updated_at=?, invalidated_at=? WHERE id=?",
            arrayOf<Any>(keepId, now, now, dropId),
        )
        recordRevision(
            d, dropId, "SUPERSEDE", snapshot(drop), snapshot(drop, MemoryStatus.SUPERSEDED),
            "用户裁决保留 #$keepId", drop.sourceId, "user", now,
        )
        d.execSQL(
            "INSERT OR IGNORE INTO $T_MEM_RELATION(from_id,to_id,relation,note,created_at) " +
                "VALUES(?,?,'SUPERSEDES','',?)",
            arrayOf<Any>(keepId, dropId, now),
        )
        syncFts(d, dropId, null)
        true
    }

    /**
     * CANDIDATE → ACTIVE，幂等（非候选返回 false）。
     *
     * **C2**：用户确认必须被**记录为用户确认事实**，不能只改状态 —— 否则一条 INBOX 抽取
     * 的候选被确认后 basis 仍是 RULE_EXTRACTED，后续 INBOX 自动抽取会照样把它覆盖。
     * 因此同时写 `confidence_basis=USER_CONFIRMED` 且置信度抬到 1.0（与 [correct] 一致），
     * 让冲突保护（按投影 sourceType==USER 判定）能识别"这是用户点头过的事实"。
     * 原 basis 可由 `zhuli_memory_revision` / 证据链回溯，不丢历史。
     */
    fun confirm(id: Long, now: Long): Boolean = write { d ->
        val item = readItemInternal(d, id) ?: return@write false
        val rows = d.update(
            T_MEM_ITEM,
            ContentValues().apply {
                put("status", MemoryStatus.ACTIVE.name)
                put("confidence_basis", ConfidenceBasis.USER_CONFIRMED.name)
                put("confidence", 1.0)
                put("last_confirmed_at", now)
                put("updated_at", now)
            },
            "id=? AND status='CANDIDATE'",
            arrayOf(id.toString()),
        )
        if (rows > 0) {
            syncFts(d, id, item.searchText)
            // C4-4：确认留痕（用户点头过这件事，audit 可查）
            recordRevision(
                d, id, "CONFIRM", snapshot(item), snapshot(item, MemoryStatus.ACTIVE),
                "用户确认候选为有效事实", item.sourceId, "user", now,
            )
        }
        rows > 0
    }

    /** CANDIDATE → REJECTED（终局）：拒绝后不再出现在待确认队列，同源重抽被墓碑检查抑制。 */
    fun reject(id: Long, now: Long): Boolean = write { d ->
        val item = readItemInternal(d, id) ?: return@write false
        if (item.status != MemoryStatus.CANDIDATE) return@write false
        val rows = d.update(
            T_MEM_ITEM,
            ContentValues().apply {
                put("status", MemoryStatus.REJECTED.name)
                put("invalidated_at", now)
                put("updated_at", now)
            },
            "id=? AND status='CANDIDATE'",
            arrayOf(id.toString()),
        )
        if (rows > 0) {
            syncFts(d, id, null)   // 移出检索索引
            recordRevision(
                d, id, "REJECT", snapshot(item), snapshot(item, MemoryStatus.REJECTED),
                "用户拒绝候选", item.sourceId, "user", now,
            )
        }
        rows > 0
    }

    /** 首次软删写 pre_delete_status / deleted_at / invalidated_at；重复调用零写入。 */
    fun softDelete(id: Long, now: Long): DeleteResult = write { d ->
        val item = readItemInternal(d, id) ?: return@write DeleteResult.NotFound
        if (item.status == MemoryStatus.DELETED) {
            return@write DeleteResult.NotDeleted(MemoryStatus.DELETED)
        }
        d.execSQL(
            "UPDATE $T_MEM_ITEM SET pre_delete_status=?, status='DELETED', deleted_at=?, " +
                "invalidated_at = CASE WHEN invalidated_at=0 THEN ? ELSE invalidated_at END, " +
                "updated_at=? WHERE id=?",
            arrayOf<Any>(item.status.name, now, now, now, id),
        )
        syncFts(d, id, null)
        // C4-4：删除留痕（记下删除前状态，restore 时能对上）
        recordRevision(
            d, id, "DELETE", snapshot(item), snapshot(item, MemoryStatus.DELETED),
            "用户删除（原状态 ${item.status.name}）", item.sourceId, "user", now,
        )
        DeleteResult.Deleted(item.status.name)
    }

    /**
     * C4-3：把**已有明确有效期且已到期**的 ACTIVE 记忆转为 EXPIRED。
     *
     * 严格边界（不能越界"自动判断"）：
     * - 只处理 `valid_until > 0` 的行 —— 没有明确结束时间的事实永不自动过期；
     * - 从不删除、不物理清理，证据/来源/历史全部保留，只是不再作为"当前有效"；
     * - 不因为"观察时间久"就过期（observed_at 不参与判定）；
     * - 确认/拒绝/删除过的行不动（状态不是 ACTIVE 就不碰）。
     *
     * @return 本次实际过期的条数（幂等：重复调用为 0）
     */
    /**
     * C4-3：把**已有明确有效期且已到期**的 ACTIVE 记忆转为 EXPIRED。
     * 返回本次实际过期的 ID 列表（调用方只清这些 ID 的向量 —— 不再每次扫描全部
     * 历史 EXPIRED 行）。幂等：重复调用返回空表。证据/来源/历史全部保留。
     */
    fun expireDue(now: Long): List<Long> = write { d ->
        val due = d.rawQuery(
            "SELECT id FROM $T_MEM_ITEM WHERE status='ACTIVE' AND valid_until > 0 AND valid_until <= ? LIMIT 200",
            arrayOf(now.toString()),
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }

        val expired = ArrayList<Long>(due.size)
        for (id in due) {
            val item = readItemInternal(d, id) ?: continue
            val rows = d.update(
                T_MEM_ITEM,
                ContentValues().apply {
                    put("status", MemoryStatus.EXPIRED.name)
                    put("invalidated_at", item.validUntil)
                    put("updated_at", now)
                },
                "id=? AND status='ACTIVE'",
                arrayOf(id.toString()),
            )
            if (rows > 0) {
                syncFts(d, id, null)   // 移出检索索引
                recordRevision(
                    d, id, "EXPIRE", snapshot(item), snapshot(item, MemoryStatus.EXPIRED),
                    "有效期到（valid_until=${item.validUntil}）", item.sourceId, "system", now,
                )
                expired.add(id)
            }
        }
        expired
    }

    /** 按 pre_delete_status 恢复；同 dedupe_key 被占 → AlreadyPresent，同槽单值被占 → 降级 CANDIDATE。 */
    fun restore(id: Long, now: Long): RestoreResult = write { d ->
        val item = readItemInternal(d, id) ?: return@write RestoreResult.NotFound
        if (item.status != MemoryStatus.DELETED) {
            return@write RestoreResult.NotDeleted(item.status)
        }
        var target = MemoryStatus.of(item.preDeleteStatus)
        if (target !in listOf(
                MemoryStatus.ACTIVE, MemoryStatus.CANDIDATE, MemoryStatus.SUPERSEDED,
                MemoryStatus.EXPIRED, MemoryStatus.REJECTED,
            )
        ) {
            target = MemoryStatus.CANDIDATE
        }
        if (target == MemoryStatus.ACTIVE || target == MemoryStatus.CANDIDATE) {
            val occupant = d.rawQuery(
                "SELECT id FROM $T_MEM_ITEM WHERE dedupe_key=? AND status IN ('ACTIVE','CANDIDATE') AND id<>? LIMIT 1",
                arrayOf(item.dedupeKey, id.toString()),
            ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            if (occupant != 0L) return@write RestoreResult.AlreadyPresent(occupant)
        }

        var conflictId = 0L
        if (target == MemoryStatus.ACTIVE && item.cardinality == Cardinality.SINGLE) {
            conflictId = d.rawQuery(
                "SELECT id FROM $T_MEM_ITEM WHERE slot_hash=? AND value<>? AND status='ACTIVE' AND id<>? LIMIT 1",
                arrayOf(item.slotHash, item.value, id.toString()),
            ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            if (conflictId != 0L) target = MemoryStatus.CANDIDATE
        }

        val invalidation = if (target.occupiesDedupe) 0L else item.invalidatedAt
        d.execSQL(
            "UPDATE $T_MEM_ITEM SET status=?, deleted_at=0, pre_delete_status='', " +
                "updated_at=?, invalidated_at=? WHERE id=?",
            arrayOf<Any>(target.name, now, invalidation, id),
        )
        if (conflictId != 0L) {
            d.execSQL(
                "INSERT OR IGNORE INTO $T_MEM_RELATION(from_id,to_id,relation,note,created_at) " +
                    "VALUES(?,?,'CONFLICTS_WITH','',?)",
                arrayOf<Any>(minOf(id, conflictId), maxOf(id, conflictId), now),
            )
        }
        syncFts(d, id, item.searchText)
        if (conflictId != 0L) {
            RestoreResult.Demoted(target, conflictId)
        } else {
            RestoreResult.Restored(target)
        }
    }

    /** 只改 times_retrieved / last_used_at，不触发 FTS。 */
    fun touchUsed(ids: List<Long>, now: Long) = write { d ->
        for (id in ids) {
            d.execSQL(
                "UPDATE $T_MEM_ITEM SET times_retrieved = times_retrieved + 1, last_used_at=? WHERE id=?",
                arrayOf<Any>(now, id),
            )
        }
    }

    // ---------------------------------------------------------------- 查询

    /** 同槽多值的 ACTIVE/CANDIDATE 行；MULTI 槽不报冲突。 */
    fun conflictItems(limit: Int = 50): List<MemoryItem> {
        if (limit <= 0) return emptyList()
        val sql = "SELECT i.* FROM $T_MEM_ITEM i " +
            "WHERE i.status IN ('ACTIVE','CANDIDATE') AND i.cardinality='SINGLE' " +
            "AND i.slot_hash IN (SELECT slot_hash FROM $T_MEM_ITEM " +
            "WHERE status IN ('ACTIVE','CANDIDATE') AND cardinality='SINGLE' " +
            "GROUP BY slot_hash HAVING COUNT(DISTINCT dedupe_key)>1) " +
            "ORDER BY i.slot_hash, i.observed_at DESC LIMIT ?"
        return db.rawQuery(sql, arrayOf(limit.toString())).use { c ->
            val out = ArrayList<MemoryItem>(limit)
            while (c.moveToNext()) out += rowToItem(c)
            out
        }
    }

    fun readItem(id: Long): MemoryItem? = readItemInternal(db, id)

    /** UI 列表：ACTIVE 事实，按观测时间倒序。 */
    fun activeItems(limit: Int = 200): List<MemoryItem> {
        if (limit <= 0) return emptyList()
        return db.rawQuery(
            "SELECT * FROM $T_MEM_ITEM WHERE status='ACTIVE' ORDER BY observed_at DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            val out = ArrayList<MemoryItem>(limit)
            while (c.moveToNext()) out += rowToItem(c)
            out
        }
    }

    /**
     * 检索：TRIGGER/APP_SYNC 走 FTS MATCH，NONE 走 LIKE，绝不访问 zhuli_memory_fts。
     * 四个过滤（状态、时效、敏感级、GLOBAL scope）在所有档位一致。
     */
    fun searchItems(
        query: String,
        now: Long,
        limit: Int = 50,
        mode: FtsMode = FtsMode.NONE,
    ): List<MemoryItem> {
        if (limit <= 0) return emptyList()
        val where = mutableListOf(
            "i.status IN ('ACTIVE','CANDIDATE')",
            "i.sensitivity <= ${MemoryGuard.SENSITIVE}",
            "(${MemoryText.LB_SQL}) <= ?",
            "((${MemoryText.UB_SQL}) = 0 OR ? < (${MemoryText.UB_SQL}))",
            "i.scope_type='GLOBAL'",
        )
        val args = mutableListOf<String>()
        repeat(2) { args += now.toString() }

        if (mode == FtsMode.NONE) {
            where += "i.search_text LIKE ? ESCAPE '\\'"
            args += "%" + MemoryText.likeEscape(MemoryText.norm(query)) + "%"
        } else {
            val expr = MemoryText.queryExpr(query)
            if (expr.isEmpty()) return emptyList()
            where += "i.id IN (SELECT rowid FROM $T_MEM_FTS WHERE $T_MEM_FTS MATCH ?)"
            args += expr
        }
        args += limit.toString()

        val sql = "SELECT i.* FROM $T_MEM_ITEM i WHERE ${where.joinToString(" AND ")} " +
            "ORDER BY i.observed_at DESC LIMIT ?"
        return db.rawQuery(sql, args.toTypedArray()).use { c ->
            val out = ArrayList<MemoryItem>(limit)
            while (c.moveToNext()) out += rowToItem(c)
            out
        }
    }

    fun countActive(): Int = db.rawQuery(
        "SELECT COUNT(*) FROM $T_MEM_ITEM WHERE status='ACTIVE'", null,
    ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    // ---------------------------------------------------------------- 内部工具

    private fun readItemInternal(d: SQLiteDatabase, id: Long): MemoryItem? =
        d.rawQuery("SELECT * FROM $T_MEM_ITEM WHERE id=?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) rowToItem(c) else null
        }

    /** source 的 5 元组唯一键由 [insertSource] 负责幂等；这里只取回 id。 */
    private fun insertSource(
        d: SQLiteDatabase,
        ref: SourceRef,
        excerpt: String,
        rawText: String,
        now: Long,
    ): Long {
        val contentHash = MemoryText.sha256Hex(MemoryText.norm(rawText))
        val independentKey = if (ref.refId.isNotBlank()) {
            "${ref.type}|${ref.refTable}|${ref.refId}"
        } else {
            "${ref.type}|-|${contentHash.take(32)}"
        }
        d.insertWithOnConflict(
            T_MEM_SOURCE, null,
            ContentValues().apply {
                put("source_type", ref.type)
                put("ref_table", ref.refTable)
                put("ref_id", ref.refId)
                put("ref_sub_id", ref.refSubId)
                put("independent_key", independentKey)
                put("excerpt", MemoryGuard.excerpt(excerpt))
                put("content_hash", contentHash)
                put("trust", 1)
                put("captured_at", now)
                put("created_at", now)
                put("purged_at", 0L)
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        )
        return d.rawQuery(
            "SELECT id FROM $T_MEM_SOURCE WHERE source_type=? AND ref_table=? AND ref_id=? " +
                "AND ref_sub_id=? AND content_hash=? LIMIT 1",
            arrayOf(ref.type, ref.refTable, ref.refId, ref.refSubId, contentHash),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
    }

    /** 同 (memory_id, source_id) 幂等：首次插入，重复到达则 seen_count++。 */
    private fun addEvidence(
        d: SQLiteDatabase,
        itemId: Long,
        sourceId: Long,
        role: EvidenceRole,
        now: Long,
    ) {
        val inserted = d.insertWithOnConflict(
            T_MEM_EVIDENCE, null,
            ContentValues().apply {
                put("memory_id", itemId)
                put("source_id", sourceId)
                put("role", role.name)
                put("first_seen_at", now)
                put("last_seen_at", now)
                put("seen_count", 1)
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        )
        if (inserted < 0L) {
            d.execSQL(
                "UPDATE $T_MEM_EVIDENCE SET seen_count=seen_count+1, last_seen_at=? " +
                    "WHERE memory_id=? AND source_id=?",
                arrayOf<Any>(now, itemId, sourceId),
            )
        }
    }

    /** times_reinforced 是派生值：COUNT(DISTINCT independent_key) - 1。 */
    /**
     * 多来源互证后的派生值刷新。
     *
     * **B1 有界置信度提升**（规则集中在这一处，别处不要再叠加）：
     * - 基础置信度取"原值"与"当前证据能支撑的值"的较大者；
     * - 每多一个**独立来源** +[REINFORCE_BOOST]，但封顶 [REINFORCE_CAP]；
     * - 用户已确认（basis=USER_CONFIRMED）的行**一律不改置信度** —— 用户点头过的事实
     *   不能被自动提取的重复观察推着变；
     * - 只升不降：不会因为某次低置信抽取把已有高置信打下来。
     *
     * 这样"多个来源互相印证可以合理提升可信度"成立，又不会"无限累加"。
     */
    /**
     * 多来源互证后的派生值刷新。
     *
     * **置信度公式（B1 修复：不再重复累加）**：
     * ```
     * confidence = MIN(CAP, baseConf + BOOST × (独立来源数 − 1))
     * ```
     * 旧实现 `confidence + BOOST × times_reinforced` 是**累加式** —— 每次新来源到达，
     * 历史增量被反复计算（0.60 → 0.63 → 0.66 → 0.69 → 0.81…），过两三个来源就撞顶。
     *
     * 现在改为**每次确实新增一个独立来源时 +固定 BOOST**，数学上等价于上面的公式：
     * 基础置信度（首次写入时的 confidence）始终作为基准，每来源只贡献一次增量。
     *
     * **幂等**：[gainedNewSource]=false（同源重复观察）时 confidence 一个字节不动 ——
     * 重复执行 refreshReinforced 结果稳定。
     *
     * - USER_CONFIRMED 行一律不改（用户点头过的事实不能被自动整合推动）
     * - 只升不降：低置信抽取不会把已有高置信打下来
     * - 封顶 0.95，给"用户确认(1.0)"留出唯一高位
     */
    private fun refreshReinforced(d: SQLiteDatabase, itemId: Long, now: Long, gainedNewSource: Boolean) {
        d.execSQL(
            "UPDATE $T_MEM_ITEM SET times_reinforced = MAX(0, (" +
                "SELECT COUNT(DISTINCT s.independent_key) FROM $T_MEM_EVIDENCE e " +
                "JOIN $T_MEM_SOURCE s ON s.id=e.source_id WHERE e.memory_id=?) - 1), " +
                "updated_at=? WHERE id=?",
            arrayOf<Any>(itemId, now, itemId),
        )
        if (!gainedNewSource) return   // 同源重复观察：计数照记，置信度不动（幂等）
        // 置信度提升只对"非用户确认"的行生效
        d.execSQL(
            "UPDATE $T_MEM_ITEM SET confidence = MIN($REINFORCE_CAP, confidence + $REINFORCE_BOOST) " +
                "WHERE id=? AND confidence_basis <> 'USER_CONFIRMED'",
            arrayOf<Any>(itemId),
        )
    }

    companion object {
        /** 每多一个独立来源的置信度增量（保守：3%）。 */
        private const val REINFORCE_BOOST = 0.03

        /** 自动整合的置信度上限：0.95，给"用户确认(1.0)"留出唯一的高位。 */
        private const val REINFORCE_CAP = 0.95
    }

    private fun independentCount(d: SQLiteDatabase, itemId: Long): Int =
        d.rawQuery(
            "SELECT COUNT(DISTINCT s.independent_key) FROM $T_MEM_EVIDENCE e " +
                "JOIN $T_MEM_SOURCE s ON s.id=e.source_id WHERE e.memory_id=?",
            arrayOf(itemId.toString()),
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /** 40 列全部显式赋值，满足所有 NOT NULL 约束。 */
    private fun itemValues(
        memoryType: MemoryType,
        subject: String,
        subjectKey: String,
        predicate: String,
        qualifierKey: String,
        value: String,
        content: String,
        normalizedContent: String,
        dedupeKey: String,
        slotHash: String,
        searchText: String,
        status: MemoryStatus,
        cardinality: Cardinality,
        confidence: Double,
        basis: ConfidenceBasis,
        sourceId: Long,
        scopeType: ScopeType,
        scopeId: String,
        sensitivity: Int,
        eventStart: Long,
        eventEnd: Long,
        validFrom: Long,
        validUntil: Long,
        observedAt: Long,
        recordedAt: Long,
        updatedAt: Long,
        timeConfidence: TimeConfidence,
        legacyKind: String,
    ): ContentValues = ContentValues().apply {
        put("memory_type", memoryType.name)
        put("subject", subject)
        put("subject_key", subjectKey)
        put("predicate", predicate)
        put("qualifier_key", qualifierKey)
        put("value", value)
        put("content", content)
        put("normalized_content", normalizedContent)
        put("dedupe_key", dedupeKey)
        put("slot_hash", slotHash)
        put("search_text", searchText)
        put("status", status.name)
        put("cardinality", cardinality.name)
        put("confidence", confidence)
        put("confidence_basis", basis.name)
        put("source_id", sourceId)
        put("scope_type", scopeType.name)
        put("scope_id", scopeId)
        put("sensitivity", sensitivity)
        put("event_start", eventStart)
        put("event_end", eventEnd)
        put("valid_from", validFrom)
        put("valid_until", validUntil)
        put("observed_at", observedAt)
        put("recorded_at", recordedAt)
        put("updated_at", updatedAt)
        put("last_confirmed_at", 0L)
        put("invalidated_at", 0L)
        put("time_confidence", timeConfidence.name)
        put("superseded_by", 0L)
        put("revision", 1)
        put("extractor", "")
        put("legacy_kind", legacyKind)
        put("payload_json", "")
        put("deleted_at", 0L)
        put("pre_delete_status", "")
        put("times_reinforced", 0)
        put("times_retrieved", 0)
        put("last_used_at", 0L)
    }

    private fun rowToItem(c: Cursor): MemoryItem {
        fun s(name: String): String = c.getString(c.getColumnIndexOrThrow(name))
        fun l(name: String): Long = c.getLong(c.getColumnIndexOrThrow(name))
        fun i(name: String): Int = c.getInt(c.getColumnIndexOrThrow(name))
        fun d(name: String): Double = c.getDouble(c.getColumnIndexOrThrow(name))
        return MemoryItem(
            id = l("id"),
            memoryType = MemoryType.of(s("memory_type")),
            subject = s("subject"),
            subjectKey = s("subject_key"),
            predicate = s("predicate"),
            qualifierKey = s("qualifier_key"),
            value = s("value"),
            content = s("content"),
            normalizedContent = s("normalized_content"),
            dedupeKey = s("dedupe_key"),
            slotHash = s("slot_hash"),
            searchText = s("search_text"),
            status = MemoryStatus.of(s("status")),
            cardinality = Cardinality.of(s("cardinality")),
            confidence = d("confidence"),
            confidenceBasis = ConfidenceBasis.of(s("confidence_basis")),
            sourceId = l("source_id"),
            scopeType = ScopeType.of(s("scope_type")),
            scopeId = s("scope_id"),
            sensitivity = i("sensitivity"),
            eventStart = l("event_start"),
            eventEnd = l("event_end"),
            validFrom = l("valid_from"),
            validUntil = l("valid_until"),
            observedAt = l("observed_at"),
            recordedAt = l("recorded_at"),
            updatedAt = l("updated_at"),
            lastConfirmedAt = l("last_confirmed_at"),
            invalidatedAt = l("invalidated_at"),
            timeConfidence = TimeConfidence.of(s("time_confidence")),
            supersededBy = l("superseded_by"),
            revision = i("revision"),
            extractor = s("extractor"),
            legacyKind = s("legacy_kind"),
            payloadJson = s("payload_json"),
            deletedAt = l("deleted_at"),
            preDeleteStatus = s("pre_delete_status"),
            timesReinforced = i("times_reinforced"),
            timesRetrieved = i("times_retrieved"),
            lastUsedAt = l("last_used_at"),
        )
    }
}
