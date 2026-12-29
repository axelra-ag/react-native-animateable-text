/*
 * Custom
 */

#import "JBNeighbourGlide.h"

#import "JBTextAnchor.h"
#import "JBTextTransitionTiming.h"

#include <react/renderer/attributedstring/conversions.h>
#import <React/RCTParagraphComponentView.h>

#include <react/renderer/components/JBAnimatedText/ParagraphShadowNode.h>
#include <react/renderer/components/text/ParagraphShadowNode.h>

#include <algorithm>
#include <cmath>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

using namespace facebook::react;

namespace {

struct Registration {
  __weak UIView *text;
  JBTextTransitionAnimator *animator;
  BOOL glides;
  CGFloat wait;
  CGFloat duration;

  CFTimeInterval startTime() const { return animator.transitionStart + wait; }
};

struct Move {
  LayoutMetrics from;
  LayoutMetrics to;
  /// How far a <Text>'s content was from its new place in the box because of the box's width.
  CGFloat contentOffset;
  /// A <Text> with other text or lines than before: the old box doesn't fit them.
  BOOL isNewText;

  CGFloat x() const { return from.frame.origin.x - to.frame.origin.x; }
  CGFloat width() const { return from.frame.size.width - to.frame.size.width; }

  /// A text's width is its own: what its layout pinned (an edge or the centre) is what moved least.
  void pinNewText()
  {
    contentOffset = std::min({CGFloat(0), width() / 2, width()}, [&](CGFloat a, CGFloat b) {
      return std::fabs(x() + a) < std::fabs(x() + b);
    });
  }

