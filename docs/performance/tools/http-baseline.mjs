#!/usr/bin/env node
import {createRequire} from 'node:module';
import {randomUUID} from 'node:crypto';
import {readFile, writeFile} from 'node:fs/promises';
import {resolve, sep} from 'node:path';
import {isDeepStrictEqual} from 'node:util';

const [fixturePath, outputPath, repetitions = '30', parallelism = '1'] = process.argv.slice(2);
const count = Number(repetitions);
const concurrency = Number(parallelism);
const privateDir = resolve('docs/performance/.local');
if (!fixturePath || !outputPath || !resolve(outputPath).startsWith(privateDir + sep)
    || !Number.isSafeInteger(count) || count < 1 || count > 1000
    || !Number.isSafeInteger(concurrency) || concurrency < 1 || concurrency > 16) {
  throw new Error('Usage: node http-baseline.mjs FIXTURE docs/performance/.local/OUTPUT.json [SAMPLES] [CONCURRENCY]');
}

const fixture = JSON.parse(await readFile(fixturePath, 'utf8'));
const endpoint = new URL(process.env.ARTE_PERF_URL ?? 'http://127.0.0.1:12637/arte/');
if (!['127.0.0.1', 'localhost'].includes(endpoint.hostname) || endpoint.protocol !== 'http:'
    || endpoint.pathname !== '/arte/' || !endpoint.port || ['12636', '8090'].includes(endpoint.port)) {
  throw new Error('Use a dedicated loopback performance server');
}

function field(object, path) {
  return path.split('.').reduce((current, key) => current?.[key], object);
}

function expand(value, vars) {
  if (typeof value === 'string' && value.startsWith('$ref:')) {
    const result = field(vars, value.slice(5));
    if (result === undefined) throw new Error('Missing fixture reference: ' + value);
    return result;
  }
  if (Array.isArray(value)) return value.map(part => expand(part, vars));
  if (value && typeof value === 'object') {
    return Object.fromEntries(Object.entries(value).map(([key, part]) => [key, expand(part, vars)]));
  }
  return value;
}

let token;
async function request(step, body, timeoutMs = 30_000) {
  const path = step.path;
  if ((!/^(?:article|ai|workspace|auth)\/[A-Za-z0-9/-]+$/.test(path) && path !== 'resource/access/batchCheckResourceAccess')
      || /dailywork/i.test(path)) throw new Error('Unexpected scenario path');
  const headers = {'Content-Type': 'application/json'};
  if (token) headers.Authorization = 'Bearer ' + token;
  if (step.write) headers['Idempotency-Key'] = randomUUID();
  const started = performance.now();
  const response = await fetch(new URL(path, endpoint), {
    method: step.method ?? 'POST', headers, redirect: 'error', signal: AbortSignal.timeout(timeoutMs),
    body: step.method === 'GET' ? undefined : JSON.stringify(body),
  });
  const ttfb = performance.now() - started;
  const raw = await response.text();
  const ms = performance.now() - started;
  const result = JSON.parse(raw);
  return {
    data: result.data,
    sample: {
      ok: response.ok && String(result.code) === '100000',
      status: response.status,
      code: String(result.code),
      traceId: response.headers.get('x-arte-trace-id') ?? response.headers.get('x-trace-id')
        ?? (typeof result.data?.traceId === 'string' ? result.data.traceId : null),
      ttfb, ms,
    },
  };
}

if (process.env.ARTE_PERF_TOKEN_FILE) {
  token = (await readFile(process.env.ARTE_PERF_TOKEN_FILE, 'utf8')).trim();
} else {
  const userName = process.env.ARTE_PERF_LOGIN_USER;
  const passwordFile = process.env.ARTE_PERF_LOGIN_PASSWORD_FILE;
  if (!userName || !passwordFile) throw new Error('Supply a local session or local login via environment file paths');
  const frontendRequire = createRequire(new URL('../../../frontend/package.json', import.meta.url));
  const {sm2} = frontendRequire('sm-crypto');
  const key = await request({path: 'auth/getPubKey'}, {});
  if (!key.sample.ok || typeof key.data !== 'string') throw new Error('Could not read local login public key');
  const password = sm2.doEncrypt((await readFile(passwordFile, 'utf8')).replace(/\r?\n$/, ''), key.data, 1);
  const login = await request({path: 'auth/login'}, {userName, password});
  if (!login.sample.ok || typeof login.data !== 'string') throw new Error('Local login rejected: ' + login.sample.status + ':' + login.sample.code);
  token = login.data;
}
if (!(await request({path: 'auth/onlineInfo'}, {})).sample.ok) throw new Error('Local session is invalid');

