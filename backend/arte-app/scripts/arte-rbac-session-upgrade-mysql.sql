-- Run against the selected ARTE schema using mysql without --force, after draining old writers.
-- MySQL DDL commits independently. A rerun validates completed changes before applying the rest.
DROP PROCEDURE IF EXISTS arte_upgrade_rbac_sessions;
DELIMITER $$
CREATE PROCEDURE arte_upgrade_rbac_sessions()
BEGIN
    DECLARE epoch_exists BOOLEAN;
    DECLARE details_exists BOOLEAN;
    DECLARE constraint_exists BOOLEAN;

    IF (SELECT COUNT(*) FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE' AND ENGINE = 'InnoDB'
          AND TABLE_NAME IN ('arte_rbac_user', 'arte_platform_audit')) <> 2 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Expected the ARTE account and audit InnoDB tables';
    END IF;

    SELECT EXISTS (SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'arte_rbac_user' AND COLUMN_NAME = 'security_epoch') INTO epoch_exists;
    SELECT EXISTS (SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'arte_platform_audit' AND COLUMN_NAME = 'details') INTO details_exists;
    SELECT EXISTS (SELECT 1 FROM information_schema.TABLE_CONSTRAINTS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'arte_rbac_user'
          AND CONSTRAINT_NAME = 'chk_rbac_user_security_epoch') INTO constraint_exists;

    IF epoch_exists THEN
        IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'arte_rbac_user' AND COLUMN_NAME = 'security_epoch'
              AND COLUMN_TYPE = 'bigint' AND IS_NULLABLE = 'NO' AND COLUMN_DEFAULT = '0' AND EXTRA = '') THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Unexpected arte_rbac_user.security_epoch definition';
        END IF;
        IF EXISTS (SELECT 1 FROM arte_rbac_user WHERE security_epoch < 0) THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Negative account security epoch';
        END IF;
    END IF;
    IF details_exists AND NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'arte_platform_audit' AND COLUMN_NAME = 'details'
          AND DATA_TYPE = 'json' AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL AND EXTRA = '') THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Unexpected arte_platform_audit.details definition';
    END IF;
    IF constraint_exists AND NOT EXISTS (SELECT 1 FROM information_schema.TABLE_CONSTRAINTS tc
        JOIN information_schema.CHECK_CONSTRAINTS cc USING (CONSTRAINT_SCHEMA, CONSTRAINT_NAME)
        WHERE tc.TABLE_SCHEMA = DATABASE() AND tc.TABLE_NAME = 'arte_rbac_user'
          AND tc.CONSTRAINT_NAME = 'chk_rbac_user_security_epoch' AND tc.ENFORCED = 'YES'
          AND REGEXP_REPLACE(cc.CHECK_CLAUSE, '[[:space:]`()]+', '') = 'security_epoch>=0') THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Unexpected account security epoch constraint';
    END IF;

    IF NOT epoch_exists THEN
        ALTER TABLE arte_rbac_user ADD COLUMN security_epoch BIGINT NOT NULL DEFAULT 0 COMMENT '账号安全事件代次';
    END IF;
    IF NOT constraint_exists THEN
        ALTER TABLE arte_rbac_user ADD CONSTRAINT chk_rbac_user_security_epoch CHECK (security_epoch >= 0);
    END IF;
    IF NOT details_exists THEN
        ALTER TABLE arte_platform_audit ADD COLUMN details JSON NULL COMMENT '操作类型定义的结构化详情';
    END IF;
END$$
DELIMITER ;
CALL arte_upgrade_rbac_sessions();
DROP PROCEDURE arte_upgrade_rbac_sessions;
