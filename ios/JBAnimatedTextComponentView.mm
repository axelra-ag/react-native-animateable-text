/*
 * Custom
 */

#import "JBAnimatedTextComponentView.h"

#import <react/renderer/components/JBAnimatedText/ParagraphComponentDescriptor.h>
#import <react/renderer/components/JBAnimatedText/ParagraphProps.h>
#import <react/renderer/components/text/ParagraphState.h>
#import <react/renderer/mounting/MountingTransaction.h>

#include <unordered_set>

#import "JBNeighbourGlide.h"
#import "JBTextAnchor.h"
#import "JBTextSnapshot.h"
#import "JBTextTransitionAnimator.h"
#import "JBTextTransitionPlan.h"
#import "JBTextTransitionTiming.h"
#import <React/RCTConversions.h>
#import <React/RCTFabricComponentsPlugins.h>
#import <React/RCTMountingTransactionObserving.h>

using namespace facebook::react;

using ParagraphConcreteState = ConcreteState<ParagraphState>;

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
  CGFloat arriveDelay = 0;
  BOOL glidesNeighbours = NO;
};

// A text as RN laid it out: its state, layout metrics and paragraph attributes.
struct JBLaidOutText {
  std::shared_ptr<const ParagraphConcreteState> state;
  LayoutMetrics layoutMetrics;
  ParagraphAttributes paragraphAttributes;
  /// changeKey (canonical string; empty: none).
  std::string changeKey;

  std::string string() const { return state->getData().attributedString.getString(); }
  /// Same text, and the same value as far as changeKey tells.
  bool showsSameAs(const JBLaidOutText &other) const
  {
    if (!state || !other.state) return false;
    bool isNewValue = !changeKey.empty() && !other.changeKey.empty() && changeKey != other.changeKey;
    return !isNewValue && (state == other.state || string() == other.string());
  }
};

NSString *nsString(const std::string &value)
{
  return RCTNSStringFromString(value);
}

CGFloat seconds(Float milliseconds)
{
  return milliseconds / 1000.0;
}

JBTransitionOptions optionsFrom(
    const std::string &type, Float duration, const std::string &direction, const std::string &unit, Float stagger, Float delay)
{
  JBTransitionOptions options;
  options.mode = [JBTextTransitionPlan modeFromString:nsString(type)];
  options.duration = seconds(duration);
  options.direction = nsString(direction);
  options.unit = [JBTextTransitionPlan unitFromString:nsString(unit)];
  options.stagger = seconds(MAX(0, stagger));
  options.delay = seconds(MAX(0, delay));
  return options;
}

const std::string &changeKeyOf(const ShadowView &view)
{
  return static_cast<const CParagraphProps &>(*view.props).changeKey.value;
}

// Whether `transaction` may change the text of view `tag` (a new state or changeKey). RN tells every mounted view
// about every transaction, so the mutations are read once and shared.
bool updatesText(const MountingTransaction &transaction, NSInteger tag)
{
  static std::pair<SurfaceId, MountingTransaction::Number> current{-1, -1};
  static std::unordered_set<Tag> tags;
  std::pair<SurfaceId, MountingTransaction::Number> key{transaction.getSurfaceId(), transaction.getNumber()};
  if (key != current) {
    current = key;
    tags.clear();
    for (const auto &mutation : transaction.getMutations()) {
      if (mutation.type == ShadowViewMutation::Update &&
          mutation.newChildShadowView.componentHandle == CParagraphShadowNode::Handle() &&
          (mutation.oldChildShadowView.state != mutation.newChildShadowView.state ||
           changeKeyOf(mutation.oldChildShadowView) != changeKeyOf(mutation.newChildShadowView))) {
        tags.insert(mutation.newChildShadowView.tag);
      }
    }
  }
  return tags.contains((Tag)tag);
}

// Texts with a held change.
NSHashTable<JBAnimatedTextComponentView *> *heldTexts()
{
  static NSHashTable *texts = [NSHashTable weakObjectsHashTable];
  return texts;
}

// Texts whose change waits until the running mount transaction has applied everything.
NSHashTable<JBAnimatedTextComponentView *> *mountingTexts()
{
  static NSHashTable *texts = [NSHashTable weakObjectsHashTable];
  return texts;
}
constexpr CFTimeInterval kFrame = 1 / 60.0;
} // namespace

