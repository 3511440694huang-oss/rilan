package app.rilan.daily.data

import app.rilan.daily.core.AirQuality
import app.rilan.daily.core.BriefSlot
import app.rilan.daily.core.BriefTarget
import app.rilan.daily.core.Category
import app.rilan.daily.core.DailyWeather
import app.rilan.daily.core.NewsItem
import app.rilan.daily.core.NewsSection
import app.rilan.daily.core.Priority
import app.rilan.daily.core.ScheduleEvent
import app.rilan.daily.core.WeatherData
import app.rilan.daily.core.briefTargetNow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

/** 简报提示词的纯 JVM 测试：只比对生成的文本，不依赖 Android / 网络。 */
class DailyBriefPromptTest {

    private val nextDay = LocalDate.of(2026, 12, 8)
    private val eveningNow = LocalDateTime.of(2026, 12, 7, 21, 32)
    private val morningNow = LocalDateTime.of(2026, 12, 7, 8, 10)

    // ── 材料构造 ────────────────────────────────────────────────────────────

    private fun daily(date: String, code: Int, high: Double, low: Double, precip: Int, uv: Double) =
        DailyWeather(
            date = date,
            code = code,
            high = high,
            low = low,
            precipProb = precip,
            uvIndex = uv,
        )

    private fun weather(
        forecast: List<DailyWeather> = listOf(
            daily("2026-12-07", code = 3, high = 11.0, low = 2.0, precip = 30, uv = 2.0),
            daily("2026-12-08", code = 61, high = 6.0, low = -2.0, precip = 70, uv = 1.0),
        ),
    ) = WeatherData(
        city = "杭州",
        place = "杭州 · 西湖区",
        updatedAt = 0L,
        currentTemp = 9.4,
        feelsLike = 7.0,
        humidity = 62,
        windSpeed = 12.0,
        windDirection = 45,
        weatherCode = 3,
        isDay = false,
        high = 11.0,
        low = 2.0,
        precipProb = 30,
        uvIndex = 2.0,
        sunrise = "06:41",
        sunset = "17:02",
        daily = forecast,
        air = AirQuality(pm25 = 18.0, aqi = 42),
    )

    private fun event(
        id: String,
        title: String,
        date: String,
        time: String? = null,
        priority: Priority = Priority.MEDIUM,
    ) = ScheduleEvent(
        id = id,
        title = title,
        startDate = date,
        time = time,
        priority = priority,
    )

    private fun section(category: Category, vararg titles: String) = NewsSection(
        category = category,
        items = titles.mapIndexed { index, title ->
            NewsItem(
                id = "${category.name}-$index",
                title = title,
                url = "https://example.com/$index",
                source = "测试源",
                category = category,
                rank = index,
            )
        },
    )

    private fun input(
        target: BriefTarget,
        now: LocalDateTime,
        weather: WeatherData? = weather(),
        events: List<ScheduleEvent> = listOf(
            event("e1", "体检预约", "2026-12-08", time = "09:30", priority = Priority.HIGH),
        ),
        sections: List<NewsSection> = listOf(
            section(Category.GENERAL, "城市更新又有新进展", "地铁末班车延时"),
            section(Category.AI, "新模型发布"),
        ),
    ) = DailyBriefInput(
        target = target,
        now = now,
        weather = weather,
        events = events,
        sections = sections,
    )

    // ── 目标日 ──────────────────────────────────────────────────────────────

    @Test
    fun eveningBriefTargetsTomorrow() {
        val prompt = DailyBriefPrompt.build(input(briefTargetNow(eveningNow), eveningNow))

        assertTrue(prompt.contains("生成时间：2026-12-07 21:32（晚上）"))
        assertTrue(prompt.contains("建议日期：2026-12-08（明天）"))
        assertTrue(prompt.contains("明天"))
        assertTrue(prompt.contains("**明天值得关注**"))
        assertTrue(prompt.contains("穿衣建议"))
        assertTrue(prompt.contains("「明天出门」"))
    }

    @Test
    fun morningBriefTargetsToday() {
        val prompt = DailyBriefPrompt.build(input(briefTargetNow(morningNow), morningNow))

        assertTrue(prompt.contains("生成时间：2026-12-07 08:10（早上）"))
        assertTrue(prompt.contains("建议日期：2026-12-07（今天）"))
        assertTrue(prompt.contains("**今天值得关注**"))
        assertTrue(prompt.contains("「今天出门」"))
        assertFalse(prompt.contains("**明天值得关注**"))
    }

    // ── 天气 ────────────────────────────────────────────────────────────────

    @Test
    fun eveningBriefCarriesTomorrowForecast() {
        val prompt = DailyBriefPrompt.build(input(briefTargetNow(eveningNow), eveningNow))

        assertTrue(prompt.contains("明天预报"))
        assertTrue(prompt.contains("最高 6°C"))
        assertTrue(prompt.contains("最低 -2°C"))
        assertTrue(prompt.contains("降水概率 70%"))
        assertTrue(prompt.contains("雨"))
        // 今天的实况数据也要在：穿衣建议要参考当前体感。
        assertTrue(prompt.contains("体感 7°C"))
        assertTrue(prompt.contains("杭州 · 西湖区"))
    }

