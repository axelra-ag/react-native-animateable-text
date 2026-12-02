/*
 * Custom
 *
 * Pure Foundation (no React Native) so it can be unit-tested on macOS:
 * scripts/test-transition-plan.sh. Android mirrors this in TextTransitionPlan.kt;
 * both must pass fixtures/text-transitions.tsv.
 */

#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, JBTextTransitionMode) {
  JBTextTransitionModeNone = 0,
  JBTextTransitionModeNumeric,
  JBTextTransitionModeBlur,
  JBTextTransitionModeFade,
  /// Numeric's segmentation and slots with its own look (short rise, no shrink, staggered).
  /// Which segments are replaced on a change is its scope (default: all of them).
  JBTextTransitionModeRoll,
};

/// What animates as one piece.
typedef NS_ENUM(NSInteger, JBTextTransitionUnit) {
  /// Graphemes; joining scripts (Arabic) grouped into words.
  JBTextTransitionUnitAuto = 0,
  /// Whitespace-separated words, every script.
  JBTextTransitionUnitWord,
  /// The entire text.
  JBTextTransitionUnitWhole,
};

/// Roll only: which segments are replaced on a change.
typedef NS_ENUM(NSInteger, JBTextTransitionScope) {
  /// Every segment, unchanged ones too.
  JBTextTransitionScopeAll = 0,
  /// The number: everything but a shared non-digit prefix and suffix (labels like "SAR ").
  JBTextTransitionScopeNumbers,
  /// Only segments that changed (what numeric does).
  JBTextTransitionScopeChanged,
};

typedef NS_ENUM(NSInteger, JBTextSegmentChange) {
  JBTextSegmentChangeKept = 0,
  JBTextSegmentChangeRemoved,
  JBTextSegmentChangeInserted,
};

/// What a text change does. Decided by the views (iOS `textMayHaveChanged`, Android
/// `prepareForTextChange` + `onDraw`); pure so both platforms share
/// fixtures/text-change-decisions.tsv (Android: `TextChangeDecision`).
typedef NS_ENUM(NSInteger, JBTextChangeDecision) {
  /// Nothing is running and the change doesn't animate: RN's text swaps at once.
  JBTextChangeDecisionInstant = 0,
  /// Runs contentTransition with its own clock (stagger wave, delay); retargets a running one.
  JBTextChangeDecisionStart,
  /// Roll throttle: the segments keep showing the old text until the running transition has
  /// landed, then one transition (the held change's, which is allowed) runs to the latest text.
  JBTextChangeDecisionHold,
  /// The running transition is still in its delay: re-aim it at the new text, keep its start.
  JBTextChangeDecisionJoin,
  /// The change may not animate (transitionKey unchanged, or contentTransition 'none') but a
  /// transition is running: re-aim it at the new text and keep its end. Never starts anything.
  JBTextChangeDecisionLand,
};

/// What RN's own layout did to one text (old or new) of a change. Read from RN's layout by the
/// views, never computed here. A text that isn't there (the reveal's old text) is
/// JBTextLayoutSummaryEmpty.
typedef struct {
  /// Lines on screen.
  NSUInteger lineCount;
  /// Truncated by numberOfLines (ellipsis, or lines clipped with ellipsizeMode 'clip').
  BOOL truncated;
  /// adjustsFontSizeToFit: font size RN used / font size requested. 1: not scaled.
  CGFloat scale;
} JBTextLayoutSummary;

extern const JBTextLayoutSummary JBTextLayoutSummaryEmpty;

@interface JBTextTransitionOp : NSObject
@property (nonatomic, readonly) JBTextSegmentChange change;
/// Range in the old text (Kept, Removed); {NSNotFound, 0} otherwise.
@property (nonatomic, readonly) NSRange oldRange;
/// Range in the new text (Kept, Inserted); {NSNotFound, 0} otherwise.
@property (nonatomic, readonly) NSRange newRange;
/// Position of a Removed/Inserted op in logical order, counted from the first changed
/// position (unchanged positions in between count too). A Removed and the Inserted that
/// replaces it share a position. 0 for Kept. Its start is delayed by index × stagger.
@property (nonatomic, readonly) NSInteger staggerIndex;
@end

