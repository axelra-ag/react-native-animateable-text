/*
 * Custom
 */

#import "JBTextSnapshot.h"

#import <Accelerate/Accelerate.h>

#include <cmath>
#include <vector>

#import <React/RCTConversions.h>
#import <react/renderer/textlayoutmanager/RCTTextLayoutManager.h>
#import <react/renderer/textlayoutmanager/TextLayoutManager.h>
#import <react/utils/ManagedObjectWrapper.h>

using namespace facebook::react;

// RN-internal RCTTextLayoutManager methods. They build the exact NSTextStorage RN draws with, so
// segments match <Text> pixel for pixel. Checked with respondsToSelector:.
@interface RCTTextLayoutManager (JBTextTransitions)
- (NSAttributedString *)_nsAttributedStringFromAttributedString:(AttributedString)attributedString;
- (NSTextStorage *)_textStorageAndLayoutManagerWithAttributesString:(NSAttributedString *)attributedString
                                                paragraphAttributes:(ParagraphAttributes)paragraphAttributes
                                                               size:(CGSize)size;
- (void)processTruncatedAttributedText:(NSTextStorage *)textStorage
                         textContainer:(NSTextContainer *)textContainer
                         layoutManager:(NSLayoutManager *)layoutManager;
@end

namespace {

const NSUInteger kImageCacheBytes = 12 * 1024 * 1024;
const int kBlurLevels = 4;
const CGFloat kMaxRowWidth = 4096; // pixels

// Whether RN's layout (after processTruncatedAttributedText:) hides part of the text: glyphs past
// the last line numberOfLines allows (ellipsizeMode 'clip', or a later paragraph), an ellipsis in
// a line (tail / head / middle truncation), or a line wider than the container (ellipsizeMode
// 'clip': NSLineBreakByClipping cuts it off at the edge).
BOOL isTruncated(NSLayoutManager *layoutManager, NSTextContainer *textContainer)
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
CGFloat largestFontSize(NSAttributedString *string)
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

CGRect pixelAligned(CGRect rect, CGFloat scale)
{
  CGFloat minX = std::floor(CGRectGetMinX(rect) * scale) / scale;
  CGFloat minY = std::floor(CGRectGetMinY(rect) * scale) / scale;
  CGFloat maxX = std::ceil(CGRectGetMaxX(rect) * scale) / scale;
  CGFloat maxY = std::ceil(CGRectGetMaxY(rect) * scale) / scale;
  return CGRectMake(minX, minY, maxX - minX, maxY - minY);
}

// Increasingly blurred copies of `source`, computed at half size (detail is blurred away anyway)
// with two tent passes, which approximate a Gaussian; the layer scales them back up.
NSArray *blurredCopies(CGImageRef source, CGFloat maxSigma)
{
  size_t width = MAX((size_t)1, CGImageGetWidth(source) / 2), height = MAX((size_t)1, CGImageGetHeight(source) / 2);
  auto createContext = [&] {
    return CGBitmapContextCreate(NULL, width, height, 8, 0, CGImageGetColorSpace(source),
                                 (CGBitmapInfo)kCGImageAlphaPremultipliedFirst | kCGBitmapByteOrder32Little);
  };
  auto bufferOf = [&](CGContextRef context) {
    return vImage_Buffer{CGBitmapContextGetData(context), height, width, CGBitmapContextGetBytesPerRow(context)};
  };
  CGContextRef half = createContext(), scratch = createContext(), blurred = createContext();
  NSMutableArray *images = [NSMutableArray array];
  if (half && scratch && blurred) {
    CGContextSetInterpolationQuality(half, kCGInterpolationLow); // 2:1, so it averages exactly
    CGContextDrawImage(half, CGRectMake(0, 0, width, height), source);
    vImage_Buffer from = bufferOf(half), between = bufferOf(scratch), to = bufferOf(blurred);
    Pixel_8888 clear = {0, 0, 0, 0};
    vImage_Flags flags = kvImageBackgroundColorFill | kvImageDoNotTile; // too small to be worth threads
    uint32_t lastKernel = 0;
    for (int level = 1; level < kBlurLevels; level++) {
      CGFloat sigma = maxSigma * level / (kBlurLevels - 1) / 2;
      uint32_t boxWidth = (uint32_t)std::floor(std::sqrt(3 * sigma * sigma + 1));
      uint32_t kernel = MAX((uint32_t)3, (boxWidth * 2 - 1) | 1);
      if (kernel == lastKernel) {
        // A blur this light doesn't change from level to level (roll).
        [images addObject:images.lastObject];
        continue;
      }
      lastKernel = kernel;
      vImageTentConvolve_ARGB8888(&from, &between, NULL, 0, 0, kernel, kernel, clear, flags);
      vImageTentConvolve_ARGB8888(&between, &to, NULL, 0, 0, kernel, kernel, clear, flags);
      [images addObject:(__bridge_transfer id)CGBitmapContextCreateImage(blurred)];
    }
  }
  for (CGContextRef context : {half, scratch, blurred}) CGContextRelease(context);
  return images;
}

} // namespace

