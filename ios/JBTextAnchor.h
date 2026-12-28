/*
 * Custom
 */

#import <UIKit/UIKit.h>

#import "JBTextTransitionAnimator.h"

NS_ASSUME_NONNULL_BEGIN

/// Where layout puts a view's text, ignoring scrolling and transforms: the view's origin in the
/// nearest scroll view's content, or in the window when there is none. Leaving segments (and ones waiting to leave) stay where they
/// were in that space, whatever moved: the view, its parent or any ancestor (e.g. a pill that
/// shrinks while the text's frame inside it stays the same). Captured before a mount transaction
/// applies anything (`captureBeforeMount`), compared when the change is applied
/// (`getOffsetSinceCapture:`), and followed while a transition runs (`follow`: on mount
/// transactions and from a run loop observer right before Core Animation commits each frame).
/// Mirrors Android's TextAnchor.
@interface JBTextAnchor : NSObject

- (instancetype)initWithView:(UIView *)view;

/// The time a change made now counts from: the same for every text that changes before the next
/// commit, so they stay in step.
+ (CFTimeInterval)changeTime;
/// Changes until the next commit count from `time` (held ones: when they were due), unless one was
/// made already.
+ (void)startChangesAt:(CFTimeInterval)time;
/// A running transition was re-aimed at `changeTime`: ones that start from rest before the same
/// commit count from it too, instead of from the commit (`startAt:`).
+ (void)keepChangeTime;
/// Core Animation is committing the changes (a new transition's layer is laid out). It may do so
/// before the run loop observer runs: starting the transitions after that would play them twice.
+ (void)willCommit;

/// Whether `rect` of `view` is in the view's window, or close enough to scroll in while a
/// transition runs. What isn't swaps at once.
+ (BOOL)isRect:(CGRect)rect onScreenInView:(UIView *)view;

/// Before a mount transaction that changes the text applies anything (mountingTransactionWillMount:).
- (void)captureBeforeMount;
/// The capture means nothing any more: the transaction is done, or the view was moved to another
/// superview or window.
- (void)discardCapture;
/// How far the view's origin before this mount transaction is from its origin now, in the view's
/// coordinates. NO when there is no usable capture (the view was just inserted or re-parented, or
/// it is in another scroll view or window now).
- (BOOL)getOffsetSinceCapture:(CGPoint *)offset;

/// `animator`'s leaving segments are placed for where the view is now; while it runs, `follow`
/// keeps them there, and right before the commit a new transition gets its start (`startAt:`).
- (void)trackAnimator:(JBTextTransitionAnimator *)animator;
/// Shifts the tracked animator's leaving segments by how far the view moved since; stops once the
/// animator has finished.
- (void)follow;
- (void)stop;

@end

NS_ASSUME_NONNULL_END
