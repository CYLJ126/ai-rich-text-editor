const assert = require('node:assert/strict');
const {createHash} = require('node:crypto');
const {parseArgs} = require('node:util');

const {defaultCredentials, readAccounts, readPlan, endpoint, post, login, logout} = require('./clean-pool-common.cjs');

async function prepareBatch(base, {scope, articles}, token) {
    const trashed = new Set();
    const size = 50;
    for (let current = 1; ; current += 1) {
        const page = await post(base, '/article/articles/trashed', {scope, page: {current, size}}, token);
        assert(Array.isArray(page) && page.length <= size, '回收站分页结果格式异常');
        for (const row of page) {
            assert(typeof row.articleId === 'string' && !trashed.has(row.articleId), '回收站分页返回重复或无效的文章 ID');
            trashed.add(row.articleId);
        }
        if (page.length < size) break;
    }
    const active = [];
    for (const {ref, article_id: articleId} of articles) {
        if (trashed.has(articleId)) continue;
        let detail;
        try {
            detail = await post(base, '/article/articles/get', {scope, articleId}, token);
        } catch (error) {
            throw new Error(`${ref} 读取失败。 ${error.message}`);
        }
        const article = detail?.article;
        assert(article?.articleId === articleId && article.scope?.tenantId === scope.tenantId
            && article.scope?.workspaceId === scope.workspaceId
            && Number.isSafeInteger(article.articleVersion), `${ref} 的 ID、空间或版本无法核对`);
        active.push({articleId, expectedVersion: article.articleVersion});
    }
    return active;
}

async function applyPlan(base, groups, accounts) {
    const tokens = new Map();
    const batches = [];
    let skipped = 0;
    let applied = 0;
    try {
        for (const group of groups) {
            const {actor, scope} = group;
            if (!tokens.has(actor)) {
                tokens.set(actor, await login(base, actor, accounts.get(actor)));
            }
            const token = tokens.get(actor);
            const active = await prepareBatch(base, group, token);
            skipped += group.articles.length - active.length;
            for (let i = 0; i < active.length; i += 50) {
                batches.push({actor, token, body: {scope, items: active.slice(i, i + 50)}});
            }
        }
        console.log(`预检完成。已在回收站 ${skipped} 篇，待处理 ${90 - skipped} 篇。`);
        for (const {actor, token, body} of batches) {
            const key = createHash('sha256').update('eval-clean-pool:' + JSON.stringify(body)).digest('hex');
            const result = await post(base, '/article/articles/batchTrash', body, token, key);
            const articles = result?.value?.articles;
            assert(Array.isArray(articles) && articles.length === body.items.length
                && articles.every((row, i) => row.state === 'TRASHED'
                    && row.target?.articleId === body.items[i].articleId
                    && row.target?.scope?.tenantId === body.scope.tenantId
                    && row.target?.scope?.workspaceId === body.scope.workspaceId),
            `${actor} 的批次回执需要复核`);
            applied += articles.length;
            console.log(`${actor} 已确认移入回收站 ${articles.length} 篇，回执 ${result.operationId}`);
        }
        console.log(`清洁组排除项已核对 90 篇。本次处理 ${applied} 篇，原已在回收站 ${skipped} 篇。`);
    } finally {
        for (const [actor, token] of tokens) {
            await logout(base, actor, token);
        }
    }
}

async function main() {
    const {values} = parseArgs({options: {
        plan: {type: 'string'}, credentials: {type: 'string', default: defaultCredentials},
        'base-url': {type: 'string'}, apply: {type: 'boolean'}, help: {type: 'boolean'},
    }});
    if (values.help) {
        console.log('node materials/test/tools/prepare-clean-pool.cjs --plan <plan.json> [--credentials <账号表.md>] [--base-url <本机 /arte 地址> --apply]');
        return;
    }
    assert(values.plan, '请通过 --plan 指定清洁组 plan.json');
    const {groups} = readPlan(values.plan);
    const accounts = readAccounts(values.credentials);
    if (!values.apply) {
        console.log('离线预览。保留 50 篇标注文章，计划排除 90 篇文章。');
        for (const {actor, scope, articles} of groups) {
            console.log(`${actor} ${scope.workspaceId} ${articles.length} 篇 ${articles.map(item => item.ref).join(', ')}`);
        }
        return;
    }
    assert(values['base-url'], '执行时请用 --base-url 指定清洁组隔离后端');
    const base = endpoint(values['base-url']);
    console.log(`目标评测后端 ${base}`);
    await applyPlan(base, groups, accounts);
}

main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
