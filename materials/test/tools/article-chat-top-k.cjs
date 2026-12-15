const assert = require('node:assert/strict');
const {createHash, randomUUID} = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const {parseArgs} = require('node:util');
const {endpoint, login, logout, post, readAccounts, readJson} = require('./clean-pool-common.cjs');
const {saveCapture} = require('./clean-qa-common.cjs');

const commands = '/ai/chat/commands/';
const sleepMs = 500;
const terminal = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'INTERRUPTED', 'UNKNOWN']);
const settingsFields = ['binding', 'capability', 'modelBudgetRef', 'maxInputTokens', 'generation', 'timeoutSeconds'];

function digest(value) {
    return createHash('sha256').update(JSON.stringify(value)).digest('hex');
}

function modelSettings(value) {
    assert(settingsFields.every(key => value[key] !== undefined), '缺少固定的模型和容量配置');
    return Object.fromEntries(settingsFields.map(key => [key, value[key]]));
}

function cnyUnits(value) {
    const amount = String(value);
    assert(/^\d+(\.\d{1,6})?$/.test(amount), '人民币费用须为非负金额，最多六位小数');
    const [yuan, fraction = ''] = amount.split('.');
    return BigInt(yuan) * 1000000n + BigInt(fraction.padEnd(6, '0'));
}

function reserve(directory, cap) {
    const file = path.join(directory, 'authorized-fees.json');
    const ledger = fs.existsSync(file) ? readJson(file) : {maximumUnits: cap.toString(), holds: {}};
    assert.equal(ledger.maximumUnits, cap.toString(), '原批次的预算上限不同');
    let held = Object.values(ledger.holds).reduce((sum, value) => sum + BigInt(value), 0n);
    assert(held <= cap, '原批次报价累计已经超过预算');
    return (key, fees) => {
        assert(fees.length > 0 && fees.every(fee => fee.currency === 'CNY'), '仅接受人民币预检报价');
        const amount = fees.reduce((sum, fee) => sum + cnyUnits(fee.amount), 0n);
        if (Object.hasOwn(ledger.holds, key)) {
            assert.equal(ledger.holds[key], amount.toString(), '原执行的计费上限已经变化');
            return;
        }
        assert(held + amount <= cap, '本次报价会超过批次累计预算');
        held += amount;
        ledger.holds[key] = amount.toString();
        saveCapture(file, ledger);
    };
}

async function capture(base, token, item, file, resources, settings, hold, expected, conversationId) {
    const existed = fs.existsSync(file);
    const identity = digest({base, item, resources, settings});
    const journal = existed ? readJson(file) : {identity, createKey: randomUUID(), operationKey: randomUUID(), conversationId};
    assert.equal(journal.identity, identity, '评测条件和原记录不一致');
    const save = () => saveCapture(file, journal);
    if (!existed) {
        fs.writeFileSync(file, JSON.stringify(journal, null, 2) + '\n', {mode: 0o600, flag: 'wx'});
    }
    const {target, text} = item;
    const {scope} = target;
    if (!journal.conversationId) {
        const {conversationId} = await post(base, '/article/ai/conversations/public-create', {
            target, title: `Top K 评测 ${item.id}`, settings: {assistant: null, tools: []},
        }, token, journal.createKey);
        assert(conversationId);
        journal.conversationId = conversationId;
        save();
    }
    const query = {scope, conversationId: journal.conversationId};
    if (!journal.plan || !journal.submissionStarted && Date.parse(journal.plan.expiresAt) <= Date.now()) {
        const [current, defaults] = await Promise.all([
            post(base, '/ai/conversation/getConversationExecutionState', query, token),
            post(base, commands + 'defaults/get', query, token),
        ]);
        journal.intent = {
            conversationId: journal.conversationId, conversationVersion: current.version, defaultsVersion: defaults.version,
            text, assistant: {mode: 'NONE', values: []}, tools: {mode: 'NONE', values: []}, historyMode: item.historyMode ?? 'NONE',
            resources, ...modelSettings(settings),
        };
        save();
        const start = performance.now();
        journal.plan = await post(base, commands + 'preflight', {scope, intent: journal.intent}, token);
        journal.preflightMs = Math.round(performance.now() - start);
        save();
    }
    if (expected) {
        assert.deepEqual(journal.plan.materials.resolved, expected, '实际候选与冻结名次前缀不同');
    }
    if (!hold) return journal;
    const original = {...query, operationKey: journal.operationKey};
    if (!journal.receipt) {
        journal.receipt = await post(base, commands + 'status', original, token);
        if (!journal.receipt) {
            assert(Date.parse(journal.plan.expiresAt) > Date.now(), '原预检已过期，需保留此记录并另开评测目录');
            hold(journal.operationKey, journal.plan.fees);
            journal.submissionStarted = true;
            save();
            journal.receipt = await post(base, commands + 'send', {
                scope, intent: journal.intent, confirmation: journal.plan.confirmation, mode: 'ONCE',
            }, token, journal.operationKey);
        }
        save();
    }
    const deadline = Date.now() + (settings.timeoutSeconds + 15) * 1000;
    while (journal.receipt.state === 'PENDING' && Date.now() < deadline) {
        await delay(sleepMs);
        journal.receipt = await post(base, commands + 'status', original, token);
        assert(journal.receipt, '原操作的受理状态无法核对');
        save();
    }
    if (journal.receipt.state !== 'ACCEPTED') return journal;
    const {executionId, turnId} = journal.receipt;
    assert.equal(journal.receipt.kind, 'INVOCATION');
    const invocation = {scope, invocationId: executionId};
    if (journal.status?.state === 'UNKNOWN') {
        journal.status = await post(base, '/ai/invocation/getInvocationStatus', invocation, token);
        save();
    }
    while (!terminal.has(journal.status?.state) && Date.now() < deadline) {
        journal.status = await post(base, '/ai/invocation/getInvocationStatus', invocation, token);
        save();
        if (!terminal.has(journal.status.state)) await delay(sleepMs);
    }
    if (journal.status?.state === 'SUCCEEDED' && !journal.answer) {
        journal.answer = await post(base, commands + 'result-evidence', {
            scope, candidate: {conversationId: query.conversationId, turnId, candidate: {kind: 'INVOCATION', executionId}},
        }, token);
        save();
    }
    return journal;
}

