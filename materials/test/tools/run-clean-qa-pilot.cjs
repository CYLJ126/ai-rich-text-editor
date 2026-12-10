const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {randomUUID} = require('node:crypto');
const {setTimeout: delay} = require('node:timers/promises');
const {parseArgs} = require('node:util');
const {testRoot, defaultCredentials, readJson, readAccounts, readPlan, endpoint, post, login, logout} =
    require('./clean-pool-common.cjs');

const actor = 'U1';
const caseIds = ['QA-001', 'QA-019'];
const pendingStates = new Set(['ACCEPTED', 'WAITING_APPROVAL', 'QUEUED', 'RUNNING']);
const articleAi = '/article/ai';

function saveCapture(file, capture, initial = false) {
    const destination = initial ? file : `${file}.${randomUUID()}.tmp`;
    fs.writeFileSync(destination, JSON.stringify(capture, null, 2) + '\n', {mode: 0o600, flag: 'wx'});
    if (!initial) fs.renameSync(destination, file);
}

async function captureCase({base, token, directory, target, model, sample, manifest, visibleIds, modelSetup}) {
    const file = path.join(directory, `${sample.id}.json`);
    let capture;
    if (fs.existsSync(file)) {
        capture = readJson(file);
        assert.equal(capture.endpoint, base, '试跑记录指向不同的后端');
        assert.equal(capture.modelSetup, modelSetup, '试跑记录使用不同的模型准备证据');
        assert.deepEqual(capture.target, target, '试跑记录指向不同的文章会话');
        assert.equal(capture.caseId, sample.id);
        assert(capture.request, `${sample.id} 未保存完整请求，请先核对原文章会话 ${capture.operationKey}`);
        if (!capture.accepted && !capture.recoveredOperation) {
            try {
                capture.recoveredOperation = await post(base, articleAi + '/receipt', {
                    target,
                    key: capture.operationKey
                }, token);
                assert(capture.recoveredOperation, '原操作回执为空');
                saveCapture(file, capture);
            } catch (error) {
                if (error.httpStatus !== 404 || error.code !== 'NOT_FOUND') {
                    throw new Error(`${sample.id} 原提交未确认，已保留操作键 ${capture.operationKey}（${error.message}）`);
                }
            }
        }
    } else {
        capture = {
            caseId: sample.id, actor, endpoint: base, modelSetup, target,
            operationKey: `clean-pilot-${sample.id}-${randomUUID()}`
        };
        saveCapture(file, capture, true);
        const conversation = await post(base, articleAi + '/conversations/create', {target}, token, capture.operationKey + '-conv');
        assert(conversation.conversationId, '文章会话未返回会话 ID');
        capture.conversation = conversation;
        capture.request = {
            question: {
                target, text: sample.input.question, conversationId: conversation.conversationId, expectedVersion: 0,
                selection: {material: 'NONE', before: false, after: false}, references: [], usePreferences: false,
                binding: model.binding, capability: model.capability, budgetRef: model.budgetRef, maxInputTokens: 10000,
                generation: {maxOutputTokens: 1024, stopSequences: []}, timeoutSeconds: 55,
            },
            workspaceFilters: [],
        };
        saveCapture(file, capture);
    }

    if (!capture.accepted && !capture.recoveredOperation) {
        try {
            capture.accepted = await post(base, articleAi + '/retrieval/submit', capture.request, token, capture.operationKey);
        } catch (error) {
            if (error.httpStatus === 404 && !error.code) {
                throw new Error(`${error.message}，请核对运行中的后端是否已启用 arte.article.search.qa-enabled 并重启`);
            }
            throw error;
        }
        saveCapture(file, capture);
    }
    const invocationId = capture.accepted?.operation?.invocationId ?? capture.recoveredOperation?.invocationId;
    assert(invocationId, `${sample.id} 回执缺少调用 ID，原操作键 ${capture.operationKey}`);
    if (!capture.proposal) {
        const deadline = Date.now() + 75_000;
        do {
            capture.status = await post(base, '/ai/invocation/getInvocationStatus', {
                    scope: target.scope,
                    invocationId
                }, token,
                undefined, 8_000);
            if (!pendingStates.has(capture.status.state)) break;
            await delay(1500);
        } while (Date.now() < deadline);
        saveCapture(file, capture);
        assert(capture.status.state === 'SUCCEEDED',
            `${sample.id} 执行状态 ${capture.status.state}${capture.status.error?.code ? ` (${capture.status.error.code})` : ''}，调用 ${invocationId}`);
        capture.proposal = await post(base, articleAi + '/proposal', {target, invocationId}, token);
        saveCapture(file, capture);
    }

    const ranking = capture.accepted?.retrieval;
    assert(ranking?.mode === 'HYBRID', `${sample.id} 缺少原始 HYBRID 排名，调用 ${invocationId}`);
    assert(ranking.items.every(item => visibleIds.includes(item.match.article.articleId)), `${sample.id} 排名与 U1 候选范围不符`);
    assert(capture.proposal.text && capture.proposal.resultDigest && !capture.status.partial, `${sample.id} 没有完整回答`);
    const evidenceRanks = sample.evidence.map(evidence => {
        const article = manifest.articles.find(item => item.ref === evidence.article_ref);
        const rank = ranking.items.findIndex(item => item.match.article.articleId === article.article_id
            && item.match.article.revisionNo === article.revision_no && item.passage.includes(evidence.quote));
        return {articleRef: evidence.article_ref, rank: rank < 0 ? null : rank + 1};
    });
    capture.review = {evidenceRanks, expectedAnswer: sample.expected.reference_answer};
    saveCapture(file, capture);
    const ranks = evidenceRanks.map(item => item.rank ?? '未命中').join('、');
    console.log(`${sample.id} ${capture.status.state}，证据名次 ${ranks}，调用 ${invocationId}`);
    console.log(`证据 ${file}`);
    return evidenceRanks.every(item => item.rank !== null);
}

