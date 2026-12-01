package com.zhuli.agent

import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 批次 B：进程内的任务并发 / 取消协调器。
 *
 * 三条规则：
 * 1. **同一任务**同一时刻只能有一个执行路径（防止重复审批、重复 run 造成双份副作用）；
 * 2. **同一会话**的任务串行，**不同会话**可并行 —— 不用全局锁，避免一个卡住的任务拖垮整个 App；
 * 3. 取消既要写库（跨进程可信），也要在这里立标志并取消协程（让正在执行的工具尽快停下）。
 *
 * 注意：这里只管"当前进程"的并发，持久化状态仍以 [AgentStore] 为唯一事实源。
 * 进程被杀后这两张表自然清空，恢复时靠库里的 CANCELLING / PAUSED 判断。
 */
object AgentCoordinator {
    private val taskLocks = ConcurrentHashMap<String, Mutex>()
    private val sessionLocks = ConcurrentHashMap<String, Mutex>()
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val jobs = ConcurrentHashMap<String, Job>()

    /**
     * 批次4 二轮：**任务执行占用标记**。
     *
     * 只用 [taskBusy]（`Mutex.isLocked`）做"先检查后加锁"有竞争窗口：两个入口可以同时
     * 读到 false，然后一个拿到锁、另一个排进等待队列 —— 用户会看到界面卡很久。
     * 这里用 `ConcurrentHashMap.newKeySet().add` 的原子性做"唯一执行资格"：
     * add 成功才是执行者，失败立刻返回 AlreadyActive，绝不排队。
     *
     * 释放只发生在执行路径的 finally（正常返回、异常、协程取消都要释放），
     * 绝不在 [finish] 里释放 —— 否则任务刚进终态、执行栈还没退出时，新入口就能挤进来。
     */
    private val executing = ConcurrentHashMap.newKeySet<String>()

    private fun taskLock(taskId: String): Mutex = taskLocks.computeIfAbsent(taskId) { Mutex() }
    private fun sessionLock(sessionId: String): Mutex = sessionLocks.computeIfAbsent(sessionId) { Mutex() }

    /** 原子取得任务执行资格；false = 已有执行路径在推进（调用方必须直接返回，不排队）。 */
    fun tryAcquireExecution(taskId: String): Boolean = executing.add(taskId)

    /** 释放执行资格。可重复调用（幂等），不会误删别人的占用（同一任务本来就只允许一个）。 */
    fun releaseExecution(taskId: String) {
        executing.remove(taskId)
    }

    /** 仅用于自检/测试：当前有多少任务持有执行资格。 */
    fun executingTasks(): Set<String> = executing.toSet()

    /** 先会话、后任务，顺序固定，避免两把锁互相等待。 */
    suspend fun <T> withLocks(sessionId: String, taskId: String, block: suspend () -> T): T {
        val sLock = if (sessionId.isBlank()) null else sessionLock(sessionId)
        val tLock = taskLock(taskId)
        return if (sLock == null) {
            tLock.withLock { block() }
        } else {
            sLock.withLock { tLock.withLock { block() } }
        }
    }

    /**
     * 是否已有执行路径持有该任务锁。
     *
     * ⚠️ 批次4 二轮起**不要用它做"要不要执行"的判断**：它只反映当前瞬间的锁状态，
     * "先检查后加锁"之间有空窗，两个入口会同时读到 false。执行资格请用
     * [tryAcquireExecution]（原子 add），它才是唯一执行权的来源。
     * 保留本方法只为自检面板展示"任务是否正在跑"。
     */
    fun taskBusy(taskId: String): Boolean = taskLock(taskId).isLocked

    fun register(taskId: String, job: Job) {
        jobs[taskId] = job
        cancelFlags.computeIfAbsent(taskId) { AtomicBoolean(false) }
    }

    fun isCancelRequested(taskId: String): Boolean = cancelFlags[taskId]?.get() == true

    fun requestCancel(taskId: String) {
        cancelFlags.computeIfAbsent(taskId) { AtomicBoolean(false) }.set(true)
        jobs[taskId]?.cancel()
    }

    /** 任务进入终态后调用，防止标志泄漏到下一次同名任务。 */
    fun finish(taskId: String) {
        cancelFlags.remove(taskId)
        jobs.remove(taskId)
    }
}
