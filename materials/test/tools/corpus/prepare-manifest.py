"""Bind new test account and workspace IDs without modifying the frozen baseline."""
import json
from pathlib import Path
import os

TEST = Path(__file__).resolve().parents[2]
LOCAL = TEST / '.local'


def main():
    provisioned = json.loads((LOCAL / 'v1-provision-scope.json').read_text())
    baseline = json.loads((TEST / 'corpus-manifest.json').read_text())
    assert set(provisioned['users']) == {f'U{i}' for i in range(1, 9)}
    assert set(provisioned['spaces']) == {'A1', 'A2', 'A3', 'B1', 'B2'}
    for workspace in baseline['workspaces']:
        ref = workspace['ref']
        identity = provisioned['users']['U' + ref[1:]]['home'] if ref.startswith('P') else provisioned['spaces'][ref]['scope']
        workspace.update(tenant_id=identity['tenantId'], workspace_id=identity['workspaceId'])
    assert len({x['workspace_id'] for x in baseline['workspaces']}) == 13
    baseline.update(status='preparing', snapshot_date=None, articles=[], distractors=[],
                    article_count=0, retrieval_pool_count=0, smoke_queries=[], standalone_permission_fixture_count=0)
    os.umask(0o077)
    target = LOCAL / 'corpus-manifest-preparing.json'
    with target.open('x', encoding='utf-8') as handle:
        json.dump(baseline, handle, ensure_ascii=False, indent=2)
        handle.write('\n')
    print(target)


if __name__ == '__main__':
    main()
