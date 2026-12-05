# 日览 1.6.0 闪退根因审计（只读静态分析）

- 审计对象：`app.rilan.daily` 1.6.0（versionCode 7，targetSdk 34，Compose BOM 2024.02.00）
- 审计方式：纯静态阅读，未构建、未改代码、未动 git
- 代码基线：**2026-11-20 00:12:27 快照**（`/storage/emulated/0/WORK/.crash-audit-snapshot`）。
  审计期间工作树正在被并发修改（00:11–00:15 改了 HomeScreen / RilanRoot / Glass / AppRepository / ExtensionsScreen，并新增 `core/CrashLog.kt`），
  下列行号对不上时，请用每条里的「锚点代码」`grep -n` 复核。
- 用户报告只有「软件会闪退」，无操作路径；因此下面按「能独立造成整屏/整进程崩溃」的证据强度排序。

---

## 结论摘要

1. 全项目几乎不用 `!!`、不做裸下标访问、持久化/网络/JSON 解析全部 `runCatching` 兜底，**「普通数据异常导致崩溃」的路径基本被堵死**；真正的风险集中在 3 处：首页信息流的 Lazy 重复 key、启动期主线程重活（ANR）、MCP `dataSync` 前台服务在 Android 14/15 的启动限制。
2. 最可能的两条：**首页信息流 `LazyColumn` 的 `key` 重复**（`IllegalArgumentException: Key ... was already used`，整页直接崩）与 **进程启动期在 `Application.onCreate` 里同步解码历史/插件 + `MainActivity` 主线程起 MCP**（ANR 被系统杀掉，用户看到的就是闪退）。
3. 新加的 `CrashLog` 只能抓 Java 未捕获异常；**如果是 ANR / OOM / native 崩溃，它会一条都记不到**——请同时收 ANR traces。

---

## 可疑点列表

### S1【高】首页信息流 LazyColumn 重复 key → 整页崩溃

- **位置**：`app/src/main/java/app/rilan/daily/ui/home/HomeScreen.kt:858`
  锚点：`key = { _, item -> "${item.id}-${item.category.name}" }`
  数据来源同一函数 `:822-825`：`if (section == null) distinctById(interleave(sections)) else distinctById(section.items)`
  （**注**：`distinctById` 是 00:11 有人刚加上的热修；1.6.0 发布版这里是 `interleave(sections).take(28)` / `section.items.take(18)`，**没有去重**，见 `:1456` 注释「同一板块里 id+分类 只保留一条：LazyColumn 的 key 重复会直接崩掉整个界面」）
- **触发条件**：同一个 LazyColumn 的 `items` 里出现两条 `id` 与 `category` 都相同的条目。现有三条路径都不保证唯一：
  1. `interleave()`（`HomeScreen.kt:1462` 起）只是把各板块拼起来，**不去重**；
  2. `ContentFetcher.merge()`（`data/ContentFetcher.kt:192-212`）只在「单次抓取、单板块」内按 id/标题/URL 去重，跨板块与跨刷新不保证；
  3. **磁盘缓存回填路径完全不去重**：`AppRepository.buildInitialHome()`（`core/AppRepository.kt:1534-1541`）→ `prefs.loadSectionsCache()` → `JsonCodec.decodeSections()`（`core/JsonCodec.kt:245-275`）逐条 `decodeItem` 后原样返回，重复板块/重复条目会一直留着。旧版本写下的 `sections.json`、或写入中途被杀留下的半成品，都会让首帧就带重复 key。
- **崩溃类型**：`java.lang.IllegalArgumentException: Key "<id>-<CATEGORY>" was already used. If you are using LazyColumn/Row please make sure you provide a unique key for each item.`（Compose 运行时抛出，`setContent` 直接崩，进程退出）
- **最小修复建议**：
  1. 保留刚加的 `distinctById`（这是对的方向），并把 key 改成不可能重复的形式：`key = { index, item -> "$index-${item.id}" }`（`:858`）；
  2. 同时在 `JsonCodec.decodeSections`（`core/JsonCodec.kt:245` 之后、构造 `NewsSection` 前）加 `.distinctBy { "${it.id}-${it.category.name}" }`，把缓存兜住；
  3. 顺手让 `interleave()` 返回前用 `LinkedHashSet` 去重（`:1462`）。
