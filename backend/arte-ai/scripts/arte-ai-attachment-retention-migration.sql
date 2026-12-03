-- 历史附件回收。可在停写升级时重复执行。
SET @arte_retention_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE()
        AND table_name = 'arte_ai_image' AND column_name = 'unreferenced_at'
), 'SELECT 1',
   'ALTER TABLE arte_ai_image ADD COLUMN unreferenced_at BIGINT NULL COMMENT ''最后有效引用退役且在途保护结束后登记的回收起算时间，UTC Unix 毫秒'' AFTER purge_at');
PREPARE arte_retention_stmt FROM @arte_retention_ddl;
EXECUTE arte_retention_stmt;
DEALLOCATE PREPARE arte_retention_stmt;

SET @arte_retention_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE()
        AND table_name = 'arte_ai_image' AND column_name = 'retention_holds'
), 'SELECT 1',
   'ALTER TABLE arte_ai_image ADD COLUMN retention_holds JSON NULL COMMENT ''最后引用退役时正在执行或待受理的调用 ID 哈希，进入物理回收后清空'' AFTER unreferenced_at');
PREPARE arte_retention_stmt FROM @arte_retention_ddl;
EXECUTE arte_retention_stmt;
DEALLOCATE PREPARE arte_retention_stmt;

-- 接管升级前已记录引用退役但尚未回收的附件。Worker 仍按当前引用和在途状态复核。
UPDATE arte_ai_image i JOIN arte_ai_conversation c ON c.id_key = i.conversation_key
SET i.purge_at = COALESCE(i.purge_at, CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000 AS SIGNED)),
    i.retention_holds = JSON_ARRAY(c.active_invocation, c.active_media_invocation,
        (SELECT pending.execution_key FROM arte_ai_chat_command pending WHERE pending.active_key = c.id_key))
WHERE i.state = 'BOUND' AND i.retention_holds IS NULL AND i.purpose IN ('UPLOAD', 'GENERATED')
  AND EXISTS (SELECT 1 FROM arte_ai_image_link l WHERE l.artifact_id = i.artifact_id
      AND l.content_version = i.content_version AND l.retired_at IS NOT NULL)
  AND NOT EXISTS (SELECT 1 FROM arte_ai_image_link l
      WHERE l.artifact_id IN (i.artifact_id, i.derivative_id) AND l.retired_at IS NULL);

SET @arte_retention_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.statistics WHERE table_schema = DATABASE()
        AND table_name = 'arte_ai_image' AND index_name = 'idx_ai_image_retention'
), 'SELECT 1', 'ALTER TABLE arte_ai_image ADD INDEX idx_ai_image_retention (purged_at, unreferenced_at)');
PREPARE arte_retention_stmt FROM @arte_retention_ddl;
EXECUTE arte_retention_stmt;
DEALLOCATE PREPARE arte_retention_stmt;
