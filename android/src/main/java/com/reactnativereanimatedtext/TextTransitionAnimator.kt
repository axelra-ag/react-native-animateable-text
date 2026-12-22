/*
 * Custom
 *
 * Draws a transition: every segment of the text is a RenderNode with its own timeline, so a
 * change that arrives mid-transition retargets from what is on screen. Mirrors
 * ios/JBTextTransitionAnimator.mm.
 */

package com.reactnativereanimatedtext

import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.text.Layout
import android.view.animation.AnimationUtils
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.roundToInt

// Leaving segments a text keeps at most; the oldest go first. Bounds work and memory when
// changes arrive every frame (scrubbing). Mirrors ios/JBTextTransitionAnimator.mm.
private const val MAX_LEAVING_PER_SEGMENT = 2
private const val MIN_MAX_LEAVING = 8
// Blur is quantised to a few levels (like iOS's pre-rendered levels). Segments are grouped by
// level and each group is blurred once per frame: every RenderEffect is an offscreen pass, so
// per-segment blur meant ~100 passes per frame while scrubbing several texts.
private const val BLUR_LEVELS = 4
private const val CLEARING_STEP_MS = 8L

/** One set of transition settings: contentTransition's or reveal's. */
internal data class TransitionOptions(
    val mode: TextTransitionMode = TextTransitionMode.NONE,
    val durationSeconds: Double = 0.0,
    val direction: String = "auto",
    val unit: TextTransitionUnit = TextTransitionUnit.AUTO,
    val staggerSeconds: Double = 0.0,
    val scope: TextTransitionScope = TextTransitionScope.ALL,
    /** < 0: automatic (the transition has landed), 0: off, > 0: that long. */
    val minIntervalSeconds: Double = -1.0,
    val delaySeconds: Double = 0.0,
    /**
     * The change may not animate (transitionKey unchanged, or contentTransition 'none'): it
     * re-aims the running transition and keeps its end (TextChangeDecision.LAND / JOIN), never
     * starts one. These are the running transition's settings.
     */
    val lands: Boolean = false,
)

/**
 * The text on screen right before RN applies a change. TextView reuses its Layout object for
 * single-line text (BoringLayout.replaceOrMake), so the old Layout can't be kept; its pixels and
 * segment rects are captured instead.
 */
internal class OldText(
    val text: String,
    /** Lines, truncation and font scale of the old text, from RN's layout of it. */
    val layout: TextLayoutSummary,
    /**
     * The whole old text, drawn in view coordinates at the old position. Null while a transition
     * runs: its segments already are the old text.
     */
    val node: RenderNode?,
    /** Rect of every segment, in view coordinates at the old position. */
    val segmentRects: Map<IntRange, RectF>,
    /** Where the view was on screen. */
    val position: TextAnchor.Position,
    /** Settings the change animates with. */
    val options: TransitionOptions,
)

/** Whether two glyph rects sit on top of each other on screen (same line, clearly overlapping). */
private fun overlapsOnScreen(a: RectF, b: RectF, tolerance: Float = 0.3f): Boolean {
  val overlapX = min(a.right, b.right) - max(a.left, b.left)
  val overlapY = min(a.bottom, b.bottom) - max(a.top, b.top)
  return overlapX > tolerance * min(a.width(), b.width()) && overlapY > 0.5f * min(a.height(), b.height())
}

/** The kept ops that take their turn in the wave: runs in which a segment moves over a removed one. */
private fun keptOpsInWave(
    ops: List<TextTransitionOp>,
    oldRectOf: (TextTransitionOp) -> RectF,
    newRectOf: (TextTransitionOp) -> RectF,
): Set<TextTransitionOp> {
  val removed = ops.filter { it.change == SegmentChange.REMOVED }.map(oldRectOf)
  val inWave = HashSet<TextTransitionOp>()
  var i = 0
  while (i < ops.size) {
    val start = i
    while (i < ops.size && ops[i].change == SegmentChange.KEPT) i++
    val run = ops.subList(start, i)
    val crosses =
        run.any { op ->
          val path = RectF(oldRectOf(op)).apply { union(newRectOf(op)) }
          removed.any { overlapsOnScreen(path, it) }
        }
    if (crosses) inWave.addAll(run)
    if (i == start) i++
  }
  return inWave
}

