/*
 * Custom
 */

#ifdef RCT_NEW_ARCH_ENABLED

#import "JBAnimatedTextComponentView.h"

#import <react/renderer/components/JBAnimatedText/ParagraphComponentDescriptor.h>
#import <react/renderer/components/JBAnimatedText/ParagraphProps.h>
#import <react/renderer/components/JBAnimatedTextCodegen/RCTComponentViewHelpers.h>
#import <react/renderer/components/text/ParagraphState.h>
#import <react/renderer/textlayoutmanager/RCTTextLayoutManager.h>
#import <react/renderer/textlayoutmanager/TextLayoutManager.h>
#import <react/utils/ManagedObjectWrapper.h>

#import "JBTextTransitionAnimator.h"
#import "JBTextTransitionPlan.h"
#import <React/RCTConversions.h>
#import <React/RCTFabricComponentsPlugins.h>
#import <React/RCTMountingTransactionObserving.h>

using namespace facebook::react;

// RN-internal RCTTextLayoutManager methods. They build the exact NSTextStorage RN draws with,
// so transition segments match <Text> pixel for pixel. Checked with respondsToSelector:.
@interface RCTTextLayoutManager (JBTextTransitions)
- (NSAttributedString *)_nsAttributedStringFromAttributedString:(AttributedString)attributedString;
- (NSTextStorage *)_textStorageAndLayoutManagerWithAttributesString:(NSAttributedString *)attributedString
                                                paragraphAttributes:(ParagraphAttributes)paragraphAttributes
                                                               size:(CGSize)size;
- (void)processTruncatedAttributedText:(NSTextStorage *)textStorage
                         textContainer:(NSTextContainer *)textContainer
                         layoutManager:(NSLayoutManager *)layoutManager;
@end

using ParagraphConcreteState = ConcreteState<ParagraphState>;

// Whether RN's layout (after processTruncatedAttributedText:) hides part of the text: glyphs
// past the last line numberOfLines allows (ellipsizeMode 'clip', or a later paragraph), an
// ellipsis in a line (tail / head / middle truncation), or a line wider than the container
// (ellipsizeMode 'clip': NSLineBreakByClipping cuts it off at the edge).
static BOOL JBIsTruncated(NSLayoutManager *layoutManager, NSTextContainer *textContainer)
{
  NSRange glyphRange = [layoutManager glyphRangeForTextContainer:textContainer];
  if (NSMaxRange(glyphRange) < layoutManager.numberOfGlyphs) {
    return YES;
  }
  CGFloat width = textContainer.size.width;
  __block BOOL truncated = NO;
  [layoutManager
      enumerateLineFragmentsForGlyphRange:glyphRange
                               usingBlock:^(CGRect, CGRect usedRect, NSTextContainer *, NSRange lineRange, BOOL *stop) {
                                 NSRange truncatedRange =
                                     [layoutManager truncatedGlyphRangeInLineFragmentForGlyphAtIndex:lineRange.location];
                                 if ((truncatedRange.location != NSNotFound && truncatedRange.length > 0) ||
                                     CGRectGetMinX(usedRect) < -0.5 || CGRectGetMaxX(usedRect) > width + 0.5) {
                                   truncated = YES;
                                   *stop = YES;
                                 }
                               }];
  return truncated;
}

// Largest font point size in `string` (0: none).
static CGFloat JBLargestFontSize(NSAttributedString *string)
{
  __block CGFloat size = 0;
  [string enumerateAttribute:NSFontAttributeName
                     inRange:NSMakeRange(0, string.length)
                     options:NSAttributedStringEnumerationLongestEffectiveRangeNotRequired
                  usingBlock:^(UIFont *font, NSRange, BOOL *) {
                    size = MAX(size, font.pointSize);
                  }];
  return size;
}

namespace {
// One set of transition settings: contentTransition's or reveal's.
struct JBTransitionOptions {
  JBTextTransitionMode mode = JBTextTransitionModeNone;
  CGFloat duration = 0;
  NSString *direction = @"auto";
  JBTextTransitionUnit unit = JBTextTransitionUnitAuto;
  CGFloat stagger = 0;
  JBTextTransitionScope scope = JBTextTransitionScopeAll;
  /// < 0 automatic, 0 off, > 0 that long (seconds).
  CGFloat minInterval = -1;
  CGFloat delay = 0;
};
} // namespace

