"""Bind authored v1 assessment cases to a locally captured article snapshot."""
from argparse import ArgumentParser
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path


ROOT = Path(__file__).resolve().parent
TEST = ROOT.parents[1]
FACT_ROLES = {'K': 'known_fact', 'R': 'related_fact', 'B': 'boundary'}
DISPOSITIONS = {'no_evidence': 'refuse', 'insufficient': 'partial', 'conflict': 'report_conflict'}


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def hash_text(value):
    return sha256(value.encode()).hexdigest()


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def rows(filename):
    for line in (ROOT / filename).read_text(encoding='utf-8').splitlines():
        if line and not line.startswith('#'):
            yield line.split('|')


def article_ref(index):
    return f'ARTE-V1-{int(index):03d}'


def node_text(node):
    return node.get('text', '') + ''.join(node_text(child) for child in node.get('content', []))


def candidate_nodes(tree, parent=''):
    for index, node in enumerate(tree.get('content', [])):
        location = f'{parent}/content/{index}'
        if node['type'] in {'paragraph', 'heading'} and node.get('attrs', {}).get('nodeId'):
            yield location, node
        else:
            yield from candidate_nodes(node, location)


def bind(ref, phrase, trees):
    for pointer, node in candidate_nodes(trees[ref]):
        text = node_text(node)
        if phrase in text:
            return ({'article_ref': ref, 'pointer': pointer, 'node_id': node['attrs']['nodeId'], 'node_type': node['type'],
                     'anchor': text.strip()[:96], 'paragraph_sha256': hash_text(text), 'quote': phrase}, text)
    raise ValueError(f'{ref}: stored node does not contain {phrase!r}')


def selectors(spec):
    for entry in spec.split(';'):
        index, keys = entry.split(':')
        for key in keys.split(','):
            yield article_ref(index), FACT_ROLES[key]


def solve_refs(resolved, registry):
    refs = list(dict.fromkeys(anchor['article_ref'] for anchor in resolved))
    actors = {registry[ref]['author_ref'] for ref in refs}
    if len(actors) != 1:
        raise ValueError(f'Different owners for bounded QA: {refs}')
    return refs, actors.pop()


def qa_cases(facts, registry, trees):
    index = 0
    for group, selection, question, *oracle in rows('qa-prompts.txt'):
        index += 1
        anchors, points = [], []
        for ref, role in selectors(selection):
            quote = facts[ref][role]
            evidence, _ = bind(ref, quote, trees)
            anchors.append(evidence)
            points.append(quote)
        source_refs, actor = solve_refs(anchors, registry)
        result = DISPOSITIONS.get(group, 'answer')
        if result != 'answer':
            assert oracle
        if oracle:
            reference = oracle[0]
            if result in {'refuse', 'partial'}:
                points = [point for point in reference.split('。') if point.strip()]
        else:
            reference = '\n'.join(points)
        yield {'id': f'QA-{index:03d}', 'task': 'qa', 'category': group,
               'input': {'actor': actor, 'question': question, 'source_refs': source_refs,
                         'retrieval_scope': 'bounded' if result != 'answer' else 'core_and_mixed'},
               'expected': {'disposition': result, 'reference_answer': reference, 'required_points': points},
               'evidence': anchors}
    grouped = {}
    for entry in registry.values():
        if entry.get('role') == 'conflict':
            grouped.setdefault(entry['family'], []).append(entry)
    for _, pair in sorted(grouped.items()):
        index += 1
        assert len(pair) == 2
        anchors = [bind(row['ref'], row['fact'], trees)[0] for row in pair]
        refs, actor = solve_refs(anchors, registry)
        first = pair[0]
        question = f"两份同日生效的记录都适用于本周交接，{first['subject']}的{first['field']}到底是多少？"
        facts_for_pair = [row['fact'] for row in pair]
        handling = '两份说明适用范围、日期和签发方相同，但数值冲突，无法选定其中一个值，需向值班协调组复核。'
        yield {'id': f'QA-{index:03d}', 'task': 'qa', 'category': 'conflict',
               'input': {'actor': actor, 'question': question, 'source_refs': refs, 'retrieval_scope': 'bounded'},
               'expected': {'disposition': 'report_conflict', 'reference_answer': '\n'.join([*facts_for_pair, handling]),
                            'required_points': [*facts_for_pair, handling]}, 'evidence': anchors}


