package com.zhuli.memory

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.zhuli.core.InboxDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * **C1-B4 验收：完整 v16 库 → v18 的真实升级验收**（Robolectric 层，设备层见
 * `MemoryMigrationDeviceTest`）。
 *
 * 与 `MemorySchemaUpgradeTest` 的分工：那边管「结构对不对、旧表丢没丢」，
 * 本文件管「数据搬得对不对、账本闭不闭合、升级后业务还能不能用」。
 *
 * 样本覆盖任务书第三部分要求的十类数据：
 * 1. 正常 ACTIVE 记忆（id=1）
 * 2. CANDIDATE 记忆（id=2，旧状态 UNCONFIRMED）
 * 3. DELETED / EXPIRED / REJECTED 历史记录（id=3/4/5）
 * 4. SUPERSEDED 记录及其替代关系（id=10 → id=11）
 * 5. 相同内容但状态不同的记录（id=20 ACTIVE vs id=21 DELETED）
 * 6. 相同来源的重复记录（id=30/31 同载体 chat#1）
 * 7. 有向量数据的记录（id=1/11/30，两个 embedding space）
 * 8. 等待向量重建的记录（zhuli_vec_queue fact 1/2）
 * 9. 无法映射或孤立的旧关联（id=40 悬空载体 / id=41 未知来源类型 / id=42 负 source_id）
 * 10. 空值、边界值及历史异常数据（id=50/51 空内容、52 敏感、53 超长、54 NaN 置信度、55 未知状态）
 *
 * 账本算术：legacyRows=20 = inserted 14 + merged 1 + skippedEmpty 2 + skippedSecret 1
 * + skippedTooLong 1 + rejected 1。任何一项对不上即数据丢失或错分类。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.zhuli.testutil.PlainTestApp::class)
class MemoryMigrationAcceptanceTest {

    private lateinit var ctx: Context
    private val dbName = "zhuli_inbox.db"
    private val helpers = mutableListOf<InboxDatabase>()

    /** 打开库并登记 helper（tearDown 统一 close —— 连接生命周期必须归还计数）。 */
    private fun openDb(): SQLiteDatabase {
        val helper = InboxDatabase(ctx)
        helpers += helper
        return helper.readableDatabase
    }

