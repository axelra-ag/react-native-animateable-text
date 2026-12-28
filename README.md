# react-native-animateable-text

A fork of React Native's `<Text/>` component that supports Reanimated Shared Values as text!

## Compatibility 
(🚨 Make sure you use the correct version for your RN project)
<table>
  <tr>
    <th>Animateable Text Version</th>
    <th>RN Version</th>
    <th>Old Arch</th>
    <th>New Arch (Fabric)</th>
  </tr>
    <tr>
    <td> ^0.19.3</td>
    <td> ^0.85.3</td>
    <td>🛑</td>
    <td>✅</td>
  </tr>
  <tr>
    <td> ^0.19.2</td>
    <td> ^0.86.0</td>
    <td>🛑</td>
    <td>✅</td>
  </tr>
    <tr>
    <td> ^0.18.1</td>
    <td> ^0.83.2</td>
    <td>🛑</td>
    <td>✅</td>
  </tr>
  <tr>
    <td> ^0.17.1</td>
    <td> ^0.81.5</td>
    <td>✅</td>
    <td>✅</td>
  </tr>
  <tr>
    <td> ^0.16.0</td>
    <td> ^0.79.0</td>
    <td>✅</td>
    <td>✅</td>
  </tr>
  <tr>
    <td> ^0.15.0</td>
    <td> ^0.77.0</td>
    <td>✅</td>
    <td>✅</td>
  </tr>
  <tr>
    <td> ^0.14.2</td>
    <td> ^0.76.0</td>
    <td>✅</td>
    <td>✅</td>
  </tr>
  <tr>
    <td> ^0.13.0</td>
    <td> ^0.75.0</td>
    <td>✅</td>
    <td>🛑</td>
  </tr>
  <tr>
    <td> ^0.12.0</td>
    <td> ^0.74.0</td>
    <td>✅</td>
    <td>🛑</td>
  </tr>
  <tr>
    <td> ^0.11.0</td>
    <td> ^0.71.7</td>
    <td>✅</td>
    <td>🛑</td>
  </tr>
  <tr>
    <td> ^0.10.0</td>
    <td> ^0.68</td>
    <td>✅</td>
    <td>🛑</td>
  </tr>
  <tr>
    <td> ^0.9.1</td>
    <td> ^0.67</td>
    <td>✅</td>
    <td>🛑</td>
  </tr>
  <tr>
    <td> ^0.8.0</td>
    <td> ^0.66</td>
    <td>✅</td>
    <td>🛑</td>
  </tr>
  <tr>
    <td> ^0.7.0</td>
    <td> ^0.65</td>
    <td>✅</td>
    <td>🛑</td>
  </tr>
  <tr>
    <td> ^0.6.0</td>
    <td> ^0.64</td>
    <td>✅</td>
    <td>🛑</td>
  </tr>
  <tr>
    <td> ^0.5.9</td>
    <td> ^0.63</td>
    <td>✅</td>
    <td>🛑</td>
  </tr>
</table>

## Installation

First make sure you have reanimated already installed and linked from [here](https://docs.swmansion.com/react-native-reanimated/docs/fundamentals/getting-started/) then run
```sh
yarn add react-native-animateable-text
```

then for *Expo* managed projects you need to prebuild your project, and for *ReactNative* bare projects you should run
```sh
npx pod-install
```



## Usage (Reanimated 2/3)

> Note about Reanimated 2: The library does not work with Alpha 9 until RC1. Make sure to update to RC2 or later!

Use it the same as a `<Text/>` component, except instead of passing the text as a child node, pass it using the `text` props.

```tsx
import AnimateableText from 'react-native-animateable-text';

const Example: React.FC = () => {
  const reanimatedText = useSharedValue('World');

  const animatedProps = useAnimatedProps(() => {
    return {
      text: reanimatedText.value,
    };
  });

  return (
    <AnimateableText
      animatedProps={animatedProps}
      // all other <Text /> props are also available
    />;
};
```


## Text transitions (new architecture)

Text changes can animate natively, without per-frame JS (types and defaults: `src/TextProps.tsx`).

```tsx
<AnimateableText
  animatedProps={animatedProps}
  contentTransition={{ type: 'roll', stagger: 40, duration: 300 }} // 'numeric' | 'roll' | 'blur' | 'fade'
  reveal="roll" // the first time the view shows non-empty text
  transitionKey={isHidden}
/>
```

- `contentTransition`: how a text change animates (`type`, `duration`, `direction`, `unit`,
  `stagger`, `scope`, `minInterval`, `delay`, `arriveDelay`). Off (`'none'`) by default.
  `arriveDelay` makes the new characters wait, so the old ones can leave first.
  `neighbours: 'glide'` slides the views around the text to their new place with the same
  timing, instead of jumping, when the change resizes it. Layout is final from the first frame.
- `scope`: which characters animate, for every type. `changed` (default): only what changed, the
  rest stays or slides to its new place. `all` (default for `roll`): every character, unchanged
  ones too. `numbers`: like `all`, but a label that stays the same (`SAR `, `%`) keeps still.
  Add `stagger` to run through them one by one:

  ```tsx
  contentTransition="blur" // 1,234 -> 1,934: only the 2 blurs into a 9
  contentTransition={{ type: 'blur', scope: 'all', stagger: 30 }} // every digit, start to end
  ```

- `minInterval`: how long a new change waits for the running one. With `roll`, `all` or `numbers`
  it waits until that one has landed, then animates once to the latest text, so fast changes stay
  readable; with only changed characters it doesn't wait. `0` turns waiting off.
- `import { PlainAnimateableText } from 'react-native-animateable-text'` when the text only changes
  through props: the same component without Reanimated's wrapper (no `animatedProps`, animated
  styles or layout animations), so it mounts faster.
