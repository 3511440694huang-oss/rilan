/*
 * 为什么手势仲裁放在 PointerEventPass.Initial
 * ───────────────────────────────────────────────────────────────────────────
 * Compose 把同一帧的指针事件按 Initial → Main → Final 三趟分发给 Modifier 链，
 * 只有 Initial 是「父级先于子级」：外层 VerticalFirstPager 的 pointerInput 会先看到
 * 每一个 down / move / up。
 *
 * 旧实现把仲裁放在 Main。Main 是「子级先于父级」，等父级读到事件时，页面里的
 * LazyColumn / verticalScroll 已经开始竖向拖拽了；父级这时再 consume，取消不了子级
 * 已经建立的拖拽会话，结果是「一边翻页一边竖向滚动，抬手时页面又被 spring 拽回半页」。
 *
 * 换到 Initial 之后：
 * 1) 判横向的那一帧立刻 consume，子列表在随后的 Main pass 读到 isConsumed = true，
 *    它的 awaitTouchSlopOrCancellation 直接返回 null，整段手势根本不会启动；
 * 2) 判竖向则一个事件都不消费、直接退出，整段手势原封不动交给子列表，
 *    列表的竖向拖拽不会因为外层多看一眼而变慢、也不会丢手；
 * 3) 全程只有一个裁决者，不需要「交还」「抢占」这类补丁，也不会两边同时跑。
 *
 * 正因为不再有子级抢跑，横向门槛可以回落一半到 1.5 × slop：既不会被竖向列表抢走，
 * 也不需要靠 2 × slop 这种大阈值兜底（大阈值会让「想翻页却几乎不动」）。
 * 位移也不再经 Channel + scroll(MutatePriority.UserInput) 异步搬运，
 * 直接用 PagerState.dispatchRawDelta(-dx) 同步落账：没有协程调度、没有锁、没有 join，
 * 手指走多少页面就动多少。
 */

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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

// ─────────────────────────────────────────────────────────────────────────────
// 竖向优先的横向 Pager
// ─────────────────────────────────────────────────────────────────────────────

/**
 * 只持有「上一次吸附动画」的 Job：普通对象，不进 Snapshot。
 *
 * 手势里每次按下都要读写它，写 Snapshot 会让整个 VerticalFirstPager 重组；
 * 而它本身没有任何需要参与组合的语义，放普通对象里就够了。
 */
private class SettleJobSlot(var job: Job? = null)

/** 单指行进的轴线：还没到阈值（None）、明显横向（归 Pager）、其余一律竖向。 */
internal enum class PagerAxis { None, Horizontal, Vertical }

/**
 * 横向门槛：1.5 × 竖向 slop。
 *
 * Initial pass 里父级先看到事件、判横向立刻 consume，子列表在 Main 根本起不来，
 * 所以不需要旧实现那种 2 × slop 的大阈值兜底；阈值越大，「手指在动、页面不动」的感受越强。
 */
private const val HORIZONTAL_SLOP_FACTOR = 1.5f

/** 横向位移必须比竖向多出 1.5 倍才算占优：斜 45° 一律留给列表。 */
private const val HORIZONTAL_BIAS = 1.5f

/** 判定为一次 fling 的横向速度阈值（px/s）。 */
private const val FLING_THRESHOLD = 700f

/**
 * 收尾吸附 spring。
 *
 * 所有收尾（一次完整翻页、就近吸回、多指 / 系统取消）都走这一档：
 * 没有 Channel 会话要等待，读到的就是当前偏移，不需要再分「快速」「正常」两档。
 */
private val PageSettleSpec: AnimationSpec<Float> =
    spring(stiffness = 360f, dampingRatio = 0.86f)

/**
 * 手势仲裁：这段单指拖动到底归竖向列表，还是归左右翻页。
 *
 * 规则（顺序不能换）：
 * 1) 竖向优先：竖向走到 [verticalSlop] 就整段归列表，**这一条先判**，
 *    哪怕横向比例更占优也不再翻页；
 * 2) 竖向还没到阈值时，才看横向：横向至少走 [horizontalSlop]（默认 1.5 × 竖向 slop），
 *    且横向超过竖向的 [horizontalBias] 倍（默认 1.5 倍）才翻页；
 * 3) 两个门槛都没到就返回 [PagerAxis.None]，继续累计观察。
 *
 * 因为仲裁在 Initial pass、父级先手，横向一判就能 consume，子列表不会已经偷跑，
 * 所以门槛只需压住「斜向漂移」，不需要再额外要求「横向比竖向多走 1.5 × slop」的领先量。
 *
 * 效果（slop = 10）：dx=100 / dy=8 翻页；dx=15 / dy=0 正好够格也翻页；
 * dx=30 / dy=9（横向占优、竖向未过阈值）翻页；dy≥10 一律竖向，包括
 * dx=120 / dy=50 这种「横得多但竖漂也过阈值」的手势——宁可让用户再滑一次，
 * 也不让竖向列表在慢滑时被抢。
 *
 * @param totalX 从按下开始累计的横向位移（px，右正左负）
 * @param totalY 从按下开始累计的纵向位移（px，下正上负）
 * @param verticalSlop 竖向触发阈值，取 [androidx.compose.ui.platform.ViewConfiguration.touchSlop]
 * @param horizontalSlop 横向触发阈值，默认 1.5 × 竖向 slop
 * @param horizontalBias 横向相对竖向的最小占优倍数，默认 1.5 倍
 */
