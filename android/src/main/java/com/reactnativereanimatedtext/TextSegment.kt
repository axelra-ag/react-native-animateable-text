/*
 * Custom
 *
 * One piece of text on screen during a transition, with its own timeline. Mirrors
 * JBTextSegment in ios/JBTextTransitionAnimator.mm.
 */

package com.reactnativereanimatedtext

import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.RenderNode
import android.os.Build
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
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

/** What a piece of text looks like: its glyphs, and the paint its spans draw them with. */
internal data class TextAppearance(val glyphs: String, val style: List<Any?>) {
  companion object {
    val NONE = TextAppearance("", emptyList())

    @RequiresApi(Build.VERSION_CODES.Q)
    fun of(text: CharSequence, range: IntRange, basePaint: TextPaint): TextAppearance {
      val paint = TextPaint(basePaint)
      if (text is Spanned) {
        text.getSpans(range.first, range.first + 1, CharacterStyle::class.java).forEach { it.updateDrawState(paint) }
      }
      val style =
          paint.run {
            listOf(
                color, bgColor, textSize, typeface, letterSpacing, flags, textSkewX, textScaleX, fontFeatureSettings,
                shadowLayerRadius, shadowLayerDx, shadowLayerDy, shadowLayerColor)
          }
      return TextAppearance(text.substring(range.first, range.last + 1), style)
    }
  }
}

@RequiresApi(Build.VERSION_CODES.Q)
internal class TextSegment(
    node: RenderNode,
    /** Null: no blur. */
    private var blurred: BlurredGlyphs?,
    /** How far the text was from the view's origin when [blurred] was made. */
    private var textX: Float,
    private var textY: Float,
    /** Glyph bounds at rest, in view coordinates. */
    var restRect: RectF,
    /** Range in the text this segment belongs to. */
    var range: IntRange,
    maxBlur: Float,
    appearance: TextAppearance,
) {
  /** Its glyphs, sharp. */
  var node = node
    private set
  /** Per blur level, recorded when it is first shown. */
  private var blurredNodes = arrayOfNulls<RenderNode>(BLUR_LEVELS)

  var maxBlur = maxBlur
    private set
  /** The glyphs and style drawn; equal ones can reuse the node. */
  var appearance = appearance
    private set
  /** The text got another size after the node was recorded ([zoomBy]). */
  var zoom = 1f
    private set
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
  /** What a staggered leave starts from, once it has. */
  private var leaveLook: SegmentLook? = null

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
          val from = leaveLook ?: baseLookAt(leaveStartMs).also { leaveLook = it }
          TextTransitionTiming.leave(from, p, drift, minScale, hasBlur)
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
    this.leaveLook = null
  }

  /**
   * Slides from ([x], [y]) away to its rest position at [startMs] (in the future); until then it
   * carries on as it is, that far away.
   */
  fun slideFrom(x: Float, y: Float, startMs: Long, duration: Double, nowMs: Long) {
    leaveLook = null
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
    leaveLook = null
  }

  /** Leaves at [timeMs] (in the future) from whatever it looks like then. */
  fun leaveAt(timeMs: Long, duration: Double) {
    hasPendingLeave = true
    leaveLook = null
    leaveStartMs = timeMs
    leaveDuration = duration
  }

  /** The timeline starts [lateMs] later than planned. */
  fun postponeBy(lateMs: Long) {
    leaveLook = null
    startMs += lateMs
    leaveStartMs += lateMs
    slides = slides.map { it.copy(startMs = it.startMs + lateMs) }
  }

  /** Shows what [segment] shows, on its own timeline. */
  fun show(segment: TextSegment) {
    node = segment.node
    blurred = segment.blurred
    textX = segment.textX
    textY = segment.textY
    blurredNodes = segment.blurredNodes
    restRect = segment.restRect
    maxBlur = segment.maxBlur
    appearance = segment.appearance
    shiftX = 0f
    shiftY = 0f
    zoom = 1f
  }

  /** The text is [factor] times as large now: so is what still shows of the old one. */
  fun zoomBy(factor: Float) {
    val centerX = node.left + node.pivotX + shiftX
    val centerY = node.top + node.pivotY + shiftY
    shiftX += centerX * (factor - 1)
    shiftY += centerY * (factor - 1)
    restRect.set(restRect.left * factor, restRect.top * factor, restRect.right * factor, restRect.bottom * factor)
    drift *= factor
    fixedTranslateX *= factor
    zoom *= factor
  }

  /**
   * Draws the segment as [look]. Its sharp glyphs are always drawn along: Android empties a node
   * that isn't drawn in a frame, and these can't be recorded again.
   */
  fun draw(canvas: Canvas, look: SegmentLook) {
    val level = if (blurred == null) 0 else blurLevel(look.blur, maxBlur)
    if (look.opacity <= INVISIBLE_OPACITY || level > 0) {
      node.alpha = 0f
      canvas.drawRenderNode(node)
      if (look.opacity <= INVISIBLE_OPACITY) return
    }
    val drawn = if (level > 0) blurredNode(level) else node
    drawn.translationX = shiftX + look.translateX
    drawn.translationY = shiftY + look.translateY
    drawn.scaleX = look.scale * zoom
    drawn.scaleY = look.scale * zoom
    drawn.alpha = look.opacity
    canvas.drawRenderNode(drawn)
  }

  private fun blurredNode(level: Int): RenderNode {
    val blurredNode = blurredNodes[level] ?: node.emptyCopy().also { blurredNodes[level] = it }
    if (!blurredNode.hasDisplayList()) {
      val recording = blurredNode.beginRecording()
      recording.translate(textX - node.left, textY - node.top)
      blurred?.draw(recording, level, maxBlur)
      blurredNode.endRecording()
    }
    return blurredNode
  }

  /** Frees what it draws now, not at the next GC. */
  fun discard() {
    node.discardDisplayList()
    for (node in blurredNodes) node?.discardDisplayList()
  }

  fun shift(dx: Float, dy: Float) {
    shiftX += dx
    shiftY += dy
    restRect.offset(dx, dy)
  }
}

/** Another node in the same place. */
@RequiresApi(Build.VERSION_CODES.Q)
private fun RenderNode.emptyCopy(): RenderNode {
  val copy = RenderNode("JBBlurredText")
  copy.setPosition(left, top, right, bottom)
  copy.pivotX = pivotX
  copy.pivotY = pivotY
  // It blurs as one glyph does: fading needs no offscreen pass.
  copy.setHasOverlappingRendering(false)
  return copy
}

internal fun SegmentLook.isAtRest() =
    abs(translateX) < 0.01f && abs(translateY) < 0.01f && abs(scale - 1) < 0.001f && abs(opacity - 1) < 0.001f && blur < 0.001f
