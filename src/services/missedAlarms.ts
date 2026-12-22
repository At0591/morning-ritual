// Did the alarm ring? Pure logic for the missed-alarm card.
//
// The native ring log lists every alarm booked with Android and every alarm
// that really fired. An alarm that was due but has no fire near its time did
// not ring. The readiness check then gives the most likely cause and a fix.
//
// Kept free of native imports so it can be unit tested.

import type { RingLog, RingLogEntry, RingReadiness } from '../../modules/alarm-scheduler/src';
import { localDateKey, shiftDateKey } from '../utils/dates';

/** A fire this long before the booked time still counts (clock drift, early delivery). */
export const EARLY_MS = 2 * 60 * 1000;
/** A fire this long after the booked time still counts (Doze can delay a little). */
export const LATE_MS = 20 * 60 * 1000;
/** Don't call an alarm missed until it is this far past due. */
export const GRACE_MS = 3 * 60 * 1000;

/**
 * Alarms that were due between `since` and `now - GRACE_MS` and never fired,
 * newest first.
 */
export function findMissedAlarms(log: RingLog, opts: { now: number; since: number }): RingLogEntry[] {
  return log.expected
    .filter((e) => e.at >= opts.since && e.at <= opts.now - GRACE_MS)
    .filter(
      (e) => !log.fired.some((f) => f.taskId === e.taskId && f.at >= e.at - EARLY_MS && f.at <= e.at + LATE_MS)
    )
    .sort((a, b) => b.at - a.at);
}

export type MissedFix = 'exact-alarms' | 'notifications' | 'battery' | null;

export type MissedCause = { reason: string; fix: MissedFix };

/** The most likely reason an alarm did not ring, from what the phone allows now. */
export function likelyCause(r: RingReadiness): MissedCause {
  if (!r.exactAlarms) {
    return { reason: 'The "Alarms and reminders" permission for KindRise is off.', fix: 'exact-alarms' };
  }
  if (!r.notifications) {
    return { reason: 'Notifications for KindRise are turned off.', fix: 'notifications' };
  }
  if (!r.batteryUnrestricted) {
    return { reason: 'Battery saving may have stopped KindRise in the background.', fix: 'battery' };
  }
  return {
    reason: 'The phone may have been off or restarting at that time, or a cleaner app closed KindRise.',
    fix: null,
  };
}

/** "Your 6:30 alarm this morning did not ring." */
export function describeMissed(entry: RingLogEntry, now: Date, label: string): string {
  const at = new Date(entry.at);
  const time = at.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  const today = localDateKey(now);
  const key = localDateKey(at);
  const when =
    key === today
      ? at.getHours() < 12
        ? 'this morning'
        : 'today'
      : key === shiftDateKey(today, -1)
      ? 'yesterday'
      : `on ${at.toLocaleDateString([], { weekday: 'long' })}`;
  return `Your ${time} ${label} ${when} did not ring.`;
}

/** A warning before the test alarm when the alarm would be hard to hear. */
export function volumeWarning(r: RingReadiness): string | null {
  if (r.maxAlarmVolume <= 0) return null;
  if (r.alarmVolume === 0) return 'Your alarm volume is off, so you will not hear it. Turn the alarm volume up first.';
  if (r.alarmVolume / r.maxAlarmVolume < 0.3) {
    return 'Your alarm volume is low. KindRise turns it up to full if you do not touch the alarm, but it starts quiet.';
  }
  return null;
}
