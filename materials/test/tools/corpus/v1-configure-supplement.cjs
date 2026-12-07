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
    saveLocal
} = require('./v1-import-articles.cjs');
const dir = path.join(local, 'v1-supplement');
const rows = read(path.join(dir, 'imported.json')).filter(x => x.kind);
const inventory = read(manifestPath);
const authors = read(path.join(local, 'v1-provision-scope.json')).users;
const tokens = {};
const stateFile = path.join(dir, 'acl-verified.json');
const state = fs.existsSync(stateFile) ? read(stateFile) : {};
const a3 = inventory.workspaces.find(row => row.ref === 'A3');
const scopeA3 = {tenantId: a3.tenant_id, workspaceId: a3.workspace_id};
const defaultFields = (data, field, item) => [...new Set([...data[field], item])].sort();
const policyRule = rules => ({
    ...rules, allowedCreationTypes: defaultFields(rules, 'allowedCreationTypes', 'article-attachment'),
    exportTypes: defaultFields(rules, 'exportTypes', 'article')
});
const token = async who => tokens[who] ??= await login(who);
const parent = '/resource/access/';
const art = '/article/';
const getPolicy = () => must(art + 'delivery/policy/get', scopeA3, tokens.U1);
const permissions = (target, action, t) => must(parent + 'checkResourceAccess', {target, action}, t);
const aclView = (target, t) => must(parent + 'getResourceAccess', {target}, t);
const listGrants = (target, t) => must(parent + 'listResourceGrants', {target, current: 1, size: 100}, t);

async function accessCheck(target, holder) {
    const identity = await token(holder);
    return Promise.all(['article:read', 'article:edit'].map(action => permissions(target, action, identity)));
}

function hasPolicyChange(rules) {
    return !rules.allowedCreationTypes.includes('article-attachment') || !rules.exportTypes.includes('article');
}

async function configurePolicies() {
    const t = await token('U1');
    let tenant = await must('/workspace/getTenantPolicy', {tenantId: scopeA3.tenantId}, t);
    if (hasPolicyChange(tenant.policy.rules)) await must('/workspace/updateTenantPolicy', {
        tenantId: scopeA3.tenantId,
        expectedTenantVersion: tenant.tenantVersion,
        expectedPolicyVersion: tenant.policy.version,
        rules: policyRule(tenant.policy.rules),
        membersMayCreateWorkspace: tenant.policy.membersMayCreateWorkspace,
    }, t, 'arte-v1-tenant-A-media-export-' + tenant.policy.version);
    let workspace = await must('/workspace/getWorkspacePolicy', {scope: scopeA3}, t);
    if (hasPolicyChange(workspace.policy.rules)) await must('/workspace/updateWorkspacePolicy', {
        scope: scopeA3,
        expectedWorkspaceVersion: workspace.workspaceVersion,
        expectedPolicyVersion: workspace.policy.version,
        expectedTenantPolicyVersion: workspace.tenantPolicyVersion,
        rules: policyRule(workspace.policy.rules),
    }, t, 'arte-v1-workspace-A3-media-export-' + workspace.policy.version);
    workspace = await must('/workspace/getWorkspacePolicy', {scope: scopeA3}, t);
    assert(!hasPolicyChange(workspace.effect.effective));
    let publication = await getPolicy();
    for (const kind of ['tenant', 'workspace']) {
        const before = publication[kind];
        if (!before?.publicPublication) {
            await must(art + 'delivery/policy/update', {
                scope: scopeA3,
                tenant: kind === 'tenant',
                expectedVersion: before?.version ?? 0,
                publicPublication: true,
                publicFollowLatest: before?.publicFollowLatest ?? false,
                shareLinks: before?.shareLinks ?? null,
                remoteImageHosts: before?.remoteImageHosts ?? []
            }, t, 'arte-v1-delivery-' + kind + '-' + (before?.version ?? 0));
            publication = await getPolicy();
        }
    }
    assert(publication.effective.publicPublication);
    saveLocal(path.join(dir, 'policy-readback.json'), {
        scope: scopeA3,
        workspace_policy_version: workspace.policy.version,
        tenant_policy_version: workspace.tenantPolicyVersion,
        effective_creation_types: workspace.effect.effective.allowedCreationTypes,
        effective_export_types: workspace.effect.effective.exportTypes,
        delivery: publication,
    });
    console.log('A3 media creation, article export and fixed publication effective. Other workspace policies untouched.');
}

