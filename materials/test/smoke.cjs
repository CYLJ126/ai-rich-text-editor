const fs = require('node:fs');
const assert = require('node:assert/strict');
const {createHash} = require('node:crypto');
const path = require('node:path');
const {sm2} = require(path.resolve(__dirname, '../../frontend/node_modules/sm-crypto'));
const manifest = JSON.parse(fs.readFileSync(path.join(__dirname, 'corpus-manifest.json'), 'utf8'));
assert(manifest.status === 'frozen' && manifest.snapshot_date, '第 1 版语料尚未冻结');
const docs = manifest.articles;
const probes = manifest.smoke_queries;
assert(docs.length > 0 && probes.length > 0, '请先登记标注文章和检索抽检项');
const docsByRef = new Map([...docs, ...manifest.distractors].map(d => [d.ref, d]));
const loginFile = process.env.ARTE_EVAL_LOGIN_FILE;
assert(loginFile, 'Set ARTE_EVAL_LOGIN_FILE to a local JSON file with the evaluation accounts');
const credentials = JSON.parse(fs.readFileSync(loginFile, 'utf8'));
for (const p of probes) assert(docsByRef.has(p.ref) && p.keyword && credentials[p.username], 'Invalid search probe mapping');
const endpoint = new URL(process.env.ARTE_EVAL_BASE_URL || 'http://127.0.0.1:12636/arte');
assert(['127.0.0.1', 'localhost', '[::1]'].includes(endpoint.hostname) && !endpoint.username && !endpoint.password && !endpoint.search && !endpoint.hash,
    'The smoke check only accepts a loopback HTTP endpoint');
assert(['http:', 'https:'].includes(endpoint.protocol));
const base = endpoint.href.replace(/\/$/, '');

async function post(path, body = {}, token) {
    const r = await fetch(base + path, {
        method: 'POST',
        headers: {'Content-Type': 'application/json', ...(token ? {Authorization: 'Bearer ' + token} : {})},
        body: JSON.stringify(body),
        signal: AbortSignal.timeout(12000)
    });
    const json = await r.json();
    return {ok: r.ok && json.success === true, data: json.data, status: r.status, code: json.code};
}

async function must(path, body, token) {
    const r = await post(path, body, token);
    assert(r.ok, path + ' failed ' + r.status + ' ' + r.code);
    return r.data;
}

(async () => {
    const verified = new Set();
    const result = {verifiedDocs: [], keywordSmoke: []};
    for (const user of Object.keys(credentials)) {
        const key = await must('/auth/getPubKey');
        const token = await must('/auth/login', {
            userName: user,
            password: sm2.doEncrypt(credentials[user], key, 1),
            autoLogin: false
        });
        try {
            const info = await must('/auth/onlineInfo', {}, token);
            assert.equal(info.userName, user);
            for (const d of docs.filter(x => !verified.has(x.ref))) {
                const scope = {tenantId: d.tenant_id, workspaceId: d.workspace_id};
                const article = await post('/article/articles/get', {scope, articleId: d.article_id}, token);
                if (!article.ok) {
                    if (![401, 403, 404].includes(article.status)) throw Error(d.ref + ' ' + article.status + ' ' + article.code);
                    continue;
                }
                assert.equal(article.data.article.revisionNo, d.revision_no);
                assert.equal(createHash('sha256').update(article.data.document.canonicalJson).digest('hex'), d.canonical_sha256);
                verified.add(d.ref);
                result.verifiedDocs.push(d.ref);
            }
            for (const probe of probes.filter(p => p.username === user)) {
                const d = docsByRef.get(probe.ref);
                const scope = {tenantId: d.tenant_id, workspaceId: d.workspace_id};
                const r = await post('/article/search/query', {
                    workspaceFilters: [scope],
                    keyword: probe.keyword,
                    limit: 5,
                    mode: 'INDEXED',
                    titleOnly: true
                }, token);
                const found = r.ok && r.data.items.some(x => (x.article?.articleId ?? x.summary?.articleId ?? x.articleId ?? x.target?.articleId) === d.article_id);
                result.keywordSmoke.push({
                    ref: d.ref,
                    status: r.status,
                    mode: r.ok ? r.data.mode : null,
                    found,
                    fields: r.ok && r.data.items.length ? Object.keys(r.data.items[0]) : []
                });
            }
        } finally {
            await post('/auth/logout', {}, token);
        }
    }
    result.verifiedDocs.sort();
    console.log(JSON.stringify(result, null, 2));
    assert.equal(verified.size, docs.length, 'Not every annotated source is accessible to the evaluation accounts');
    assert(result.keywordSmoke.length === probes.length && result.keywordSmoke.every(row => row.mode === 'INDEXED' && row.found),
        'Keyword index smoke coverage did not match');
})().catch(e => {
    console.error(e.message);
    process.exitCode = 2;
});
