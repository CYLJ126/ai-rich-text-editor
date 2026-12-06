"""Explicit fallback for legacy URLs rejected by the current document codec."""
import collections
import uuid


def validate_document(bridge, document, title, summary, cover, article_type, fallback, article_id):
    def validate(doc, heading, excerpt=None, image=None, kind=None):
        return bridge.call("document", document=doc, title=heading, summary=excerpt,
                           cover=image, articleType=kind)

    def note(label, address, key, *, allow_link):
        prefix = {"type": "text", "text": label}
        text = {"type": "text", "text": address}
        paragraph = {
            "type": "paragraph",
            "attrs": {"nodeId": str(uuid.uuid5(uuid.NAMESPACE_URL, f"{article_id}/legacy-url/{key}"))},
            "content": [prefix, text],
        }
        if allow_link:
            text["marks"] = [{"type": "link", "attrs": {"href": address}}]
            probe = validate({"type": "doc", "content": [paragraph]}, "URL compatibility check")
            if "error" in probe:
                text.pop("marks")
        return paragraph

    def located(path):
        parent = document
        if not path:
            raise ValueError("URL validation returned no node path.")
        for offset in path[:-1]:
            parent = parent["content"][offset - 1]
        i = path[-1] - 1
        return parent, i, parent["content"][i]

    adjustments = collections.Counter()
    result = validate(document, title, summary, cover, article_type)
    if fallback == "fail":
        return result, {}
    # Stop on unknown issues and cap repeated attempts if a child fails for another reason.
    for _ in range(300):
        if "error" not in result:
            break
        reason = result.get("reason", "")
        path = result.get("path", [])
        if reason == "invalid cover" and isinstance(cover, str) and cover:
            document.setdefault("content", []).append(note("旧封面地址：", cover, "cover", allow_link=True))
            cover = None
            adjustments["legacy_covers_preserved_as_note"] += 1
        elif reason.startswith("超链接地址无效") and path:
            _, _, node = located(path)
            active = [m for m in node.get("marks", []) if m.get("type") == "link"]
            if node.get("type") != "text" or len(active) != 1:
                break
            old = (active[0].get("attrs") or {}).get("href")
            if not isinstance(old, str) or not old:
                break
            left = [m for m in node["marks"] if m is not active[0]]
            if left:
                node["marks"] = left
            else:
                node.pop("marks")
            if old != node["text"]:
                node["text"] += f"（旧链接：{old}）"
            adjustments["legacy_hyperlinks_preserved_as_text"] += 1
        elif reason.startswith("图片地址无效") and path:
            parent, i, node = located(path)
            if node.get("type") != "image":
                break
            attrs = node.get("attrs") or {}
            address = attrs.get("src")
            if not isinstance(address, str) or not address:
                break
            descriptive = " / ".join(v for k in ("alt", "title") if isinstance(v := attrs.get(k), str) and v)
            label = f"旧图片地址（{descriptive}）：" if descriptive else "旧图片地址："
            parent["content"][i] = note(label, address, ".".join(map(str, path)), allow_link=True)
            adjustments["legacy_images_preserved_as_note"] += 1
        else:
            break
        result = validate(document, title, summary, cover, article_type)
    return result, dict(adjustments)
