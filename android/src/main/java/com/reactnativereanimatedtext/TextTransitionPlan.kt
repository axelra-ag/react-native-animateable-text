/*
 * Custom
 *
 * Pure Kotlin (no Android APIs) so it runs in JVM unit tests. Mirrors
 * ios/JBTextTransitionPlan.mm; both must pass fixtures/text-transitions.tsv.
 */

package com.reactnativereanimatedtext

import java.text.BreakIterator

enum class TextTransitionMode {
  NONE,
  NUMERIC,
  BLUR,
  FADE,
  /** Numeric's segmentation and slots with its own look (short rise, no shrink, staggered). */
  ROLL;

  /** Roll shares numeric's segmentation, slots and fallbacks. */
  val isNumeric: Boolean
    get() = this == NUMERIC || this == ROLL

  companion object {
    fun fromString(value: String?): TextTransitionMode =
        when (value) {
          "numeric" -> NUMERIC
          "blur" -> BLUR
          "fade" -> FADE
          "roll" -> ROLL
          else -> NONE
        }
  }
}

/** What animates as one piece. */
enum class TextTransitionUnit {
  /** Graphemes; joining scripts (Arabic) grouped into words. */
  AUTO,
  /** Whitespace-separated words, every script. */
  WORD,
  /** The entire text. */
  WHOLE;

  companion object {
    fun fromString(value: String?): TextTransitionUnit =
        when (value) {
          "word" -> WORD
          "whole" -> WHOLE
          else -> AUTO
        }
  }
}

/**
 * Which segments are replaced on a change. JS sends `all` for roll and `changed` for the other
 * types unless told otherwise.
 */
enum class TextTransitionScope {
  /** Every segment, unchanged ones too. */
  ALL,
  /** The number: everything but a shared non-digit prefix and suffix (labels like "SAR "). */
  NUMBERS,
  /** Only segments that changed. */
  CHANGED;

  companion object {
    fun fromString(value: String?): TextTransitionScope =
        when (value) {
          "numbers" -> NUMBERS
          "changed" -> CHANGED
          else -> ALL
        }
  }
}

/**
 * What a text change does. Decided by the view ([JBAnimatedTextView] `applyChange`); pure so both platforms share fixtures/text-change-decisions.tsv. Mirrors
 * `JBTextChangeDecision` in ios/JBTextTransitionPlan.h.
 */
enum class TextChangeDecision {
  /** Nothing is running and the change doesn't animate: RN's text swaps at once. */
  INSTANT,
  /** Runs contentTransition with its own clock (stagger wave, delay); retargets a running one. */
  START,
  /**
   * Roll throttle: the segments keep showing the old text until the running transition has
   * landed, then one transition (the held change's, which is allowed) runs to the latest text.
   */
  HOLD,
  /** The running transition is still in its delay: re-aim it at the new text, keep its start. */
  JOIN,
  /**
   * The change may not animate (transitionKey unchanged, or contentTransition 'none') but a
   * transition is running: re-aim it at the new text and keep its end. Never starts anything.
   */
  LAND;

  companion object {
    /**
     * Whether a text change may animate: contentTransition isn't 'none' and, with a
     * transitionKey (null: none), the key differs from the key at the previous text change.
     */
    fun changeAnimates(mode: TextTransitionMode, key: String?, keyAtLastChange: String?): Boolean =
        mode != TextTransitionMode.NONE && (key == null || key != keyAtLastChange)

    /**
     * [isRunning]: a transition (a change or the reveal) is on screen; [isWaitingToStart]: it
     * is still in its delay; [hasHeldChange]: a change is held back by the roll throttle;
     * [isTooSoon]: the running transition started less than its minimum interval ago.
     */
    fun decide(
        animates: Boolean,
        isRunning: Boolean,
        isWaitingToStart: Boolean,
        hasHeldChange: Boolean,
        isTooSoon: Boolean,
    ): TextChangeDecision =
        when {
          !isRunning -> if (animates) START else INSTANT
          // A held change is an allowed one: whatever follows joins it, and it starts once (to
          // the latest text) when the running transition has landed.
          hasHeldChange -> HOLD
          // Nothing has moved yet: re-aim, keep the start (allowed or not).
          isWaitingToStart -> JOIN
          // Not allowed to animate: re-aim the running transition, keep its end. Never held, so
          // a running transition is never chained into a new one.
          !animates -> LAND
          isTooSoon -> HOLD
          else -> START
        }
  }
}