@interface JBAnimatedTextComponentView () <RCTMountingTransactionObserving>
@end

@implementation JBAnimatedTextComponentView {
  // The text RN has now (its props and layout metrics are RCTViewComponentView's).
  std::shared_ptr<const ParagraphConcreteState> _state;
  // What is on screen after the last mount transaction.
  JBLaidOutText _committed;
  // What the animator's segments show. Differs from the committed text while changes are held
  // back (they arrived sooner than the mode's minimum interval).
  JBLaidOutText _displayed;
  JBTextSnapshot *_displayedSnapshot;

  // transitionKey (canonical string; nil: no key) when the text last changed.
  NSString *_keyAtLastTextChange;
  // The reveal runs once per mounted view, the first time it shows non-empty text. Pending
  // until the view is in a window (on mount, finalizeUpdates runs before it is inserted).
  BOOL _hasRevealed;
  BOOL _isRevealPending;

  JBTextTransitionAnimator *_animator;
  JBTextAnchor *_anchor;
  // Before the mount transaction that changes the text.
  BOOL _wasOnScreen;
  // In that transaction. RN may take the view (or an ancestor) out and put it in another parent on
  // the way (view flattening), so the change is handled once everything is in place.
  BOOL _isMountingText;
  // Settings of the change being started, and of the transition on screen.
  JBTransitionOptions _changeOptions;
  JBTransitionOptions _runningOptions;
  // Roll throttle: changes sooner than this after the transition's start are held back; one held
  // change at a time.
  CGFloat _minimumInterval;
  BOOL _hasHeldChange;
  CFTimeInterval _heldUntil;
  BOOL _heldInThisMount;
}

+ (ComponentDescriptorProvider)componentDescriptorProvider
{
  return concreteComponentDescriptorProvider<CParagraphComponentDescriptor>();
}

// Read when a text changes, not on every prop update.
- (const CParagraphProps &)textProps
{
  return static_cast<const CParagraphProps &>(*_props);
}

- (JBTransitionOptions)contentOptions
{
  const auto &props = [self textProps];
  JBTransitionOptions options =
      optionsFrom(props.contentTransitionType, props.contentTransitionDuration, props.contentTransitionDirection,
                  props.contentTransitionUnit, props.contentTransitionStagger, props.contentTransitionDelay);
  options.scope = [JBTextTransitionPlan scopeFromString:nsString(props.contentTransitionScope)];
  options.minInterval = seconds(props.contentTransitionMinInterval);
  options.arriveDelay = seconds(MAX(0, props.contentTransitionArriveDelay));
  options.glidesNeighbours = options.mode != JBTextTransitionModeNone && props.contentTransitionNeighbours == "glide";
  return options;
}

- (JBTransitionOptions)revealOptions
{
  const auto &props = [self textProps];
  JBTransitionOptions options = optionsFrom(props.revealType, props.revealDuration, props.revealDirection,
                                            props.revealUnit, props.revealStagger, props.revealDelay);
  options.minInterval = 0;
  return options;
}

- (void)updateState:(const State::Shared &)state oldState:(const State::Shared &)oldState
{
  _state = std::static_pointer_cast<const ParagraphConcreteState>(state);
  [super updateState:state oldState:oldState];
}

- (JBLaidOutText)current
{
  return {_state, _layoutMetrics, [self textProps].paragraphAttributes, [self textProps].changeKey.value};
}

- (void)finalizeUpdates:(RNComponentViewUpdateMask)updateMask
{
  [super finalizeUpdates:updateMask];
  if (_isMountingText) return;
  [self applyUpdates:updateMask];
}

- (void)applyUpdates:(RNComponentViewUpdateMask)updateMask
{
  if (_state && (updateMask & (RNComponentViewUpdateMaskState | RNComponentViewUpdateMaskProps))) {
    [self textMayHaveChanged];
  }
  if (_animator.isRunning && (updateMask & (RNComponentViewUpdateMaskState | RNComponentViewUpdateMaskLayoutMetrics))) {
    [self redrawIfRestyled];
  }
  _committed = [self current];
}

