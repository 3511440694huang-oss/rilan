package app.rilan.daily.data

import android.content.Context
import app.rilan.daily.core.AppSettings
import app.rilan.daily.core.DailyWeather
import app.rilan.daily.core.HourlyWeather
import app.rilan.daily.core.WeatherData
import app.rilan.daily.core.WeatherNow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

// ─────────────────────────────────────────────────────────────────────────────
// 中国气象局数据源（weather.cma.cn）
// ─────────────────────────────────────────────────────────────────────────────
//
// 为什么换源：Open-Meteo / wttr.in / met.no 都是全球数值模式，落到中国城市
// 会与本地气象台差 2–5℃，和手机自带天气（中国气象局数据）对不上。
// weather.cma.cn 是中国气象局公共气象服务中心的对外站点，返回的是国家气象站
// 的实况与预报，城市高低温、天气现象都直接来自官方，不再拿模型值凑。
//
// 站点映射：接口以 WMO 区站号（如 54511 = 北京南郊观象台）为键，不认经纬度。
// 因此把全国 2440 个站点（区站号 + 经纬度 + 站名 + 省份）打进 assets，
// 运行时按定位坐标就近选站，离用户最近的那个官方观测点。

/** 一个气象站：区站号、经纬度、站名、所属省份。 */
internal data class CmaStation(
    val id: String,
    val latitude: Double,
    val longitude: Double,
    val name: String,
    val province: String,
)

internal object CmaStations {

    private const val ASSET = "cma_stations.tsv"

    @Volatile
    private var cached: List<CmaStation>? = null

    /** 解析 assets 里的站点表；坏行直接跳过，不因为一行脏数据让天气整体失败。 */
    internal fun parse(text: String): List<CmaStation> {
        val out = ArrayList<CmaStation>(2600)
        text.lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val parts = line.split('\t')
            if (parts.size < 5) return@forEach
            val id = parts[0].trim()
            val lat = parts[1].trim().toDoubleOrNull() ?: return@forEach
            val lon = parts[2].trim().toDoubleOrNull() ?: return@forEach
            if (id.isEmpty()) return@forEach
            out += CmaStation(id, lat, lon, parts[3].trim(), parts[4].trim())
        }
        return out
    }

    /** 就近选站：等距圆柱近似足够（误差 < 0.1%，只用来排序）。 */
    internal fun nearest(stations: List<CmaStation>, latitude: Double, longitude: Double): CmaStation? {
        if (stations.isEmpty()) return null
        if (latitude.isNaN() || longitude.isNaN()) return null
        val cosLat = cos(Math.toRadians(latitude))
        var best: CmaStation? = null
        var bestD = Double.MAX_VALUE
        for (s in stations) {
            val dx = (s.longitude - longitude) * cosLat
            val dy = s.latitude - latitude
            val d = dx * dx + dy * dy
            if (d < bestD) {
                bestD = d
                best = s
            }
        }
        return best
    }

    /** 首次读取后常驻内存（约 92 KB 文本、2440 条对象，一次解析 ~10ms）。 */
    fun load(context: Context): List<CmaStation> {
        cached?.let { return it }
        return synchronized(this) {
            cached ?: runCatching {
                context.applicationContext.assets.open(ASSET).bufferedReader().use { it.readText() }
            }.map { parse(it) }
                .getOrElse { emptyList() }
                .also { cached = it }
        }
    }
}

/** 中国气象局接口的原始地址与字段映射。 */
/**
 * 无法归类时的天气码。与 WeatherClient 内部常量同值（-1），
 * 但因为那边的 companion 是 private，这里独立声明一个，避免跨类依赖。
 */
internal const val CMA_UNKNOWN_CODE = -1

internal object CmaApi {
    const val HOST = "https://weather.cma.cn"
    fun weather(stationId: String) = "$HOST/api/weather/$stationId"
    fun hourly(stationId: String) = "$HOST/api/hourly/$stationId"

