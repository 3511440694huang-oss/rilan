package app.rilan.daily.data

import app.rilan.daily.core.EventKind
import app.rilan.daily.core.Priority
import app.rilan.daily.core.RepeatRule
import app.rilan.daily.core.ScheduleEvent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ScheduleTransfer 的纯逻辑部分：导出 / 解析 / 合并。
 *
 * 这里刻意不碰 Context 与 ContentResolver —— 备份落盘、SAF 读写只走代码审查，
 * 单测保持纯 JVM（org.json 由 testImplementation 的真实 JSON-java 提供）。
 */
class ScheduleTransferTest {

    private fun event(
        id: String,
        title: String = "交房租",
        date: String = "2026-12-08",
        time: String? = "08:30",
        notes: String = "",
        priority: Priority = Priority.MEDIUM,
        kind: EventKind = EventKind.TASK,
        repeat: RepeatRule = RepeatRule.NONE,
        done: List<String> = emptyList(),
        createdAt: Long = 1_765_000_000_000L,
    ) = ScheduleEvent(
        id = id,
        title = title,
        notes = notes,
        startDate = date,
        time = time,
        priority = priority,
        kind = kind,
        repeat = repeat,
        doneDates = done,
        createdAt = createdAt,
    )

    private fun success(result: ScheduleTransfer.ParseResult): ScheduleTransfer.ParseResult.Success {
        assertTrue("预期解析成功，实际是 $result", result is ScheduleTransfer.ParseResult.Success)
        return result as ScheduleTransfer.ParseResult.Success
    }

    private fun failure(result: ScheduleTransfer.ParseResult): ScheduleTransfer.ParseResult.Failure {
        assertTrue("预期解析失败，实际是 $result", result is ScheduleTransfer.ParseResult.Failure)
        return result as ScheduleTransfer.ParseResult.Failure
    }

    // ── 导出 → 解析 往返 ────────────────────────────────────────────────────

    @Test
    fun exportThenParseKeepsEveryField() {
        val source = listOf(
            event(
                id = "e1",
                title = "交房租",
                notes = "记得要发票",
                date = "2026-12-08",
                time = "08:30",
                priority = Priority.HIGH,
                kind = EventKind.COUNTDOWN,
                repeat = RepeatRule.MONTHLY,
                done = listOf("2026-11-08", "2026-12-08"),
            ),
            // 全天日程：time 为 null，往返后仍然是 null。
            event(
                id = "e2",
                title = "妈妈生日",
                date = "2026-03-02",
                time = null,
                kind = EventKind.BIRTHDAY,
                repeat = RepeatRule.YEARLY,
                done = emptyList(),
                createdAt = 1_760_000_000_000L,
            ),
        )

        val raw = ScheduleTransfer.buildExport(source, now = 1_765_112_000_000L)

        // envelope 元信息
        val envelope = JSONObject(raw)
        assertEquals("rilan", envelope.optString("app"))
        assertEquals("schedule", envelope.optString("type"))
        assertEquals(1, envelope.optInt("schema"))
        assertEquals(source.size, envelope.optInt("count"))
        assertEquals(1_765_112_000_000L, envelope.optLong("exportedAt"))
        assertEquals(source.size, envelope.optJSONArray("events")?.length())

        // 字段逐一还原
        val ok = success(ScheduleTransfer.parse(raw))
        assertEquals(0, ok.skipped)
        assertEquals(source, ok.events)
    }

    @Test
    fun bareArrayIsAccepted() {
        val raw = """
            [
              {"id":"a1","title":"体检","startDate":"2026-12-09","time":"09:00",
               "priority":"HIGH","kind":"TASK","repeat":"NONE","doneDates":["2026-12-09"],
               "createdAt":1765000000000}
            ]
        """.trimIndent()

        val ok = success(ScheduleTransfer.parse(raw))
        assertEquals(1, ok.events.size)
        val parsed = ok.events.first()
        assertEquals("a1", parsed.id)
        assertEquals("体检", parsed.title)
        assertEquals("2026-12-09", parsed.startDate)
        assertEquals("09:00", parsed.time)
        assertEquals(Priority.HIGH, parsed.priority)
        assertEquals(listOf("2026-12-09"), parsed.doneDates)
    }

