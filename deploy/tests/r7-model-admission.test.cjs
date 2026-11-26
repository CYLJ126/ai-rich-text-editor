'use strict';

const assert = require('node:assert/strict');
const {test} = require('node:test');
const {modelAdmissionWindow} = require('./r7-model-admission.cjs');

test('nominal stagger keeps the active admission when both models are on schedule', () => {
    assert.deepEqual(modelAdmissionWindow({
        plannedAt: 19_000,
        oldExpectedEnd: 46_000,
        pendingModelEnds: [48_000, 45_400],
        modelBudgetMs: 48_000,
        openingMs: 5_000,
    }), {earliestAt: 19_000, latestAt: 39_000, maxQueueMs: 39_500});
});

test('retains execution margin for the active model when the idle start slips by 19.407 seconds', () => {
    assert.deepEqual(modelAdmissionWindow({
        plannedAt: 19_000,
        oldExpectedEnd: 46_000,
        pendingModelEnds: [48_000, 19_407 + 45_000],
        modelBudgetMs: 48_000,
        openingMs: 5_000,
    }), {earliestAt: 24_907, latestAt: 39_000, maxQueueMs: 39_500});
});

test('reports incompatible model and watch margins for the caller to stop the run', () => {
    const window = modelAdmissionWindow({
        plannedAt: 21_000,
        oldExpectedEnd: 44_000,
        pendingModelEnds: [45_000, 78_000],
        modelBudgetMs: 45_000,
        openingMs: 15_000,
    });
    assert.equal(window.earliestAt, 35_500);
    assert.equal(window.latestAt, 27_000);
    assert.ok(window.earliestAt > window.latestAt);
});
