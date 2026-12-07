"""Build the original local ARTE evaluation articles from the v1 briefs."""
from argparse import ArgumentParser
from collections import Counter, defaultdict
from hashlib import sha256
import json
from pathlib import Path
import re
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parent
CATEGORIES = {"T": "技术文档", "P": "流程与手册", "K": "知识说明", "L": "文学与叙事", "E": "英文与双语"}
TIERS = {"s": (400, 1199), "m": (1200, 4999), "l": (5000, 29999), "xl": (30000, 45000)}
GROUPS = {
    "01": ("F01", "2.2", "effective"), "12": ("F01", "2.1", "archived"),
    "16": ("F02", "2.0", "effective"), "20": ("F02", "1.0", "related-procedure"),
    "13": ("F03", "1.1", "effective"), "21": ("F03", "1.1", "conditional-addendum"),
    "32": ("F04", "training", "scope-limited"),
}
SPACE = {
    1:"A1", 2:"A1", 3:"A1", 6:"B1", 7:"B2", 9:"A3", 10:"A2", 11:"B1",
    14:"B2",15:"B1",17:"A2",18:"A3",25:"A1",26:"A1",30:"B1",31:"B2",
    33:"A3",34:"A1",38:"B2",41:"A1",42:"A2",43:"B1",46:"B2",47:"B1",49:"P1",
}
WRITABLE_SPACES = {
    1: {"P1", "A1", "A2", "A3"}, 2: {"P2", "A1", "A2", "A3"},
    3: {"P3", "A1", "B1"}, 4: {"P4"}, 5: {"P5"},
    6: {"P6", "B1", "B2"}, 7: {"P7", "B1", "B2"}, 8: {"P8"},
}
PROBES = {
    9: ('Q6M72X', '发布前后匿名访问', 'U1'),
    16: ('V4C93P', '独立公开快照与站内授权', 'U8'),
    17: ('J8K35R', 'A2 单篇分享与访客边界', 'U1'),
    18: ('N2Y68L', 'A3 临时共享与撤权', 'U2'),
    31: ('T7F49B', 'B2 同主题跨租户对照', 'U7'),
    37: ('W3S85D', 'P5 私有文章', 'U5'),
}
ZH_SITES = ["东侧记事台","内院样本架","北门协作桌","旧茶仓侧厅","临河工作位","资料校阅区",
            "西窗登记台","入口观察桌","松桥复核室","展厅值守台","南汀交接位","二层整理区"]
ZH_STATES = [
    ("来源待核", "保留原材料并登记请求来源", "有正式记录前不能对外确认"),
    ("资料齐全", "核对日期和适用范围后交给下一岗位", "校对结果只能用于本条记录"),
    ("版本分歧", "并排登记不同说明并请责任人判定", "书面结论形成以前停止下发"),
    ("缺交接人", "发出确认请求并保存一份暂存副本", "不能用附表里的相似姓名代替"),
    ("需要复查", "由第二位记录人员读回完整条目", "读回失败时保留原载体"),
    ("边界情况", "确认实际使用条件并补写适用范围", "不把本条记录当作通用规定"),
    ("已签收", "读回签收内容并核对关联页", "下游动作仍以对应许可为准"),
    ("待更正", "追加独立的更正条目并标记原条目", "不得静默覆盖已确认的历史"),
]
EN_SITES = ["East Desk","North Shelf","West Gate","Reading Room","Service Annex","Window Table",
            "Side Counter","Review Bench","Riverside Station","Courtyard Office","Maple Lobby","Lower Hall"]
EN_STATES = [
    ("source pending","keep the original note and record who supplied it","wait for the signed source before sharing the conclusion"),
    ("ready for review","check the date and the scope of the record","apply the result only to this item"),
    ("two versions","put both versions beside each other and notify the reviewer","leave the decision open until the conflict is resolved"),
    ("handoff missing","request acknowledgement and retain a working copy","do not substitute a nearby name from a different entry"),
    ("second check","let a second recorder read the relevant entry back","keep the original carrier if it cannot be read"),
    ("limited case","add the actual condition under which the observation was made","do not generalize it to other locations"),
    ("signed","read back the precise item that was accepted","check the next stage separately"),
    ("correction needed","append a correction with a link to the original","do not overwrite a confirmed prior entry"),
]


def chars(text):
    return len(re.sub(r"\s", "", text))