// Where the text is on screen, ignoring scrolling: the view's origin in the nearest scroll view
// (converting into a UIScrollView gives content coordinates, whatever its contentOffset), or
// in the window when there is none. Leaving segments (and ones waiting to leave) stay where they
// were in that space, whatever moved: the view, its parent or any ancestor (e.g. a pill that
// shrinks while the text's frame inside it stays the same). Captured before a mount transaction
// applies anything (mountingTransactionWillMount:), compared when the change is applied
// (finalizeUpdates:), and followed while a transition runs (mountingTransactionDidMount: and a
// run loop observer that runs right before Core Animation commits each frame).
@interface JBAnimatedTextComponentView () <RCTMountingTransactionObserving>
@end

@implementation JBAnimatedTextComponentView {
  // What is on screen after the last mount transaction.
  std::shared_ptr<const ParagraphConcreteState> _committedState;
  LayoutMetrics _committedLayoutMetrics;
  ParagraphAttributes _committedParagraphAttributes;

  std::shared_ptr<const ParagraphConcreteState> _state;
  ParagraphAttributes _paragraphAttributes;
  JBTextTransitionMode _transitionMode;
  CGFloat _transitionDuration;
  NSString *_transitionDirection;
  JBTextTransitionUnit _transitionUnit;
  CGFloat _transitionStagger;
  CGFloat _transitionDelay;
  JBTextTransitionScope _transitionScope;
  JBTransitionOptions _revealOptions;

  // transitionKey (canonical string; nil: no key) now, and when the text last changed.
  NSString *_transitionKey;
  NSString *_keyAtLastTextChange;
  // The reveal runs once per mounted view, the first time it shows non-empty text. Pending
  // until the view is in a window (on mount, finalizeUpdates runs before it is inserted).
  BOOL _hasRevealed;
  BOOL _isRevealPending;

  JBTextTransitionAnimator *_animator;
  // Settings of the change being started, and of the transition on screen.
  JBTransitionOptions _changeOptions;
  JBTransitionOptions _runningOptions;

  // What the animator's segments show. Differs from the committed state while changes are
  // held back (they arrived sooner than the mode's minimum interval).
  std::shared_ptr<const ParagraphConcreteState> _displayedState;
  LayoutMetrics _displayedLayoutMetrics;
  ParagraphAttributes _displayedParagraphAttributes;
  CFTimeInterval _nextTransitionTime;
  CGFloat _transitionMinInterval;
  BOOL _hasHeldChange;
  NSUInteger _heldGeneration;

  // The anchor before the current mount transaction (see the class extension above).
  CGPoint _anchorBeforeMount;
  __weak UIView *_anchorBeforeMountReference;
  BOOL _hasAnchorBeforeMount;
  // The anchor the leaving segments are placed for.
  CGPoint _trackedAnchor;
  __weak UIView *_trackedReference;
  CFRunLoopObserverRef _followObserver;
}

- (void)dealloc
{
  [self stopFollowingAnchor];
}

+ (ComponentDescriptorProvider)componentDescriptorProvider
{
  return concreteComponentDescriptorProvider<CParagraphComponentDescriptor>();
}

- (void)updateProps:(const Props::Shared &)props oldProps:(const Props::Shared &)oldProps
{
  const auto &newProps = static_cast<const CParagraphProps &>(*props);
  _paragraphAttributes = newProps.paragraphAttributes;
  _transitionMode = [JBTextTransitionPlan modeFromString:RCTNSStringFromString(newProps.contentTransitionType)];
  _transitionDuration = newProps.contentTransitionDuration / 1000.0;
  _transitionDirection = RCTNSStringFromString(newProps.contentTransitionDirection);
  _transitionUnit = [JBTextTransitionPlan unitFromString:RCTNSStringFromString(newProps.contentTransitionUnit)];
  _transitionStagger = MAX(0, newProps.contentTransitionStagger) / 1000.0;
  _transitionMinInterval = newProps.contentTransitionMinInterval / 1000.0;
  _transitionDelay = MAX(0, newProps.contentTransitionDelay) / 1000.0;
  _transitionScope = [JBTextTransitionPlan scopeFromString:RCTNSStringFromString(newProps.contentTransitionScope)];
  _transitionKey = newProps.transitionKey.value.empty() ? nil : RCTNSStringFromString(newProps.transitionKey.value);
  JBTransitionOptions reveal;
  reveal.mode = [JBTextTransitionPlan modeFromString:RCTNSStringFromString(newProps.revealType)];
  reveal.duration = newProps.revealDuration / 1000.0;
  reveal.direction = RCTNSStringFromString(newProps.revealDirection);
  reveal.unit = [JBTextTransitionPlan unitFromString:RCTNSStringFromString(newProps.revealUnit)];
  reveal.stagger = MAX(0, newProps.revealStagger) / 1000.0;
  reveal.delay = MAX(0, newProps.revealDelay) / 1000.0;
  reveal.minInterval = 0;
  _revealOptions = reveal;
  [super updateProps:props oldProps:oldProps];
}

