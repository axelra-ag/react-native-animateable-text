import React from 'react'
import type { ForwardRefExoticComponent, RefAttributes } from "react";
import { forwardRef, useMemo, useRef, useState } from "react";
import { type GestureResponderEvent, Platform, processColor } from "react-native";
// RN 0.85+: ReactNativeViewAttributes removed; we use createViewConfig instead.
import { createViewConfig } from "react-native/Libraries/NativeComponent/ViewConfig";
import usePressability from "react-native/Libraries/Pressability/usePressability";
// @ts-ignore
import createReactNativeComponentClass from "react-native/Libraries/Renderer/shims/createReactNativeComponentClass";
import type { AnimateableTextProps, ContentTransition, Reveal, RevealType } from "./TextProps";
import type { Text as IText } from "react-native";

const PRESS_RECT_OFFSET = { top: 20, left: 20, right: 20, bottom: 30 };

const viewConfig = {
  validAttributes: {
    isHighlighted: true,
    isPressable: true,
    numberOfLines: true,
    ellipsizeMode: true,
    allowFontScaling: true,
    dynamicTypeRamp: true,
    maxFontSizeMultiplier: true,
    disabled: true,
    selectable: true,
    selectionColor: true,
    adjustsFontSizeToFit: true,
    minimumFontScale: true,
    textBreakStrategy: true,
    onTextLayout: true,
    onInlineViewLayout: true,
    dataDetectorType: true,
    android_hyphenationFrequency: true,
    lineBreakStrategyIOS: true,
    text: true,
    contentTransitionType: true,
    contentTransitionDuration: true,
    contentTransitionDirection: true,
    contentTransitionUnit: true,
    contentTransitionStagger: true,
    contentTransitionScope: true,
    contentTransitionMinInterval: true,
    contentTransitionDelay: true,
    contentTransitionArriveDelay: true,
    contentTransitionNeighbours: true,
    // Any string / number / boolean / array: normalised natively (TransitionKey.h / .kt), so it
    // can also come from useAnimatedProps.
    transitionKey: true,
    changeKey: true,
    revealType: true,
    revealDuration: true,
    revealDirection: true,
    revealUnit: true,
    revealStagger: true,
    revealDelay: true,
  },
  directEventTypes: {
    topTextLayout: { registrationName: "onTextLayout" },
    topInlineViewLayout: { registrationName: "onInlineViewLayout" },
  },
  uiViewClassName: "JBAnimatedText",
} as const;

// Not set: nothing is sent (the native defaults mean "none").
const toNativeTransitionProps = (transition: ContentTransition | undefined) => {
  if (transition == null) return undefined;
  const options = typeof transition === "object" ? transition : { type: transition };
  // `roll` is tuned for fast changes: always up, short, one position after another.
  const isRoll = options.type === "roll";
  const scope = options.scope ?? (isRoll ? "all" : "changed");
  return {
    contentTransitionType: options.type,
    contentTransitionDuration: options.duration ?? (isRoll ? 200 : 0),
    contentTransitionDirection: options.direction ?? (isRoll ? "up" : "auto"),
    contentTransitionUnit: options.unit ?? "auto",
    contentTransitionStagger: options.stagger ?? (isRoll ? 30 : 0),
    contentTransitionScope: scope,
    // -1: until the running transition has landed.
    contentTransitionMinInterval: options.minInterval ?? (isRoll || scope !== "changed" ? -1 : 0),
    contentTransitionDelay: Math.max(0, options.delay ?? 0),
    contentTransitionArriveDelay: Math.max(0, options.arriveDelay ?? 0),
    contentTransitionNeighbours: options.neighbours ?? "jump",
  };
};

