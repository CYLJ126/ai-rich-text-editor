"""Archive and restore the configuration and corpus of the two replay-only databases."""
import argparse
import gzip
from hashlib import file_digest
import json
import os
import re
from pathlib import Path
import secrets
import shutil
from subprocess import PIPE, Popen, check_output, run
from urllib.parse import urlsplit

TEST = Path(__file__).resolve().parents[2]
RUNTIME = TEST / '.local/r01/concise-prompt-formal'
GROUPS = {'core': (12751, 50), 'mixed': (12752, 100)}
DOCKER = ['docker', 'exec', '-i', 'mysql', 'sh', '-c']
MYSQL = DOCKER + ['export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec mysql --protocol=socket -uroot --batch --skip-column-names "$@"', 'mysql']
DUMP = DOCKER + ['export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec mysqldump --protocol=socket -uroot --single-transaction --skip-lock-tables --no-tablespaces --set-gtid-purged=OFF --hex-blob --skip-triggers "$@"', 'mysqldump']

TRANSIENT = set(('arte_ai_acceptance arte_ai_account arte_ai_budget_definition arte_ai_attempt '
    'arte_ai_action_preparation arte_ai_action_command arte_ai_assistant_trial arte_ai_automation_run '
    'arte_ai_chat_command arte_ai_chat_confirmation arte_ai_chat_confirmation_scope '
    'arte_ai_context_snapshot arte_ai_conversation arte_ai_conversation_creation arte_ai_conversation_message_fact '
    'arte_ai_conversation_metadata arte_ai_conversation_metadata_command arte_ai_dispatch_cursor '
    'arte_ai_dispatch_permit arte_ai_dispatch_pool arte_ai_dispatch_rate arte_ai_event arte_ai_image '
    'arte_ai_image_link arte_ai_invocation arte_ai_lock arte_ai_media_remote_task arte_ai_operation arte_ai_outbox '
    'arte_ai_provider_continuation arte_ai_queue_capacity arte_ai_reservation arte_ai_result '
    'arte_ai_scheduling_permit arte_ai_search_work arte_ai_settlement arte_ai_thinking_snapshot '
    'arte_ai_turn arte_ai_tool_active_binding arte_ai_tool_approval arte_ai_tool_bill '
    'arte_ai_tool_chat_budget arte_ai_tool_chat_budget_allocation arte_ai_tool_chat_link arte_ai_tool_chat_run '
    'arte_ai_tool_chat_run_command arte_ai_tool_chat_run_event arte_ai_tool_chat_run_step arte_ai_tool_chat_run_work '
    'arte_ai_tool_execution_snapshot arte_ai_tool_outcome_scan arte_ai_tool_price_guard '
    'arte_article_ai_conversation arte_article_ai_operation arte_article_ai_preparation '
    'arte_article_chat_proposal arte_article_attachment_storage_lease arte_article_semantic_work '
    'arte_article_search_work arte_platform_outbox').split())

def query(sql, db=None):
    return check_output(MYSQL + ([db] if db else []), input=sql, text=True).strip()


def settings(file):
    return dict(line.split('=', 1) for line in file.read_text().splitlines()
                if '=' in line and not line.lstrip().startswith(('#', '!')))


def checksum(file):
    with file.open('rb') as handle:
        return file_digest(handle, 'sha256').hexdigest()


def schema_for(group):
    return 'arte_eval_r01_' + group + '_prompt'


def counts(db):
    sql = "SELECT COUNT(*) FROM arte_article_document WHERE state='ACTIVE'"
    return int(query(sql, db))


def export(archive):
    manifest = json.loads((RUNTIME/'instances.json').read_text())
    for group, (port, expected) in GROUPS.items():
        db = schema_for(group)
        assert manifest[group]['database'] == db and manifest[group]['port'] == port
        assert manifest[group]['pid'] is None, 'Stop both evaluation backends before archiving'
        assert counts(db) == expected
    archive.mkdir(mode=0o700, parents=True, exist_ok=False)
    proof = {}
    for group in GROUPS:
        db = schema_for(group)
        tables = set(query("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'", db).splitlines())
        assert {'arte_ai_invocation','arte_ai_model_publication','arte_ai_model_credential'} <= tables
        # Preserve schema, excluding execution history and sessions from the data copy.
        transient = TRANSIENT | {table for table in tables if 'session' in table or table.endswith('_token')}
        file = archive / (group + '.sql.gz')
        with file.open('xb') as data, gzip.GzipFile(fileobj=data, mode='wb', mtime=0) as stream:
            commands = (['--no-data'], ['--no-create-info'] + ['--ignore-table=' + db + '.' + t for t in sorted(tables & transient)])
            for options in commands:
                with Popen(DUMP + options + [db], stdout=PIPE) as dump:
                    shutil.copyfileobj(dump.stdout, stream)
                    assert dump.wait() == 0
        proof[group] = {'name': file.name, 'sha256': checksum(file), 'database': db, 'active_articles': counts(db)}
        print(group, proof[group]['active_articles'], proof[group]['sha256'])
    (archive/'manifest.json').write_text(json.dumps(proof,indent=2)+'\n')


