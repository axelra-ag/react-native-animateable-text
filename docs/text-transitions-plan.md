# Text transitions — plan

Status: phases 0–2 and 4 done (prototype; `reveal="stream"` not implemented) · Branch: `feat/text-transitions` · Base: `0.19.3` (RN 0.86.3, Fabric only)

## Goal

Let `AnimateableText` animate its text natively, opted into with one prop:

```tsx
<AnimateableText text={balance} contentTransition="numeric" />
<AnimateableText text={title} reveal="blur" />
<AnimateableText text={reply} reveal="stream" /> // planned, not implemented
```

Three effects, one engine:

| Effect | Trigger | Leaving | Arriving | Timing |
|---|---|---|---|---|
| Content transition (SwiftUI `numericText`) | `text` changes | changed segments of old text | changed segments of new text | together, spring |
| Reveal | first non-empty text | nothing | every segment | staggered |
| Stream (AI chat) — not implemented | `text` grows | nothing | appended segments | steady rate, catches up |

## Principles

1. **100% native.** No Skia, no per-character RN views, no per-frame JS or Reanimated work.
   JS/Reanimated only sets `text`; animation runs on Core Animation (iOS) and
   RenderNode/RenderEffect + `SpringAnimation` (Android).
2. **We never lay out text.** Size, line breaks, and placement come from RN's own
   paragraph layout (our `CParagraphShadowNode` is a byte-for-byte copy of RN's). Pixels come
   from RN's own text layout managers.
3. **At rest, it is `<Text>`.** When no transition is running, the view draws exactly what
   stock RN draws. Animation layers exist only while a transition runs.
4. **Opt-in and zero-cost.** No prop set → no diffing, no extra layers, no behavior change.
5. **Same behavior on both platforms.** One spec for segmentation, diff, and timing, enforced
   by shared test fixtures.

## Non-goals (for now)

- Old architecture (Paper). Dropped since 0.18.
- Rich text / multiple styles inside `text` (needed for markdown AI replies — separate project).
- Web: props are accepted and ignored (text swaps instantly).

## Public API

```ts
type ContentTransition =
  | 'none' | 'numeric' | 'roll' | 'blur' | 'fade'
  | {
      type: 'none' | 'numeric' | 'roll' | 'blur' | 'fade';
      duration?: number;            // ms; default 500, roll 200
      direction?: 'auto' | 'up' | 'down'; // default auto, roll up
      unit?: 'auto' | 'word' | 'whole';
      stagger?: number;             // ms; default 0, roll 30; spread capped at 300 ms
      scope?: 'all' | 'numbers' | 'changed'; // default changed (roll: all)
      minInterval?: number;         // ms; default 0 (roll, scope all / numbers: automatic)
      delay?: number;               // ms; default 0 (see "contentTransition delay")
    };

// Implemented (see "reveal and transitionKey — done" below).
type Reveal =
  | 'none' | 'roll' | 'numeric' | 'blur' | 'fade'
  | {
      type: 'roll' | 'numeric' | 'blur' | 'fade';
      duration?: number;            // ms; per-type defaults as contentTransition (roll 200)
      direction?: 'up' | 'down';    // default 'up'
      unit?: 'auto' | 'word' | 'whole';
      stagger?: number;             // ms; default 0, roll 30; spread capped at 300 ms
      delay?: number;               // ms; default 0
    };

// Planned, not implemented: 'stream' (and a { type: 'stream'; charsPerSecond?: number } form).
```

- Names avoid Reanimated collisions (`transition*` is Reanimated 4 CSS transitions;
  `entering`/`exiting`/`layout` are Reanimated layout animations on the wrapped component).
- JS normalizes shorthand strings into the object form; native receives one flat, typed set
  of props (no free-form objects across the bridge).
- Works with plain `text` and with `animatedProps={{text}}` — native reacts to the text
  change, not to who set it.
- `contentTransition="numeric"` direction `auto`: parse digits from old/new text (Western and
  Arabic-Indic, ignore separators and currency labels); up if increasing, down if
  decreasing, up if unparseable.

## Behavior spec

### Segmentation

| Content | Unit |
|---|---|
| Digits (`0-9`, `٠-٩`), `.` `,` `٫` `٬` `%` `+` `-` | grapheme |
| Latin and other non-joining scripts | grapheme |
| Joining scripts (Arabic) | word |
| `unit` set explicitly | as requested (`character` on joining scripts is downgraded to `word`) |

Graphemes come from platform APIs (`rangeOfComposedCharacterSequence` /
`BreakIterator`) so Arabic diacritics and emoji are never split.

### Diff

- `numeric`: align old and new from the trailing end; unchanged graphemes stay put;
  separators that keep their logical position stay put.
- `blur` / `fade`: longest-common-subsequence over segments; kept segments slide to their
  new position, removed blur/fade out, inserted blur/fade in.
- Stream: if new text starts with the old text → only the suffix is inserted. Otherwise
  fall back to a `fade` content transition.

### Drawing segments

Each moving segment is a crop of the **real** RN layout (old or new) — never re-shaped on its
own. Arabic stays joined because we crop an already-shaped line.

### Fallbacks (cross-fade the whole text instead)

Decided per change from RN's own layout of the old and the new text (pure function
`needsWholeTextForMode:` / `TextTransitionFallback.wholeText`, fixtures
`fixtures/text-fallbacks.tsv`; see "Fallbacks only when RN truncates or scales" below):

- The old or the new text is **truncated** (`numberOfLines`: an ellipsis, lines clipped with
  `ellipsizeMode: 'clip'`, or a line cut off at the edge). Setting `numberOfLines` alone doesn't
  fall back: text that fits animates per segment.
- `adjustsFontSizeToFit` **scaled** the old or the new text (scale ≠ 1). Unscaled text animates
  per segment.
- `numeric` / `roll` (unit not `whole`) with the old or the new text over more than one line
  (changes only; multi-line text reveals per segment).

### Edge rules

- **Interruption:** a new change mid-transition starts from what is on screen now.
- **Width change:** outgoing segments may draw outside the new bounds (RN views don't clip
  by default); nothing jumps.
- **Selection:** starting a selection (`selectable`) completes the transition instantly.
- **Reduce Motion / Remove animations:** instant swap.
- **Accessibility:** screen readers get the new text immediately; animation is visual only.
- **Recycling:** `prepareForRecycle` cancels any running transition.
- **First mount:** `contentTransition` does not run on mount; `reveal` does.
- **`transitionKey`:** when set, only text changes that come with a new key run
  `contentTransition` (see below).

## Architecture

### JS / TS (`src/`)

- `TextProps.tsx`: add `contentTransition`, `reveal` types.
- `AnimateableText.tsx`: normalize shorthands → flat native props; add them to
  `validAttributes`.
- `specs/JBAnimatedTextNativeComponent.tsx`: add the flat props for codegen.

### C++ (`cpp/`)

- `ParagraphProps.{h,cpp}`: parse the new props in `CParagraphProps` (same pattern as `text`).
- No layout changes. Transitions never affect measurement.

### iOS (`ios/`)

`JBAnimatedTextComponentView : RCTParagraphComponentView` (already exists).

- Override `updateState:` → keep the old `ParagraphState` and layout metrics, call `super`,
  then start a transition if props ask for one and the text changed.
- During a transition: hide RN's internal text subview; add one `CALayer` per moving
  segment; restore when done.
- **Segment pixels:** draw with RN's own
  `RCTTextLayoutManager drawAttributedString:paragraphAttributes:frame:…` into an image,
  then crop by segment rect → identical glyphs to `<Text>`.
- **Segment rects:** spike (Phase 0). Options:
  1. Call RN's internal `_textStorageAndLayoutManagerWithAttributesString:` via a category
     (RN-internal method, not an Apple private API) and query `NSLayoutManager`.
  2. Use public `getRectWithAttributedString:…enumerateAttribute:` with a marker attribute.
- **Blur:** iOS has no public per-layer blur filter (`CAFilter` is private — not allowed in a
  banking app). Pre-render each segment at ~5 blur radii with `CIGaussianBlur` and drive
  `contents` with a keyframe animation alongside opacity/position springs.
- **Timing:** `CASpringAnimation`, parameters tuned against a SwiftUI recording.

### Android (`android/`)

- New `JBAnimatedTextView : ReactTextView`; `JBAnimatedTextViewManager.createViewInstance`
  returns it.
- Intercept `updateState` / `updateExtraData` → keep the old `android.text.Layout`, apply the
  new update, then start a transition.
- Handle both RN 0.86 text paths: `PreparedLayout` (`setPreparedLayout`) and spannable
  (`setText`). Test with the experimental flag on and off.
- **Segment rects:** `Layout.getPrimaryHorizontal`, `getLineForOffset`, `getLineTop/Bottom`.
- **Segment pixels:** record `layout.draw(canvas)` clipped to the segment into one
  `RenderNode` per segment (API 29+).
- **Blur:** a `BlurMaskFilter` on the glyphs' paint (API 29+, like the transitions).
- **Timing:** AndroidX `SpringAnimation`, same parameters as iOS.
- Package `minSdkVersion` stays 21; transitions are a no-op below 29.

### Where the engine lives — decision

Segmentation needs platform text APIs, and Android's view is Kotlin/Java, so a shared C++
engine would need a JNI bridge for a ~200-line algorithm.

**Recommendation:** implement segmentation + diff per platform (ObjC++ / Kotlin) against
one spec, and enforce parity with **shared JSON fixtures** (`fixtures/transitions/*.json`:
old text, new text, mode → expected segments) run by both platforms' unit tests.

## Verification

1. **Parity screen** in `example/`: `<Text>` and `<AnimateableText>` side by side, same style,
   screenshot pixel-diff at rest and before/after every transition. Matrix:
   - English / Arabic, LTR / RTL
   - `textAlign` left / center / right
   - `lineHeight`, `letterSpacing`, `fontVariant: ['tabular-nums']`
   - multi-line, `numberOfLines`, `adjustsFontSizeToFit`
   - largest accessibility font size
   - Android: PreparedLayout flag on / off

   Any pixel difference fails.
2. **Fixture tests** for segmentation + diff on both platforms.
3. **Performance:** 20 simultaneous `numeric` transitions hold 60/120 fps on a mid-range
   Android and an older iPhone; no main-thread hitch when a transition starts.
