/*
 * Custom
 */

#import "JBTextTransitionAnimator.h"

#import "JBTextAnchor.h"
#import "JBTextTransitionTiming.h"

#include <algorithm>
#include <array>
#include <map>
#include <vector>

using namespace jbtext;

namespace {

const CGFloat kSamplesPerSecond = 120;
// Leaving segments a text keeps at most; the oldest go first. Bounds work and memory when
// changes arrive every frame (scrubbing).
const NSUInteger kMaxLeavingPerSegment = 2;
const NSUInteger kMinMaxLeaving = 8;
const CGFloat kInvisibleOpacity = 0.01;
const size_t kMaxTracks = 64;

// Whether two glyph rects sit on top of each other on screen (same line, clearly overlapping).
bool overlapsOnScreen(CGRect a, CGRect b, CGFloat tolerance = 0.3)
{
  CGFloat overlapX = MIN(CGRectGetMaxX(a), CGRectGetMaxX(b)) - MAX(CGRectGetMinX(a), CGRectGetMinX(b));
  CGFloat overlapY = MIN(CGRectGetMaxY(a), CGRectGetMaxY(b)) - MAX(CGRectGetMinY(a), CGRectGetMinY(b));
  return overlapX > tolerance * MIN(a.size.width, b.size.width) && overlapY > 0.5 * MIN(a.size.height, b.size.height);
}

/// The kept ops that take their turn in the wave: runs in which a segment moves over a removed one.
NSSet<JBTextTransitionOp *> *keptOpsInWave(
    NSArray<JBTextTransitionOp *> *ops, CGRect (^oldRectOf)(JBTextTransitionOp *), CGRect (^newRectOf)(JBTextTransitionOp *))
{
  std::vector<CGRect> removed;
  for (JBTextTransitionOp *op in ops) {
    if (op.change == JBTextSegmentChangeRemoved) removed.push_back(oldRectOf(op));
  }
  NSMutableSet<JBTextTransitionOp *> *inWave = [NSMutableSet set];
  for (NSUInteger i = 0; i < ops.count; i++) {
    if (ops[i].change != JBTextSegmentChangeKept) continue;
    NSUInteger start = i;
    BOOL crosses = NO;
    for (; i < ops.count && ops[i].change == JBTextSegmentChangeKept; i++) {
      CGRect path = CGRectUnion(oldRectOf(ops[i]), newRectOf(ops[i]));
      crosses = crosses || std::any_of(removed.begin(), removed.end(), [&](CGRect rect) { return overlapsOnScreen(path, rect); });
    }
    if (crosses) [inWave addObjectsFromArray:[ops subarrayWithRange:NSMakeRange(start, i - start)]];
  }
  return inWave;
}

void withoutActions(void (^changes)(void))
{
  [CATransaction begin];
  [CATransaction setDisableActions:YES];
  changes();
  [CATransaction commit];
}

CATransform3D transformFor(const Look &look)
{
  CATransform3D transform = CATransform3DMakeTranslation(look.translateX, look.translateY, 0);
  return CATransform3DScale(transform, look.scale, look.scale, 1);
}

void offsetLayer(CALayer *layer, CGPoint offset)
{
  layer.position = CGPointMake(layer.position.x + offset.x, layer.position.y + offset.y);
}

/// A slide that starts later (a delayed change), on top of what the segment is doing.
struct Slide {
  CGPoint offset;
  CFTimeInterval start;
  CGFloat duration;
};

/// A timeline as Core Animation plays it, relative to its start. Segments that move alike (every
/// glyph of a wave, in every text) share one. nil: the property doesn't change.
struct Track {
  CAKeyframeAnimation *transform;
  CAKeyframeAnimation *opacity;
  CAKeyframeAnimation *contents;
  /// Blur level at each key time of `contents` (its values are the segment's own images).
  std::vector<NSUInteger> blur;
  Look end;
};

/// The samples a linearly interpolated track needs: `fits(i, k, j)` tells whether sample k is close
/// enough to the line from i to j.
template <typename Fits>
std::vector<size_t> keySamples(size_t count, Fits fits)
{
  std::vector<size_t> keys{0};
  for (size_t j = 2; j < count; j++) {
    for (size_t k = keys.back() + 1; k < j; k++) {
      if (!fits(keys.back(), k, j)) {
        keys.push_back(j - 1);
        break;
      }
    }
  }
  keys.push_back(count - 1);
  return keys;
}

CAKeyframeAnimation *makeAnimation(NSString *keyPath, CGFloat duration, size_t count, const std::vector<size_t> &keys, id (^value)(size_t))
{
  NSMutableArray *values = [NSMutableArray arrayWithCapacity:keys.size()];
  NSMutableArray *keyTimes = [NSMutableArray arrayWithCapacity:keys.size()];
  for (size_t key : keys) {
    [values addObject:value(key)];
    [keyTimes addObject:@((CGFloat)key / (count - 1))];
  }
  if (keys.size() == 2 && [values.firstObject isEqual:values.lastObject]) return nil;
  CAKeyframeAnimation *animation = [CAKeyframeAnimation animationWithKeyPath:keyPath];
  animation.values = values;
  animation.keyTimes = keyTimes;
  animation.duration = duration;
  animation.fillMode = kCAFillModeBackwards;
  // Without it ProMotion displays may play small motion at 60 Hz or less.
  animation.preferredFrameRateRange = CAFrameRateRangeMake(80, 120, 120);
  return animation;
}

template <typename LookAt>
Track makeTrack(CGFloat duration, int blurLevels, LookAt lookAt)
{
  size_t count = MAX((size_t)2, (size_t)std::ceil(duration * kSamplesPerSecond) + 1);
  std::vector<Look> looks(count);
  for (size_t i = 0; i < count; i++) looks[i] = lookAt(duration * i / (count - 1));
  const Look *look = looks.data();
  auto fits = [look](CGFloat Look::*part, CGFloat tolerance) {
    return [=](size_t i, size_t k, size_t j) {
      CGFloat line = look[i].*part + (look[j].*part - look[i].*part) * (k - i) / (j - i);
      return std::fabs(line - look[k].*part) <= tolerance;
    };
  };
  auto fitsX = fits(&Look::translateX, 0.02), fitsY = fits(&Look::translateY, 0.02), fitsScale = fits(&Look::scale, 0.001);
  auto level = [=](size_t i) { return (NSUInteger)std::lround(look[i].blur * (blurLevels - 1)); };

  Track track;
  track.end = looks.back();
  auto movesEvenly = [&](size_t i, size_t k, size_t j) { return fitsX(i, k, j) && fitsY(i, k, j) && fitsScale(i, k, j); };
  track.transform = makeAnimation(@"transform", duration, count, keySamples(count, movesEvenly),
                                  ^(size_t i) { return [NSValue valueWithCATransform3D:transformFor(look[i])]; });
  track.opacity = makeAnimation(@"opacity", duration, count, keySamples(count, fits(&Look::opacity, 0.004)),
                                ^(size_t i) { return @(look[i].opacity); });
  auto hasSameBlur = [&](size_t i, size_t k, size_t j) { return level(i) == level(k) && level(k) == level(j); };
  std::vector<size_t> blurKeys = keySamples(count, hasSameBlur);
  for (size_t key : blurKeys) track.blur.push_back(level(key));
  track.contents = makeAnimation(@"contents", duration, count, blurKeys, ^(size_t i) { return @(level(i)); });
  return track;
}

} // namespace

