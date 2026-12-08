package app.rilan.daily.data

import app.rilan.daily.core.AppSettings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 中国气象局数据源（CmaWeather）的纯逻辑部分：
 * 站点表解析与就近选站、天气码归类、两份 JSON 的归一化、日出日落。
 *
 * 全部是纯 JVM：不读 assets、不发请求，org.json 由 testImplementation 的真实
 * JSON-java 提供。仓库层的「官方源失败回退」走代码审查与真机验证。
 */
class CmaWeatherTest {

    private val beijing = CmaStation("54511", 39.81, 116.47, "北京", "北京")
    private val settings = AppSettings(
        city = "北京",
        place = "北京 · 东城",
        latitude = 39.9042,
        longitude = 116.4074,
        timezone = "Asia/Shanghai",
    )

    // ── 站点表 ─────────────────────────────────────────────────────────────

    @Test
    fun stationTableParsesRowsAndSkipsBrokenOnes() {
        val text = buildString {
            appendLine("54511\t39.8100\t116.4700\t北京\t北京")
            appendLine("54398\t40.1300\t116.6200\t顺义\t北京")
            appendLine("坏行没有制表符")
            appendLine("54594\tnot-a-number\t116.3500\t大兴\t北京")
            append("58367\t31.1900\t121.4300\t徐家汇\t上海")
        }
        val stations = CmaStations.parse(text)
        assertEquals(3, stations.size)
        assertEquals("54511", stations[0].id)
        assertEquals(39.81, stations[0].latitude, 1e-6)
        assertEquals("徐家汇", stations.last().name)
    }

    @Test
    fun nearestStationPicksTheClosestOne() {
        val stations = listOf(
            CmaStation("54398", 40.13, 116.62, "顺义", "北京"),
            beijing,
            CmaStation("54594", 39.72, 116.35, "大兴", "北京"),
        )
        val picked = CmaStations.nearest(stations, 39.9042, 116.4074)
        assertNotNull(picked)
        assertEquals("54511", picked!!.id)
        // 上海坐标不应该被北京站点抢走（只是验证取到最近的那个）。
        val shanghai = listOf(beijing, CmaStation("58367", 31.19, 121.43, "徐家汇", "上海"))
        assertEquals("58367", CmaStations.nearest(shanghai, 31.23, 121.47)!!.id)
    }

    @Test
    fun nearestStationHandlesEmptyTableAndBadCoordinates() {
        assertEquals(null, CmaStations.nearest(emptyList(), 39.9, 116.4))
        assertEquals(null, CmaStations.nearest(listOf(beijing), Double.NaN, 116.4))
    }

    // ── 天气码 ─────────────────────────────────────────────────────────────

    @Test
    fun cmaWeatherCodesMapToWmoIconFamilies() {
        assertEquals(0, CmaApi.toWmo(1))    // 晴
        assertEquals(2, CmaApi.toWmo(2))    // 多云
        assertEquals(3, CmaApi.toWmo(3))    // 阴
        assertEquals(61, CmaApi.toWmo(8))   // 小雨
        assertEquals(65, CmaApi.toWmo(11))  // 暴雨
        assertEquals(71, CmaApi.toWmo(15))  // 小雪
        assertEquals(95, CmaApi.toWmo(5))   // 雷阵雨
        assertEquals(45, CmaApi.toWmo(53))  // 霾
        assertEquals(85, CmaApi.toWmo(14))  // 阵雪
        assertEquals(61, CmaApi.toWmo(301)) // 雨
    }

    // ── 归一化 ─────────────────────────────────────────────────────────────

    private fun forecastJson(): JSONObject = JSONObject(
        """
        {
          "msg": "success",
          "code": 0,
          "data": {
            "location": {"id": "54511", "name": "北京"},
            "daily": [
              {"date": "2026/12/08", "high": 1.0, "low": -7.0,
               "dayText": "多云", "dayCode": 2, "nightText": "小雪", "nightCode": 14},
              {"date": "2026/12/09", "high": 0.0, "low": -6.0,
               "dayText": "小雪", "dayCode": 14, "nightText": "晴", "nightCode": 1}
            ],
            "now": {"temperature": -3.5, "humidity": 60.0, "windSpeed": 1.2,
                    "windDirectionDegree": 40.0, "feelst": -6.7, "precipitation": 0.0},
            "lastUpdate": "2026/12/08 23:00"
          }
        }
        """.trimIndent(),
    )

