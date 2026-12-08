@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.rilan.daily.ui.components

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

// ─────────────────────────────────────────────────────────────────────────────
// 竖向优先的横向 Pager
// ─────────────────────────────────────────────────────────────────────────────

/** 只持有吸附动画的 Job：普通对象，不进 Snapshot，写入不触发重组。 */
private class SettleJobRef(var job: Job? = null)

/**
 * 拖拽期间的 UserInput 滚动会话。
 *
 * 位移通过 [channel] 逐个交给 [job] 里的 `scroll(MutatePriority.UserInput)`：
 * 只有真的在 scroll 会话里，`isScrollInProgress` 才为 true，
 * 也才能抢占取消 PageRail 正在跑的程序化翻页（Default 优先级）。
 * 同样是普通对象，手势里频繁读写不触发重组。
 */
private class DragSessionRef(var channel: Channel<Float>? = null, var job: Job? = null)

/** 单指行进的轴线：还没到阈值（None）、明显横向（归 Pager）、其余一律竖向。 */
internal enum class PagerAxis { None, Horizontal, Vertical }

/**
 * 横向要多走 2 倍 slop 才有资格翻页：给竖向列表留出先手。
 * 1.5 倍不够——慢速小幅滑动时，手指的横向漂移会先于竖向 slop 凑够 1.5 倍，
 * 列表还没开始滚就被判成翻页，表现就是「快滑没事、慢慢滑却滑不动」。
 */
private const val HORIZONTAL_SLOP_FACTOR = 2.0f

/** 横向位移必须明显占优才判翻页，斜 45° 一律留给列表。 */
private const val HORIZONTAL_BIAS = 2.0f

/** 横向还要比竖向多走 1.5 倍 slop 的领先量，慢滑的斜向漂移才不会抢走列表。 */
private const val HORIZONTAL_LEAD_FACTOR = 1.5f

/** 判定为一次 fling 的横向速度阈值（px/s）。 */
private const val FLING_THRESHOLD = 700f

/**
 * 收尾 spring：拖拽翻页抬手后的正常吸附。
 */
private val PageSettleSpec: AnimationSpec<Float> =
    spring(stiffness = 360f, dampingRatio = 0.86f)

/**
 * 短距离收尾 spring：多指按下、把翻页交还给列表、以及被打断的吸附都只走很短的距离，
 * 用更硬、回弹更小的 spring 收回去，减少「被吸一下再弹回」的感觉。
 *
 * 不加 visibilityThreshold：`animateScrollToPage` 的动画量是像素偏移，
 * 提前结束会留下不到 1px 的缝隙，`settledPage` 可能迟迟不更新，反而更容易看出不对。
 */
private val QuickSettleSpec: AnimationSpec<Float> =
    spring(stiffness = 520f, dampingRatio = 0.9f)

/** 收尾吸附用哪档 spring：quick 只用于「不是一次完整翻页」的收回。 */
private fun settleSpec(quick: Boolean): AnimationSpec<Float> =
    if (quick) QuickSettleSpec else PageSettleSpec

