"""Prepare per-case review records and apply completed judgments to an evaluation run."""
import argparse
from datetime import datetime, timezone
from hashlib import sha256
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

from run_validation import check_result, evidence, load_run, read_json
from validate import require


REVIEW_FILE = 'answer-reviews.json'
WORKBOOK_FILE = Path('outputs/answer-review/answer-reviews.xlsx')
WORKSPACE_RUNTIME = Path.home() / '.cache/codex-runtimes/codex-primary-runtime/dependencies'
CLAIM_VERDICTS = {'correct', 'incorrect', 'unsupported'}
TABLE_VERDICTS = {'正确': 'correct', '错误': 'incorrect', '无依据': 'unsupported'}
TABLE_STATUS = {'pending': '待评审', 'reviewed': '已评审'}


def write_atomic(file, content):
    with tempfile.NamedTemporaryFile(dir=file.parent, prefix=f'.{file.name}.', delete=False) as temporary:
        path = Path(temporary.name)
        try:
            temporary.write(content)
            temporary.close()
            path.replace(file)
        finally:
            path.unlink(missing_ok=True)


def sources_for_review(directory, row, articles):
    case_id = row['case_id']
    context = row['input_context']
    require(context['status'] == 'captured', f'{case_id}: 实际模型输入尚未取证')
    snapshot = read_json(evidence(directory, context, 'capture_ref'))
    require(snapshot['invocationId'] == row['invocation']['id'], f'{case_id}: 入模证据属于另一调用')
    model_input = snapshot['input']
    parts = []
    for message in model_input['messages']:
        for part in message['content']:
            if part['type'] != 'text':
                continue
            try:
                value = json.loads(part['text'])
            except json.JSONDecodeError:
                continue
            if isinstance(value, dict) and isinstance(value.get('citationId'), str):
                parts.append(value)

    sources = model_input.get('sources') or []
    require([part['citationId'] for part in parts] == [source['citationId'] for source in sources],
            f'{case_id}: 入模片段编号与来源清单不一致')
    entries = []
    for part, source in zip(parts, sources):
        resource = source['resource']
        article = articles[resource['resourceId']]
        require(str(article['revision_no']) == resource['version'], f'{case_id}: 入模来源修订与冻结记录不一致')
        text = part['text']
        require(sha256(text.encode('utf-8')).hexdigest() == source['excerptDigest'], f'{case_id}: 入模摘录摘要不一致')
        entries.append({
            'citation_id': source['citationId'], 'article_ref': article['ref'], 'title': article['title'],
            'revision_no': article['revision_no'], 'range_ref': resource['rangeRef'],
            'text': text, 'excerpt_sha256': source['excerptDigest'],
        })
    require([{'article_ref': item['article_ref'], 'revision_no': item['revision_no']} for item in entries] == context['sources'],
            f'{case_id}: 入模来源顺序与主结果不一致')
    return {'capture_ref': context['capture_ref'], 'sources': entries}


def review_materials(directory, row, sample, articles):
    require(row['invocation']['state'] == 'SUCCEEDED', f"{row['case_id']}: 只有成功生成可以进入评审")
    answer = row['answer']
    expected = sample['expected']
    return {
        'question': sample['input']['question'],
        'reference_answer': expected['reference_answer'],
        'required_points': expected['required_points'],
        'frozen_evidence': sample['evidence'],
        'answer_text': evidence(directory, answer, 'raw_ref').read_text(encoding='utf-8'),
        'input_evidence': sources_for_review(directory, row, articles),
    }


def initial_judgment(answer, count):
    if answer.get('review_status') == 'reviewed':
        return {key: answer.get(key) for key in ('review_status', 'reviewer', 'claims', 'covered_points', 'false_refusal')}
    return {'review_status': 'pending', 'reviewer': None, 'claims': None, 'covered_points': [None] * count, 'false_refusal': None}


def read_reviews(file, run):
    if not file.exists():
        return {}
    document = read_json(file)
    require(document['run_id'] == run['run_id'] and document['dataset_sha256'] == run['dataset_sha256'],
            '评审文件与当前轮次的冻结数据不一致')
    records = {}
    for record in document['records']:
        case_id = record['case_id']
        require(case_id not in records, f'{case_id}: 有重复评审记录')
        records[case_id] = record
    return records


