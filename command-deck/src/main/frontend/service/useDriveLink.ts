import {useEffect, useRef, useState} from "react";
import {DeviceInfoService} from "Frontend/generated/endpoints";
import {getService} from "Frontend/service/StatusService";
import {useLiveStatus} from "Frontend/service/useLiveStatus";
import {DriveLinkFrame, toDriveLinkFrame} from "Frontend/service/driveLink";

/**
 * Subscribes a component to the drive's USB link and seeds StatusService from the server, on mount
 * and on every socket re-open: the topic only carries changes, so a browser that missed one would
 * otherwise show the old state until the next.
 *
 * Opens the shared socket itself while `active`: the link is reported by whoever holds the drive
 * handle - a run included - so it must not depend on the dashboard's "Show status" poll.
 */
export function useDriveLink(active: boolean): DriveLinkFrame | null {
    const service = getService();
    const {connected} = useLiveStatus();
    const [frame, setFrame] = useState<DriveLinkFrame | null>(() => service.currentDriveLink);
    const seeded = useRef(false);

    useEffect(() => {
        const subscription = service.driveLink.subscribe(setFrame);
        return () => subscription.unsubscribe();
    }, [service]);

    useEffect(() => {
        if (!active) {
            return;
        }
        service.connectComponent(useDriveLink);
        return () => service.disconnectComponent(useDriveLink);
    }, [service, active]);

    useEffect(() => {
        if (!active) {
            seeded.current = false;
            return;
        }
        // Not on the way down: the call would fail against the lost server and rpcErrorPolicy would
        // toast it on every reconnect cycle.
        if (!connected && seeded.current) {
            return;
        }
        seeded.current = true;

        let cancelled = false;
        DeviceInfoService.driveLink()
            .then(status => {
                if (!cancelled) {
                    service.applyDriveLink(toDriveLinkFrame(status));
                }
            })
            .catch(() => {
                // Reported by the rpc middleware; the last known state stands.
            });

        return () => {
            cancelled = true;
        };
    }, [service, active, connected]);

    return frame;
}
