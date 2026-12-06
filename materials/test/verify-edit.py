"""Inspect a single selected-range apply using before/after saved Tiptap JSON."""
import argparse
from copy import deepcopy
import json
from pathlib import Path

from validate import ROOT, load_jsonl, require, value_at


def identity(node):
    return node.get("attrs", {}).get("nodeId")


def inline_units(node):
    """Represent UTF-16 units and their marks, tolerant of adjacent text node splits."""
    result = []
    for child in node.get("content", []):
        kind = child["type"]
        require(kind in {"text", "hardBreak"}, "Only ranges in text and hard breaks can be compared")
        source = ("\n" if kind == "hardBreak" else child["text"]).encode("utf-16-le")
        props = json.dumps({k:v for k,v in child.items() if k!="text"},ensure_ascii=False,sort_keys=True)
        result.extend((source[i:i+2],props) for i in range(0,len(source),2))
    return result


def text_of(units):
    return b"".join(value for value,_ in units).decode("utf-16-le")


def patch_check(before, after, selector):
    anchor=selector["pointer"]
    src=value_at(before, anchor)
    a,b=selector["from_utf16"],selector["run_to_utf16"]
    require(identity(src)==selector["node_id"],"Before file does not match the selected node")
    left=inline_units(src)
    require(0<=a<b<=len(left) and text_of(left[a:b])==selector["expected_input"],
            "Before file does not match the expected running selection")
    tail_count=len(left)-b
    try:
        dst=value_at(after,anchor)
    except (KeyError, IndexError, TypeError):
        return {"applied":True,"changed":True,"reason":"target node no longer exists at its original position"}
    if identity(dst)!=selector["node_id"]:
        return {"applied":True,"changed":True,"reason":"target node moved or its stable ID changed"}
    try:
        right=inline_units(dst)
    except ValueError:
        return {"applied":True,"changed":True,"reason":"target acquired a non-text inline structure"}
    before_rest,after_rest=deepcopy(before),deepcopy(after)
    value_at(before_rest,anchor).pop("content",None)
    value_at(after_rest,anchor).pop("content",None)
    end=len(right)-tail_count
    outside_changed=(before_rest!=after_rest or end<a or right[:a]!=left[:a] or right[end:]!=left[b:])
    return {"applied":True,"changed":outside_changed,"result_selection":text_of(right[a:end]) if end>=a else None}


if __name__ == "__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("case_id")
    p.add_argument("before",type=Path,help="Saved full JSON after setup and before AI apply")
    p.add_argument("after",type=Path,help="Saved full JSON after AI apply")
    p.add_argument('--copy-node-id', help='Verified node ID at the frozen pointer in the disposable article copy')
    args=p.parse_args()
    case=next((c for c in load_jsonl(ROOT/"dataset.jsonl") if c["id"]==args.case_id and c["task"]=="edit"),None)
    require(case is not None,"Expected ED-001 through ED-040")
    before,after=(json.loads(path.read_text(encoding="utf-8")) for path in (args.before,args.after))
    selection = case['input']['selection'].copy()
    if args.copy_node_id:
        selection['node_id'] = args.copy_node_id
    print(json.dumps(patch_check(before,after,selection),ensure_ascii=False,indent=2))