private fun blurLevel(amount: Float): Int = (amount * (BLUR_LEVELS - 1)).roundToInt().coerceIn(0, BLUR_LEVELS - 1)

private val blurEffects = HashMap<Int, RenderEffect>()

@RequiresApi(Build.VERSION_CODES.S)
private fun blurEffect(level: Int, maxRadius: Float): RenderEffect? {
  if (level <= 0 || maxRadius <= 0f) return null
  val radiusPx = (maxRadius * level / (BLUR_LEVELS - 1)).roundToInt().coerceAtLeast(1)
  return blurEffects.getOrPut(radiusPx) {
    RenderEffect.createBlurEffect(radiusPx.toFloat(), radiusPx.toFloat(), Shader.TileMode.DECAL)
  }
}

/** Adds where [node] draws (its bounds after translation and scale), in view coordinates. */
private fun unionDrawnBounds(node: RenderNode, into: RectF) {
  val scaleX = node.scaleX
  val scaleY = node.scaleY
  val left = node.left + node.translationX + node.pivotX * (1 - scaleX)
  val top = node.top + node.translationY + node.pivotY * (1 - scaleY)
  val right = left + node.width * scaleX
  val bottom = top + node.height * scaleY
  into.union(min(left, right), min(top, bottom), max(left, right), max(top, bottom))
}

@RequiresApi(Build.VERSION_CODES.Q)
internal class TextTransitionAnimator(private val view: JBAnimatedTextView) {
  /** Segments of the latest text, settling into place. */
  private var current = mutableListOf<TextSegment>()
  /** Segments of earlier text, on their way out. */
  private val leaving = mutableListOf<TextSegment>()
  private val density = view.resources.displayMetrics.density

  val hasSegments: Boolean
    get() = current.isNotEmpty()

  /** Where the text it shows (or is about to) rests, in the view's coordinates. */
  fun textBounds(): RectF? =
      if (current.isEmpty()) null else RectF(current[0].restRect).apply { current.forEach { union(it.restRect) } }

  /**
   * When the latest transition starts (its change + its delay). Changes that arrive before then
   * join it: they keep this start instead of delaying it again.
   */
  private var transitionStartMs = 0L

  /** The latest transition is still in its delay (nothing of it has moved yet). */
  fun isWaitingToStart(now: Long) = now < transitionStartMs && isActive(now)

  /** Changes that arrive before this are held back (the view's `heldChange`). */
  var nextRetargetMs = 0L
    private set

  /**
   * When everything on screen has settled or left. Changes that may not animate
   * ([TransitionOptions.lands]) never move it later.
   */
  private var endMs = 0L

  /** Direction of the transition that started the running one; changes that land keep it. */
  private var runningDirection = 1

  /** One node per blur level (index 1…), re-recorded every frame with that level's segments. */
  private val levelNodes = arrayOfNulls<RenderNode>(BLUR_LEVELS)
  private val levelSegments = Array(BLUR_LEVELS) { mutableListOf<TextSegment>() }
  /** Reused by [draw]: the bounds of one blur level's segments (no allocation per frame). */
  private val levelBounds = RectF()

  /** Whether anything is still moving (finished segments are pruned on the next draw). */
  fun isActive(now: Long): Boolean = leaving.any { now < it.endMs } || current.any { now < it.endMs }

  /** Moves everything on screen (the view moved under it) without retargeting. */
  fun shiftAll(dx: Float, dy: Float) {
    if (abs(dx) < 0.001f && abs(dy) < 0.001f) return
    for (segment in current) segment.shift(dx, dy)
    for (segment in leaving) segment.shift(dx, dy)
  }