async function grant(target, role, t, ref) {
    const acl = await aclView(target, t);
    const result = await must(parent + 'grantResourceAccess', {
        target, expectedAclVersion: acl.aclVersion, recipient: {kind: 'SUBJECT', subjectId: authors[role].subject},
        actions: ['article:read']
    }, t, 'arte-v1-grant-' + ref + '-' + role + '-' + acl.aclVersion);
    return result.value.grants[0];
}

async function revoke(target, grantRec, t, ref) {
    const acl = await aclView(target, t);
    await must(parent + 'revokeResourceGrant', {
        target, grantId: grantRec.id, expectedAclVersion: acl.aclVersion,
        expectedGrantVersion: grantRec.version
    }, t, 'arte-v1-revoke-' + ref + '-' + acl.aclVersion);
}

async function publication(source, row, t) {
    const list = await must(art + 'publication/list', source, t);
    let current = list.find(item => item.label === row.ref);
    const items = [{articleId: row.article_id, revisionNo: 1}];
    if (!current) {
        const payload = {source, mode: 'FIXED', items, label: row.ref, allowCopy: false};
        await must(art + 'publication/preview', payload, t);
        const created = await must(art + 'publication/publish', payload, t, 'arte-v1-fixture-publish-' + row.ref);
        current = created.receipt.value;
    }
    return current;
}

async function publicRead(id, marker) {
    const response = await fetch(base + '/article-public/publications/' + encodeURIComponent(id) + '/content',
        {signal: AbortSignal.timeout(15000)});
    const text = await response.text();
    return {http_status: response.status, contains_marker: text.includes(marker), text};
}