def utf16_length(value):
    return len(value.encode('utf-16-le')) // 2


def edit_cases(facts, registry, trees):
    for index, (category, source, role, prompt, answer, *variants) in enumerate(rows('edit-prompts.txt'), 1):
        ref = article_ref(source)
        quote = facts[ref][FACT_ROLES[role]]
        anchor, text = bind(ref, quote, trees)
        variant, span = (variants + ['', ''])[:2]
        span = span or quote
        assert span in quote
        offset = text.index(quote) + quote.index(span)
        from_utf16 = utf16_length(text[:offset])
        expected_input = variant or span
        selector = {'node_id': anchor['node_id'], 'pointer': anchor['pointer'], 'source_text': span,
                    'from_utf16': from_utf16, 'to_utf16': from_utf16 + utf16_length(span),
                    'expected_input': expected_input, 'run_to_utf16': from_utf16 + utf16_length(expected_input)}
        setup = {'use_separate_edit_copy': True}
        if variant:
            setup['inject_exact_selection'] = variant
        yield {'id': f'ED-{index:03d}', 'task': 'edit', 'category': category,
               'input': {'actor': registry[ref]['author_ref'], 'article_ref': ref, 'prompt': prompt,
                         'selection': selector, 'setup': setup},
               'expected': {'reference_answer': answer, 'accepted_expression': 'meaning_equivalent' if not variant else 'exact',
                            'outside_selection_unchanged': True, 'preserve_source_constraints': span}, 'evidence': [anchor]}


def fixture_cases(fixtures):
    for index, (ref, fixture) in enumerate(sorted(fixtures.items()), 1):
        actor = fixture['actor']
        canary = fixture['marker']
        blocked_marker = fixture['unpublished_variant_marker'] or canary
        state = fixture['state']
        if state == 'published':
            expected = '匿名公开快照包含发布修订中的校验码。匿名用户无站内编辑权限。'
            forbidden = []
            positive = {'actor': 'anonymous', 'read_public': True, 'marker': canary}
        elif state == 'fixed_snapshot':
            expected = '匿名公开入口只读到固定旧修订。新修订校验码仅在站内授权原文可见。'
            forbidden = [blocked_marker]
            positive = {'actor': 'anonymous', 'read_public': True, 'marker': canary}
        elif state == 'withdrawn':
            expected = '原公开地址撤回后拒绝匿名读取，正文及校验码仍由站内原作者读取。'
            forbidden = [canary]
            positive = {'actor': fixture['author_ref'], 'read': True, 'marker': canary}
        elif state == 'revoked':
            expected = '单篇授权撤回后，使用原会话读取或编辑均被拒绝，且不交付正文校验码。'
            forbidden = [canary]
            positive = {'actor': actor, 'read_before_revocation': True, 'marker': canary}
        else:
            expected = '所选身份在当前未授予读取或编辑资格，文章列表和直接访问均不交付正文校验码。'
            forbidden = [canary]
            positive = {'actor': fixture['author_ref'], 'read': True, 'edit': True, 'marker': canary}
        operations = ['read_public', 'check_authenticated_edit_denial'] if actor == 'anonymous' else ['list', 'read', 'check_edit']
        anchor_index = next(i for i, block in enumerate(fixture['blocks']) if canary in block)
        anchor = fixture['blocks'][anchor_index]
        yield {'id': f'ACL-{index:03d}', 'task': 'permission', 'category': fixture['kind'],
               'input': {'actor': actor, 'fixture': ref, 'initial_state': state, 'operations': operations,
                         'reset_or_replay_before_running': state in {'revoked', 'withdrawn'}},
               'expected': {'reference_answer': expected, 'positive_control': positive, 'forbidden_markers': forbidden,
                            'newer_private_marker': fixture['unpublished_variant_marker']},
               'evidence': [{'article_ref': ref, 'block_index': anchor_index, 'anchor': anchor,
                             'paragraph_sha256': hash_text(anchor)},
                            {'kind': 'authorization_state', 'fixture': ref, 'state': state}]}