  /**
   * Moves leaving segments (and ones waiting to leave) only: they stay where they are on screen
   * while the view or an ancestor moves; kept and arriving ones move with the view.
   */
  fun shiftLeaving(dx: Float, dy: Float) {
    if (abs(dx) < 0.001f && abs(dy) < 0.001f) return
    for (segment in leaving) segment.shift(dx, dy)
  }

  fun retarget(
      plan: TextTransitionPlan,
      mode: TextTransitionMode,
      old: OldText,
      newLayout: Layout,
      options: TransitionOptions,
      /** How far the view's old origin is from its new one ([TextAnchor.moveForChange]). */
      viewOffsetX: Float,
      viewOffsetY: Float,
  ) {
    val now = AnimationUtils.currentAnimationTimeMillis()
    val motion = SegmentMotion.forMode(mode)
    val isWaiting = isWaitingToStart(now)
    // A change that may not animate re-aims the running transition and keeps its end (and its
    // direction). Past the delay it also starts no new wave: no stagger, no hurry, and each
    // changed position's glyph takes over the timeline of the one it replaces.
    val reaims = options.lands && hasSegments
    val landsNow = reaims && !isWaiting
    val deadlineMs = endMs
    if (!reaims) runningDirection = plan.direction
    val direction = runningDirection
    val duration = options.durationSeconds
    val staggerStepMs =
        if (landsNow) 0.0 else TextTransitionTiming.staggerStep(options.staggerSeconds, plan.maxStaggerIndex) * 1000
    // Every position's schedule (leaving, kept, arriving) counts from baseMs: the delay after the
    // change, or the start of the running transition if it is still waiting for it.
    val baseMs =
        if (isWaiting) transitionStartMs
        else now + (if (reaims) 0L else (max(0.0, options.delaySeconds) * 1000).roundToLong())
    val baseDelayMs = baseMs - now
    val hurryDuration = TextTransitionTiming.hurryDuration(duration)
    if (!reaims) transitionStartMs = baseMs
    var lastStartMs = baseMs + (staggerStepMs * plan.maxStaggerIndex).toLong()
    val newOriginX = view.totalPaddingLeft.toFloat()
    val newOriginY = view.totalPaddingTop.toFloat()
    // Keep what is on screen in place while the view (or an ancestor) moves under it.
    for (segment in current + leaving) segment.shift(viewOffsetX, viewOffsetY)

    // Earlier text that is still leaving hurries out, once: restarting the hurry on every change
    // would keep it on screen forever while changes arrive every frame.
    val iterator = leaving.iterator()
    while (iterator.hasNext()) {
      val segment = iterator.next()
      val look = segment.lookAt(now)
      if (now >= segment.endMs || look.opacity <= INVISIBLE_OPACITY) {
        iterator.remove()
        continue
      }
      // A staggered segment whose turn hasn't come is still what its slot shows: it keeps its
      // schedule, so it leaves when its replacement arrives. A change that lands keeps the
      // running schedule: nothing hurries.
      if (!landsNow && !segment.isHurrying && segment.isLeavingAt(now)) {
        segment.isHurrying = true
        segment.drift *= TextTransitionTiming.HURRY_DRIFT_FACTOR
        segment.start(SegmentRole.LEAVE, look, now, hurryDuration)
      }
    }

    // Positions that get a new segment, and what they replace (see REMOVED/INSERTED below).
    var insertedIndices = 0L
    for (op in plan.ops) {
      if (op.change == SegmentChange.INSERTED && op.staggerIndex < 64) insertedIndices = insertedIndices or (1L shl op.staggerIndex)
    }
    val takenOver = HashMap<Int, TextSegment>()
    val leftByIndex = HashMap<Int, TextSegment>()

    val byRange = current.associateBy { it.range }.toMutableMap()

    fun oldSegment(range: IntRange): TextSegment {
      val rect =
          RectF(
              old.segmentRects[range]
                  ?: old.segmentRects.values.reduceOrNull { a, b -> RectF(a).apply { union(b) } }
                  ?: RectF(0f, 0f, view.width.toFloat(), view.height.toFloat()))
      rect.offset(viewOffsetX, viewOffsetY)
      val wholeText = range.first == 0 && range.last + 1 == old.text.length
      val text = if (range.last < old.text.length) old.text.substring(range) else ""
      return record(rect, range, motion, wholeText, text) { recording ->
        val oldNode = old.node ?: return@record
        recording.translate(viewOffsetX, viewOffsetY)
        recording.drawRenderNode(oldNode)
      }
    }

    fun newSegment(range: IntRange): TextSegment {
      val rect = textRect(newLayout, newOriginX, newOriginY, range)
      val wholeText = range.first == 0 && range.last + 1 == newLayout.text.length
      val text = newLayout.text.substring(range.first, range.last + 1)
      return record(rect, range, motion, wholeText, text) { recording ->
        view.applyTextPaintState()
        recording.translate(newOriginX, newOriginY)
        newLayout.draw(recording)
      }
    }

    // Segments told to leave by this change; the leaving cap never drops below twice that.
    var leftByThisChange = 0

    fun leave(segment: TextSegment, delayMs: Long) {
      leftByThisChange += 1
      val look = segment.lookAt(now)
      // From here on it only rises/fades where it is (a waiting leave doesn't follow its slot).
      segment.fixedTranslateX = look.translateX
      segment.drift = -direction * segment.restRect.height() * motion.offsetFactor
      segment.minScale = motion.minScale
      segment.hasBlur = segment.maxBlur > 0 && motion.hasBlur
      segment.isHurrying = false
      // Only arriving segments use a partner; a leaving one keeping it would chain every earlier
      // generation.
      segment.partner = null
      if (delayMs > 0) {
        // Staggered: it keeps doing what it does until its turn.
        segment.leaveAt(now + delayMs, duration)
      } else {
        segment.start(SegmentRole.LEAVE, look, now, duration)
      }
      leaving.add(segment)
    }

    val keptInWave =
        if (staggerStepMs == 0.0) emptySet()
        else
            keptOpsInWave(
                plan.ops,
                { op ->
                  byRange[op.oldRange]?.restRect
                      ?: RectF(old.segmentRects[op.oldRange] ?: RectF()).apply { offset(viewOffsetX, viewOffsetY) }
                },
                { op -> textRect(newLayout, newOriginX, newOriginY, op.newRange!!) })
    // Segments whose start depends on the ones around them.
    val crossing = HashMap<TextSegment, Long>()
    val arriving = mutableListOf<TextSegment>()

    val settling = mutableListOf<TextSegment>()
    for (op in plan.ops) {
      when (op.change) {
        SegmentChange.KEPT -> {
          val existing = byRange.remove(op.oldRange!!)
          val look = existing?.lookAt(now) ?: SegmentLook()
          val oldRect =
              existing?.restRect
                  ?: RectF(old.segmentRects[op.oldRange] ?: RectF()).apply { offset(viewOffsetX, viewOffsetY) }
          val newRect = textRect(newLayout, newOriginX, newOriginY, op.newRange!!)
          val offsetX = oldRect.left - newRect.left
          val offsetY = oldRect.top - newRect.top

          // It moves when the transition starts, or over segments that leave: in its turn.
          val isInWave = op in keptInWave
          val turnMs = if (isInWave) baseMs + (op.staggerIndex * staggerStepMs).toLong() else baseMs
          lastStartMs = max(lastStartMs, turnMs)
          // One that is still waiting for its start keeps it, unless the whole transition waits.
          val waits = existing != null && existing.startMs > now
          val joins = isWaiting && existing != null && existing.from.opacity > INVISIBLE_OPACITY
          val startMs = if (existing != null && waits && !joins) existing.startMs else turnMs

          val newText = newLayout.text.substring(op.newRange.first, op.newRange.last + 1)
          val segment =
              if (existing != null && existing.text == newText && existing.color == view.currentTextColor) {
                // Same glyphs and colour: keep the node, move it to the new rest position.
                existing.range = op.newRange
                existing.shift(-offsetX, -offsetY)
                existing
              } else {
                // Different glyphs or colour: redraw from the new text.
                newSegment(op.newRange).also {
                  it.partner = existing?.partner
                  if (existing != null) it.carryOnFrom(existing)
                }
              }
          settling.add(segment)
          if (isInWave) crossing[segment] = startMs

          // Its own motion carries on when everything around it swaps in place, or when nothing
          // about it changes.
          val moves = abs(offsetX) > 0.001f || abs(offsetY) > 0.001f || (waits && startMs != existing?.startMs)
          if (existing != null && (landsNow || !moves)) continue
          if (existing != null && !waits && !look.isAtRest() && startMs > now) {
            // It finishes the move it is in first.
            segment.slideFrom(offsetX, offsetY, startMs, duration, now)
          } else {
            segment.start(
                SegmentRole.SETTLE,
                look.copy(translateX = look.translateX + offsetX, translateY = look.translateY + offsetY),
                startMs,
                duration)
          }
        }
        SegmentChange.INSERTED -> {
          val segment = newSegment(op.newRange!!)
          var start =
              SegmentLook(
                  translateY = direction * segment.restRect.height() * motion.offsetFactor,
                  scale = motion.minScale,
                  opacity = 0f,
                  blur = if (motion.hasBlur) 1f else 0f,
              )
          var startMs = baseMs + (op.staggerIndex * staggerStepMs).toLong()
          var segmentDuration = duration
          val young = takenOver[op.staggerIndex]
          if (young == null) {
            segment.partner = leftByIndex[op.staggerIndex]
            arriving.add(segment)
          } else {
            if (landsNow) {
              // A change that lands replaces the glyph, not the motion: the new one carries on
              // with the timeline of the one it replaces.
              val youngNow = young.lookAt(now)
              when {
                // Still waiting for its turn: keep its schedule.
                young.isWaitingAt(now) -> {
                  start = young.from
                  startMs = young.startMs
                  segmentDuration = young.duration
                }
                // Landed (or about to): at rest at once, as after the transition.
                young.endMs - now < TextTransitionTiming.MIN_LAND_WINDOW_MS || youngNow.isAtRest() -> {
                  start = SegmentLook()
                  startMs = now
                  segmentDuration = TextTransitionTiming.durationForTotalTime(0.0)
                }
                // Arriving (straight at its final x): carry on with its rise.
                young.from.opacity <= INVISIBLE_OPACITY && abs(young.from.translateX) < 0.01f -> {
                  start = young.from
                  startMs = young.startMs
                  segmentDuration = young.duration
                }
                // Moving (a kept segment sliding), or about to: from where it is, landing when it would have.
                else -> {
                  start =
                      youngNow.copy(
                          translateX = youngNow.translateX + young.restRect.left - segment.restRect.left,
                          translateY = youngNow.translateY + young.restRect.top - segment.restRect.top)
                  startMs = max(now, young.startMs)
                  segmentDuration =
                      if (young.startMs > now) young.duration
                      else TextTransitionTiming.durationForTotalTime((young.endMs - now) / 1000.0)
                }
              }
            } else if (young.startMs <= now) {
              // The slot's previous arrival never got to show. Don't push the slot back: carry on
              // with its rise if it has started, otherwise keep its (earlier) start.
              start = young.from
              startMs = young.startMs
              segmentDuration = young.duration
            } else {
              startMs = min(startMs, young.startMs)
            }
            // It inherits what its slot still shows, which leaves no later than it arrives.
            val partner = young.partner
            segment.partner = partner
            if (partner != null && partner.hasPendingLeave && partner.leaveStartMs > max(startMs, now)) {
              partner.leaveAt(max(startMs, now), partner.leaveDuration)
            }
          }
          // The segment it replaces stays where it is (even if the slot moved); this one arrives
          // straight at its final place.
          segment.start(SegmentRole.SETTLE, start, startMs, segmentDuration)
          settling.add(segment)
        }
        SegmentChange.REMOVED -> {
          val existing = byRange.remove(op.oldRange!!)
          // Not a segment of the text on screen (e.g. a whole-text fallback range): the current
          // segments it covers leave below.
          if (existing == null && current.isNotEmpty()) continue
          if (existing != null) {
            val isWaiting = existing.isWaitingAt(now)
            val isYoung =
                isWaiting ||
                    (existing.role == SegmentRole.SETTLE &&
                        existing.from.opacity < 0.001f &&
                        existing.lookAt(now).opacity < motion.takeoverOpacity)
            val isReplaced = op.staggerIndex < 64 && (insertedIndices and (1L shl op.staggerIndex)) != 0L
            if ((isYoung || landsNow) && isReplaced) {
              // Replaced before it showed (or by a change that lands): its replacement takes over
              // its timeline.
              takenOver[op.staggerIndex] = existing
              continue
            }
            if (isWaiting) continue
          }
          val segment = existing ?: oldSegment(op.oldRange)
          leave(segment, baseDelayMs + (op.staggerIndex * staggerStepMs).toLong())
          leftByIndex[op.staggerIndex] = segment
        }
      }
    }
    // Text on screen that the plan no longer refers to leaves too.
    byRange.values.forEach { if (!it.isWaitingAt(now)) leave(it, baseDelayMs) }
    current = settling

    // In a wave, a segment arrives once the kept ones that slide over its place have passed it.
    if (staggerStepMs > 0) {
      for (segment in arriving) {
        val latestMs = segment.startMs + TextTransitionTiming.MAX_CLEARING_WAIT_MS
        var startMs = segment.startMs
        for (kept in current) {
          if (kept.role != SegmentRole.SETTLE || kept.from.opacity <= INVISIBLE_OPACITY) continue
          for (timeMs in segment.startMs until latestMs step CLEARING_STEP_MS) {
            if (overlapsOnScreen(kept.rectAt(timeMs), segment.restRect, TextTransitionTiming.CLEARED_OVERLAP)) {
              startMs = max(startMs, min(latestMs, timeMs + CLEARING_STEP_MS))
            }
          }
        }
        if (startMs > segment.startMs) segment.start(segment.role, segment.from, startMs, segment.duration)
        lastStartMs = max(lastStartMs, startMs)
      }
    }
    if (!reaims) {
      // Minimum interval: automatic is "this transition has landed" (its stagger spread plus a
      // segment's settle time). Counted from the transition's start (after its delay).
      val settleTime = TextTransitionTiming.settleTime(options.mode, duration)
      nextRetargetMs =
          when {
            settleTime <= 0 || options.minIntervalSeconds == 0.0 -> baseMs
            options.minIntervalSeconds > 0 -> baseMs + (options.minIntervalSeconds * 1000).roundToLong()
            else -> lastStartMs + (settleTime * 1000).toLong()
          }
    }

    // Leaving segments stay at their own x, so when the width changes an arrival can land on an
    // old glyph that is still waiting for its turn, or a kept one can move over it. That glyph
    // leaves no later than the other one starts.
    for (segment in current) {
      val turnMs = crossing[segment]
      if (segment.role != SegmentRole.SETTLE || (turnMs == null && segment.from.opacity > INVISIBLE_OPACITY)) continue
      val startMs = max(now, turnMs ?: segment.startMs)
      val path = RectF(segment.restRect)
      if (turnMs != null) path.union(segment.rectAt(startMs))
      for (old in leaving) {
        if (!old.hasPendingLeave || old.leaveStartMs <= startMs) continue
        val onScreen = RectF(old.restRect).apply { if (!old.fixedTranslateX.isNaN()) offset(old.fixedTranslateX, 0f) }
        if (overlapsOnScreen(onScreen, path)) old.leaveAt(startMs, old.leaveDuration)
      }
    }
    // A change that lands never moves the end: whatever would land later lands by then.
    if (reaims) {
      for (segment in current) fit(segment, deadlineMs, now)
      leaving.removeAll { !fit(it, deadlineMs, now) }
    }
    leaving.removeAll { now >= it.endMs }
    // Bound the leaving pile: per position of the longer of the new text and what this change
    // removes (a text that gets shorter, `SAR 1,234.55 → *****`, removes more segments than the
    // new text has; a cap from the new text alone cut whole glyphs of the old one at once).
    val maxLeaving = maxOf(MIN_MAX_LEAVING, MAX_LEAVING_PER_SEGMENT * max(current.size, leftByThisChange))
    if (leaving.size > maxLeaving) {
      // Drop the most faded first, so what disappears is already (nearly) invisible; among
      // equally faded ones the oldest (stable sort, same as iOS).
      leaving.sortBy { it.lookAt(now).opacity }
      while (leaving.size > maxLeaving) leaving.removeAt(0)
    }
    releaseStalePartners()
    endMs = max(now, max(current.maxOfOrNull { it.endMs } ?: now, leaving.maxOfOrNull { it.endMs } ?: now))
    view.invalidate()
  }

