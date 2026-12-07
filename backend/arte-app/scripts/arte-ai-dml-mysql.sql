-- App-owned model and assistant seed data for a fresh database. Run after the matching DDL.
SET NAMES utf8mb4;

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
