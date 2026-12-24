/*
 * Custom
 *
 * When a text change resizes the text, RN moves everything around it at once. This slides those
 * neighbours from their old place to the new one with the text's own spring (`neighbours:
 * 'glide'`). Layout is final from the first frame: a neighbour is only drawn elsewhere (its
 * animation matrix, which RN and Reanimated don't use) and its box resized (the bounds of its
 * background, which RN clips its content to as well). Mirrors ios/JBNeighbourGlide.mm.
 */

package com.reactnativereanimatedtext

import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.drawable.Drawable
import android.os.Build
import android.text.Layout
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.core.view.children
import com.facebook.react.uimanager.BackgroundStyleApplicator
import com.facebook.react.uimanager.ReactOverflowView
import com.facebook.react.uimanager.style.BorderRadiusProp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

@RequiresApi(Build.VERSION_CODES.Q)
internal class NeighbourGlide(private val onIdle: () -> Unit) {
  private class Registration(
      val text: JBAnimatedTextView,
      val animator: TextTransitionAnimator,
      val glides: Boolean,
      val waitMs: Long,
      val duration: Double,
  )

  private class Frame(view: View) {
    val left = view.left
    val top = view.top
    val width = view.width
    val height = view.height
    /** RN gives a text a new object for every update. */
    val text: CharSequence? = (view as? TextView)?.text
  }

  private class Move(from: Frame, view: View) {
    val x = (from.left - view.left).toFloat()
    val y = (from.top - view.top).toFloat()
    val width = (from.width - view.width).toFloat()
    /** A <Text> with other text or lines than before: the old box doesn't fit them. */
    val isNewText =
        view is TextView && (from.height != view.height || from.text.toString() != view.text.toString())
    /** How far a <Text>'s content was from its new place in the box because of the box's width. */
    val contentOffset: Float =
        when {
          view !is TextView -> 0f
          // Its width is its own: what its layout pinned (an edge or the centre) is what moved least.
          isNewText -> listOf(0f, width / 2, width).minBy { abs(x + it) }
          else -> width * contentAnchor(view.layout)
        }
  }

  /** Why a view moves: the text it follows. */
  private class Claim(
      val by: Registration,
      val move: Move,
      val isAncestor: Boolean,
      val isInRow: Boolean,
      val distance: Float,
      /** Takes room the text gives up, so it waits until the text's last glyph leaves. */
      val closesIn: Boolean,
  ) {
    /** Follows a text in its own row, one that glides, and the nearest of those. */
    fun isBefore(other: Claim): Boolean =
        when {
          isInRow != other.isInRow -> isInRow
          by.glides != other.by.glides -> by.glides
          else -> distance < other.distance
        }
  }

  /** Where everything around the texts that change was, before RN lays out the change. */
  private val frames = HashMap<View, Frame>()
  private val capturedParents = HashSet<ViewGroup>()
  private val registrations = mutableListOf<Registration>()
  private val gliding = LinkedHashMap<View, GlidingView>()

  val isIdle: Boolean
    get() = gliding.isEmpty()

  fun captureAround(text: View) {
    var parent = text.parent as? ViewGroup
    while (parent != null && capturedParents.add(parent)) {
      for (child in parent.children) capture(child)
      if (TextAnchor.isScrollContainer(parent)) return
      parent = parent.parent as? ViewGroup
    }
  }

  private fun capture(view: View) {
    if (frames.containsKey(view) || isNew(view)) return
    frames[view] = Frame(view)
    if (view is ViewGroup) for (child in view.children) capture(child)
  }

  /**
   * [text] started, re-aimed or held a transition in this frame: [animator] moves its glyphs. With
   * [glides], its neighbours follow [waitMs] after the animator's start, over [duration] (seconds).
   */
  fun register(
      text: JBAnimatedTextView,
      animator: TextTransitionAnimator,
      glides: Boolean,
      waitMs: Long,
      duration: Double,
  ) {
    registrations.add(Registration(text, animator, glides, waitMs, duration))
  }

  /** RN has laid out the change. */
  fun start(now: Long) {
    if (registrations.any { it.glides }) startGlides(now)
    discardCapture()
  }

  fun discardCapture() {
    registrations.clear()
    frames.clear()
    capturedParents.clear()
  }

  private fun startGlides(now: Long) {
    val ancestors = HashSet<View>()
    for (registration in registrations) {
      var view: View? = registration.text
      while (view != null && ancestors.add(view)) view = view.parent as? View
    }
    val claims = LinkedHashMap<View, Claim>()
    for (registration in registrations) claimAround(registration, ancestors, claims)
    for ((view, claim) in claims) {
      if (!claim.by.glides) continue
      // E.g. a row further down the list, next to a text that swapped at once.
      if (!isOnScreen(view, claim.move)) {
        stop(view)
        continue
      }
      val animator = claim.by.animator
      val startMs =
          animator.transitionStartMs + claim.by.waitMs + (if (claim.closesIn) animator.lastStaggerSpreadMs else 0L)
      val timing = Glide(0f, startMs, claim.by.duration, animator)
      if (claim.isAncestor) {
        // Only its box: its content stays where the final layout puts it.
        if (drawsBox(view)) {
          glidingView(view).slide(0f, claim.move.x, claim.move.x + claim.move.width, timing, now)
        }
      } else {
        slide(view, claim.move, timing, now)
      }
    }
  }