async function sampleStep(step, body) {
  if (!step.until) return request(step, body);
  const started = performance.now();
  const deadline = started + (step.until.timeoutMs ?? 20000);
  let polls = 0;
  while (true) {
    const remaining = Math.max(1, Math.ceil(deadline - performance.now()));
    const result = await request(step, body, Math.min(30_000, remaining));
    polls++;
    const value = field(result.data, step.until.field);
    const reached = value === step.until.equals;
    const terminal = step.until.stop?.includes(value);
    if (!result.sample.ok || reached || terminal || performance.now() >= deadline) {
      return {...result, sample: {...result.sample, traceId: result.sample.ok ? null : result.sample.traceId,
        polls, ms: performance.now() - started,
        ok: result.sample.ok && reached, ...(reached ? {} : {
          observed: value ?? null,
          ...(terminal && {terminalCode: result.data?.error?.code ?? null,
            hasAttempt: Boolean(result.data?.activeAttemptId), resultAvailable: result.data?.resultAvailable ?? null}),
        })}};
    }
    await new Promise(resolve => setTimeout(resolve, Math.max(0, Math.min(200, deadline - performance.now()))));
  }
}

function documentText(node) {
  return node.type === 'text' ? node.text : (node.content ?? []).map(documentText).join('');
}

async function execute(steps, vars, warmup) {
  const samples = [];
  for (const step of steps) {
    const started = performance.now();
    try {
      const {data, sample} = await sampleStep(step, expand(step.body ?? {}, vars));
      if (sample.ok && step.expect !== undefined && field(data, step.expect) === undefined) sample.ok = false;
      if (sample.ok && step.check) {
        const value = field(data, step.check.field);
        sample.ok = step.check.documentTextEquals !== undefined
          ? typeof value === 'string' && documentText(JSON.parse(value)) === step.check.documentTextEquals
          : Object.is(value, step.check.equals);
      }
        if (sample.ok && step.checks) {
            sample.ok = step.checks.every(check => {
                const result = field(data, check.field);
                const actual = check.pluck && Array.isArray(result) ? result.map(item => field(item, check.pluck)) : result;
                return isDeepStrictEqual(actual, expand(check.equals, vars));
            });
        }
      if (step.saveAs && sample.ok) {
        const value = step.select ? field(data, step.select.path).find(item =>
          step.select.withField !== undefined ? field(item, step.select.withField) !== undefined
            : !String(field(item, step.select.field)).startsWith(step.select.excludePrefix)) : data;
        if (value === undefined) sample.ok = false;
        else vars[step.saveAs] = value;
      }
      samples.push({step: step.name ?? step.path, warmup, ...sample});
      if (!sample.ok) break;
    } catch (error) {
      samples.push({step: step.name ?? step.path, warmup, ok: false, error: error.name,
        ms: performance.now() - started});
      break;
    }
  }
  return samples;
}

const vars = {...fixture.vars};
const pinFile = resolve(privateDir, 'article-pin.json');
try {
  vars.article = JSON.parse(await readFile(pinFile, 'utf8'));
} catch (error) {
  if (error.code !== 'ENOENT') throw error;
}
const hasPin = vars.article !== undefined;
const setup = await execute((fixture.setup ?? []).filter(step => !hasPin || step.saveAs !== 'article'), vars, true);
if (!hasPin && vars.article) {
  const {articleId, scope} = vars.article;
  await writeFile(pinFile, JSON.stringify({articleId, scope}) + '\n', {mode: 0o600, flag: 'wx'});
}
const runs = {};
if (setup.every(sample => sample.ok)) {
  for (const scene of fixture.scenes) {
    const run = runs[scene.name] = {};
    const steps = scene.steps;
    const warmup = await execute(steps, {...vars}, true);
    run.samples = [...warmup];
    if (warmup.some(sample => !sample.ok)) continue;
    let next = 0;
    await Promise.all(Array.from({length: Math.min(concurrency, count)}, async () => {
      while (next++ < count) {
        run.samples.push(...await execute(steps, {...vars}, false));
      }
    }));
    const distribution = key => {
      const values = run.samples.filter(s => !s.warmup && s.ok && s.step === key).map(s => s.ms).sort((a, b) => a - b);
      const percentile = p => values[Math.ceil(p * values.length) - 1] ?? null;
      return {valid: values.length, p50: percentile(.50), p95: percentile(.95), max: percentile(1)};
    };
    run.summary = Object.fromEntries(steps.map(step => {
      const key = step.name ?? step.path;
      const errors = run.samples.filter(s => !s.warmup && !s.ok && s.step === key).length;
      return [key, {...distribution(key), errors}];
    }));
  }
}
await writeFile(outputPath, JSON.stringify({startedFrom: endpoint.origin, count, concurrency, setup, runs}, null, 2) + '\n',
  {mode: 0o600, flag: 'wx'});
for (const [name, run] of Object.entries(runs)) {
  console.log(name, JSON.stringify(run.summary ?? run.samples));
}
if (setup.some(s => !s.ok) || Object.values(runs).some(run => !run.summary
    || Object.values(run.summary).some(row => row.valid !== count))) process.exitCode = 1;
