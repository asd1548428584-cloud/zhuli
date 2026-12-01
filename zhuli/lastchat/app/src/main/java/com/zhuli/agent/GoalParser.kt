package com.zhuli.agent

import java.util.Calendar
import java.util.Locale
import java.util.regex.Pattern

/**
 * 批次3：从自然语言目标里提取结构化信息（**启发式、离线可用**，不依赖模型）。
 *
 * 为什么先做启发式：
 * - 期限/优先级/约束这些信号在中文里高度模式化（"周五前""别花钱""只在本机"），
 *   规则就能抓对 90% 的情况；
 * - 模型调用昂贵且可能不可用，规划的第一步（理解目标）不能因为没网就瘫掉；
 * - 提取结果会连同原文一起交给模型复核 —— 启发式错了模型能纠正，启发式不跑模型就完全没戏。
 */
object GoalParser {

    /** 中文数字（用于"下周三"这类表达）。 */
    private val CN_NUM = mapOf(
        "一" to 1, "二" to 2, "三" to 3, "四" to 4, "五" to 5,
        "六" to 6, "天" to 0, "日" to 0, "末" to 6,
    )

    data class Signals(
        var deadline: Long = 0L,
        var priority: String = "normal",
        var constraints: List<String> = emptyList(),
        var openQuestions: List<String> = emptyList(),
    )

    /**
     * 解析目标文本。
     *
     * @param now 当前时间（期限换算基准）
     * @param recentGoals 同会话近期目标（识别"之前那个""继续"这类指代）
     */
    fun parse(raw: String, now: Long, recentGoals: List<String> = emptyList()): Signals {
        val text = raw.trim()
        val s = Signals()

        // ---- 期限 ----
        s.deadline = extractDeadline(text, now)

        // ---- 优先级 ----
        s.priority = when {
            text.contains("紧急") || text.contains("马上") || text.contains("立刻") -> "urgent"
            text.contains("不急") || text.contains("有空再说") || text.contains("慢慢") -> "low"
            else -> "normal"
        }

        // ---- 约束 ----
        s.constraints = extractConstraints(text)

        // ---- 缺失信息 ----
        s.openQuestions = extractOpenQuestions(text, recentGoals)

        return s
    }

    /** 期限：明确日期 > 周几 > "尽快/今天内"兜底。解析不到返回 0（不编造）。 */
    private fun extractDeadline(text: String, now: Long): Long {
        val cal = Calendar.getInstance(Locale.CHINA).apply { timeInMillis = now }

        // 1) "X月X日/X号"
        val md = Pattern.compile("(\\d{1,2})月(\\d{1,2})[日号]").matcher(text)
        if (md.find()) {
            return try {
                cal.apply {
                    set(Calendar.MONTH, (md.group(1)!!.toInt() - 1))
                    set(Calendar.DAY_OF_MONTH, md.group(2)!!.toInt())
                    set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59)
                }.timeInMillis
            } catch (t: Throwable) { 0L }
        }

        // 2) 周几："周五前""下周三之前"
        val wd = Pattern.compile("(?:下)?周([一二三四五六天日])").matcher(text)
        if (wd.find()) {
            val target = CN_NUM[wd.group(1)] ?: return 0L
            val isNext = text.substring(0, wd.start()).contains("下")
            cal.set(Calendar.DAY_OF_WEEK, when (target) {
                0 -> Calendar.SUNDAY
                else -> target + 1  // Calendar.MONDAY=2 … SUNDAY=1
            })
            // "下X"：若算出来的日期不晚于今天，说明已经过了 → +7 天
            if (isNext && cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 7)
            if (cal.timeInMillis <= now && !isNext) cal.add(Calendar.DAY_OF_YEAR, 7)
            cal.set(Calendar.HOUR_OF_DAY, 23); cal.set(Calendar.MINUTE, 59)
            return cal.timeInMillis
        }

        // 3) "尽快/今天内/今晚"
        return when {
            text.contains("尽快") || text.contains("今天内") || text.contains("今晚") -> {
                cal.set(Calendar.HOUR_OF_DAY, 23); cal.set(Calendar.MINUTE, 59)
                cal.timeInMillis
            }
            else -> 0L
        }
    }

    /** 约束：本地/花钱/联网/隐私类关键词。 */
    private fun extractConstraints(text: String): List<String> {
        val out = ArrayList<String>()
        when {
            text.contains("别花钱") || text.contains("不花钱") || text.contains("免费") ->
                out.add("不产生费用")
            text.contains("只在本机") || text.contains("别联网") || text.contains("不联网") ||
                text.contains("断网") ->
                out.add("只在本机完成")
            text.contains("隐私") || text.contains("别给外人") ->
                out.add("隐私优先")
            text.contains("别惊动") || text.contains("悄悄") ->
                out.add("不惊动他人")
            text.contains("别太啰嗦") || text.contains("简短") ->
                out.add("答复要简短")
        }
        return out
    }

    /**
     * 缺失关键信息：目标里出现动作但缺宾语/缺对象时追问。
     * 宁可少问（简单请求直接做），也不把每句话都变成审批流程。
     */
    private fun extractOpenQuestions(text: String, recentGoals: List<String>): List<String> {
        val out = ArrayList<String>()

        // 纯指代："它呢""那个呢""之前那个" —— 有近期目标时不算缺失（上下文已在）
        if (recentGoals.isEmpty() && (text.length <= 6)) {
            out.add("想让我做什么？说具体一点。")
            return out
        }

        // 动作 + 缺对象："帮我安排一下""弄个提醒" —— 没说什么提醒。
        // 判定要同时满足下面几条，避免把正常请求变成追问：
        //   ① 含"安排/安排一下/弄个/搞个"这类空动作；
        //   ② 不含具体名词（会议/票/闹钟/提醒…）；
        //   ③ 不含"安排好/弄好/搞定"这类**完成语**（那是结果描述，不是含糊请求）；
        //   ④ 整句足够短（≤14 字）—— 长句子自带上下文，不该再问。
        val completionWords = listOf("安排好", "安排到位", "弄好", "搞定", "处理好", "做好")
        val hasCompletion = completionWords.any { text.contains(it) }
        val vagueArrange = text.contains("安排") && !hasCompletion &&
            !text.containsAny("会议", "生日", "航班", "快递", "体检", "还款", "缴费", "出差", "旅行", "学习", "复习", "票", "闹钟", "提醒")
        val vagueMarker = (text.contains("安排一下") || text.contains("弄个") || text.contains("搞个")) && !hasCompletion
        if ((vagueArrange || vagueMarker) && text.length <= 14) {
            out.add("想安排什么？给我一点具体信息。")
        }
        return out
    }

    private fun String.containsAny(vararg words: String): Boolean = words.any { contains(it) }
}