  /**
   * Claims everything the text's resize may have moved: siblings at each level, up to the first
   * ancestor that kept its frame (nothing outside it can have moved) or a scroll container.
   */
  private fun claimAround(registration: Registration, ancestors: Set<View>, claims: MutableMap<View, Claim>) {
    fun claim(view: View, claim: Claim) {
      val other = claims[view]
      if (other == null || claim.isBefore(other)) claims[view] = claim
    }
    var view: View = registration.text
    val text = RectF(0f, 0f, view.width.toFloat(), view.height.toFloat())
    while (true) {
      val parent = view.parent as? ViewGroup ?: return
      // Now in the parent's coordinates.
      text.offset(view.left.toFloat(), view.top.toFloat())
      for (sibling in parent.children) {
        // A view around another animated text: that text places its own glyphs.
        if (sibling === view || sibling in ancestors) continue
        val move = moveOf(sibling) ?: continue
        val isInRow = sibling.top + ROUNDING < text.bottom && text.top + ROUNDING < sibling.bottom
        // RN lifts the children of a plain box next to it: then the box is around the text.
        val isAround = sibling.left <= text.left + ROUNDING && sibling.right >= text.right - ROUNDING
        val distance =
            if (isAround) distanceToMovingEdge(sibling.left, sibling.right, move, text)
            else max(sibling.left - text.right, text.left - sibling.right)
        val isAfter = sibling.left + sibling.right > text.left + text.right
        val closesIn =
            when {
              isAround -> move.width > 0
              isAfter -> move.x > 0
              else -> move.x + move.width < 0
            }
        claim(sibling, Claim(registration, move, false, isInRow, distance, closesIn))
      }
      if (TextAnchor.isScrollContainer(parent)) return
      // Views without a tag (e.g. a library's containers) don't stop the search.
      if (parent.id > 0) {
        val move = moveOf(parent) ?: return
        val distance = distanceToMovingEdge(parent.scrollX, parent.scrollX + parent.width, move, text)
        claim(parent, Claim(registration, move, true, true, distance, move.width > 0))
      }
      text.offset(-parent.scrollX.toFloat(), -parent.scrollY.toFloat())
      view = parent
    }
  }

  private fun moveOf(view: View): Move? {
    val frame = frames[view] ?: return null
    if (frame.left == view.left && frame.width == view.width) return null
    return Move(frame, view)
  }

  private fun distanceToMovingEdge(left: Int, right: Int, move: Move, text: RectF): Float =
      if (abs(move.x) > 0.01f) text.left - left else right - text.right

  /** Before or after the move. */
  private fun isOnScreen(view: View, move: Move): Boolean {
    val rect = RectF(0f, 0f, view.width.toFloat(), view.height.toFloat())
    rect.union(RectF(rect).apply { offset(move.x, move.y) })
    return TextAnchor.isOnScreen(view, rect)
  }

  private fun slide(view: View, move: Move, timing: Glide, now: Long) {
    val left = if (move.isNewText) 0f else -move.contentOffset
    val right = if (move.isNewText) 0f else move.width - move.contentOffset
    glidingView(view).slide(move.x + move.contentOffset, left, right, timing, now)
    if (move.width == 0f || view !is ViewGroup) return
    for (child in view.children) moveOf(child)?.let { slide(child, it, timing, now) }
  }

  private fun glidingView(view: View) =
      gliding.getOrPut(view) {
        GlidingView(view) {
          gliding.remove(view)
          onIdle()
        }
      }

  private fun stop(view: View) {
    gliding.remove(view)?.stop()
    if (view is ViewGroup) for (child in view.children) stop(child)
  }

  /** The transitions of [animators] start [lateMs] later than planned, so what follows them does. */
  fun postpone(animators: List<TextTransitionAnimator>, lateMs: Long) {
    for (view in gliding.values) view.postpone(animators, lateMs)
  }

  fun draw(now: Long) {
    val views = gliding.values.iterator()
    while (views.hasNext()) {
      val view = views.next()
      if (view.draw(now)) continue
      views.remove()
      view.stop()
    }
  }
}

/** RN rounds a view's position and size to pixels separately, so edges that touch can be this far off. */
private const val ROUNDING = 1

/** Slides back from [offset], in step with a text. */
private data class Glide(
    val offset: Float,
    val startMs: Long,
    val duration: Double,
    val with: TextTransitionAnimator,
) {
  private val elapsedAtEndMs = (TextTransitionTiming.totalTime(duration) * 1000).toLong()

  fun isOver(now: Long) = now >= startMs + elapsedAtEndMs

  fun offsetAt(now: Long): Float =
      if (isOver(now)) 0f else offset * (1 - TextTransitionTiming.progress((now - startMs) / 1000.0, duration))
}

