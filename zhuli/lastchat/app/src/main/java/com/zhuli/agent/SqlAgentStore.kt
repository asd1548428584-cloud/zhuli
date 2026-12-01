package com.zhuli.agent

import android.content.ContentValues
import android.database.Cursor
import com.zhuli.core.InboxDatabase as Db

/**
 * Agent 任务的 SQLite 实现。
 *
 * 为什么必须落库而不是留在内存：用户点「允许」可能发生在 10 分钟后，
 * 中间 App 可能被系统杀掉；WAITING_APPROVAL + pendingCall 落库后才能原样恢复。
 * 进程重启时 [markOrphansPaused] 把 RUNNING 标成 PAUSED —— 留着上下文，等用户点继续。
 */
class SqlAgentStore(private val db: Db) : AgentStore {

    /**
     * SQLite 是否支持 JSON1（`json_extract`）。
     *
     * 真实 Android 8+（SQLite 3.18+）都带 JSON1，可以在 SQL 层按
     * `pending_call` 信封里的 sessionId 精确过滤；
     * 但 Robolectric 的 SQLite 垫片可能没编译进 JSON1，此时必须**回退**到
     * Kotlin 侧解析信封（结果一致，只是多读几行）。探测一次、缓存结果。
     */
    private val json1Available: Boolean by lazy {
        runCatching {
            db.readableDatabase.rawQuery("SELECT json_extract('{\"a\":1}', '$.a')", null)
                .use { it.moveToFirst() }
            true
        }.getOrDefault(false)
    }

    /** 回退路径的安全扫描上限：足够覆盖单用户手机的聊天任务量。 */
    private val fallbackScanCap = 2_000

    /** 从一行 `pending_call` 里取 sessionId（解析失败/老格式一律返回空串）。 */
    private fun sessionOfEnvelope(raw: String?): String =
        if (raw.isNullOrBlank()) ""
        else runCatching { TaskContextCodec.decode(raw, "").sessionId }.getOrNull().orEmpty()


    override fun create(task: AgentTask): AgentTask {
        val cv = task.cv().apply { put(Db.COL_T_STEPS, 0) }
        db.writableDatabase.insertWithOnConflict(
            Db.TABLE_TASK, null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE
        )
        return task.copy(stepCount = 0)
    }

    override fun get(id: String): AgentTask? = first("${Db.COL_T_ID}=?", arrayOf(id))

    override fun update(task: AgentTask) {
        val cv = task.cv()
        db.writableDatabase.update(Db.TABLE_TASK, cv, "${Db.COL_T_ID}=?", arrayOf(task.id))
    }

    override fun transition(id: String, from: TaskStatus, to: TaskStatus, now: Long): Boolean {
        if (!from.canMoveTo(to)) return false
        val cv = ContentValues().apply {
            put(Db.COL_T_STATUS, to.name)
            put(Db.COL_T_UPDATED, now)
        }
        val n = db.writableDatabase.update(
            Db.TABLE_TASK, cv,
            "${Db.COL_T_ID}=? AND ${Db.COL_T_STATUS}=?",
            arrayOf(id, from.name),
        )
        return n > 0
    }

    override fun getPlan(taskId: String): AgentPlan? {
        val c = db.readableDatabase.rawQuery(
            "SELECT ${Db.COL_T_PLAN} FROM ${Db.TABLE_TASK} WHERE ${Db.COL_T_ID}=? LIMIT 1",
            arrayOf(taskId),
        )
        return c.use {
            if (!it.moveToFirst()) null else PlanJson.decode(it.getString(0))
        }
    }

    override fun setPlan(taskId: String, plan: AgentPlan) {
        db.writableDatabase.update(
            Db.TABLE_TASK,
            ContentValues().apply { put(Db.COL_T_PLAN, PlanJson.encode(plan)) },
            "${Db.COL_T_ID}=?",
            arrayOf(taskId),
        )
    }