- **置信度**：中高（崩溃形态确凿；具体哪条数据触发需崩溃日志/`sections.json` 佐证）

### S2【高】启动期主线程重活 → 冷启动白屏 / ANR 被系统杀掉

- **位置**：
  - `app/src/main/java/app/rilan/daily/RilanApp.kt:16-20`（`CrashLog.install(this)` → `repo = AppRepository(this)` → `ReminderScheduler.ensureDaily` → `DailyBriefNotifier.restore`）
  - `core/AppRepository.kt:55-124` 构造体全部在主线程同步执行：
    `:67 prefs.loadRecords()`（`history.json`，最多 6000 条）、`:70 loadDigests()`、`:83 ScheduleStore` 解码、
    `:86 SourcePluginStore`（**扫目录 + 解析最多 20 个插件 JSON + 首次运行写 15 个插件文件 + README**，见 `plugins/SourcePluginStore.kt:61-64,171-210`）、
    `:1534-1541 buildInitialHome()`（再读 `sections.json` + 天气缓存 + 2 个 AI 缓存）、`:119-125` 的 `init` 又把 settings 解码一次
  - `MainActivity.kt:26`：`(application as RilanApp).repo.ensureMcpRunningIfEnabled()` 在主线程，会走到 `RilanMcpServer.start()` 的 `ServerSocket.bind()`（`mcp/RilanMcpServer.kt:68-79`），以及 `ContextCompat.startForegroundService`（`core/AppRepository.kt:994` → `mcp/McpService.kt:113-116`）
- **触发条件**：冷启动（桌面图标 / 通知点按 / 开机广播后首次拉起）时 `/data` 慢、历史记录多、插件多、机型弱；`Application.onCreate` 里同步做 I/O 越多越容易超时。
- **崩溃类型**：`ANR in app.rilan.daily`（Input dispatching timed out / executing service）→ 系统杀进程，用户感知为「点开就闪退 / 白屏后退出」；不是 Java 异常，**CrashLog 抓不到**。次生问题：主线程 `ServerSocket.bind` 在部分 ROM 上抛 `NetworkOnMainThreadException`，被 `RilanMcpServer.start()` 的 `catch (Throwable)` 吞掉，表现为「MCP 开关是开的但状态一直是已停止」。
- **最小修复建议**：
  1. `RilanApp.onCreate` 只留 `CrashLog.install`，把 `ReminderScheduler.ensureDaily` / `DailyBriefNotifier.restore` 挪到 `Application` 里 `CoroutineScope(SupervisorJob()+Dispatchers.IO).launch`；
  2. `AppRepository` 的 `_records/_digests` 初始值改成 `emptyList()/emptyMap()`，在 `bootstrap()` 的 `scope.launch` 里读盘后 `_records.value = ...`（`:67`, `:70`）；
  3. `SourcePluginStore` 的 `init { ensureSeeded(); reload() }`（`plugins/SourcePluginStore.kt:61-64`）改成 `fun warmUp()` 由 `scope.launch` 调用；
  4. `MainActivity.kt:26` 挪进 `lifecycleScope.launch(Dispatchers.IO) { ... }` 或 `repo.bootstrap()` 内部。
- **置信度**：中（需 `logcat -b events | grep am_anr` 或 `/data/anr/traces*` 确认）

### S3【中高】MCP `dataSync` 前台服务在 Android 14/15 后台启动 → 服务内抛异常未捕获

