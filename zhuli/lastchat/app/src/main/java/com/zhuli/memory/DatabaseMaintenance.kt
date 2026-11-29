package com.zhuli.memory

/**
 * 数据库维护互斥（**连接生命周期级**，不是 restore 内部自我证明的一把锁）。
 *
 * 为什么需要它：`MemoryBackup.restore` 用 `Files.move(ATOMIC_MOVE)` 原子替换主库文件，
 * 但 Linux/Android 允许路径被替换时其他连接仍持有旧 inode —— 旧连接继续操作旧文件、
 * 新连接打开新文件，连接分裂与数据丢失。只读打开 + integrity_check **不能**证明
 * 其他连接已关闭（它只是自己打开了一个连接又关掉）。
 *
 * 机制（单进程内真实有效）：
 * - 所有生产数据库连接经 [InboxDatabase.getReadableDatabase]/[getWritableDatabase]
 *   进入时调用 [acquireConnection]（连接计数 +1）；helper close() 时
 *   [releaseConnection]（-1）。
 * - [acquireMaintenance]（restore 专用）：置维护标志，**阻止新连接创建**
 *   （[acquireConnection] 抛 [MaintenanceActiveException]），并等待计数归零。
 *   归零才返回 true（取得独占维护权）；超时返回 false（拒绝恢复，绝不硬替换）。
 * - [releaseMaintenance] 释放。
 *
 * 覆盖范围：InboxDatabase 是**全部**生产读写连接的入口（MemoryStore/MemoryMigrator
 * 只接收已打开的 db，不自建连接），所以普通读写与恢复走同一套协调机制。
 * [resetForTest] 仅测试用。
 */
object DatabaseMaintenance {

    /** 维护期间尝试创建新连接。 */
    class MaintenanceActiveException(tag: String) :
        RuntimeException("MAINTENANCE_ACTIVE: 新连接创建被阻止（$tag）")

    private val lock = Any()
    private var openConnections = 0
    private var maintenanceActive = false

    /** 连接创建入口（InboxDatabase 连接覆写调用）。 */
    fun acquireConnection(tag: String) {
        synchronized(lock) {
            if (maintenanceActive) throw MaintenanceActiveException(tag)
            openConnections++
        }
    }

    /** 连接关闭出口（InboxDatabase.close 覆写调用）。 */
    fun releaseConnection() {
        synchronized(lock) {
            if (openConnections > 0) openConnections--
            (lock as java.lang.Object).notifyAll()
        }
    }

    /**
     * 取得独占维护权：置维护标志（阻断新连接），等待已有连接全部关闭。
     * [waitMs] 超时仍有连接 → 返回 false（调用方应拒绝恢复，不得硬替换）。
     * 返回 true 时维护标志保持置位，直到 [releaseMaintenance]。
     */
    fun acquireMaintenance(waitMs: Long): Boolean {
        synchronized(lock) {
            maintenanceActive = true
            val deadline = System.currentTimeMillis() + waitMs
            try {
                while (openConnections > 0) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) return false
                    (lock as java.lang.Object).wait(remaining)
                }
                return true
            } finally {
                if (openConnections > 0) {
                    // 没取得独占权：恢复标志，避免把调用方永久锁死
                    maintenanceActive = false
                }
            }
        }
    }

    /** 释放维护权（restore finally 中调用）。 */
    fun releaseMaintenance() {
        synchronized(lock) {
            maintenanceActive = false
            (lock as java.lang.Object).notifyAll()
        }
    }

    fun openConnectionCount(): Int = synchronized(lock) { openConnections }

    fun isMaintenanceActive(): Boolean = synchronized(lock) { maintenanceActive }

    /** 仅测试：清零计数与标志（真实连接的关闭仍由调用方负责，不在这里伪造）。 */
    fun resetForTest() {
        synchronized(lock) {
            openConnections = 0
            maintenanceActive = false
            (lock as java.lang.Object).notifyAll()
        }
    }
}