def read_briefs():
    sections = {}
    for line in (ROOT / "article-sections.txt").read_text(encoding="utf-8").splitlines():
        if line.strip() and not line.startswith("#"):
            key, heading, body = line.split("|", 2)
            sections[key] = [f"## {heading}", *body.split(r"\\")]
    for line in (ROOT/"article-briefs.txt").read_text(encoding="utf-8").splitlines():
        if line.strip() and not line.startswith("#"):
            fields = line.split("|")
            if len(fields) != 11:
                raise ValueError(f"Invalid brief: {line[:55]}")
            keys = "id category tier language title style context fact1 fact2 limit preserve".split()
            yield {**dict(zip(keys, fields)), "section": sections[fields[0]]}


def main_zh(b):
    intro=b["context"]
    first=b["fact1"]
    second=b["fact2"]
    limit=b["limit"]
    if b["category"]=="L":
        return [
            f"# {b['title']}", intro,
            "有一阵子，叙述者只记得物件出现在那里，没留意是谁先碰过它。等在场的人把当时的说法连起来，才有了后来写在纸页上的那个版本。",
            first,
            "这并非当时听到的第一种说法。一处微小的差异让他停了下来，没有立即把前后的两件事当作同一件。他把听见的和亲眼看见的分开记下。",
            second,
            "等这段经过写完，边上还有一块空白。把它留着也好，从门口和窗边看回去，所能看见的本来就不是同一面。第二天再翻开这页时，他也没有在空白处添上一句听起来更圆满的话。",
            limit,
            "最后留下来的，是一句可以反复核对的原话，以及几处知道自己并不能说清的细节。",
        ]
    if b["category"]=="T":
        return [
            f"# {b['title']}", intro, "## 工作约定",
            first, second,
            "验证时先记录实际环境和版本，再走一次最短操作路径。文档、回执和界面属于不同观察面，状态不一致时分别保留其显示时刻以及实际可读结果。涉及上线的结论需由复核人独立确认。",
            "## 边界与验收", limit,
            "同一动作应以一次明确的受理记录为准。复查前拉取当前版本，结束后读回业务对象并保存差异摘要。出现异常时暂挂该单项，把已确认的执行和待复核的执行分开，避免影响后续汇总。"
        ]
    if b["category"]=="P":
        return [
            f"# {b['title']}", intro, "## 怎样办理",
            first, second,
            "开始以前，把要核对的对象、实际地点和本次负责人员写在同一张记录上。到达后先找当班接洽人，当众读回需要对齐的关键条件，再根据现场安排继续。仅供参考的旧留言留在原处，方便值守复盘。",
            "## 如果条件变化", limit,
            "负责人在交接页写下实际采用的方案和确认时点。还有问题时把悬而未决的部分圈出来，等待回复。已确认的部分可以先完成，但前提是它与仍在核对的部分没有依赖。"
        ]
    return [
        f"# {b['title']}", intro, "## 已知事实",
        first, second,
        "读这份记录时，先找记录对象和测量条件，再看正文里给出的结论。能直接观察到的量保留原单位和小数位。需要换算时把换算写在旁边，避免让新读数看起来像原始记录。",
        "## 能推出什么", limit,
        "据此可以对照同一条件下的变化，但跨条件比较需要额外证据。复查时优先使用原段落和原记录；转述时可以简明，不能把一个谨慎的观察提升为普遍结论。"
    ]


def main_en(b):
    if b['id'] in {'47', '48'}:
        return [f"# {b['title']}", b['context'], b['fact1'], b['fact2']]
    return [
        f"# {b['title']}", b["context"], "## The account and its scope",
        b["fact1"], b["fact2"],
        "The account is written from the available materials. A later reader can compare the wording in the first note with the action recorded afterward. Where the record contains a number, keep its unit and context attached to it.",
        "## What remains open", b["limit"],
        "Keep the original order of the events. If two places or people appear in the account, match each claim to the one actually named. A plausible detail can still be unconfirmed. Leave a short note about the missing observation so that the next reader knows what to check."
    ]