/**
 * 手势仲裁：这段单指拖动到底归竖向列表，还是归左右翻页。
 *
 * 规则（顺序不能换）：
 * 1) 横向先够格才判翻页：横向至少走 [horizontalSlop]（默认 2 × 竖向 slop），
 *    横向超过竖向 [horizontalBias] 倍（默认 2 倍），并且横向比竖向多出
 *    至少 [horizontalLead]（默认 1.5 × 竖向 slop）的领先量。
 *    三个条件同时满足才算「用户想翻页」；
 * 2) 横向不够格，再看竖向：竖向到了 [verticalSlop] 就整段放弃，留给上下滑列表；
 * 3) 两个门槛都没到就返回 [PagerAxis.None]，继续累计观察。
 *
 * 为什么加「领先量」：慢速小幅滑动时手指数十个像素的横向漂移会先累积起来，
 * 只要横向够长、比例够大就判翻页的话，竖向还没到 slop 就被抢走——
 * 用户看到的是「快速大幅滑动正常，小幅度慢慢滑却滑不动（卡片只横向晃一下又弹回）」。
 * 要求横向比竖向多走 2 倍 slop 后，这种斜向漂移一律留给列表。
 *
 * 效果：dx=100 / dy=10 一定翻页；dx=100 / dy=70 判竖向；
 * dx=50 / dy=21（斜向慢滑）判竖向；dx=12 / dy=12（45°）判竖向。
 *
 * @param totalX 从按下开始累计的横向位移（px，右正左负）
 * @param totalY 从按下开始累计的纵向位移（px，下正上负）
 * @param verticalSlop 竖向触发阈值，取 [androidx.compose.ui.platform.ViewConfiguration.touchSlop]
 * @param horizontalSlop 横向触发阈值，默认是竖向的 2 倍
 * @param horizontalBias 横向相对竖向的最小占优倍数，默认 2 倍
 * @param horizontalLead 横向相对竖向的最小领先量，默认 1.5 × 竖向 slop
 */
internal fun decidePagerAxis(
    totalX: Float,
    totalY: Float,
    verticalSlop: Float,
    horizontalSlop: Float = verticalSlop * HORIZONTAL_SLOP_FACTOR,
    horizontalBias: Float = HORIZONTAL_BIAS,
    horizontalLead: Float = verticalSlop * HORIZONTAL_LEAD_FACTOR,
): PagerAxis {
    val dx = abs(totalX)
    val dy = abs(totalY)
    val leadsHorizontally =
        dx >= horizontalSlop && dx > dy * horizontalBias && dx - dy >= horizontalLead
    if (leadsHorizontally) return PagerAxis.Horizontal
    if (dy >= verticalSlop) return PagerAxis.Vertical
    return PagerAxis.None
}

/**
 * 翻页进行中，这一事件是否该把整段手势交还给子列表。
 *
 * 为什么需要它：Compose 的 Main pass 是「子先父后」，子列表消费本事件时我们已经
 * 在下一帧才能看到（isConsumed 由子级写入、父级读到 true）。父级再也无法取消
 * 子列表已经开始的竖向拖拽，唯一正确的做法是立刻停止翻页、就近吸附——
 * 否则就是「一边翻页一边竖滚，抬手又被 spring 拽回」。
 *
 * @param dragging 这段手势是否已经判给翻页
 * @param consumed 本事件是否被子列表消费
 */
internal fun shouldHandBackToChild(dragging: Boolean, consumed: Boolean): Boolean =
    dragging && consumed

/**
 * 抬手后该吸附到第几页。
 *
 * `currentPage + currentPageOffsetFraction` 是连续页码（fraction 约在 [-0.5, 0.5]）：
 * - 有明确横向速度时按方向直接翻一页（左滑 velocity < 0 → 下一页）；
 * - 否则就近吸附到最近的整页；
 * - 最后 clamp 到 [0, pageCount - 1]，首尾不会越界。
 */
internal fun settleTargetPage(
    currentPage: Int,
    offsetFraction: Float,
    velocityX: Float,
    pageCount: Int,
    flingThreshold: Float = FLING_THRESHOLD,
): Int {
    if (pageCount <= 1) return 0
    val raw = currentPage + offsetFraction
    val target = when {
        velocityX < -flingThreshold -> floor(raw).toInt() + 1
        velocityX > flingThreshold -> ceil(raw).toInt() - 1
        else -> raw.roundToInt()
    }
    return target.coerceIn(0, pageCount - 1)
}

