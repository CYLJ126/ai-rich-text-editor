'use strict';

/**
 * 在验收探针中给后继模型留出排队和结算时间，同时保留本组的 SSE 换接窗口。
 * 另一条已受理调用可能先取得许可，因此按已观察的在途模型最迟预计结束时刻计算。
 */
function modelAdmissionWindow({plannedAt, oldExpectedEnd, pendingModelEnds, modelBudgetMs, openingMs}) {
    const maxQueueMs = 90_000 - modelBudgetMs - 2_500;
    const earliestAt = Math.max(plannedAt, ...pendingModelEnds.map(end => end - maxQueueMs));
    const latestAt = oldExpectedEnd - openingMs - 2_000;
    return {earliestAt, latestAt, maxQueueMs};
}

module.exports = {modelAdmissionWindow};
