"""Plan a run from frozen artifacts without accessing ARTE or MySQL."""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import re

from validate import ROOT, load_frozen_manifest, load_json, load_jsonl, require, validate_inventory


PROFILES = ('core-v1', 'mixed-v1', 'bounded-v1', 'conflict-v1', 'edit-v1', 'permission-v1')
RETRIEVAL_PROFILES = ('core-v1', 'mixed-v1')
FILE_HASHES = {'source_manifest_sha256': 'corpus-manifest.json', 'dataset_sha256': 'dataset.jsonl',
               'fixture_file_sha256': 'fixtures.json'}
METRIC_VERSION = 'v1.1.0'


def hashes():
    return {key: sha256((ROOT / filename).read_bytes()).hexdigest() for key, filename in FILE_HASHES.items()}


def json_write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def applies(case, profile):
    if profile in RETRIEVAL_PROFILES:
        return case['task'] == 'qa' and case['expected']['disposition'] == 'answer'
    if profile in ('bounded-v1', 'conflict-v1'):
        dispositions = {'refuse', 'partial'} if profile == 'bounded-v1' else {'report_conflict'}
        return case['task'] == 'qa' and case['expected']['disposition'] in dispositions
    return case['task'] == ('edit' if profile == 'edit-v1' else 'permission')


def plan_for(profile):
    require(profile in PROFILES, f'Unknown profile: {profile}')
    manifest = load_frozen_manifest()
    inventory = validate_inventory(manifest)
    cases = {case['id']: case for case in load_jsonl(ROOT / 'dataset.jsonl') if applies(case, profile)}
    plan = {'profile': profile, 'dataset': manifest['version'], 'case_ids': list(cases)}
    if profile in RETRIEVAL_PROFILES:
        pool = manifest['articles'] if profile == 'core-v1' else list(inventory.values())
        included = {article['ref'] for article in pool}
        fixtures = load_json('fixtures.json')['articles']
        excluded = [article for ref, article in {**inventory, **fixtures}.items() if ref not in included]
        actors = sorted({case['input']['actor'] for case in cases.values()})
        # The frozen ACL grants corpus access to each author. Review both lists against the live clone.
        plan['allowed_article_ids'] = sorted(article['article_id'] for article in pool)
        plan['visible_article_ids_by_actor'] = {
            actor: sorted(article['article_id'] for article in pool if article['author_ref'] == actor)
            for actor in actors
        }
        plan['exclude_from_clone'] = [
            {key: article[key] for key in ('ref', 'article_id', 'author_ref', 'tenant_id', 'workspace_id', 'article_version')}
            for article in excluded
        ]
        require(all(inventory[ref]['article_id'] in plan['visible_article_ids_by_actor'][case['input']['actor']]
                    for case in cases.values() for ref in case['input']['source_refs']),
                'An answerable source falls outside its actor’s frozen scope')
    return plan, cases, inventory


def prepare(directory, profile, kind, *, runner=None, reviewers=(), application_commit=None):
    require(re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.-]*', directory.name), 'Use a path with a safe run name')
    plan, _, _ = plan_for(profile)
    directory.mkdir(parents=True, exist_ok=False, mode=0o700)
    run = load_json('run-template.json')
    run.update(dataset=plan['dataset'], run_id=directory.name, execution_kind=kind, corpus_profile=profile, **hashes())
    run.update(runner=runner, reviewers=list(reviewers), application_commit=application_commit)
    if profile not in RETRIEVAL_PROFILES:
        run['retrieval'] = None
    if profile == 'permission-v1':
        run['generation'] = None
    json_write(directory / 'run.json', run)
    json_write(directory / 'plan.json', plan)
    (directory / 'results.jsonl').touch(mode=0o600)
    return run, plan


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--profile', required=True, choices=PROFILES)
    parser.add_argument('--kind', default='real', choices=('real', 'simulated'))
    parser.add_argument('--runner')
    parser.add_argument('--reviewer', action='append', default=[])
    parser.add_argument('--application-commit')
    args = parser.parse_args()
    try:
        _, result = prepare(args.directory, args.profile, args.kind, runner=args.runner,
                            reviewers=args.reviewer, application_commit=args.application_commit)
    except (ValueError, OSError) as error:
        parser.exit(2, f'{error}\n')
    print(f'{args.profile}: {len(result["case_ids"])} cases in {args.directory}')
