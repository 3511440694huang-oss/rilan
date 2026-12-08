package app.rilan.daily.data

import android.content.Context
import android.util.Log
import app.rilan.daily.BuildConfig
import app.rilan.daily.core.AirQuality
import app.rilan.daily.core.AppSettings
import app.rilan.daily.core.CityResult
import app.rilan.daily.core.DailyWeather
import app.rilan.daily.core.HourlyWeather
import app.rilan.daily.core.WeatherData
import app.rilan.daily.core.WeatherNow
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlin.math.abs
import java.util.concurrent.CancellationException

/**
 * Open-Meteo 天气源（免 Key，不需要配额）。
 *
 * 设计约定：
 * - 只拉取与解析，不做缓存（缓存归仓库管）。
 * - 失败抛 [HttpException] 或带中文信息的 [IOException]，由仓库捕获后展示。
 * - 「今天 / 昨天」以接口返回的 timezone 为准（用户设备时区可能与城市不同）。
 */
class WeatherClient(context: Context? = null) {

    /**
     * 官方源（中国气象局 weather.cma.cn）：有 Context 才能读 assets 里的全国站点表。
     * 它是首选源；不可达时自动回退到下面的 Open-Meteo 竞速链，天气卡不会空窗。
     */
    private val cma = context?.let { CmaWeatherClient(it) }

    /**
     * 空气质量是可选模块：放进独立作用域并行拉取。
     *
     * 之前 air 和天气在同一个 coroutineScope 里，`await` 即使超时也会被结构化并发
     * 拖到子任务结束，空气慢 5–7 秒就等于天气慢 5–7 秒。现在只等 [AIR_WAIT_MS]，
     * 等不到就丢掉这一小块数据，天气照常成功返回。
     */
    private val optionalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 空气质量是小时级数据，30 分钟内复用，避免每轮全量天气都多打一次接口。 */
    @Volatile private var cachedAir: AirQuality? = null
    @Volatile private var cachedAirAt = 0L
    @Volatile private var cachedAirLat = Double.NaN
    @Volatile private var cachedAirLon = Double.NaN

    /**
     * 一个天气源：给定设置产出一个请求 URL，并把自有 JSON 归一化成 Open-Meteo 同形结构，
     * 这样下面的解析逻辑（fetchForecast / fetchCurrent）完全不用改。
     * currentUrl 为 null 表示该源不支持轻量实时轮询（只有全量预报）。
     */
    private data class Source(
        val name: String,
        val url: (AppSettings) -> String,
        val currentUrl: (AppSettings) -> String? = { null },
        val normalize: (JSONObject) -> JSONObject = { it },
        val timeout: Timeout = Timeout.NORMAL,
        /** 需要单独覆盖请求头的源（例如 met.no 的 ToS 要求真实 UA）。 */
        val headers: Map<String, String> = emptyMap(),
    )

    private enum class Timeout { NORMAL, FAST }

    private val raceErrors = CoroutineExceptionHandler { _, t ->
        // 兜底：正常路径下所有异常都已在本任务内部消化；真走到这里只可能是极端边界，
        // 记一条日志即可，绝不能冒到默认 uncaught handler 触发闪退。
        runCatching { Log.w("WeatherRace", "hedged request failed", t) }
    }

    /** 对冲起跑时间：主源 0ms、第二源 800ms、第三源 1800ms（绝对值）。 */
    private val hedgeStartMs = longArrayOf(0L, 800L, 1_800L)

    /** 源顺序：主源 Open-Meteo → wttr.in → MET Norway，按 [hedgeStartMs] 阶梯对冲起跑。 */
    private val sources = listOf(
        Source("open-meteo", ::forecastUrl, ::currentUrl),
        Source("wttr.in", ::wttrUrl, ::wttrCurrentUrl, ::normalizeWttr, Timeout.FAST),
        // met.no 的 ToS 明确要求 UA 带 App 名 + 联系方式，并点名「冒充浏览器 UA 会被封」；
        // Http 的 headers 在默认 UA 之后写入，所以这里能覆盖掉全局的浏览器 UA。
        Source(
            "met.no", ::metUrl, ::metCurrentUrl, ::normalizeMet, Timeout.FAST,
            headers = mapOf("User-Agent" to MET_UA),
        ),
    )