4. **In Malaa:** link via `yalc` (the example already uses it), try `AnimatedMoneyText`,
   `PerformanceBadge`, `DragSlider`.

## Phases

| # | Scope | Done when |
|---|---|---|
| 0 | Bump `example/` to Expo 57 / RN 0.86.3. Parity screen with **no** transitions (proves today's baseline). iOS segment-rect spike. Android text-path check. | Baseline pixel-identical on both platforms; spike picks the iOS rect approach |
| 1 | Prop plumbing JS → C++ → native, no animation. Types, normalization, web no-op. | Props reach native on both platforms; parity still green |
| 2 | Engine + `contentTransition` (`numeric`, `blur`, `fade`), single-line. Fallbacks, interruption, reduce motion, recycling. | Fixtures green on both; parity green at endpoints; perf target met |
| 3 | Malaa integration via `yalc`; release `0.20.0-beta.0`. | `AnimatedMoneyText` uses `contentTransition="numeric"` on device |
| 4 | `reveal` (`roll`, `numeric`, `blur`, `fade`), stagger, delay. **Done** (see below). | Parity green; reveal fixtures green |
| 5 | `reveal="stream"`: rate-limited reveal cursor, line reflow, height follows RN layout (grows per line). **Not implemented.** | Smooth reveal under bursty input |

## Phase 0 — results

Done on iPhone 17 simulator (iOS 27) and Pixel 10 Pro XL emulator, RN 0.86.3 / Expo 57.

- `example/` bumped to Expo 57 / RN 0.86.3 / Reanimated 4.5.1 with Malaa's iOS build
  settings (`useFrameworks: 'static'`, `enableSceneSupport: true` — iOS 27 kills apps
  without scene lifecycle). Root devDependencies bumped to match; `tsc` clean in both.
- Metro resolves the package from `../src`, so JS edits are live. Note: editing
  `src/AnimateableText.tsx` under Fast Refresh throws "Tried to register two views with the
  same name JBAnimatedText" — reload the app instead.
- Parity harness: `example/src/parity/` + `example/scripts/parity.mjs`.
  - 21 cases; each pair is pixel-diffed from a device screenshot (threshold 0).
  - `--selftest` perturbs only the AnimateableText side (+0.25pt font size, 1-step colour
    nudge); every case must be detected — guards against false passes.
  - Blank crops fail, so "both empty" can't pass.
- **Bug found and fixed:** AnimateableText didn't default `ellipsizeMode` to `'tail'` like
  RN's `<Text>` (native default is `Clip`). On iOS, `numberOfLines` truncation hard-clipped
  instead of showing `…`, and `adjustsFontSizeToFit` did nothing. Fixed in
  `src/AnimateableText.tsx`.
- Baseline, after the fix:

  | | Default font size | Largest accessibility size | Self-test |
  |---|---|---|---|
  | iOS | 21/21 identical | 21/21 (4 compared on visible part) | 21/21 detected |
  | Android | 21/21 identical | 21/21 | 21/21 detected |

- **iOS segment pixels/rects — decided:** RN draws with
  `NSLayoutManager drawGlyphsForGlyphRange:atPoint:`. We build the same text storage via
  RN's `_nsAttributedStringFromAttributedString:` +
  `_textStorageAndLayoutManagerWithAttributesString:paragraphAttributes:size:` and draw
  **each segment's glyph range** into its own layer. No cropping (no neighbour-glyph bleed),
  shaping comes from the full line (Arabic stays joined), rects from
  `boundingRectForGlyphRange:`.
- **Android:** `JBAnimatedTextViewManager` always creates `ReactTextView`, which draws its own
  `TextView` layout (`getLayout()`). Segments come from that `Layout`. RN's
  `enablePreparedTextLayout` is off by default; testing with it on is still open.

## Phase 1 + 2 — results (prototype)

`contentTransition` (`numeric`, `blur`, `fade`, plus `duration` and `direction`) works on
iOS and Android, from both a plain `text` prop and Reanimated `animatedProps`.

**Plumbing.** `contentTransition` is normalised in JS (`src/AnimateableText.tsx`) into three
flat native props: `contentTransitionType`, `contentTransitionDuration` (ms),
`contentTransitionDirection`. They flow through `CParagraphProps` (C++, iOS reads them in
`updateProps`) and `@ReactProp` setters (Android). Types are exported from the package root.

**Plan (segmentation + diff + direction).** `ios/JBTextTransitionPlan.mm` and
`android/.../TextTransitionPlan.kt`, both checked against `fixtures/text-transitions.tsv`
(19 cases: numbers with labels, Arabic-Indic digits, signs, Latin/Arabic words, diacritics,
emoji, ZWJ, flags) by `scripts/test-transition-plan.sh [--android]`. Numeric mode keeps a
shared non-digit prefix/suffix (`SAR `, `%`, ` ر.س`) in place and right-aligns the rest.
Android adds explicit emoji-grapheme rules because the JVM `BreakIterator` used by unit tests
splits skin tones.

**Timing.** A critically damped spring matching SwiftUI's `.smooth(duration:)`:
`p(t) = 1 − (1 + ωt)e^{−ωt}`, `ω = 2π / duration` (default 0.5 s, settles at ~1.47 × duration).
Removed: moves `−direction × 0.5 × lineHeight`, scales to 0.7, fades out by p = 0.7, blurs to
max. Inserted: the reverse; fades in by p = 0.6, sharp by p = 0.8. Kept segments that moved
slide from old to new position. Max blur `clamp(0.15 × lineHeight, 2pt, 10pt)`. `blur` mode:
no motion or scale; `fade`: no blur. Same numbers on both platforms (`JBTextTransitionAnimator`
/ `TextTransitionTiming`).

**iOS.** `JBAnimatedTextComponentView` keeps the last committed state/layout/props; when a
mount changes the text it builds two `NSTextStorage`s with RN's own internal
`RCTTextLayoutManager` methods (guarded with `respondsToSelector:`), hides RN's text view, and
adds one layer per moving segment, drawn with `drawGlyphsForGlyphRange:` (exact RN glyphs; no
cropping). Blur: 4 levels per segment, computed with vImage on a half-size copy and cached per
glyph/attributes (`NSCache`); the layer cross-fades between levels. Preparing a 20-segment
change costs 2–5 ms with a warm cache, 10–13 ms cold (debug build, simulator); was 500 ms with
Core Image.

**Android.** `JBAnimatedTextView : ReactTextView`. Before RN applies new text
(`updateExtraData`) it records the old text into a `RenderNode` and stores every old segment's
rect: `TextView` reuses its `BoringLayout` for single-line text, so the old `Layout` object is
mutated by the update. Segments are `RenderNode`s (old: the recording clipped to the segment;
new: the new layout clipped to the segment), animated by a `ValueAnimator` with the shared
spring; blur in the glyphs' paint (`BlurredGlyphs`). The static text is the new layout drawn with the
animated segments clipped out.

**Fallbacks.** Whole-text cross-fade when `numberOfLines` is set, `adjustsFontSizeToFit` is on,
or `numeric` spans more than one line (since narrowed to text RN actually truncates or scales:
see "Fallbacks only when RN truncates or scales"). No transition with Reduce Motion (iOS) / animator scale
0 (Android), before API 29, on a software canvas, or when the view isn't in a window. A change
mid-transition snaps the current one to its end and starts from there.

**Verification.**
- Fixtures: 19/19 on iOS and Android.
- Parity: 24/24 identical on both platforms, including three cases measured after a
  transition settles (`transition-numeric`, `transition-blur-ar`, `transition-fade-multiline`);
  self-test 24/24 detected.
- Visual (video, ffmpeg frame sheets): balance +1 / Random on both platforms, Arabic-Indic
  digits, words in `blur` (Latin per character, Arabic per word, joined), centred counter
  widening (kept digits stay put on screen, then slide).

**Known limitations / to tune with you.**
- Feel: the spring has a long tail (inserted digits sit slightly low for a while); offset 0.5,
  min scale 0.7 and blur 0.15 are first guesses, not matched against a SwiftUI recording yet.
- The text view's size changes instantly (RN layout), so siblings and containers jump unless
  they animate their own layout. With Reanimated `LinearTransition` on the surrounding views
  (toggle in the example's boxed-number demo) the row resizes smoothly around the transition.
- Android: style or size changes that arrive without a text change during a transition are not
  reflected by the in-flight segments until it ends (iOS redraws them, see the 0.19.4 engine pass).
- Android clips each segment horizontally at its rect, so glyph ink that overhangs a
  neighbour (italics) can be cut during the animation (not at rest).
- Android: emoji fade without blurring. Android < 10 and iOS without the RN internals have no transition.
- Not yet tested: Reduce Motion paths, recycling in lists, RN's `enablePreparedTextLayout`.

## Retargeting (interruption) — done

Changes that arrive mid-transition (slider scrubbing, fast taps) used to snap the running
transition to its end and replay from the previous value, so the visible text lagged one step
and the last value replayed after release. Now every on-screen segment has its own timeline:

- Two motions, both starting from the segment's current look: **settle** (to rest: no offset,
  full size, opaque, sharp) and **leave** (drift `−direction × 0.5 × lineHeight`, shrink to 0.7,
  fade out by p = 0.7, blur in). Inserted = settle from below/blurred/invisible; kept = settle
  from the old position. From rest these are identical to the phase 2 curves.
- On a new change: current segments that change start leaving from where they are; kept ones
  re-aim at their new position (always redrawn from the new text, so colour updates
  immediately); new ones arrive; segments already leaving hurry out in 0.15 s with a quarter of
  their drift, so scrubbing never smears.
- Every segment of the current text is its own layer/RenderNode during a transition; when all
  have settled or left, RN's own text drawing takes over again.
- iOS: `JBTextTransitionAnimator` is now a stateful controller owned by the view (one
  `CAKeyframeAnimation` set per segment, rebuilt when it retargets). Android: `Transition`
  keeps `current`/`leaving` segments and draws them each frame from their timelines.

Verified on both platforms with a 2 s slider drag (continuous roll, no replay on release),
Flip sign on the percentage (kept digits change colour at once), parity 24/24, self-test 24/24.

## `unit` — done

`contentTransition={{ type, unit }}` with `unit: 'auto' | 'word' | 'whole'` (default `auto`):

- `auto`: graphemes, Arabic grouped into words (unchanged behaviour).
- `word`: whitespace-separated words animate as one piece, every script; whitespace is its own
  piece. Numeric mode still keeps a shared non-digit prefix/suffix (`SAR `) in place.
- `whole`: the entire old text leaves and the entire new text arrives. Direction is still
  resolved from the numbers, so `numeric` + `whole` rolls the whole value up/down. The
  "numeric over several lines → fade" fallback doesn't apply to `whole`.

Native prop `contentTransitionUnit`; segmentation in both plan files takes the unit; Android
captures old rects for the unit's segments plus the whole text. Fixtures: the mode column
accepts `mode:unit` (28 rows). Parity case `transition-blur-whole`. Example: `unit` switch in
the settings card.

## Scrubbing performance fix — done

Found in Malaa (investment calculator chart scrub, 4 animated texts): with `blur` the UI
dropped from 60 to ~5 FPS over ~10 s and RAM grew ~270 MB. Cause: leaving segments restarted
their 0.15 s "hurry" on every change, so with a change every frame they never finished; the
pile, and the per-change work of re-animating it, grew without bound.

Fixes (both platforms):
- A segment hurries out once; ended or invisible (opacity ≤ 0.01) segments are removed
  immediately; leaving segments are capped (1 per current segment on Android, 2 on iOS,
  minimum 8).
- Kept segments with the same glyphs and colour reuse their layer/node instead of being
  redrawn; segments already at rest get no animation; only segments whose timeline changed
  are re-animated (iOS).
- iOS: sharp glyph images cached (keyed by glyphs, attributes, canvas and sub-pixel offset),
  both image caches bounded by bytes (6 MB each) instead of entry count.
- Android: no snapshot of the old text while a transition runs (the segments are the old
  text); no per-frame list allocations.
- Android blur: every `RenderEffect` is an offscreen pass, so per-segment blur meant ~100
  passes per frame while scrubbing 4 texts. Blur is now quantised to 4 levels (like iOS) and
  segments are grouped per level into one `RenderNode` per level that carries the effect: at
  most 3 blur passes per text per frame. Benchmarked (3 rounds each): per-segment blur with or
  without compositing layers, quantised or not, all ~38–42 ms median frame; grouped ~31–34 ms;
  `none` ~24–29 ms.
- Mistakes made and reverted on the way: dropping blur from hurrying segments (blur snapped
  to sharp each frame while sliding) and a cap of 1 leaving segment per character (visible
  segments popped). Hurrying segments keep their normal blur; the cap is 2 on both platforms
  and evicts the most faded first.

Stress card in the example (4 texts changing every frame, 20–30 s):

| | Memory | CPU / frames |
|---|---|---|
| iOS before (blur) | +160 MB in 20 s, still rising | ~92% CPU |
| iOS after (blur) | flat | ~48% CPU |
| iOS `none` | flat | ~50% CPU |
| Android grouped blur | flat | p50 31–34 ms, ~1.3% janky |
| Android `none` | flat | p50 24–29 ms, ~0.2% janky |

(Simulator/emulator, debug builds; the emulator is noisy, so compare medians of several runs.)

## `roll`, `stagger`, `scope`, `minInterval` — done

`roll` is a fourth content transition, made for values that change quickly (chart scrubbing,
slider dragging), measured from a banking-app reference video. `numeric` is unchanged.

```ts
contentTransition="roll"
// ≡ { type: 'roll', direction: 'up', duration: 200, stagger: 30, unit: 'auto', scope: 'all' }
```

- **Look** (motion table, both timing files): rise 0.25 × line height (≈ 0.3 em), no shrink,
  blur 0.2 × numeric's. Leaving glyphs go up and fade, arriving ones rise from below. Same
  spring; at 200 ms a segment is ~90% settled after 125 ms.
- **Plan**: numeric's segmentation and slots (shared non-digit prefix/suffix, the rest aligned
  from the trailing end), caps and fallbacks. `scope` (later opened to every type) picks what is replaced on a
  change: `all` (default) every slot, unchanged ones too; `numbers` every slot but the shared
  prefix/suffix (`SAR ` stays put); `changed` only what changed (numeric's diff).
- **`stagger`** (ms, every type; default 0, 30 for roll): each changed position starts
  `index × stagger` after the first changed one, in logical order (unchanged positions in
  between count). A removed segment and its replacement share an index. The spread is capped
  at 300 ms by shortening the step. The index is computed in both plan files (`staggerIndex`)
  and checked by the fixtures' last column (43 rows).
- **Retargeting with stagger**: a staggered leave is a pending leave (the segment carries on
  until its turn; it no longer follows its slot when the width changes, see "Leaving segments
  never move sideways" below). On a new change, segments that
  have started leaving hurry out; ones still waiting keep their schedule; kept ones re-aim at
  once. An arriving segment replaced before it showed (still waiting, or fainter than
  `takeoverOpacity`, roll only: 0.9) hands its timeline to its replacement.
- **Throttle** (later: every type with scope `all` / `numbers` too): a change that arrives before the previous roll has landed is held
  back; one roll to the latest text runs when the wait is up, and the last change is always
  shown. Wait: `minInterval` ms (`0` = off), by default the roll's stagger spread +
  0.65 × duration (≈ 130 ms for one digit, 350–450 ms for a whole amount). Tried first without
  it and with a fixed 130 ms: every digit was permanently mid-roll and pale while scrubbing.
- Native props added: `contentTransitionStagger`, `contentTransitionScope`,
  `contentTransitionMinInterval`.
- Example: `roll` + stagger / scope / min interval rows in the settings card, a chart-scrub
  demo (drag or "Auto scrub"), "Auto drag" on the slider demo, deep-link query for settings,
  `only=` and `autorun=1`. Parity cases `transition-roll` (width change) and
  `transition-roll-mask`.

Verified: fixtures 43/43 on iOS and Android; parity 27/27 identical and self-test 27/27
detected on both; frame sheets of auto scrub on iOS (clean separate waves, label stays with
`numbers`, width change slides). Not measured yet: frame pacing and memory against `none`
(stress card, both platforms), and Android frame sheets with the final throttle.

## `reveal` and `transitionKey` — done

### `reveal`

```tsx
<AnimateableText text={amount} reveal="roll" contentTransition={{ type: 'roll', stagger: 40, duration: 300 }} />
<AnimateableText text={title} reveal={{ type: 'blur', unit: 'word', stagger: 40, delay: 300 }} />
```

- Native props: `revealType`, `revealDuration` (ms), `revealDirection` (`up`/`down`),
  `revealUnit`, `revealStagger` (ms), `revealDelay` (ms). JS defaults: as `contentTransition`'s
  per type (`roll`: 200 ms, stagger 30), direction `up`, delay 0. Web: ignored.
- **When:** once per mounted view, the first time it shows non-empty text: on mount with text,
  or on the first `'' → text` change after mounting empty. That first show uses `reveal`, not
  `contentTransition`, whatever `transitionKey` says. Later changes use `contentTransition`.
  With `reveal` `'none'` (default) nothing changes: `'' → text` after mount is an ordinary
  change (runs `contentTransition`, subject to `transitionKey`), and the mount itself is instant.
- **Look:** every segment arrives from nothing with the type's arriving motion (roll: rises
  0.25 × line height from below, fades in, light blur), staggered in logical order from the
  first segment, after `delay`. The plan is `revealPlanForText:` / `TextTransitionPlan.reveal`:
  the plan from empty text (every segment inserted, numeric/LCS/whole agree), checked by the
  `reveal:<type>[:unit]` fixture rows (old text `∅`). Truncated (`numberOfLines`) or scaled
  (`adjustsFontSizeToFit`) text falls back to a whole-text fade-in; multi-line text reveals per
  segment.
- **Where it starts:** iOS mounts (`finalizeUpdates`) before the view is in a window, so the
  reveal is pending (RN's text view hidden) until `didMoveToWindow`. Android starts it on the
  first draw. Either way it plays when the text first appears on screen.
- **Changes during a reveal**: allowed ones retarget like any change (waiting segments keep their
  schedule and hand it to their replacements; nothing snaps). Ones that may not animate
  (`transitionKey` unchanged, or `contentTransition` `'none'`) land it: the reveal's look, no
  delay, and it still ends when it would have (see "transitionKey: land and stop"). The reveal
  never holds changes back (no roll throttle).
- **Delay:** a change during the delay doesn't cut it short: no segment arrives before the
  reveal's delay is over (`_arrivalsNotBefore` / `arrivalsNotBeforeMs` in the animators). Found
  in a recording: an update at 100 ms with a 300 ms delay first started the reveal at ~150 ms.
- Reduce Motion (iOS) / animator scale 0 (Android): shown instantly. Accessibility gets the text
  immediately (only RN's text subview is hidden; the paragraph view's label is the text).
  Recycling (`prepareForRecycle` / `prepareToRecycleView`) resets "already revealed" and cancels
  a running or pending reveal.

### `transitionKey`

```tsx
<AnimateableText text={isHidden ? '*****' : amount} transitionKey={isHidden} contentTransition="roll" />
const animatedProps = useAnimatedProps(() => ({ text: …, transitionKey: hidden.value }));
<AnimateableText text={label} transitionKey={[isHidden, currency]} contentTransition="roll" />
```

Like SwiftUI's `.animation(_:value:)`. Top-level prop (not inside `contentTransition`):
`string | number | boolean | null | undefined`, or an array of those (compared like a React
dependency array).

- **Rule:** without a key (`undefined`, or `null` at the top level), every text change runs
  `contentTransition` (unchanged behaviour). With a key, a text change animates only if the key
  differs from the key at the previous text change. A key change without a text change therefore
  arms the next text change: key-then-text in separate commits animates. Text-then-key in
  separate commits can't animate (the text change sees the old key; the key change arms the
  next text change instead). Set both in the same update: as props in the same render, or
  returned together from the same `useAnimatedProps`. Native compares the key at change time,
  so it doesn't matter which path the text took.
- **From rest** a change that doesn't animate swaps instantly: no layers/nodes, no roll throttle
  hold. **While a transition is still running**, such a change *lands* it: re-aims it at the new
  text and keeps its end (see "transitionKey: land and stop" below; this used to retarget like
  an allowed change, which chained one roll into the next for as long as changes kept coming).
- **Encoding:** the raw prop value is normalised natively (C++ `TransitionKey.h` from the
  `RawValue`/`folly::dynamic`; Android `TransitionKey.kt` from `Dynamic`), so it works from
  `useAnimatedProps` on the UI thread too. JS passes the value through unchanged. Canonical
  string, same on both platforms (`fixtures/transition-keys.tsv`, 28 rows): `null` (also
  `undefined` inside an array), `true`/`false`, integral numbers as decimal integers (`1` and
  `1.0` equal, `-0` is `0`), other numbers as `0x` + the IEEE-754 bits, `"strings"` with `\` and
  `"` escaped, `[arrays]` (nested arrays work), objects (not supported) all `{}`. So `1`, `"1"`
  and `true` are different keys. On Android, if RN sends diffed props from C++
  (`getDiffProps`), Java sees C++'s canonical string; it re-encodes it as a string, which is
  still equal for equal keys.
- **Where:** whether a change may animate and what it does are pure functions in the plan files
  (`changeAnimatesWithMode:` + `decisionForChangeThatAnimates:` / `TextChangeDecision`), checked by
  `fixtures/text-change-decisions.tsv`; the views act on the decision (iOS `textMayHaveChanged`,
  Android `prepareForTextChange` + `onDraw`).
- Native prop: `transitionKey` (also in `validAttributes` and Reanimated's
  `addWhitelistedNativeProps`).

### Verification

- Fixtures: plan 53/53 (10 new `reveal:` rows) and keys 28/28 on iOS (macOS build) and Android
  (JVM).
- Parity: 27/27 identical, self-test 27/27 detected, iOS (iPhone 18 Pro sim, iOS 27.2) and
  Android (Pixel 10 Pro XL emulator).
- Frame sheets (both platforms, `only=key&autorun=1`): hide → `*****` rolls on all three nodes,
  the decimals node rolls out to `''` and back in, show rolls back, value changes while visible
  swap instantly (both paths), key-then-text (150 ms apart) rolls, the array key rolls only on
  currency changes. Reveal (`only=reveal&autorun=1`): on mount, empty → load, update at 100 ms
  (retargets, no snap), delay 300 ms (first ink ~316 ms after mount; 1.03 s for empty → load).
- Stress card, 30 s: iOS RSS flat (blur 500 → 458 MB, ~50% CPU; none 469 → 456 MB; roll
  483 → 454 MB). Android PSS flat (310–324 MB), 3 alternating runs: frame p50 blur 53/44/42 ms,
  none 31/31/30 ms (slower than the earlier 31–34 / 24–29 ms on both, emulator noise likely;
  nothing per frame changed).
- Not run: an iOS 18 simulator (no runtime installed), a physical device.

### Example

- `transitionKey: hide / show` (`only=key`): Malaa's config `{ type: 'roll', stagger: 40,
  duration: 300 }`; (1) `text` + `transitionKey` props, (2) integer + decimals from
  `useAnimatedProps` returning `{ text, transitionKey }` (decimals `'' ` while hidden), (3)
  `transitionKey={[isHidden, currency]}`. Hide/Show, Change value (instant), Auto change,
  "key, then text" (key first, text 150 ms later), currency switch. `autorun=1` steps through
  hide, show, change ×2, key-then-text hide/show, currency, change, currency (1.3 s apart).
- `reveal` (`only=reveal`, `reveal=<type>`, `revealDelay=<ms>`): Remount, Mount empty then load
  (700 ms), Remount + update at 100 ms; type and delay switches. `autorun=1` cycles the three
  mounts every 2.2 s.

### Running parity

```bash
cd example
npx expo start --dev-client --port 8095
node scripts/parity.mjs --platform ios --device <simulator udid>
node scripts/parity.mjs --platform android --device <adb serial>
node scripts/parity.mjs --platform ios --device <simulator udid> --selftest
```

`--pageSize 1` for the largest accessibility sizes. Screenshots and diffs land in
`example/parity-output/` (git-ignored).

## `contentTransition` delay and "leaving segments never move sideways" — done

### `delay`

```tsx
// Malaa's split amount: decimals start where the integer's wave ends.
<AnimateableText animatedProps={integerProps} contentTransition={MONEY} reveal={MONEY} />
<AnimateableText
  animatedProps={decimalProps}
  contentTransition={{ ...MONEY, delay: followingDelay(integerPositions) }}
  reveal={{ ...MONEY, delay: followingDelay(integerPositions) }}
