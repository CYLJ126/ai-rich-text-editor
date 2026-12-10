const assert = require('node:assert/strict');
const {createHash} = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const {parseArgs} = require('node:util');

const testRoot = path.resolve(__dirname, '..');
const defaultCredentials = path.join(testRoot, '.local', 'v1-账号与密码.md');
const readJson = file => JSON.parse(fs.readFileSync(file, 'utf8'));

function readAccounts(file) {
    const accounts = new Map();
    for (const line of fs.readFileSync(file, 'utf8').split(/\r?\n/)) {
        const row = line.match(/^\s*\|\s*(U[1-8])\s*\|\s*`([^`]+)`\s*\|\s*`([^`]+)`\s*\|/);
        if (!row) continue;
        const [, actor, userName, password] = row;
        assert(!accounts.has(actor), `账号表存在重复行 ${actor}`);
        accounts.set(actor, {userName, password});
    }
    assert(accounts.size === 8 && new Set([...accounts.values()].map(account => account.userName)).size === 8,
        '账号表应包含 U1 至 U8，且登录名各不相同');
    return accounts;
}

function readPlan(file) {
    const plan = readJson(file);
    const manifest = readJson(path.join(testRoot, 'corpus-manifest.json'));
    const fixtures = readJson(path.join(testRoot, 'fixtures.json'));
    assert(plan.profile === 'core-v1' && plan.dataset === manifest.version && manifest.status === 'frozen',
        '请提供与当前冻结语料匹配的 core-v1 计划');
    const preserved = manifest.articles.map(article => article.article_id).sort();
    assert(preserved.length === 50 && new Set(preserved).size === preserved.length,
        '冻结清单应包含 50 个不同的标注文章 ID');
    assert.deepEqual([...plan.allowed_article_ids].sort(), preserved, '保留名单与冻结清单不一致');
    const exclusions = new Map([...manifest.distractors, ...Object.values(fixtures.articles)].map(article => [article.ref, article]));
    const preservedIds = new Set(preserved);
    const groups = new Map();
    const seen = new Set();
    for (const item of plan.exclude_from_clone) {
        const source = exclusions.get(item.ref);
        assert(source && !seen.has(item.article_id) && !preservedIds.has(item.article_id)
            && ['article_id', 'author_ref', 'tenant_id', 'workspace_id'].every(field => source[field] === item[field]),
        '排除名单存在重复、标注文章或与冻结清单不符的记录');
        seen.add(item.article_id);
        const {author_ref: actor, tenant_id: tenantId, workspace_id: workspaceId} = item;
        const key = JSON.stringify([actor, tenantId, workspaceId]);
        if (!groups.has(key)) groups.set(key, {actor, scope: {tenantId, workspaceId}, articles: []});
        groups.get(key).articles.push(item);
    }
    assert(exclusions.size === 90 && seen.size === exclusions.size, '清洁组应排除 50 篇干扰文档和 40 篇权限夹具');
    return [...groups.values()];
}

function endpoint(value) {
    const url = new URL(value);
    assert(['http:', 'https:'].includes(url.protocol) && ['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname)
        && /^\/arte\/?$/.test(url.pathname) && !url.username && !url.password && !url.search && !url.hash,
    '后端地址须为本机评测实例的 /arte 入口');
    return url.href.replace(/\/$/, '');
}

async function post(base, route, body, token, key) {
    let response;
    try {
        response = await fetch(base + route, {
            method: 'POST',
            headers: {
                'Content-Type': 'application/json',
                ...(token ? {Authorization: 'Bearer ' + token} : {}),
                ...(key ? {'Idempotency-Key': key} : {}),
            },
            body: JSON.stringify(body),
            redirect: 'error',
            signal: AbortSignal.timeout(45_000),
        });
    } catch {
        throw new Error(`${route} 请求未返回可核对的结果`);
    }
    const result = await response.json().catch(() => null);
    if (!response.ok || result?.success !== true) {
        const code = String(result?.code ?? '');
        throw new Error(`${route} HTTP ${response.status}${/^[\w.-]+$/.test(code) ? ' ' + code : ''}`);
    }
    return result.data;
}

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
    const {sm2} = require(path.resolve(testRoot, '../../frontend/node_modules/sm-crypto'));
    const tokens = new Map();
    const batches = [];
    let skipped = 0;
    let applied = 0;
    try {
        for (const group of groups) {
            const {actor, scope} = group;
            if (!tokens.has(actor)) {
                const {userName, password} = accounts.get(actor);
                const key = await post(base, '/auth/getPubKey', {});
                const token = await post(base, '/auth/login', {
                    userName, password: sm2.doEncrypt(password, key, 1), autoLogin: false,
                });
                assert(typeof token === 'string' && token.length, `${actor} 登录未返回令牌`);
                tokens.set(actor, token);
                const info = await post(base, '/auth/onlineInfo', {}, token);
                assert(info?.userName === userName, `${actor} 登录身份不符`);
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
            await post(base, '/auth/logout', {}, token).catch(() => console.warn(`${actor} 评测会话未能正常退出`));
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
    const groups = readPlan(values.plan);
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
