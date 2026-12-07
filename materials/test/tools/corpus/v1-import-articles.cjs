const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const {createHash} = require('node:crypto');
const root = path.resolve(__dirname, '../..');
const local = path.join(root, '.local');
const manifestPath = path.join(local, 'corpus-manifest-preparing.json');
const {sm2} = require(path.resolve(root, '../../frontend/node_modules/sm-crypto'));
const read = filename => JSON.parse(fs.readFileSync(filename, 'utf8'));
const inventory = read(manifestPath);
const source = read(path.join(root, 'content/v1/source-manifest.json'));
const fixture = read(path.join(local, 'v1-provision-scope.json'));
const passwords = read(path.join(local, 'v1-logins.json'));
const port = Number(process.env.ARTE_EVAL_IMPORT_PORT || 12636);
assert(Number.isInteger(port) && port > 0 && port < 65536);
const base = 'http://127.0.0.1:' + port + '/arte';
const digest = value => createHash('sha256').update(value).digest('hex');
const journalFile = path.join(local, 'v1-article-import-journal.json');
const journal = fs.existsSync(journalFile) ? read(journalFile) : {groups: {}};
const scopes = Object.fromEntries(inventory.workspaces.map(ws => [ws.ref, {
    tenantId: ws.tenant_id,
    workspaceId: ws.workspace_id
}]));
const authors = Object.fromEntries(Object.keys(fixture.users).sort().map((ref, i) => [ref, 'eval_author' + String(i + 1).padStart(2, '0')]));
const titleOf = row => row.title.replaceAll('/', '／').replaceAll(':', '：');
const saveLocal = (filename, data) => {
    const tmp = filename + '.new';
    fs.writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', {mode: 0o600});
    fs.renameSync(tmp, filename);
};

async function request(route, body, token, key, binary = false, method = 'POST') {
    const response = await fetch(base + route, {
        method, headers: {
            'Content-Type': binary ? 'application/octet-stream' : 'application/json',
            ...(key ? {'Idempotency-Key': key} : {}),
            ...(token ? {Authorization: 'Bearer ' + token} : {}),
        }, body: method === 'GET' ? undefined : binary ? body : JSON.stringify(body ?? {}),
        signal: AbortSignal.timeout(45000)
    });
    const value = await response.json().catch(() => ({}));
    return {
        ok: response.ok && value.success === true, status: response.status,
        code: value.code ?? null, desc: value.desc ?? value.message ?? null, data: value.data
    };
}

async function must(route, body, token, key, binary = false, method = 'POST') {
    const result = await request(route, body, token, key, binary, method);
    if (!result.ok) throw Error(route.split('?')[0] + ' HTTP ' + result.status + ' ' + result.code + ' ' + result.desc);
    return result.data;
}

async function login(ref) {
    const name = authors[ref];
    assert(passwords[name]);
    const key = await must('/auth/getPubKey');
    const token = await must('/auth/login', {
        userName: name,
        password: sm2.doEncrypt(passwords[name], key, 1),
        autoLogin: false
    });
    const info = await must('/auth/onlineInfo', {}, token);
    assert.equal(info.userName, name);
    const session = await must('/article/session', undefined, token, undefined, false, 'GET');
    assert.equal(session.subjectId, fixture.users[ref].subject);
    return token;
}

function archiveRoute(action, scope, fields = {}) {
    return '/article/imports/markdown-archive/' + action + '?' + new URLSearchParams({...scope, ...fields});
}

const groups = new Map();
for (const article of source.articles) {
    const group = article.author_ref + '-' + article.suggested_workspace;
    if (!groups.has(group)) groups.set(group, []);
    groups.get(group).push(article);
}
assert.equal(source.articles.length, 50);
assert.equal(Object.keys(scopes).length, 13);
assert.equal(Object.keys(authors).length, 8);

async function home(token) {
    let cursor;
    const items = [];
    do {
        const response = await must('/article/articles/list', {
            workspaceFilters: [],
            limit: 30, ...(cursor ? {cursor} : {})
        }, token);
        items.push(...response.items);
        assert(!response.nextCursor || response.nextCursor !== cursor);
        cursor = response.nextCursor;
        assert(items.length < 5000);
    } while (cursor);
    return items;
}

async function plan(tokens) {
    const batches = [];
    for (const [group, articles] of [...groups.entries()].sort(([a], [b]) => a.localeCompare(b))) {
        const [author, space] = group.split('-');
        const buffer = fs.readFileSync(path.join(local, 'v1-article-import', group + '.zip'));
        const token = tokens[author];
        const checksum = digest(buffer);
        const scope = scopes[space];
        const paths = articles.map(row => titleOf(row) + '.md').sort();
        const preview = await must(archiveRoute('preview', scope), buffer, token, undefined, true);
        assert.deepEqual(preview.paths.sort(), paths, group);
        assert.equal(preview.digest, checksum, group);
        assert.equal(preview.warnings.length, 0, group);
        if (journal.groups[group]) assert.equal(journal.groups[group].digest, checksum);
        batches.push({group, scope, buffer, checksum, token, paths, author, space, articles});
    }
    console.log('Validated', batches.length, 'archives across', Object.keys(scopes).length, 'workspaces as the assigned authors.');
    return batches;
}