@interface JBTextTransitionPlan : NSObject
@property (nonatomic, readonly) NSArray<JBTextTransitionOp *> *ops;
/// 1: content moves up (counting up), -1: moves down.
@property (nonatomic, readonly) NSInteger direction;

/// Largest staggerIndex in `ops`.
@property (nonatomic, readonly) NSInteger maxStaggerIndex;

+ (JBTextTransitionMode)modeFromString:(NSString *)value;
/// Roll shares numeric's segmentation, slots and fallbacks.
+ (BOOL)isNumericMode:(JBTextTransitionMode)mode;
+ (JBTextTransitionUnit)unitFromString:(NSString *)value;
+ (JBTextTransitionScope)scopeFromString:(NSString *)value;

+ (instancetype)planFromText:(NSString *)oldText
                      toText:(NSString *)newText
                        mode:(JBTextTransitionMode)mode
                   direction:(NSString *)direction
                        unit:(JBTextTransitionUnit)unit
                       scope:(JBTextTransitionScope)scope;

/// Reveal: every segment of `text` arrives (there is no old text), in logical order, so its
/// stagger index counts from the first segment. Same segmentation as `planFromText:` with
/// `mode` and `unit`. `direction` is "up" or "down" (anything else: up).
+ (instancetype)revealPlanForText:(NSString *)text
                             mode:(JBTextTransitionMode)mode
                        direction:(NSString *)direction
                             unit:(JBTextTransitionUnit)unit;

/// Whole-text cross-fade: one Removed op for all of the old text, one Inserted for the new.
+ (instancetype)wholeTextPlanFromText:(NSString *)oldText toText:(NSString *)newText;

/// Whether a text change may animate: contentTransition isn't 'none' and, with a transitionKey
/// (nil: none), the key differs from the key at the previous text change.
+ (BOOL)changeAnimatesWithMode:(JBTextTransitionMode)mode
                           key:(nullable NSString *)key
               keyAtLastChange:(nullable NSString *)keyAtLastChange;

/// What a text change does. `isRunning`: a transition (a change or the reveal) is on screen;
/// `isWaitingToStart`: it is still in its delay; `hasHeldChange`: a change is held back by the
/// roll throttle; `isTooSoon`: the running transition started less than its minimum interval ago.
+ (JBTextChangeDecision)decisionForChangeThatAnimates:(BOOL)animates
                                            isRunning:(BOOL)isRunning
                                     isWaitingToStart:(BOOL)isWaitingToStart
                                        hasHeldChange:(BOOL)hasHeldChange
                                            isTooSoon:(BOOL)isTooSoon;
/// Fixture name: instant, start, hold, join or land.
+ (NSString *)nameOfDecision:(JBTextChangeDecision)decision;

/// Whether a change (or, with `isReveal`, the reveal) cross-fades the whole text instead of
/// animating per segment: truncation in the old or the new text; with `adjustsFontSizeToFit`,
/// either text drawn at a scale other than 1; numeric/roll (unit not 'whole') with either text
/// over more than one line (changes only: multi-line text reveals per segment). Otherwise per
/// segment, also with numberOfLines / adjustsFontSizeToFit set. Fixtures:
/// fixtures/text-fallbacks.tsv (Android: `TextTransitionFallback.wholeText`).
+ (BOOL)needsWholeTextForMode:(JBTextTransitionMode)mode
                         unit:(JBTextTransitionUnit)unit
                     isReveal:(BOOL)isReveal
         adjustsFontSizeToFit:(BOOL)adjustsFontSizeToFit
                    oldLayout:(JBTextLayoutSummary)oldLayout
                    newLayout:(JBTextLayoutSummary)newLayout;

/// Fixture format: "=kept -removed +inserted", spaces inside segments as "␠".
- (NSString *)fixtureDescriptionWithOldText:(NSString *)oldText newText:(NSString *)newText;
/// Fixture format: staggerIndex of every Removed/Inserted op in order, "∅" when there is none.
- (NSString *)staggerFixtureDescription;
@end

NS_ASSUME_NONNULL_END
