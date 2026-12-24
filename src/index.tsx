import Animated from 'react-native-reanimated';
import { AnimateableText as RawAnimateableText } from './AnimateableText';

// Reanimated 3 (peer dependency >= 3) needs this; a no-op in Reanimated 4.
Animated.addWhitelistedNativeProps({ text: true, transitionKey: true });

const AnimateableText = Animated.createAnimatedComponent(RawAnimateableText);

export default AnimateableText;
/** Without Reanimated's wrapper, so cheaper to mount: for text that only changes through props. */
export { RawAnimateableText as PlainAnimateableText };
export type {
  AnimateableTextProps,
  ContentTransition,
  ContentTransitionDirection,
  ContentTransitionScope,
  ContentTransitionType,
  ContentTransitionUnit,
  Reveal,
  RevealType,
  TransitionKey,
  TransitionKeyValue,
} from './TextProps';