/**
 * 竖向优先的横向 Pager。
 *
 * 背景：HorizontalPager 自带的手势是「横向 slop 先到先赢」。首页四张卡里
 * 「简报」「信息」两页都有竖向列表，用户上下滑时手指难免带一点横向漂移，
 * Pager 会抢先接管整段手势，列表完全不动；用 DeepSeek 总结后内容变长、
 * 用户开始频繁上下滑，撞上这个问题的概率也就更高。
 *
 * 这里把 Pager 自带手势关掉（`userScrollEnabled = false`），由外层 pointerInput
 * 完全接管翻页：逐帧累计位移，按 [decidePagerAxis] 只判一次轴向——
 * - 横向走到 1.5 × slop 且明显占优才判翻页：立刻开一段
 *   `scroll(MutatePriority.UserInput)` 会话，后续位移经 Channel 逐个 scrollBy 进去。
 *   只有真在会话里 `isScrollInProgress` 才为 true，PageRail 正在跑的程序化翻页
 *   也会被 UserInput 抢占取消，不会出现两段位移叠加的抖动；
 * - 横向不够格、竖向到了 touch slop：整段手势放弃，不消费一个事件，全留给子列表；
 * - 抬手/取消：关 Channel、等 UserInput 会话退场（最后一个位移落账），
 *   再按 [settleTargetPage] 吸附到整页，只用一个 spring，不额外加动画。
 *
 * 两点约定：
 * - 缩放/透明度动画仍在调用方的 graphicsLayer 里读 `pager.currentPage` 与
 *   `currentPageOffsetFraction`，这里只搬运位移，不引入额外重组。
 * - 程序化翻页（PageRail 的 `animateScrollToPage`）不经过这个手势，照常可用。
 *
 * @param enabled 为 false（或页数 ≤ 1）时不挂手势，只把 Pager 原样包起来
 */
