from collections import Counter
from hashlib import sha256
import json
from pathlib import Path
from urllib.parse import urlparse
import pymysql
from pymysql.cursors import DictCursor

base=Path('materials/test')
local=base/'.local'
source=json.loads((base/'content/v1/source-manifest.json').read_text())
scope_manifest=json.loads((local/'corpus-manifest-preparing.json').read_text())
spaces={item['ref']:item for item in scope_manifest['workspaces']}
authors=json.loads((local/'v1-provision-scope.json').read_text())['users']
journal=json.loads((local/'v1-article-import-journal.json').read_text())['groups']
expected={}
for item in source['articles']:
    group=journal[item['author_ref']+'-'+item['suggested_workspace']]
    name=item['title'].replace('/','／').replace(':','：')+'.md'
    key=next(x['articleId'] for x in group['articles'] if x['path']==name)
    expected[key]=item

cfg={}
for line in Path('backend/profile/app.properties').read_text().splitlines():
    if '=' in line and not line.lstrip().startswith(('#','!')):
        k,v=line.split('=',1)
        cfg[k.strip()]=v.strip()
url=urlparse(cfg['spring.r2dbc.url'].removeprefix('r2dbc:'))
assert url.hostname in ('127.0.0.1','localhost') and url.port==3306 and url.path=='/arte_test_set'
result={}
with pymysql.connect(host='127.0.0.1',port=3306,user=cfg['spring.r2dbc.username'],password=cfg['spring.r2dbc.password'],
                     database='arte_test_set',connect_timeout=4,read_timeout=10,cursorclass=DictCursor) as conn, conn.cursor() as cur:
    cur.execute('START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY')
    cur.execute('SELECT DATABASE() AS current_db')
    assert cur.fetchone()['current_db']=='arte_test_set'
    cur.execute('''SELECT d.id, d.tenant_id, d.workspace_id, d.state, d.current_revision, d.version, d.created_by, d.access_restriction_mode,
                          r.document_schema, r.canonical_json, r.content_digest, a.payload AS acl, a.acl_version
                   FROM arte_article_document d
                   JOIN arte_article_revision r ON r.tenant_id=d.tenant_id AND r.workspace_id=d.workspace_id
                      AND r.article_id=d.id AND r.revision_no=d.current_revision
                   JOIN arte_platform_resource_access a ON a.tenant_id=d.tenant_id AND a.workspace_id=d.workspace_id
                      AND a.resource_type='article' AND a.resource_id=d.id''')
    actual=[row for row in cur.fetchall() if row['id'] in expected]
    assert len(actual)==len(expected)==50 and set(expected)=={row['id'] for row in actual}
    for row in actual:
        item=expected[row['id']]
        planned=spaces[item['suggested_workspace']]
        assert row['tenant_id']==planned['tenant_id'] and row['workspace_id']==planned['workspace_id'], item['ref']
        assert row['state']=='ACTIVE' and row['created_by']==authors[item['author_ref']]['subject'], item['ref']
        acl=json.loads(row['acl'])
        nodes=Counter()
        marks=Counter()
        def visit(node):
            nodes[node['type']]+=1
            for mark in node.get('marks',[]): marks[mark['type']]+=1
            for child in node.get('content',[]): visit(child)
        canonical=row['canonical_json']
        visit(json.loads(canonical))
        verify=row['content_digest']
        assert verify==sha256(canonical.encode()).hexdigest(), item['ref']
        result[item['ref']]={'article_id':row['id'],'tenant_id':row['tenant_id'],'workspace_id':row['workspace_id'],
                             'revision_no':row['current_revision'],'article_version':row['version'],
                             'document_schema':row['document_schema'],'canonical_sha256':verify,
                             'visibility':acl['visibility'],'acl_version':row['acl_version'],
                             'restriction_mode':row['access_restriction_mode'],
                             'nodes':dict(nodes),'marks':dict(marks)}
    cur.execute('''SELECT a.resource_id, g.payload
                   FROM arte_platform_resource_access a JOIN arte_platform_resource_grant g ON g.resource_key=a.resource_key
                   WHERE a.resource_type='article' ''')
    active_grants=Counter()
    for row in cur.fetchall():
        item=expected.get(row['resource_id'])
        if item is None:
            continue
        grant=json.loads(row['payload'])
        if grant['state'] in ('ACTIVE', 0):
            assert grant['target']['subjectId']==authors[item['author_ref']]['subject'],item['ref']
            active_grants[item['ref']]+=1
    assert len(active_grants)==50
    for item in result: result[item]['active_subject_grants']=active_grants[item]
    scope=spaces['A3']
    cur.execute('''SELECT t.rules tenant_rules,w.rules workspace_rules
                   FROM arte_platform_tenant_policy t
                   JOIN arte_platform_workspace_policy w ON w.tenant_id=t.tenant_id
                   WHERE t.tenant_id=%s AND w.workspace_id=%s''',(scope['tenant_id'],scope['workspace_id']))
    rules=cur.fetchone()
    creation={k:json.loads(v)['allowedCreationTypes'] for k,v in rules.items()}
    print('A3 allowed creation types:',creation)
    print('MySQL verified 50 active rows in',len({e['workspace_id'] for e in result.values()}),'spaces and',
          len({e['tenant_id'] for e in result.values()}),'tenants; author, scope, current revision, digest and ACL match.')
    print('Article visibility:', dict(Counter(a['visibility'] for a in result.values())),
          'active author grants:',sum(active_grants.values()))
    (local/'v1-article-db-verified.json').write_text(json.dumps({'articles':result,'a3_creation_types':creation},ensure_ascii=False,indent=2)+'\n')
