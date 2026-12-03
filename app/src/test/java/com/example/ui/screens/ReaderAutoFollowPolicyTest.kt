package com.example.ui.screens

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import com.example.domain.PlaybackStatus
import com.example.ui.theme.InkBackgroundDark
import com.example.ui.theme.InkSurfaceDark
import com.example.ui.theme.InkSurfaceVariantDark
import com.example.ui.theme.OnInkDark
import com.example.ui.theme.OnInkVariantDark
import com.example.ui.theme.OnPaperLight
import com.example.ui.theme.OnPaperVariantLight
import com.example.ui.theme.OnReaderSageAccentDark
import com.example.ui.theme.OnReaderSageAccentLight
import com.example.ui.theme.PaperBackgroundLight
import com.example.ui.theme.PaperSurfaceLight
import com.example.ui.theme.ReaderActiveParagraphBgDark
import com.example.ui.theme.ReaderActiveParagraphBgLight
import com.example.ui.theme.ReaderSageAccentDark
import com.example.ui.theme.ReaderSageAccentLight
import com.example.ui.theme.ReaderTranslationTextDark
import com.example.ui.theme.ReaderTranslationTextLight
import com.example.ui.theme.WordHighlightBgDark
import com.example.ui.theme.WordHighlightBgLight
import com.example.ui.theme.WordReadHighlightBgDark
import com.example.ui.theme.WordReadHighlightBgLight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

class ReaderAutoFollowPolicyTest {

    @Test
    fun `auto follow is enabled only while playing and following is enabled`() {
        assertTrue(shouldAutoFollowPlayback(PlaybackStatus.PLAYING, true))
        assertFalse(shouldAutoFollowPlayback(PlaybackStatus.PAUSED, true))
        assertFalse(shouldAutoFollowPlayback(PlaybackStatus.BUFFERING, true))
        assertFalse(shouldAutoFollowPlayback(PlaybackStatus.IDLE, true))
        assertFalse(shouldAutoFollowPlayback(PlaybackStatus.PLAYING, false))
    }

    @Test
    fun `visible active paragraph does not trigger a scroll`() {
        assertFalse(shouldScrollToParagraph(3, setOf(1, 2, 3, 4)))
    }

    @Test
    fun `off screen active paragraph triggers a scroll`() {
        assertTrue(shouldScrollToParagraph(8, setOf(1, 2, 3, 4)))
    }

    @Test
    fun `invalid paragraph index never triggers a scroll`() {
        assertFalse(shouldScrollToParagraph(-1, setOf(0, 1)))
    }

    @Test
    fun `collapsible top bar clamps smoothly between hidden and visible and pins open when needed`() {
        assertEquals(-40f, computeCollapsedTopBarOffsetPx(0f, -40f, 114f, isPinnedOpen = false), 0.01f)
        assertEquals(-114f, computeCollapsedTopBarOffsetPx(-90f, -50f, 114f, isPinnedOpen = false), 0.01f)
        assertEquals(0f, computeCollapsedTopBarOffsetPx(-30f, 80f, 114f, isPinnedOpen = false), 0.01f)
        assertEquals(0f, computeCollapsedTopBarOffsetPx(-80f, -20f, 114f, isPinnedOpen = true), 0.01f)
    }

    @Test
    fun `upper third adjustment does not jitter when paragraph is already in upper comfort band`() {
        val adjustment = computeUpperThirdScrollAdjustmentPx(
            itemOffsetPx = 220,
            viewportHeightPx = 1000,
            topReservedPx = 120
        )
        assertEquals(0, adjustment)

        val lowerAdjustment = computeUpperThirdScrollAdjustmentPx(
            itemOffsetPx = 680,
            viewportHeightPx = 1000,
            topReservedPx = 120
        )
        assertTrue("Paragraph below upper comfort zone should scroll upward", lowerAdjustment > 0)
    }