@implementation JBTextPiece
@end

/// The images of one set of ranges and where each range is in them.
@interface JBTextAtlas : NSObject {
 @public
  NSArray *_images;
  std::vector<CGRect> _slots;
}
@end

@implementation JBTextAtlas
@end

@implementation JBTextSnapshot {
  NSTextStorage *_textStorage;
  /// Where the glyphs are drawn, in the coordinate space of the view at the end of the transition.
  CGPoint _textOrigin;
  /// RN truncated the text (numberOfLines: ellipsis, or lines clipped).
  BOOL _truncated;
  /// adjustsFontSizeToFit: font size RN used / font size requested (1: not scaled).
  CGFloat _fontScale;
  /// How the glyphs of `_styleRange` are drawn (text has a single run, so one per snapshot).
  NSString *_style;
  NSRange _styleRange;
}

+ (nullable instancetype)snapshotOfState:(const ParagraphState &)state
                     paragraphAttributes:(const ParagraphAttributes &)paragraphAttributes
                           layoutMetrics:(const LayoutMetrics &)layoutMetrics
                              viewOffset:(CGPoint)viewOffset
{
  auto textLayoutManager = state.layoutManager.lock();
  if (!textLayoutManager) {
    return nil;
  }
  RCTTextLayoutManager *manager =
      (RCTTextLayoutManager *)unwrapManagedObject(textLayoutManager->getNativeTextLayoutManager());
  if (![manager respondsToSelector:@selector(_nsAttributedStringFromAttributedString:)] ||
      ![manager respondsToSelector:@selector(_textStorageAndLayoutManagerWithAttributesString:paragraphAttributes:size:)] ||
      ![manager respondsToSelector:@selector(processTruncatedAttributedText:textContainer:layoutManager:)]) {
    return nil;
  }
  CGRect contentFrame = RCTCGRectFromRect(layoutMetrics.getContentFrame());
  NSAttributedString *attributedString = [manager _nsAttributedStringFromAttributedString:state.attributedString];
  NSTextStorage *textStorage = [manager _textStorageAndLayoutManagerWithAttributesString:attributedString
                                                                     paragraphAttributes:paragraphAttributes
                                                                                    size:contentFrame.size];
  NSLayoutManager *layoutManager = textStorage.layoutManagers.firstObject;
  NSTextContainer *textContainer = layoutManager.textContainers.firstObject;
  [manager processTruncatedAttributedText:textStorage textContainer:textContainer layoutManager:layoutManager];
  [layoutManager ensureLayoutForTextContainer:textContainer];

  JBTextSnapshot *snapshot = [self new];
  snapshot->_textStorage = textStorage;
  snapshot->_truncated = isTruncated(layoutManager, textContainer);
  // RN scales the fonts of the text storage (NSTextStorage+FontScaling); the attributed string
  // keeps the requested ones.
  snapshot->_fontScale = paragraphAttributes.adjustsFontSizeToFit
      ? largestFontSize(textStorage) / MAX(largestFontSize(attributedString), (CGFloat)FLT_EPSILON)
      : 1;
  snapshot->_textOrigin = CGPointMake(contentFrame.origin.x + viewOffset.x, contentFrame.origin.y + viewOffset.y);
  return snapshot;
}

- (NSString *)string
{
  return _textStorage.string;
}

- (NSLayoutManager *)layoutManager
{
  return _textStorage.layoutManagers.firstObject;
}

