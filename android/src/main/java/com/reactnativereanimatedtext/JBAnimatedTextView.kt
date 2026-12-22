/*
 * Custom
 *
 * ReactTextView that animates text changes (contentTransition, reveal). At rest it draws exactly
 * like ReactTextView. Decides what a change does (TextChangeDecision), holds roll changes, and
 * hands transitions to TextTransitionAnimator. Mirrors ios/JBAnimatedTextComponentView.mm.
 */

package com.reactnativereanimatedtext

import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderNode
import android.os.Build
import android.provider.Settings
import android.text.Layout
import android.text.Spannable
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import androidx.annotation.RequiresApi
import androidx.core.view.children
import com.facebook.react.views.text.ReactTextView
import kotlin.math.max
import kotlin.math.min

class JBAnimatedTextView(context: Context) : ReactTextView(context) {
  internal var contentOptions = TransitionOptions()
  internal var revealOptions = TransitionOptions(direction = "up", minIntervalSeconds = 0.0)
  /** Canonical transitionKey (TransitionKey.kt); null: no key, every change animates. */
  var transitionKey: String? = null

  /** RN's adjustsFontSizeToFit, recorded from its own setter ([setAdjustFontSizeToFit]). */
  private var isFontSizeAdjustedToFit = false
  /** The key when the text last changed. A text change animates only if the key differs. */
  private var keyAtLastTextChange: String? = null
  /** The reveal runs once per mounted view, the first time it shows non-empty text. */
  private var hasRevealed = false
  /** Started on the next draw (only drawn views reveal). */
  private var isRevealPending = false
  /** The text before RN applies an update (see [onTextApplied]). */
  private var textBeforeUpdate: String? = null
  /** Settings of the transition on screen. */
  private var runningOptions: TransitionOptions? = null
  /**
   * Largest font size (px) RN requested for the latest text, and for the one before it: RN hands
   * the view an unscaled Spannable ([setSpanned]) and adjustsFontSizeToFit scales its size spans
   * in place when it draws.
   */
  private var requestedTextSize = 0f
  private var previousRequestedTextSize = 0f
  /** Throwaway recording RN's onDraw fits the font size into ([fitFontSizeLikeRN]). */
  private var fitNode: RenderNode? = null

  private val anchor = TextAnchor(this)
  private var pendingChange: OldText? = null
  private var animator: TextTransitionAnimator? = null
  /**
   * Modes with a minimum interval (roll) don't start a transition for every change: while the
   * last one is younger than the interval the change is held back, and one transition to the
   * latest text runs when the interval is up. This is the text the segments still show.
   */
  private var heldChange: OldText? = null

  override fun setAdjustFontSizeToFit(adjustsFontSizeToFit: Boolean) {
    isFontSizeAdjustedToFit = adjustsFontSizeToFit
    super.setAdjustFontSizeToFit(adjustsFontSizeToFit)
  }

  override fun setSpanned(spanned: Spannable) {
    previousRequestedTextSize = requestedTextSize
    requestedTextSize = largestTextSize(spanned)
    super.setSpanned(spanned)
  }

  private fun isTransitionRunning(): Boolean =
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
          animator?.isActive(AnimationUtils.currentAnimationTimeMillis()) == true

