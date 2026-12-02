import * as React from 'react';
import { Text, View } from 'react-native';
import AnimateableText, { type ContentTransition } from 'react-native-animateable-text';
import { useAnimatedProps, useSharedValue } from 'react-native-reanimated';
import { Button } from '../ui/Button';
import { DemoCard } from '../ui/DemoCard';
import { colors } from '../ui/theme';
import { MONEY_TRANSITION, followingDelay } from './TransitionKeyDemo';
import { useFont } from './settings';

const MASK = '*****';
const INTEGER = '1,234';
const DECIMALS = '.89';
/** Toggle period for `autorun=1`. */
const STEP_MS = 1500;

/**
 * Malaa's hide toggle WITHOUT a transitionKey: every change animates. The decimals node goes
 * '' ↔ '.89' (its old or new text is empty, so the view has no width on one side) and must roll
 * in/out as part of the integer's wave: its delay is the integer's positions × the stagger step.
 */
export function EmptyTextDemo({ autorun = false }: { autorun?: boolean }) {
  const [isHidden, setIsHidden] = React.useState(false);
  const hidden = useSharedValue(false);
  const font = useFont(700);
  const style = [font, { fontSize: 30, color: colors.text, fontVariant: ['tabular-nums' as const] }];
  const decimalStyle = [font, { fontSize: 20, color: colors.muted }];
  // Malaa's money config; the decimals start where the integer's wave ends.
  const decimalDelay = followingDelay(Math.max(INTEGER.length, MASK.length));
  const decimalTransition: ContentTransition = { type: 'roll', stagger: 40, duration: 300, delay: decimalDelay };

  const integerProps = useAnimatedProps(() => ({ text: hidden.value ? MASK : INTEGER }));
  const decimalProps = useAnimatedProps(() => ({ text: hidden.value ? '' : DECIMALS }));

  const toggle = React.useCallback(() => {
    // Same React render for the props path; same UI-thread update for the animated path.
    const next = !hidden.value;
    hidden.value = next;
    setIsHidden(next);
  }, [hidden]);
  React.useEffect(() => {
    if (!autorun) return;
    const timer = setInterval(toggle, STEP_MS);
    return () => clearInterval(timer);
  }, [autorun, toggle]);

  return (
    <DemoCard
      title="Empty text: '' ↔ .89 (no transitionKey)"
      description={`Integer + decimals, no transitionKey, so every change rolls. The decimals are '' while hidden; they roll in/out ${decimalDelay} ms after the integer starts (one wave).`}
    >
      <Label>1 · props</Label>
      <View style={{ flexDirection: 'row', alignItems: 'baseline' }}>
        <AnimateableText style={style} text={isHidden ? MASK : INTEGER} contentTransition={MONEY_TRANSITION} />
        <AnimateableText style={decimalStyle} text={isHidden ? '' : DECIMALS} contentTransition={decimalTransition} />
      </View>
      <Label>2 · useAnimatedProps</Label>
      <View style={{ flexDirection: 'row', alignItems: 'baseline' }}>
        <AnimateableText style={style} animatedProps={integerProps} contentTransition={MONEY_TRANSITION} />
        <AnimateableText style={decimalStyle} animatedProps={decimalProps} contentTransition={decimalTransition} />
      </View>
      <Button title={isHidden ? 'Show' : 'Hide'} onPress={toggle} />
    </DemoCard>
  );
}

function Label({ children }: { children: React.ReactNode }) {
  return <Text style={{ fontSize: 12, color: colors.muted }}>{children}</Text>;
}
