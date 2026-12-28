/*
 * Custom
 *
 * ReactTextView that animates text changes (contentTransition, reveal). At rest it draws exactly
 * like ReactTextView. Captures the old text before RN applies a change, decides what the change
 * does once RN has laid it out (TransitionFrames, right before the frame draws), holds changes
 * that come too soon, and hands transitions to TextTransitionAnimator. Mirrors
 * ios/JBAnimatedTextComponentView.mm.
 */

package com.reactnativereanimatedtext

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderNode
import android.os.Build
import android.text.Layout
import android.text.Spannable
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import androidx.annotation.RequiresApi
import androidx.core.view.children
import com.facebook.react.uimanager.BackgroundStyleApplicator
import com.facebook.react.views.text.ReactTextView
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

private val NO_TRANSITION = TransitionOptions()
private val NO_REVEAL = TransitionOptions(direction = "up", minIntervalSeconds = 0.0)

/** A text change that RN has applied, but not laid out yet. */
private class TextChange(
    /** Null during a transition: its segments show the old text. */
    val old: OldText?,
    val position: TextAnchor.Position,
    val wasOnScreen: Boolean,
) {
  /** Whether it may animate. Updates in one frame are one change, which may if any of them may. */
  var animates = false
  var options = NO_TRANSITION
}

class JBAnimatedTextView(context: Context) : ReactTextView(context) {
  internal var contentOptions = NO_TRANSITION
  internal var revealOptions = NO_REVEAL
  /** Canonical transitionKey (TransitionKey.kt); null: no key, every change animates. */
  var transitionKey: String? = null
  /** Canonical changeKey; null: only another text is a change. */
  var changeKey: String? = null

  /** The text and changeKey RN gave last; null: no text yet, so nothing to animate from. */
  private var lastText: CharSequence? = null
  private var lastChangeKey: String? = null
  /** The key when the text last changed. A text change animates only if the key differs. */
  private var keyAtLastTextChange: String? = null
  /** The reveal runs once per mounted view, the first time it shows non-empty text. */
  private var hasRevealed = false
  /** Before that nobody saw its text: RN may mount a view with an empty one and set the real one right after. */
  private var hasLayout = false
  /** Until the view is in a window. */
  private var isRevealPending = false

  /** RN clips its text to the box with overflow 'hidden', so the segments are clipped too. */
  private var isClipped = false
  /** RN's adjustsFontSizeToFit, recorded from its own setter ([setAdjustFontSizeToFit]). */
  private var isFontSizeAdjustedToFit = false
  /**
   * Largest font size (px) RN requested for its text: RN hands the view an unscaled Spannable
   * ([setSpanned]) and adjustsFontSizeToFit scales its size spans in place when it draws.
   */
  private var requestedTextSize = 0f
  /** Throwaway recording RN's onDraw fits the font size into ([fitFontSizeLikeRN]). */
  private var fitNode: RenderNode? = null

  private val anchor = TextAnchor(this)
  /** Non-null while the view is in a window and has something to animate. */
  private var frames: TransitionFrames? = null
  private var pendingChange: TextChange? = null
  private var animator: TextTransitionAnimator? = null
  /** What the animator's segments show: not RN's text while a change is held. */
  private var displayed: OldText? = null
  /** RN updated the text or its size: the segments may have to be drawn again. */
  private var mayBeRestyled = false
  /** Settings of the transition on screen. */
  private var runningOptions = NO_TRANSITION
  /**
   * Changes sooner than this after the transition's start are held back: one transition to the
   * latest text runs when the interval is up, with the settings of the latest change that may
   * animate ([heldOptions]).
   */
  private var minimumIntervalMs = 0L
  private var heldOptions: TransitionOptions? = null
  internal var heldUntilMs: Long? = null
    private set

  override fun setAdjustFontSizeToFit(adjustsFontSizeToFit: Boolean) {
    isFontSizeAdjustedToFit = adjustsFontSizeToFit
    super.setAdjustFontSizeToFit(adjustsFontSizeToFit)
  }

  /** RN is about to apply new text; the old Layout is still current. */
  override fun setSpanned(spanned: Spannable) {
    textWillChange(spanned)
    // Only read to notice text that adjustsFontSizeToFit scaled.
    requestedTextSize = if (isFontSizeAdjustedToFit) largestTextSize(spanned) else 0f
    mayBeRestyled = true
    super.setSpanned(spanned)
  }

  /** RN applied new props; new text, if any, comes after them. */
  fun onPropsUpdated() {
    lastText?.let(::textWillChange)
  }

