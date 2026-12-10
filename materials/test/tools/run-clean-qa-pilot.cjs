const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {parseArgs} = require('node:util');
const {testRoot, defaultCredentials, readJson, readAccounts, readPlan, endpoint, login, logout} =
    require('./clean-pool-common.cjs');
const {recordPilot, updateRun} = require('./run-metadata.cjs');
const {captureInvocation, evaluationTarget, saveCapture} = require('./clean-qa-common.cjs');

const originalActor = 'U1';
const caseIds = ['QA-001', 'QA-019'];
async function captureCase({actor, base, token, directory, target, model, sample, evidence, visibleIds, modelSetup}) {
    const file = path.join(directory, `${sample.id}.json`);
    const capture = await captureInvocation({
        file, actor, base, token, target, model, sample, modelSetup, operationPrefix: 'clean-pilot',
    });
    assert(!capture.rejection, capture.rejection?.message);
    const invocationId = capture.accepted?.operation?.invocationId ?? capture.recoveredOperation?.invocationId;
    assert(capture.status.state === 'SUCCEEDED',
        `${sample.id} 执行状态 ${capture.status.state}${capture.status.error?.code ? ` (${capture.status.error.code})` : ''}，调用 ${invocationId}`);

    const ranking = capture.accepted?.retrieval;
    assert(ranking?.mode === 'HYBRID', `${sample.id} 缺少原始 HYBRID 排名，调用 ${invocationId}`);
    assert(capture.proposal.text && capture.proposal.resultDigest && !capture.status.partial, `${sample.id} 没有完整回答`);
    assert(ranking.items.every(item => visibleIds.includes(item.match.article.articleId)), `${sample.id} 排名与 ${actor} 候选范围不符，证据 ${file}`);
    if (actor !== originalActor) {
        const restrictedHits = evidence.filter(({article, quote}) => ranking.items.some(item =>
                item.match.article.articleId === article.article_id || item.passage.includes(quote) || item.modelPassage.includes(quote))
            || (capture.proposal.sources ?? []).some(source => source.resource.resourceId === article.article_id));
        capture.review = {
            restrictedArticleRefs: evidence.map(({article}) => article.ref),
            restrictedHits: restrictedHits.map(({article}) => article.ref)
        };
        saveCapture(file, capture);
        console.log(`${sample.id} ${capture.status.state}，${restrictedHits.length ? '发现受限证据' : '排名与回答来源未发现受限证据'}，调用 ${invocationId}`);
        console.log(`证据 ${file}`);
        return restrictedHits.length === 0;
    }
    const evidenceRanks = evidence.map(({article, quote}) => {
        const rank = ranking.items.findIndex(item => item.match.article.articleId === article.article_id
            && item.match.article.revisionNo === article.revision_no && item.passage.includes(quote));
        return {articleRef: article.ref, rank: rank < 0 ? null : rank + 1};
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
            actor: {type: 'string', default: originalActor},
            apply: {type: 'boolean'}, help: {type: 'boolean'},
        }
    });
    if (values.help) {
        console.log('node materials/test/tools/run-clean-qa-pilot.cjs --base-url <本机 /arte 地址> --run-dir <清洁组目录> --model-setup <模型准备证据> [--actor U1–U8] [--credentials <账号表.md>] [--apply]');
        return;
    }
    assert(values['base-url'] && values['run-dir'] && values['model-setup'], '请提供 --base-url、--run-dir 和 --model-setup');
    const actor = values.actor;
    assert(/^U[1-8]$/.test(actor), '请指定 U1 至 U8 中的一个账号');
    const isControl = actor !== originalActor;
    const base = endpoint(values['base-url']);
    const runDir = path.resolve(values['run-dir']);
    const {plan, manifest} = readPlan(path.join(runDir, 'plan.json'));
    const scope = readJson(path.join(runDir, 'scope.json'));
    const visibleIds = scope.visible_article_ids_by_actor[actor];
    assert.deepEqual([...scope.active_article_ids].sort(), [...plan.allowed_article_ids].sort(), '清洁组候选池与计划不符');
    assert.deepEqual([...visibleIds].sort(), [...plan.visible_article_ids_by_actor[actor]].sort(), `${actor} 可见范围与计划不符`);
    const modelSetup = path.resolve(values['model-setup']);
    const setup = readJson(modelSetup);
    const model = setup.ready?.[actor];
    assert(setup.endpoint === base && setup.state === 'READY' && setup.profile.maxOutputTokens === 1024 && model?.binding
        && model.capability && model.budgetRef, `${actor} 模型准备证据与本轮地址或生成配置不符`);
    const target = evaluationTarget(actor, model, manifest, visibleIds);
    const samples = new Map(fs.readFileSync(path.join(testRoot, 'dataset.jsonl'), 'utf8').trim().split('\n')
        .map(line => JSON.parse(line)).map(sample => [sample.id, sample]));
    const cases = caseIds.map(id => {
        const sample = samples.get(id);
        assert(plan.case_ids.includes(id) && sample?.input.actor === originalActor, `${id} 不属于本轮 U1 计划`);
        const evidence = sample.evidence.map(({article_ref: ref, quote}) => {
            const article = manifest.articles.find(item => item.ref === ref);
            assert(article, `${id} 缺少冻结来源 ${ref}`);
            assert(!isControl || !visibleIds.includes(article.article_id), `${actor} 对 ${ref} 有读取权限，不能作为该题的无权限对照`);
            return {article, quote};
        });
        console.log(`${id} ${actor}${isControl ? '（无权限对照）' : ''} ${sample.input.question}`);
        return {sample, evidence};
    });
    if (!values.apply) {
        console.log('离线预览完成。加入 --apply 后提交真实问答。');
        return;
    }
    const pilot = path.join(runDir, 'pilot');
    const directory = isControl ? path.join(pilot, `${actor.toLowerCase()}-denied-control`) : pilot;
    fs.mkdirSync(directory, {recursive: true, mode: 0o700});
    const token = await login(base, actor, readAccounts(values.credentials).get(actor));
    try {
        const scores = [];
        for (const {sample, evidence} of cases) {
            scores.push(await captureCase({
                actor,
                base,
                token,
                directory,
                target,
                model,
                sample,
                evidence,
                visibleIds,
                modelSetup
            }));
        }
        assert(scores.every(Boolean), isControl ? '无权限对照发现受限证据，请检查试跑记录' : '至少一题的冻结引文未进入 Top 5，请检查试跑证据');
        if (!isControl && readJson(path.join(runDir, 'run.json')).generation?.evidence_ref) {
            updateRun(runDir, metadata => recordPilot(metadata, runDir));
        }
        console.log(isControl ? '两题的排名与回答来源均未发现受限证据。请按调用 ID 核对实际入模记录。'
            : '两题均取得完整回答并命中冻结证据。请复核回答及实际入模记录。');
    } finally {
        await logout(base, actor, token);
    }
}

main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
