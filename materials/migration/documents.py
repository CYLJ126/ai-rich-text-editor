"""Legacy Tiptap normalization. The target application decides validity."""
import collections
import json
import uuid

EMPTY_DOCUMENT = {"type": "doc", "content": [{"type": "paragraph"}]}


def normalize(legacy, article_id, schema, drop_comments, url_overrides=None):
    document = json.loads(legacy) if isinstance(legacy, str) else legacy
    edits = collections.Counter()
    seen_ids = set()
    url_overrides = url_overrides or {}
    used_urls = set()

    def replace_urls(attrs, allowed):
        for key in allowed:
            old = attrs.get(key)
            if isinstance(old, str) and old in url_overrides:
                attrs[key] = url_overrides[old]
                used_urls.add(old)
                edits["configured_url_replacements"] += 1

    def visit(node, position):
        if not isinstance(node, dict):
            raise ValueError("Non-object document node")
        node_type = node.get("type")
        if node_type == "mention":
            attrs = node.get("attrs") or {}
            label = attrs.get("label") or attrs.get("id")
            if not isinstance(label, str) or not label:
                raise ValueError(f"Legacy mention has no display value at {position}")
            prefix = attrs.get("mentionSuggestionChar") or "@"
            node.clear()
            node.update(type="text", text=prefix + label)
            edits["legacy_mentions_to_text"] += 1
            node_type = "text"
        attrs = node.get("attrs") or {}
        if attrs.get("attachmentId") or attrs.get("canvasId") or attrs.get("canvasVersionId"):
            raise ValueError(f"Stored attachment or versioned canvas requires a separate adapter at {position}")
        migrated_id = False
        if "id" in attrs and node_type in schema["nodeIdTypes"]:
            old_id = attrs.pop("id")
            if attrs.get("nodeId") is None and old_id is not None:
                attrs["nodeId"] = old_id
                migrated_id = True
                edits["legacy_node_ids_preserved"] += 1
        elif node_type in {"hardBreak", "inlineMath"} and "id" in attrs:
            attrs.pop("id")
            edits["legacy_inline_ids_removed"] += 1
        if node_type == "codeBlock" and "language" in attrs and attrs["language"] is None:
            attrs.pop("language")
            edits["legacy_code_languages_defaulted"] += 1
        if node_type == "orderedList" and "start" in attrs and attrs["start"] is None:
            attrs.pop("start")
            edits["legacy_list_starts_defaulted"] += 1
        if node_type == "youtube":
            for field in ("start", "width", "height"):
                value = attrs.get(field)
                if isinstance(value, str) and value.isascii() and value.isdecimal() and len(value) <= 10:
                    attrs[field] = int(value)
                    edits["legacy_youtube_numbers_normalized"] += 1
        if node_type in {"tableCell", "tableHeader"} and isinstance(attrs.get("colwidth"), list):
            widths = attrs["colwidth"]
            if widths and all(type(width) is int and width >= 0 for width in widths) and 0 in widths:
                attrs["colwidth"] = [width or 25 for width in widths] if any(widths) else None
                edits["legacy_auto_column_widths_normalized"] += 1
        if node_type == "canvasBlock":
            for field in ("aiModelId", "aiModelName", "aiConversationId"):
                if field in attrs:
                    attrs.pop(field)
                    edits["retired_canvas_ai_fields_removed"] += 1
            if isinstance(attrs.get("schemaVersion"), str) and attrs["schemaVersion"].isdigit():
                attrs["schemaVersion"] = int(attrs["schemaVersion"])
                edits["legacy_canvas_versions_normalized"] += 1
            if attrs.get("preview") and attrs.get("sourceUrl") and not attrs.get("canvasVersionId"):
                attrs["preview"] = ""
                edits["legacy_derived_canvas_previews_removed"] += 1
        replace_urls(attrs, [key for key, shape in schema["nodes"].get(node_type, {}).get("attrs", {}).items()
                             if shape.get("valueType") == "mediaUrl"])
        if node_type in schema["nodeIdTypes"]:
            attrs = node.setdefault("attrs", {})
            if attrs is None:
                node["attrs"] = attrs = {}
            old = attrs.get("nodeId")
            if old is None:
                attrs["nodeId"] = str(uuid.uuid5(uuid.NAMESPACE_URL, f"{article_id}/node/{position}"))
                edits["node_ids_added"] += 1
            elif isinstance(old, str) and old in seen_ids:
                if migrated_id:
                    attrs["nodeId"] = str(uuid.uuid5(uuid.NAMESPACE_URL, f"{article_id}/duplicate/{position}"))
                    edits["duplicate_legacy_node_ids_renumbered"] += 1
                else:
                    raise ValueError(f"Duplicate nodeId at {position}")
            if isinstance(attrs.get("nodeId"), str):
                seen_ids.add(attrs["nodeId"])
        for mark in node.get("marks", []):
            if mark.get("type") == "link":
                attrs = mark.get("attrs")
                if isinstance(attrs, dict):
                    if attrs.get("attachmentId"):
                        raise ValueError(f"Stored link attachment requires a separate adapter at {position}")
                    replace_urls(attrs, ("href",))
                    for key in ("rel", "class"):
                        default = schema["marks"]["link"]["attrs"][key]["default"]
                        if key in attrs and attrs[key] != default:
                            attrs[key] = default
                            edits[f"legacy_link_{key}_normalized"] += 1
        if drop_comments and "marks" in node:
            filtered = [mark for mark in node["marks"] if mark.get("type") != "comments"]
            edits["legacy_comment_marks_removed"] += len(node["marks"]) - len(filtered)
            if filtered:
                node["marks"] = filtered
            else:
                node.pop("marks")
        if any(mark.get("type") == "code" for mark in node.get("marks", [])) and len(node["marks"]) > 1:
            safe_style_mark = {"bold", "italic", "strike", "underline", "textStyle", "subscript", "superscript"}
            if all(mark.get("type") in safe_style_mark | {"code"} for mark in node["marks"]):
                edits["legacy_styles_on_code_removed"] += len(node["marks"]) - 1
                node["marks"] = [mark for mark in node["marks"] if mark.get("type") == "code"]
        for i, child in enumerate(node.get("content", []), 1):
            visit(child, f"{position}.{i}" if position else str(i))

    visit(document, "")
    if url_overrides.keys() - used_urls:
        raise ValueError("Configured source URL was not found in this article")
    return document, dict(edits)
