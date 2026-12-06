"""Generate editor fixtures and map coverage to the checked-out schema."""

from collections import Counter
from itertools import count
import json
from pathlib import Path


ROOT = Path(__file__).resolve().parent
CONTRACT = ROOT.parents[3] / 'backend/arte-article/src/main/resources/com/arte/article/contract/article-schema-v1.json'
OUTPUT = ROOT / 'structures'


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def text(value, mark=None, **attrs):
    result = {'type': 'text', 'text': value}
    if mark:
        result['marks'] = [{'type': mark, **({'attrs': attrs} if attrs else {})}]
    return result


class Fixture:
    def __init__(self, article_number, contract):
        self.ref = f'ARTE-V1-{article_number:03d}'
        self.ids = set(contract['nodeIdTypes'])
        self.sequence = count(1)

    def node(self, kind, *children, **attrs):
        if kind in self.ids and 'nodeId' not in attrs:
            attrs['nodeId'] = f'{self.ref}-fixture-{next(self.sequence):02d}'
        result = {'type': kind}
        if attrs:
            result['attrs'] = attrs
        if children:
            result['content'] = list(children)
        return result

    def paragraph(self, value):
        return self.node('paragraph', text(value))

    def pack(self, *blocks, expected, bindings=(), schema='article-tiptap-v1'):
        return {'target_article_ref': self.ref, 'schema': schema, 'apply': 'append_child_blocks',
                'document': self.node('doc', *blocks), 'bindings': list(bindings), 'expected': expected}


def rich_text(contract):
    f = Fixture(7, contract)
    n, p = f.node, f.paragraph
    marks = n('paragraph', text('已签收', 'bold'), text('｜'), text('值班手记', 'italic'),
              text('｜'), text('昨日作废', 'strike'), text('｜'), text('人工复核', 'underline'),
              text('｜'), text('重点位置', 'highlight', color='#FFF1A6'), text('｜'),
              text('revision_id', 'code'), text('｜H'), text('2', 'subscript'), text('O｜m'),
              text('2', 'superscript'), text('｜'), text('归档标记', 'textStyle', color='#215D67'))
    return f.pack(
        n('heading', text('节点回读用例'), level=2), marks,
        n('paragraph', text('第一行：夜间签入。'), n('hardBreak'), text('第二行：白班复核。')),
        n('blockquote', p('登记完成后才能交给下一岗。')),
        n('bulletList', n('listItem', p('复核当前节点。'), n('bulletList', n('listItem', p('保留缩进。'))))),
        n('orderedList', n('listItem', p('核对当前修订。')), n('listItem', p('打开预览。')), start=3),
        n('taskList', n('taskItem', p('正文已保存。'), checked=True),
          n('taskItem', p('提案等待确认。'), checked=False)),
        n('horizontalRule'),
        n('details', n('detailsSummary', text('展开回看原值')),
          n('detailsContent', p('展开后可读到登记状态为待复核。'))),
        n('nestedReactContentNode', p('外层注记：相邻内容需保留。'),
          n('blockquote', p('内层原句：早班回执原样归档。')), title='班次注记'),
        expected=['格式、列表层级、折叠内容和换行保存后可读回。', '只改选区文字时，邻段、内层引用和未选中的格式保持。'],
    )


def tables_and_code(contract):
    f = Fixture(11, contract)
    n, p = f.node, f.paragraph
    return f.pack(
        n('heading', text('空白、零值和合并格'), level=2),
        n('table', n('tableRow', n('tableHeader', p('复核字段'), colspan=2, colwidth=[140, 180])),
          n('tableRow', n('tableCell', p('未登记')), n('tableCell', n('paragraph'))),
          n('tableRow', n('tableCell', p('已登记')), n('tableCell', p('0'))), striped=True),
        n('paragraph', text('面积公式中的 '), n('inlineMath', latex=r'x^2'), text(' 保留指数。')),
        n('blockMath', latex=r'A=\frac{1}{2}bh'),
        n('codeBlock', text('const registeredCount = 0;\nconst waitingCount = null;'), language='javascript'),
        expected=['合并表头的 colspan 为 2，空格和零值分别保留。', '代码语言、代码换行以及行内与块级公式分别读回。'],
    )


