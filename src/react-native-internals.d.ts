declare module 'react-native/Libraries/NativeComponent/ViewConfig' {
    export type PartialViewConfig = {
        validAttributes?: Record<string, unknown>;
        directEventTypes?: Record<
            string,
            {
                registrationName?: string;
            }
        >;
        bubblingEventTypes?: Record<
            string,
            {
                phasedRegistrationNames?: {
                    captured?: string;
                    bubbled?: string;
                    skipBubbling?: string;
                };
            }
        >;
        uiViewClassName?: string;
    };

    export function createViewConfig<T extends PartialViewConfig>(
        partialViewConfig: T,
    ): T;
}

// The hook RN's own <Text> and <Pressable> use.
declare module 'react-native/Libraries/Pressability/usePressability' {
    import type { GestureResponderEvent, Insets } from 'react-native';

    type Handler = (event: GestureResponderEvent) => void;

    export default function usePressability(
        config: {
            readonly disabled?: boolean | null;
            readonly pressRectOffset?: Insets | null;
            readonly onLongPress?: Handler | null;
            onPress?: Handler;
            onPressIn?: Handler;
            onPressOut?: Handler;
        } | null,
    ): null | {
        onClick: Handler;
        onResponderGrant: Handler;
        onResponderMove: Handler;
        onResponderRelease: Handler;
        onResponderTerminate: Handler;
        onResponderTerminationRequest: () => boolean;
        onStartShouldSetResponder: () => boolean;
    };
}
