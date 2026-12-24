/*
 * Custom
 *
 * Glyphs drawn blurred. The blur is part of how the font cache renders a glyph (as in a text
 * shadow), so a blurred digit costs what a sharp one does: no offscreen pass, in any frame.
 */

package com.reactnativereanimatedtext

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.RectF
import android.os.Build
import android.text.Layout
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.ReplacementSpan
import androidx.annotation.RequiresApi
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Index 0 is sharp; the rest are increasingly blurred. */
internal const val BLUR_LEVELS = 4

/** Of the tent that iOS blurs with at half size (`blurredCopies`), so both look the same. */
private fun blurWidth(level: Int, maxSigma: Float): Int {
  val sigma = maxSigma * level / (BLUR_LEVELS - 1) / 2
  return max(2, sqrt(3 * sigma * sigma + 1).toInt())
}

/** A light blur (roll) is the same at several levels: those are one level. */
internal fun blurLevel(amount: Float, maxSigma: Float): Int {
  if (maxSigma <= 0f) return 0
  var level = (amount * (BLUR_LEVELS - 1)).roundToInt().coerceIn(0, BLUR_LEVELS - 1)
  while (level > 1 && blurWidth(level, maxSigma) == blurWidth(level - 1, maxSigma)) level--
  return level
}

private val blurFilters = HashMap<Int, BlurMaskFilter>()

private fun blurFilter(level: Int, maxSigma: Float): BlurMaskFilter {
  val width = blurWidth(level, maxSigma)
  return blurFilters.getOrPut(width) {
    val sigma = 2 * sqrt((width * width - 1) / 3f)
    // Android turns the radius back into a sigma: 0.57735 * radius + 0.5.
    BlurMaskFilter((sigma - 0.5f) / 0.57735f, BlurMaskFilter.Blur.NORMAL)
  }
}

/** Glyphs of one line, one direction and one style, placed as their Layout places them. */
private class GlyphRun(
    val start: Int,
    val end: Int,
    val lineStart: Int,
    val lineEnd: Int,
    val isRtl: Boolean,
    val x: Float,
    val baseline: Float,
)

/**
 * The glyphs of [range] on their own: cut out of their line, a blur would lose its edges and take
 * in its neighbours'. Keeps nothing of [layout], which TextView reuses for its next text.
 */
@RequiresApi(Build.VERSION_CODES.Q)
internal class BlurredGlyphs(
    layout: Layout,
    originX: Float,
    originY: Float,
    range: IntRange,
    /** Of [range]. */
    rect: RectF,
    private val paint: TextPaint,
) {
  private val text = layout.text
  private val runs = mutableListOf<GlyphRun>()

  init {
    val end = range.last + 1
    var start = range.first
    while (start < end) {
      val line = layout.getLineForOffset(start)
      val isRtl = layout.isRtlCharAt(start)
      var runEnd = min(end, layout.getLineEnd(line))
      if (runEnd - start > 1) {
        if (text is Spanned) runEnd = text.nextSpanTransition(start, runEnd, CharacterStyle::class.java)
        runEnd = (start + 1 until runEnd).firstOrNull { layout.isRtlCharAt(it) != isRtl } ?: runEnd
      }
      val isWholeRange = start == range.first && runEnd == end
      val runRect = if (isWholeRange) rect else textRect(layout, originX, originY, start until runEnd)
      runs.add(
          GlyphRun(
              start,
              runEnd,
              layout.getLineStart(line),
              layout.getLineEnd(line),
              isRtl,
              runRect.left,
              originY + layout.getLineBaseline(line)))
      start = runEnd
    }
  }

  fun draw(canvas: Canvas, level: Int, maxSigma: Float) {
    val runPaint = TextPaint()
    for (run in runs) {
      runPaint.set(paint)
      if (text is Spanned) {
        val spans = text.getSpans(run.start, run.end, CharacterStyle::class.java)
        if (spans.any { it is ReplacementSpan }) continue
        for (span in spans) span.updateDrawState(runPaint)
      }
      runPaint.maskFilter = blurFilter(level, maxSigma)
      canvas.drawTextRun(
          text, run.start, run.end, run.lineStart, run.lineEnd, run.x, run.baseline + runPaint.baselineShift, run.isRtl, runPaint)
    }
  }
}