- (void)updateState:(const State::Shared &)state oldState:(const State::Shared &)oldState
{
  _state = std::static_pointer_cast<const ParagraphConcreteState>(state);
  [super updateState:state oldState:oldState];
}

- (void)finalizeUpdates:(RNComponentViewUpdateMask)updateMask
{
  [super finalizeUpdates:updateMask];

  if ((updateMask & RNComponentViewUpdateMaskState) && _state) {
    [self textMayHaveChanged];
  }

  _committedState = _state;
  _committedLayoutMetrics = _layoutMetrics;
  _committedParagraphAttributes = _paragraphAttributes;
}

- (void)didMoveToWindow
{
  [super didMoveToWindow];
  _hasAnchorBeforeMount = NO;
  if (_isRevealPending && self.window) {
    [self startReveal];
  }
}

- (void)didMoveToSuperview
{
  [super didMoveToSuperview];
  // Re-parented (or removed) mid-transaction: the anchor captured before it means nothing now.
  _hasAnchorBeforeMount = NO;
}

#pragma mark - Anchor (RCTMountingTransactionObserving)

- (void)mountingTransactionWillMount:(const MountingTransaction &)transaction
                withSurfaceTelemetry:(const SurfaceTelemetry &)surfaceTelemetry
{
  // Called for every transaction of the surface: keep it cheap (one superview walk).
  [self followAnchor];
  UIView *reference = [self anchorReference];
  _hasAnchorBeforeMount = reference != nil;
  if (reference) {
    _anchorBeforeMount = [self convertPoint:CGPointZero toView:reference];
    _anchorBeforeMountReference = reference;
  }
}

- (void)mountingTransactionDidMount:(const MountingTransaction &)transaction
               withSurfaceTelemetry:(const SurfaceTelemetry &)surfaceTelemetry
{
  _hasAnchorBeforeMount = NO;
  // An ancestor updated later in the transaction than this view.
  [self followAnchor];
}

// The nearest scroll view, or the window (nil: not in a window).
- (nullable UIView *)anchorReference
{
  UIWindow *window = self.window;
  if (!window) return nil;
  for (UIView *view = self.superview; view && view != window; view = view.superview) {
    if ([view isKindOfClass:UIScrollView.class]) return view;
  }
  return window;
}

// How far the view's origin before this transaction is from its origin now, in the view's
// coordinates: segments on screen are shifted by it so they don't jump.
- (CGPoint)viewOffsetForChange
{
  UIView *reference = _anchorBeforeMountReference;
  if (_hasAnchorBeforeMount && reference && reference == [self anchorReference]) {
    return [self convertPoint:_anchorBeforeMount fromView:reference];
  }
  // Not observed before this transaction (just inserted or re-parented): only the view's own
  // move in its parent is known.
  return CGPointMake(_committedLayoutMetrics.frame.origin.x - _layoutMetrics.frame.origin.x,
                     _committedLayoutMetrics.frame.origin.y - _layoutMetrics.frame.origin.y);
}

// The leaving segments are placed for where the view is now; follow it while a transition runs.
- (void)trackAnchor
{
  UIView *reference = [self anchorReference];
  _trackedReference = reference;
  if (reference) _trackedAnchor = [self convertPoint:CGPointZero toView:reference];
  if (_animator.isRunning && reference) {
    [self startFollowingAnchor];
  } else {
    [self stopFollowingAnchor];
  }
}