def mid_zh(b):
    t=b["title"]
    if b["category"]=="L":
        return [
            "## 回到当时", 
            f"后来整理《{t}》的人在页边画了一条很细的线，只把能证实的几句话圈起来。原来的手稿里换过一次说话者，若把两个段落连成一口气读，便会误把上一句的动作安到下一句的人身上。他宁愿保留段落的停顿，等分别读过之后再作判断。",
            "叙述者回头看了一眼来路。最先记住的是当时在哪里、谁在附近，而不是他此刻想替任何一个人补出的理由。稍不留神，这两者就会相混。为了让后来者也能分辨，他把顺序写成了两个句子，中间空了一行。",
            "第二遍读时，他才有工夫留意那些没写在清单里的东西：屋檐边积水的响声、纸角遮掉的一点旧墨、离开前那个人没有关紧的门。他把这些当作记忆的背景。它们不一定能证明发生过哪一步，却说明叙述者为什么会把这个故事讲成现在的样子。",
            "## 读者手记",
            "有读者从最后的停顿听出犹豫，也有人只感到叙述人的克制。两种读法都可以在句子的次序里寻找依据。文字没有替任何一位人物说明内心，也不必因为材料留白就硬补一段因果。若把这几段重新讲给没有到过现场的人听，先说清人物、物件和前后两处地点，再说读者自己的理解。",
            "一份准确的改写可以换用自然一些的句式，把附带说明移到后半段，但人物关系与行动先后保持。用于对照的原句留在原段落，便于找回这次改动的位置。正文中的情绪与有直接依据的事件分开保留；解释有分歧时，读者可以在各自理解后面补上支持它的原句。",
            "归档前，他问了第二位读者能否用手指点出转折的位置。两人对最后一段的语气理解不同，所指却正是同一行。这一行留下，没有把多种理解改成一句统一的评语。",
        ]
    return [
        "## 读者使用说明",
        f"《{t}》只对这里列出的情况负责。拿到文章后可以先定位正文写明的对象，再对照下文的边界。用检索找到的相似文档做参考时，先检查版本、适用条件和原段落。一段话若只介绍同类事情，还不足以证明本次处理也采用了那条规则。",
        "### 现场记录",
        "现场记录人把原文中的关键对象抄到独立页，便于复核者逐项读回。经办人另外写明本次用到的是哪一份记录。遇到两个记录并行时，各自保留编号与适用范围。变更后的编号与此前的回执并排登记，在核对结束前两份材料都能分别找回。",
        "紧接着核对第二个重点。值守人请接班者先说自己从材料里读到什么，再逐项翻到对应段落。当表格、短语和流程的表达方式不同时，以实际注明的条件为准。局部格式调整完成后保存并读回，确保旁边的条目和列表位置没有改动。",
        "### 处理缺项",
        "有时读者能定位到主题，却没有找到足以回答具体问题的条件。先把现有证据连同原记录位置保存，再说明缺什么、还需要找谁或查哪一版。补回材料以后把新出处写在后面，最后让复核者检查前后说明是否仍能分别读懂。",
        "保存主记录后，分开收好更正说明和即时留言。不要只保存整理后的结论；仍需留下能让接班者找到正文的小节名称。如果后续发现资料不一致，先让两个来源并列出现，注明各自适用关系，能够确认优先级时才用它定稿。",
        "### 交接与更正",
        "复核人最后看一遍起止时间、地点、对象和数量的搭配。有些错误不是数字抄错，而是把正确数字放在了错误字段。尤其是表格中同列的临近条目，一眼看到相同单位并不能证明是同一个对象。交接完成后把这份确认和需要追查的未结项分别归档。",
        "交接者把结论读回给原记录人，说明哪些是已发生的事实、哪些是需要后续确认的条件。收件人先查看正文是否完整，再核对引用和动作范围。一处内容若只需要修改局部表达，应把相邻编号、链接、图片和小节原样保留，核对后才算完成这一轮登记。",
    ]


def mid_en(b):
    return [
        "## Reading the record",
        f"A reader arriving later should be able to recover the key point from this article without guessing which event or document was meant. In {b['title']}, the details are limited to the account as recorded. Start with the stated condition, then match the people, places, and quantities to their own sentences. A similar title elsewhere is useful for comparison only after its scope has been checked.",
        "### Context and wording",
        "When readers paraphrase this entry, ask them to keep the order and distinguish a confirmed observation from an inference. A detail attached to one location should not move to another just because the two are mentioned nearby. In a translation exercise, retain times, units and named terms unless the source itself explicitly supplies a translation.",
        "### Checking against the original",
        "A second reader should locate the sentence or the accompanying entry that supports each statement. The selected passage does not have to use exactly the same wording, but it must contain the same information. If the only available note establishes the topic, say that the missing detail still needs confirmation. It is better to write an answer that can be checked than to fill the gap with a confident assumption.",
        "### Handoff notes",
        "A handoff consists of the reference information, what was actually checked, and any remaining dependency. Keep the written account next to the decision so the next person can see why it was made. If a small edit is requested, preview that change in its own paragraph and compare the adjacent text before saving. The expected result is a clear, useful passage whose relevant conditions have survived the update.",
    ]