def media(contract):
    f = Fixture(9, contract)
    n, p = f.node, f.paragraph
    resources = [('image', 'handoff-sign.png'), ('audio', 'handoff-tone.wav'),
                 ('video', 'handoff-colors.mp4'), ('file', 'handoff-receipt.txt')]
    bindings = [{'kind': kind, 'placeholder': f'bind-{kind}', 'file': f'../assets/{name}',
                 'replace': ['attachmentId'] if kind == 'file' else ['attachmentId', 'src']}
                for kind, name in resources]
    return f.pack(
        n('heading', text('资源回读样例'), level=2),
        n('image', attachmentId='bind-image', src='https://arte-eval.invalid/handoff-sign.png',
          alt='蓝绿两段的模拟指示牌', width=320, height=180),
        n('audio', attachmentId='bind-audio', src='https://arte-eval.invalid/handoff-tone.wav'),
        n('video', attachmentId='bind-video', src='https://arte-eval.invalid/handoff-colors.mp4', title='模拟交接片段'),
        n('fileAttachment', attachmentId='bind-file', name='handoff-receipt.txt'),
        n('paragraph', text('示例交接页', 'link', href='https://arte-eval.invalid/handoff')),
        p('外部视频节点用于占位与保存检查，交接内容以独立附件为准。'),
        n('youtube', src='https://www.youtube.com/embed/AbCdEfGh123', width=480, height=270),
        bindings=bindings,
        expected=['绑定后核对四类资源的加载或下载。', '普通链接与 YouTube 只检查字段及节点回读，外部资源可达性另测。'],
    )


def canvases(contract):
    f = Fixture(18, contract)
    n = f.node
    resources = [('drawio', '夜间交接流程', 'handoff-flow.drawio'), ('mindmap', '夜班工作分支', 'handoff-map.json'),
                 ('whiteboard', '交接区域白板', 'handoff-whiteboard.json')]
    blocks = [n('canvasBlock', canvasType=kind, title=title, canvasId=f'bind-{kind}',
                canvasVersionId=f'bind-{kind}-v1') for kind, title, _ in resources]
    bindings = [{'kind': kind, 'file': f'../assets/{name}', 'placeholder': f'bind-{kind}',
                 'version_placeholder': f'bind-{kind}-v1', 'replace': ['canvasId', 'canvasVersionId']}
                for kind, _, name in resources]
    return f.pack(
        n('heading', text('交接配图与固定版本'), level=2),
        n('mermaid', text('flowchart LR\n  A[待复核] --> B[已交接]')),
        *blocks, bindings=bindings, schema='article-tiptap-v2',
        expected=['Mermaid 源码可读回。', '绑定后核对三类画布的固定版本引用，并验证修改新版本后原修订引用不漂移。'],
    )


def collect(node, nodes, marks):
    nodes[node['type']] += 1
    marks.update(mark['type'] for mark in node.get('marks', []))
    for child in node.get('content', []):
        collect(child, nodes, marks)


def build():
    contract = json.loads(CONTRACT.read_text(encoding='utf-8'))
    OUTPUT.mkdir(exist_ok=True)
    coverage = {'contract': str(CONTRACT.relative_to(ROOT.parents[3])), 'fixtures': []}
    all_nodes, all_marks = Counter(), Counter()
    for create in (rich_text, tables_and_code, media, canvases):
        fixture = create(contract)
        nodes, marks = Counter(), Counter()
        collect(fixture['document'], nodes, marks)
        filename = f'{fixture["target_article_ref"]}-{create.__name__.replace("_", "-")}.json'
        write_json(OUTPUT / filename, fixture)
        for binding in fixture['bindings']:
            assert (OUTPUT / binding['file']).is_file(), binding
        all_nodes.update(nodes)
        all_marks.update(marks)
        coverage['fixtures'].append({'file': f'structures/{filename}', 'nodes': dict(sorted(nodes.items())),
                                     'marks': dict(sorted(marks.items()))})
    assert all_nodes.keys() == contract['nodes'].keys(), set(contract['nodes']) - all_nodes.keys()
    assert all_marks.keys() == contract['marks'].keys(), set(contract['marks']) - all_marks.keys()
    coverage['nodes'] = sorted(all_nodes)
    coverage['marks'] = sorted(all_marks)
    write_json(ROOT / 'node-coverage.json', coverage)
    print(f'{len(all_nodes)} node types, {len(all_marks)} mark types, {len(coverage["fixtures"])} documents')


if __name__ == '__main__':
    build()