/**
 * What RN's own layout did to one text (old or new) of a change. Read from RN's layout by the
 * view, never computed here. Mirrors `JBTextLayoutSummary` in ios/JBTextTransitionPlan.h.
 */
data class TextLayoutSummary(
    /** Lines on screen. */
    val lineCount: Int,
    /** Truncated by numberOfLines (ellipsis, or lines clipped with ellipsizeMode 'clip'). */
    val truncated: Boolean = false,
    /** adjustsFontSizeToFit: font size RN used / font size requested. 1: not scaled. */
    val scale: Double = 1.0,
) {
  companion object {
    /** A text that isn't there (the reveal's old text, an empty old text). */
    val EMPTY = TextLayoutSummary(0)
  }
}

/** When a change cross-fades the whole text. Mirrors `needsWholeTextForMode:` (iOS). */
object TextTransitionFallback {
  /**
   * Whether a change (or, with [isReveal], the reveal) cross-fades the whole text instead of
   * animating per segment: truncation in the old or the new text; with [adjustsFontSizeToFit],
   * either text drawn at a scale other than 1; numeric/roll (unit not 'whole') with either text
   * over more than one line (changes only: multi-line text reveals per segment). Otherwise per
   * segment, also with numberOfLines / adjustsFontSizeToFit set. Fixtures:
   * fixtures/text-fallbacks.tsv.
   */
  fun wholeText(
      mode: TextTransitionMode,
      unit: TextTransitionUnit,
      isReveal: Boolean,
      adjustsFontSizeToFit: Boolean,
      oldLayout: TextLayoutSummary,
      newLayout: TextLayoutSummary,
  ): Boolean =
      when {
        // Where the ellipsis (or the clip) falls depends on the whole text: segments of a
        // truncated layout don't line up with the other text's.
        oldLayout.truncated || newLayout.truncated -> true
        // A scaled text is drawn at another size than the other one; only unscaled texts (both
        // at the requested size) animate per segment. iOS's scale is continuous, so "same scale"
        // would practically never match there; scale 1 means the same on both platforms.
        adjustsFontSizeToFit && (!isUnscaled(oldLayout.scale) || !isUnscaled(newLayout.scale)) -> true
        // Numeric slots are aligned on one line.
        else ->
            !isReveal &&
                mode.isNumeric &&
                unit != TextTransitionUnit.WHOLE &&
                (oldLayout.lineCount > 1 || newLayout.lineCount > 1)
      }

  // Scales are ratios of font sizes (Android: whole pixels), so anything this close to 1 is 1.
  private fun isUnscaled(scale: Double): Boolean = kotlin.math.abs(scale - 1) < 0.001
}

enum class SegmentChange {
  KEPT,
  REMOVED,
  INSERTED,
}

/** Ranges are [start, end) UTF-16 indices; null when the op has no side in that text. */
data class TextTransitionOp(val change: SegmentChange, val oldRange: IntRange?, val newRange: IntRange?) {
  /**
   * Position of a REMOVED/INSERTED op in logical order, counted from the first changed
   * position (unchanged positions in between count too). A REMOVED and the INSERTED that
   * replaces it share a position. Its start is delayed by index × stagger. KEPT ops have the
   * position of the first one in their run (0 before the first change): a run that moves over
   * removed segments takes its turn there, as one block.
   */
  var staggerIndex: Int = 0
    internal set
}

