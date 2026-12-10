const assert = require('node:assert/strict');
const {spawnSync} = require('node:child_process');
const {randomUUID} = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const {parseArgs} = require('node:util');
const {defaultCredentials, readJson, readAccounts, readPlan, endpoint, post, login, logout} =
    require('./clean-pool-common.cjs');
const {indexOptions, indexConfig, recordScope, updateRun} = require('./run-metadata.cjs');

const activeSql = "SELECT id FROM arte_article_document WHERE state = 'ACTIVE' ORDER BY id";
const databaseReader = `
import getpass
import json
import sys

try:
    from pymysql import connect
except ImportError:
    sys.exit("请选择已安装 PyMySQL 的 Python 环境")

database, user, port, query = sys.argv[1:]
password = getpass.getpass(f"MySQL password for {user} ({database}): ")
with connect(host="127.0.0.1", port=int(port), user=user, password=password,
             database=database, charset="utf8mb4", connect_timeout=8, read_timeout=30) as connection:
    with connection.cursor() as cursor:
        cursor.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
        cursor.execute("SELECT DATABASE()")
        current_database = cursor.fetchone()[0]
        cursor.execute(query)
        print(json.dumps({"database": current_database, "ids": [row[0] for row in cursor.fetchall()]}))
`;

function readActiveIds(options) {
    const result = spawnSync(options.python, ['-c', databaseReader, options.database, options['db-user'],
        options['db-port'], activeSql], {encoding: 'utf8', stdio: ['inherit', 'pipe', 'inherit']});
    if (result.error) throw result.error;
    assert(result.status === 0, 'MySQL 候选池查询失败');
    const observed = JSON.parse(result.stdout);
    assert(observed.database === options.database && Array.isArray(observed.ids), '数据库读回格式或库名不符');
    return observed.ids;
}

function compareIds(actual, expected) {
    const expectedSet = new Set(expected);
    const actualSet = new Set(actual);
    return {
        passed: actual.length === expected.length && actualSet.size === actual.length
            && expected.every(id => actualSet.has(id)),
        missing: expected.filter(id => !actualSet.has(id)),
        unexpected: actual.filter(id => !expectedSet.has(id)),
    };
}

