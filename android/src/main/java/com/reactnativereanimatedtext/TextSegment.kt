/*
 * Custom
 *
 * One piece of text on screen during a transition, with its own timeline. Mirrors
 * JBTextSegment in ios/JBTextTransitionAnimator.mm.
 */

package com.reactnativereanimatedtext

import android.graphics.RectF
import android.graphics.RenderNode
import android.os.Build
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.max

internal const val INVISIBLE_OPACITY = 0.01f

internal enum class SegmentRole {
  SETTLE,
  LEAVE,
}

/** A slide that starts later (a delayed change), on top of what the segment is doing. */
internal data class Slide(val x: Float, val y: Float, val startMs: Long, val duration: Double)

@RequiresApi(Build.VERSION_CODES.Q)
internal class TextSegment(
    val node: RenderNode,
    /** Glyph bounds at rest, in view coordinates. */
    var restRect: RectF,
    /** Range in the text this segment belongs to. */
    var range: IntRange,
    val maxBlur: Float,
    /** The glyphs and colour drawn; equal ones can reuse the node. */
    val text: String,
    val color: Int,
) {
  var isHurrying = false
  /** Moves the recorded node to its current rest position. */
  var shiftX = 0f
  var shiftY = 0f
  var role = SegmentRole.SETTLE
  var from = SegmentLook()
  var drift = 0f
  var minScale = 1f
  var hasBlur = maxBlur > 0
  var startMs = 0L
  var duration = 0.0
  /** A staggered leave: the segment carries on as it is until [leaveStartMs], then leaves. */
  var hasPendingLeave = false
  var leaveStartMs = 0L
  var leaveDuration = 0.0
  /**
   * For an arriving segment: the leaving segment it replaces in its slot, while that one is
   * still on screen. Never a strong link to older generations: cleared when this segment
   * leaves, and when the partner is gone ([TextTransitionAnimator] `releaseStalePartners`); iOS's is
   * weak. Otherwise every replaced generation (its RenderNode and the old-text node it draws)
   * stays reachable while changes keep coming (roll, scope all: native heap grew without bound).
   */
  var partner: TextSegment? = null
  /**
   * Leaving segments never move sideways: they rise/fade from where they were when they were
   * told to leave, even while still waiting for their turn. NaN: not fixed.
   */
  var fixedTranslateX = Float.NaN

  private var slides = emptyList<Slide>()

  /** Where the glyphs are at [time], ignoring their rise. */
  fun rectAt(time: Long) = RectF(restRect).apply { offset(lookAt(time).translateX, 0f) }

  private fun totalMs(duration: Double) = (TextTransitionTiming.totalTime(duration) * 1000).toLong()

  val endMs: Long
    get() =
        if (hasPendingLeave) leaveStartMs + totalMs(leaveDuration)
        else slides.fold(startMs + totalMs(duration)) { end, slide -> max(end, slide.startMs + totalMs(slide.duration)) }

  private fun baseLookAt(nowMs: Long): SegmentLook {
    val elapsed = (nowMs - startMs) / 1000.0
    val p = if (nowMs >= startMs + totalMs(duration)) 1f else TextTransitionTiming.progress(elapsed, duration)
    val look =
        if (role == SegmentRole.LEAVE) TextTransitionTiming.leave(from, p, drift, minScale, hasBlur)
        else TextTransitionTiming.settle(from, p)
    return slides.fold(look) { moved, slide ->
      val left =
          if (nowMs >= slide.startMs + totalMs(slide.duration)) 0f
          else 1 - TextTransitionTiming.progress((nowMs - slide.startMs) / 1000.0, slide.duration)
      moved.copy(translateX = moved.translateX + slide.x * left, translateY = moved.translateY + slide.y * left)
    }
  }

  fun lookAt(nowMs: Long): SegmentLook {
    val look =
        if (hasPendingLeave && nowMs >= leaveStartMs) {
          val elapsed = (nowMs - leaveStartMs) / 1000.0
          val p = if (nowMs >= endMs) 1f else TextTransitionTiming.progress(elapsed, leaveDuration)
          TextTransitionTiming.leave(baseLookAt(leaveStartMs), p, drift, minScale, hasBlur)
        } else {
          baseLookAt(nowMs)
        }
    return if (fixedTranslateX.isNaN()) look else look.copy(translateX = fixedTranslateX)
  }

  fun isLeavingAt(nowMs: Long) = role == SegmentRole.LEAVE || (hasPendingLeave && nowMs >= leaveStartMs)

  /**
   * Arriving and not started yet (staggered or delayed): invisible, waiting for its turn. A
   * kept segment waiting for a delayed start is visible (the old text), so it isn't waiting.
   */
  fun isWaitingAt(nowMs: Long) =
      role == SegmentRole.SETTLE && !hasPendingLeave && startMs > nowMs && from.opacity <= INVISIBLE_OPACITY

  fun start(role: SegmentRole, from: SegmentLook, nowMs: Long, duration: Double) {
    this.role = role
    this.from = from
    this.startMs = nowMs
    this.duration = duration
    this.slides = emptyList()
    this.hasPendingLeave = false
  }

  /**
   * Slides from ([x], [y]) away to its rest position at [startMs] (in the future); until then it
   * carries on as it is, that far away.
   */
  fun slideFrom(x: Float, y: Float, startMs: Long, duration: Double, nowMs: Long) {
    val running = slides.filter { it.startMs + totalMs(it.duration) > nowMs }
    val last = running.lastOrNull()
    slides =
        // Another change in the same delay: one slide.
        if (last != null && last.startMs > nowMs) running.dropLast(1) + last.copy(x = last.x + x, y = last.y + y)
        else running + Slide(x, y, startMs, duration)
  }

  /** Takes over the timeline of [segment] (the same glyphs, drawn differently). */
  fun carryOnFrom(segment: TextSegment) {
    start(segment.role, segment.from, segment.startMs, segment.duration)
    slides = segment.slides
  }

  /** Leaves at [timeMs] (in the future) from whatever it looks like then. */
  fun leaveAt(timeMs: Long, duration: Double) {
    hasPendingLeave = true
    leaveStartMs = timeMs
    leaveDuration = duration
  }

  fun shift(dx: Float, dy: Float) {
    shiftX += dx
    shiftY += dy
    restRect.offset(dx, dy)
  }
}

internal fun SegmentLook.isAtRest() =
    abs(translateX) < 0.01f && abs(translateY) < 0.01f && abs(scale - 1) < 0.001f && abs(opacity - 1) < 0.001f && blur < 0.001f