    private fun openDbHelper(): InboxDatabase {
        val helper = InboxDatabase(ctx)
        helpers += helper
        return helper
    }

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(dbName)
        MemoryMigrator.MigrationFaultInjection.reset()
    }

    @After fun tearDown() {
        MemoryMigrator.MigrationFaultInjection.reset()
        helpers.forEach { runCatching { it.close() } }
        helpers.clear()
        DatabaseMaintenance.resetForTest()
        ctx.deleteDatabase(dbName)
    }

    // ==================== 样本构造 ====================

    /**
     * 用真实 v16 DDL（15 表 + 19 索引）建库并灌入十类样本。
     * 返回升级前快照（行数 + 关键内容），作为升级后对照基准。
     */
    private fun buildV16Sample(): BeforeSnapshot {
        val raw = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        for (sql in V16_SCHEMA) raw.execSQL(sql)

        // 载体表：五种来源各一行（id 1..5），供来源映射与悬空引用使用
        raw.execSQL("INSERT INTO inbox(id,source,package_name,app_label,title,text,received_at) " +
            "VALUES(1,'chat','com.tencent.mm','微信','聊天','文三路 100 号',1700000000000)")
        raw.execSQL("INSERT INTO inbox(id,source,package_name,app_label,title,text,received_at) " +
            "VALUES(2,'notification','com.taobao.taobao','淘宝','通知','取件码 8899',1700000001000)")
        raw.execSQL("INSERT INTO inbox(id,source,package_name,app_label,title,text,received_at) " +
            "VALUES(3,'sms','com.android.sms','短信','短信','验证码 1234',1700000002000)")
        raw.execSQL("INSERT INTO inbox(id,source,package_name,app_label,title,text,received_at) " +
            "VALUES(4,'share','com.zhuli.app','分享','分享','链接内容',1700000003000)")
        raw.execSQL("INSERT INTO inbox(id,source,package_name,app_label,title,text,received_at) " +
            "VALUES(5,'link','com.android.browser','浏览器','链接','网页内容',1700000004000)")

        // 十类样本事实（id 见类注释）
        fun fact(id: Int, subject: String, predicate: String, value: String, type: String = "USER",
                 sid: Int = 0, status: String = "ACTIVE", conf: Any = 0.9,
                 validTo: Long = 0L, supersededBy: Int = 0, observed: Long = 1000L) {
            raw.execSQL(
                "INSERT INTO zhuli_fact(id,subject,predicate,value,kind,confidence,source_type," +
                    "source_id,source_text,observed_at,valid_from,valid_to,status," +
                    "superseded_by,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                arrayOf<Any>(
                    id, subject, predicate, value, "ADDRESS", conf, type, sid, "样本来源原文",
                    observed, 0L, validTo, status, supersededBy.toLong(), 1000L, 1000L,
                ),
            )
        }
        fact(1, "我", "住址", "文三路 100 号")                       // S1 ACTIVE
        fact(2, "我", "公司", "在阿里云上班", type = "INFERRED", status = "UNCONFIRMED") // S2 CANDIDATE
        fact(3, "我", "住址", "已搬走的旧地址", status = "DELETED")   // S3
        fact(4, "我", "住址", "过期的看房地址", status = "EXPIRED", validTo = 5000L) // S3
        fact(5, "我", "住址", "测试拒绝的地址", status = "REJECTED")  // S3
        fact(10, "我", "住址", "老小区 3 号楼", status = "SUPERSEDED", supersededBy = 11) // S4
        fact(11, "我", "住址", "新小区 5 号楼")                      // S4 替代目标
        fact(20, "我", "电话", "13800000000")                        // S5
        fact(21, "我", "电话", "13800000000", status = "DELETED")     // S5 同内容不同状态
        fact(30, "我", "车牌", "浙A12345", sid = 1)                  // S6
        fact(31, "我", "车牌", "浙A12345", sid = 1)                  // S6 同来源重复
        fact(40, "我", "邮箱", "悬空载体甲", sid = 999)        // S9 悬空载体（值不用邮箱格式，避免撞凭证规则）
        fact(41, "我", "别名", "不迁移的类型乙", type = "WEIRD_TYPE")   // S9 未知来源类型（谓词不用"密码"，避免撞凭证规则）
        fact(42, "我", "身高", "175", sid = -5)                      // S9 负 source_id
        fact(50, "", "住址", "空主体")                               // S10 空 subject
        fact(51, "我", "住址", "")                                   // S10 空 value
        fact(52, "我", "身份证", "110101199001011234")               // S10 敏感
        fact(53, "我", "备注", "x".repeat(1100))                    // S10 超长（> VALUE_MAX=1024）
        fact(54, "我", "工号", "E-77", conf = "N/A")          // S10 文本型垃圾置信度（SQLite 存不了 NaN，TEXT 才是真实历史形态）
        fact(55, "我", "昵称", "小张", status = "WEIRD")              // S10 未知状态

        // S7 向量：两个 embedding space
        raw.execSQL("INSERT INTO zhuli_fact_vec(fact_id,space,vec,at) VALUES(1,'hash-2gram-v1|256',X'0011',1000)")
        raw.execSQL("INSERT INTO zhuli_fact_vec(fact_id,space,vec,at) VALUES(11,'semantic-v2',X'2233',1000)")
        raw.execSQL("INSERT INTO zhuli_fact_vec(fact_id,space,vec,at) VALUES(30,'hash-2gram-v1|256',X'4455',1000)")

        // S8 重建队列
        raw.execSQL("INSERT INTO zhuli_vec_queue(fact_id,attempts,last_error,at) VALUES(1,0,'',1000)")
        raw.execSQL("INSERT INTO zhuli_vec_queue(fact_id,attempts,last_error,at) VALUES(2,1,'IO_ERROR',1000)")

        raw.version = 16
        val snap = BeforeSnapshot(
            factCount = count(raw, "zhuli_fact"),
            inboxCount = count(raw, "inbox"),
            factValues = column(raw, "zhuli_fact", "value"),
            vecSpaces = column(raw, "zhuli_fact_vec", "space", orderBy = "fact_id"),
            queueIds = columnLong(raw, "zhuli_vec_queue", "fact_id", orderBy = "fact_id"),
        )
        raw.close()
        return snap
    }

    private data class BeforeSnapshot(
        val factCount: Int,
        val inboxCount: Int,
        val factValues: List<String>,
        val vecSpaces: List<String>,
        val queueIds: List<Long>,
    )

    // ==================== 4.1 正常升级 ====================

    @Test
    fun `A01 完整十类样本升级后账本闭合且旧表改名`() {
        val before = buildV16Sample()
        val db = openDb()
        val report = InboxDatabase.lastMigrationReport

        assertEquals("升级后版本应为 19", 19, userVersion(db))
        assertNotNull("迁移账本应已生成", report)
        assertEquals("legacyRows", before.factCount, report!!.legacyRows)
        // inserted=15（1,2,3,4,5,10,11,20,21,30,40,41,42,54,55；55 未知状态仍迁移为 REJECTED）；
        // merged=1（31 Duplicate）；skippedEmpty=2（50,51）；skippedSecret=1（52）；
        // skippedTooLong=1（53）；rejected=0（守卫拒绝只发生在运行期写入）
        assertEquals("inserted", 15, report.inserted)
        assertEquals("merged", 1, report.merged)
        assertEquals("skippedEmpty", 2, report.skippedEmpty)
        assertEquals("skippedSecret", 1, report.skippedSecret)
        assertEquals("skippedTooLong", 1, report.skippedTooLong)
        assertEquals("rejected", 0, report.rejected)
        assertEquals("failed 必须为 0", 0, report.failed)
        assertTrue("不变量应全部为零", report.invariants.values.all { it == 0 })
        assertEquals("账本算术闭合：分类和应等于旧表行数",
            report.inserted + report.merged + report.skippedEmpty + report.skippedSecret +
                report.skippedTooLong + report.rejected, report.legacyRows)

        assertFalse("zhuli_fact 应已改名", MemorySchema.tableExists(db, "zhuli_fact"))
        assertTrue("zhuli_fact_v1 应存在", MemorySchema.tableExists(db, "zhuli_fact_v1"))
        assertEquals("旧表行数不变", before.factCount, count(db, "zhuli_fact_v1"))
        assertEquals("inbox 行数不变", before.inboxCount, count(db, "inbox"))
        assertEquals("新记忆条数 = inserted（Duplicate 合并不新增）", 15, count(db, T_MEM_ITEM))
        db.close()
    }

    @Test
    fun `A02 升级后 6 张新表与索引齐全`() {
        buildV16Sample()
        val db = openDb()
        assertEquals("6 张基表", 6, MemorySchema.existingBaseTableCount(db))
        for (idx in MemorySchema.NORMAL_INDEXES) assertTrue("索引缺失：$idx", MemorySchema.indexExists(db, idx))
        for (idx in MemorySchema.UNIQUE_INDEXES) assertTrue("唯一索引缺失：$idx", MemorySchema.indexExists(db, idx))
        db.close()
    }

    // ==================== 4.2 数据完整性 ====================

    @Test
    fun `A03 状态逐一保留且删除记录不复活`() {
        buildV16Sample()
        val db = openDb()
        val statuses = column(db, "${T_MEM_ITEM}", "status")
        assertEquals(15, statuses.size)
        // ACTIVE=8（1,11,20,30,40,41,42,54）；CANDIDATE=1（2）；DELETED=2（3,21 同内容不同状态不合并）；
        // EXPIRED=1（4）；REJECTED=2（5 + 未知状态 55）；SUPERSEDED=1（10）
        assertEquals("ACTIVE 应为 8", 8, statuses.count { it == "ACTIVE" })
        assertEquals("CANDIDATE 应为 1（旧 UNCONFIRMED）", 1, statuses.count { it == "CANDIDATE" })
        assertEquals("DELETED 应为 2（3 与 21，同内容不同状态不合并）", 2, statuses.count { it == "DELETED" })
        assertEquals("EXPIRED 应为 1", 1, statuses.count { it == "EXPIRED" })
        assertEquals("REJECTED 应为 2（旧 REJECTED 5 + 未知状态 55）", 2, statuses.count { it == "REJECTED" })
        assertEquals("SUPERSEDED 应为 1（旧 10）", 1, statuses.count { it == "SUPERSEDED" })
        // 检索层不得复活任何历史状态
        val store = MemoryStore(db)
        val phone = store.searchItems("电话", 2_000_000L)
        assertEquals("检索电话只能命中 ACTIVE 的 13800000000", 1, phone.size)
        assertTrue(phone[0].value.contains("13800000000"))
        db.close()
    }

    @Test
    fun `A04 superseded_by 替代链映射到新 ID`() {
        buildV16Sample()
        val db = openDb()
        // 旧链：老小区 3 号楼（旧 id 10）→ 新小区 5 号楼（旧 id 11）
        val newOld = db.rawQuery(
            "SELECT id FROM $T_MEM_ITEM WHERE value='老小区 3 号楼'", null,
        ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        val newTarget = db.rawQuery(
            "SELECT id FROM $T_MEM_ITEM WHERE value='新小区 5 号楼' AND status='ACTIVE'", null,
        ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        assertTrue("老值行应存在", newOld > 0)
        assertEquals("新链 superseded_by 应指向新 ACTIVE ID", newTarget,
            scalarLong(db, "SELECT superseded_by FROM $T_MEM_ITEM WHERE id=$newOld"))
        assertNotEquals(0L, newTarget)
        db.close()
    }

    @Test
    fun `A05 向量按 idMap 改挂且 space 不混用`() {
        val before = buildV16Sample()
        val db = openDb()
        val spaces = mutableMapOf<Long, String>()
        db.rawQuery("SELECT fact_id, space FROM zhuli_fact_vec ORDER BY fact_id", null).use { c ->
            while (c.moveToNext()) spaces[c.getLong(0)] = c.getString(1)
        }
        assertEquals("向量行数不变", before.vecSpaces.size, spaces.size)
        val idOfValue = { value: String ->
            db.rawQuery("SELECT id FROM $T_MEM_ITEM WHERE value=? LIMIT 1", arrayOf(value))
                .use { if (it.moveToFirst()) it.getLong(0) else 0L }
        }
        // fact 1（文三路 100 号，hash 空间）
        assertEquals("hash 向量应挂在文三路 100 号的新 id 上",
            "hash-2gram-v1|256", spaces[idOfValue("文三路 100 号")])
        // fact 11（新小区 5 号楼，semantic 空间）
        assertEquals("semantic 向量应挂在新小区 5 号楼（替代链目标）",
            "semantic-v2", spaces[idOfValue("新小区 5 号楼")])
        // fact 30（浙A12345，hash 空间；31 合并到 30，向量挂实际命中项）
        assertEquals("车牌向量应挂在浙A12345", "hash-2gram-v1|256", spaces[idOfValue("浙A12345")])
        db.close()
    }

    @Test
    fun `A06 向量重建队列改挂且不静默丢失`() {
        val before = buildV16Sample()
        val db = openDb()
        val queueIds = columnLong(db, "zhuli_vec_queue", "fact_id", orderBy = "fact_id").sorted()
        assertEquals("队列行数不变", before.queueIds.size, queueIds.size)
        val idOfValue = { value: String ->
            db.rawQuery("SELECT id FROM $T_MEM_ITEM WHERE value=? LIMIT 1", arrayOf(value))
                .use { if (it.moveToFirst()) it.getLong(0) else 0L }
        }
        assertTrue("队列应含文三路 100 号的新 id", queueIds.contains(idOfValue("文三路 100 号")))
        assertTrue("队列应含在阿里云上班的新 id（CANDIDATE 也保留重建请求）",
            queueIds.contains(idOfValue("在阿里云上班")))
        // 无孤儿向量、无未映射向量（样本里未造孤儿；账本已断言 failed=0）
        db.close()
    }

    @Test
    fun `A07 被跳过与拒绝的数据可解释去向`() {
        buildV16Sample()
        val db = openDb()   // 先开库触发迁移，再读账本
        val report = InboxDatabase.lastMigrationReport!!
        assertEquals("zhuli_fact_v1 应含全部 20 条（含跳过/拒绝）", 20, count(db, "zhuli_fact_v1"))
        // 敏感与超长原文留在旧表，不进新记忆
        assertEquals(0, scalar(db, "SELECT COUNT(*) FROM $T_MEM_ITEM WHERE value LIKE '%110101199001011234%'"))
        val longX = "x".repeat(50)
        assertEquals(0, scalar(db, "SELECT COUNT(*) FROM $T_MEM_ITEM WHERE value LIKE '%$longX%'"))
        // 未知来源类型的原始值留在 payload_json，不静默改语义
        val payload = db.rawQuery(
            "SELECT payload_json FROM $T_MEM_ITEM WHERE value='不迁移的类型乙'", null,
        ).use { if (it.moveToFirst()) it.getString(0) else "" }
        assertTrue("payload 应记录 legacy_source_type", payload.contains("WEIRD_TYPE"))
        assertEquals("悬空载体计数", 1, report.danglingRef)
        assertEquals("未知来源类型计数", 1, report.unknownSourceType)
        assertEquals("负 source_id 计数", 1, report.invalidSourceId)
        assertEquals("NaN 置信度回退计数", 1, report.invalidConfidence)
        assertEquals("未知状态计数", 1, report.unknownStatus)
        db.close()
    }

    // ==================== 4.3 重复打开与重复升级 ====================

    @Test
    fun `A08 同一库连续打开三次不重复迁移不重复插入`() {
        buildV16Sample()
        repeat(3) {
            val db = openDb()
            assertEquals("第 $it 次打开：item 应恒为 15", 15, count(db, T_MEM_ITEM))
            assertEquals("第 $it 次打开：source 不应重复累积",
                scalar(db, "SELECT COUNT(*) FROM $T_MEM_SOURCE"),
                scalar(db, "SELECT COUNT(DISTINCT independent_key) FROM $T_MEM_SOURCE"))
            assertEquals("第 $it 次打开：证据不重复", 15,
                scalar(db, "SELECT COUNT(*) FROM $T_MEM_EVIDENCE"))
            assertEquals("第 $it 次打开：队列恒为 2", 2, count(db, "zhuli_vec_queue"))
            db.close()
        }
        // 账本不累计：最后一次打开的账本仍是首次迁移的报告
        assertEquals(20, InboxDatabase.lastMigrationReport!!.legacyRows)
    }

    // ==================== 7 升级后的业务兼容性 ====================

    @Test
    fun `A09 升级后增删改查全链路可用`() {
        buildV16Sample()
        val db = openDb()
        val store = MemoryStore(db)

        val activeBefore = store.countActive()
        assertTrue("升级后应有 ACTIVE 记忆", activeBefore >= 8)

        // 新建
        val created = store.insert(
            MemoryDraft(
                memoryType = MemoryType.FACT,
                subject = "我", predicate = "城市", value = "杭州",
                basis = ConfidenceBasis.USER_STATED, confidence = 0.9,
                source = SourceRef.userMessage(), excerpt = "对话里说住杭州",
            ),
            3_000_000L,
        )
        assertTrue("新建应成功", created is InsertResult.Created)
        assertEquals("ACTIVE +1", activeBefore + 1, store.countActive())

        // 查询：老数据与新数据都能命中（检索是 bigram 切分，须用两字词）
        assertTrue("老记忆可检索", store.searchItems("文三", 3_000_000L).isNotEmpty())
        assertTrue("新记忆可检索", store.searchItems("杭州", 3_000_000L).isNotEmpty())
        assertEquals("住址类只返回 ACTIVE/CANDIDATE 两条",
            2, store.searchItems("住址", 3_000_000L).size)

        // 软删 + 恢复语义（检索是 bigram，须用两字词）
        val oldId = store.searchItems("文三", 3_000_000L).first().id
        store.softDelete(oldId, 3_100_000L)
        assertTrue("软删后不再命中", store.searchItems("文三", 3_100_000L).isEmpty())
        assertEquals("ACTIVE -1", activeBefore, store.countActive())

        // 纠错：旧值 SUPERSEDED、新值 ACTIVE、检索返回新值
        val target = store.searchItems("住址", 3_100_000L).first { it.value == "新小区 5 号楼" }
        store.correct(target.id, "新小区 6 号楼", 3_200_000L)
        val corrected = store.searchItems("小区", 3_200_000L)
        assertEquals(1, corrected.size)
        assertEquals("纠错后检索返回新值", "新小区 6 号楼", corrected.first().value)
        db.close()
    }

    @Test
    fun `A10 迁移后旧数据参与新业务（按时间与状态查询）`() {
        buildV16Sample()
        val db = openDb()
        val store = MemoryStore(db)
        // 按时间范围查历史（observed_at 保留原值）
        val history = db.rawQuery(
            "SELECT COUNT(*) FROM $T_MEM_ITEM WHERE status='DELETED' AND observed_at > 0", null,
        ).use { if (it.moveToFirst()) it.getInt(0) else -1 }
        assertEquals("DELETED 历史行保留且时间戳保留", 2, history)
        // 来源与证据可查
        val evidence = db.rawQuery(
            "SELECT COUNT(*) FROM $T_MEM_EVIDENCE e JOIN $T_MEM_SOURCE s ON s.id=e.source_id " +
                "WHERE s.source_type='CHAT_MESSAGE'", null,
        ).use { if (it.moveToFirst()) it.getInt(0) else -1 }
        assertTrue("chat 载体的事实应有 PRIMARY 证据", evidence >= 1)
        // 重复去重：再插一条同内容同来源 → Duplicate 零副作用
        val dup = store.insert(
            MemoryDraft(
                memoryType = MemoryType.FACT,
                subject = "我", predicate = "车牌", value = "浙A12345",
                basis = ConfidenceBasis.USER_STATED, confidence = 0.9,
                source = SourceRef.chat(1), excerpt = "聊天里说了两次",
            ),
            4_000_000L,
        )
        assertTrue("同内容同来源应判 Duplicate", dup is InsertResult.Duplicate)
        assertEquals("Duplicate 零副作用：item 仍 15", 15, count(db, T_MEM_ITEM))
        db.close()
    }

    // ==================== 5 故障注入（helper 层：版本不得推进） ====================

    @Test
    fun `A11 迁移中途故障回滚后版本仍为 16 重试成功`() {
        buildV16Sample()
        MemoryMigrator.MigrationFaultInjection.afterSomeRows = true
        var openError: Throwable? = null
        var openHelper: InboxDatabase? = null
        try {
            openHelper = openDbHelper()
            openHelper.readableDatabase
        } catch (t: Throwable) {
            openError = t
        }
        assertNotNull("故障应冒泡为打开失败", openError)
        openHelper?.close()   // 释放文件锁，避免污染后续直接打开
        // 库处于可识别状态：版本 16、旧表完好、无半迁移
        val raw = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        assertEquals("版本不得推进", 16, userVersion(raw))
        assertEquals("旧事实完好", 20, count(raw, "zhuli_fact"))
        assertFalse("不得出现半迁移的新表", MemorySchema.tableExists(raw, T_MEM_ITEM))
        assertFalse("不得出现 zhuli_fact_v1", MemorySchema.tableExists(raw, "zhuli_fact_v1"))
        assertEquals("向量完好", 3, count(raw, "zhuli_fact_vec"))
        assertEquals("队列完好", 2, count(raw, "zhuli_vec_queue"))
        raw.close()

        // 重试：解除注入后重新打开，迁移完整成功
        MemoryMigrator.MigrationFaultInjection.reset()
        openDb()   // 触发 onUpgrade（构造本身不开库）
        val report = InboxDatabase.lastMigrationReport
        assertTrue("重试应成功", report != null)
        assertEquals("failed=0", 0, report!!.failed)
        assertEquals(15, count(openDb(), T_MEM_ITEM))
    }

    // ==================== 工具 ====================

    private fun count(db: SQLiteDatabase, table: String): Int =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    private fun scalar(db: SQLiteDatabase, sql: String): Int =
        db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getInt(0) else -1 }

    private fun scalarLong(db: SQLiteDatabase, sql: String): Long =
        db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    private fun column(db: SQLiteDatabase, table: String, col: String, orderBy: String = "id"): List<String> {
        val out = ArrayList<String>()
        db.rawQuery("SELECT $col FROM $table ORDER BY $orderBy", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0) ?: "")
        }
        return out
    }

    private fun columnLong(db: SQLiteDatabase, table: String, col: String, orderBy: String = "id"): List<Long> {
        val out = ArrayList<Long>()
        db.rawQuery("SELECT $col FROM $table ORDER BY $orderBy", null).use { c ->
            while (c.moveToNext()) out.add(c.getLong(0))
        }
        return out
    }

    private fun userVersion(db: SQLiteDatabase): Int =
        db.rawQuery("PRAGMA user_version", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
}
