const C = require('./concise-prompt-formal-common.cjs');
const group = process.argv[2], phase = process.argv[3] ?? 'select';
C.assert(['core', 'mixed'].includes(group) && ['select', 'restore'].includes(phase));
const r = C.evidence;
const old = C.path.join(r, 'rag-output-1024');
const last = C.path.join(r, 'rag-fusion-formal');
const root = C.dir('rag-concise-prompt-coverage-reconcile-formal');
const plan = C.read(C.path.join(root, 'plan-' + group + '.json'));
const initial = C.read(C.path.join(group === 'core' ? C.path.join(last, 'new-publication') : old, 'configuration-before-' + group + '.json'));
const project = models => models.map(({resourceId, binding}) => ({resourceId, binding}));
C.session(group, async auth => {
    for (const actor of [...new Set(plan.map(v => v.actor))]) {
        const before = initial.find(v => v.actor === actor);
        const newlyPublished = group === 'core' && actor === 'U8';
        const published = C.read(C.path.join(newlyPublished ? C.path.join(last, 'new-publication') : old, 'configuration', group + '-' + actor + '.json'));
        const config = published.ready;
        const {scope, resourceId, budgetRef, binding} = config;
        C.assert(published.ready && published.restored);
        const token = await auth(actor);
        const memo = 'configuration/' + group + '-' + actor + '.json';
        const at = C.path.join(root, memo);
        const checkpoint = C.fs.existsSync(at) ? C.read(at) : {
            original: project(before.workspace.configuration.models),
            events: []
        };
        const record = () => C.write(root, memo, checkpoint);

        async function req(route, data, suffix) {
            const x = await C.req(group, route, data, token, suffix ? C.runBase.split(C.path.sep).at(-1) + '-coverage-' + group + '-' + actor + '-' + suffix : undefined);
            checkpoint.events.push(x);
            record();
            C.assert(x.ok, route + ' ' + x.status + ' ' + x.code);
            return x.data;
        }

        const prior = project(before.workspace.configuration.models);
        const variant = prior.map(x => x.resourceId === resourceId ? {resourceId, binding} : x);
        const expected = phase === 'select' ? variant : prior;
        const workspace = await req('/workspace/ai/getConfiguration', {scope});
        const actual = project(workspace.configuration.models);
        if (JSON.stringify(actual) !== JSON.stringify(expected)) {
            C.assert.deepEqual(actual, phase === 'select' ? prior : variant);
            await req('/workspace/ai/updateConfiguration', {
                scope,
                expectedWorkspaceVersion: workspace.workspaceVersion,
                expectedVersion: workspace.configuration.version,
                enabled: before.workspace.configuration.enabled,
                models: expected
            }, phase);
        }
        const verified = await req('/workspace/ai/getConfiguration', {scope});
        C.assert.deepEqual(project(verified.configuration.models), expected);
        if (phase === 'select') {
            const params = {scope, resourceId, binding};
            let usage = await req('/ai/model-resource/getModelUsagePreparation', params);
            if (usage.state === 'PREPARABLE') usage = (await req('/ai/model-resource/prepareModelUsage', params, 'prepare-budget')).value;
            C.assert.equal(usage.state, 'READY');
            C.assert(usage.budgetRefs.includes(budgetRef));
        }
        const options = await req('/ai/configuration/discoverChatOptions', {scope});
        const model = options.modelOptions.find(x => x.resourceId === resourceId && x.binding.version === expected.find(v => v.resourceId === resourceId).binding.version);
        C.assert(model);
        C.assert.equal(model.limits.maxOutputTokens, phase === 'select' ? 1024 : 768);
        C.assert(model.budgetRefs.includes(budgetRef));
        checkpoint[phase === 'select' ? 'selected' : 'restored'] = true;
        record();
        console.log(group, actor, phase, model.limits.maxOutputTokens);
    }
}).catch(e => {
    console.error(e.stack);
    process.exitCode = 1
});