    private val DATE_TIME = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.US)

    /** "2026/12/08 23:00" → LocalDateTime；解析失败返回 null。 */
    internal fun parseDateTime(raw: String?): LocalDateTime? = runCatching {
        LocalDateTime.parse(raw.orEmpty().trim(), DATE_TIME)
    }.getOrNull()

    /** "2026/12/08" → "2026-12-08"；已是 ISO 的原样返回。 */
    internal fun isoDate(raw: String?): String {
        val s = raw.orEmpty().trim()
        return if (s.length == 10 && s[4] == '/') s.replace('/', '-') else s
    }

    /**
     * 中国气象局天气现象码 → App 内部使用的 WMO 码。
     *
     * CMA 的 1…57 / 301 / 302 是「中国天气」图标体系，不是 WMO；这里只做
     * 图标归类（晴/云/雨/雪/雷/雾），文字仍用官方原始文案 [WeatherData.conditionText]，
     * 所以即使码表归类略粗，卡片上的「天气」二字也是气象台原话。
     */
    internal fun toWmo(cmaCode: Int): Int = when (cmaCode) {
        1 -> 0            // 晴
        2 -> 2            // 多云
        3 -> 3            // 阴
        4 -> 80           // 阵雨
        5 -> 95           // 雷阵雨
        6 -> 96           // 雷阵雨伴有冰雹
        7 -> 66           // 雨夹雪（按冻雨归类，图标同为雨雪混合）
        8, 22 -> 61       // 小雨 / 小到中雨
        9, 23 -> 63       // 中雨 / 中到大雨
        10, 11, 12, 13, 24, 25, 26 -> 65 // 大雨及各级暴雨
        14 -> 85          // 阵雪
        15, 27 -> 71      // 小雪 / 小到中雪
        16, 28 -> 73      // 中雪 / 中到大雪
        17, 18, 29 -> 75  // 大雪 / 暴雪
        19, 32, 49, 53, 54, 55, 56, 57 -> 45 // 雾、霾、沙尘类统一按低能见度
        20 -> 66          // 冻雨
        21, 30, 31 -> 45  // 沙尘暴 / 浮尘 / 扬沙（低能见度图标）
        301 -> 61
        302 -> 71
        else -> CMA_UNKNOWN_CODE
    }
}

/** 日出日落：NOAA 简化算法，误差约 ±4 分钟，不额外发出一个网络请求。 */
internal object SunTimes {

    /**
     * @return 本地时区的 "HH:mm"（sunrise, sunset）；极昼/极夜返回空串。
     */
    internal fun of(date: LocalDate, latitude: Double, longitude: Double, zone: ZoneId): Pair<String, String> {
        val n = date.dayOfYear
        val g = 2.0 * PI / 365.0 * (n - 1)
        val eqTime = 229.18 * (
            0.000075 + 0.001868 * cos(g) - 0.032077 * sin(g) -
                0.014615 * cos(2 * g) - 0.040849 * sin(2 * g)
            )
        val decl = 0.006918 - 0.399912 * cos(g) + 0.070257 * sin(g) -
            0.006758 * cos(2 * g) + 0.000907 * sin(2 * g) -
            0.002697 * cos(3 * g) + 0.00148 * sin(3 * g)
        val lat = Math.toRadians(latitude)
        val cosHa = cos(Math.toRadians(90.833)) / (cos(lat) * cos(decl)) - tan(lat) * tan(decl)
        if (cosHa > 1.0 || cosHa < -1.0) return "" to ""
        val ha = Math.toDegrees(acos(cosHa))
        val sunriseUtc = 720.0 - 4.0 * (longitude + ha) - eqTime
        val sunsetUtc = 720.0 - 4.0 * (longitude - ha) - eqTime
        return clock(date, sunriseUtc, zone) to clock(date, sunsetUtc, zone)
    }

    private fun clock(date: LocalDate, utcMinutes: Double, zone: ZoneId): String {
        val at = date.atStartOfDay(ZoneOffset.UTC)
            .plusSeconds((utcMinutes * 60.0).toLong())
            .withZoneSameInstant(zone)
        return String.format(Locale.US, "%02d:%02d", at.hour, at.minute)
    }
}

/**
 * 中国气象局 JSON → 领域模型。与网络、Context 完全解耦，方便单测直击。
 *
 * 设计取舍：
 * - 温度、体感、湿度、风、天气现象、7 天高低温全部取官方值；
 * - CMA 不提供「降水概率」「紫外线」「昨日高低温」，这三项在高低温对比、
 *   小时行里用 -1 / 0 / null 表示「没有」，UI 自己隐藏，绝不拿模型值冒充官方；
 * - 日出日落本地算（只与经纬度和日期有关，和官方差几分钟）；
 * - 空气质量仍由原来的 CAMS 源补（中国气象局站点接口不含 AQI）。
 */
internal object CmaParser {

    internal fun zoneOf(settings: AppSettings): ZoneId = runCatching {
        ZoneId.of(settings.timezone)
    }.getOrDefault(ZoneId.of("Asia/Shanghai"))

