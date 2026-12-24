import * as React from 'react';
import { Modal, ScrollView, Text, View } from 'react-native';
import AnimateableText, { PlainAnimateableText } from 'react-native-animateable-text';
import { useAnimatedProps, useFrameCallback, useSharedValue, type SharedValue } from 'react-native-reanimated';
import { formatAmount } from '../animated/formatUtils';

const AMOUNT_STYLE = { fontSize: 15, fontWeight: '600', color: '#111', width: 90 } as const;
const MALAA_ROLL = { type: 'roll', stagger: 40, duration: 300 } as const;
const amountFor = (index: number) => formatAmount(1234.56 + index * 37.17);

type BenchProps = { kind: string; count: number; transition: string; impl?: string; gap: number; stagger: number };

const transitionFor = (type: string) => (type === 'roll' ? MALAA_ROLL : (type as 'none' | 'numeric' | 'blur' | 'fade'));

// Hide / show together: `1,234.56` <-> `*****`, every 1.2 s.
function ToggleBench({ count, transition }: BenchProps) {
  const [isHidden, setHidden] = React.useState(false);
  React.useEffect(() => {
    const timer = setInterval(() => setHidden((hidden) => !hidden), 1200);
    return () => clearInterval(timer);
  }, []);
  return Array.from({ length: count }, (_, index) => (
    <AnimateableText
      key={index}
      text={isHidden ? '*****' : amountFor(index)}
      transitionKey={isHidden}
      contentTransition={transitionFor(transition)}
      style={AMOUNT_STYLE}
    />
  ));
}

function ScrubText({ index, frame, transition }: { index: number; frame: SharedValue<number>; transition: string }) {
  const animatedProps = useAnimatedProps(() => ({ text: formatAmount(1000 + ((frame.value * 13 + index * 97) % 9000)) }));
  return <AnimateableText animatedProps={animatedProps} contentTransition={transitionFor(transition)} style={AMOUNT_STYLE} />;
}

// A new value for every text on every frame.
function ScrubBench({ count, transition }: BenchProps) {
  const frame = useSharedValue(0);
  useFrameCallback(() => {
    frame.value += 1;
  });
  return Array.from({ length: count }, (_, index) => (
    <ScrubText key={index} index={index} frame={frame} transition={transition} />
  ));
}

function Ticker() {
  const [tick, setTick] = React.useState(0);
  React.useEffect(() => {
    const timer = setInterval(() => setTick((value) => value + 1), 16);
    return () => clearInterval(timer);
  }, []);
  return <View style={{ width: 20 + (tick % 100), height: 10, backgroundColor: '#8A6' }} />;
}

const Amounts = React.memo(({ count, transition, impl }: BenchProps) => {
  const Amount = impl === 'plain' ? PlainAnimateableText : AnimateableText;
  return Array.from({ length: count }, (_, index) =>
    impl === 'rn' ? (
      <Text key={index} style={AMOUNT_STYLE}>
        {amountFor(index)}
      </Text>
    ) : (
      <Amount key={index} text={amountFor(index)} contentTransition={transitionFor(transition)} style={AMOUNT_STYLE} />
    )
  );
});

// Texts with nothing to animate while something else in the app mounts every frame.
function IdleBench(props: BenchProps) {
  return (
    <>
      <Ticker />
      <Amounts {...props} />
    </>
  );
}

// Mount and unmount every 500 ms; shows the median JS time of a mount (render to commit).
function MountBench(props: BenchProps) {
  const [mounted, setMounted] = React.useState(false);
  const start = React.useRef(0);
  const times = React.useRef<number[]>([]);
  React.useLayoutEffect(() => {
    if (mounted) times.current.push(performance.now() - start.current);
  }, [mounted]);
  React.useEffect(() => {
    const timer = setInterval(() => {
      start.current = performance.now();
      setMounted((value) => !value);
    }, 500);
    return () => clearInterval(timer);
  }, []);
  const sorted = [...times.current].sort((a, b) => a - b);
  return (
    <>
      <Text style={{ width: '100%', fontSize: 20 }}>
        JS {(sorted[Math.floor(sorted.length / 2)] ?? 0).toFixed(1)} ms x{sorted.length}
      </Text>
      {mounted ? <Amounts {...props} /> : null}
    </>
  );
}

