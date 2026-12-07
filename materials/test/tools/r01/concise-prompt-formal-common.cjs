const C = require('./paths.cjs');
const {fs, path, assert, root, test, local, runtime, read, write, cases} = C;
const {execFileSync} = require('node:child_process');
const {sm2} = require(path.join(root, 'frontend/node_modules/sm-crypto'));
const instances = read(path.join(runtime, 'instances.json'));
const manifest = read(path.join(test, 'corpus-manifest.json'));
const fixtures = read(path.join(test, 'fixtures.json')).articles;
const corpus = Object.fromEntries([...manifest.articles, ...manifest.distractors].map(a => [a.ref, a]));
const byId = Object.fromEntries(Object.values(corpus).map(x => [x.article_id, x]));
const allDocs = {...corpus, ...fixtures};
const credentials = read(path.join(test, '.local/v1-logins.json'));
const identities = read(path.join(test, '.local/v1-provision-scope.json')).users;
const jsonl = (directory, rows) => fs.writeFileSync(path.join(directory, 'results.jsonl'), rows.map(x => JSON.stringify(x)).join('\n') + '\n', {mode: 0o600});
const scope = (a) => ({tenantId: a.tenant_id, workspaceId: a.workspace_id});
const target = (a) => ({scope: scope(a), articleId: a.article_id});
const aclTarget = (a) => ({scope: scope(a), resourceType: 'article', resourceId: a.article_id});
const checkRoute = '/resource/access/checkResourceAccess';
const pid = (k) => ({core: 12751, mixed: 12752})[k];
const rootSql = ['docker', 'exec', '-i', 'mysql', 'sh', '-c', 'export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec mysql --protocol=socket -uroot -N "$@"', 'mysql'];
const sql = (instance, query) => {
    const {database} = instances[instance];
    assert.equal(database, 'arte_eval_r01_' + instance + '_prompt');
    return execFileSync(rootSql[0], [...rootSql.slice(1), database], {input: query, encoding: 'utf8'}).trim();
};
const sha = bytes => createHash('sha256').update(bytes).digest('hex');

async function req(instance, route, body, token, key, method = 'POST') {
    assert.equal(instances[instance].port, pid(instance));
    const start = performance.now(), at = new Date().toISOString();
    try {
        const res = await fetch('http://127.0.0.1:' + pid(instance) + '/arte' + route, {
            method, headers: {
                'Content-Type': 'application/json', ...(token ? {Authorization: 'Bearer ' + token} : {}), ...(key ? {'Idempotency-Key': key} : {})
            },
            body: method === 'POST' ? JSON.stringify(body ?? {}) : undefined, signal: AbortSignal.timeout(25000)
        });
        const text = await res.text();
        let wire;
        try {
            wire = JSON.parse(text);
        } catch {
            wire = text;
        }
        return {
            route, method, request: body, at, start_ms: start, end_ms: performance.now(), status: res.status,
            code: wire?.code ?? null, ok: res.ok && wire?.success === true, data: wire?.data, body: wire,
            response_id: res.headers.get('X-Request-Id') ?? res.headers.get('traceparent')
        };
    } catch (e) {
        return {
            route,
            method,
            request: body,
            at,
            start_ms: start,
            end_ms: performance.now(),
            status: null,
            ok: false,
            error: e.message
        };
    }
}

async function val(i, url, body, t, key) {
    const res = await req(i, url, body, t, key);
    if (!res.ok) throw new Error(url + ' ' + res.status + ' ' + res.code + ' ' + (res.body?.desc ?? res.error ?? ''));
    return res.data;
}

async function login(i, actor) {
    const uname = 'eval_author' + actor.slice(1).padStart(2, '0');
    const key = await val(i, '/auth/getPubKey', {});
    const token = await val(i, '/auth/login', {
        userName: uname,
        password: sm2.doEncrypt(credentials[uname], key, 1),
        autoLogin: false
    });
    const id = await req(i, '/article/session', undefined, token, undefined, 'GET');
    assert(id.ok);
    assert.equal(id.data.subjectId, identities[actor].subject);
    return token;
}

const actors = Object.keys(identities).sort();

async function session(i, work) {
    const entries = {};
    const auth = async actor => entries[actor] ??= await login(i, actor);
    try {
        return await work(auth);
    } finally {
        for (const t of Object.values(entries)) await req(i, '/auth/logout', {}, t);
    }
}

async function list(i, t) {
    let cursor;
    const history = [];
    do {
        const pag = await req(i, '/article/articles/list', {
            workspaceFilters: [],
            limit: 50, ...(cursor ? {cursor} : {})
        }, t);
        history.push(pag);
        if (!pag.ok) throw new Error('list: ' + pag.status + ' ' + pag.code);
        assert(!cursor || pag.data.nextCursor !== cursor);
        cursor = pag.data.nextCursor;
    } while (cursor);
    return {history, ids: history.flatMap(p => p.data.items.map(x => x.articleId)).sort()};
}

const earlier = (delay) => new Promise(r => setTimeout(r, delay));
const publication = (a) => ({
    scope: scope(a),
    resource: {tenantId: a.tenant_id, type: 'article', resourceId: a.article_id}
});
const git = execFileSync('git', ['rev-parse', 'HEAD'], {encoding: 'utf8'}).trim();

async function preflight(i, auth) {
    const rows = [];
    for (const actor of actors) {
        const t = await auth(actor);
        const actorDoc = manifest.articles.find(x => x.author_ref === actor);
        const s = scope(actorDoc);
        rows.push({
            actor, scope: s, model_discovery: await req(i, '/ai/configuration/discoverChatOptions', {scope: s}, t),
            capability: await req(i, '/article/capabilities', undefined, t, undefined, 'GET')
        });
    }
    return {
        instance: instances[i],
        rows,
        model_options: rows.flatMap(r => r.model_discovery.data?.modelOptions ?? []).length
    };
}

function metadata(profile, i, preflightPath, extra = {}) {
    const where = dir(profile);
    const run = read(path.join(where, 'run.json'));
    run.run_at = new Date().toISOString();
    run.runner = 'Codex';
    run.reviewers = ['Codex exact-source rule (search evidence)', 'Codex expected-state adjudication'];
    run.application_commit = git + ' (checkout; executed jar SHA-256 ' + instances[i].jar_sha256 + ')';
    run.test_database = instances[i].database;
    run.execution_kind = 'real';
    run.execution.timeout_ms = 25000;
    run.execution.cache_policy = 'cold isolated index at setup; no answer cache';
    run.execution.machine = 'local MySQL 8.0.46 / localhost ' + instances[i].port;
    if (run.generation) run.generation = {
        status: 'blocked',
        reason: '冻结库没有模型发布、凭据或预算配置，产品模型发现也没有返回可选模型。',
        evidence_ref: preflightPath
    };
    Object.assign(run, extra);
    write(where, 'run.json', run);
    return run;
}

module.exports = {
    ...C,
    instances,
    manifest,
    fixtures,
    corpus,
    byId,
    allDocs,
    jsonl,
    scope,
    target,
    aclTarget,
    checkRoute,
    sql,
    req,
    val,
    actors,
    session,
    list,
    earlier,
    publication,
    preflight,
    metadata
};
