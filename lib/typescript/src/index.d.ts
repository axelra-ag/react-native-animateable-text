import { AnimateableText as RawAnimateableText } from './AnimateableText';
declare const AnimateableText: import("react-native-reanimated/lib/typescript/createAnimatedComponent").AnimatedComponentType<Readonly<Omit<import("react-native").TextProps, "children"> & {
    forwardedRef?: import("react").Ref<import("react-native").Text>;
    text?: string;
    contentTransition?: import("./TextProps").ContentTransition;
    reveal?: import("./TextProps").Reveal;
    transitionKey?: import("./TextProps").TransitionKey;
    changeKey?: import("./TextProps").TransitionKey;
    onStartShouldSetResponder?: () => boolean;
    onResponderGrant?: (event: import("react-native").GestureResponderEvent) => void;
    onResponderMove?: (event: import("react-native").GestureResponderEvent) => void;
    onResponderRelease?: (event: import("react-native").GestureResponderEvent) => void;
    onResponderTerminate?: (event: import("react-native").GestureResponderEvent) => void;
    onResponderTerminationRequest?: () => boolean;
    suppressHighlighting?: boolean;
    pressRetentionOffset?: {
        top: number;
        left: number;
        bottom: number;
        right: number;
    };
} & import("react").RefAttributes<import("react-native").Text>>, import("react").ForwardRefExoticComponent<Omit<import("react-native").TextProps, "children"> & {
    forwardedRef?: import("react").Ref<import("react-native").Text>;
    text?: string;
    contentTransition?: import("./TextProps").ContentTransition;
    reveal?: import("./TextProps").Reveal;
    transitionKey?: import("./TextProps").TransitionKey;
    changeKey?: import("./TextProps").TransitionKey;
    onStartShouldSetResponder?: () => boolean;
    onResponderGrant?: (event: import("react-native").GestureResponderEvent) => void;
    onResponderMove?: (event: import("react-native").GestureResponderEvent) => void;
    onResponderRelease?: (event: import("react-native").GestureResponderEvent) => void;
    onResponderTerminate?: (event: import("react-native").GestureResponderEvent) => void;
    onResponderTerminationRequest?: () => boolean;
    suppressHighlighting?: boolean;
    pressRetentionOffset?: {
        top: number;
        left: number;
        bottom: number;
        right: number;
    };
} & import("react").RefAttributes<import("react-native").Text>>>;
export default AnimateableText;
/** Without Reanimated's wrapper, so cheaper to mount: for text that only changes through props. */
export { RawAnimateableText as PlainAnimateableText };
export type { AnimateableTextProps, ContentTransition, ContentTransitionDirection, ContentTransitionScope, ContentTransitionType, ContentTransitionUnit, Reveal, RevealType, TransitionKey, TransitionKeyValue, } from './TextProps';
//# sourceMappingURL=index.d.ts.map