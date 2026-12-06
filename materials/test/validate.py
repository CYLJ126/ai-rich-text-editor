"""Verify frozen ARTE evaluation data. Use --snapshot to check the actual Tiptap source."""
import argparse
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path

ROOT = Path(__file__).parent
COUNTS = {
    "qa": {"numeric": 20, "definition": 20, "comparison": 15, "cross": 20, "english": 15,
           "no_evidence": 10, "insufficient": 10, "conflict": 10},
    "edit": {"polish": 10, "translate": 10, "correct": 10, "rewrite": 10},
    "permission": {"private": 10, "cross_space": 10, "revocation": 10, "public_state": 10},
}


def load_json(name):
    return json.loads((ROOT / name).read_text(encoding="utf-8"))


def load_jsonl(path):
    with open(path, encoding="utf-8") as f:
        for line in f:
            if line.strip():
                yield json.loads(line)


def digest(text):
    return sha256(text.encode("utf-8")).hexdigest()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def load_frozen_manifest():
    manifest = load_json("corpus-manifest.json")
    require(manifest.get("status") == "frozen" and manifest.get("snapshot_date"),
            "第 1 版语料尚未冻结。请先完成文章、空间和样本登记。")
    return manifest


def validate_inventory(meta):
    target = meta["targets"]
    annotated = meta["articles"]
    pool = annotated + meta["distractors"]
    manifest = {row["ref"]: row for row in pool}
    require(len(annotated) == meta["article_count"] == target["article_count"], "Incorrect annotated article count")
    require(len(meta["distractors"]) == target["distractor_count"], "Incorrect distractor count")
    require(len(manifest) == len(pool) == meta["retrieval_pool_count"] == target["retrieval_pool_count"],
            "Missing or duplicate retrieval references")
    require(len({row["article_id"] for row in pool}) == len(pool), "Duplicate article IDs in the retrieval pool")
    require(Counter(row["category"] for row in annotated) == Counter(target["categories"]),
            "Annotated categories do not match the quota")
    authors = {row["author_ref"] for row in annotated}
    require(all(authors) and len(authors) == target["author_count"], "Incorrect author count")
    spaces = meta["workspaces"]
    scope_ids = {(row["tenant_id"], row["workspace_id"]) for row in spaces}
    require(len(scope_ids) == len(spaces) == target["workspace_count"], "Missing or duplicate workspaces")
    personal = [row for row in spaces if row["kind"] == "personal"]
    organization = [row for row in spaces if row["kind"] == "organization"]
    require(len(personal) == target["personal_workspace_count"] and {row["owner_ref"] for row in personal} == authors,
            "The eight author accounts must have separate default personal workspaces")
    require(len(organization) == target["organizational_workspace_count"], "Incorrect organization workspace count")
    org_counts = Counter(row["tenant_id"] for row in organization)
    require(len(org_counts) == target["organizational_tenant_count"] and sorted(org_counts.values()) == [2, 3],
            "Organization workspaces must be distributed across two tenants, with three and two spaces")
    require(all((row["tenant_id"], row["workspace_id"]) in scope_ids for row in pool), "Article workspace is not registered")
    return manifest


def value_at(tree, pointer):
    for part in pointer.split("/")[1:]:
        tree = tree[int(part)] if isinstance(tree, list) else tree[part]
    return tree


def node_text(node, line_breaks=False):
    if line_breaks and node["type"] == "hardBreak":
        return "\n"
    return node.get("text", "") + "".join(node_text(c, line_breaks) for c in node.get("content", []))


def utf16_slice(text, start, end):
    return text.encode("utf-16-le")[2*start:2*end].decode("utf-16-le")


def snapshot_trees(path, manifest):
    source = json.loads(Path(path).read_text(encoding="utf-8"))
    rows = {row["id"]: row for row in source["articles"]}
    trees = {}
    for ref, meta in manifest.items():
        row = rows.get(meta["article_id"])
        require(row is not None, f"{ref}: frozen article is absent from snapshot")
        for expected, actual in (
            ("revision_no", "revision"), ("workspace_id", "workspace_id"), ("tenant_id", "tenant_id"),
            ("document_schema", "document_schema"), ("canonical_sha256", "content_digest"),
        ):
            require(meta[expected] == row[actual], f"{ref}: source {actual} drift")
        require(digest(row["canonical_json"]) == meta["canonical_sha256"], f"{ref}: source body digest mismatch")
        trees[ref] = json.loads(row["canonical_json"])
    return trees


