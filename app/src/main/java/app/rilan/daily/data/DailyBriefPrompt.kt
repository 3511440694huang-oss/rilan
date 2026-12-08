package app.rilan.daily.data

import app.rilan.daily.core.BriefTarget
import app.rilan.daily.core.NewsSection
import app.rilan.daily.core.ScheduleEvent
import app.rilan.daily.core.WeatherData
import app.rilan.daily.core.weatherLabel
import app.rilan.daily.core.windDirectionLabel
import app.rilan.daily.schedule.Recurrence
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/**
 * 今日简报提示词的全部材料。
 *
 * [events] 由调用方按 [BriefTarget.date] 过滤后传入；[sections] 是当前内存里的信息流。
 * 这里刻意不碰 Android / 仓库状态：纯数据进、纯字符串出，方便桌面 JVM 单测。
 */
data class DailyBriefInput(
    val target: BriefTarget,
    val now: LocalDateTime,
    val weather: WeatherData?,
    val events: List<ScheduleEvent>,
    val sections: List<NewsSection>,
)

/**
 * 把天气、日程、信息流拼成 DeepSeek 的「今日简报」提示词。
 *
 * 18:00 之后目标日是明天：日期、值得关注、穿衣建议、缓存键都按明天走；
 * 其余时间按今天。所有材料描述都只陈述事实，判断（穿多少、要不要带伞）交给模型。
 */
object DailyBriefPrompt {

    /** 提示词上限；再长只会浪费 token，材料本身也在下面按条数截断。 */
    private const val MAX_LENGTH = 7_000

    /** 材料至少保留这么多字，避免写作要求过长时把天气 / 日程全挤掉。 */
    private const val MIN_MATERIAL_LENGTH = 1_500

    /** 每类信息流最多取几条、总共最多取几条。 */
    private const val ITEMS_PER_SECTION = 4
    private const val MAX_ITEMS = 20

    /** 单日日程最多列几条，超出的日程对一天的建议意义不大。 */
    private const val MAX_EVENTS = 12

    /** 日程备注最多带几个字，避免一条长备注吃掉整段预算。 */
    private const val MAX_NOTES = 80

    private val TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private val DAY_FORMAT = DateTimeFormatter.ofPattern("M月d日")

    /** 全天日程排在最前，其次按时间，再按重要度。 */
    private val EVENT_ORDER = compareBy<ScheduleEvent> { if (it.time == null) 0 else 1 }
        .thenBy { it.time ?: "" }
        .thenByDescending { it.priority.ordinal }

    fun build(input: DailyBriefInput): String {
        val target = input.target
        val material = StringBuilder(4_000)

        material.appendLine("生成时间：${input.now.format(TIME_FORMAT)}（${periodLabel(input.now.hour)}）")
        material.appendLine("建议日期：${target.date}（${target.dayLabel}）")
        material.appendLine()

        appendWeather(material, input)
        material.appendLine()

        appendSchedules(material, input)
        material.appendLine()

        appendContent(material, input)
        material.appendLine()

        // 写作要求先算出来，保证截断只发生在材料上：把体裁要求截掉等于让模型自由发挥。
        val requirement = requirementsText(target)
        val budget = (MAX_LENGTH - requirement.length - 1).coerceAtLeast(MIN_MATERIAL_LENGTH)
        val materials = material.toString().let {
            if (it.length <= budget) it else it.take(budget)
        }
        return (materials + requirement).take(MAX_LENGTH)
    }

    // ── 天气 ────────────────────────────────────────────────────────────────

    private fun appendWeather(prompt: StringBuilder, input: DailyBriefInput) {
        prompt.appendLine("【天气】")
        val weather = input.weather
        if (weather == null) {
            prompt.appendLine(
                "暂时没有获取到天气数据，也没有任何预报可参考；穿衣建议只能依据日程与内容，" +
                    "并必须说明缺少天气材料。"
            )
            return
        }
        prompt.appendLine(
            "${weather.locationLabel}：${weather.condition}，当前 ${deg(weather.currentTemp)}，" +
                "体感 ${deg(weather.feelsLike)}。"
        )
        // 冷启动占位天气只有实时温度，high/low 被填成了当前温度；不能把这组数当成
        // 今天的高低温喂给模型，否则会写出「9–9°C」这种假预报。
        if (weather.daily.isEmpty()) {
            prompt.appendLine(
                "今天的高低温与逐日预报暂未取到（当前只有实时温度）。不要编造高低温与降水，" +
                    "穿衣建议只依据实况与体感，并明确说明预报缺失。"
            )
            return
        }
        // 中国气象局站点接口不提供降水概率与紫外线：没有就整段省略，
        // 不能把 -1 / 0 当成真实值喂给模型（会写出「降水概率 -1%」）。
        val precipText = if (weather.precipProb >= 0) "降水概率 ${weather.precipProb}%，" else ""
        val uvText = if (weather.uvIndex > 0.0) "，紫外线 ${weather.uvIndex.roundToInt()}" else ""
        prompt.appendLine(
            "今天 ${num(weather.low)}–${num(weather.high)}°C，${precipText}" +
                "湿度 ${weather.humidity}%，风 ${windDirectionLabel(weather.windDirection)} " +
                "${weather.windSpeed.roundToInt()} km/h${uvText}" +
                (weather.air?.let {
                    "，空气质量 PM2.5 ${it.pm25.roundToInt()}，AQI ${it.aqi}"
                } ?: "") + "。"
        )
        if (weather.sunrise.isNotBlank() && weather.sunset.isNotBlank()) {
            prompt.appendLine("日出 ${weather.sunrise}，日落 ${weather.sunset}。")
        }
        prompt.appendLine(forecastLine(weather, input.target))
    }

