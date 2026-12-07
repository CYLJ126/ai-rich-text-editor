const path = require('node:path');
const {local, manifestPath, root, read, login, request, saveLocal} = require('./v1-import-articles.cjs');
const manifest = read(manifestPath);
const tokens = {};

async function main() {
    const report = {status: {}, title_probes: []};
    try {
        for (const row of manifest.workspaces) {
            const actor = row.owner_ref, t = tokens[actor] ??= await login(actor);
            const scope = {tenantId: row.tenant_id, workspaceId: row.workspace_id};
            const reply = await request('/article/search/status', scope, t);
            report.status[row.ref] = {ok: reply.ok, http_status: reply.status, code: reply.code, data: reply.data};
        }
        for (const {ref, keyword} of [
            {ref: 'ARTE-V1-001', keyword: '栖湾知识站'},
            {ref: 'ARTE-V1-046', keyword: '工坊双语术语表'},
            {ref: 'ARTE-V1-037', keyword: '草纸'},
        ]) {
            const a = manifest.articles.find(row => row.ref === ref);
            const t = tokens[a.author_ref] ??= await login(a.author_ref);
            const reply = await request('/article/search/query', {
                workspaceFilters: [{tenantId: a.tenant_id, workspaceId: a.workspace_id}],
                keyword,
                limit: 10,
                mode: 'INDEXED',
                titleOnly: true
            }, t);
            const found = reply.ok && reply.data.items.some(row => (row.article?.articleId ?? row.summary?.articleId ?? row.articleId ?? row.target?.articleId) === a.article_id);
            report.title_probes.push({
                ref,
                status: reply.status,
                code: reply.code,
                mode: reply.data?.mode ?? null,
                found,
                returned: reply.data?.items?.length ?? 0
            });
        }
        const caps = await request('/article/capabilities', undefined, tokens.U1, undefined, false, 'GET');
        report.article_capabilities = caps.data?.capabilities ?? null;
        saveLocal(path.join(local, 'v1-supplement', 'search-preflight.json'), report);
        for (const [scope, status] of Object.entries(report.status)) console.log(scope, status.ok, JSON.stringify(status.data));
        console.log('Title probes:', JSON.stringify(report.title_probes));
        console.log('Capabilities:', JSON.stringify(report.article_capabilities));
    } finally {
        for (const t of Object.values(tokens)) await request('/auth/logout', {}, t).catch(() => {
        });
    }
}

main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
