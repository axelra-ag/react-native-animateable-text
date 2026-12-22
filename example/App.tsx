import * as React from 'react';
import { BackHandler, Linking, LogBox, Platform, Settings } from 'react-native';
import { useFonts } from 'expo-font';
import { AnimatedTextScreen } from './src/animated/AnimatedTextScreen';
import { IBM_PLEX_FONTS } from './src/animated/settings';
import { BenchScreen } from './src/bench/BenchScreen';
import { HomeScreen } from './src/home/HomeScreen';
import { ParityScreen } from './src/parity/ParityScreen';
import { PlainScrollScreen } from './src/plain/PlainScrollScreen';

LogBox.ignoreAllLogs();

type Route =
  | { screen: 'home' }
  | { screen: 'animated'; params: Record<string, string>; requestId: number }
  | { screen: 'plain' }
  | { screen: 'bench'; params: Record<string, string> }
  | {
      screen: 'parity';
      page: number;
      pageSize: number;
      isPerturbed: boolean;
      autoAdvanceMs: number;
      runId: string;
      requestId: number;
    };

const HOME: Route = { screen: 'home' };

const parityRoute = (params: Record<string, string> = {}): Route => ({
  screen: 'parity',
  page: Number(params.page ?? 0),
  pageSize: Number(params.pageSize ?? 4),
  isPerturbed: params.perturb === '1',
  autoAdvanceMs: Number(params.autoAdvanceMs ?? 0),
  runId: params.runId ?? 'manual',
  requestId: Date.now(),
});

// animateabletext://home
// animateabletext://animated?transition=roll&stagger=30&duration=200&only=chart,slider&autorun=1
// animateabletext://animated?only=key&autorun=1
// animateabletext://animated?only=reveal&reveal=roll&revealDelay=300&autorun=1
// animateabletext://plain
// animateabletext://bench?kind=toggle&count=100&transition=roll
// animateabletext://parity?page=0&pageSize=4&perturb=1&autoAdvanceMs=2500&runId=abc
function parseRoute(url: string | null): Route | null {
  if (!url) return null;
  const match = url.match(/^animateabletext:\/\/([^?]+)(?:\?(.*))?$/);
  if (!match) return null;
  const params = Object.fromEntries(
    (match[2] ?? '')
      .split('&')
      .filter(Boolean)
      .map((pair) => pair.split('=').map(decodeURIComponent))
  );
  if (match[1] === 'parity') return parityRoute(params);
  if (match[1] === 'animated') return { screen: 'animated', params, requestId: Date.now() };
  if (match[1] === 'plain') return { screen: 'plain' };
  if (match[1] === 'bench') return { screen: 'bench', params };
  // Content transitions used to be their own section.
  if (match[1] === 'transitions') return { screen: 'animated', params, requestId: Date.now() };
  if (match[1] === 'home') return HOME;
  return null;
}

export default function App() {
  const [route, setRoute] = React.useState<Route>(HOME);
  useFonts(IBM_PLEX_FONTS);

  React.useEffect(() => {
    Linking.getInitialURL().then((url) => {
      // iOS: `xcrun simctl launch <udid> com.animateable.text.example -JBInitialRoute '<url>'`
      // opens a route without a deep link (and its "Open in…?" prompt): launch arguments land in
      // NSUserDefaults, which Settings reads.
      const launchRoute = Platform.OS === 'ios' ? Settings.get('JBInitialRoute') : undefined;
      const initial = parseRoute(url) ?? parseRoute(typeof launchRoute === 'string' ? launchRoute : null);
      if (initial) setRoute(initial);
    });
    const subscription = Linking.addEventListener('url', ({ url }) => {
      const next = parseRoute(url);
      if (next) setRoute(next);
    });
    return () => subscription.remove();
  }, []);

  React.useEffect(() => {
    if (route.screen === 'home') return;
    const subscription = BackHandler.addEventListener('hardwareBackPress', () => {
      setRoute(HOME);
      return true;
    });
    return () => subscription.remove();
  }, [route.screen]);

  const goHome = () => setRoute(HOME);

  if (route.screen === 'parity') {
    return (
      <ParityScreen
        key={route.requestId}
        page={route.page}
        pageSize={route.pageSize}
        isPerturbed={route.isPerturbed}
        autoAdvanceMs={route.autoAdvanceMs}
        runId={route.runId}
        onPageChange={(page) => setRoute({ ...route, page })}
        onBack={goHome}
      />
    );
  }
  if (route.screen === 'animated') {
    return <AnimatedTextScreen key={route.requestId} params={route.params} onBack={goHome} />;
  }
  if (route.screen === 'bench') {
    return <BenchScreen params={route.params} />;
  }
  if (route.screen === 'plain') {
    return <PlainScrollScreen onBack={goHome} />;
  }
  return (
    <HomeScreen
      onOpen={(id) => {
        if (id === 'parity') setRoute(parityRoute());
        else if (id === 'animated') setRoute({ screen: id, params: {}, requestId: Date.now() });
        else setRoute({ screen: id });
      }}
    />
  );
}
