-- 存量环境手工执行。先停用旧版 AI 图片写入，确认数据库备份可恢复。
-- 仅退役空的 AI 图片分块表。旧分块或对应 db 元数据仍存在时保留现场并报错。
-- 已有业务图片须在升级前另行归档或迁移并读回验收，新应用只读取 local 和 qiniu。

DROP PROCEDURE IF EXISTS arte_ai_retire_image_chunks;
DELIMITER $$
CREATE PROCEDURE arte_ai_retire_image_chunks()
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = 'arte_ai_image_chunk'
    ) THEN
        IF EXISTS (SELECT 1 FROM arte_ai_image_chunk LIMIT 1) THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Legacy AI image chunks still contain data';
        END IF;
    END IF;

    IF EXISTS (SELECT 1 FROM arte_ai_image WHERE backend = 'db' LIMIT 1) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Legacy AI image metadata still uses db storage';
    END IF;

    DROP TABLE IF EXISTS arte_ai_image_chunk;
END$$
DELIMITER ;
CALL arte_ai_retire_image_chunks();
DROP PROCEDURE arte_ai_retire_image_chunks;
