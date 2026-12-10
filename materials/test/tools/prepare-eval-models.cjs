const assert = require('node:assert/strict');
const {createHash, randomUUID} = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const {setTimeout: wait} = require('node:timers/promises');
const {parseArgs} = require('node:util');
const {testRoot, defaultCredentials, readJson, readAccounts, endpoint, post, login, logout} =
    require('./clean-pool-common.cjs');
const {plannedActors, recordModel, updateRun} = require('./run-metadata.cjs');

const control = '/workspace/ai/';
const draft = '/ai/model-draft/';
const resource = '/ai/model-resource/';
const origin = 'https://api.deepseek.com';
const provider = 'deepseek';
const protocol = 'chat-completions-sse';
const sameRef = (a, b) => Boolean(a && b && a.type === b.type && a.id === b.id && String(a.version) === String(b.version));
const sameMoney = (limit, amount, currency) => limit?.currency === currency && Number(limit.amount) === Number(amount);
const merge = (items, item) => [...new Set([...items, item])];

function readProfile(file, modelOverride) {
    const {
        id, remoteModel, contextWindowTokens, maxOutputTokens, currency, inputPerMillion, outputPerMillion,
        budgetPerAccount
    } = readJson(file);
    const profile = {
        id, remoteModel: modelOverride ?? remoteModel, contextWindowTokens, maxOutputTokens, currency,
        inputPerMillion, outputPerMillion, budgetPerAccount
    };
    assert(/^[a-z0-9][a-z0-9-]{0,47}$/.test(profile.id ?? ''), '配置 id 须为最多 48 位的小写字母、数字或连字符');
    assert(/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,62}$/.test(profile.remoteModel ?? ''), '无效的 DeepSeek 模型 ID');
    assert(Number.isSafeInteger(profile.contextWindowTokens) && profile.contextWindowTokens <= 1_000_000
        && Number.isSafeInteger(profile.maxOutputTokens) && profile.maxOutputTokens > 0
        && profile.contextWindowTokens > profile.maxOutputTokens, '模型上下文与输出上限配置无效');
    assert(/^[A-Z]{3}$/.test(profile.currency ?? ''), '币种须为三个大写字母');
    for (const field of ['inputPerMillion', 'outputPerMillion', 'budgetPerAccount']) {
        assert(typeof profile[field] === 'string' && /^\d{1,8}(\.\d{1,8})?$/.test(profile[field]), `${field} 须为十进制字符串`);
    }
    assert(Number(profile.budgetPerAccount) > 0, '预算上限须大于零');
    return profile;
}

function api(base, bearer) {
    return {
        read: (route, request = {}) => post(base, route, request, bearer),
        async write(route, request = {}, identity = request, timeoutMs) {
            const key = createHash('sha256').update(JSON.stringify(['arte-eval-model', route, identity])).digest('hex');
            return post(base, route, request, bearer, key, timeoutMs);
        },
    };
}

function updatedBudget(entries, preset, update, label) {
    const current = entries.find(item => sameRef(item.rate, preset.rate));
    if (current && sameMoney(current.limit, preset.limit.amount, preset.limit.currency)) return null;
    assert(!current || update, `${label}已有不同的评测额度，请核对后使用 --update-budget`);
    return [...entries.filter(item => !sameRef(item.rate, preset.rate)), preset];
}

