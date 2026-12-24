/*
 * Custom
 */

#import <UIKit/UIKit.h>

#import "JBTextTransitionAnimator.h"

#include <react/renderer/mounting/MountingTransaction.h>

NS_ASSUME_NONNULL_BEGIN

/// When a text change resizes the text, RN moves everything around it at once. This slides those
/// neighbours from their old place to the new one with the text's own spring (`neighbours: 'glide'`).
/// Layout is final from the first frame; only Core Animation runs per frame.
///
/// Main thread only. Texts register during a mount transaction; `didMount:` works out the glides.
@interface JBNeighbourGlide : NSObject

/// `text` started, re-aimed or held a transition in the current transaction: `animator` moves its
/// glyphs. With `glides`, its neighbours follow `wait` after the animator's start, over `duration`
/// (seconds).
+ (void)registerText:(UIView *)text
            animator:(JBTextTransitionAnimator *)animator
              glides:(BOOL)glides
                wait:(CGFloat)wait
            duration:(CGFloat)duration;

+ (void)didMount:(const facebook::react::MountingTransaction &)transaction;

/// Right before the commit, once the animators have their final start (JBTextAnchor's observer).
+ (void)commit;

@end

NS_ASSUME_NONNULL_END
