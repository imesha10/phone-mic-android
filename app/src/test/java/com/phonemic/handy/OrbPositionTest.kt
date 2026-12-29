package com.phonemic.handy

import com.phonemic.handy.prefs.OrbPlacementCalculator
import com.phonemic.handy.prefs.OrbPositionOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbPositionTest {

    @Test
    fun defaultsToOptimalForUnknownOrNullKeys() {
        assertEquals(OrbPositionOption.OPTIMAL, OrbPositionOption.fromKey(null))
        assertEquals(OrbPositionOption.OPTIMAL, OrbPositionOption.fromKey(""))
        assertEquals(OrbPositionOption.OPTIMAL, OrbPositionOption.fromKey("unknown"))
        assertEquals(OrbPositionOption.LOW, OrbPositionOption.fromKey("low"))
        assertEquals(OrbPositionOption.MID, OrbPositionOption.fromKey("mid"))
        assertEquals(OrbPositionOption.HIGH, OrbPositionOption.fromKey("high"))
    }

    @Test
    fun galaxyS23PresetsIncreaseHeightMonotonicallyAndHitTargetSweetSpot() {
        // Samsung Galaxy S23: 1080x2340 px @ density 3.0 (360x780 dp), 36 dp top bar inset, 24 dp gesture bar inset.
        val density = 3f
        val topInset = (36 * density).toInt()
        val bottomInset = (24 * density).toInt()
        val contentHeight = (720 * density).toInt()
        val topBarHeight = (68 * density).toInt()

        val low = OrbPlacementCalculator.compute(OrbPositionOption.LOW, contentHeight, topInset, bottomInset, topBarHeight, density)
        val mid = OrbPlacementCalculator.compute(OrbPositionOption.MID, contentHeight, topInset, bottomInset, topBarHeight, density)
        val optimal = OrbPlacementCalculator.compute(OrbPositionOption.OPTIMAL, contentHeight, topInset, bottomInset, topBarHeight, density)
        val high = OrbPlacementCalculator.compute(OrbPositionOption.HIGH, contentHeight, topInset, bottomInset, topBarHeight, density)

        // LOW preserves classic 24 dp padding exactly.
        assertEquals((24 * density).toInt(), low.bottomPaddingPx)

        // Strict monotonic lift from Low -> Mid -> Optimal -> High.
        assertTrue(low.bottomPaddingPx < mid.bottomPaddingPx)
        assertTrue(mid.bottomPaddingPx < optimal.bottomPaddingPx)
        assertTrue(optimal.bottomPaddingPx < high.bottomPaddingPx)

        // Optimal puts orb center at ~34.5% of physical 780 dp height (~269 dp from bottom).
        val orbCenterFromBottomDp = (bottomInset + optimal.bottomPaddingPx) / density + 112f
        assertEquals(780f * 0.345f, orbCenterFromBottomDp, 1.5f)

        // Waveform stays comfortably tall at every preset.
        assertTrue(optimal.waveformHeightPx >= (175 * density).toInt())
        assertTrue(high.waveformHeightPx >= (112 * density).toInt())
    }

    @Test
    fun gestureNavAndThreeButtonNavKeepConsistentPhysicalOrbHeight() {
        val density = 3f
        val topInset = (36 * density).toInt()
        val topBarHeight = (68 * density).toInt()

        val gestureBottom = (24 * density).toInt()
        val gestureContent = (720 * density).toInt()
        val gestureMetrics = OrbPlacementCalculator.compute(
            OrbPositionOption.OPTIMAL, gestureContent, topInset, gestureBottom, topBarHeight, density
        )

        val threeBtnBottom = (48 * density).toInt()
        val threeBtnContent = (696 * density).toInt()
        val threeBtnMetrics = OrbPlacementCalculator.compute(
            OrbPositionOption.OPTIMAL, threeBtnContent, topInset, threeBtnBottom, topBarHeight, density
        )

        val physicalCenterGesture = gestureBottom + gestureMetrics.bottomPaddingPx
        val physicalCenterThreeBtn = threeBtnBottom + threeBtnMetrics.bottomPaddingPx
        assertEquals(physicalCenterGesture, physicalCenterThreeBtn)
    }

    @Test
    fun clampsSafelyOnCompactOrSplitScreenHeights() {
        val density = 3f
        val compactContent = (460 * density).toInt()
        val metrics = OrbPlacementCalculator.compute(
            OrbPositionOption.HIGH,
            contentHeightPx = compactContent,
            topInsetPx = 0,
            bottomInsetPx = 0,
            topBarHeightPx = (68 * density).toInt(),
            density = density
        )
        assertTrue(metrics.bottomPaddingPx >= (16 * density).toInt())
        assertTrue(metrics.waveformHeightPx >= (112 * density).toInt())
    }
}
