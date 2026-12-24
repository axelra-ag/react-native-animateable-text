/*
 * Custom
 */

#import <UIKit/UIKit.h>

#import "JBTextTransitionPlan.h"

#import <react/renderer/attributedstring/ParagraphAttributes.h>
#import <react/renderer/components/text/ParagraphState.h>
#import <react/renderer/core/LayoutMetrics.h>

NS_ASSUME_NONNULL_BEGIN

/// The drawn glyphs of one range of a text.
@interface JBTextPiece : NSObject
@property (nonatomic, assign) NSRange range;
/// Glyph bounds, and the area around them that was drawn (both in view coordinates).
@property (nonatomic, assign) CGRect rect;
@property (nonatomic, assign) CGRect canvas;
@property (nonatomic, copy) NSString *appearance;
/// CGImages shared with other pieces: the sharp one, then increasingly blurred ones. `canvas` is at
/// `contentsRect` in each.
@property (nonatomic, strong) NSArray *images;
@property (nonatomic, assign) CGRect contentsRect;
@end

/// Text laid out exactly as RN draws it: the NSTextStorage RN's RCTTextLayoutManager builds (with
/// its internal methods), so segments drawn from it match <Text> pixel for pixel. Never re-lay out
/// text yourself.
@interface JBTextSnapshot : NSObject

/// nil when RN's internals aren't there. `viewOffset` moves the text (the view's old origin
/// relative to its new one).
+ (nullable instancetype)snapshotOfState:(const facebook::react::ParagraphState &)state
                     paragraphAttributes:(const facebook::react::ParagraphAttributes &)paragraphAttributes
                           layoutMetrics:(const facebook::react::LayoutMetrics &)layoutMetrics
                              viewOffset:(CGPoint)viewOffset;

@property (nonatomic, readonly) NSString *string;
/// Lines, truncation and font scale: input of the whole-text fallback (`needsWholeTextForMode:`).
@property (nonatomic, readonly) JBTextLayoutSummary layoutSummary;

/// Moves the text (the view's old origin relative to its new one).
- (void)moveBy:(CGPoint)offset;
/// Glyph bounds of `range`, in the coordinate space of the view at the end of the transition.
- (CGRect)rectForRange:(NSRange)range;
/// Everything about the glyphs of `range` that changes how they are drawn; equal keys draw alike.
- (NSString *)appearanceForRange:(NSRange)range;
/// The glyphs of `ranges`, drawn together at `scale` (cached by how they look). `blurScale` > 0 adds
/// increasingly blurred images.
- (NSDictionary<NSValue *, JBTextPiece *> *)piecesForRanges:(NSArray<NSValue *> *)ranges
                                                  blurScale:(CGFloat)blurScale
                                                      scale:(CGFloat)scale;
@end

NS_ASSUME_NONNULL_END
