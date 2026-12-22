/*
 * Custom: RN's autolinking calls <library>_ModuleProvider for every library with a CMakeLists
 * (react-native.config.js `cmakeListsPath`). This one has no TurboModules.
 */

#pragma once

#include <ReactCommon/JavaTurboModule.h>
#include <ReactCommon/TurboModule.h>
#include <jsi/jsi.h>
#include <react/renderer/components/JBAnimatedText/ParagraphComponentDescriptor.h>

namespace facebook::react {

JSI_EXPORT
std::shared_ptr<TurboModule> JBAnimatedText_ModuleProvider(
        const std::string &moduleName,
        const JavaTurboModule::InitParams &params) {
    return nullptr;
}

} // namespace facebook::react