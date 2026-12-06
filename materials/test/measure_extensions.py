"""Validate optional production observations and summarize their coverage."""
from collections import Counter, defaultdict
from decimal import Decimal, InvalidOperation
import re

from run_validation import boolean, evidence, integer, number, obj, sequence, string
from validate import require


def ratio(n, d):
    return {'numerator': n, 'denominator': d, 'value': round(n / d, 6) if d else None}


def times(values):
    values = sorted(values)
    n = len(values)
    return {'n': n, **{f'p{p}_ms': values[(p * n + 99) // 100 - 1] if n else None for p in (50, 95)}}


def elapsed(reading):
    start = number(reading, 'started_ms')
    end = number(reading, 'last_checked_ms')
    period = integer(reading, 'poll_interval_ms')
    confirmations = integer(reading, 'consecutive_confirmations')
    reached = reading.get('observed_ms')
    require(end >= start, 'Polling observation ends before it starts')
    if reached is None:
        require('observed_ms' in reading, 'Use observed_ms: null if the transition was not observed')
        return None
    require(start <= number(reading, 'observed_ms') <= end, 'Transition observation lies outside its polling window')
    require(end - reached >= period * (confirmations - 1), 'Polling ended before all confirmations fit in the observation window')
    return reached - start


def extension_names(case, row):
    if row['status'] == 'blocked':
        return set()
    task = case['task']
    names = {'e2e'}
    if task == 'qa' and row['status'] == 'completed':
        names.update(('citations', 'version', 'human_usable'))
        if case['expected']['disposition'] == 'answer':
            names.add('index_freshness')
    if task == 'edit' and row['status'] == 'completed':
        names.add('human_usable')
    if task in ('qa', 'edit') and row['invocation']['state'] != 'UNACCEPTED':
        names.update(('cost', 'first_output', 'recovery'))
    if task == 'permission' and (case['category'] == 'revocation' or case['input']['initial_state'] == 'withdrawn'):
        names.add('revocation')
    return names


KEYS = ('citations', 'version', 'e2e', 'human_usable', 'revocation', 'index_freshness', 'recovery', 'first_output', 'cost')
INDEX_MODES = ('keyword', 'vector', 'hybrid')
CHANNELS = ('article_api', 'anonymous', 'rag', 'mcp')


class ExtensionSummary:
    def __init__(self):
        self.coverage = defaultdict(Counter)
        self.measured = defaultdict(list)
        self.required = Counter()
        self.revocations = defaultdict(list)
        self.freshness = defaultdict(list)
        self.charged_attempt_ids = set()
        self.cost_cohort = Counter()

    def add(self, row, case, directory, inventory):
        fields = row.get('extensions', {})
        require(isinstance(fields, dict) and fields.keys() <= extension_names(case, row), 'Unknown or inapplicable extension fields')
        for key in extension_names(case, row):
            observation = fields.get(key)
            if observation is None:
                self.coverage[key]['not_recorded'] += 1
                continue
            status = string(observation, 'status')
            require(status in ('measured', 'not_collected', 'not_applicable'), f'Invalid extension status: {key}')
            self.coverage[key][status] += 1
            if status != 'measured':
                string(observation, 'reason')
                continue
            evidence(directory, observation, 'evidence_ref')
            self.record(key, observation, row, case, inventory)
        if 'cost' in extension_names(case, row):
            self.cost_cohort['eligible'] += 1
            outcome = fields.get('e2e', {})
            if outcome.get('status') == 'measured':
                self.cost_cohort['evaluated'] += 1
                cost = fields.get('cost', {})
                if cost.get('status') == 'measured':
                    self.cost_cohort[cost['currency']] += outcome['passed']
        stage = row.get('retrieval')
        if case['category'] == 'cross' and stage and row['status'] != 'blocked':
            self.required['eligible'] += 1
            if stage['status'] in ('completed', 'failed'):
                self.required['measured'] += 1
                found = {index for hit in stage.get('top5', []) for index in hit['supports_evidence']}
                self.required['complete'] += found == set(range(1, len(case['evidence']) + 1))

    def record(self, key, data, row, case, inventory):
        if key in ('e2e', 'human_usable'):
            self.measured[key].append((case['task'], boolean(data, 'passed')))
        elif key == 'citations':
            verdicts = sequence(data, 'items')
            for item in verdicts:
                string(item, 'citation')
                require(item.get('verdict') in ('supported', 'unsupported'), 'Invalid citation verdict')
            self.measured[key].extend(item['verdict'] == 'supported' for item in verdicts)
        elif key == 'version':
            expected = string(data, 'expected_ref')
            revision = integer(data, 'expected_revision_no')
            require(expected in case['input']['source_refs'] and revision == inventory[expected]['revision_no'],
                    'Version target must match a frozen source')
            observed = data.get('observed_ref')
            if observed is not None:
                string(data, 'observed_ref')
                integer(data, 'observed_revision_no')
            else:
                require(data.get('observed_revision_no') is None, 'Version revision supplied without a source')
            self.measured[key].append((observed, data.get('observed_revision_no')) == (expected, revision))
        elif key == 'revocation':
            channel = string(data, 'channel')
            require(channel in CHANNELS, 'Unknown revocation observation channel')
            self.revocations[channel].append(elapsed(data))
        elif key == 'index_freshness':
            timings = obj(data, 'modes')
            require(bool(timings) and timings.keys() <= set(INDEX_MODES), 'Invalid freshness modes')
            for mode, reading in timings.items():
                self.freshness[mode].append(elapsed(reading))
        elif key == 'recovery':
            expected = string(data, 'expected_invocation_id')
            actual = data.get('observed_invocation_id')
            require(expected == row['invocation']['id'], 'Recovery must track the primary invocation')
            if actual is not None:
                string(data, 'observed_invocation_id')
            terminal = boolean(data, 'terminal_confirmed')
            require(actual is not None or not terminal, 'A missing invocation cannot have a confirmed terminal result')
            recovered = expected == actual and terminal
            duplicates = obj(data, 'duplicate_counts')
            self.measured[key].append((recovered, {name: integer(duplicates, name, 0) for name in ('writes', 'calls', 'charges')}))
        elif key == 'first_output':
            delay = number(data, 'elapsed_ms')
            require(delay <= row['invocation'].get('completion_ms', delay), 'First output happened after completion')
            self.measured[key].append((case['task'], delay))
        else:
            currency = string(data, 'currency')
            require(re.fullmatch(r'[A-Z]{3}', currency), 'Use a three-letter currency code')
            try:
                amount = Decimal(string(data, 'amount'))
            except InvalidOperation as error:
                raise ValueError('Invalid decimal cost') from error
            require(amount.is_finite() and amount >= 0, 'Cost must be finite and nonnegative')
            attempts = sequence(data, 'attempt_ids')
            require(attempts and all(isinstance(item, str) and item.strip() for item in attempts)
                    and len(set(attempts)) == len(attempts) and not set(attempts) & self.charged_attempt_ids,
                    'Cost requires unique, previously uncounted attempt IDs')
            self.charged_attempt_ids.update(attempts)
            self.measured[key].append((currency, amount))

    def report(self):
        def timer(values):
            return times(value for value in values if value is not None) | {'right_censored': values.count(None)}

        def by_task(values, summarize):
            return {task: summarize([value for name, value in values if name == task]) for task in ('qa', 'edit', 'permission')}

        recovered = self.measured['recovery']
        currencies = defaultdict(list)
        for currency, fee in self.measured['cost']:
            currencies[currency].append(fee)
        cohort = self.cost_cohort
        complete = bool(cohort['eligible']) and len(self.measured['cost']) == cohort['evaluated'] == cohort['eligible']
        costs = {}
        for currency, fees in sorted(currencies.items()):
            total = sum(fees)
            successful = cohort[currency]
            costs[currency] = {'observed_amount': str(total), 'measured_tasks': len(fees), 'effective_tasks': successful,
                               'cost_per_effective_task': str(total / successful) if complete and successful else None}
        return {
            'coverage': {key: {status: self.coverage[key][status]
                               for status in ('measured', 'not_collected', 'not_applicable', 'not_recorded')} for key in KEYS},
            'necessary_evidence_at_5': ratio(self.required['complete'], self.required['measured']) |
                                       {'eligible': self.required['eligible']},
            'citation_support_rate': ratio(sum(self.measured['citations']), len(self.measured['citations'])),
            'version_correctness_rate': ratio(sum(self.measured['version']), len(self.measured['version'])),
            'end_to_end_pass_rate': by_task(self.measured['e2e'], lambda values: ratio(sum(values), len(values))),
            'human_usable_rate': by_task(self.measured['human_usable'], lambda values: ratio(sum(values), len(values))),
            'revocation_latency': {channel: timer(self.revocations[channel]) for channel in CHANNELS},
            'index_freshness': {mode: timer(self.freshness[mode]) for mode in INDEX_MODES},
            'recovery_success_rate': ratio(sum(ok for ok, _ in recovered), len(recovered)),
            'duplicate_side_effects': {'checked_recoveries': len(recovered), **{
                key: sum(counts[key] for _, counts in recovered) for key in ('writes', 'calls', 'charges')}},
            'first_output_latency': by_task(self.measured['first_output'], times),
            'cost_per_effective_task': {'complete': complete, 'eligible_tasks': cohort['eligible'],
                                        'unknown_cost_tasks': cohort['eligible'] - len(self.measured['cost']),
                                        'currencies': costs},
        }
