-- 仅查询。已具备生图表的环境可在升级前后执行。全平台视角，请仅向运维人员提供查询结果。
-- 读取调度、原任务和账务摘要，不输出提示词、密钥、链接或完整快照。
WITH observation AS (
    SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01', UTC_TIMESTAMP(3)) DIV 1000 AS now_ms
)
SELECT o.owner_tenant AS tenant_id, o.owner_workspace AS workspace_id, o.invocation_id,
       JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.state')) AS local_state,
       JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.error.code')) AS error_code,
       t.phase AS remote_phase, t.reported_images, t.save_until AS save_until_utc_ms,
       CASE
           WHEN o.finished = 1 OR o.delivered = 1 THEN 'FINISHED'
           WHEN JSON_UNQUOTE(JSON_EXTRACT(i.workspace_snapshot, '$.body.state'))
               IN ('SUCCEEDED','FAILED','CANCELLED','TIMED_OUT','INTERRUPTED','UNKNOWN') THEN 'TERMINAL_PENDING_ACK'
           WHEN t.phase = 'SUCCEEDED' AND t.save_until <= n.now_ms THEN 'SAVE_EXPIRED'
           WHEN o.queue_pending = 1 AND o.queue_deadline <= n.now_ms THEN 'QUEUE_EXPIRED'
           WHEN o.worker_id IS NOT NULL AND o.lease_until > n.now_ms THEN 'CLAIMED'
           WHEN o.lease_until > n.now_ms THEN 'DEFERRED'
           ELSE 'READY'
       END AS dispatch_status,
       o.lease_until AS next_claim_utc_ms,
       JSON_UNQUOTE(JSON_EXTRACT(r.workspace_snapshot, '$.body.state')) AS reservation_state,
       (SELECT COUNT(*) FROM arte_ai_settlement s WHERE s.reservation_key = r.id_key) AS settlement_records,
       (SELECT JSON_EXTRACT(s.workspace_snapshot, '$.body.charge') FROM arte_ai_settlement s
         WHERE s.reservation_key = r.id_key
         ORDER BY CAST(JSON_EXTRACT(s.result_snapshot, '$.body.version') AS UNSIGNED) DESC LIMIT 1) AS latest_charge
FROM arte_ai_outbox o
JOIN arte_ai_invocation i ON i.id_key = o.invocation_key
CROSS JOIN observation n
LEFT JOIN arte_ai_media_remote_task t ON t.invocation_key = o.invocation_key
LEFT JOIN arte_ai_reservation r ON r.invocation_key = o.invocation_key
WHERE o.kind = 'DISPATCH' AND o.work_class = 'MEDIA'
ORDER BY o.finished, o.delivered, o.queued_at DESC
LIMIT 200;