/>
// followingDelay(n) = n × min(40, 300 / (n − 1)): the integer's n positions with its capped step.
```

- `contentTransition.delay` (ms, every type, default 0), same meaning as `reveal.delay`: the
  whole schedule (leaving, kept and arriving positions, with their stagger) starts `delay` after
  the change. The old text stays on screen meanwhile: from rest the segments are set up at once
  (old text visible, new text invisible and waiting), so RN's text view is hidden during the
  delay. Native prop `contentTransitionDelay`; web ignores it.
- **A change during the delay joins the pending transition**: it re-aims at the newest text and
  keeps the original start (same rule as a change during the reveal's delay). Implemented in
  the animators: every position's schedule counts from a base time, which is `now + delay`, or
  the running transition's start if that is still in the future (`_transitionStart` /
  `transitionStartMs`, replacing the reveal-only `_arrivalsNotBefore`). A change that arrives
  after the start retargets as before and gets its own delay (each animating change is
  delayed, so two nodes keep their wave on a retarget too).
- Kept segments: ones at rest start their slide at the base time (they sit still during the
  delay); ones already moving re-aim at once; ones still waiting for their start keep it. A
  kept segment waiting for a delayed start is visible, so "waiting" (an invisible arrival, the
  only kind that is dropped or handed over on a retarget) now also requires an invisible start
  look.
- **`transitionKey`**: a change that doesn't animate ignores the delay. From rest it is instant
  (unchanged). If the running transition is still in its delay it joins it (keeps the start, so
  nothing snaps and the newest text is what lands); otherwise it lands it (re-aims, keeps its
  end; see "transitionKey: land and stop").
- **Roll throttle**: a change while the transition is still in its delay is never held (nothing
  has moved yet; it re-aims instead). The automatic wait (stagger spread + 0.65 × duration) and
  an explicit `minInterval` count from the transition's start, i.e. after its delay.
- Reduce Motion / animator scale 0: instant, as before. The first show is `reveal`'s.
- Text going back to the on-screen value during the delay is not special-cased: at the start,
  the old text leaves and the same text arrives (consistent with the neighbour node's wave).

### Leaving segments never move sideways

Found in Malaa: with `roll` (scope `all`), `1,234.55 → *****` piled glyphs up (`34.55,2`): old
digits still waiting for their stagger turn slid left into the narrower new slots before
leaving (the "waiting leave follows its slot" rule). Unhide had a milder version (stars spread
out while the digits arrived). Now, matching the banking-app reference:

- A leaving segment, including one still waiting for its turn, keeps its x from the moment it
  is told to leave (`hasFixedX` / `fixedTranslateX`) and only rises/fades there. The view-offset
  shift (the view moved under the text) still applies, so it stays put on screen.
- Arriving segments arrive straight at their final x. Kept (unchanged, not replaced) segments
  still slide to their new x.
- The slot-following block was removed from both animators.
- First recording after that (chart auto-scrub): getting narrower was clean, but getting wider
  (`597.15 → 1,745.31`) drew new digits at their final x over old digits still waiting for
  their turn (`1,7455` for a few frames). Rule added: a waiting leave starts no later than the
  first arrival that lands on it on screen (horizontal overlap > 30 % of the narrower glyph, same
  line; `overlapsOnScreen`). Each glyph's own leave still starts from its own x; the wave
  becomes left-to-right on screen.

### Two nodes as one wave: `staggerOffset` / `staggerTotal`? — not added

The 300 ms cap only shortens a node's step when its own spread would pass 300 ms (with
`stagger: 40`, from 9 positions on). Below that, `delay = positions × 40` on the second node is
exact. Above it, the consumer can get the same result with today's API: compute one step for
the whole wave, `step = min(40, 300 / (totalPositions − 1))`, pass `stagger: step` to both nodes
and `delay: integerPositions × step` to the second (the first node's own spread then never hits
the cap). `staggerOffset` + `staggerTotal` would only move this arithmetic into native code
(two more props on both platforms) and still need the consumer to count the positions (which
change between visible and masked text), so it isn't worth it now. Cross-view coordination (a
shared wave id) would remove the counting but needs a native registry: not worth it for one
screen.

### Verification

- Fixtures: plan 53/53 and keys 28/28 on iOS (macOS build) and Android (JVM). The plan didn't
  change (delay and the leave rules live in the animators).
- `tsc`: root clean; example 12 errors (the known ones, none new).
- Parity (final build): iOS 27/27 identical (3 of 4 runs; one run was 26/27 and its output was
  overwritten before the case could be identified; machine load average ~150 from an unrelated
  process, `--dwell 7000` needed for the screenshots to keep up), self-test 27/27 detected (no
  blank crops). Android 27/27, self-test 27/27.
- Frame sheets, iOS and Android (`only=key&autorun=1`): hide `1,234.55 → *****` without glyph
  pile-up (old digits rise/fade where they are); show; 2a's decimals start after the
  integer's wave (hide, show, roll value, reveal) while 2b's start with it; row 4 (`delay: 300`)
  with a second change 120 ms later holds the old value, then rolls once straight to the newest
  one. Chart auto-scrub (roll) with width changes in both directions is clean on both platforms.
- Stress card, 30 s: iOS RSS flat (blur 238 → 206 MB, ~44 % CPU; none 214 → 152 MB; roll
  218 → 208 MB). Android PSS flat (343–352 MB); 3 alternating runs, frame p50 blur 46/48/48 ms,
  none 31/32/31 ms.
- Known limitation: a delayed node next to one that gets wider (2a on a rolled value change
  `987.65 → 15,374.30`) keeps its old text at its old screen x during the delay, so the wider
  neighbour's new digits draw over it until it leaves. Malaa isn't affected (value changes
  there don't animate; hide makes the integer narrower; on show the decimals have no old text).

## `transitionKey`: land and stop — done

Found in Malaa: chart/slider numbers use `transitionKey={isHidden}`, so only hide/show should
animate. Hide/show (or the reveal), then drag the chart while that roll still plays: every chart
value kept rolling for the whole drag. Cause: a change whose key didn't change still *retargeted*
the running roll like an allowed change. With roll's automatic `minInterval` it was held, and when
the wait was up the held change started a **new** full transition; the next value (~16 ms later)
was held again, and so on: one animation chained into new ones while updates kept coming. The
"reveal + contentTransition `none`" path chained the same way (Android also started a new
transition when the running one had finished between `prepareForTextChange` and the draw).

### Rule

A change that may not animate (`transitionKey` set and unchanged, or contentTransition `'none'`)
never **starts** a transition, directly or later through a held change. What a change does is one
pure function on both platforms (`decisionForChangeThatAnimates:` / `TextChangeDecision.decide`,
fixtures `fixtures/text-change-decisions.tsv`, 40 rows):

| | nothing running | in its delay | running, a change held | running | running, within `minInterval` |
|---|---|---|---|---|---|
| may animate (no key / key changed) | `start` | `join` | `hold` | `start` | `hold` |
| may not animate | `instant` | `join` | `hold` | `land` | `land` |

- `start` (as before): contentTransition with its own clock (stagger wave, delay), retargeting a
  running transition. `join` (as before): the transition still in its delay is re-aimed, keeping
  its start; a change that may not animate joins with the running transition's settings (e.g. the
  reveal's) and is also clamped to its end (below). `hold` (as before): roll throttle.
- **A held change is an allowed one.** Changes that may not animate and arrive while it is held
  become part of it: the segments keep showing the old text, and the held transition runs once,
  to the latest text, when the wait is up (its normal length). Nothing else starts.
- `land`: re-aim the running transition (a change or the reveal) at the newest text and **keep its
  end**. The animators (`transitionFrom:… lands:YES` / `TransitionOptions.lands`):
  - use the running transition's settings and direction (a reveal keeps the reveal's look; the
    plan's own direction is ignored), with scope `changed` (only positions whose text changed are
    replaced) and no stagger, delay or minimum interval; `_transitionStart` / `transitionStartMs`,
    the stagger spread and the throttle clock (`_nextTransitionTime` / `nextRetargetMs`) are left
    alone;
  - don't hurry leaving segments (they keep their schedule: the original wave lands as planned);
  - **replace the glyph, not the motion**: each changed position's new glyph takes over the
    timeline of the segment it replaces, whatever its opacity: still waiting for its stagger turn
    → keeps that schedule; arriving → carries on with the same rise (same start, duration, look);
    landed, or less than 50 ms from landing → at rest at once (as after the transition); a kept
    segment sliding → from where it is, landing when it would have. The old segment's leaving
    partner keeps its schedule (or leaves when its replacement arrives, as before);
  - new positions (the text got longer) arrive at once, removed positions leave at once, kept
    positions that move (width change) slide, all from where they are now;
  - finally **clamp** every timeline to the running transition's end (`_endTime` / `endMs`, the
    scheduled finish): a segment still waiting keeps its start and settles/leaves faster, one in
    motion re-aims from its current look over the time left, and with less than 50 ms
    (`kMinLandWindow` / `MIN_LAND_WINDOW_MS`, 3 frames) left it is shown at rest at once (a
    leave is removed). So the end never moves later: an animation never lasts longer than the
    one that was triggered, however many changes arrive during it.
- Once it has landed RN's text is shown again and later changes swap instantly (`instant`).
- Never stale, never a snap: segments always show the newest text (RN's hidden text view has it
  too), and at the end everything is at rest on it. The only "instant" changes mid-wave are
  glyph swaps in slots that had already landed, the same thing a change does after the end.
- Reveal + contentTransition `'none'`: changes during the reveal land it (keep the reveal's look
  and end), then swap instantly. Changes during the reveal's delay join it, as before.
- Allowed changes are unchanged (including hold / `minInterval`). With no key and a roll, a chart
  scrub still rolls in throttled waves.

### Example

`only=burst` ("transitionKey: burst during a roll"), Malaa's money config: A
`useAnimatedProps({ text, transitionKey: hidden })` with a burst of value changes every frame for
2 s (UI-thread frame callback, deterministic values); C the same without the burst (control: when
the roll lands); B no key + burst (rolls and throttles); D reveal with contentTransition `'none'`
+ burst. Buttons Hide / Show + burst / Reveal + burst / Burst only; `autorun=1` cycles hide (1.2 s),
show + burst (3.2 s), reveal + burst (3.2 s).

### Verification

- Fixtures: plan 53/53, decisions 40/40, keys 28/28 on iOS (macOS build) and Android (JVM).
- Recordings (Android, Pixel 10 Pro XL emulator, `only=burst&autorun=1`, per-frame ink bounds
  and faint-column counts of each row; `scratchpad` tools, not in the repo): show + burst, A and
  the control C start moving on the same frame (5.894 s) and are at rest on the same frame
  (6.234 s); reveal + burst, both 1.498 → 1.871 s. During the rest of each 2 s burst (≈ 75 frames)
  A has 0 frames off its rest band (every change instant). B keeps rolling in ~300 ms waves; D
  lands with the reveal, then swaps instantly. Chart auto-scrub (roll, no key) still rolls in
  separate throttled waves.
- Parity (Android): 27/27 identical, self-test 27/27 detected.
- Stress card, 30 s, Android, 3 alternating runs: PSS flat for blur (327→327, 341→333, 365→339 MB)
  and none (324→327, 336→333, 339→334 MB). `roll` (no key, so the unchanged allowed-change path)
  grows: 328→357 and 337→361 MB in 30 s, 339→409 MB in 90 s, all native heap; a forced GC doesn't
  return it, leaving the screen does. **HEAD (before this change) grows the same** (302→372 MB in
  90 s), so it predates land-and-stop; open item, not investigated yet. Frame times followed
  machine load (load average 14–43), not the mode.
- Not verified on iOS devices: the simulator was held by another session, so the iOS build was
  only compiled (`expo run:ios` succeeded) and the plan/decision fixtures run on macOS. Still to
  do on iOS: burst recordings, parity ×3 + self-test, stress memory.
- Root `tsc` clean; example 12 errors (the known ones, none new).

## Empty old text (`'' → text`) on Android — done

Found in Malaa: a hide toggle without `transitionKey`. The decimals node shows `''` while hidden
and `.89` when shown (`contentTransition={{ type: 'roll', duration: 300, stagger: ~13.6, delay: 123 }}`,
next to an integer node). iOS rolls `.89` in as part of the integer's wave; Android showed it at
once, before the integer moved.

- **Cause:** Android's `prepareForTextChange` captures the old text before RN replaces it, and
  bailed (`cancelTransition()`, instant swap) when the view had no width or no `Layout`. A view
  showing `''` has width 0, so `'' → text` never animated. (`text → ''` was fine: the old text
  has a width; the view only loses it afterwards.)
- **Fix (Android only):** an empty old text has nothing to capture. `prepareForTextChange` now
  records it as an empty `OldText` (no node, no rects) whatever the view's width or `Layout`,
  and the change goes through the normal decision/plan path: every segment inserted (the same
  plan as iOS; fixture rows `roll ∅ → .89`, `.89 → ∅`, scopes `numbers`/`changed`), drawn from
  the new `Layout` on the first draw after RN applied it, with `delay` and `stagger`. Non-empty
  old text with no width/`Layout` still swaps instantly, as before.
- **iOS:** no change needed. Snapshots come from RN's text storage and the committed layout
  metrics, which work with a zero-width frame on either side; the layer doesn't clip.
- No API or native prop change. Example card `only=empty&autorun=1` (`EmptyTextDemo`): integer +
  decimals, no key, decimals `'' ↔ .89` with `delay` = the integer's positions × step (200 ms),
  props and `useAnimatedProps` rows; toggles every 1.5 s.
- Verified: fixtures (iOS plan 59/59, decisions 40/40, keys 28/28; Android JVM suites pass); iOS
  recording of `only=empty&autorun=1`: `.89` starts rolling in +202–217 ms after the integer
  (delay 200 ms; 16.7 ms frames) and rolls out ~+170–200 ms after it; iOS parity 27/27, self-test
  27/27. **Not yet verified on the Android emulator** (held by another session): recording,
  parity, stress memory. The Android app is built with the fix.

## Blur group bounds clipped leaving glyphs on Android — done

Found while verifying the empty-text fix: on Android, `.89 → ''` (roll) cut the leaving `9` with a
hard vertical edge; the `8` next to it was whole.

- **Cause:** blurred segments are drawn through one `RenderNode` per blur level that carries the
  `RenderEffect`, and an effect only renders inside its node's bounds. Those bounds were the
  view's *current* size plus `3 × maxBlur + height`. Leaving segments keep their old x (fixed-x
  rule), so after a change that shrinks the view by more than about a line height + blur
  (`→ ''` is the worst case: width 0), whatever was farther right was cut as soon as it entered
  a blur level, and roll's leave blurs in as it fades. Pre-existing, not caused by the
  `'' → text` fix.
- **Fix (Android only):** each level node is positioned at the union of where its segments are
  drawn this frame (node bounds after translation, including `fixedTranslateX` and the vertical
  drift, and scale about the pivot), plus `3 × maxBlur`. No per-frame allocation (one reused
  `RectF`); still one `RenderEffect` per level. Usually tighter than before (the old bounds
  always spanned the view plus a line height on every side). Other clipping checked: segment
  nodes carry their own padded bounds and move with their translation, the old-text node and
  the view don't clip (`clipToBounds = false`; RN's `ReactViewGroup` sets `clipChildren = false`;
  `onDraw` skips `ReactTextView`'s overflow clip while a transition draws).
- **iOS:** no change needed. Blur is pre-rendered into each segment's own image (canvas padded
  for blur), the container layer has `masksToBounds = NO` and the paragraph view doesn't clip
  (`overflow` visible), so nothing depends on the view's current width.
- No API or native prop change.
- Verified (Pixel 10 Pro XL emulator under heavy host load, load average 27–58): `.89 → ''`
  (both rows of `only=empty`), `1,234.55 → *****` (`only=key`) and chart auto-scrub with width
  growth/shrink (`blur` and `roll`) show no hard clip edge on any leaving or arriving glyph; iOS
  same scenarios, no clip. Parity 27/27 + self-test 27/27 on both platforms. Fixtures pass.
- Stress memory (Android, 30 s, 3 alternating runs): flat for blur (PSS 324→316, 318→318,
  319→320 MB; native 165→165, 164→166, 165→167) and none (315→313, 318→314, 320→316; native
  163→161, 164→162, 165→162).
- **Roll still grows** (native, linear): 165→184 MB native in 30 s; 189→220 MB native,
  351→377 MB PSS in 90 s (peak 219/384). **Cause found:** `Segment.partner` is never cleared.
  An arriving segment points to the segment it replaced, which points to the one *it* replaced,
  and so on, so while changes keep arriving (the transition never ends) every generation's
  `RenderNode` (and the old-text node its display list draws) stays reachable. Roll with scope
  `all` replaces every segment on every change, so it grows fastest. Experiment: clearing
  `partner` in `leave()` (it is only read on arriving segments) → 90 s roll 138→147 MB native
  (143→147 after the first 10 s), PSS 288→296 (peak 304), at a similar frame count. Not applied
  here (separate change). iOS doesn't have it: `JBTextSegment.partner` is `weak`, which is the
  equivalent of the fix. **Fixed:** see "Roll memory growth and lost glyphs on shrinking text" below.
- Seen in both builds (with and without this fix), not a clip: on the key card's
  "key-then-text hide" step, row 3 (`SAR 1,234.55 → *****`) loses the `55` and the middle
  digits before the left ones leave. Whole glyphs disappear, with no edge. **Cause and fix:** the
  leaving cap, see the next section.

## Roll memory growth and lost glyphs on shrinking text — done

### Android: replaced generations stayed reachable (`partner`)

- **Cause** (found in the previous section): `Segment.partner` (an arriving segment → the leaving
  segment it replaces) was a strong reference that was never cleared. Each leaving segment had
  been an arriving one and still pointed to *its* partner, and so on, so while changes kept
  coming (the transition never ends) every generation's `RenderNode`, and the old-text node its
  display list draws, stayed reachable. Roll with scope `all` replaces every segment on every
  change, so it grew fastest.
- **Fix (Android only; iOS's `partner` is `weak`, and now also cleared in `leave:`):**
  - `leave()` clears `partner` (only arriving segments read it).
  - `releaseStalePartners()` drops a current segment's partner once that partner is no longer in
    `leaving` (ended, invisible, hurried out, fitted out by a landing change, or cut by the cap),
    i.e. exactly when iOS's weak reference would become nil. Runs at the end of `retarget` and
    when `draw` prunes finished leaves.
  - A blur-level group node with no segments in a frame discards its display list (it would
    otherwise keep last frame's segments alive through its recording).
  - When a transition ends (the frame where RN's text is drawn again), `Transition.release()`
    discards every segment and group node's display list, so their native memory and the
    old-text node go now, not at the next GC. Only from `onDraw`, where the new recording no
    longer references them (never from `cancelTransition`, whose old recording may still be
    on screen).
  - Other references checked: `OldText.node` is only reached through segment display lists;
    `heldChange` never holds a captured node (retargets use `node = null`); `pendingChange` is
    consumed on the next draw and cleared on detach; `blurEffects` is keyed by radius (bounded).
  - Behaviour unchanged: `partner` is still read (takeover, land, delay join) while it is on
    screen, and a partner that has gone could not be affected by `leaveAt` anyway.
- **Measured** (Pixel 10 Pro XL emulator, host load average 24–42): stress card, roll, 90 s:
  native PSS 144 → 146 MB (alloc 147 → 152), total PSS 290 → 294 MB, samples every ~8 s rise by
  < 1 MB per 10 s (before: native 189 → 220, PSS 351 → 377 MB). 30 s, 3 alternating runs
  (native PSS start → end, total PSS): blur 147→150, 153→156, 158→161 (302, 313, 322 MB); none
  148→148, 154→154, 160→160; roll 154→152, 160→158, 162→163. Blur 90 s: 161 → 161 MB native,
  326 → 328 MB PSS (flat after the first sample). Frame p50 (gfxinfo): none 77–85 ms, roll
  150 ms, blur 300 ms, following the host load. The idle baseline creeps ~1–2 MB per screen
  cycle in every mode (`none` too), so it isn't the animator.

### Both platforms: the leaving cap cut whole glyphs of a text that gets shorter

- **Symptom:** key card row 3, `SAR 1,234.55 → *****` (roll, scope `all`, stagger 40): the `55`
  vanished at once, before `SAR` had started to leave. Happens on every hide of that row (plain
  hide too, not only "key, then text"); it is not the overlap rule, the hurry or `transitionKey`.
- **Cause:** the leaving pile is capped at `max(8, 2 × current segments)`, i.e. from the *new*
  text: `*****` → 10, but this change alone sends 12 segments out. Leaves that wait for their
  stagger turn are fully opaque, so "drop the most faded first" was a tie and dropped two opaque
  glyphs: Android the last two (`55`, stable sort, removed from the end), iOS (same cap) whichever
  `sortUsingComparator:` put first (unstable; expected `SA`).
- **Fix (both platforms, same rule):** the cap is `max(8, 2 × max(current segments, segments this
  change sends out))` (`_leftByThisChange` / `leftByThisChange`, counted in `leave`). Still
  bounded by the text length. Ties drop the oldest: iOS sorts with `NSSortStable` ascending and
  drops from the front; Android `sortBy` ascending and drops from the front (was descending,
  from the back, i.e. the newest).
- No API or native prop change. No plan change (the cap lives in the animators), so no fixture
  row; covered by the key card (row 3 hide) and the stress cards.
- Verified on Android: before (old build) `SAR 1,234.` with the `55` gone in the first frames;
  after, hide / show / key-then-text hide keep every glyph until its turn
  (`4.55`, `.55` still there while the stars arrive). Chart auto-scrub (roll), the burst card
  (keyed row lands, then instant) and the empty card (`'' ↔ .89`) unchanged. Android parity
  27/27, self-test 27/27; fixtures pass on both platforms.
- **iOS: compiled only** (`xcodebuild` for the generic simulator succeeded); not run on a
  simulator (it was in use by another session). Still to do on iOS: key card row 3 hide
  recording (expect `SA` no longer dropped at once), parity + self-test.

## Fallbacks only when RN truncates or scales — done

**Why.** Malaa's chart Y-axis labels (`183.2K` in a ~37 dp column) used `numberOfLines={1}
adjustsFontSizeToFit`; either prop sent every change to the whole-text fade. Without them the
label wraps on a Samsung S23 (`K` on line 2) and numeric's line-count rule fades it again, so
the labels didn't roll on Android while iOS rolled them.

**Rule (both platforms).** A change cross-fades the whole text only when RN's layout of the old
or the new text shows it must:

1. truncated (old or new) → whole;
2. `adjustsFontSizeToFit` and a scale ≠ 1 (old or new; |scale − 1| < 0.001 counts as 1) → whole;
3. `numeric` / `roll`, unit not `whole`, a change (not the reveal), old or new over more than one
   line → whole (unchanged);
4. otherwise per segment (stagger, delay, scope, throttle as usual).

`numberOfLines` is not an input: `numberOfLines={1}` + a label that fits = one line, not
truncated = roll. The reveal uses the same function with old text `∅`.

**Scale: "unscaled" rather than "same scale".** Considered: per segment when both texts have
the same scale. iOS's scale is continuous (RN's `scaleFontSizeToFitSize:` binary search), so two
different texts practically never share one, while Android's is in whole pixels and often would:
the platforms would behave differently. Scale 1 on both sides means the same thing everywhere.

**Detection (never our own layout).**

- iOS (`snapshotOf:`, the text storage RN draws with, after `processTruncatedAttributedText:`):
  truncated = glyphs outside `glyphRangeForTextContainer:` (lines past `maximumNumberOfLines`
  with `clip`, or later paragraphs), or a line with `truncatedGlyphRangeInLineFragmentForGlyphAtIndex:`
  (the ellipsis), or a line's used rect wider than the container (`NSLineBreakByClipping`).
  Scale = largest font point size in the text storage (RN scaled it in
  `_textStorageAndLayoutManagerWithAttributesString:`) / largest in the attributed string
  (requested), only with `adjustsFontSizeToFit`. `JBTextSnapshot.truncated` / `fontScale`.
- Android: truncated = `lineCount > maxLines` (TextView's `maxLines` = RN's `numberOfLines`), an
  ellipsis on a line (`getEllipsisCount`), a line wider than the layout, or the last line ending
  before the text does (lines left out). Old text: from the old `Layout` in
  `prepareForTextChange` (before RN replaces it); new: the `Layout` in `onDraw`. Scale = largest
  `AbsoluteSizeSpan` size in the layout's text / the one RN requested: `setSpanned` (overridden)
  records it from the fresh, unscaled `Spannable` RN builds for every state update (the old
  text's from the update before). RN fits the font size in `ReactTextView.onDraw`, *after* our
  `onDraw` read the new `Layout`, so with `adjustsFontSizeToFit` and a change (or reveal, or held
  change) to decide, `fitFontSizeLikeRN()` lets RN's `onDraw` run first into a throwaway
  `RenderNode` recording. (Before this the whole-text fade drew the unscaled new layout and
  snapped to the scaled one at the end.) `maxLineCount` (read from props) is gone.

**API / native props.** Unchanged.

**Tests.** `fixtures/text-fallbacks.tsv` (41 rows: kind, type[:unit], adjustsFontSizeToFit,
old/new layout as `<lines>[t][@scale]`, expected), run by `tests/ios/TextFallbackTests.mm` and
`TextFallbackTest.kt` from `scripts/test-transition-plan.sh`.

**Example.** `only=axis&autorun=1`: three 37 dp columns at 12 pt (`183.2K` doesn't fit, `91.6K`
does), Malaa's roll, period change every 1.6 s. No `numberOfLines` (wide labels wrap: fade),
`numberOfLines={1}` (fitting labels roll, `…` ones fade), `+ adjustsFontSizeToFit` (unscaled
roll, scaled fade). Multi-line card description updated: between two texts that fit
(`Arabic → Short line.`) it now runs per segment.

**Not verified.** The S23 itself. If its wrap comes from the label really being wider than the
column, `numberOfLines={1}` truncates it (ellipsis) and it still fades, by design; it only rolls
where the label fits.

## Leaving segments stay put when an ancestor moves — done (0.19.4)

Found in Malaa (iOS simulator): a right-anchored RTL pill `[‎₸ 41,735][.96][%29.69]`
(`flexDirection: 'row-reverse'`, `alignSelf: 'flex-start'` in an RTL column). Hide: integer →
`*****` (transitionKey change, roll, `delay: 40`), decimals → `''`. The pill gets narrower, so its
left edge (and the integer node) moves right ~48 pt; the integer's frame *inside the pill* doesn't
change. The view offset was computed from the frame in the parent (0), so during the delay and the
leave the old `₸ 41,735` jumped right with the view and drew over `%29.69`. A view moving inside a
static row (the big amount) was fine.

### Rule

"Leaving segments never move sideways" is now relative to an **anchor** that ignores scrolling:
the view's origin in the nearest scroll container's *content*, or in the window / root view.

- **iOS**: `[self convertPoint:CGPointZero toView:reference]`, `reference` = the nearest ancestor
  `UIScrollView` (converting into a scroll view gives content coordinates whatever its
  `contentOffset`), else the window. The view adopts `RCTMountingTransactionObserving`:
  `mountingTransactionWillMount:` captures the anchor before the transaction applies any mutation
  (ancestors' new frames included); `finalizeUpdates:` → `viewOffsetForChange` converts that old
  anchor into the view's current coordinates. Fallback (view not observed before the transaction:
  just inserted; or a different reference): the frame-in-parent delta, as before. A re-parented
  view keeps its capture, see "View flattening" below.
- **Android**: `measureAnchor()` sums `left`/`top` + `translationX`/`Y` up the parents, minus the
  `scrollX`/`Y` of the ancestors in between, until the parent is a `ScrollView` /
  `HorizontalScrollView` / `androidx.core.view.ScrollingView` (RN's scroll views, NestedScrollView,
  RecyclerView) or not a `View` (root). No allocation (fields). Captured in `prepareForTextChange`
  (a Fabric batch applies every state update before any layout update, so neither the view nor its
  ancestors have moved yet), compared in `onDraw` (`moveForChange`); fallback as on iOS.
- At a change, every segment on screen is shifted by the difference (old anchor − new anchor, in
  view coordinates), so nothing jumps; kept segments then slide from there to their new place (from
  their old position relative to the anchor); arriving segments arrive at their final x in the
  view (unchanged). Holds (roll throttle) shift the same way. `overlapsOnScreen` compares rects
  that are all in the view's current coordinates after that shift, i.e. the same reference.
- **Following during the transition** (decided: yes, it's cheap and bounded): while a transition
  runs, leaving segments (incl. ones waiting to leave: delay, stagger, holds, land-and-stop) are
  shifted every frame by how far the anchor moved (`shiftLeavingBy:` / `shiftLeaving`, O(leaving
  segments), only when it moved). iOS: on `mountingTransactionWillMount:` / `DidMount:` and in a
  main run loop observer (`kCFRunLoopBeforeWaiting | kCFRunLoopExit`, order 1999999, i.e. right
  before Core Animation's commit at 2000000, after RN mounts, Reanimated and UIKit updates of that
  frame), added when a transition starts and removed when it finishes or is cancelled. Android: in
  `onDraw` (the view redraws every frame while running). So ancestor layout animations
  (Reanimated `LinearTransition`), ancestor transforms and late ancestor updates are followed too.
  Kept and arriving segments move with the view (their slide start is fixed when the change is
  applied; an ancestor that keeps moving afterwards moves them with it).
- **Scrolling is not movement**: the anchor is in the scroll container's content, so a scroll
  during a transition moves every segment with the content (they're drawn in the view).
- Not pure / no fixtures: the delta is a subtraction, and the platform parts (convertPoint vs a
  parent-chain walk, when the anchor is captured) can't be shared. Covered by the example and
  recordings.
- Cost at rest (iOS): one superview walk + `convertPoint` per AnimateableText per mount
  transaction of its surface (`willMount`); nothing else until a transition runs. Android: one
  parent walk per change; per frame only while running.

### Example

`only=pill&autorun=1` (`PillDemo`): the Malaa pill (props, `transitionKey={isHidden}`, integer
`{ type: 'roll', stagger: 40, duration: 300, delay: 40 }`, decimals the same with `delay: 0`),
three rows: plain; inside a 72 pt ScrollView that scrolls 36 pt (animated) 60 ms after each toggle,
i.e. during the transition; pill with Reanimated `LinearTransition.duration(300)`. Toggles every
1.6 s.

### Verification

The host ran at load averages 130–660 throughout (other sessions and simulators).

- Fixtures unchanged: iOS plan 59/59, decisions 40/40, fallbacks 41/41, keys 28/28; Android JVM
  suites pass. Root `tsc` clean; example 12 errors (the known ones).
- Parity, `--dwell 15000`: iOS 27/27 identical (load ~590), self-test 27/27 detected; Android
  27/27 identical (load ~550), self-test 27/27 detected (load ~190).
- Stress card, one run each: iOS `footprint` roll 90 s 229 → 232 MB, none 30 s 206 → 206 MB
  (load ~200–250); Android PSS roll 90 s 323 → 330 MB, none 30 s 329 → 333 MB (load ~200).
- Android recordings ran at ~4.5 fps under that load: positions are checkable, motion isn't.

- Recordings, iOS (`iPhone 18 Pro`, iOS 27.2) and Android (Pixel 10 Pro XL emulator): hide — the
  old `₸ 41,735` stays at its screen x during the 40 ms delay and while it rolls out, the pill's
  background shrinks under it, never over `%29.69`; row 2's glyphs scroll with the content; row 3
  (LinearTransition) the old digits stay put while the pill animates. Show — old `*****` stays put
  while the pill grows left; digits arrive at their final x.
- Observed, not changed: (1) on show, the decimals node (delay 0) rolls `.96` in at its final x
  while the integer's old `*****` (delay 40 ms + stagger) is still waiting there, so they overlap
  for ~150 ms: the cross-node limitation above (each view's overlap rule only sees its own
  segments); before this change the stars jumped left with the view instead. (2) Row 3: Reanimated's
  `LinearTransition` animates the pill's frame while its children snap to their new layout, so the
  plain `%29.69` Text itself jumps over the old digits for the first frames (not our glyphs).
  (3) Android lays `.96` out as `96.` in the RTL row (RN's own text, both `<Text>` and ours).
- Key card and chart auto-scrub behave as before on iOS (frame sheets).

## Code layout cleanup — done (0.19.4)

No behaviour change; files split so each one does one thing, and both platforms have the same
pieces under matching names:

| Piece | iOS | Android |
|---|---|---|
| View: change decisions, roll hold, reveal | `JBAnimatedTextComponentView` | `JBAnimatedTextView` |
| Props | `CParagraphProps` (C++) | `JBAnimatedTextViewManager` (Kotlin; was Java) → two `TransitionOptions` |
| Text as RN lays it out | `JBTextSnapshot` (rects, glyph images, layout summary) | `OldText` + the view's `Layout` |
| Anchor | `JBTextAnchor` (capture, track, run loop observer) | `TextAnchor` |
| Renderer | `JBTextTransitionAnimator` + `JBTextSegment` | `TextTransitionAnimator` + `TextSegment` |
| Timing, looks, motion table | `JBTextTransitionTiming.h` | `TextTransitionTiming.kt` |

The fixture formatting helpers (`fixtureDescription…`, `nameOfDecision:` / `fixtureName`) moved
from the plan files into the tests. `CParagraphProps` reads and diffs our props through two
local macros (inside `// ADDED`). Verification (before → after, same devices): fixtures 59/59,
40/40, 41/41, 28/28 on both platforms; parity 27/27 identical and self-test 27/27 on both;
frame recordings of the `key`, `burst`, `reveal`, `pill`, `axis` and multi-line `numeric`
cards differ from the old build no more than two recordings of the old build differ from each
other; stress card memory unchanged (Android native heap median 140–141 MB at the end of
blur 30 s and roll 90 s, before and after).