async function frozenTrial(base, token, item, file) {
    const identity = digest({base, item});
    const trial = fs.existsSync(file) ? readJson(file) : {identity, operationKey: randomUUID()};
    assert.equal(trial.identity, identity, '同一冻结记录的条件发生变化');
    const save = () => saveCapture(file, trial);
    if (trial.selections) return trial;
    if (!trial.conversationId) {
        save();
        const created = await post(base, '/article/ai/conversations/public-create', {
            target: item.target, title: `固定候选评测 ${item.id}`, settings: {assistant: null, tools: []},
        }, token, trial.operationKey);
        trial.conversationId = created.conversationId;
        save();
    }
    const target = {...item.target, revision: item.revision, conversationId: trial.conversationId};
    const result = await post(base, '/article/ai/chat-trial/prepare', {target, question: item.text}, token);
    assert.equal(result.topK, 32, '固定候选须从 Top 32 实例取得');
    const candidates = result.evidence.map(item => item.reference);
    assert(candidates.length && candidates.every(ref => ref.resourceId === target.articleId
        && ref.version === String(target.revision) && ref.contentDigest && ref.rangeRef?.startsWith('@md1:evidence:')),
    '候选超出固定文章或修订');
    const selections = {};
    for (const k of [5, 10, 20]) {
        const items = result.evidence.slice(0, k).map(item => item.index);
        selections[k] = await post(base, '/article/ai/chat-trial/apply', {target, token: result.token, items}, token);
    }
    trial.candidates = candidates;
    trial.selections = selections;
    save();
    return trial;
}

