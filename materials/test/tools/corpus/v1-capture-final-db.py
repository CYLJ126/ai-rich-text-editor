from pathlib import Path
from collections import Counter
from hashlib import sha256
import json, os
from urllib.parse import urlparse
import pymysql
from pymysql.cursors import DictCursor

os.umask(0o077)
root=Path('materials/test')
local=root/'.local'
config={}
for line in Path('backend/profile/app.properties').read_text().splitlines():
    if '=' in line and not line.lstrip().startswith(('#','!')):
        k,v=line.split('=',1)
        config[k.strip()]=v.strip()
url=urlparse(config['spring.r2dbc.url'].removeprefix('r2dbc:'))
assert url.hostname in ('127.0.0.1','localhost') and url.port==3306 and url.path=='/arte_test_set'
with pymysql.connect(host='127.0.0.1',port=3306,user=config['spring.r2dbc.username'],password=config['spring.r2dbc.password'],
    database='arte_test_set',read_timeout=25,connect_timeout=5,cursorclass=DictCursor) as conn, conn.cursor() as cur:
    cur.execute('START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY')
    cur.execute('SELECT DATABASE() AS active_database')
    assert cur.fetchone()['active_database']=='arte_test_set'
    cur.execute("""SELECT d.id,d.title,d.current_revision AS revision,d.version,d.tenant_id,d.workspace_id,
                          r.document_schema,r.content_digest,r.canonical_json,d.created_by, a.acl_version,a.payload AS acl
                   FROM arte_article_document d JOIN arte_article_revision r
                     ON r.article_id=d.id AND r.tenant_id=d.tenant_id AND r.workspace_id=d.workspace_id
                       AND r.revision_no=d.current_revision
                   JOIN arte_platform_resource_access a ON a.resource_id=d.id AND a.resource_type='article'
                       AND a.tenant_id=d.tenant_id AND a.workspace_id=d.workspace_id
                   WHERE d.state='ACTIVE' ORDER BY d.id""")
    articles=cur.fetchall()
    assert len(articles)==140 and len({row['id'] for row in articles})==140
    acl={r['id']:{'version':r.pop('acl_version'),'visibility':json.loads(r.pop('acl'))['visibility'],
                  'created_by':r.pop('created_by')} for r in articles}
    assert all(sha256(r['canonical_json'].encode()).hexdigest()==r['content_digest'] for r in articles)
    cur.execute("SELECT COUNT(*) AS n FROM arte_article_canvas_version")
    canvases=cur.fetchone()['n']
    manifest=json.loads((local/'corpus-manifest-preparing.json').read_text())
    core_ids={r['article_id'] for r in manifest['articles']}
    supplemental=json.loads((local/'v1-supplement'/'imported.json').read_text())
    desired={r['article_id'] for r in supplemental}
    assert core_ids.isdisjoint(desired) and core_ids|desired=={r['id'] for r in articles}
    cur.execute("""SELECT a.resource_id, g.payload FROM arte_platform_resource_grant g
                   JOIN arte_platform_resource_access a ON a.resource_key=g.resource_key
                   WHERE a.resource_type='article'""")
    grant_counts=Counter()
    for row in cur.fetchall():
        if row['resource_id'] in core_ids:
            grant=json.loads(row['payload'])
            if grant['state']==0:
                assert grant['target']['subjectId']==acl[row['resource_id']]['created_by']
                grant_counts[row['resource_id']]+=1
    assert len(grant_counts)==50
    cur.execute("SHOW TABLES LIKE 'arte_article%attachment%'")
    attachment_tables=[next(iter(row.values())) for row in cur.fetchall()]
    print('Active article counts:',len(core_ids),'core,',sum(x['ref'].startswith('D-') for x in supplemental),
          'distractors,',sum(bool(x.get('kind')) for x in supplemental),'ACL fixtures')
    print('Canvas versions:',canvases,'attachment tables:',attachment_tables)
(local/'v1-supplement'/'database-capture.json').write_text(json.dumps({'articles':articles},ensure_ascii=False,indent=2)+'\n')
