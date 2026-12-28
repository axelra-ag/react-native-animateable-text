/*
 * Custom
 */

#import "JBTextAnchor.h"

#import "JBNeighbourGlide.h"

#include <cmath>

// Anchors of running transitions, all served by one run loop observer.
static NSHashTable<JBTextAnchor *> *following;
static CFRunLoopObserverRef observer;
static CFTimeInterval changeTime; // 0: nothing has changed since the last commit
static BOOL keepsChangeTime;

@interface JBTextAnchor ()
- (void)commitAt:(CFTimeInterval)now;
@end

namespace {
struct Anchor {
  CGPoint origin = CGPointZero;
  /// The nearest scroll view, or the window (nil: not in a window).
  __weak UIView *reference = nil;
};

// From layout alone (centre and size): transforms are left out on purpose. Text on a row that
// slides or scales as a whole moves with it; only layout moves are cancelled out.
Anchor anchorOf(UIView *view)
{
  Anchor anchor;
  UIWindow *window = view.window;
  if (!window) return anchor;
  while (view) {
    CGPoint center = view.center;
    CGSize size = view.bounds.size;
    anchor.origin.x += center.x - size.width / 2;
    anchor.origin.y += center.y - size.height / 2;
    view = view.superview;
    if (view == window || [view isKindOfClass:UIScrollView.class]) break;
    anchor.origin.x -= view.bounds.origin.x;
    anchor.origin.y -= view.bounds.origin.y;
  }
  anchor.reference = view;
  return anchor;
}

void commitChanges()
{
  // New transitions start in one transaction: without it each text would commit on its own.
  BOOL startsTransitions = changeTime != 0;
  CFTimeInterval now = keepsChangeTime ? changeTime : CACurrentMediaTime();
  changeTime = 0;
  keepsChangeTime = NO;
  if (startsTransitions) [CATransaction begin];
  for (JBTextAnchor *anchor in following.allObjects) [anchor commitAt:now];
  [JBNeighbourGlide commit];
  if (startsTransitions) [CATransaction commit];
}

// Right before Core Animation commits (order 2000000), after this frame's updates (RN mounts,
// Reanimated, UIKit), so the segments never lag a frame behind.
void observeCommits()
{
  if (observer) return;
  observer = CFRunLoopObserverCreateWithHandler(
      kCFAllocatorDefault, kCFRunLoopBeforeWaiting | kCFRunLoopExit, true, 1999999, ^(CFRunLoopObserverRef, CFRunLoopActivity) {
        commitChanges();
        if (following.anyObject) return;
        CFRunLoopObserverInvalidate(observer);
        CFRelease(observer);
        observer = nullptr;
      });
  CFRunLoopAddObserver(CFRunLoopGetMain(), observer, kCFRunLoopCommonModes);
}
} // namespace

@implementation JBTextAnchor {
  __weak UIView *_view;
  // Before the current mount transaction.
  BOOL _hasCapture;
  Anchor _captured;
  // Where the tracked animator's leaving segments are placed for.
  __weak JBTextTransitionAnimator *_animator;
  Anchor _tracked;
  BOOL _isFollowing;
}

- (instancetype)initWithView:(UIView *)view
{
  if (self = [super init]) {
    _view = view;
  }
  return self;
}

+ (CFTimeInterval)changeTime
{
  [self startChangesAt:CACurrentMediaTime()];
  return changeTime;
}

+ (void)startChangesAt:(CFTimeInterval)time
{
  if (changeTime != 0) return;
  changeTime = time;
  observeCommits();
}

+ (void)keepChangeTime
{
  keepsChangeTime = changeTime != 0;
}

+ (void)willCommit
{
  if (changeTime != 0) commitChanges();
}

+ (BOOL)isRect:(CGRect)rect onScreenInView:(UIView *)view
{
  UIWindow *window = view.window;
  return window && CGRectIntersectsRect(CGRectInset([view convertRect:rect toView:window], -100, -100), window.bounds);
}

- (void)captureBeforeMount
{
  _captured = anchorOf(_view);
  _hasCapture = _captured.reference != nil;
}

- (void)discardCapture
{
  _hasCapture = NO;
}

- (BOOL)getOffsetSinceCapture:(CGPoint *)offset
{
  if (!_hasCapture) return NO;
  Anchor now = anchorOf(_view);
  if (!now.reference || now.reference != _captured.reference) return NO;
  *offset = CGPointMake(_captured.origin.x - now.origin.x, _captured.origin.y - now.origin.y);
  return YES;
}

- (void)trackAnimator:(JBTextTransitionAnimator *)animator
{
  _animator = animator;
  _tracked = anchorOf(_view);
  if (animator.isRunning && _tracked.reference) {
    [self start];
  } else {
    [self stop];
  }
}

- (void)follow
{
  if (!_isFollowing) return;
  JBTextTransitionAnimator *animator = _animator;
  if (!animator.isRunning) {
    [self stop];
    return;
  }
  if (!animator.hasLeavingSegments) return;
  Anchor now = anchorOf(_view);
  if (!now.reference || now.reference != _tracked.reference) {
    // Moved to another scroll view or window: start over from here.
    [self trackAnimator:animator];
    return;
  }
  CGPoint offset = CGPointMake(_tracked.origin.x - now.origin.x, _tracked.origin.y - now.origin.y);
  if (std::fabs(offset.x) > 0.001 || std::fabs(offset.y) > 0.001) {
    [animator shiftLeavingBy:offset];
    _tracked = now;
  }
}

- (void)commitAt:(CFTimeInterval)now
{
  [self follow];
  [_animator startAt:now];
}

- (void)start
{
  if (_isFollowing) return;
  _isFollowing = YES;
  if (!following) following = [NSHashTable weakObjectsHashTable];
  [following addObject:self];
  observeCommits();
}

- (void)stop
{
  if (!_isFollowing) return;
  _isFollowing = NO;
  [following removeObject:self];
}

@end