class TextTransitionPlan(
    val ops: List<TextTransitionOp>,
    /** 1: content moves up (counting up), -1: moves down. */
    val direction: Int,
) {
  /** Largest staggerIndex of a REMOVED/INSERTED op. */
  val maxStaggerIndex: Int = assignStaggerIndices(ops)

  companion object {
    private const val MAX_SEGMENTS = 400

    fun plan(
        oldText: String,
        newText: String,
        mode: TextTransitionMode,
        direction: String?,
        unit: TextTransitionUnit = TextTransitionUnit.AUTO,
        scope: TextTransitionScope = TextTransitionScope.ALL,
    ): TextTransitionPlan {
      val oldSegments = segmentText(oldText, unit)
      val newSegments = segmentText(newText, unit)
      val resolvedDirection = resolveDirection(oldText, newText, direction)
      if (unit == TextTransitionUnit.WHOLE) {
        return TextTransitionPlan(wholeText(oldText, newText).ops, resolvedDirection)
      }
      if (!mode.isNumeric && (oldSegments.size > MAX_SEGMENTS || newSegments.size > MAX_SEGMENTS)) {
        return wholeText(oldText, newText)
      }
      // Blur and fade: numbers keep their digits by place too, other texts the longest common part.
      if (mode.isNumeric || scope != TextTransitionScope.CHANGED || (isNumber(oldText) && isNumber(newText))) {
        return TextTransitionPlan(numericOps(oldSegments, newSegments, scope), resolvedDirection)
      }
      return TextTransitionPlan(lcsOps(oldSegments, newSegments), resolvedDirection)
    }

    /**
     * Reveal: every segment of [text] arrives (there is no old text), in logical order, so its
     * stagger index counts from the first segment. Same segmentation as [plan] with [mode] and
     * [unit]. [direction] is "up" or "down" (anything else: up).
     */
    fun reveal(text: String, mode: TextTransitionMode, direction: String?, unit: TextTransitionUnit): TextTransitionPlan =
        // From empty text every segment is inserted: numeric slots, LCS and whole text agree.
        plan("", text, mode, if (direction == "down") "down" else "up", unit, TextTransitionScope.ALL)

    /** The segments [plan] works with, as [start, end) ranges. */
    fun segmentRanges(text: String, unit: TextTransitionUnit = TextTransitionUnit.AUTO): List<IntRange> =
        segmentText(text, unit).map { it.range }

    /** Whole-text cross-fade: one REMOVED op for the old text, one INSERTED for the new. */
    fun wholeText(oldText: String, newText: String): TextTransitionPlan {
      val ops = mutableListOf<TextTransitionOp>()
      if (oldText.isNotEmpty()) ops.add(TextTransitionOp(SegmentChange.REMOVED, 0 until oldText.length, null))
      if (newText.isNotEmpty()) ops.add(TextTransitionOp(SegmentChange.INSERTED, null, 0 until newText.length))
      return TextTransitionPlan(ops, 1)
    }
  }
}

/** [text]: without direction marks. */
private data class Segment(val range: IntRange, val text: String)

// Positions in logical order: a KEPT op is one position; a run of REMOVED ops followed by
// INSERTED ops shares positions, aligned at the run's trailing end when more were removed
// (numeric slots) and at its start otherwise. Indices count from the first changed position. A run
// of KEPT ops shares its first position.
private fun assignStaggerIndices(ops: List<TextTransitionOp>): Int {
  var position = 0
  var firstChanged = -1
  var i = 0
  while (i < ops.size) {
    if (ops[i].change == SegmentChange.KEPT) {
      val runPosition = if (firstChanged < 0) 0 else position - firstChanged
      while (i < ops.size && ops[i].change == SegmentChange.KEPT) {
        ops[i++].staggerIndex = runPosition
        position++
      }
      continue
    }
    val runStart = i
    while (i < ops.size && ops[i].change == SegmentChange.REMOVED) i++
    val removed = i - runStart
    val insertedStart = i
    while (i < ops.size && ops[i].change == SegmentChange.INSERTED) i++
    val inserted = i - insertedStart
    if (firstChanged < 0) firstChanged = position
    for (k in 0 until removed) ops[runStart + k].staggerIndex = position + k - firstChanged
    val insertedOffset = maxOf(0, removed - inserted)
    for (k in 0 until inserted) ops[insertedStart + k].staggerIndex = position + insertedOffset + k - firstChanged
    position += maxOf(removed, inserted)
  }
  return ops.filter { it.change != SegmentChange.KEPT }.maxOfOrNull { it.staggerIndex } ?: 0
}

// Letters of scripts whose glyphs join their neighbours. Splitting these per
// character would break the shaping, so they are grouped into words.
private fun isJoiningLetter(c: Char): Boolean {
  val code = c.code
  return code in 0x0620..0x064A ||
      code in 0x066E..0x06D3 ||
      code == 0x06D5 ||
      code in 0x06EE..0x06EF ||
      code in 0x06FA..0x06FF ||
      code in 0x0750..0x077F ||
      code in 0x08A0..0x08FF ||
      code in 0xFB50..0xFDFF ||
      code in 0xFE70..0xFEFF
}

private fun isRegionalIndicator(codePoint: Int) = codePoint in 0x1F1E6..0x1F1FF