const toNativeRevealProps = (reveal: Reveal | undefined) => {
  if (reveal == null) return undefined;
  const options: Omit<Partial<Exclude<Reveal, string>>, "type"> & { type: RevealType } =
    typeof reveal === "object" ? reveal : { type: reveal };
  const isRoll = options.type === "roll";
  return {
    revealType: options.type,
    revealDuration: options.duration ?? (isRoll ? 200 : 0),
    revealDirection: options.direction === "down" ? "down" : "up",
    revealUnit: options.unit ?? "auto",
    revealStagger: options.stagger ?? (isRoll ? 30 : 0),
    revealDelay: Math.max(0, options.delay ?? 0),
  };
};

const isTouchable = (props: AnimateableTextProps): boolean =>
  props.onPress != null ||
  props.onLongPress != null ||
  props.onStartShouldSetResponder != null;

const RCTText = createReactNativeComponentClass(
  viewConfig.uiViewClassName,
  () => createViewConfig(viewConfig),
);

// Press handling, as in RN's <Text>.
const usePress = (props: AnimateableTextProps) => {
  const [isHighlighted, setHighlighted] = useState(false);
  const latest = useRef(props);
  latest.current = props;
  const isPressable = isTouchable(props);
  // Handlers read the latest props, so the config never has to change.
  const config = useMemo(() => {
    if (!isPressable) return null;
    const highlight = (highlighted: boolean) => {
      if (Platform.OS === "ios" && !latest.current.suppressHighlighting) setHighlighted(highlighted);
    };
    return {
      get disabled() {
        return latest.current.disabled;
      },
      get pressRectOffset() {
        return latest.current.pressRetentionOffset ?? PRESS_RECT_OFFSET;
      },
      // Read as "is there a long press handler", so only set when there is one.
      get onLongPress() {
        return latest.current.onLongPress;
      },
      onPress: (event: GestureResponderEvent) => latest.current.onPress?.(event),
      onPressIn: (event: GestureResponderEvent) => {
        highlight(true);
        latest.current.onPressIn?.(event);
      },
      onPressOut: (event: GestureResponderEvent) => {
        highlight(false);
        latest.current.onPressOut?.(event);
      },
    };
  }, [isPressable]);
  const press = usePressability(config);

  const handlers = useMemo(() => {
    if (!isPressable || press == null) return undefined;
    const forward =
      (name: "onResponderGrant" | "onResponderMove" | "onResponderRelease" | "onResponderTerminate") =>
      (event: GestureResponderEvent) => {
        press[name](event);
        latest.current[name]?.(event);
      };
    return {
      onClick: press.onClick,
      onResponderGrant: forward("onResponderGrant"),
      onResponderMove: forward("onResponderMove"),
      onResponderRelease: forward("onResponderRelease"),
      onResponderTerminate: forward("onResponderTerminate"),
      onResponderTerminationRequest: () =>
        latest.current.onResponderTerminationRequest?.() ?? press.onResponderTerminationRequest(),
      onStartShouldSetResponder: () =>
        latest.current.onStartShouldSetResponder?.() ?? press.onStartShouldSetResponder(),
    };
  }, [isPressable, press]);
  return { handlers, isHighlighted };
};

const TouchableText = forwardRef<IText, AnimateableTextProps>((props, ref) => {
  const { handlers, isHighlighted } = usePress(props);
  const { contentTransition, reveal, ...nativeProps } = props;
  return (
    <RCTText
      {...nativeProps}
      {...toNativeTransitionProps(contentTransition)}
      {...toNativeRevealProps(reveal)}
      {...handlers}
      // Same default as RN's <Text>; the native default is "clip", which also
      // disables adjustsFontSizeToFit on iOS.
      ellipsizeMode={props.ellipsizeMode ?? "tail"}
      isHighlighted={isHighlighted}
      selectionColor={props.selectionColor == null ? undefined : processColor(props.selectionColor)}
      ref={ref}
    />
  );
});

TouchableText.displayName = "TouchableText";

export const AnimateableText =
  TouchableText as unknown as ForwardRefExoticComponent<
    AnimateableTextProps & RefAttributes<IText>
  >;