async function readVisibleIds(base, token, pages) {
    const ids = [];
    const seenCursors = new Set();
    let cursor;
    do {
        const request = {workspaceFilters: [], limit: 50, ...(cursor ? {cursor} : {})};
        const page = await post(base, '/article/articles/list', request, token);
        pages.push({request, response: page});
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

const scopeOf = source => ({tenantId: source.tenant_id, workspaceId: source.workspace_id});

async function search(base, token, source, keyword, evidence, allowedIds, expected) {
    const request = {workspaceFilters: [scopeOf(source)], keyword, limit: 5, mode: 'INDEXED', titleOnly: false};
    const result = await post(base, '/article/search/query', request, token);
    evidence.request = request;
    evidence.response = result;
    assert(result.mode === 'INDEXED' && result.scanLimited !== true && Array.isArray(result.items),
        '未获得完整的 INDEXED 搜索结果');
    const ids = result.items.map(item => item.article?.articleId ?? item.summary?.articleId ?? item.articleId ?? item.target?.articleId);
    evidence.ids = ids;
    assert(ids.every(id => allowedIds.has(id)), '索引搜索返回了当前账号计划外的结果');
    assert(ids.includes(source.article_id) === expected, expected ? '标注文章未命中' : '已排除的同名文档仍被命中');
}

function writeJson(file, value) {
    const temporary = file + '.' + randomUUID() + '.tmp';
    fs.writeFileSync(temporary, JSON.stringify(value, null, 2) + '\n', {mode: 0o600, flag: 'wx'});
    fs.renameSync(temporary, file);
}

async function verify(options) {
    const base = endpoint(options['base-url']);
    const {plan, manifest} = readPlan(options.plan);
    const accounts = readAccounts(options.credentials);
    const directory = path.dirname(path.resolve(options.plan));
    const runFile = path.join(directory, 'run.json');
    const run = readJson(runFile);
    assert(run.dataset === plan.dataset && run.corpus_profile === plan.profile, 'run.json 与清洁组计划不一致');
    assert(!run.test_database || run.test_database === options.database, 'run.json 已指定不同的评测数据库');
    assert(!run.scope_evidence_ref || run.scope_evidence_ref === 'scope.json', 'run.json 已引用其他范围证据');
    const expectedVisible = Object.fromEntries([...accounts.keys()].map(actor => [actor,
        manifest.articles.filter(article => article.author_ref === actor).map(article => article.article_id).sort(),
    ]));
    assert.deepEqual(plan.visible_article_ids_by_actor, expectedVisible, '各账号的计划可见范围与冻结清单不一致');
    const stamp = new Date().toISOString().replaceAll(':', '-');
    const evidenceDir = path.join(directory, 'evidence');
    fs.mkdirSync(evidenceDir, {recursive: true, mode: 0o700});
    const captureRef = `evidence/clean-pool-check-${stamp}-${randomUUID().slice(0, 8)}.json`;
    const capture = {
        at: new Date().toISOString(), base, database: options.database,
        database_check: {query: activeSql},
        actor_pages: {},
        index_status: {},
        index_config: indexConfig(options),
        searches: {},
        failures: []
    };

    async function observe(label, check) {
        try {
            return await check();
        } catch (error) {
            capture.failures.push({check: label, message: error.message});
            return undefined;
        }
    }

    const activeIds = await observe('MySQL 候选池', () => {
        const ids = readActiveIds(options);
        const comparison = compareIds(ids, plan.allowed_article_ids);
        Object.assign(capture.database_check, {ids, expected_count: plan.allowed_article_ids.length, ...comparison});
        assert(comparison.passed, `ACTIVE 实际 ${ids.length} 篇，缺少 ${comparison.missing.length} 篇，多出 ${comparison.unexpected.length} 篇`);
        return ids;
    });
    const visibleIds = {};
    const marked = new Map(manifest.articles.map(article => [article.ref, article]));
    const sameTitle = manifest.distractors.find(article => article.ref === 'D-003');
    assert(sameTitle, '冻结清单缺少同名干扰文档 D-003');
    const probes = manifest.smoke_queries.map(probe => ({
        source: marked.get(probe.ref),
        keyword: probe.keyword,
        expected: true
    }));
    probes.push({source: sameTitle, keyword: sameTitle.title, expected: false});

    for (const [actor, account] of accounts) {
        const token = await observe(`${actor} 登录`, () => login(base, actor, account));
        if (!token) continue;
        try {
            const pages = [];
            const actorEvidence = capture.actor_pages[actor] = {pages};
            const planned = plan.visible_article_ids_by_actor[actor];
            const actual = await observe(`${actor} 可见范围`, async () => {
                const ids = await readVisibleIds(base, token, pages);
                const comparison = compareIds(ids, planned);
                Object.assign(actorEvidence, {ids, expected_count: planned.length, ...comparison});
                assert(comparison.passed, `实际 ${ids.length} 篇，缺少 ${comparison.missing.length} 篇，多出 ${comparison.unexpected.length} 篇`);
                return ids;
            });
            if (actual) visibleIds[actor] = actual;
            for (const workspace of manifest.workspaces.filter(row => row.owner_ref === actor)) {
                await observe(`${workspace.ref} 索引状态`, async () => {
                    const status = await post(base, '/article/search/status', scopeOf(workspace), token);
                    capture.index_status[workspace.ref] = status;
                    assert(status.indexAvailable === true && status.rebuild?.state === 'READY'
                        && status.rebuild.activeGeneration && status.pending === 0 && status.failed === 0,
                        `状态 ${status.rebuild?.state ?? '未知'}，待处理 ${status.pending}，失败 ${status.failed}`);
                });
            }
            const allowedIds = new Set(planned);
            for (const probe of probes.filter(row => row.source.author_ref === actor)) {
                const evidence = capture.searches[probe.source.ref] = {actor, expected: probe.expected};
                await observe(`${probe.source.ref} 索引抽检`, async () => {
                    await search(base, token, probe.source, probe.keyword, evidence, allowedIds, probe.expected);
                    evidence.passed = true;
                });
            }
        } finally {
            await logout(base, actor, token);
        }
    }

    writeJson(path.join(directory, captureRef), capture);
    console.log(`核对证据 ${path.join(directory, captureRef)}`);
    if (capture.failures.length) {
        for (const {check, message} of capture.failures) console.error(`${check} 未通过。 ${message}`);
        process.exitCode = 1;
        return;
    }

    writeJson(path.join(directory, 'scope.json'), {
        active_article_ids: activeIds, visible_article_ids_by_actor: visibleIds, capture_ref: captureRef,
    });
    updateRun(directory, metadata => recordScope(metadata, directory));
    console.log(`核对通过。MySQL ${activeIds.length} 篇，${Object.keys(visibleIds).length} 个账号，${Object.keys(capture.index_status).length} 个空间索引，${probes.length} 条索引抽检。`);
    console.log('已保存 scope.json 并登记到 run.json。');
}

async function main() {
    const {values} = parseArgs({
        options: {
            plan: {type: 'string'}, 'base-url': {type: 'string'}, database: {type: 'string'},
            credentials: {type: 'string', default: defaultCredentials},
            'db-user': {type: 'string', default: 'arte_test_u'}, 'db-port': {type: 'string', default: '3306'},
            python: {type: 'string', default: 'python3'}, ...indexOptions, help: {type: 'boolean'},
        }
    });
    if (values.help) {
        console.log('node materials/test/tools/verify-clean-pool.cjs --plan <plan.json> --base-url <本机 /arte 地址> --database <评测库>');
        console.log('可选参数 --credentials <账号表.md> --db-user <用户> --db-port <宿主机端口> --python <Python 路径>');
        console.log('可登记已核验的 --elasticsearch-namespace、--embedding-model、--embedding-model-version、--chunker-version');
        return;
    }
    assert(values.plan && values['base-url'] && values.database, '请指定 --plan、--base-url 和 --database');
    const port = Number(values['db-port']);
    assert(Number.isInteger(port) && port > 0 && port <= 65535, '无效的 MySQL 端口');
    await verify(values);
}

main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