def reviewed_fields(judgment, count, case_id):
    status = judgment['review_status']
    require(status in ('pending', 'reviewed'), f'{case_id}: review_status 须为 pending 或 reviewed')
    if status == 'pending':
        return None
    reviewer = judgment['reviewer']
    claims = judgment['claims']
    points = judgment['covered_points']
    refusal = judgment['false_refusal']
    require(isinstance(reviewer, str) and reviewer.strip(), f'{case_id}: 已评审的题须填写评审人')
    require(isinstance(claims, list) and all(isinstance(claim, dict) and isinstance(claim.get('text'), str)
            and claim['text'].strip() and claim.get('verdict') in CLAIM_VERDICTS for claim in claims),
            f'{case_id}: claims 须包含非空事实主张和有效判定，无事实主张时填写 []')
    require(isinstance(points, list) and len(points) == count and all(type(point) is bool for point in points),
            f'{case_id}: covered_points 须按冻结顺序填写 {count} 个布尔值')
    require(type(refusal) is bool, f'{case_id}: false_refusal 须为布尔值')
    return {key: judgment[key] for key in ('review_status', 'reviewer', 'claims', 'covered_points', 'false_refusal')}


def table_headers(max_points):
    return ['case_id', '账号', '题目', '冻结要点', '模型回答', '评审人', '评审状态', '误拒',
            *[f'要点{i}' for i in range(1, max_points + 1)], '事实主张（每行一个）', '调用 ID']


def table_flag(value):
    return None if value is None else '是' if value else '否'


def workbook_payload(records, headers, max_points):
    reviews = [headers]
    evidence_rows = [['case_id', '入模顺序', '文章编号', '来源标题', '修订', '入模片段正文', '引用 ID', '片段范围']]
    display_verdict = {value: label for label, value in TABLE_VERDICTS.items()}
    for case_id, record in records.items():
        material = record['materials']
        judgment = record['judgment']
        points = material['required_points']
        marks = [table_flag(mark) for mark in judgment['covered_points']]
        claims = judgment['claims']
        claim_text = None if claims is None else '\n'.join(
            f"{display_verdict[claim['verdict']]}|{claim['text']}" for claim in claims
        ) or '无'
        reviews.append([
            case_id, record['actor'], material['question'],
            '\n'.join(f'{i}. {point}' for i, point in enumerate(points, 1)), material['answer_text'],
            judgment['reviewer'], TABLE_STATUS[judgment['review_status']], table_flag(judgment['false_refusal']),
            *marks, *[None] * (max_points - len(marks)), claim_text, record['invocation_id'],
        ])
        for order, entry in enumerate(material['input_evidence']['sources'], 1):
            evidence_rows.append([case_id, order, entry['article_ref'], entry['title'], entry['revision_no'],
                                  entry['text'], entry['citation_id'], entry['range_ref']])
    return {'reviews': reviews, 'evidence': evidence_rows, 'maxPoints': max_points}


def parse_flag(value, case_id, label):
    require(value in ('是', '否'), f'{case_id}: {label} 须填写「是」或「否」')
    return value == '是'


def parse_claims(value, case_id):
    text = str(value or '').strip()
    if text == '无':
        return []
    require(text, f'{case_id}: 请填写事实主张，每行格式为「正确|主张」，无可核查主张填「无」')
    claims = []
    for line in text.splitlines():
        if not line.strip():
            continue
        verdict, separator, claim = line.partition('|')
        require(separator and verdict.strip() in TABLE_VERDICTS and claim.strip(),
                f'{case_id}: 事实主张须按「正确|主张」「错误|主张」或「无依据|主张」逐行填写')
        claims.append({'text': claim.strip(), 'verdict': TABLE_VERDICTS[verdict.strip()]})
    return claims


