// Guards for the rules in the design and development playbooks: every control
// has a screen-reader role, no text is under 12sp, and Home shows the current
// streak once.
import { readdirSync, readFileSync, statSync } from 'fs';
import { join } from 'path';
import { KeyboardAvoidingView, ScrollView } from 'react-native';
import { fireEvent, render, screen, within } from '@testing-library/react-native';
import { HomeScreen } from '../HomeScreen';
import { OnboardingFlow } from '../OnboardingFlow';
import { localDateKey, shiftDateKey } from '../../utils/dates';
import { GoodThingScreen } from '../morning/GoodThingScreen';
import { typography } from '../../theme';

jest.mock('../../components/DawnTimesCard', () => ({ DawnTimesCard: () => null }));
jest.mock('../../components/DebugPanel', () => ({ DebugPanel: () => null }));

jest.mock('react-native-safe-area-context', () => ({
  useSafeAreaInsets: () => ({ top: 0, bottom: 0, left: 0, right: 0 }),
}));

// Animations need native code, so tests use a plain View.
jest.mock('react-native-reanimated', () => {
  const { View } = jest.requireActual('react-native');
  return { __esModule: true, default: { View }, FadeInRight: { duration: () => undefined } };
});

const SRC = join(__dirname, '..', '..');

function tsxFiles(dir: string): string[] {
  return readdirSync(dir).flatMap((name) => {
    const path = join(dir, name);
    if (statSync(path).isDirectory()) return name === '__tests__' ? [] : tsxFiles(path);
    return path.endsWith('.tsx') ? [path] : [];
  });
}

/** The opening tag of every touchable in a file, up to its closing ">". */
function touchableTags(source: string): string[] {
  return [...source.matchAll(/<(TouchableOpacity|Pressable)\b/g)].map((match) => {
    let depth = 0;
    let end = match.index;
    while (end < source.length && !(source[end] === '>' && depth === 0)) {
      if (source[end] === '{') depth++;
      if (source[end] === '}') depth--;
      end++;
    }
    return source.slice(match.index, end);
  });
}

test('every touchable has a screen-reader role', () => {
  const missing = tsxFiles(SRC)
    // The debug panel only exists in development builds.
    .filter((file) => !file.endsWith('DebugPanel.tsx'))
    .flatMap((file) =>
      touchableTags(readFileSync(file, 'utf8'))
        .filter((tag) => !tag.includes('accessibilityRole'))
        .map(() => file)
    );
  expect(missing).toEqual([]);
});

test('no text style is under 12sp', () => {
  for (const style of Object.values(typography)) expect(style.fontSize).toBeGreaterThanOrEqual(12);
});

// Android grows small text more than big text, so with large text on, a fixed
// line height ends up shorter than the letters and cuts the bottom of a g.
test('heading text uses the line height of its font', () => {
  const isHeading = /\.\.\.typography\.(display|title|heading)\b|fontFamily: fonts\.display/;
  // These only ever hold a time, and digits have nothing below the line.
  const digitsOnly = ['alarmTime', 'timeBtnText', 'time'];
  const fixed = tsxFiles(SRC).flatMap((file) =>
    [...readFileSync(file, 'utf8').matchAll(/(\w+): \{([^{}]*)\}/g)]
      .filter(([, name, body]) => isHeading.test(body) && /lineHeight/.test(body) && !digitsOnly.includes(name))
      .map(([, name]) => `${file}: ${name}`)
  );
  expect(fixed).toEqual([]);
  for (const style of [typography.display, typography.title, typography.heading]) expect(style).not.toHaveProperty('lineHeight');
});

test('large times have a line height that fits them', () => {
  const clipped = tsxFiles(SRC).flatMap((file) =>
    [...readFileSync(file, 'utf8').matchAll(/(\w+): \{([^{}]*)\}/g)]
      .filter(([, , body]) => {
        const size = Number(/fontSize: (\d+)/.exec(body)?.[1] ?? 0);
        const line = Number(/lineHeight: (\d+)/.exec(body)?.[1] ?? Infinity);
        return line < size * 1.12;
      })
      .map(([, name]) => `${file}: ${name}`)
  );
  expect(clipped).toEqual([]);
});

