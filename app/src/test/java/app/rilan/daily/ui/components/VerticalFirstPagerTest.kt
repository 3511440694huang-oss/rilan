package app.rilan.daily.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * VerticalFirstPager 的纯决策逻辑，不碰 Android / Compose。
 *
 * 手势仲裁的底线：竖向先赢；横向必须走得更远、且明显占优才轮到翻页。
 * 这些用例把「轻微左右漂移不抢列表」「斜 45° 判竖向」钉死在测试里。
 */
class VerticalFirstPagerTest {

    private val slop = 10f

    // ── decidePagerAxis ────────────────────────────────────────────────────

    @Test
    fun belowSlopStaysUndecided() {
        assertEquals(PagerAxis.None, decidePagerAxis(0f, 0f, slop))
        assertEquals(PagerAxis.None, decidePagerAxis(4f, 6f, slop))
        assertEquals(PagerAxis.None, decidePagerAxis(-4f, -6f, slop))
    }

    @Test
    fun diagonal45DegreesGoesToVertical() {
        assertEquals(PagerAxis.Vertical, decidePagerAxis(12f, 12f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-12f, -12f, slop))
    }

    @Test
    fun twoToOneHorizontalGoesToPager() {
        // 竖向 8 < slop，横向 16 >= 1.5 × slop 且 16 > 8 × 1.6 → 翻页。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(16f, 8f, slop))
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(-16f, -8f, slop))
    }

    @Test
    fun onePointFourToOneHorizontalStaysVertical() {
        assertEquals(PagerAxis.Vertical, decidePagerAxis(14f, 10f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-14f, -10f, slop))
    }

    @Test
    fun horizontalDriftBelowOneAndHalfSlopNeverSteals() {
        // 只走了 1.2 × slop 的横向漂移：不够格，回去继续观察，绝不抢手势。
        assertEquals(PagerAxis.None, decidePagerAxis(12f, 1f, slop))
        assertEquals(PagerAxis.None, decidePagerAxis(-12f, -1f, slop))
        assertEquals(PagerAxis.None, decidePagerAxis(14.9f, 0f, slop))
    }

    @Test
    fun verticalScrollWithSlightHorizontalDriftGoesToVertical() {
        // 用户报障场景：想上下滑热榜，手指只带一点左右漂移。
        // 竖向一旦到 slop 就先判竖向；横向没走满 1.5 × slop 更没有资格抢。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(6f, 30f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(12f, 30f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(14f, 11f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(20f, 30f, slop))
    }

    @Test
    fun longHorizontalSwipeWithArcDriftStillPages() {
        // 回归用例：真实横向滑动常带 10~30px 弧线纵向漂移，
        // 只要横向够格就先判翻页，绝不能被纵向漂移提前判死（否则翻页废掉）。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(100f, 10f, slop))
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(-100f, -10f, slop))
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(30f, 10f, slop))
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(100f, 50f, slop))
    }

    @Test
    fun steepDiagonalWithLongHorizontalStaysVertical() {
        // 横向虽长但不明显占优（100 : 70）：仍然让列表滚。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(100f, 70f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-100f, -70f, slop))
    }

    @Test
    fun exactlyOneAndHalfSlopIsEnoughForHorizontal() {
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(15f, 0f, slop))
    }

    @Test
    fun customSlopsAndBiasAreRespected() {
        // 显式给横向阈值：10 就算够格。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(12f, 0f, slop, horizontalSlop = 10f))
        // 默认 1.6 倍算占优；把要求提到 2.5 倍就不够格，竖向又还没到 slop → 继续观察。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(20f, 8f, slop))
        assertEquals(
            PagerAxis.None,
            decidePagerAxis(20f, 8f, slop, horizontalBias = 2.5f),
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
}
