/*
 * Custom
 *
 * Where layout puts a view's text, ignoring scrolling and transforms. Leaving segments (and ones waiting to
 * leave) stay where they were relative to the nearest scroll container's content, or the root
 * when there is none, whatever moved: the view, its parent or any ancestor (e.g. a pill that
 * shrinks while the text's frame inside it stays the same). Measured before RN applies a change
 * (a Fabric batch applies every state update before any layout), again when RN has laid it out,
 * and on every frame while a transition runs.
 * Scrolling the container changes none of it, so glyphs scroll with the content. Mirrors
 * ios/JBTextAnchor.mm.
 */

package com.reactnativereanimatedtext

import android.graphics.RectF
import android.os.Build
import android.view.View
import android.view.ViewParent
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import androidx.annotation.RequiresApi
import androidx.core.view.ScrollingView

internal class TextAnchor(private val view: View) {
  /** Where the view was when a change was captured. */
  class Position(
      /** Relative to [reference] (see [measure]). */
      val x: Float,
      val y: Float,
      val reference: ViewParent?,
      /** Where the view was in its parent (fallback when [reference] changed). */
      val left: Int,
      val top: Int,
  )

  /** Result of [measure] (fields: no allocation per frame). */
  private var x = 0f
  private var y = 0f
  private var reference: ViewParent? = null
  /** The anchor the leaving segments are placed for (null: none yet). */
  private var trackedX = 0f
  private var trackedY = 0f
  private var trackedReference: ViewParent? = null

  /** Result of [moveForChange]. */
  var changeOffsetX = 0f
    private set
  var changeOffsetY = 0f
    private set

  /**
   * The view's origin relative to the nearest scroll container's content (or the root): the sum
   * of left/top up the parent chain, minus the scroll of the ancestors in between (not the
   * container's own scroll). Transforms are left out on purpose: text on a row that slides or
   * scales as a whole moves with it; only layout moves are cancelled out.
   */
  private fun measure() {
    var x = 0f
    var y = 0f
    var current: View = view
    while (true) {
      x += current.left
      y += current.top
      val parent = current.parent
      if (parent !is View || isScrollContainer(parent)) {
        reference = parent
        break
      }
      x -= parent.scrollX
      y -= parent.scrollY
      current = parent
    }
    this.x = x
    this.y = y
  }

  fun capture(): Position {
    measure()
    return Position(x, y, reference, view.left, view.top)
  }

  /** The leaving segments are placed for where the view is now. */
  fun track() {
    measure()
    trackedX = x
    trackedY = y
    trackedReference = reference
  }

  fun stop() {
    trackedReference = null
  }

  /** Every frame of a transition: leaving segments stay put while the view or an ancestor moves. */
  @RequiresApi(Build.VERSION_CODES.Q)
  fun follow(animator: TextTransitionAnimator) {
    if (trackedReference == null) return
    measure()
    if (reference === trackedReference) animator.shiftLeaving(trackedX - x, trackedY - y)
    trackedX = x
    trackedY = y
    trackedReference = reference
  }

  /**
   * A change whose old text was on screen at [old]: leaving segments are moved to that anchor
   * (in case something moved since the last frame), then [changeOffsetX]/[changeOffsetY] is how
   * far the old origin is from the view's origin now, in view coordinates: everything on screen
   * is shifted by it, so nothing jumps, and kept segments slide from there.
   */
  @RequiresApi(Build.VERSION_CODES.Q)
  fun moveForChange(animator: TextTransitionAnimator?, old: Position) {
    if (animator != null && trackedReference != null && trackedReference === old.reference) {
      animator.shiftLeaving(trackedX - old.x, trackedY - old.y)
    }
    measure()
    if (old.reference != null && old.reference === reference) {
      changeOffsetX = old.x - x
      changeOffsetY = old.y - y
    } else {
      // Moved to another scroll container or root: only the view's own move is known.
      changeOffsetX = (old.left - view.left).toFloat()
      changeOffsetY = (old.top - view.top).toFloat()
    }
  }

  companion object {
    private const val OFF_SCREEN_MARGIN_DP = 100

    /** Whether [rect] of [view] is in its window, or close to it. */
    fun isOnScreen(view: View, rect: RectF): Boolean {
      if (!view.isAttachedToWindow) return false
      val origin = IntArray(2).also(view::getLocationInWindow)
      val margin = OFF_SCREEN_MARGIN_DP * view.resources.displayMetrics.density
      val window = view.rootView
      return rect.left + origin[0] < window.width + margin &&
          rect.right + origin[0] > -margin &&
          rect.top + origin[1] < window.height + margin &&
          rect.bottom + origin[1] > -margin
    }

    /**
     * Whether [parent] scrolls its content (RN's ScrollView / horizontal ScrollView,
     * NestedScrollView, RecyclerView): positions are measured in its content, so scrolling never
     * counts as movement.
     */
    fun isScrollContainer(parent: ViewParent): Boolean =
        parent is ScrollView || parent is HorizontalScrollView || parent is ScrollingView
  }
}
