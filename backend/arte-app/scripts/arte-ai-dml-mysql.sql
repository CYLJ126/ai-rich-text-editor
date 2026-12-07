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
               'https://open.bigmodel.cn',
               'https://openrouter.ai'
       ) WHERE NOT EXISTS (SELECT 1 FROM arte_ai_model_egress_policy WHERE id = 1);

-- section: reviewed-model-connections
-- Seed only with a new egress policy and an untouched catalog. Connection IDs start at db-v1.
INSERT INTO arte_ai_control_revision (version, payload, published_by, published_at)
SELECT 1,
       '{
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
         "rates": [],
         "legacyGrants": [],
         "legacyBudgets": [],
         "defaults": {"enabled": false, "bindings": [], "budgets": []},
         "disabledConnections": [],
         "reviewedPlans": [],
         "disabledModelPlans": [],
         "disabledConnectionVersions": [],
         "enabledConnectionVersions": []
       }',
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