// Leaving segments stay put while the view or an ancestor moves (layout, transforms, layout
// animations); kept and arriving ones move with the view.
- (void)followAnchor
{
  if (!_followObserver) return;
  if (!_animator.isRunning) {
    [self stopFollowingAnchor];
    return;
  }
  UIView *reference = [self anchorReference];
  if (!reference || reference != _trackedReference) {
    // Moved to another scroll view or window: start over from here.
    [self trackAnchor];
    return;
  }
  CGPoint offset = [self convertPoint:_trackedAnchor fromView:reference];
  if (std::fabs(offset.x) > 0.001 || std::fabs(offset.y) > 0.001) {
    [_animator shiftLeavingBy:offset];
    _trackedAnchor = [self convertPoint:CGPointZero toView:reference];
  }
}

- (void)startFollowingAnchor
{
  if (_followObserver) return;
  __weak __typeof(self) weakSelf = self;
  // Right before Core Animation commits (order 2000000), after this frame's updates (RN mounts,
  // Reanimated, UIKit), so the segments never lag a frame behind.
  _followObserver = CFRunLoopObserverCreateWithHandler(
      kCFAllocatorDefault,
      kCFRunLoopBeforeWaiting | kCFRunLoopExit,
      true,
      1999999,
      ^(CFRunLoopObserverRef, CFRunLoopActivity) {
        [weakSelf followAnchor];
      });
  CFRunLoopAddObserver(CFRunLoopGetMain(), _followObserver, kCFRunLoopCommonModes);
}

- (void)stopFollowingAnchor
{
  if (!_followObserver) return;
  CFRunLoopObserverInvalidate(_followObserver);
  CFRelease(_followObserver);
  _followObserver = nullptr;
}

- (void)prepareForRecycle
{
  [self cancelTransition];
  _hasRevealed = NO;
  _isRevealPending = NO;
  _keyAtLastTextChange = nil;
  _committedState = nullptr;
  _state = nullptr;
  [super prepareForRecycle];
}

#pragma mark - Transitions

- (JBTransitionOptions)contentOptions
{
  JBTransitionOptions options;
  options.mode = _transitionMode;
  options.duration = _transitionDuration;
  options.direction = _transitionDirection ?: @"auto";
  options.unit = _transitionUnit;
  options.stagger = _transitionStagger;
  options.scope = _transitionScope;
  options.minInterval = _transitionMinInterval;
  options.delay = _transitionDelay;
  return options;
}

// Called for every state update; decides what a text change does.
- (void)textMayHaveChanged
{
  const auto &newText = _state->getData().attributedString.getString();
  if (_committedState && _committedState->getData().attributedString.getString() == newText) {
    return;
  }

  // transitionKey: animate only if the key changed since the last text change (no key: always).
  BOOL animates = [JBTextTransitionPlan changeAnimatesWithMode:_transitionMode
                                                           key:_transitionKey
                                               keyAtLastChange:_keyAtLastTextChange];
  _keyAtLastTextChange = _transitionKey;

  // The first non-empty text is the reveal's, whatever the key.
  if (!_hasRevealed && !newText.empty()) {
    _hasRevealed = YES;
    if (_revealOptions.mode != JBTextTransitionModeNone) {
      [self scheduleReveal];
      return;
    }
  }
  if (_isRevealPending) {
    // The reveal shows whatever the text is when it starts.
    return;
  }

  // A change that doesn't animate swaps instantly from rest. While a transition runs it lands
  // it: re-aims it at the new text and keeps its end, so one animation never turns into a chain.
  BOOL isRunning = _animator.isRunning;
  JBTextChangeDecision decision =
      [JBTextTransitionPlan decisionForChangeThatAnimates:animates
                                                isRunning:isRunning
                                         isWaitingToStart:_animator.isWaitingToStart
                                            hasHeldChange:_hasHeldChange
                                                isTooSoon:[self isTooSoonForNextTransition]];
  if (decision == JBTextChangeDecisionInstant) {
    return;
  }
  if (!_committedState || UIAccessibilityIsReduceMotionEnabled() || self.window == nil) {
    if (isRunning) {
      [self cancelTransition];
    }
    return;
  }

  // The old text sits where the view used to be (relative to the nearest scroll view's content
  // or the window: an ancestor may have moved); express it in the new view's coordinates.
  CGPoint viewOffset = [self viewOffsetForChange];
  if (decision == JBTextChangeDecisionHold) {
    // A change that may not animate only gets here while an allowed one is held: it becomes part
    // of it (the held transition runs once, to the latest text).
    if (animates) _changeOptions = [self contentOptions];
    [self holdChangeWithViewOffset:viewOffset];
  } else if (animates) {
    // Start, or Join (the animator keeps the pending start).
    _changeOptions = [self contentOptions];
    [self startTransitionWithViewOffset:viewOffset];
  } else {
    [self landChangeWithViewOffset:viewOffset];
  }
}

