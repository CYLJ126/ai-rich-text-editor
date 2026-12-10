const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {randomUUID} = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const {isDeepStrictEqual, parseArgs} = require('node:util');
const {testRoot, readJson} = require('./clean-pool-common.cjs');

const indexOptions = {
    'elasticsearch-namespace': {type: 'string'},
    'embedding-model': {type: 'string'},
    'embedding-model-version': {type: 'string'},
    'chunker-version': {type: 'string'},
};

function indexConfig(values) {
    const fields = {
        elasticsearch_namespace: values['elasticsearch-namespace'],
        embedding_model: values['embedding-model'],
        embedding_model_version: values['embedding-model-version'],
        chunker_version: values['chunker-version'],
    };
    return Object.fromEntries(Object.entries(fields).filter(([, value]) => value !== undefined));
}

function evidenceRef(directory, file) {
    const relative = path.relative(fs.realpathSync(directory), fs.realpathSync(file));
    assert(relative && !relative.startsWith('..' + path.sep) && relative !== '..' && !path.isAbsolute(relative),
        '取证文件须位于本轮目录内');
    return relative;
}

function updateRun(directory, update) {
    const file = path.join(directory, 'run.json');
    const lock = file + '.lock';
    fs.closeSync(fs.openSync(lock, 'wx', 0o600));
    try {
        const original = readJson(file);
        const next = structuredClone(original);
        update(next);
        if (isDeepStrictEqual(original, next)) return false;
        const temporary = file + '.' + randomUUID() + '.tmp';
        try {
            fs.writeFileSync(temporary, JSON.stringify(next, null, 2) + '\n', {mode: 0o600, flag: 'wx'});
            fs.renameSync(temporary, file);
        } finally {
            fs.rmSync(temporary, {force: true});
        }
        return true;
    } finally {
        fs.unlinkSync(lock);
    }
}

function recordScope(run, directory, suppliedConfig = {}) {
    const plan = readJson(path.join(directory, 'plan.json'));
    const scope = readJson(path.join(directory, 'scope.json'));
    const captureFile = path.resolve(directory, scope.capture_ref);
    const reference = evidenceRef(directory, captureFile);
    const capture = readJson(captureFile);
    const manifest = readJson(path.join(testRoot, 'corpus-manifest.json'));
    assert(run.retrieval && run.dataset === plan.dataset && run.corpus_profile === plan.profile, '范围证据与本轮计划不一致');
    assert(capture.database_check?.passed && capture.failures?.length === 0, '候选池核对未通过');
    assert.deepEqual([...scope.active_article_ids].sort(), [...plan.allowed_article_ids].sort(), '实际候选池与计划不一致');
    assert.deepEqual(scope.visible_article_ids_by_actor, plan.visible_article_ids_by_actor, '账号实际可见范围与计划不一致');
    for (const workspace of manifest.workspaces) {
        const status = capture.index_status?.[workspace.ref];
        assert(status?.indexAvailable && status.rebuild?.state === 'READY' && status.rebuild.activeGeneration
            && status.pending === 0 && status.failed === 0
            && status.rebuild.scope.tenantId === workspace.tenant_id && status.rebuild.scope.workspaceId === workspace.workspace_id,
            `${workspace.ref} 缺少可用的索引代次证据`);
    }
    assert(!run.test_database || run.test_database === capture.database, '证据中的评测库与本轮不一致');
    const {elasticsearch_namespace: namespace, ...retrieval} = {...capture.index_config, ...suppliedConfig};
    if (namespace !== undefined) run.elasticsearch_namespace = namespace;
    Object.assign(run.retrieval, retrieval);
    run.test_database = capture.database;
    run.scope_evidence_ref = 'scope.json';
    run.index_generation = reference;
}