    override fun appendStep(step: AgentStep): AgentStep {
        val sql = db.writableDatabase
        sql.beginTransaction()
        try {
            val seq = if (step.seq > 0) step.seq else sql.rawQuery(
                "SELECT COALESCE(MAX(${Db.COL_AS_SEQ}), -1) + 1 FROM ${Db.TABLE_STEP} WHERE ${Db.COL_AS_TASK}=?",
                arrayOf(step.taskId)
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            val cv = ContentValues().apply {
                put(Db.COL_AS_TASK, step.taskId)
                put(Db.COL_AS_SEQ, seq)
                put(Db.COL_AS_KIND, step.kind.name)
                put(Db.COL_AS_CONTENT, step.content)
                put(Db.COL_AS_TOOL, step.toolName)
                put(Db.COL_AS_ARGS, step.toolArgs)
                put(Db.COL_AS_CALLID, step.toolCallId)
                put(Db.COL_AS_CALLS, step.callsJson)
                put(Db.COL_AS_OK, if (step.ok) 1 else 0)
                put(Db.COL_AS_AT, step.at)
                put(Db.COL_AS_LATENCY, step.latencyMs)
                put(Db.COL_AS_PROVIDER, step.providerId)
            }
            val id = sql.insertWithOnConflict(
                Db.TABLE_STEP, null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE
            )
            sql.execSQL(
                "UPDATE ${Db.TABLE_TASK} SET ${Db.COL_T_STEPS}=(SELECT COUNT(*) FROM ${Db.TABLE_STEP} WHERE ${Db.COL_AS_TASK}=?), " +
                    "${Db.COL_T_UPDATED}=? WHERE ${Db.COL_T_ID}=?",
                arrayOf<Any>(step.taskId, step.at, step.taskId)
            )
            sql.setTransactionSuccessful()
            return step.copy(id = id, seq = seq)
        } finally {
            sql.endTransaction()
        }
    }

    override fun steps(taskId: String): List<AgentStep> {
        val out = ArrayList<AgentStep>()
        db.readableDatabase.rawQuery(
            "SELECT * FROM ${Db.TABLE_STEP} WHERE ${Db.COL_AS_TASK}=? ORDER BY ${Db.COL_AS_SEQ}",
            arrayOf(taskId)
        ).use { c ->
            while (c.moveToNext()) out.add(readStep(c))
        }
        return out
    }

    override fun stepsCount(taskId: String): Int = db.readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM ${Db.TABLE_STEP} WHERE ${Db.COL_AS_TASK}=?", arrayOf(taskId)
    ).use { c -> if (c.moveToNext()) c.getInt(0) else 0 }

    /**
     * C3 / P2-1：**同一会话**最近几条用户目标（旧→新）。
     *
     * 关键点：过滤发生在 **SQL 层**（`json_extract` 读 TaskContext 信封里的 sessionId），
     * 不是"先取一批再在内存里筛"—— 否则别的会话任务一多，当前会话的历史就被挤掉了。
     * 老行（无信封）`$.sessionId` 为 NULL，不会被归到任何会话名下。
     */
    override fun recentGoals(sessionId: String, limit: Int): List<String> {
        if (limit <= 0 || sessionId.isBlank()) return emptyList()

        if (json1Available) {
            // 首选：SQL 层精确过滤（别的会话再多也不影响本会话）
            return db.readableDatabase.rawQuery(
                "SELECT ${Db.COL_T_GOAL} FROM ${Db.TABLE_TASK} " +
                    "WHERE ${Db.COL_T_ORIGIN}='chat' " +
                    "AND COALESCE(json_extract(${Db.COL_T_PENDING}, '$.sessionId'), '')=? " +
                    "ORDER BY ${Db.COL_T_CREATED} DESC LIMIT $limit",
                arrayOf(sessionId),
            ).use { c ->
                buildList { while (c.moveToNext()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { add(it) } }
            }.reversed()
        }

        // 回退：读足够多的行再解析信封。上限远高于旧实现（原来是 limit*8），
        // 并用固定上限而非"按 limit 倍数"，避免别的会话任务多时把本会话历史挤掉。
        return db.readableDatabase.rawQuery(
            "SELECT ${Db.COL_T_GOAL}, ${Db.COL_T_PENDING} FROM ${Db.TABLE_TASK} " +
                "WHERE ${Db.COL_T_ORIGIN}='chat' ORDER BY ${Db.COL_T_CREATED} DESC LIMIT $fallbackScanCap",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    if (size >= limit) break
                    val raw = c.getString(1)
                    if (sessionOfEnvelope(raw) != sessionId) continue
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }.reversed()
        }
    }

