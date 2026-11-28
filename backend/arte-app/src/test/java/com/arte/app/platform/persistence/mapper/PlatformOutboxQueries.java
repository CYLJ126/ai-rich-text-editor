package com.arte.app.platform.persistence.mapper;

import com.arte.app.pojo.platform.PlatformOutboxDto;

import java.time.LocalDateTime;
import java.util.List;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/** JDBC queries used by the platform transaction tests. */
public class PlatformOutboxQueries {
    private final PlatformFixtureSql queries;

    public PlatformOutboxQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public int insertEvent(PlatformOutboxDto row) {
        var args = new MapSqlParameterSource();
        args.addValue("row_id", queries.value(row.getId()));
        args.addValue("row_eventType", queries.value(row.getEventType()));
        args.addValue("row_event", queries.value(row.getEvent()));
        args.addValue("row_occurredSec", queries.value(row.getOccurredSec()));
        args.addValue("row_occurredNano", queries.value(row.getOccurredNano()));
        String statement = """
                INSERT INTO arte_platform_outbox(id,event_type,event,occurred_sec,occurred_nano,state,attempts,available_at)
                VALUES(:row_id,:row_eventType,:row_event,:row_occurredSec,:row_occurredNano,0,0,CURRENT_TIMESTAMP)
                """;
        return queries.sql().update(statement, args);
    }

    public PlatformOutboxDto selectCurrent(String id) {
        var args = new MapSqlParameterSource();
        args.addValue("id", queries.value(id));
        String statement = "SELECT * FROM arte_platform_outbox WHERE id=:id FOR UPDATE";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.rows(PlatformOutboxDto.class)));
    }

    public LocalDateTime databaseTime() {
        var args = new MapSqlParameterSource();
        String statement = "SELECT CURRENT_TIMESTAMP";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, queries.scalar(LocalDateTime.class)));
    }

    public List<PlatformOutboxDto> claimReady(int limit) {
        var args = new MapSqlParameterSource();
        args.addValue("limit", queries.value(limit));
        String statement = """
                SELECT * FROM arte_platform_outbox WHERE available_at<=CURRENT_TIMESTAMP ORDER BY available_at,id LIMIT :limit
                FOR UPDATE SKIP LOCKED
                """;
        return queries.sql().query(statement, args, queries.rows(PlatformOutboxDto.class));
    }

    public int lease(String id, String token, LocalDateTime until) {
        var args = new MapSqlParameterSource();
        args.addValue("token", queries.value(token));
        args.addValue("until", queries.value(until));
        args.addValue("id", queries.value(id));
        String statement = "UPDATE arte_platform_outbox SET state=1,lease_token=:token,available_at=:until,attempts=attempts+1 WHERE id=:id";
        return queries.sql().update(statement, args);
    }

    public int acknowledge(String id, String token) {
        var args = new MapSqlParameterSource();
        args.addValue("id", queries.value(id));
        args.addValue("token", queries.value(token));
        String statement = """
                UPDATE arte_platform_outbox SET state=2,lease_token=NULL,available_at=NULL,published_at=CURRENT_TIMESTAMP WHERE
                id=:id AND state=1 AND lease_token=:token
                """;
        return queries.sql().update(statement, args);
    }

    public int retry(String id, String token, LocalDateTime availableAt) {
        var args = new MapSqlParameterSource();
        args.addValue("availableAt", queries.value(availableAt));
        args.addValue("id", queries.value(id));
        args.addValue("token", queries.value(token));
        String statement = """
                UPDATE arte_platform_outbox SET state=0,lease_token=NULL,available_at=:availableAt WHERE id=:id AND state=1 AND
                lease_token=:token
                """;
        return queries.sql().update(statement, args);
    }

    public int insert(PlatformOutboxDto row) {
        return queries.insert("arte_platform_outbox",
                new String[]{"id", "event_type", "event", "occurred_sec", "occurred_nano", "state", "attempts",
                "available_at", "lease_token", "published_at"},
                new Object[]{row.getId(), row.getEventType(), row.getEvent(), row.getOccurredSec(),
                row.getOccurredNano(), row.getState(), row.getAttempts(), row.getAvailableAt(), row.getLeaseToken(),
                row.getPublishedAt()});
    }

    public PlatformOutboxDto selectById(String id) {
        return DataAccessUtils.singleResult(queries.sql().query("SELECT * FROM arte_platform_outbox WHERE id = :id",
                new MapSqlParameterSource("id", id), queries.rows(PlatformOutboxDto.class)));
    }

    public int updateById(PlatformOutboxDto row) {
        return queries.sql().update("""
                UPDATE arte_platform_outbox SET state=:state, available_at=:availableAt,
                lease_token=:leaseToken, published_at=:publishedAt WHERE id=:id
                """,
                new MapSqlParameterSource("id", row.getId()).addValue("state", row.getState())
                        .addValue("availableAt", row.getAvailableAt()).addValue("leaseToken", row.getLeaseToken())
                        .addValue("publishedAt", row.getPublishedAt()));
    }
}
