from datetime import datetime, timezone
import argparse, gzip, hashlib, json, os, secrets, shutil, subprocess, time, zipfile
from pathlib import Path

parser=argparse.ArgumentParser()
parser.add_argument('dumps',nargs='+',type=Path)
parser.add_argument('--image', default='mysql:8.0.46', help='local image tag or digest; no pull is performed')
parser.add_argument('--write-readback', action='store_true', help='update the archive metadata explicitly')
args=parser.parse_args()
os.umask(0o077)
name='arte-v1-dump-check-'+secrets.token_hex(4)
password=secrets.token_urlsafe(27)
env={**os.environ,'MYSQL_ROOT_PASSWORD':password,'MYSQL_PWD':password}
image=subprocess.check_output(['docker','image','inspect','--format','{{.Id}}',args.image],text=True).strip()
assert image.startswith('sha256:')
started=False

def mysql(*arguments, **kwargs):
    return subprocess.run(['docker','exec','-i','--env','MYSQL_PWD',name,'mysql','--protocol=SOCKET','--user=root',
                           '--batch','--skip-column-names',*arguments],env=env,**kwargs)

try:
    subprocess.run(['docker','run','--pull','never','--rm','-d','--name',name,'--network','none',
                    '--tmpfs','/var/lib/mysql:rw,size=768m','--env','MYSQL_ROOT_PASSWORD','--env','MYSQL_INITDB_SKIP_TZINFO=1',
                    image,'--performance-schema=OFF','--innodb-buffer-pool-size=64M'],
                    env=env,check=True,stdout=subprocess.DEVNULL)
    started=True
    until=time.monotonic()+90
    while time.monotonic()<until:
        ready=mysql('-e','SELECT @@skip_networking',capture_output=True,text=True)
        if ready.returncode==0 and ready.stdout.strip()=='0':
            break
        time.sleep(1)
    else:
        raise RuntimeError('Isolated MySQL did not finish startup')
    for index,dump in enumerate(args.dumps,1):
        meta_path=dump.with_suffix('.json')
        meta=json.loads(meta_path.read_text())
        with dump.open('rb') as handle:
            assert hashlib.file_digest(handle,'sha256').hexdigest()==meta['sha256']
        schema=f'arte_restore_{index}'
        mysql('-e',f'CREATE DATABASE {schema} COLLATE utf8mb4_0900_ai_ci',check=True)
        cmd=['docker','exec','-i','--env','MYSQL_PWD',name,'mysql','--protocol=SOCKET','--user=root',
             '--default-character-set=utf8mb4',schema]
        with subprocess.Popen(cmd,env=env,stdin=subprocess.PIPE) as restore:
            with gzip.open(dump,'rb') as stream:
                shutil.copyfileobj(stream,restore.stdin,1024*1024)
            restore.stdin.close()
            assert restore.wait()==0
        query="""SELECT
          (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_type='BASE TABLE'),
          (SELECT COUNT(*) FROM arte_article_document WHERE state='ACTIVE'),
          (SELECT COUNT(*) FROM arte_platform_resource_access WHERE resource_type='article'),
          (SELECT COUNT(*) FROM arte_article_attachment WHERE state='READY' AND payload IS NOT NULL),
          (SELECT COUNT(*) FROM arte_article_canvas_version),
          (SELECT COUNT(*) FROM arte_article_delivery),
          (SELECT COUNT(*) FROM arte_article_attachment WHERE state='READY')
        """
        if meta['stage']=='frozen-baseline':
            companion=dump.parent/meta['media_archive']['file']
            with companion.open('rb') as handle:
                assert hashlib.file_digest(handle,'sha256').hexdigest()==meta['media_archive']['sha256']
            with zipfile.ZipFile(companion) as media:
                assert media.testzip() is None
                media_manifest=json.loads(media.read('manifest.json'))['media']
                assert len(media_manifest)==meta['media_archive']['attachments']==4
                for item in media_manifest:
                    payload=media.read(item['filename'])
                    assert len(payload)==item['byte_size'] and hashlib.sha256(payload).hexdigest()==item['sha256']
                mysql(schema,input=media.read('restore-inline.sql'),check=True)
        stats=list(map(int,mysql(schema,'-e',query,capture_output=True,text=True,check=True).stdout.split()))
        fields=['table_count','active_articles','article_acl_roots','inline_media_payloads','canvas_versions','delivery_records','ready_attachments']
        restored=dict(zip(fields,stats))
        assert restored['table_count']==meta['database']['table_count']
        assert restored['active_articles']==meta['database']['articles']['ACTIVE']==restored['article_acl_roots']
        if meta['stage']=='preparation':
            assert restored['active_articles']==50 and restored['ready_attachments']==0 and restored['canvas_versions']==3
        else:
            assert restored['active_articles']==140 and restored['canvas_versions']==3 and restored['delivery_records']==8
            assert restored['inline_media_payloads']==restored['ready_attachments']==4
            media_query="SELECT digest,LOWER(SHA2(payload,256)) FROM arte_article_attachment WHERE state='READY'"
            for row in mysql(schema,'-e',media_query,capture_output=True,text=True,check=True).stdout.splitlines():
                saved,actual=row.split()
                assert saved==actual
        meta['restore_check']={'checked_at_utc':datetime.now(timezone.utc).isoformat(),
                               'environment':'disposable isolated MySQL container using the source image','records':restored}
        if args.write_readback:
            meta_path.write_text(json.dumps(meta,ensure_ascii=False,indent=2)+'\n')
        print(meta['stage'],restored)
finally:
    if started:
        subprocess.run(['docker','stop','--time','4',name],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,check=False)
