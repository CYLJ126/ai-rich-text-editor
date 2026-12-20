-- App-owned model and assistant seed data for a fresh database. Run after the matching DDL.
SET NAMES utf8mb4;

START TRANSACTION;

-- section: default-tool-publication
-- 仅预置发布清单；发布与审计由后端发现固定版本后提交。
SET
@tool_seed_digest = REPEAT('0', 64);
SET
@tool_seed_article_plan = JSON_OBJECT(
    'target', JSON_OBJECT(
        'scope', JSON_OBJECT('tenantId', 'example-tenant', 'workspaceId', 'example-space'),
        'articleId', 'example-article'),
    'base', JSON_OBJECT('articleVersion', 1, 'revisionNo', 1),
    'baseDigest', @tool_seed_digest,
    'schemaVersion', 'article-tiptap-v1',
    'operations', JSON_ARRAY(JSON_OBJECT(
        'id', 'example-edit', 'operation', 'REPLACE_NODE', 'nodeId', 'example-node',
        'expectedDigest', @tool_seed_digest, 'format', 'TEXT', 'fragment', '预览替换段落')));

INSERT INTO arte_ai_tool_publication_seed (tool_id, tool_version, review)
VALUES ('text.countCodePoints', 'v1', JSON_OBJECT(
        'examples',
        JSON_ARRAY(JSON_OBJECT('input', JSON_OBJECT('text', 'A😀中'), 'output', JSON_OBJECT('codePoints', 3))),
        'riskEvidence', '本地按 Unicode 码点计数，仅处理请求文本，无外部调用或资源写入。',
        'minimumApproval', 'NONE')),
       ('article.v1.prepare_edit', 'v1', JSON_OBJECT(
               'examples', JSON_ARRAY(JSON_OBJECT(
                       'input', JSON_OBJECT('planJson', CAST(@tool_seed_article_plan AS CHAR CHARACTER SET utf8mb4)),
                       'output',
                       JSON_OBJECT('confirmationDigest', @tool_seed_digest, 'candidateDigest', @tool_seed_digest,
                                   'affectedNodes', JSON_ARRAY('example-node')))),
               'riskEvidence',
               '在当前执行空间内核对文章读取权限和固定版本，生成只读预览。保存正文使用独立的编辑确认入口。',
               'minimumApproval', 'NONE')),
       ('workspace.updateDetails', 'v1', JSON_OBJECT(
               'examples', JSON_ARRAY(JSON_OBJECT(
                       'input', JSON_OBJECT('expectedVersion', '1', 'name', '示例空间', 'description', '示例说明'),
                       'output', JSON_OBJECT('workspaceId', 'example-space', 'name', '示例空间', 'version', '2',
                                             'operationId', 'example-operation'))),
               'riskEvidence', '会修改当前工作空间的名称和说明。执行时重新核对空间管理权限、资源版本及请求人本人确认。',
               'idempotencyEvidence', '从原调用 ID 派生固定领域操作键。同一操作键与请求摘要复用工作空间更新命令回执。',
               'minimumApproval', 'REQUESTER_CONFIRMATION')),
       ('modelscope.bing_search', '1.0.1', JSON_OBJECT(
               'examples', JSON_ARRAY(JSON_OBJECT(
                       'input', JSON_OBJECT('query', 'ARTE 文档', 'count', 1),
                       'output', JSON_OBJECT('query', 'ARTE 文档', 'results', JSON_ARRAY(), 'totalResults', 0))),
               'riskEvidence',
               '关键词会发送到部署代码登记的 ModelScope MCP 服务，返回公开网页信息。该工具不写入业务资源。',
               'minimumApproval', 'NONE')) ON DUPLICATE KEY
UPDATE review = arte_ai_tool_publication_seed.review;