    @Test
    fun bomAndWhitespaceAreTolerated() {
        val raw = "\uFEFF\n  [{\"id\":\"a1\",\"title\":\"散步\",\"startDate\":\"2026-12-08\"}]\n"
        assertEquals(1, success(ScheduleTransfer.parse(raw)).events.size)
    }

    // ── 非法输入 ────────────────────────────────────────────────────────────

    @Test
    fun emptyTextIsFailure() {
        failure(ScheduleTransfer.parse(""))
        failure(ScheduleTransfer.parse("   \n\t "))
    }

    @Test
    fun brokenJsonIsFailure() {
        failure(ScheduleTransfer.parse("这不是 JSON"))
        failure(ScheduleTransfer.parse("{oops"))
        failure(ScheduleTransfer.parse("[{\"title\":\"缺括号\""))
    }

    @Test
    fun envelopeWithoutEventsIsFailure() {
        failure(ScheduleTransfer.parse("{\"app\":\"rilan\",\"type\":\"schedule\"}"))
    }

    @Test
    fun otherExportTypeIsRejected() {
        failure(ScheduleTransfer.parse("{\"app\":\"rilan\",\"type\":\"records\",\"events\":[]}"))
    }

    @Test
    fun badStartDateIsSkipped() {
        val raw = """
            [
              {"id":"good","title":"有效","startDate":"2026-12-08"},
              {"id":"bad","title":"斜杠日期","startDate":"2026/12/08"},
              {"id":"bad2","title":"缺日期"},
              {"id":"empty","title":"空日期","startDate":"   "}
            ]
        """.trimIndent()

        val ok = success(ScheduleTransfer.parse(raw))
        assertEquals(1, ok.events.size)
        assertEquals("good", ok.events.first().id)
        assertEquals(3, ok.skipped)
        assertTrue(ok.warnings.isNotEmpty())
    }

    @Test
    fun tooManyEventsAreRejected() {
        val array = JSONArray()
        for (i in 0 until 5_001) {
            array.put(
                JSONObject().apply {
                    put("id", "e$i")
                    put("title", "日程 $i")
                    put("startDate", "2026-12-08")
                }
            )
        }
        val failed = failure(ScheduleTransfer.parse(array.toString()))
        assertTrue(failed.message.contains("5000"))
    }

    @Test
    fun exactlyFiveThousandEventsStillAccepted() {
        val array = JSONArray()
        for (i in 0 until 5_000) {
            array.put(
                JSONObject().apply {
                    put("id", "e$i")
                    put("title", "日程 $i")
                    put("startDate", "2026-12-08")
                }
            )
        }
        val ok = success(ScheduleTransfer.parse(array.toString()))
        assertEquals(5_000, ok.events.size)
    }

    // ── 字段清洗 ────────────────────────────────────────────────────────────

    @Test
    fun timeIsNormalizedAndInvalidTimeFallsBackToAllDay() {
        val raw = """
            [
              {"id":"t1","title":"早上","startDate":"2026-12-08","time":"8:30"},
              {"id":"t2","title":"非法","startDate":"2026-12-08","time":"25:00"},
              {"id":"t3","title":"空","startDate":"2026-12-08","time":""},
              {"id":"t4","title":"JSON null","startDate":"2026-12-08","time":null}
            ]
        """.trimIndent()

        val ok = success(ScheduleTransfer.parse(raw))
        assertEquals(4, ok.events.size)
        val byId = ok.events.associateBy { it.id }
        assertEquals("08:30", byId.getValue("t1").time)
        assertNull(byId.getValue("t2").time)
        assertNull(byId.getValue("t3").time)
        assertNull(byId.getValue("t4").time)
        assertTrue(ok.warnings.any { it.contains("时间") })
    }

    @Test
    fun blankTitleFallsBackToUntitled() {
        val raw = """[{"id":"b1","title":"   ","startDate":"2026-12-08"}]"""
        val ok = success(ScheduleTransfer.parse(raw))
        assertEquals("未命名日程", ok.events.first().title)
    }

    @Test
    fun enumerationsFallBackToDefaults() {
        val raw = """[{"id":"d1","title":"怪值","startDate":"2026-12-08","priority":"URGENT","kind":"??","repeat":"HOURLY"}]"""
        val parsed = success(ScheduleTransfer.parse(raw)).events.first()
        assertEquals(Priority.MEDIUM, parsed.priority)
        assertEquals(EventKind.TASK, parsed.kind)
        assertEquals(RepeatRule.NONE, parsed.repeat)
    }