// java.text.BreakIterator on older JVMs (unit tests) splits emoji sequences that ICU keeps
// together; join them explicitly so every runtime segments the same way.
private fun continuesGrapheme(text: String, start: Int, end: Int, previous: String?): Boolean {
  if (previous == null) return false
  val codePoint = text.codePointAt(start)
  if (codePoint in 0x1F3FB..0x1F3FF || codePoint == 0x200D || codePoint in 0xFE00..0xFE0F) return true
  if (codePoint in 0xE0020..0xE007F) return true
  if (previous.endsWith("\u200D")) return true
  val previousCodePoints = previous.codePoints().toArray()
  return isRegionalIndicator(codePoint) && previousCodePoints.size == 1 && isRegionalIndicator(previousCodePoints[0])
}

private fun graphemeRanges(text: String): List<IntRange> {
  val ranges = mutableListOf<IntRange>()
  val iterator = BreakIterator.getCharacterInstance()
  iterator.setText(text)
  var start = iterator.first()
  var end = iterator.next()
  while (end != BreakIterator.DONE) {
    val previous = ranges.lastOrNull()?.let { text.substring(it) }
    if (continuesGrapheme(text, start, end, previous)) {
      ranges[ranges.size - 1] = ranges.last().first until end
    } else {
      ranges.add(start until end)
    }
    start = end
    end = iterator.next()
  }
  return ranges
}

// Invisible marks that only set the direction of the text around them (LRM, RLM, ALM, embeddings,
// isolates). They go with the character after them (the last ones: before) and never count as a
// change or as a position in the wave.
private fun isDirectionMark(c: Char): Boolean =
    c == '\u200E' || c == '\u200F' || c == '\u061C' || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

private fun segmentText(text: String, unit: TextTransitionUnit): List<Segment> {
  if (unit == TextTransitionUnit.WHOLE) {
    return if (text.isEmpty()) emptyList() else listOf(Segment(text.indices, text))
  }
  val ranges = mutableListOf<IntRange>()
  var previousJoins = false
  var marksStart = -1
  for (grapheme in graphemeRanges(text)) {
    val first = text[grapheme.first]
    if (isDirectionMark(first)) {
      if (marksStart < 0) marksStart = grapheme.first
      continue
    }
    val start = if (marksStart < 0) grapheme.first else marksStart
    marksStart = -1
    // Auto: joining letters group. Word: everything but whitespace groups.
    val joins = if (unit == TextTransitionUnit.WORD) !first.isWhitespace() else isJoiningLetter(first)
    if (joins && previousJoins) {
      ranges[ranges.size - 1] = ranges.last().first..grapheme.last
    } else {
      ranges.add(start..grapheme.last)
    }
    previousJoins = joins
  }
  if (marksStart >= 0) {
    if (ranges.isEmpty()) ranges.add(text.indices) else ranges[ranges.size - 1] = ranges.last().first..text.lastIndex
  }
  return ranges.map { range -> Segment(range, text.substring(range).filterNot(::isDirectionMark)) }
}

private fun digitValue(c: Char): Int {
  val code = c.code
  return when (code) {
    in '0'.code..'9'.code -> code - '0'.code
    in 0x0660..0x0669 -> code - 0x0660
    in 0x06F0..0x06F9 -> code - 0x06F0
    else -> -1
  }
}

private fun containsDigit(text: String): Boolean = text.any { digitValue(it) >= 0 }

// Digits and what goes with them (separators, sign, currency, percent), no letters.
private fun isNumber(text: String): Boolean = containsDigit(text) && text.none { it.isLetter() }

// Reads the number in a display string: digits in any of the supported sets,
// "." or "٫" as decimal point, "-" or "−" before the first digit as sign.
// Separators and labels ("SAR", "ر.س", ",") are ignored.
private fun parseNumber(text: String): Double? {
  var hasDigits = false
  var isNegative = false
  var inFraction = false
  var value = 0.0
  var scale = 0.1
  for (c in text) {
    val digit = digitValue(c)
    if (digit >= 0) {
      hasDigits = true
      if (inFraction) {
        value += digit * scale
        scale /= 10
      } else {
        value = value * 10 + digit
      }
    } else if (!hasDigits && (c == '-' || c == '−')) {
      isNegative = true
    } else if (hasDigits && !inFraction && (c == '.' || c == '٫')) {
      inFraction = true
    }
  }
  if (!hasDigits) return null
  return if (isNegative) -value else value
}

private fun resolveDirection(oldText: String, newText: String, direction: String?): Int {
  if (direction == "up") return 1
  if (direction == "down") return -1
  val oldValue = parseNumber(oldText) ?: return 1
  val newValue = parseNumber(newText) ?: return 1
  return if (newValue >= oldValue) 1 else -1
}

