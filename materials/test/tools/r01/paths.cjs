const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const {randomUUID, createHash} = require('node:crypto');

const source = __dirname;
const test = path.resolve(source, '../..');
const root = path.resolve(test, '../..');
const local = path.join(test, '.local/r01');
const runtime = path.join(local, 'concise-prompt-formal');
const runs = path.join(test, 'runs');
const evidence = path.resolve(process.env.ARTE_EVAL_EVIDENCE_ROOT || path.join(runs, 'v1-formal-20261206-01'));
const runBase = path.resolve(process.env.ARTE_EVAL_RUN_ROOT || path.join(runs, 'coverage-replay'));
assert(runBase.startsWith(runs + path.sep), 'ARTE_EVAL_RUN_ROOT must be a new directory inside materials/test/runs');
assert(runBase !== evidence && !runBase.startsWith(evidence + path.sep), 'Keep replay outputs outside the evidence archive');
const read = name => JSON.parse(fs.readFileSync(name, 'utf8'));
const cases = Object.fromEntries(fs.readFileSync(path.join(test, 'dataset.jsonl'), 'utf8').trimEnd().split('\n')
    .map(line => JSON.parse(line)).map(item => [item.id, item]));
const write = (directory, file, data) => {
    const where = path.join(directory, file);
    fs.mkdirSync(path.dirname(where), {recursive: true, mode: 0o700});
    fs.writeFileSync(where, JSON.stringify(data, null, 2) + '\n', {mode: 0o600});
};

module.exports = {
    fs, path, assert, source, test, root, local, runtime, runBase, evidence, read, write, cases, randomUUID,
    sha: bytes => createHash('sha256').update(bytes).digest('hex'),
    dir: section => path.join(runBase, section),
    archived: section => path.join(evidence, section),
};