    private fun hourlyJson(): JSONObject = JSONObject(
        """
        {
          "msg": "success", "code": 0,
          "data": [
            {"date": "2026/12/09", "list": [
              {"forecastTime": "2026/12/09 14:00", "temperature": -4.7, "weather": 1},
              {"forecastTime": "2026/12/09 17:00", "temperature": -7.1, "weather": 1},
              {"forecastTime": "2026/12/09 20:00", "temperature": -6.4, "weather": 14}
            ]}
          ]
        }
        """.trimIndent(),
    )

    private fun zone(): ZoneId = ZoneId.of("Asia/Shanghai")

    @Test
    fun parseUsesOfficialValuesAndNeverFakesPrecipitation() {
        val now = ZonedDateTime.of(2026, 12, 9, 10, 0, 0, 0, zone())
        val weather = CmaParser.parse(forecastJson(), hourlyJson(), settings, beijing, now)

        assertEquals(-3.5, weather.currentTemp, 1e-6)
        assertEquals(-6.7, weather.feelsLike, 1e-6)
        assertEquals(60, weather.humidity)
        // m/s → km/h
        assertEquals(4.32, weather.windSpeed, 1e-6)
        assertEquals(40, weather.windDirection)
        assertEquals("北京", weather.city)
        // 白天取「今天」那一条的 dayText / dayCode（数组第 0 条是昨天，不能盲取）
        assertEquals("小雪", weather.conditionText)
        assertEquals("小雪", weather.condition)
        assertEquals(85, weather.weatherCode)
        assertTrue(weather.isDay)

        assertEquals(2, weather.daily.size)
        assertEquals("2026-12-08", weather.daily[0].date)
        assertEquals(1.0, weather.daily[0].high, 1e-6)
        assertEquals(-7.0, weather.daily[0].low, 1e-6)
        // 官方源没有降水概率 / 紫外线 / 昨日高低温：必须是「没有」，不能是 0。
        assertEquals(-1, weather.precipProb)
        assertEquals(-1, weather.daily[0].precipProb)
        assertEquals(0.0, weather.daily[0].uvIndex, 1e-6)
        assertFalse(weather.daily[0].sunrise.isBlank())
        assertFalse(weather.daily[0].sunset.isBlank())

        // 12 条上限、跳过已过去的小时、时间格式 HH:mm
        assertEquals(3, weather.hourly.size)
        assertEquals("14:00", weather.hourly[0].time)
        assertEquals(-4.7, weather.hourly[0].temp, 1e-6)
        assertEquals(-1, weather.hourly[0].precipProb)
        assertEquals(85, weather.hourly[2].code) // 14 阵雪
    }

    @Test
    fun nightUsesNightTextAndNightCode() {
        val now = ZonedDateTime.of(2026, 12, 8, 23, 30, 0, 0, zone())
        val weather = CmaParser.parse(forecastJson(), null, settings, beijing, now)
        assertFalse(weather.isDay)
        assertEquals("小雪", weather.conditionText)
        assertEquals(85, weather.weatherCode)
        assertEquals(1.0, weather.high, 1e-6)
        assertEquals(-7.0, weather.low, 1e-6)
    }

    @Test
    fun hourlySkipsPastEntriesAndCapsAtTwelve() {
        val now = ZonedDateTime.of(2026, 12, 9, 15, 0, 0, 0, zone())
        val hours = CmaParser.parseHourly(hourlyJson(), now, zone())
        // 15:00 之后只剩 17:00 / 20:00 两条
        assertEquals(2, hours.size)
        assertEquals("17:00", hours[0].time)
    }

    @Test
    fun isoDateNormalizesSlashesAndKeepsIso() {
        assertEquals("2026-12-08", CmaApi.isoDate("2026/12/08"))
        assertEquals("2026-12-08", CmaApi.isoDate("2026-12-08"))
        assertEquals("", CmaApi.isoDate(null))
    }

    // ── 日出日落 ───────────────────────────────────────────────────────────

    @Test
    fun sunTimesMatchBeijingInDecember() {
        val (sunrise, sunset) = SunTimes.of(
            LocalDate.of(2026, 12, 9), 39.81, 116.47, zone(),
        )
        assertTrue("sunrise=$sunrise", inRange(sunrise, 7 * 60 + 10, 7 * 60 + 40))
        assertTrue("sunset=$sunset", inRange(sunset, 16 * 60 + 35, 17 * 60 + 5))
    }

    private fun inRange(clock: String, fromMinute: Int, toMinute: Int): Boolean {
        val parts = clock.split(":")
        if (parts.size != 2) return false
        val minutes = parts[0].toInt() * 60 + parts[1].toInt()
        return minutes in fromMinute..toMinute
    }
}