// Not a bench: every press handler, on a text that rolls when pressed (`kind=press`).
function PressCheck({ transition }: BenchProps) {
  const [value, setValue] = React.useState(1234);
  const [log, setLog] = React.useState<string[]>([]);
  const add = (entry: string) => setLog((entries) => [...entries.slice(-11), entry]);
  return (
    <View>
      <AnimateableText
        text={formatAmount(value)}
        contentTransition={transitionFor(transition)}
        style={{ fontSize: 40, padding: 20 }}
        onPress={() => {
          add(`press at ${value}`);
          setValue((current) => current + 1111);
        }}
        onLongPress={() => add(`long press at ${value}`)}
        onPressIn={() => {
          add('in');
          setValue((current) => current + 1);
        }}
        onPressOut={() => add('out')}
      />
      <Text>{log.join('\n')}</Text>
    </View>
  );
}

// Not a bench: Malaa's amount changed twice, the second time while the symbol is still sliding
// (`kind=chain&gap=550`). The symbol must wait for the digits both times.
function ChainCheck({ gap }: BenchProps) {
  const [index, setIndex] = React.useState(0);
  React.useEffect(() => {
    let timers: ReturnType<typeof setTimeout>[] = [];
    const run = () => {
      setIndex(0);
      timers = [setTimeout(() => setIndex(1), 1500), setTimeout(() => setIndex(2), 1500 + gap)];
    };
    run();
    const loop = setInterval(run, 4000);
    return () => {
      clearInterval(loop);
      timers.forEach(clearTimeout);
    };
  }, [gap]);
  const amount = ['1,234,567.89', '182,332.72', '407.55'][index];
  const style = { fontSize: 34, color: '#111' };
  return (
    <View style={{ flexDirection: 'row', width: '100%', paddingLeft: 20 }}>
      <AnimateableText text={amount} contentTransition={MALAA_ROLL} style={style} />
      <AnimateableText
        text="SAR"
        changeKey={amount}
        contentTransition={{ ...MALAA_ROLL, scope: 'changed', delay: 300 }}
        style={style}
      />
    </View>
  );
}

// Malaa's portfolio: amounts of three texts in a scroll view, most of them off screen, hidden and
// shown every 1.2 s. With `gap` the list jumps to its other end that many ms after each change.
function ListBench({ count, gap }: BenchProps) {
  const [isHidden, setHidden] = React.useState(false);
  const list = React.useRef<React.ComponentRef<typeof ScrollView>>(null);
  React.useEffect(() => {
    const timer = setInterval(() => setHidden((hidden) => !hidden), 1200);
    return () => clearInterval(timer);
  }, []);
  React.useEffect(() => {
    if (!gap) return;
    const timer = setTimeout(() => list.current?.scrollTo({ y: isHidden ? 1e5 : 0, animated: false }), gap);
    return () => clearTimeout(timer);
  }, [isHidden, gap]);
  const style = { fontSize: 15, fontWeight: '600', color: '#111' } as const;
  return (
    <ScrollView ref={list} style={{ width: '100%', height: '100%' }}>
      {Array.from({ length: count }, (_, index) => {
        const [integer, decimals] = amountFor(index).split('.');
        return (
          <View key={index} style={{ flexDirection: 'row', height: 100, paddingLeft: 20 }}>
            <Text>{index} </Text>
            <AnimateableText text="SAR" changeKey={isHidden} contentTransition={{ ...MALAA_ROLL, scope: 'changed' }} style={style} />
            <AnimateableText text={isHidden ? '*****' : integer} transitionKey={isHidden} contentTransition={{ ...MALAA_ROLL, delay: 40, neighbours: 'glide' }} style={style} />
            <AnimateableText text={isHidden ? '' : `.${decimals}`} transitionKey={isHidden} contentTransition={{ ...MALAA_ROLL, delay: 240, neighbours: 'glide' }} style={style} />
          </View>
        );
      })}
    </ScrollView>
  );
}