// Shared non-digit prefix and suffix (labels like "SAR ", "%", " ر.س") stay put;
// the rest is aligned from the trailing end so units stay over units.
// The slots are the same for every scope. CHANGED: a slot whose segment did not change is
// kept. NUMBERS: the shared prefix and suffix are kept, every slot in between is replaced
// (REMOVED + INSERTED) even when its segment is the same. ALL: every slot is replaced.
private fun numericOps(
    oldSegments: List<Segment>,
    newSegments: List<Segment>,
    scope: TextTransitionScope,
): List<TextTransitionOp> {
  val keepsLabels = scope != TextTransitionScope.ALL
  val keepsUnchanged = scope == TextTransitionScope.CHANGED
  val n = oldSegments.size
  val m = newSegments.size
  var prefix = 0
  while (prefix < n &&
      prefix < m &&
      oldSegments[prefix].text == newSegments[prefix].text &&
      !containsDigit(oldSegments[prefix].text)) {
    prefix++
  }
  var suffix = 0
  while (suffix < n - prefix &&
      suffix < m - prefix &&
      oldSegments[n - 1 - suffix].text == newSegments[m - 1 - suffix].text &&
      !containsDigit(oldSegments[n - 1 - suffix].text)) {
    suffix++
  }

  val ops = mutableListOf<TextTransitionOp>()
  fun addUnchanged(oldRange: IntRange, newRange: IntRange) {
    if (keepsLabels) {
      ops.add(TextTransitionOp(SegmentChange.KEPT, oldRange, newRange))
    } else {
      ops.add(TextTransitionOp(SegmentChange.REMOVED, oldRange, null))
      ops.add(TextTransitionOp(SegmentChange.INSERTED, null, newRange))
    }
  }
  for (k in 0 until prefix) {
    addUnchanged(oldSegments[k].range, newSegments[k].range)
  }

  val reversedMiddle = mutableListOf<TextTransitionOp>()
  val oldMiddle = n - prefix - suffix
  val newMiddle = m - prefix - suffix
  for (k in 0 until maxOf(oldMiddle, newMiddle)) {
    val o = if (k < oldMiddle) oldSegments[n - suffix - 1 - k] else null
    val w = if (k < newMiddle) newSegments[m - suffix - 1 - k] else null
    if (keepsUnchanged && o != null && w != null && o.text == w.text) {
      reversedMiddle.add(TextTransitionOp(SegmentChange.KEPT, o.range, w.range))
      continue
    }
    // Reversed below, so INSERTED goes first to end up after REMOVED.
    if (w != null) reversedMiddle.add(TextTransitionOp(SegmentChange.INSERTED, null, w.range))
    if (o != null) reversedMiddle.add(TextTransitionOp(SegmentChange.REMOVED, o.range, null))
  }
  ops.addAll(reversedMiddle.asReversed())

  for (k in suffix - 1 downTo 0) {
    addUnchanged(oldSegments[n - 1 - k].range, newSegments[m - 1 - k].range)
  }
  return ops
}

// Longest common subsequence; ties prefer removing from the old text first.
private fun lcsOps(oldSegments: List<Segment>, newSegments: List<Segment>): List<TextTransitionOp> {
  val n = oldSegments.size
  val m = newSegments.size
  val lcs = Array(n + 1) { IntArray(m + 1) }
  for (i in n - 1 downTo 0) {
    for (j in m - 1 downTo 0) {
      lcs[i][j] =
          if (oldSegments[i].text == newSegments[j].text) lcs[i + 1][j + 1] + 1
          else maxOf(lcs[i + 1][j], lcs[i][j + 1])
    }
  }
  val ops = mutableListOf<TextTransitionOp>()
  var i = 0
  var j = 0
  while (i < n || j < m) {
    if (i < n && j < m && oldSegments[i].text == newSegments[j].text) {
      ops.add(TextTransitionOp(SegmentChange.KEPT, oldSegments[i].range, newSegments[j].range))
      i++
      j++
    } else if (i < n && (j == m || lcs[i + 1][j] >= lcs[i][j + 1])) {
      ops.add(TextTransitionOp(SegmentChange.REMOVED, oldSegments[i].range, null))
      i++
    } else {
      ops.add(TextTransitionOp(SegmentChange.INSERTED, null, newSegments[j].range))
      j++
    }
  }
  return ops
}
