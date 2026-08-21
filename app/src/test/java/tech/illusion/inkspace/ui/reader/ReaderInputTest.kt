package tech.illusion.inkspace.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 阅读页输入判定的纯 JVM 用例。
 *
 * 这些判定为什么必须在 composable 之外：`docs/engineering/device-pipeline.md` §5 实测
 * **`pico-cli shell input tap` 对空间容器一个事件都送不到**，所以"射线真的点到了左热区"
 * 只能人工验收。凡是留在 composable 里的判定就只能靠戴头显发现它写错了。
 */
class ReaderInputTest {

    private val w = 1000

    // ---------- 热区：左右各 40%，中间 20% 死带 ----------

    /**
     * ★ 本用例专门钉住"从各 25% 放宽到各 40%"这一次改动。
     *
     * 30% 与 70% 两个落点在**旧的** 0.25 下都是死带（`0.30 > 0.25` 且 `0.70 < 0.75`），
     * 新的 0.40 下才分别是上一页/下一页。把常量退回 0.25 即变红。
     */
    @Test
    fun theHotZonesReachThirtyPercentInFromEitherEdge() {
        assertEquals(TapZone.Prev, tapZoneOf(0.30f * w, w))
        assertEquals(TapZone.Next, tapZoneOf(0.70f * w, w))
    }

    /** 靠边一定命中。 */
    @Test
    fun theOutermostPixelsAreAlwaysHotZones() {
        assertEquals(TapZone.Prev, tapZoneOf(0f, w))
        assertEquals(TapZone.Next, tapZoneOf(w.toFloat(), w))
    }

    /**
     * 中间那 20% 是**刻意保留**的死带（正文最常落视线处，且将来要给划线/选区用）。
     *
     * 三个落点：40% 与 60% 两条边界本身（严格不等号 ⇒ 属于死带）与正中。
     * 把 [TAP_ZONE_FRACTION] 提到 0.5 即变红——那正是"取消死带"的写法。
     */
    @Test
    fun theMiddleTwentyPercentIsADeadBandIncludingBothItsEdges() {
        assertEquals(TapZone.Dead, tapZoneOf(0.40f * w, w))
        assertEquals(TapZone.Dead, tapZoneOf(0.50f * w, w))
        assertEquals(TapZone.Dead, tapZoneOf(0.60f * w, w))
    }

    /**
     * 还没测量出宽度时一律不翻页。
     *
     * 少了那道 `widthPx <= 0` 的早退，`xPx > 0 * 0.6f` 对**任何**正落点成立
     * ⇒ 首帧任意一点都会翻到下一页。
     */
    @Test
    fun anUnmeasuredWidthNeverTurnsAPage() {
        assertEquals(TapZone.Dead, tapZoneOf(1f, 0))
        assertEquals(TapZone.Dead, tapZoneOf(500f, -1))
    }

    // ---------- ★ 点掉遮罩的那一下不翻页 ----------

    /**
     * ★★ 本次改动最承重的一条断言。
     *
     * 首次提示遮罩可见时，**左区 / 死带 / 右区三个落点都只关遮罩**，一个都不翻页。
     * 否则用户刚看清热区在哪就已经莫名换了一页内容，学到的是"这里一点就跳"，
     * 提示反而制造了它本来要消除的困惑。
     */
    @Test
    fun aTapThatDismissesTheHintNeverTurnsAPage() {
        assertEquals(
            "遮罩可见时点左热区必须只关遮罩",
            TapOutcome.DismissHint,
            resolveTap(0.10f * w, w, hintVisible = true),
        )
        assertEquals(
            "遮罩可见时点右热区必须只关遮罩",
            TapOutcome.DismissHint,
            resolveTap(0.90f * w, w, hintVisible = true),
        )
        assertEquals(
            "遮罩只盖左右两块，但点中间那条露出来的死带同样只关遮罩——否则要点两次才能开始读",
            TapOutcome.DismissHint,
            resolveTap(0.50f * w, w, hintVisible = true),
        )
    }

    /** 遮罩放过之后，同样三个落点恢复正常语义。 */
    @Test
    fun onceTheHintIsGoneTapsTurnPagesAgain() {
        assertEquals(TapOutcome.Prev, resolveTap(0.10f * w, w, hintVisible = false))
        assertEquals(TapOutcome.Next, resolveTap(0.90f * w, w, hintVisible = false))
        assertEquals(TapOutcome.None, resolveTap(0.50f * w, w, hintVisible = false))
    }

    // ---------- 底栏百分比 ----------

    /**
     * ★ 长书开头就能看出"在动"——这是给小数位的全部理由。
     *
     * 34.7 万字的书里 1% ≈ 3470 字 ≈ 8 页。旧实现 `(percent * 100).toInt()` 会让前 8 页
     * **全都显示 `0%`**，而页码已经删掉了，于是位置感彻底消失。
     * 把实现退回整数截断，本用例三条全红。
     */
    @Test
    fun theOpeningPagesOfALongBookAlreadyShowMovement() {
        assertEquals("0.0%", formatBookPercent(0f))
        assertEquals("0.3%", formatBookPercent(0.003f))
        assertEquals("0.6%", formatBookPercent(0.006f))
    }

    /**
     * ★ 快读完时**绝不**显示 `100.0%`。
     *
     * 去掉那道 `clamped >= 1f` 的把关，`0.9999f` 会取最近到 `1000` ⇒ `100.0%`，
     * 书还没读完却写着读完了。
     */
    @Test
    fun almostFinishedIsNeverRenderedAsOneHundredPercent() {
        assertEquals("99.9%", formatBookPercent(0.9999f))
        assertEquals("99.9%", formatBookPercent(0.99999f))
        assertEquals("100.0%", formatBookPercent(1f))
    }

    /**
     * 取最近而不是向下取整。
     *
     * `Float` 的 `0.29f` 实际是 `0.28999999…`，向下取整会显示 `28.9%`——系统性少报一档，
     * 看起来像算错了。同理 `0.5f` 必须是 `50.0%`。
     */
    @Test
    fun theTenthIsRoundedToNearestSoBinaryFloatsDoNotUnderReport() {
        assertEquals("29.0%", formatBookPercent(0.29f))
        assertEquals("50.0%", formatBookPercent(0.5f))
        assertEquals("12.8%", formatBookPercent(0.1284f))
    }

    /** 越界值先 clamp——底栏不该因为上游算错而显示 `-0.1%`。 */
    @Test
    fun outOfRangeProgressIsClampedInsteadOfPrinted() {
        assertEquals("0.0%", formatBookPercent(-0.5f))
        assertEquals("100.0%", formatBookPercent(1.5f))
    }
}