def validate(snapshot=None):
    meta = load_frozen_manifest()
    manifest = validate_inventory(meta)
    annotated_refs = {row["ref"] for row in meta["articles"]}
    fixtures = load_json("fixtures.json")["articles"]
    trees = snapshot_trees(snapshot, manifest) if snapshot else {}
    seen, questions, markers, referenced_sources = set(), set(), set(), set()
    counts = Counter()
    evidence_count = 0

    for case in load_jsonl(ROOT / "dataset.jsonl"):
        ident, task, category = (case[k] for k in ("id", "task", "category"))
        tag = {"qa": "QA", "edit": "ED", "permission": "ACL"}.get(task)
        require(tag and ident.startswith(tag + "-") and ident not in seen, f"{ident}: invalid or duplicate ID")
        seen.add(ident)
        counts[task, category] += 1
        given, expected = case["input"], case["expected"]
        evidence = case["evidence"]
        require(expected.get("reference_answer") and evidence, f"{ident}: missing oracle or evidence")
        refs = set()
        for anchor in evidence:
            ref = anchor.get("article_ref")
            if ref is None:
                require(task == "permission" and anchor.get("kind") == "authorization_state", f"{ident}: invalid evidence")
                continue
            refs.add(ref)
            evidence_count += 1
            if ref in fixtures:
                fixture = fixtures[ref]
                text = fixture["blocks"][anchor["block_index"]]
                require(digest(text) == anchor["paragraph_sha256"] and text.startswith(anchor["anchor"]), f"{ident}: fixture evidence drift")
            else:
                conflict_source = (task == "qa" and category == "conflict" and ref in manifest
                                   and manifest[ref].get("role") == "conflict")
                require((ref in annotated_refs or conflict_source) and anchor["pointer"].startswith("/content/") and anchor["node_id"],
                        f"{ident}: unresolved annotated source")
                if ref in annotated_refs:
                    referenced_sources.add(ref)
                if ref in trees:
                    node = value_at(trees[ref], anchor["pointer"])
                    stable_id = node["attrs"].get("nodeId") or node["attrs"].get("id")
                    require(stable_id == anchor["node_id"] and node["type"] == anchor["node_type"], f"{ident}: node drift")
                    text = node_text(node)
                    require(digest(text) == anchor["paragraph_sha256"] and text.strip().startswith(anchor["anchor"]),
                            f"{ident}: evidence text drift")
        if task == "qa":
            normalized = "".join(given["question"].casefold().split())
            require(normalized not in questions and expected.get("required_points"), f"{ident}: duplicate question or missing points")
            questions.add(normalized)
            disposition = {"no_evidence": "refuse", "insufficient": "partial", "conflict": "report_conflict"}.get(category, "answer")
            require(expected["disposition"] == disposition, f"{ident}: wrong answer policy")
            if category in {"cross", "conflict"}:
                require(len(evidence) >= 2, f"{ident}: missing second source span")
            if category == "conflict":
                conflict_pair = [manifest[ref] for ref in refs if ref in manifest]
                require(len(conflict_pair) == 2 and
                        len({(source.get("family"), source.get("effective"), source.get("applicable_scope"))
                             for source in conflict_pair}) == 1 and
                        all(source.get("role") == "conflict" for source in conflict_pair),
                        f"{ident}: conflict sources differ in authority scope or family")
            if disposition != "answer":
                require(set(given["source_refs"]) == refs, f"{ident}: wrong closed source set")
        elif task == "edit":
            edit, ref = given["selection"], given["article_ref"]
            require(ref in refs and edit["node_id"] == evidence[0]["node_id"] and edit["pointer"] == evidence[0]["pointer"],
                    f"{ident}: edit selector does not match evidence")
            a, b = edit["from_utf16"], edit["to_utf16"]
            require(0 <= a < b and b-a == len(edit["source_text"].encode("utf-16-le"))//2, f"{ident}: invalid selection length")
            require(edit["run_to_utf16"]-a == len(edit["expected_input"].encode("utf-16-le"))//2, f"{ident}: broken variant offsets")
            variant = given["setup"].get("inject_exact_selection", edit["source_text"])
            require(variant == edit["expected_input"], f"{ident}: wrong variant text")
            if ref in trees:
                node = value_at(trees[ref], edit["pointer"])
                require(node["type"] in {"paragraph", "heading"} and
                        all(child["type"] in {"text", "hardBreak"} for child in node.get("content", [])),
                        f"{ident}: selected node is unsupported by the article range apply path")
                text = node_text(node, line_breaks=True)
                require(utf16_slice(text, a, b) == edit["source_text"], f"{ident}: source selection does not resolve")
        else:
            require(given["fixture"] in refs and expected["positive_control"], f"{ident}: missing fixture or positive control")
            for marker in expected["forbidden_markers"]:
                fixture = fixtures[given["fixture"]]
                require(marker not in markers and (any(marker in b for b in fixture["blocks"])
                        or fixture["unpublished_variant_marker"] == marker), f"{ident}: invalid or duplicate forbidden marker")
                markers.add(marker)

    expected_counts = Counter({(task, name): n for task, groups in COUNTS.items() for name, n in groups.items()})
    require(counts == expected_counts, f"Sample distribution differs: {dict(counts)}")
    for tag, size in (("QA", 120), ("ED", 40), ("ACL", 40)):
        require({f"{tag}-{n:03}" for n in range(1, size+1)} <= seen, f"{tag}: sample ID gap")
    require(referenced_sources == annotated_refs, f"Unused source documents: {annotated_refs-referenced_sources}")
    return {"dataset_version": meta["version"], "cases": len(seen), "source_articles": len(annotated_refs),
            "retrieval_pool_articles": len(manifest),
            "fixture_articles": len(fixtures), "evidence_anchors": evidence_count,
            "source_snapshot_verified": bool(snapshot), "by_task": {"qa": 120, "edit": 40, "permission": 40}}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--snapshot", help="Restricted local snapshot generated by snapshot.py")
    parsed = parser.parse_args()
    try:
        result = validate(parsed.snapshot)
    except ValueError as error:
        parser.exit(2, f"{error}\n")
    print(json.dumps(result, ensure_ascii=False, indent=2))
