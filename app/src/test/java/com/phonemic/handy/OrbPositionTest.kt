package com.phonemic.handy

import com.phonemic.handy.prefs.OrbPlacementCalculator
import com.phonemic.handy.prefs.OrbPositionOption
import com.phonemic.handy.prefs.OrbSizeOption
import com.phonemic.handy.prefs.StudioLayoutOption
import com.phonemic.handy.prefs.WhisperDockMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbPositionTest {

    @Test
    fun defaultsMatchOptimalHeightJumboSizeAndClassicLayout() {
        assertEquals(OrbPositionOption.OPTIMAL, OrbPositionOption.fromKey(null))
        assertEquals(OrbPositionOption.OPTIMAL, OrbPositionOption.fromKey(""))
        assertEquals(OrbPositionOption.OPTIMAL, OrbPositionOption.fromKey("unknown"))

        assertEquals(OrbSizeOption.JUMBO, OrbSizeOption.fromKey(null))
        assertEquals(OrbSizeOption.JUMBO, OrbSizeOption.fromKey("unknown"))
        // Backward-compatible migration for users who previously saved "default" (114 dp).
        assertEquals(OrbSizeOption.COMPACT, OrbSizeOption.fromKey("default"))
        assertEquals(OrbSizeOption.COMPACT, OrbSizeOption.fromKey("compact"))
        assertEquals(114f, OrbSizeOption.COMPACT.orbDiameterDp, 0.01f)
        assertEquals(204f, OrbSizeOption.JUMBO.orbDiameterDp, 0.01f)

        // Classic stays default layout until user switches manually in Settings.
        assertEquals(StudioLayoutOption.CLASSIC, StudioLayoutOption.fromKey(null))
        assertEquals(StudioLayoutOption.CLASSIC, StudioLayoutOption.fromKey("unknown"))
        assertEquals(StudioLayoutOption.FULL_WAVE, StudioLayoutOption.fromKey("full_wave"))
        assertEquals(StudioLayoutOption.HIGH_WAVE, StudioLayoutOption.fromKey("high_wave"))
        assertEquals(StudioLayoutOption.HORIZON, StudioLayoutOption.fromKey("horizon"))
    }

    @Test
    fun galaxyS23PresetsIncreaseHeightMonotonicallyAndHitTargetSweetSpot() {
        // Samsung Galaxy S23: 1080x2340 px @ density 3.0 (360x780 dp), 36 dp top bar inset, 24 dp gesture bar inset.
        val density = 3f
        val topInset = (36 * density).toInt()
        val bottomInset = (24 * density).toInt()
        val contentHeight = (720 * density).toInt()
        val contentWidth = (360 * density).toInt()
        val topBarHeight = (68 * density).toInt()

        val low = OrbPlacementCalculator.compute(
            option = OrbPositionOption.LOW,
            sizeOption = OrbSizeOption.COMPACT,
            contentHeightPx = contentHeight,
            contentWidthPx = contentWidth,
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
            topBarHeightPx = topBarHeight,
            density = density
        )
        val mid = OrbPlacementCalculator.compute(
            option = OrbPositionOption.MID,
            sizeOption = OrbSizeOption.COMPACT,
            contentHeightPx = contentHeight,
            contentWidthPx = contentWidth,
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
            topBarHeightPx = topBarHeight,
            density = density
        )
        val optimal = OrbPlacementCalculator.compute(
            option = OrbPositionOption.OPTIMAL,
            sizeOption = OrbSizeOption.COMPACT,
            contentHeightPx = contentHeight,
            contentWidthPx = contentWidth,
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
            topBarHeightPx = topBarHeight,
            density = density
        )
        val high = OrbPlacementCalculator.compute(
            option = OrbPositionOption.HIGH,
            sizeOption = OrbSizeOption.COMPACT,
            contentHeightPx = contentHeight,
            contentWidthPx = contentWidth,
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
            topBarHeightPx = topBarHeight,
            density = density
        )

        assertEquals((24 * density).toInt(), low.bottomPaddingPx)
        assertTrue(low.bottomPaddingPx < mid.bottomPaddingPx)
        assertTrue(mid.bottomPaddingPx < optimal.bottomPaddingPx)
        assertTrue(optimal.bottomPaddingPx < high.bottomPaddingPx)

        val orbCenterFromBottomDp = (bottomInset + optimal.bottomPaddingPx) / density + 112f
        assertEquals(780f * 0.345f, orbCenterFromBottomDp, 1.5f)
    }

    @Test
    fun newLayoutsNeverShrinkWaveformAcrossAllButtonHeightsAndSizes() {
        val density = 3f
        val topInset = (36 * density).toInt()
        val bottomInset = (24 * density).toInt()
        val contentHeight = (720 * density).toInt()
        val contentWidth = (360 * density).toInt()
        val topBarHeight = (68 * density).toInt()

        val unshrinkingLayouts = listOf(
            StudioLayoutOption.FULL_WAVE,
            StudioLayoutOption.HIGH_WAVE,
            StudioLayoutOption.HORIZON
        )

        for (layout in unshrinkingLayouts) {
            val baselineLow = OrbPlacementCalculator.compute(
                option = OrbPositionOption.LOW,
                sizeOption = OrbSizeOption.JUMBO,
                layoutOption = layout,
                contentHeightPx = contentHeight,
                contentWidthPx = contentWidth,
                topInsetPx = topInset,
                bottomInsetPx = bottomInset,
                topBarHeightPx = topBarHeight,
                density = density
            )
            // Must be large (>= 244 dp) at baseline.
            assertTrue("$layout must keep large waveform (>= 244dp)", baselineLow.waveformHeightPx >= (244 * density).toInt())

            for (pos in OrbPositionOption.entries) {
                for (sz in OrbSizeOption.entries) {
                    val m = OrbPlacementCalculator.compute(
                        option = pos,
                        sizeOption = sz,
                        layoutOption = layout,
                        contentHeightPx = contentHeight,
                        contentWidthPx = contentWidth,
                        topInsetPx = topInset,
                        bottomInsetPx = bottomInset,
                        topBarHeightPx = topBarHeight,
                        density = density
                    )
                    assertEquals(
                        "Waveform height must stay constant and never shrink for $layout/$pos/$sz",
                        baselineLow.waveformHeightPx,
                        m.waveformHeightPx
                    )
                }
            }
        }

        // Horizon layout reacts to orb size by widening waveOrbSpread as orb grows from Compact -> Jumbo.
        val horizonCompact = OrbPlacementCalculator.compute(
            OrbPositionOption.OPTIMAL, OrbSizeOption.COMPACT, StudioLayoutOption.HORIZON,
            contentHeight, contentWidth, topInset, bottomInset, topBarHeight, density
        )
        val horizonJumbo = OrbPlacementCalculator.compute(
            OrbPositionOption.OPTIMAL, OrbSizeOption.JUMBO, StudioLayoutOption.HORIZON,
            contentHeight, contentWidth, topInset, bottomInset, topBarHeight, density
        )
        assertTrue(horizonJumbo.waveOrbSpread > horizonCompact.waveOrbSpread)
        assertEquals(WhisperDockMode.BOTTOM_DOCK, horizonJumbo.whisperDockMode)

        // Low + Jumbo switches Whisper pill to BELOW_HEADER so it never overlaps tvOrbHint.
        val lowJumboFullWave = OrbPlacementCalculator.compute(
            OrbPositionOption.LOW, OrbSizeOption.JUMBO, StudioLayoutOption.FULL_WAVE,
            contentHeight, contentWidth, topInset, bottomInset, topBarHeight, density
        )
        assertEquals(WhisperDockMode.BELOW_HEADER, lowJumboFullWave.whisperDockMode)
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
            sizeOption = OrbSizeOption.JUMBO,
            layoutOption = StudioLayoutOption.FULL_WAVE,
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
            sizeOption = OrbSizeOption.JUMBO,
            layoutOption = StudioLayoutOption.FULL_WAVE,
            contentHeightPx = threeBtnContent,
            topInsetPx = topInset,
            bottomInsetPx = threeBtnBottom,
            topBarHeightPx = topBarHeight,
            density = density
        )

        assertEquals(
            gestureBottom + gestureMetrics.bottomPaddingPx,
            threeBtnBottom + threeBtnMetrics.bottomPaddingPx
        )
    }

    @Test
    fun allSixtyFourCombinationsStaySafeOnGalaxyS23AndCompactWindows() {
        val density = 3f
        for (contentDp in listOf(720, 480)) {
            val contentH = (contentDp * density).toInt()
            val contentW = (360 * density).toInt()
            for (layout in StudioLayoutOption.entries) {
                for (pos in OrbPositionOption.entries) {
                    for (sz in OrbSizeOption.entries) {
                        val m = OrbPlacementCalculator.compute(
                            option = pos,
                            sizeOption = sz,
                            layoutOption = layout,
                            contentHeightPx = contentH,
                            contentWidthPx = contentW,
                            topInsetPx = (36 * density).toInt(),
                            bottomInsetPx = (24 * density).toInt(),
                            topBarHeightPx = (68 * density).toInt(),
                            density = density
                        )
                        assertEquals((sz.orbDiameterDp * density).toInt(), m.orbDiameterPx)
                        assertTrue(m.haloSizePx > m.orbDiameterPx)
                        assertTrue(m.waveformHeightPx >= (96 * density).toInt())
                        assertTrue(m.bottomPaddingPx >= (16 * density).toInt())
                    }
                }
            }
        }
    }
}