    internal fun parse(
        root: JSONObject,
        hourlyRoot: JSONObject?,
        settings: AppSettings,
        station: CmaStation,
        nowOverride: ZonedDateTime? = null,
    ): WeatherData {
        val data = root.optJSONObject("data") ?: throw IOException("天气数据不完整")
        val now = data.optJSONObject("now") ?: throw IOException("天气数据不完整")
        val temp = now.optDouble("temperature", Double.NaN)
        if (temp.isNaN()) throw IOException("天气数据不完整")

        val zone = zoneOf(settings)
        val nowAt = nowOverride ?: ZonedDateTime.now(zone)
        val today = nowAt.toLocalDate()

        val dailyOut = ArrayList<DailyWeather>(7)
        val rawDaily = data.optJSONArray("daily")
        var todaySun: Pair<String, String> = "" to ""
        if (rawDaily != null) {
            for (i in 0 until rawDaily.length()) {
                val d = rawDaily.optJSONObject(i) ?: continue
                val dateText = CmaApi.isoDate(d.optString("date"))
                if (dateText.length != 10) continue
                val date = runCatching { LocalDate.parse(dateText) }.getOrNull() ?: continue
                val sun = SunTimes.of(date, station.latitude, station.longitude, zone)
                if (date == today) todaySun = sun
                dailyOut += DailyWeather(
                    date = dateText,
                    code = CmaApi.toWmo(d.optInt("dayCode", -1)),
                    high = d.optDouble("high", temp),
                    low = d.optDouble("low", temp),
                    // CMA 不给降水概率：-1 表示「没有这个字段」，UI 隐藏而不是显示 0%。
                    precipProb = -1,
                    uvIndex = 0.0,
                    sunrise = sun.first,
                    sunset = sun.second,
                )
            }
        }
        if (todaySun.first.isBlank()) {
            todaySun = SunTimes.of(today, station.latitude, station.longitude, zone)
        }
        val isDay = isDaytime(nowAt, todaySun) ?: true

        // 取「今天」那一条，而不是盲信数组第 0 条：接口每天 08:00/18:00 换版，
        // 凌晨或客户端时区与站点不一致时，第 0 条可能还是昨天，文案就会写成昨天的天气。
        val todayRaw = if (rawDaily == null) {
            null
        } else {
            var found: JSONObject? = null
            for (i in 0 until rawDaily.length()) {
                val item = rawDaily.optJSONObject(i) ?: continue
                if (CmaApi.isoDate(item.optString("date")) == today.toString()) {
                    found = item
                    break
                }
            }
            found ?: rawDaily.optJSONObject(0)
        }
        val conditionText = when {
            todayRaw == null -> ""
            isDay -> todayRaw.optString("dayText").trim()
            else -> todayRaw.optString("nightText").trim().ifBlank {
                todayRaw.optString("dayText").trim()
            }
        }

        val hourly = parseHourly(hourlyRoot, nowAt, zone)
        val todayDaily = dailyOut.firstOrNull { it.date == today.toString() }

        return WeatherData(
            city = settings.city,
            place = settings.place,
            updatedAt = System.currentTimeMillis(),
            currentTemp = temp,
            feelsLike = now.optDouble("feelst", temp),
            humidity = now.optDouble("humidity", 0.0).toInt(),
            // CMA 风速单位 m/s，卡片沿用 km/h 显示。
            windSpeed = now.optDouble("windSpeed", 0.0) * 3.6,
            windDirection = now.optDouble("windDirectionDegree", 0.0).toInt(),
            weatherCode = if (isDay) {
                CmaApi.toWmo(todayRaw?.optInt("dayCode", -1) ?: -1)
            } else {
                CmaApi.toWmo(todayRaw?.optInt("nightCode", -1) ?: -1)
            },
            isDay = isDay,
            high = todayDaily?.high ?: temp,
            low = todayDaily?.low ?: temp,
            // CMA 的 7 天从今天开始，没有昨天，无法算高低温对比；宁可不显示也不编造。
            yesterdayHigh = null,
            yesterdayLow = null,
            precipProb = -1,
            uvIndex = 0.0,
            sunrise = todaySun.first,
            sunset = todaySun.second,
            hourly = hourly,
            daily = dailyOut,
            air = null,
            conditionText = conditionText,
        )
    }

