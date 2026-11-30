package com.zhuli.memory

import android.content.ContentValues
import android.database.Cursor
import com.zhuli.core.InboxDatabase as Db

/**
 * 记忆兼容门面（C1-B3）。
 *
 * 对外仍暴露 v16 的 27 个方法签名，历史调用方（记忆页、Agent 工具、索引器）零改动；
 * 内部读写全部转到 [MemoryStore] + `zhuli_memory_*`。`zhuli_fact` 只在迁移代码里出现。
 *
 * E-15：旧版用 `SourceType.valueOf(source_type)` 反解 12 值新类型，必然全部回落 INBOX。
 * 现在只按 `confidence_basis` 投影（[projectSourceType]），不再读 source_type 字符串。
 */
class MemoryRepo(private val db: Db) {

    @Volatile
    var onIndexRequested: (() -> Unit)? = { MemoryIndexer.requestIndex() }

    private fun store(): MemoryStore = MemoryStore(db.writableDatabase)

    /** E-15 唯一投影：basis（断言性质）→ 旧四值（可信度来源）。 */
    fun projectSourceType(basis: ConfidenceBasis): SourceType = when (basis) {
        ConfidenceBasis.USER_CONFIRMED, ConfidenceBasis.USER_STATED -> SourceType.USER
        ConfidenceBasis.MODEL_INFERRED -> SourceType.INFERRED
        ConfidenceBasis.EXTERNAL_VERIFIED -> SourceType.SYSTEM
        else -> SourceType.INBOX
    }

    private fun basisOf(source: SourceType, text: String): ConfidenceBasis = when {
        text.startsWith("用户纠正：") -> ConfidenceBasis.USER_CONFIRMED
        source == SourceType.USER -> ConfidenceBasis.USER_STATED
        source == SourceType.INFERRED -> ConfidenceBasis.MODEL_INFERRED
        source == SourceType.SYSTEM -> ConfidenceBasis.EXTERNAL_VERIFIED
        else -> ConfidenceBasis.RULE_EXTRACTED
    }

    private fun refOf(source: SourceType, sourceId: Long): SourceRef = when {
        sourceId > 0 && source == SourceType.INBOX -> SourceRef.notification(sourceId)
        sourceId > 0 && source == SourceType.USER -> SourceRef.chat(sourceId)
        sourceId > 0 -> SourceRef(SourceTypes.INBOX_NOTIFICATION, "inbox", sourceId.toString())
        source == SourceType.USER -> SourceRef.userMessage()
        else -> SourceRef(SourceTypes.INBOX_NOTIFICATION)
    }

