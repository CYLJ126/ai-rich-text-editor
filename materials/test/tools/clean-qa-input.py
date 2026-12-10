"""Read the candidate inventory and invocation inputs from the local evaluation database."""
import argparse
from getpass import getpass
import json
import os
import sys
from uuid import UUID


def emit(value):
    print(json.dumps(value, ensure_ascii=False), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('database')
    parser.add_argument('user')
    parser.add_argument('port', type=int)
    args = parser.parse_args()
    try:
        from pymysql import MySQLError, connect
    except ImportError:
        sys.exit('请先激活已安装 PyMySQL 的评测虚拟环境')
    try:
        tty = os.open('/dev/tty', os.O_RDWR)
        os.close(tty)
    except OSError:
        sys.exit('请在交互终端中运行，以便输入评测库密码')
    password = getpass(f'MySQL password for {args.user} ({args.database}): ')
    try:
        with connect(host='127.0.0.1', port=args.port, user=args.user, password=password,
                     database=args.database, charset='utf8mb4', connect_timeout=8, read_timeout=30,
                     autocommit=True) as connection, connection.cursor() as cursor:
            del password
            cursor.execute('SET SESSION TRANSACTION READ ONLY')
            cursor.execute('SELECT DATABASE()')
            database = cursor.fetchone()[0]
            cursor.execute("SELECT id FROM arte_article_document WHERE state = 'ACTIVE' ORDER BY id")
            emit({'database': database, 'activeArticleIds': [row[0] for row in cursor.fetchall()]})
            for line in sys.stdin:
                invocation_id = str(UUID(json.loads(line)['invocationId']))
                cursor.execute('''
                    SELECT JSON_EXTRACT(workspace_snapshot, '$.body.request.input')
                    FROM arte_ai_invocation
                    WHERE JSON_UNQUOTE(JSON_EXTRACT(workspace_snapshot, '$.body.request.context.executionId')) = %s
                ''', (invocation_id,))
                rows = cursor.fetchall()
                if len(rows) != 1 or rows[0][0] is None:
                    emit({'invocationId': invocation_id, 'error': '调用输入不存在或有重复记录'})
                else:
                    emit({'invocationId': invocation_id, 'input': json.loads(rows[0][0])})
    except MySQLError as error:
        sys.exit(f'评测库只读查询失败（MySQL {error.args[0]}）')


if __name__ == '__main__':
    main()