    @Test
    fun missingTomorrowForecastIsSaidOutLoud() {
        val prompt = DailyBriefPrompt.build(
            input(
                briefTargetNow(eveningNow),
                eveningNow,
                weather = weather(forecast = listOf(
                    daily("2026-12-07", code = 3, high = 11.0, low = 2.0, precip = 30, uv = 2.0),
                )),
            )
        )

        assertTrue(prompt.contains("明天预报暂未取到，只能参考今天数据"))
    }

    @Test
    fun missingWeatherFallsBackInsteadOfCrashing() {
        val prompt = DailyBriefPrompt.build(
            input(briefTargetNow(eveningNow), eveningNow, weather = null)
        )

        assertTrue(prompt.contains("没有获取到天气数据"))
        // 没有天气也要保留体裁要求，让模型知道要说明材料不足。
        assertTrue(prompt.contains("穿衣建议"))
        assertTrue(prompt.contains("材料还不够"))
        // 天气块之外的材料仍然在。
        assertTrue(prompt.contains("体检预约"))
    }

    // ── 日程只取目标日 ──────────────────────────────────────────────────────

    @Test
    fun schedulesOnlyIncludeTargetDay() {
        val mixed = listOf(
            event("today", "今日站会", "2026-12-07", time = "10:00"),
            event("tomorrow", "明日体检", "2026-12-08", time = "09:30"),
        )

        val evening = DailyBriefPrompt.build(
            input(briefTargetNow(eveningNow), eveningNow, events = mixed)
        )
        assertTrue(evening.contains("明日体检"))
        assertFalse(evening.contains("今日站会"))

        val morning = DailyBriefPrompt.build(
            input(briefTargetNow(morningNow), morningNow, events = mixed)
        )
        assertTrue(morning.contains("今日站会"))
        assertFalse(morning.contains("明日体检"))
    }

    @Test
    fun emptyScheduleSaysSo() {
        val prompt = DailyBriefPrompt.build(
            input(briefTargetNow(eveningNow), eveningNow, events = emptyList())
        )
        assertTrue(prompt.contains("明天暂时没有日程安排"))
    }

    // ── 内容条数 ────────────────────────────────────────────────────────────

    @Test
    fun contentKeepsFourPerCategoryAndTwentyTotal() {
        val oneSection = section(
            Category.GENERAL,
            "条目一", "条目二", "条目三", "条目四", "条目五", "条目六",
        )
        val manySections = (1..8).map { index ->
            section(Category.AI, "AI-$index-1", "AI-$index-2", "AI-$index-3", "AI-$index-4")
        }

        val prompt = DailyBriefPrompt.build(
            input(
                briefTargetNow(morningNow),
                morningNow,
                sections = listOf(oneSection) + manySections,
            )
        )

        // 每类最多 4 条
        assertTrue(prompt.contains("条目四"))
        assertFalse(prompt.contains("条目五"))
        // 总数最多 20 条（1 类 4 条 + 4 类 × 4 条 = 20）
        assertTrue(prompt.contains("AI-4-4"))
        assertFalse(prompt.contains("AI-5-1"))
    }

    // ── 长度 ────────────────────────────────────────────────────────────────

    @Test
    fun promptIsCappedAtSevenThousandCharacters() {
        val longTitle = "长标题".repeat(120)
        val heavySections = (1..10).map { index ->
            section(Category.GENERAL, longTitle, longTitle, longTitle, longTitle)
        }
        val heavyEvents = (1..40).map {
            event("e$it", "日程$it" + longTitle.take(60), "2026-12-08", time = "09:00")
        }

        val prompt = DailyBriefPrompt.build(
            input(
                briefTargetNow(eveningNow),
                eveningNow,
                events = heavyEvents,
                sections = heavySections,
            )
        )

        assertTrue("提示词长度 ${prompt.length} 超限", prompt.length <= 7_000)
        // 截断只砍材料，写作要求必须留下。
        assertTrue(prompt.contains("穿衣建议"))
    }

    @Test
    fun targetDateAndSlotDriveEverything() {
        val tomorrow = BriefTarget(nextDay, BriefSlot.TOMORROW)
        val prompt = DailyBriefPrompt.build(
            DailyBriefInput(
                target = tomorrow,
                now = eveningNow,
                weather = weather(),
                events = emptyList(),
                sections = emptyList(),
            )
        )
        assertEquals("明天", tomorrow.dayLabel)
        assertTrue(prompt.contains("暂时没有信息流内容"))
        assertTrue(prompt.contains("明天预报"))
        assertTrue(prompt.isNotBlank())
    }

}
