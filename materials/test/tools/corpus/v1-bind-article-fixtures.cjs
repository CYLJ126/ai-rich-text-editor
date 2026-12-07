const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const {
    local,
    manifestPath,
    base,
    read,
    root,
    digest,
    must,
    request,
    login,
    journalArticles,
    saveLocal
} = require('./v1-import-articles.cjs');
const fixtureRoot = path.join(root, 'content/v1/structures');
const journalFile = path.join(local, 'v1-article-fixtures.json');
const contentTypes = {image: 'image/png', audio: 'audio/wav', video: 'video/mp4', file: 'application/octet-stream'};
const app = base;
const prefix = '/article';
const target = row => ({scope: row.scope, articleId: row.id});
const detail = (row, token) => must(prefix + '/articles/get', target(row), token);
const nodeId = node => node.attrs?.nodeId;
const active = fs.existsSync(journalFile) ? read(journalFile) : {};

function canvasBranch(current) {
    return {kind: 'FORMAL', revisionNo: current.article.revisionNo};
}

function attachNodes(tree, match, resources) {
    const binding = resources[tree.attrs?.attachmentId];
    if (binding) {
        tree.attrs.attachmentId = binding.id;
        delete tree.attrs.src;
    }
    if (tree.type === match) return tree;
    return tree.content?.map(node => attachNodes(node, match, resources)).find(Boolean);
}

async function upload(row, binding, token) {
    const filename = path.resolve(fixtureRoot, binding.file);
    const bytes = fs.readFileSync(filename);
    const checksum = digest(bytes);
    const draft = await must(prefix + '/attachments/createUpload', {
        scope: row.scope,
        name: path.basename(filename), mediaType: contentTypes[binding.kind], size: bytes.length, digest: checksum,
    }, token, 'arte-v1-upload-' + row.id + '-' + checksum.slice(0, 12));
    const params = new URLSearchParams({...row.scope, id: draft.value.id});
    const ready = await must(prefix + '/attachments/completeUpload?' + params, bytes, token, draft.operationId, true);
    assert.equal(ready.value.digest, checksum);
    return {id: ready.value.id, kind: binding.kind, sha256: checksum, file: path.basename(filename)};
}

async function addTextBlocks(row, blocks, token) {
    const current = await detail(row, token);
    const tree = JSON.parse(current.document.canonicalJson);
    const present = new Set(tree.content.map(nodeId));
    const additions = blocks.filter(node => !present.has(nodeId(node)));
    if (!additions.length) return;
    tree.content.push(...additions);
    await must(prefix + '/articles/save', {
        ...target(row), document: {schemaVersion: current.document.schemaVersion, json: tree},
        title: current.article.title, expectedVersion: current.article.articleVersion, reason: 'MANUAL_SAVE',
    }, token, 'arte-v1-structure-' + row.id + '-' + digest(JSON.stringify(tree)).slice(0, 12));
}

async function addCanvas(row, binding, original, token) {
    const raw = fs.readFileSync(path.resolve(fixtureRoot, binding.file), 'utf8');
    const current = await detail(row, token);
    const tree = JSON.parse(current.document.canonicalJson);
    const existing = tree.content.find(node => node.type === 'canvasBlock' && node.attrs.canvasType === binding.kind);
    if (existing) return {
        kind: binding.kind, node_id: nodeId(existing), canvas_id: existing.attrs.canvasId,
        canvas_version_id: existing.attrs.canvasVersionId
    };
    const branch = canvasBranch(current);
    const anchor = nodeId(tree.content.at(-1));
    const found = await must(prefix + '/canvases/get', {...target(row), branch, nodeId: anchor}, token);
    const location = found.targetNode;
    const anchorDigest = location?.anchorDigest ?? location?.nodeDigest;
    assert(anchorDigest, 'No anchor digest ' + row.ref);
    const position = {kind: 'INSERT_AFTER', anchorNodeId: anchor, anchorDigest};
    const sourceDigest = digest(raw);
    const instance = 'arte-v1-fixture-' + binding.kind;
    const draft = await must(prefix + '/canvases/drafts/save', {
        ...target(row), branch, targetNode: position,
        editorInstance: instance, canvasDraftVersion: 0,
        data: {canvasType: binding.kind, title: original.attrs.title, source: raw, sourceDigest, coverPage: 1},
    }, token, 'arte-v1-canvas-draft-' + row.id + '-' + binding.kind + '-' + sourceDigest.slice(0, 12));
    const done = await must(prefix + '/canvases/commit', {
        ...target(row), branch, targetNode: position,
        canvasDraftId: draft.value.canvasDraftId, canvasDraftVersion: draft.value.canvasDraftVersion,
        expectedArticleVersion: current.article.articleVersion,
    }, token, 'arte-v1-canvas-commit-' + row.id + '-' + binding.kind + '-' + sourceDigest.slice(0, 12));
    return {
        kind: binding.kind, node_id: done.value.nodeId, canvas_id: done.value.version.canvasId,
        canvas_version_id: done.value.version.canvasVersionId
    };
}