- (JBTextLayoutSummary)layoutSummary
{
  NSLayoutManager *layoutManager = self.layoutManager;
  NSTextContainer *textContainer = layoutManager.textContainers.firstObject;
  __block NSUInteger lineCount = 0;
  [layoutManager enumerateLineFragmentsForGlyphRange:[layoutManager glyphRangeForTextContainer:textContainer]
                                          usingBlock:^(CGRect, CGRect, NSTextContainer *, NSRange, BOOL *) {
                                            lineCount++;
                                          }];
  return {lineCount, _truncated, _fontScale > 0 ? _fontScale : 1};
}

- (NSRange)glyphRangeFor:(NSRange)characterRange
{
  return [self.layoutManager glyphRangeForCharacterRange:characterRange actualCharacterRange:NULL];
}

- (CGRect)rectForRange:(NSRange)range
{
  NSLayoutManager *layoutManager = self.layoutManager;
  // Not boundingRectForGlyphRange: it adds room for ink, a lot of it in lines with Arabic, so
  // neighbours would overlap.
  __block CGRect rect = CGRectNull;
  [layoutManager enumerateEnclosingRectsForGlyphRange:[self glyphRangeFor:range]
                             withinSelectedGlyphRange:NSMakeRange(NSNotFound, 0)
                                      inTextContainer:layoutManager.textContainers.firstObject
                                           usingBlock:^(CGRect enclosing, BOOL *) {
                                             rect = CGRectUnion(rect, enclosing);
                                           }];
  if (CGRectIsNull(rect)) rect = CGRectZero;
  return CGRectOffset(rect, _textOrigin.x, _textOrigin.y);
}

- (void)moveBy:(CGPoint)offset
{
  _textOrigin = CGPointMake(_textOrigin.x + offset.x, _textOrigin.y + offset.y);
}

- (NSString *)styleAt:(NSUInteger)index
{
  if (_style && NSLocationInRange(index, _styleRange)) return _style;
  NSDictionary<NSAttributedStringKey, id> *attributes = [_textStorage attributesAtIndex:index
                                                                         effectiveRange:&_styleRange];
  UIFont *font = attributes[NSFontAttributeName];
  NSMutableString *style = [NSMutableString stringWithFormat:@"|%@|%lx", font.fontName, (unsigned long)font.hash];
  for (NSAttributedStringKey key in @[
         NSForegroundColorAttributeName,
         NSBackgroundColorAttributeName,
         NSKernAttributeName,
         NSShadowAttributeName,
         NSUnderlineStyleAttributeName,
         NSUnderlineColorAttributeName,
         NSStrikethroughStyleAttributeName,
         NSStrikethroughColorAttributeName
       ]) {
    [style appendFormat:@"|%@", attributes[key]];
  }
  return _style = style;
}

- (NSString *)appearanceForRange:(NSRange)range
{
  return [[self.string substringWithRange:range] stringByAppendingString:[self styleAt:range.location]];
}

- (NSDictionary<NSValue *, JBTextPiece *> *)piecesForRanges:(NSArray<NSValue *> *)ranges
                                                  blurScale:(CGFloat)blurScale
                                                      scale:(CGFloat)scale
{
  NSMutableDictionary<NSValue *, JBTextPiece *> *pieces = [NSMutableDictionary dictionaryWithCapacity:ranges.count];
  if (ranges.count == 0) return pieces;
  // Same glyphs at the same sub-pixel offsets draw identically, in any text. Colours can depend on
  // the theme.
  UITraitCollection *traits = UITraitCollection.currentTraitCollection;
  NSMutableString *key = [NSMutableString stringWithFormat:@"%.1f|%.2f|%ld|%ld", scale, blurScale,
                                                           (long)traits.userInterfaceStyle, (long)traits.accessibilityContrast];
  CGFloat maxBlur = 0;
  for (NSValue *value in ranges) {
    JBTextPiece *piece = [JBTextPiece new];
    piece.range = value.rangeValue;
    piece.rect = [self rectForRange:piece.range];
    piece.appearance = [self appearanceForRange:piece.range];
    CGFloat lineHeight = piece.rect.size.height;
    CGFloat blur = blurScale * MIN(10, MAX(2, lineHeight * 0.15));
    maxBlur = MAX(maxBlur, blur);
    // Room for ink outside the line box (diacritics, italics) and for the blur.
    CGFloat padding = MAX(3 * blur, 0.35 * lineHeight);
    piece.canvas = pixelAligned(CGRectInset(piece.rect, -padding, -padding), scale);
    [key appendFormat:@"|%@|%.0fx%.0f|%.3f,%.3f", piece.appearance, piece.canvas.size.width * scale,
                      piece.canvas.size.height * scale, piece.rect.origin.x - piece.canvas.origin.x,
                      piece.rect.origin.y - piece.canvas.origin.y];
    pieces[value] = piece;
  }

  static NSCache<NSString *, JBTextAtlas *> *cache;
  if (!cache) {
    cache = [NSCache new];
    cache.totalCostLimit = kImageCacheBytes;
  }
  JBTextAtlas *atlas = [cache objectForKey:key];
  if (!atlas) {
    atlas = [self drawPieces:pieces ranges:ranges maxBlur:maxBlur scale:scale];
    NSUInteger bytes = 0;
    for (id image in [NSSet setWithArray:atlas->_images]) {
      bytes += CGImageGetBytesPerRow((__bridge CGImageRef)image) * CGImageGetHeight((__bridge CGImageRef)image);
    }
    [cache setObject:atlas forKey:key cost:bytes];
  }
  [ranges enumerateObjectsUsingBlock:^(NSValue *value, NSUInteger index, BOOL *) {
    pieces[value].images = atlas->_images;
    pieces[value].contentsRect = atlas->_slots[index];
  }];
  return pieces;
}

