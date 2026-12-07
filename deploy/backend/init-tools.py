#!/usr/bin/env python3
"""Publish the four built-in tool presets through the ARTE management API."""
import argparse
import getpass
import json
import os
import sys
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener
from uuid import uuid4


def presets():
    sample_hash = "0" * 64
    article_plan = {
        "target": {"scope": {"tenantId": "example-tenant", "workspaceId": "example-space"}, "articleId": "example-article"},
        "base": {"articleVersion": 1, "revisionNo": 1},
        "baseDigest": sample_hash,
        "schemaVersion": "article-tiptap-v1",
        "operations": [{
            "id": "example-edit", "operation": "REPLACE_NODE", "nodeId": "example-node",
            "expectedDigest": sample_hash, "format": "TEXT", "fragment": "预览替换段落",
        }],
    }
    return (
        ("text.countCodePoints", "v1", {"text": "A😀中"}, {"codePoints": 3},
         "本地按 Unicode 码点计数，仅处理请求文本，无外部调用或资源写入。", "NONE", None),
        ("article.v1.prepare_edit", "v1", {"planJson": json.dumps(article_plan, ensure_ascii=False)},
         {"confirmationDigest": sample_hash, "candidateDigest": sample_hash, "affectedNodes": ["example-node"]},
         "在当前执行空间内核对文章读取权限和固定版本，生成只读预览。保存正文使用独立的编辑确认入口。", "NONE", None),
        ("workspace.updateDetails", "v1", {"expectedVersion": "1", "name": "示例空间", "description": "示例说明"},
         {"workspaceId": "example-space", "name": "示例空间", "version": "2", "operationId": "example-operation"},
         "会修改当前工作空间的名称和说明。执行时重新核对空间管理权限、资源版本及请求人本人确认。",
         "REQUESTER_CONFIRMATION", "从原调用 ID 派生固定领域操作键。同一操作键与请求摘要复用工作空间更新命令回执。"),
        ("modelscope.bing_search", "1.0.1", {"query": "ARTE 文档", "count": 1},
         {"query": "ARTE 文档", "results": [], "totalResults": 0},
         "请求中的关键词会发送到部署代码登记的 ModelScope MCP 服务，返回公开网页的标题、链接和摘要。该工具不写入业务资源。",
         "NONE", None),
    )


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class ToolApi:
    def __init__(self, url, token):
        self.base = url.rstrip("/") + "/arte/ai/tool/"
        self.token = token
        self.client = build_opener(NoRedirect())

    def post(self, endpoint, body, *, command=False, allow_missing=False):
        headers = {"Authorization": f"Bearer {self.token}", "Content-Type": "application/json"}
        if command:
            headers["Idempotency-Key"] = str(uuid4())
        request = Request(self.base + endpoint, data=json.dumps(body).encode(), headers=headers, method="POST")
        try:
            with self.client.open(request, timeout=45) as response:
                envelope = json.load(response)
        except HTTPError as error:
            if allow_missing and error.code == 404:
                return None
            raise RuntimeError(f"{endpoint} 返回 HTTP {error.code}") from None
        except (URLError, TimeoutError):
            raise RuntimeError(f"{endpoint} 连接失败或超时。请重新运行以读取当前状态。") from None
        if not isinstance(envelope, dict) or envelope.get("success") is not True or not isinstance(envelope.get("data"), dict):
            raise RuntimeError(f"{endpoint} 未返回成功结果")
        return envelope["data"]


def current_release(api, scope, tool):
    detail = api.post("getTool", {"scope": scope, "tool": tool, "managed": True}, allow_missing=True)
    if detail is None:
        return None
    entry = detail.get("tool", {})
    release = entry.get("release", {})
    if entry.get("tool") != tool or release.get("tool") != tool:
        raise RuntimeError(f"工具详情引用不匹配：{tool['id']}@{tool['version']}")
    return release


def initialize(api, scope):
    pending = []
    for name, version, sample_input, sample_output, risk, approval, idempotency in presets():
        tool = {"type": "tool", "id": name, "version": version}
        release = current_release(api, scope, tool)
        if release and release.get("state") in {"PUBLISHED", "DEPRECATED", "DISABLED"}:
            print(f"{name}@{version}  保留现有状态 {release['state']}")
            continue
        review = {
            "examples": [{"input": sample_input, "output": sample_output}],
            "riskEvidence": risk,
            "minimumApproval": approval,
        }
        if idempotency:
            review["idempotencyEvidence"] = idempotency
        pending.append((tool, review))

    if not pending:
        return

    refresh = api.post("refreshLocalCatalog", {"scope": scope, "reason": "登记默认工具发布所需的部署目录"}, command=True)
    if refresh.get("nodeDiscoveryHealthy") is not True:
        raise RuntimeError("节点工具发现未就绪")

    publishable = []
    failures = []
    for tool, review in pending:
        label = f"{tool['id']}@{tool['version']}"
        release = current_release(api, scope, tool)
        if release and release.get("state") in {"PUBLISHED", "DEPRECATED", "DISABLED"}:
            print(f"{label}  保留现有状态 {release['state']}")
            continue
        if not release or release.get("state") != "DRAFT" or release.get("version") != "0":
            failures.append(f"{label} 未登记为初始草稿")
            continue
        checked = api.post("validateTool", {"scope": scope, "tool": tool, "review": review})
        if checked.get("valid") is not True:
            issues = ", ".join(map(str, checked.get("issues") or []))
            failures.append(f"{label} 预检失败 {issues}")
            continue
        publishable.append((tool, review, release["version"]))
    if failures:
        raise RuntimeError("；".join(failures))

    for tool, review, version in publishable:
        label = f"{tool['id']}@{tool['version']}"
        receipt = api.post("publishTool", {
            "scope": scope, "tool": tool, "expectedVersion": version,
            "reason": "初始化部署默认工具", "review": review,
        }, command=True)
        release = receipt.get("release") or {}
        if receipt.get("outcome") != "APPLIED" or release.get("tool") != tool or release.get("state") != "PUBLISHED":
            raise RuntimeError(f"{label} 未完成发布，请核对当前状态")
        print(f"{label}  PUBLISHED")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("url", help="ARTE 入口地址，例如 http://localhost:8000")
    parser.add_argument("tenant_id", help="管理员可管理的租户 ID")
    parser.add_argument("workspace_id", help="上述租户内的工作空间 ID")
    args = parser.parse_args()
    url = urlsplit(args.url)
    if url.scheme not in {"http", "https"} or not url.hostname or url.username or url.password or url.query or url.fragment:
        parser.error("URL 必须是 ARTE 的 HTTP(S) 入口地址")
    token = (os.getenv("ARTE_TOOL_INIT_TOKEN") or getpass.getpass("管理员访问令牌（不含 Bearer 前缀）: ")).strip()
    if not token or any(character.isspace() for character in token):
        parser.error("请输入不带空白字符的访问令牌")
    try:
        initialize(ToolApi(args.url, token), {"tenantId": args.tenant_id, "workspaceId": args.workspace_id})
    except (RuntimeError, ValueError) as error:
        print(f"默认工具初始化未完成：{error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