    fun ingest(
        drafts: List<FactDraft>,
        source: SourceType,
        sourceId: Long,
        now: Long,
        activateThreshold: Double = 0.0,
    ): Int {
        if (drafts.isEmpty()) return 0
        val s = store()
        val txDb = db.writableDatabase
        var inserted = 0
        // C2：整批 ingest 一个事务 —— 候选入库与 CONFLICTS_WITH 关系必须原子（要么都在，
        // 要么都不在），否则会出现"候选在、关系丢"的半完成状态。
        txDb.beginTransaction()
        try {
            loop@ for (d in drafts) {
                if (d.subject.isBlank() || d.value.isBlank()) continue
                // 同槽位不同值：低置信度不覆盖高置信度（旧实现的硬规则，门面化后仍须成立）。
                val slotCurrent = activeOf(d.subject.trim(), d.predicate.trim()).firstOrNull()
                // C2 冲突策略：自动抽取（INBOX）撞上**用户确认过**的 ACTIVE 事实时不得自动覆盖。
                // 判定依据是投影 sourceType==USER —— 它来自 confidence_basis，
                // 用户点「确认」会把 basis 写成 USER_CONFIRMED（见 MemoryStore.confirm），
                // 所以"INBOX 抽取后经用户确认"的事实同样受保护，不只看最初来源。
                // INBOX 撞 INBOX 仍按原逻辑自动取代（外部系统信息更新）。
                val conflictsWith = slotCurrent != null &&
                    source == SourceType.INBOX &&
                    slotCurrent.sourceType == SourceType.USER &&
                    slotCurrent.value.trim() != d.value.trim()
                if (slotCurrent != null && !conflictsWith && d.confidence >= activateThreshold &&
                    d.confidence + 0.05 < slotCurrent.confidence
                ) continue
                val draft = MemoryDraft(
                    memoryType = MemoryType.FACT,
                    subject = d.subject.trim(),
                    predicate = d.predicate.trim().ifEmpty { "记录" },
                    value = d.value.trim(),
                    qualifierKey = "",
                    basis = basisOf(source, d.sourceText),
                    confidence = d.confidence.coerceIn(0.0, 1.0),
                    source = refOf(source, sourceId),
                    excerpt = d.sourceText,
                    legacyKind = d.kind.name,
                    forceCandidate = d.confidence < activateThreshold || conflictsWith,
                )
                when (val r = s.insert(draft, now)) {
                    is InsertResult.Created -> {
                        inserted++
                        // 只有 ACTIVE 才取代同槽位旧值；CANDIDATE 只待裁决，不许覆盖现有事实。
                        if (r.status != MemoryStatus.ACTIVE) {
                            if (conflictsWith && slotCurrent != null) {
                                txDb.execSQL(
                                    "INSERT OR IGNORE INTO ${T_MEM_RELATION}(from_id,to_id,relation,note,created_at) " +
                                        "VALUES(?,?,?,?,?)",
                                    arrayOf<Any>(r.id, slotCurrent.id, "CONFLICTS_WITH",
                                        "自动候选与已确认事实冲突，待用户裁决", now),
                                )
                            }
                            continue@loop
                        }
                        // 先找出将被取代的旧 ACTIVE 行（同槽位、非本行），再 UPDATE ——
                        // 否则 UPDATE 之后就查不到它们的 id 了，旧向量会留在索引里。
                        val supersededIds = txDb.rawQuery(
                            "SELECT id FROM ${T_MEM_ITEM} WHERE subject_key=? AND predicate=? " +
                                "AND qualifier_key='' AND status='ACTIVE' AND id<>?",
                            arrayOf(MemoryText.norm(draft.subject), draft.predicate, r.id.toString()),
                        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
                        txDb.execSQL(
                            "UPDATE ${T_MEM_ITEM} SET status='SUPERSEDED', superseded_by=?, updated_at=?, " +
                                "valid_until=CASE WHEN valid_from>0 THEN valid_from ELSE ? END " +
                                "WHERE subject_key=? AND predicate=? AND qualifier_key='' AND status='ACTIVE' AND id<>?",
                            arrayOf<Any>(r.id, now, now, MemoryText.norm(draft.subject), draft.predicate, r.id),
                        )
                        // C2 定点修复：被取代的旧 ACTIVE 清向量（仍在同一事务内 —— 事务回滚时
                        // 向量删除一并回滚，不会出现"状态没变但向量没了"的半完成状态）。
                        // 只动刚被取代的 id，不碰同槽位其它仍 ACTIVE 的记忆。
                        supersededIds.forEach { dropVector(it) }
                        enqueueVector(r.id, now)
                    }
                    is InsertResult.Reinforced -> Unit
                    // C2：命中墓碑（拒绝/删除后同源重抽）→ 抑制，不复活、不重复出现
                    is InsertResult.Suppressed -> Unit
                    else -> Unit
                }
            }
            txDb.setTransactionSuccessful()
        } finally {
            txDb.endTransaction()
        }
        // 索引请求放在提交之后：索引线程不能读到未提交数据
        if (inserted > 0) onIndexRequested?.invoke()
        return inserted
    }

    /** 用户纠错：旧事实保留为历史，新事实以最高置信度落库。 */
    fun correct(factId: Long, newValue: String, now: Long): Long? {
        val id = store().correct(factId, newValue, now) ?: return null
        dropVector(factId)
        enqueueVector(id, now)
        onIndexRequested?.invoke()
        return id
    }

    /** 软删除：查不到、但历史还在。 */
    fun deleteFact(id: Long, now: Long): Int {
        val deleted = store().softDelete(id, now) is DeleteResult.Deleted
        if (deleted) dropVector(id)
        return if (deleted) 1 else 0
    }

    fun byId(id: Long): Fact? = queryOne("i.id=?", arrayOf(id.toString()))

    /** 历史回填留下的待确认事实。 */
    fun unconfirmed(limit: Int = 100): List<Fact> = query(
        "i.status='CANDIDATE' ORDER BY i.recorded_at DESC LIMIT $limit", emptyArray(), limit,
    )

    /**
     * 用户拒绝一条待确认候选 → REJECTED（终局）：不再出现在待确认队列，同源重抽被抑制。
     *
     * **C2 定点修复**：拒绝成功后清理该记忆的向量与重建队列 —— 非 ACTIVE 记忆不得留在
     * 有效索引里（否则 hybridSearch 仍可能召回一条用户明确拒绝过的事实）。
     * 清理放在 `store().reject()` **成功之后**：拒绝失败/不存在/状态不符时一个向量都不动。
     */
    fun rejectFact(id: Long, now: Long): Boolean {
        val f = byId(id) ?: return false
        if (f.status != FactStatus.UNCONFIRMED) return false
        if (!store().reject(id, now)) return false
        dropVector(id)
        onIndexRequested?.invoke()
        return true
    }

    /** 一条记忆的全部来源证据（UI「查看依据」）：source 原文摘录 + 角色 + 到达次数。 */
    fun sourceEvidence(id: Long): List<EvidenceRow> {
        val db = db.writableDatabase
        return db.rawQuery(
            "SELECT s.source_type, s.ref_table, s.ref_id, s.excerpt, e.role, e.seen_count, " +
                "s.captured_at FROM ${T_MEM_EVIDENCE} e JOIN ${T_MEM_SOURCE} s ON s.id=e.source_id " +
                "WHERE e.memory_id=? ORDER BY e.role, s.captured_at",
            arrayOf(id.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(EvidenceRow(
                        sourceType = c.getString(0),
                        refTable = c.getString(1),
                        refId = c.getString(2),
                        excerpt = c.getString(3) ?: "",
                        role = c.getString(4) ?: "",
                        seenCount = c.getInt(5),
                        capturedAt = c.getLong(6),
                    ))
                }
            }
        }
    }

