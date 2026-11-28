package com.arte.app.platform.persistence;

import com.arte.core.enums.MyEnum;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.SingleColumnRowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import javax.sql.DataSource;
import java.beans.PropertyDescriptor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.StringJoiner;

/** SQL access bound to the same physical connection as the synchronous transaction fixtures. */
public final class PlatformFixtureSql {
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate sql;
    private final boolean mysql;

    PlatformFixtureSql(DataSource source, int queryTimeoutSeconds) {
        jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(queryTimeoutSeconds);
        sql = new NamedParameterJdbcTemplate(jdbc);
        mysql = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "MySQL".equals(connection.getMetaData().getDatabaseProductName())));
    }

    public NamedParameterJdbcTemplate sql() {
        return sql;
    }

    public boolean mysql() {
        return mysql;
    }

    public <T> RowMapper<T> rows(Class<T> type) {
        return new BeanPropertyRowMapper<T>(type) {
            @Override
            protected Object getColumnValue(ResultSet row, int index, PropertyDescriptor property) throws SQLException {
                var target = property.getPropertyType();
                if (!target.isEnum()) {
                    return super.getColumnValue(row, index, property);
                }
                for (var candidate : target.getEnumConstants()) {
                    var code = value(candidate);
                    if (code.equals(row.getObject(index, code.getClass()))) {
                        return candidate;
                    }
                }
                return null;
            }
        };
    }

    public <T> RowMapper<T> scalar(Class<T> type) {
        return SingleColumnRowMapper.newInstance(type);
    }

    public Object value(Object value) {
        if (value instanceof MyEnum<?> coded) {
            return coded.getValue();
        }
        return value instanceof Enum<?> enumeration ? enumeration.name() : value;
    }

    public int insert(String table, String[] columns, Object[] values) {
        var names = new StringJoiner(", ");
        var slots = new StringJoiner(", ");
        var args = new ArrayList<Object>();
        for (int index = 0; index < columns.length; index++) {
            if (values[index] != null) {
                names.add(columns[index]);
                slots.add("?");
                args.add(value(values[index]));
            }
        }
        return jdbc.update("INSERT INTO " + table + " (" + names + ") VALUES (" + slots + ")", args.toArray());
    }
}
