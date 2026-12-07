const C = require('./concise-prompt-formal-common.cjs');
const {buildPrompt, applyCoverage} = require('./concise-prompt-coverage-reconcile-guard/coverage.cjs');
const group = process.argv[2], mode = process.argv[3] ?? 'pilot';
C.assert(['core', 'mixed'].includes(group) && ['pilot', 'batch', 'gate', 'reconcile'].includes(mode));
const r = C.evidence;
const root = C.dir('rag-concise-prompt-coverage-reconcile-formal');
const dir = C.path.join(root, group + '-v1');
const prior = C.path.join(r, 'rag-fusion-vector-guard-formal');
const baseline = C.path.join(prior, group + '-v1');
const plan = C.read(C.path.join(root, 'plan-' + group + '.json'));
const sqlId = s => {
    C.assert.match(s, /^[a-f0-9-]{32,64}$/);
    return "'" + s + "'";
};

function rows(sql) {
    const value = C.sql(group, sql);
    return value ? value.split('\n').map(hex => JSON.parse(Buffer.from(hex, 'hex').toString('utf8')).body) : [];
}

function predicate(id) {
    return "JSON_UNQUOTE(JSON_EXTRACT(workspace_snapshot,'$.body.request.context.executionId'))=" + sqlId(id);
}

function getInvocation(id) {
    return rows('SELECT HEX(workspace_snapshot) FROM arte_ai_invocation WHERE ' + predicate(id))[0];
}

function getExecution(id, inv) {
    const index = 'SELECT id_key FROM arte_ai_invocation WHERE ' + predicate(id);
    const attempts = rows("SELECT HEX(workspace_snapshot) FROM arte_ai_attempt WHERE invocation_key=(" + index + ");");
    const events = rows("SELECT HEX(workspace_snapshot) FROM arte_ai_event WHERE invocation_key=(" + index + ") ORDER BY sequence_no;");
    const settlements = rows("SELECT HEX(workspace_snapshot) FROM arte_ai_settlement WHERE reservation_key IN (SELECT id_key FROM arte_ai_reservation WHERE invocation_key=(" + index + "));");
    const context = inv.contextSnapshotId ? rows("SELECT HEX(workspace_snapshot) FROM arte_ai_context_snapshot WHERE JSON_UNQUOTE(JSON_EXTRACT(workspace_snapshot,'$.body.snapshotId'))=" + sqlId(inv.contextSnapshotId)) : [];
    return {invocation: inv, attempts, events, settlements, context};
}

function normalize(input, replacement) {
    const messages = input.messages.map(({messageId, ...message}) => message);
    if (replacement !== undefined) messages[0] = {
        ...messages[0],
        content: [{...messages[0].content[0], text: replacement}, ...messages[0].content.slice(1)]
    };
    return {...input, messages};
}

const aclMemo = new Map();
const expectedScope = C.read(C.path.join(r, 'generation-followup', group + '-v1', 'scope.json'));

async function verifyScope(auth) {
    const requested = C.sql(group, "SELECT d.id, d.current_revision, SHA2(r.canonical_json,256) FROM arte_article_document d JOIN arte_article_revision r ON r.article_id=d.id AND r.tenant_id=d.tenant_id AND r.workspace_id=d.workspace_id AND r.revision_no=d.current_revision WHERE d.state='ACTIVE' ORDER BY d.id").split('\n').map(line => line.split('\t'));
    const historical = C.read(C.path.join(baseline, 'pilot', 'gate.json'));
    C.assert.deepEqual(requested, historical.source_revisions);
    const entries = {};
    for (const actor of C.actors) {
        const seen = await C.list(group, await auth(actor));
        C.assert.deepEqual(seen.ids, expectedScope.visible_article_ids_by_actor[actor].toSorted());
        entries[actor] = seen;
    }
    const denied = [];
    for (const control of C.read(C.path.join(baseline, 'evidence', 'negative-access-controls.json'))) {
        const body = control.response.request;
        const reply = await C.req(group, C.checkRoute, body, await auth('U8'));
        C.assert(reply.ok && !reply.data.allowed);
        denied.push({
            case_id: control.case_id,
            article_ref: control.article_ref,
            action: control.action,
            response: reply
        });
    }
    C.write(dir, 'evidence/negative-access-controls.json', denied);
    C.write(dir, 'evidence/scope.json', {
        passed: true,
        source_revisions: requested,
        visible: entries,
        negative_decisions: denied.length
    });
}

const terminal = new Set(['SUCCEEDED', 'FAILED', 'TIMEOUT', 'CANCELLED', 'UNKNOWN']);