    /** 逐三小时预报拍平成「接下来 12 条」，跨天继续往后取。 */
    internal fun parseHourly(
        root: JSONObject?,
        nowAt: ZonedDateTime,
        zone: ZoneId,
    ): List<HourlyWeather> {
        if (root == null) return emptyList()
        val days = root.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<HourlyWeather>(12)
        val limit = nowAt.toLocalDateTime()
        for (i in 0 until days.length()) {
            val day = days.optJSONObject(i) ?: continue
            val list = day.optJSONArray("list") ?: continue
            for (j in 0 until list.length()) {
                val item = list.optJSONObject(j) ?: continue
                val at = CmaApi.parseDateTime(item.optString("forecastTime")) ?: continue
                if (!at.isAfter(limit)) continue
                out += HourlyWeather(
                    // 展示用 HH:mm，和原 Open-Meteo 路径一致。
                    time = String.format(Locale.US, "%02d:%02d", at.hour, at.minute),
                    temp = item.optDouble("temperature", 0.0),
                    code = CmaApi.toWmo(item.optInt("weather", -1)),
                    precipProb = -1,
                )
                if (out.size >= 12) return out
            }
        }
        return out
    }

    /** 当前是否白天：以本地日出日落为界；极昼/极夜时返回 null 交给调用方兜底。 */
    internal fun isDaytime(now: ZonedDateTime, sun: Pair<String, String>): Boolean? {
        val sunrise = sun.first.takeIf { it.isNotBlank() }?.let(::parseClock)
        val sunset = sun.second.takeIf { it.isNotBlank() }?.let(::parseClock)
        if (sunrise == null || sunset == null) return null
        val t = now.toLocalTime()
        return t >= sunrise && t < sunset
    }

    private fun parseClock(raw: String): LocalTime? = runCatching {
        LocalTime.of(raw.substring(0, 2).toInt(), raw.substring(3, 5).toInt())
    }.getOrNull()
}

/**
 * 中国气象局天气客户端：一次全量（实况 + 7 天 + 逐 3 小时）、一次轻量实况。
 *
 * 只做「取 + 解析」，不做缓存；失败抛带中文说明的 [IOException]，交给仓库回退到
 * 原来的 Open-Meteo 竞速源，保证官方源不可达时天气卡仍然有数据。
 */
internal class CmaWeatherClient(context: Context) {

    private val appContext = context.applicationContext

    private fun stationFor(settings: AppSettings): CmaStation? =
        CmaStations.nearest(
            CmaStations.load(appContext),
            settings.latitude,
            settings.longitude,
        )

    suspend fun fetch(settings: AppSettings): WeatherData = withContext(Dispatchers.IO) {
        val station = stationFor(settings) ?: throw IOException("没有找到附近的气象站")
        // 实况/预报与逐小时并行：早到的那份先解析，总耗时取较慢的一份。
        coroutineScope {
            val forecast = async { getJson(CmaApi.weather(station.id)) }
            val hourly = async { runCatching { getJson(CmaApi.hourly(station.id)) }.getOrNull() }
            CmaParser.parse(forecast.await(), hourly.await(), settings, station)
        }
    }

    suspend fun fetchNow(settings: AppSettings): WeatherNow? = withContext(Dispatchers.IO) {
        val station = stationFor(settings) ?: return@withContext null
        val root = runCatching { getJson(CmaApi.weather(station.id)) }.getOrNull()
            ?: return@withContext null
        val data = root.optJSONObject("data") ?: return@withContext null
        val now = data.optJSONObject("now") ?: return@withContext null
        val temp = now.optDouble("temperature", Double.NaN)
        if (temp.isNaN()) return@withContext null
        val zone = CmaParser.zoneOf(settings)
        val today = data.optJSONArray("daily")?.optJSONObject(0)
        val day = today?.optInt("dayCode", -1) ?: -1
        val night = today?.optInt("nightCode", day) ?: day
        val sun = today?.let {
            val date = runCatching { LocalDate.parse(CmaApi.isoDate(it.optString("date"))) }.getOrNull()
            date?.let { d -> SunTimes.of(d, station.latitude, station.longitude, zone) }
        } ?: ("" to "")
        val isDay = CmaParser.isDaytime(ZonedDateTime.now(zone), sun) ?: true
        WeatherNow(
            temp = temp,
            feelsLike = now.optDouble("feelst", temp),
            humidity = now.optDouble("humidity", 0.0).toInt(),
            windSpeed = now.optDouble("windSpeed", 0.0) * 3.6,
            windDirection = now.optDouble("windDirectionDegree", 0.0).toInt(),
            weatherCode = CmaApi.toWmo(if (isDay) day else night),
            isDay = isDay,
            fetchedAt = System.currentTimeMillis(),
        )
    }

    private suspend fun getJson(url: String): JSONObject {
        val body = Http.getText(
            url,
            headers = mapOf("Accept" to "application/json"),
            connectTimeoutMs = 2_500,
            readTimeoutMs = 6_000,
        )
        return JSONObject(body)
    }
}