- **位置**：`app/src/main/java/app/rilan/daily/mcp/McpService.kt:34-50`
  锚点：`:42 startForeground(NOTIFICATION_ID, buildNotification())` —— **裸调用，没有 try/catch**；
  `:34` 的 `onStartCommand` 里也没有对 `startForeground` 失败的兜底。
  拉起路径：`schedule/BootReceiver.kt:46-52`（`BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` → `ensureMcpRunningIfEnabled()`）、
  `ui/RilanRoot.kt` 的 `DisposableEffect` `ON_RESUME` → `ensureMcpRunningIfEnabled()`、`MainActivity.kt:26`。
  `AppRepository.kt:958-963, 989-996` 只把 **`McpService.start()` 的调用**包了 `runCatching`，**管不到服务内部**。
- **触发条件**：开关「MCP」与「开机自启动」都开着时，开机/更新后从后台拉起 `dataSync` 类型 FGS；或某些 ROM 在 App 刚退到后台时 `ON_RESUME` 竞态触发。Android 14 起后台启动 FGS 受限（`ForegroundServiceStartNotAllowedException`），Android 15 起进一步限制 `BOOT_COMPLETED` 接收器拉起 `dataSync`（该条按 targetSdk 35 生效，本项目 34，但部分 ROM 提前执行）。
- **崩溃类型**：`android.app.ForegroundServiceStartNotAllowedException`（RuntimeException）或 `java.lang.SecurityException`，抛在服务主线程 `onStartCommand` → 未捕获 → 进程崩。清单已声明 `foregroundServiceType="dataSync"` 与 `FOREGROUND_SERVICE_DATA_SYNC`，所以**不是** `MissingForegroundServiceTypeException`。
- **最小修复建议**：
  1. `McpService.kt:42` 改为：
     ```kotlin
     val ok = runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }.isSuccess
     if (!ok) { stopSelf(); return START_NOT_STICKY }
     ```
     （`buildNotification()` 里的 `PendingIntent` 一般不会抛，一起包住更稳）
  2. `BootReceiver.restoreMcpServiceIfAutoStart()`（`schedule/BootReceiver.kt:46`）不要直接起 FGS，改成只发一条「点开恢复 MCP」的普通通知，由用户点开 App 后再起（Activity 前台时不受后台限制）；
  3. `AppRepository.ensureMcpRunningIfEnabled()`（`core/AppRepository.kt:989`）开头加一道「前台才允许起服务」的闸：
     在 `AppRepository` 里加 `@Volatile var foreground = false`，由 `MainActivity.onResume/onPause`（或 `ui/RilanRoot.kt:223-233` 现有的 `DisposableEffect`）维护，然后 `if (!foreground && !<刚刚从通知/Activity 启动>) return`。
     **注意不要用 `ProcessLifecycleOwner`**：`app/build.gradle.kts:71-72` 只有 `lifecycle-runtime-compose` / `lifecycle-viewmodel-compose`，没有 `androidx.lifecycle:lifecycle-process`，用了会缺依赖。
- **置信度**：中（逻辑链清晰；需要真机 `logcat` 里出现 `ForegroundServiceStartNotAllowedException` 才能确认用户遇到的就是这条）

### S4【中】壁纸大图解码的内存峰值（1.6.0 已部分修，注意别再退回去）

- **位置**：
  - 1.6.0 发布版：`ui/components/Glass.kt` 的 `photoBitmap()`/`frostedBitmap()`/`boxBlur()`（旧版 `:795-883`）+ `GlassCard` 里的折射 `Canvas`（旧版 `:293-312`，每张卡每帧 `drawImage` 一张全屏图）
  - 当前基线：`ui/components/Glass.kt:728-748` `photoBitmap(path, targetEdge)` 已改成按屏幕长边算 `inSampleSize`（`:737-739`），且折射层与 `frostedBitmap` 已删除 —— **这个改法是对的，建议保留**