#pragma mark - Layer

/// Holds a transition's segments. It is laid out in the commit that first shows them.
@interface JBTextTransitionLayer : CALayer
@end

@implementation JBTextTransitionLayer

- (void)layoutSublayers
{
  [super layoutSublayers];
  [JBTextAnchor willCommit];
}

@end

#pragma mark - Segment

typedef NS_ENUM(NSInteger, JBSegmentRole) {
  JBSegmentRoleSettle,
  JBSegmentRoleLeave,
};

/// One piece of text on screen, with its own timeline.
@interface JBTextSegment : NSObject
@property (nonatomic, strong) CALayer *layer;
/// Index 0 is sharp; the rest are increasingly blurred.
@property (nonatomic, copy) NSArray *blurLevels;
/// Glyph bounds at rest, in the view's coordinates.
@property (nonatomic, assign) CGRect restRect;
/// Range in the text this segment belongs to.
@property (nonatomic, assign) NSRange range;
@property (nonatomic, assign) JBSegmentRole role;
@property (nonatomic, assign) Look from;
@property (nonatomic, assign) CGFloat drift;
@property (nonatomic, assign) CGFloat minScale;
@property (nonatomic, assign) BOOL hasBlur;
@property (nonatomic, assign) CFTimeInterval startTime;
@property (nonatomic, assign) CGFloat duration;
/// A staggered leave: the segment carries on as it is until `leaveStart`, then leaves.
@property (nonatomic, assign) BOOL hasPendingLeave;
/// Leaving segments never move sideways: they rise/fade from where they were when they were
/// told to leave, even while still waiting for their turn.
@property (nonatomic, assign) BOOL hasFixedX;
@property (nonatomic, assign) CGFloat fixedTranslateX;
@property (nonatomic, assign) CFTimeInterval leaveStart;
@property (nonatomic, assign) CGFloat leaveDuration;
/// Where the layer's animations begin (the start of the timeline, or when it was retargeted).
@property (nonatomic, assign) CFTimeInterval animationStart;
/// For an arriving segment: the leaving segment it replaces in its slot.
@property (nonatomic, weak) JBTextSegment *partner;
/// `appearanceForRange:` of the drawn glyphs; equal ones can share images and layers.
@property (nonatomic, copy) NSString *appearance;
/// Set when the timeline changed and the layer's animations must be rebuilt.
@property (nonatomic, assign) BOOL needsAnimation;
@property (nonatomic, assign) BOOL isHurrying;
@end

@implementation JBTextSegment {
  std::vector<Slide> _slides;
}

- (CFTimeInterval)endTime
{
  if (_hasPendingLeave) return _leaveStart + totalTimeFor(_leaveDuration);
  CFTimeInterval end = _startTime + totalTimeFor(_duration);
  for (const Slide &slide : _slides) end = MAX(end, slide.start + totalTimeFor(slide.duration));
  return end;
}

- (Look)baseLookAt:(CFTimeInterval)time
{
  CGFloat elapsed = time - _startTime;
  CGFloat p = elapsed >= totalTimeFor(_duration) ? 1 : springProgress(elapsed, _duration);
  Look look = _role == JBSegmentRoleLeave ? leaveLook(_from, p, _drift, _minScale, _hasBlur) : settleLook(_from, p);
  for (const Slide &slide : _slides) {
    CGFloat slideElapsed = time - slide.start;
    CGFloat left = slideElapsed >= totalTimeFor(slide.duration) ? 0 : 1 - springProgress(slideElapsed, slide.duration);
    look.translateX += slide.offset.x * left;
    look.translateY += slide.offset.y * left;
  }
  return look;
}