// Not a bench: a bordered pill whose text changes twice while the first roll runs (`kind=pill`). Its
// right edge must never move.
function PillCheck() {
  const [amount, setAmount] = React.useState('7.25');
  React.useEffect(() => {
    let timers: ReturnType<typeof setTimeout>[] = [];
    const run = () => {
      setAmount('7.25');
      timers = ['1,234.56', '98,765.4', '321.99'].map((value, index) => setTimeout(() => setAmount(value), 1500 + index * 150));
    };
    run();
    const loop = setInterval(run, 4000);
    return () => {
      clearInterval(loop);
      timers.forEach(clearTimeout);
    };
  }, []);
  const box = { borderRadius: 999, paddingHorizontal: 10, backgroundColor: '#fdeaea' };
  return (
    <View style={{ width: '100%', alignItems: 'flex-end', gap: 20, paddingRight: 60 }}>
      {[0, 1].map((borderWidth) => (
        <View key={borderWidth} style={{ ...box, borderWidth, borderColor: 'red', flexDirection: 'row' }}>
          <Text style={{ fontSize: 24 }}>next </Text>
          <AnimateableText text={amount} contentTransition={{ ...MALAA_ROLL, neighbours: 'glide' }} style={{ fontSize: 24 }} />
        </View>
      ))}
    </View>
  );
}

const COLUMNS = (['rtl', 'ltr'] as const).flatMap((direction) =>
  ([undefined, 'left', 'right', 'center'] as const).map((textAlign) => ({ direction, textAlign }))
);
// Hide, show, wider, narrower, then quick changes: [text, ms until the next].
const COLUMN_STEPS: readonly (readonly [string, number])[] = [
  ['*****', 1000],
  ['1,234.56', 1000],
  ['98,765,432.10', 1000],
  ['321.99', 1000],
  ['*****', 100],
  ['1,234.56', 100],
  ['*****', 100],
  ['1,234.56', 1200],
];
// Kept digits that cross ones that leave (shorter), make room (longer), or neither, then quickly.
const WAVE_STEPS: typeof COLUMN_STEPS = [
  ['64,000', 1100],
  ['0', 1100],
  ['64,000', 1100],
  ['64,500', 1100],
  ['500', 1100],
  ['1,500', 1100],
  ['500', 120],
  ['64,500', 120],
  ['0', 120],
  ['64,000', 120],
  ['0', 1200],
];

// Not a bench: a plain label above an amount that sets the column's width (`kind=column`). Each
// column is pinned at the label's own side, so no label may ever move or be clipped. RN mirrors
// `left` and `right` in RTL. `kind=wave`: digits that are kept, with scope `changed`
// (`gap`: `minInterval`, so that the quick changes interrupt each other).
function ColumnCheck({ kind, gap }: BenchProps) {
  const steps = kind === 'wave' ? WAVE_STEPS : COLUMN_STEPS;
  const [step, setStep] = React.useState(steps.length - 1);
  React.useEffect(() => {
    const timer = setTimeout(() => setStep((step + 1) % steps.length), steps[step][1]);
    return () => clearTimeout(timer);
  }, [step, steps]);
  return COLUMNS.map(({ direction, textAlign }) => (
    <View key={`${direction}-${textAlign}`} style={{ direction, width: '100%', height: 70, paddingHorizontal: 20 }}>
      <View style={{ alignSelf: textAlign === 'center' ? 'center' : textAlign === 'right' ? 'flex-end' : 'flex-start' }}>
        <Text style={{ textAlign, fontSize: 16 }}>{textAlign ?? 'unset'}</Text>
        <AnimateableText
          text={steps[step][0]}
          contentTransition={{ ...MALAA_ROLL, scope: kind === 'wave' ? 'changed' : 'all', neighbours: 'glide', minInterval: gap || undefined }}
          style={{ textAlign, fontSize: 24 }}
        />
      </View>
    </View>
  ));
}