@Composable
fun VerticalFirstPager(
    state: PagerState,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    pageSpacing: Dp = 0.dp,
    enabled: Boolean = true,
    content: @Composable (page: Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    // 当前这段吸附动画：新手势开始前取消，避免两次 animateScrollToPage 叠加抖动。
    // 用普通对象持有而不是 Snapshot 状态：手势里每次按下/抬手都会写它，
    // 写 Snapshot 会让整个 VerticalFirstPager 重组，翻页期间白白多一层开销。
    val settle = remember { SettleJobRef() }
    // 拖拽期间的 UserInput 滚动会话，同样是普通对象。
    val drag = remember { DragSessionRef() }
    val swipeEnabled = enabled && state.pageCount > 1

    Box(
        modifier = if (swipeEnabled) {
            modifier.pointerInput(state, swipeEnabled) {
                // 收尾吸附统一入口：
                // - 一次完整翻页用 PageSettleSpec（360/0.86），保持原来的柔和吸附；
                // - 「没翻成页 / 被列表接管 / 多指中断」只走了几十像素，用 QuickSettleSpec
                //   更快收回，减少「被吸一下再弹回」的感觉。两者都不改动画距离。
                fun snapBack(quick: Boolean, velocityX: Float, sessionJob: Job?) {
                    settle.job?.cancel()
                    settle.job = scope.launch {
                        // 先等 UserInput 会话释放 mutex、最后一个位移落账，再读页码：
                        // 提前读会按旧位置算目标页，吸附动画起点就会抖一下。
                        sessionJob?.join()
                        val target = settleTargetPage(
                            currentPage = state.currentPage,
                            offsetFraction = state.currentPageOffsetFraction,
                            velocityX = velocityX,
                            pageCount = state.pageCount,
                        )
                        state.animateScrollToPage(
                            page = target,
                            animationSpec = settleSpec(quick),
                        )
                    }
                }

                awaitEachGesture {
                    val down = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Main,
                    )
                    val tracker = VelocityTracker().apply {
                        addPosition(down.uptimeMillis, down.position)
                    }
                    val pointerId = down.id
                    var totalX = 0f
                    var totalY = 0f
                    var dragging = false
                    // 多指按下：不再跟手，只做就近吸附。
                    var snapOnly = false
                    // 翻页中途被竖向列表接管：同样只做就近吸附。
                    var handedBack = false

                    try {
                        while (true) {
                            // Main pass：子级（LazyColumn / verticalScroll）先处理，
                            // 它消费过的位移我们一眼就能看到，绝不会跟它抢。
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            if (event.changes.size > 1) {
                                snapOnly = true
                                break
                            }
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            tracker.addPosition(change.uptimeMillis, change.position)

                            if (!dragging) {
                                if (change.isConsumed) break // 子列表已经接管，这段手势不归 Pager
                                totalX += change.positionChangeIgnoreConsumed().x
                                totalY += change.positionChangeIgnoreConsumed().y
                                when (decidePagerAxis(totalX, totalY, viewConfiguration.touchSlop)) {
                                    PagerAxis.Vertical -> {
                                        // 上一次翻页吸附若还在跑，竖向拖动期间 Pager offset
                                        // 每帧变化，两页全屏卡会跟着每帧失效重绘。先收掉它，
                                        // 并立刻吸回最近整页，绝不把页面停在半途。
                                        if (settle.job?.isActive == true) {
                                            snapBack(quick = true, velocityX = 0f, sessionJob = null)
                                        }
                                        break // 让给上下滑列表
                                    }
                                    PagerAxis.Horizontal -> {
                                        settle.job?.cancel()
                                        // 旧会话先收摊：关 Channel 让它的滚动循环退出，
                                        // 再 cancel 兜底，避免两段会话同时往 Pager 喂位移。
                                        drag.channel?.close()
                                        drag.job?.cancel()
                                        val channel = Channel<Float>(Channel.UNLIMITED)
                                        drag.channel = channel
                                        drag.job = scope.launch {
                                            try {
                                                state.scroll(MutatePriority.UserInput) {
                                                    for (delta in channel) {
                                                        scrollBy(delta)
                                                    }
                                                }
                                            } catch (_: CancellationException) {
                                                // 被更高优先级的 scroll 抢占（或被下一次拖拽取消）：
                                                // 正常退场，抬手后仍按当前位置 settle。
                                            }
                                        }
                                        // 判轴之前累计的位移先补进去，页面不落后手指。
                                        channel.trySend(-totalX)
                                        dragging = true
                                        change.consume()
                                    }

                                    PagerAxis.None -> Unit
                                }
                            } else {
                                // Main pass 是「子先父后」：子列表若在同一事件里消费了，
                                // 说明它已经开始竖向拖拽。此时再 consume 也阻止不了它，
                                // 只会让「翻页 + 竖滚」同时跑、抬手被 spring 拽回。
                                // 所以立刻交还：关 Channel 结束 UserInput 会话，走就近吸附。
                                if (shouldHandBackToChild(dragging = true, consumed = change.isConsumed)) {
                                    handedBack = true
                                    break
                                }
                                change.consume()
                                // 手指左移 dx < 0 → 下一页，所以取负，交给 UserInput 会话。
                                drag.channel?.trySend(
                                    -change.positionChangeIgnoreConsumed().x,
                                )
                            }

                            if (!change.pressed) break
                        }
                    } finally {
                        // 正常抬手也好、手势协程被取消也好，Channel 必须关：
                        // 否则拖拽协程会一直挂在 for (delta in channel) 上等永远不来的位移。
                        drag.channel?.close()
                        drag.channel = null
                    }

                    if (dragging) {
                        val velocityX = if (snapOnly || handedBack) 0f else tracker.calculateVelocity().x
                        val sessionJob = drag.job
                        drag.job = null
                        snapBack(
                            quick = snapOnly || handedBack,
                            velocityX = velocityX,
                            sessionJob = sessionJob,
                        )
                    }
                }
            }
        } else {
            modifier
        },
    ) {
        HorizontalPager(
            state = state,
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding,
            pageSpacing = pageSpacing,
            // Pager 自带手势会让横向 slop 先于竖向列表触发，这里彻底关掉，
            // 左右翻页全部由上面的 pointerInput 自己裁决。
            userScrollEnabled = false,
        ) { page ->
            content(page)
        }
    }
}