- (Look)lookAt:(CFTimeInterval)time
{
  Look look;
  if (_hasPendingLeave && time >= _leaveStart) {
    CGFloat elapsed = time - _leaveStart;
    CGFloat p = elapsed >= totalTimeFor(_leaveDuration) ? 1 : springProgress(elapsed, _leaveDuration);
    look = leaveLook([self baseLookAt:_leaveStart], p, _drift, _minScale, _hasBlur);
  } else {
    look = [self baseLookAt:time];
  }
  if (_hasFixedX) look.translateX = _fixedTranslateX;
  return look;
}

- (BOOL)isLeavingAt:(CFTimeInterval)time
{
  return _role == JBSegmentRoleLeave || (_hasPendingLeave && time >= _leaveStart);
}

/// Arriving and not started yet (staggered or delayed): invisible, waiting for its turn. A kept
/// segment waiting for a delayed start is visible (the old text), so it isn't waiting.
- (BOOL)isWaitingAt:(CFTimeInterval)time
{
  return _role == JBSegmentRoleSettle && !_hasPendingLeave && _startTime > time && _from.opacity <= kInvisibleOpacity;
}

- (void)startRole:(JBSegmentRole)role from:(Look)from at:(CFTimeInterval)time duration:(CGFloat)duration
{
  _role = role;
  _from = from;
  _startTime = time;
  _duration = duration;
  _slides.clear();
  _hasPendingLeave = NO;
  _animationStart = time;
  _needsAnimation = YES;
}

/// Slides from `offset` away to its rest position at `time` (in the future); until then it carries
/// on as it is, `offset` away.
- (void)slideFrom:(CGPoint)offset at:(CFTimeInterval)time duration:(CGFloat)duration now:(CFTimeInterval)now
{
  std::erase_if(_slides, [now](const Slide &slide) { return slide.start + totalTimeFor(slide.duration) <= now; });
  // Another change in the same delay: one slide.
  if (!_slides.empty() && _slides.back().start > now) {
    _slides.back().offset.x += offset.x;
    _slides.back().offset.y += offset.y;
  } else {
    _slides.push_back({offset, time, duration});
  }
  _animationStart = now;
  _needsAnimation = YES;
}

/// Takes over the timeline of `segment` (the same glyphs, drawn differently).
- (void)carryOnFrom:(JBTextSegment *)segment
{
  [self startRole:segment.role from:segment.from at:segment.startTime duration:segment.duration];
  _slides = segment->_slides;
}

/// The timeline starts `late` later than planned.
- (void)postponeBy:(CFTimeInterval)late
{
  _startTime += late;
  _leaveStart += late;
  _animationStart += late;
  for (Slide &slide : _slides) slide.start += late;
}

/// Leaves at `time` (in the future) from whatever it looks like then.
- (void)leaveAt:(CFTimeInterval)time duration:(CGFloat)duration now:(CFTimeInterval)now
{
  _hasPendingLeave = YES;
  _leaveStart = time;
  _leaveDuration = duration;
  _animationStart = now;
  _needsAnimation = YES;
}

/// Shows `piece`, on the same timeline.
- (void)show:(JBTextPiece *)piece
{
  _restRect = piece.rect;
  _range = piece.range;
  _appearance = piece.appearance;
  _blurLevels = piece.images;
  // Not `frame`: the layer may be transformed.
  _layer.bounds = CGRectMake(0, 0, piece.canvas.size.width, piece.canvas.size.height);
  _layer.position = CGPointMake(CGRectGetMidX(piece.canvas), CGRectGetMidY(piece.canvas));
  _layer.contentsRect = piece.contentsRect;
  _layer.contents = piece.images.firstObject;
  _needsAnimation = YES;
}

/// The text is `factor` times as large now: so is what still shows of the old one.
- (void)zoomBy:(CGFloat)factor
{
  CGAffineTransform zoom = CGAffineTransformMakeScale(factor, factor);
  _restRect = CGRectApplyAffineTransform(_restRect, zoom);
  _layer.bounds = CGRectApplyAffineTransform(_layer.bounds, zoom);
  _layer.position = CGPointApplyAffineTransform(_layer.position, zoom);
  _drift *= factor;
  _fixedTranslateX *= factor;
  _needsAnimation = YES;
}

/// Moves the segment (layer and rest rect) by `offset` without retargeting it.
- (void)shiftBy:(CGPoint)offset
{
  offsetLayer(_layer, offset);
  _restRect = CGRectOffset(_restRect, offset.x, offset.y);
}

- (void)applyAnimation
{
  _needsAnimation = NO;
  if (_role == JBSegmentRoleSettle && !_hasPendingLeave && isRestLook(_from) && _slides.empty()) {
    // Already at rest: no animation, just the sharp glyphs.
    [_layer removeAllAnimations];
    _layer.transform = CATransform3DIdentity;
    _layer.opacity = 1;
    _layer.contents = _blurLevels.firstObject;
    return;
  }
  // A segment at rest that waits for its turn to leave does nothing until then.
  BOOL restsUntilLeave = _hasPendingLeave && _role == JBSegmentRoleSettle && isRestLook([self baseLookAt:_animationStart]);
  CFTimeInterval start = restsUntilLeave ? MAX(_animationStart, _leaveStart) : _animationStart;
  const Track &track = [self trackFrom:start restsUntilLeave:restsUntilLeave];

  // Model values are the end state; the animations play from the start state.
  _layer.transform = transformFor(track.end);
  _layer.opacity = (float)track.end.opacity;
  _layer.contents = _blurLevels[MIN((NSUInteger)track.blur.back(), _blurLevels.count - 1)];

  if (track.contents) {
    NSMutableArray *contents = [NSMutableArray arrayWithCapacity:track.blur.size()];
    for (NSUInteger level : track.blur) [contents addObject:_blurLevels[MIN(level, _blurLevels.count - 1)]];
    track.contents.values = contents;
  }
  CFTimeInterval beginTime = [_layer convertTime:start fromLayer:nil];
  [self play:track.transform forKey:@"transform" at:beginTime];
  [self play:track.opacity forKey:@"opacity" at:beginTime];
  [self play:track.contents forKey:@"contents" at:beginTime];
}

