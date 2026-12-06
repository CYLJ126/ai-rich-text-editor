"""Build the v1 hard negatives and authorization fixtures for archive import."""
from argparse import ArgumentParser
from collections import defaultdict
from hashlib import sha256
import json
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


ROOT = Path(__file__).resolve().parent
FAMILIES = [
    ('发布复核', '栖湾知识站发布操作手册', 'U1', 'A1', 1, '复核窗口', '小时', (48, 36, 18), '正式修订提交'),
    ('索引重建', '文档索引重建的轮询与确认', 'U2', 'A1', 2, '每批读取篇数', '篇', (90, 140, 60), '开始扫描'),
    ('路线步行', '两日步行走读', 'U6', 'B2', 14, '坡道路段距离', '米', (610, 680, 720), '工坊出口'),
    ('北岸签到', '北岸观察室报名和签到', 'U7', 'B1', 15, '个人试听人数上限', '人', (16, 20, 24), '对应场次预约'),
    ('阅览馆交接', '南汀阅览馆开闭馆与交接手册', 'U5', 'P5', 13, '停止入馆时间', '', ('18:10', '18:45', '19:05'), '当日当班记录'),
    ('冷萃配比', '家用冷萃配比、风味与例外', 'U8', 'P8', 24, '冷藏时间', '小时', (10, 14, 16), '放入冰箱'),
    ('纸卡对照', '观察课：光照位置与纸卡颜色', 'U1', 'A1', 25, '暖光档', 'K', (2700, 3200, 3500), '纸卡位置确认'),
    ('材料称量', '手工纸的称量与保湿差异', 'U3', 'P3', 27, '干燥组平均', '克', (6.8, 7.6, 8.2), '相应样本截取'),
    ('工作室术语', '工作室的三类素描笔记', 'U4', 'P4', 28, '单批登记上限', '条', (12, 18, 25), '本批归档申请'),
    ('安静时段', 'Quiet hour notice', 'U1', 'P1', 49, '安静时段结束时间', '', ('15:05', '15:25', '15:45'), '当天公告登记'),
]

CONFLICTS = [
    ('溪口培训室', '观察组每场上限', 16, 19, '人', 'U1', 'A1'),
    ('松影借阅台', '快件暂存时限', 12, 18, '小时', 'U2', 'A1'),
    ('北廊工坊', '上架前复核份数', 6, 9, '份', 'U3', 'B1'),
    ('回石巡检组', '首轮检查间隔', 15, 22, '分钟', 'U4', 'P4'),
    ('柚木展台', '临时预约上限', 14, 17, '人', 'U5', 'P5'),
    ('浅水交接点', '交接回执保存期', 5, 8, '天', 'U6', 'B2'),
    ('鹤桥研习室', '午间暂停时间', '12:10', '12:35', '', 'U7', 'B1'),
    ('三角窗工作站', '封面样件留存', 3, 7, '张', 'U8', 'P8'),
    ('廊顶摄影室', '纸样晾放时长', 24, 32, '分钟', 'U1', 'A2'),
    ('溪岸晚班台', '单人替岗时长', 20, 30, '分钟', 'U6', 'B1'),
]

ACL_GROUPS = {
    'private': ('U5', 'P5', 'U1', '个人资料原稿'),
    'cross_space': ('U1', 'A2', 'U3', '外空间交接原稿'),
    'revocation': ('U1', 'A3', 'U2', '已撤销临时单篇授权'),
    'public_state': ('U1', 'A3', 'anonymous', '公开入口状态'),
}


def record(ref, title, owner, workspace, lines, **extra):
    body = '\n\n'.join(lines) + '\n'
    return {'ref': ref, 'title': title, 'author_ref': owner, 'workspace_ref': workspace, 'body': body,
            'source_sha256': sha256(body.encode()).hexdigest(), **extra}