function plannedActors(directory) {
    const plan = readJson(path.join(directory, 'plan.json'));
    if (plan.visible_article_ids_by_actor) return Object.keys(plan.visible_article_ids_by_actor).sort();
    const cases = new Set(plan.case_ids);
    const samples = fs.readFileSync(path.join(testRoot, 'dataset.jsonl'), 'utf8').trim().split('\n').map(line => JSON.parse(line));
    return [...new Set(samples.filter(sample => cases.has(sample.id)).map(sample => sample.input.actor))].sort();
}

function recordModel(run, directory, file, maxResponseBytes) {
    const setup = readJson(file);
    const reference = evidenceRef(directory, file);
    const actors = plannedActors(directory);
    assert(run.generation && setup.state === 'READY' && actors.length && actors.every(actor => setup.ready?.[actor]),
        '模型证据未覆盖本轮全部评测账号');
    if (run.scope_evidence_ref) {
        const scope = readJson(path.join(directory, run.scope_evidence_ref));
        const capture = readJson(path.join(directory, scope.capture_ref));
        assert.equal(setup.endpoint, capture.base, '模型证据与候选池证据的后端地址不一致');
    }
    const manifest = readJson(path.join(testRoot, 'corpus-manifest.json'));
    for (const actor of actors) {
        const workspace = manifest.workspaces.find(item => item.ref === `P${actor.slice(1)}` && item.owner_ref === actor);
        const model = setup.ready[actor];
        assert(workspace && workspace.workspace_id === model.scope?.workspaceId && workspace.tenant_id === model.scope?.tenantId
            && model.binding?.version && model.capability?.version && model.budgetRef, `${actor} 的模型和个人空间证据不匹配`);
    }
    const {profile, catalog} = setup;
    assert(profile?.remoteModel && Number.isSafeInteger(profile.maxOutputTokens) && catalog?.planRef?.id && catalog.planRef.version,
        '模型证据缺少已发布方案或生成上限');
    const observedLimit = catalog.connection?.maxResponseBytes;
    assert(!observedLimit || maxResponseBytes === undefined || observedLimit === maxResponseBytes, 'SSE 上限与已核对的供应商连接不一致');
    const maxBytes = observedLimit ?? maxResponseBytes
        ?? (run.generation.evidence_ref === reference ? run.generation.max_response_bytes ?? undefined : undefined);
    if (maxBytes !== undefined) assert(Number.isSafeInteger(maxBytes) && maxBytes > 0, '无效的 SSE 响应字节上限');
    run.generation = {
        ...run.generation,
        status: 'configured',
        provider: catalog.connection?.providerId ?? 'deepseek',
        model: profile.remoteModel,
        model_version: `${catalog.planRef.id}@${catalog.planRef.version}`,
        max_output_tokens: profile.maxOutputTokens,
        max_response_bytes: maxBytes ?? null,
        budget_per_account: {amount: profile.budgetPerAccount, currency: profile.currency},
        evidence_ref: reference,
    };
    delete run.generation.reason;
    run.actor_and_scope_instance_map = Object.fromEntries(actors.map(actor => [actor, setup.ready[actor].scope]));
}

function recordPilot(run, directory) {
    const cases = ['QA-001', 'QA-019'];
    const plan = readJson(path.join(directory, 'plan.json'));
    assert(run.retrieval && run.generation?.evidence_ref && cases.every(id => plan.case_ids.includes(id)), '本轮缺少清洁组正向试题或模型证据');
    const model = readJson(path.join(directory, run.generation.evidence_ref)).ready.U1;
    for (const id of cases) {
        const capture = readJson(path.join(directory, 'pilot', id + '.json'));
        const question = capture.request?.question;
        assert(capture.caseId === id && capture.actor === 'U1' && capture.status?.state === 'SUCCEEDED'
            && capture.accepted?.retrieval?.mode === 'HYBRID' && question?.generation?.maxOutputTokens === run.generation.max_output_tokens,
            `${id} 试跑结果与本轮检索和模型配置不一致`);
        assert.deepEqual(question.binding, model.binding, `${id} 使用了不同的固定模型版本`);
        assert.deepEqual(question.capability, model.capability, `${id} 使用了不同的固定模型能力`);
        assert.equal(question.budgetRef, model.budgetRef, `${id} 使用了不同的预算账户`);
    }
    Object.assign(run.retrieval, {mode: 'HYBRID', observation: 'rag_ranker', top_k: 5});
}

