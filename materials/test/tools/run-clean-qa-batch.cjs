const assert = require('node:assert/strict');
const {spawn} = require('node:child_process');
const {createHash} = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const {createInterface} = require('node:readline');
const {parseArgs} = require('node:util');
const {testRoot, defaultCredentials, readJson, readAccounts, readPlan, endpoint, login, logout, post, readVisibleIds} =
    require('./clean-pool-common.cjs');
const {captureInvocation, evaluationTarget, saveCapture, writeAtomic} = require('./clean-qa-common.cjs');
const {startExecution, updateRun} = require('./run-metadata.cjs');

const timeoutSeconds = 55;
const defaultConcurrency = 2;
const cachePolicy = '逐题新建会话，不复用其他题目的答案，保留当前就绪的 HYBRID 索引';
const finalWithTiming = new Set(['SUCCEEDED', 'FAILED', 'TIMEOUT', 'CANCELLED']);

function lockBatch(directory) {
    const file = path.join(directory, 'clean-qa-batch.lock');
    try {
        fs.writeFileSync(file, String(process.pid) + '\n', {mode: 0o600, flag: 'wx'});
    } catch (error) {
        if (error.code !== 'EEXIST') throw error;
        throw new Error(`本轮已有批跑锁，请先核对 ${file} 中记录的进程`);
    }
    return () => fs.unlinkSync(file);
}

function openInputReader(python, database, user, port) {
    const child = spawn(python, [path.join(__dirname, 'clean-qa-input.py'), database, user, String(port)], {
        stdio: ['pipe', 'pipe', 'inherit'],
    });
    let failure;
    child.on('error', error => {
        failure = error;
    });
    child.stdin.on('error', error => {
        failure = error;
    });
    const lines = createInterface({input: child.stdout, crlfDelay: Infinity})[Symbol.asyncIterator]();
    let pendingRead = Promise.resolve();
    return {
        next(request) {
            // The database helper shares one request/response stream across accounts.
            const read = pendingRead.then(async () => {
                if (failure) throw failure;
                if (request) await new Promise((resolve, reject) => child.stdin.write(JSON.stringify(request) + '\n', error => error ? reject(error) : resolve()));
                const line = await lines.next();
                if (failure) throw failure;
                assert(!line.done, '评测库只读取证进程已退出');
                return JSON.parse(line.value);
            });
            pendingRead = read.catch(() => undefined);
            return read;
        },
        close() {
            child.stdin.end();
        },
    };
}

async function runCases(pending, concurrency, execute) {
    const active = new Map();
    let failure;
    while (pending.length || active.size) {
        const index = failure || active.size >= concurrency ? -1
            : pending.findIndex(sample => !active.has(sample.input.actor));
        if (index < 0) {
            if (active.size === 0) break;
            await Promise.race(active.values());
            continue;
        }
        const [sample] = pending.splice(index, 1);
        const actor = sample.input.actor;
        const task = Promise.resolve().then(() => execute(sample)).catch(error => {
            failure ??= error;
        }).finally(() => active.delete(actor));
        active.set(actor, task);
    }
    if (failure) throw failure;
}

function loadResults(file, plan) {
    const allowed = new Set(plan.case_ids);
    const rows = new Map();
    for (const line of fs.readFileSync(file, 'utf8').split('\n')) {
        if (!line.trim()) continue;
        const row = JSON.parse(line);
        assert(allowed.has(row.case_id) && !rows.has(row.case_id), `结果中有重复或计划外用例 ${row.case_id}`);
        rows.set(row.case_id, row);
    }
    return rows;
}