  /// The same move seen from outside a parent that moved by `offset` too.
  Move shiftedBy(CGFloat offset) const
  {
    Move move = *this;
    move.from.frame.origin.x += offset;
    if (isNewText) move.pinNewText();
    return move;
  }
};

/// One property of a layer to slide back from `offset`, in step with a text.
struct Slide {
  CALayer *layer;
  NSString *keyPath;
  CGFloat offset;
  Registration with;
  CFTimeInterval start;
  NSString *key;
};

NSString *const kKeyPrefix = @"JBNeighbourGlide.";

std::vector<Registration> registrations;
std::vector<Slide> slides;
NSUInteger slideCount = 0;

/// Like RN draws it (RCTResolveTextAlignment): `left` is the leading side and `right` the trailing
/// one, so both are mirrored in RTL.
CGFloat contentAnchorOf(const ShadowView &view)
{
  auto props = std::static_pointer_cast<const BaseParagraphProps>(view.props);
  // By name: `end` is new in RN 0.88 (0.86 doesn't have it).
  std::string alignment = toString(props->textAttributes.alignment.value_or(TextAlignment::Natural));
  if (alignment == "center") return 0.5;
  BOOL isTrailing = alignment == "right" || alignment == "end";
  BOOL isRTL = view.layoutMetrics.layoutDirection == LayoutDirection::RightToLeft;
  return isTrailing == isRTL ? 0 : 1;
}

bool isText(const ShadowView &view)
{
  return view.componentHandle == ParagraphShadowNode::Handle() || view.componentHandle == CParagraphShadowNode::Handle();
}

std::string stringOf(const ShadowView &view)
{
  auto state = std::static_pointer_cast<const ConcreteState<ParagraphState>>(view.state);
  return state ? state->getData().attributedString.getString() : "";
}

/// Where a view was before, or is after, a transaction.
struct Place {
  Tag parent = 0;
  const ShadowView *view = nullptr;
};
using Places = std::unordered_map<Tag, Place>;

/// RN gives views another parent when one in between appears or goes away (view flattening), e.g.
/// with its opacity. This is where `oldParent` was in `newParent` before the transaction; false if
/// they have nothing in common. A parent that is new counts as if it was already in its place.
bool getOldParentOrigin(
    Tag oldParent, Tag newParent, const Places &before, const Places &after, facebook::react::Point &origin)
{
  std::unordered_map<Tag, facebook::react::Point> originIn;
  facebook::react::Point offset{};
  for (Tag tag = oldParent; originIn.try_emplace(tag, offset).second;) {
    auto place = before.find(tag);
    if (place == before.end()) break;
    offset += place->second.view->layoutMetrics.frame.origin;
    tag = place->second.parent;
  }
  offset = {};
  Tag tag = newParent;
  for (size_t i = 0; i <= before.size() + after.size(); i++) {
    if (auto common = originIn.find(tag); common != originIn.end()) {
      origin = {common->second.x - offset.x, common->second.y - offset.y};
      return true;
    }
    auto place = before.find(tag);
    if (place == before.end() && (place = after.find(tag)) == after.end()) break;
    offset += place->second.view->layoutMetrics.frame.origin;
    tag = place->second.parent;
  }
  return false;
}

/// `oldParentOrigin`: where the old parent was in the new one (zero: the same parent).
Move moveBetween(const ShadowView &from, const ShadowView &to, facebook::react::Point oldParentOrigin)
{
  Move move{from.layoutMetrics, to.layoutMetrics, 0, NO};
  move.from.frame.origin += oldParentOrigin;
  if (!isText(to)) return move;
  move.isNewText = from.layoutMetrics.frame.size.height != to.layoutMetrics.frame.size.height ||
      (from.state != to.state && stringOf(from) != stringOf(to));
  if (move.isNewText) {
    move.pinNewText();
  } else {
    move.contentOffset = move.width() * contentAnchorOf(to);
  }
  return move;
}

/// Also has views that are new or got another parent and didn't move in it: what they're in may have.
std::unordered_map<Tag, Move> movesIn(const MountingTransaction &transaction)
{
  Places before, after;
  for (const auto &mutation : transaction.getMutations()) {
    if (mutation.type != ShadowViewMutation::Update) continue;
    before.try_emplace(mutation.oldChildShadowView.tag, Place{mutation.parentTag, &mutation.oldChildShadowView});
    after.try_emplace(mutation.newChildShadowView.tag, Place{mutation.parentTag, &mutation.newChildShadowView});
  }
  // A view that gets another parent has an update too: only that has its old frame, and only these
  // have the right parents.
  for (const auto &mutation : transaction.getMutations()) {
    if (mutation.type == ShadowViewMutation::Remove) {
      auto [place, _] = before.try_emplace(mutation.oldChildShadowView.tag, Place{0, &mutation.oldChildShadowView});
      place->second.parent = mutation.parentTag;
    } else if (mutation.type == ShadowViewMutation::Insert) {
      after.insert_or_assign(mutation.newChildShadowView.tag, Place{mutation.parentTag, &mutation.newChildShadowView});
    }
  }
  std::unordered_map<Tag, Move> moves;
  for (const auto &[tag, place] : after) {
    auto oldPlace = before.find(tag);
    if (oldPlace == before.end()) {
      moves.try_emplace(tag);
      continue;
    }
    BOOL hasSameParent = oldPlace->second.parent == place.parent;
    facebook::react::Point oldParentOrigin{};
    if (!hasSameParent &&
        !getOldParentOrigin(oldPlace->second.parent, place.parent, before, after, oldParentOrigin)) {
      continue;
    }
    Move move = moveBetween(*oldPlace->second.view, *place.view, oldParentOrigin);
    if (hasSameParent && std::fabs(move.x()) < 0.01 && move.width() == 0) continue;
    moves.try_emplace(tag, move);
  }
  return moves;
}

/// Takes back the glides of `keyPath` that haven't started: a newer change replaced the one they
/// waited for. Returns their offset, which the newer glide covers too.
CGFloat takePending(CALayer *layer, NSString *keyPath)
{
  CFTimeInterval now = [layer convertTime:CACurrentMediaTime() fromLayer:nil];
  CGFloat offset = 0;
  for (NSString *key in layer.animationKeys) {
    if (![key hasPrefix:kKeyPrefix]) continue;
    CASpringAnimation *animation = (CASpringAnimation *)[layer animationForKey:key];
    if (![animation.keyPath isEqualToString:keyPath] || animation.beginTime <= now) continue;
    offset += [animation.fromValue doubleValue];
    [layer removeAnimationForKey:key];
  }
  return offset;
}

/// Additive, so a glide that starts during another one carries on smoothly from it.
void run(const Slide &slide)
{
  CGFloat omega = jbtext::omegaFor(slide.with.duration);
  CASpringAnimation *animation = [CASpringAnimation animationWithKeyPath:slide.keyPath];
  animation.additive = YES;
  animation.fromValue = @(slide.offset);
  animation.toValue = @0;
  // Critically damped: the same curve as jbtext::springProgress.
  animation.mass = 1;
  animation.stiffness = omega * omega;
  animation.damping = 2 * omega;
  animation.duration = jbtext::totalTimeFor(slide.with.duration);
  animation.beginTime = [slide.layer convertTime:slide.start fromLayer:nil];
  animation.fillMode = kCAFillModeBackwards;
  animation.preferredFrameRateRange = CAFrameRateRangeMake(80, 120, 120);
  [slide.layer addAnimation:animation forKey:slide.key];
}

/// The layers RN draws a view's box with when the view's own layer can't (e.g. a border with a
/// background): as wide as the view, and not a subview's.
NSArray<CALayer *> *boxLayersIn(CALayer *layer)
{
  NSMutableArray<CALayer *> *layers = [NSMutableArray array];
  for (CALayer *sublayer in layer.sublayers) {
    if ([(id)sublayer.delegate isKindOfClass:UIView.class]) continue;
    if (std::fabs(sublayer.bounds.size.width - layer.bounds.size.width) < 0.5) [layers addObject:sublayer];
  }
  return layers;
}

void removeGlides(CALayer *layer)
{
  for (NSString *key in layer.animationKeys) {
    if ([key hasPrefix:kKeyPrefix]) [layer removeAnimationForKey:key];
  }
}

/// The box layers move with the view's bounds. They copy its glides each time, because RN removes a
/// box layer's animations whenever it redraws it (every change that resizes the view).
void copyGlidesToBox(CALayer *layer)
{
  for (CALayer *boxLayer in boxLayersIn(layer)) {
    removeGlides(boxLayer);
    for (NSString *key in layer.animationKeys) {
      if (![key hasPrefix:kKeyPrefix]) continue;
      CASpringAnimation *animation = [[layer animationForKey:key] copy];
      if ([animation.keyPath isEqualToString:@"position.x"]) continue;
      CGFloat offset = [animation.fromValue doubleValue];
      if ([animation.keyPath isEqualToString:@"bounds.size.width"]) {
        [boxLayer addAnimation:animation forKey:[key stringByAppendingString:@".width"]];
        offset /= 2;
      }
      animation.keyPath = @"position.x";
      animation.fromValue = @(offset);
      [boxLayer addAnimation:animation forKey:key];
    }
  }
}

void stopGlides(UIView *view)
{
  removeGlides(view.layer);
  copyGlidesToBox(view.layer);
  for (UIView *subview in view.subviews) stopGlides(subview);
}

class Glide {
 public:
  Glide(const std::unordered_map<Tag, Move> &moves, const std::unordered_set<const void *> &ancestors)
      : moves_(moves), ancestors_(ancestors)
  {
  }