/// nil: that property doesn't change. The layer copies the animation, so shared ones can be reused.
- (void)play:(nullable CAKeyframeAnimation *)animation forKey:(NSString *)key at:(CFTimeInterval)beginTime
{
  if (animation) {
    animation.beginTime = beginTime;
    [_layer addAnimation:animation forKey:key];
  } else {
    [_layer removeAnimationForKey:key];
  }
}

- (const Track &)trackFrom:(CFTimeInterval)start restsUntilLeave:(BOOL)restsUntilLeave
{
  // Everything `lookAt:` depends on, relative to `start`.
  using Key = std::vector<double>;
  Key key{(double)_blurLevels.count, _drift, _minScale, (double)_hasBlur, (double)_hasFixedX, _hasFixedX ? _fixedTranslateX : 0};
  auto timeline = restsUntilLeave
      // The same as a leave from rest that starts now.
      ? std::array<double, 10>{JBSegmentRoleLeave, 0, 0, 1, 1, 0, 0, _leaveDuration, -1, 0}
      : std::array<double, 10>{(double)_role, _from.translateX, _from.translateY, _from.scale, _from.opacity, _from.blur,
                               _startTime - start, _duration, _hasPendingLeave ? _leaveStart - start : -1,
                               _hasPendingLeave ? _leaveDuration : 0};
  key.insert(key.end(), timeline.begin(), timeline.end());
  for (const Slide &slide : _slides) {
    key.insert(key.end(), {slide.offset.x, slide.offset.y, slide.start - start, slide.duration});
  }
  static std::map<Key, Track> tracks;
  auto known = tracks.find(key);
  if (known != tracks.end()) return known->second;
  if (tracks.size() >= kMaxTracks) tracks.clear();
  return tracks[key] = makeTrack(MAX(0.001, self.endTime - start), (int)_blurLevels.count,
                                 [&](CGFloat time) { return [self lookAt:start + time]; });
}

@end

#pragma mark - Animator

@implementation JBTextTransitionAnimator {
  __weak CALayer *_parent;
  void (^_onFinish)(void);
  CALayer *_container;
  /// Segments of the latest text, settling into place.
  NSMutableArray<JBTextSegment *> *_current;
  /// Segments of earlier text, on their way out.
  NSMutableArray<JBTextSegment *> *_leaving;
  NSUInteger _generation;
  /// When the transition started from rest, until `startAt:` (0: it has its final start).
  CFTimeInterval _provisionalStart;
  /// When the latest transition starts (its change + its delay). Changes that arrive before
  /// then join it: they keep this start instead of delaying it again.
  CFTimeInterval _transitionStart;
  /// When everything on screen has settled or left (the scheduled finish). Changes that may not
  /// animate (`lands`) never move it later.
  CFTimeInterval _endTime;
  /// Blur its images were drawn with.
  CGFloat _blurScale;
  /// Direction of the transition that started the running one; changes that land keep it.
  CGFloat _direction;
  /// Segments told to leave by the change being applied (`leave:`); the leaving cap never
  /// drops below twice that, so one change never loses glyphs that haven't left yet.
  NSUInteger _leftByThisChange;
}

- (instancetype)initWithParentLayer:(CALayer *)parent onFinish:(void (^)(void))onFinish
{
  if (self = [super init]) {
    _parent = parent;
    _onFinish = [onFinish copy];
    _current = [NSMutableArray array];
    _leaving = [NSMutableArray array];
  }
  return self;
}

- (BOOL)isRunning
{
  return _container != nil;
}

- (NSArray<JBTextSegment *> *)segments
{
  return [_current arrayByAddingObjectsFromArray:_leaving];
}

- (CGRect)textBounds
{
  CGRect bounds = CGRectNull;
  for (JBTextSegment *segment in _current) bounds = CGRectUnion(bounds, segment.restRect);
  return bounds;
}

- (BOOL)hasLeavingSegments
{
  return _leaving.count > 0;
}

- (BOOL)isWaitingToStartAt:(CFTimeInterval)time
{
  return _container != nil && time < _transitionStart;
}

- (JBTextSegment *)segmentFor:(JBTextPiece *)piece motion:(Motion)motion scale:(CGFloat)scale
{
  JBTextSegment *segment = [JBTextSegment new];
  segment.hasBlur = motion.hasBlur();
  segment.layer = [CALayer layer];
  segment.layer.contentsScale = scale;
  [segment show:piece];
  [_container addSublayer:segment.layer];
  return segment;
}

- (void)leave:(JBTextSegment *)segment
           at:(CFTimeInterval)now
    direction:(CGFloat)direction
       motion:(Motion)motion
     duration:(CGFloat)duration
        delay:(CGFloat)delay
{
  Look from = [segment lookAt:now];
  // From here on it only rises/fades where it is (a waiting leave doesn't follow its slot).
  segment.hasFixedX = YES;
  segment.fixedTranslateX = from.translateX;
  segment.drift = -direction * segment.restRect.size.height * motion.offsetFactor;
  segment.minScale = motion.minScale;
  segment.hasBlur = segment.hasBlur && motion.hasBlur();
  segment.isHurrying = NO;
  // Only arriving segments use a partner.
  segment.partner = nil;
  _leftByThisChange += 1;
  if (delay > 0) {
    // Staggered: it keeps doing what it does until its turn.
    [segment leaveAt:now + delay duration:duration now:now];
  } else {
    [segment startRole:JBSegmentRoleLeave from:from at:now duration:duration];
  }
  [_leaving addObject:segment];
}

