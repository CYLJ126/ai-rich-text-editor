-- App-owned model and assistant seed data for a fresh database. Run after the matching DDL.
SET NAMES utf8mb4;

-- section: model-egress-policy
-- The initial policy denies all model origins.
INSERT INTO arte_ai_model_egress_policy (id, version, payload)
SELECT 1, 0, '[]' WHERE NOT EXISTS (SELECT 1 FROM arte_ai_model_egress_policy WHERE id = 1);