  /// Claims everything the text's resize may have moved: siblings at each level, up to the first
  /// ancestor that kept its frame (nothing outside it can have moved) or a scroll view.
  void claimAround(const Registration &registration)
  {
    UIView *text = registration.text;
    UIView *view = text;
    for (UIView *parent = view.superview; parent; view = parent, parent = parent.superview) {
      CGRect rect = [text convertRect:text.bounds toView:parent];
      CGFloat parentOffset = offsetOf(parent);
      for (UIView *sibling in parent.subviews) {
        // A view around another animated text: that text places its own glyphs.
        if (sibling == view || ancestors_.count((__bridge const void *)sibling)) continue;
        const Move *ownMove = moveOf(sibling);
        if (!ownMove && (parentOffset == 0 || sibling.tag == 0)) continue;
        Move move = (ownMove ? *ownMove : Move{}).shiftedBy(parentOffset);
        CGRect frame = sibling.frame;
        BOOL isInRow = CGRectGetMinY(frame) < CGRectGetMaxY(rect) && CGRectGetMinY(rect) < CGRectGetMaxY(frame);
        // RN lifts the children of a plain box next to it: then the box is around the text.
        BOOL isAround = CGRectGetMinX(frame) <= CGRectGetMinX(rect) && CGRectGetMaxX(frame) >= CGRectGetMaxX(rect);
        CGFloat distance = isAround
            ? distanceToMovingEdge(frame, move, rect)
            : MAX(CGRectGetMinX(frame) - CGRectGetMaxX(rect), CGRectGetMinX(rect) - CGRectGetMaxX(frame));
        BOOL isAfter = CGRectGetMidX(frame) > CGRectGetMidX(rect);
        BOOL closesIn = isAround ? move.width() > 0 : (isAfter ? move.x() > 0 : move.x() + move.width() < 0);
        claim(sibling, {&registration, move, NO, isInRow, distance, closesIn});
      }
      if ([parent isKindOfClass:UIScrollView.class]) return;
      // Views without a tag (RN's inner containers) have no frame of their own in the mutations.
      if (parent.tag == 0) continue;
      if (!moveOf(parent)) return;
      Move move = moveOf(parent)->shiftedBy(offsetOf(parent.superview));
      claim(parent, {&registration, move, YES, YES, distanceToMovingEdge(parent.bounds, move, rect), move.width() > 0});
    }
  }

