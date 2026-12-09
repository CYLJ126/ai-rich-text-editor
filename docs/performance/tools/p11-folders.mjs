// Prepare and verify synthetic folder permissions through the isolated backend.
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {readFile, writeFile} from 'node:fs/promises';
import {createRequire} from 'node:module';

const base = new URL('http://127.0.0.1:12637/arte/');
const local = 'docs/performance/.local/P11';
const require = createRequire(new URL('../../../frontend/package.json', import.meta.url));
const {sm2} = require('sm-crypto');

async function post(path, body, {token, write = false} = {}) {
    const headers = {'Content-Type': 'application/json'};
    if (token) headers.Authorization = 'Bearer ' + token;
    if (write) headers['Idempotency-Key'] = randomUUID();
    const response = await fetch(new URL(path, base), {
        method: 'POST', headers, body: JSON.stringify(body), redirect: 'error',
        signal: AbortSignal.timeout(30000),
    });
    const result = await response.json();
    assert.ok(response.ok && String(result.code) === '100000', `${path}: HTTP ${response.status}, code ${result.code}`);
    return result.data;
}

async function login(userName, file) {
    assert.ok(userName, 'Set the fixture account');
    const publicKey = await post('auth/getPubKey', {});
    const password = (await readFile(`${local}/${file}`, 'utf8')).trim();
    const token = await post('auth/login', {userName, password: sm2.doEncrypt(password, publicKey, 1)});
    return (path, body, write) => post(path, body, {token, write});
}

const mode = process.argv[2];
assert.ok(['setup', 'verify'].includes(mode), 'Pass setup or verify');
const {scope, readerSubject} = JSON.parse(await readFile(`${local}/scope.json`, 'utf8'));
const owner = await login(process.env.ARTE_PERF_LOGIN_USER, 'login-password');
const reader = await login(process.env.ARTE_PERF_READER_USER, 'reader-password');
const listPath = 'article/folders/list';
const listBody = (parentId, current, size) => ({scope, parentId, page: {current, size}});
const articleIds = result => result.articles.map(article => article.articleId);
const folderIds = result => result.folders.map(folder => folder.id);
const target = (type, resourceId) => ({scope, resource: {tenantId: scope.tenantId, type, resourceId}});

async function grant(type, id, action) {
    const resource = target(type, id);
    const {aclVersion} = await owner('article/sharing/access', resource);
    const receipt = await owner('article/sharing/grant', {
        target: resource, expectedAclVersion: aclVersion,
        recipient: {kind: 'SUBJECT', value: readerSubject}, actions: [action]
    }, true);
    const [record] = receipt.value.grants;
    assert.equal(record.action, action);
    return {
        target: resource, grantId: record.id, expectedGrantVersion: record.version,
        expectedAclVersion: receipt.value.aclVersion
    };
}

async function setup() {
    const prefix = 'P11 ' + randomUUID().slice(0, 8);

    async function folder(name, parentId, rank = 0) {
        const receipt = await owner('article/folders/create', {scope, name: `${prefix} ${name}`, parentId, rank}, true);
        return receipt.value.id;
    }

    async function articles(folderId, count) {
        const ids = [];
        for (let index = 1; index <= count; index++) {
            const document = {
                schemaVersion: 'article-tiptap-v1', json: {
                    type: 'doc', content: [
                        {
                            type: 'paragraph',
                            attrs: {nodeId: 'p11-paragraph'},
                            content: [{type: 'text', text: 'P11 fixture.'}]
                        },
                    ]
                }
            };
            const receipt = await owner('article/articles/create', {
                scope,
                folderId,
                title: `${prefix} article ${index}`,
                document
            }, true);
            ids.push(receipt.value.articleId);
        }
        // Create assigns the same rank to each article. The stable secondary key is article ID.
        return ids.sort();
    }

    const root = await folder('root', null);
    const empty = await folder('empty', root);
    const small = await folder('eleven', root);
    const wide = await folder('wide', root);
    const access = await folder('access', root);
    const child1 = await folder('wide child 1', wide, 10);
    const child2 = await folder('wide child 2', wide, 20);
    const smallIds = await articles(small, 11);
    const wideIds = await articles(wide, 34);
    const accessIds = await articles(access, 5);
    await grant('article-folder', access, 'article-folder:read');
    // The reader has a valid grant for the restricted article, and no grant for the fourth.
    for (const id of [accessIds[0], accessIds[1], accessIds[4]]) await grant('article', id, 'article:read');
    const hidden = {scope, articleId: accessIds[1]};
    const {articleVersion, aclVersion} = await owner('article/sharing/restrictions/preview', hidden);
    await owner('article/sharing/restrictions/update', {
        target: hidden, mode: 'DENY_LIST', subjects: [readerSubject],
        expectedArticleVersion: articleVersion, expectedAclVersion: aclVersion
    }, true);

    const makeScene = (name, parent, current, size, expectedFolders, expectedArticles) => ({
        name, steps: [{
            name: listPath, path: listPath, body: listBody(parent, current, size),
            checks: [{field: 'folders', pluck: 'id', equals: expectedFolders},
                {field: 'articles', pluck: 'articleId', equals: expectedArticles}]
        }],
    });
    const scenes = [
        makeScene('empty', empty, 1, 30, [], []),
        makeScene('eleven', small, 1, 30, [], smallIds),
        makeScene('wide-page-1', wide, 1, 30, [child1, child2], wideIds.slice(0, 30)),
        makeScene('wide-page-2', wide, 2, 30, [], wideIds.slice(30)),
    ];
    await writeFile(`${local}/scenarios.json`, JSON.stringify({scenes}, null, 2) + '\n', {mode: 0o600, flag: 'wx'});
    await writeFile(`${local}/access.json`, JSON.stringify({access, accessIds}) + '\n', {mode: 0o600, flag: 'wx'});
    console.log(JSON.stringify({folders: 7, articles: 50, scenarios: scenes.length}));
}

async function verify() {
    const {access, accessIds} = JSON.parse(await readFile(`${local}/access.json`, 'utf8'));
    const [first, hidden, revoked, unshared, last] = accessIds;
    const revocation = await grant('article', revoked, 'article:read');

    async function assertPage(current, size, expected) {
        const result = await reader(listPath, listBody(access, current, size));
        assert.deepEqual(Object.keys(result).sort(), ['articles', 'folders']);
        assert.deepEqual(folderIds(result), []);
        assert.deepEqual(articleIds(result), expected);
    }

    await assertPage(1, 2, [first, revoked]);
    await assertPage(2, 2, [last]);
    await assertPage(3, 2, []);
    const ownerBefore = await owner(listPath, listBody(access, 1, 30));
    assert.deepEqual(articleIds(ownerBefore), [first, hidden, revoked, unshared, last]);

    const receipt = await owner('article/sharing/revoke', revocation, true);
    assert.equal(receipt.resultVersion, revocation.expectedAclVersion + 1);
    await assertPage(1, 2, [first, last]);
    await assertPage(2, 2, []);
    assert.deepEqual(await owner(listPath, listBody(access, 1, 30)), ownerBefore);
    console.log(JSON.stringify({
        hiddenByRestriction: true, hiddenWithoutGrant: true, filteredBeforePagination: true,
        emptyLastPage: true, revokedThroughApi: true, nextReadExcludesRevoked: true, ownerResponseUnchanged: true
    }, null, 2));
}

await (mode === 'setup' ? setup() : verify());