    @Test
    fun doneDatesWithBadValuesAreFiltered() {
        val raw = """[{"id":"x","title":"完成记录","startDate":"2026-12-08","doneDates":["2026-12-08","乱写的","","2026-12-08"]}]"""
        val parsed = success(ScheduleTransfer.parse(raw)).events.first()
        assertEquals(listOf("2026-12-08"), parsed.doneDates)
    }

    @Test
    fun duplicateIdsInFileAreRegenerated() {
        val raw = """
            [
              {"id":"dup","title":"第一条","startDate":"2026-12-08"},
              {"id":"dup","title":"第二条","startDate":"2026-12-09"},
              {"title":"没有 id","startDate":"2026-12-10"}
            ]
        """.trimIndent()

        val ok = success(ScheduleTransfer.parse(raw))
        assertEquals(3, ok.events.size)
        assertEquals(3, ok.events.map { it.id }.distinct().size)
        // 第一条保留原 id，后两条重发
        assertEquals("dup", ok.events.first().id)
        assertNotEquals("dup", ok.events[1].id)
        assertTrue(ok.warnings.any { it.contains("id") })
    }

    // ── 合并 ────────────────────────────────────────────────────────────────

    @Test
    fun mergeSameIdUpdatesFieldsAndUnionsDoneDates() {
        val existing = listOf(
            event(id = "x", title = "旧标题", date = "2026-12-08", done = listOf("2026-12-08"))
        )
        val imported = listOf(
            event(
                id = "x",
                title = "新标题",
                date = "2026-12-09",
                time = "10:00",
                priority = Priority.HIGH,
                done = listOf("2026-12-09", "2026-12-08"),
                createdAt = 1_766_000_000_000L,
            )
        )

        val outcome = ScheduleTransfer.merge(existing, imported)

        assertEquals(1, outcome.updated)
        assertEquals(0, outcome.added)
        assertEquals(0, outcome.skipped)
        assertEquals(1, outcome.events.size)
        val merged = outcome.events.first()
        assertEquals("x", merged.id)
        assertEquals("新标题", merged.title)
        assertEquals("2026-12-09", merged.startDate)
        assertEquals("10:00", merged.time)
        assertEquals(Priority.HIGH, merged.priority)
        // 本机已经打过勾的日子不能被导入抹掉
        assertEquals(listOf("2026-12-08", "2026-12-09"), merged.doneDates)
    }

    @Test
    fun mergeAppendsNewIdsAndNeverDropsExisting() {
        val existing = listOf(event(id = "keep1"), event(id = "keep2", date = "2026-12-20"))
        val imported = listOf(event(id = "new1", date = "2027-01-01"))

        val outcome = ScheduleTransfer.merge(existing, imported)

        assertEquals(1, outcome.added)
        assertEquals(0, outcome.updated)
        assertEquals(
            listOf("keep1", "keep2", "new1"),
            outcome.events.map { it.id },
        )
        assertTrue(outcome.events.containsAll(existing))
    }

    @Test
    fun mergeSkipsImportedWithoutId() {
        val existing = listOf(event(id = "keep"))
        val outcome = ScheduleTransfer.merge(existing, listOf(event(id = "  ")))
        assertEquals(0, outcome.added)
        assertEquals(0, outcome.updated)
        assertEquals(1, outcome.skipped)
        assertEquals(listOf("keep"), outcome.events.map { it.id })
    }

    @Test
    fun mergeOnEmptyExistingBehavesLikeImport() {
        val imported = listOf(event(id = "a"), event(id = "b", date = "2026-12-09"))
        val outcome = ScheduleTransfer.merge(emptyList(), imported)
        assertEquals(2, outcome.added)
        assertEquals(0, outcome.updated)
        assertEquals(imported, outcome.events)
        assertFalse(outcome.events.isEmpty())
    }

    @Test
    fun exportOfEmptyListStillProducesValidEnvelope() {
        val raw = ScheduleTransfer.buildExport(emptyList(), now = 42L)
        val envelope = JSONObject(raw)
        assertEquals(0, envelope.optInt("count"))
        assertEquals(0, envelope.optJSONArray("events")?.length())
        assertTrue(success(ScheduleTransfer.parse(raw)).events.isEmpty())
    }
}
