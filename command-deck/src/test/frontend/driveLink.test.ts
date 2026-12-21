/** The drive USB link indicator's rules: parsing, seed-vs-topic ordering, and what the panel says. */
import { describe, expect, it } from 'vitest';
import {
  DRIVE_LINK_UNKNOWN,
  describeDriveLink,
  driveLinkAgeSeconds,
  parseDriveLinkFrame,
  shouldApplyDriveLink,
  toDriveLinkFrame,
} from '../../main/frontend/service/driveLink.js';

const age = (seconds: number) => `${seconds} s`;

describe('parseDriveLinkFrame', () => {
  it('reads the server record', () => {
    expect(parseDriveLinkFrame('{"state":"DOWN","sinceMillis":1234}')).toEqual({ state: 'DOWN', sinceMillis: 1234 });
  });

  it('reads anything unexpected as UNKNOWN, never as a healthy link', () => {
    expect(parseDriveLinkFrame('{"state":"up","sinceMillis":1}')).toEqual(DRIVE_LINK_UNKNOWN);
    expect(toDriveLinkFrame(undefined)).toEqual(DRIVE_LINK_UNKNOWN);
    expect(toDriveLinkFrame({ state: 'UNKNOWN' })).toEqual(DRIVE_LINK_UNKNOWN);
  });

  it('throws on a body that is not JSON', () => {
    expect(() => parseDriveLinkFrame('nope')).toThrow();
  });
});

describe('shouldApplyDriveLink', () => {
  const up = { state: 'UP' as const, sinceMillis: 2000 };
  const down = { state: 'DOWN' as const, sinceMillis: 1000 };

  it('applies anything over nothing or UNKNOWN', () => {
    expect(shouldApplyDriveLink(null, down)).toBe(true);
    expect(shouldApplyDriveLink(DRIVE_LINK_UNKNOWN, down)).toBe(true);
  });

  it('drops a seed that answered after a newer topic frame', () => {
    expect(shouldApplyDriveLink(up, down)).toBe(false);
    expect(shouldApplyDriveLink(down, up)).toBe(true);
  });

  it('never goes back to UNKNOWN once a state is known', () => {
    expect(shouldApplyDriveLink(up, DRIVE_LINK_UNKNOWN)).toBe(false);
  });
});

describe('describeDriveLink', () => {
  it('says connected for UP, and keeps the values live', () => {
    expect(describeDriveLink({ state: 'UP', sinceMillis: 0 }, 5000, age))
      .toEqual({ tone: 'ok', label: 'USB link: connected', valuesStale: false });
  });

  it('says LOST with the outage age for DOWN, and marks the values stale', () => {
    const view = describeDriveLink({ state: 'DOWN', sinceMillis: 1000 }, 13_500, age);
    expect(view.tone).toBe('lost');
    expect(view.valuesStale).toBe(true);
    expect(view.label).toBe('USB link: LOST for 12 s — reconnecting…');
  });

  it('says unknown before any handle reported', () => {
    expect(describeDriveLink(null, 0, age).tone).toBe('unknown');
    expect(describeDriveLink(DRIVE_LINK_UNKNOWN, 0, age).valuesStale).toBe(false);
  });

  it('never shows a negative age when the browser clock is behind the server', () => {
    expect(driveLinkAgeSeconds({ state: 'DOWN', sinceMillis: 10_000 }, 9_000)).toBe(0);
  });
});