internal fun decidePagerAxis(
    totalX: Float,
    totalY: Float,
    verticalSlop: Float,
    horizontalSlop: Float = verticalSlop * HORIZONTAL_SLOP_FACTOR,
    horizontalBias: Float = HORIZONTAL_BIAS,
): PagerAxis {
    val dx = abs(totalX)
    val dy = abs(totalY)
    // 竖向优先必须真的先判竖向：只要手指已经竖向走满一个 slop，就整段归列表，
    // 不再看横向比例。反过来（先判横向）会在边界上抢走慢滑——dx=40、dy=24（slop=10 时
    // dy 早已过阈值）仍满足「横向 > 1.5×竖向」，页面被拖走、列表冻住，正是「卡手」。
    if (dy >= verticalSlop) return PagerAxis.Vertical
    if (dx >= horizontalSlop && dx > dy * horizontalBias) return PagerAxis.Horizontal
    return PagerAxis.None
}

/**
 * 收尾时用哪个速度：只有「真的在跟手、且没被多指 / 系统取消打断」才去读速度。
 *
 * 被打断的手势速度必须归零：cancel 事件带的是上一帧的瞬时速度，
 * 拿它去 fling 会把页面甩出去，而用户其实是被返回手势 / 第二根手指打断了。
 * [trackedVelocityX] 用 lambda 传：被判定为打断时连 VelocityTracker 都不读
 * （合成的 cancel 事件会和上一帧共用时间戳，读它没有意义）。
 */