// Land (or Join): re-aim the running transition at the new text with its own look (e.g. the
// reveal's), keeping its end. Past its delay only what changed is replaced, all at once (the
// running transition's stagger wave carries on); in its delay it is re-aimed as a whole.
- (void)landChangeWithViewOffset:(CGPoint)viewOffset
{
  JBTransitionOptions options = _runningOptions;
  options.delay = 0;
  options.minInterval = 0;
  if (!_animator.isWaitingToStart) {
    options.scope = JBTextTransitionScopeChanged;
    options.stagger = 0;
  }
  [self transitionWithOptions:options lands:YES viewOffset:viewOffset];
}

- (void)scheduleReveal
{
  [self cancelTransition];
  if (UIAccessibilityIsReduceMotionEnabled()) {
    return;
  }
  _isRevealPending = YES;
  [self paragraphTextView].hidden = YES;
  if (self.window) {
    [self startReveal];
  }
}

- (void)startReveal
{
  _isRevealPending = NO;
  JBTextSnapshot *to = _state ? [self snapshotOf:_state->getData()
                               paragraphAttributes:_paragraphAttributes
                                     layoutMetrics:_layoutMetrics
                                        viewOffset:CGPointZero]
                              : nil;
  if (!to || to.string.length == 0 || UIAccessibilityIsReduceMotionEnabled()) {
    [self paragraphTextView].hidden = NO;
    return;
  }
  JBTransitionOptions options = _revealOptions;
  JBTextTransitionMode mode = options.mode;
  JBTextTransitionPlan *plan;
  if ([JBTextTransitionPlan needsWholeTextForMode:mode
                                             unit:options.unit
                                         isReveal:YES
                             adjustsFontSizeToFit:_paragraphAttributes.adjustsFontSizeToFit
                                        oldLayout:JBTextLayoutSummaryEmpty
                                        newLayout:to.layoutSummary]) {
    // Same fallback as a change: truncated or scaled text fades in as a whole.
    plan = [JBTextTransitionPlan wholeTextPlanFromText:@"" toText:to.string];
    mode = JBTextTransitionModeFade;
  } else {
    plan = [JBTextTransitionPlan revealPlanForText:to.string mode:mode direction:options.direction unit:options.unit];
  }
  [self runPlan:plan mode:mode options:options lands:NO from:to to:to viewOffset:CGPointZero];
  // A change right after mount retargets at once instead of waiting for the reveal.
  _nextTransitionTime = CACurrentMediaTime();
}

- (nullable RCTTextLayoutManager *)textLayoutManagerFor:(const ParagraphState &)data
{
  auto textLayoutManager = data.layoutManager.lock();
  if (!textLayoutManager) {
    return nil;
  }
  RCTTextLayoutManager *manager =
      (RCTTextLayoutManager *)unwrapManagedObject(textLayoutManager->getNativeTextLayoutManager());
  BOOL hasInternals = [manager respondsToSelector:@selector(_nsAttributedStringFromAttributedString:)] &&
      [manager respondsToSelector:@selector(_textStorageAndLayoutManagerWithAttributesString:
                                                                          paragraphAttributes:size:)] &&
      [manager respondsToSelector:@selector(processTruncatedAttributedText:textContainer:layoutManager:)];
  return hasInternals ? manager : nil;
}