async function verifyInstance(base, manifest, scope, indexEvidence, accounts, tokens) {
    for (const actor of Object.keys(scope.visible_article_ids_by_actor)) {
        const token = await login(base, actor, accounts.get(actor));
        tokens.set(actor, token);
        assert.deepEqual(await readVisibleIds(base, token), scope.visible_article_ids_by_actor[actor].toSorted(),
            `${actor} 的实际可读范围已变化，请重新核对候选池`);
    }
    for (const space of manifest.workspaces) {
        const status = await post(base, '/article/search/status', {
            tenantId: space.tenant_id,
            workspaceId: space.workspace_id
        }, tokens.get(space.owner_ref));
        assert(status.indexAvailable && status.rebuild?.state === 'READY' && status.pending === 0 && status.failed === 0
            && status.rebuild.activeGeneration === indexEvidence.index_status[space.ref]?.rebuild?.activeGeneration,
            `${space.ref} 的索引未就绪或代次已变化，请重新核对候选池`);
    }
}

function retrievalRecord(capture, sample, visibleIds, inventory, requestRef) {
    const ranking = capture.accepted?.retrieval;
    if (!ranking) {
        const reason = capture.rejection?.message ?? '仅恢复到原操作回执，原始排名未收录';
        if (capture.rejection?.code === 'INDEX_NOT_READY') {
            return {status: 'failed', mode: 'HYBRID', observation: 'rag_ranker', request_ref: requestRef, reason};
        }
        return {status: 'not_collected', reason};
    }
    assert(ranking.items.every(item => visibleIds.has(item.match.article.articleId)), `${sample.id} 的检索结果越出已核对的可见范围`);
    if (ranking.mode !== 'HYBRID' || ranking.scanLimited || (ranking.items.length < 5 && !ranking.exhausted)) {
        return {status: 'not_collected', reason: '原始排名存在降级、扫描受限或召回未确认耗尽'};
    }
    const top5 = ranking.items.map((item, index) => {
        const {article, nodeId} = item.match;
        const frozen = inventory.get(article.articleId);
        assert.equal(article.revisionNo, frozen?.revision_no, `${sample.id} 的检索文章修订与冻结版本不一致`);
        const hit = {
            rank: index + 1,
            article_ref: frozen.ref,
            article_id: article.articleId,
            revision_no: article.revisionNo
        };
        if (!item.passage || !item.reference) return {
            ...hit,
            kind: 'title',
            title: article.title,
            supports_evidence: []
        };
        const offsets = /:(\d+):(\d+)$/.exec(item.reference.rangeRef);
        const supportsEvidence = sample.evidence.flatMap((anchor, i) => anchor.article_ref === frozen.ref && item.passage.includes(anchor.quote) ? [i + 1] : []);
        return {
            ...hit,
            kind: 'passage',
            excerpt: item.passage,
            chunk_id: item.chunkId,
            node_id: nodeId,
            ...(offsets ? {range_start: Number(offsets[1]), range_end: Number(offsets[2])} : {}),
            supports_evidence: supportsEvidence
        };
    });
    return {
        status: 'completed', mode: 'HYBRID', observation: 'rag_ranker', request_ref: requestRef,
        scan_limited: false, exhausted: ranking.exhausted, top5
    };
}

function citationParts(input) {
    return input.messages.flatMap(message => message.content).flatMap(part => {
        if (part.type !== 'text') return [];
        try {
            const value = JSON.parse(part.text);
            return value?.citationId ? [value] : [];
        } catch (error) {
            if (error instanceof SyntaxError) return [];
            throw error;
        }
    });
}