  override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
    super.onSizeChanged(width, height, oldWidth, oldHeight)
    mayBeRestyled = true
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
    if (isRevealPending || pendingChange != null) currentFrames().willChange(this, false)
    if (animator != null) currentFrames().carryOn(this)
  }

  /** RN re-inserts a view when its parents change (view flattening): its transition carries on. */
  override fun onDetachedFromWindow() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) frames?.remove(this)
    frames = null
    super.onDetachedFromWindow()
  }

  /** View recycling: the next mount reveals again. */
  fun resetForRecycle() {
    cancelTransition()
    hasRevealed = false
    hasLayout = false
    keyAtLastTextChange = null
    lastText = null
    lastChangeKey = null
    // RN sends the next text only the props it sets.
    contentOptions = NO_TRANSITION
    revealOptions = NO_REVEAL
    transitionKey = null
    changeKey = null
  }

  override fun layout(left: Int, top: Int, right: Int, bottom: Int) {
    super.layout(left, top, right, bottom)
    hasLayout = true
  }

  override fun setOverflow(overflow: String?) {
    isClipped = overflow != null && overflow != "visible"
    super.setOverflow(overflow)
  }

  override fun onDraw(canvas: Canvas) {
    val animator = animator
    // Segments can't draw into a software canvas (e.g. a screenshot of the view): RN's text can.
    if (animator != null && canvas.isHardwareAccelerated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val saved = canvas.save()
      if (isClipped) BackgroundStyleApplicator.clipToPaddingBox(this, canvas)
      animator.draw(canvas)
      canvas.restoreToCount(saved)
    } else {
      super.onDraw(canvas)
    }
  }

  /** Also when it has no size (its text went away): a parent that has one draws it again. */
  internal fun redraw() {
    var view: View? = this
    while (view != null) {
      view.invalidate()
      if (view.width > 0 && view.height > 0) return
      view = view.parent as? View
    }
  }

  // Captures what a change needs from before RN applies it. What it does is decided in applyChange.
  private fun textWillChange(newText: CharSequence) {
    val oldText = lastText
    val oldChangeKey = lastChangeKey
    lastText = newText
    lastChangeKey = changeKey
    // Plain text: nothing to capture or decide.
    if (contentOptions.mode == TextTransitionMode.NONE &&
        revealOptions.mode == TextTransitionMode.NONE &&
        animator == null &&
        pendingChange == null &&
        !isRevealPending) {
      if (newText.isNotEmpty()) hasRevealed = true
      if (keyAtLastTextChange != transitionKey && isTextChange(oldText, newText, oldChangeKey)) {
        keyAtLastTextChange = transitionKey
      }
      return
    }
    if (!isTextChange(oldText, newText, oldChangeKey)) return

    // transitionKey: animate only if the key changed since the last text change (no key: always).
    val options = contentOptions
    val animates = TextChangeDecision.changeAnimates(options.mode, transitionKey, keyAtLastTextChange)
    keyAtLastTextChange = transitionKey

    // The first non-empty text is the reveal's, whatever the key.
    if (!hasRevealed && newText.isNotEmpty()) {
      hasRevealed = true
      if (revealOptions.mode != TextTransitionMode.NONE) {
        scheduleReveal()
        return
      }
    }
    // The reveal shows whatever the text is when it starts.
    if (isRevealPending) return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
    animator?.let { if (isFinished(it, AnimationUtils.currentAnimationTimeMillis())) cancelTransition() }
    if (!animates && animator == null && pendingChange == null) return
    if (oldText == null || !hasLayout || !canAnimate()) {
      cancelTransition()
      return
    }
    val change = pendingChange ?: captureChange(oldChangeKey)
    if (change == null) {
      cancelTransition()
      return
    }
    if (animates) {
      change.animates = true
      change.options = options
    }
    pendingChange = change
    currentFrames().willChange(this, options.glidesNeighbours)
  }

  private fun isTextChange(oldText: CharSequence?, newText: CharSequence, oldChangeKey: String?): Boolean =
      when {
        oldText == null -> true
        oldText.isEmpty() && newText.isEmpty() -> false
        else -> isNewValue(oldChangeKey, changeKey) || !TextUtils.equals(newText, oldText)
      }

  private fun isNewValue(oldKey: String?, newKey: String?) = oldKey != null && newKey != null && oldKey != newKey

  private fun canAnimate() = isAttachedToWindow && isHardwareAccelerated && ValueAnimator.areAnimatorsEnabled()

  private fun isOnScreen() = TextAnchor.isOnScreen(this, RectF(0f, 0f, width.toFloat(), height.toFloat()))

  @RequiresApi(Build.VERSION_CODES.Q)
  private fun currentFrames(): TransitionFrames = frames ?: TransitionFrames.of(this).also { frames = it }

  @RequiresApi(Build.VERSION_CODES.Q)
  private fun captureChange(changeKey: String?): TextChange? {
    val oldLayout = layout
    val oldText = oldLayout?.text?.toString() ?: text?.toString().orEmpty()
    val old =
        when {
          animator != null -> null
          // Nothing to capture (the view may have no width, or no Layout yet): every segment of the
          // new text arrives.
          oldText.isEmpty() -> OldText("", TextLayoutSummary.EMPTY, changeKey = changeKey)
          oldLayout == null || width == 0 -> return null
          else -> captureOldText(oldLayout, changeKey)
        }
    return TextChange(old, anchor.capture(), isOnScreen())
  }

  @RequiresApi(Build.VERSION_CODES.Q)
  private fun captureOldText(oldLayout: Layout, changeKey: String?): OldText {
    val text = oldLayout.text.toString()
    val originX = totalPaddingLeft.toFloat()
    val originY = totalPaddingTop.toFloat()
    // Rects of the segments a plan can refer to: this unit's, plus the whole text (fallbacks).
    val ranges = TextTransitionPlan.segmentRanges(text, contentOptions.unit) + listOf(text.indices)
    val rects = ranges.associateWith { range -> textRect(oldLayout, originX, originY, range) }
    val blurred =
        if (SegmentMotion.forMode(contentOptions.mode).hasBlur) {
          val paint = textPaint()
          rects.mapValues { (range, rect) -> BlurredGlyphs(oldLayout, originX, originY, range, rect, paint) }
        } else {
          emptyMap()
        }
    return OldText(text, layoutSummary(oldLayout), recordText(oldLayout), rects, blurred, changeKey)
  }

  /** The whole text as [layout] draws it, in view coordinates. */
  @RequiresApi(Build.VERSION_CODES.Q)
  internal fun recordText(layout: Layout): RenderNode {
    val node = RenderNode("JBText")
    node.setPosition(0, 0, width, height)
    node.clipToBounds = false
    val recording = node.beginRecording()
    applyTextPaintState()
    recording.translate(totalPaddingLeft.toFloat(), totalPaddingTop.toFloat())
    layout.draw(recording)
    node.endRecording()
    return node
  }

  /** A change that is held or not acted on yet still starts from what the segments show. */
  @RequiresApi(Build.VERSION_CODES.Q)
  private fun isFinished(animator: TextTransitionAnimator, now: Long) =
      pendingChange == null && heldOptions == null && !animator.isActive(now)

  /** Every frame of a transition. */
  @RequiresApi(Build.VERSION_CODES.Q)
  internal fun prepareFrame(now: Long) {
    val animator = animator ?: return
    if (isFinished(animator, now) || (pendingChange == null && animator.isLost)) {
      // This frame draws RN's text.
      cancelTransition()
      invalidate()
    } else {
      anchor.follow(animator)
    }
  }

  /** Acts on the change (or the reveal) that RN has laid out by now. */
  @RequiresApi(Build.VERSION_CODES.Q)
  internal fun applyChange(now: Long) {
    if (isFontSizeAdjustedToFit) fitFontSizeLikeRN()
    if (isRevealPending) {
      startReveal(now)
      return
    }
    val change = pendingChange ?: return
    pendingChange = null
    val running = animator
    // With an explicit interval, changes are also held during the delay, so texts that run as one
    // wave with different delays all take the next change at the same time.
    val holdsInDelay = change.animates && runningOptions.minIntervalSeconds > 0
    val decision =
        TextChangeDecision.decide(
            animates = change.animates,
            isRunning = running != null,
            isWaitingToStart = !holdsInDelay && running?.isWaitingToStart(now) == true,
            hasHeldChange = heldOptions != null,
            isTooSoon = running != null && now < running.transitionStartMs + minimumIntervalMs)
    if (decision == TextChangeDecision.INSTANT) return
    val newLayout = layout
    val old = displayed ?: change.old
    // Nobody sees it off screen: swap at once, like RN's text.
    if (newLayout == null || old == null || !canAnimate() || !(change.wasOnScreen || isOnScreen())) {
      cancelTransition()
      return
    }
    val isHeld = decision == TextChangeDecision.HOLD
    if (!isHeld && showsSameAs(old, newLayout)) return

    // The old text sits where the view used to be: express it in the view's coordinates now.
    anchor.moveForChange(running, change.position)
    var waitMs = 0L
    if (isHeld && running != null) {
      // A change that may not animate only gets here while an allowed one is held: it becomes part
      // of it. The segments keep showing the old text.
      if (change.animates) heldOptions = change.options
      running.shiftAll(anchor.changeOffsetX, anchor.changeOffsetY)
      anchor.track()
      if (heldUntilMs == null) heldUntilMs = running.transitionStartMs + minimumIntervalMs
      waitMs = minimumIntervalMs + ((heldOptions?.delaySeconds ?: 0.0) * 1000).roundToLong()
    } else if (change.animates) {
      startTransition(old, newLayout, change.options, now)
    } else if (running != null) {
      landChange(running, old, newLayout, now)
    }
    val animator = animator ?: return
    val duration = if (change.animates) change.options.durationSeconds else runningOptions.durationSeconds
    currentFrames().glide(this, animator, contentOptions.glidesNeighbours, waitMs, duration)
  }

  private fun showsSameAs(old: OldText, layout: Layout) =
      old.text == layout.text.toString() && !isNewValue(old.changeKey, changeKey)

  /** The held change's interval is up. */
  @RequiresApi(Build.VERSION_CODES.Q)
  internal fun showHeldChange(now: Long) {
    val options = heldOptions ?: return
    val old = displayed
    val newLayout = layout
    heldOptions = null
    heldUntilMs = null
    // The text may have gone back to what is on screen.
    if (old == null || newLayout == null || showsSameAs(old, newLayout)) return
    if (!canAnimate()) {
      cancelTransition()
      return
    }
    // The segments were already moved with the view while the change was held.
    anchor.moveForChange(animator, anchor.capture())
    startTransition(old, newLayout, options, now)
  }

  /** The text of a change held in this frame, still on screen, covers what the new layout put there. */
  @RequiresApi(Build.VERSION_CODES.Q)
  internal fun showHeldChangeOverNeighbour(now: Long) {
    if (heldTextCoversNeighbour()) showHeldChange(now)
  }

  /**
   * Whether the held text, still on screen, covers a sibling that the new layout put there.
   * Neighbours that glide wait too, and an explicit interval is always kept (texts that change
   * together).
   */
  @RequiresApi(Build.VERSION_CODES.Q)
  private fun heldTextCoversNeighbour(): Boolean {
    val options = heldOptions ?: return false
    if (options.glidesNeighbours || options.minIntervalSeconds > 0) return false
    val text = animator?.textBounds() ?: return false
    val limit = 0.25f * text.height()
    // Usually it fits where the view is now.
    if (text.left >= -limit && text.right <= width + limit) return false
    text.offset(left.toFloat(), top.toFloat())
    val siblings = parent as? ViewGroup ?: return false
    return siblings.children.any { sibling ->
      sibling !== this &&
          sibling.visibility == VISIBLE &&
          min(text.right, sibling.right.toFloat()) - max(text.left, sibling.left.toFloat()) > limit &&
          text.top < sibling.bottom && sibling.top < text.bottom &&
          !(sibling.left < right && left < sibling.right && sibling.top < bottom && top < sibling.bottom)
    }
  }

  /** The text on screen got a new style or size mid-transition (theme, font scale, a smaller row). */
  @RequiresApi(Build.VERSION_CODES.Q)
  internal fun redrawIfRestyled() {
    if (!mayBeRestyled) return
    mayBeRestyled = false
    val old = displayed ?: return
    if (isFontSizeAdjustedToFit) fitFontSizeLikeRN()
    val layout = layout ?: return
    if (!showsSameAs(old, layout)) return
    displayed = displayedText(layout)
    animator?.redraw(layout)
  }

  private fun displayedText(layout: Layout) =
      OldText(layout.text.toString(), layoutSummary(layout), changeKey = changeKey)

  private fun scheduleReveal() {
    cancelTransition()
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !ValueAnimator.areAnimatorsEnabled()) return
    isRevealPending = true
    if (isAttachedToWindow) currentFrames().willChange(this, false)
  }

  @RequiresApi(Build.VERSION_CODES.Q)
  private fun startReveal(now: Long) {
    isRevealPending = false
    val newLayout = layout ?: return
    if (newLayout.text.isEmpty() || !canAnimate()) return
    anchor.moveForChange(null, anchor.capture())
    run(null, newLayout, revealOptions, lands = false, now)
    // A change right after mount retargets at once instead of waiting for the reveal.
    minimumIntervalMs = 0
  }

  /** An allowed change: contentTransition with its own clock. */
  @RequiresApi(Build.VERSION_CODES.Q)
  private fun startTransition(old: OldText, newLayout: Layout, options: TransitionOptions, now: Long) {
    run(old, newLayout, options, lands = false, now)
    // Automatic: the transition has landed (its stagger spread plus a segment's landing time).
    // Counted from the transition's start (after its delay).
    minimumIntervalMs =
        if (options.minIntervalSeconds >= 0) (options.minIntervalSeconds * 1000).roundToLong()
        else
            (animator?.lastStaggerSpreadMs ?: 0L) +
                (TextTransitionTiming.landingTime(options.durationSeconds) * 1000).toLong()
  }

  /**
   * Re-aims the running transition at the new text with its own look (e.g. the reveal's), keeping
   * its end. Past its delay only what changed is replaced, all at once (the running stagger wave
   * carries on); in its delay it is re-aimed as a whole.
   */
  @RequiresApi(Build.VERSION_CODES.Q)
  private fun landChange(running: TextTransitionAnimator, old: OldText, newLayout: Layout, now: Long) {
    var options = runningOptions.copy(delaySeconds = 0.0, minIntervalSeconds = 0.0)
    if (!running.isWaitingToStart(now)) {
      options = options.copy(scope = TextTransitionScope.CHANGED, staggerSeconds = 0.0, arriveDelaySeconds = 0.0)
    }
    run(old, newLayout, options, lands = true, now)
  }

  /** [old] null: the reveal. */
  @RequiresApi(Build.VERSION_CODES.Q)
  private fun run(old: OldText?, newLayout: Layout, options: TransitionOptions, lands: Boolean, now: Long) {
    val from = old ?: OldText("", TextLayoutSummary.EMPTY)
    val newText = newLayout.text.toString()
    val shown = displayedText(newLayout)
    var mode = options.mode
    // Truncated or scaled text (numberOfLines / adjustsFontSizeToFit), or numeric over several
    // lines: whole text. Read from RN's layouts of both texts.
    val needsWholeText =
        TextTransitionFallback.wholeText(
            mode,
            options.unit,
            isReveal = old == null,
            adjustsFontSizeToFit = true,
            oldLayout = from.layout,
            newLayout = shown.layout)
    val plan =
        when {
          needsWholeText -> {
            mode = TextTransitionMode.FADE
            TextTransitionPlan.wholeText(from.text, newText)
          }
          old == null -> TextTransitionPlan.reveal(newText, mode, options.direction, options.unit)
          else -> TextTransitionPlan.plan(from.text, newText, mode, options.direction, options.unit, options.scope)
        }
    val frames = currentFrames()
    var current = animator
    if (current == null) {
      current = TextTransitionAnimator(this)
      animator = current
      frames.didStart(this, current, now)
    } else if (!lands) {
      frames.keepStarts()
    }
    // A change that lands keeps the running transition's settings (and its interval).
    if (!lands) {
      current.minimumDurationMs = (max(0.0, options.minIntervalSeconds) * 1000).roundToLong()
      runningOptions = options
    }
    // A change mid-transition retargets from what is on screen.
    current.retarget(plan, mode, from, newLayout, options, lands, now, anchor.changeOffsetX, anchor.changeOffsetY)
    displayed = shown
    mayBeRestyled = false
    heldOptions = null
    heldUntilMs = null
    anchor.track()
  }

  /** RN's own text drawing takes over (identical to <Text>). */
  private fun cancelTransition() {
    isRevealPending = false
    pendingChange = null
    heldOptions = null
    heldUntilMs = null
    displayed = null
    val animator = animator ?: return
    this.animator = null
    anchor.stop()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      invalidate()
      animator.release()
      frames?.didStop(this)
    }
  }

  internal fun applyTextPaintState() {
    paint.color = currentTextColor
    paint.drawableState = drawableState
  }

  /** As the text is drawn now, whatever happens to the view's own. */
  internal fun textPaint(): TextPaint {
    applyTextPaintState()
    return TextPaint(paint)
  }

  @RequiresApi(Build.VERSION_CODES.Q)
  internal fun appearanceOf(text: CharSequence, range: IntRange): TextAppearance {
    applyTextPaintState()
    return TextAppearance.of(text, range, paint)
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

  /** What RN's layout did to its text: lines, truncation, font scale (adjustsFontSizeToFit). */
  private fun layoutSummary(layout: Layout): TextLayoutSummary {
    val usedTextSize = largestTextSize(layout.text)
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
