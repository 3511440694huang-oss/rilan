package app.rilan.daily.data

import android.content.Context
import android.net.Uri
import app.rilan.daily.core.EventKind
import app.rilan.daily.core.JsonCodec
import app.rilan.daily.core.Priority
import app.rilan.daily.core.RepeatRule
import app.rilan.daily.core.ScheduleEvent
import app.rilan.daily.core.newId
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 最近一次自动 / 手动备份的元信息；[exists] 为 false 表示还没有备份。 */
data class ScheduleBackupInfo(
    val fileName: String = "",
    val savedAt: Long = 0L,
    val count: Int = 0,
) {
    val exists: Boolean get() = fileName.isNotBlank()
}

/** 一次导入（合并或恢复覆盖）的结果；界面只负责提示，不需要了解存储细节。 */
sealed interface ScheduleImportResult {
    data class Success(
        val added: Int,
        val updated: Int,
        val replaced: Int = 0,
        val skipped: Int = 0,
        val warnings: List<String> = emptyList(),
    ) : ScheduleImportResult

    data class Failure(val message: String) : ScheduleImportResult
}

/** 一份落盘备份：文件本身 + 备份时间 + 条目数。 */
data class BackupEntry(val file: File, val savedAt: Long, val count: Int)

/**
 * 日程 / 生日 / 纪念日 / 倒计时 / 备忘的导出、导入与本地备份。
 *
 * 导出 envelope 里的 `events` 与 [JsonCodec.encodeSchedules] 的字段逐一对齐（同一份数组），
 * 所以旧版本写下的裸数组、手工改过的 JSON 都能直接导入。
 * 所有涉及文件与解析的公开方法都不抛异常：失败统一返回 Failure / null / 空串，由界面提示。
 */
object ScheduleTransfer {

    private const val APP_ID = "rilan"
    private const val TYPE_SCHEDULE = "schedule"
    private const val SCHEMA = 1

    /** 单文件条目上限，防止手工拼出来的巨型文件把内存撑爆。 */
    private const val MAX_EVENTS = 5_000

    /** SAF 读取上限：5 MB。 */
    private const val MAX_READ_BYTES = 5 * 1024 * 1024

    private const val BACKUP_DIR_NAME = "schedule-backups"
    private const val BACKUP_PREFIX = "schedules-"
    private const val BACKUP_SUFFIX = ".json"
    private const val KEEP_BACKUPS = 20

    private const val UNTITLED_TITLE = "未命名日程"

    /** 备份文件名里的时间戳，形如 schedules-20261207-233000.json。 */
    private val STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    private val STAMP_NAME: Regex = Regex("^schedules-(\\d{8})-(\\d{6})\\.json$")

    /** 只认 H:mm / HH:mm；用来拒绝「8 点半」「25:00」这类手写值。 */
    private val TIME_PATTERN: Regex = Regex("^([0-9]|[01][0-9]|2[0-3]):([0-5][0-9])$")

    // ── 导出 ────────────────────────────────────────────────────────────────

    /**
     * 生成导出文本（envelope + 2 空格缩进，便于用户直接看/改）。
     * 序列化失败时返回空串，调用方按「导出失败」处理。
     */
    fun buildExport(events: List<ScheduleEvent>, now: Long = System.currentTimeMillis()): String {
        val array = runCatching { JSONArray(JsonCodec.encodeSchedules(events)) }
            .getOrElse { JSONArray() }
        return runCatching {
            JSONObject().apply {
                put("app", APP_ID)
                put("type", TYPE_SCHEDULE)
                put("schema", SCHEMA)
                put("exportedAt", now)
                put("count", array.length())
                put("events", array)
            }.toString(2)
        }.getOrElse { "" }
    }

    // ── 导入 ────────────────────────────────────────────────────────────────

    /** 解析结果：成功给出可用日程与告警，失败给出给用户看的一句话。 */
    sealed interface ParseResult {
        data class Success(
            val events: List<ScheduleEvent>,
            val skipped: Int,
            val warnings: List<String>,
        ) : ParseResult

        data class Failure(val message: String) : ParseResult
    }

