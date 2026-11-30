package com.arte.article.infrastructure;

import org.springframework.dao.support.DataAccessUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * SQL operations supplied by the host of the synchronous article services.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 21:22 ✾
 */
public interface ArticleSql {

    int update(String statement, Object... args);

    List<Map<String, Object>> queryForList(String statement, Object... args);

    <T> List<T> query(String statement, RowMapper<T> mapper, Object... args);

    default <T> List<T> queryForList(String statement, Class<T> type, Object... args) {
        return query(statement, (row, index) -> row.getObject(1, type), args);
    }

    default <T> T queryForObject(String statement, Class<T> type, Object... args) {
        return queryForObject(statement, (row, index) -> row.getObject(1, type), args);
    }

    default <T> T queryForObject(String statement, RowMapper<T> mapper, Object... args) {
        return DataAccessUtils.requiredSingleResult(query(statement, mapper, args));
    }

    @FunctionalInterface
    interface RowMapper<T> {
        T map(Row row, int index);
    }

    interface Row {
        <T> T getObject(int position, Class<T> type);

        <T> T getObject(String name, Class<T> type);

        default String getString(String name) {
            return getObject(name, String.class);
        }

        default String getString(int position) {
            return getObject(position, String.class);
        }

        default byte[] getBytes(String name) {
            return getObject(name, byte[].class);
        }

        default byte[] getBytes(int position) {
            return getObject(position, byte[].class);
        }

        default long getLong(String name) {
            Long value = getObject(name, Long.class);
            return value == null ? 0 : value;
        }

        default long getLong(int position) {
            Long value = getObject(position, Long.class);
            return value == null ? 0 : value;
        }

        default int getInt(String name) {
            Integer value = getObject(name, Integer.class);
            return value == null ? 0 : value;
        }

        default int getInt(int position) {
            Integer value = getObject(position, Integer.class);
            return value == null ? 0 : value;
        }

        default boolean getBoolean(String name) {
            return Boolean.TRUE.equals(getObject(name, Boolean.class));
        }

        default boolean getBoolean(int position) {
            return Boolean.TRUE.equals(getObject(position, Boolean.class));
        }

        default Instant instant(String name) {
            LocalDateTime value = getObject(name, LocalDateTime.class);
            return value == null ? null : value.toInstant(ZoneOffset.UTC);
        }

        default Instant instant(int position) {
            LocalDateTime value = getObject(position, LocalDateTime.class);
            return value == null ? null : value.toInstant(ZoneOffset.UTC);
        }
    }
}