async function preparePlatform(admin, profile, updateBudget) {
    const capabilities = await admin.read(control + 'getConfigurationCapabilities');
    assert(capabilities.available && capabilities.manageConnections && capabilities.managePlans
        && capabilities.manageDefaultTemplate, '配置账号缺少评测所需的平台模型目录权限');
    const egress = await admin.read(control + 'getEgressPolicy');
    if (!egress.origins.includes(origin)) {
        assert(capabilities.manageEgress, '尚未允许 DeepSeek origin，配置账号缺少平台出口权限');
        await admin.write(control + 'updateEgressPolicy', {
            expectedVersion: egress.version, origins: [...egress.origins, origin],
        });
    }
    const initial = await admin.read(control + 'getCatalog');
    if (initial.version === 0) await admin.write(control + 'initializeCatalog');

    let connections = await admin.read(control + 'getConnections');
    const route = connections.routes.find(item => item.providerId === provider && item.protocol.id === protocol);
    assert(route, '平台没有可用的 DeepSeek SSE 路由');
    const settings = {
        id: profile.id, providerId: provider, protocol: route.protocol, endpoint: origin + '/v1',
        connectTimeoutSeconds: 8, responseTimeoutSeconds: 60, maxResponseBytes: 262144
    };
    let candidates = connections.connections.filter(item => item.reference.id === settings.id);
    if (!candidates.length) {
        connections = (await admin.write(control + 'publishConnection', {
            expectedVersion: connections.version,
            settings
        })).value;
        candidates = connections.connections.filter(item => item.reference.id === settings.id);
    }
    const matching = candidates.filter(item => sameRef(item.protocol, settings.protocol)
        && ['providerId', 'endpoint', 'connectTimeoutSeconds', 'responseTimeoutSeconds', 'maxResponseBytes']
            .every(field => item[field] === settings[field]));
    assert(matching.length === 1, '同 ID 的供应商连接和本轮配置不一致或存在多个精确匹配，请使用新配置 ID');
    const connection = matching[0];
    assert(connection.connectionEnabled, '评测连接已被停用，请先核对平台目录');
    if (!connection.versionEnabled) {
        await admin.write(control + 'setConnectionVersionEnabled', {
            expectedVersion: connections.version, reference: connection.reference, enabled: true,
        });
    }

    let plans = await admin.read(control + 'getModelPlans');
    const spec = {
        id: profile.id, connection: connection.reference, remoteModel: profile.remoteModel,
        contextWindowTokens: profile.contextWindowTokens, currency: profile.currency,
        inputPerMillion: profile.inputPerMillion, outputPerMillion: profile.outputPerMillion,
        usageReporting: true, toolCalls: false, thinking: false
    };
    // The catalog exposes the published family ID, which is prefixed by the backend.
    const planFamily = 'reviewed-' + spec.id;
    let registered = plans.plans.filter(item => item.planRef.id === planFamily);
    if (!registered.length) {
        plans = (await admin.write(control + 'publishModelPlan', {
            expectedVersion: plans.version,
            settings: spec
        })).value;
        registered = plans.plans.filter(item => item.planRef.id === planFamily);
    }
    const exact = registered.filter(item => item.enabled && sameRef(item.connection, spec.connection)
        && item.remoteModel === spec.remoteModel && item.contextWindowTokens === spec.contextWindowTokens
        && item.currency === spec.currency && Number(item.inputPerMillion) === Number(spec.inputPerMillion)
        && Number(item.outputPerMillion) === Number(spec.outputPerMillion) && item.usageReporting === true
        && item.toolCalls === false && item.thinking === false);
    assert(exact.length === 1,
        `模型方案 ${planFamily}：找到 ${registered.length} 个已发布版本，其中 ${exact.length} 个已启用且匹配本轮配置。请核对目录中的版本、连接和费率`);
    const plan = exact[0];
    const preset = {rate: plan.rate, limit: {amount: profile.budgetPerAccount, currency: profile.currency}};
    const catalog = await admin.read(control + 'getCatalog');
    const defaults = catalog.catalog.defaults;
    const rateCaps = updatedBudget(defaults.rateCaps, preset, updateBudget, '平台预算上限');
    if (rateCaps) {
        await admin.write(control + 'updateDefaultAiPolicy', {
            expectedCatalogVersion: catalog.version, enabled: defaults.enabled, rateCaps,
        });
    }
    const current = await admin.read(control + 'getCatalog');
    return {plan, preset, catalogRevision: current.version, connection};
}

