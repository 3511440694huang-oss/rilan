package app.rilan.daily.schedule

import android.content.Context
import app.rilan.daily.core.EventKind
import app.rilan.daily.core.Prefs
import app.rilan.daily.core.RepeatRule
import app.rilan.daily.core.ScheduleEvent
import app.rilan.daily.core.newId
import app.rilan.daily.data.ScheduleTransfer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

private const val UNTITLED_TITLE = "未命名日程"

/** 单次落库的条目上限，与导入上限保持一致。 */
private const val MAX_EVENTS = 5_000

/** 自动备份间隔：24 小时。 */
private const val BACKUP_INTERVAL_MS = 24 * 60 * 60 * 1000L

/** 内存节流：10 分钟内不重复扫备份目录。 */
private const val BACKUP_CHECK_INTERVAL_MS = 10 * 60 * 1000L

/**
 * 日程的唯一数据入口。
 *
 * 内存里维护一份按 startDate、time 升序的快照，每次写操作同时更新 flow 并落盘；
 * 所有写操作都在同一把锁内完成，UI 与 BroadcastReceiver 并发调用不会丢更新。
 */
class ScheduleStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = Prefs(appContext)
    private val lock = Any()

    /**
     * 自动备份单独跑在一条后台线程：写日程发生在主线程，
     * 几千条日程的 JSON 序列化 + 写文件不能压在主线程上（跨 24h 那一次尤其重）。
     * 单线程也顺带保证同一秒内的两次备份不会互相覆盖。
     */
    private val backupExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "rilan-schedule-backup").apply { isDaemon = true }
    }

    /** 上次检查「今天是否已经备份过」的时间，纯粹是内存节流，不落盘。 */
    @Volatile
    private var lastBackupCheckAt = 0L

    private val _events = MutableStateFlow<List<ScheduleEvent>>(emptyList())

    /** 当前全部日程，已按 startDate、time 升序排序。 */
    val events: StateFlow<List<ScheduleEvent>> = _events.asStateFlow()

    init {
        _events.value = sortEvents(runCatching { prefs.loadSchedules() }.getOrDefault(emptyList()))
    }

    /**
     * 新增。id 为空或与现有条目撞车时重新生成，返回真正落库的那一份。
     */
    fun add(event: ScheduleEvent): ScheduleEvent = synchronized(lock) {
        val current = _events.value
        val incoming = event.id.trim()
        val id = if (incoming.isEmpty() || current.any { it.id == incoming }) newId() else incoming
        val prepared = normalize(event.copy(id = id))
        persist(current.filterNot { it.id == id } + prepared)
        prepared
    }

    /**
     * 更新。id 不存在时按新增处理，避免把一次编辑悄悄丢掉。
     */
    fun update(event: ScheduleEvent) {
        synchronized(lock) {
            val current = _events.value
            val prepared = normalize(event.copy(id = event.id.trim().ifEmpty { newId() }))
            val index = current.indexOfFirst { it.id == prepared.id }
            persist(
                if (index >= 0) current.toMutableList().also { it[index] = prepared }
                else current + prepared
            )
        }
    }

    fun delete(id: String) {
        synchronized(lock) {
            val current = _events.value
            if (current.none { it.id == id }) return
            persist(current.filterNot { it.id == id })
        }
    }

    /**
     * 切换某一天（yyyy-MM-dd）的完成状态。
     */
    fun toggleDone(id: String, date: String) {
        val day = date.trim()
        if (day.isEmpty()) return
        synchronized(lock) {
            val current = _events.value
            if (current.none { it.id == id }) return
            persist(
                current.map { event ->
                    if (event.id != id) {
                        event
                    } else {
                        val done = if (day in event.doneDates) {
                            event.doneDates.filterNot { it == day }
                        } else {
                            event.doneDates + day
                        }
                        event.copy(doneDates = done)
                    }
                }
            )
        }
    }

    /**
     * 用给定列表整体替换（恢复备份用）：先在锁内按 id 去重、normalize，再落库。
     * 空 id / 重复 id 重新生成；超过 5000 条的部分丢弃。返回真正落库的列表。
     */
    fun replaceAll(incoming: List<ScheduleEvent>): List<ScheduleEvent> = synchronized(lock) {
        val used = HashSet<String>(minOf(incoming.size, MAX_EVENTS) * 2)
        val prepared = ArrayList<ScheduleEvent>(minOf(incoming.size, MAX_EVENTS))
        for (event in incoming) {
            if (prepared.size >= MAX_EVENTS) break
            var id = event.id.trim()
            // 空 id 或撞车都要重发，否则恢复出来的两条日程会互相覆盖。
            while (id.isEmpty() || !used.add(id)) {
                id = newId()
            }
            prepared += normalize(event.copy(id = id))
        }
        persist(prepared)
        _events.value
    }

    fun get(id: String): ScheduleEvent? = _events.value.firstOrNull { it.id == id }

    fun snapshot(): List<ScheduleEvent> = _events.value

    /** 启动时补一次「今天还没备份」的检查；失败不影响日程读写。 */
    fun backupIfDue() {
        // 只取快照，序列化与写文件丢给备份线程：不占锁、不占调用方线程。
        val snapshot = _events.value
        runCatching { backupExecutor.execute { autoBackup(snapshot) } }
    }

    // ── 内部实现 ────────────────────────────────────────────────────────────

    private fun persist(list: List<ScheduleEvent>) {
        val sorted = sortEvents(list)
        _events.value = sorted
        runCatching { prefs.saveSchedules(sorted) }
        // 备份不阻塞调用方（主线程 / MCP 线程）；失败也不影响日程本身。
        val snapshot = sorted
        runCatching { backupExecutor.execute { autoBackup(snapshot) } }
    }

    /**
     * 每日自动备份：列表非空、距上一份备份不足 24 小时就不写；
     * 内存里再节流 10 分钟，避免连续编辑每次都扫备份目录。
     * 整段 runCatching —— 备份失败绝不能影响写日程本身。
     */
    private fun autoBackup(list: List<ScheduleEvent>) {
        if (list.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastBackupCheckAt < BACKUP_CHECK_INTERVAL_MS) return
        lastBackupCheckAt = now
        runCatching {
            val latestAt = ScheduleTransfer.latestBackupSavedAt(appContext)
            if (latestAt <= 0L || now - latestAt >= BACKUP_INTERVAL_MS) {
                ScheduleTransfer.saveBackup(appContext, list, now)
            }
        }
    }

    private fun normalize(event: ScheduleEvent): ScheduleEvent = event.copy(
        title = event.title.trim().ifBlank { UNTITLED_TITLE },
        repeat = normalizeRepeat(event),
    )

    /** 生日 / 纪念日业务上默认每年；用户明确选过的其它重复方式保持不变。 */
    private fun normalizeRepeat(event: ScheduleEvent): RepeatRule {
        val yearlyByDefault = event.kind == EventKind.BIRTHDAY || event.kind == EventKind.ANNIVERSARY
        return if (yearlyByDefault && event.repeat == RepeatRule.NONE) RepeatRule.YEARLY else event.repeat
    }

    /** 先按日期、再按时间（没有时间的排前面）；相同时保持原有顺序。 */
    private fun sortEvents(list: List<ScheduleEvent>): List<ScheduleEvent> =
        list.sortedWith(compareBy<ScheduleEvent>({ it.startDate }, { it.time.orEmpty() }))
}