    override fun recent(limit: Int): List<AgentTask> = list(
        "ORDER BY ${Db.COL_T_CREATED} DESC LIMIT $limit", emptyArray()
    )

    override fun active(): List<AgentTask> = list(
        "WHERE ${Db.COL_T_STATUS} IN ('PENDING','RUNNING','WAITING_APPROVAL','PAUSED','CANCELLING') ORDER BY ${Db.COL_T_CREATED} DESC",
        emptyArray(),
    )

    /**
     * C3：去重必须同时匹配 **dedupeKey + 时间窗 + origin + sessionId**。
     *
     * sessionId 不存在独立列里（跟着 `pending_call` 的 TaskContext 信封走），
     * 这里用 SQLite 的 `json_extract` 在 **SQL 层**过滤 —— 不新增列、不升 DB_VERSION。
     * 老行（v15 的 ToolCall 数组）`$.sessionId` 为 NULL，自然匹配不上任何会话，
     * 也就不会被新会话误复用。
     */
    override fun findActiveByDedupeKey(
        key: String, since: Long, sessionId: String, origin: String,
    ): AgentTask? {
        if (json1Available) {
            return first(
                "${Db.COL_T_DEDUPE}=? AND ${Db.COL_T_CREATED}>=? AND ${Db.COL_T_ORIGIN}=? " +
                    "AND COALESCE(json_extract(${Db.COL_T_PENDING}, '$.sessionId'), '')=? " +
                    "AND ${Db.COL_T_STATUS} IN ('PENDING','RUNNING','WAITING_APPROVAL','PAUSED','CANCELLING') " +
                    "ORDER BY ${Db.COL_T_CREATED} DESC LIMIT 1",
                arrayOf(key, since.toString(), origin, sessionId),
            )
        }
        // 回退：先按 dedupe+时间+origin+状态收窄（这些都在物理列上），再解析信封比 sessionId。
        return list(
            "WHERE ${Db.COL_T_DEDUPE}=? AND ${Db.COL_T_CREATED}>=? AND ${Db.COL_T_ORIGIN}=? " +
                "AND ${Db.COL_T_STATUS} IN ('PENDING','RUNNING','WAITING_APPROVAL','PAUSED','CANCELLING') " +
                "ORDER BY ${Db.COL_T_CREATED} DESC LIMIT 50",
            arrayOf(key, since.toString(), origin),
        ).firstOrNull { it.sessionId == sessionId }
    }

    override fun markOrphansPaused(now: Long): Int {
        val sql = db.writableDatabase
        // RUNNING 的孤儿留上下文等用户继续；CANCELLING 的孤儿说明进程在取消中途死了，
        // 不能复活成 PAUSED —— 用户已经明确取消过，直接落 CANCELLED。
        val cvPaused = ContentValues().apply {
            put(Db.COL_T_STATUS, TaskStatus.PAUSED.name)
            put(Db.COL_T_UPDATED, now)
        }
        val nPaused = sql.update(Db.TABLE_TASK, cvPaused, "${Db.COL_T_STATUS}='RUNNING'", null)
        val cvCancelled = ContentValues().apply {
            put(Db.COL_T_STATUS, TaskStatus.CANCELLED.name)
            put(Db.COL_T_UPDATED, now)
            put(Db.COL_T_FINISHED, now)
        }
        sql.update(Db.TABLE_TASK, cvCancelled, "${Db.COL_T_STATUS}='CANCELLING'", null)
        return nPaused
    }

    // ---------- v16：工具执行记录 ----------