    /**
     * 解析导出文本。同时接受 envelope 与裸 `[...]` 数组；
     * 单条 startDate 解析不了就跳过并计入 skipped，整体不是 JSON 才 Failure。
     */
    fun parse(raw: String): ParseResult {
        val text = raw.trim().removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return ParseResult.Failure("文件是空的")
        return runCatching {
            val warnings = mutableListOf<String>()
            val array: JSONArray = when (text.first()) {
                '[' -> JSONArray(text)
                '{' -> {
                    val root = JSONObject(text)
                    val type = plain(root, "type")
                    if (type.isNotEmpty() && type != TYPE_SCHEDULE) {
                        return@runCatching ParseResult.Failure("这不是日览的日程文件（type=$type）")
                    }
                    val app = plain(root, "app")
                    if (app.isNotEmpty() && app != APP_ID) warnings += "文件标记为 $app，已按日程格式解析"
                    if (root.optInt("schema", SCHEMA) > SCHEMA) {
                        warnings += "文件来自更新版本，可能有不认识的字段"
                    }
                    root.optJSONArray("events")
                        ?: return@runCatching ParseResult.Failure("文件里没有 events 列表")
                }
                else -> return@runCatching ParseResult.Failure("不是有效的 JSON 文件")
            }
            if (array.length() > MAX_EVENTS) {
                return@runCatching ParseResult.Failure("日程超过 $MAX_EVENTS 条，已拒绝导入")
            }
            decode(array, warnings)
        }.getOrElse { ParseResult.Failure("文件不是有效的 JSON（${it.message ?: "解析失败"}）") }
    }