/// Re-aims `segment` so that it has settled or left by `deadline` (a change that lands). Returns
/// NO when it is a leave with no time left: the caller removes it.
- (BOOL)fit:(JBTextSegment *)segment by:(CFTimeInterval)deadline now:(CFTimeInterval)now
{
  if (segment.endTime <= deadline + 0.001) return YES;
  CFTimeInterval window = deadline - now;
  if (window < kMinLandWindow) {
    if (segment.role == JBSegmentRoleLeave || segment.hasPendingLeave) return NO;
    // At rest at once (an at-rest segment has no animation; its tiny duration keeps the end).
    [segment startRole:JBSegmentRoleSettle from:Look() at:now duration:durationForTotalTime(0)];
    return YES;
  }
  if (segment.hasPendingLeave && segment.leaveStart > now) {
    // Still waiting for its turn: keep it if there's time, leave faster.
    CFTimeInterval leaveStart = deadline - segment.leaveStart >= kMinLandWindow ? segment.leaveStart : now;
    [segment leaveAt:leaveStart duration:durationForTotalTime(deadline - leaveStart) now:now];
  } else if (!segment.hasPendingLeave && segment.startTime > now && deadline - segment.startTime >= kMinLandWindow) {
    // Waiting for its turn: keep its start, settle faster.
    [segment startRole:segment.role
                  from:segment.from
                    at:segment.startTime
              duration:durationForTotalTime(deadline - segment.startTime)];
  } else {
    // From where it is now, over what is left.
    Look current = [segment lookAt:now];
    JBSegmentRole role = [segment isLeavingAt:now] ? JBSegmentRoleLeave : segment.role;
    [segment startRole:role from:current at:now duration:durationForTotalTime(window)];
  }
  return YES;
}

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
                   now:(CFTimeInterval)now
{
  Motion motion = motionForMode(mode);
  BOOL isWaitingToStart = _container && now < _transitionStart;
  // A change that may not animate re-aims the running transition and keeps its end (and its
  // direction). Past the delay it also starts no new wave: no stagger, no hurry, and each
  // changed position's glyph takes over the timeline of the one it replaces.
  BOOL reaims = lands && _container != nil;
  BOOL landsNow = reaims && !isWaitingToStart;
  CFTimeInterval deadline = _endTime;
  CGFloat direction = reaims ? _direction : plan.direction;
  CGFloat staggerStep = landsNow ? 0 : staggerStepFor(stagger, plan.maxStaggerIndex);
  if (!reaims) _direction = direction;
  CGFloat hurryDuration = hurryDurationFor(duration);
  // Every position's schedule (leaving, kept, arriving) counts from `base`: `delay` after the
  // change, or the start of the running transition if it is still waiting for it.
  CFTimeInterval base = isWaitingToStart ? _transitionStart : now + (reaims ? 0 : MAX(0, delay));
  if (!reaims) _transitionStart = base;
  CGFloat baseDelay = base - now;
  CFTimeInterval lastStart = base + staggerStep * plan.maxStaggerIndex;

  [CATransaction begin];
  [CATransaction setDisableActions:YES];

  _blurScale = motion.blurScale;
  // Draw together what needs new segments: what arrives, and from rest the text on screen.
  BOOL isFromRest = !_container;
  NSMutableArray<NSValue *> *newRanges = [NSMutableArray array], *oldRanges = [NSMutableArray array];
  for (JBTextTransitionOp *op in plan.ops) {
    if (op.change == JBTextSegmentChangeInserted || (isFromRest && op.change == JBTextSegmentChangeKept)) {
      [newRanges addObject:[NSValue valueWithRange:op.newRange]];
    } else if (isFromRest) {
      [oldRanges addObject:[NSValue valueWithRange:op.oldRange]];
    }
  }
  NSDictionary<NSValue *, JBTextPiece *> *newPieces = [to piecesForRanges:newRanges blurScale:motion.blurScale scale:scale];
  NSDictionary<NSValue *, JBTextPiece *> *oldPieces = [from piecesForRanges:oldRanges blurScale:motion.blurScale scale:scale];
  JBTextSegment * (^makeSegment)(JBTextSnapshot *, NSDictionary *, NSRange) =
      ^(JBTextSnapshot *text, NSDictionary<NSValue *, JBTextPiece *> *pieces, NSRange range) {
        NSValue *key = [NSValue valueWithRange:range];
        JBTextPiece *piece = pieces[key] ?: [text piecesForRanges:@[ key ] blurScale:motion.blurScale scale:scale][key];
        return [self segmentFor:piece motion:motion scale:scale];
      };

  if (!_container) {
    _provisionalStart = now;
    _container = [JBTextTransitionLayer layer];
    [_container setNeedsLayout];
    _container.masksToBounds = NO;
    [_parent addSublayer:_container];
  } else {
    // Keep what is on screen in place while the view moves under it.
    for (JBTextSegment *segment in self.segments) [segment shiftBy:viewOffset];
  }
  _container.frame = bounds;

  _leftByThisChange = 0;
  // Earlier text that is still leaving hurries out, once: restarting the hurry on every
  // change would keep it on screen forever while changes arrive every frame.
  for (JBTextSegment *segment in [_leaving copy]) {
    Look current = [segment lookAt:now];
    if (segment.endTime <= now || current.opacity <= kInvisibleOpacity) {
      [segment.layer removeFromSuperlayer];
      [_leaving removeObject:segment];
      continue;
    }
    // A staggered segment whose turn hasn't come is still what its slot shows: it keeps
    // its schedule, so it leaves when its replacement arrives. A change that lands keeps the
    // running schedule: nothing hurries.
    if (!landsNow && !segment.isHurrying && [segment isLeavingAt:now]) {
      segment.isHurrying = YES;
      segment.drift = segment.drift * kHurryDriftFactor;
      [segment startRole:JBSegmentRoleLeave from:current at:now duration:hurryDuration];
    }
  }

  // Positions that get a new segment, and what they replace (see Removed/Inserted below).
  NSMutableSet<NSNumber *> *insertedIndices = [NSMutableSet set];
  for (JBTextTransitionOp *op in plan.ops) {
    if (op.change == JBTextSegmentChangeInserted) [insertedIndices addObject:@(op.staggerIndex)];
  }
  NSMutableDictionary<NSNumber *, JBTextSegment *> *takenOver = [NSMutableDictionary dictionary];
  NSMutableDictionary<NSNumber *, JBTextSegment *> *leftByIndex = [NSMutableDictionary dictionary];

  NSMutableDictionary<NSValue *, JBTextSegment *> *byRange = [NSMutableDictionary dictionary];
  for (JBTextSegment *segment in _current) {
    byRange[[NSValue valueWithRange:segment.range]] = segment;
  }

  NSSet<JBTextTransitionOp *> *keptInWave = staggerStep == 0 ? nil : keptOpsInWave(plan.ops, ^CGRect(JBTextTransitionOp *op) {
    JBTextSegment *segment = byRange[[NSValue valueWithRange:op.oldRange]];
    return segment ? segment.restRect : [from rectForRange:op.oldRange];
  }, ^CGRect(JBTextTransitionOp *op) {
    return [to rectForRange:op.newRange];
  });
  // Segments whose start depends on the ones around them.
  NSMutableArray<JBTextSegment *> *arriving = [NSMutableArray array];
  NSMapTable<JBTextSegment *, NSNumber *> *crossing = [NSMapTable strongToStrongObjectsMapTable];

  NSMutableArray<JBTextSegment *> *settling = [NSMutableArray array];
  for (JBTextTransitionOp *op in plan.ops) {
    switch (op.change) {
      case JBTextSegmentChangeKept: {
        NSValue *key = [NSValue valueWithRange:op.oldRange];
        JBTextSegment *existing = byRange[key];
        [byRange removeObjectForKey:key];
        Look current = existing ? [existing lookAt:now] : Look();
        CGRect oldRect = existing ? existing.restRect : [from rectForRange:op.oldRange];
        CGRect newRect = [to rectForRange:op.newRange];
        CGPoint offset = CGPointMake(oldRect.origin.x - newRect.origin.x, oldRect.origin.y - newRect.origin.y);

        // It moves when the transition starts, or over segments that leave: in its turn.
        BOOL isInWave = [keptInWave containsObject:op];
        CFTimeInterval turn = isInWave ? base + op.staggerIndex * staggerStep : base;
        lastStart = MAX(lastStart, turn);
        // One that is still waiting for its start keeps it, unless the whole transition waits.
        BOOL isWaiting = existing && existing.startTime > now;
        BOOL joins = isWaitingToStart && existing.from.opacity > kInvisibleOpacity;
        CFTimeInterval start = isWaiting && !joins ? existing.startTime : turn;

        JBTextSegment *segment = existing;
        BOOL isPixelShift = std::fabs(offset.x * scale - std::round(offset.x * scale)) < 0.01 &&
            std::fabs(offset.y * scale - std::round(offset.y * scale)) < 0.01;
        if (existing && isPixelShift && [existing.appearance isEqualToString:[to appearanceForRange:op.newRange]]) {
          // Same glyphs: keep the layer and its images, move it to the new rest position.
          existing.range = op.newRange;
          offsetLayer(existing.layer, CGPointMake(-offset.x, -offset.y));
          existing.restRect = newRect;
        } else {
          // Different glyphs or style (e.g. colour), or a sub-pixel move: redraw from the new text.
          segment = makeSegment(to, newPieces, op.newRange);
          segment.partner = existing.partner;
          if (existing) [segment carryOnFrom:existing];
          [existing.layer removeFromSuperlayer];
        }
        [settling addObject:segment];
        if (isInWave) [crossing setObject:@(start) forKey:segment];

        // Its own motion carries on when everything around it swaps in place, or when nothing about
        // it changes.
        BOOL moves = std::fabs(offset.x) > 0.001 || std::fabs(offset.y) > 0.001 || (isWaiting && start != existing.startTime);
        if (existing && (landsNow || !moves)) break;
        if (existing && !isWaiting && !isRestLook(current) && start > now) {
          // It finishes the move it is in first.
          [segment slideFrom:offset at:start duration:duration now:now];
        } else {
          current.translateX += offset.x;
          current.translateY += offset.y;
          [segment startRole:JBSegmentRoleSettle from:current at:start duration:duration];
        }
        break;
      }
      case JBTextSegmentChangeInserted: {
        JBTextSegment *segment = makeSegment(to, newPieces, op.newRange);
        Look start;
        start.translateY = direction * segment.restRect.size.height * motion.offsetFactor;
        start.scale = motion.minScale;
        start.opacity = 0;
        start.blur = motion.hasBlur() ? 1 : 0;
        CFTimeInterval startTime = base + arriveDelay + op.staggerIndex * staggerStep;
        CGFloat segmentDuration = duration;
        JBTextSegment *young = takenOver[@(op.staggerIndex)];
        if (young) {
          // Replaced before it showed, or by a change that lands: the slot isn't pushed back.
          Look youngNow = [young lookAt:now];
          BOOL isArriving = young.from.opacity <= kInvisibleOpacity && std::fabs(young.from.translateX) < 0.01;
          if (landsNow && (young.endTime - now < kMinLandWindow || isRestLook(youngNow))) {
            // Landed (or about to): at rest at once, as after the transition.
            start = Look();
            startTime = now;
            segmentDuration = durationForTotalTime(0);
          } else if (landsNow && !isArriving) {
            // Moving (a kept segment sliding), or about to: from where it is, landing when it
            // would have.
            start = youngNow;
            start.translateX += young.restRect.origin.x - segment.restRect.origin.x;
            start.translateY += young.restRect.origin.y - segment.restRect.origin.y;
            startTime = MAX(now, young.startTime);
            segmentDuration = young.startTime > now ? young.duration : durationForTotalTime(young.endTime - now);
          } else if (landsNow || young.startTime <= now) {
            // Carry on with its rise.
            start = young.from;
            startTime = young.startTime;
            segmentDuration = young.duration;
          } else {
            startTime = MIN(startTime, young.startTime);
          }
          // Its partner (the glyph it replaced) leaves no later than the new one arrives.
          JBTextSegment *partner = young.partner;
          segment.partner = partner;
          if (partner.hasPendingLeave && partner.leaveStart > MAX(startTime, now)) {
            [partner leaveAt:MAX(startTime, now) duration:partner.leaveDuration now:now];
          }
        } else {
          segment.partner = leftByIndex[@(op.staggerIndex)];
          [arriving addObject:segment];
          lastStart = MAX(lastStart, startTime);
        }
        // The segment it replaces stays where it is (even if the slot moved); this one
        // arrives straight at its final place.
        [segment startRole:JBSegmentRoleSettle from:start at:startTime duration:segmentDuration];
        [settling addObject:segment];
        break;
      }
      case JBTextSegmentChangeRemoved: {
        NSValue *key = [NSValue valueWithRange:op.oldRange];
        JBTextSegment *segment = byRange[key];
        if (segment) {
          [byRange removeObjectForKey:key];
          BOOL isWaiting = [segment isWaitingAt:now];
          BOOL isYoung = isWaiting || (segment.role == JBSegmentRoleSettle && segment.from.opacity < 0.001 &&
                                       [segment lookAt:now].opacity < motion.takeoverOpacity);
          if ((isYoung || landsNow) && [insertedIndices containsObject:@(op.staggerIndex)]) {
            // Replaced before it showed (or by a change that lands): its replacement takes over
            // its timeline.
            takenOver[@(op.staggerIndex)] = segment;
            [segment.layer removeFromSuperlayer];
            break;
          }
          if (isWaiting) {
            [segment.layer removeFromSuperlayer];
            break;
          }
        } else if (_current.count > 0) {
          // Not a segment of the text on screen (e.g. a whole-text fallback range); the
          // current segments it covers leave below.
          break;
        } else {
          segment = makeSegment(from, oldPieces, op.oldRange);
        }
        [self leave:segment
                 at:now
          direction:direction
             motion:motion
           duration:duration
              delay:baseDelay + op.staggerIndex * staggerStep];
        leftByIndex[@(op.staggerIndex)] = segment;
        break;
      }
    }
  }
  // Text on screen that the plan no longer refers to leaves too.
  for (JBTextSegment *segment in byRange.allValues) {
    if ([segment isWaitingAt:now]) {
      [segment.layer removeFromSuperlayer];
      continue;
    }
    [self leave:segment at:now direction:direction motion:motion duration:duration delay:baseDelay];
  }
  _current = settling;

  if (staggerStep > 0) lastStart = MAX(lastStart, [self letKeptPass:arriving]);
  if (!reaims) _lastStaggerSpread = lastStart - base;
  [self clearPathsAt:now crossing:crossing];

  // A change that lands never moves the end: whatever would land later lands by then.
  if (reaims) {
    for (JBTextSegment *segment in [_current copy]) {
      [self fit:segment by:deadline now:now];
    }
    for (JBTextSegment *segment in [_leaving copy]) {
      if (![self fit:segment by:deadline now:now]) {
        [segment.layer removeFromSuperlayer];
        [_leaving removeObject:segment];
      }
    }
  }

  [self capLeavingAt:now];

  // Only segments whose timeline changed get new animations.
  CFTimeInterval endTime = now;
  for (JBTextSegment *segment in self.segments) {
    if (segment.needsAnimation) [segment applyAnimation];
    endTime = MAX(endTime, segment.endTime);
  }

  [CATransaction commit];
  [self scheduleFinishAt:endTime];
}

