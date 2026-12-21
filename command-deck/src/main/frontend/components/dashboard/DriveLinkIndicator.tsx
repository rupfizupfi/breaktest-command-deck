import React, {useEffect, useState} from "react";
import {formatAge} from "Frontend/components/dashboard/StaleValue";
import {describeDriveLink, DriveLinkFrame} from "Frontend/service/driveLink";
import './DriveLinkIndicator.css';

/**
 * The drive's USB link, as the server last reported it. While it is lost the label counts the
 * outage, so it re-renders once a second then and only then.
 */
export default function DriveLinkIndicator({frame}: {frame: DriveLinkFrame | null}): React.JSX.Element {
    const [now, setNow] = useState(() => Date.now());
    const down = frame?.state === 'DOWN';

    useEffect(() => {
        if (!down) {
            return;
        }
        setNow(Date.now());
        const tick = window.setInterval(() => setNow(Date.now()), 1000);
        return () => window.clearInterval(tick);
    }, [down]);

    const view = describeDriveLink(frame, now, formatAge);
    return (
        <p className={`drive-link drive-link--${view.tone}`} role={down ? 'alert' : 'status'}>
            <span className="drive-link__dot" aria-hidden="true"/>
            {view.label}
        </p>
    );
}
