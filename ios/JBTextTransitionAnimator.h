/*
 * Custom
 */

#import <UIKit/UIKit.h>

#import "JBTextSnapshot.h"
#import "JBTextTransitionPlan.h"

NS_ASSUME_NONNULL_BEGIN

/// Draws text transitions on a layer above RN's (hidden) text. Each segment animates on its
/// own timeline, so a change that arrives mid-transition retargets from what is on screen.
/// Timing and looks: JBTextTransitionTiming.h. Mirrors Android's TextTransitionAnimator.
@interface JBTextTransitionAnimator : NSObject

/// `onFinish` runs when every segment has settled or left; the caller shows RN's text again.
- (instancetype)initWithParentLayer:(CALayer *)parent onFinish:(void (^)(void))onFinish;

@property (nonatomic, readonly) BOOL isRunning;
@property (nonatomic, readonly) BOOL hasLeavingSegments;
/// Where the text it shows (or is about to) rests, in the view's coordinates.
@property (nonatomic, readonly) CGRect textBounds;

/// How long after its start the last position of the latest transition starts (its stagger spread).
@property (nonatomic, readonly) CGFloat lastStaggerSpread;
/// When the latest transition starts (media time): its change + its delay.
@property (nonatomic, readonly) CFTimeInterval transitionStart;
/// The shortest time, from its start, that a transition stays on screen (`isRunning`), even when
/// its segments are at rest sooner: until then a held change must not show.
@property (nonatomic, assign) CGFloat minimumDuration;
/// Running, and the latest transition is still in its delay (nothing of it has moved yet).
- (BOOL)isWaitingToStartAt:(CFTimeInterval)time;

/// Starts a transition, or retargets the running one. `from` is the text the plan was made
/// from (the previous text), `to` the new text. `viewOffset` is how far the view's old origin
/// is from its new one; segments already on screen are shifted by it so they don't jump.
/// `stagger` (seconds) delays each changed position after the first one that changed.
/// `now` is when the change counts from (JBTextAnchor.changeTime).
/// `delay` (seconds) shifts the whole schedule (leaving, kept and arriving segments); the text
/// on screen stays as it is meanwhile. While the running transition is still in its delay, a
/// new one joins it: it keeps that start and ignores its own `delay`.
/// `arriveDelay` (seconds) shifts the arriving segments only.
///
/// `lands`: the change may not animate (JBTextChangeDecisionLand / a Join that may not animate).
/// It re-aims the running transition at `to` and keeps its end: no new clock, no stagger wave,
/// no hurry; whatever is still moving (or newly needs to) lands by the time the running
/// transition would have, and the direction stays the running one's. Past the delay, each
/// changed position's new glyph takes over the timeline of the segment it replaces (at rest if
/// that one had landed). Requires a running transition.
- (void)transitionFrom:(JBTextSnapshot *)from
                    to:(JBTextSnapshot *)to
                  plan:(JBTextTransitionPlan *)plan
                  mode:(JBTextTransitionMode)mode
              duration:(CGFloat)duration
               stagger:(CGFloat)stagger
                 delay:(CGFloat)delay
           arriveDelay:(CGFloat)arriveDelay
                 lands:(BOOL)lands
                bounds:(CGRect)bounds
            viewOffset:(CGPoint)viewOffset
                 scale:(CGFloat)scale
                   now:(CFTimeInterval)now;

/// Called right before the commit that shows a new transition: one that started from rest counts
/// from `now`, so the time it took to set everything up isn't cut off its start.
- (void)startAt:(CFTimeInterval)now;

/// The running transition's text changed style or size (same string): its segments are redrawn from
/// `text` where they are, on their own timelines.
- (void)redrawFrom:(JBTextSnapshot *)text bounds:(CGRect)bounds scale:(CGFloat)scale;

/// Moves everything on screen by `offset` (the view moved under it) without retargeting.
- (void)shiftBy:(CGPoint)offset bounds:(CGRect)bounds;

/// Moves leaving segments (and ones waiting to leave) only, by `offset`: they stay where they are
/// on screen while the view or an ancestor moves; kept and arriving ones move with the view.
- (void)shiftLeavingBy:(CGPoint)offset;

/// Removes everything immediately (no `onFinish`).
- (void)cancel;

@end

NS_ASSUME_NONNULL_END