function startExecution(run, directory, values) {
    const execution = {'concurrency': 'concurrency', 'timeout-ms': 'timeout_ms', 'cache-policy': 'cache_policy'};
    for (const [option, field] of Object.entries(execution)) {
        if (values[option] !== undefined) run.execution[field] = option === 'cache-policy' ? values[option] : Number(values[option]);
    }
    run.run_at ??= new Date().toISOString();
    execFileSync(values.python, ['-c', 'import json, sys; from pathlib import Path; from run_validation import load_run; load_run(Path(sys.argv[1]), run=json.load(sys.stdin))', directory], {
        cwd: testRoot,
        input: JSON.stringify(run),
        stdio: ['pipe', 'inherit', 'inherit'],
        env: {...process.env, PYTHONDONTWRITEBYTECODE: '1'},
    });
}

function main() {
    const {values} = parseArgs({
        options: {
            'run-dir': {type: 'string'},
            scope: {type: 'boolean'}, ...indexOptions,
            'model-evidence': {type: 'string'},
            'max-response-bytes': {type: 'string'},
            pilot: {type: 'boolean'},
            runner: {type: 'string'},
            reviewer: {type: 'string', multiple: true},
            'application-commit': {type: 'string'},
            'prompt-version': {type: 'string'},
            start: {type: 'boolean'},
            concurrency: {type: 'string'},
            'timeout-ms': {type: 'string'},
            'cache-policy': {type: 'string'},
            python: {type: 'string', default: 'python3'},
            help: {type: 'boolean'},
        }
    });
    if (values.help) {
        console.log('node materials/test/tools/run-metadata.cjs --run-dir <轮次目录> [--scope] [--model-evidence <准备证据>] [--pilot] [--start]');
        console.log('索引可选参数：--elasticsearch-namespace、--embedding-model、--embedding-model-version、--chunker-version。旧模型证据可补 --max-response-bytes。');
        console.log('运行可选参数：--runner、--reviewer（可重复）、--application-commit、--prompt-version。--start 校验运行配置，可传 --concurrency、--timeout-ms、--cache-policy。');
        return;
    }
    assert(values['run-dir'], '请指定 --run-dir');
    assert(values['model-evidence'] || values['max-response-bytes'] === undefined, '旧版 SSE 上限须与 --model-evidence 一起指定');
    assert(values.start || ['concurrency', 'timeout-ms', 'cache-policy'].every(key => values[key] === undefined), '运行参数须与 --start 一起指定');
    const directory = path.resolve(values['run-dir']);
    const config = indexConfig(values);
    const changed = updateRun(directory, run => {
        if (values.scope || Object.keys(config).length) recordScope(run, directory, config);
        if (values['model-evidence']) {
            const limit = values['max-response-bytes'] === undefined ? undefined : Number(values['max-response-bytes']);
            recordModel(run, directory, path.resolve(values['model-evidence']), limit);
        }
        if (values.pilot) recordPilot(run, directory);
        if (values.runner) run.runner = values.runner;
        if (values.reviewer) run.reviewers = values.reviewer;
        if (values['application-commit']) run.application_commit = values['application-commit'];
        if (values['prompt-version']) run.generation.prompt_or_action_version = values['prompt-version'];
        if (values.start) startExecution(run, directory, values);
    });
    console.log(`${changed ? '已更新' : '无需更新'} ${path.join(directory, 'run.json')}`);
}

if (require.main === module) {
    try {
        main();
    } catch (error) {
        console.error(error.message);
        process.exitCode = 1;
    }
}

module.exports = {
    indexOptions,
    indexConfig,
    plannedActors,
    recordModel,
    recordPilot,
    recordScope,
    startExecution,
    updateRun
};