async function apply(batches) {
    for (const batch of batches) {
        const {group, scope, buffer, checksum, token, paths} = batch;
        if (journal.groups[group]) continue;
        const receipt = await must(archiveRoute('commit', scope, {digest: checksum}), buffer, token,
            'arte-eval-v1-archive-' + group + '-' + checksum.slice(0, 16), true);
        assert.deepEqual(receipt.value.articles.map(row => row.path).sort(), paths);
        journal.groups[group] = {digest: checksum, articles: receipt.value.articles};
        saveLocal(journalFile, journal);
        console.log('Imported', group, paths.length);
    }
}

function journalArticles() {
    return [...groups].flatMap(([group, articles]) => {
        const receipt = journal.groups[group];
        assert(receipt, 'Missing import receipt ' + group);
        return articles.map(row => {
            const imported = receipt.articles.find(item => item.path === titleOf(row) + '.md');
            assert(imported, row.ref);
            return {...row, scope: scopes[row.suggested_workspace], id: imported.articleId};
        });
    }).sort((a, b) => a.ref.localeCompare(b.ref));
}

async function verify(tokens) {
    const rows = journalArticles();
    assert.equal(new Set(rows.map(row => row.id)).size, source.articles.length);
    const access = {};
    const actual = {};
    for (const [author, token] of Object.entries(tokens)) {
        const listed = await home(token);
        const ids = new Set(listed.map(item => item.articleId));
        access[author] = {login: authors[author], listed: [], articles: {}};
        const permissionChecks = rows.flatMap(row => ['article:read', 'article:edit'].map(action => ({
            target: {scope: row.scope, resourceType: 'article', resourceId: row.id}, action,
        })));
        const permissionResults = await must('/resource/access/batchCheckResourceAccess',
            {requests: permissionChecks}, token);
        assert.equal(permissionResults.length, permissionChecks.length);
        const acl = {};
        for (const [index, entry] of permissionResults.entries()) {
            const expected = permissionChecks[index];
            assert.equal(entry.target.resourceId, expected.target.resourceId);
            assert.equal(entry.action, expected.action);
            (acl[entry.target.resourceId] ??= {})[entry.action] = entry;
        }
        for (const row of rows) {
            const result = await request('/article/articles/get', {scope: row.scope, articleId: row.id}, token);
            const visible = ids.has(row.id);
            const {'article:read': readAcl, 'article:edit': editAcl} = acl[row.id];
            assert.equal(readAcl.allowed, result.ok, 'Read ACL differs ' + author + ' ' + row.ref);
            assert.equal(visible, result.ok, 'List and detail differ ' + author + ' ' + row.ref);
            if (!result.ok) {
                assert([400, 401, 403, 404].includes(result.status), 'Unexpected read error ' + author + ' ' + row.ref + ' ' + result.status + ' ' + result.code);
                assert.notEqual(row.author_ref, author, 'Author unexpectedly denied for ' + row.ref);
                access[author].articles[row.ref] = {
                    listed: false,
                    read: false,
                    edit: editAcl.allowed,
                    read_reason: readAcl.reason,
                    edit_reason: editAcl.reason,
                    http_status: result.status,
                    code: result.code
                };
                continue;
            }
            const {article, document, editable, commentable, shareable, exportable, authorLoginName} = result.data;
            assert.equal(article.articleId, row.id);
            assert.deepEqual(article.scope, row.scope);
            assert.equal(authorLoginName, authors[row.author_ref]);
            assert.equal(article.author, fixture.users[row.author_ref].subject);
            assert.equal(article.title, titleOf(row));
            assert.equal(editAcl.allowed, editable, 'Edit ACL differs ' + author + ' ' + row.ref);
            access[author].listed.push(row.ref);
            access[author].articles[row.ref] = {
                listed: true,
                read: true,
                edit: editable,
                comment: commentable,
                share: shareable,
                export: exportable,
                read_reason: readAcl.reason,
                edit_reason: editAcl.reason,
                http_status: result.status
            };
            if (row.author_ref === author) {
                assert(editable);
                actual[row.ref] = {
                    ref: row.ref,
                    title: article.title,
                    author_ref: author,
                    author_login: authorLoginName,
                    workspace_ref: row.suggested_workspace,
                    category: row.category,
                    article_id: row.id,
                    tenant_id: row.scope.tenantId,
                    workspace_id: row.scope.workspaceId,
                    revision_no: article.revisionNo,
                    article_version: article.articleVersion,
                    document_schema: document.schemaVersion,
                    canonical_sha256: digest(document.canonicalJson),
                    source_sha256: row.sha256,
                    source_file: 'content/v1/' + row.file,
                    selection_reason: row.style + '，选区编辑应保留：' + row.keep_when_editing
                };
            }
        }
        console.log('Verified', author, 'listed/read', access[author].listed.length,
            'editable', Object.values(access[author].articles).filter(result => result.edit).length);
    }
    assert.equal(Object.keys(actual).length, source.articles.length);
    saveLocal(path.join(local, 'v1-article-import-verified.json'), {
        articles: Object.values(actual).sort((a, b) => a.ref.localeCompare(b.ref)),
        access
    });
}

async function main() {
    assert(['preview', 'apply', 'verify'].includes(process.argv[2]));
    const tokens = {};
    try {
        for (const ref of Object.keys(authors)) tokens[ref] = await login(ref);
        if (process.argv[2] === 'verify') await verify(tokens);
        else {
            const batches = await plan(tokens);
            if (process.argv[2] === 'apply') await apply(batches);
        }
    } finally {
        for (const token of Object.values(tokens)) await request('/auth/logout', {}, token).catch(() => {
        });
    }
}

if (require.main === module) main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
module.exports = {local, manifestPath, base, read, root, digest, must, request, login, journalArticles, saveLocal};