// One image for all pieces (per blur level): much cheaper to draw, blur and hand to Core Animation
// than one per piece.
- (JBTextAtlas *)drawPieces:(NSDictionary<NSValue *, JBTextPiece *> *)pieces
                     ranges:(NSArray<NSValue *> *)ranges
                    maxBlur:(CGFloat)maxBlur
                      scale:(CGFloat)scale
{
  JBTextAtlas *atlas = [JBTextAtlas new];
  // Rows of slots; even pixel sizes, so half-size copies line up.
  CGFloat unit = 2 / scale, x = 0, y = 0, rowHeight = 0, width = 0;
  for (NSValue *range in ranges) {
    CGSize size = pieces[range].canvas.size;
    if (x > 0 && (x + size.width) * scale > kMaxRowWidth) {
      x = 0;
      y += rowHeight;
      rowHeight = 0;
    }
    atlas->_slots.push_back(CGRectMake(x, y, size.width, size.height));
    x += std::ceil(size.width / unit) * unit;
    rowHeight = MAX(rowHeight, std::ceil(size.height / unit) * unit);
    width = MAX(width, x);
  }
  CGSize size = CGSizeMake(width, y + rowHeight);

  UIGraphicsImageRendererFormat *format = [UIGraphicsImageRendererFormat preferredFormat];
  format.scale = scale;
  format.opaque = NO;
  format.preferredRange = UIGraphicsImageRendererFormatRangeStandard;
  UIGraphicsImageRenderer *renderer = [[UIGraphicsImageRenderer alloc] initWithSize:size format:format];
  UIImage *sharp = [renderer imageWithActions:^(UIGraphicsImageRendererContext *rendererContext) {
    CGContextRef context = rendererContext.CGContext;
    NSUInteger index = 0;
    for (NSValue *value in ranges) {
      CGRect slot = atlas->_slots[index++];
      CGRect canvas = pieces[value].canvas;
      NSRange glyphRange = [self glyphRangeFor:value.rangeValue];
      CGContextSaveGState(context);
      CGContextClipToRect(context, slot);
      CGContextTranslateCTM(context, slot.origin.x - canvas.origin.x, slot.origin.y - canvas.origin.y);
      [self.layoutManager drawBackgroundForGlyphRange:glyphRange atPoint:self->_textOrigin];
      [self.layoutManager drawGlyphsForGlyphRange:glyphRange atPoint:self->_textOrigin];
      CGContextRestoreGState(context);
    }
  }];
  atlas->_images = @[ (__bridge id)sharp.CGImage ];
  if (maxBlur > 0) {
    atlas->_images = [atlas->_images arrayByAddingObjectsFromArray:blurredCopies(sharp.CGImage, maxBlur * scale)];
  }
  for (CGRect &slot : atlas->_slots) {
    slot = CGRectMake(slot.origin.x / size.width, slot.origin.y / size.height, slot.size.width / size.width, slot.size.height / size.height);
  }
  return atlas;
}

@end