  /** Called before RN applies new text, while the old Layout is still current. */
  fun prepareForTextChange() {
    pendingChange = null
    textBeforeUpdate = text?.toString() ?: ""
    // A pending reveal shows whatever the text is when it starts.
    if (isRevealPending) return
    // transitionKey: animate only if the key changed since the last text change (no key:
    // always). A change that doesn't animate swaps instantly from rest. While a transition runs
    // it lands it: re-aims it at the new text (with its look, e.g. the reveal's) and keeps its
    // end, so one animation never turns into a chain. Hold / start / land is decided in onDraw.
    val isRunning = isTransitionRunning()
    val animates = TextChangeDecision.changeAnimates(contentOptions.mode, transitionKey, keyAtLastTextChange)
    val options =
        when {
          animates -> contentOptions
          isRunning ->
              (runningOptions ?: contentOptions).copy(delaySeconds = 0.0, minIntervalSeconds = 0.0, lands = true)
          else -> null
        } ?: return
    val oldLayout = layout
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !isAttachedToWindow) {
      cancelTransition()
      return
    }
    val hasSegments = animator?.hasSegments == true
    pendingChange =
        when {
          // Retargeting: the segments on screen are the old text; skip re-recording it.
          hasSegments && oldLayout != null ->
              OldText(
                  oldLayout.text.toString(),
                  layoutSummary(oldLayout, previousRequestedTextSize),
                  null,
                  emptyMap(),
                  anchor.capture(),
                  options)
          // Empty old text (the view may have no width, or no Layout yet): nothing to capture,
          // every segment of the new text arrives ('' → text, same plan as iOS).
          textBeforeUpdate.isNullOrEmpty() -> emptyOldText(options)
          oldLayout == null || width == 0 -> {
            cancelTransition()
            return
          }
          else -> captureOldText(oldLayout, options)
        }
  }

  /** Called after RN applied an update (the new text is set; its Layout may come later). */
  fun onTextApplied() {
    val before = textBeforeUpdate ?: return
    textBeforeUpdate = null
    val newText = text?.toString() ?: ""
    if (newText == before) return
    keyAtLastTextChange = transitionKey
    // The first non-empty text is the reveal's, whatever the key.
    if (!hasRevealed && newText.isNotEmpty()) {
      hasRevealed = true
      if (revealOptions.mode != TextTransitionMode.NONE) {
        pendingChange = null
        cancelTransition()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !isAnimationDisabled()) {
          isRevealPending = true
          invalidate()
        }
      }
    }
  }

  /** View recycling: the next mount reveals again. */
  fun resetForRecycle() {
    cancelTransition()
    pendingChange = null
    isRevealPending = false
    hasRevealed = false
    keyAtLastTextChange = null
    textBeforeUpdate = null
  }

  private fun emptyOldText(options: TransitionOptions) =
      OldText("", TextLayoutSummary.EMPTY, null, emptyMap(), anchor.capture(), options)

  @RequiresApi(Build.VERSION_CODES.Q)
  private fun captureOldText(oldLayout: Layout, options: TransitionOptions): OldText {
    val text = oldLayout.text.toString()
    val originX = totalPaddingLeft.toFloat()
    val originY = totalPaddingTop.toFloat()
    val node = RenderNode("JBOldText")
    node.setPosition(0, 0, width, height)
    node.clipToBounds = false
    val recording = node.beginRecording()
    applyTextPaintState()
    recording.translate(originX, originY)
    oldLayout.draw(recording)
    node.endRecording()
    // Rects of the segments a plan can refer to: this unit's, plus the whole text (fallbacks).
    val ranges = TextTransitionPlan.segmentRanges(text, options.unit) + listOfNotNull(text.indices.takeIf { text.isNotEmpty() })
    val rects = ranges.associateWith { range -> textRect(oldLayout, originX, originY, range) }
    return OldText(text, layoutSummary(oldLayout, previousRequestedTextSize), node, rects, anchor.capture(), options)
  }

  override fun onDraw(canvas: Canvas) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
      pendingChange = null
      super.onDraw(canvas)
      return
    }
    val pending = pendingChange
    if (isFontSizeAdjustedToFit && (pending != null || isRevealPending || heldChange != null)) fitFontSizeLikeRN()
    val newLayout = layout
    if (newLayout == null) {
      pendingChange = null
    } else {
      if (isRevealPending) {
        isRevealPending = false
        pendingChange = null
        startReveal(newLayout, canvas)
      }
      applyChanges(pending, newLayout, canvas)
    }
    val current = animator
    if (current != null) {
      anchor.follow(current)
      if (current.draw(canvas)) {
        postInvalidateOnAnimation()
        return
      }
      // This frame records RN's text instead: nothing draws the transition's nodes any more.
      current.release()
      animator = null
      anchor.stop()
    }
    super.onDraw(canvas)
  }

  /** Acts on [pending] (the change RN just applied) and on a held change whose wait is up. */
  @RequiresApi(Build.VERSION_CODES.Q)
  private fun applyChanges(pending: OldText?, newLayout: Layout, canvas: Canvas) {
    val now = AnimationUtils.currentAnimationTimeMillis()
    val running = animator?.takeIf { it.hasSegments }
    var nextAllowedMs = running?.nextRetargetMs ?: 0L
    if (running == null) heldChange = null
    if (pending != null) {
      pendingChange = null
      // A transition still in its delay hasn't moved anything yet: a change re-aims it (keeping
      // its start) instead of being held (JOIN).
      val decision =
          TextChangeDecision.decide(
              animates = !pending.options.lands,
              isRunning = running != null,
              isWaitingToStart = running?.isWaitingToStart(now) == true,
              hasHeldChange = heldChange != null,
              isTooSoon = pending.node == null && now < nextAllowedMs)
      when {
        // Nothing is running any more: RN's text, at once.
        decision == TextChangeDecision.INSTANT -> {}
        running != null && decision == TextChangeDecision.HOLD -> {
          // Too soon after the last transition: keep showing the segments (moved with the view).
          // A change that may not animate only gets here while an allowed one is held: it
          // becomes part of it (the held transition runs once, to the latest text).
          anchor.moveForChange(running, pending.position)
          running.shiftAll(anchor.changeOffsetX, anchor.changeOffsetY)
          anchor.track()
          if (heldChange == null) heldChange = pending
          if (heldTextCoversNeighbour(running, pending.options)) nextAllowedMs = now
        }
        pending.text != newLayout.text.toString() -> startOrRetarget(pending, newLayout, canvas)
      }
    }
    val held = heldChange
    if (held != null && now >= nextAllowedMs) {
      heldChange = null
      if (held.text != newLayout.text.toString()) {
        // The segments were already moved with the view while the change was held.
        startOrRetarget(OldText(held.text, held.layout, null, emptyMap(), anchor.capture(), held.options), newLayout, canvas)
      }
    }
  }

  /**
   * Whether the held text, still on screen, covers a sibling that the new layout put there. An
   * explicit interval is always kept (texts that change together).
   */
  private fun heldTextCoversNeighbour(running: TextTransitionAnimator, options: TransitionOptions): Boolean {
    if (options.minIntervalSeconds > 0) return false
    val text = running.textBounds() ?: return false
    text.offset(left.toFloat(), top.toFloat())
    val siblings = parent as? ViewGroup ?: return false
    return siblings.children.any { sibling ->
      sibling !== this &&
          sibling.visibility == VISIBLE &&
          min(text.right, sibling.right.toFloat()) - max(text.left, sibling.left.toFloat()) > 0.25f * text.height() &&
          text.top < sibling.bottom && sibling.top < text.bottom &&
          !(sibling.left < right && left < sibling.right && sibling.top < bottom && top < sibling.bottom)
    }
  }

  override fun onDetachedFromWindow() {
    cancelTransition()
    pendingChange = null
    super.onDetachedFromWindow()
  }

  private fun cancelTransition() {
    animator = null
    heldChange = null
    runningOptions = null
    anchor.stop()
  }

  internal fun applyTextPaintState() {
    paint.color = currentTextColor
    paint.drawableState = drawableState
  }

  private fun isAnimationDisabled(): Boolean =
      Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

  @RequiresApi(Build.VERSION_CODES.Q)
  private fun startOrRetarget(old: OldText, newLayout: Layout, canvas: Canvas) {
    if (!canvas.isHardwareAccelerated || isAnimationDisabled()) {
      cancelTransition()
      return
    }
    var options = old.options
    if (options.lands) {
      // Re-aims the running transition; with none running the change is instant.
      val running = animator?.takeIf { it.hasSegments } ?: return
      // Past its delay only what changed is replaced, all at once (the running stagger wave
      // carries on); in its delay it is re-aimed as a whole.
      if (!running.isWaitingToStart(AnimationUtils.currentAnimationTimeMillis())) {
        options = options.copy(scope = TextTransitionScope.CHANGED, staggerSeconds = 0.0)
      }
    }
    val newText = newLayout.text.toString()
    var mode = options.mode
    // Truncated or scaled text (numberOfLines / adjustsFontSizeToFit), or numeric over several
    // lines: whole text. Read from RN's layouts of both texts.
    val needsWholeText =
        TextTransitionFallback.wholeText(
            mode,
            options.unit,
            isReveal = false,
            adjustsFontSizeToFit = isFontSizeAdjustedToFit,
            oldLayout = old.layout,
            newLayout = layoutSummary(newLayout, requestedTextSize))
    val plan =
        if (needsWholeText) {
          mode = TextTransitionMode.FADE
          TextTransitionPlan.wholeText(old.text, newText)
        } else {
          TextTransitionPlan.plan(old.text, newText, mode, options.direction, options.unit, options.scope)
        }
    anchor.moveForChange(animator, old.position)
    val current = animator ?: TextTransitionAnimator(this).also { animator = it }
    // A change mid-transition retargets from what is on screen.
    current.retarget(plan, mode, old, newLayout, options, anchor.changeOffsetX, anchor.changeOffsetY)
    anchor.track()
    // A change that lands keeps the running transition's settings.
    if (!options.lands) runningOptions = options
  }

  @RequiresApi(Build.VERSION_CODES.Q)
  private fun startReveal(newLayout: Layout, canvas: Canvas) {
    val text = newLayout.text.toString()
    if (text.isEmpty() || !canvas.isHardwareAccelerated || isAnimationDisabled()) return
    val options = revealOptions
    var mode = options.mode
    val plan =
        if (TextTransitionFallback.wholeText(
            mode,
            options.unit,
            isReveal = true,
            adjustsFontSizeToFit = isFontSizeAdjustedToFit,
            oldLayout = TextLayoutSummary.EMPTY,
            newLayout = layoutSummary(newLayout, requestedTextSize))) {
          // Same fallback as a change: truncated or scaled text fades in as a whole.
          mode = TextTransitionMode.FADE
          TextTransitionPlan.wholeText("", text)
        } else {
          TextTransitionPlan.reveal(text, mode, options.direction, options.unit)
        }
    val reveal = TextTransitionAnimator(this).also { animator = it }
    reveal.retarget(plan, mode, emptyOldText(options), newLayout, options, 0f, 0f)
    runningOptions = options
    anchor.track()
  }

  /**
   * adjustsFontSizeToFit: RN fits the font size of new text in its own onDraw (ReactTextView),
   * which runs after ours has read the new Layout. Let it fit first, drawing into a throwaway
   * recording, so the fallback and the segments see the Layout RN draws.
   */
  @RequiresApi(Build.VERSION_CODES.Q)
  private fun fitFontSizeLikeRN() {
    val node = fitNode ?: RenderNode("JBFitFontSize").also { fitNode = it }
    node.setPosition(0, 0, max(width, 1), max(height, 1))
    val recording = node.beginRecording()
    try {
      super.onDraw(recording)
    } finally {
      node.endRecording()
      node.discardDisplayList()
    }
  }

  /** What RN's layout did to a text: lines, truncation, font scale (adjustsFontSizeToFit). */
  private fun layoutSummary(layout: Layout, requestedTextSize: Float): TextLayoutSummary {
    val usedTextSize = if (isFontSizeAdjustedToFit) largestTextSize(layout.text) else 0f
    val scale = if (usedTextSize > 0f && requestedTextSize > 0f) usedTextSize.toDouble() / requestedTextSize else 1.0
    return TextLayoutSummary(layout.lineCount, isTruncated(layout), scale)
  }

  /**
   * Whether RN's layout hides part of the text. ReactTextView sets maxLines to numberOfLines and
   * ellipsizes the end (no ellipsis with ellipsizeMode 'clip' or adjustsFontSizeToFit: the lines
   * past maxLines are clipped, or left out of the layout). A line wider than the layout is cut
   * off at the edge too.
   */
  private fun isTruncated(layout: Layout): Boolean {
    val lineCount = layout.lineCount
    if (lineCount == 0) return false
    // TextView.getMaxLines(): numberOfLines, or Int.MAX_VALUE (ViewDefaults) without it.
    val lineLimit = maxLines.takeIf { it > 0 } ?: Int.MAX_VALUE
    if (lineCount > lineLimit) return true
    for (line in 0 until lineCount) {
      if (layout.getEllipsisCount(line) > 0 || layout.getLineWidth(line) > layout.width + 0.5f) return true
    }
    return layout.getLineEnd(lineCount - 1) < layout.text.length
  }
}

/** Largest AbsoluteSizeSpan (ReactAbsoluteSizeSpan) size in [text], in px; 0: none. */
private fun largestTextSize(text: CharSequence?): Float {
  if (text !is Spanned) return 0f
  var size = 0f
  for (span in text.getSpans(0, text.length, AbsoluteSizeSpan::class.java)) {
    size = max(size, if (span.dip) span.size * Resources.getSystem().displayMetrics.density else span.size.toFloat())
  }
  return size
}

/** Glyph bounds of [range] (end exclusive), in view coordinates. */
internal fun textRect(layout: Layout, originX: Float, originY: Float, range: IntRange): RectF {
  val path = Path()
  layout.getSelectionPath(range.first, range.last + 1, path)
  val rect = RectF()
  path.computeBounds(rect, true)
  rect.offset(originX, originY)
  return rect
}
