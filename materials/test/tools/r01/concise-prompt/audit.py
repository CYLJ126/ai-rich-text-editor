"""Measure citation markers and manually selected optional spans in the six original streams."""
import json
import os
from pathlib import Path
import re

ROOT = Path(os.environ.get('ARTE_EVAL_EVIDENCE_ROOT',Path(__file__).resolve().parents[3]/'runs/v1-formal-20261206-01')).resolve()
BASE = ROOT / 'rag-fusion-vector-guard-formal'
OUT = ROOT / 'rag-concise-prompt'
CITATION = re.compile(r'[\[［【](?:(?:citationId|citation)\s*[:：]?\s*)?([a-f0-9]{8,64})[\]］】]', re.I)
CUT_CITATION = re.compile(r'\[(?:citationId|citation)\s*[:：]?\s*[a-f0-9]*$', re.I)

# Each selector starts the annotated span. It extends only to the end of that line.
EXTRA = {
    'QA-051': {
        '**改写别人的观点**和': '复述题面并引入未问的双重情形',
        '- 转述可以简明': '额外的 观察升级 示例',
        '- 处理缺项的一般做法': '通用缺项处理流程',
        '- 若后续发现资料不一致': '未询问的冲突处理',
        '**三、可操作': '重复流程标题',
        '1. 先沿附注': '延伸到原稿查找',
        '2. 若确认找不到': '重复署名规则并展开通用流程',
        '3. 若同时要改写': '重复改写规则',
        '4. 页码不一致': '未问的页码定位',
    },
    'QA-057': {
        '先说明富文本': '复述题面',
        '3. 公式先比较': '与指定保存和提案字段无关的公式检查',
        '4. 验证时先记录': '非题目要求的通用验证流程',
        '2. 登记员看到空白': '重复空白与零值含义并展开登记场景',
        '3. 查找 0 时': '未问的 0 值查找',
        '4. 文档、回执和界面': '未问的观察面比较',
        '**证据缺失或冲突说明**': '额外说明标题',
        '- 资料未给出 schemaVersion': '未问的具体字段取值及数据结构',
        '- 资料提到“文档、回执和界面”': '再次展开未问的观察面比较',
        '- 关于引用定位': '未问的引用定位与观察面比较',
    },
    'QA-066': {
        '（尾号不同的两份文件情形）': '标题复述题面',
        '- 工作草稿中仅供参考的旧留言': '未问的旧留言留存',
        '- **不能仅凭文件名尾号选择版本**。': '重复下一条更完整的版本规则',
        '- 涉及两个记录并行时': '额外的编号归档及回执流程',
        '- 现场记录人把原文关键对象': '通用复核步骤',
        '- 未到场的责任人可用': '未问的责任人不在场代答',
        '- 交接到一半收到临时通知时': '未问的临时通知细节',
        '- 当表格、短语和流程': '未问的不同表达形式核对',
        '- 仍有问题时': '未问的悬案标注',
        '- 已确认部分可先完成': '未问的并行执行条件',
        '- 验证时**先记录': '通用验证与观察面说明',
        '## 五、开始前的现场核对': '额外核对标题',
        '- 开始前，把': '通用现场核对',
    },
    'QA-074': {
        '这一分配并非最初听到的说法': '未问的叙述记录背景',
        '- 弟弟的习惯是': '未问的人物习惯和包裹摆放细节',
        '- 叙述者**拿起羽毛**时': '两段抽取的旁支细节，人物和拆包时间另有直接回答',
        '- 叙述者读到**装订线**时': '重复后文羽毛落桌细节',
        '2. 当晚（或此前）': '未问的包裹摆放和系绳',
        '；拆开时叙述者沿书脊': '未问的拆包细节',
        '- 叙述者明确保留': '未问的叙事留白和颜色象征',
    },
    'QA-062': {
        '这些流程只对资料列出的情况负责': '与批次区分无关的通用取证说明',
        '因此：**旧批次及留档查询按 16 人**': '重复上两条版本归属和人数',
        '；孩子和家长使用一个联系电话时': '未问的共用电话及到达顺序细节',
        '另：设备调试导致': '未问的设备调试分支',
        '开始以前，把要核对': '未问的通用交接分支',
    },
    'QA-063': {
        '根据所提供的资料，分别说明如下': '无信息的开场白',
        '- 巡检可从一篇短流程稿': '其他培训建议，并非本题的巡检核对顺序',
        '- 开始以前，把要核对': '其他通用现场核对',
        '- 记录里写清实际看见的选项': '额外培训记录要求',
        '- 待办应注明原动作': '额外交接动作分类',
        '- 现场记录人把原文': '通用复核步骤',
        '- 有使用者想直接把 AI 摘要': '已给总结后的举例',
        '- 负责人在交接页': '超出冻结空间操作者职责的负责人后续处理',
        '- 已确认的部分可以先完成': '通用并行执行条件',
        '资料仅涉及巡检记录': '缺证已交代后的题面复述',
        '**补充说明**': '额外说明标题',
        '- 资料强调《新人文档巡检清单》': '通用参考文档的使用条件',
    },
}

