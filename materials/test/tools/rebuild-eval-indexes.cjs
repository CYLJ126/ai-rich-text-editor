const assert = require('node:assert/strict');
const {randomUUID} = require('node:crypto');
const path = require('node:path');
const {setTimeout: wait} = require('node:timers/promises');
const {parseArgs} = require('node:util');
const {testRoot, defaultCredentials, readJson, readAccounts, endpoint, post, login, logout} =
    require('./clean-pool-common.cjs');

const statusRoute = '/article/search/status';
const rebuildRoute = '/article/search/rebuild';

async function readStatus(base, {ref, scope, token}) {
    try {
        const status = await post(base, statusRoute, scope, token);
        assert(status?.indexAvailable === true, 'Elasticsearch 索引服务不可用');
        assert(Number.isSafeInteger(status.rebuild?.version), '索引状态缺少版本');
        return status;
    } catch (error) {
        throw new Error(`${ref} 状态读取失败。 ${error.message}`);
    }
}

async function buildGeneration(base, workspace) {
    const {ref, scope, token, before} = workspace;
    const {state, buildGeneration, version} = before.rebuild;
    if (state === 'BUILDING' && buildGeneration) {
        console.log(`${ref} 已在重建，继续等待代次 ${buildGeneration}`);
        return buildGeneration;
    }
    assert(!buildGeneration || state === 'PAUSED' || state === 'FAILED', `${ref} 的重建状态异常 ${state}`);
    const action = buildGeneration ? 'resume' : 'start';
    try {
        const receipt = await post(base, rebuildRoute, {scope, action, expectedVersion: version}, token, randomUUID());
        const generation = receipt?.value?.buildGeneration;
        assert(typeof generation === 'string' && generation, '重建回执缺少构建代次');
        console.log(`${ref} ${action === 'start' ? '已发起' : '已恢复'}重建，代次 ${generation}`);
        return generation;
    } catch (error) {
        throw new Error(`${ref} 重建请求失败。 ${error.message}`);
    }
}

async function awaitIndexes(base, workspaces, timeoutSeconds) {
    let pending = workspaces;
    const deadline = performance.now() + timeoutSeconds * 1000;
    while (pending.length) {
        const remaining = [];
        for (const workspace of pending) {
            const {ref, generation} = workspace;
            const status = await readStatus(base, workspace);
            const {state, activeGeneration, buildGeneration, errorCode} = status.rebuild;
            workspace.last = `${ref} ${state}，待处理 ${status.pending}，失败 ${status.failed}`;
            if (state === 'READY' && activeGeneration === generation && status.pending === 0 && status.failed === 0) {
                console.log(`${ref} 就绪，在线代次 ${activeGeneration}，已投影 ${status.indexed} 篇`);
                continue;
            }
            const generationMissing = buildGeneration !== generation && activeGeneration !== generation;
            if (generationMissing || ['FAILED', 'CANCELLED', 'PAUSED'].includes(state)
                || (state === 'READY' && status.failed > 0)) {
                throw new Error(workspace.last + (errorCode ? `，错误码 ${errorCode}` : '，请核对目标代次和索引状态'));
            }
            remaining.push(workspace);
        }
        pending = remaining;
        if (!pending.length) return;
        const timeLeft = deadline - performance.now();
        assert(timeLeft > 0, '等待索引就绪超时。 ' + pending.map(workspace => workspace.last).join('；'));
        await wait(Math.min(2000, timeLeft));
    }
}

async function main() {
    const {values} = parseArgs({
        options: {
            'base-url': {type: 'string', default: process.env.ARTE_EVAL_BASE_URL},
            credentials: {type: 'string', default: defaultCredentials},
            'timeout-seconds': {type: 'string', default: '240'},
            help: {type: 'boolean'},
        }
    });
    if (values.help) {
        console.log('node materials/test/tools/rebuild-eval-indexes.cjs --base-url <本机 /arte 地址> [--credentials <账号表.md>] [--timeout-seconds 240]');
        return;
    }
    assert(values['base-url'], '请指定 --base-url 或 ARTE_EVAL_BASE_URL，指向本机隔离评测后端');
    const base = endpoint(values['base-url']);
    const timeoutSeconds = Number(values['timeout-seconds']);
    assert(Number.isSafeInteger(timeoutSeconds) && timeoutSeconds > 0, '等待秒数须为正整数');
    const accounts = readAccounts(values.credentials);
    const manifest = readJson(path.join(testRoot, 'corpus-manifest.json'));
    assert(manifest.status === 'frozen' && manifest.workspaces.length > 0, '冻结空间清单不可用');
    const tokens = new Map();
    const workspaces = [];
    console.log(`索引重建目标 ${base}，计划处理 ${manifest.workspaces.length} 个空间`);
    try {
        for (const {ref, owner_ref: actor, tenant_id: tenantId, workspace_id: workspaceId} of manifest.workspaces) {
            assert(accounts.has(actor), `${ref} 缺少负责人账号 ${actor}`);
            if (!tokens.has(actor)) tokens.set(actor, await login(base, actor, accounts.get(actor)));
            const workspace = {ref, scope: {tenantId, workspaceId}, token: tokens.get(actor)};
            workspace.before = await readStatus(base, workspace);
            workspaces.push(workspace);
        }
        for (const workspace of workspaces) workspace.generation = await buildGeneration(base, workspace);
        await awaitIndexes(base, workspaces, timeoutSeconds);
        console.log(`全部 ${workspaces.length} 个空间的目标索引代次已就绪。`);
    } finally {
        for (const [actor, token] of tokens) await logout(base, actor, token);
    }
}

main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