  void start()
  {
    for (const auto &[key, claim] : claims_) {
      if (!claim.by->glides) continue;
      UIView *view = (__bridge UIView *)key;
      // E.g. a row further down the list, next to a text that swapped at once.
      if (!isOnScreen(view, claim.move)) {
        stopGlides(view);
        continue;
      }
      with_ = *claim.by;
      if (claim.closesIn) with_.wait += with_.animator.lastStaggerSpread;
      if (claim.isAncestor) {
        // Counter-moving the bounds' origin keeps its content where the final layout puts it.
        if (drawsBox(view)) resizeBox(view.layer, claim.move, claim.move.x());
      } else {
        slide(view, claim.move);
      }
    }
  }

 private:
  struct Claim {
    const Registration *by;
    /// On screen: with the moves of the ancestors, whose content stays where the final layout puts it.
    Move move;
    BOOL isAncestor;
    BOOL isInRow;
    CGFloat distance;
    /// Takes room the text gives up, so it waits until the text's last glyph leaves.
    BOOL closesIn;

    /// Follows a text in its own row, one that glides, and the nearest of those.
    bool operator<(const Claim &other) const
    {
      if (isInRow != other.isInRow) return isInRow;
      if (by->glides != other.by->glides) return by->glides;
      return distance < other.distance;
    }
  };

  const std::unordered_map<Tag, Move> &moves_;
  const std::unordered_set<const void *> &ancestors_;
  std::unordered_map<const void *, Claim> claims_;
  Registration with_;

  const Move *moveOf(UIView *view) const
  {
    auto it = moves_.find((Tag)view.tag);
    return view.tag != 0 && it != moves_.end() ? &it->second : nullptr;
  }

  /// How far `view` moved on screen (in its scroll view), like a text's own move. E.g. a box pinned at
  /// its right edge: resizing moves its left edge, which its children's frames are measured from.
  CGFloat offsetOf(UIView *view) const
  {
    CGFloat offset = 0;
    for (; view && ![view isKindOfClass:UIScrollView.class]; view = view.superview) {
      if (const Move *move = moveOf(view)) offset += move->x();
    }
    return std::fabs(offset) < 0.01 ? 0 : offset;
  }