async function verifyAssets(row, assets, now, token) {
    for (const asset of Object.values(assets)) {
        const params = new URLSearchParams({
            ...row.scope,
            id: asset.id,
            articleId: row.id,
            revision: now.article.revisionNo
        });
        const response = await fetch(app + prefix + '/attachments/read?' + params, {
            headers: {Authorization: 'Bearer ' + token},
            signal: AbortSignal.timeout(20000)
        });
        assert(response.ok, 'Attachment read failed for ' + asset.kind + ' ' + response.status);
        assert.equal(digest(Buffer.from(await response.arrayBuffer())), asset.sha256);
    }
}

async function main() {
    const rows = Object.fromEntries(journalArticles().map(row => [row.ref, row]));
    const tokens = {};
    const failures = [];
    try {
        for (const filename of fs.readdirSync(fixtureRoot).filter(name => name.endsWith('.json')).sort()) {
            const fixture = read(path.join(fixtureRoot, filename));
            const row = rows[fixture.target_article_ref];
            const token = tokens[row.author_ref] ??= await login(row.author_ref);
            const entry = active[row.ref] ??= {attachments: {}, canvases: [], pending: []};
            entry.pending = [];
            if (fixture.schema === 'article-tiptap-v2') {
                const blocks = fixture.document.content;
                await addTextBlocks(row, blocks.filter(node => node.type !== 'canvasBlock'), token);
                for (const binding of fixture.bindings) {
                    try {
                        const original = blocks.find(node => node.attrs?.canvasId === binding.placeholder);
                        const bindingResult = await addCanvas(row, binding, original, token);
                        entry.canvases = entry.canvases.filter(item => item.kind !== binding.kind);
                        entry.canvases.push(bindingResult);
                    } catch (error) {
                        entry.pending.push(binding.kind + ': ' + error.message);
                        failures.push(row.ref + ' ' + entry.pending.at(-1));
                    }
                    saveLocal(journalFile, active);
                }
                const now = await detail(row, token);
                for (const canvas of entry.canvases) {
                    const info = await must(prefix + '/canvases/get', {
                        ...target(row),
                        branch: canvasBranch(now),
                        nodeId: canvas.node_id
                    }, token);
                    assert.equal(info.version.canvasVersionId, canvas.canvas_version_id);
                }
            } else {
                for (const binding of fixture.bindings) {
                    try {
                        entry.attachments[binding.placeholder] ??= await upload(row, binding, token);
                    } catch (error) {
                        entry.pending.push(binding.kind + ': ' + error.message);
                        failures.push(row.ref + ' ' + entry.pending.at(-1));
                    }
                    saveLocal(journalFile, active);
                }
                const blocks = fixture.document.content.filter(node => !node.attrs?.attachmentId || entry.attachments[node.attrs.attachmentId]);
                for (const node of blocks) attachNodes(node, '', entry.attachments);
                await addTextBlocks(row, blocks, token);
                const now = await detail(row, token);
                const present = new Set(JSON.parse(now.document.canonicalJson).content.map(nodeId));
                for (const node of blocks) assert(present.has(nodeId(node)), row.ref + ' fixture not present');
                await verifyAssets(row, entry.attachments, now, token);
            }
            saveLocal(journalFile, active);
            console.log('Structured fixture', row.ref, 'attachments', Object.keys(entry.attachments).length,
                'canvases', entry.canvases.length, 'pending', entry.pending.length);
        }
    } finally {
        for (const token of Object.values(tokens)) await request('/auth/logout', {}, token).catch(() => {
        });
    }
    if (failures.length) {
        console.error(failures.join('\n'));
        process.exitCode = 2;
    }
}

main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