def restore(archive, config_file):
    proof = json.loads((archive/'manifest.json').read_text())
    assert set(proof) == set(GROUPS)
    assert not (RUNTIME/'instances.json').exists(), 'Refusing to replace an existing runtime journal'
    original = settings(config_file)
    source = urlsplit(original['spring.r2dbc.url'].removeprefix('r2dbc:'))
    assert source.scheme == 'mysql' and source.hostname in ('127.0.0.1','localhost') and source.port == 3306
    assert original.get('arte.ai-model-management.encryption-keys.primary'), 'Supply the archived secret key in your private properties'
    for group, (_, expected) in GROUPS.items():
        db = schema_for(group)
        evidence = proof[group]
        assert evidence['database'] == db and evidence['active_articles'] == expected
        assert evidence['name'] == group + '.sql.gz' and checksum(archive/evidence['name']) == evidence['sha256']
        assert not query(f"SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME='{db}'")
        assert not (RUNTIME/group).exists(), 'Refusing to replace an existing runtime directory'
    RUNTIME.mkdir(mode=0o700, parents=True, exist_ok=True)
    journal = {}
    stamp = secrets.token_hex(4)
    for group, (port, expected) in GROUPS.items():
        db = schema_for(group)
        user = 'ev_replay_' + group + '_' + stamp
        secret = secrets.token_hex(24)
        query(f"CREATE DATABASE `{db}` COLLATE utf8mb4_0900_ai_ci; CREATE USER '{user}'@'%' IDENTIFIED BY '{secret}'; "
              f"GRANT ALL PRIVILEGES ON `{db}`.* TO '{user}'@'%';")
        with Popen(MYSQL + [db], stdin=PIPE) as target, gzip.open(archive/proof[group]['name'], 'rb') as stream:
            shutil.copyfileobj(stream, target.stdin)
            target.stdin.close()
            assert target.wait() == 0
        assert counts(db) == expected and query('SELECT COUNT(*) FROM arte_ai_invocation',db) == '0'
        folder = RUNTIME/group
        folder.mkdir(mode=0o700)
        namespace = 'eval-r01-replay-' + stamp + '-' + group
        url = 'r2dbc:' + source._replace(path='/' + db).geturl()
        config = {k: v for k,v in original.items() if 'qiniu' not in k.lower()}
        config.update({'server.address':'127.0.0.1','server.port':str(port),'spring.webflux.base-path':'/arte',
            'spring.r2dbc.url':url,'spring.r2dbc.username':user,'spring.r2dbc.password':secret,
            'ARTE_DB_R2DBC_URL':url,'ARTE_DB_USERNAME':user,'ARTE_DB_PASSWORD':secret,
            'jwt.online-key':namespace+':online:','arte.platform.redis.key-prefix':namespace+':',
            'arte.article.search.elasticsearch.namespace':namespace,'arte.article.attachments.storage':'local',
            'arte.platform.outbox.enabled':'false','arte.ai.automation.enabled':'false',
            'arte.ai.automation.agent-enabled':'false','arte.article.mcp.enabled':'false'})
        (folder/'application.properties').write_text(''.join(k+'='+v+'\n' for k,v in config.items()))
        journal[group] = {'port':port, 'database':db, 'db_user':user, 'es_namespace':namespace, 'pid':None}
        (RUNTIME/'instances.json').write_text(json.dumps(journal,indent=2)+'\n')
        print(group, db, expected)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('mode', choices=('export','restore'))
    cli.add_argument('archive', type=Path)
    cli.add_argument('--private-properties', type=Path)
    cli.add_argument('--container', default='mysql', help='local MySQL Docker container')
    args = cli.parse_args()
    if args.archive.resolve().is_relative_to(TEST) and not args.archive.resolve().is_relative_to(TEST/'.local'):
        cli.error('Use an external private directory or materials/test/.local')
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.-]*', args.container):
        cli.error('Invalid local Docker container name')
    MYSQL[3] = DUMP[3] = args.container
    os.umask(0o077)
    if args.mode == 'export':
        export(args.archive)
    else:
        if not args.private_properties:
            cli.error('restore requires --private-properties')
        restore(args.archive, args.private_properties)


if __name__ == '__main__':
    main()