    /**
     * 目标日的预报：从 [WeatherData.daily] 里按日期找，找不到就明说，不让模型拿今天的数据冒充。
     * 早上（目标是今天）用「今天预报」，18:00 之后用「明天预报」。
     */
    private fun forecastLine(weather: WeatherData, target: BriefTarget): String {
        val day = weather.daily.firstOrNull { it.date == target.date.toString() }
        if (day == null) {
            return if (target.isTomorrow) {
                "明天预报暂未取到，只能参考今天数据。"
            } else {
                "今天预报暂未取到，只能参考当前实况。"
            }
        }
        val precip = if (day.precipProb >= 0) "，降水概率 ${day.precipProb}%" else ""
        val uv = if (day.uvIndex > 0.0) "，紫外线 ${day.uvIndex.roundToInt()}" else ""
        return "${target.dayLabel}预报：${shortDate(day.date)}，${weatherLabel(day.code)}，" +
            "最低 ${deg(day.low)}，最高 ${deg(day.high)}${precip}${uv}。"
    }

    // ── 日程 ────────────────────────────────────────────────────────────────

    private fun appendSchedules(prompt: StringBuilder, input: DailyBriefInput) {
        val target = input.target
        prompt.appendLine("【${target.dayLabel}的日程 · ${target.date}】")
        // 调用方已经按目标日筛过一遍；这里再兜一次，避免把今天或更早的日程混进明天的简报。
        val events = input.events
            .filter { runCatching { Recurrence.occursOn(it, target.date) }.getOrDefault(false) }
            .sortedWith(EVENT_ORDER)
            .take(MAX_EVENTS)
        if (events.isEmpty()) {
            prompt.appendLine(
                if (target.isTomorrow) "${target.dayLabel}暂时没有日程安排。" else "今天没有日程安排。"
            )
            return
        }
        events.forEach { event ->
            val notes = event.notes.takeIf { it.isNotBlank() }
                ?.let { "：${it.take(MAX_NOTES)}" }
                .orEmpty()
            prompt.appendLine(
                "- ${event.time ?: "全天"} ${event.title}" +
                    "（${event.kind.label}，${event.priority.label}重要）$notes"
            )
        }
    }

    // ── 信息流 ──────────────────────────────────────────────────────────────

    private fun appendContent(prompt: StringBuilder, input: DailyBriefInput) {
        prompt.appendLine("【今天收下来的内容】")
        val items = input.sections
            .filter { it.items.isNotEmpty() }
            .flatMap { section -> section.items.take(ITEMS_PER_SECTION).map { section.category.label to it } }
            .take(MAX_ITEMS)
        if (items.isEmpty()) {
            prompt.appendLine("暂时没有信息流内容。")
            return
        }
        items.forEach { (category, item) ->
            val source = item.source.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
            prompt.appendLine("- [$category] ${item.title}$source")
        }
    }

    // ── 写作要求 ────────────────────────────────────────────────────────────

    private fun requirementsText(target: BriefTarget): String {
        val day = target.dayLabel
        return (
            """
            请基于以上材料，用中文写一份${day}的简报。要求：
            1. 开头用一句话概括，不超过 45 字。
            2. 用 **${day}值得关注** 列出 3 条，每条一句话，优先选与天气、日程或重要新闻有关的。
            3. 用 **穿衣建议** 单独列一段：明确「${day}出门」的上装、下装、外套、鞋；
               结合最高/最低温、体感、降水概率、风力、紫外线，说明要不要带伞、要不要加外套；
               只依据材料，预报缺失就直接说预报没取到。
            4. 用 **给你的建议** 列出 2–3 条具体可执行的建议，不要和穿衣建议重复。
            5. 只能使用材料里的事实，不要编造；材料不足就直接说“材料还不够”。
            6. 不要一级标题，不要表格，不要寒暄，全文 400–600 字。
            """.trimIndent()
        )
    }

    // ── 小工具 ──────────────────────────────────────────────────────────────

    /** 生成时间后面那句「早上 / 下午 / 晚上」，让模型知道现在是几点写的。 */
    private fun periodLabel(hour: Int): String = when (hour) {
        in 0..4 -> "深夜"
        in 5..8 -> "早上"
        in 9..11 -> "上午"
        in 12..13 -> "中午"
        in 14..17 -> "下午"
        in 18..19 -> "傍晚"
        else -> "晚上"
    }

    private fun num(value: Double): String = value.roundToInt().toString()

    private fun deg(value: Double): String = "${num(value)}°C"

    /** "2026-12-08" → "12月8日"；坏数据原样返回，不让提示词生成失败。 */
    private fun shortDate(isoDate: String): String =
        runCatching { LocalDate.parse(isoDate).format(DAY_FORMAT) }.getOrDefault(isoDate)
}
