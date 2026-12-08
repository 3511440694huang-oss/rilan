package app.rilan.daily.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * VerticalFirstPager 的纯决策逻辑，不碰 Android / Compose。
 *
 * 新阈值（slop = touchSlop）：
 * - 横向：`dx >= 1.5 × slop` 且 `dx > 1.5 × dy` → Horizontal；
 * - 竖向：`dy >= slop` → Vertical；
 * - 其余：None，继续累计。
 *
 * 仲裁在 PointerEventPass.Initial 完成（父级先手），横向一判就 consume，子列表起不来，
 * 所以门槛从旧的 2 × slop 回落到 1.5 × slop，但仍要求横向明显占优（1.5 倍），
 * 斜 45°、慢速小幅斜滑、竖向为主的手势一律判竖向。
 */
class VerticalFirstPagerTest {

    private val slop = 10f

    // ── decidePagerAxis：未到阈值 ──────────────────────────────────────────

    @Test
    fun zeroMovementStaysUndecided() {
        assertEquals(PagerAxis.None, decidePagerAxis(0f, 0f, slop))
        assertEquals(PagerAxis.None, decidePagerAxis(-0.0f, -0.0f, slop))
    }

    @Test
    fun belowThresholdKeepsAccumulating() {
        assertEquals(PagerAxis.None, decidePagerAxis(4f, 6f, slop))
        assertEquals(PagerAxis.None, decidePagerAxis(-4f, -6f, slop))
        // 横向差一点到 1.5 × slop：继续观察，绝不提前抢手势。
        assertEquals(PagerAxis.None, decidePagerAxis(14.9f, 0f, slop))
        assertEquals(PagerAxis.None, decidePagerAxis(-14.9f, 0f, slop))
        // 竖向差一点到 slop：同样继续观察。
        assertEquals(PagerAxis.None, decidePagerAxis(0f, 9.9f, slop))
        assertEquals(PagerAxis.None, decidePagerAxis(0f, -9.9f, slop))
    }

    // ── decidePagerAxis：竖向 ──────────────────────────────────────────────

    @Test
    fun diagonal45DegreesGoesToVertical() {
        assertEquals(PagerAxis.Vertical, decidePagerAxis(12f, 12f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-12f, -12f, slop))
    }

    @Test
    fun verticalFirstSwipeGoesToVertical() {
        // 用户报障场景：想上下滑列表，手指只带一点左右漂移。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(6f, 30f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-6f, -30f, slop))
        // 横向已经超过 1.5 × slop，但竖向更占优（30 : 24）：仍然归列表。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(30f, 24f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-30f, -24f, slop))
    }