  static CGFloat distanceToMovingEdge(CGRect box, const Move &move, CGRect text)
  {
    return std::fabs(move.x()) > 0.01 ? CGRectGetMinX(text) - CGRectGetMinX(box)
                                      : CGRectGetMaxX(box) - CGRectGetMaxX(text);
  }

  /// Before or after the move.
  static bool isOnScreen(UIView *view, const Move &move)
  {
    CGRect old = CGRectOffset(view.bounds, move.x(), move.from.frame.origin.y - move.to.frame.origin.y);
    return [JBTextAnchor isRect:CGRectUnion(view.bounds, old) onScreenInView:view];
  }

  void claim(UIView *view, const Claim &claim)
  {
    auto [it, isNew] = claims_.try_emplace((__bridge const void *)view, claim);
    if (!isNew && claim < it->second) it->second = claim;
  }

  void slide(UIView *view, const Move &move)
  {
    if (drawsBox(view) && !move.isNewText) {
      resizeBox(view.layer, move, -move.contentOffset);
    } else {
      add(view.layer, @"position.x", move.x() + move.contentOffset);
    }
    if (move.width() == 0) return;
    for (UIView *subview in view.subviews) {
      if (const Move *subviewMove = moveOf(subview)) slide(subview, *subviewMove);
    }
  }

  void resizeBox(CALayer *layer, const Move &move, CGFloat originOffset)
  {
    add(layer, @"position.x", move.x() + move.width() / 2);
    add(layer, @"bounds.size.width", move.width());
    add(layer, @"bounds.origin.x", originOffset);
    copyGlidesToBox(layer);
  }

  static bool drawsBox(UIView *view)
  {
    CALayer *layer = view.layer;
    // RN clips every <Text> to its box; resizing one without a background would only cut its glyphs.
    BOOL clips = layer.masksToBounds && ![view isKindOfClass:RCTParagraphComponentView.class];
    return clips || layer.borderWidth > 0 ||
        (layer.backgroundColor && CGColorGetAlpha(layer.backgroundColor) > 0) || boxLayersIn(layer).count > 0;
  }

  void add(CALayer *layer, NSString *keyPath, CGFloat offset) const
  {
    if (std::fabs(offset) < 0.01) return;
    // Runs at once: Core Animation may commit before `commit` is called (Reanimated's updates).
    Slide slide{layer, keyPath, offset + takePending(layer, keyPath), with_, with_.startTime(),
                [NSString stringWithFormat:@"%@%lu", kKeyPrefix, (unsigned long)++slideCount]};
    run(slide);
    slides.push_back(slide);
  }
};

} // namespace

@implementation JBNeighbourGlide

+ (void)registerText:(UIView *)text
            animator:(JBTextTransitionAnimator *)animator
              glides:(BOOL)glides
                wait:(CGFloat)wait
            duration:(CGFloat)duration
{
  registrations.push_back({text, animator, glides, wait, duration});
}

+ (void)commit
{
  if (slides.empty()) return;
  for (Slide &slide : slides) {
    CFTimeInterval start = slide.with.startTime();
    // Gone: a newer glide took it over.
    if (start == slide.start || ![slide.layer animationForKey:slide.key]) continue;
    slide.start = start;
    run(slide);
    copyGlidesToBox(slide.layer);
  }
  slides.clear();
}

+ (void)didMount:(const MountingTransaction &)transaction
{
  if (registrations.empty()) return;
  std::vector<Registration> current = std::move(registrations);
  registrations.clear();
  if (std::none_of(current.begin(), current.end(), [](const auto &r) { return r.glides; })) return;

  auto moves = movesIn(transaction);
  if (moves.empty()) return;
  std::unordered_set<const void *> ancestors;
  for (const auto &registration : current) {
    for (UIView *view = registration.text; view; view = view.superview) {
      if (!ancestors.insert((__bridge const void *)view).second) break;
    }
  }
  Glide glide(moves, ancestors);
  for (const auto &registration : current) glide.claimAround(registration);
  glide.start();
}

@end