- (void)didMoveToWindow
{
  [super didMoveToWindow];
  if (_isRevealPending && self.window) {
    [self startReveal];
  }
}

- (void)mountingTransactionWillMount:(const MountingTransaction &)transaction
                withSurfaceTelemetry:(const SurfaceTelemetry &)surfaceTelemetry
{
  [_anchor follow];
  if (updatesText(transaction, self.tag)) {
    if (!_anchor) _anchor = [[JBTextAnchor alloc] initWithView:self];
    [_anchor captureBeforeMount];
    _wasOnScreen = [JBTextAnchor isRect:self.bounds onScreenInView:self];
    _isMountingText = YES;
    [mountingTexts() addObject:self];
  }
}

// All of them before any neighbour glides: a neighbour may follow any of the texts.
+ (void)applyMountedTexts
{
  for (JBAnimatedTextComponentView *text in mountingTexts().allObjects) {
    if (!text->_isMountingText) continue;
    text->_isMountingText = NO;
    [text applyUpdates:RNComponentViewUpdateMaskAll];
  }
  [mountingTexts() removeAllObjects];
}

- (void)mountingTransactionDidMount:(const MountingTransaction &)transaction
               withSurfaceTelemetry:(const SurfaceTelemetry &)surfaceTelemetry
{
  [JBAnimatedTextComponentView applyMountedTexts];
  [JBNeighbourGlide didMount:transaction];
  [_anchor discardCapture];
  _wasOnScreen = NO;
  // An ancestor updated later in the transaction than this view.
  [_anchor follow];
  if (_heldInThisMount) {
    _heldInThisMount = NO;
    if ([self heldTextCoversNeighbour]) [self showHeldChange];
  }
}

- (void)prepareForRecycle
{
  [self cancelTransition];
  [_anchor discardCapture];
  _isMountingText = NO;
  _hasRevealed = NO;
  _isRevealPending = NO;
  _keyAtLastTextChange = nil;
  _committed.state = nullptr;
  _state = nullptr;
  [super prepareForRecycle];
}

#pragma mark - Transitions