- **触发条件**：必应返回大图（>2200px）、低 RAM 机型、`Crossfade` 换图瞬间新旧两张同时存活（`:114`）；旧版还会额外持有一张 `getPixels` + 两次 `boxBlur` + `createBitmap` 的中间副本。
- **崩溃类型**：`java.lang.OutOfMemoryError`（在 `LaunchedEffect` 的 `runCatching` 内会被吞、表现为背景变黑；**若发生在 RenderThread/GPU 上传或绘制阶段则进程直接死**，日志里是 `OutOfMemoryError` 或 native `Failed to allocate`）。
- **最小修复建议**：保持现在的 `targetEdge` 采样（最长边 ≤ 屏幕长边 ×1.25），`Crossfade` 换成直接切换或 `fadeIn/fadeOut`（不保留两份 bitmap）；如需毛玻璃，用 `RenderEffect`（API 31+）而不是再解一张图。
- **置信度**：中低（旧版风险确凿；是否命中用户机型需看 logcat/内存曲线）

### S5【中】扩展页「MCP 服务」卡每秒写一次 state，收起也照跑

- **位置**：`ui/extensions/ExtensionsScreen.kt:758-763`
  锚点：`LaunchedEffect(state.running, state.startedAt) { if (...) return@LaunchedEffect; while (true) { now = System.currentTimeMillis(); delay(1_000L) } }`
- **触发条件**：MCP 处于运行状态时进过扩展页（`expanded` 收起也不影响这个 `LaunchedEffect` 的位置——它在外层）。
- **崩溃类型**：本身不抛异常；每秒一次整卡重组（含 `formatUptime`、`GlassCard` 的 Canvas），在低端机上会让滚动掉帧；与 S2/S4 叠加时有 ANR 风险。
- **最小修复建议**：把循环移进 `AnimatedVisibility(visible = expanded)` 内部，或改成
  `val now by produceState(System.currentTimeMillis(), state.running) { while (isActive) { value = System.currentTimeMillis(); delay(1000) } }`，
  并且只在 `expanded && state.running` 时启动；`delay` 期间用 `isActive` 而不是 `while (true)`。
- **置信度**：高（代码确凿，后果是性能而非崩溃）

### S6【中】`getOffsetFractionForPage` 用异常兜底（历史崩溃的化石）

- **位置**：`ui/home/HomeScreen.kt:205`
  锚点：`val distance = runCatching { pager.getOffsetFractionForPage(page).absoluteValue }.getOrDefault(0f)`
- **触发条件**：`graphicsLayer` 绘制阶段读 pager 偏移，页码与 pager 快照不同步时（翻页收敛中、`pageCount` 变化、配置变更后首帧）会抛 `IllegalArgumentException` / `IndexOutOfBoundsException`。这段 `runCatching` 说明**历史上这里确实崩过**（否则不会加）。
- **崩溃类型**：现在被兜住 → 不崩，但每帧构造一次异常对象，翻页时卡顿明显；一旦有人把 `runCatching` 删掉，就会变成每翻一页崩一次。
- **最小修复建议**：改用公开且非异常的 API：`pager.currentPageOffsetFraction.absoluteValue`（配合 `page == pager.currentPage` 判断），或 `snapshotFlow { pager.currentPage }` 驱动 `animateFloatAsState`；不要用异常做控制流。
- **置信度**：中

### S7【低】`BootReceiver` 里 `DailyBriefNotifier.restore` 在 runCatching 之外

- **位置**：`schedule/BootReceiver.kt:31`（上一条 `:25-28` 的 `runCatching` 没覆盖它）
- **触发条件**：`restore()` 内部自己整段 `runCatching`（`schedule/DailyBriefNotifier.kt:96-106`），所以目前实际安全；属于「以后改 restore 忘了兜」的隐患。
- **崩溃类型**：（潜在）`SecurityException`（AlarmManager）/ `IllegalStateException`
- **最小修复建议**：把 `:31` 挪进 `:25` 的 `runCatching { }` 里。
- **置信度**：低（当前不会崩）

### S8【低】扩展页每日通知开关用了闭包里捕获的旧 `settings`

- **位置**：`ui/extensions/ExtensionsScreen.kt:1260-1268`
  锚点：`onDailyEnabledChange = { enabled -> save?.invoke(settings.copy(dailyNoticeEnabled = enabled)) }`、`onMinuteOfDayChange = { minute -> save?.invoke(settings.copy(dailyNoticeMinuteOfDay = minute)) }`
