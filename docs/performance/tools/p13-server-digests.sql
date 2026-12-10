SELECT DIGEST, COUNT_STAR, SUM_TIMER_WAIT, SUM_LOCK_TIME, SUM_ROWS_SENT, SUM_ROWS_EXAMINED,
       SUM_CREATED_TMP_TABLES, SUM_SORT_ROWS, DIGEST_TEXT
FROM performance_schema.events_statements_summary_by_digest
WHERE SCHEMA_NAME = 'arte_test_performance' AND
      (DIGEST_TEXT LIKE '%arte_platform_resource_grant%' OR
       DIGEST_TEXT LIKE '%arte_article_location%' OR DIGEST_TEXT LIKE '%arte_article_document%');
