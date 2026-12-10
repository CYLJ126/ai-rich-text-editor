const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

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
    return {plan, manifest, groups: [...groups.values()]};
}

function endpoint(value) {
    const url = new URL(value);
    assert(['http:', 'https:'].includes(url.protocol) && ['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname)
        && /^\/arte\/?$/.test(url.pathname) && !url.username && !url.password && !url.search && !url.hash,
        '后端地址须为本机评测实例的 /arte 入口');
    return url.href.replace(/\/$/, '');
}

async function post(base, route, body, token, key, timeoutMs = 45_000) {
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
            signal: AbortSignal.timeout(timeoutMs),
        });
    } catch {
        throw new Error(`${route} 请求未返回可核对的结果`);
    }
    const result = await response.json().catch(() => null);
    if (!response.ok || result?.success !== true) {
        const code = String(result?.code ?? '');
        const safeCode = /^[\w.-]+$/.test(code) ? code : '';
        const error = new Error(`${route} HTTP ${response.status}${safeCode ? ' ' + safeCode : ''}`);
        error.httpStatus = response.status;
        error.code = safeCode;
        throw error;
    }
    return result.data;
}

async function login(base, actor, {userName, password}) {
    const {sm2} = require(path.resolve(testRoot, '../../frontend/node_modules/sm-crypto'));
    const key = await post(base, '/auth/getPubKey', {});
    const token = await post(base, '/auth/login', {
        userName, password: sm2.doEncrypt(password, key, 1), autoLogin: false,
    });
    assert(typeof token === 'string' && token.length, `${actor} 登录未返回令牌`);
    try {
        const info = await post(base, '/auth/onlineInfo', {}, token);
        assert(info?.userName === userName, `${actor} 登录身份不符`);
    } catch (error) {
        await logout(base, actor, token);
        throw error;
    }
    return token;
}

async function logout(base, actor, token) {
    await post(base, '/auth/logout', {}, token).catch(() => console.warn(`${actor} 评测会话未能正常退出`));
}

async function readVisibleIds(base, token, pages) {
    const ids = [];
    const seenCursors = new Set();
    let cursor;
    do {
        const request = {workspaceFilters: [], limit: 50, ...(cursor ? {cursor} : {})};
        const page = await post(base, '/article/articles/list', request, token);
        if (pages) pages.push({request, response: page});
        assert(Array.isArray(page.items) && page.items.every(item => typeof item.articleId === 'string'),
            '文章列表返回了无效条目');
        ids.push(...page.items.map(item => item.articleId));
        cursor = page.nextCursor;
        if (cursor) {
            assert(typeof cursor === 'string' && !seenCursors.has(cursor), '文章列表游标无效或重复');
            seenCursors.add(cursor);
        }
    } while (cursor);
    return ids.sort();
}

module.exports = {
    testRoot,
    defaultCredentials,
    readJson,
    readAccounts,
    readPlan,
    endpoint,
    post,
    login,
    logout,
    readVisibleIds
};
