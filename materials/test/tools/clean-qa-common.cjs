const assert = require('node:assert/strict');
const fs = require('node:fs');
const {randomUUID} = require('node:crypto');
const {setTimeout: delay} = require('node:timers/promises');
const {readJson, post} = require('./clean-pool-common.cjs');

const articleAi = '/article/ai';
const pendingStates = new Set(['ACCEPTED', 'WAITING_APPROVAL', 'QUEUED', 'RUNNING']);

function writeAtomic(file, text) {
    const temporary = file + '.' + randomUUID() + '.tmp';
    try {
        fs.writeFileSync(temporary, text, {mode: 0o600, flag: 'wx'});
        fs.renameSync(temporary, file);
    } finally {
        fs.rmSync(temporary, {force: true});
    }
}

function saveCapture(file, capture) {
    writeAtomic(file, JSON.stringify(capture, null, 2) + '\n');
}

function evaluationTarget(actor, model, manifest, visibleIds) {
    const workspaceRef = `P${actor.slice(1)}`;
    const anchor = manifest.articles.find(item => item.author_ref === actor && item.workspace_ref === workspaceRef
        && item.tenant_id === model.scope.tenantId && item.workspace_id === model.scope.workspaceId && visibleIds.includes(item.article_id));
    assert(anchor, `${actor} 的评测模型空间内缺少可读的文章会话锚点`);
    return {scope: model.scope, articleId: anchor.article_id};
}

async function captureInvocation({
                                     file, actor, base, token, target, model, sample, modelSetup,
                                     operationPrefix, maxOutputTokens = 1024, timeoutSeconds = 55
                                 }) {
    const save = () => saveCapture(file, capture);
    const exists = fs.existsSync(file);
    const capture = exists ? readJson(file) : {
        caseId: sample.id, actor, endpoint: base, modelSetup, target,
        operationKey: `${operationPrefix}-${sample.id}-${randomUUID()}`,
    };
    assert.equal(capture.caseId, sample.id);
    assert.equal(capture.actor, actor, '记录的评测账号不一致');
    assert.equal(capture.endpoint, base, '记录指向不同的后端');
    assert.equal(capture.modelSetup, modelSetup, '记录使用不同的模型准备证据');
    assert.deepEqual(capture.target, target, '记录指向不同的文章会话');
    if (!exists) fs.writeFileSync(file, JSON.stringify(capture, null, 2) + '\n', {mode: 0o600, flag: 'wx'});

    if (!capture.request) {
        const conversation = await post(base, articleAi + '/conversations/create', {target}, token, capture.operationKey + '-conv');
        assert(conversation.conversationId, '文章会话未返回会话 ID');
        capture.conversation = conversation;
        capture.request = {
            question: {
                target, text: sample.input.question, conversationId: conversation.conversationId, expectedVersion: 0,
                selection: {material: 'NONE', before: false, after: false}, references: [], usePreferences: false,
                binding: model.binding, capability: model.capability, budgetRef: model.budgetRef, maxInputTokens: 10000,
                generation: {maxOutputTokens, stopSequences: []}, timeoutSeconds,
            },
            workspaceFilters: [],
        };
        save();
    }
    const question = capture.request.question;
    assert.equal(question.text, sample.input.question, '保存的请求与冻结题目不一致');
    assert.deepEqual(question.binding, model.binding, '保存的请求使用不同的模型版本');
    assert.deepEqual(question.capability, model.capability, '保存的请求使用不同的模型能力');
    assert.equal(question.budgetRef, model.budgetRef, '保存的请求使用不同的预算');
    assert.equal(question.generation.maxOutputTokens, maxOutputTokens, '保存的请求使用不同的输出上限');
    assert.equal(question.timeoutSeconds, timeoutSeconds, '保存的请求使用不同的执行时限');

    if (capture.rejection) return capture;
    if (exists && !capture.accepted && !capture.recoveredOperation) {
        try {
            capture.recoveredOperation = await post(base, articleAi + '/receipt', {
                target,
                key: capture.operationKey
            }, token);
            assert(capture.recoveredOperation, '原操作回执为空');
            save();
        } catch (error) {
            if (error.httpStatus !== 404 || error.code !== 'NOT_FOUND') {
                throw new Error(`${sample.id} 原提交未确认，已保留操作键 ${capture.operationKey}（${error.message}）`);
            }
        }
    }
    if (!capture.accepted && !capture.recoveredOperation) {
        try {
            capture.accepted = await post(base, articleAi + '/retrieval/submit', capture.request, token, capture.operationKey);
        } catch (error) {
            if (error.httpStatus === 404 && !error.code) {
                throw new Error(`${error.message}，请核对运行中的后端是否已启用 arte.article.search.qa-enabled 并重启`);
            }
            const rejected = error.code === 'INDEX_NOT_READY'
                || ([400, 403, 409, 422].includes(error.httpStatus) && error.code && error.code !== 'IDEMPOTENCY_CONFLICT');
            if (!rejected) throw error;
            capture.rejection = {status: error.httpStatus, code: error.code, message: error.message};
        }
        save();
        if (capture.rejection) return capture;
    }

    const invocationId = capture.accepted?.operation?.invocationId ?? capture.recoveredOperation?.invocationId;
    assert(invocationId, `${sample.id} 回执缺少调用 ID，原操作键 ${capture.operationKey}`);
    if (!capture.proposal && (!capture.status || pendingStates.has(capture.status.state) || capture.status.state === 'UNKNOWN')) {
        const deadline = Date.now() + (timeoutSeconds + 20) * 1000;
        do {
            capture.status = await post(base, '/ai/invocation/getInvocationStatus', {
                scope: target.scope,
                invocationId
            }, token, undefined, 8000);
            if (!pendingStates.has(capture.status.state)) break;
            await delay(1500);
        } while (Date.now() < deadline);
        save();
        assert(!pendingStates.has(capture.status.state), `${sample.id} 调用 ${invocationId} 仍为 ${capture.status.state}，重跑命令可继续核对`);
    }
    if (!capture.proposal && capture.status.state === 'SUCCEEDED' && !capture.status.partial) {
        capture.proposal = await post(base, articleAi + '/proposal', {target, invocationId}, token);
        save();
    }
    return capture;
}

module.exports = {captureInvocation, evaluationTarget, saveCapture, writeAtomic};