    private fun decode(array: JSONArray, warnings: MutableList<String>): ParseResult {
        val events = mutableListOf<ScheduleEvent>()
        val usedIds = HashSet<String>()
        var skipped = 0
        var regenerated = 0
        var badTime = 0
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i)
            if (o == null) {
                skipped++
                continue
            }
            val startDate = plain(o, "startDate")
            if (startDate.isEmpty() || runCatching { LocalDate.parse(startDate) }.isFailure) {
                skipped++
                continue
            }
            val rawId = plain(o, "id")
            val id = if (rawId.isEmpty() || !usedIds.add(rawId)) {
                // id 缺失或文件内重复：重新生成，避免两条日程互相覆盖。
                regenerated++
                newId().also { usedIds.add(it) }
            } else {
                rawId
            }
            val rawTime = plain(o, "time")
            val time = normalizeTime(rawTime)
            if (rawTime.isNotEmpty() && time == null) badTime++
            events += ScheduleEvent(
                id = id,
                title = plain(o, "title").ifEmpty { UNTITLED_TITLE },
                notes = plain(o, "notes"),
                startDate = startDate,
                time = time,
                priority = Priority.parse(plain(o, "priority")),
                kind = EventKind.parse(plain(o, "kind")),
                repeat = RepeatRule.parse(plain(o, "repeat")),
                doneDates = decodeDoneDates(o),
                createdAt = o.optLong("createdAt", 0L).takeIf { it > 0L } ?: System.currentTimeMillis(),
            )
        }
        if (regenerated > 0) warnings += "有 $regenerated 条日程 id 缺失或重复，已重新生成"
        if (badTime > 0) warnings += "有 $badTime 条时间格式不对，已按全天处理"
        if (skipped > 0) warnings += "跳过 $skipped 条无法识别的日程"
        return ParseResult.Success(events, skipped, warnings.distinct())
    }

    /** doneDates 里只保留能解析的日期，坏值直接丢掉（不影响其它字段）。 */
    private fun decodeDoneDates(o: JSONObject): List<String> {
        val array = o.optJSONArray("doneDates") ?: return emptyList()
        val days = LinkedHashSet<String>()
        for (i in 0 until array.length()) {
            val day = array.optString(i).trim()
            if (day.isEmpty() || day == "null") continue
            if (runCatching { LocalDate.parse(day) }.isFailure) continue
            days.add(day)
        }
        return days.toList()
    }

    /** "8:30" / "08:30" 统一成 "HH:mm"；其它一律 null（按全天处理）。 */
    private fun normalizeTime(raw: String): String? {
        if (raw.isEmpty()) return null
        val match = TIME_PATTERN.matchEntire(raw) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        return "%02d:%02d".format(hour, minute)
    }

    // ── 合并 ────────────────────────────────────────────────────────────────

    /** 合并结果：不删除 existing 里的任何条目。 */
    data class MergeOutcome(
        val events: List<ScheduleEvent>,
        val added: Int,
        val updated: Int,
        val skipped: Int,
    )

    /**
     * 同 id 视为更新（imported 的字段覆盖 existing，doneDates 取并集），
     * 新 id 追加到末尾。
     */
    fun merge(existing: List<ScheduleEvent>, imported: List<ScheduleEvent>): MergeOutcome {
        val merged = LinkedHashMap<String, ScheduleEvent>()
        existing.forEach { event ->
            val id = event.id.trim()
            if (id.isEmpty()) {
                // 旧数据里万一有空 id，也补一个，不能因为合并把条目弄丢。
                val fresh = newId()
                merged[fresh] = event.copy(id = fresh)
            } else {
                merged[id] = event
            }
        }
        var added = 0
        var updated = 0
        var skipped = 0
        imported.forEach { event ->
            val id = event.id.trim()
            if (id.isEmpty()) {
                skipped++
                return@forEach
            }
            val old = merged[id]
            if (old == null) {
                merged[id] = event
                added++
            } else {
                // 完成记录取并集：导入不该把本机已经打过勾的日子抹掉。
                val done = (old.doneDates + event.doneDates)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .sorted()
                merged[id] = event.copy(doneDates = done)
                updated++
            }
        }
        return MergeOutcome(merged.values.toList(), added, updated, skipped)
    }

    // ── 本地备份 ────────────────────────────────────────────────────────────

    /**
     * 写一份备份到 `filesDir/schedule-backups/`：先写 `.tmp` 再 rename，写后按 20 份裁剪。
     * 空列表不备份；任何一步失败都返回 null。
     */
    fun saveBackup(
        context: Context,
        events: List<ScheduleEvent>,
        now: Long = System.currentTimeMillis(),
    ): BackupEntry? {
        if (events.isEmpty()) return null
        val text = buildExport(events, now)
        if (text.isBlank()) return null
        return runCatching {
            val dir = backupDir(context)
            if (!dir.exists() && !dir.mkdirs()) return@runCatching null
            val file = File(dir, BACKUP_PREFIX + stampOf(now) + BACKUP_SUFFIX)
            val tmp = File(dir, file.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            val removed = if (file.exists()) file.delete() else true
            if (!removed || !tmp.renameTo(file)) {
                // rename 在个别 ROM 上会失败，退回直接写，至少别把这次备份丢掉。
                file.writeText(text, Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
            prune(context, KEEP_BACKUPS)
            BackupEntry(file = file, savedAt = now, count = events.size)
        }.getOrNull()
    }

    /** 最近一份备份；目录不存在或没有备份时返回 null。 */
    fun latestBackup(context: Context): BackupEntry? {
        val file = backupFiles(context).firstOrNull() ?: return null
        return BackupEntry(
            file = file,
            savedAt = savedAtOf(file),
            count = envelopeCount(file.readTextOrEmpty()) ?: 0,
        )
    }

    /**
     * 只从文件名读最近备份时间，不解析正文。
     *
     * 给 [ScheduleStore] 写日程后的「今天是否已经备份过」检查用：列表可能有几千条，
     * 每次写日程都整读一份最新备份会在主线程多几毫秒 IO。
     */
    fun latestBackupSavedAt(context: Context): Long =
        backupFiles(context).firstOrNull()?.let { savedAtOf(it) } ?: 0L

    /** 设置页展示用；文件损坏 / 不存在都返回空信息（不抛）。 */
    fun backupInfo(context: Context): ScheduleBackupInfo = runCatching {
        val latest = latestBackup(context) ?: return@runCatching ScheduleBackupInfo()
        val count = envelopeCount(latest.file.readTextOrEmpty())
            ?: return@runCatching ScheduleBackupInfo()
        ScheduleBackupInfo(fileName = latest.file.name, savedAt = latest.savedAt, count = count)
    }.getOrDefault(ScheduleBackupInfo())

    /** 完整读出一份备份的文本；读失败返回空串。 */
    fun readBackupText(entry: BackupEntry): String = entry.file.readTextOrEmpty()

    /** 只保留最近 [keep] 份（至少留 1 份）。 */
    fun prune(context: Context, keep: Int = KEEP_BACKUPS) {
        runCatching {
            val limit = keep.coerceAtLeast(1)
            backupFiles(context).drop(limit).forEach { file ->
                runCatching { file.delete() }
            }
        }
    }

    // ── SAF ─────────────────────────────────────────────────────────────────

    /** 写入用户通过「导出」选中的位置；不会抛异常。 */
    fun writeToUri(context: Context, uri: Uri, text: String): Result<Unit> = runCatching {
        val out = context.contentResolver.openOutputStream(uri, "wt")
            ?: throw IOException("无法打开所选位置")
        out.use { stream ->
            stream.write(text.toByteArray(Charsets.UTF_8))
            stream.flush()
        }
    }

    /** 读取用户通过「导入」选中的文件，上限 5 MB；不会抛异常。 */
    fun readFromUri(context: Context, uri: Uri): Result<String> = runCatching {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("无法读取所选文件")
        input.use { stream ->
            String(readLimited(stream, MAX_READ_BYTES), Charsets.UTF_8)
        }
    }

    private fun readLimited(stream: InputStream, limit: Int): ByteArray {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        while (true) {
            val read = stream.read(chunk)
            if (read < 0) break
            if (buffer.size() + read > limit) throw IOException("文件超过 5 MB")
            buffer.write(chunk, 0, read)
        }
        return buffer.toByteArray()
    }

    // ── 内部实现 ────────────────────────────────────────────────────────────

    private fun backupDir(context: Context): File =
        File(context.applicationContext.filesDir, BACKUP_DIR_NAME)

    private fun backupFiles(context: Context): List<File> = runCatching {
        backupDir(context).listFiles()
            ?.filter { it.isFile && it.name.startsWith(BACKUP_PREFIX) && it.name.endsWith(BACKUP_SUFFIX) }
            ?.sortedWith(compareByDescending<File> { savedAtOf(it) }.thenByDescending { it.name })
            .orEmpty()
    }.getOrDefault(emptyList())

    /** 文件名里的时间戳优先（导出时间），解析不了退回文件修改时间。 */
    private fun savedAtOf(file: File): Long {
        val match = STAMP_NAME.matchEntire(file.name) ?: return file.lastModified()
        val text = "${match.groupValues[1]}-${match.groupValues[2]}"
        return runCatching {
            LocalDateTime.parse(text, STAMP_FORMAT)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        }.getOrDefault(file.lastModified())
    }

    private fun stampOf(now: Long): String =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault()).format(STAMP_FORMAT)

    /** envelope 的 count 优先，其次按 events 数组长度；两者都没有返回 null（视为坏文件）。 */
    private fun envelopeCount(text: String): Int? {
        val body = text.trim().removePrefix("\uFEFF").trim()
        if (body.isEmpty()) return null
        return runCatching {
            when (body.first()) {
                '{' -> {
                    val root = JSONObject(body)
                    val declared = root.optInt("count", -1)
                    if (declared >= 0) declared else root.optJSONArray("events")?.length()
                }
                '[' -> JSONArray(body).length()
                else -> null
            }
        }.getOrNull()
    }

    private fun File.readTextOrEmpty(): String =
        runCatching { if (exists()) readText(Charsets.UTF_8) else "" }.getOrDefault("")

    /**
     * 取字符串字段：统一 trim，并把 Android org.json 对 JSON null 返回的 "null"
     * 当成空串（与 JsonCodec 的处理一致）。
     */
    private fun plain(o: JSONObject, key: String): String =
        o.optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }.orEmpty()
}