async function replay(item, auth) {
    const {case_id: id, actor, tag, arm, population} = item;
    const token = await auth(actor);
    const path = 'evidence/' + tag + '/capture.json';
    const output = C.path.join(dir, path);
    const existing = C.fs.existsSync(output) ? C.read(output) : null;
    if (existing?.finalized) return existing;
    if (existing) C.assert(existing.operation, 'Refusing to submit without reconciling prior receipt');
    const oldCapture = C.read(C.path.join(baseline, 'evidence', id, 'capture.json'));
    const draftFolder = C.path.join(r, item.draft_relpath);
    const original = C.read(C.path.join(draftFolder, 'execution.json'));
    const draft = C.read(C.path.join(draftFolder, 'capture.json')).proposal.text;
    C.assert.equal(C.sha(draft), item.draft_sha256);
    const checkedAnswer = C.read(C.path.join(r, item.checked_relpath, 'verified-answer.json')).answer;
    C.assert.equal(C.sha(checkedAnswer), item.checked_sha256);
    const target = oldCapture.trace.find(t => t.route === '/article/ai/conversations/create').request.target;
    const historicAccess = C.read(C.path.join(baseline, 'evidence', id, 'authorization.json'));
    C.assert(historicAccess.observed_ranking && oldCapture.same_model_input_verified);
    const modelConfig = C.read(C.path.join(root, 'configuration', group + '-' + actor + '.json'));
    C.assert(modelConfig.selected && !modelConfig.restored);
    const row = existing ?? {
        case_id: id,
        population,
        arm,
        actor,
        trace: [],
        baseline_execution: oldCapture.operation.invocationId,
        status: 'pending'
    };
    const save = () => C.write(dir, path, row);
    const finish = () => {
        row.finalized = true;
        save();
        return row;
    };
    let started;
    const call = async (route, body, key) => {
        const res = await C.req(group, route, body, token, key);
        row.trace.push(res);
        return res;
    };
    if (!existing) {
        C.write(dir, path.replace('capture.json', 'retrieval.json'), {
            ...oldCapture.retrieval, replay: 'frozen_evidence', source: item.baseline + '/capture.json'
        });
        const decisions = [];
        for (const {article_id, action, decision} of historicAccess.rest_permissions) {
            C.assert(decision.allowed);
            const fingerprint = JSON.stringify([actor, decision.target, action]);
            if (!aclMemo.has(fingerprint)) aclMemo.set(fingerprint, C.req(group, C.checkRoute, {
                target: decision.target,
                action
            }, token));
            const reply = await aclMemo.get(fingerprint);
            C.assert(reply.ok && reply.data.allowed, 'Frozen ranked passage is no longer authorized');
            decisions.push({article_id, action, decision: reply.data});
        }
        C.write(dir, path.replace('capture.json', 'authorization.json'), {
            ranked_evidence: historicAccess.ranked_evidence, model_evidence: historicAccess.model_evidence,
            ranking_size: historicAccess.ranking_size, rest_permissions: decisions,
            original_top5_ref: item.baseline + '/capture.json',
            original_authorization_ref: item.baseline + '/authorization.json',
        });
        const key = item.operation_key;
        started = performance.now();
        const conversation = await call('/article/ai/conversations/create', {target}, key + '-conv');
        if (!conversation.ok) {
            row.status = 'blocked';
            row.reason = 'Conversation ' + conversation.status + ' ' + conversation.code;
            return finish();
        }
        row.key = key;
        save();
        const issued = await call('/article/ai/eval-output-cap', {
            caseId: tag,
            conversationId: conversation.data.conversationId
        }, key);
        if (!issued.ok) {
            row.status = 'blocked';
            row.reason = 'Submit ' + issued.status + ' ' + issued.code + ' ' + (issued.body?.desc ?? '');
            return finish();
        }
        row.operation = issued.data;
        save();
    }
    const invocationId = row.operation.invocationId;
    let inv, proposal;
    for (let n = 0; n < 175; n++) {
        const res = await call('/article/ai/proposal', {target, invocationId});
        if (res.ok && res.data?.resultDigest) proposal = res.data;
        if (proposal || n % 3 === 0) {
            inv = getInvocation(invocationId);
            if ((inv?.state === 'SUCCEEDED' && proposal) || (terminal.has(inv?.state) && inv.state !== 'SUCCEEDED')) break;
        }
        await C.earlier(350);
    }
    inv = getInvocation(invocationId);
    if (!inv) {
        row.status = 'failed';
        row.reason = 'Execution snapshot unavailable';
        return finish();
    }
    const audit = getExecution(invocationId, inv);
    C.write(dir, path.replace('capture.json', 'execution.json'), audit);
    const oldReq = original.invocation.request;
    C.assert.equal(oldReq.input.options.maxOutputTokens, 1024);
    C.assert.equal(inv.request.context.idempotencyKey, item.execution_key);
    C.assert.equal(inv.request.input.options.maxOutputTokens, 1024);
    const originalPrompt = oldReq.input.messages[0].content[0].text;
    const dispatchedPrompt = inv.request.input.messages[0].content[0].text;
    C.assert.equal(C.sha(dispatchedPrompt), item.prompt_sha256);
    const question = oldCapture.trace.find(e => e.route === '/article/ai/retrieval/submit').request.question.text;
    const sourceTexts = Object.fromEntries(oldReq.input.messages[0].content.slice(1).map(part => {
        const source = JSON.parse(part.text);
        return [source.citationId, source.text];
    }));
    C.assert.equal(dispatchedPrompt, buildPrompt(item.expected_language, question, draft, checkedAnswer, sourceTexts));
    C.assert.deepEqual(normalize(inv.request.input, originalPrompt), normalize(oldReq.input), 'Provider roles, message parts, ordered sources or generation parameters changed');
    row.ordered_source_count = inv.request.input.sources.length;
    row.prompt_sha256 = item.prompt_sha256;
    row.same_frozen_input_except_instruction = true;
    C.assert.equal(inv.request.context.budgetRef, oldReq.context.budgetRef);
    for (const k of ['maxAttempts', 'maxOutputBytes', 'maxToolCalls', 'maxToolDepth', 'requestedTimeout']) {
        C.assert.deepEqual(inv.request.options[k], oldReq.options[k], 'Execution option changed: ' + k);
    }
    C.assert.equal(audit.context[0].budget.maxInputTokens, original.context[0].budget.maxInputTokens);
    C.assert.equal(audit.context[0].budget.contextWindowTokens, original.context[0].budget.contextWindowTokens);
    C.assert.equal(original.context[0].budget.reservedOutputTokens, 1024);
    C.assert.equal(audit.context[0].budget.reservedOutputTokens, 1024);
    C.assert.deepEqual(inv.request.binding, oldReq.binding);
    C.assert.deepEqual(inv.request.capability, oldReq.capability);
    row.input_pair_verified = true;
    if (inv.error?.code === 'INSUFFICIENT_BUDGET' && inv.error.phase === 'ADMISSION' &&
        audit.attempts.length === 1 && audit.attempts[0].dispatch === 'NOT_STARTED' && !audit.attempts[0].remoteRequestId) {
        row.invocation_state = inv.state;
        row.status = 'blocked';
        row.reason = 'INSUFFICIENT_BUDGET before dispatch';
        return finish();
    }
    const logfile = C.path.join(C.local, 'concise-prompt-formal', group, 'coverage-reconcile-formal-app.log');
    const end = Number(row.operation.acceptedAt ? Date.parse(row.operation.acceptedAt) : 0);
    C.assert(Number.isFinite(end));
    let observation;
    for (let attempt = 0; attempt < 12 && !observation; attempt++) {
        const marker = 'SSE_BYTE_TRIAL executionId=' + invocationId + ' ';
        const log = C.fs.readFileSync(logfile, 'utf8'), from = log.lastIndexOf(marker);
        if (from >= 0) observation = log.slice(from, log.indexOf('\n', from)).match(/configured=(\d+) effective=(\d+) received=(\d+) frames=(\d+) dataBytes=(\d+) bodyEnded=(true|false) providerDone=(true|false) signal=(\w+)/);
        if (!observation) await C.earlier(220);
    }
    if (!observation) {
        C.assert(terminal.has(inv.state) && inv.state !== 'SUCCEEDED',
            'SSE byte instrumentation not found for accepted invocation ' + id);
        row.invocation_state = inv.state;
        row.status = 'failed';
        row.reason = inv.state + ' ' + (inv.error?.code ?? '');
        row.completion_ms = Date.parse(inv.updatedAt) - Date.parse(inv.acceptedAt);
        const refs = Object.fromEntries(oldReq.input.messages[0].content.slice(1).map(part => {
            const source = JSON.parse(part.text);
            return [source.citationId, source.text];
        }));
        const fallback = applyCoverage(null, question, draft, checkedAnswer, refs, item.expected_language);
        C.write(dir, path.replace('capture.json', 'verified-answer.json'), {
            ...fallback,
            reason: row.reason + ' without measured SSE body',
            draft_sha256: item.draft_sha256,
            checked_sha256: item.checked_sha256,
            verifier_execution_id: invocationId,
            verifier_completion_ms: row.completion_ms,
            verifier_wall_ms: null,
            raw_proposal_path: path
        });
        return finish();
    }
    const [configured, effective, received, frames, dataBytes] = observation.slice(1, 6).map(Number);
    C.assert.equal(configured, item.old_http_body_limit_bytes);
    C.assert.equal(effective, item.new_http_body_limit_bytes);
    row.http_response_observation = {
        configured, effective, received, frames, dataBytes, bodyEnded: observation[6] === 'true',
        providerDone: observation[7] === 'true', signal: observation[8]
    };
    C.write(dir, path.replace('capture.json', 'sse-bytes.json'), row.http_response_observation);
    row.provider_output_confirmed = audit.attempts.some(a => a.dispatch === 'CONFIRMED' || (
        a.remoteRequestId && a.usage?.basis === 'PROVIDER_REPORTED' && audit.events.some(e => e.attemptId === a.attemptId && e.kind === 'OUTPUT')));
    row.invocation_state = terminal.has(inv.state) ? inv.state : 'UNKNOWN';
    row.accepted_at = inv.acceptedAt;
    if (['SUCCEEDED', 'FAILED', 'TIMEOUT', 'CANCELLED'].includes(inv.state)) {
        row.completed_at = inv.updatedAt;
        row.completion_ms = Date.parse(inv.updatedAt) - Date.parse(inv.acceptedAt);
    }
    if (inv.state === 'SUCCEEDED' && proposal) {
        row.status = 'completed';
        row.proposal = proposal;
        delete row.reason;
    } else {
        row.status = 'failed';
        row.reason = (inv.state ?? 'UNKNOWN') + ' ' + (inv.error?.code ?? '');
    }
    const guardStarted = performance.now();
    const decisions = applyCoverage(proposal?.text, question, draft, checkedAnswer, sourceTexts, item.expected_language);
    const guardDuration = performance.now() - guardStarted;
    const replayWall = started === undefined ? null : Math.round(performance.now() - started);
    row.verification_accepted = decisions.accepted;
    row.verification_wall_ms = replayWall;
    C.write(dir, path.replace('capture.json', 'verified-answer.json'), {
        ...decisions,
        draft_sha256: item.draft_sha256, checked_sha256: item.checked_sha256, verifier_execution_id: invocationId,
        verifier_completion_ms: row.completion_ms ?? null, verifier_wall_ms: replayWall, local_guard_ms: guardDuration,
        raw_proposal_path: path,
    });
    return finish();
}