- (nullable JBTextSnapshot *)snapshotOf:(const ParagraphState &)data
                    paragraphAttributes:(const ParagraphAttributes &)paragraphAttributes
                          layoutMetrics:(const LayoutMetrics &)layoutMetrics
                             viewOffset:(CGPoint)viewOffset
{
  RCTTextLayoutManager *manager = [self textLayoutManagerFor:data];
  if (!manager) {
    return nil;
  }
  CGRect contentFrame = RCTCGRectFromRect(layoutMetrics.getContentFrame());
  NSAttributedString *attributedString = [manager _nsAttributedStringFromAttributedString:data.attributedString];
  NSTextStorage *textStorage = [manager _textStorageAndLayoutManagerWithAttributesString:attributedString
                                                                     paragraphAttributes:paragraphAttributes
                                                                                    size:contentFrame.size];
  NSLayoutManager *layoutManager = textStorage.layoutManagers.firstObject;
  NSTextContainer *textContainer = layoutManager.textContainers.firstObject;
  [manager processTruncatedAttributedText:textStorage textContainer:textContainer layoutManager:layoutManager];
  [layoutManager ensureLayoutForTextContainer:textContainer];

  JBTextSnapshot *snapshot = [JBTextSnapshot new];
  snapshot.textStorage = textStorage;
  snapshot.truncated = JBIsTruncated(layoutManager, textContainer);
  // RN scales the fonts of the text storage (NSTextStorage+FontScaling); the attributed string
  // keeps the requested ones.
  snapshot.fontScale = paragraphAttributes.adjustsFontSizeToFit
      ? JBLargestFontSize(textStorage) / MAX(JBLargestFontSize(attributedString), (CGFloat)FLT_EPSILON)
      : 1;
  snapshot.textOrigin = CGPointMake(contentFrame.origin.x + viewOffset.x, contentFrame.origin.y + viewOffset.y);
  return snapshot;
}

// Modes with a minimum interval (roll) don't start a transition for every allowed change:
// until the last one has landed the change is held back (JBTextChangeDecisionHold), and one
// transition to the latest text runs then. The last change is always shown. A transition still
// in its delay hasn't moved anything yet, so a change then re-aims it instead (Join).
- (BOOL)isTooSoonForNextTransition
{
  return _displayedState && CACurrentMediaTime() < _nextTransitionTime;
}

// contentTransitionMinInterval: < 0 automatic (the transition has landed: its stagger spread
// plus a segment's settle time), 0 off, > 0 that long. Counted from the transition's start
// (after its delay).
- (CGFloat)minimumInterval
{
  const JBTransitionOptions &options = _changeOptions;
  CGFloat settleTime = [JBTextTransitionAnimator settleTimeForMode:options.mode duration:options.duration];
  if (settleTime <= 0 || options.minInterval == 0) return 0;
  return options.minInterval > 0 ? options.minInterval : _animator.lastStaggerSpread + settleTime;
}

- (void)holdChangeWithViewOffset:(CGPoint)viewOffset
{
  // RN's text view (hidden) already has the new text; the segments keep showing the old one.
  [_animator shiftBy:viewOffset bounds:self.bounds];
  [self trackAnchor];
  if (_hasHeldChange) {
    return;
  }
  _hasHeldChange = YES;
  NSUInteger generation = ++_heldGeneration;
  CFTimeInterval delay = MAX(0, _nextTransitionTime - CACurrentMediaTime());
  __weak __typeof(self) weakSelf = self;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
    __typeof(self) strongSelf = weakSelf;
    if (strongSelf && strongSelf->_heldGeneration == generation) {
      [strongSelf showHeldChange];
    }
  });
}

- (void)showHeldChange
{
  if (!_hasHeldChange || !_state || !_displayedState) {
    _hasHeldChange = NO;
    return;
  }
  if (_displayedState->getData().attributedString.getString() == _state->getData().attributedString.getString()) {
    // The text went back to what is on screen.
    _hasHeldChange = NO;
    return;
  }
  // The segments were already moved with the view while the change was held.
  [self startTransitionWithViewOffset:CGPointZero];
}

// An allowed change: contentTransition with its own clock (`_changeOptions`).
- (void)startTransitionWithViewOffset:(CGPoint)viewOffset
{
  if ([self transitionWithOptions:_changeOptions lands:NO viewOffset:viewOffset]) {
    _nextTransitionTime = _animator.transitionStart + [self minimumInterval];
  }
}

