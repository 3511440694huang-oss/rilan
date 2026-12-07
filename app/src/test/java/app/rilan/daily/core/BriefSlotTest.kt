package app.rilan.daily.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

/** 简报目标日与自动执行策略的纯 JVM 测试（不碰 Android Context）。 */
class BriefSlotTest {

    private val today = LocalDate.of(2026, 12, 7)

    // ── 18:00 规则 ──────────────────────────────────────────────────────────

    @Test
    fun seventeenFiftyNineIsToday() {
        val target = briefTargetNow(LocalDateTime.of(2026, 12, 7, 17, 59))
        assertEquals(BriefSlot.TODAY, target.slot)
        assertEquals(today, target.date)
        assertEquals("今天", target.dayLabel)
        assertFalse(target.isTomorrow)
    }

    @Test
    fun eighteenSharpIsTomorrow() {
        val target = briefTargetNow(LocalDateTime.of(2026, 12, 7, 18, 0))
        assertEquals(BriefSlot.TOMORROW, target.slot)
        assertEquals(today.plusDays(1), target.date)
        assertEquals("明天", target.dayLabel)
        assertTrue(target.isTomorrow)
    }

    @Test
    fun lateEveningIsStillTomorrow() {
        val target = briefTargetNow(LocalDateTime.of(2026, 12, 7, 23, 59))
        assertEquals(BriefSlot.TOMORROW, target.slot)
        assertEquals(LocalDate.of(2026, 12, 8), target.date)
    }

    @Test
    fun beforeDawnIsToday() {
        // 凌晨打开是当天的开始，不该讲「明天」。
        val target = briefTargetNow(LocalDateTime.of(2026, 12, 8, 0, 30))
        assertEquals(BriefSlot.TODAY, target.slot)
        assertEquals(LocalDate.of(2026, 12, 8), target.date)
        assertEquals("daily_2026-12-08", target.cacheKey)
    }

    @Test
    fun briefTargetAtAcceptsExplicitDate() {
        assertEquals(BriefTarget(today, BriefSlot.TODAY), briefTargetAt(9, today))
        assertEquals(BriefTarget(today.plusDays(1), BriefSlot.TOMORROW), briefTargetAt(18, today))
    }

    // ── 缓存键 ──────────────────────────────────────────────────────────────

    @Test
    fun todayKeepsLegacyCacheKey() {
        assertEquals("daily_2026-12-07", briefTargetAt(9, today).cacheKey)
    }

    @Test
    fun tomorrowGetsSuffix() {
        assertEquals("daily_2026-12-08_tomorrow", briefTargetAt(18, today).cacheKey)
    }

    @Test
    fun eveningAndMidnightCachesNeverCollide() {
        val evening = briefTargetNow(LocalDateTime.of(2026, 12, 7, 23, 59))
        // 12/7 晚上（目标 12/8 明天）与 12/8 凌晨（目标 12/8 今天）是同一天，但必须是两份缓存。
        val midnight = briefTargetNow(LocalDateTime.of(2026, 12, 8, 0, 30))
        assertEquals(evening.date, midnight.date)
        assertNotEquals(evening.cacheKey, midnight.cacheKey)
    }

    @Test
    fun cacheKeysDifferBetweenSlots() {
        assertNotEquals(briefTargetAt(9, today).cacheKey, briefTargetAt(18, today).cacheKey)
    }

    // ── 自动简报策略 ────────────────────────────────────────────────────────

    private fun briefPolicy(
        configured: Boolean = true,
        hasCachedBrief: Boolean = false,
        loading: Boolean = false,
        hasWeather: Boolean = true,
        contentReady: Boolean = true,
    ): Boolean = AiAutoPolicy.shouldAutoGenerateBrief(
        configured = configured,
        hasCachedBrief = hasCachedBrief,
        loading = loading,
        hasWeather = hasWeather,
        contentReady = contentReady,
    )

    @Test
    fun autoBriefRunsWhenEverythingReady() {
        assertTrue(briefPolicy())
    }

    @Test
    fun autoBriefVetoedWithoutApiKey() {
        assertFalse(briefPolicy(configured = false))
    }

    @Test
    fun autoBriefVetoedWhenCacheExists() {
        assertFalse(briefPolicy(hasCachedBrief = true))
    }

    @Test
    fun autoBriefVetoedWhileLoading() {
        assertFalse(briefPolicy(loading = true))
    }

    @Test
    fun autoBriefVetoedWithoutWeather() {
        assertFalse(briefPolicy(hasWeather = false))
    }

    @Test
    fun autoBriefVetoedBeforeContentReady() {
        assertFalse(briefPolicy(contentReady = false))
    }

    @Test
    fun autoBriefVetoedWhenNothingIsKnown() {
        assertFalse(
            briefPolicy(
                configured = false,
                hasCachedBrief = true,
                loading = true,
                hasWeather = false,
                contentReady = false,
            )
        )
    }

    // ── 自动周期总结策略 ────────────────────────────────────────────────────

    private fun summaryPolicy(
        configured: Boolean = true,
        deepseekMode: Boolean = true,
        hasCurrentContent: Boolean = false,
        hasStaleContent: Boolean = false,
        recordCount: Int = 12,
        alreadyAttempted: Boolean = false,
    ): Boolean = AiAutoPolicy.shouldAutoGeneratePeriodSummary(
        configured = configured,
        deepseekMode = deepseekMode,
        hasCurrentContent = hasCurrentContent,
        hasStaleContent = hasStaleContent,
        recordCount = recordCount,
        alreadyAttempted = alreadyAttempted,
    )

    @Test
    fun autoSummaryFillsEmptyPeriod() {
        assertTrue(summaryPolicy())
    }

    @Test
    fun autoSummaryNeverOverwritesCurrentContent() {
        assertFalse(summaryPolicy(hasCurrentContent = true))
    }

    @Test
    fun autoSummaryKeepsStaleContent() {
        // 上周期还留着正文时只提示「过期」，不自动覆盖。
        assertFalse(summaryPolicy(hasStaleContent = true))
    }

    @Test
    fun autoSummaryNeedsRecords() {
        assertFalse(summaryPolicy(recordCount = 0))
    }

    @Test
    fun autoSummaryNeedsDeepSeekModeAndKey() {
        assertFalse(summaryPolicy(deepseekMode = false))
        assertFalse(summaryPolicy(configured = false))
    }

    @Test
    fun autoSummaryTriesOnlyOnce() {
        assertFalse(summaryPolicy(alreadyAttempted = true))
    }
}
