import json
import os
from pathlib import Path

root=Path('materials/test')
local=root/'.local'
os.umask(0o077)

def read(path):
    return json.loads(path.read_text(encoding='utf-8'))

def write(path,data):
    path.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')

verified=read(local/'v1-article-import-verified.json')
db=read(local/'v1-article-db-verified.json')
fixtures=read(local/'v1-article-fixtures.json')
path=local/'corpus-manifest-preparing.json'
manifest=read(path)
articles=verified['articles']
accounts=verified['access']
assert len(articles)==50 and len(accounts)==8
assert manifest['status']=='preparing' and not manifest['distractors']
assert sorted(db['articles'])==[a['ref'] for a in articles]
for article in articles:
    ref=article['ref']
    db_row=db['articles'][ref]
    fields=('article_id','tenant_id','workspace_id','revision_no','article_version','document_schema','canonical_sha256')
    assert all(article[k]==db_row[k] for k in fields),ref
    assert db_row['visibility']==0
    article.update(visibility='EXPLICIT',acl_version=db_row['acl_version'])
    assert ref in accounts[article['author_ref']]['listed']
manifest.update(articles=articles,article_count=len(articles),retrieval_pool_count=len(articles))
write(path,manifest)
write(local/'article-access-rebuilt.json',{'articles':articles,'accounts':accounts,'verified_fixtures':fixtures})
print('Registered',len(articles),'articles in the private preparation manifest')
