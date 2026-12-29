package com.phonemic.handy

import com.phonemic.handy.prefs.OrbPlacementCalculator
import com.phonemic.handy.prefs.OrbPositionOption
import com.phonemic.handy.prefs.OrbSizeOption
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

        val low = OrbPlacementCalculator.compute(
            option = OrbPositionOption.LOW,
            contentHeightPx = contentHeight,
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
            topBarHeightPx = topBarHeight,
            density = density
        )
        val mid = OrbPlacementCalculator.compute(
            option = OrbPositionOption.MID,
            contentHeightPx = contentHeight,
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
            topBarHeightPx = topBarHeight,
            density = density
        )
        val optimal = OrbPlacementCalculator.compute(
            option = OrbPositionOption.OPTIMAL,
            contentHeightPx = contentHeight,
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
            topBarHeightPx = topBarHeight,
            density = density
        )
        val high = OrbPlacementCalculator.compute(
            option = OrbPositionOption.HIGH,
            contentHeightPx = contentHeight,
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
            topBarHeightPx = topBarHeight,
            density = density
        )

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
            option = OrbPositionOption.OPTIMAL,
            contentHeightPx = gestureContent,
            topInsetPx = topInset,
            bottomInsetPx = gestureBottom,
            topBarHeightPx = topBarHeight,
            density = density
        )

        val threeBtnBottom = (48 * density).toInt()
        val threeBtnContent = (696 * density).toInt()
        val threeBtnMetrics = OrbPlacementCalculator.compute(
            option = OrbPositionOption.OPTIMAL,
            contentHeightPx = threeBtnContent,
            topInsetPx = topInset,
            bottomInsetPx = threeBtnBottom,
            topBarHeightPx = topBarHeight,
            density = density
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
        assertTrue(metrics.waveformHeightPx >= (96 * density).toInt())
    }

    @Test
    fun orbSizeDefaultsTo114DpAndScalesSafelyAcrossAllHeightsOnGalaxyS23() {
        assertEquals(OrbSizeOption.DEFAULT, OrbSizeOption.fromKey(null))
        assertEquals(OrbSizeOption.DEFAULT, OrbSizeOption.fromKey("unknown"))
        assertEquals(114f, OrbSizeOption.DEFAULT.orbDiameterDp, 0.01f)
        assertEquals(OrbSizeOption.LARGE, OrbSizeOption.fromKey("large"))
        assertEquals(OrbSizeOption.XL, OrbSizeOption.fromKey("xl"))
        assertEquals(OrbSizeOption.JUMBO, OrbSizeOption.fromKey("jumbo"))

        val density = 3f
        val topInset = (36 * density).toInt()
        val bottomInset = (24 * density).toInt()
        val contentHeight = (720 * density).toInt()
        val topBarHeight = (68 * density).toInt()

        // Monotonic diameter, icon, and halo growth across size options.
        val sizes = OrbSizeOption.entries
        for (i in 0 until sizes.lastIndex) {
            assertTrue(sizes[i].orbDiameterDp < sizes[i + 1].orbDiameterDp)
            assertTrue(sizes[i].iconSizeDp < sizes[i + 1].iconSizeDp)
            assertTrue(sizes[i].haloSizeDp < sizes[i + 1].haloSizeDp)
        }

        // Every (position x size) combination on Galaxy S23 preserves safe waveform height & margins.
        for (pos in OrbPositionOption.entries) {
            for (sz in OrbSizeOption.entries) {
                val m = OrbPlacementCalculator.compute(
                    option = pos,
                    sizeOption = sz,
                    contentHeightPx = contentHeight,
                    topInsetPx = topInset,
                    bottomInsetPx = bottomInset,
                    topBarHeightPx = topBarHeight,
                    density = density
                )
                assertEquals((sz.orbDiameterDp * density).toInt(), m.orbDiameterPx)
                assertTrue("Halo must stay wider than orb for $sz", m.haloSizePx > m.orbDiameterPx)
                assertTrue("Halo must fit 360dp S23 screen width for $sz", m.haloSizePx <= (320 * density).toInt())
                assertTrue("Waveform must remain visible for $pos/$sz", m.waveformHeightPx >= (96 * density).toInt())
                assertTrue("Bottom padding must remain safe for $pos/$sz", m.bottomPaddingPx >= (16 * density).toInt())
            }
        }

        // At OPTIMAL height, Default and Jumbo keep the same physical orb center height on S23.
        val defOpt = OrbPlacementCalculator.compute(
            OrbPositionOption.OPTIMAL, OrbSizeOption.DEFAULT, contentHeight, topInset, bottomInset, topBarHeight, density
        )
        val jumboOpt = OrbPlacementCalculator.compute(
            OrbPositionOption.OPTIMAL, OrbSizeOption.JUMBO, contentHeight, topInset, bottomInset, topBarHeight, density
        )
        val defCenterDp = (bottomInset + defOpt.bottomPaddingPx) / density + OrbSizeOption.DEFAULT.orbCenterFromBottomStageEndDp
        val jumboCenterDp = (bottomInset + jumboOpt.bottomPaddingPx) / density + OrbSizeOption.JUMBO.orbCenterFromBottomStageEndDp
        assertEquals(defCenterDp, jumboCenterDp, 1.5f)
    }
}