- **触发条件**：连续快速点「+15 分」两次（两次点击之间没有重组）→ 第二次用旧 `settings` 覆盖第一次，时间少加 15 分钟。
- **崩溃类型**：无（数据被覆盖，不是崩溃）
- **最小修复建议**：`onMinuteOfDayChange = { minute -> save?.invoke(settings.copy(dailyNoticeMinuteOfDay = minute)) }` 改为基于仓库最新值（例如 VM 里提供 `updateSettings { it.copy(...) }` 的增量接口），或在回调里读 `repo.settings.value`。
- **置信度**：中

### S9【低】落盘无 fsync、失败静默（数据损坏 → 不崩但会「看起来丢了」）

- **位置**：`core/Prefs.kt:104-111`（`tmp.writeText` → `file.delete()` → `tmp.renameTo(file)`，失败静默，无 `fsync`）
- **触发条件**：恰好在写入时被系统杀 / 断电 → `history.json`、`sections.json` 可能为空或半截。
- **崩溃类型**：不会崩（`JsonCodec.decode*` 全部 `getOrElse { empty }`，见 `core/JsonCodec.kt:211,245,277` 等），表现为历史/信息流突然清空。**注意**：这正是 S1 的「重复/脏缓存」来源之一。
- **最小修复建议**：写完后 `FileOutputStream.fd.sync()`；`renameTo` 失败时保留旧文件并记一条 `Log.w`。
- **置信度**：中（机制确凿，是否发生需看文件）

### S10【低】新增 `CrashLog` 的兜底不完整

- **位置**：`core/CrashLog.kt:24-33`（`Thread.setDefaultUncaughtExceptionHandler`）
- **触发条件**：如果 `Thread.getDefaultUncaughtExceptionHandler()` 原本为 `null`（单元测试/部分 ROM），`previous?.uncaughtException(...)` 什么都不做，进程不会按预期退出，可能卡在坏状态；另外 ANR / OOM(native) / native crash 完全抓不到。
- **崩溃类型**：无（是诊断工具的缺口）
- **最小修复建议**：`if (previous != null) previous.uncaughtException(thread, error) else { Log.e(...); Process.killProcess(Process.myPid()) }`；并在「扩展→更多」里加一条「上报 ANR 指引」（抓 `/data/anr/traces` 需要 root/Shizuku，可引导用户导出诊断包）。
- **置信度**：高（代码可读）

---

## 需要真机日志才能确认的项

1. **是不是 ANR 而不是异常**：`adb logcat -b events | grep -E "am_anr|am_kill"`，或 `adb shell dumpsys dropbox --print data_app_anr`。若命中，S2/S5 优先级高于 S1。
2. **服务限制**：`adb logcat | grep -E "ForegroundServiceStartNotAllowed|FGS|BackgroundService"`（S3）。
3. **内存**：`adb logcat | grep -iE "OutOfMemory|lowmemorykiller|Failed to allocate"`，以及 `dumpsys meminfo app.rilan.daily` 峰值（S4）。
4. **崩溃堆栈本身**：`adb logcat -b crash`；或用新加的 `CrashLog`（`filesDir/last-crash.txt`）——但只能覆盖 Java 异常。
5. **native 崩溃**：`adb logcat | grep -E "SIGSEGV|libhwui|libskia|DEBUG"` + `tombstone`（S4 的绘制阶段 OOM 会走这里）。
6. **用户侧复现路径**：确认是否「只在打开通知进入」「只在开机后第一次打开」「只在某台设备」——这直接区分 S1（任何一次首帧）与 S2/S3（后台/开机路径）。

---

## 已排查、基本可排除的项（附理由，避免重复劳动）

