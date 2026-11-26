'use strict';

/**
 * Orders pending R7 probe connections by the expiry of the watch they replace.
 * A rotation fulfils a pending renewal for the same slot. Once a request has
 * started, that slot stays reserved until the replacement is ready or fails.
 */
function watchScheduler({intervalMs, maxConnecting, deadlineOf, canLaunch, launch, observe}) {
    const queued = new Map();
    const connecting = new Set();
    let earliestLaunch = 0;
    let timer = null;
    let closed = false;
    let peakConnecting = 0;

    function wake() {
        if (closed || timer !== null || !queued.size || connecting.size >= maxConnecting) {
            return;
        }
        const delay = Math.max(0, Math.ceil(earliestLaunch - performance.now()));
        timer = setTimeout(dispatch, delay);
    }

    function dispatch() {
        timer = null;
        if (performance.now() < earliestLaunch) {
            wake();
            return;
        }
        let selected;
        let earliestDeadline = Infinity;
        for (const entry of queued.values()) {
            if (connecting.has(entry.item.slot)) {
                continue;
            }
            const deadline = deadlineOf(entry.item);
            if (selected === undefined || deadline < earliestDeadline) {
                selected = entry;
                earliestDeadline = deadline;
            }
        }
        if (!selected) {
            return;
        }
        const {item, resolve, reject} = selected;
        queued.delete(item.slot);
        if (!canLaunch(item)) {
            observe('skipped', item);
            resolve(false);
            wake();
            return;
        }
        connecting.add(item.slot);
        peakConnecting = Math.max(peakConnecting, connecting.size);
        earliestLaunch = performance.now() + intervalMs;
        observe('grant', item);
        Promise.resolve().then(() => launch(item)).then(() => resolve(true), reject).finally(() => {
            connecting.delete(item.slot);
            wake();
        });
        wake();
    }

    function enqueue(item) {
        if (closed) {
            return Promise.resolve(false);
        }
        const previous = queued.get(item.slot);
        if (previous) {
            const isRenewal = previous.item.reason === 'renew' || previous.item.reason === 'lease-renew';
            if (item.reason !== 'rotate' || !isRenewal) {
                observe('superseded', item);
                return Promise.resolve(false);
            }
            observe('superseded', previous.item);
            previous.resolve(false);
        }
        return new Promise((resolve, reject) => {
            observe('queue', item);
            queued.set(item.slot, {item, resolve, reject});
            wake();
        });
    }

    function close() {
        closed = true;
        clearTimeout(timer);
        for (const {item, resolve} of queued.values()) {
            observe('cancelled', item);
            resolve(false);
        }
        queued.clear();
    }

    return {enqueue, close, hasPending: slot => queued.has(slot) || connecting.has(slot),
        peakConnecting: () => peakConnecting};
}

module.exports = {watchScheduler};
