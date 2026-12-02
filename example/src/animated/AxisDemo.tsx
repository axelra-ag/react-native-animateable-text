import * as React from 'react';
import { Text, View } from 'react-native';
import AnimateableText, { type ContentTransition } from 'react-native-animateable-text';
import { Button } from '../ui/Button';
import { DemoCard } from '../ui/DemoCard';
import { colors } from '../ui/theme';
import { useFont } from './settings';

/** Malaa's chart Y-axis column. */
const COLUMN_WIDTH = 37;
/** Large enough that 6-character labels (183.2K) don't fit 37 dp on iOS or Android; 5 do. */
const FONT_SIZE = 12;
const ROW_HEIGHT = 36;
/** Malaa's roll. */
const AXIS_TRANSITION: ContentTransition = { type: 'roll', stagger: 40, duration: 300 };
/** Period change interval for `autorun=1`. */
const STEP_MS = 1600;

/**
 * Labels per period (top to bottom). Row 1 has a label that is too wide for the column in every
 * other period (truncated / wraps / scaled there: fades); rows 2 and 3 always fit (roll).
 */
const PERIODS: readonly (readonly string[])[] = [
  ['183.2K', '91.6K', '45.8K'],
  ['96.4K', '48.2K', '24.1K'],
  ['244.8K', '82.4K', '41.2K'],
  ['82.6K', '41.3K', '20.6K'],
];

type Column = {
  title: string;
  expectation: string;
  props: { numberOfLines?: number; adjustsFontSizeToFit?: boolean };
};

const COLUMNS: readonly Column[] = [
  {
    title: 'no numberOfLines',
    expectation: 'wide labels wrap (K on line 2): numeric over 2 lines fades; the rest rolls',
    props: {},
  },
  {
    title: 'numberOfLines={1}',
    expectation: 'labels that fit roll; truncated (…) in the old or new text fades',
    props: { numberOfLines: 1 },
  },
  {
    title: '+ adjustsFontSizeToFit',
    expectation: 'unscaled labels roll; scaled-down ones (old or new) fade',
    props: { numberOfLines: 1, adjustsFontSizeToFit: true },
  },
];

/**
 * Malaa's chart Y-axis: short labels in a narrow column that change on a period change. With
 * numberOfLines / adjustsFontSizeToFit the transition only falls back to the whole-text fade when
 * RN actually truncates or scales the old or the new text.
 */
export function AxisDemo({ autorun = false }: { autorun?: boolean }) {
  const [period, setPeriod] = React.useState(0);
  const next = React.useCallback(() => setPeriod((p) => (p + 1) % PERIODS.length), []);
  React.useEffect(() => {
    if (!autorun) return;
    const timer = setInterval(next, STEP_MS);
    return () => clearInterval(timer);
  }, [autorun, next]);
  const font = useFont(500);
  const labels = PERIODS[period]!;

  return (
    <DemoCard
      title={`Chart Y-axis (${COLUMN_WIDTH} dp column)`}
      description={`Malaa's axis labels, roll { stagger: 40, duration: 300 }, ${FONT_SIZE} pt. Fitting labels roll even with numberOfLines / adjustsFontSizeToFit; truncated, wrapped (numeric) or scaled ones cross-fade.`}
    >
      <View style={{ flexDirection: 'row', gap: 12 }}>
        {COLUMNS.map((column) => (
          <View key={column.title} style={{ flex: 1, gap: 6 }}>
            <Text style={{ fontSize: 11, fontWeight: '600', color: colors.text }}>{column.title}</Text>
            <View style={{ width: COLUMN_WIDTH, backgroundColor: colors.border }}>
              {labels.map((label, row) => (
                <View key={row} style={{ height: ROW_HEIGHT, justifyContent: 'center', alignItems: 'flex-end' }}>
                  <AnimateableText
                    style={[font, { fontSize: FONT_SIZE, color: colors.text, textAlign: 'right' }]}
                    text={label}
                    contentTransition={AXIS_TRANSITION}
                    {...column.props}
                  />
                </View>
              ))}
            </View>
            <Text style={{ fontSize: 11, color: colors.muted }}>{column.expectation}</Text>
          </View>
        ))}
      </View>
      <Text style={{ fontSize: 12, color: colors.muted }}>
        Period {period + 1}/{PERIODS.length}: {labels.join(' · ')}
      </Text>
      <Button title="Next period" onPress={next} />
    </DemoCard>
  );
}