/// In a wave, a segment arrives once the kept ones that slide over its place have passed it. Returns
/// the last start.
- (CFTimeInterval)letKeptPass:(NSArray<JBTextSegment *> *)arriving
{
  CFTimeInterval lastStart = 0;
  for (JBTextSegment *segment in arriving) {
    CFTimeInterval due = segment.startTime, latest = due + kMaxClearingWait, start = due;
    for (JBTextSegment *kept in _current) {
      if (kept.from.opacity <= kInvisibleOpacity) continue;
      for (CFTimeInterval time = due; time < latest; time += 1 / kSamplesPerSecond) {
        CGRect rect = CGRectOffset(kept.restRect, [kept lookAt:time].translateX, 0);
        if (overlapsOnScreen(rect, segment.restRect, kClearedOverlap)) start = MAX(start, MIN(latest, time + 1 / kSamplesPerSecond));
      }
    }
    if (start > due) [segment startRole:segment.role from:segment.from at:start duration:segment.duration];
    lastStart = MAX(lastStart, start);
  }
  return lastStart;
}

/// Leaving segments stay at their own x, so when the width changes an arrival can land on an old
/// glyph that is still waiting for its turn, or a kept one can move over it (`crossing`: when). That
/// glyph leaves no later than the other one starts.
- (void)clearPathsAt:(CFTimeInterval)now crossing:(NSMapTable<JBTextSegment *, NSNumber *> *)crossing
{
  for (JBTextSegment *segment in _current) {
    NSNumber *turn = [crossing objectForKey:segment];
    if (!turn && segment.from.opacity > kInvisibleOpacity) continue;
    CFTimeInterval start = MAX(now, turn ? turn.doubleValue : segment.startTime);
    CGRect path = segment.restRect;
    if (turn) path = CGRectUnion(path, CGRectOffset(path, [segment lookAt:start].translateX, 0));
    for (JBTextSegment *leaving in _leaving) {
      if (!leaving.hasPendingLeave || leaving.leaveStart <= start) continue;
      if (overlapsOnScreen(CGRectOffset(leaving.restRect, leaving.fixedTranslateX, 0), path)) {
        [leaving leaveAt:start duration:leaving.leaveDuration now:now];
      }
    }
  }
}