// Called for every state and props update; decides what a text change does.
- (void)textMayHaveChanged
{
  JBLaidOutText current = [self current];
  std::string newText = current.string();
  if (current.showsSameAs(_committed) || (newText.empty() && _committed.state && _committed.string().empty())) {
    return;
  }

  // transitionKey: animate only if the key changed since the last text change (no key: always).
  const std::string &keyValue = [self textProps].transitionKey.value;
  NSString *key = keyValue.empty() ? nil : nsString(keyValue);
  JBTransitionOptions contentOptions = [self contentOptions];
  BOOL animates = [JBTextTransitionPlan changeAnimatesWithMode:contentOptions.mode
                                                           key:key
                                               keyAtLastChange:_keyAtLastTextChange];
  _keyAtLastTextChange = key;

  // The first non-empty text is the reveal's, whatever the key.
  if (!_hasRevealed && !newText.empty()) {
    _hasRevealed = YES;
    if ([self revealOptions].mode != JBTextTransitionModeNone) {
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
  // An explicit interval also holds changes during the delay, so texts that run as one wave with
  // different delays all take the next change at the same time.
  BOOL holdsInDelay = animates && _runningOptions.minInterval > 0;
  JBTextChangeDecision decision =
      [JBTextTransitionPlan decisionForChangeThatAnimates:animates
                                                isRunning:isRunning
                                         isWaitingToStart:!holdsInDelay && [_animator isWaitingToStartAt:[JBTextAnchor changeTime]]
                                            hasHeldChange:_hasHeldChange
                                                isTooSoon:[self isTooSoonForNextTransition]];
  if (decision == JBTextChangeDecisionInstant) {
    return;
  }
  // Nobody sees it off screen: swap at once, like RN's text.
  if (!_committed.state || UIAccessibilityIsReduceMotionEnabled() || !self.window ||
      !(_wasOnScreen || [JBTextAnchor isRect:self.bounds onScreenInView:self])) {
    [self cancelTransition];
    return;
  }

  // The old text sits where the view used to be (relative to the nearest scroll view's content
  // or the window: an ancestor may have moved); express it in the new view's coordinates.
  CGPoint viewOffset = [self viewOffsetForChange];
  CGFloat wait = 0;
  if (decision == JBTextChangeDecisionHold) {
    // A change that may not animate only gets here while an allowed one is held: it becomes part
    // of it (the held transition runs once, to the latest text).
    if (animates) _changeOptions = contentOptions;
    [self holdChangeWithViewOffset:viewOffset];
    _heldInThisMount = YES;
    wait = _minimumInterval + _changeOptions.delay;
  } else if (animates) {
    // Start, or Join (the animator keeps the pending start).
    _changeOptions = contentOptions;
    [self startTransitionWithViewOffset:viewOffset];
  } else {
    [self landChangeWithViewOffset:viewOffset];
  }
  [JBNeighbourGlide registerText:self
                        animator:_animator
                          glides:contentOptions.glidesNeighbours
                            wait:wait
                        duration:animates ? _changeOptions.duration : _runningOptions.duration];
}

// The text on screen got a new style or size mid-transition (theme, Dynamic Type, a smaller row).
- (void)redrawIfRestyled
{
  JBLaidOutText current = [self current];
  if (!current.showsSameAs(_displayed)) return;
  JBTextSnapshot *text = [self snapshotOf:current viewOffset:CGPointZero];
  if (!text || text == _displayedSnapshot) return;
  _displayed = current;
  _displayedSnapshot = text;
  [_animator redrawFrom:text bounds:self.bounds scale:self.traitCollection.displayScale];
}

// Whether the held text, still on screen, covers a sibling that the new layout put there. Neighbours
// that glide wait too, and an explicit interval is always kept (texts that change together).
- (BOOL)heldTextCoversNeighbour
{
  if (!_hasHeldChange || _changeOptions.glidesNeighbours || _changeOptions.minInterval > 0) return NO;
  CGRect text = _animator.textBounds;
  CGFloat limit = 0.25 * text.size.height;
  // Usually it fits where the view is now.
  if (CGRectGetMinX(text) >= -limit && CGRectGetMaxX(text) <= self.bounds.size.width + limit) return NO;
  CGRect view = self.frame;
  text = CGRectOffset(text, view.origin.x, view.origin.y);
  for (UIView *sibling in self.superview.subviews) {
    if (sibling == self || sibling.hidden) continue;
    CGRect frame = sibling.frame;
    CGRect covered = CGRectIntersection(text, frame);
    if (covered.size.width > limit && covered.size.height > 0 &&
        !CGRectIntersectsRect(CGRectInset(view, 0.5, 0.5), frame)) {
      return YES;
    }
  }
  return NO;
}

// How far the view's origin before this transaction is from its origin now, in the view's
// coordinates: segments on screen are shifted by it so they don't jump.
- (CGPoint)viewOffsetForChange
{
  CGPoint offset;
  if ([_anchor getOffsetSinceCapture:&offset]) {
    return offset;
  }
  // Not observed before this change (just inserted), or in another scroll view now: only the view's
  // own move in its parent is known.
  return CGPointMake(_committed.layoutMetrics.frame.origin.x - _layoutMetrics.frame.origin.x,
                     _committed.layoutMetrics.frame.origin.y - _layoutMetrics.frame.origin.y);
}

// Land (or Join): re-aim the running transition at the new text with its own look (e.g. the
// reveal's), keeping its end. Past its delay only what changed is replaced, all at once (the
// running transition's stagger wave carries on); in its delay it is re-aimed as a whole.
- (void)landChangeWithViewOffset:(CGPoint)viewOffset
{
  JBTransitionOptions options = _runningOptions;
  options.delay = 0;
  options.minInterval = 0;
  if (![_animator isWaitingToStartAt:[JBTextAnchor changeTime]]) {
    options.scope = JBTextTransitionScopeChanged;
    options.stagger = 0;
    options.arriveDelay = 0;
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
  self.contentView.hidden = YES;
  if (self.window) {
    [self startReveal];
  }
}

- (void)startReveal
{
  _isRevealPending = NO;
  JBTextSnapshot *to = [self snapshotOf:[self current] viewOffset:CGPointZero];
  if (!to || to.string.length == 0 || UIAccessibilityIsReduceMotionEnabled()) {
    self.contentView.hidden = NO;
    return;
  }
  [self runFrom:nil to:to options:[self revealOptions] lands:NO viewOffset:CGPointZero];
  // A change right after mount retargets at once instead of waiting for the reveal.
  _minimumInterval = 0;
}

- (nullable JBTextSnapshot *)snapshotOf:(const JBLaidOutText &)text viewOffset:(CGPoint)viewOffset
{
  if (!text.state) {
    return nil;
  }
  // Usually the old text is the one the last transition ended on.
  if (_displayedSnapshot && _displayed.state == text.state &&
      _displayed.paragraphAttributes == text.paragraphAttributes &&
      _displayed.layoutMetrics.getContentFrame() == text.layoutMetrics.getContentFrame()) {
    [_displayedSnapshot moveBy:viewOffset];
    return _displayedSnapshot;
  }
  return [JBTextSnapshot snapshotOfState:text.state->getData()
                     paragraphAttributes:text.paragraphAttributes
                           layoutMetrics:text.layoutMetrics
                              viewOffset:viewOffset];
}

// Modes with a minimum interval (roll) don't start a transition for every allowed change:
// until the last one has landed the change is held back (JBTextChangeDecisionHold), and one
// transition to the latest text runs then. The last change is always shown. A transition still
// in its delay hasn't moved anything yet, so a change then re-aims it instead (Join).
- (BOOL)isTooSoonForNextTransition
{
  return _displayed.state && [JBTextAnchor changeTime] < _animator.transitionStart + _minimumInterval;
}

// contentTransitionMinInterval: < 0 automatic (the transition has landed: its stagger spread
// plus a segment's landing time), 0 off, > 0 that long. Counted from the transition's start
// (after its delay).
- (CGFloat)minimumInterval
{
  const JBTransitionOptions &options = _changeOptions;
  if (options.minInterval >= 0) return options.minInterval;
  return _animator.lastStaggerSpread + jbtext::landingTimeFor(options.duration);
}

- (void)holdChangeWithViewOffset:(CGPoint)viewOffset
{
  // RN's text view (hidden) already has the new text; the segments keep showing the old one.
  [_animator shiftBy:viewOffset bounds:self.bounds];
  [_anchor trackAnimator:_animator];
  if (_hasHeldChange) {
    return;
  }
  _hasHeldChange = YES;
  _heldUntil = _animator.transitionStart + _minimumInterval;
  [heldTexts() addObject:self];
  CFTimeInterval due = _heldUntil;
  int64_t delay = MAX(0, due - CACurrentMediaTime()) * NSEC_PER_SEC;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, delay), dispatch_get_main_queue(), ^{
    [JBAnimatedTextComponentView showHeldChangesDueAt:due];
  });
}

// Shows every held change due within a frame of `due` in one commit, all counted from `due` (where
// their neighbours' glides start too), however late the timer is.
+ (void)showHeldChangesDueAt:(CFTimeInterval)due
{
  NSMutableArray<JBAnimatedTextComponentView *> *texts = [NSMutableArray array];
  for (JBAnimatedTextComponentView *text in heldTexts().allObjects) {
    if (!text->_hasHeldChange) {
      [heldTexts() removeObject:text];
    } else if (text->_heldUntil < due + kFrame) {
      [texts addObject:text];
    }
  }
  // Another text's timer has shown them.
  if (texts.count == 0) return;
  [JBTextAnchor startChangesAt:MAX(due, CACurrentMediaTime() - 2 * kFrame)];
  [CATransaction begin];
  for (JBAnimatedTextComponentView *text in texts) [text showHeldChange];
  [CATransaction commit];
}

- (void)showHeldChange
{
  if (!_hasHeldChange || !_state || !_displayed.state) {
    _hasHeldChange = NO;
    return;
  }
  if ([self current].showsSameAs(_displayed)) {
    // The text went back to what is on screen.
    _hasHeldChange = NO;
    return;
  }
  if (UIAccessibilityIsReduceMotionEnabled()) {
    [self cancelTransition];
    return;
  }
  // The segments were already moved with the view while the change was held.
  [self startTransitionWithViewOffset:CGPointZero];
}

// An allowed change: contentTransition with its own clock (`_changeOptions`).
- (void)startTransitionWithViewOffset:(CGPoint)viewOffset
{
  if ([self transitionWithOptions:_changeOptions lands:NO viewOffset:viewOffset]) {
    _minimumInterval = [self minimumInterval];
  }
}

- (BOOL)transitionWithOptions:(JBTransitionOptions)options lands:(BOOL)lands viewOffset:(CGPoint)viewOffset
{
  // A held change transitions from what the segments show, not from the last committed text.
  const JBLaidOutText &old = _hasHeldChange && _displayed.state ? _displayed : _committed;
  JBTextSnapshot *from = [self snapshotOf:old viewOffset:viewOffset];
  // Moved to where the old text was; with only a new changeKey `to` would be the same object.
  _displayedSnapshot = nil;
  JBTextSnapshot *to = [self snapshotOf:[self current] viewOffset:CGPointZero];
  if (!from || !to) {
    return NO;
  }

  [self runFrom:from to:to options:options lands:lands viewOffset:viewOffset];
  return YES;
}

// `from` nil: the reveal.
- (void)runFrom:(nullable JBTextSnapshot *)from
             to:(JBTextSnapshot *)to
        options:(const JBTransitionOptions &)options
          lands:(BOOL)lands
     viewOffset:(CGPoint)viewOffset
{
  JBTextTransitionMode mode = options.mode;
  JBTextTransitionPlan *plan;
  // Truncated or scaled text (numberOfLines / adjustsFontSizeToFit), or numeric over several
  // lines: whole text. Read from RN's layouts of both texts.
  if ([JBTextTransitionPlan needsWholeTextForMode:mode
                                             unit:options.unit
                                         isReveal:from == nil
                             adjustsFontSizeToFit:[self textProps].paragraphAttributes.adjustsFontSizeToFit ||
                             _committed.paragraphAttributes.adjustsFontSizeToFit
                                        oldLayout:from ? from.layoutSummary : JBTextLayoutSummaryEmpty
                                        newLayout:to.layoutSummary]) {
    plan = [JBTextTransitionPlan wholeTextPlanFromText:from.string ?: @"" toText:to.string];
    mode = JBTextTransitionModeFade;
  } else if (from) {
    plan = [JBTextTransitionPlan planFromText:from.string
                                       toText:to.string
                                         mode:mode
                                    direction:options.direction
                                         unit:options.unit
                                        scope:options.scope];
  } else {
    plan = [JBTextTransitionPlan revealPlanForText:to.string mode:mode direction:options.direction unit:options.unit];
  }

  if (!_animator) {
    __weak __typeof(self) weakSelf = self;
    _animator = [[JBTextTransitionAnimator alloc] initWithParentLayer:self.layer
                                                             onFinish:^{
                                                               __typeof(self) strongSelf = weakSelf;
                                                               if (!strongSelf) return;
                                                               strongSelf.contentView.hidden = NO;
                                                               [strongSelf->_anchor stop];
                                                             }];
  }
  self.contentView.hidden = YES;
  // A change that lands keeps the running transition's settings (and its throttle clock).
  if (!lands) {
    if (_animator.isRunning) [JBTextAnchor keepChangeTime];
    _animator.minimumDuration = MAX(0, options.minInterval);
    _runningOptions = options;
    _changeOptions = options;
  }
  // A change mid-transition retargets from what is on screen.
  [_animator transitionFrom:from ?: to
                         to:to
                       plan:plan
                       mode:mode
                   duration:options.duration
                    stagger:options.stagger
                      delay:options.delay
                arriveDelay:options.arriveDelay
                      lands:lands
                     bounds:self.bounds
                 viewOffset:viewOffset
                      scale:self.traitCollection.displayScale
                        now:[JBTextAnchor changeTime]];
  _displayed = [self current];
  _displayedSnapshot = to;
  _hasHeldChange = NO;
  if (!_anchor) _anchor = [[JBTextAnchor alloc] initWithView:self];
  [_anchor trackAnimator:_animator];
}

- (void)cancelTransition
{
  _isRevealPending = NO;
  _hasHeldChange = NO;
  _displayed.state = nullptr;
  _displayedSnapshot = nil;
  [_animator cancel];
  [_anchor stop];
  self.contentView.hidden = NO;
}

Class<RCTComponentViewProtocol> JBAnimatedTextCls(void)
{
  return JBAnimatedTextComponentView.class;
}

@end