internal fun releaseVelocity(
    dragging: Boolean,
    interrupted: Boolean,
    trackedVelocityX: () -> Float,
): Float = if (dragging && !interrupted) trackedVelocityX() else 0f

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
 * Pager 会抢先接管整段手势，列表完全不动。
 *
 * 这里把 Pager 自带手势关掉（`userScrollEnabled = false`），由外层 pointerInput
 * 在 **Initial pass** 完全接管翻页（原因见文件顶部）：
 * - 逐帧累计位移，按 [decidePagerAxis] 只判一次轴向；
 * - 判横向：立刻 consume，并用 [PagerState.dispatchRawDelta] 同步搬运位移——
 *   判轴前累计的位移一次补齐，之后每个事件直接落账，没有 Channel、没有协程调度；
 * - 判竖向：一个事件都不消费，直接退出，整段手势交给子列表；
 * - 抬手 / 多指 / 系统取消：按 [settleTargetPage] 吸附到整页，
 *   速度用 [releaseVelocity] 过滤（被打断时归零），动画只有一档 spring。
 *
 * 两点约定：
 * - 缩放/透明度动画仍在调用方的 graphicsLayer 里读 `pager.currentPage` 与
 *   `currentPageOffsetFraction`，这里只搬运位移，不引入额外重组。
 * - 程序化翻页（PageRail 的 `animateScrollToPage`）走 MutatorMutex，而
 *   dispatchRawDelta 不进 mutex；所以判横向时要先占住一个
 *   `scroll(MutatePriority.UserInput)` 的空调度会话：它会取消正在跑的翻页动画，
 *   并让 isScrollInProgress 在拖拽期间为 true（图标动画暂停、settledPage 不提前变）。
 *   位移仍用 dispatchRawDelta 同步落账，抬手时先关会话再吸附。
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
    // 当前这段吸附动画：新手势按下时取消，避免两段 animateScrollToPage 叠加。
    // 普通对象持有，写它不触发重组。
    val settleSlot = remember { SettleJobSlot() }
    val swipeEnabled = enabled && state.pageCount > 1

    Box(
        modifier = if (swipeEnabled) {
            modifier.pointerInput(state, swipeEnabled) {
                // 收尾吸附统一入口：取消上一段，按当前偏移 + 速度吸到整页。
                // 没有 UserInput 会话要 join，读到的 currentPage / offsetFraction
                // 就是手指抬起那一刻的真实位置。
                fun settle(velocityX: Float) {
                    settleSlot.job?.cancel()
                    settleSlot.job = scope.launch {
                        val target = settleTargetPage(
                            currentPage = state.currentPage,
                            offsetFraction = state.currentPageOffsetFraction,
                            velocityX = velocityX,
                            pageCount = state.pageCount,
                        )
                        state.animateScrollToPage(
                            page = target,
                            animationSpec = PageSettleSpec,
                        )
                    }
                }

                awaitEachGesture {
                    // Initial pass：父级比子级先看到事件，这是整套仲裁成立的前提。
                    val down = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Initial,
                    )
                    // 注意：按下这一刻**不**取消吸附动画。竖向滑动不应该碰 pager——
                    // 之前在这里取消会让卡片停在 96% 缩放/7dp 偏移处直到松手，
                    // 然后整页再抽一下，正是「手感怪」的一种。只有真的判成横向才取消。

                    val tracker = VelocityTracker().apply {
                        addPosition(down.uptimeMillis, down.position)
                    }
                    val pointerId = down.id
                    var totalX = 0f
                    var totalY = 0f
                    var axis = PagerAxis.None
                    var dragging = false
                    // 多指 / 系统取消：不再跟手、不再累计，只按当前偏移就近吸附。
                    var interrupted = false
                    // 占住 Pager 的滚动优先级：取消外部翻页动画，并让
                    // isScrollInProgress 在拖拽期间为 true（图标动画暂停、页面不提前 settle）。
                    var dragSession: Job? = null

                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            // 多指按下：立刻停止跟手，速度按 0 处理。
                            if (event.changes.size > 1) {
                                interrupted = true
                                break
                            }
                            val change = event.changes.firstOrNull { it.id == pointerId }
                            if (change == null) {
                                // 指针在事件里消失（系统回收 / 窗口切换）：不能拿旧速度甩。
                                interrupted = true
                                break
                            }
                            // 系统取消（无障碍 / 返回手势）不会抛异常，而是合成一个
                            // pressed = false、且「已被预先消费」的事件；据此和真人抬手区分。
                            val consumedBySystem = change.isConsumed
                            tracker.addPosition(change.uptimeMillis, change.position)
                            val delta = change.positionChangeIgnoreConsumed()

                            when (axis) {
                                PagerAxis.None -> {
                                    totalX += delta.x
                                    totalY += delta.y
                                    axis = decidePagerAxis(totalX, totalY, viewConfiguration.touchSlop)
                                    if (axis == PagerAxis.Horizontal) {
                                        dragging = true
                                        // 只有确认横向才按停上一次吸附：否则两段翻页动画叠加。
                                        settleSlot.job?.cancel()
                                        settleSlot.job = null
                                        // 先占住 UserInput 优先级：抢掉 PageRail 可能正在跑的
                                        // animateScrollToPage，并让 isScrollInProgress = true。
                                        dragSession = scope.launch {
                                            try {
                                                state.scroll(MutatePriority.UserInput) {
                                                    awaitCancellation()
                                                }
                                            } catch (_: CancellationException) {
                                                // 抬手/取消时正常退场。
                                            }
                                        }
                                        // 判轴之前累计的位移一次补齐，页面不落后手指。
                                        state.dispatchRawDelta(-totalX)
                                        change.consume()
                                    }
                                }
                                // 判竖向：一个事件都不消费，整段手势归子列表。
                                PagerAxis.Vertical -> break
                                PagerAxis.Horizontal -> {
                                    // 手指左移 dx < 0 → 下一页，所以取负。
                                    state.dispatchRawDelta(-delta.x)
                                    change.consume()
                                }
                            }

                            if (!change.pressed) {
                                if (consumedBySystem) interrupted = true
                                break
                            }
                        }
                    } catch (ce: CancellationException) {
                        // 指针输入协程被取消（例如手势被系统回收）：按就近吸附收尾，
                        // 绝不让页面停在半页；取消语义照常向上传递。
                        interrupted = true
                        throw ce
                    } finally {
                        // 先释放 UserInput 会话：animateScrollToPage 走同一把 mutex，
                        // 会话不放会让吸附动画排队到下次手势之后。
                        dragSession?.cancel()
                        dragSession = null
                        // 只有翻页手势需要收尾吸附；竖向/点击手势完全不碰 pager。
                        if (dragging) {
                            settle(
                                velocityX = releaseVelocity(dragging, interrupted) {
                                    tracker.calculateVelocity().x
                                },
                            )
                        }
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