    override fun beginToolExecution(exec: ToolExecution): ToolExecution {
        val sql = db.writableDatabase
        val cv = ContentValues().apply {
            put(Db.COL_TX_ID, exec.executionId)
            put(Db.COL_TX_TASK, exec.taskId)
            put(Db.COL_TX_TOOL, exec.tool)
            put(Db.COL_TX_ARGS, exec.args)
            put(Db.COL_TX_KEY, exec.idemKey)
            put(Db.COL_TX_STATE, exec.state.name)
            put(Db.COL_TX_RESULT, exec.result)
            put(Db.COL_TX_ERROR, exec.error)
            put(Db.COL_TX_CREATED, exec.createdAt)
            put(Db.COL_TX_UPDATED, exec.updatedAt)
            put(Db.COL_TX_ATTEMPTS, exec.attempts)
        }
        // CONFLICT_IGNORE：同 idemKey 已存在时保留原记录（幂等键唯一索引兜住并发重复）
        sql.insertWithOnConflict(
            Db.TABLE_TOOL_EXEC, null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE
        )
        return findToolExecution(exec.idemKey) ?: exec
    }

    override fun claimToolExecution(exec: ToolExecution): ToolExecution? {
        if (exec.state != ToolExecState.RUNNING) return null
        // 规则与 InMemoryAgentStore.claimToolExecution 逐条一致：
        // 首跑 attempts 必须正好 1；重试必须严格 = 旧值 + 1；其它状态不允许认领。
        if (exec.attempts < 1) return null
        val sql = db.writableDatabase
        if (exec.attempts == 1) {
            val cv = ContentValues().apply {
                put(Db.COL_TX_ID, exec.executionId)
                put(Db.COL_TX_TASK, exec.taskId)
                put(Db.COL_TX_TOOL, exec.tool)
                put(Db.COL_TX_ARGS, exec.args)
                put(Db.COL_TX_KEY, exec.idemKey)
                put(Db.COL_TX_STATE, exec.state.name)
                put(Db.COL_TX_RESULT, "")
                put(Db.COL_TX_ERROR, "")
                put(Db.COL_TX_CREATED, exec.createdAt)
                put(Db.COL_TX_UPDATED, exec.updatedAt)
                put(Db.COL_TX_ATTEMPTS, exec.attempts)
            }
            // 唯一索引 idx_tx_key 保证同一 idemKey 只有一行；冲突 = 别人先认领了
            val rowId = sql.insertWithOnConflict(
                Db.TABLE_TOOL_EXEC, null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE
            )
            if (rowId == -1L) return null
        } else {
            // 重试：**原子条件更新**。历史状态必须是 FAILED/CANCELLED，且 attempts 还是上一轮的值 ——
            // 两个执行者同时重试时只有一个能把 attempts 推进，另一个拿到 0 行更新。
            val cv = ContentValues().apply {
                put(Db.COL_TX_STATE, ToolExecState.RUNNING.name)
                put(Db.COL_TX_RESULT, "")
                put(Db.COL_TX_ERROR, "")
                put(Db.COL_TX_UPDATED, exec.updatedAt)
                put(Db.COL_TX_ATTEMPTS, exec.attempts)
            }
            val updated = sql.update(
                Db.TABLE_TOOL_EXEC, cv,
                "${Db.COL_TX_KEY}=? AND ${Db.COL_TX_ATTEMPTS}=? AND ${Db.COL_TX_STATE} IN (?,?)",
                arrayOf(
                    exec.idemKey,
                    (exec.attempts - 1).toString(),
                    ToolExecState.FAILED.name,
                    ToolExecState.CANCELLED.name,
                ),
            )
            if (updated != 1) return null
        }
        // 回读核验：返回的必须就是本次认领的那条（executionId / RUNNING / attempts 三者都对上）
        val row = findToolExecution(exec.idemKey) ?: return null
        return row.takeIf {
            it.executionId == exec.executionId &&
                it.state == ToolExecState.RUNNING &&
                it.attempts == exec.attempts
        }
    }

    override fun findToolExecution(idemKey: String): ToolExecution? {
        if (idemKey.isBlank()) return null
        return db.readableDatabase.rawQuery(
            "SELECT * FROM ${Db.TABLE_TOOL_EXEC} WHERE ${Db.COL_TX_KEY}=? LIMIT 1", arrayOf(idemKey)
        ).use { c -> if (c.moveToNext()) readExec(c) else null }
    }