    @Test
    fun `smart line auto scroll avoids jitter in comfort zone and advances on long multi-line paragraphs`() {
        val stable = computeSmartAutoScrollAdjustmentPx(
            itemOffsetPx = 120,
            lineTopInItemPx = 240f,
            lineBottomInItemPx = 280f,
            viewportHeightPx = 1000,
            topReservedPx = 120,
            bottomReservedPx = 80
        )
        assertEquals(0, stable)

        val scrollDown = computeSmartAutoScrollAdjustmentPx(
            itemOffsetPx = -300,
            lineTopInItemPx = 1080f,
            lineBottomInItemPx = 1125f,
            viewportHeightPx = 1000,
            topReservedPx = 120,
            bottomReservedPx = 80
        )
        assertTrue("Bottom spoken line in tall paragraph must advance viewport down", scrollDown > 300)

        val scrollUp = computeSmartAutoScrollAdjustmentPx(
            itemOffsetPx = -100,
            lineTopInItemPx = 140f,
            lineBottomInItemPx = 180f,
            viewportHeightPx = 1000,
            topReservedPx = 120,
            bottomReservedPx = 80
        )
        assertTrue("Line above top reserved inset must scroll backward", scrollUp < 0)
    }

    @Test
    fun `smart scroll duration scales faster at higher speech speeds without snapping`() {
        val normalMs = computeSmartScrollDurationMs(scrollDistancePx = 280f, playbackSpeed = 0.92f)
        val fastMs = computeSmartScrollDurationMs(scrollDistancePx = 280f, playbackSpeed = 1.75f)
        val slowMs = computeSmartScrollDurationMs(scrollDistancePx = 280f, playbackSpeed = 0.70f)
        assertTrue(fastMs < normalMs)
        assertTrue(normalMs < slowMs)
        assertTrue(fastMs in 110..420)
        assertTrue(slowMs in 110..420)
    }

    @Test
    fun `paragraph visibility helper detects when user scrolls back to active item`() {
        val visible = listOf(Triple(2, 150, 260), Triple(3, 430, 280))
        assertTrue(isParagraphComfortablyVisible(2, visible, viewportHeightPx = 1000, topReservedPx = 120))
        assertFalse(isParagraphComfortablyVisible(5, visible, viewportHeightPx = 1000, topReservedPx = 120))
    }

    @Test
    fun `reader theme tokens and cumulative orange word highlights satisfy minimum WCAG 4_5 to 1 contrast`() {
        assertTrue(contrastRatio(OnInkVariantDark, InkSurfaceDark) >= 4.5)
        assertTrue(contrastRatio(OnInkVariantDark, InkSurfaceVariantDark) >= 4.5)
        assertTrue(contrastRatio(ReaderTranslationTextDark, InkBackgroundDark) >= 4.5)
        assertTrue(contrastRatio(ReaderSageAccentDark, OnReaderSageAccentDark) >= 4.5)
        assertTrue(contrastRatio(ReaderSageAccentDark, InkSurfaceDark) >= 4.5)

        assertTrue(contrastRatio(OnPaperVariantLight, PaperSurfaceLight) >= 4.5)
        assertTrue(contrastRatio(ReaderTranslationTextLight, PaperBackgroundLight) >= 4.5)
        assertTrue(contrastRatio(ReaderSageAccentLight, OnReaderSageAccentLight) >= 4.5)

        val lightActiveSurface = ReaderActiveParagraphBgLight.compositeOver(PaperBackgroundLight)
        val lightReadBg = WordReadHighlightBgLight.compositeOver(lightActiveSurface)
        val lightCurrentBg = WordHighlightBgLight.compositeOver(lightActiveSurface)
        assertTrue(contrastRatio(OnPaperLight, lightReadBg) >= 4.5)
        assertTrue(contrastRatio(OnPaperLight, lightCurrentBg) >= 4.5)

        val darkActiveSurface = ReaderActiveParagraphBgDark.compositeOver(InkBackgroundDark)
        val darkReadBg = WordReadHighlightBgDark.compositeOver(darkActiveSurface)
        val darkCurrentBg = WordHighlightBgDark.compositeOver(darkActiveSurface)
        assertTrue(contrastRatio(OnInkDark, darkReadBg) >= 4.5)
        assertTrue(contrastRatio(OnInkDark, darkCurrentBg) >= 4.5)

        assertTrue(WordHighlightBgLight.alpha > WordReadHighlightBgLight.alpha)
        assertTrue(WordHighlightBgDark.alpha > WordReadHighlightBgDark.alpha)
    }

    private fun contrastRatio(first: Color, second: Color): Double {
        val l1 = first.luminance().toDouble()
        val l2 = second.luminance().toDouble()
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }
}
