'use strict';

const assert = require('node:assert/strict');
const {test} = require('node:test');
const {watchScheduler} = require('./r7-watch-scheduler.cjs');

test('a queued rotation covers same-slot renewals and keeps the earliest deadline visible', {timeout: 2000}, async () => {
    const launched = [];
    const scheduler = watchScheduler({
        intervalMs: 1,
        maxConnecting: 1,
        deadlineOf: item => item.deadline,
        canLaunch: () => true,
        launch: item => launched.push(item),
        observe: () => {},
    });
    try {
        const renewal = scheduler.enqueue({slot: 1, reason: 'lease-renew', deadline: 9});
        const first = scheduler.enqueue({slot: 0, reason: 'rotate', deadline: 20});
        const urgent = scheduler.enqueue({slot: 1, reason: 'rotate', deadline: 9});
        const redundant = scheduler.enqueue({slot: 1, reason: 'renew', deadline: 9});
        assert.deepEqual(await Promise.all([renewal, first, urgent, redundant]), [false, true, true, false]);
        assert.deepEqual(launched.map(item => [item.slot, item.reason]), [[1, 'rotate'], [0, 'rotate']]);
    } finally {
        scheduler.close();
    }
});

test('a slot waiting for connected does not block another slot or exceed the in-flight cap', {timeout: 2000}, async () => {
    const started = Promise.withResolvers();
    const release = Promise.withResolvers();
    const launched = [];
    const scheduler = watchScheduler({
        intervalMs: 1,
        maxConnecting: 2,
        deadlineOf: item => item.deadline,
        canLaunch: () => true,
        launch(item) {
            launched.push(item.slot);
            if (item.reason === 'lease-renew') {
                started.resolve();
                return release.promise;
            }
        },
        observe: () => {},
    });
    try {
        const renewal = scheduler.enqueue({slot: 1, reason: 'lease-renew', deadline: 9});
        await started.promise;
        const blocked = scheduler.enqueue({slot: 1, reason: 'rotate', deadline: 9});
        const other = scheduler.enqueue({slot: 2, reason: 'rotate', deadline: 20});
        assert.equal(await other, true);
        assert.deepEqual(launched, [1, 2]);
        assert.equal(scheduler.peakConnecting(), 2);
        release.resolve();
        assert.deepEqual(await Promise.all([renewal, blocked]), [true, true]);
        assert.deepEqual(launched, [1, 2, 1]);
    } finally {
        release.resolve();
        scheduler.close();
    }
});