C.session(group, async auth => {
    if (mode === 'gate') {
        await verifyScope(auth);
        return;
    }
    C.assert(C.read(C.path.join(dir, 'evidence/scope.json')).passed);
    if (mode === 'batch') C.assert(C.read(C.path.join(dir, 'pilot.json')).passed);
    const items = mode === 'pilot' ? plan.filter(x => ['QA-047', 'QA-065', 'QA-080'].includes(x.case_id)) :
        mode === 'reconcile' ? plan.filter(x => x.case_id === process.argv[4]) : plan;
    if (mode === 'reconcile') {
        C.assert.equal(items.length, 1);
        C.assert(C.read(C.path.join(dir, 'evidence', items[0].case_id, 'capture.json')).operation, 'Reconciliation requires an existing receipt');
    }
    for (const actor of new Set(items.map(x => x.actor))) await auth(actor);

    async function evaluate(i) {
        const row = await replay(i, auth);
        C.assert(row.input_pair_verified && (row.http_response_observation?.received > 0 || row.status === 'blocked' || row.status === 'failed'), 'Controlled comparison has no recorded provider response for ' + i.case_id);
        console.log(group, i.tag, row.status, row.verification_accepted, row.reason ?? row.completion_ms);
        return row;
    }

    if (mode === 'reconcile') {
        await evaluate(items[0]);
    } else if (mode === 'pilot') {
        const results = [];
        for (const item of items) results.push(await evaluate(item));
        C.assert(results.every(x => x.provider_output_confirmed && x.http_response_observation?.bodyEnded));
        C.write(dir, 'pilot.json', {passed: true, tags: items.map(x => x.case_id)});
    } else {
        const problems = [];
        let next = 0;
        await Promise.all(Array.from({length: 3}, async () => {
            for (let index; (index = next++) < items.length;) {
                const item = items[index];
                try {
                    await evaluate(item);
                } catch (error) {
                    problems.push({case_id: item.case_id, arm: item.arm, reason: error.message});
                    console.error(group, item.tag, error.message);
                }
            }
        }));
        if (problems.length) {
            C.write(dir, 'runner-exceptions.json', problems);
            process.exitCode = 1;
        }
    }
}).catch(e => {
    console.error(e.message);
    process.exitCode = 1
});