/// Bounds the leaving pile: per position of the longer of the new text and what this change removes
/// (a text that gets shorter, `SAR 1,234.55 → *****`, removes more segments than the new text has).
/// The most faded go first, so what disappears is already (nearly) invisible; among equally faded
/// ones the oldest (stable sort, same as Android).
- (void)capLeavingAt:(CFTimeInterval)now
{
  NSUInteger maxLeaving = MAX(kMinMaxLeaving, kMaxLeavingPerSegment * MAX(_current.count, _leftByThisChange));
  if (_leaving.count <= maxLeaving) return;
  [_leaving sortWithOptions:NSSortStable usingComparator:^NSComparisonResult(JBTextSegment *a, JBTextSegment *b) {
    return [@([a lookAt:now].opacity) compare:@([b lookAt:now].opacity)];
  }];
  while (_leaving.count > maxLeaving) {
    [_leaving.firstObject.layer removeFromSuperlayer];
    [_leaving removeObjectAtIndex:0];
  }
}

- (void)startAt:(CFTimeInterval)now
{
  if (_provisionalStart == 0) return;
  CFTimeInterval late = now - _provisionalStart;
  _provisionalStart = 0;
  if (!_container) return;
  // The segments' animations run on the container's clock: turn that back and move their times.
  withoutActions(^{
    self->_container.timeOffset = -late;
  });
  for (JBTextSegment *segment in self.segments) {
    [segment postponeBy:late];
  }
  _transitionStart += late;
  [self scheduleFinishAt:_endTime + late];
}