function evalPolicy(rules, allowModelCreation) {
    return {
        ...rules, personalCredentialsAllowed: true,
        allowedCreationTypes: allowModelCreation ? merge(rules.allowedCreationTypes, 'model') : rules.allowedCreationTypes,
        allowedProtocols: merge(rules.allowedProtocols, protocol),
        allowedProviders: merge(rules.allowedProviders, provider),
        allowedDestinations: merge(rules.allowedDestinations, new URL(origin).hostname),
        egressTypes: merge(rules.egressTypes, 'article')
    };
}

async function prepareRoutePolicy(actor, scope, allowModelCreation) {
    const tenant = await actor.read('/workspace/getTenantPolicy', {tenantId: scope.tenantId});
    const updatedTenantRules = evalPolicy(tenant.policy.rules, allowModelCreation);
    if (JSON.stringify(updatedTenantRules) !== JSON.stringify(tenant.policy.rules)) {
        await actor.write('/workspace/updateTenantPolicy', {
            tenantId: scope.tenantId,
            expectedTenantVersion: tenant.tenantVersion,
            expectedPolicyVersion: tenant.policy.version,
            rules: updatedTenantRules,
            membersMayCreateWorkspace: tenant.policy.membersMayCreateWorkspace,
        });
    }
    const workspace = await actor.read('/workspace/getWorkspacePolicy', {scope});
    const updatedSpaceRules = evalPolicy(workspace.policy.rules, allowModelCreation);
    if (JSON.stringify(updatedSpaceRules) !== JSON.stringify(workspace.policy.rules)) {
        await actor.write('/workspace/updateWorkspacePolicy', {
            scope,
            expectedWorkspaceVersion: workspace.workspaceVersion,
            expectedPolicyVersion: workspace.policy.version,
            expectedTenantPolicyVersion: workspace.tenantPolicyVersion,
            rules: updatedSpaceRules,
        });
    }
}

async function prepareSpace(actor, scope, {preset}, updateBudget) {
    await prepareRoutePolicy(actor, scope, true);
    const configuration = await actor.read(control + 'getConfiguration', {scope});
    if (!configuration.configuration) {
        await actor.write(control + 'prepareConfiguration', {
            scope, expectedWorkspaceVersion: configuration.workspaceVersion,
            expectedTemplateVersion: configuration.templateVersion
        });
    }
    const budgets = await actor.read(control + 'getBudgetRules', {scope});
    const rules = updatedBudget(budgets.configuration.rules, preset, updateBudget, '该工作空间');
    if (rules) {
        await actor.write(control + 'updateBudgetRules', {
            scope,
            expectedWorkspaceVersion: budgets.workspaceVersion,
            expectedRuleVersion: budgets.configuration.version,
            rules,
        });
    }
}

function sourceWorkspaces(directory, manifest, refs) {
    const plan = readJson(path.join(directory, 'plan.json'));
    assert(plan.dataset === manifest.version && ['core-v1', 'mixed-v1'].includes(plan.profile),
        '--with-source-policies 需要同版本的清洁组或混合组问答计划');
    const corpus = new Map([...manifest.articles, ...manifest.distractors].map(row => [row.article_id, row.workspace_ref]));
    const selected = new Set();
    for (const actor of refs) {
        const ids = plan.visible_article_ids_by_actor[actor];
        assert(Array.isArray(ids), `${actor} 缺少计划可读文章`);
        for (const id of ids) {
            assert(corpus.has(id), '计划包含冻结检索语料之外的文章');
            selected.add(corpus.get(id));
        }
    }
    return manifest.workspaces.filter(row => selected.has(row.ref) && /^([AB])\d+$/.test(row.ref));
}