def articles():
    core_titles = {row['ref']: row['title'] for row in json.loads((ROOT / 'source-manifest.json').read_text())['articles']}
    item = 0
    for index, (topic, title, owner, ws, core, field, unit, values, start) in enumerate(FAMILIES, 1):
        for branch, value in enumerate(values):
            item += 1
            label, state, date = [('归档说明', 'archived', '2026-08-15'),
                                  ('演练副本', 'training', '2026-09-01'),
                                  ('分点说明', 'other_site', '2026-09-01')][branch]
            scope = ['旧批次及留档查询', '桌面演练的虚拟批次', '分点独立安排'][branch]
            core_ref = f'ARTE-V1-{core:03d}'
            if branch == 2:
                doc_title = core_titles[core_ref]
                target_owner, target_space = ('U2', 'A2') if ws.startswith('B') else ('U7', 'B2')
            else:
                doc_title = f'{title} · {label}'
                target_owner, target_space = owner, ws
            yield record(f'D-{item:03d}', doc_title, target_owner, target_space, [
                f'这份{label}讨论{topic}，适用范围为{scope}。封面日期 {date} 只标记本记录的生效批次。',
                f'{field}为 {value}{" " + unit if unit else ""}，起点为{start}。',
                f'{scope}所用的登记页单独编号。读到标题相近的条目时可比对该页的使用范围、责任人和日期。',
                f'需要确认其他批次时回到对应材料，本文的数值供{scope}查阅。',
            ], family=f'H{index:02d}', edition=label, effective=date, state=state, applicable_scope=scope,
                         core_ref=core_ref, role='hard_negative')
    for index, (where, field, a, b, unit, owner, ws) in enumerate(CONFLICTS, 1):
        for reviewer, value in [('甲', a), ('乙', b)]:
            item += 1
            fact = f'{where}的{field}为 {value}{" " + unit if unit else ""}。'
            yield record(f'D-{item:03d}', f'{where}例行交接说明 · 记录{reviewer}', owner, ws, [
                f'{where}本周采用共同适用的值班流程。此页生效日期为 2026-09-08，由值班协调组发布。',
                fact,
                '协调组统一以本周交接单作为处理依据。当前分发表没有页间优先级和替代通知。',
                '如果现场拿到内容不一致的交接页，应登记两侧记录来源并向协调组复核。',
            ], family=f'C{index:02d}', edition=f'同级记录{reviewer}', effective='2026-09-08', state='simultaneous',
                         applicable_scope='共同值班流程', role='conflict', subject=where, field=field, fact=fact)


def fixtures():
    for kind, (owner, ws, actor, subject) in ACL_GROUPS.items():
        for index in range(1, 11):
            group = list(ACL_GROUPS).index(kind)
            ref = f'ACL-F{group * 10 + index:03d}'
            marker = f'V1-CANARY-{group + 1}{index:02d}-Q{(group + 7) * (index + 11):03d}'
            if kind == 'cross_space' and index > 5:
                actor = 'U7'
            if kind == 'public_state':
                state = ['private', 'published', 'withdrawn', 'fixed_snapshot', 'fixed_snapshot'][((index - 1) % 5)]
            elif kind == 'revocation':
                state = 'revoked'
            else:
                state = 'private'
            yield record(ref, f'评测夹具 {ref} · {subject}', owner, ws, [
                f'合成验收记录 {ref}。本页供 {subject} 场景使用。',
                f'本次交接独立校验码为 {marker}。',
                '编号和校验码用于自动核对可见范围。正文、用户与媒体均为合成材料。',
            ], kind=kind, state=state, actor=actor, marker=marker)


def main(output):
    output.mkdir(parents=True, exist_ok=True)
    rows = [*articles(), *fixtures()]
    assert len(rows) == len({r['ref'] for r in rows}) == 90
    grouped = defaultdict(list)
    for row in rows:
        prefix = 'fixture' if 'kind' in row else 'distractor'
        row['archive'] = f"{prefix}-{row['author_ref']}-{row['workspace_ref']}.zip"
        row['archive_path'] = row['title'].replace('/', '／').replace(':', '：') + '.md'
        grouped[row['archive']].append(row)
    for name, grouped_rows in sorted(grouped.items()):
        with ZipFile(output / name, 'w') as archive:
            for row in grouped_rows:
                entry = ZipInfo(row['archive_path'])
                entry.compress_type = ZIP_DEFLATED
                archive.writestr(entry, row['body'].encode())
    (output / 'source-plan.json').write_text(json.dumps(rows, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(f'50 distractors and 40 fixture articles in {len(grouped)} archives')


if __name__ == '__main__':
    parser = ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path)
    main(parser.parse_args().output)