-- section: model-egress-policy
-- Fresh installations allow these exact HTTPS API origins. Preserve any existing policy.
INSERT INTO arte_ai_model_egress_policy (id, version, payload)
SELECT 1,
       0,
       JSON_ARRAY(
               'https://api.anthropic.com',
               'https://api.deepseek.com',
               'https://api.groq.com',
               'https://api.minimax.cn',
               'https://api.minimax.io',
               'https://api.mistral.ai',
               'https://api.moonshot.cn',
               'https://api.openai.com',
               'https://api.qnaigc.com',
               'https://api.siliconflow.cn',
               'https://api.x.ai',
               'https://ark.cn-beijing.volces.com',
               'https://dashscope-intl.aliyuncs.com',
               'https://dashscope.aliyuncs.com',
               'https://generativelanguage.googleapis.com',
               'https://maas.qianwenaiapi.com',
               'https://open.bigmodel.cn',
               'https://openrouter.ai'
       ) WHERE NOT EXISTS (SELECT 1 FROM arte_ai_model_egress_policy WHERE id = 1);

-- section: reviewed-model-catalog
-- Seed only with a new egress policy and an untouched catalog. No credentials or runtime bindings.
-- Text prices are per million tokens. DeepSeek uses peak uncached rates; Sol uses Standard long-context rates.
-- Qwen images are priced per 1024x1024 output. Flare reserves for up to 10,000 input and 10,000 output tokens.
INSERT INTO arte_ai_control_revision (version, payload, published_by, published_at)
SELECT 1,
       REPLACE('{
         "capabilities": [],
         "bindings": [],
         "connections": [
           {
             "definition": {"type": "connection", "id": "DeepSeek", "version": "db-v1"},
             "providerId": "deepseek",
             "protocol": {"type": "protocol", "id": "chat-completions-sse", "version": "v1"},
             "endpoint": "https://api.deepseek.com",
             "credential": null, "state": "ENABLED",
             "connectTimeout": "PT5S", "responseTimeout": "PT2M", "maxResponseBytes": 1048576
           },
           {
             "definition": {"type": "connection", "id": "qwen-chat", "version": "db-v1"},
             "providerId": "qwen",
             "protocol": {"type": "protocol", "id": "chat-completions-sse", "version": "v1"},
             "endpoint": "https://dashscope.aliyuncs.com/compatible-mode/v1",
             "credential": null, "state": "ENABLED",
             "connectTimeout": "PT5S", "responseTimeout": "PT2M", "maxResponseBytes": 1048576
           },
           {
             "definition": {"type": "connection", "id": "qwen4-chat", "version": "db-v1"},
             "providerId": "qwen",
             "protocol": {"type": "protocol", "id": "chat-completions-sse", "version": "v1"},
             "endpoint": "https://maas.qianwenaiapi.com/compatible-mode/v1",
             "credential": null, "state": "ENABLED",
             "connectTimeout": "PT5S", "responseTimeout": "PT2M", "maxResponseBytes": 1048576
           },
           {
             "definition": {"type": "connection", "id": "qwen-image", "version": "db-v1"},
             "providerId": "qwen",
             "protocol": {"type": "protocol", "id": "dashscope-image-http", "version": "v1"},
             "endpoint": "https://dashscope.aliyuncs.com/api/v1",
             "credential": null, "state": "ENABLED",
             "connectTimeout": "PT5S", "responseTimeout": "PT2M", "maxResponseBytes": 1048576
           },
           {
             "definition": {"type": "connection", "id": "openai-chat", "version": "db-v1"},
             "providerId": "openai-compatible",
             "protocol": {"type": "protocol", "id": "openai-responses-sse", "version": "v1"},
             "endpoint": "https://api.openai.com/v1",
             "credential": null, "state": "ENABLED",
             "connectTimeout": "PT5S", "responseTimeout": "PT2M", "maxResponseBytes": 1048576
           },
           {
             "definition": {"type": "connection", "id": "openai-image", "version": "db-v1"},
             "providerId": "openai",
             "protocol": {"type": "protocol", "id": "openai-image-http", "version": "v1"},
             "endpoint": "https://api.openai.com/v1",
             "credential": null, "state": "ENABLED",
             "connectTimeout": "PT5S", "responseTimeout": "PT2M", "maxResponseBytes": 1048576
           }
         ],
         "rates": [
           {
             "definition": {"type": "rate", "id": "reviewed-deepseek-flash", "version": "v1"},
             "inputPerMillion": {"amount": 2, "currency": "CNY"},
             "outputPerMillion": {"amount": 8, "currency": "CNY"}
           },
           {
             "definition": {"type": "rate", "id": "reviewed-deepseek-v4-pro", "version": "v1"},
             "inputPerMillion": {"amount": 9, "currency": "CNY"},
             "outputPerMillion": {"amount": 27, "currency": "CNY"}
           },
           {
             "definition": {"type": "rate", "id": "reviewed-qwen4-max", "version": "v1"},
             "inputPerMillion": {"amount": 10, "currency": "CNY"},
             "outputPerMillion": {"amount": 30, "currency": "CNY"}
           },
           {
             "definition": {"type": "rate", "id": "reviewed-qwen-image-3.0", "version": "v1"},
             "image": {"perImage": {"amount": 0.18, "currency": "CNY"}, "evidence": "alibaba-cn-beijing-2026-12-07-1k"}
           },
           {
             "definition": {"type": "rate", "id": "reviewed-qwen-image-3.0-pro", "version": "v1"},
             "image": {"perImage": {"amount": 0.25, "currency": "CNY"}, "evidence": "alibaba-cn-beijing-2026-12-07-1k"}
           },
           {
             "definition": {"type": "rate", "id": "reviewed-gpt-6.2-sol", "version": "v1"},
             "inputPerMillion": {"amount": 4, "currency": "USD"},
             "outputPerMillion": {"amount": 15, "currency": "USD"}
           },
           {
             "definition": {"type": "rate", "id": "reviewed-gpt-image-2.6-flare", "version": "v1"},
             "image": {"inputPerMillion": {"amount": 5, "currency": "USD"}, "outputPerMillion": {"amount": 30, "currency": "USD"}, "inputBound": 10000, "outputBound": 10000, "evidence": "openai-gpt-image-2.6-flare-2026-12-07"}
           }
         ],
         "legacyGrants": [],
         "legacyBudgets": [],
         "defaults": {"enabled": false, "bindings": [], "budgets": []},
         "disabledConnections": [],
         "reviewedPlans": [
           {
             "planRef": {"type": "model-plan", "id": "reviewed-deepseek-flash", "version": "v1"},
             "displayName": "deepseek-flash",
             "connection": {"type": "connection", "id": "DeepSeek", "version": "db-v1"},
             "remoteModel": "deepseek-flash",
             "features": ["TEXT_INPUT", "STREAMING", "USAGE_REPORTING", "TOOL_CALLS", "THINKING", "IMAGE_INPUT"],
             "contextWindowTokens": 1048576,
             "rate": {"type": "rate", "id": "reviewed-deepseek-flash", "version": "v1"},
             "publishedAt": "@ARTE_SEED_PUBLISHED_AT@",
             "publishedBy": "deployment:initial",
             "catalogRevision": 1
           },
           {
             "planRef": {"type": "model-plan", "id": "reviewed-deepseek-v4-pro", "version": "v1"},
             "displayName": "deepseek-v4-pro",
             "connection": {"type": "connection", "id": "DeepSeek", "version": "db-v1"},
             "remoteModel": "deepseek-v4-pro",
             "features": ["TEXT_INPUT", "STREAMING", "USAGE_REPORTING", "TOOL_CALLS", "THINKING"],
             "contextWindowTokens": 1048576,
             "rate": {"type": "rate", "id": "reviewed-deepseek-v4-pro", "version": "v1"},
             "publishedAt": "@ARTE_SEED_PUBLISHED_AT@",
             "publishedBy": "deployment:initial",
             "catalogRevision": 1
           },
           {
             "planRef": {"type": "model-plan", "id": "reviewed-qwen4-max", "version": "v1"},
             "displayName": "qwen4-max",
             "connection": {"type": "connection", "id": "qwen4-chat", "version": "db-v1"},
             "remoteModel": "qwen4-max",
             "features": ["TEXT_INPUT", "STREAMING", "USAGE_REPORTING", "TOOL_CALLS", "THINKING", "IMAGE_INPUT"],
             "contextWindowTokens": 1000000,
             "rate": {"type": "rate", "id": "reviewed-qwen4-max", "version": "v1"},
             "publishedAt": "@ARTE_SEED_PUBLISHED_AT@",
             "publishedBy": "deployment:initial",
             "catalogRevision": 1
           },
           {
             "planRef": {"type": "model-plan", "id": "reviewed-qwen-image-3.0", "version": "v1"},
             "displayName": "qwen-image-3.0",
             "connection": {"type": "connection", "id": "qwen-image", "version": "db-v1"},
             "remoteModel": "qwen-image-3.0",
             "features": ["TEXT_INPUT", "IMAGE_OUTPUT"],
             "contextWindowTokens": 0,
             "rate": {"type": "rate", "id": "reviewed-qwen-image-3.0", "version": "v1"},
             "publishedAt": "@ARTE_SEED_PUBLISHED_AT@",
             "publishedBy": "deployment:initial",
             "catalogRevision": 1,
             "image": {"size": "1024x1024", "quality": "standard", "outputFormat": "png"}
           },
           {
             "planRef": {"type": "model-plan", "id": "reviewed-qwen-image-3.0-pro", "version": "v1"},
             "displayName": "qwen-image-3.0-pro",
             "connection": {"type": "connection", "id": "qwen-image", "version": "db-v1"},
             "remoteModel": "qwen-image-3.0-pro",
             "features": ["TEXT_INPUT", "IMAGE_OUTPUT"],
             "contextWindowTokens": 0,
             "rate": {"type": "rate", "id": "reviewed-qwen-image-3.0-pro", "version": "v1"},
             "publishedAt": "@ARTE_SEED_PUBLISHED_AT@",
             "publishedBy": "deployment:initial",
             "catalogRevision": 1,
             "image": {"size": "1024x1024", "quality": "standard", "outputFormat": "png"}
           },
           {
             "planRef": {"type": "model-plan", "id": "reviewed-gpt-6.2-sol", "version": "v1"},
             "displayName": "gpt-6.2-sol",
             "connection": {"type": "connection", "id": "openai-chat", "version": "db-v1"},
             "remoteModel": "gpt-6.2-sol",
             "features": ["TEXT_INPUT", "STREAMING", "USAGE_REPORTING"],
             "contextWindowTokens": 1050000,
             "rate": {"type": "rate", "id": "reviewed-gpt-6.2-sol", "version": "v1"},
             "publishedAt": "@ARTE_SEED_PUBLISHED_AT@",
             "publishedBy": "deployment:initial",
             "catalogRevision": 1
           },
           {
             "planRef": {"type": "model-plan", "id": "reviewed-gpt-image-2.6-flare", "version": "v1"},
             "displayName": "gpt-image-2.6-flare",
             "connection": {"type": "connection", "id": "openai-image", "version": "db-v1"},
             "remoteModel": "gpt-image-2.6-flare",
             "features": ["TEXT_INPUT", "IMAGE_OUTPUT"],
             "contextWindowTokens": 0,
             "rate": {"type": "rate", "id": "reviewed-gpt-image-2.6-flare", "version": "v1"},
             "publishedAt": "@ARTE_SEED_PUBLISHED_AT@",
             "publishedBy": "deployment:initial",
             "catalogRevision": 1,
             "image": {"size": "1024x1024", "quality": "standard", "outputFormat": "png"}
           }
         ],
         "disabledModelPlans": [],
         "disabledConnectionVersions": [],
         "enabledConnectionVersions": []
       }', '@ARTE_SEED_PUBLISHED_AT@', DATE_FORMAT(UTC_TIMESTAMP(6), '%Y-%m-%dT%H:%i:%s.%fZ')),
       'deployment:initial',
       CURRENT_TIMESTAMP(6)
FROM arte_ai_control_head
WHERE id = 1
  AND version = 0
  AND ROW_COUNT() = 1
  AND NOT EXISTS (SELECT 1 FROM arte_ai_control_revision);

UPDATE arte_ai_control_head
SET version = 1
WHERE id = 1
  AND version = 0
  AND ROW_COUNT() = 1;

COMMIT;

insert into arte_ai_result_egress_policy (provider_id, version, payload)
select 'qwen', 0, '[]' where not exists (select 1 from arte_ai_result_egress_policy where provider_id = 'qwen');
