package app.rilan.daily.core

import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 简报的「目标日」：18:00 之后打开给的是明天的建议，其余时间（含 0–4 点）给今天。
 *
 * 早晚两份分开缓存，互不覆盖；也保证「18 点后生成了明天的简报」不会顺手把
 * 当天早上那份顶掉。
 */
enum class BriefSlot { TODAY, TOMORROW }

/** 简报目标日。[date] 是这份简报建议针对的那一天，[slot] 只表示它是今天还是明天。 */
data class BriefTarget(
    val date: LocalDate,
    val slot: BriefSlot,
) {
    val isTomorrow: Boolean get() = slot == BriefSlot.TOMORROW

    /** 提示词与界面文案里的「今天」/「明天」。 */
    val dayLabel: String get() = if (isTomorrow) "明天" else "今天"

    /**
     * 本机 AI 缓存键，落在 SharedPreferences 的 `ai_` 前缀下。
     * TODAY 沿用 1.8.x 的 `daily_<date>`（旧缓存升级后照样能读），TOMORROW 加 `_tomorrow` 后缀。
     */
    val cacheKey: String
        get() = if (isTomorrow) "daily_${date}_tomorrow" else "daily_$date"
}

/** 18:00 起按明天给建议。 */
private const val TOMORROW_FROM_HOUR = 18

/**
 * 按小时算目标日：`hour >= 18` → 明天，否则今天。
 *
 * 0–4 点算今天：凌晨打开是当天的开始，不该去讲「明天」。
 */
fun briefTargetAt(hour: Int, today: LocalDate = LocalDate.now()): BriefTarget =
    if (hour >= TOMORROW_FROM_HOUR) {
        BriefTarget(today.plusDays(1), BriefSlot.TOMORROW)
    } else {
        BriefTarget(today, BriefSlot.TODAY)
    }

/** 按当前时间算目标日。 */
fun briefTargetNow(now: LocalDateTime = LocalDateTime.now()): BriefTarget =
    briefTargetAt(now.hour, now.toLocalDate())

/**
 * 自动执行策略。全部是纯函数，放在这里而不是仓库里，方便桌面 JVM 直接单测。
 *
 * 宁可少生成一次（等下一次心跳），也不要在条件不满足时白烧一次 token。
 */
object AiAutoPolicy {

    /**
     * 是否该自动生成简报。
     *
     * 必须同时满足：已配置 DeepSeek Key、目标日还没有缓存正文、没有正在生成、
     * 已经有天气、信息流或收录记录已就绪（首个安装内容还没回来时先不生成）。
     */
    fun shouldAutoGenerateBrief(
        configured: Boolean,
        hasCachedBrief: Boolean,
        loading: Boolean,
        hasWeather: Boolean,
        contentReady: Boolean,
    ): Boolean = configured && !hasCachedBrief && !loading && hasWeather && contentReady

    /**
     * 是否该自动补一份周期总结。
     *
     * 只补空：当前周期已有正文、或者还留着上一周期的旧正文时都不动，
     * 避免覆盖用户/外部 AI 已经写好的内容；本轮已经试过就不再试。
     */
    fun shouldAutoGeneratePeriodSummary(
        configured: Boolean,
        deepseekMode: Boolean,
        hasCurrentContent: Boolean,
        hasStaleContent: Boolean,
        recordCount: Int,
        alreadyAttempted: Boolean,
    ): Boolean =
        configured && deepseekMode && !hasCurrentContent && !hasStaleContent &&
            recordCount > 0 && !alreadyAttempted
}