- (BOOL)transitionWithOptions:(JBTransitionOptions)options lands:(BOOL)lands viewOffset:(CGPoint)viewOffset
{
  // A held change transitions from what the segments show, not from the last committed text.
  BOOL fromDisplayed = _hasHeldChange && _displayedState;
  JBTextSnapshot *from = [self snapshotOf:(fromDisplayed ? _displayedState : _committedState)->getData()
                      paragraphAttributes:fromDisplayed ? _displayedParagraphAttributes : _committedParagraphAttributes
                            layoutMetrics:fromDisplayed ? _displayedLayoutMetrics : _committedLayoutMetrics
                               viewOffset:viewOffset];
  JBTextSnapshot *to = [self snapshotOf:_state->getData()
                    paragraphAttributes:_paragraphAttributes
                          layoutMetrics:_layoutMetrics
                             viewOffset:CGPointZero];
  if (!from || !to) {
    return NO;
  }

  JBTextTransitionMode mode = options.mode;
  JBTextTransitionPlan *plan;
  // Truncated or scaled text (numberOfLines / adjustsFontSizeToFit), or numeric over several
  // lines: whole text. Read from RN's layouts of both texts.
  BOOL needsWholeText = [JBTextTransitionPlan
      needsWholeTextForMode:mode
                       unit:options.unit
                   isReveal:NO
       adjustsFontSizeToFit:_paragraphAttributes.adjustsFontSizeToFit ||
       _committedParagraphAttributes.adjustsFontSizeToFit
                  oldLayout:from.layoutSummary
                  newLayout:to.layoutSummary];
  if (needsWholeText) {
    plan = [JBTextTransitionPlan wholeTextPlanFromText:from.string toText:to.string];
    mode = JBTextTransitionModeFade;
  } else {
    plan = [JBTextTransitionPlan planFromText:from.string
                                       toText:to.string
                                         mode:mode
                                    direction:options.direction
                                         unit:options.unit
                                        scope:options.scope];
  }
  [self runPlan:plan mode:mode options:options lands:lands from:from to:to viewOffset:viewOffset];
  return YES;
}

- (void)runPlan:(JBTextTransitionPlan *)plan
           mode:(JBTextTransitionMode)mode
        options:(const JBTransitionOptions &)options
          lands:(BOOL)lands
           from:(JBTextSnapshot *)from
             to:(JBTextSnapshot *)to
     viewOffset:(CGPoint)viewOffset
{
  if (!_animator) {
    __weak __typeof(self) weakSelf = self;
    _animator = [[JBTextTransitionAnimator alloc] initWithParentLayer:self.layer
                                                             onFinish:^{
                                                               [weakSelf paragraphTextView].hidden = NO;
                                                               [weakSelf stopFollowingAnchor];
                                                             }];
  }
  [self paragraphTextView].hidden = YES;
  // A change mid-transition retargets from what is on screen.
  [_animator transitionFrom:from
                         to:to
                       plan:plan
                       mode:mode
                   duration:options.duration
                    stagger:options.stagger
                      delay:options.delay
                      lands:lands
                     bounds:self.bounds
                 viewOffset:viewOffset
                      scale:self.traitCollection.displayScale];
  if (!lands) {
    // A change that lands keeps the running transition's settings (and its throttle clock).
    _runningOptions = options;
    _changeOptions = options;
  }
  _displayedState = _state;
  _displayedLayoutMetrics = _layoutMetrics;
  _displayedParagraphAttributes = _paragraphAttributes;
  _hasHeldChange = NO;
  _heldGeneration++;
  [self trackAnchor];
}

- (void)cancelTransition
{
  _isRevealPending = NO;
  _hasHeldChange = NO;
  _heldGeneration++;
  _displayedState = nullptr;
  [_animator cancel];
  [self stopFollowingAnchor];
  [self paragraphTextView].hidden = NO;
}

// RN's private RCTParagraphTextView, which draws the text.
- (nullable UIView *)paragraphTextView
{
  static Class textViewClass = NSClassFromString(@"RCTParagraphTextView");
  for (UIView *subview in self.subviews) {
    if ([subview isKindOfClass:textViewClass]) {
      return subview;
    }
  }
  return nil;
}

Class<RCTComponentViewProtocol> JBAnimatedTextCls(void)
{
  return JBAnimatedTextComponentView.class;
}

@end

#endif