def import_judgments(rows, headers, records):
    require(rows and rows[0] == headers, '逐题评审表的表头有变化，请使用原导出的表格')
    seen = set()
    updates = {}
    for row in rows[1:]:
        if all(value is None or value == '' for value in row):
            continue
        require(len(row) == len(headers), '评审表列数有变化')
        case_id, *_ = row
        require(case_id in records and case_id not in seen, f'{case_id}: 用例重复或不属于本轮评审')
        seen.add(case_id)
        record = records[case_id]
        require(row[-1] == record['invocation_id'], f'{case_id}: 调用 ID 与本轮评审记录不匹配')
        state = row[6]
        if state in (None, '', '待评审'):
            continue
        require(state == '已评审', f'{case_id}: 评审状态须填写「待评审」或「已评审」')
        count = len(record['materials']['required_points'])
        marks = row[8:-2]
        require(all(value is None or value == '' for value in marks[count:]), f'{case_id}: 只有前 {count} 项冻结要点需填写')
        judgment = {
            'review_status': 'reviewed', 'reviewer': row[5], 'claims': parse_claims(row[-2], case_id),
            'covered_points': [parse_flag(value, case_id, headers[8 + i]) for i, value in enumerate(marks[:count])],
            'false_refusal': parse_flag(row[7], case_id, '误拒'),
        }
        updates[case_id] = reviewed_fields(judgment, count, case_id)
    return updates


def review_workbook(directory, args):
    run, *_ = load_run(directory)
    review_path = directory / REVIEW_FILE
    records = read_reviews(review_path, run)
    require(records, '缺少评审记录，请先执行 prepare')
    workbook = args.xlsx.resolve() if args.xlsx else directory / WORKBOOK_FILE
    require(workbook.suffix.lower() == '.xlsx', '请使用 .xlsx 文件')
    exporting = args.action == 'export-xlsx'
    require(not workbook.exists() if exporting else workbook.is_file(),
            f'已存在 {workbook}，如需重新导出请用 --xlsx 指定其他文件' if exporting else f'找不到 {workbook}')
    max_points = max(len(record['materials']['required_points']) for record in records.values())
    headers = table_headers(max_points)
    runtime = args.workspace_runtime.expanduser().resolve()
    node, modules = runtime / 'node/bin/node', runtime / 'node/node_modules'
    require(node.is_file() and (modules / '@oai/artifact-tool').is_dir(),
            '找不到 Codex 表格运行时，请用 --workspace-runtime 指定依赖目录')
    script = Path(__file__).parent / 'tools/answer-review-workbook.mjs'
    with tempfile.TemporaryDirectory(prefix='arte-review-table-') as work:
        temp = Path(work)
        (temp / 'node_modules').symlink_to(modules, target_is_directory=True)
        builder = shutil.copy2(script, temp / script.name)
        if exporting:
            payload, output = temp / 'reviews.json', temp / 'reviews.xlsx'
            payload.write_text(json.dumps(workbook_payload(records, headers, max_points), ensure_ascii=False), encoding='utf-8')
            command = [node, builder, 'export', payload, output]
            if args.preview_dir:
                command.append(args.preview_dir.resolve())
            subprocess.run(command, check=True)
            workbook.parent.mkdir(parents=True, exist_ok=True)
            with workbook.open('xb') as handle:
                handle.write(output.read_bytes())
            print(f'已导出 {len(records)} 条评审记录至 {workbook}')
            return
        payload = temp / 'rows.json'
        subprocess.run([node, builder, 'import', workbook, payload], check=True)
        updates = import_judgments(read_json(payload), headers, records)
    if updates:
        original = review_path.read_bytes()
        document = json.loads(original)
        for record in document['records']:
            if record['case_id'] in updates:
                record['judgment'] = updates[record['case_id']]
        content = (json.dumps(document, ensure_ascii=False, indent=2) + '\n').encode('utf-8')
        if content != original:
            write_atomic(review_path, content)
    print(f'按 case_id 导入 {len(updates)} 条已评审判定至 {review_path}')