function renderHome(lastCompletedDate: string) {
  const noop = () => {};
  return render(
    <HomeScreen
      pick={{
        task: { id: 't1', text: 'Drink a glass of water', theme: 'body', estSeconds: 60, verification: 'checkin', sources: [], sourceKeys: [] },
        candidatePoolSize: 1,
        excludedByRepeat: 0,
      } as unknown as React.ComponentProps<typeof HomeScreen>['pick']}
      streak={{ currentStreak: 23, lastCompletedDate, graceDays: 0, longestStreak: 31, totalCompleted: 47 } as React.ComponentProps<typeof HomeScreen>['streak']}
      chains={[{ theme: 'body', chainCount: 3, lastChainDate: lastCompletedDate, longestChain: 3, completedAt: null, earnedBadge: false }]}
      history={[]}
      journal={[]}
      analyticsConsent="denied"
      onAnalyticsConsent={noop}
      alarmStatus="none"
      nextAlarm={null}
      lockScreenAccessMissing={false}
      alarmHelpDismissed
      onDismissAlarmHelp={noop}
      onFixAlarmPermission={noop}
      onRetryAlarm={noop}
      onFixLockScreenAccess={noop}
      onSetAlarmAt={noop}
      missedAlarm={null}
      onFixMissedAlarm={noop}
      onDismissMissedAlarm={noop}
      showTestAlarmCard={false}
      testAlarmAt={null}
      onTestAlarm={noop}
      onDismissTestAlarm={noop}
    />
  );
}

test('Home shows the current streak once', () => {
  renderHome(localDateKey());
  expect(screen.getAllByText(/23/)).toHaveLength(1);
  expect(screen.getByText('31')).toBeTruthy();
  expect(screen.getByText('47')).toBeTruthy();
});

test('Home stops showing a streak and chain after a missed day', () => {
  renderHome(shiftDateKey(localDateKey(), -1));
  expect(screen.getByText('23-day streak')).toBeTruthy();
  expect(screen.getByText(/^3-day body chain$/i)).toBeTruthy();
  screen.unmount();
  renderHome(shiftDateKey(localDateKey(), -2));
  expect(screen.queryByText(/-day/)).toBeNull();
  expect(screen.getByText('No current streak')).toBeTruthy();
});

test('onboarding can be used with a screen reader', () => {
  render(<OnboardingFlow onComplete={() => {}} />);
  expect(screen.getByLabelText('Step 1 of 3')).toBeTruthy();
  fireEvent.press(screen.getByRole('button', { name: 'Next' }));
  expect(screen.getByRole('radio', { name: /Mix it up/, checked: true })).toBeTruthy();
  fireEvent.press(screen.getByRole('radio', { name: /Mind/ }));
  expect(screen.getByRole('radio', { name: /Mind/, checked: true })).toBeTruthy();
  fireEvent.press(screen.getByRole('button', { name: 'Next' }));
  expect(screen.getByRole('button', { name: "I'm ready" })).toBeTruthy();
});

test('the button that stops the alarm stays above the keyboard', () => {
  const onSave = jest.fn();
  render(<GoodThingScreen onSave={onSave} />);
  const name = 'Save and stop alarm';
  // Outside the scroll area, inside a view that makes room for the keyboard.
  expect(within(screen.UNSAFE_getByType(ScrollView)).queryByRole('button', { name })).toBeNull();
  expect(screen.UNSAFE_getByType(KeyboardAvoidingView).props.behavior).toBe('padding');
  fireEvent.changeText(screen.getByLabelText('Your line for today'), 'quiet coffee');
  fireEvent.press(screen.getByRole('button', { name }));
  expect(onSave).toHaveBeenCalledWith('quiet coffee');
});