- `reveal`: how the text appears the first time it is non-empty (`type`, `duration`,
  `direction`, `unit`, `stagger`, `delay`). Runs once per mounted view.
- Both fall back to a cross-fade of the whole text when the old or the new text is truncated
  (`numberOfLines`) or scaled down by `adjustsFontSizeToFit`, and `numeric` / `roll` changes
  also when either text takes more than one line. A label with `numberOfLines={1}` that fits
  still rolls.

### `transitionKey`

Like SwiftUI's `.animation(_:value:)`: when set, a text change runs `contentTransition` only if
the key changed with it. Use it when only some changes should animate, e.g. hiding/showing a
balance while the chart that drives the same text changes every frame:

```tsx
const animatedProps = useAnimatedProps(() => ({
  text: hidden.value ? '*****' : formatAmount(value.value),
  transitionKey: hidden.value, // set it in the same update as the text
}));
```

- The key can be a string, number, boolean, `null`/`undefined` (no key), or an array of those
  (compared like a React dependency array). Set it with the text: as a prop next to `text`, or
  returned with `text` from `useAnimatedProps`. A key change without a text change arms the next
  text change.
- A change whose key didn't change never starts an animation. With nothing animating it swaps
  instantly. If a transition (or the `reveal`) is still playing, it is re-aimed at the new text
  and still **lands when it would have**: only what changed is replaced, glyphs that already
  landed swap in place, and nothing is held back or restarted. So hide/show then dragging the
  chart rolls once, then the values swap instantly, however many changes arrive meanwhile.
- The same applies to every change when `contentTransition` is `'none'` (e.g. while a `reveal`
  plays).

### `changeKey`

Changing it counts as a text change even when `text` stays the same. Use it when several texts show
parts of one value (`1,234` and `.50`) and should always animate together.

## [OMG, why would you build this?](https://www.npmjs.com/package/react-native-reanimated/v/1.4.0#omg-why-would-you-build-this-motivation)

We want to animate numbers based on gestures as fast as possible, for example for charts displaying financial data. Updating native state is too slow and not feasible for a smooth experience. Using `createAnimatedComponent` doesn't allow you to animate the text since the children of Text are separate nodes rather than just props.

The best way so far has been to use the `<ReText>` component from [react-native-redash](https://wcandillon.github.io/react-native-redash-v1-docs/strings#retext), which allows you to render a string from a Reanimated Text node. However, under the hood, it uses a `<TextInput/>` and animates it's `value` prop.

This naturally comes with a few edge cases, for example:

<ul>

<li>
*Flicker*: When changing values too fast, the text can be cut off and show an ellipsis. The problem gets worse the slower the device and the more congested the render queue is. Watch this GIF at 0.2x speed carefully: <br/>
<img src="https://user-images.githubusercontent.com/1629785/99287990-458d4600-283b-11eb-8d5e-0c1129189c89.gif"/>

</li>
<li>
*Inconsistent styling*: When styling a <code>TextInput</code>, you need to add more styles and spacing to make it align with the default <code>Text</code> styles. (Behavior in screenshot happens only on Android)
</li> <img src="https://user-images.githubusercontent.com/1629785/99298147-8c823800-2849-11eb-9939-e326dd8d9f25.png" width="388"/> <br/>

<li>
*Lack of full capabilities*: Not all props are available. With Animateable Text, you can use props that you cannot use on a TextInput, such as <code>selectable</code> (Android), <code>dataDetectorType</code> or <code>onTextLayout</code>.
<br/>
<img src="https://user-images.githubusercontent.com/1629785/99299532-a15fcb00-284b-11eb-83d2-d3601825a80a.png" width="388">
</li>
</ul>

## Contributing

See the [contributing guide](CONTRIBUTING.md) to learn how to contribute to the repository and the development workflow.

## Credits

Written by [Jonny Burger](https://jonny.io) for our needs at [Axelra](https://axelra.com).

Thanks to Axelra for sponsoring my time to turn this into an open source project!

<br/>
<img src="https://user-images.githubusercontent.com/1629785/99300604-1ed80b00-284d-11eb-9887-9fb0832ef8de.png" width="150"> <br>
<sub>We are a Swiss Agency specializing in React Native, caring even about the smallest of details.</sub>

## License

MIT
