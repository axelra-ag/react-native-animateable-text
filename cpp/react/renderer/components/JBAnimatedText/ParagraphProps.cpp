/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

#include "ParagraphProps.h"

#include <react/featureflags/ReactNativeFeatureFlags.h>
#include <react/renderer/core/propsConversions.h>

namespace facebook::react {

// ADDED
// One prop of ours: copied from sourceProps when props are set through setProp (RN's iterator
// setter), otherwise read from rawProps with its default.
#define JB_PROP(name, defaultValue)                                    \
  name(                                                                \
      ReactNativeFeatureFlags::enableCppPropsIteratorSetter()          \
          ? sourceProps.name                                           \
          : convertRawProp(context, rawProps, #name, sourceProps.name, defaultValue))
// END ADDED

CParagraphProps::CParagraphProps( // EDITED
    const PropsParserContext& context,
    const CParagraphProps& sourceProps, // EDITED
    const RawProps& rawProps)
    : ParagraphProps(context, sourceProps, rawProps), // EDITED
      // ADDED
      JB_PROP(text, {}),
      JB_PROP(contentTransitionType, {"none"}),
      JB_PROP(contentTransitionDuration, {0}),
      JB_PROP(contentTransitionDirection, {"auto"}),
      JB_PROP(contentTransitionUnit, {"auto"}),
      JB_PROP(contentTransitionStagger, {0}),
      JB_PROP(contentTransitionScope, {"all"}),
      JB_PROP(contentTransitionMinInterval, {-1}),
      JB_PROP(contentTransitionDelay, {0}),
      JB_PROP(contentTransitionArriveDelay, {0}),
      JB_PROP(contentTransitionNeighbours, {"jump"}),
      JB_PROP(transitionKey, JBTransitionKey{}),
      JB_PROP(changeKey, JBTransitionKey{}),
      JB_PROP(revealType, {"none"}),
      JB_PROP(revealDuration, {0}),
      JB_PROP(revealDirection, {"up"}),
      JB_PROP(revealUnit, {"auto"}),
      JB_PROP(revealStagger, {0}),
      JB_PROP(revealDelay, {0})
// END ADDED
{};

// ADDED
#undef JB_PROP
// END ADDED

void CParagraphProps::setProp( // EDITED
    const PropsParserContext& context,
    RawPropsPropNameHash hash,
    const char* propName,
    const RawValue& value) {
  // All Props structs setProp methods must always, unconditionally,
  // call all super::setProp methods, since multiple structs may
  // reuse the same values.
  ParagraphProps::setProp(context, hash, propName, value); // EDITED

  static auto defaults = CParagraphProps{}; // EDITED

  // ADDED
  switch (hash) {
    RAW_SET_PROP_SWITCH_CASE_BASIC(text);
    RAW_SET_PROP_SWITCH_CASE_BASIC(contentTransitionType);
    RAW_SET_PROP_SWITCH_CASE_BASIC(contentTransitionDuration);
    RAW_SET_PROP_SWITCH_CASE_BASIC(contentTransitionDirection);
    RAW_SET_PROP_SWITCH_CASE_BASIC(contentTransitionUnit);
    RAW_SET_PROP_SWITCH_CASE_BASIC(contentTransitionStagger);
    RAW_SET_PROP_SWITCH_CASE_BASIC(contentTransitionScope);
    RAW_SET_PROP_SWITCH_CASE_BASIC(contentTransitionMinInterval);
    RAW_SET_PROP_SWITCH_CASE_BASIC(contentTransitionDelay);
    RAW_SET_PROP_SWITCH_CASE_BASIC(contentTransitionArriveDelay);
    RAW_SET_PROP_SWITCH_CASE_BASIC(contentTransitionNeighbours);
    RAW_SET_PROP_SWITCH_CASE_BASIC(transitionKey);
    RAW_SET_PROP_SWITCH_CASE_BASIC(changeKey);
    RAW_SET_PROP_SWITCH_CASE_BASIC(revealType);
    RAW_SET_PROP_SWITCH_CASE_BASIC(revealDuration);
    RAW_SET_PROP_SWITCH_CASE_BASIC(revealDirection);
    RAW_SET_PROP_SWITCH_CASE_BASIC(revealUnit);
    RAW_SET_PROP_SWITCH_CASE_BASIC(revealStagger);
    RAW_SET_PROP_SWITCH_CASE_BASIC(revealDelay);
  }
  // END ADDED
}

#ifdef RN_SERIALIZABLE_STATE

folly::dynamic CParagraphProps::getDiffProps(const Props* prevProps) const { // EDITED
  static const auto defaultProps = CParagraphProps(); // EDITED

  const CParagraphProps* oldProps = prevProps == nullptr
      ? &defaultProps
      : static_cast<const CParagraphProps*>(prevProps); // EDITED

  folly::dynamic result = ParagraphProps::getDiffProps(oldProps); // EDITED

  // ADDED
#define JB_DIFF_PROP(name) \
  if (name != oldProps->name) result[#name] = name
  JB_DIFF_PROP(text);
  JB_DIFF_PROP(contentTransitionType);
  JB_DIFF_PROP(contentTransitionDuration);
  JB_DIFF_PROP(contentTransitionDirection);
  JB_DIFF_PROP(contentTransitionUnit);
  JB_DIFF_PROP(contentTransitionStagger);
  JB_DIFF_PROP(contentTransitionScope);
  JB_DIFF_PROP(contentTransitionMinInterval);
  JB_DIFF_PROP(contentTransitionDelay);
  JB_DIFF_PROP(contentTransitionArriveDelay);
  JB_DIFF_PROP(contentTransitionNeighbours);
  // Android re-reads keys as strings; equal keys still give equal strings.
#define JB_DIFF_KEY(name) \
  if (name != oldProps->name) result[#name] = name.value.empty() ? folly::dynamic(nullptr) : folly::dynamic(name.value)
  JB_DIFF_KEY(transitionKey);
  JB_DIFF_KEY(changeKey);
#undef JB_DIFF_KEY
  JB_DIFF_PROP(revealType);
  JB_DIFF_PROP(revealDuration);
  JB_DIFF_PROP(revealDirection);
  JB_DIFF_PROP(revealUnit);
  JB_DIFF_PROP(revealStagger);
  JB_DIFF_PROP(revealDelay);
#undef JB_DIFF_PROP
  // END ADDED

  return result;
}

#endif
} // namespace facebook::react
