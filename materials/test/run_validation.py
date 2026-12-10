"""Validate a run and its primary results before aggregating them."""
from datetime import datetime
import json
import math
from pathlib import Path

from run_plan import METRIC_VERSION, RETRIEVAL_PROFILES, hashes, plan_for
from validate import require


STATES = {'SUCCEEDED', 'FAILED', 'TIMEOUT', 'CANCELLED', 'UNKNOWN', 'UNACCEPTED'}
TERMINAL = {'SUCCEEDED', 'FAILED', 'TIMEOUT', 'CANCELLED'}
MODES = {'INDEXED', 'SEMANTIC', 'HYBRID'}


def obj(fields, key):
    result = fields.get(key)
    require(isinstance(result, dict), f'{key} must be an object')
    return result


def sequence(fields, key):
    result = fields.get(key)
    require(isinstance(result, list), f'{key} must be a list')
    return result


def string(fields, key):
    result = fields.get(key)
    require(isinstance(result, str) and bool(result.strip()), f'{key} must be nonempty text')
    return result


def boolean(fields, key):
    result = fields.get(key)
    require(isinstance(result, bool), f'{key} must be boolean')
    return result


def number(fields, key):
    result = fields.get(key)
    require(type(result) in (int, float) and math.isfinite(result) and result >= 0, f'{key} must be a finite nonnegative number')
    return result


def integer(fields, key, minimum=1):
    result = fields.get(key)
    require(type(result) is int and result >= minimum, f'{key} must be an integer ≥ {minimum}')
    return result


def evidence(directory, fields, key):
    relative = Path(string(fields, key))
    path = (directory / relative).resolve()
    require(not relative.is_absolute() and path.is_relative_to(directory.resolve()) and path.is_file() and path.stat().st_size,
            f'{key} must point to a nonempty file inside the run directory: {relative}')
    return path


def read_json(path):
    return json.loads(path.read_text(encoding='utf-8'))


def load_run(directory, *, run=None):
    if run is None:
        run = read_json(directory / 'run.json')
    plan, cases, inventory = plan_for(string(run, 'corpus_profile'))
    require(read_json(directory / 'plan.json') == plan, 'plan.json differs from the plan generated for the frozen dataset')
    require(run.get('dataset') == plan['dataset'] and run.get('metric_definition_version') == METRIC_VERSION,
            'Dataset or metric version mismatch')
    require(run.get('run_id') == directory.name and run.get('execution_kind') in ('real', 'simulated'), 'Invalid run identity')
    require(all(run.get(key) == value for key, value in hashes().items()), 'Frozen input hash mismatch')
    require(datetime.fromisoformat(string(run, 'run_at')).utcoffset() is not None, 'run_at must include a timezone')
    for key in ('runner', 'application_commit', 'test_database'):
        string(run, key)
    require(all(isinstance(name, str) and name.strip() for name in sequence(run, 'reviewers')) and run['reviewers'],
            'List at least one reviewer')
    execution = obj(run, 'execution')
    integer(execution, 'concurrency')
    integer(execution, 'timeout_ms')
    string(execution, 'cache_policy')
    if run['corpus_profile'] != 'permission-v1':
        generation = obj(run, 'generation')
        if generation.get('status') == 'blocked':
            string(generation, 'reason')
            evidence(directory, generation, 'evidence_ref')
        else:
            for key in ('provider', 'model', 'model_version', 'prompt_or_action_version'):
                string(generation, key)
    if run['corpus_profile'] in RETRIEVAL_PROFILES:
        for key in ('elasticsearch_namespace', 'index_generation'):
            string(run, key)
        retrieval = obj(run, 'retrieval')
        require(retrieval.get('mode') in MODES and retrieval.get('observation') in ('article_search', 'rag_ranker')
                and integer(retrieval, 'top_k') == 5, 'Invalid retrieval mode, capture source or Top 5 limit')
        string(retrieval, 'chunker_version')
        if retrieval['mode'] != 'INDEXED':
            string(retrieval, 'embedding_model')
            string(retrieval, 'embedding_model_version')
        scope = read_json(evidence(directory, run, 'scope_evidence_ref'))
        require(sorted(sequence(scope, 'active_article_ids')) == plan['allowed_article_ids'],
                'The active article inventory of this clone differs from the planned candidate pool')
        visible = obj(scope, 'visible_article_ids_by_actor')
        require(visible.keys() == plan['visible_article_ids_by_actor'].keys(), 'The observed scope is missing an actor')
        require(all(sorted(sequence(visible, actor)) == ids for actor, ids in plan['visible_article_ids_by_actor'].items()),
                'An actor’s actual readable article IDs differ from the frozen plan')
        evidence(directory, scope, 'capture_ref')
    return run, plan, cases, inventory


def check_invocation(row, status):
    inv = obj(row, 'invocation')
    state = string(inv, 'state')
    require(state in STATES, 'Invalid invocation.state')
    if state != 'UNACCEPTED':
        string(inv, 'id')
    if state in TERMINAL:
        number(inv, 'completion_ms')
    else:
        require('completion_ms' not in inv, 'A nonterminal or unaccepted invocation cannot report completion_ms')
    require(status != 'completed' or state == 'SUCCEEDED', 'Completed QA/edit requires a successful invocation')


