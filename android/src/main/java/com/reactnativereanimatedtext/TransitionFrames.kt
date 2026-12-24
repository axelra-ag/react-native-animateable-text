/*
 * Custom
 *
 * Runs the transitions of one window, once per frame right before it draws: after RN has laid
 * out everything the frame changes, so texts that change together share one clock and their
 * neighbours' old and new places are known. Does what iOS's mount observer, JBTextAnchor's run
 * loop observer and the held changes' timers do.
 */

package com.reactnativereanimatedtext

import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.AnimationUtils
import androidx.annotation.RequiresApi
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.max

// A first frame later than this is no slow set-up: the window wasn't drawing.
private const val MAX_LATE_MS = 1000L

@RequiresApi(Build.VERSION_CODES.Q)
internal class TransitionFrames private constructor(root: View) : ViewTreeObserver.OnPreDrawListener {
  private val root = WeakReference(root)
  private val changed = LinkedHashSet<JBAnimatedTextView>()
  private val running = LinkedHashSet<JBAnimatedTextView>()
  private val neighbours = NeighbourGlide(::stopIfIdle)
  private var isObserving = false
  private var isInFrame = false

  /** Transitions started from rest by the last frame that started any, and when. */
  private val started = mutableListOf<TextTransitionAnimator>()
  private var startedMs = 0L

  private val frameMs: Double
    get() = 1000.0 / (root.get()?.display?.refreshRate?.takeIf { it > 0 } ?: 60f)

  /** [text] has a change (or its reveal) to act on; called before RN lays anything out. */
  fun willChange(text: JBAnimatedTextView, glidesNeighbours: Boolean) {
    changed.add(text)
    if (glidesNeighbours) neighbours.captureAround(text)
    observe(text)
  }

  /** [text] is back in a window with its transition still running. */
  fun carryOn(text: JBAnimatedTextView) {
    running.add(text)
    observe(text)
  }

  private fun observe(text: JBAnimatedTextView) {
    if (!isObserving) {
      isObserving = true
      text.viewTreeObserver.addOnPreDrawListener(this)
    }
    text.redraw()
  }

  fun didStart(text: JBAnimatedTextView, animator: TextTransitionAnimator, now: Long) {
    running.add(text)
    if (startedMs == now) started.add(animator)
  }

  /** A running transition was re-aimed: everything that starts with it counts from the change. */
  fun keepStarts() {
    startedMs = 0L
    started.clear()
  }

  fun glide(text: JBAnimatedTextView, animator: TextTransitionAnimator, glides: Boolean, waitMs: Long, duration: Double) =
      neighbours.register(text, animator, glides, waitMs, duration)

  /** [text] shows RN's text again. */
  fun didStop(text: JBAnimatedTextView) {
    running.remove(text)
    stopIfIdle()
  }

  /** [text] left the window. */
  fun remove(text: JBAnimatedTextView) {
    changed.remove(text)
    didStop(text)
  }

  override fun onPreDraw(): Boolean {
    val now = AnimationUtils.currentAnimationTimeMillis()
    isInFrame = true
    postponeLateStarts(now)
    for (text in running.toList()) text.prepareFrame(now)
    showHeldChanges(now)

    val changes = changed.toList()
    changed.clear()
    if (changes.isNotEmpty()) startedMs = now
    for (text in changes) text.applyChange(now)
    neighbours.start(now)
    for (text in changes) text.showHeldChangeOverNeighbour(now)
    for (text in running) text.redrawIfRestyled()

    neighbours.draw(now)
    for (text in running) text.redraw()
    isInFrame = false
    stopIfIdle()
    if (isObserving) root.get()?.postOnAnimation(nextFrame)
    return true
  }

  private val nextFrame = Runnable { askForFrame() }

  /**
   * Asks for the next frame, in its animation step: this frame draws the texts anyway, so asking
   * now would be ignored. From a text, so only what moves is drawn again and not the whole window.
   */
  private fun askForFrame() {
    if (!isObserving) return
    val text = running.firstOrNull { it.isShown }
    if (text != null) text.redraw() else root.get()?.invalidate()
  }

  /** Set-up time never eats the start of a transition: its second frame is one frame into it. */
  private fun postponeLateStarts(now: Long) {
    if (started.isEmpty()) return
    val late = (now - startedMs - frameMs).toLong()
    if (late > frameMs / 2 && late < MAX_LATE_MS) {
      for (animator in started) animator.postponeBy(late)
      neighbours.postpone(started, late)
    }
    started.clear()
  }

  /**
   * Shows the held changes that are due, all counted from when they were due (where their
   * neighbours' glides start too), and with them the ones due within a frame.
   */
  private fun showHeldChanges(now: Long) {
    while (true) {
      val due = running.mapNotNull { it.heldUntilMs }.minOrNull() ?: return
      if (due > now) return
      for (text in running.toList()) {
        val heldUntil = text.heldUntilMs ?: continue
        if (heldUntil < due + frameMs) text.showHeldChange(max(due, now - (2 * frameMs).toLong()))
      }
    }
  }

  private fun stopIfIdle() {
    if (!isObserving || isInFrame || changed.isNotEmpty() || running.isNotEmpty() || !neighbours.isIdle) return
    isObserving = false
    started.clear()
    neighbours.discardCapture()
    root.get()?.viewTreeObserver?.removeOnPreDrawListener(this)
  }

  companion object {
    private val windows = WeakHashMap<View, TransitionFrames>()

    /** For the window [view] is attached to. */
    fun of(view: View): TransitionFrames = view.rootView.let { root -> windows.getOrPut(root) { TransitionFrames(root) } }
  }
}
