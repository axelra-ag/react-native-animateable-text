import * as React from 'react';
import { Text, View } from 'react-native';
import AnimateableText, { type ContentTransition, type Reveal } from 'react-native-animateable-text';
import { useAnimatedProps, useFrameCallback, useSharedValue } from 'react-native-reanimated';
import { Button } from '../ui/Button';
import { DemoCard } from '../ui/DemoCard';
import { colors } from '../ui/theme';
import { formatAmount } from './formatUtils';
import { useFont } from './settings';

// Malaa's shared money config.
const MONEY: ContentTransition = { type: 'roll', stagger: 40, duration: 300 };
const MONEY_REVEAL: Reveal = { type: 'roll', stagger: 40, duration: 300 };
const MASK = '*****';
const BASE_AMOUNT = 1234.55;
const BURST_MS = 2000;
// Remount, then start the burst once the new nodes have mounted.
const BURST_AFTER_REMOUNT_MS = 50;

const AUTORUN_STEPS = [
  { step: 'hide', ms: 1200 },
  { step: 'show + burst', ms: 3200 },
  { step: 'reveal + burst', ms: 3200 },
] as const;
type Step = (typeof AUTORUN_STEPS)[number]['step'];

/** Every frame of a burst: a chart-like value around the base (deterministic, so recordings compare). */
function burstValue(elapsedMs: number) {
  'worklet';
  return BASE_AMOUNT + Math.round(Math.sin(elapsedMs / 90) * 400 + elapsedMs * 0.37) / 100;
}

/**
 * The Malaa chart bug: `transitionKey={isHidden}`, so only hide / show animate. A burst of value
 * changes (every frame for 2 s, like dragging the chart) that starts while the show roll (or the
 * reveal) is still playing must not keep it rolling: the roll lands when it would have anyway,
 * then every change swaps instantly.
 */
export function KeyBurstDemo({ autorun = false }: { autorun?: boolean }) {
  const [mountEpoch, setMountEpoch] = React.useState(0);
  const [isHidden, setIsHidden] = React.useState(false);
  const [lastStep, setLastStep] = React.useState<string>('—');
  const hidden = useSharedValue(false);
  const value = useSharedValue(BASE_AMOUNT);
  // -1: idle; 0: requested (starts on the next frame); > 0: when it started (frame timestamp).
  const burstStart = useSharedValue(-1);
  const font = useFont(700);
  const style = [font, { fontSize: 30, color: colors.text, fontVariant: ['tabular-nums' as const] }];

  useFrameCallback((frame) => {
    if (burstStart.value < 0) return;
    if (burstStart.value === 0) burstStart.value = frame.timestamp;
    const elapsed = frame.timestamp - burstStart.value;
    if (elapsed > BURST_MS) {
      burstStart.value = -1;
      return;
    }
    value.value = burstValue(elapsed);
  });

  // A: Malaa's chart number. B: same, no key (every change animates; roll throttles).
  // C: same as A, no burst (control: when the roll would land). D: reveal with contentTransition
  // 'none' (changes during the reveal land it, then swap instantly).
  const keyedProps = useAnimatedProps(() => ({
    text: hidden.value ? MASK : formatAmount(value.value),
    transitionKey: hidden.value,
  }));
  const unkeyedProps = useAnimatedProps(() => ({ text: hidden.value ? MASK : formatAmount(value.value) }));
  const controlProps = useAnimatedProps(() => ({
    text: hidden.value ? MASK : formatAmount(BASE_AMOUNT),
    transitionKey: hidden.value,
  }));

  const startBurst = () => {
    value.value = BASE_AMOUNT;
    burstStart.value = 0;
  };
  const runStep = (step: Step) => {
    setLastStep(step);
    if (step === 'hide') {
      burstStart.value = -1;
      value.value = BASE_AMOUNT;
      hidden.value = true;
      setIsHidden(true);
    } else if (step === 'show + burst') {
      hidden.value = false;
      setIsHidden(false);
      startBurst();
    } else {
      burstStart.value = -1;
      value.value = BASE_AMOUNT;
      hidden.value = false;
      setIsHidden(false);
      setMountEpoch((epoch) => epoch + 1);
      setTimeout(startBurst, BURST_AFTER_REMOUNT_MS);
    }
  };
  const runStepRef = React.useRef(runStep);
  runStepRef.current = runStep;
  React.useEffect(() => {
    if (!autorun) return;
    let index = 0;
    let timer: ReturnType<typeof setTimeout>;
    const next = () => {
      const { step, ms } = AUTORUN_STEPS[index % AUTORUN_STEPS.length]!;
      runStepRef.current(step);
      index += 1;
      timer = setTimeout(next, ms);
    };
    timer = setTimeout(next, 800);
    return () => clearTimeout(timer);
  }, [autorun]);

  return (
    <DemoCard
      title="transitionKey: burst during a roll"
      description="contentTransition { type: 'roll', stagger: 40, duration: 300 }. Show (key change) or a remount (reveal), then the value changes every frame for 2 s. A (transitionKey={isHidden}) must roll once and land when C (same, no burst) lands, then swap instantly. B (no key) rolls and throttles. D (reveal, contentTransition 'none') lands the reveal, then swaps instantly."
    >
      <View key={`burst-${mountEpoch}`} style={{ gap: 6 }}>
        <Label>A · transitionKey={'{isHidden}'} + burst</Label>
        <AnimateableText style={style} animatedProps={keyedProps} contentTransition={MONEY} reveal={MONEY_REVEAL} />
        <Label>C · transitionKey={'{isHidden}'}, no burst (control)</Label>
        <AnimateableText style={style} animatedProps={controlProps} contentTransition={MONEY} reveal={MONEY_REVEAL} />
        <Label>B · no key + burst</Label>
        <AnimateableText style={style} animatedProps={unkeyedProps} contentTransition={MONEY} reveal={MONEY_REVEAL} />
        <Label>D · contentTransition none, reveal + burst</Label>
        <AnimateableText style={style} animatedProps={unkeyedProps} contentTransition="none" reveal={MONEY_REVEAL} />
      </View>
      <View style={{ flexDirection: 'row', flexWrap: 'wrap', gap: 8 }}>
        <Button
          title={isHidden ? 'Show + burst' : 'Hide'}
          onPress={() => runStep(isHidden ? 'show + burst' : 'hide')}
        />
        <Button title="Reveal + burst" isSecondary onPress={() => runStep('reveal + burst')} />
        <Button title="Burst only" isSecondary onPress={startBurst} />
      </View>
      <Text style={{ fontSize: 12, color: colors.muted }}>Last step: {lastStep}</Text>
    </DemoCard>
  );
}

function Label({ children }: { children: React.ReactNode }) {
  return <Text style={{ fontSize: 12, color: colors.muted }}>{children}</Text>;
}
