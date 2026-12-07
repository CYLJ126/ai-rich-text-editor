from datetime import datetime, timezone
import argparse, gzip, hashlib, json, os, re, shutil, subprocess
from pathlib import Path
from urllib.parse import urlparse
import pymysql
from pymysql.cursors import DictCursor

parser=argparse.ArgumentParser()
parser.add_argument('stage',choices=['preparation','frozen-baseline'])
parser.add_argument('--materials', type=Path, default=Path('materials/test'), help='directory containing the four matching materials files')
args=parser.parse_args()
os.umask(0o077)
root=Path('materials/test')
archive=root/'.local'/'backups'
archive.mkdir(mode=0o700,exist_ok=True)
settings={}
for line in Path('backend/profile/app.properties').read_text().splitlines():
    if '=' in line and not line.lstrip().startswith(('#','!')):
        k,v=line.split('=',1)
        settings[k.strip()]=v.strip()
url=urlparse(settings['spring.r2dbc.url'].removeprefix('r2dbc:'))
assert url.hostname in ('127.0.0.1','localhost') and url.port==3306 and url.path=='/arte_test_set'
user,password=(settings['spring.r2dbc.'+key] for key in ('username','password'))
name='arte_test_set'
stamp=datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
target=archive/f'{name}-v1-{args.stage}-{stamp}.sql.gz'
temporary=target.with_suffix('.partial')
meta=target.with_suffix('.json')
with pymysql.connect(host='127.0.0.1',port=3306,user=user,password=password,database=name,
                     connect_timeout=4,read_timeout=20,cursorclass=DictCursor) as conn, conn.cursor() as cur:
    cur.execute('START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY')
    cur.execute('SELECT DATABASE() AS schema_name, VERSION() AS mysql_version, @@server_uuid AS server_uuid')
    db=cur.fetchone()
    assert db['schema_name']==name
    cur.execute('SELECT STATE, COUNT(*) AS amount FROM arte_article_document GROUP BY STATE')
    db['articles']={row['STATE']:row['amount'] for row in cur.fetchall()}
    assert db['articles'].get('ACTIVE',0)>=(50 if args.stage=='preparation' else 100)
    cur.execute("SELECT COUNT(*) AS n FROM information_schema.tables WHERE table_schema=%s AND table_type='BASE TABLE'",(name,))
    db['table_count']=cur.fetchone()['n']
try:
    environment={**os.environ,'MYSQL_PWD':password}
    base=['docker','exec','--env','MYSQL_PWD','mysql']
    query=subprocess.run(base+['mysql','--protocol=TCP','--host=127.0.0.1','--user='+user,'--batch','--skip-column-names',name,
                               '-e','SELECT @@server_uuid'],env=environment,check=True,capture_output=True,text=True)
    assert query.stdout.strip()==db['server_uuid']
    dump=base+['mysqldump','--protocol=TCP','--host=127.0.0.1','--user='+user,'--single-transaction','--quick',
               '--skip-lock-tables','--no-tablespaces','--set-gtid-purged=OFF','--hex-blob','--default-character-set=utf8mb4',name]
    with open(archive/'dump-last-stderr.log','wb+') as err:
        with subprocess.Popen(dump,env=environment,stdout=subprocess.PIPE,stderr=err) as proc:
            with temporary.open('xb') as sink, gzip.GzipFile(fileobj=sink,mode='wb',mtime=0) as data:
                shutil.copyfileobj(proc.stdout,data,1024*1024)
            assert proc.wait()==0,'mysqldump failed; see restricted dump-last-stderr.log'
    tables=set()
    final_line=b''
    with gzip.open(temporary,'rb') as data:
        for line in data:
            hit=re.match(br'CREATE TABLE `([^\x60]+)`',line)
            if hit: tables.add(hit[1].decode())
            if line.startswith(b'-- Dump completed on'): final_line=line
    assert len(tables)==db['table_count'] and final_line
    assert 'arte_article_document' in tables and 'arte_platform_resource_access' in tables
    with temporary.open('rb') as data:
        checksum=hashlib.file_digest(data,'sha256').hexdigest()
    temporary.rename(target)
    include=['corpus-manifest.json','dataset.jsonl','fixtures.json','article-access-v1.json']
    metadata={'stage':args.stage,'captured_at_utc':stamp,'database':db,'file':target.name,'bytes':target.stat().st_size,
              'sha256':checksum,'repo_head':subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),
              'materials_sha256':{name:hashlib.sha256((args.materials/name).read_bytes()).hexdigest() for name in include},
              'verification':'mysqldump completed; gzip read through; table count matched MySQL metadata'}
    meta.write_text(json.dumps(metadata,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    print(target, target.stat().st_size, 'bytes, SHA-256',checksum)
    print('Schema tables:',len(tables),'active documents:',db['articles'].get('ACTIVE',0))
finally:
    temporary.unlink(missing_ok=True)