// Not a bench: integer and decimals as two texts, like Malaa's amounts (`kind=pair`). They hold changes
// until the same moment (`gap`), and must always move as one block. Half transparent, so digits on
// top of each other are darker. [integer, positions before its kept digits, ms until the next] (`count`: % of that time; `stagger`).
const PAIR_STEPS: readonly (readonly [string, number, number])[] = [
  ['64,000', 0, 1200],
  ['0', 5, 120],
  ['64,000', 0, 1200],
  ['0', 5, 1200],
  ['64,000', 0, 120],
  ['0', 5, 1200],
];
function PairCheck({ gap, count, stagger, transition: type }: BenchProps) {
  const [step, setStep] = React.useState(0);
  React.useEffect(() => {
    const timer = setTimeout(() => setStep(step + 1), (PAIR_STEPS[step % PAIR_STEPS.length][2] * count) / 100);
    return () => clearTimeout(timer);
  }, [step, count]);
  const [integer, positions] = PAIR_STEPS[step % PAIR_STEPS.length];
  const delay = positions * stagger;
  const transition = { ...MALAA_ROLL, type: type as 'roll', stagger, scope: 'changed' } as const;
  const style = { fontSize: 24, fontWeight: 'bold', color: 'rgba(0,0,0,0.5)' } as const;
  return (['flex-start', 'center', 'flex-end'] as const).flatMap((justifyContent) =>
    [0, 1, 2].map((row) => (
      <View key={`${justifyContent}-${row}`} style={{ flexDirection: 'row', justifyContent, width: '100%', height: 70, paddingHorizontal: 20 }}>
        <AnimateableText text={integer} contentTransition={{ ...transition, minInterval: gap }} style={style} />
        <AnimateableText text=".00" changeKey={step} contentTransition={{ ...transition, delay, minInterval: gap - delay }} style={style} />
      </View>
    ))
  );
}

// Not a bench: labels whose own text changes next to an amount they glide with (`kind=label`): plain,
// with a background, with a border. No letter may ever be cut off.
function LabelCheck({ transition }: BenchProps) {
  const [isEnd, setEnd] = React.useState(false);
  React.useEffect(() => {
    const timer = setInterval(() => setEnd((end) => !end), 1100);
    return () => clearInterval(timer);
  }, []);
  const contentTransition = { ...MALAA_ROLL, type: transition as 'roll', scope: 'changed', neighbours: 'glide' } as const;
  const label = isEnd ? 'Capital at the end' : 'Capital until now';
  const boxes = [{}, { backgroundColor: '#fdd' }, { borderWidth: 1, borderColor: 'red', borderRadius: 6, backgroundColor: '#eef' }];
  const amount = <AnimateableText text={isEnd ? '1,243,000' : '0'} contentTransition={contentTransition} style={{ fontSize: 24 }} />;
  return boxes.map((box, index) => (
    <React.Fragment key={index}>
      <View style={{ width: '100%', height: 70, alignItems: 'center' }}>
        <View>
          <Text style={{ ...box, fontSize: 16, textAlign: 'center' }}>{label}</Text>
          {amount}
        </View>
      </View>
      <View style={{ width: '100%', height: 70, flexDirection: 'row', justifyContent: 'center' }}>
        <Text style={{ ...box, fontSize: 16 }}>{label}</Text>
        {amount}
        <Text style={{ ...box, fontSize: 16 }}>same</Text>
      </View>
    </React.Fragment>
  ));
}

