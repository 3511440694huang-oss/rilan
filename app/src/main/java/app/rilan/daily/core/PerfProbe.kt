package app.rilan.daily.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 轻量帧耗时探针（1.9.6 临时诊断用）。
 *
 * 为什么要它：用户反复报「信息流卡手」，但前面几轮只能靠体感和静态审计推断，
 * 无法区分「GPU 填充打满」「UI 线程重录太慢」「手指事件本身有停顿」。
 * 这里用 Choreographer 记录每帧间隔、用 Activity.dispatchTouchEvent 记录
 * ACTION_MOVE 的到达间隔，每 10 秒把一段汇总写到
 * `Download/DSH-Go/rilan-perf.log`（只含毫秒数，不含任何内容/隐私数据）。
 *
 * 采到的日志用来判断：
 * - p90 帧间隔 > 刷新周期 → 渲染/UI 线程是瓶颈；
 * - 帧间隔正常但 moveGapMax 很大 → 触摸事件本身有停顿（系统/无障碍/悬浮层）；
 * - 两者都正常但页面不动 → 手势仲裁把事件吃了。
 *
 * 探针本身开销：每帧一次时间戳相减 + 每 10 秒一次排序（≤600 个 long），
 * 可以忽略；日志文件每 10 秒约 120 字节。
 */
object PerfProbe {

    private const val TAG = "RilanPerf"
    private const val WINDOW_MS = 10_000L
    private const val MAX_FRAMES = 600
    private const val LOG_NAME = "rilan-perf.log"
    private const val LOG_DIR = "Download/DSH-Go"

    /** 当前首页页号（0 简报 / 1 天气 / 2 信息流 / 3 今天），-1 表示不在首页。 */
    @Volatile
    var page: Int = -1

    /** 本窗口内「翻页手势认领」的次数：竖向滑动被误判成翻页时它会持续增长。 */
    @Volatile
    var hijacks: Int = 0

    private val frames = ArrayDeque<Long>(MAX_FRAMES)
    private var lastFrameNanos = 0L
    private var moveCount = 0
    private var moveGapMaxMs = 0L
    private var lastMoveAtMs = 0L
    private var windowStartMs = 0L
    private var installed = false
    private var appContext: Context? = null
    private var logUri: Uri? = null
    private val dateFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val last = lastFrameNanos
            if (last != 0L) {
                val delta = frameTimeNanos - last
                // 丢帧超过 1 秒通常是从后台回来/熄屏，不计入统计。
                if (delta in 1..1_000_000_000L) {
                    if (frames.size >= MAX_FRAMES) frames.removeFirst()
                    frames.addLast(delta)
                }
            }
            lastFrameNanos = frameTimeNanos
            maybeFlush()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun install(context: Context) {
        if (installed) return
        installed = true
        appContext = context.applicationContext
        windowStartMs = SystemClock.uptimeMillis()
        Choreographer.getInstance().postFrameCallback(frameCallback)
        write("event=open ts=${dateFormat.format(Date())} sdk=${Build.VERSION.SDK_INT}")
    }

    /** 由 Activity.dispatchTouchEvent 调用：只统计 MOVE 的到达节奏。 */
    fun onTouch(event: MotionEvent) {
        if (event.actionMasked != MotionEvent.ACTION_MOVE) {
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                lastMoveAtMs = 0L
            }
            return
        }
        val now = SystemClock.uptimeMillis()
        if (lastMoveAtMs != 0L) {
            val gap = now - lastMoveAtMs
            // 超过 200ms 视为手指抬起过/系统卡顿断档，不把这段算进「连续滑动」。
            if (gap in 1..200 && gap > moveGapMaxMs) moveGapMaxMs = gap
        }
        lastMoveAtMs = now
        moveCount++
    }

    private fun maybeFlush() {
        val now = SystemClock.uptimeMillis()
        if (now - windowStartMs < WINDOW_MS) return
        val samples = frames.size
        if (samples < 30) {
            windowStartMs = now
            return
        }
        val budgetMs = frameBudgetMs()
        val sorted = frames.toLongArray().also { it.sort() }
        val p50 = sorted[sorted.size / 2] / 1_000_000.0
        val p90 = sorted[(sorted.size * 9 / 10).coerceAtMost(sorted.lastIndex)] / 1_000_000.0
        val p99 = sorted[(sorted.size * 99 / 100).coerceAtMost(sorted.lastIndex)] / 1_000_000.0
        val max = sorted.last() / 1_000_000.0
        val jank = sorted.count { it / 1_000_000.0 > budgetMs * 1.5 }
        val line = listOf(
            "ts=${dateFormat.format(Date())}",
            "page=$page",
            "n=$samples",
            "rate=${"%.0f".format(Locale.US, 1000.0 / budgetMs)}",
            "p50=${"%.1f".format(Locale.US, p50)}",
            "p90=${"%.1f".format(Locale.US, p90)}",
            "p99=${"%.1f".format(Locale.US, p99)}",
            "max=${"%.1f".format(Locale.US, max)}",
            "jank=$jank",
            "moves=$moveCount",
            "moveGapMax=$moveGapMaxMs",
            "hijack=$hijacks",
        ).joinToString(" ")
        write(line)
        // 只清窗口计数：帧样本保留最近 600 个，相当于滚动平均，不会一秒清空。
        moveCount = 0
        moveGapMaxMs = 0L
        hijacks = 0
        windowStartMs = now
    }

    private fun frameBudgetMs(): Double {
        val ctx = appContext ?: return 1000.0 / 60.0
        val rate = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ctx.display?.refreshRate ?: 60f
            } else {
                @Suppress("DEPRECATION")
                (ctx.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager)
                    .defaultDisplay.refreshRate
            }
        }.getOrDefault(60f)
        return if (rate > 1f) 1000.0 / rate else 1000.0 / 60.0
    }

    private fun write(line: String) {
        val ctx = appContext ?: return
        // Android 10 以下没有 MediaStore.Downloads / RELATIVE_PATH：退回应用外部目录，
        // 保证旧机型也不会因为诊断代码闪退。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            runCatching {
                val dir = java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "perf")
                dir.mkdirs()
                java.io.File(dir, LOG_NAME).appendText(line + "\n")
            }
            return
        }
        runCatching {
            val resolver = ctx.contentResolver
            var uri = logUri
            if (uri == null) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, LOG_NAME)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, LOG_DIR)
                }
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                logUri = uri
            }
            uri ?: return
            resolver.openOutputStream(uri, "wa")?.use { out ->
                out.write((line + "\n").toByteArray())
            }
        }.onFailure { Log.w(TAG, "write perf log failed", it) }
    }
}