async function findModel(actor, scope, name) {
    const matches = [];
    const seen = new Set();
    let cursor;
    do {
        const page = await actor.read(draft + 'listModelResources', {
            scope, search: name, modelKind: 'PERSONAL', size: 50,
            ...(cursor ? {cursor} : {})
        });
        matches.push(...page.records.filter(item => item.name === name));
        cursor = page.nextCursor;
        if (cursor) {
            assert(!seen.has(cursor) && seen.size < 100, '模型列表游标重复或超出检查范围');
            seen.add(cursor);
        }
    } while (cursor);
    assert(matches.length <= 1, '发现多个同名评测模型，请先确认保留哪个资源');
    return matches[0];
}

async function validateDraft(actor, target, draftVersion, credentialVersion, attempt) {
    const request = {...target, draftVersion, credentialVersion};
    let validation = (await actor.write(draft + 'validateModelDraft', request, {...request, attempt}, 80_000)).current;
    for (let i = 0; i < 20 && ['PENDING', 'RUNNING'].includes(validation.state); i += 1) {
        await wait(1000);
        validation = await actor.read(draft + 'getModelValidation', {
            scope: target.scope,
            validationId: validation.validationId
        });
    }
    if (['PENDING', 'RUNNING'].includes(validation.state)) throw new Error('模型验证仍在处理，请用原命令重跑以核对同一次验证');
    assert(validation.state === 'SUCCEEDED', `模型验证 ${validation.state}（${validation.code}）；排除原因后用新的 --validation-attempt 重试`);
    assert(!validation.publishableUntil || Date.parse(validation.publishableUntil) > Date.now(),
        '原验证的发布有效期已过，请使用新的 --validation-attempt');
    return validation.validationId;
}

async function prepareModel(actor, scope, actorRef, profile, platform, key, attempt) {
    const {plan, catalogRevision} = platform;
    const name = `${profile.id} · ${actorRef}`;
    const settings = {
        planRef: plan.planRef,
        contextWindowTokens: profile.contextWindowTokens,
        maxOutputTokens: profile.maxOutputTokens
    };
    let model = await findModel(actor, scope, name);
    if (!model) {
        assert(key, '首次创建模型需要设置 ARTE_EVAL_API_KEY');
        model = (await actor.write(draft + 'createModelDraft', {
            scope,
            modelKind: 'PERSONAL',
            name,
            settings
        })).value.model;
    }
    const target = {scope, resourceId: model.resourceId};
    if (model.state === 'PUBLISHED') {
        const versions = await actor.read(resource + 'listModelResourceVersions', {...target, current: 1, size: 50});
        const exact = versions.records.filter(item => item.enabled !== false && sameRef(item.planRef, plan.planRef)
            && sameRef(item.connection, plan.connection) && sameRef(item.rate, plan.rate)
            && item.providerId === provider && item.remoteOperation === profile.remoteModel
            && item.contextWindowTokens === profile.contextWindowTokens);
        for (const version of exact) {
            const status = await actor.read(resource + 'getModelPublicationStatus', {
                ...target,
                binding: version.binding
            });
            if (status.valid && status.maxOutputTokens === profile.maxOutputTokens) return version;
        }
        throw new Error('已有发布模型与本轮配置不符或不可用。请核对已发布版本，或为新配置使用新的 id');
    }
    assert(model.state === 'DRAFT', '评测模型已停用，请在模型管理中核对');
    const detail = await actor.read(draft + 'getModelDraft', target);
    assert(detail.draft && sameRef(detail.draft.settings.planRef, settings.planRef)
        && detail.draft.settings.contextWindowTokens === settings.contextWindowTokens
        && detail.draft.settings.maxOutputTokens === settings.maxOutputTokens, '已有模型草稿和本轮配置不一致');
    let credential = detail.credential;
    if (credential.state === 'MISSING') {
        assert(key, '首次设置凭据需要 ARTE_EVAL_API_KEY');
        const request = {...target, expectedVersion: credential.version, credentialKind: 'PERSONAL'};
        credential = (await actor.write(draft + 'replaceModelCredential', {...request, token: key}, request)).value;
    }
    assert(credential.state === 'CONFIGURED', '评测模型已有撤销或不可用凭据，请在模型管理中核对');
    const validationId = await validateDraft(actor, target, detail.draft.version, credential.version, attempt);
    return (await actor.write(resource + 'publishModel', {
        ...target, expectedVersion: model.version,
        draftVersion: detail.draft.version, credentialVersion: credential.version, validationId, planRef: plan.planRef,
        catalogRevision
    })).value;
}