    /**
     * 对冲竞速（hedged requests）：主源立刻起跑，备源在 800ms / 1800ms 跟进，
     * 第一个成功（含「缺字段」这类软失败校验通过）的结果立即返回，其余请求全部取消。
     *
     * 为什么不再串行兜底：弱网下主源要卡满 connect 才算失败，用户先白等一整轮；
     * 对冲让慢主源与备用源在时间上重叠，首字节时间从「最慢那个」变成「最快的那个」，
     * 而网络正常时备用源还在 delay 里就被取消，不会多打一次请求。
     *
     * 取消 / 异常语义：
     * - 调用方被取消时，[Channel.receive] 原样抛出 CancellationException，不会转成 IOException；
     * - 竞速任务只吞自己的异常（含「竞速已结束、channel 已关闭」的结果竞态），
     *   绝不冒到 scope 顶层；
     * - 胜出（或全部失败）后 finally 立刻取消其余请求，避免继续白耗流量。
     */
    private suspend fun <T> trySources(block: suspend (Source) -> T): T {
        val results = Channel<Result<T>>(Channel.UNLIMITED)
        // 竞速专用独立作用域：不能挂在调用方 Job 下。HttpURLConnection 是阻塞 IO，
        // job.cancel() 不会中断已经卡在 socket connect/read 上的线程；输家若是结构化
        // 子任务，赢家到手后外层还要陪它等完超时，竞速收益就白费了。胜出后 cancel
        // 整个 scope（外层立即返回）。每个 attempt 内部全包 try/catch，再加
        // [raceErrors] 兜底，绝不会有异常冒到默认 uncaught handler —— 历史上的
        // connection closed 闪退就是这类漏网异常造成的。
        val raceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + raceErrors)
        sources.forEachIndexed { index, source ->
            raceScope.launch {
                try {
                    val startAt = hedgeStartMs[index.coerceAtMost(hedgeStartMs.lastIndex)]
                    if (startAt > 0L) delay(startAt)
                    val outcome: Result<T>? = try {
                        Result.success(block(source))
                    } catch (c: CancellationException) {
                        // 输给更快的源 / 整段刷新被取消：正常收尾，不算失败事件。
                        null
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }
                    if (outcome != null) results.trySend(outcome)
                } catch (ignored: Throwable) {
                    // 延迟阶段被取消等边界：静默收尾，绝不能落到 raceScope 顶层。
                }
            }
        }
        try {
            var last: Throwable? = null
            var failed = 0
            while (failed < sources.size) {
                val outcome = results.receive()
                if (outcome.isSuccess) return outcome.getOrThrow()
                failed++
                last = outcome.exceptionOrNull()
            }
            throw last ?: IOException("天气源全部失败")
        } finally {
            // 胜出后必须停掉其余请求：既省流量，也避免备用源的回包继续占用弱网带宽。
            raceScope.cancel()
            results.close()
        }
    }

    private suspend fun sourceJson(source: Source, settings: AppSettings, action: String): JSONObject {
        // 主源 2.5s/6s、备用源 2s/4s；不再叠加「失败重试一次」——第二次机会由对冲的
        // 备用源提供，否则「重试 × 多源」会把最坏等待叠成几十秒。
        val fast = source.timeout == Timeout.FAST
        val body = text(
            source.url(settings),
            action,
            if (fast) FAST_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS,
            if (fast) FAST_READ_TIMEOUT_MS else READ_TIMEOUT_MS,
            headers = source.headers,
        )
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw IOException("$action：返回内容无法解析", e)
        }
        return source.normalize(root)
    }

    suspend fun fetch(settings: AppSettings): WeatherData = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val reusableAir = cachedAir?.takeIf {
            now - cachedAirAt < AIR_CACHE_TTL_MS &&
                abs(cachedAirLat - settings.latitude) < 1e-4 &&
                abs(cachedAirLon - settings.longitude) < 1e-4
        }
        val airJob = if (reusableAir == null) {
            optionalScope.async { runCatching { fetchAir(settings) }.getOrNull() }
        } else {
            null
        }
        try {
            // 首选中国气象局官方源：城市高低温、实况、天气现象都取国家气象站的值，
            // 与手机自带天气（同源）对得上；官方源超时/不可达才回退到全球模式竞速链。
            val data = fetchOfficial(settings)
                ?: withTimeoutOrNull(TOTAL_BUDGET_MS) { fetchForecast(settings) }
                ?: throw IOException("获取天气失败：天气服务响应超时")
            val air = reusableAir ?: withTimeoutOrNull(AIR_WAIT_MS) { airJob?.await() }
            if (airJob != null) {
                if (air == null) {
                    airJob.cancel()
                } else {
                    cachedAir = air
                    cachedAirAt = System.currentTimeMillis()
                    cachedAirLat = settings.latitude
                    cachedAirLon = settings.longitude
                }
            }
            if (air != null) data.copy(air = air) else data
        } catch (t: Throwable) {
            airJob?.cancel()
            throw t
        }
    }

    /**
     * 轻量实时轮询：只取 `current` 字段，响应只有几百字节。
     *
     * 全量预报（逐小时 / 7 天 / 空气质量）仍然走 [fetch]，由仓库每 10 分钟拉一次；
     * 这个接口只负责让卡片上的温度、体感、风、天气现象尽快跟上最新值。
     */
    suspend fun fetchCurrent(settings: AppSettings): WeatherNow? = withContext(Dispatchers.IO) {
        // 官方实况优先：60 秒一次的心跳也必须是气象台的值，不能一会官方一会模式值。
        cma?.let { client ->
            val official = withTimeoutOrNull(CMA_CURRENT_BUDGET_MS) {
                runCatching { client.fetchNow(settings) }.getOrNull()
            }
            if (official != null) return@withContext official
        }
        // 轻量轮询同样走对冲竞速，并加总预算兜底：一次轮询失败不能拖住下个心跳。
        val now = withTimeoutOrNull(CURRENT_BUDGET_MS) {
            // 把「缺字段 / 温度非法」这类软失败也当作该源不可用，继续竞速。
            trySources { source ->
                val url = source.currentUrl(settings)
                    ?: throw IOException("${source.name} 不支持实时轮询")
                // 主源实时接口也用正常超时（2.5s/6s 兜住冷连接与 TLS），备用源 2s/4s。
                val fast = source.timeout == Timeout.FAST
                val body = text(
                    url, "获取实时天气失败",
                    if (fast) FAST_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS,
                    if (fast) FAST_READ_TIMEOUT_MS else READ_TIMEOUT_MS,
                    headers = source.headers,
                )
                val parsed = try {
                    JSONObject(body)
                } catch (e: Exception) {
                    throw IOException("获取实时天气失败：返回内容无法解析", e)
                }
                val root = source.normalize(parsed)
                val current = root.optJSONObject("current")
                    ?: throw IOException("${source.name} 实时数据不完整")
                val temp = current.optDouble("temperature_2m", Double.NaN)
                if (temp.isNaN()) throw IOException("${source.name} 实时温度缺失")
                WeatherNow(
                    temp = temp,
                    feelsLike = current.optDouble("apparent_temperature", temp),
                    humidity = current.optInt("relative_humidity_2m", 0),
                    windSpeed = current.optDouble("wind_speed_10m", 0.0),
                    windDirection = current.optInt("wind_direction_10m", 0),
                    weatherCode = current.optInt("weather_code", UNKNOWN_CODE),
                    isDay = current.optInt("is_day", 1) != 0,
                    fetchedAt = System.currentTimeMillis(),
                )
            }
        } ?: throw IOException("获取实时天气失败：天气服务响应超时")
        // 所有源都成功返回但无有效数据时，维持原有「静默返回 null」语义（仓库侧不弹错）。
        now
    }

    /** 官方源总预算：比整轮预算短，超时立刻回退，不让卡片等两个源。 */
    private suspend fun fetchOfficial(settings: AppSettings): WeatherData? {
        val client = cma ?: return null
        return withTimeoutOrNull(CMA_BUDGET_MS) {
            runCatching { client.fetch(settings) }.getOrNull()
        }
    }

    private suspend fun fetchForecast(settings: AppSettings): WeatherData {
        val root = trySources { source ->
            val parsed = sourceJson(source, settings, "获取天气失败")
            // 软失败（缺 current / 缺温度）也要换下一个源。
            val current = parsed.optJSONObject("current")
            if (current == null || !current.has("temperature_2m")) {
                throw IOException("${source.name} 天气数据不完整")
            }
            parsed
        }
        val current = root.optJSONObject("current")!!

        val zone = resolveZone(root, settings)
        val now = ZonedDateTime.now(zone)
        val today = now.toLocalDate()
        val todayKey = today.toString()
        val yesterdayKey = today.minusDays(1).toString()

        // daily 带 past_days=1：昨天 + 今天 + 未来 6 天，共 8 条
        val daily = parseDaily(root.optJSONObject("daily"))
        val todayDaily = daily.firstOrNull { it.date == todayKey }
        val yesterdayDaily = daily.firstOrNull { it.date == yesterdayKey }
        val hourly = parseHourly(root.optJSONObject("hourly"), now.toLocalDateTime())

        val temp = current.optDouble("temperature_2m", 0.0)
        return WeatherData(
            city = settings.city,
            place = settings.place,
            updatedAt = System.currentTimeMillis(),
            currentTemp = temp,
            feelsLike = current.optDouble("apparent_temperature", temp),
            humidity = current.optInt("relative_humidity_2m", 0),
            windSpeed = current.optDouble("wind_speed_10m", 0.0),
            windDirection = current.optInt("wind_direction_10m", 0),
            weatherCode = current.optInt("weather_code", -1),
            isDay = current.optInt("is_day", 1) != 0,
            // 今日高低温取 daily 里今天的条目（past_days 让昨天也可用，日界不会被跨时区算错）
            high = todayDaily?.high ?: temp,
            low = todayDaily?.low ?: temp,
            yesterdayHigh = yesterdayDaily?.high,
            yesterdayLow = yesterdayDaily?.low,
            precipProb = todayDaily?.precipProb ?: 0,
            uvIndex = todayDaily?.uvIndex ?: 0.0,
            sunrise = todayDaily?.sunrise.orEmpty(),
            sunset = todayDaily?.sunset.orEmpty(),
            hourly = hourly,
            // 对外只暴露今天起的 7 天；昨天只用来算昨天对比
            daily = daily.filter { it.date >= todayKey }.take(FORECAST_DAYS),
            air = null,
        )
    }

    suspend fun searchCity(query: String): List<CityResult> = withContext(Dispatchers.IO) {
        val keyword = query.trim()
        if (keyword.isEmpty()) return@withContext emptyList()

        val body = text(
            "https://geocoding-api.open-meteo.com/v1/search?name=${urlEncode(keyword)}" +
                "&count=6&language=zh&format=json",
            "搜索城市失败",
            connectTimeoutMs = 6_000,
            readTimeoutMs = 10_000,
        )
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw IOException("城市搜索结果无法解析", e)
        }
        val results = root.optJSONArray("results") ?: return@withContext emptyList()

        val out = ArrayList<CityResult>(MAX_CITY_RESULTS)
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val name = item.optString("name").trim()
            // 缺经纬度的结果点了也没法查天气，直接过滤
            if (name.isEmpty() || !item.has("latitude") || !item.has("longitude")) continue
            val latitude = item.optDouble("latitude", Double.NaN)
            val longitude = item.optDouble("longitude", Double.NaN)
            if (latitude.isNaN() || longitude.isNaN()) continue
            out.add(
                CityResult(
                    name = name,
                    admin = item.optString("admin1").trim(),
                    country = item.optString("country").trim(),
                    latitude = latitude,
                    longitude = longitude,
                    timezone = item.optString("timezone").trim()
                        .ifEmpty { DEFAULT_TIMEZONE },
                )
            )
            if (out.size >= MAX_CITY_RESULTS) break
        }
        out
    }

    // ── 请求 ────────────────────────────────────────────────────────────────

    private suspend fun json(
        url: String,
        action: String,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): JSONObject {
        val body = text(url, action, connectTimeoutMs, readTimeoutMs)
        return try {
            JSONObject(body)
        } catch (e: Exception) {
            throw IOException("$action：返回内容无法解析", e)
        }
    }

    /**
     * 网络请求：单次尝试，不做「失败重试一次」。
     * 对冲竞速里的备用源就是第二次机会，再叠加重试只会让弱网下的最坏等待翻倍。
     * HTTP 状态码错误（401 / 429 / 5xx 等）不重试，直接把中文原因交给仓库。
     */
    private suspend fun text(
        url: String,
        action: String,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        headers: Map<String, String> = emptyMap(),
    ): String = requestTextOnce(url, action, connectTimeoutMs, readTimeoutMs, headers)

    private suspend fun requestTextOnce(
        url: String,
        action: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        headers: Map<String, String> = emptyMap(),
    ): String {
        val body = try {
            Http.getText(
                url,
                headers = mapOf("Accept" to "application/json") + headers,
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            // 401 / 429 / 5xx 等已有中文说明，原样交给仓库
            throw e
        } catch (e: Exception) {
            throw IOException("$action：${networkReason(e)}", e)
        }
        if (body.isBlank()) throw IOException("$action：服务返回为空")
        return body
    }

    private fun networkReason(e: Exception): String = when (e) {
        is SocketTimeoutException -> "天气服务响应慢，请稍后再试"
        is UnknownHostException -> "网络不可用，请检查连接"
        else -> e.message?.takeIf { it.isNotBlank() } ?: "网络连接异常"
    }

    private suspend fun fetchAir(settings: AppSettings): AirQuality? {
        val body = try {
            Http.getText(
                "https://air-quality-api.open-meteo.com/v1/air-quality" +
                    "?latitude=${coord(settings.latitude)}&longitude=${coord(settings.longitude)}" +
                    "&current=pm2_5,us_aqi&timezone=auto",
                headers = mapOf("Accept" to "application/json"),
                // 空气质量是可选模块，超时短一点，别拖慢主天气
                connectTimeoutMs = 4_000,
                readTimeoutMs = 6_000,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }

        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            return null
        }
        val current = root.optJSONObject("current") ?: return null
        val pm25 = current.optDouble("pm2_5", -1.0)
        val aqi = current.optInt("us_aqi", -1)
        if (pm25 < 0.0 && aqi < 0) return null
        return AirQuality(
            pm25 = if (pm25 < 0.0) 0.0 else pm25,
            aqi = if (aqi < 0) 0 else aqi,
        )
    }

    // ── 解析 ────────────────────────────────────────────────────────────────

    private fun parseDaily(source: JSONObject?): List<DailyWeather> {
        if (source == null) return emptyList()
        val times = source.optJSONArray("time") ?: return emptyList()
        val codes = source.optJSONArray("weather_code")
        val highs = source.optJSONArray("temperature_2m_max")
        val lows = source.optJSONArray("temperature_2m_min")
        val rains = source.optJSONArray("precipitation_probability_max")
        val uvs = source.optJSONArray("uv_index_max")
        val sunrises = source.optJSONArray("sunrise")
        val sunsets = source.optJSONArray("sunset")

        val out = ArrayList<DailyWeather>(times.length())
        for (i in 0 until times.length()) {
            val date = times.optString(i).trim()
            if (date.length != 10) continue
            out.add(
                DailyWeather(
                    date = date,
                    code = if (codes == null) UNKNOWN_CODE else codes.optInt(i, UNKNOWN_CODE),
                    high = if (highs == null) 0.0 else highs.optDouble(i, 0.0),
                    low = if (lows == null) 0.0 else lows.optDouble(i, 0.0),
                    precipProb = if (rains == null) 0 else rains.optInt(i, 0),
                    uvIndex = if (uvs == null) 0.0 else uvs.optDouble(i, 0.0),
                    sunrise = clock(sunrises?.optString(i)),
                    sunset = clock(sunsets?.optString(i)),
                )
            )
        }
        return out
    }

    /**
     * 只保留 now 之后的 12 个小时。
     * 深夜时剩余小时数不足 12，自然跨到明天，正好是「接下来 12 小时」。
     */
    private fun parseHourly(source: JSONObject?, now: LocalDateTime): List<HourlyWeather> {
        if (source == null) return emptyList()
        val times = source.optJSONArray("time") ?: return emptyList()
        val temps = source.optJSONArray("temperature_2m")
        val codes = source.optJSONArray("weather_code")
        val rains = source.optJSONArray("precipitation_probability")

        val out = ArrayList<HourlyWeather>(HOURS_AHEAD)
        for (i in 0 until times.length()) {
            val at = parseDateTime(times.optString(i)) ?: continue
            if (!at.isAfter(now)) continue
            out.add(
                HourlyWeather(
                    // 展示用 HH:mm，跨午夜也不会歧义
                    time = String.format(Locale.US, "%02d:%02d", at.hour, at.minute),
                    temp = if (temps == null) 0.0 else temps.optDouble(i, 0.0),
                    code = if (codes == null) UNKNOWN_CODE else codes.optInt(i, UNKNOWN_CODE),
                    precipProb = if (rains == null) 0 else rains.optInt(i, 0),
                )
            )
            if (out.size >= HOURS_AHEAD) break
        }
        return out
    }

    private fun parseDateTime(raw: String): LocalDateTime? = try {
        LocalDateTime.parse(raw)
    } catch (e: DateTimeParseException) {
        null
    }

    /** "2026-11-02T06:10" → "06:10" */
    private fun clock(raw: String?): String {
        if (raw == null || raw.length < 16 || raw[10] != 'T') return raw.orEmpty()
        return raw.substring(11, 16)
    }

    /** 时区优先级：接口时区 → 设置时区 → 接口 UTC 偏移 → 系统时区 */
    private fun resolveZone(root: JSONObject, settings: AppSettings): ZoneId {
        val names = listOf(root.optString("timezone"), settings.timezone)
        for (name in names) {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) continue
            runCatching { ZoneId.of(trimmed) }.getOrNull()?.let { return it }
        }
        val offset = root.optInt("utc_offset_seconds", MISSING_INT)
        if (offset != MISSING_INT) {
            runCatching { ZoneOffset.ofTotalSeconds(offset) }.getOrNull()?.let { return it }
        }
        return ZoneId.systemDefault()
    }

    // ── 备用数据源 URL 与归一化 ───────────────────────────────────────────────

    private fun wttrUrl(settings: AppSettings): String =
        "https://wttr.in/${coord(settings.latitude)},${coord(settings.longitude)}?format=j1"

    private fun wttrCurrentUrl(settings: AppSettings): String = wttrUrl(settings)

    private fun metUrl(settings: AppSettings): String =
        "https://api.met.no/weatherapi/locationforecast/2.0/compact" +
            "?lat=${coord(settings.latitude)}&lon=${coord(settings.longitude)}"

    private fun metCurrentUrl(settings: AppSettings): String = metUrl(settings)

    /** "06:12 AM" → "06:12"，"07:05 PM" → "19:05" */
    private fun wttrClock(raw: String?): String {
        if (raw == null || raw.length < 5) return ""
        val hh = raw.substring(0, 2).toIntOrNull() ?: return ""
        val mm = raw.substring(3, 5)
        val pm = raw.contains("PM", ignoreCase = true)
        val hour = if (pm && hh < 12) hh + 12 else if (!pm && hh == 12) 0 else hh
        return String.format(Locale.US, "%02d:%s", hour, mm)
    }

    /** wttr.in 的 WWO 天气码 → WMO（与现有 weatherLabel 一致）。 */
    private fun wmoFromWwo(code: Int): Int = when (code) {
        113 -> 0
        116 -> 2
        119, 122 -> 3
        143, 144, 146, 148, 155, 156 -> 45
        176, 263, 266, 353, 356 -> 61
        179, 182, 185, 323, 326, 329 -> 71
        200, 201, 202 -> 95
        else -> UNKNOWN_CODE
    }

    /** MET Norway 的 symbol_code → WMO。 */
    private fun wmoFromSymbol(symbol: String): Int = when (symbol.substringBefore('_')) {
        "clearsky" -> 0
        "fair" -> 1
        "partlycloudy" -> 2
        "cloudy" -> 3
        "fog" -> 45
        "rain", "lightrain" -> 61
        "snow", "lightsnow" -> 71
        "thunderstorm" -> 95
        else -> UNKNOWN_CODE
    }

    /** wttr.in 归一化成 Open-Meteo 同形：current + daily，无 hourly 时留空。 */
    private fun normalizeWttr(root: JSONObject): JSONObject {
        val cur = root.optJSONArray("current_condition")?.optJSONObject(0)
            ?: throw IOException("wttr.in 天气数据不完整")
        val current = JSONObject()
            .put("temperature_2m", cur.optDouble("temp_C", Double.NaN))
            .put("apparent_temperature", cur.optDouble("FeelsLikeC", Double.NaN))
            .put("relative_humidity_2m", cur.optInt("humidity", 0))
            .put("wind_speed_10m", cur.optDouble("windspeedKmph", 0.0))
            .put("wind_direction_10m", cur.optInt("winddirDegree", 0))
            .put("weather_code", wmoFromWwo(cur.optInt("weatherCode")))
            .put("is_day", 1)
        val out = JSONObject().put("current", current)

        val days = root.optJSONArray("weather") ?: return out
        val time = JSONArray(); val codes = JSONArray(); val highs = JSONArray()
        val lows = JSONArray(); val rains = JSONArray(); val uvs = JSONArray()
        val sunrises = JSONArray(); val sunsets = JSONArray()
        for (i in 0 until days.length()) {
            val d = days.optJSONObject(i) ?: continue
            time.put(d.optString("date"))
            highs.put(d.optDouble("maxtempC", 0.0))
            lows.put(d.optDouble("mintempC", 0.0))
            uvs.put(d.optDouble("uvIndex", 0.0))
            val astro = d.optJSONArray("astronomy")?.optJSONObject(0)
            // wttr 的 astronomy 是 "06:12 AM"；现有 clock() 只认 "…T…"，这里先裁成 HH:mm。
            sunrises.put(wttrClock(astro?.optString("sunrise")))
            sunsets.put(wttrClock(astro?.optString("sunset")))
            val hours = d.optJSONArray("hourly")
            var bestCode = UNKNOWN_CODE
            var bestRain = 0
            if (hours != null) {
                for (h in 0 until hours.length()) {
                    val hour = hours.optJSONObject(h) ?: continue
                    val c = wmoFromWwo(hour.optInt("weatherCode"))
                    if (c != UNKNOWN_CODE) { bestCode = c; bestRain = hour.optInt("chanceofrain", 0) }
                }
            }
            codes.put(bestCode)
            rains.put(bestRain)
        }
        out.put("daily", JSONObject()
            .put("time", time).put("weather_code", codes)
            .put("temperature_2m_max", highs).put("temperature_2m_min", lows)
            .put("precipitation_probability_max", rains).put("uv_index_max", uvs)
            .put("sunrise", sunrises).put("sunset", sunsets))
        return out
    }

    /**
     * MET Norway 归一化：current 取第一条 timeseries；daily / hourly 由整条序列生成。
     * MET 的时间是 UTC 带 Z，这里转成 "yyyy-MM-dd" / "HH:mm" 才能喂给现有解析器；
     * 时区固定 UTC 只是给 resolveZone 兜底，展示用的「今天」仍按设备设置时区。
     */
    private fun normalizeMet(root: JSONObject): JSONObject {
        val times = root.optJSONObject("properties")?.optJSONArray("timeseries")
            ?: throw IOException("met.no 天气数据不完整")
        if (times.length() == 0) throw IOException("met.no 天气数据不完整")

        val dailyTime = JSONArray(); val dailyCode = JSONArray()
        val dailyHigh = JSONArray(); val dailyLow = JSONArray()
        val dailyRain = JSONArray(); val dailyUv = JSONArray()
        val sunrise = JSONArray(); val sunset = JSONArray()
        val hourlyTime = JSONArray(); val hourlyTemp = JSONArray()
        val hourlyCode = JSONArray(); val hourlyRain = JSONArray()
        val byDate = LinkedHashMap<String, MutableList<Double>>()
        val byDateCode = LinkedHashMap<String, MutableList<Int>>()
        var firstInstant: JSONObject? = null
        var firstSymbol = ""

        for (i in 0 until times.length()) {
            val t = times.optJSONObject(i) ?: continue
            val data = t.optJSONObject("data") ?: continue
            val details = data.optJSONObject("instant")?.optJSONObject("details") ?: continue
            val iso = t.optString("time")
            if (iso.length < 16) continue
            val date = iso.substring(0, 10)
            val hhmm = iso.substring(11, 16)
            val temp = details.optDouble("air_temperature", Double.NaN)
            val symbol = data.optJSONObject("next_1_hours")
                ?.optJSONObject("summary")?.optString("symbol_code").orEmpty()
            if (firstInstant == null) {
                firstInstant = details
                firstSymbol = symbol
            }
            // 未来 12 小时逐小时：超过 12 条就不再加
            if (hourlyTime.length() < HOURS_AHEAD) {
                hourlyTime.put(hhmm); hourlyTemp.put(temp)
                hourlyCode.put(if (symbol.isBlank()) UNKNOWN_CODE else wmoFromSymbol(symbol))
                hourlyRain.put(0)
            }
            // 每天的记录先攒着，最后统一算 max/min
            val code = if (symbol.isBlank()) UNKNOWN_CODE else wmoFromSymbol(symbol)
            byDate.getOrPut(date) { ArrayList() }.add(temp)
            byDateCode.getOrPut(date) { ArrayList() }.add(code)
        }
        for ((date, temps) in byDate) {
            val codes = byDateCode[date].orEmpty()
            dailyTime.put(date)
            dailyCode.put(codes.firstOrNull { it != UNKNOWN_CODE } ?: UNKNOWN_CODE)
            dailyHigh.put(if (temps.isEmpty()) 0.0 else temps.maxOrNull()!!)
            dailyLow.put(if (temps.isEmpty()) 0.0 else temps.minOrNull()!!)
            dailyRain.put(0); dailyUv.put(0.0)
            sunrise.put(""); sunset.put("")
        }

        val instant = firstInstant ?: throw IOException("met.no 天气数据不完整")
        val temp = instant.optDouble("air_temperature", Double.NaN)
        val current = JSONObject()
            .put("temperature_2m", temp)
            .put("apparent_temperature", temp)
            .put("relative_humidity_2m", instant.optInt("relative_humidity", 0))
            // MET 风速是 m/s，换算成 km/h 与 Open-Meteo 保持一致。
            .put("wind_speed_10m", instant.optDouble("wind_speed", 0.0) * 3.6)
            .put("wind_direction_10m", instant.optInt("wind_from_direction", 0))
            .put("weather_code", if (firstSymbol.isBlank()) UNKNOWN_CODE else wmoFromSymbol(firstSymbol))
            .put("is_day", 1)

        return JSONObject()
            .put("current", current)
            .put("timezone", "UTC")
            .put("hourly", JSONObject()
                .put("time", hourlyTime).put("temperature_2m", hourlyTemp)
                .put("weather_code", hourlyCode).put("precipitation_probability", hourlyRain))
            .put("daily", JSONObject()
                .put("time", dailyTime).put("weather_code", dailyCode)
                .put("temperature_2m_max", dailyHigh).put("temperature_2m_min", dailyLow)
                .put("precipitation_probability_max", dailyRain).put("uv_index_max", dailyUv)
                .put("sunrise", sunrise).put("sunset", sunset))
    }

    // ── URL ─────────────────────────────────────────────────────────────────

    /** 只是 current 的极简请求；毫秒桶做 cache buster，避免拿到中间层缓存。 */
    private fun currentUrl(settings: AppSettings): String = buildString {
        append("https://api.open-meteo.com/v1/forecast")
        append("?latitude=").append(coord(settings.latitude))
        append("&longitude=").append(coord(settings.longitude))
        append("&current=temperature_2m,relative_humidity_2m,apparent_temperature,is_day,")
        append("precipitation,weather_code,wind_speed_10m,wind_direction_10m")
        append("&timezone=auto&forecast_days=1")
        append("&_=").append(System.currentTimeMillis() / 15_000L)
    }

    private fun forecastUrl(settings: AppSettings): String = buildString {
        append("https://api.open-meteo.com/v1/forecast")
        append("?latitude=").append(coord(settings.latitude))
        append("&longitude=").append(coord(settings.longitude))
        append("&current=temperature_2m,relative_humidity_2m,apparent_temperature,is_day,")
        append("precipitation,weather_code,wind_speed_10m,wind_direction_10m")
        append("&hourly=temperature_2m,weather_code,precipitation_probability")
        append("&daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise,sunset,")
        append("uv_index_max,precipitation_probability_max")
        append("&timezone=auto&forecast_days=").append(FORECAST_DAYS)
        append("&past_days=").append(PAST_DAYS)
    }

    /** 固定小数位，避免某些区域设置把小数点写成逗号 */
    private fun coord(value: Double): String =
        String.format(Locale.US, "%.4f", value.coerceIn(-180.0, 180.0))

    private fun urlEncode(query: String): String =
        URLEncoder.encode(query, "UTF-8").replace("+", "%20")

    private companion object {
        const val FORECAST_DAYS = 7
        const val PAST_DAYS = 1
        const val HOURS_AHEAD = 12
        const val MAX_CITY_RESULTS = 6
        const val UNKNOWN_CODE = -1
        const val MISSING_INT = Int.MIN_VALUE
        const val DEFAULT_TIMEZONE = "Asia/Shanghai"

        /**
         * 主源 2.5 秒连不上就交给对冲的备用源（connectTimeout 对每个 IP 各计一次，
         * 双栈机型上要 ×2，不能再按 4.5 秒放大）；读 6 秒兜住 TLS 握手 + 弱网传输。
         */
        const val CONNECT_TIMEOUT_MS = 2_500
        const val READ_TIMEOUT_MS = 6_000

        /** 备用源快试快换：2s/4s，失败由竞速里更快的赢家覆盖。 */
        const val FAST_CONNECT_TIMEOUT_MS = 2_000
        const val FAST_READ_TIMEOUT_MS = 4_000

        /** 单次全量天气总预算：到点必须给 UI 一个中文错误，不能无限转圈。 */
        const val TOTAL_BUDGET_MS = 9_000L

        /** 轻量实时轮询的总预算：一次失败不能拖住下个心跳，也服务冷启动「先出温度」。 */
        const val CURRENT_BUDGET_MS = 9_000L

        /** 官方源全量预算：比整轮短，超时立刻让位给备用竞速链。 */
        const val CMA_BUDGET_MS = 7_000L

        /** 官方源 60s 心跳预算：实况接口很小，2 秒拿不到就换源。 */
        const val CMA_CURRENT_BUDGET_MS = 3_500L

        /**
         * met.no ToS 要求的 UA：App 名 / 版本 + 可提 issue 的仓库。
         * 不能用浏览器 UA，也不能用 Dalvik 之类的泛化 UA（官方明确会 403 / 封禁）。
         */
        val MET_UA: String =
            "RilanDaily/${BuildConfig.VERSION_NAME} (app.rilan.daily; " +
                "+https://github.com/3511440694huang-oss/rilan)"

        /** 主天气到手后，最多再等空气质量这么久，等不到就放弃这块可选数据。 */
        const val AIR_WAIT_MS = 2_200L

        /** CAMS 空气质量是小时级，30 分钟复用一次足够。 */
        const val AIR_CACHE_TTL_MS = 30 * 60_000L
    }
}
