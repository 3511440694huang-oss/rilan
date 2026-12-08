package app.rilan.daily.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun threeToOneHorizontalGoesToPager() {
        // 竖向 8 < slop；横向 28 >= 2 × slop、28 > 8 × 2、且比竖向多 20（= 2 × slop）→ 翻页。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(28f, 8f, slop))
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(-28f, -8f, slop))
    }

    @Test
    fun onePointFourToOneHorizontalStaysVertical() {
        assertEquals(PagerAxis.Vertical, decidePagerAxis(14f, 10f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-14f, -10f, slop))
    }

    @Test
    fun horizontalDriftBelowTwoSlopNeverSteals() {
        // 横向漂移没到 2 × slop：不够格，回去继续观察，绝不抢手势。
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
        // 只要横向明显领先竖向就先判翻页，不能被纵向漂移提前判死（否则翻页废掉）。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(100f, 10f, slop))
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(-100f, -10f, slop))
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(30f, 10f, slop))
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(120f, 50f, slop))
        // 2 : 1 的斜向滑动不再算翻页：留给列表。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(100f, 50f, slop))
    }

    @Test
    fun steepDiagonalWithLongHorizontalStaysVertical() {
        // 横向虽长但不明显占优（100 : 70）：仍然让列表滚。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(100f, 70f, slop))
        assertEquals(PagerAxis.Vertical, decidePagerAxis(-100f, -70f, slop))
    }

    @Test
    fun twoSlopWithFullLeadIsEnoughForHorizontal() {
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(20f, 0f, slop))
        // 少一个像素的领先量就不够格，继续观察。
        assertEquals(PagerAxis.None, decidePagerAxis(19f, 0f, slop))
    }

    @Test
    fun slowSmallDiagonalDragNeverStealsTheList() {
        // 用户报障：大幅度快滑正常，小幅度慢慢上下滑却「滑不动」。
        // 根因是慢滑时横向漂移先攒够旧门槛（1.5 × slop），列表还没到 slop 就被判翻页。
        // 用设备实际 slop（≈22px）钉死：横向 40~43px 仍不够格，绝不能被抢。
        val deviceSlop = 22f
        assertEquals(PagerAxis.None, decidePagerAxis(40f, 18f, deviceSlop))
        assertEquals(PagerAxis.None, decidePagerAxis(43f, 20f, deviceSlop))
        assertEquals(PagerAxis.None, decidePagerAxis(-40f, -18f, deviceSlop))
        // 横向 46 / 竖向 22：横向够 2 × slop 且占优，但领先量只有 24 < 44 → 归竖向。
        assertEquals(PagerAxis.Vertical, decidePagerAxis(46f, 22f, deviceSlop))
        // 真正的横向滑动（70 / 20，领先 50）仍然翻页。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(70f, 20f, deviceSlop))
    }

    @Test
    fun customSlopsAndBiasAreRespected() {
        // 显式给横向阈值：10 就算够格（领先量默认仍为 1.5 × slop = 15）。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(16f, 0f, slop, horizontalSlop = 10f))
        assertEquals(PagerAxis.None, decidePagerAxis(12f, 0f, slop, horizontalSlop = 10f))
        // 默认 2 倍算占优；把要求提到 3 倍就不够格，竖向到 slop 就归列表。
        assertEquals(PagerAxis.Horizontal, decidePagerAxis(26f, 10f, slop))
        assertEquals(
            PagerAxis.Vertical,
            decidePagerAxis(26f, 10f, slop, horizontalBias = 3f),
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

    @Test
    fun childScrollTakesOverOnlyAfterPagerClaimedTheGesture() {
        // 未判轴前子列表消费：本来就走「让路」分支，不是交还。
        assertFalse(shouldHandBackToChild(dragging = false, consumed = true))
        // 已经判给翻页后子列表才开始竖滚：必须交还，否则两边同时跑。
        assertTrue(shouldHandBackToChild(dragging = true, consumed = true))
        // 翻页中没人抢：继续跟手。
        assertFalse(shouldHandBackToChild(dragging = true, consumed = false))
        assertFalse(shouldHandBackToChild(dragging = false, consumed = false))
    }
}
