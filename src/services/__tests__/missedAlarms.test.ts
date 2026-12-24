import {
  EARLY_MS,
  GRACE_MS,
  LATE_MS,
  describeMissed,
  findMissedAlarms,
  likelyCause,
  volumeWarning,
} from '../missedAlarms';
import type { RingReadiness } from '../../../modules/alarm-scheduler/src';

const MIN = 60 * 1000;
const now = new Date(2026, 10, 21, 9, 0).getTime(); // 21 Nov 2026, 9:00 local
const at630 = new Date(2026, 10, 21, 6, 30).getTime();

const ready: RingReadiness = {
  alarmVolume: 7,
  maxAlarmVolume: 7,
  exactAlarms: true,
  fullScreen: true,
  overlay: true,
  batteryUnrestricted: true,
  notifications: true,
};

describe('findMissedAlarms', () => {
  it('reports an alarm that was due and never fired', () => {
    const log = { expected: [{ taskId: 'a', at: at630 }], fired: [] };
    expect(findMissedAlarms(log, { now, since: 0 })).toEqual([{ taskId: 'a', at: at630 }]);
  });

  it('does not report an alarm that fired on time, a little early or a little late', () => {
    for (const firedAt of [at630, at630 - EARLY_MS, at630 + LATE_MS]) {
      const log = { expected: [{ taskId: 'a', at: at630 }], fired: [{ taskId: 'a', at: firedAt }] };
      expect(findMissedAlarms(log, { now, since: 0 })).toEqual([]);
    }
  });

  it('does not count a fire of a different alarm or a fire far from the booked time', () => {
    const log = {
      expected: [{ taskId: 'a', at: at630 }],
      fired: [
        { taskId: 'checkin', at: at630 },
        { taskId: 'a', at: at630 + LATE_MS + MIN },
      ],
    };
    expect(findMissedAlarms(log, { now, since: 0 })).toHaveLength(1);
  });

  it('waits for the grace period before calling an alarm missed', () => {
    const due = now - GRACE_MS + MIN;
    const log = { expected: [{ taskId: 'a', at: due }], fired: [] };
    expect(findMissedAlarms(log, { now, since: 0 })).toEqual([]);
  });

  it('ignores alarms before `since` (already seen or before the log existed)', () => {
    const log = { expected: [{ taskId: 'a', at: at630 }], fired: [] };
    expect(findMissedAlarms(log, { now, since: at630 + 1 })).toEqual([]);
  });

  it('returns the newest missed alarm first', () => {
    const older = at630 - 24 * 60 * MIN;
    const log = { expected: [{ taskId: 'a', at: older }, { taskId: 'a', at: at630 }], fired: [] };
    expect(findMissedAlarms(log, { now, since: 0 }).map((e) => e.at)).toEqual([at630, older]);
  });
});

describe('likelyCause', () => {
  it('names the exact-alarm permission first', () => {
    expect(likelyCause({ ...ready, exactAlarms: false, notifications: false }).fix).toBe('exact-alarms');
  });

  it('then notifications, then battery', () => {
    expect(likelyCause({ ...ready, notifications: false }).fix).toBe('notifications');
    expect(likelyCause({ ...ready, batteryUnrestricted: false }).fix).toBe('battery');
  });

  it('has no fix when everything is allowed', () => {
    expect(likelyCause(ready).fix).toBeNull();
  });
});

describe('describeMissed', () => {
  it('says this morning, yesterday or the weekday', () => {
    const today = new Date(now);
    expect(describeMissed({ taskId: 'a', at: at630 }, today, 'alarm')).toMatch(/alarm this morning did not ring\.$/);
    const yesterday = at630 - 24 * 60 * MIN;
    expect(describeMissed({ taskId: 'a', at: yesterday }, today, 'alarm')).toMatch(/yesterday did not ring\.$/);
    const lastWeek = at630 - 3 * 24 * 60 * MIN;
    expect(describeMissed({ taskId: 'a', at: lastWeek }, today, 'alarm')).toMatch(/ on \w+ did not ring\.$/);
  });
});

describe('volumeWarning', () => {
  it('warns when the alarm volume is off or low, not when it is fine', () => {
    expect(volumeWarning({ ...ready, alarmVolume: 0 })).toMatch(/off/);
    expect(volumeWarning({ ...ready, alarmVolume: 1 })).toMatch(/low/);
    expect(volumeWarning(ready)).toBeNull();
  });
});
