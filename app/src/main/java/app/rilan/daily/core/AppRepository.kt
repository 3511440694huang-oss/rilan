package app.rilan.daily.core

import android.content.Context
import app.rilan.daily.BuildConfig
import app.rilan.daily.data.ContentFetcher
import app.rilan.daily.data.DailyBriefInput
import app.rilan.daily.data.DailyBriefPrompt
import app.rilan.daily.data.DeepSeekClient
import app.rilan.daily.data.Http
import app.rilan.daily.data.HttpException
import app.rilan.daily.data.LocationClient
import app.rilan.daily.data.NetWarmup
import app.rilan.daily.data.PlaceInfo
import app.rilan.daily.data.ScheduleBackupInfo
import app.rilan.daily.data.ScheduleImportResult
import app.rilan.daily.data.ScheduleTransfer
import app.rilan.daily.data.WallpaperClient
import app.rilan.daily.data.WeatherClient
import app.rilan.daily.mcp.McpHost
import app.rilan.daily.mcp.McpServerState
import app.rilan.daily.mcp.McpTestState
import app.rilan.daily.mcp.McpService
import app.rilan.daily.mcp.RilanMcpServer
import app.rilan.daily.plugins.SourcePlugin
import app.rilan.daily.plugins.SourcePluginStore
import app.rilan.daily.schedule.DailyBriefNotifier
import app.rilan.daily.schedule.NotificationHelper
import app.rilan.daily.schedule.Recurrence
import app.rilan.daily.schedule.ReminderScheduler
import app.rilan.daily.schedule.ScheduleStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

class AppRepository(context: Context) : McpHost {