  /** Drops partners that are no longer on screen (what iOS's weak `partner` does). */
  private fun releaseStalePartners() {
    for (segment in current) {
      val partner = segment.partner ?: continue
      if (leaving.none { it === partner }) segment.partner = null
    }
  }

  /**
   * Frees the display lists of every node (segments, blur groups) once nothing draws them: call
   * only after the last frame, when the view records RN's text instead, so the native memory
   * (and the old-text nodes they draw) goes now, not at the next GC.
   */
  fun release() {
    for (segment in current) segment.node.discardDisplayList()
    for (segment in leaving) segment.node.discardDisplayList()
    for (node in levelNodes) node?.discardDisplayList()
    for (list in levelSegments) list.clear()
    current.clear()
    leaving.clear()
  }

  /**
   * Re-aims [segment] so that it has settled or left by [deadlineMs] (a change that lands).
   * Returns false when it is a leave with no time left: the caller removes it.
   */
  private fun fit(segment: TextSegment, deadlineMs: Long, now: Long): Boolean {
    if (segment.endMs <= deadlineMs + 1) return true
    val windowMs = deadlineMs - now
    if (windowMs < TextTransitionTiming.MIN_LAND_WINDOW_MS) {
      if (segment.role == SegmentRole.LEAVE || segment.hasPendingLeave) return false
      // At rest at once (its tiny duration keeps the end).
      segment.start(SegmentRole.SETTLE, SegmentLook(), now, TextTransitionTiming.durationForTotalTime(0.0))
      return true
    }
    if (segment.hasPendingLeave && segment.leaveStartMs > now) {
      // Still waiting for its turn: keep it if there's time, leave faster.
      val leaveStartMs =
          if (deadlineMs - segment.leaveStartMs >= TextTransitionTiming.MIN_LAND_WINDOW_MS) segment.leaveStartMs else now
      segment.leaveAt(leaveStartMs, TextTransitionTiming.durationForTotalTime((deadlineMs - leaveStartMs) / 1000.0))
    } else if (!segment.hasPendingLeave &&
        segment.startMs > now &&
        deadlineMs - segment.startMs >= TextTransitionTiming.MIN_LAND_WINDOW_MS) {
      // Waiting for its turn: keep its start, settle faster.
      segment.start(
          segment.role,
          segment.from,
          segment.startMs,
          TextTransitionTiming.durationForTotalTime((deadlineMs - segment.startMs) / 1000.0))
    } else {
      // From where it is now, over what is left.
      val look = segment.lookAt(now)
      val role = if (segment.isLeavingAt(now)) SegmentRole.LEAVE else segment.role
      segment.start(role, look, now, TextTransitionTiming.durationForTotalTime(windowMs / 1000.0))
    }
    return true
  }

