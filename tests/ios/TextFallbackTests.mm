// Runs fixtures/text-fallbacks.tsv against ios/JBTextTransitionPlan.mm on macOS.
// Usage: scripts/test-transition-plan.sh

#import <Foundation/Foundation.h>
#import "JBTextTransitionPlan.h"

// "<lines>[t][@scale]" or "∅" (no text).
static JBTextLayoutSummary LayoutFromFixture(NSString *value)
{
  if ([value isEqualToString:@"∅"]) return JBTextLayoutSummaryEmpty;
  JBTextLayoutSummary layout = JBTextLayoutSummaryEmpty;
  NSArray<NSString *> *parts = [value componentsSeparatedByString:@"@"];
  NSString *lines = parts[0];
  if ([lines hasSuffix:@"t"]) {
    layout.truncated = YES;
    lines = [lines substringToIndex:lines.length - 1];
  }
  layout.lineCount = (NSUInteger)lines.integerValue;
  if (parts.count > 1) layout.scale = parts[1].doubleValue;
  return layout;
}

int main(int argc, const char *argv[])
{
  @autoreleasepool {
    NSString *contents = [NSString stringWithContentsOfFile:[NSString stringWithUTF8String:argv[1]]
                                                   encoding:NSUTF8StringEncoding
                                                      error:nil];
    int failures = 0;
    int total = 0;
    for (NSString *line in [contents componentsSeparatedByString:@"\n"]) {
      if (line.length == 0 || [line hasPrefix:@"#"]) continue;
      NSArray<NSString *> *columns = [line componentsSeparatedByString:@"\t"];
      NSArray<NSString *> *modeParts = [columns[1] componentsSeparatedByString:@":"];
      BOOL whole = [JBTextTransitionPlan
          needsWholeTextForMode:[JBTextTransitionPlan modeFromString:modeParts[0]]
                           unit:[JBTextTransitionPlan unitFromString:modeParts.count > 1 ? modeParts[1] : @"auto"]
                       isReveal:[columns[0] isEqualToString:@"reveal"]
           adjustsFontSizeToFit:[columns[2] isEqualToString:@"1"]
                      oldLayout:LayoutFromFixture(columns[3])
                      newLayout:LayoutFromFixture(columns[4])];
      NSString *actual = whole ? @"whole" : @"segments";
      total++;
      if (![actual isEqualToString:columns[5]]) {
        failures++;
        printf("FAIL  %s\n  expected: %s\n  actual:   %s\n", line.UTF8String, columns[5].UTF8String, actual.UTF8String);
      }
    }
    printf("iOS text fallbacks: %d/%d fixtures passed\n", total - failures, total);
    return failures == 0 ? 0 : 1;
  }
}