    private val appContext = context.applicationContext
    private val prefs = Prefs(appContext)
    /**
     * 兜底：任何漏网的协程异常（含 unawaited async 的失败、可空返回分支里的断言失败）
     * 都在这里被吞掉并记流量日志，绝不再冒到默认 uncaught handler 触发闪退。
     * 天气/内容这类网络失败本身在各自 launch 里已经就地转成 UI 错误态，走到这里只可能是
     * 极端边界，静默处理比把整个 App 杀掉更符合「本地优先、弱网可用」的定位。
     */
    private val coroutineErrors = CoroutineExceptionHandler { _, t ->
        runCatching {
            CrashLog.note(appContext, "后台任务异常", t)
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineErrors)

    private val initialSettings = ensureMcpToken(prefs.loadSettings())

    private val _settings = MutableStateFlow(initialSettings)
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    /** 首帧先给空状态（loading=true），磁盘缓存稍后在 IO 线程读进来。 */
    private val _home = MutableStateFlow(HomeState())
    val home: StateFlow<HomeState> = _home.asStateFlow()

    private val _records = MutableStateFlow<List<NewsRecord>>(emptyList())
    val records: StateFlow<List<NewsRecord>> = _records.asStateFlow()

    private val _digests = MutableStateFlow<Map<SummaryPeriod, AiDigest>>(emptyMap())
    val digests: StateFlow<Map<SummaryPeriod, AiDigest>> = _digests.asStateFlow()

    /** 正在用 DeepSeek 直连生成的周期；null 表示空闲。 */
    private val _summaryLoading = MutableStateFlow<SummaryPeriod?>(null)
    val summaryLoading: StateFlow<SummaryPeriod?> = _summaryLoading.asStateFlow()

    private val _cityResults = MutableStateFlow<List<CityResult>>(emptyList())
    val cityResults: StateFlow<List<CityResult>> = _cityResults.asStateFlow()

    private val _citySearching = MutableStateFlow(false)
    val citySearching: StateFlow<Boolean> = _citySearching.asStateFlow()

    private val scheduleStore = ScheduleStore(appContext)
    val schedules: StateFlow<List<ScheduleEvent>> = scheduleStore.events

    private val pluginStore = SourcePluginStore(appContext)
    val plugins: StateFlow<List<SourcePlugin>> = pluginStore.plugins
    val pluginErrors: StateFlow<List<String>> = pluginStore.errors
    val pluginDirectory: String get() = pluginStore.directoryPath

    private val weatherClient = WeatherClient(appContext)
    private val locationClient = LocationClient(appContext)
    private val contentFetcher = ContentFetcher()
    private val wallpaperClient = WallpaperClient(appContext)
    private val deepSeekClient = DeepSeekClient()

    private val _aiTest = MutableStateFlow(AiTestState())
    val aiTest: StateFlow<AiTestState> = _aiTest.asStateFlow()

    private val mcpServer = RilanMcpServer(this, initialSettings.mcpToken, initialSettings.mcpPort)
    val mcpState: StateFlow<McpServerState> = mcpServer.state
    private val _mcpTest = MutableStateFlow(McpTestState())
    val mcpTest: StateFlow<McpTestState> = _mcpTest.asStateFlow()

    private val settingsLock = Any()
    private val refreshLock = Any()
    private var activeRefreshes = 0

    @Volatile private var weatherJob: Job? = null
    /** 冷启动「先出温度」的一次性轻量请求；只写内存，绝不落盘。 */
    @Volatile private var weatherPreviewJob: Job? = null
    /** 轻量实时天气轮询；和全量预报分开，避免互相取消。 */
    @Volatile private var fastWeatherJob: Job? = null
    @Volatile private var lastFastWeatherAt = 0L
    @Volatile private var contentJob: Job? = null
    @Volatile private var wallpaperJob: Job? = null
    @Volatile private var aiJob: Job? = null
    @Volatile private var summaryJob: Job? = null
    /**
     * 本轮会话里已经自动尝试过的目标日缓存键。
     * 失败后不再每 20 秒重试一次 DeepSeek；生成成功、读到缓存或用户改配置时清空。
     */
    @Volatile private var autoBriefAttemptedKey: String? = null
    /** 每个目标日最多自动尝试几次；用完后等用户手动点，避免失败后无限重试。 */
    private val autoBriefAttempts: MutableMap<String, Int> =
        Collections.synchronizedMap(mutableMapOf())
    /** 用户刚清空过 AI 内容的目标日：本次会话不再自动长回来，等用户手动生成或跨目标日。 */
    @Volatile private var autoBriefSuppressedKey: String? = null
    /** 周期总结自动补空的尝试记录，键是 `"${period.name}_$today"`，同一周期本轮只试一次。 */
    private val autoSummaryAttempted: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    /** 自动生成可能同时被 onTick（主线程）与天气回调（IO 线程）触发，用它保证只会起一份请求。 */
    private val briefGenerating = AtomicBoolean(false)
    private val bootstrapped = AtomicBoolean(false)

    init {
        // 保证旧安装升级后也拥有一枚 MCP token；没有 token 的服务永远不会启动。
        if (initialSettings.mcpToken != prefs.loadSettings().mcpToken) {
            prefs.saveSettings(initialSettings)
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // 启动与刷新
    // ────────────────────────────────────────────────────────────────────────

    fun bootstrap() {
        if (!bootstrapped.compareAndSet(false, true)) return
        // 网络预热必须最先：只解析天气域名，不下载内容、不阻塞调用方、绝不抛异常。
        // 冷启动第一个天气请求因此不用把 DNS 解析 / 双栈路由探测算进关键路径。
        NetWarmup.warm()
        NotificationHelper.ensureChannels(appContext)
        ReminderScheduler.ensureDaily(appContext)
        // 每日简报以 AppSettings 为准同步一次闹钟：升级 / 首次启动后设置与已注册闹钟不打架。
        val current = _settings.value
        DailyBriefNotifier.schedule(
            appContext,
            current.dailyNoticeEnabled,
            current.dailyNoticeMinuteOfDay / 60,
            current.dailyNoticeMinuteOfDay % 60,
        )
        scope.launch {
            // 磁盘缓存 / 历史 / 插件目录都可能很大，全部放到 IO 线程读，
            // 冷启动时主线程只负责把空状态画出来，避免 ANR 被系统当成闪退杀掉。
            val cached = runCatching { buildInitialHome() }.getOrNull()
            if (cached != null) {
                _home.update { h ->
                    val mergedSections = if (h.sections.isEmpty()) cached.sections else h.sections
                    val mergedWeather = h.weather ?: cached.weather
                    h.copy(
                        wallpaper = h.wallpaper ?: cached.wallpaper,
                        weather = mergedWeather,
                        sections = mergedSections,
                        loading = mergedWeather == null && mergedSections.isEmpty(),
                        lastUpdated = maxOf(h.lastUpdated, cached.lastUpdated),
                        weatherInsight = if (h.weatherInsight.content.isBlank()) cached.weatherInsight else h.weatherInsight,
                        dailyBrief = if (h.dailyBrief.content.isBlank()) cached.dailyBrief else h.dailyBrief,
                    )
                }
            }
            // 天气最优先：缓存刚读出来就立刻起跑，不让记录 / 插件 / 信息流排在它前面。
            // 没有缓存时 refreshWeatherInternal 会额外并行打一发轻量 current，让温度先上屏。
            if (isWeatherStale()) refreshWeather() else refreshWeatherFast()
            // 信息流晚 1.2 秒：十几个 RSS 源在弱网下会把几十 KB 的天气 JSON 压在后面。
            launch {
                delay(CONTENT_BOOT_DELAY_MS)
                if (isContentStale()) triggerContentRefresh()
            }
            // 壁纸最晚：整张 1080p JPEG 有几百 KB～数 MB，弱网下必须给天气让路。
            launch {
                delay(WALLPAPER_BOOT_DELAY_MS)
                refreshWallpaperIfStale()
            }
            // 下面这些只占磁盘 / 本地计算，不抢网络，放在天气起跑之后再读。
            _records.value = runCatching { prefs.loadRecords() }.getOrDefault(emptyList())
            _digests.value = runCatching { prefs.loadDigests() }.getOrDefault(emptyMap())
            pluginStore.warmUp()
            // 冷启动补一次每日备份：用户只改设置、不改日程时，也该有一份当天数据可恢复。
            runCatching { scheduleStore.backupIfDue() }
            // 缓存读完就按目标日对齐一次，随后补一次自动生成：冷启动时天气/内容可能还没回来，
            // 条件不满足就先放着，由 onTick / applyWeather / 内容就绪这几个触发点接手。
            refreshDailyAiForToday()
            maybeAutoGenerateDailyBrief()
        }
    }

    fun onForeground() {
        onTick()
        // 回到前台是用户主动回来的时机：允许失败过的简报再补一次（仍有次数上限）。
        maybeAutoGenerateDailyBrief(retryOnForeground = true)
        ensureMcpRunningIfEnabled()
    }

    /**
     * 前台心跳（约 20 秒一次）：天气先走轻量实时轮询，全量预报按长周期补；
     * 信息流按 [CONTENT_TTL_MS] 刷新。所有请求都在仓库里做去重与节流。
     */
    fun onTick() {
        // 先按目标日对齐缓存（18:00 后是明天），再看要不要自动生成一版。
        refreshDailyAiForToday()
        maybeAutoGenerateDailyBrief()
        if (isWeatherStale()) refreshWeather() else refreshWeatherFast()
        if (isContentStale()) triggerContentRefresh()
        refreshWallpaperIfStale()
    }

    /** 切到信息流卡片时调用：比定时更早地把「刚打开这一页」的内容刷新一遍。 */
    fun onFeedOpened() {
        val last = _settings.value.lastContentAt
        if (last <= 0L || System.currentTimeMillis() - last > 60_000L) triggerContentRefresh()
    }

    fun refreshAll() {
        // 手动刷新也按「天气先行」：定位改为非强制（坐标还新鲜就直接用），
        // 不再让 6s 定位 + 2.6s 反查把天气挡在后面；「重新定位」仍由 locateNow() 负责。
        val weather = refreshWeatherInternal(forceLocate = false)
        // 信息流与壁纸等天气出结果后再起跑（最多等 6 秒）：弱网下十几个 RSS 源 +
        // 整张壁纸会立刻把天气挤进带宽队列，这正是「点刷新后很久才出天气」的根因之一。
        scope.launch {
            withTimeoutOrNull(REFRESH_WEATHER_LEAD_MS) { weather?.join() }
            // 手动刷新绕过插件缓存：用户点刷新就是要立刻看到每个源的最新内容。
            triggerContentRefresh(force = true)
            refreshWallpaper()
        }
    }

    /**
     * 按目标日对齐界面上的简报（18:00 之后是明天，其余时间是今天）。
     *
     * 有缓存就显示缓存；没有就清掉别的日子的旧正文（正在生成时不打断），
     * 让卡片进入「待自动生成」态——真正的生成交给 [maybeAutoGenerateDailyBrief]。
     */
    private fun refreshDailyAiForToday() {
        val target = briefTargetNow()
        // 跨过 18:00 / 零点就是新的目标日：上一份「清空后不再自动生成」的抑制自动解除。
        if (autoBriefSuppressedKey != null && autoBriefSuppressedKey != target.cacheKey) {
            autoBriefSuppressedKey = null
        }
        val cached = prefs.aiCache(target.cacheKey)?.takeIf { it.isNotBlank() }
        if (cached != null) {
            // 读到缓存说明这个目标日已经有正文，本轮不必再自动生成。
            autoBriefAttemptedKey = null
            autoBriefAttempts.remove(target.cacheKey)
            autoBriefSuppressedKey = null
            if (_home.value.dailyBrief.content != cached) {
                _home.update { it.copy(dailyBrief = AiText(content = cached)) }
            }
            return
        }
        // 正在生成的简报不要覆盖，等协程写完再按目标日判定。
        if (_home.value.dailyBrief.loading) return
        val brief = _home.value.dailyBrief
        if (brief.content.isNotBlank()) {
            // 别的日子的正文不能继续冒充今天 / 明天；只清正文，错误文案留着，
            // 免得用户刚点「生成」失败的原因被下一次心跳悄悄抹掉。
            _home.update {
                it.copy(dailyBrief = AiText(error = brief.error))
            }
        }
    }

    private fun isWeatherStale(): Boolean {
        val last = _settings.value.lastWeatherAt
        return last <= 0L || System.currentTimeMillis() - last > WEATHER_FULL_TTL_MS
    }

    private fun isContentStale(): Boolean {
        val last = _settings.value.lastContentAt
        return last <= 0L || System.currentTimeMillis() - last > CONTENT_TTL_MS
    }

    fun refreshWeather() {
        refreshWeatherInternal(forceLocate = false)
    }

    /** 用户在界面上点「重新定位」时调用；无条件重新取一次位置。 */
    fun locateNow() {
        // 首次启动的天气请求可能已经占着 weatherJob，定位授权回来时要让它让位
        weatherJob?.cancel()
        weatherJob = null
        refreshWeatherInternal(forceLocate = true)
    }

    fun setAutoLocation(enabled: Boolean) {
        mutateSettings {
            it.copy(
                autoLocation = enabled,
                locationAsked = true,
                place = if (enabled) it.place else "",
            )
        }
        if (enabled) {
            weatherJob?.cancel()
            weatherJob = null
            refreshWeatherInternal(forceLocate = true)
        } else {
            weatherJob?.cancel()
            weatherJob = null
            _home.update { it.copy(locating = false, locationError = null) }
            refreshWeatherInternal(forceLocate = false)
        }
    }

    fun markLocationAsked() {
        if (!_settings.value.locationAsked) {
            mutateSettings { it.copy(locationAsked = true) }
        }
    }

    private fun isLocationStale(): Boolean {
        val last = _settings.value.lastLocationAt
        return last <= 0L || System.currentTimeMillis() - last > LOCATION_TTL_MS
    }

    /**
     * 全量天气刷新。启动 / 手动刷新都从这里进来。
     *
     * 时序设计：天气请求先用「现有坐标」立刻起跑，定位只作为并行任务，
     * 天气结果一到就先上屏——定位慢（LocationClient 自己可能要 6s 定位 + 2.6s 反查）
     * 不再把已经到手的数据压在内存里等。定位回来后如果坐标变了，再按新坐标重拉一次。
     */
    private fun refreshWeatherInternal(forceLocate: Boolean): Job? {
        if (weatherJob?.isActive == true) return weatherJob
        // LAZY + 先登记再 start：避免并发调用在 weatherJob 赋值前重复起一份请求。
        val job = scope.launch(start = CoroutineStart.LAZY) {
            // 全量刷新会整体替换天气对象，先停掉可能回来的轻量轮询，避免旧值覆盖新值。
            fastWeatherJob?.cancel()
            beginRefresh()
            // 只标天气自己的刷新，天气卡据此显示「更新中」，不至于被信息流刷新带偏。
            _home.update { it.copy(weatherRefreshing = true) }
            var early: Deferred<Result<WeatherData>>? = null
            // 定位也做成并行任务，不再在天气链路上原地等待。
            var locationJob: Deferred<PlaceInfo?>? = null
            try {
                val settings = _settings.value
                val auto = settings.autoLocation
                val permitted = locationClient.hasPermission()

                if (auto && !permitted && settings.lastLocationAt <= 0L) {
                    _home.update {
                        it.copy(
                            locating = false,
                            locationError = "未开启定位权限",
                            weatherError = "开启定位，或到设置里手动选择城市",
                            loading = false,
                        )
                    }
                    return@launch
                }

                // 先用上次坐标（或手动城市）立刻拉天气；定位与区县反查在下面并行补，
                // 位置服务慢时不再把天气卡在 loading 里十几秒。
                if (!auto || settings.lastLocationAt > 0L) {
                    // 把结果包成 Result：即使定位分支最终不消费，这个 async 也永远
                    // 不会以异常结束，也就不会把失败冒泡到 scope 当成未捕获异常。
                    // 用户报过的 connection closed 闪退就是这条路径。
                    early = async { runCatching { weatherClient.fetch(settings) } }
                    // 冷启动没有缓存时，额外并行打一发轻量 current（几百字节），
                    // 让卡片先显示当前温度；全量预报回来会整体覆盖。占位数据只进内存。
                    if (_home.value.weather == null) previewWeatherCurrent(settings)
                }

                // 定位改成并行任务：不再让天气等定位。
                if (auto && permitted && (forceLocate || isLocationStale())) {
                    _home.update { it.copy(locating = true, locationError = null) }
                    locationJob = async {
                        withTimeoutOrNull(8_000L) {
                            runCatching { locationClient.currentPlace() }.getOrNull()
                        }
                    }
                } else if (auto && !permitted) {
                    _home.update { it.copy(locating = false, locationError = "未开启定位权限") }
                    // 从未定位成功过时，不用「北京」这种默认坐标冒充当前位置
                    if (settings.lastLocationAt <= 0L) {
                        early?.cancel()
                        _home.update {
                            it.copy(
                                weatherError = "开启定位，或到设置里手动选择城市",
                                loading = false,
                            )
                        }
                        return@launch
                    }
                }

                // 天气先到就先上屏：这一步不再等定位结果。
                var applied = false
                val pending = early
                if (pending != null) {
                    val fetched = pending.await().getOrNull()
                    if (fetched != null) {
                        applyWeather(fetched)
                        applied = true
                    }
                }

                // 再收定位结果；位置文案后到再更新即可。
                var place: PlaceInfo? = null
                val locating = locationJob
                if (locating != null) {
                    place = locating.await()
                    if (place != null) {
                        applyPlace(place)
                        _home.update { it.copy(locating = false, locationError = null) }
                    } else {
                        val hint = "定位没有成功，请确认系统定位已打开"
                        _home.update {
                            it.copy(
                                locating = false,
                                locationError = hint,
                                weatherError = if (settings.lastLocationAt <= 0L) hint else it.weatherError,
                            )
                        }
                        // 从没定位成功过时不要拿默认坐标（北京）冒充当前位置
                        if (settings.lastLocationAt <= 0L) {
                            early?.cancel()
                            _home.update { it.copy(loading = false) }
                            return@launch
                        }
                    }
                }

                val located = place
                val moved = located != null && (
                    abs(located.latitude - settings.latitude) > 1e-4 ||
                        abs(located.longitude - settings.longitude) > 1e-4
                    )
                // 位置变了，旧坐标的天气作废；预取失败（Result 里是 error）也在这里同步重拉，
                // 让错误落到下面的 catch(Throwable) 转成界面错误态；绝不让异常沉到协程顶层。
                if (moved || !applied) {
                    applyWeather(weatherClient.fetch(_settings.value))
                }
            } catch (cancel: CancellationException) {
                early?.cancel()
                locationJob?.cancel()
                // 整个仓库在关闭时才上抛；子任务被主动取消（重新定位 / 切自动定位）
                // 属正常路径，静默结束即可——旧版在这里写错误文本会和紧接着的新请求竞态，
                // 留下「天气更新已取消」的假错误。
                if (!scope.isActive) throw cancel
            } catch (t: Throwable) {
                early?.cancel()
                locationJob?.cancel()
                _home.update {
                    it.copy(
                        weatherError = friendlyError(t),
                        loading = false,
                        locating = false,
                    )
                }
            } finally {
                _home.update { it.copy(weatherRefreshing = false) }
                endRefresh()
            }
        }
        weatherJob = job
        job.start()
        return job
    }

    /** 全量天气落地：写缓存、推 UI、记刷新时间；同时停掉「先出温度」的占位请求。 */
    private fun applyWeather(data: WeatherData) {
        weatherPreviewJob?.cancel()
        weatherPreviewJob = null
        prefs.saveWeatherCache(data)
        _home.update {
            it.copy(
                weather = data,
                weatherError = null,
                loading = false,
                lastUpdated = maxOf(it.lastUpdated, System.currentTimeMillis()),
            )
        }
        mutateSettings { it.copy(lastWeatherAt = System.currentTimeMillis()) }
        // 全量天气刚落地：冷启动时内容可能已经就绪，这时补一次自动生成。
        maybeAutoGenerateDailyBrief()
    }

    /**
     * 冷启动「先出温度」：没有缓存天气时，和全量预报并行打一发轻量 current，
     * 拿到就先组一个只有实时温度的占位 WeatherData 推给 UI，卡片不再一直转骨架屏。
     *
     * 占位数据只写内存、不落盘：它没有逐小时 / 7 天预报，写进缓存会让下次冷启动
     * 读到残缺天气。全量数据返回后由 [applyWeather] 整体覆盖（WeatherCard 依据
     * 「hourly / daily 都为空」识别这是占位数据，不画预报区块、不伪造高低温）。
     */
    private fun previewWeatherCurrent(settings: AppSettings) {
        if (weatherPreviewJob?.isActive == true) return
        val city = settings.city
        val place = settings.place
        weatherPreviewJob = scope.launch {
            val preview = runCatching { weatherClient.fetchCurrent(settings) }.getOrNull()
                ?: return@launch
            _home.update { h ->
                // 全量天气已经先到了 / 用户已经换了城市：这份占位数据作废。
                if (h.weather != null || _settings.value.city != city) {
                    h
                } else {
                    h.copy(
                        weather = WeatherData(
                            city = city,
                            place = place,
                            updatedAt = preview.fetchedAt,
                            currentTemp = preview.temp,
                            feelsLike = preview.feelsLike,
                            humidity = preview.humidity,
                            windSpeed = preview.windSpeed,
                            windDirection = preview.windDirection,
                            weatherCode = preview.weatherCode,
                            isDay = preview.isDay,
                            // 没有预报就不伪造高低温，只把当前温度放进去；
                            // 天气卡按「只有实时温度」的形态渲染。
                            high = preview.temp,
                            low = preview.temp,
                            hourly = emptyList(),
                            daily = emptyList(),
                        ),
                        loading = false,
                    )
                }
            }
        }
    }

    /**
     * 轻量实时天气：只更新当前温度 / 体感 / 湿度 / 风 / 天气现象，不碰未来预报。
     *
     * 失败完全静默：保留上一次成功的天气，不弹错误、不打断卡片动画。
     */
    private fun refreshWeatherFast() {
        val weather = _home.value.weather ?: return
        if (weatherJob?.isActive == true) return
        if (fastWeatherJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if (lastFastWeatherAt > 0L && now - lastFastWeatherAt < WEATHER_FAST_INTERVAL_MS) return
        val settings = _settings.value
        fastWeatherJob = scope.launch {
            try {
                val fresh = weatherClient.fetchCurrent(settings) ?: return@launch
                // 全量刷新在拿到新数据前不要被轻量结果干扰
                if (weatherJob?.isActive == true) return@launch
                val current = _home.value.weather ?: return@launch
                if (current.city != settings.city) return@launch
                lastFastWeatherAt = System.currentTimeMillis()
                val merged = current.copy(
                    currentTemp = fresh.temp,
                    feelsLike = fresh.feelsLike,
                    humidity = fresh.humidity,
                    windSpeed = fresh.windSpeed,
                    windDirection = fresh.windDirection,
                    weatherCode = fresh.weatherCode,
                    isDay = fresh.isDay,
                    updatedAt = fresh.fetchedAt,
                )
                // 占位数据（只有实时温度、没有逐小时/一周预报）不落盘：
                // 否则下次冷启动会读到残缺缓存，卡片会误以为拿到了完整预报。
                if (merged.daily.isNotEmpty() || merged.hourly.isNotEmpty()) {
                    prefs.saveWeatherCache(merged)
                }
                _home.update {
                    it.copy(
                        weather = merged,
                        weatherError = null,
                        lastUpdated = maxOf(it.lastUpdated, fresh.fetchedAt),
                    )
                }
            } catch (cancel: CancellationException) {
                // 轻量轮询被取消（全量刷新顶掉、或窗口关闭）属正常，静默收尾即可。
                // 原样上抛会在极端时序下冒到协程顶层被当成未捕获异常。
                if (!scope.isActive) throw cancel
            } catch (t: Throwable) {
                // 轻量轮询失败不写错误；记下失败时间做退避，别在弱网里每 20 秒锤一次。
                lastFastWeatherAt = System.currentTimeMillis()
            }
        }
    }

    private fun applyPlace(place: PlaceInfo) {
        mutateSettings {
            it.copy(
                city = place.city.ifBlank { "当前位置" },
                place = place.label,
                latitude = place.latitude,
                longitude = place.longitude,
                timezone = ZoneId.systemDefault().id,
                lastLocationAt = System.currentTimeMillis(),
                autoLocation = true,
            )
        }
    }

    fun triggerContentRefresh(force: Boolean = false) {
        if (contentJob?.isActive == true) return
        contentJob = scope.launch {
            beginRefresh()
            try {
                val fetched = contentFetcher.fetchAll(
                    plugins = plugins.value,
                    blockedWords = _settings.value.blockedWords,
                    includeWeibo = _settings.value.weiboHotEnabled,
                    includeBilibili = _settings.value.bilibiliHotEnabled,
                    includeDouyin = _settings.value.douyinHotEnabled,
                    force = force,
                )
                if (fetched.isEmpty()) {
                    _home.update {
                        it.copy(contentError = "暂时没有抓到内容，请检查插件与网络后重试", loading = false)
                    }
                    return@launch
                }
                val previous = _home.value.sections.associateBy { it.category }
                val now = System.currentTimeMillis()
                val dayStart = LocalDate.now()
                    .atStartOfDay(ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
                val merged = fetched.map { section ->
                    if (section.items.isEmpty() && section.error != null) {
                        // 抓取失败的分区沿用旧条目，但**保留旧的 updatedAt**：
                        // 不能在失败时把它刷新成现在，否则昨天的缓存会被当成今天的新内容。
                        previous[section.category]?.copy(error = section.error) ?: section
                    } else section
                }
                val hasItems = merged.any { it.items.isNotEmpty() }
                // 至少有一个分区是今天真正抓回来的，才算「今天的信息流就绪」。
                val hasFreshItems = merged.any {
                    it.items.isNotEmpty() && it.updatedAt >= dayStart
                }
                _home.update {
                    it.copy(
                        sections = merged,
                        contentError = if (hasItems) null else merged.firstOrNull { s -> s.error != null }?.error,
                        loading = false,
                        lastUpdated = maxOf(it.lastUpdated, System.currentTimeMillis()),
                    )
                }
                if (hasItems) {
                    prefs.saveSectionsCache(merged)
                    recordHistory(merged)
                }
                if (hasFreshItems) {
                    mutateSettings { it.copy(lastContentAt = now) }
                    // 信息流刚就绪：首个安装内容还没回来时自动简报会等在这一步。
                    maybeAutoGenerateDailyBrief()
                }
            } catch (t: Throwable) {
                _home.update { it.copy(contentError = friendlyError(t), loading = false) }
            } finally {
                endRefresh()
            }
        }
    }

    fun refreshWallpaper() {
        if (wallpaperJob?.isActive == true) return
        wallpaperJob = scope.launch {
            val wall = runCatching { wallpaperClient.loadDaily() }.getOrNull() ?: return@launch
            prefs.saveWallpaper(wall)
            _home.update { it.copy(wallpaper = wall) }
        }
    }

    private fun refreshWallpaperIfStale() {
        if (isWallpaperStale()) refreshWallpaper()
    }

    private fun beginRefresh() {
        synchronized(refreshLock) {
            activeRefreshes++
            _home.update { it.copy(refreshing = true) }
        }
    }

    private fun endRefresh() {
        synchronized(refreshLock) {
            activeRefreshes = (activeRefreshes - 1).coerceAtLeast(0)
            if (activeRefreshes == 0) {
                _home.update { it.copy(refreshing = false, loading = false) }
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // 设置 / 城市 / 来源插件
    // ────────────────────────────────────────────────────────────────────────

    fun saveSettings(newSettings: AppSettings) {
        val old = _settings.value
        val sanitized = newSettings.copy(
            city = newSettings.city.trim().ifBlank { old.city },
            mcpPort = newSettings.mcpPort.coerceIn(1024, 65535),
        )
        val cityChanged = sanitized.city != old.city ||
            sanitized.latitude != old.latitude ||
            sanitized.longitude != old.longitude
        val reminderChanged = sanitized.reminderMinuteOfDay != old.reminderMinuteOfDay
        val dailyNoticeChanged = sanitized.dailyNoticeEnabled != old.dailyNoticeEnabled ||
            sanitized.dailyNoticeMinuteOfDay != old.dailyNoticeMinuteOfDay
        val autoLocationChanged = sanitized.autoLocation != old.autoLocation
        val aiChanged = sanitized.deepseekApiKey != old.deepseekApiKey ||
            sanitized.deepseekModel != old.deepseekModel
        // 屏蔽词变了，插件缓存里是旧过滤结果，必须强制重抓一遍。
        val wordsChanged = sanitized.blockedWords != old.blockedWords
        val normalized = if (cityChanged || !sanitized.autoLocation) {
            sanitized.copy(place = "")
        } else {
            sanitized
        }
        mutateSettings { normalized.copy(onboardingDone = true) }

        if (aiChanged) {
            _aiTest.value = AiTestState()
            _home.update { it.copy(dailyBrief = it.dailyBrief.copy(error = null)) }
            // 换了 Key / 模型就是新的生成条件：清掉「本轮已试过」的记录，允许马上重试一次。
            autoBriefAttemptedKey = null
            maybeAutoGenerateDailyBrief()
        }

        if (autoLocationChanged) {
            if (normalized.autoLocation) {
                refreshWeatherInternal(forceLocate = true)
            } else {
                _home.update { it.copy(locating = false, locationError = null) }
            }
        }
        if (cityChanged) {
            _home.update { it.copy(weatherInsight = AiText()) }
            refreshWeather()
            triggerContentRefresh()
        }
        if (wordsChanged) {
            triggerContentRefresh(force = true)
        }
        if (reminderChanged) {
            ReminderScheduler.reschedule(appContext, normalized.reminderMinuteOfDay)
        }
        // 每日简报开关 / 时间变化后立刻重挂闹钟（设置本身已由 mutateSettings 持久化）。
        if (dailyNoticeChanged) {
            DailyBriefNotifier.schedule(
                appContext,
                normalized.dailyNoticeEnabled,
                normalized.dailyNoticeMinuteOfDay / 60,
                normalized.dailyNoticeMinuteOfDay % 60,
            )
        }
    }

    fun searchCity(query: String) {
        val q = query.trim()
        if (q.isBlank()) {
            _cityResults.value = emptyList()
            return
        }
        scope.launch {
            _citySearching.value = true
            try {
                _cityResults.value = weatherClient.searchCity(q)
            } catch (_: Throwable) {
                _cityResults.value = emptyList()
            } finally {
                _citySearching.value = false
            }
        }
    }

    fun chooseCity(result: CityResult) {
        mutateSettings {
            it.copy(
                city = result.name,
                place = "",
                latitude = result.latitude,
                longitude = result.longitude,
                timezone = result.timezone.ifBlank { it.timezone },
                autoLocation = false,
            )
        }
        _cityResults.value = emptyList()
        _home.update { it.copy(weatherInsight = AiText(), locationError = null) }
        refreshWeather()
        triggerContentRefresh()
    }

    fun clearAiCaches() {
        aiJob?.cancel()
        aiJob = null
        summaryJob?.cancel()
        summaryJob = null
        _summaryLoading.value = null
        prefs.clearAiCaches()
        // 「清空」就该保持空：把当前目标日标记为抑制，本次会话不再自动长回来。
        // 跨过 18:00 / 零点进入新的目标日后自动解除；用户手动点生成也会解除。
        autoBriefSuppressedKey = briefTargetNow().cacheKey
        autoBriefAttemptedKey = null
        autoBriefAttempts.clear()
        autoSummaryAttempted.clear()
        _home.update { it.copy(weatherInsight = AiText(), dailyBrief = AiText()) }
        _digests.value = emptyMap()
        prefs.saveDigests(emptyMap())
        _aiTest.value = AiTestState()
    }

    // ────────────────────────────────────────────────────────────────────────
    // DeepSeek 直连：今日总览
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 用户点「生成」：按当前目标日（18:00 之后是明天）生成一版简报。
     * 失败原因写在卡片上；自动生成走 [maybeAutoGenerateDailyBrief]，那条路上不出错。
     */
    fun generateDailyBrief() {
        // 用户主动点了生成：解除「清空后不再自动生成」的抑制。
        autoBriefSuppressedKey = null
        generateDailyBrief(briefTargetNow(), silent = false)
    }

    /**
     * 生成 [target] 这一天的简报，写进 [BriefTarget.cacheKey]（早晚两份互不覆盖）。
     *
     * [silent] = true 是自动生成：失败不弹错误、不动已有正文，只记一笔「本轮已试过」，
     * 交给 [onTick] 下一次心跳再补；成功后清掉这笔记录。
     */
    private fun generateDailyBrief(target: BriefTarget, silent: Boolean) {
        if (aiJob?.isActive == true) return
        val settings = _settings.value
        if (!settings.deepseekConfigured) {
            if (silent) return
            _home.update {
                it.copy(
                    dailyBrief = it.dailyBrief.copy(
                        loading = false,
                        error = "还没有填写 DeepSeek API Key，先到设置里连接。",
                    ),
                )
            }
            return
        }
        // 提示词在起跑前拼好：天气 / 信息流 / 日程都取「此刻」的快照，和缓存的日期一致。
        val prompt = buildDailyBriefPrompt(target)
        // 起跑前记下这一天的缓存原文：生成期间如果 MCP / 外部 AI 写回了一份，
        // 下面的完成分支就不能拿自动结果覆盖它。
        val baseline = prefs.aiCache(target.cacheKey)?.takeIf { it.isNotBlank() }
        // 上面是可能并发的入口检查，这里用 CAS 收口：onTick 与天气回调同时进来时只起一份请求。
        if (!briefGenerating.compareAndSet(false, true)) return

        val job = scope.launch {
            _home.update {
                it.copy(dailyBrief = it.dailyBrief.copy(loading = true, error = null))
            }
            try {
                val content = deepSeekClient.complete(
                    apiKey = settings.deepseekApiKey,
                    model = settings.deepseekModel,
                    system = DAILY_BRIEF_SYSTEM,
                    user = prompt,
                    maxTokens = 1_400,
                ).trim().take(6_000)

                val latest = prefs.aiCache(target.cacheKey)?.takeIf { it.isNotBlank() }
                if (latest == null && baseline != null) {
                    // 生成期间用户点了「清空 AI 内容」：不要把刚生成的结果又写回来。
                    autoBriefAttemptedKey = null
                    autoBriefAttempts.remove(target.cacheKey)
                    _home.update {
                        it.copy(dailyBrief = it.dailyBrief.copy(loading = false))
                    }
                    return@launch
                }
                if (latest != null && latest != baseline) {
                    // 生成期间已有别的路径写回（例如 MCP save_daily_brief）：保留它。
                    autoBriefAttemptedKey = null
                    autoBriefAttempts.remove(target.cacheKey)
                    _home.update {
                        it.copy(dailyBrief = it.dailyBrief.copy(loading = false))
                    }
                    return@launch
                }
                prefs.putAiCache(target.cacheKey, content)
                autoBriefAttemptedKey = null
                autoBriefAttempts.remove(target.cacheKey)
                autoBriefSuppressedKey = null
                _home.update {
                    if (briefTargetNow().cacheKey == target.cacheKey) {
                        it.copy(
                            dailyBrief = AiText(
                                content = content,
                                generatedAt = System.currentTimeMillis(),
                            ),
                        )
                    } else {
                        // 生成期间跨过 18:00 / 零点：这份属于上一个目标日，交给下一次心跳重来。
                        it.copy(dailyBrief = AiText())
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                // 失败不清已有正文；把原因留在卡片上，自动路径也让人知道该点重试。
                autoBriefAttemptedKey = target.cacheKey
                val message = t.message?.takeIf { msg -> msg.isNotBlank() }
                    ?: "生成失败，请稍后重试"
                _home.update {
                    it.copy(
                        dailyBrief = it.dailyBrief.copy(
                            loading = false,
                            error = if (silent) "自动生成失败：$message" else message,
                        ),
                    )
                }
            } finally {
                briefGenerating.set(false)
            }
        }
        aiJob = job
        // clearAiCaches 可能在协程真正开始前就 cancel 掉它；只靠 finally 会漏掉这次复位。
        job.invokeOnCompletion { briefGenerating.set(false) }
    }

    /**
     * 自动生成今日简报：打开 / 回到前台 / 心跳 / 天气与内容就绪后都会调用。
     *
     * 条件全部走 [AiAutoPolicy]：已配置 Key、目标日没缓存、不在生成中、有天气、内容已就绪。
     * 同一个目标日在本轮会话里只试一次，弱网 / Key 失效时不会每 20 秒锤一次接口。
     */
    fun maybeAutoGenerateDailyBrief(retryOnForeground: Boolean = false) {
        val target = briefTargetNow()
        if (autoBriefSuppressedKey == target.cacheKey) return
        val settings = _settings.value
        val state = _home.value
        val cached = prefs.aiCache(target.cacheKey)?.takeIf { it.isNotBlank() }
        if (cached != null) {
            // 已经有正文（含 MCP 写回的）：清掉尝试记录，本轮不再生成。
            autoBriefAttemptedKey = null
            autoBriefAttempts.remove(target.cacheKey)
            autoBriefSuppressedKey = null
            return
        }
        // 内容必须属于「今天」才自动生成：冷启动读到的 sections 可能是昨晚的缓存，
        // 直接拿来写「今日简报」会把昨天的新闻冒充成今天。首个安装 / 跨零点先等一次
        // 信息流刷新，成功后 lastContentAt / updatedAt 落到今天，再自动起跑。
        val dayStart = LocalDate.now()
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        val contentReady = settings.lastContentAt >= dayStart ||
            state.sections.any { it.items.isNotEmpty() && it.updatedAt >= dayStart }
        val should = AiAutoPolicy.shouldAutoGenerateBrief(
            configured = settings.deepseekConfigured,
            hasCachedBrief = false,
            loading = state.dailyBrief.loading,
            // 只拿到「当前温度」的占位天气不够：穿衣建议要用到目标日的高低温与降水，
            // 等全量预报（daily 非空）回来再生成，避免写出一份没有预报的简报。
            hasWeather = state.weather?.daily?.isNotEmpty() == true,
            contentReady = contentReady,
        )
        if (!should) return
        // 另一条触发路径已经起跑时先让位：不要先把「本轮试过」写死，
        // 否则 CAS 失败的那一次会把真正在跑的这一份记录成已尝试。
        if (aiJob?.isActive == true || briefGenerating.get()) return
        // 心跳不重复锤接口；回到前台时允许再试一次，最多 MAX_AUTO_BRIEF_ATTEMPTS 次。
        if (autoBriefAttemptedKey == target.cacheKey && !retryOnForeground) return
        // compute 是原子自增，避免 onTick 与天气回调同时读-改-写时白扣一次重试预算。
        val attemptNo = autoBriefAttempts.compute(target.cacheKey) { _, old ->
            (old ?: 0) + 1
        } ?: 1
        if (attemptNo > MAX_AUTO_BRIEF_ATTEMPTS) return
        autoBriefAttemptedKey = target.cacheKey
        generateDailyBrief(target, silent = true)
    }

    /** 设置页的轻量测试；不写入日报缓存，只返回一次结果。 */
    fun testDeepSeek(apiKey: String, model: String) {
        if (_aiTest.value.loading) return
        if (apiKey.isBlank()) {
            _aiTest.value = AiTestState(ok = false, message = "先填一个 API Key")
            return
        }
        scope.launch {
            _aiTest.value = AiTestState(loading = true)
            _aiTest.value = try {
                deepSeekClient.test(apiKey, model)
                AiTestState(ok = true, message = "连接成功 · $model")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                AiTestState(
                    ok = false,
                    message = t.message?.takeIf { it.isNotBlank() } ?: "连接失败，请稍后重试",
                )
            }
        }
    }

    /**
     * 按目标日拼提示词：日程只取 [BriefTarget.date] 当天发生的，信息流取每类前 4 条、总 20 条。
     * 具体的体裁与字数要求都在 [DailyBriefPrompt] 里，这里只负责从仓库状态取材料。
     */
    private fun buildDailyBriefPrompt(target: BriefTarget): String {
        val events = schedules.value
            .filter { runCatching { Recurrence.occursOn(it, target.date) }.getOrDefault(false) }
            .sortedWith(
                compareBy<ScheduleEvent> { if (it.time == null) 0 else 1 }
                    .thenBy { it.time ?: "" }
                    .thenByDescending { it.priority.ordinal }
            )
        // 只带今天真正抓回来的分区：失败分区沿用旧 updatedAt，跨零点后自动被排除；
        // 单源部分失败但条目是今天新抓的，仍然保留（不再按 error 整类丢掉）。
        val dayStart = LocalDate.now()
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        val sections = _home.value.sections.filter {
            it.items.isNotEmpty() && it.updatedAt >= dayStart
        }
        return DailyBriefPrompt.build(
            DailyBriefInput(
                target = target,
                now = LocalDateTime.now(),
                weather = _home.value.weather,
                events = events,
                sections = sections,
            )
        )
    }

    private companion object {
        /** 同一目标日的自动简报最多试几次：失败后等前台/手动，不无限烧 token。 */
        const val MAX_AUTO_BRIEF_ATTEMPTS = 3

        /** 全量预报（逐小时 / 7 天 / 空气质量）的刷新周期。 */
        const val WEATHER_FULL_TTL_MS = 10 * 60_000L

        /**
         * 轻量实时天气轮询：前台心跳每 20 秒来一次，这里限流到 60 秒一次。
         * Open-Meteo 的 current 本身就是 15 分钟粒度，60 秒已经是 15 倍过采样。
         */
        const val WEATHER_FAST_INTERVAL_MS = 60_000L

        /**
         * 信息流刷新周期：热搜接口 3 分钟一刷，插件源由 ContentFetcher 的
         * 10 分钟缓存兜住，所以这里可以把心跳调快而不产生大量重复下载。
         */
        const val CONTENT_TTL_MS = 3 * 60_000L

        /** 启动时信息流让路给天气：十几个 RSS 源晚 1.2 秒再起跑。 */
        const val CONTENT_BOOT_DELAY_MS = 1_200L

        /** 启动时壁纸最后起跑：整张 JPEG 几百 KB～数 MB，弱网下必须给天气让路。 */
        const val WALLPAPER_BOOT_DELAY_MS = 3_000L

        /** 手动刷新时信息流/壁纸最多等天气这么久，避免天气异常时刷新按钮像没反应。 */
        const val REFRESH_WEATHER_LEAD_MS = 6_000L

        /** 自动定位周期；10 分钟以内移动不会频繁唤醒 GPS。 */
        const val LOCATION_TTL_MS = 10 * 60_000L

        const val DAILY_BRIEF_SYSTEM =
            "你是「日览」的中文编辑，擅长把碎片信息收拢成一天的主线。" +
                "语气克制、具体、不空泛；只输出正文，不解释你的写作过程。"

        const val PERIOD_SUMMARY_SYSTEM =
            "你是「日览」的中文编辑，擅长从一个人的阅读收录里找到一段时间的脉络与变化。" +
                "语气克制、具体、不空泛；只使用材料里的事实；只输出正文，不解释你的写作过程。"
    }

    // ────────────────────────────────────────────────────────────────────────
    // DeepSeek 直连：周期总结（与 MCP 写回共用同一份 _digests）
    // ────────────────────────────────────────────────────────────────────────

    /** 切换周期总结的生成方式，并立即持久化。 */
    fun setSummaryMode(mode: SummaryMode) {
        if (_settings.value.summaryMode == mode) return
        mutateSettings { it.copy(summaryMode = mode) }
    }

    /**
     * 用本机真实的收录记录拼提示词，调用 DeepSeek 直连生成周期总结，写回与 MCP 相同的 _digests。
     * 失败时把中文错误写进 AiDigest.error，保留旧内容，不抛给界面。
     */
    fun generatePeriodSummaryDirect(period: SummaryPeriod) {
        if (summaryJob?.isActive == true) return
        val settings = _settings.value
        val today = LocalDate.now()
        if (!settings.deepseekConfigured) {
            updateDigest(
                AiDigest(
                    period = period,
                    key = period.key(today),
                    rangeText = period.rangeText(today),
                    content = _digests.value[period]?.content.orEmpty(),
                    itemCount = _digests.value[period]?.itemCount ?: 0,
                    createdAt = System.currentTimeMillis(),
                    error = "还没有填写 DeepSeek API Key，先到扩展页连接 DeepSeek。",
                    source = AiDigest.SOURCE_DEEPSEEK,
                )
            )
            return
        }

        summaryJob = scope.launch {
            _summaryLoading.value = period
            val items = recordsFor(period.startDate(today), today)
            try {
                if (items.isEmpty()) {
                    throw IllegalStateException("这段时间还没有收录记录，先去日报刷新几次再生成。")
                }
                val content = deepSeekClient.complete(
                    apiKey = settings.deepseekApiKey,
                    model = settings.deepseekModel,
                    system = PERIOD_SUMMARY_SYSTEM,
                    user = buildPeriodSummaryPrompt(period, today, items),
                    maxTokens = 1_800,
                ).trim().take(12_000)

                updateDigest(
                    AiDigest(
                        period = period,
                        key = period.key(today),
                        rangeText = period.rangeText(today),
                        content = content,
                        itemCount = items.size,
                        createdAt = System.currentTimeMillis(),
                        source = AiDigest.SOURCE_DEEPSEEK,
                    )
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                val old = _digests.value[period]
                updateDigest(
                    AiDigest(
                        period = period,
                        key = period.key(today),
                        rangeText = period.rangeText(today),
                        content = old?.content.orEmpty(),
                        itemCount = items.size,
                        createdAt = old?.createdAt?.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        error = t.message?.takeIf { it.isNotBlank() } ?: "生成失败，请稍后重试",
                        source = AiDigest.SOURCE_DEEPSEEK,
                    )
                )
            } finally {
                _summaryLoading.value = null
            }
        }
    }

    /**
     * 回望页进入 / 切换周期时自动补空：当前周期没有正文时补一份 DeepSeek 直连总结。
     *
     * 只补空——当前周期已有正文、或还留着上一周期的旧正文时都不覆盖（旧内容由用户
     * 自己点重生成）。同一周期本轮只尝试一次，失败后不随页面重组反复消耗 token。
     */
    fun maybeAutoGeneratePeriodSummary(period: SummaryPeriod) {
        val today = LocalDate.now()
        val digest = _digests.value[period]
        val currentKey = period.key(today)
        val hasCurrentContent = digest?.key == currentKey && digest.content.isNotBlank()
        val hasStaleContent = digest != null && digest.key != currentKey && digest.content.isNotBlank()
        val recordCount = recordsFor(period.startDate(today), today).size
        val attemptKey = "${period.name}_$today"
        val should = AiAutoPolicy.shouldAutoGeneratePeriodSummary(
            configured = _settings.value.deepseekConfigured,
            deepseekMode = _settings.value.summaryMode == SummaryMode.DEEPSEEK,
            hasCurrentContent = hasCurrentContent,
            hasStaleContent = hasStaleContent,
            recordCount = recordCount,
            alreadyAttempted = attemptKey in autoSummaryAttempted,
        )
        if (!should) return
        // 另一个周期的总结还在生成：这次先不记「已尝试」，让回望页在 loading 归零后
        // 用同一个周期再触发一次，避免快速切周期时后一个周期被静默吞掉。
        if (summaryJob?.isActive == true) return
        autoSummaryAttempted.add(attemptKey)
        generatePeriodSummaryDirect(period)
    }

    /** 只把真实记录交给模型；按天分组，附分类与来源，明确禁止编造。 */
    private fun buildPeriodSummaryPrompt(
        period: SummaryPeriod,
        today: LocalDate,
        items: List<NewsRecord>,
    ): String {
        val zone = ZoneId.systemDefault()
        val dateFormat = DateTimeFormatter.ofPattern("M月d日")
        val shown = items.sortedByDescending { it.firstSeenAt }.take(260)
        val byDate = shown.groupBy {
            Instant.ofEpochMilli(it.firstSeenAt).atZone(zone).toLocalDate()
        }.toSortedMap(compareByDescending { it })

        val prompt = StringBuilder(8_000)
        prompt.appendLine("周期：${period.label}（${period.rangeText(today)}）")
        prompt.appendLine("素材：本机收录的 ${items.size} 条记录，按首次收录时间归档；只能使用这些事实。")
        prompt.appendLine()
        byDate.forEach { (date, records) ->
            prompt.appendLine("【${date.format(dateFormat)}】")
            records.forEach { record ->
                val source = record.source.takeIf { it.isNotBlank() } ?: "未知来源"
                prompt.appendLine("- [${record.category.label}] $source：${record.title.take(160)}")
            }
            prompt.appendLine()
        }
        if (items.size > shown.size) {
            prompt.appendLine("（另有 ${items.size - shown.size} 条较早记录未列出）")
            prompt.appendLine()
        }
        prompt.appendLine(
            """
            请基于以上材料，用中文写这段时间的回顾总结。要求：
            1. 开头用一句话概括这段时间的主线，不超过 45 字。
            2. 用 **看什么** 列出 3–5 条最值得记住的事，每条一句话，尽量注明大概日期或来源。
            3. 用 **趋势与变化** 写 2–4 句：哪些话题反复出现、关注点怎么移动。
            4. 用 **给你的提醒** 写 1–3 条基于这些内容的行动建议。
            5. 只能使用材料里的事实，不要编造、不要补充材料以外的知识；材料不足就直接说“这段时间收录的内容还不够”。
            6. 不要一级标题，不要表格，不要寒暄，全文 400–700 字。
            """.trimIndent()
        )
        return prompt.toString().take(12_000)
    }

    fun savePlugin(rawJson: String, originalId: String? = null): String? {
        val result = pluginStore.saveJson(rawJson, originalId)
        return result.fold(
            onSuccess = {
                triggerContentRefresh(force = true)
                null
            },
            onFailure = { it.message?.takeIf { msg -> msg.isNotBlank() } ?: "插件保存失败" },
        )
    }

    fun deletePlugin(id: String) {
        pluginStore.delete(id)
        triggerContentRefresh(force = true)
    }

    fun togglePlugin(id: String, enabled: Boolean) {
        pluginStore.setEnabled(id, enabled)
        triggerContentRefresh(force = true)
    }

    fun setHotListEnabled(category: Category, enabled: Boolean) {
        mutateSettings {
            when (category) {
                Category.WEIBO -> it.copy(weiboHotEnabled = enabled)
                Category.BILIBILI -> it.copy(bilibiliHotEnabled = enabled)
                Category.DOUYIN -> it.copy(douyinHotEnabled = enabled)
                else -> it
            }
        }
        triggerContentRefresh()
    }

    fun reloadPlugins() {
        pluginStore.reload()
    }

    // ────────────────────────────────────────────────────────────────────────
    // MCP 生命周期
    // ────────────────────────────────────────────────────────────────────────

    fun startMcp(): Result<Unit> {
        val result = startMcpServerOnly()
        if (result.isSuccess) {
            runCatching { McpService.start(appContext) }
        }
        return result
    }

    fun stopMcp() {
        stopMcpServerOnly(markDisabled = true)
        runCatching { McpService.stop(appContext) }
        _mcpTest.value = McpTestState()
    }

    fun startMcpServerOnly(): Result<Unit> {
        val result = mcpServer.start()
        if (result.isSuccess) {
            mutateSettings { it.copy(mcpEnabled = true) }
        }
        return result
    }

    fun stopMcpServerOnly(markDisabled: Boolean) {
        mcpServer.stop()
        _mcpTest.value = McpTestState()
        if (markDisabled) {
            mutateSettings { it.copy(mcpEnabled = false) }
        }
    }

    /** App 被重新打开时，如果用户上次启用了 MCP，则恢复前台服务。 */
    fun ensureMcpRunningIfEnabled() {
        if (!_settings.value.mcpEnabled) return
        if (mcpState.value.running) return
        val result = startMcpServerOnly()
        if (result.isSuccess) {
            runCatching { McpService.start(appContext) }
        }
    }

    /**
     * 从 App 内部走一遍完整回环：启动 → initialize → tools/list。
     * 这样用户不用先配外部客户端，就能知道端口、令牌和协议是不是正常。
     */
    fun testMcp() {
        if (_mcpTest.value.loading) return
        _mcpTest.value = McpTestState(loading = true)
        scope.launch {
            try {
                if (!mcpState.value.running) {
                    val started = startMcp()
                    if (started.isFailure) {
                        throw IllegalStateException(started.exceptionOrNull()?.message ?: "MCP 启动失败")
                    }
                }
                delay(120L)
                val state = mcpState.value
                val token = state.token
                if (token.isBlank()) throw IllegalStateException("MCP 令牌为空，请重启服务")

                val initialize = postMcp(
                    state.endpoint,
                    token,
                    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"rilan-self-test","version":"1"}}}""",
                )
                val initRoot = JSONObject(initialize)
                initRoot.optJSONObject("error")?.let {
                    throw IllegalStateException(it.optString("message").ifBlank { "初始化失败" })
                }
                val result = initRoot.optJSONObject("result")
                    ?: throw IllegalStateException("初始化没有返回结果")
                val protocol = result.optString("protocolVersion").ifBlank { "未知协议" }

                postMcp(
                    state.endpoint,
                    token,
                    """{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}""",
                )

                val toolsRaw = postMcp(
                    state.endpoint,
                    token,
                    """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""",
                )
                val tools = JSONObject(toolsRaw).optJSONObject("result")
                    ?.optJSONArray("tools")?.length() ?: 0
                if (tools <= 0) throw IllegalStateException("服务已响应，但没有返回工具")

                _mcpTest.value = McpTestState(
                    ok = true,
                    message = "本机连接正常 · $tools 个工具 · $protocol",
                    toolCount = tools,
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                _mcpTest.value = McpTestState(
                    ok = false,
                    message = t.message?.takeIf { it.isNotBlank() } ?: "连接检测失败",
                )
            }
        }
    }

    private suspend fun postMcp(endpoint: String, token: String, body: String): String =
        Http.postJson(
            url = endpoint,
            body = body,
            headers = mapOf(
                "Authorization" to "Bearer $token",
                "Accept" to "application/json, text/event-stream",
            ),
            connectTimeoutMs = 5_000,
            readTimeoutMs = 8_000,
        )

    // ────────────────────────────────────────────────────────────────────────
    // 日程
    // ────────────────────────────────────────────────────────────────────────

    fun addSchedule(event: ScheduleEvent) {
        scheduleStore.add(event)
        afterScheduleChange()
    }

    fun updateSchedule(event: ScheduleEvent) {
        scheduleStore.update(event)
        afterScheduleChange()
    }

    fun deleteScheduleEvent(id: String) {
        scheduleStore.delete(id)
        afterScheduleChange()
    }

    fun toggleScheduleDone(id: String, date: String) {
        scheduleStore.toggleDone(id, date)
    }

    // ────────────────────────────────────────────────────────────────────────
    // 日程数据：导出 / 合并导入 / 本机备份 / 恢复
    // ────────────────────────────────────────────────────────────────────────

    /** 导出当前全部日程为 JSON 文本；界面拿到文本后走 SAF 写文件。 */
    fun exportSchedulesJson(): String = ScheduleTransfer.buildExport(schedules.value)

    /**
     * 从 JSON 文本合并导入：同 id 更新字段并合并 doneDates，新 id 追加，绝不删除现有条目。
     * 导入前先静默备份一份当前数据，方便用户后悔时恢复。
     */
    fun importSchedulesJson(raw: String): ScheduleImportResult {
        val parsed = when (val result = ScheduleTransfer.parse(raw)) {
            is ScheduleTransfer.ParseResult.Failure -> return ScheduleImportResult.Failure(result.message)
            is ScheduleTransfer.ParseResult.Success -> result
        }
        if (parsed.events.isEmpty()) {
            return ScheduleImportResult.Failure("文件里没有可导入的日程")
        }
        val current = schedules.value
        // 合并导入不是破坏性操作，备份失败也继续，不拿一次 IO 异常挡住用户。
        runCatching { ScheduleTransfer.saveBackup(appContext, current) }
        val merged = ScheduleTransfer.merge(current, parsed.events)
        val stored = scheduleStore.replaceAll(merged.events)
        // replaceAll 有 5000 条上限：超出部分必须说清楚，不能报「新增 3000」却只留下 1000。
        val dropped = (merged.events.size - stored.size).coerceAtLeast(0)
        // 截断提示排在最前：设置页只显示前两条，不能被解析告警挤掉。
        val warnings = buildList {
            if (dropped > 0) add("超过 5000 条上限，$dropped 条未写入")
            addAll(parsed.warnings)
        }
        return ScheduleImportResult.Success(
            // 以真正落库的条数算新增，避免上限截断后数字虚高。
            added = (stored.size - current.size).coerceAtLeast(0),
            updated = merged.updated,
            skipped = merged.skipped + parsed.skipped,
            warnings = warnings,
        )
    }

    /** 立即备份一份；失败或没有日程时返回空信息，界面据此提示。 */
    fun backupSchedulesNow(): ScheduleBackupInfo {
        val current = schedules.value
        if (current.isEmpty()) return ScheduleBackupInfo()
        val entry = runCatching { ScheduleTransfer.saveBackup(appContext, current) }.getOrNull()
            ?: return ScheduleBackupInfo()
        return ScheduleTransfer.backupInfo(appContext).takeIf { it.exists }
            ?: ScheduleBackupInfo(
                fileName = entry.file.name,
                savedAt = entry.savedAt,
                count = entry.count,
            )
    }

    /** 用最近一份本机备份覆盖当前日程；覆盖前先备份当前数据，失败则取消。 */
    fun restoreLatestScheduleBackup(): ScheduleImportResult {
        val entry = ScheduleTransfer.latestBackup(appContext)
            ?: return ScheduleImportResult.Failure("还没有备份")
        val parsed = when (
            val result = ScheduleTransfer.parse(ScheduleTransfer.readBackupText(entry))
        ) {
            is ScheduleTransfer.ParseResult.Failure ->
                return ScheduleImportResult.Failure(result.message)
            is ScheduleTransfer.ParseResult.Success -> result
        }
        if (parsed.events.isEmpty()) {
            return ScheduleImportResult.Failure("备份里没有可恢复的日程")
        }
        val current = schedules.value
        if (current.isNotEmpty()) {
            val safety = runCatching { ScheduleTransfer.saveBackup(appContext, current) }.getOrNull()
            if (safety == null) {
                return ScheduleImportResult.Failure("恢复前备份失败，已取消，当前日程没有改动")
            }
        }
        val stored = scheduleStore.replaceAll(parsed.events)
        return ScheduleImportResult.Success(
            added = stored.size,
            updated = 0,
            replaced = current.size,
            skipped = parsed.skipped,
            warnings = parsed.warnings,
        )
    }

    /** 设置页展示用：最近一份备份的时间与条数；没有备份时 exists = false。 */
    fun scheduleBackupInfo(): ScheduleBackupInfo = ScheduleTransfer.backupInfo(appContext)

    fun sendTestNotification() {
        ReminderScheduler.sendTestNotification(appContext)
    }

    private fun afterScheduleChange() {
        NotificationHelper.ensureChannels(appContext)
        ReminderScheduler.ensureDaily(appContext)
    }

    // ────────────────────────────────────────────────────────────────────────
    // McpHost：读
    // ────────────────────────────────────────────────────────────────────────

    override fun serverVersion(): String = BuildConfig.VERSION_NAME

    override fun briefing(): JSONObject {
        val weather = _home.value.weather
        val root = JSONObject()
        root.put("date", LocalDate.now().toString())
        root.put("generated_at", System.currentTimeMillis())
        root.put("city", weather?.city ?: _settings.value.city)
        root.put("weather", weatherJson(weather))
        root.put("weather_insight", _home.value.weatherInsight.content)
        root.put("daily_brief", _home.value.dailyBrief.content)
        root.put("sources", plugins.value.size)
        root.put("mcp_endpoint", mcpState.value.endpoint)

        val sections = JSONArray()
        _home.value.sections.filter { it.items.isNotEmpty() }.forEach { section ->
            sections.put(JSONObject().apply {
                put("category", section.category.name)
                put("label", section.category.label)
                put("updated_at", section.updatedAt)
                put("count", section.items.size)
                put("items", JSONArray().apply {
                    section.items.take(8).forEach { put(itemJson(it)) }
                })
            })
        }
        root.put("sections", sections)

        root.put("schedules", JSONArray().apply {
            upcomingSchedules(8).forEach { put(scheduleJson(it)) }
        })
        return root
    }

    override fun weather(): JSONObject? = weatherJson(_home.value.weather)

    private fun weatherJson(w: WeatherData?): JSONObject {
        if (w == null) return JSONObject().apply { put("available", false) }
        return JSONObject().apply {
            put("available", true)
            put("city", w.city)
            put("updated_at", w.updatedAt)
            put("condition", w.condition)
            put("weather_code", w.weatherCode)
            put("temperature", w.currentTemp)
            put("feels_like", w.feelsLike)
            put("high", w.high)
            put("low", w.low)
            put("yesterday_high", w.yesterdayHigh ?: JSONObject.NULL)
            put("yesterday_low", w.yesterdayLow ?: JSONObject.NULL)
            put("high_delta", w.highDelta ?: JSONObject.NULL)
            put("low_delta", w.lowDelta ?: JSONObject.NULL)
            put("humidity", w.humidity)
            put("wind_kmh", w.windSpeed)
            put("wind_direction", w.windDirection)
            put("precipitation_probability", w.precipProb)
            put("uv_index", w.uvIndex)
            put("sunrise", w.sunrise)
            put("sunset", w.sunset)
            put("is_day", w.isDay)
            w.air?.let { a ->
                put("air", JSONObject().apply {
                    put("pm25", a.pm25)
                    put("us_aqi", a.aqi)
                })
            }
            put("hourly", JSONArray().apply {
                w.hourly.take(12).forEach { h ->
                    put(JSONObject().apply {
                        put("time", h.time)
                        put("temperature", h.temp)
                        put("weather_code", h.code)
                        put("precipitation_probability", h.precipProb)
                    })
                }
            })
            put("daily", JSONArray().apply {
                w.daily.take(7).forEach { d ->
                    put(JSONObject().apply {
                        put("date", d.date)
                        put("weather_code", d.code)
                        put("high", d.high)
                        put("low", d.low)
                        put("precipitation_probability", d.precipProb)
                    })
                }
            })
        }
    }

    override fun news(category: String?, limit: Int): JSONArray {
        val capped = limit.coerceIn(1, 40)
        val wanted = category?.takeIf { it.isNotBlank() }?.let { raw ->
            Category.entries.firstOrNull { it.name.equals(raw, true) || it.label == raw }
                ?: throw IllegalArgumentException("未知分类：$category")
        }
        val out = JSONArray()
        val sections = if (wanted == null) _home.value.sections
        else _home.value.sections.filter { it.category == wanted }
        for (section in sections) {
            for (item in section.items) {
                if (out.length() >= capped) return out
                out.put(itemJson(item))
            }
        }
        return out
    }

    private fun itemJson(item: NewsItem): JSONObject = JSONObject().apply {
        put("title", item.title)
        put("url", item.url)
        put("source", item.source)
        put("category", item.category.name)
        put("published_at", item.publishedAt)
        put("hot", item.hotValue)
        put("snippet", item.snippet)
        put("rank", item.rank)
    }

    override fun searchNews(query: String, days: Int): JSONArray {
        val q = query.trim()
        if (q.isEmpty()) throw IllegalArgumentException("query 不能为空")
        val span = days.coerceIn(1, 365)
        val from = LocalDate.now().minusDays((span - 1).toLong())
        val list = recordsFor(from, LocalDate.now())
            .filter { it.title.contains(q, true) || it.snippet.contains(q, true) }
            .takeLast(60)
        return JSONArray().apply {
            list.forEach { r ->
                put(JSONObject().apply {
                    put("title", r.title)
                    put("source", r.source)
                    put("category", r.category.name)
                    put("url", r.url)
                    put("published_at", r.publishedAt)
                    put("first_seen_at", r.firstSeenAt)
                    put("snippet", r.snippet)
                })
            }
        }
    }

    override fun listSchedules(): JSONArray = JSONArray().apply {
        schedules.value.sortedBy { Recurrence.nextOccurrence(it)?.toEpochDay() ?: Long.MAX_VALUE }
            .forEach { put(scheduleJson(it)) }
    }

    private fun upcomingSchedules(limit: Int): List<ScheduleEvent> =
        schedules.value
            .sortedBy { Recurrence.nextOccurrence(it)?.toEpochDay() ?: Long.MAX_VALUE }
            .take(limit)

    private fun scheduleJson(event: ScheduleEvent): JSONObject = JSONObject().apply {
        put("id", event.id)
        put("title", event.title)
        put("notes", event.notes)
        put("date", event.startDate)
        put("time", event.time ?: JSONObject.NULL)
        put("priority", event.priority.name)
        put("kind", event.kind.name)
        put("repeat", event.repeat.name)
        put("done_dates", JSONArray(event.doneDates))
        val next = Recurrence.nextOccurrence(event)
        put("next_occurrence", next?.toString() ?: JSONObject.NULL)
        put("days_until", Recurrence.daysUntil(event) ?: JSONObject.NULL)
    }

    override fun listSources(): JSONArray = JSONArray().apply {
        plugins.value.forEach { plugin ->
            put(JSONObject().apply {
                put("id", plugin.id)
                put("name", plugin.name)
                put("category", plugin.category.name)
                put("format", plugin.format.name.lowercase())
                put("url", plugin.url)
                put("enabled", plugin.enabled)
                put("built_in", plugin.builtIn)
                put("max_items", plugin.maxItems)
                put("filter_entertainment", plugin.filterEntertainment)
            })
        }
    }

    override fun records(period: String): JSONArray {
        val summaryPeriod = SummaryPeriod.entries.firstOrNull { it.name.equals(period, true) }
            ?: throw IllegalArgumentException("period 必须是 DAY/WEEK/MONTH/QUARTER/HALF_YEAR/YEAR")
        val today = LocalDate.now()
        val list = recordsFor(summaryPeriod.startDate(today), today)
            .sortedByDescending { it.firstSeenAt }
            .take(400)
        return JSONArray().apply {
            list.forEach { r ->
                put(JSONObject().apply {
                    put("title", r.title)
                    put("source", r.source)
                    put("category", r.category.name)
                    put("url", r.url)
                    put("published_at", r.publishedAt)
                    put("first_seen_at", r.firstSeenAt)
                    put("snippet", r.snippet)
                })
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // McpHost：写
    // ────────────────────────────────────────────────────────────────────────

    override suspend fun createSchedule(args: JSONObject): JSONObject {
        val title = args.optString("title").trim()
        if (title.isBlank()) throw IllegalArgumentException("title 不能为空")
        val date = runCatching { LocalDate.parse(args.optString("date")) }.getOrNull()
            ?: throw IllegalArgumentException("date 必须是 yyyy-MM-dd")
        val kind = EventKind.parse(args.optString("kind"))
        val repeat = if (kind == EventKind.BIRTHDAY || kind == EventKind.ANNIVERSARY) {
            RepeatRule.YEARLY
        } else RepeatRule.parse(args.optString("repeat"))
        val event = ScheduleEvent(
            id = newId(),
            title = title,
            notes = args.optString("notes").trim(),
            startDate = date.toString(),
            time = normalizeTime(args.optString("time")),
            priority = Priority.parse(args.optString("priority")),
            kind = kind,
            repeat = repeat,
        )
        scheduleStore.add(event)
        afterScheduleChange()
        return scheduleJson(event)
    }

    override suspend fun updateSchedule(args: JSONObject): JSONObject {
        val id = args.optString("id").trim()
        val old = scheduleStore.get(id) ?: throw IllegalArgumentException("找不到 id=$id 的日程")
        var next = old
        if (args.has("title") && args.optString("title").isNotBlank()) next = next.copy(title = args.optString("title").trim())
        if (args.has("date")) {
            val date = runCatching { LocalDate.parse(args.optString("date")) }.getOrNull()
                ?: throw IllegalArgumentException("date 必须是 yyyy-MM-dd")
            next = next.copy(startDate = date.toString())
        }
        if (args.has("time")) next = next.copy(time = normalizeTime(args.optString("time")))
        if (args.has("priority")) next = next.copy(priority = Priority.parse(args.optString("priority")))
        if (args.has("kind")) next = next.copy(kind = EventKind.parse(args.optString("kind")))
        if (args.has("repeat")) next = next.copy(repeat = RepeatRule.parse(args.optString("repeat")))
        if (args.has("notes")) next = next.copy(notes = args.optString("notes").trim())
        if (next.kind == EventKind.BIRTHDAY || next.kind == EventKind.ANNIVERSARY) {
            next = next.copy(repeat = RepeatRule.YEARLY)
        }
        scheduleStore.update(next)
        afterScheduleChange()
        return scheduleJson(next)
    }

    override suspend fun deleteSchedule(id: String): Boolean {
        val exists = scheduleStore.get(id) != null
        if (exists) {
            scheduleStore.delete(id)
            afterScheduleChange()
        }
        return exists
    }

    override suspend fun addSource(pluginJson: String): JSONObject {
        val result = pluginStore.saveJson(pluginJson)
        val plugin = result.getOrElse { throw IllegalArgumentException(it.message ?: "插件保存失败") }
        triggerContentRefresh(force = true)
        return JSONObject(plugin.toJson())
    }

    override suspend fun removeSource(id: String): Boolean {
        if (pluginStore.get(id) == null) return false
        pluginStore.delete(id)
        triggerContentRefresh(force = true)
        return true
    }

    override suspend fun setSourceEnabled(id: String, enabled: Boolean): Boolean {
        if (pluginStore.get(id) == null) return false
        pluginStore.setEnabled(id, enabled)
        triggerContentRefresh(force = true)
        return true
    }

    override suspend fun refreshContent(): String {
        triggerContentRefresh(force = true)
        val job = contentJob
        val finished = if (job != null) {
            kotlinx.coroutines.withTimeoutOrNull(60_000L) { job.join() } != null
        } else false
        return if (finished) "刷新完成，可以读取最新内容了。" else "已开始刷新，但抓取仍在进行；稍后再读取。"
    }

    override suspend fun setCity(city: String): String {
        val query = city.trim()
        if (query.isEmpty()) throw IllegalArgumentException("city 不能为空")
        val result = weatherClient.searchCity(query).firstOrNull()
            ?: throw IllegalArgumentException("没有找到城市「$query」")
        mutateSettings {
            it.copy(
                city = result.name,
                latitude = result.latitude,
                longitude = result.longitude,
                timezone = result.timezone.ifBlank { it.timezone },
                autoLocation = false,
            )
        }
        _home.update { it.copy(weatherInsight = AiText()) }
        refreshWeather()
        triggerContentRefresh()
        return "已把城市改为「${result.display}」，正在更新天气与内容。"
    }

    override suspend fun setReminderTime(hour: Int, minute: Int): String {
        if (hour !in 0..23 || minute !in 0..59) {
            throw IllegalArgumentException("hour 0-23，minute 0-59")
        }
        val total = hour * 60 + minute
        mutateSettings { it.copy(reminderMinuteOfDay = total) }
        ReminderScheduler.reschedule(appContext, total)
        return "已把日程提醒时间改为 %02d:%02d".format(hour, minute)
    }

    override suspend fun saveWeatherInsight(text: String): Boolean {
        val content = text.trim()
        if (content.length < 10) throw IllegalArgumentException("text 太短")
        if (content.length > 6000) throw IllegalArgumentException("text 不能超过 6000 字")
        val city = _home.value.weather?.city ?: _settings.value.city
        prefs.putAiCache("weather_${city}_${LocalDate.now()}", content)
        _home.update {
            it.copy(weatherInsight = AiText(content = content, generatedAt = System.currentTimeMillis()))
        }
        return true
    }

    override suspend fun saveDailyBrief(text: String): Boolean {
        val content = text.trim()
        if (content.length < 10) throw IllegalArgumentException("text 太短")
        if (content.length > 8000) throw IllegalArgumentException("text 不能超过 8000 字")
        // 写当前目标日的键（18:00 后是明天的那份），否则下一次自动生成会把它顶掉。
        prefs.putAiCache(briefTargetNow().cacheKey, content)
        autoBriefAttemptedKey = null
        _home.update {
            it.copy(dailyBrief = AiText(content = content, generatedAt = System.currentTimeMillis()))
        }
        return true
    }

    override suspend fun savePeriodSummary(period: String, content: String): JSONObject {
        val summaryPeriod = SummaryPeriod.entries.firstOrNull { it.name.equals(period, true) }
            ?: throw IllegalArgumentException("period 必须是 DAY/WEEK/MONTH/QUARTER/HALF_YEAR/YEAR")
        val text = content.trim()
        if (text.length < 20) throw IllegalArgumentException("content 太短")
        if (text.length > 12000) throw IllegalArgumentException("content 不能超过 12000 字")
        val today = LocalDate.now()
        val range = summaryPeriod.rangeText(today)
        val digest = AiDigest(
            period = summaryPeriod,
            key = summaryPeriod.key(today),
            rangeText = range,
            content = text,
            itemCount = recordsFor(summaryPeriod.startDate(today), today).size,
            createdAt = System.currentTimeMillis(),
            source = AiDigest.SOURCE_MCP,
        )
        updateDigest(digest)
        return JSONObject().apply {
            put("period", digest.period.name)
            put("range", digest.rangeText)
            put("item_count", digest.itemCount)
            put("created_at", digest.createdAt)
        }
    }

    private fun updateDigest(digest: AiDigest) {
        _digests.update { it + (digest.period to digest) }
        prefs.saveDigests(_digests.value)
    }

    // ────────────────────────────────────────────────────────────────────────
    // 记录与内部工具
    // ────────────────────────────────────────────────────────────────────────

    private fun recordHistory(sections: List<NewsSection>) {
        val now = System.currentTimeMillis()
        val existing = _records.value.associateBy { it.id }.toMutableMap()
        sections.forEach { section ->
            section.items.forEach { item ->
                val id = stableId(item.category.name, item.title)
                val old = existing[id]
                existing[id] = NewsRecord(
                    id = id,
                    title = item.title,
                    snippet = item.snippet.take(200),
                    source = item.source,
                    category = item.category,
                    url = item.url,
                    publishedAt = item.publishedAt,
                    firstSeenAt = old?.firstSeenAt ?: now,
                )
            }
        }
        val trimmed = existing.values.sortedByDescending { it.firstSeenAt }.take(6000)
        _records.value = trimmed
        prefs.saveRecords(trimmed)
    }

    fun recordsFor(start: LocalDate, end: LocalDate): List<NewsRecord> {
        val zone = ZoneId.systemDefault()
        return _records.value.filter { record ->
            val date = Instant.ofEpochMilli(record.firstSeenAt).atZone(zone).toLocalDate()
            !date.isBefore(start) && !date.isAfter(end)
        }
    }

    private fun mutateSettings(transform: (AppSettings) -> AppSettings): AppSettings {
        synchronized(settingsLock) {
            val updated = transform(_settings.value)
            _settings.value = updated
            prefs.saveSettings(updated)
            return updated
        }
    }

    private fun buildInitialHome(): HomeState {
        val wallpaper = prefs.loadWallpaper()?.takeIf { File(it.path).length() > 30_000 }
        val sections = prefs.loadSectionsCache()
        val weather = prefs.loadWeatherCache()?.takeIf {
            !initialSettings.autoLocation || initialSettings.lastLocationAt > 0L
        }
        val today = todayString()
        val weatherAi = weather?.let { w ->
            prefs.aiCache("weather_${w.city}_$today")?.takeIf { it.isNotBlank() }?.let {
                AiText(content = it, generatedAt = System.currentTimeMillis())
            }
        } ?: AiText()
        // 冷启动按目标日读：18:00 之后打开看到的是明天那份，和白天那份互不覆盖。
        val brief = prefs.aiCache(briefTargetNow().cacheKey)?.takeIf { it.isNotBlank() }?.let {
            AiText(content = it, generatedAt = System.currentTimeMillis())
        } ?: AiText()
        return HomeState(
            wallpaper = wallpaper,
            weather = weather,
            sections = sections,
            loading = sections.isEmpty() && weather == null,
            lastUpdated = sections.maxOfOrNull { it.updatedAt } ?: 0L,
            weatherInsight = weatherAi,
            dailyBrief = brief,
        )
    }

    private fun todayString(): String = LocalDate.now().toString()

    private fun isWallpaperStale(): Boolean {
        val wall = _home.value.wallpaper ?: return true
        val todayCompact = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE)
        return wall.date != todayCompact && wall.date != todayString()
    }

    private fun normalizeTime(raw: String): String? {
        val value = raw.trim()
        if (value.isBlank() || value == "null" || value == "全天") return null
        return runCatching {
            val t = LocalTime.parse(value)
            "%02d:%02d".format(t.hour, t.minute)
        }.getOrNull()
    }

    private fun friendlyError(t: Throwable): String = when (t) {
        is HttpException -> t.message ?: "网络请求失败"
        is UnknownHostException -> "网络不可用，请检查连接"
        is SocketTimeoutException -> "请求超时，已保留上次数据"
        else -> t.message?.takeIf { it.isNotBlank() } ?: "加载失败，请稍后重试"
    }

    private fun ensureMcpToken(settings: AppSettings): AppSettings {
        if (settings.mcpToken.length >= 24) return settings
        return settings.copy(mcpToken = randomToken())
    }

    private fun randomToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