  /** Draws the current frame; returns false once everything has settled or left. */
  fun draw(canvas: Canvas): Boolean {
    val now = AnimationUtils.currentAnimationTimeMillis()
    if (leaving.removeAll { now >= it.endMs }) releaseStalePartners()
    val isActive = leaving.isNotEmpty() || current.any { now < it.endMs }
    // Once settled, RN's own text drawing takes over (identical to <Text>).
    if (!isActive) return false

    for (list in levelSegments) list.clear()
    var maxBlur = 0f
    for (segment in leaving) place(segment, now)
    for (segment in current) place(segment, now)
    for (list in levelSegments) for (segment in list) maxBlur = max(maxBlur, segment.maxBlur)

    for (level in BLUR_LEVELS - 1 downTo 1) {
      val segments = levelSegments[level]
      if (segments.isEmpty()) {
        // Not drawn this frame: don't keep last frame's segments alive through its recording.
        levelNodes[level]?.discardDisplayList()
        continue
      }
      val effect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) blurEffect(level, maxBlur) else null
      if (effect == null) {
        for (segment in segments) canvas.drawRenderNode(segment.node)
        continue
      }
      val group = levelNodes[level] ?: RenderNode("JBTextBlurLevel").also { levelNodes[level] = it }
      // A RenderEffect only renders inside its node's bounds, so the group covers every segment
      // of this level where it is drawn now (leaving ones keep their old x, arriving ones their
      // new one), not the view's current size: after `.89 → ''` the view has no width while the
      // old glyphs are still rising out.
      levelBounds.setEmpty()
      for (segment in segments) unionDrawnBounds(segment.node, levelBounds)
      val padding = ceil(3 * maxBlur)
      val groupLeft = floor(levelBounds.left - padding).toInt()
      val groupTop = floor(levelBounds.top - padding).toInt()
      group.setPosition(groupLeft, groupTop, ceil(levelBounds.right + padding).toInt(), ceil(levelBounds.bottom + padding).toInt())
      group.clipToBounds = false
      group.setRenderEffect(effect)
      val recording = group.beginRecording()
      recording.translate(-groupLeft.toFloat(), -groupTop.toFloat())
      for (segment in segments) recording.drawRenderNode(segment.node)
      group.endRecording()
      canvas.drawRenderNode(group)
    }
    for (segment in levelSegments[0]) canvas.drawRenderNode(segment.node)
    return true
  }

  /** Applies the segment's look to its node and files it under its blur level. */
  private fun place(segment: TextSegment, now: Long) {
    val look = segment.lookAt(now)
    val node = segment.node
    node.translationX = segment.shiftX + look.translateX
    node.translationY = segment.shiftY + look.translateY
    node.scaleX = look.scale
    node.scaleY = look.scale
    node.alpha = look.opacity
    if (look.opacity <= INVISIBLE_OPACITY) return
    levelSegments[if (segment.maxBlur > 0f) blurLevel(look.blur) else 0].add(segment)
  }

  /**
   * A RenderNode around [rect] (view coordinates) with room for ink and blur. Shaping comes from
   * the whole line, so joined scripts stay joined; the clip is widened vertically for diacritics.
   */
  private fun record(
      rect: RectF,
      range: IntRange,
      motion: SegmentMotion,
      wholeText: Boolean,
      text: String,
      draw: (Canvas) -> Unit,
  ): TextSegment {
    val maxBlur = motion.blurScale * min(10f * density, max(2f * density, rect.height() * 0.15f))
    val padding = max(3 * maxBlur, rect.height() * 0.35f)
    val bounds =
        RectF(floor(rect.left - padding), floor(rect.top - padding), ceil(rect.right + padding), ceil(rect.bottom + padding))
    if (wholeText) bounds.union(-padding, -padding, view.width + padding, view.height + padding)
    val node = RenderNode("JBTextSegment")
    node.setPosition(bounds.left.toInt(), bounds.top.toInt(), bounds.right.toInt(), bounds.bottom.toInt())
    node.pivotX = rect.centerX() - bounds.left
    node.pivotY = rect.centerY() - bounds.top
    val recording = node.beginRecording()
    recording.translate(-bounds.left, -bounds.top)
    if (!wholeText) {
      val inkPadding = rect.height() * 0.35f
      recording.clipRect(rect.left, rect.top - inkPadding, rect.right, rect.bottom + inkPadding)
    }
    draw(recording)
    node.endRecording()
    return TextSegment(node, RectF(rect), range, maxBlur, text, view.currentTextColor)
  }
}