    override fun updateToolExecution(exec: ToolExecution) {
        val cv = ContentValues().apply {
            put(Db.COL_TX_STATE, exec.state.name)
            put(Db.COL_TX_RESULT, exec.result)
            put(Db.COL_TX_ERROR, exec.error)
            put(Db.COL_TX_UPDATED, exec.updatedAt)
            put(Db.COL_TX_ATTEMPTS, exec.attempts)
        }
        db.writableDatabase.update(
            Db.TABLE_TOOL_EXEC, cv, "${Db.COL_TX_KEY}=?", arrayOf(exec.idemKey)
        )
    }

    override fun toolExecutions(taskId: String): List<ToolExecution> {
        val out = ArrayList<ToolExecution>()
        db.readableDatabase.rawQuery(
            "SELECT * FROM ${Db.TABLE_TOOL_EXEC} WHERE ${Db.COL_TX_TASK}=? ORDER BY ${Db.COL_TX_CREATED}",
            arrayOf(taskId)
        ).use { c -> while (c.moveToNext()) out.add(readExec(c)) }
        return out
    }

    override fun recoverRunningExecutions(now: Long, taskId: String?): Int {
        val sql = db.writableDatabase
        val cv = ContentValues().apply {
            put(Db.COL_TX_STATE, ToolExecState.UNKNOWN.name)
            put(Db.COL_TX_UPDATED, now)
        }
        val where = if (taskId == null) {
            "${Db.COL_TX_STATE} IN (?,?)"
        } else {
            "${Db.COL_TX_STATE} IN (?,?) AND ${Db.COL_TX_TASK}=?"
        }
        val args = if (taskId == null) {
            arrayOf(ToolExecState.RUNNING.name, ToolExecState.PENDING.name)
        } else {
            arrayOf(ToolExecState.RUNNING.name, ToolExecState.PENDING.name, taskId)
        }
        return sql.update(Db.TABLE_TOOL_EXEC, cv, where, args)
    }

    // ---------- 内部 ----------

    // 不再追加 LIMIT：findActiveByDedupeKey 传入的 where 自带 LIMIT 1，
    // 再拼一层会变成 "... LIMIT 1 LIMIT 1" 触发 SQLite 语法错误。
    // get() 传入的纯条件即使匹配多行，firstOrNull() 也只取第一条，语义不变。
    private fun first(where: String, args: Array<String>) = list("WHERE $where", args).firstOrNull()

    private fun list(tail: String, args: Array<String>): List<AgentTask> {
        val out = ArrayList<AgentTask>()
        db.readableDatabase.rawQuery("SELECT * FROM ${Db.TABLE_TASK} $tail", args).use { c ->
            while (c.moveToNext()) out.add(readTask(c))
        }
        return out
    }

    private fun AgentTask.cv() = ContentValues().apply {
        put(Db.COL_T_ID, id)
        put(Db.COL_T_GOAL, goal)
        put(Db.COL_T_STATUS, status.name)
        put(Db.COL_T_CREATED, createdAt)
        put(Db.COL_T_UPDATED, updatedAt)
        put(Db.COL_T_FINISHED, finishedAt)
        put(Db.COL_T_RESULT, result)
        put(Db.COL_T_ERROR, error)
        // v16 的 pending_call 列现在放 TaskContext 信封；旧行是 ToolCall 数组，Codec 两种都认。
        // 向后兼容：只设置了 pendingCall（没设置信封）的旧调用方，仍要能原样读回。
        val effectiveApproval = pendingApproval ?: pendingCall?.let { call ->
            TaskContextCodec.newApproval(
                id, sessionId, call, Risk.of(pendingRisk.ifBlank { Risk.WRITE_LOCAL.name }),
                createdAt,
            )
        }
        put(
            Db.COL_T_PENDING,
            TaskContextCodec.encode(
                TaskContext(
                    sessionId = sessionId,
                    phase = phase,
                    approval = effectiveApproval,
                    cancelReason = cancelReason,
                )
            )
        )
        put(Db.COL_T_RISK, pendingRisk)
        put(Db.COL_T_DEDUPE, dedupeKey)
        put(Db.COL_T_ORIGIN, origin)
        put(Db.COL_T_LOCAL, if (localOnly) 1 else 0)
    }