async function main() {
    const {values} = parseArgs({options: {
        'base-url': {type: 'string'}, plan: {type: 'string'}, credentials: {type: 'string'},
        output: {type: 'string'}, k: {type: 'string', default: 'all'}, send: {type: 'boolean'}, help: {type: 'boolean'},
        'top5-url': {type: 'string'}, 'top10-url': {type: 'string'}, 'top20-url': {type: 'string'}, seed: {type: 'boolean'},
        'max-cny': {type: 'string'}, 'parallel-actors': {type: 'string', default: '1'}, 'trial-paired': {type: 'boolean'},
    }});
    if (values.help) {
        console.log('node materials/test/tools/article-chat-top-k.cjs --plan FILE --credentials FILE --output DIR [--seed --base-url URL | --k 5|10|20|all --top5-url URL --top10-url URL --top20-url URL] [--send --max-cny AMOUNT]');
        console.log('Use --trial-paired --base-url URL to replay three prefixes of one authorized Top 32 trial in the same conversation, with conversation history disabled.');
        return;
    }
    assert(!(values.seed && values.send), '候选冻结阶段只运行本地预检');
    assert(!(values.seed && values['trial-paired']), '候选冻结方式互斥');
    assert(!values.send || values['max-cny'], '真实发送须指定批次总报价上限');
    const plan = readJson(values.plan);
    const accounts = readAccounts(values.credentials);
    const output = path.resolve(values.output);
    const ks = values.k === 'all' ? [5, 10, 20] : [Number(values.k)];
    assert(ks.every(k => [5, 10, 20].includes(k)), '只能手工指定 Top 5、10 或 20');
    const trialPaired = values['trial-paired'];
    const base = values.seed || trialPaired ? endpoint(values['base-url']) : null;
    const instances = new Map(values.seed ? [] : ks.map(k => [k, trialPaired ? base : endpoint(values[`top${k}-url`])]));
    assert(Array.isArray(plan.cases) && plan.cases.length > 0, '缺少专项样本');
    assert(new Set(plan.cases.map(item => item.id)).size === plan.cases.length, '专项样本 ID 重复');
    const concurrency = Number(values['parallel-actors']);
    assert(Number.isSafeInteger(concurrency) && concurrency >= 1 && concurrency <= 4, '并发账号数只允许 1 到 4');
    fs.mkdirSync(output, {mode: 0o700, recursive: true});
    const lockPath = path.join(output, '.send-lock');
    const lock = values.send ? fs.openSync(lockPath, 'wx', 0o600) : undefined;
    const tokens = new Map();
    async function loginFor(url, actor) {
        const byActor = tokens.get(url) ?? new Map();
        tokens.set(url, byActor);
        if (!byActor.has(actor)) byActor.set(actor, await login(url, actor, accounts.get(actor)));
        return byActor.get(actor);
    }
    let unfinished = 0;
    try {
        const hold = values.send ? reserve(output, cnyUnits(values['max-cny'])) : undefined;
        const byActor = Map.groupBy(plan.cases, item => item.actor);
        async function runActor(actorCases) {
            for (const item of actorCases) {
                assert(/^[A-Za-z0-9_-]+$/.test(item.id) && Number.isSafeInteger(item.revision) && item.revision > 0);
                const {actor, target, settings} = item;
                const dynamic = {resourceType: 'article', resourceId: target.articleId, version: String(item.revision), rangeRef: '@retrieve-v1'};
                try {
                    if (trialPaired) {
                        const token = await loginFor(base, actor);
                        const trial = await frozenTrial(base, token, item, path.join(output, item.id + '-trial.json'));
                        for (const k of ks) {
                            const refs = trial.candidates.slice(0, k).map(ref => ({
                                ...ref, rangeRef: ref.rangeRef.replace('@md1:evidence:', '@md1:trial-evidence:'),
                            }));
                            const run = await capture(base, token, item, path.join(output, `${item.id}-top${k}.json`),
                                [trial.selections[k]], settings, hold, refs, trial.conversationId);
                            if (values.send && run.status?.state !== 'SUCCEEDED') unfinished++;
                            console.log(`${item.id} Top ${k} ${run.status?.state ?? run.receipt?.state ?? 'PREFLIGHT'}，固定候选 ${refs.length}，选入 ${run.plan.materials.included.length}`);
                        }
                        continue;
                    }
                    const file = path.join(output, item.id + '-candidates.json');
                    const seed = base ? await capture(base, await loginFor(base, actor), item, file, [dynamic], settings, false)
                        : readJson(file);
                    if (base) {
                        console.log(`${item.id} 已冻结 ${seed.plan.materials.resolved.length} 个候选`);
                        continue;
                    }
                    const ranked = seed.plan.materials.resolved;
                    assert.deepEqual(modelSettings(seed.intent), modelSettings(settings), '排序与本轮模型或容量配置不同');
                    assert.equal(seed.intent.text, item.text, '排序与本轮问题不同');
                    assert(ranked.length > 0 && ranked.every(ref => ref.resourceId === dynamic.resourceId
                        && ref.version === dynamic.version && ref.contentDigest && ref.rangeRef?.startsWith('@md1:evidence:')),
                    '候选超出固定文章或修订');
                    for (const [k, url] of instances) {
                        const run = await capture(url, await loginFor(url, actor), item, path.join(output, `${item.id}-top${k}.json`),
                            [dynamic], settings, hold, ranked.slice(0, k));
                        const state = run.status?.state ?? run.receipt?.state ?? 'PREFLIGHT';
                        if (values.send && state !== 'SUCCEEDED') unfinished++;
                        console.log(`${item.id} Top ${k} ${state}，候选 ${ranked.length}，选入 ${run.plan.materials?.included.length ?? 0}`);
                    }
                } catch (error) {
                    unfinished++;
                    console.error(`${item.id} ${error.message}`);
                }
            }
        }
        const actors = [...byActor.values()];
        for (let i = 0; i < actors.length; i += concurrency) {
            const group = await Promise.allSettled(actors.slice(i, i + concurrency).map(runActor));
            for (const result of group) {
                if (result.status === 'rejected') throw result.reason;
            }
        }
    } finally {
        for (const [url, byActor] of tokens) {
            for (const [actor, token] of byActor) await logout(url, actor, token);
        }
        if (lock !== undefined) {
            fs.closeSync(lock);
            fs.unlinkSync(lockPath);
        }
    }
    if (unfinished) process.exitCode = 1;
}

if (require.main === module) {
    main().catch(error => {
        console.error(error.message);
        process.exitCode = 1;
    });
}

module.exports = {capture, cnyUnits, reserve};