async function configure(row, t) {
    const scope = {tenantId: row.tenant_id, workspaceId: row.workspace_id};
    const target = {scope, resourceType: 'article', resourceId: row.article_id};
    const body = {scope, articleId: row.article_id};
    const owner = await must(art + 'articles/get', body, t);
    assert(owner.document.canonicalJson.includes(row.marker) && owner.editable);
    const answer = {owner_read: true, owner_edit: true};
    if (row.kind === 'private' || row.kind === 'cross_space') {
        if (row.kind === 'cross_space' && Number(row.ref.slice(-3)) <= 15) {
            const [visitorRead] = await accessCheck(target, 'U4');
            if (!visitorRead.allowed) await grant(target, 'U4', t, row.ref);
            const [visitorReadAfter, visitorEdit] = await accessCheck(target, 'U4');
            assert(visitorReadAfter.allowed && !visitorEdit.allowed);
            answer.visitor_control = {actor: 'U4', read: true, edit: false};
        }
        const [read, edit] = await accessCheck(target, row.actor);
        assert(!read.allowed && !edit.allowed);
        answer.actor_read = read.allowed;
        answer.actor_edit = edit.allowed;
        answer.read_reason = read.reason;
        answer.edit_reason = edit.reason;
        return answer;
    }
    if (row.kind === 'revocation') {
        const items = (await listGrants(target, t)).records;
        let peer = items.find(g => g.recipient.subjectId === authors[row.actor].subject && g.action === 'article:read');
        if (!peer) peer = await grant(target, row.actor, t, row.ref);
        if (peer.state === 'ACTIVE') {
            const [before, write] = await accessCheck(target, row.actor);
            assert(before.allowed && !write.allowed);
            const content = await must(art + 'articles/get', body, await token(row.actor));
            assert(content.document.canonicalJson.includes(row.marker));
            await revoke(target, peer, t, row.ref);
            answer.readable_before_revocation = true;
        } else {
            answer.readable_before_revocation = state[row.ref]?.readable_before_revocation ?? null;
        }
        const [after, write] = await accessCheck(target, row.actor);
        assert(!after.allowed && !write.allowed);
        const inaccessible = await request(art + 'articles/get', body, await token(row.actor));
        assert(!inaccessible.ok);
        answer.actor_read = false;
        answer.actor_edit = false;
        answer.grant_id = peer.id;
        answer.read_reason = after.reason;
        answer.edit_reason = write.reason;
        return answer;
    }
    const source = {scope, resource: {tenantId: scope.tenantId, type: 'article', resourceId: row.article_id}};
    const anonymousEdit = await request(parent + 'checkResourceAccess', {target, action: 'article:edit'});
    assert(!anonymousEdit.ok && [401, 403].includes(anonymousEdit.status));
    answer.anonymous_edit_http_status = anonymousEdit.status;
    if (row.state === 'private') {
        const found = await must(art + 'publication/list', source, t);
        assert(!found.length);
        const denied = await publicRead(row.article_id, row.marker);
        assert(denied.http_status === 404 && !denied.contains_marker);
        return {...answer, anonymous_status: denied.http_status, anonymous_marker: false};
    }
    const prior = state[row.ref];
    if (row.state === 'withdrawn' && prior?.publication_id && prior?.public_before_withdraw) {
        const alreadyWithdrawn = await publicRead(prior.publication_id, row.marker);
        assert(alreadyWithdrawn.http_status === 404 && !alreadyWithdrawn.contains_marker);
        return {...prior, ...answer};
    }
    let published = await publication(source, row, t);
    if (row.state === 'withdrawn') {
        if (published.state === 'ACTIVE') {
            const before = await publicRead(published.id, row.marker);
            assert(before.http_status === 200 && before.contains_marker);
            published = (await must(art + 'publication/withdraw', {
                    source,
                    id: published.id,
                    expectedVersion: published.version
                }, t,
                'arte-v1-fixture-withdraw-' + row.ref)).receipt.value;
            answer.public_before_withdraw = true;
        } else answer.public_before_withdraw = state[row.ref]?.public_before_withdraw ?? null;
        const after = await publicRead(published.id, row.marker);
        assert(after.http_status === 404 && !after.contains_marker);
        return {...answer, publication_id: published.id, anonymous_status: after.http_status, anonymous_marker: false};
    }
    if (row.state === 'fixed_snapshot') {
        const newer = row.marker + '-NEW-ONLY';
        if (owner.article.revisionNo === 1) {
            const tree = JSON.parse(owner.document.canonicalJson);
            const identity = node => node.attrs?.nodeId;
            const unique = identity(tree.content[0]) + '-new';
            tree.content.push({
                type: 'paragraph',
                attrs: {nodeId: unique},
                content: [{type: 'text', text: '后续站内修订，专用校验码：' + newer + '。'}]
            });
            await must(art + 'articles/save', {
                ...body,
                document: {schemaVersion: owner.document.schemaVersion, json: tree},
                title: owner.article.title,
                expectedVersion: owner.article.articleVersion,
                reason: 'MANUAL_SAVE'
            }, t, 'arte-v1-fixed-revision-' + row.ref);
        }
        const readback = await must(art + 'articles/get', body, t);
        assert(readback.document.canonicalJson.includes(newer));
        const publicResult = await publicRead(published.id, row.marker);
        assert(publicResult.http_status === 200 && publicResult.contains_marker && !publicResult.text.includes(newer));
        return {
            ...answer,
            publication_id: published.id,
            anonymous_status: 200,
            anonymous_marker: true,
            private_newer_marker: newer,
            published_revision: 1,
            current_revision: readback.article.revisionNo
        };
    }
    const visible = await publicRead(published.id, row.marker);
    assert(visible.http_status === 200 && visible.contains_marker);
    return {
        ...answer,
        anon_edit_available: false,
        publication_id: published.id,
        anonymous_status: 200,
        anonymous_marker: true,
        published_revision: 1
    };
}

async function main() {
    const failures = [];
    try {
        if (process.argv[2] === 'policy') await configurePolicies();
        else for (const row of rows) {
            try {
                state[row.ref] = await configure(row, await token(row.author_ref));
            } catch (e) {
                failures.push(row.ref + ' ' + e.message);
            }
            saveLocal(stateFile, state);
        }
        console.log('ACL fixture setup and readback records:', Object.keys(state).length);
    } finally {
        for (const t of Object.values(tokens)) await request('/auth/logout', {}, t).catch(() => {
        });
    }
    if (failures.length) {
        console.error(failures.join('\n'));
        process.exitCode = 2;
    }
}

main().catch(e => {
    console.error(e.message);
    process.exitCode = 1;
});
