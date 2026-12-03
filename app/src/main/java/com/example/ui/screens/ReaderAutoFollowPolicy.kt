package com.example.ui.screens

import androidx.compose.runtime.Immutable
import com.example.domain.PlaybackStatus
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Exact vertical position of the currently spoken word's line inside its LazyColumn item.
 * Shared with the single auto-scroll coordinator in [ReaderScreen] so paragraph transitions
 * and long-paragraph line-by-line tracking never compete.
 */
@Immutable
internal data class ActiveReadingLineAnchor(
    val paragraphIndex: Int,
    val lineIndex: Int,
    val lineTopInItemPx: Float,
    val lineBottomInItemPx: Float
)

/**
 * Keeps playback-driven scrolling separate from the playback state itself.
 * Only active playback may move the reader automatically.
 */
internal fun shouldAutoFollowPlayback(
    status: PlaybackStatus,
    isAutoFollowEnabled: Boolean
): Boolean = status == PlaybackStatus.PLAYING && isAutoFollowEnabled

/**
 * Do not move the list via full item jump when the active paragraph is already on screen.
 */
internal fun shouldScrollToParagraph(
    targetItemIndex: Int,
    visibleItemIndices: Set<Int>
): Boolean = targetItemIndex >= 0 && targetItemIndex !in visibleItemIndices

/**
 * Smoothly clamps the collapsible top-bar translation offset without shifting LazyColumn layout.
 */
internal fun computeCollapsedTopBarOffsetPx(
    currentOffsetPx: Float,
    scrollDeltaY: Float,
    maxCollapsePx: Float,
    isPinnedOpen: Boolean
): Float {
    if (maxCollapsePx <= 0f || isPinnedOpen) return 0f
    return (currentOffsetPx + scrollDeltaY).coerceIn(-maxCollapsePx, 0f)
}

/**
 * Computes scroll adjustment (in px) to keep an already-visible active paragraph in the upper third
 * of the viewport without vibrating on minor sentence advances inside the same paragraph.
 */
internal fun computeUpperThirdScrollAdjustmentPx(
    itemOffsetPx: Int,
    viewportHeightPx: Int,
    topReservedPx: Int
): Int {
    if (viewportHeightPx <= 0) return 0
    val desiredTopPx = (viewportHeightPx * 0.16f).roundToInt().coerceAtLeast(topReservedPx)
    val upperComfortBoundPx = (viewportHeightPx * 0.45f).roundToInt().coerceAtLeast(desiredTopPx + 1)
    return when {
        itemOffsetPx < topReservedPx -> itemOffsetPx - desiredTopPx
        itemOffsetPx > upperComfortBoundPx -> itemOffsetPx - desiredTopPx
        else -> 0
    }
}

/**
 * Line-aware comfort-zone scroll adjustment (in px) for the active spoken line inside a visible
 * paragraph item. Ensures long multi-line paragraphs smoothly keep the spoken line in the reading
 * zone without jittering while the line remains comfortably inside [triggerTopPx .. triggerBottomPx].
 */
internal fun computeSmartAutoScrollAdjustmentPx(
    itemOffsetPx: Int,
    lineTopInItemPx: Float?,
    lineBottomInItemPx: Float?,
    viewportHeightPx: Int,
    topReservedPx: Int,
    bottomReservedPx: Int
): Int {
    if (viewportHeightPx <= 0) return 0
    if (lineTopInItemPx == null || lineBottomInItemPx == null || !lineTopInItemPx.isFinite() || !lineBottomInItemPx.isFinite()) {
        return computeUpperThirdScrollAdjustmentPx(
            itemOffsetPx = itemOffsetPx,
            viewportHeightPx = viewportHeightPx,
            topReservedPx = topReservedPx
        )
    }

    val safeTop = topReservedPx.coerceIn(0, viewportHeightPx / 2)
    val safeBottomLimit = (viewportHeightPx - bottomReservedPx.coerceAtLeast(0))
        .coerceAtLeast(safeTop + 60)
    val usableHeight = (safeBottomLimit - safeTop).coerceAtLeast(60)

    val comfortTopPx = safeTop + (usableHeight * 0.16f).roundToInt()
    val triggerTopPx = safeTop + 8
    val triggerBottomPx = safeBottomLimit - (usableHeight * 0.24f).roundToInt()
        .coerceAtLeast(0)

    val lineViewportTop = (itemOffsetPx + lineTopInItemPx).roundToInt()
    val lineViewportBottom = (itemOffsetPx + lineBottomInItemPx).roundToInt()

    return when {
        lineViewportTop < triggerTopPx -> lineViewportTop - comfortTopPx
        lineViewportBottom > triggerBottomPx -> lineViewportTop - comfortTopPx
        else -> 0
    }
}

/**
 * Calibrates scroll animation duration against playback speed and scroll distance so fast speech
 * never outruns the viewport while calm reading retains smooth eye tracking.
 */
internal fun computeSmartScrollDurationMs(
    scrollDistancePx: Float,
    playbackSpeed: Float
): Int {
    val absDist = abs(scrollDistancePx)
    if (absDist < 1f) return 0
    val baseMs = (160f + absDist * 0.32f).coerceIn(170f, 360f)
    val speedFactor = playbackSpeed.coerceIn(0.65f, 2.0f)
    return (baseMs / speedFactor).roundToInt().coerceIn(110, 420)
}

/**
 * Returns true when the active paragraph is clearly visible within the viewport bounds
 * so a suspended auto-follow pill can hide once the user scrolls back manually.
 */
internal fun isParagraphComfortablyVisible(
    activeParagraphIndex: Int,
    visibleItemsOffsetsAndSizes: List<Triple<Int, Int, Int>>,
    viewportHeightPx: Int,
    topReservedPx: Int
): Boolean {
    if (activeParagraphIndex < 0 || viewportHeightPx <= 0) return false
    val match = visibleItemsOffsetsAndSizes.firstOrNull { it.first == activeParagraphIndex } ?: return false
    val top = match.second
    val bottom = top + match.third
    return bottom > topReservedPx && top < (viewportHeightPx * 0.85f)
}
