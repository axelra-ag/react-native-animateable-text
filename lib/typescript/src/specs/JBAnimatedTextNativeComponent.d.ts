import type { ViewProps } from 'react-native';
import type { Float, WithDefault } from 'react-native/Libraries/Types/CodegenTypes';
interface NativeProps extends ViewProps {
    text?: string;
    contentTransitionType?: WithDefault<string, 'none'>;
    contentTransitionDuration?: WithDefault<Float, 0>;
    contentTransitionDirection?: WithDefault<string, 'auto'>;
    contentTransitionUnit?: WithDefault<string, 'auto'>;
    contentTransitionStagger?: WithDefault<Float, 0>;
    contentTransitionScope?: WithDefault<string, 'all'>;
    contentTransitionMinInterval?: WithDefault<Float, -1>;
    contentTransitionDelay?: WithDefault<Float, 0>;
    contentTransitionArriveDelay?: WithDefault<Float, 0>;
    contentTransitionNeighbours?: WithDefault<string, 'jump'>;
    transitionKey?: string;
    changeKey?: string;
    revealType?: WithDefault<string, 'none'>;
    revealDuration?: WithDefault<Float, 0>;
    revealDirection?: WithDefault<string, 'up'>;
    revealUnit?: WithDefault<string, 'auto'>;
    revealStagger?: WithDefault<Float, 0>;
    revealDelay?: WithDefault<Float, 0>;
}
declare const _default: import("react-native/Libraries/Utilities/codegenNativeComponent").NativeComponentType<NativeProps>;
export default _default;
//# sourceMappingURL=JBAnimatedTextNativeComponent.d.ts.map