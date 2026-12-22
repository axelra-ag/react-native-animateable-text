import * as React from 'react';
import { ScrollView, Text, View } from 'react-native';
import AnimateableText from 'react-native-animateable-text';
import Animated, { LinearTransition } from 'react-native-reanimated';
import { Button } from '../ui/Button';
import { DemoCard } from '../ui/DemoCard';
import { colors } from '../ui/theme';
import { useFont } from './settings';

// Malaa's pill: the amount (integer + decimals) next to a percentage, anchored to the right.
const INTEGER = '‎₸ 41,735';
const DECIMALS = '.96';
const MASK = '*****';
const PERCENT = '%29.69';
const INTEGER_TRANSITION = { type: 'roll', stagger: 40, duration: 300, delay: 40 } as const;
const DECIMAL_TRANSITION = { type: 'roll', stagger: 40, duration: 300, delay: 0 } as const;

/** Hide/show period for `autorun=1`; the inner ScrollView scrolls during each transition. */
const STEP_MS = 1600;
const SCROLL_AFTER_MS = 60;
const SCROLL_BY = 36;

/**
 * Malaa's pill (RTL, right-anchored): hiding makes it narrower, so its left edge (and the integer
 * node in it) moves right although the integer's frame inside the pill stays the same. The old
 * digits must stay where they are on screen while they wait (delay) and leave, never over
 * `%29.69`. Row 2 is inside a ScrollView that scrolls during the transition: the glyphs scroll with
 * the content. Row 3's pill animates its frame (Reanimated LinearTransition). Row 4 is anchored to
 * the left: `%29.69` and the pill's right edge glide with the roll.
 */
export function PillDemo({ autorun = false }: { autorun?: boolean }) {
  const [isHidden, setIsHidden] = React.useState(false);
  const scrollRef = React.useRef<React.ComponentRef<typeof ScrollView>>(null);
  const scrolledRef = React.useRef(false);

  const toggle = React.useCallback(() => {
    setIsHidden((hidden) => !hidden);
    // Scroll the inner ScrollView while the transition runs (its glyphs move with the content).
    setTimeout(() => {
      scrolledRef.current = !scrolledRef.current;
      scrollRef.current?.scrollTo({ y: scrolledRef.current ? SCROLL_BY : 0, animated: true });
    }, SCROLL_AFTER_MS);
  }, []);
  React.useEffect(() => {
    if (!autorun) return;
    const timer = setInterval(toggle, STEP_MS);
    return () => clearInterval(timer);
  }, [autorun, toggle]);

  return (
    <DemoCard
      title="Pill: an ancestor moves (RTL, right-anchored)"
      description="Hide makes the pill narrower, so the integer node moves right with the pill's left edge while its frame inside the pill doesn't change. The old digits stay put on screen during the 40 ms delay and while they leave (never over %29.69). Row 2 scrolls during the transition (glyphs scroll with the content); row 3's pill animates (LinearTransition)."
    >
      <Label>1 · pill</Label>
      <PillRow isHidden={isHidden} />
      <Label>2 · inside a ScrollView that scrolls during the transition</Label>
      <ScrollView
        ref={scrollRef}
        style={{ height: 72, borderRadius: 8, backgroundColor: colors.border }}
        contentContainerStyle={{ paddingTop: SCROLL_BY / 2 + 4, paddingBottom: 120 }}
        nestedScrollEnabled
      >
        <PillRow isHidden={isHidden} />
      </ScrollView>
      <Label>3 · pill with LinearTransition</Label>
      <PillRow isHidden={isHidden} animatesLayout />
      <Label>4 · left-anchored, neighbours: 'glide' (iOS)</Label>
      <PillRow isHidden={isHidden} glides />
      <Button title={isHidden ? 'Show' : 'Hide'} onPress={toggle} />
    </DemoCard>
  );
}

function PillRow({
  isHidden,
  animatesLayout = false,
  glides = false,
}: {
  isHidden: boolean;
  animatesLayout?: boolean;
  glides?: boolean;
}) {
  const font = useFont(700);
  const integerStyle = [font, { fontSize: 22, color: colors.text, fontVariant: ['tabular-nums' as const] }];
  const decimalStyle = [font, { fontSize: 15, color: colors.muted }];
  const neighbours = glides ? 'glide' : 'jump';
  const pillStyle = {
    // RTL: the column's flex-start is the right edge; row-reverse lays the children out left to right.
    alignSelf: 'flex-start' as const,
    flexDirection: glides ? ('row' as const) : ('row-reverse' as const),
    alignItems: 'baseline' as const,
    paddingHorizontal: 14,
    paddingVertical: 6,
    borderRadius: 999,
    backgroundColor: colors.background,
    borderWidth: 1,
    borderColor: colors.border,
  };
  // The pill's own children, left to right on screen: integer, decimals, percentage.
  const children = (
    <>
      <AnimateableText
        style={integerStyle}
        text={isHidden ? MASK : INTEGER}
        transitionKey={isHidden}
        contentTransition={{ ...INTEGER_TRANSITION, neighbours }}
      />
      <AnimateableText
        style={decimalStyle}
        text={isHidden ? '' : DECIMALS}
        transitionKey={isHidden}
        contentTransition={{ ...DECIMAL_TRANSITION, neighbours }}
        changeKey={isHidden}
      />
      <Text style={[font, { fontSize: 15, color: colors.positive, marginLeft: 8 }]}>{PERCENT}</Text>
    </>
  );
  return (
    <View style={{ direction: glides ? 'ltr' : 'rtl', alignItems: 'flex-start' }}>
      {animatesLayout ? (
        <Animated.View layout={LinearTransition.duration(300)} style={pillStyle}>
          {children}
        </Animated.View>
      ) : (
        <View style={pillStyle}>{children}</View>
      )}
    </View>
  );
}

function Label({ children }: { children: React.ReactNode }) {
  return <Text style={{ fontSize: 12, color: colors.muted }}>{children}</Text>;
}