    private fun readTask(c: Cursor): AgentTask {
        val ctx = TaskContextCodec.decode(c.str(Db.COL_T_PENDING), c.str(Db.COL_T_ID))
        return AgentTask(
            id = c.str(Db.COL_T_ID),
            goal = c.str(Db.COL_T_GOAL),
            status = runCatching { TaskStatus.valueOf(c.str(Db.COL_T_STATUS)) }.getOrDefault(TaskStatus.PAUSED),
            createdAt = c.getLong(c.getColumnIndexOrThrow(Db.COL_T_CREATED)),
            updatedAt = c.getLong(c.getColumnIndexOrThrow(Db.COL_T_UPDATED)),
            finishedAt = c.getLong(c.getColumnIndexOrThrow(Db.COL_T_FINISHED)),
            result = c.str(Db.COL_T_RESULT),
            error = c.str(Db.COL_T_ERROR),
            pendingCall = ctx.approval?.call ?: CallCodec.decode(c.str(Db.COL_T_PENDING)).firstOrNull(),
            pendingRisk = c.str(Db.COL_T_RISK),
            pendingApproval = ctx.approval,
            sessionId = ctx.sessionId,
            phase = ctx.phase,
            cancelReason = ctx.cancelReason,
            dedupeKey = c.str(Db.COL_T_DEDUPE),
            origin = c.str(Db.COL_T_ORIGIN),
            stepCount = c.getInt(c.getColumnIndexOrThrow(Db.COL_T_STEPS)),
            localOnly = c.getInt(c.getColumnIndexOrThrow(Db.COL_T_LOCAL)) != 0,
        )
    }

    private fun readExec(c: Cursor) = ToolExecution(
        executionId = c.str(Db.COL_TX_ID),
        taskId = c.str(Db.COL_TX_TASK),
        tool = c.str(Db.COL_TX_TOOL),
        args = c.str(Db.COL_TX_ARGS),
        idemKey = c.str(Db.COL_TX_KEY),
        state = ToolExecState.of(c.str(Db.COL_TX_STATE)),
        result = c.str(Db.COL_TX_RESULT),
        error = c.str(Db.COL_TX_ERROR),
        attempts = c.getInt(c.getColumnIndexOrThrow(Db.COL_TX_ATTEMPTS)),
        createdAt = c.getLong(c.getColumnIndexOrThrow(Db.COL_TX_CREATED)),
        updatedAt = c.getLong(c.getColumnIndexOrThrow(Db.COL_TX_UPDATED)),
    )

    private fun readStep(c: Cursor) = AgentStep(
        id = c.getLong(c.getColumnIndexOrThrow(Db.COL_AS_ID)),
        taskId = c.str(Db.COL_AS_TASK),
        seq = c.getInt(c.getColumnIndexOrThrow(Db.COL_AS_SEQ)),
        kind = runCatching { StepKind.valueOf(c.str(Db.COL_AS_KIND)) }.getOrDefault(StepKind.NOTE),
        content = c.str(Db.COL_AS_CONTENT),
        toolName = c.str(Db.COL_AS_TOOL),
        toolArgs = c.str(Db.COL_AS_ARGS),
        toolCallId = c.str(Db.COL_AS_CALLID),
        callsJson = c.str(Db.COL_AS_CALLS),
        ok = c.getInt(c.getColumnIndexOrThrow(Db.COL_AS_OK)) != 0,
        at = c.getLong(c.getColumnIndexOrThrow(Db.COL_AS_AT)),
        latencyMs = c.getLong(c.getColumnIndexOrThrow(Db.COL_AS_LATENCY)),
        providerId = c.str(Db.COL_AS_PROVIDER),
    )

    private fun Cursor.str(name: String): String = getString(getColumnIndexOrThrow(name)) ?: ""
}