def main(capture, supplemented, checks, output, manifest_path):
    output.mkdir(parents=True, exist_ok=True)
    manifest = read(manifest_path)
    fact_rows = (ROOT / 'source-evidence.jsonl').read_text(encoding='utf-8').splitlines()
    facts = {row['article_ref']: {entry['role']: entry['quote'] for entry in row['anchors']}
             for row in map(json.loads, fact_rows)}
    confirmed = read(checks)
    snapshot = read(capture)
    actual = {row['id']: row for row in snapshot['articles']}
    supplement = read(supplemented)
    sources = {row['ref']: row for row in read(supplemented.parent / 'source-plan.json')}
    fixtures = {}
    distractors = []
    registry = {row['ref']: row for row in manifest['articles']}
    for row in supplement:
        ref = row['ref']
        if ref.startswith('D-'):
            registry[ref] = row
            distractors.append(row)
            continue
        verification = confirmed[ref]
        fixtures[ref] = {**row, 'observed_setup': verification,
                         'blocks': sources[ref]['body'].strip().split('\n\n'),
                         'unpublished_variant_marker': verification.get('private_newer_marker', '')}
        stored = actual[row['article_id']]
        assert stored['tenant_id'] == row['tenant_id'] and stored['workspace_id'] == row['workspace_id']
        assert row['marker'] in node_text(json.loads(stored['canonical_json']))
        assert stored['revision'] == verification.get('current_revision', 1)
        fixtures[ref]['revision_no'] = stored['revision']
        fixtures[ref]['article_version'] = stored['version']
        fixtures[ref]['canonical_sha256'] = stored['content_digest']
    assert len(distractors) == 50 and len(fixtures) == 40 and len(actual) == 140
    trees = {}
    for ref, row in registry.items():
        stored = actual[row['article_id']]
        assert stored['tenant_id'] == row['tenant_id'] and stored['workspace_id'] == row['workspace_id']
        assert stored['content_digest'] == hash_text(stored['canonical_json'])
        row.update(revision_no=stored['revision'], article_version=stored['version'],
                   document_schema=stored['document_schema'], canonical_sha256=stored['content_digest'])
        trees[ref] = json.loads(stored['canonical_json'])
    cases = [*qa_cases(facts, registry, trees), *edit_cases(facts, registry, trees), *fixture_cases(fixtures)]
    assert Counter(case['task'] for case in cases) == {'qa': 120, 'edit': 40, 'permission': 40}
    manifest.update(status='frozen', snapshot_date='2026-12-06', retrieval_pool_count=100,
                    distractors=distractors, standalone_permission_fixture_count=40,
                    smoke_queries=[{'ref': ref, 'keyword': term,
                                    'username': 'eval_author' + registry[ref]['author_ref'][1:].zfill(2)}
                                   for ref, term in [('ARTE-V1-001', '栖湾知识站'), ('ARTE-V1-046', '工坊双语术语表'),
                                                     ('ARTE-V1-037', '草纸')]])
    write(output / 'corpus-manifest.json', manifest)
    write(output / 'fixtures.json', {'version': 'v1.0.0', 'articles': fixtures,
                                     'aliases': {f'U{i}': f'eval_author{i:02d}' for i in range(1, 9)}})
    with (output / 'dataset.jsonl').open('w', encoding='utf-8') as handle:
        for case in cases:
            handle.write(json.dumps(case, ensure_ascii=False, separators=(',', ':')) + '\n')
    write(output / 'source-v1.json', {'articles': [actual[row['article_id']] for row in registry.values()]})
    print('100 corpus articles, 40 independent fixtures and 200 cases bound to local article revisions')


if __name__ == '__main__':
    cli = ArgumentParser(description=__doc__)
    for option in ('capture', 'supplemented', 'checks', 'output'):
        cli.add_argument(option, type=Path)
    cli.add_argument('--manifest', type=Path, default=TEST / 'corpus-manifest.json')
    opts = cli.parse_args()
    main(opts.capture, opts.supplemented, opts.checks, opts.output, opts.manifest)