    @Test
    fun longVerticalWithHorizontalDriftGoesToVertical() {
        assertEquals(PagerAxis.Vertical, decidePagerAxis(100f, 200f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-100f, -200f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(120f, 180f, slop))
    }

    // ── decidePagerAxis：横向 ─────────────────────────────────────────────

    @Test
    fun fastLargeHorizontalSwipeGoesToHorizontal() {
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(100f, 8f, slop))
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(-100f, -8f, slop))
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(60f, 5f, slop))
        // 竖向漂移一旦过 slop，一律归列表——宁可让用户再滑一次，也不抢慢滑。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(120f, 50f, slop))
        // 竖向正好踩到 slop：竖向优先。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(100f, 10f, slop))
    }

    @Test
    fun horizontalThresholdWithCloseVerticalStaysVertical() {
        // 横向刚好 1.5 × slop，竖向也接近（1 : 1.4）：没有明显占优，归列表。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(15f, 10.7f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-15f, -10.7f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(21f, 15f, slop))
    }

    // ── decidePagerAxis：边界 ────────────────────────────────────────────

    @Test
    fun exactlyOnHorizontalThresholdStartsPaging() {
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(15f, 0f, slop))
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(-15f, 0f, slop))
        // 横向 15、竖向 9（15 > 13.5）：过线即翻页。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(15f, 9f, slop))
        // 横向 15、竖向 10（15 > 15 不成立）：同时踩到两个阈值，竖向优先。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(15f, 10f, slop))
    }

    @Test
    fun exactlyOnVerticalThresholdStopsThePager() {
        assertEquals(PagerAxis.Vertical, decidePagerAxis(0f, 10f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(0f, -10f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(14f, 10f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-14f, -10f, slop))
    }

    @Test
    fun exactlyAtHorizontalBiasIsNotEnough() {
        // 正好 1.5 : 1 → 不满足「严格大于」，判竖向。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(30f, 20f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-30f, -20f, slop))
        // 横向多 0.5px 越过占优线，但竖向已经过 slop：仍归列表。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(30.5f, 20f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-30.5f, -20f, slop))
        // 竖向仍在阈值内、横向占优，才翻页。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(30.5f, 9f, slop))
    }

    @Test
    fun verticalPastSlopAlwaysBeatsHorizontalRatio() {
        // 1.9.7 修的边界：竖向已经过 slop（dy=24 > 10），横向比例再占优也不能翻页。
        // 旧顺序先判横向，dx=40 / dy=24 会命中「40 > 36 且 40 > 24×1.5」，
        // 于是慢滑被抢成翻页、列表冻住——这正是用户说的「卡手」。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(40f, 24f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-40f, -24f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(200f, 24f, slop))
        // 竖向没到阈值时，同样的横向比例才允许翻页。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(40f, 9f, slop))
    }

    @Test
    fun negativeDirectionIsSymmetric() {
        // 左右 / 上下四个象限的镜像必须给出同一个轴。
        assertEquals(
            decidePagerAxis(100f, 10f, slop),
            decidePagerAxis(-100f, -10f, slop),
        )
        assertEquals(
            decidePagerAxis(15f, 10f, slop),
            decidePagerAxis(-15f, -10f, slop),
        )
        assertEquals(
            decidePagerAxis(12f, 12f, slop),
            decidePagerAxis(-12f, -12f, slop),
        )
        assertEquals(
            decidePagerAxis(14f, 9f, slop),
            decidePagerAxis(-14f, -9f, slop),
        )
        assertEquals(
            decidePagerAxis(15f, 0f, slop),
            decidePagerAxis(-15f, 0f, slop),
        )
    }

    // ── decidePagerAxis：慢滑 / 设备真实 slop / 自定义阈值 ──────────────────

    @Test
    fun slowSmallDiagonalNeverStealsTheList() {
        // 设备实际 slop ≈ 22px。慢速小幅斜滑时竖向先到 slop，横向还没到 1.5 × slop：
        // 一律归列表，用户看到的是「慢慢上下滑也能滚」。
        val deviceSlop = 22f
        assertEquals(PagerAxis.Vertical, decidePagerAxis(28f, 23f, deviceSlop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-28f, -23f, deviceSlop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(30f, 24f, deviceSlop))
        // 横向正好 1.5 × slop、竖向正好 slop（33 > 33 不成立）：竖向优先。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(33f, 22f, deviceSlop))
        // 手指还没滑到任何阈值：继续观察，不抢手势。
        assertEquals(PagerAxis.None, decidePagerAxis(25f, 21f, deviceSlop))
        // 真正的横向滑动（竖向没到 slop）照常翻页。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(60f, 20f, deviceSlop))
    }

    @Test
    fun customHorizontalSlopAndBiasAreRespected() {
        // 显式给横向阈值：11 就够格，9 还不够。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(11f, 0f, slop, horizontalSlop = 10f))
        assertEquals(PagerAxis.None, decidePagerAxis(9f, 0f, slop, horizontalSlop = 10f))
        // 默认 1.5 倍算占优；把要求提到 3 倍就不够格，竖向到 slop 就归列表。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(20f, 9f, slop))
        assertEquals(
            PagerAxis.Vertical,
            decidePagerAxis(20f, 10f, slop, horizontalBias = 3f),
        )
    }

    // ── settleTargetPage ───────────────────────────────────────────────────

    @Test
    fun noVelocitySnapsToNearestPage() {
        assertEquals(2, settleTargetPage(2, 0.2f, 0f, 4))
        assertEquals(2, settleTargetPage(2, -0.2f, 0f, 4))
        assertEquals(3, settleTargetPage(2, 0.5f, 0f, 4))
        assertEquals(2, settleTargetPage(2, -0.5f, 0f, 4))
    }

    @Test
    fun flickLeftTurnsToNextPage() {
        assertEquals(3, settleTargetPage(2, 0.3f, -1200f, 4))
        assertEquals(3, settleTargetPage(2, 0f, -700.1f, 4))
        // 第一页往左甩：一样进第二页。
        assertEquals(1, settleTargetPage(0, 0.2f, -1200f, 4))
    }

    @Test
    fun flickRightTurnsToPreviousPage() {
        assertEquals(1, settleTargetPage(2, -0.3f, 1200f, 4))
        assertEquals(1, settleTargetPage(2, 0f, 900f, 4))
    }

    @Test
    fun speedExactlyOnThresholdDoesNotFling() {
        assertEquals(2, settleTargetPage(2, 0f, -700f, 4))
        assertEquals(2, settleTargetPage(2, 0f, 700f, 4))
    }

    @Test
    fun slowDragDoesNotFling() {
        assertEquals(2, settleTargetPage(2, 0.4f, 699f, 4))
        assertEquals(2, settleTargetPage(2, -0.4f, -699f, 4))
    }

    @Test
    fun exactlyOnPageBoundarySettlesInPlace() {
        assertEquals(2, settleTargetPage(2, 0f, 0f, 4))
        // 整页边界上一个快甩只翻一页，不跳两页。
        assertEquals(3, settleTargetPage(2, 0f, -5000f, 4))
        assertEquals(1, settleTargetPage(2, 0f, 5000f, 4))
    }

    @Test
    fun firstAndLastPageClamp() {
        assertEquals(0, settleTargetPage(0, -0.4f, 0f, 4))
        assertEquals(0, settleTargetPage(0, 0f, 3000f, 4))
        assertEquals(3, settleTargetPage(3, 0.4f, -3000f, 4))
        assertEquals(3, settleTargetPage(3, 0f, 0f, 4))
    }

    @Test
    fun singlePageOrEmptyAlwaysZero() {
        assertEquals(0, settleTargetPage(0, 0f, -5000f, 1))
        assertEquals(0, settleTargetPage(0, 0f, 0f, 0))
    }

    // ── releaseVelocity：多指 / 系统取消一律 0 ─────────────────────────────

    @Test
    fun normalReleaseKeepsTrackedVelocity() {
        assertEquals(-1200f, releaseVelocity(dragging = true, interrupted = false) { -1200f })
        assertEquals(900f, releaseVelocity(dragging = true, interrupted = false) { 900f })
    }

    @Test
    fun interruptedReleaseIgnoresTrackedVelocity() {
        // 多指 / 系统取消：连 VelocityTracker 都不该读，速度按 0 就近吸附。
        assertEquals(
            0f,
            releaseVelocity(dragging = true, interrupted = true) {
                fail("多指/取消时不应读取速度")
                0f
            },
        )
        // 手势压根没判成横向：同样不读速度、不做 fling。
        assertEquals(
            0f,
            releaseVelocity(dragging = false, interrupted = false) {
                fail("未跟手时不应读取速度")
                0f
            },
        )
    }
}
