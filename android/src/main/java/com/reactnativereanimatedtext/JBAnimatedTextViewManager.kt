package com.reactnativereanimatedtext

import com.facebook.react.bridge.Dynamic
import com.facebook.react.module.annotations.ReactModule
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.annotations.ReactProp
import com.facebook.react.views.text.ReactTextView
import com.facebook.react.views.text.ReactTextViewManager
import kotlin.math.max

@ReactModule(name = JBAnimatedTextViewManager.REACT_CLASS)
class JBAnimatedTextViewManager : ReactTextViewManager() {
  override fun getName(): String = REACT_CLASS

  override fun createViewInstance(context: ThemedReactContext): ReactTextView = JBAnimatedTextView(context)

  override fun onAfterUpdateTransaction(view: ReactTextView) {
    super.onAfterUpdateTransaction(view)
    (view as? JBAnimatedTextView)?.onPropsUpdated()
  }

  override fun prepareToRecycleView(reactContext: ThemedReactContext, view: ReactTextView): ReactTextView? {
    (view as? JBAnimatedTextView)?.resetForRecycle()
    return super.prepareToRecycleView(reactContext, view)
  }

  // A string, number, boolean or array of those (from a React prop or useAnimatedProps);
  // normalised to one canonical string. Null or missing: no key.
  @ReactProp(name = "transitionKey")
  fun setTransitionKey(view: ReactTextView, key: Dynamic?) {
    (view as? JBAnimatedTextView)?.transitionKey = TransitionKey.fromDynamic(key)
  }

  @ReactProp(name = "changeKey")
  fun setChangeKey(view: ReactTextView, key: Dynamic?) {
    (view as? JBAnimatedTextView)?.changeKey = TransitionKey.fromDynamic(key)
  }

  @ReactProp(name = "contentTransitionType")
  fun setContentTransitionType(view: ReactTextView, type: String?) =
      view.content { copy(mode = TextTransitionMode.fromString(type)) }

  @ReactProp(name = "contentTransitionDuration", defaultFloat = 0f)
  fun setContentTransitionDuration(view: ReactTextView, durationMs: Float) =
      view.content { copy(durationSeconds = durationMs / 1000.0) }

  @ReactProp(name = "contentTransitionDirection")
  fun setContentTransitionDirection(view: ReactTextView, direction: String?) =
      view.content { copy(direction = direction ?: "auto") }

  @ReactProp(name = "contentTransitionUnit")
  fun setContentTransitionUnit(view: ReactTextView, unit: String?) =
      view.content { copy(unit = TextTransitionUnit.fromString(unit)) }

  @ReactProp(name = "contentTransitionStagger", defaultFloat = 0f)
  fun setContentTransitionStagger(view: ReactTextView, staggerMs: Float) =
      view.content { copy(staggerSeconds = max(0f, staggerMs) / 1000.0) }

  @ReactProp(name = "contentTransitionScope")
  fun setContentTransitionScope(view: ReactTextView, scope: String?) =
      view.content { copy(scope = TextTransitionScope.fromString(scope)) }

  @ReactProp(name = "contentTransitionMinInterval", defaultFloat = -1f)
  fun setContentTransitionMinInterval(view: ReactTextView, intervalMs: Float) =
      view.content { copy(minIntervalSeconds = intervalMs / 1000.0) }

  @ReactProp(name = "contentTransitionDelay", defaultFloat = 0f)
  fun setContentTransitionDelay(view: ReactTextView, delayMs: Float) =
      view.content { copy(delaySeconds = max(0f, delayMs) / 1000.0) }

  @ReactProp(name = "contentTransitionArriveDelay", defaultFloat = 0f)
  fun setContentTransitionArriveDelay(view: ReactTextView, delayMs: Float) =
      view.content { copy(arriveDelaySeconds = max(0f, delayMs) / 1000.0) }

  @ReactProp(name = "contentTransitionNeighbours")
  fun setContentTransitionNeighbours(view: ReactTextView, neighbours: String?) =
      view.content { copy(glidesNeighbours = neighbours == "glide") }

  @ReactProp(name = "revealType")
  fun setRevealType(view: ReactTextView, type: String?) =
      view.reveal { copy(mode = TextTransitionMode.fromString(type)) }

  @ReactProp(name = "revealDuration", defaultFloat = 0f)
  fun setRevealDuration(view: ReactTextView, durationMs: Float) =
      view.reveal { copy(durationSeconds = durationMs / 1000.0) }

  @ReactProp(name = "revealDirection")
  fun setRevealDirection(view: ReactTextView, direction: String?) =
      view.reveal { copy(direction = if (direction == "down") "down" else "up") }

  @ReactProp(name = "revealUnit")
  fun setRevealUnit(view: ReactTextView, unit: String?) =
      view.reveal { copy(unit = TextTransitionUnit.fromString(unit)) }

  @ReactProp(name = "revealStagger", defaultFloat = 0f)
  fun setRevealStagger(view: ReactTextView, staggerMs: Float) =
      view.reveal { copy(staggerSeconds = max(0f, staggerMs) / 1000.0) }

  @ReactProp(name = "revealDelay", defaultFloat = 0f)
  fun setRevealDelay(view: ReactTextView, delayMs: Float) =
      view.reveal { copy(delaySeconds = max(0f, delayMs) / 1000.0) }

  private inline fun ReactTextView.content(update: TransitionOptions.() -> TransitionOptions) {
    if (this is JBAnimatedTextView) contentOptions = contentOptions.update()
  }

  private inline fun ReactTextView.reveal(update: TransitionOptions.() -> TransitionOptions) {
    if (this is JBAnimatedTextView) revealOptions = revealOptions.update()
  }

  companion object {
    const val REACT_CLASS = "JBAnimatedText"
  }
}
