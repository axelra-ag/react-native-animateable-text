// Runs fixtures/text-change-decisions.tsv against ios/JBTextTransitionPlan.mm on macOS.
// Usage: scripts/test-transition-plan.sh

#import <Foundation/Foundation.h>
#import "JBTextTransitionPlan.h"

static NSString *nameOfDecision(JBTextChangeDecision decision)
{
  switch (decision) {
    case JBTextChangeDecisionInstant:
      return @"instant";
    case JBTextChangeDecisionStart:
      return @"start";
    case JBTextChangeDecisionHold:
      return @"hold";
    case JBTextChangeDecisionJoin:
      return @"join";
    case JBTextChangeDecisionLand:
      return @"land";
  }
  return @"?";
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
      NSString *keyColumn = columns[1];
      NSString *key = [keyColumn isEqualToString:@"-"] ? nil : [keyColumn isEqualToString:@"changed"] ? @"b" : @"a";
      NSString *keyAtLastChange = [keyColumn isEqualToString:@"first"] ? nil : @"a";
      BOOL animates = [JBTextTransitionPlan changeAnimatesWithMode:[JBTextTransitionPlan modeFromString:columns[0]]
                                                               key:key
                                                   keyAtLastChange:keyAtLastChange];
      NSString *state = columns[2];
      JBTextChangeDecision decision =
          [JBTextTransitionPlan decisionForChangeThatAnimates:animates
                                                    isRunning:![state isEqualToString:@"rest"]
                                             isWaitingToStart:[state isEqualToString:@"delay"]
                                                hasHeldChange:[state isEqualToString:@"held"]
                                                    isTooSoon:[state isEqualToString:@"soon"] ||
                                                    [state isEqualToString:@"held"]];
      NSString *actual = nameOfDecision(decision);
      total++;
      if (![actual isEqualToString:columns[3]]) {
        failures++;
        printf("FAIL  %s\n  expected: %s\n  actual:   %s\n", line.UTF8String, columns[3].UTF8String, actual.UTF8String);
      }
    }
    printf("iOS text change decisions: %d/%d fixtures passed\n", total - failures, total);
    return failures == 0 ? 0 : 1;
  }
}