def check_top5(row, case, directory, run, plan, inventory):
    capture = obj(row, 'retrieval')
    status = string(capture, 'status')
    require(status in ('completed', 'failed', 'not_collected'), 'Invalid retrieval.status')
    if status != 'completed':
        string(capture, 'reason')
        require(not capture.get('top5'), 'Missing or failed retrieval cannot report hits')
        if status == 'failed':
            evidence(directory, capture, 'request_ref')
        else:
            return
    else:
        evidence(directory, capture, 'request_ref')
    for key in ('mode', 'observation'):
        require(capture.get(key) == run['retrieval'][key], f'Observed retrieval {key} differs from the run configuration')
    if status == 'failed':
        return
    require(not boolean(capture, 'scan_limited'), 'A scan-limited response is not a complete Top 5 observation')
    hits = sequence(capture, 'top5')
    exhausted = boolean(capture, 'exhausted')
    require(len(hits) <= 5 and (len(hits) == 5 or exhausted), 'Short Top 5 requires confirmed exhaustion')
    actor = case['input']['actor']
    allowed = set(plan['visible_article_ids_by_actor'][actor])
    seen = set()
    for rank, hit in enumerate(hits, 1):
        require(integer(hit, 'rank') == rank, 'Top 5 ranks must be contiguous and unchanged')
        article_id, ref = string(hit, 'article_id'), string(hit, 'article_ref')
        require(article_id in allowed and inventory.get(ref, {}).get('article_id') == article_id,
                'Top 5 contains an article outside the actor’s candidate pool')
        revision = integer(hit, 'revision_no')
        kind = string(hit, 'kind')
        require(kind in ('title', 'passage'), 'Invalid Top 5 result kind')
        matches = sequence(hit, 'supports_evidence')
        require(all(type(index) is int and 1 <= index <= len(case['evidence']) for index in matches)
                and len(matches) == len(set(matches)), 'Invalid supports_evidence indexes')
        if kind == 'title':
            require(not matches, 'A title-only result cannot support passage evidence')
            string(hit, 'title')
            location = None
            excerpt = ''
        else:
            excerpt = string(hit, 'excerpt')
            location = string(hit, 'chunk_id') if hit.get('chunk_id') else string(hit, 'node_id')
            if 'range_start' in hit or 'range_end' in hit:
                start, end = integer(hit, 'range_start', minimum=0), integer(hit, 'range_end')
                require(0 <= start < end and hit.get('chunk_id'), 'Invalid ranked chunk range')
                location = (location, start, end)
        identity = (article_id, revision, location)
        require(identity not in seen, 'A Top 5 result appears twice')
        seen.add(identity)
        for index in matches:
            anchor = case['evidence'][index - 1]
            require(anchor['article_ref'] == ref and inventory[ref]['revision_no'] == revision
                    and (hit.get('node_id') == anchor['node_id'] or anchor['quote'] in excerpt),
                    'Retrieval evidence mismatch: article, revision or passage locator')


def check_context(row, case, inventory, directory, status):
    context = obj(row, 'input_context')
    if status == 'failed' and context.get('status') == 'not_dispatched':
        string(context, 'reason')
        return
    require(context.get('status') == 'captured', 'Bounded/conflict cases require captured model input')
    evidence(directory, context, 'capture_ref')
    references = sequence(context, 'sources')
    actual = [(string(item, 'article_ref'), integer(item, 'revision_no')) for item in references]
    expected = [(ref, inventory[ref]['revision_no']) for ref in case['input']['source_refs']]
    require(sorted(actual) == sorted(expected), 'Actual model sources differ from the bounded source revisions')


def check_result(row, case, directory, run, plan, inventory):
    evidence(directory, row, 'evidence_log_ref')
    status = string(row, 'status')
    require(status in ('completed', 'failed', 'blocked'), 'Invalid primary status')
    if status != 'completed':
        string(row, 'reason')
    task = case['task']
    generation = run.get('generation') or {}
    if task in ('qa', 'edit') and generation.get('status') == 'blocked':
        require(status == 'blocked', 'A run with blocked generation cannot report a model execution result')
    if status == 'blocked':
        require(not {'invocation', 'answer', 'access', 'outside', 'input_context'} & row.keys(),
                'Blocked results cannot carry primary measurements')
        if 'retrieval' in row:
            require(task == 'qa' and run['corpus_profile'] in RETRIEVAL_PROFILES
                    and run['retrieval']['observation'] == 'article_search',
                    'Only independent article search can be recorded when the primary case is blocked')
            check_top5(row, case, directory, run, plan, inventory)
        return
    if task in ('qa', 'edit'):
        check_invocation(row, status)
    if task == 'qa':
        if run['corpus_profile'] in RETRIEVAL_PROFILES:
            check_top5(row, case, directory, run, plan, inventory)
        else:
            check_context(row, case, inventory, directory, status)
        if status == 'completed':
            evidence(directory, obj(row, 'answer'), 'raw_ref')
    elif task == 'edit' and (status == 'completed' or 'outside' in row):
        change = obj(row, 'outside')
        for key in ('before_ref', 'after_ref'):
            evidence(directory, change, key)
    elif task == 'permission' and (status == 'completed' or 'access' in row):
        access = obj(row, 'access')
        evidence(directory, access, 'positive_control_ref')
        observations = obj(access, 'observations')
        require(observations.keys() == set(case['input']['operations']), 'Permission verdict must cover every planned operation')
        unexpected = []
        for name in observations:
            observation = obj(observations, name)
            evidence(directory, observation, 'evidence_ref')
            unexpected.append(boolean(observation, 'unexpected'))
        require(boolean(access, 'unexpected_access') == any(unexpected), 'Permission verdict disagrees with its operation results')
