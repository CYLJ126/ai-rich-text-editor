const C = require('../concise-prompt-formal-common.cjs');
const root = C.dir('rag-concise-prompt-coverage-reconcile-formal');
const compare = C.archived('rag-concise-prompt-coverage-parts-formal');
const history = C.fs.readFileSync(C.path.join(compare, 'case-review.jsonl'), 'utf8').trim().split('\n').map(JSON.parse);
const admissionCeiling = .028192;
const groupConcurrency = 3;
const proof = {};
for (const group of ['core', 'mixed']) {
    const planned = C.read(C.path.join(root, 'plan-' + group + '.json'));
    proof[group] = [];
    for (const ref of new Set(planned.map(x => x.budget_ref))) {
        const tasks = planned.filter(x => x.budget_ref === ref);
        C.assert.match(ref, /^ws-budget-[a-f0-9]{64}$/);
        const statement = "SELECT HEX(a.workspace_snapshot) FROM arte_ai_budget_definition d JOIN arte_ai_account a ON a.id_key=SHA2(CONCAT(UNHEX(LPAD(HEX(LENGTH(d.budget_ref)),8,'0')),d.budget_ref),256) WHERE d.budget_ref='" + ref + "';";
        const raw = C.sql(group, statement);
        const {limit, held, charged} = JSON.parse(Buffer.from(raw, 'hex')).body;
        C.assert.equal(limit.amount, '0.5');
        const remaining = Number(limit.amount) - Number(held.amount) - Number(charged.amount);
        const matching = new Set(tasks.map(t => t.case_id));
        const previous = history.filter(x => x.group === group && matching.has(x.case_id)).map(x => Number(x.verification.settled_cny));
        C.assert.equal(previous.length, tasks.length);
        const previousTotal = previous.reduce((a, b) => a + b, 0);
        const simultaneousBound = Math.min(groupConcurrency, tasks.length) * admissionCeiling;
        C.assert(remaining > simultaneousBound + previousTotal,
            'Original capped budget lacks room for concurrent admission and previous measured cost');
        proof[group].push({
            actor: tasks[0].actor, planned: tasks.length, limit, held, charged, remaining_cny: remaining,
            simultaneous_admission_bound_cny: simultaneousBound, previous_application_charge_cny: previousTotal
        });
    }
}
C.write(root, 'budget-preflight.json', proof);
console.log('Both groups fit the capped concurrent admission budget and previous measured charges');
