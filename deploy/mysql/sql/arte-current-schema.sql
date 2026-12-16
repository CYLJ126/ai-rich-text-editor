-- Fresh database baseline. Module DDL is authoritative.
SET NAMES utf8mb4;

SOURCE /arte-schema/app/arte-site-init-mysql.sql;
SOURCE /arte-schema/app/arte-rbac-ddl-mysql.sql;
SOURCE /arte-schema/app/arte-rbac-dml-mysql.sql;
SOURCE /arte-schema/app/arte-platform-ddl-mysql.sql;
SOURCE /arte-schema/app/arte-platform-dml-mysql.sql;
SOURCE /arte-schema/app/arte-ai-ddl-mysql.sql;
SOURCE /arte-schema/app/arte-ai-dml-mysql.sql;

SOURCE /arte-schema/ai/arte-ai-ddl-mysql.sql;
SOURCE /arte-schema/ai/arte-ai-image-upload-migration.sql;
SOURCE /arte-schema/ai/arte-ai-attachment-retention-migration.sql;
SOURCE /arte-schema/ai/arte-ai-search-sync-migration.sql;
SOURCE /arte-schema/ai/arte-ai-action-configuration-migration.sql;
SOURCE /arte-schema/ai/arte-ai-action-preparation-migration.sql;
SOURCE /arte-schema/ai/arte-ai-writing-automation-ac10-mysql.sql;

SOURCE /arte-schema/article/arte-article-ac0-ddl-mysql.sql;
SOURCE /arte-schema/article/arte-article-ac2-ddl-mysql.sql;
SOURCE /arte-schema/article/arte-article-ac3-ddl-mysql.sql;
SOURCE /arte-schema/article/arte-article-ac4-ddl-mysql.sql;
SOURCE /arte-schema/article/arte-article-ac6-ddl-mysql.sql;
SOURCE
/arte-schema/article/arte-article-chat-history-copy-migration-mysql.sql;
SOURCE /arte-schema/article/arte-article-ai-preparation-migration-mysql.sql;
SOURCE /arte-schema/article/arte-article-semantic-search-ddl-mysql.sql;
SOURCE
/arte-schema/article/arte-article-chat-automatic-ddl-mysql.sql;
SOURCE
/arte-schema/article/arte-article-chat-version-index-ddl-mysql.sql;
SOURCE /arte-schema/article/arte-article-ac9-ddl-mysql.sql;
SOURCE /arte-schema/article/arte-article-ac11-canvas-ddl-mysql.sql;
SOURCE /arte-schema/article/arte-article-ac11-b2-canvas-ddl-mysql.sql;
SOURCE /arte-schema/article/arte-article-import-task-ddl-mysql.sql;
