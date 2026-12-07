const C = require('./paths.cjs');
const {templates, buildPrompt} = require('./concise-prompt-coverage-reconcile-guard/coverage.cjs');
const original = C.archived('rag-fusion-vector-guard-formal');
const drafts = C.archived('rag-concise-prompt-revision-formal');
const {resolveLanguage} = require('./language.cjs');
const checked = C.archived('rag-concise-prompt-evidence-selection-formal');
const root = C.dir('rag-concise-prompt-coverage-reconcile-formal');

C.assert(!C.fs.existsSync(C.path.join(root, 'plan-core.json')) && !C.fs.existsSync(C.path.join(root, 'plan-mixed.json')), 'Choose a fresh output directory');
const users = C.read(C.path.join(C.test, '.local/v1-provision-scope.json')).users;

function operationDigest(value) {
    const parts = ['article-ai-operation', value].flatMap(x => {
        const item = Buffer.from(x);
        const size = Buffer.alloc(4);
        size.writeInt32BE(item.length);
        return [size, item];
    });
    return C.sha(Buffer.concat(parts));
}

for (const group of ['core', 'mixed']) {
    const profile = group + '-v1';
    const plan = [];
    const fixture = {};
    const pool = C.read(C.path.join(drafts, 'plan-' + group + '.json'));
    const cases = pool;
    C.assert.equal(cases.length, 90);
    C.assert.equal(new Set(cases.map(x => x.case_id)).size, 90);
    for (const {case_id: id, actor} of cases) {
        const tag = id;
        const first = C.path.join(original, profile, 'evidence', id);
        const last = C.path.join(drafts, profile, 'evidence', id);
        const input = C.read(C.path.join(first, 'capture.json'));
        const raw = C.read(C.path.join(last, 'capture.json'));
        const {request} = C.read(C.path.join(last, 'execution.json')).invocation;
        const question = input.trace.find(x => x.route === '/article/ai/retrieval/submit').request.question;
        C.assert.equal(raw.status, 'completed');
        C.assert(raw.input_pair_verified);
        C.assert.equal(request.input.options.maxOutputTokens, 1024);
        C.assert.equal(raw.http_response_observation.effective, 524288);
        C.assert.equal(raw.case_id, id);
        const language = resolveLanguage(question.text);
        C.assert.equal(question.text, C.cases[id].input.question);
        const answer = raw.proposal.text;
        const checkedDir = C.path.join(checked, profile, 'evidence', id);
        const verified = C.read(C.path.join(checkedDir, 'verified-answer.json'));
        const earlier = C.read(C.path.join(checkedDir, 'execution.json')).invocation.request;
        if (!verified.accepted) C.assert.equal(verified.answer, answer);
        C.assert.equal(verified.draft_sha256, C.sha(answer));
        C.assert.deepEqual(earlier.input.sources, request.input.sources);
        C.assert.deepEqual(earlier.input.messages[0].content.slice(1), request.input.messages[0].content.slice(1));
        const sourceTexts = Object.fromEntries(request.input.messages[0].content.slice(1).map(part => {
            const arg = JSON.parse(part.text);
            return [arg.citationId, arg.text];
        }));
        const prompt = buildPrompt(language, question.text, answer, verified.answer, sourceTexts);
        const key = 'post-answer-coverage-reconcile-formal-' + tag + '-' + C.randomUUID();
        fixture[tag] = {
            subjectId: users[actor].subject, request: {
                ...question, text: prompt, binding: request.binding,
                capability: request.capability, budgetRef: request.context.budgetRef,
                generation: {...question.generation, maxOutputTokens: 1024}
            },
            references: request.input.sources.map(x => x.resource)
        };
        plan.push({
            case_id: id,
            actor,
            arm: 'verification',
            tag,
            population: 'coverage_reconcile_formal_180',
            quotation_accepted: verified.accepted,
            expected_language: language,
            operation_key: key,
            execution_key: operationDigest(key),
            prompt_sha256: C.sha(prompt),
            draft_sha256: C.sha(answer),
            checked_sha256: C.sha(verified.answer),
            old_http_body_limit_bytes: 262144,
            new_http_body_limit_bytes: 524288,
            binding: request.binding,
            budget_ref: request.context.budgetRef,
            baseline: '../../rag-fusion-vector-guard-formal/' + profile + '/evidence/' + id,
            draft_relpath: C.path.relative(C.evidence, last),
            checked_relpath: C.path.relative(C.evidence, checkedDir)
        });
    }
    C.write(root, 'plan-' + group + '.json', plan);
    C.write(root, 'fixtures/' + group + '.json', fixture);
    console.log(group, plan.length);
}
C.write(root, 'prompts.json', {
    templates,
    input: 'Original question, draft, applied quotation answer and explicit original gap candidates, followed by the same ordered evidence passages.',
    score_rubric_passed_to_model: false,
    model_selection_sha256: C.sha(C.fs.readFileSync(C.path.join(C.source, 'concise-prompt-coverage-reconcile-v3', 'coverage.cjs'))),
    coverage_guard_sha256: C.sha(C.fs.readFileSync(C.path.join(C.source, 'concise-prompt-coverage-reconcile-guard', 'coverage.cjs'))),
    base_selection_guard_sha256: C.sha(C.fs.readFileSync(C.path.join(C.source, 'concise-prompt-evidence-selection', 'verifier.cjs'))),
    guard: 'Append original draft coverage only through complete verified evidence sentences. Allow only listed keys. Preserve the verified answer. Reuse the final small-sample paired-measurement, grounded-distinction and restricted-scope checks without changing them.'
});