function verifyInput(input, capture, visibleIds, inventory, run) {
    const sources = input.sources ?? [];
    assert(sources.every(source => {
        const {resourceId, version} = source.resource;
        return visibleIds.has(resourceId) && String(inventory.get(resourceId)?.revision_no) === version;
    }), `${capture.caseId} 的模型来源越出已核对的文章或修订范围`);
    assert.equal(input.options.maxOutputTokens, run.generation.max_output_tokens, '实际生成上限与 run.json 不一致');
    const dispatchedText = input.messages[0].content[0].text;
    const question = capture.request.question.text;
    assert(dispatchedText.endsWith(question), '持久化请求缺少冻结原题');
    const prompt = dispatchedText.slice(0, -question.length);
    const expectedDigest = /@sha256:([a-f0-9]{64})$/.exec(run.generation.prompt_or_action_version);
    if (expectedDigest) assert.equal(createHash('sha256').update(prompt).digest('hex'), expectedDigest[1], '实际提示词与本轮摘要不一致');
    const parts = citationParts(input);
    assert.deepEqual(parts.map(part => part.citationId), sources.map(source => source.citationId), '入模引用编号不一致');
    assert(parts.every((part, index) => createHash('sha256').update(part.text).digest('hex') === sources[index].excerptDigest),
        '入模摘录摘要不一致');
    if (capture.accepted?.retrieval) {
        const ranked = capture.accepted.retrieval.items.filter(item => item.reference);
        assert.deepEqual(sources.map(source => source.resource), ranked.map(item => item.reference), '入模引用顺序与本次排名不一致');
        assert.deepEqual(parts.map(part => part.text), ranked.map(item => item.modelPassage), '入模正文与检索准备的片段不一致');
    }
    return sources.map(({resource}) => ({
        article_ref: inventory.get(resource.resourceId).ref,
        revision_no: Number(resource.version)
    }));
}

async function makeResult(directory, evidenceDir, capture, context) {
    const {sample, visibleIds, inventory, reader, run} = context;
    const id = sample.id;
    const captureRef = path.relative(directory, path.join(evidenceDir, id + '.json'));
    const row = {
        case_id: id, actor: capture.actor, status: 'failed', evidence_log_ref: captureRef,
        retrieval: retrievalRecord(capture, sample, visibleIds, inventory, captureRef)
    };
    if (capture.rejection) {
        row.invocation = {state: 'UNACCEPTED'};
        row.reason = capture.rejection.message;
        return row;
    }
    const {state, invocationId, acceptedAt, updatedAt} = capture.status;
    const normalizedState = {TIMED_OUT: 'TIMEOUT', INTERRUPTED: 'FAILED'}[state] ?? state;
    assert(finalWithTiming.has(normalizedState) || normalizedState === 'UNKNOWN', `${id} 尚未取得可记录的执行终态`);
    row.invocation = {id: invocationId, state: normalizedState, service_state: state};
    if (finalWithTiming.has(normalizedState)) {
        const completion = Date.parse(updatedAt) - Date.parse(acceptedAt);
        assert(Number.isFinite(completion) && completion >= 0, `${id} 受理到终态的时间无效`);
        row.invocation.completion_ms = completion;
    }

    const snapshot = await reader.next({invocationId});
    assert(snapshot.invocationId === invocationId && snapshot.input, `${id} 模型输入读回失败（${snapshot.error ?? '调用 ID 不一致'}）`);
    const inputFile = path.join(evidenceDir, id + '.input.json');
    saveCapture(inputFile, snapshot);
    row.input_context = {
        status: 'captured', capture_ref: path.relative(directory, inputFile),
        sources: verifyInput(snapshot.input, capture, visibleIds, inventory, run)
    };

    if (state === 'SUCCEEDED' && !capture.status.partial && capture.proposal?.text?.trim() && capture.proposal.resultDigest) {
        const answerFile = path.join(evidenceDir, id + '.answer.txt');
        writeAtomic(answerFile, capture.proposal.text + '\n');
        row.status = 'completed';
        row.answer = {raw_ref: path.relative(directory, answerFile), review_status: 'pending'};
    } else {
        row.reason = `生成状态 ${state}${capture.status.error?.code ? ` (${capture.status.error.code})` : ''}，未取得完整回答`;
    }
    return row;
}