async function main() {
    const {values} = parseArgs({
        options: {
            'base-url': {type: 'string', default: process.env.ARTE_EVAL_BASE_URL}, 'run-dir': {type: 'string'},
            'model-setup': {type: 'string'}, credentials: {type: 'string', default: defaultCredentials},
            apply: {type: 'boolean'}, help: {type: 'boolean'},
        }
    });
    if (values.help) {
        console.log('node materials/test/tools/run-clean-qa-pilot.cjs --base-url <本机 /arte 地址> --run-dir <清洁组目录> --model-setup <模型准备证据> [--apply]');
        return;
    }
    assert(values['base-url'] && values['run-dir'] && values['model-setup'], '请提供 --base-url、--run-dir 和 --model-setup');
    const base = endpoint(values['base-url']);
    const runDir = path.resolve(values['run-dir']);
    const {plan, manifest} = readPlan(path.join(runDir, 'plan.json'));
    const scope = readJson(path.join(runDir, 'scope.json'));
    const visibleIds = scope.visible_article_ids_by_actor[actor];
    assert.deepEqual([...scope.active_article_ids].sort(), [...plan.allowed_article_ids].sort(), '清洁组候选池与计划不符');
    assert.deepEqual([...visibleIds].sort(), [...plan.visible_article_ids_by_actor[actor]].sort(), 'U1 可见范围与计划不符');
    const modelSetup = path.resolve(values['model-setup']);
    const setup = readJson(modelSetup);
    const model = setup.ready?.[actor];
    assert(setup.endpoint === base && setup.state === 'READY' && setup.profile.maxOutputTokens === 1024 && model?.binding
        && model.capability && model.budgetRef, 'U1 模型准备证据与本轮地址或生成配置不符');
    const anchor = manifest.articles.find(item => item.author_ref === actor && item.workspace_ref === 'P1'
        && item.tenant_id === model.scope.tenantId && item.workspace_id === model.scope.workspaceId && visibleIds.includes(item.article_id));
    assert(anchor, 'U1 的评测模型空间内缺少可读的文章会话锚点');
    const target = {scope: model.scope, articleId: anchor.article_id};
    const samples = new Map(fs.readFileSync(path.join(testRoot, 'dataset.jsonl'), 'utf8').trim().split('\n')
        .map(line => JSON.parse(line)).map(sample => [sample.id, sample]));
    for (const id of caseIds) {
        assert(plan.case_ids.includes(id) && samples.get(id)?.input.actor === actor, `${id} 不属于本轮 U1 计划`);
        console.log(`${id} ${actor} ${samples.get(id).input.question}`);
    }
    if (!values.apply) {
        console.log('离线预览完成。加入 --apply 后提交真实问答。');
        return;
    }
    const directory = path.join(runDir, 'pilot');
    fs.mkdirSync(directory, {recursive: true, mode: 0o700});
    const token = await login(base, actor, readAccounts(values.credentials).get(actor));
    try {
        const scores = [];
        for (const id of caseIds) {
            scores.push(await captureCase({
                base,
                token,
                directory,
                target,
                model,
                sample: samples.get(id),
                manifest,
                visibleIds,
                modelSetup
            }));
        }
        assert(scores.every(Boolean), '至少一题的冻结引文未进入 Top 5，请检查试跑证据');
        console.log('两题均取得完整回答并命中冻结证据。请复核回答及实际入模记录。');
    } finally {
        await logout(base, actor, token);
    }
}

main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
