SELECT UTC_TIMESTAMP(6) AS sampled_at,
       waiter.OBJECT_NAME AS wait_table, waiter.INDEX_NAME AS wait_index,
       waiter.LOCK_TYPE AS lock_type, waiter.LOCK_MODE AS requested_mode, blocker.LOCK_MODE AS blocking_mode,
       wt.PROCESSLIST_ID AS waiting_connection, bt.PROCESSLIST_ID AS blocking_connection,
       waiter.LOCK_DATA = blocker.LOCK_DATA AS same_record,
       esw.DIGEST_TEXT AS waiting_sql, esb.DIGEST_TEXT AS blocking_sql
FROM performance_schema.data_lock_waits wait
JOIN performance_schema.data_locks waiter ON waiter.ENGINE_LOCK_ID = wait.REQUESTING_ENGINE_LOCK_ID
JOIN performance_schema.data_locks blocker ON blocker.ENGINE_LOCK_ID = wait.BLOCKING_ENGINE_LOCK_ID
JOIN performance_schema.threads wt ON wt.THREAD_ID = wait.REQUESTING_THREAD_ID
JOIN performance_schema.threads bt ON bt.THREAD_ID = wait.BLOCKING_THREAD_ID
LEFT JOIN performance_schema.events_statements_current esw ON esw.THREAD_ID = wt.THREAD_ID
LEFT JOIN performance_schema.events_statements_current esb ON esb.THREAD_ID = bt.THREAD_ID
WHERE waiter.OBJECT_SCHEMA = 'arte_test_performance';