// Not a bench: what an app does to a text while it rolls (`kind=edge`), each row next to a label that
// glides: recoloured, resized, inside a box that clips, right-to-left with a direction mark, changed
// twice in one frame, unmounted. `gap=1`: all of it in a modal, which is a window of its own.
function EdgeCheck({ gap }: BenchProps) {
  const [isEnd, setEnd] = React.useState(false);
  const [isRestyled, setRestyled] = React.useState(false);
  const [twice, setTwice] = React.useState('0');
  React.useEffect(() => {
    const change = setTimeout(() => {
      setEnd(!isEnd);
      setTwice('55,555');
      requestAnimationFrame(() => setTwice(isEnd ? '0' : '1,243,000'));
    }, 1300);
    const restyle = setTimeout(() => setRestyled(isEnd), 150);
    return () => {
      clearTimeout(change);
      clearTimeout(restyle);
    };
  }, [isEnd]);
  const amount = isEnd ? '1,243,000' : '0';
  const transition = { ...MALAA_ROLL, neighbours: 'glide' } as const;
  const rows: Record<string, React.ReactNode> = {
    plain: <AnimateableText text={amount} contentTransition={transition} style={{ fontSize: 24 }} />,
    color: <AnimateableText text={amount} contentTransition={transition} style={{ fontSize: 24, color: isRestyled ? 'red' : 'blue' }} />,
    size: <AnimateableText text={amount} contentTransition={transition} style={{ fontSize: isRestyled ? 30 : 20 }} />,
    clip: (
      <View style={{ overflow: 'hidden', borderRadius: 8 }}>
        <AnimateableText text={amount} contentTransition={transition} style={{ fontSize: 24 }} />
      </View>
    ),
    mark: (
      <View style={{ direction: 'ltr', flexDirection: 'row' }}>
        <AnimateableText text={amount} contentTransition={transition} style={{ fontSize: 24 }} />
        <AnimateableText text={isEnd ? '\u200E.89' : ''} contentTransition={{ ...transition, delay: 360 }} style={{ fontSize: 16, writingDirection: 'rtl' }} />
      </View>
    ),
    twice: <AnimateableText text={twice} contentTransition={transition} style={{ fontSize: 24 }} />,
    gone: isRestyled === isEnd ? <AnimateableText text={amount} contentTransition={transition} reveal="roll" style={{ fontSize: 24 }} /> : null,
  };
  const content = (
    <View style={{ flex: 1, paddingTop: 70, backgroundColor: 'white' }}>
      {Object.entries(rows).map(([name, row]) => (
        <View key={name} style={{ direction: 'rtl', flexDirection: 'row', height: 60, paddingHorizontal: 20 }}>
          {row}
          <Text style={{ fontSize: 16 }}> {name}</Text>
        </View>
      ))}
    </View>
  );
  return gap ? <Modal>{content}</Modal> : <View style={{ width: '100%', height: '100%' }}>{content}</View>;
}

const BENCHES: Record<string, React.ComponentType<BenchProps>> = {
  toggle: ToggleBench,
  scrub: ScrubBench,
  idle: IdleBench,
  mount: MountBench,
  press: PressCheck,
  chain: ChainCheck,
  list: ListBench,
  pill: PillCheck,
  column: ColumnCheck,
  wave: ColumnCheck,
  pair: PairCheck,
  label: LabelCheck,
  edge: EdgeCheck,
};

/** `animateabletext://bench?kind=toggle|scrub|idle|mount|press|chain|list|pill|column|wave|pair|label|edge&count=100&transition=roll&impl=rn|plain` */
export function BenchScreen({ params }: { params: Record<string, string> }) {
  const Bench = BENCHES[params.kind] ?? ToggleBench;
  return (
    <View style={{ flex: 1, backgroundColor: 'white', paddingTop: 70, flexDirection: 'row', flexWrap: 'wrap', alignContent: 'flex-start' }}>
      <Bench
        kind={params.kind}
        count={Number(params.count ?? 100)}
        transition={params.transition ?? 'roll'}
        gap={Number(params.gap ?? ({ chain: 550, pair: 420 }[params.kind] ?? 0))}
        impl={params.impl}
        stagger={Number(params.stagger ?? MALAA_ROLL.stagger)}
      />
    </View>
  );
}