    /**
     * 一条记忆的「提取依据」说明（UI 证据对话框标题下展示）：
     * confidence_basis（断言性质：用户确认 / 用户陈述 / 规则抽取 / 模型推断…）
     * + confidence 数值 + observed_at。只读，不泄露原文。
     */
    fun itemBasis(id: Long): String {
        val db = db.writableDatabase
        return db.rawQuery(
            "SELECT confidence_basis, confidence, observed_at, legacy_kind " +
                "FROM ${T_MEM_ITEM} WHERE id=? LIMIT 1",
            arrayOf(id.toString()),
        ).use { c ->
            if (!c.moveToFirst()) return ""
            val basis = c.getString(0) ?: ""
            val conf = c.getDouble(1)
            val kind = c.getString(3) ?: ""
            buildString {
                append("依据：").append(
                    when (basis) {
                        "USER_CONFIRMED" -> "用户确认"
                        "USER_STATED" -> "用户陈述"
                        "EXTERNAL_VERIFIED" -> "外部系统信息"
                        "RULE_EXTRACTED" -> "规则抽取"
                        "REPEATED_OBSERVATION" -> "重复观测"
                        "MODEL_INFERRED" -> "模型推断"
                        else -> basis.ifBlank { "未知" }
                    },
                )
                append("｜置信度 ").append(String.format(java.util.Locale.US, "%.2f", conf))
                if (kind.isNotBlank()) append("｜类型 ").append(kind)
            }
        }
    }

    /** 证据行（UI 用）。 */
    data class EvidenceRow(
        val sourceType: String,
        val refTable: String,
        val refId: String,
        val excerpt: String,
        val role: String,
        val seenCount: Int,
        val capturedAt: Long,
    )

