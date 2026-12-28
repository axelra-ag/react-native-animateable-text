"use strict";

Object.defineProperty(exports, "__esModule", {
  value: true
});
exports.AnimateableText = void 0;
var _react = _interopRequireWildcard(require("react"));
var _reactNative = require("react-native");
var _ViewConfig = require("react-native/Libraries/NativeComponent/ViewConfig");
var _usePressability = _interopRequireDefault(require("react-native/Libraries/Pressability/usePressability"));
var _createReactNativeComponentClass = _interopRequireDefault(require("react-native/Libraries/Renderer/shims/createReactNativeComponentClass"));
function _interopRequireDefault(e) { return e && e.__esModule ? e : { default: e }; }
function _getRequireWildcardCache(e) { if ("function" != typeof WeakMap) return null; var r = new WeakMap(), t = new WeakMap(); return (_getRequireWildcardCache = function (e) { return e ? t : r; })(e); }
function _interopRequireWildcard(e, r) { if (!r && e && e.__esModule) return e; if (null === e || "object" != typeof e && "function" != typeof e) return { default: e }; var t = _getRequireWildcardCache(r); if (t && t.has(e)) return t.get(e); var n = { __proto__: null }, a = Object.defineProperty && Object.getOwnPropertyDescriptor; for (var u in e) if ("default" !== u && {}.hasOwnProperty.call(e, u)) { var i = a ? Object.getOwnPropertyDescriptor(e, u) : null; i && (i.get || i.set) ? Object.defineProperty(n, u, i) : n[u] = e[u]; } return n.default = e, t && t.set(e, n), n; }
function _extends() { return _extends = Object.assign ? Object.assign.bind() : function (n) { for (var e = 1; e < arguments.length; e++) { var t = arguments[e]; for (var r in t) ({}).hasOwnProperty.call(t, r) && (n[r] = t[r]); } return n; }, _extends.apply(null, arguments); } // RN 0.85+: ReactNativeViewAttributes removed; we use createViewConfig instead.
// @ts-ignore
const PRESS_RECT_OFFSET = {
  top: 20,
  left: 20,
  right: 20,
  bottom: 30
};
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
    revealDelay: true
  },
  directEventTypes: {
    topTextLayout: {
      registrationName: "onTextLayout"
    },
    topInlineViewLayout: {
      registrationName: "onInlineViewLayout"
    }
  },
  uiViewClassName: "JBAnimatedText"
};

// Not set: nothing is sent (the native defaults mean "none").
const toNativeTransitionProps = transition => {
  if (transition == null) return undefined;
  const options = typeof transition === "object" ? transition : {
    type: transition
  };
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
    contentTransitionNeighbours: options.neighbours ?? "jump"
  };
};
const toNativeRevealProps = reveal => {
  if (reveal == null) return undefined;
  const options = typeof reveal === "object" ? reveal : {
    type: reveal
  };
  const isRoll = options.type === "roll";
  return {
    revealType: options.type,
    revealDuration: options.duration ?? (isRoll ? 200 : 0),
    revealDirection: options.direction === "down" ? "down" : "up",
    revealUnit: options.unit ?? "auto",
    revealStagger: options.stagger ?? (isRoll ? 30 : 0),
    revealDelay: Math.max(0, options.delay ?? 0)
  };
};
const isTouchable = props => props.onPress != null || props.onLongPress != null || props.onStartShouldSetResponder != null;
const RCTText = (0, _createReactNativeComponentClass.default)(viewConfig.uiViewClassName, () => (0, _ViewConfig.createViewConfig)(viewConfig));

// Press handling, as in RN's <Text>.
const usePress = props => {
  const [isHighlighted, setHighlighted] = (0, _react.useState)(false);
  const latest = (0, _react.useRef)(props);
  latest.current = props;
  const isPressable = isTouchable(props);
  // Handlers read the latest props, so the config never has to change.
  const config = (0, _react.useMemo)(() => {
    if (!isPressable) return null;
    const highlight = highlighted => {
      if (_reactNative.Platform.OS === "ios" && !latest.current.suppressHighlighting) setHighlighted(highlighted);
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
      onPress: event => {
        var _latest$current$onPre, _latest$current;
        return (_latest$current$onPre = (_latest$current = latest.current).onPress) === null || _latest$current$onPre === void 0 ? void 0 : _latest$current$onPre.call(_latest$current, event);
      },
      onPressIn: event => {
        var _latest$current$onPre2, _latest$current2;
        highlight(true);
        (_latest$current$onPre2 = (_latest$current2 = latest.current).onPressIn) === null || _latest$current$onPre2 === void 0 || _latest$current$onPre2.call(_latest$current2, event);
      },
      onPressOut: event => {
        var _latest$current$onPre3, _latest$current3;
        highlight(false);
        (_latest$current$onPre3 = (_latest$current3 = latest.current).onPressOut) === null || _latest$current$onPre3 === void 0 || _latest$current$onPre3.call(_latest$current3, event);
      }
    };
  }, [isPressable]);
  const press = (0, _usePressability.default)(config);
  const handlers = (0, _react.useMemo)(() => {
    if (!isPressable || press == null) return undefined;
    const forward = name => event => {
      var _latest$current$name, _latest$current4;
      press[name](event);
      (_latest$current$name = (_latest$current4 = latest.current)[name]) === null || _latest$current$name === void 0 || _latest$current$name.call(_latest$current4, event);
    };
    return {
      onClick: press.onClick,
      onResponderGrant: forward("onResponderGrant"),
      onResponderMove: forward("onResponderMove"),
      onResponderRelease: forward("onResponderRelease"),
      onResponderTerminate: forward("onResponderTerminate"),
      onResponderTerminationRequest: () => {
        var _latest$current$onRes, _latest$current5;
        return ((_latest$current$onRes = (_latest$current5 = latest.current).onResponderTerminationRequest) === null || _latest$current$onRes === void 0 ? void 0 : _latest$current$onRes.call(_latest$current5)) ?? press.onResponderTerminationRequest();
      },
      onStartShouldSetResponder: () => {
        var _latest$current$onSta, _latest$current6;
        return ((_latest$current$onSta = (_latest$current6 = latest.current).onStartShouldSetResponder) === null || _latest$current$onSta === void 0 ? void 0 : _latest$current$onSta.call(_latest$current6)) ?? press.onStartShouldSetResponder();
      }
    };
  }, [isPressable, press]);
  return {
    handlers,
    isHighlighted
  };
};
const TouchableText = /*#__PURE__*/(0, _react.forwardRef)((props, ref) => {
  const {
    handlers,
    isHighlighted
  } = usePress(props);
  const {
    contentTransition,
    reveal,
    ...nativeProps
  } = props;
  return /*#__PURE__*/_react.default.createElement(RCTText, _extends({}, nativeProps, toNativeTransitionProps(contentTransition), toNativeRevealProps(reveal), handlers, {
    // Same default as RN's <Text>; the native default is "clip", which also
    // disables adjustsFontSizeToFit on iOS.
    ellipsizeMode: props.ellipsizeMode ?? "tail",
    isHighlighted: isHighlighted,
    selectionColor: props.selectionColor == null ? undefined : (0, _reactNative.processColor)(props.selectionColor),
    ref: ref
  }));
});
TouchableText.displayName = "TouchableText";
const AnimateableText = exports.AnimateableText = TouchableText;
//# sourceMappingURL=AnimateableText.js.map