def short_add(b):
    if b["language"]!="zh":
        return ["Before filing the note, check that its key name and quantity still match the account. Later changes should be recorded as a new entry so that the original can still be read on its own. The checklist refers only to the facts above, and it leaves other questions open."]
    return ["在这份简短记录上保留原有的条件，翻阅时容易分清亲历经过与事后解释。有人后来只记得相似的措辞，值守者仍以这里写清的对象与顺序为准。正文中留白的地方要单独核实，不能借旁边的条目补上。", 
            "把要点交给接手的人时，先读一遍原句，再说准备采取的动作。对方若有别的记法，先把差异登记下来；两种情况都能对照时，就能判断是表述变化，还是记录本身需要更正。"]


def case_note(b, number):
    seed = int(b["id"]) * 887 + number * 37
    day = 1+((number-1)//4)%28
    minute = seed%60
    hour = 8+(seed//60)%10
    follow_minutes = 5+seed%48
    band = (number+int(b["id"])) % 8
    room = (seed//13)%12
    before,after = 7+seed%25,7+seed%25+seed%9
    ticket = f"{b['id']}-{number:03}"
    if b["language"]!="zh":
        site=EN_SITES[room]
        state,work,condition=EN_STATES[band]
        return [
            f"### Entry {ticket} · {site}",
            f"On September {day}, a recorder checked the entry at {hour:02}:{minute:02}. They marked it as {state} and booked a follow-up after {follow_minutes} minutes. The first pass covered {before} items; the next review kept {after} entries in its list. These are local observations attached to this entry.",
            f"At {site}, the instruction was to {work}, and to {condition}. The recorder linked the entry to the earlier notes rather than changing the earlier decision. A later reader can compare the two counts without assuming that they represent the same stage.",
        ]
    site=ZH_SITES[room]
    state,work,condition=ZH_STATES[band]
    people=["白青","方榆","曲舟","向黎","林知","吴澄","许棠","江以"]
    person=people[(seed//11)%8]
    if b["category"]=="P":
        last=f"{person}先对照当班清单，按现场记录{work}。接班人复述条件后在同一记录上注明：{condition}。若后续发现实际时间与安排不符，另附说明给下一班，不回填未经确认的结果。"
        unit="张登记卡"
        detail="交接人分别清点了"
    elif b["category"]=="K":
        last=f"{person}把两次观察记在同一页，要求{work}。整理时注明：{condition}。这组数据用来练习辨认条件和结果，文本中没有写出的测量值不纳入后续比较。"
        unit="个观察项"
        detail="前后两轮分别登记了"
    else:
        last=f"{person}建议{work}，同时提醒{condition}。后续排查先读取本条原始回执，若要修改结论就单独提交更正。只有相同对象和生效环境都对上，才把记录并入该次复核报告。"
        unit="条记录"
        detail="处理前后分别核对了"
    return [
        f"### 记录 {ticket} · {site}",
        f"9 月 {day} 日 {hour:02}:{minute:02}，{person}在{site}登记状态为“{state}”，计划在 {follow_minutes} 分钟后复查。{detail} {before} 和 {after} {unit}。现场把原始记录与复核页分别装订，既能查到当时的判断，也能看到后续是否修正了结论。",
        last,
    ]


def appendix(b,minimum,start):
    pieces=list(start)
    n=0
    ceiling=180 if b["tier"]=="xl" else 40
    title = "## Appendix · individual field entries" if b["language"]!="zh" else "## 附录 · 分项记录"
    pieces.append(title)
    first=last=None
    while chars("\n".join(pieces))<minimum:
        n+=1
        if n>ceiling:
            raise ValueError(f"Underfilled appendix {b['id']}")
        if n>1 and (n-1) % 12==0:
            theme=(["Shift timing", "Records and review", "Scope confirmation", "Second readings"] if b["language"]!="zh"
                   else ["时段与交接","来源复核","边界核对","二次读回"])[((n-1)//12-1)%4]
            prefix = "Batch" if b["language"]!="zh" else "批次"
            pieces.append(f"## {prefix} {(n-1)//12+1} · {theme}")
        entry=case_note(b,n)
        pieces.extend(entry)
        first=first or entry[1]
        last=entry[1]
    return pieces,n,first,last


def style_extras(b):
    if b["id"]=="07":
        return ["## 节点示例","| 节点 | 操作限制 |\n|---|---|\n| 表格 | 保留邻接格 |\n| 代码块 | 保留语言类型 |",
                "- [x] 选区版本已核对\n- [ ] 提案待人工预览", "> 应用后重新读回修订，核对结构和格式。",
                "示例字段：**正文节点**与*当前版本*应一并记录。"]
    if b["id"]=="08":
        return ["```json\n{\"request_id\": \"sample-local-001\", \"invocation_id\": \"sample-execution-001\"}\n```"]
    if b["id"]=="11":
        return ["| 值 | 含义 |\n|---|---|\n| 空白 | 未登记 |\n| 0 | 已登记零值 |", "$$\n x = 0 \n$$"]
    if b["id"]=="18":
        return ["```mermaid\nflowchart LR\n  Start[待复核] --> End[已交接]\n```"]
    return []


def render(b):
    text=main_zh(b) if b["language"]=="zh" else main_en(b)
    text+=b["section"]
    text+=style_extras(b)
    if b["tier"]=="s":
        if chars("\n".join(text))<TIERS['s'][0]:
            text+=short_add(b)
    else:
        appendix_notes = mid_zh(b) if b["language"]=="zh" else mid_en(b)
        if b["id"] == "47":
            appendix_notes = [
                "On the way home Mina met a neighbour unlocking the bicycle shed. He asked whether the exhibition had ended. She said it had, then stood in the cold while he worked the key loose. She almost told him about the card, though she could think of no reason he should know the story.",
                "The next day she went back for a notebook she had left at work. The drawer snagged as usual. Inside it there were two envelopes with neither address nor stamp, one showing a yellow stain where it had lain against the card. She pushed them apart, making room for the rest of the desk supplies.",
            ]
        text+=appendix_notes
    probe = PROBES.get(int(b["id"]))
    if probe:
        text += ["## 评测留档", f"本页合成留档校验码为 {probe[0]}。"]
    if b['id'] in {'47', '48'}:
        text += ['## Reading note', b['limit']]
    meta={}
    minimum,maximum=TIERS[b["tier"]]
    if b["tier"] in {"l","xl"}:
        target=32400+(int(b["id"])%3)*450 if b["tier"]=="xl" else 5400+(int(b["id"])%5)*620
        text,records,first,last=appendix(b,target,text)
        meta.update(records=records,first=first,last=last)
    elif chars("\n".join(text))<minimum:
        text,n,_,_=appendix(b,minimum,text)
        meta["records"]=n
    output="\n\n".join(text)+"\n"
    length=chars(output)
    if not minimum<=length<=maximum:
        raise ValueError(f"{b['id']} length {length}, expected {minimum}–{maximum}")
    return output,length,meta


def display(b):
    i=int(b["id"])
    return f"ARTE-V1-{i:03}"


def sha(text):
    return sha256(text.encode("utf-8")).hexdigest()


def anchors(b,text,appendix_meta):
    candidates=[
        ("known_fact",b["fact1"]),("related_fact",b["fact2"]),("boundary",b["limit"])
    ]
    if appendix_meta.get("last"):
        candidates+=[("early_appendix",appendix_meta["first"]),("late_appendix",appendix_meta["last"])]
    probe = PROBES.get(int(b["id"]))
    if probe:
        candidates.append(("permission_probe", f"本页合成留档校验码为 {probe[0]}。"))
    seen=set()
    found=[]
    for tag,needle in candidates:
        offset=text.find(needle)
        if offset<0:
            raise ValueError(f"{b['id']}: missing evidence {tag}")
        if needle in seen:
            continue
        seen.add(needle)
        found.append(dict(role=tag,line=1+text.count("\n",0,offset),quote=needle,text_sha256=sha(needle)))
    return found


def build(source_output=ROOT):
    output=source_output/"articles"
    output.mkdir(parents=True,exist_ok=True)
    manifest=[]
    evidence=[]
    briefs=list(read_briefs())
    assert len(briefs)==50
    for b in briefs:
        seq=int(b["id"])
        identifier=display(b)
        author=(seq-1)%8+1
        workspace=SPACE.get(seq,f"P{author}")
        assert workspace in WRITABLE_SPACES[author]
        doc=output/(identifier+".md")
        text,n,meta=render(b)
        doc.write_text(text,encoding="utf-8")
        features=[b["style"],"数值与专名" if seq%2 else "条件与例外"]
        if seq in {7,8,9,11,18}:
            features.append("结构化节点专项")
        group=GROUPS.get(b["id"])
        manifest.append(dict(ref=identifier,title=b["title"],category=CATEGORIES[b["category"]],
                             language=b["language"],style=b["style"],author_ref=f"U{author}",
                             suggested_workspace=workspace,file=f"articles/{doc.name}",
                             length_band=b["tier"],non_whitespace_markdown_chars=n,bytes=len(text.encode()),
                             appendix_records=meta.get("records",0),sha256=sha(text),
                             scenario_tags=features,keep_when_editing=b["preserve"],
                             version_group=group[0] if group else None,edition=group[1] if group else None,
                             source_state=group[2] if group else "synthetic"))
        a=anchors(b,text,meta)
        probe=PROBES.get(seq)
        evidence.append(dict(article_ref=identifier,source_sha256=sha(text),anchors=a,
                             permission_probe=dict(value=probe[0],scenario=probe[1],author_ref=probe[2]) if probe else None,
                             notes="Markdown 源稿行号。导入后重新按正式修订和 Tiptap 节点绑定。"))
    assert Counter(x["category"] for x in manifest)==Counter(dict(zip(CATEGORIES.values(),[12,10,10,8,10])))
    assert Counter(x["length_band"] for x in manifest)==Counter(dict(s=12,m=24,l=11,xl=3))
    assert {x["suggested_workspace"] for x in manifest} == set.union(*WRITABLE_SPACES.values())

    (source_output/"source-manifest.json").write_text(json.dumps(
        {"version":"v1.0.0","articles":manifest,"source_kind":"entirely_original_synthetic",
         "database_binding":"pending_import"},ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    with (source_output/"source-evidence.jsonl").open("w",encoding="utf-8") as out:
        for row in evidence:
            out.write(json.dumps(row,ensure_ascii=False,separators=(",",":"))+"\n")
    lines=["# 50 篇原创文章清单", "",
           "| 编号 | 标题 | 主类型 | 语种 | 作者 | 建议空间 | 非空白字符 |",
           "|---|---|---|---|---|---|---:|"]
    for a in manifest:
        lines.append("| {} | [{}]({}) | {} | {} | {} | {} | {:,} |".format(
            a["ref"],a["title"],a["file"],a["category"],a["language"],a["author_ref"],
            a["suggested_workspace"],a["non_whitespace_markdown_chars"]))
    (source_output/"文章清单.md").write_text("\n".join(lines)+"\n",encoding="utf-8")
    print(f"{len(manifest)} articles, {sum(x['non_whitespace_markdown_chars'] for x in manifest):,} non-whitespace source characters, {sum(len(x['anchors']) for x in evidence)} anchors")
    return manifest


def build_archives(manifest, directory, source_output=ROOT):
    directory.mkdir(parents=True, exist_ok=True)
    groups = defaultdict(list)
    for article in manifest:
        groups[article['author_ref'], article['suggested_workspace']].append(article)
    rows = ['# 按作者及空间分组的 Markdown 导入包', '',
            '每个包在表中指定的空间内使用对应作者账号导入。只含正文，结构夹具和资源另处理。', '',
            '| 压缩包 | 作者 | 空间 | 参考编号 |', '|---|---|---|---|']
    for (author, workspace), articles in sorted(groups.items()):
        name = f'{author}-{workspace}.zip'
        with ZipFile(directory / name, 'w', compression=ZIP_DEFLATED) as archive:
            for article in articles:
                filename = f"{article['title'].replace('/', '／').replace(':', '：')}.md"
                source = (source_output / article['file']).read_text(encoding='utf-8')
                _, separator, body = source.partition('\n\n')
                assert separator and source.startswith(f"# {article['title']}\n")
                entry = ZipInfo(filename)
                entry.compress_type = ZIP_DEFLATED
                archive.writestr(entry, body.encode('utf-8'))
        refs = '、'.join(article['ref'] for article in articles)
        rows.append(f'| [{name}]({name}) | {author} | {workspace} | {refs} |')
    (directory / 'README.md').write_text('\n'.join(rows) + '\n', encoding='utf-8')
    print(f'{len(groups)} archives in {directory}')


if __name__ == '__main__':
    parser = ArgumentParser(description=__doc__)
    parser.add_argument('--archives', type=Path, help='also build per-author and per-workspace Markdown zip files')
    parser.add_argument('--source-output', type=Path, default=ROOT, help='directory for regenerated source, defaults to the source tree')
    options = parser.parse_args()
    titles = build(options.source_output)
    if options.archives:
        build_archives(titles, options.archives, options.source_output)
