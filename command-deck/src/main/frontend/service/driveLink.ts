/**
 * The pure rules behind the drive's USB link indicator: parsing `/topic/frequency-inverter-link`,
 * ordering it against the `DeviceInfoService.driveLink()` seed, and what the panel says. Free of
 * STOMP, React and the generated client so Vitest's node environment can load it.
 */

/** Mirrors the Java `DriveLinkStatus.State`. */
export type DriveLinkState = 'UP' | 'DOWN' | 'UNKNOWN';

/** Mirrors the Java record `DriveLinkStatus`. */
export interface DriveLinkFrame {
    state: DriveLinkState;
    /** Server wall clock of the change, epoch millis; null while UNKNOWN. */
    sinceMillis: number | null;
}

export const DRIVE_LINK_UNKNOWN: DriveLinkFrame = {state: 'UNKNOWN', sinceMillis: null};

/** Anything the server would not send reads as UNKNOWN, never as a healthy link. */
export function toDriveLinkFrame(value: {state?: string | null, sinceMillis?: number | null} | null | undefined): DriveLinkFrame {
    const state = value?.state;
    if (state !== 'UP' && state !== 'DOWN') {
        return DRIVE_LINK_UNKNOWN;
    }
    const since = value?.sinceMillis;
    return {state, sinceMillis: typeof since === 'number' ? since : null};
}

/** Throws on a body that is not JSON. */
export function parseDriveLinkFrame(body: string): DriveLinkFrame {
    return toDriveLinkFrame(JSON.parse(body));
}

/**
 * False when `next` is older than what is shown: the HTTP seed can answer after a newer topic frame.
 * The server stamps every change, so a later change carries a later or equal time; UNKNOWN never
 * replaces a known state, since the server never goes back to it.
 */
export function shouldApplyDriveLink(previous: DriveLinkFrame | null, next: DriveLinkFrame): boolean {
    if (previous === null || previous.sinceMillis === null) {
        return true;
    }
    if (next.sinceMillis === null) {
        return false;
    }
    return next.sinceMillis >= previous.sinceMillis;
}

export interface DriveLinkView {
    tone: 'ok' | 'lost' | 'unknown';
    label: string;
    /** True when the drive's last readings must not be read as live. */
    valuesStale: boolean;
}

/** Whole seconds since the change, never negative even if the browser clock is behind the server's. */
export function driveLinkAgeSeconds(frame: DriveLinkFrame, nowMillis: number): number | null {
    if (frame.sinceMillis === null) {
        return null;
    }
    return Math.max(0, Math.floor((nowMillis - frame.sinceMillis) / 1000));
}

export function describeDriveLink(frame: DriveLinkFrame | null, nowMillis: number, formatAge: (seconds: number) => string): DriveLinkView {
    if (frame === null || frame.state === 'UNKNOWN') {
        return {tone: 'unknown', label: 'USB link: unknown (drive not opened yet)', valuesStale: false};
    }
    if (frame.state === 'UP') {
        return {tone: 'ok', label: 'USB link: connected', valuesStale: false};
    }
    const age = driveLinkAgeSeconds(frame, nowMillis);
    const since = age === null ? '' : ` for ${formatAge(age)}`;
    return {tone: 'lost', label: `USB link: LOST${since} — reconnecting…`, valuesStale: true};
}