## iOS engine pass: speed, timing, correctness (0.19.4)

Same curves, timings and final pixels; less work per change, and fixes for what QA found.

- **Images:** the glyphs of one text that need drawing are drawn into one strip per blur level
  (`JBTextAtlas`); each layer shows its part through `contentsRect`. One 12 MB cache.
- **Animations:** segments with the same timeline share their sampled keyframes (`Track`); samples
  that a straight line already gives are dropped and properties that don't change get none.
- **Old text reused:** the snapshot a transition ended on is the next one's `from`.
- **Idle texts:** RN tells every mounted text about every mount transaction. The mutations are read
  once per transaction, and only texts that change capture an anchor.
- **Props** are read when a text changes, not on every prop update. JS sends transition / reveal
  props only when set.
- **One clock per frame:** every text changed in one run loop turn counts from
  `[JBTextAnchor changeTime]`. A transition from rest is moved to the commit that shows it
  (`startAt:`, the container's `timeOffset`), so its set-up time is not cut off its start. That
  happens in the commit's layout pass (`JBTextTransitionLayer`) if it comes before the run loop
  observer (Reanimated's updates): moving the start after a commit would play it twice.
- **Anchor = layout only** (both platforms): transforms on the view or an ancestor are ignored, so a
  row that slides or scales carries its leaving glyphs along.
- **RN's text view is only `hidden`** while segments are on screen. Core Animation still redraws it
  once per change. Giving it an empty frame meanwhile was tried and dropped: with 40 amounts of
  three texts it cost more CPU in total (56 vs 49 ms/s on hide, 58 vs 48 on a value change) for
  2-3 ms less on the start frame. It only paid with 40 texts changing every frame (433 vs 523 ms/s).
- **Off screen (iOS):** a change more than 100 pt outside the window, before and after it, swaps at
  once, before any snapshot, and neighbours out there don't glide (RN flattens plain rows, so a
  visible row's text would claim the siblings of every other row). 40 amounts of three texts in a scroll view, about 8 on
  screen: 47 -> 28 ms/s of main-thread CPU, start frame 27 -> 12 ms. Reveals are not affected.
- **Glides of a box:** RN draws a bordered or rounded box with extra layers and removes the background
  layer's animations on every redraw. So those layers copy the view's glides after each change
  (`copyGlidesToBox`); with their own, a bordered pill overshot its anchored edge while a change was
  held. Example: `bench?kind=pill`.
- **Glides of a `<Text>`** keep its content on the side RN draws it: `textAlign: 'left'` means leading
  and `'right'` trailing, so both are mirrored in RTL (`contentAnchorOf`). Example: `bench?kind=column`.
- **A kept glyph that is still moving when a delayed change arrives** (both platforms) finishes its
  move, and the new one is a `Slide` on top that starts with the change. It used to re-aim at once,
  ignoring the delay, and crossed glyphs that were still waiting.
- **Landing:** kept glyphs go straight to their new place when a change lands (both platforms);
  sliding there put the comma under a digit that had already swapped.
- **Presses** use `usePressability`, like RN's `<Text>`. The old `Touchable` mixin was never set up:
  touching a text with `onPress` crashed. Handlers always read the latest props.
- **Reduce Motion** switched on while a change is held: the held text appears without a roll (iOS).
- **Restyled mid-transition** (iOS: colour, font size, Dynamic Type, width, alignment): segments are
  redrawn in place on their own timelines (`redrawFrom:`); leaving ones scale to the new size.
- **A held change that covers a neighbour** (both platforms): when the text still on screen covers a
  sibling the new layout put there (by more than 0.25 × its height), the change runs at once.
  Not with an explicit `minInterval` (texts that change together) or `neighbours: 'glide'` (they
  wait too). iOS checks after the mount transaction, when every frame is final.
- **Arabic + digits:** segment rects come from TextKit's enclosing rects; `boundingRect` adds
  ink room there, which made leaving glyphs start in the wrong order.
- **`neighbours: 'glide'`** (iOS, `JBNeighbourGlide`): a text registers when it starts, lands or
  holds a change; `mountingTransactionDidMount:` works out what the transaction moved around it
  (its Update mutations, up to the first ancestor whose frame didn't change or a scroll view) and
  gives each an additive `CASpringAnimation` with the roll's spring, delay and hold; right before
  the commit its start is corrected to the roll's. A neighbour follows one text: one in its row
  first, then one that glides, then the nearest; one that closes in waits for the stagger. A new
  glide takes over the ones that haven't started. RN's own background and border layers resize
  along. Horizontal only.
- **`changeKey`** (iOS): a new value is a text change even with the same `text`.
- **Explicit `minInterval`** (iOS) keeps the transition on screen until the interval is over
  (`minimumDuration`), so RN's text never shows a held value early. It also holds changes that arrive in the running transition's delay,
  so texts that run as one wave take the next change together. Automatic ones still join.
- **Kept digits take their turn** (both platforms): `64,000 → 0` left-aligned or centred slid the
  kept `0` over digits that hadn't left yet. A kept run that moves over removed glyphs now starts at
  `base + position × step`, the position its first glyph has in the wave; a run that makes room, or
  doesn't move, starts at `base` as before. Known at both ends, so a text next to it (the decimals)
  can use the same delay and move along as one block. For a text that gets longer, an arrival waits
  up to 140 ms for the kept digit that slides out of its place (until 20% of it is still covered). The automatic `minInterval` counts
  from the last start, so it is longer for these changes. Frames: `bench?kind=wave` (and `gap=60`
  for changes that interrupt each other).
- **Texts in step** (iOS): two clocks were left. Each held change had its own timer and counted from
  when it fired; now one release shows all that are due and counts from the due time. And a text that
  started from rest counted from the commit while one re-aimed in the same pass counted from the
  change; now both count from the change. `bench?kind=pair`: 158 of 1,020 frames out of step before, 0
  after. Known: a neighbour that closes in on a *held* change waits for the running transition's
  stagger spread, not the held one's (it isn't known yet).
- **Numbers with `blur` / `fade`** (both platforms) keep digits by place value, like numeric, instead
  of the longest common subsequence, which kept the first `0` of `43,000 → 0`.
- **Glides never clip a `<Text>`** (iOS): only position moves, unless it draws a background or border
  and kept its own text.
- **Arrivals let a kept digit pass** (both platforms): the wait above only looked at the moment the
  arrival was due. With a short stagger (18.75 ms) the kept `0` of `0 → 64,000` got there later and
  slid over digits that had just appeared (6–7 frames). It now waits until the digit has passed, still
  140 ms at most. `bench?kind=pair&transition=blur&stagger=18.75&gap=345`: no overlap when the number
  gets longer, 2 frames at most when it gets shorter. Smaller overlaps (12%, 6%) or a longer cap
  (200 ms) were no better.
- **Tried and dropped: each blur level made from the one before** (iOS). Half the convolutions for
  `blur` (40 texts: 29.6 → 21.5 ms), but slower for `roll`, whose light blur has one kernel for all
  levels and so one shared image: three images instead (120 texts, `bench?kind=toggle&count=120`:
  drawing 21.1 → 25.3 ms; Malaa's longest hide frame about 40 → 45 ms).

### Android caught up with iOS (2026-12-23)

- **Decisions moved from `onDraw` to right before the frame draws** (`TransitionFrames`, one
  `OnPreDrawListener` per window). `onDraw` only knew one view, ran after its neighbours had drawn, and
  never ran for a view that wasn't drawn: a change off screen stayed pending and played when the
  text was scrolled to. Now every text of a frame shares one clock, held changes are released
  together, and off-screen changes swap at once.
- **New on Android:** `neighbours: 'glide'`, `changeKey`, an explicit `minInterval` that also holds
  changes during the delay, redrawing a restyled text mid-transition.
- **Updates in one frame are one change:** the second used to overwrite the captured text, so the
  transition started from a text nobody had seen.
- **Kept glyphs compare the paint their spans give them** (`TextAppearance`): Fabric puts the colour in
  spans, so comparing `currentTextColor` kept digits in their old colour.
- **Glides:** RN's Android views have no layer to animate. `View.setAnimationMatrix` moves a view
  without touching `transform` (API 29, like the transitions); the background's bounds resize its
  box, and RN clips to those too.
- **Blur comes from the font cache** (`BlurredGlyphs`): a `BlurMaskFilter` on the paint, as in a text
  shadow, instead of a `RenderEffect` on one group node per level. That was a few offscreen passes
  per text in every frame; now a blurred digit is drawn like a sharp one. 60 amounts, `roll`,
  release build on the emulator, render thread: mount 285 → 51 ms, hide 1,403 → 603, value changes
  2,655 → 965 (with no blur at all: 68, 539, 866); median frame 30 → 23 ms. It also works on Android
  10 and 11. A range is drawn by itself (`drawTextRun`), not cut out of its line: a blur would lose
  its edges and take in its neighbours'. Its strength is worked out from iOS's tent; it was about
  40% too weak.
- **Tried and dropped: the blurred glyphs of a text kept as one image** (compositing layer, like
  iOS's strip). One blur per text per change instead of per frame, but every image is another
  texture and another pass: value changes 2,419 ms, and 60 MB more.
- **Android empties a `RenderNode` that isn't drawn in a frame.** What can't be recorded again (a
  segment's sharp glyphs) is drawn along at alpha 0 while it waits or shows blurred. When the app
  comes back from the background they are gone: RN's text takes over (`isLost`).
- **The whole new text is recorded once** and every segment shows its part, instead of one
  `layout.draw` per segment.
- **Text without transitions costs what it did in 0.19.3:** nothing is captured, compared or observed.
- **A held change keeps its text's transition alive.** The riyal lands before the interval is up; its
  transition ended and dropped the held change, so it jumped where iOS glides.
- **A view's text counts from its first layout** (`hasLayout`). RN may mount a view with an empty text
  and set the real one in the same batch, which played as `'' → text`.
- **Also:** `overflow: 'hidden'` clips a transition; a text that moves to another parent carries its
  transition on; a recycled view starts with default options; a `transitionKey` counts as used only by
  a real text change.
- **View flattening (iOS).** RN drops a wrapper that only does layout and brings it back when it needs a
  view of its own, e.g. `opacity: 0 ↔ 1`, and moves its children to another parent in the transaction
  that also changes the text. The change is therefore handled after the transaction
  (`applyMountedTexts`), not in `finalizeUpdates:`, where the view could be out of the window or not
  placed yet. `JBNeighbourGlide` converts the old frame to the new parent (`getOldParentOrigin`), with
  both parents where they were before: a box that was there already may become the parent and move in the
  same transaction. RN's update has the old frame; only its remove and insert have the right parents.
  Android compares places in the scroll content, so it needs neither. Known: a wrapper that goes away
  while it still glides takes the rest of its glide with it.
- **Neighbours inside a box that moves too (iOS).** In RTL a resized box moves its left edge, and its
  children's frames are measured from there: a sibling that stayed in place looked moved, and one that
  moved looked still. `JBNeighbourGlide` adds the moves of all ancestors up to the scroll view
  (`offsetOf`), like a text's own anchor, also when one in between kept its frame. Android's
  `NeighbourGlide` still compares frames in the parent.
- **Direction marks** (both platforms) go with the next character. Apps need them on Android to keep
  `.80` in order in RTL, and they counted as a position: the wave ran one step late.

## Housekeeping (separate small PRs)

- Exclude `android/build` from the npm package (`files` → `!android/build`), ~768 KB.
- Podspec `s.source` points to `JonnyBurger/…`; should be `axelra-ag/…`.
- Remove the no-op `Animated.addWhitelistedNativeProps` on Reanimated 4 (keep for 3).
- README: tighten `peerDependencies` to match the compatibility table.

## Risks

- **RN coupling:** every RN minor bump may require updating the copied C++ and the iOS/Android
  subclasses. Transitions add more surface (`RCTParagraphComponentView`, `ReactTextView`).
- **iOS internal method:** rect option 1 relies on an RN-internal selector that can be renamed.
- **Android text paths:** RN is moving to `PreparedLayout`; both paths must keep working until
  the old one is removed.
- **Blur quality on iOS:** stepped pre-rendered blur must look continuous — tune step count.

## Open questions

1. Engine per platform + shared fixtures (recommended) vs shared C++ + JNI?
2. Default spring: match SwiftUI's default exactly, or a Malaa design spec?
3. Is a streaming screen planned in Malaa? Decides how early multi-line work lands.