def read(path):
    return json.loads(path.read_text())

def write(path, obj):
    path.write_text(json.dumps(obj, ensure_ascii=False, indent=2)+'\n')
    path.chmod(0o600)

def bytesize(value):
    return len(value.encode())

def stream(audit):
    events = [piece for event in audit['events'] if event['kind'] == 'OUTPUT'
              for piece in event['payload'].get('events', [])]
    return ''.join(x['text'] for x in events if x['type'] == 'text-delta'), [x['reason'] for x in events if x['type'] == 'finished']

def citation_metrics(answer, sources):
    ids = [s['citationId'] for s in sources]
    rows = []
    for match in CITATION.finditer(answer):
        hits = [x for x in ids if x.lower().startswith(match.group(1).lower())]
        canonical = hits[0] if len(hits) == 1 else None
        rows.append({'start':match.start(),'end':match.end(),'text':match.group(),
            'utf8_bytes':bytesize(match.group()),'resolved_id':canonical,
            'exact':canonical is not None and match.group(1).lower()==canonical.lower(),
            'repeat':canonical is not None and any(r['resolved_id']==canonical for r in rows)})
    cut = CUT_CITATION.search(answer)
    return rows, cut

def original_audit():
    results = []
    for prior in read(BASE/'output-truncation-analysis.json')['proven_truncations']:
        case = prior['case_id']
        execution = BASE/prior['profile']/'evidence'/case/'execution.json'
        audit = read(execution)
        output, finish = stream(audit)
        assert finish == ['LENGTH']
        assert audit['attempts'][-1]['usage']['outputTokens'] == 1024
        refs = audit['invocation']['request']['input']['sources']
        marks, cut = citation_metrics(output,refs)
        masks = [(row['start'],row['end']) for row in marks]
        if cut:
            masks.append(cut.span())
        extras = []
        for selector,reason in EXTRA[case].items():
            assert output.count(selector)==1,(case,selector)
            start = output.index(selector)
            end = output.find('\n',start)
            end = end if end != -1 else len(output)
            # Ignore surrounding whitespace and omit citations, counted independently.
            plain = ''.join(ch for i,ch in enumerate(output[start:end],start)
                            if not any(a<=i<b for a,b in masks)).strip()
            extras.append({'start':start,'end':end,'reason':reason,
                'original_excerpt':output[start:end],'non_citation_utf8_bytes':bytesize(plain)})
        extras.sort(key=lambda item:item['start'])
        # Annotation spans must not overlap.
        for left,right in zip(extras,extras[1:]):
            assert left['end']<=right['start'],(case,left,right)
        citations = sum(x['utf8_bytes'] for x in marks)
        repeated = sum(x['utf8_bytes'] for x in marks if x['repeat'])
        optional = sum(x['non_citation_utf8_bytes'] for x in extras)
        results.append({'group':prior['profile'],'case_id':case,'execution':str(execution.relative_to(ROOT)),
            'provider_output_tokens':1024,'observed_text_utf8_bytes':bytesize(output),
            'citation_count':len(marks),'unresolved_count':sum(x['resolved_id'] is None for x in marks),
            'citation_utf8_bytes':citations,'repeated_citation_count':sum(x['repeat'] for x in marks),
            'repeated_citation_utf8_bytes':repeated,
            'trailing_partial_citation_utf8_bytes':bytesize(cut.group()) if cut else 0,
            'optional_non_citation_utf8_bytes':optional,
            'repeated_and_optional_utf8_bytes':repeated+optional,
            'citation_audit':marks,'optional_spans':extras})
    sums = {k:sum(row[k] for row in results) for k in ('observed_text_utf8_bytes','citation_count','citation_utf8_bytes',
        'repeated_citation_count','repeated_citation_utf8_bytes','trailing_partial_citation_utf8_bytes',
        'optional_non_citation_utf8_bytes','repeated_and_optional_utf8_bytes')}
    write(OUT/'original-output-audit.json',{'unit':'UTF-8 visible output bytes. Provider tokens are only known for the whole output.',
        'citation_rule':'Subsequent markers resolving uniquely to a citation ID already used are repetitions, independent of relevance. Partial tail markers are separate.',
        'optional_rule':'Manual question-specific span assessment, with full/partial citation markers excluded and each remaining span trimmed. Some optional spans still support true but unrequested facts.',
        'totals':sums,'runs':results})
    return sums,results

if __name__ == '__main__':
    sums,data = original_audit()
    for row in data:
        print(*(row[k] for k in ('group','case_id','observed_text_utf8_bytes','citation_count','repeated_citation_count',
            'repeated_citation_utf8_bytes','optional_non_citation_utf8_bytes','trailing_partial_citation_utf8_bytes')))
    print(sums)