/** Glides that add up, so one that starts during another carries on smoothly from it. */
private class SlidingValue {
  private var glides = emptyList<Glide>()

  val isAtRest: Boolean
    get() = glides.isEmpty()

  fun slide(offset: Float, timing: Glide, now: Long) {
    if (abs(offset) < 0.01f) return
    // A newer change replaced the one that these were waiting for: one glide covers both.
    val (pending, moving) = glides.partition { it.startMs > now }
    glides = moving + timing.copy(offset = offset + pending.sumOf { it.offset.toDouble() }.toFloat())
  }

  fun postpone(animators: List<TextTransitionAnimator>, lateMs: Long) {
    glides = glides.map { if (it.with in animators) it.copy(startMs = it.startMs + lateMs) else it }
  }

  fun at(now: Long): Float {
    if (glides.any { it.isOver(now) }) glides = glides.filterNot { it.isOver(now) }
    return glides.fold(0f) { sum, glide -> sum + glide.offsetAt(now) }
  }
}

@RequiresApi(Build.VERSION_CODES.Q)
private class GlidingView(private val view: View, private val onDetached: () -> Unit) : View.OnAttachStateChangeListener {
  private val x = SlidingValue()
  /** The box's edges, relative to the view. */
  private val left = SlidingValue()
  private val right = SlidingValue()
  private val matrix = Matrix()

  /** The box whose bounds were last set, and the view's size then. */
  private var box: Drawable? = null
  private var boxWidth = 0
  private var boxHeight = 0

  init {
    view.addOnAttachStateChangeListener(this)
  }

  fun slide(x: Float, left: Float, right: Float, timing: Glide, now: Long) {
    this.x.slide(x, timing, now)
    if (!drawsBox(view)) return
    this.left.slide(left, timing, now)
    this.right.slide(right, timing, now)
  }

  fun postpone(animators: List<TextTransitionAnimator>, lateMs: Long) {
    for (value in arrayOf(x, left, right)) value.postpone(animators, lateMs)
  }

  /** Returns false once the view is where RN put it. */
  fun draw(now: Long): Boolean {
    val offset = x.at(now)
    val leftOffset = left.at(now)
    val rightOffset = right.at(now)
    if (x.isAtRest && left.isAtRest && right.isAtRest) return false
    matrix.setTranslate(offset, 0f)
    view.setAnimationMatrix(matrix)
    if (!left.isAtRest || !right.isAtRest || box != null) resizeBox(leftOffset, rightOffset)
    return true
  }

  private fun resizeBox(leftOffset: Float, rightOffset: Float) {
    if (view.background == null) {
      // Clips its content without drawing anything: an empty background gives the clip its bounds.
      BackgroundStyleApplicator.setBorderRadius(view, BorderRadiusProp.BORDER_RADIUS, null)
    }
    val background = view.background ?: return
    if (background !== box || view.width != boxWidth || view.height != boxHeight) {
      box = background
      boxWidth = view.width
      boxHeight = view.height
      settleBackgroundBounds()
    }
    val left = leftOffset.roundToInt()
    background.setBounds(left, 0, max(left, view.width + rightOffset.roundToInt()), view.height)
  }

  /**
   * A View sets its background's bounds the first time it draws after either changed, which would
   * undo ours: let it, in a recording nobody sees (its children keep what they record).
   */
  private fun settleBackgroundBounds() {
    val node = RenderNode("JBGlidingBox")
    node.setPosition(0, 0, max(1, view.width), max(1, view.height))
    view.draw(node.beginRecording())
    node.endRecording()
    node.discardDisplayList()
  }

  fun stop() {
    view.removeOnAttachStateChangeListener(this)
    view.setAnimationMatrix(null)
    if (box != null && box === view.background) box?.setBounds(0, 0, view.width, view.height)
  }

  override fun onViewAttachedToWindow(view: View) {}

  override fun onViewDetachedFromWindow(view: View) {
    stop()
    onDetached()
  }
}

/** RN added the view in this change and hasn't laid it out yet, so it doesn't come from anywhere. */
private fun isNew(view: View): Boolean =
    !view.isLaidOut && view.left == 0 && view.top == 0 && view.width == 0 && view.height == 0

/** Whether something of the view shows its size: a background, a border or a clip. */
private fun drawsBox(view: View): Boolean =
    view.background != null || (view !is TextView && (view as? ReactOverflowView)?.overflow.let { it == "hidden" || it == "scroll" })

/** Which part of a line's free space is before it: 0 at the left edge, 1 at the right one. */
private fun contentAnchor(layout: Layout?): Float {
  if (layout == null || layout.lineCount == 0) return 0f
  val isRtl = layout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT
  // By name: ALIGN_LEFT and ALIGN_RIGHT aren't public.
  return when (layout.getParagraphAlignment(0).name) {
    "ALIGN_CENTER" -> 0.5f
    "ALIGN_LEFT" -> 0f
    "ALIGN_RIGHT" -> 1f
    "ALIGN_OPPOSITE" -> if (isRtl) 0f else 1f
    else -> if (isRtl) 1f else 0f
  }
}