async function enableAndPrepareBudget(actor, scope, model) {
    const {resourceId, binding} = model;
    const view = await actor.read(control + 'getConfiguration', {scope});
    const cfg = view.configuration;
    const matching = cfg.models.find(item => item.resourceId === resourceId);
    assert(!matching || sameRef(matching.binding, binding), '空间已启用同一模型的另一个版本，请先人工核对');
    if (!cfg.enabled || !matching) {
        const models = matching ? cfg.models : [...cfg.models, {resourceId, binding}];
        await actor.write(control + 'updateConfiguration', {
            scope, expectedWorkspaceVersion: view.workspaceVersion, expectedVersion: cfg.version, enabled: true, models,
        });
    }
    const request = {scope, resourceId, binding};
    let status = await actor.read(resource + 'getModelUsagePreparation', request);
    if (status.state === 'PREPARABLE') {
        status = (await actor.write(resource + 'prepareModelUsage', request)).value;
    }
    assert(status.state === 'READY' && status.budgetRefs.length === 1, '评测模型未就绪或无法唯一确定本人预算');
    return {scope, resourceId, binding, capability: model.capability, budgetRef: status.budgetRefs[0]};
}

async function main() {
    const {values} = parseArgs({
        options: {
            'base-url': {type: 'string', default: process.env.ARTE_EVAL_BASE_URL},
            'run-dir': {type: 'string'},
            config: {type: 'string', default: path.join(__dirname, 'deepseek-eval-model.json')},
            credentials: {type: 'string', default: defaultCredentials},
            actors: {type: 'string', default: 'U1'},
            'with-source-policies': {type: 'boolean'},
            'update-budget': {type: 'boolean'},
            'validation-attempt': {type: 'string', default: '1'},
            apply: {type: 'boolean'},
            help: {type: 'boolean'},
        }
    });
    if (values.help) {
        console.log('node materials/test/tools/prepare-eval-models.cjs --base-url <本机 /arte 地址> --run-dir <轮次目录> [--actors U1|U1,U2|all] [--config <模型配置>] [--apply]');
        console.log('--with-source-policies：按计划准备组织文章来源空间的外发策略。--update-budget：更新已有的同费率预算。');
        console.log('执行时读取 ARTE_EVAL_ADMIN_PASSWORD，以及首次配置所用的 ARTE_EVAL_API_KEY；ARTE_EVAL_MODEL 可覆盖模型 ID。');
        return;
    }
    assert(values['run-dir'], '请指定 --run-dir');
    const directory = path.resolve(values['run-dir']);
    const manifest = readJson(path.join(testRoot, 'corpus-manifest.json'));
    const run = readJson(path.join(directory, 'run.json'));
    assert(manifest.status === 'frozen' && run.dataset === manifest.version, '本轮与冻结评测清单不一致');
    const accounts = readAccounts(values.credentials);
    const refs = values.actors === 'all' ? [...accounts.keys()].sort() : values.actors.split(',').map(actor => actor.trim());
    assert(refs.length && new Set(refs).size === refs.length && refs.every(actor => accounts.has(actor)), '请指定 U1 至 U8 的不重复列表或 all');
    const profile = readProfile(values.config, process.env.ARTE_EVAL_MODEL);
    const targets = refs.map(actor => {
        const workspace = manifest.workspaces.find(item => item.owner_ref === actor && item.ref === 'P' + actor.slice(1));
        assert(workspace, `${actor} 缺少冻结个人空间记录`);
        return {actor, scope: {tenantId: workspace.tenant_id, workspaceId: workspace.workspace_id}};
    });
    const sources = values['with-source-policies'] ? sourceWorkspaces(directory, manifest, refs) : [];
    console.log(`DeepSeek ${profile.remoteModel}，评测模型配置 ${profile.id}，个人空间 ${refs.join(', ')}，每账号预算 ${profile.budgetPerAccount} ${profile.currency}。`);
    if (sources.length) console.log(`组织文章来源空间 ${sources.map(row => row.ref).join(', ')}，准备 DeepSeek 外发策略。`);
    if (!values.apply) {
        console.log('离线预览完成。加入 --apply 后才会写入评测环境并验证供应商连接。');
        return;
    }
    assert(values['base-url'], '执行时须指定本机评测后端地址');
    assert(/^[a-zA-Z0-9_-]{1,24}$/.test(values['validation-attempt']), '无效的验证尝试标识');
    const base = endpoint(values['base-url']);
    const {ARTE_EVAL_ADMIN_PASSWORD: adminPassword, ARTE_EVAL_API_KEY: apiKey} = process.env;
    assert(adminPassword, '请设置 ARTE_EVAL_ADMIN_PASSWORD');
    delete process.env.ARTE_EVAL_ADMIN_PASSWORD;
    delete process.env.ARTE_EVAL_API_KEY;
    const evidenceDir = path.join(directory, 'evidence');
    fs.mkdirSync(evidenceDir, {recursive: true, mode: 0o700});
    const evidence = {
        createdAt: new Date().toISOString(), endpoint: base, profile, state: 'INCOMPLETE',
        ready: {}, sourceWorkspacePolicies: []
    };
    const evidencePath = path.join(evidenceDir, `model-setup-${randomUUID()}.json`);
    const saveEvidence = () => {
        const temporary = evidencePath + '.tmp';
        fs.writeFileSync(temporary, JSON.stringify(evidence, null, 2) + '\n', {mode: 0o600, flag: 'wx'});
        fs.renameSync(temporary, evidencePath);
    };
    try {
        const adminToken = await login(base, 'admin', {userName: 'admin', password: adminPassword});
        let platform;
        try {
            platform = await preparePlatform(api(base, adminToken), profile, values['update-budget']);
            evidence.catalog = {
                planRef: platform.plan.planRef,
                rate: platform.plan.rate,
                revision: platform.catalogRevision,
                connection: {
                    reference: platform.connection.reference,
                    providerId: platform.connection.providerId,
                    maxResponseBytes: platform.connection.maxResponseBytes,
                },
            };
        } finally {
            await logout(base, 'admin', adminToken);
        }
        for (const {ref, owner_ref: owner, tenant_id: tenantId, workspace_id: workspaceId} of sources) {
            const token = await login(base, owner, accounts.get(owner));
            try {
                await prepareRoutePolicy(api(base, token), {tenantId, workspaceId}, false);
                evidence.sourceWorkspacePolicies.push(ref);
                console.log(`${ref} 的文章来源策略已核对。`);
            } finally {
                await logout(base, owner, token);
            }
        }
        for (const {actor, scope} of targets) {
            console.log(`准备 ${actor} 的个人空间。`);
            const token = await login(base, actor, accounts.get(actor));
            try {
                const client = api(base, token);
                await prepareSpace(client, scope, platform, values['update-budget']);
                const model = await prepareModel(client, scope, actor, profile, platform, apiKey, values['validation-attempt']);
                evidence.ready[actor] = await enableAndPrepareBudget(client, scope, model);
                console.log(`${actor} 的模型和本人预算已就绪。`);
            } finally {
                await logout(base, actor, token);
            }
        }
        evidence.state = 'READY';
    } finally {
        saveEvidence();
        console.log(`模型准备证据 ${evidencePath}`);
    }
    if (run.generation && plannedActors(directory).every(actor => evidence.ready[actor])) {
        updateRun(directory, metadata => recordModel(metadata, directory, evidencePath));
        console.log('已将本轮模型和预算配置登记到 run.json。');
    }
}

main().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
