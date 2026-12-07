const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const {local, manifestPath, read, root, digest, must, request, login, saveLocal} = require('./v1-import-articles.cjs');
const directory = path.join(local, 'v1-supplement');
const localPlan = read(path.join(directory, 'source-plan.json'));
const inventory = read(manifestPath);
const scopes = Object.fromEntries(inventory.workspaces.map(w => [w.ref, {
    tenantId: w.tenant_id,
    workspaceId: w.workspace_id
}]));
const journalFile = path.join(directory, 'receipts.json');
const journal = fs.existsSync(journalFile) ? read(journalFile) : {};

async function main() {
    const tokens = {};
    try {
        const groups = Map.groupBy(localPlan, row => row.archive);
        const plan = [];
        for (const [archive, rows] of [...groups.entries()].sort()) {
            const first = rows[0];
            const scope = scopes[first.workspace_ref];
            const token = tokens[first.author_ref] ??= await login(first.author_ref);
            const bytes = fs.readFileSync(path.join(directory, archive));
            const checksum = digest(bytes);
            const route = '/article/imports/markdown-archive/';
            const query = new URLSearchParams(scope);
            const paths = rows.map(row => row.archive_path).sort();
            assert.equal(new Set(paths).size, paths.length);
            const preview = await must(route + 'preview?' + query, bytes, token, undefined, true);
            assert.deepEqual(preview.paths.sort(), paths);
            assert.equal(preview.digest, checksum);
            assert.equal(preview.warnings.length, 0);
            if (journal[archive]) assert.equal(journal[archive].digest, checksum);
            plan.push({archive, rows, scope, token, bytes, checksum, route, paths});
        }
        console.log('Preflight complete for', plan.length, 'archives.');
        for (const group of plan) {
            const {archive, scope, token, bytes, checksum, route, paths} = group;
            if (journal[archive]) continue;
            const query = new URLSearchParams({...scope, digest: checksum});
            const done = await must(route + 'commit?' + query, bytes, token, 'arte-v1-supplement-' + archive.replace('.zip', '') + '-' + checksum.slice(0, 16), true);
            assert.deepEqual(done.value.articles.map(row => row.path).sort(), paths);
            journal[archive] = {digest: checksum, items: done.value.articles};
            saveLocal(journalFile, journal);
            console.log('Imported', archive, paths.length);
        }
        const results = [];
        for (const group of plan) {
            for (const row of group.rows) {
                const receipt = journal[group.archive].items.find(value => value.path === row.archive_path);
                const detail = await must('/article/articles/get', {
                    scope: group.scope,
                    articleId: receipt.articleId
                }, group.token);
                assert.equal(detail.article.articleId, receipt.articleId);
                assert.deepEqual(detail.article.scope, group.scope);
                assert.equal(detail.authorLoginName, 'eval_author' + row.author_ref.slice(1).padStart(2, '0'));
                assert(detail.editable);
                const {body, ...metadata} = row;
                results.push({
                    ...metadata,
                    article_id: receipt.articleId,
                    tenant_id: group.scope.tenantId,
                    workspace_id: group.scope.workspaceId,
                    title: detail.article.title,
                    revision_no: detail.article.revisionNo,
                    article_version: detail.article.articleVersion,
                    document_schema: detail.document.schemaVersion,
                    canonical_sha256: digest(detail.document.canonicalJson)
                });
            }
        }
        assert.equal(new Set(results.map(value => value.article_id)).size, 90);
        saveLocal(path.join(directory, 'imported.json'), results.sort((a, b) => a.ref.localeCompare(b.ref)));
        console.log('Verified all', results.length, 'supplemental articles and fixtures.');
    } finally {
        for (const token of Object.values(tokens)) await request('/auth/logout', {}, token).catch(() => {
        });
    }
}

main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
