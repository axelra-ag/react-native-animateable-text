/*
 * Custom
 *
 * Timing and per-segment looks of text transitions. Mirrors
 * android/.../TextTransitionTiming.kt; keep both in sync.
 */

#pragma once

#import <CoreGraphics/CoreGraphics.h>

#import "JBTextTransitionPlan.h"

#include <cmath>

namespace jbtext {

constexpr CGFloat kDefaultDuration = 0.5;
constexpr CGFloat kSettleOmegaTime = 9.23; // (1 + x) e^-x < 0.001
// Segments already leaving when a new change arrives hurry out over this, with this much of
// their drift.
constexpr CGFloat kHurryDuration = 0.15;
constexpr CGFloat kHurryDriftFactor = 0.25;
// The delays of a staggered change never add up to more than this, however long the text.
constexpr CGFloat kMaxStaggerSpread = 0.3;
// A change that may not animate lands by the running transition's end. With less time left than
// this, what it re-aims is shown at rest at once (a spring over fewer frames doesn't read as
// motion; the rest of the text is within a fraction of a percent of rest by then).
constexpr CGFloat kMinLandWindow = 0.05;

// In a wave, an arriving segment waits up to this for a kept one that slides out of its place, until
// no more than this part of the narrower one is covered.
constexpr CGFloat kMaxClearingWait = 0.14;
constexpr CGFloat kClearedOverlap = 0.2;

struct Look {
  CGFloat translateX = 0;
  CGFloat translateY = 0;
  CGFloat scale = 1;
  CGFloat opacity = 1;
  CGFloat blur = 0; // 0…1 of the segment's maximum blur
};

struct Motion {
  CGFloat offsetFactor; // of the line height
  CGFloat minScale;
  CGFloat blurScale; // of the maximum blur; 0: no blur
  // An arriving segment that is replaced while still fainter than this hands its timeline to
  // its replacement instead of leaving, so values that change every frame still get to show.
  CGFloat takeoverOpacity;
  // How long a segment needs to (nearly) settle, of the duration; 0: no minimum interval.
  // With one, a change that arrives before the previous transition has landed (stagger
  // spread + this) is held back and the latest one is shown when it has.
  CGFloat minIntervalFactor;

  bool hasBlur() const { return blurScale > 0; }
};

inline Motion motionForMode(JBTextTransitionMode mode)
{
  switch (mode) {
    case JBTextTransitionModeNumeric:
      return {0.5, 0.7, 1, 0, 0};
    case JBTextTransitionModeRoll:
      // 0.25 × line height ≈ 0.3 em. 0.65 × duration: a segment is ~90% settled.
      return {0.25, 1, 0.2, 0.9, 0.65};
    case JBTextTransitionModeBlur:
      return {0, 1, 1, 0, 0};
    default:
      return {0, 1, 0, 0, 0};
  }
}

inline CGFloat orDefaultDuration(CGFloat duration)
{
  return duration > 0 ? duration : kDefaultDuration;
}

inline CGFloat omegaFor(CGFloat duration)
{
  return 2 * M_PI / orDefaultDuration(duration);
}

/// Progress (0…1) of a critically damped spring that matches SwiftUI's `.smooth(duration:)`.
inline CGFloat springProgress(CGFloat time, CGFloat duration)
{
  if (time <= 0) return 0;
  CGFloat omegaTime = omegaFor(duration) * time;
  return 1 - (1 + omegaTime) * std::exp(-omegaTime);
}

inline CGFloat totalTimeFor(CGFloat duration)
{
  return kSettleOmegaTime / omegaFor(duration);
}

/// The duration whose spring settles in `totalTime`.
inline CGFloat durationForTotalTime(CGFloat totalTime)
{
  return MAX(0.001, totalTime) * 2 * M_PI / kSettleOmegaTime;
}

/// How long a segment of `mode` needs to (nearly) settle; 0: the mode has no minimum interval.
inline CGFloat settleTimeFor(JBTextTransitionMode mode, CGFloat duration)
{
  return motionForMode(mode).minIntervalFactor * orDefaultDuration(duration);
}

inline CGFloat hurryDurationFor(CGFloat duration)
{
  return MIN(kHurryDuration, orDefaultDuration(duration));
}

/// Delay between neighbouring positions, shortened so the whole change fits the spread cap.
inline CGFloat staggerStepFor(CGFloat stagger, NSInteger maxIndex)
{
  if (stagger <= 0 || maxIndex <= 0) return 0;
  return MIN(stagger, kMaxStaggerSpread / maxIndex);
}

inline CGFloat clamp01(CGFloat value)
{
  return MIN(1, MAX(0, value));
}

/// Leave: from wherever it is, drift by `drift`, shrink to `minScale`, fade out, blur in.
inline Look leaveLook(const Look &from, CGFloat p, CGFloat drift, CGFloat minScale, bool hasBlur)
{
  Look look;
  look.translateX = from.translateX;
  look.translateY = from.translateY + drift * p;
  look.scale = from.scale + (minScale - from.scale) * p;
  look.opacity = from.opacity * (1 - clamp01(p / 0.7));
  look.blur = hasBlur ? from.blur + (1 - from.blur) * clamp01(p / 0.7) : 0;
  return look;
}

/// Settle: from wherever it is to rest (no offset, full size, opaque, sharp).
inline Look settleLook(const Look &from, CGFloat p)
{
  Look look;
  look.translateX = from.translateX * (1 - p);
  look.translateY = from.translateY * (1 - p);
  look.scale = from.scale + (1 - from.scale) * p;
  look.opacity = from.opacity + (1 - from.opacity) * clamp01(p / 0.6);
  look.blur = from.blur * (1 - clamp01(p / 0.8));
  return look;
}

inline bool isRestLook(const Look &look)
{
  return std::fabs(look.translateX) < 0.01 && std::fabs(look.translateY) < 0.01 && std::fabs(look.scale - 1) < 0.001 &&
      std::fabs(look.opacity - 1) < 0.001 && look.blur < 0.001;
}

} // namespace jbtext
