-- App-owned model and assistant seed data for a fresh database. Run after the matching DDL.
SET NAMES utf8mb4;

START TRANSACTION;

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