| 项 | 结论 |
| --- | --- |
| 线程/协程未捕获 | `AppRepository` 所有 `scope.launch` 均 `try/catch (cancel 重新抛)`；`McpService`/mcp 服务线程 `catch (Throwable)` + `VirtualMachineError` 重抛；三个 `BroadcastReceiver` 全部 `runCatching`（`BootReceiver.kt:25-28,48-51`、`DailyBriefReceiver.kt:25-29`、`ReminderReceiver.kt:19-20`） |
| MCP server 线程崩溃 | `RilanMcpServer` 每个 accept/worker 循环都 `catch (Throwable)`，`RejectedExecutionException` 也被 `:174-179` 兜住；每连接线程 + 16 上限 |
| Android 14 FGS 类型 | 清单已声明 `foregroundServiceType="dataSync"`（`AndroidManifest.xml:42`）与 `FOREGROUND_SERVICE_DATA_SYNC`（`:14`），不会 `MissingForegroundServiceTypeException` |
| 通知权限 | `NotificationHelper.canPost`、`DailyBriefNotifier.canPost` 都在 `notify` 前检查（API 33+），无权限静默返回 → 不崩 |
| 精确闹钟 | 全部用 `setInexactRepeating`，未申请 `SCHEDULE_EXACT_ALARM` → 不崩 |
| FileProvider / 导出 | authority 用 `${applicationId}.fileprovider`，`res/xml/file_paths.xml` 的 `cache-path path="exports/"` 与 `RecordExporter.writeCacheFile` 的 `cacheDir/exports` 一致；分享外层还有 `try/catch`（`ReviewScreen.ExportSheet.startShare`） |
| MediaStore 导出 | 走 `MediaStore.Downloads` + `IS_PENDING`，失败 `runCatching` → `ExportOutcome.Failed` |
| 数据解析 | `RssParser`/`PluginFetcher`/`WeatherClient`/`DeepSeekClient`/`JsonCodec` 全部 `runCatching` 或 `try/catch`，错误只变中文文案 |
| Compose 状态越界 | `CalendarCard` 固定 42 格 `days[row*7+column]` 最大 41 合法；`VolumeChart` 有 `buckets.size >= 2` 守卫（`ReviewScreen:506`），`ReviewScreen:677/683` 的 `buckets.first()/last()` 因此不会空；`WEEK_LABELS[x-1]` 的下标来自 `dayOfWeek.value`（1..7）→ 0..6 合法，另一处 `weekdayLabel` 还有 `coerceIn` |
| `rememberSaveable` 类型 | 只存 String/Boolean/enum（enum 是 Serializable，Bundle 可放）→ 不会在 onSaveInstanceState 抛 |
| 通知点按冷启动 | 所有 `PendingIntent` 都带 `FLAG_IMMUTABLE`，`MainActivity` 是 `singleTask`，Intent 复用无异常 |
| 无 `!!`、无裸下标 | 全项目 `grep '!!'` 0 处；`first()/last()/single()` 只在有守卫处出现 |

---

## 工作树风险提示（给 Lead，不是 App 崩溃）

1. **`pager.settledPage`（`ui/home/HomeScreen.kt:160`）疑似编译不过**：`PagerState.settledPage` 是 Compose Foundation **1.7.0** 才加的 API，本项目 `compose-bom:2024.02.00` = foundation 1.6.1。若不是我记错，`./gradlew` 会报 `Unresolved reference: settledPage`。替代：`snapshotFlow { pager.currentPage }.collect { if (it == 2) onOpenFeed() }` 或 `LaunchedEffect(pager.currentPage)`。
2. 审计期间该目录被并发改写（00:11–00:15），`HomeScreen.kt`/`RilanRoot.kt`/`Glass.kt` 的 md5 一直在变（新增 `core/CrashLog.kt`、`AppRepository.onTick()`、`HomeScreen.distinctById/onOpenFeed`）。本文件的**行号取自 00:12:27 快照**，引用前请用锚点代码复核。
3. 如果这次改动目标包含「修闪退」，建议顺序：S1（一行去重 + key 加 index）→ S2（启动异步化）→ S3（`startForeground` 加兜底），其余为性能/健壮性。