    /**
     * 批量取 [ConfidenceBasis]（C3 注入用）：注入文本要标明"用户确认 / 用户陈述 / 系统抽取 /
     * 模型推断"，只靠投影后的 [SourceType] 四值不足以区分前两者。
     */
    fun bases(ids: List<Long>): Map<Long, String> {
        if (ids.isEmpty()) return emptyMap()
        val marks = ids.joinToString(",") { "?" }
        val out = HashMap<Long, String>(ids.size)
        db.readableDatabase.rawQuery(
            "SELECT id, confidence_basis FROM ${T_MEM_ITEM} WHERE id IN ($marks)",
            ids.map { it.toString() }.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) out[c.getLong(0)] = c.getString(1) ?: ""
        }
        return out
    }

    /**
     * C3：记「这些记忆被模型上下文用过」——只动使用统计，**绝不**改 status/confidence/basis。
     * 「模型用过」≠「用户再次确认」，这两件事必须分开记账。
     */
    fun touchUsed(ids: List<Long>, now: Long) {
        if (ids.isEmpty()) return
        runCatching { store().touchUsed(ids, now) }
    }

    /**
     * C4-3：自动过期 + 向量清理。
     *
     * 过期只改状态（ACTIVE → EXPIRED），随后把该记忆的向量与重建队列一并清掉 ——
     * 已失效记忆不能残留在有效召回里（与 C2 的拒绝/删除清理同一口径）。
     * 幂等：没有到期行时返回 0，不会重复触发向量删除。
     */
    /**
     * C4-3：自动过期 + 向量清理。
     *
     * **B1/P2 修复**：只清**本次实际过期**的 ID 向量 —— 旧实现每次过期都全表扫描
     * EXPIRED 行，历史一多就是 O(全部过期) 的重复清理。清理按 ID 幂等：失败的行
     * 留在 zhuli_vec_queue 里由 MemoryIndexer 重试，不会把已过期记忆恢复成有效。
     */
    fun expireDue(now: Long): List<Long> {
        val expired = store().expireDue(now)
        if (expired.isNotEmpty()) {
            expired.forEach { dropVector(it) }
            onIndexRequested?.invoke()
        }
        return expired
    }

    /**
     * 批次2：清理**孤儿队列行**与**陈旧向量**。
     *
     * 两类孤儿（真实存在，读路径安全但会永久残留）：
     * 1. 队列行为**非 ACTIVE** 事实残留：pendingVectorFacts 只取 ACTIVE + attempts<3，
     *    过期/拒绝/删除/被取代的事实对应的队列行永远不会被 drainLoop 取走；
     * 2. attempts>=3 的失败行：重试上限到达后同样永久残留。
     * 3. 陈旧向量：状态提交与 dropVector 之间进程崩溃（rejectFact/deleteFact/expireDue
     *    的 dropVector 在事务**之后**执行）会留下指向已失效事实的向量 —— 读路径已按
     *    ACTIVE 过滤（不会召回），但物理上仍是孤儿。
     *
     * 清理规则：**以主表有效状态为唯一权威**。只删"主表已不是 ACTIVE"的向量与队列行，
     * 绝不碰仍 ACTIVE 的记忆向量。幂等：可重复执行。
     */
    fun purgeDeadQueueAndStaleVectors(): Int {
        val db = db.writableDatabase
        var n = 0
        db.beginTransaction()
        try {
            // 2a) 非 ACTIVE 事实：队列行 + 陈旧向量一起删（主表已失效，向量不可能再被召回）。
            //     扫描**两张表**：队列行可能已被 dropVector 删掉（reject/expire 时），
            //     但向量行可能仍是 crash 残留 —— 只扫队列会漏掉这类孤儿。
            val queueDead = db.rawQuery(
                "SELECT q.${Db.COL_VQ_FACT} FROM ${Db.TABLE_VEC_QUEUE} q " +
                    "JOIN ${T_MEM_ITEM} i ON i.id=q.${Db.COL_VQ_FACT} " +
                    "WHERE i.status <> 'ACTIVE'",
                null,
            ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
            val vecOrphans = db.rawQuery(
                "SELECT v.${Db.COL_FV_FACT} FROM ${Db.TABLE_FACT_VEC} v " +
                    "LEFT JOIN ${T_MEM_ITEM} i ON i.id=v.${Db.COL_FV_FACT} " +
                    "WHERE i.id IS NULL OR i.status <> 'ACTIVE'",
                null,
            ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
            val deadIds = (queueDead + vecOrphans).distinct()
            for (id in deadIds) {
                db.delete(Db.TABLE_FACT_VEC, "${Db.COL_FV_FACT}=?", arrayOf(id.toString()))
                db.delete(Db.TABLE_VEC_QUEUE, "${Db.COL_VQ_FACT}=?", arrayOf(id.toString()))
                n++
            }
            // 2b) ACTIVE 但重试上限到达的：只删队列行（放弃重试），
            //     **不删向量** —— 向量若已写入就是有效的，删了反而丢召回
            // delete() 返回实际删除的行数
            n += db.delete(
                Db.TABLE_VEC_QUEUE,
                "${Db.COL_VQ_ATTEMPTS} >= 3",
                null,
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

    /**
     * 批次2：向量健康检查（自检 UI 用）。
     * @return (陈旧向量数, 孤儿队列行数) —— 理想为 (0, 0)
     */
    fun vectorHealth(): Pair<Int, Int> {
        // 陈旧向量：指向不存在或非 ACTIVE 事实的向量
        val staleVectors = db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM ${Db.TABLE_FACT_VEC} v " +
                "LEFT JOIN ${T_MEM_ITEM} i ON i.id=v.${Db.COL_FV_FACT} " +
                "WHERE i.id IS NULL OR i.status <> 'ACTIVE'",
            null,
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        // 孤儿队列行：非 ACTIVE 事实的队列行 + ACTIVE 但重试上限到达的行
        val deadQueue = db.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM ${Db.TABLE_VEC_QUEUE} q " +
                "JOIN ${T_MEM_ITEM} i ON i.id=q.${Db.COL_VQ_FACT} " +
                "WHERE i.status <> 'ACTIVE' OR q.${Db.COL_VQ_ATTEMPTS} >= 3",
            null,
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        return staleVectors to deadQueue
    }

    /**
     * 批次2：恢复被软删的记忆（[MemoryStore.restore] 的门面）。
     *
     * 补齐此前缺失的一环：恢复成 ACTIVE/CANDIDATE 后**重建向量队列** ——
     * 软删时向量已被 dropVector 删除，恢复成有效记忆却不在向量索引里，
     * 要等 rebuild()/换空间/存量补建才能召回。
     * 幂等：AlreadyPresent/NotDeleted/NotFound 不入队。
     */
    fun restoreFact(id: Long, now: Long): RestoreResult {
        val result = store().restore(id, now)
        // 只有恢复成**有效状态**（ACTIVE / 待裁决 CANDIDATE）才重建向量 ——
        // 恢复成 EXPIRED/REJECTED/SUPERSEDED 的记忆不是有效记忆，不进向量索引。
        if (result is RestoreResult.Restored &&
            (result.status == MemoryStatus.ACTIVE || result.status == MemoryStatus.CANDIDATE)
        ) {
            enqueueVector(id, now)
            onIndexRequested?.invoke()
        }
        return result
    }

    /** C4-4：一条记忆的完整修订历史（旧→新）。 */
    fun historyOf(id: Long, limit: Int = 100): List<RevisionRow> {
        if (limit <= 0) return emptyList()
        return db.readableDatabase.rawQuery(
            "SELECT revision_no, change_kind, before_json, after_json, reason, source_id, actor, created_at " +
                "FROM ${T_MEM_REVISION} WHERE memory_id=? ORDER BY revision_no LIMIT $limit",
            arrayOf(id.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(RevisionRow(
                        revisionNo = c.getInt(0),
                        changeKind = c.getString(1) ?: "",
                        beforeJson = c.getString(2) ?: "",
                        afterJson = c.getString(3) ?: "",
                        reason = c.getString(4) ?: "",
                        sourceId = c.getLong(5),
                        actor = c.getString(6) ?: "",
                        createdAt = c.getLong(7),
                    ))
                }
            }
        }
    }

    /** 修订记录（UI/审计用）。 */
    data class RevisionRow(
        val revisionNo: Int,
        val changeKind: String,
        val beforeJson: String,
        val afterJson: String,
        val reason: String,
        val sourceId: Long,
        val actor: String,
        val createdAt: Long,
    )

    /** 用户确认一条待确认事实 → ACTIVE，并进入向量索引队列。 */
    fun confirmFact(id: Long, now: Long): Boolean {
        val f = byId(id) ?: return false
        if (f.status != FactStatus.UNCONFIRMED) return false
        if (!store().confirm(id, now)) return false
        enqueueVector(id, now)
        onIndexRequested?.invoke()
        return true
    }

    fun activeOf(subject: String, predicate: String): List<Fact> = query(
        "i.status='ACTIVE' AND i.subject_key=? AND i.predicate=? ORDER BY i.confidence DESC LIMIT 50",
        arrayOf(MemoryText.norm(subject), predicate.trim()),
        limit = 50,
    )

    fun active(limit: Int = 200): List<Fact> = query(
        "i.status='ACTIVE' ORDER BY i.observed_at DESC LIMIT $limit", emptyArray(), limit,
    )

    fun activeCount(): Int = db.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM ${T_MEM_ITEM} WHERE status='ACTIVE'", null,
    ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun history(subject: String, predicate: String): List<Fact> = query(
        "i.subject_key=? AND i.predicate=? ORDER BY i.recorded_at LIMIT 100",
        arrayOf(MemoryText.norm(subject), predicate.trim()),
        limit = 100,
    )

    /** 字面检索：FTS 档只给候选 id，最终排序仍由 MemoryRanker 决定。 */
    fun search(queryText: String, now: Long, limit: Int = 8): List<FactHit> {
        val facts = active(300)
        if (queryText.isBlank()) return MemoryRanker.search(facts, queryText, now, limit)
        val s = store()
        val candidates = s.searchItems(queryText, now, 300, s.ftsMode)
        // FTS 索引是 bigram，单字查询（如「鸟」）MATCH 不到；退回全量字面打分，
        // 与旧实现一致，不能因为它没命中就说"没有记忆"。
        val pool = if (MemoryText.norm(queryText).length < 2 || candidates.isEmpty()) {
            facts
        } else {
            val ids = candidates.map { it.id }.toHashSet()
            facts.filter { it.id in ids }
        }
        return MemoryRanker.search(pool, queryText, now, limit)
    }

    /** 当前库里相互矛盾的事实对（MULTI 槽不参与）。 */
    fun conflicts(): List<Pair<Fact, Fact>> {
        val s = store()
        val actionable = s.conflictItems(300).mapNotNull { item -> byId(item.id) }
        return MemoryRanker.conflicts(actionable)
    }

    fun resolveConflict(keepId: Long, dropId: Long, now: Long): Boolean {
        // 守卫拒绝（非 actionable / keep 非 ACTIVE）时**不得**动向量 ——
        // 否则拒绝一次裁决就把有效记忆的向量删了。
        if (!store().resolveConflict(keepId, dropId, now)) return false
        dropVector(dropId)
        return true
    }

    // ---------- 向量：严格按 space 隔离（索引表仍是 v16 的两张表） ----------

    fun putVector(factId: Long, space: EmbeddingSpace, vec: FloatArray) {
        val cv = ContentValues().apply {
            put(Db.COL_FV_FACT, factId)
            put(Db.COL_FV_SPACE, space.key)
            put(Db.COL_FV_VEC, vec.toBlob())
            put(Db.COL_FV_AT, System.currentTimeMillis())
        }
        db.writableDatabase.insertWithOnConflict(
            Db.TABLE_FACT_VEC, null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun markVectorIndexed(factId: Long) {
        db.writableDatabase.delete(Db.TABLE_VEC_QUEUE, "${Db.COL_VQ_FACT}=?", arrayOf(factId.toString()))
    }

    fun markVectorFailed(factId: Long, reason: String, now: Long) {
        db.writableDatabase.execSQL(
            "UPDATE ${Db.TABLE_VEC_QUEUE} SET ${Db.COL_VQ_ATTEMPTS}=${Db.COL_VQ_ATTEMPTS}+1, " +
                "${Db.COL_VQ_ERROR}=?, ${Db.COL_VQ_AT}=? WHERE ${Db.COL_VQ_FACT}=?",
            arrayOf<Any>(reason.take(200), now, factId),
        )
    }

    fun dropVector(factId: Long) {
        val sql = db.writableDatabase
        sql.delete(Db.TABLE_FACT_VEC, "${Db.COL_FV_FACT}=?", arrayOf(factId.toString()))
        sql.delete(Db.TABLE_VEC_QUEUE, "${Db.COL_VQ_FACT}=?", arrayOf(factId.toString()))
    }

    private fun enqueueVector(factId: Long, now: Long) {
        val cv = ContentValues().apply {
            put(Db.COL_VQ_FACT, factId)
            put(Db.COL_VQ_AT, now)
        }
        db.writableDatabase.insertWithOnConflict(
            Db.TABLE_VEC_QUEUE, null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE,
        )
    }

    fun pendingVectorFacts(limit: Int = 16): List<Long> {
        val out = ArrayList<Long>()
        db.readableDatabase.rawQuery(
            "SELECT q.${Db.COL_VQ_FACT} FROM ${Db.TABLE_VEC_QUEUE} q " +
                "JOIN ${T_MEM_ITEM} i ON i.id=q.${Db.COL_VQ_FACT} " +
                "WHERE i.status='ACTIVE' AND q.${Db.COL_VQ_ATTEMPTS} < 3 " +
                "ORDER BY q.${Db.COL_VQ_AT} LIMIT $limit", null,
        ).use { c ->
            while (c.moveToNext()) out.add(c.getLong(0))
        }
        return out
    }

    fun pendingVectorCount(): Int = db.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM ${Db.TABLE_VEC_QUEUE}", null,
    ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun waitingVectorCount(): Int = db.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM ${Db.TABLE_VEC_QUEUE} WHERE ${Db.COL_VQ_ATTEMPTS} < 3", null,
    ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun failedVectorCount(): Int = db.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM ${Db.TABLE_VEC_QUEUE} WHERE ${Db.COL_VQ_ATTEMPTS} >= 3", null,
    ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun indexedSpaces(): Set<String> {
        val out = HashSet<String>()
        db.readableDatabase.rawQuery(
            "SELECT ${Db.COL_FV_SPACE} FROM ${Db.TABLE_FACT_VEC} GROUP BY ${Db.COL_FV_SPACE}", null,
        ).use { c ->
            while (c.moveToNext()) out.add(c.getString(0) ?: "")
        }
        return out
    }

    fun vectorCount(space: EmbeddingSpace): Int = db.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM ${Db.TABLE_FACT_VEC} WHERE ${Db.COL_FV_SPACE}=?", arrayOf(space.key),
    ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun enqueueAllActive(now: Long, dropSpace: String? = null): Int {
        val sql = db.writableDatabase
        if (dropSpace == null) sql.delete(Db.TABLE_FACT_VEC, null, null)
        else sql.delete(Db.TABLE_FACT_VEC, "${Db.COL_FV_SPACE}=?", arrayOf(dropSpace))
        val ids = ArrayList<Long>()
        db.readableDatabase.rawQuery(
            "SELECT id FROM ${T_MEM_ITEM} WHERE status='ACTIVE'", null,
        ).use { c ->
            while (c.moveToNext()) ids.add(c.getLong(0))
        }
        sql.beginTransaction()
        try {
            for (id in ids) {
                enqueueVector(id, now)
                sql.execSQL(
                    "UPDATE ${Db.TABLE_VEC_QUEUE} SET ${Db.COL_VQ_ATTEMPTS}=0, ${Db.COL_VQ_ERROR}='', " +
                        "${Db.COL_VQ_AT}=? WHERE ${Db.COL_VQ_FACT}=?",
                    arrayOf<Any>(now, id),
                )
            }
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
        if (ids.isNotEmpty()) onIndexRequested?.invoke()
        return ids.size
    }

    fun vectorText(factId: Long): String? {
        val item = store().readItem(factId) ?: return null
        if (item.status != MemoryStatus.ACTIVE) return null
        return item.content
    }

    suspend fun hybridSearch(
        text: String,
        provider: EmbeddingProvider,
        now: Long,
        limit: Int = 8,
    ): List<FactHit> {
        val lexical = search(text, now, 40)
        if (!provider.isAvailable()) return lexical.take(limit)
        val q = provider.embed(listOf(text)).firstOrNull() ?: return lexical.take(limit)
        val space = EmbeddingSpace.of(provider)
        val byId = active(300).associateBy { it.id }
        val semantic = ArrayList<Pair<Fact, Double>>()
        db.readableDatabase.rawQuery(
            "SELECT ${Db.COL_FV_FACT}, ${Db.COL_FV_VEC} FROM ${Db.TABLE_FACT_VEC} WHERE ${Db.COL_FV_SPACE}=?",
            arrayOf(space.key),
        ).use { c ->
            while (c.moveToNext()) {
                val fact = byId[c.getLong(0)] ?: continue
                val v = cosine(q, c.getBlob(1).toFloats()).coerceIn(0.0, 1.0)
                if (v >= 0.55) semantic.add(fact to v)
            }
        }
        val label = if (provider.isSemantic) "语义相似" else "向量相似（字面）"
        val merged = lexical.toMutableList()
        val seen = lexical.map { it.fact.id }.toHashSet()
        for ((fact, sim) in semantic.sortedByDescending { it.second }) {
            if (fact.id in seen) continue
            merged.add(FactHit(fact, sim * 0.55, listOf(label)))
        }
        return merged.sortedByDescending { it.score }.take(limit)
    }

    // ---------- 投影 ----------

    private fun queryOne(where: String, args: Array<String>): Fact? = query(where, args, 1).firstOrNull()

    private fun query(where: String, args: Array<String>, limit: Int): List<Fact> {
        val out = ArrayList<Fact>()
        val sql = """
            SELECT i.id AS id, i.subject AS subject, i.predicate AS predicate, i.value AS value,
              CASE WHEN i.legacy_kind IN ('EXPRESS','MONEY','ORDER','SCHEDULE','ADDRESS','PHONE','TODO','PREFERENCE')
                   THEN i.legacy_kind ELSE 'OTHER' END AS kind,
              i.confidence AS confidence,
              i.source_id AS source_id,
              COALESCE((SELECT s.excerpt FROM $T_MEM_EVIDENCE e JOIN $T_MEM_SOURCE s ON s.id=e.source_id
                        WHERE e.memory_id=i.id AND e.role='PRIMARY' LIMIT 1), '') AS source_text,
              i.observed_at AS observed_at, i.valid_from AS valid_from, i.valid_until AS valid_to,
              CASE WHEN i.status='CANDIDATE' THEN 'UNCONFIRMED' ELSE i.status END AS status,
              i.superseded_by AS superseded_by, i.recorded_at AS created_at, i.updated_at AS updated_at,
              i.confidence_basis AS basis
            FROM $T_MEM_ITEM i WHERE $where
        """.trimIndent()
        db.readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) out.add(read(c))
        }
        return out
    }

    private fun read(c: Cursor) = Fact(
        id = c.getLong(c.getColumnIndexOrThrow(Db.COL_F_ID)),
        subject = c.str("subject"),
        predicate = c.str("predicate"),
        value = c.str("value"),
        kind = FactKind.of(c.str("kind")),
        confidence = c.getDouble(c.getColumnIndexOrThrow("confidence")),
        // E-15：只从 basis 投影，不再 SourceType.valueOf(source_type)。
        sourceType = projectSourceType(ConfidenceBasis.of(c.str("basis"))),
        sourceId = c.getLong(c.getColumnIndexOrThrow("source_id")),
        sourceText = c.str("source_text"),
        observedAt = c.getLong(c.getColumnIndexOrThrow("observed_at")),
        validFrom = c.getLong(c.getColumnIndexOrThrow("valid_from")),
        validTo = c.getLong(c.getColumnIndexOrThrow("valid_to")),
        status = FactStatus.of(c.str("status")),
        supersededBy = c.getLong(c.getColumnIndexOrThrow("superseded_by")),
        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
        updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
    )

    private fun Cursor.str(name: String): String = getString(getColumnIndexOrThrow(name)) ?: ""
}