function configureRun(run, directory, values, concurrency) {
    const identity = {
        runner: values.runner,
        reviewers: values.reviewer,
        application_commit: values['application-commit']
    };
    for (const [field, value] of Object.entries(identity)) {
        if (value === undefined) continue;
        if (run.run_at) assert.deepEqual(run[field], value, `本轮已启动，${field} 与开始时的记录不一致`);
        run[field] = value;
    }
    const execution = {
        concurrency,
        'timeout-ms': timeoutSeconds * 1000,
        'cache-policy': cachePolicy,
        python: values.python
    };
    if (run.run_at) {
        for (const [field, value] of Object.entries({
            concurrency,
            timeout_ms: execution['timeout-ms'],
            cache_policy: cachePolicy
        })) {
            assert.equal(run.execution[field], value, `本轮已启动，执行参数 ${field} 不一致`);
        }
    }
    startExecution(run, directory, execution);
}

async function main() {
    const {values} = parseArgs({
        options: {
            'base-url': {type: 'string', default: process.env.ARTE_EVAL_BASE_URL},
            'run-dir': {type: 'string'},
            runner: {type: 'string'},
            reviewer: {type: 'string', multiple: true},
            'application-commit': {type: 'string'},
            concurrency: {type: 'string'},
            credentials: {type: 'string', default: defaultCredentials},
            'db-user': {type: 'string', default: 'arte_test_u'},
            'db-port': {type: 'string', default: '3306'},
            python: {type: 'string', default: 'python3'},
            apply: {type: 'boolean'},
            help: {type: 'boolean'},
        }
    });
    if (values.help) {
        console.log('node materials/test/tools/run-clean-qa-batch.cjs --base-url <本机 /arte> --run-dir <清洁组目录> --runner <执行人> --reviewer <评审人> --application-commit <部署提交> [--apply]');
        console.log('可选参数：--concurrency <并发账号数，新轮默认 2> --credentials <账号表.md> --db-user <评测数据库用户> --db-port <宿主端口> --python <已安装 PyMySQL 的 Python>');
        return;
    }
    assert(values['run-dir'] && values['base-url'], '请指定 --run-dir 和 --base-url');
    const port = Number(values['db-port']);
    assert(Number.isInteger(port) && port > 0 && port <= 65535, '无效的评测库端口');
    const base = endpoint(values['base-url']);
    const directory = path.resolve(values['run-dir']);
    const {plan, manifest} = readPlan(path.join(directory, 'plan.json'));
    const run = readJson(path.join(directory, 'run.json'));
    assert(run.execution_kind === 'real' && plan.case_ids.length === 90, '本入口只运行已冻结的 90 题清洁组');
    assert(run.retrieval.mode === 'HYBRID' && run.retrieval.observation === 'rag_ranker' && run.generation.status === 'configured'
        && Number.isSafeInteger(run.generation.max_output_tokens) && run.generation.max_output_tokens > 0
        && Number.isSafeInteger(run.generation.max_response_bytes) && run.generation.max_response_bytes > 0, '请完成本轮检索与模型取证回填');
    const scope = readJson(path.join(directory, run.scope_evidence_ref));
    const indexEvidence = readJson(path.join(directory, scope.capture_ref));
    const modelSetup = path.resolve(directory, run.generation.evidence_ref);
    const setup = readJson(modelSetup);
    const actors = Object.keys(plan.visible_article_ids_by_actor);
    const concurrency = Number(values.concurrency ?? (run.run_at ? run.execution.concurrency : defaultConcurrency));
    assert(Number.isInteger(concurrency) && concurrency >= 1 && concurrency <= actors.length,
        `并发账号数必须是 1 至 ${actors.length} 的整数`);
    assert(indexEvidence.base === base && indexEvidence.database === run.test_database && setup.endpoint === base && setup.state === 'READY'
        && setup.profile.remoteModel === run.generation.model && setup.profile.maxOutputTokens === run.generation.max_output_tokens
        && actors.every(actor => setup.ready[actor]), '候选池或模型证据与本轮后端不一致');
    const targets = Object.fromEntries(actors.map(actor => [actor, evaluationTarget(actor, setup.ready[actor], manifest, scope.visible_article_ids_by_actor[actor])]));
    const samples = new Map(fs.readFileSync(path.join(testRoot, 'dataset.jsonl'), 'utf8').trim().split('\n')
        .map(line => JSON.parse(line)).map(sample => [sample.id, sample]));
    const cases = plan.case_ids.map(id => {
        const sample = samples.get(id);
        assert(sample?.task === 'qa' && actors.includes(sample.input.actor), `${id} 未找到冻结问答或指定身份`);
        return sample;
    });
    const resultsFile = path.join(directory, 'results.jsonl');
    const counts = cases.reduce((total, sample) => ({
        ...total,
        [sample.input.actor]: (total[sample.input.actor] ?? 0) + 1
    }), {});
    configureRun(structuredClone(run), directory, values, concurrency);
    console.log(`清洁组 ${cases.length} 题，并发 ${concurrency}，${Object.entries(counts).map(([actor, count]) => `${actor} ${count} 题`).join('，')}`);
    if (!values.apply) {
        console.log(`离线校验通过，已记录 ${loadResults(resultsFile, plan).size} / ${cases.length} 题。使用 --apply 才会连接评测库并提交真实问答。`);
        return;
    }

    const unlock = lockBatch(directory);
    const tokens = new Map();
    let reader;
    const interrupt = () => process.exit(130);
    const terminate = () => process.exit(143);
    process.once('exit', unlock);
    process.once('SIGINT', interrupt);
    process.once('SIGTERM', terminate);
    try {
        const results = loadResults(resultsFile, plan);
        if (results.size === cases.length) {
            console.log(`本轮 ${cases.length} 题已全部登记，无需再次提交。`);
            return;
        }
        const accounts = readAccounts(values.credentials);
        reader = openInputReader(values.python, run.test_database, values['db-user'], port);
        const observed = await reader.next();
        assert.equal(observed.database, run.test_database, '实际连接的评测库不一致');
        assert.deepEqual(observed.activeArticleIds.toSorted(), plan.allowed_article_ids.toSorted(), '数据库实际清洁池有变化');
        await verifyInstance(base, manifest, scope, indexEvidence, accounts, tokens);
        updateRun(directory, metadata => configureRun(metadata, directory, values, concurrency));
        const activeRun = readJson(path.join(directory, 'run.json'));
        const evidenceDir = path.join(directory, 'evidence', 'batch-qa');
        const inventory = new Map(manifest.articles.map(article => [article.article_id, article]));
        fs.mkdirSync(evidenceDir, {recursive: true, mode: 0o700});
        await runCases(cases.filter(sample => !results.has(sample.id)), concurrency, async sample => {
            const actor = sample.input.actor;
            const capture = await captureInvocation({
                file: path.join(evidenceDir, sample.id + '.json'), actor, base,
                token: tokens.get(actor), target: targets[actor], model: setup.ready[actor], sample, modelSetup,
                operationPrefix: 'clean-batch', timeoutSeconds, maxOutputTokens: activeRun.generation.max_output_tokens
            });
            const row = await makeResult(directory, evidenceDir, capture, {
                sample, inventory, reader, run: activeRun,
                visibleIds: new Set(scope.visible_article_ids_by_actor[actor])
            });
            results.set(sample.id, row);
            writeAtomic(resultsFile, cases.filter(item => results.has(item.id)).map(item => JSON.stringify(results.get(item.id))).join('\n') + '\n');
            console.log(`${results.size}/${cases.length} ${sample.id} ${actor} ${row.status} ${row.invocation.state}`);
        });
        console.log(`已保存 ${results.size} 条主结果至 ${resultsFile}，成功回答等待语义评审。`);
    } finally {
        reader?.close();
        await Promise.all([...tokens].map(([actor, token]) => logout(base, actor, token)));
        process.removeListener('SIGINT', interrupt);
        process.removeListener('SIGTERM', terminate);
        process.removeListener('exit', unlock);
        unlock();
    }
}

main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
