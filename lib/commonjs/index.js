"use strict";

Object.defineProperty(exports, "__esModule", {
  value: true
});
Object.defineProperty(exports, "PlainAnimateableText", {
  enumerable: true,
  get: function () {
    return _AnimateableText.AnimateableText;
  }
});
exports.default = void 0;
var _reactNativeReanimated = _interopRequireDefault(require("react-native-reanimated"));
var _AnimateableText = require("./AnimateableText");
function _interopRequireDefault(e) { return e && e.__esModule ? e : { default: e }; }
// Reanimated 3 (peer dependency >= 3) needs this; a no-op in Reanimated 4.
_reactNativeReanimated.default.addWhitelistedNativeProps({
  text: true,
  transitionKey: true
});
const AnimateableText = _reactNativeReanimated.default.createAnimatedComponent(_AnimateableText.AnimateableText);
var _default = exports.default = AnimateableText;
/** Without Reanimated's wrapper, so cheaper to mount: for text that only changes through props. */
//# sourceMappingURL=index.js.map