def review(directory, action):
    run, plan, cases, inventory = load_run(directory)
    require(run['corpus_profile'] in ('core-v1', 'mixed-v1'), '当前评审入口适用于清洁组和混合组问答')
    articles = {entry['article_id']: entry for entry in inventory.values()}
    result_file = directory / 'results.jsonl'
    review_file = directory / REVIEW_FILE
    require(action != 'apply' or review_file.is_file(), '找不到评审记录，请先执行 prepare')
    existing = read_reviews(review_file, run)
    records = []
    lines = []
    seen = set()
    original = result_file.read_bytes()
    for line in original.splitlines(keepends=True):
        if not line.strip():
            lines.append(line)
            continue
        row = json.loads(line)
        case_id = row['case_id']
        require(case_id in cases and case_id not in seen, f'{case_id}: 主结果重复或不在本轮计划内')
        seen.add(case_id)
        sample = cases[case_id]
        check_result(row, sample, directory, run, plan, inventory)
        if row['status'] != 'completed':
            lines.append(line)
            continue

        materials = review_materials(directory, row, sample, articles)
        record = {'case_id': case_id, 'actor': sample['input']['actor'], 'invocation_id': row['invocation']['id'], 'materials': materials}
        previous = existing.pop(case_id, None)
        if previous is not None:
            require(all(previous.get(key) == value for key, value in record.items()), f'{case_id}: 评审材料有变化，请核对原始证据')
            record['judgment'] = previous['judgment']
        else:
            require(action == 'prepare', f'{case_id}: 评审文件缺少该题，请先执行 prepare')
            record['judgment'] = initial_judgment(row['answer'], len(materials['required_points']))
        records.append(record)

        answer = dict(row['answer'], review_ref=REVIEW_FILE, review_materials=materials)
        if action == 'apply':
            fields = reviewed_fields(record['judgment'], len(materials['required_points']), case_id)
            if fields and any(answer.get(key) != value for key, value in fields.items()):
                answer.update(fields, review_applied_at=datetime.now(timezone.utc).isoformat())
        if answer == row['answer']:
            lines.append(line)
        else:
            row['answer'] = answer
            ending = b'\r\n' if line.endswith(b'\r\n') else b'\n' if line.endswith(b'\n') else b''
            lines.append(json.dumps(row, ensure_ascii=False, separators=(',', ':')).encode('utf-8') + ending)

    require(seen == cases.keys(), '本轮主结果尚未收齐，请先完成批跑')
    require(not existing, f'评审文件包含未完成或计划外用例：{", ".join(sorted(existing))}')
    require(records, '本轮没有可评审的成功回答')
    if action == 'prepare':
        document = {'run_id': run['run_id'], 'dataset_sha256': run['dataset_sha256'], 'records': records}
        content = (json.dumps(document, ensure_ascii=False, indent=2) + '\n').encode('utf-8')
        if not review_file.exists() or review_file.read_bytes() != content:
            write_atomic(review_file, content)
    updated = b''.join(lines)
    if updated != original:
        write_atomic(result_file, updated)
    reviewed = sum(json.loads(line).get('answer', {}).get('review_status') == 'reviewed' for line in lines if line.strip())
    print(f'评审记录 {review_file}，可评审 {len(records)} 题，已回填判定 {reviewed} 题，待评审 {len(records) - reviewed} 题。')
    print(f'{len(seen) - len(records)} 条未完成主结果原样保留。')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('prepare', 'apply', 'export-xlsx', 'import-xlsx'))
    parser.add_argument('directory', type=Path)
    parser.add_argument('--xlsx', type=Path, help='工作簿路径，默认使用本轮 outputs/answer-review/answer-reviews.xlsx')
    parser.add_argument('--workspace-runtime', type=Path, default=WORKSPACE_RUNTIME)
    parser.add_argument('--preview-dir', type=Path, help=argparse.SUPPRESS)
    args = parser.parse_args()
    directory = args.directory.resolve()
    lock = directory / 'clean-qa-batch.lock'
    try:
        with lock.open('x', encoding='utf-8') as handle:
            handle.write(str(os.getpid()) + '\n')
    except FileExistsError:
        parser.exit(2, '本轮正在批跑或写入评审记录，请先核对批跑锁。\n')
    except OSError as error:
        parser.exit(2, f'{error}\n')
    try:
        if args.action in ('export-xlsx', 'import-xlsx'):
            review_workbook(directory, args)
        else:
            review(directory, args.action)
    except (OSError, ValueError, TypeError, KeyError, AttributeError, subprocess.CalledProcessError) as error:
        parser.exit(2, f'{error}\n')
    finally:
        lock.unlink()


if __name__ == '__main__':
    main()