- (void)redrawFrom:(JBTextSnapshot *)text bounds:(CGRect)bounds scale:(CGFloat)scale
{
  NSMutableArray<NSValue *> *ranges = [NSMutableArray array];
  for (JBTextSegment *segment in _current) [ranges addObject:[NSValue valueWithRange:segment.range]];
  NSDictionary<NSValue *, JBTextPiece *> *pieces = [text piecesForRanges:ranges blurScale:_blurScale scale:scale];
  [CATransaction begin];
  [CATransaction setDisableActions:YES];
  _container.frame = bounds;
  CGFloat zoom = 1;
  for (JBTextSegment *segment in _current) {
    JBTextPiece *piece = pieces[[NSValue valueWithRange:segment.range]];
    if (segment.restRect.size.height > 0) zoom = piece.rect.size.height / segment.restRect.size.height;
    [segment show:piece];
    [segment applyAnimation];
  }
  if (std::fabs(zoom - 1) > 0.001) {
    for (JBTextSegment *segment in _leaving) {
      [segment zoomBy:zoom];
      [segment applyAnimation];
    }
  }
  [CATransaction commit];
}

- (void)shiftBy:(CGPoint)offset bounds:(CGRect)bounds
{
  withoutActions(^{
    for (JBTextSegment *segment in self.segments) [segment shiftBy:offset];
    self->_container.frame = bounds;
  });
}

- (void)shiftLeavingBy:(CGPoint)offset
{
  withoutActions(^{
    for (JBTextSegment *segment in self->_leaving) [segment shiftBy:offset];
  });
}

- (void)scheduleFinishAt:(CFTimeInterval)endTime
{
  _endTime = endTime;
  NSUInteger generation = ++_generation;
  CFTimeInterval removal = MAX(endTime, _transitionStart + _minimumDuration);
  CFTimeInterval delay = MAX(0, removal - CACurrentMediaTime()) + 0.02;
  __weak __typeof(self) weakSelf = self;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
    __typeof(self) strongSelf = weakSelf;
    if (strongSelf && strongSelf->_generation == generation && strongSelf->_container) {
      [strongSelf removeAll];
      if (strongSelf->_onFinish) strongSelf->_onFinish();
    }
  });
}

- (void)removeAll
{
  _provisionalStart = 0;
  [_container removeFromSuperlayer];
  _container = nil;
  [_current removeAllObjects];
  [_leaving removeAllObjects];
}

- (void)cancel
{
  _generation++;
  [self removeAll];
}

@end
