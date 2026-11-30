package com.arte.app.platform.persistence;

import com.arte.app.platform.fixture.FixtureDatabase;
import com.arte.app.platform.fixture.FixtureSql;
import com.arte.article.infrastructure.ArticleSql.RowMapper;
import com.arte.core.enums.MyEnum;
import io.r2dbc.spi.Readable;
import org.springframework.r2dbc.core.BeanPropertyRowMapper;

import java.util.ArrayList;
import java.util.StringJoiner;

/**
 * R2DBC mappings for the retained synchronous platform test contracts.
 */
public final class PlatformFixtureSql {
    private final FixtureSql sql;
    private final boolean mysql;

    PlatformFixtureSql(FixtureDatabase source) {
        sql = new FixtureSql(source);
        mysql = source.mysql();
    }

    public FixtureSql sql() {
        return sql;
    }

    public boolean mysql() {
        return mysql;
    }

    public <T> RowMapper<T> rows(Class<T> type) {
        return FixtureSql.mapping(new BeanPropertyRowMapper<T>(type) {
            @Override
            protected Object getItemValue(Readable row, int index, Class<?> target) {
                if (!target.isEnum()) {
                    return super.getItemValue(row, index, target);
                }
                for (var candidate : target.getEnumConstants()) {
                    var code = value(candidate);
                    if (code.equals(row.get(index, code.getClass()))) {
                        return candidate;
                    }
                }
                return null;
            }
        });
    }

    public <T> RowMapper<T> scalar(Class<T> type) {
        return (row, index) -> row.getObject(1, type);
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
        return sql.update("INSERT INTO " + table + " (" + names + ") VALUES (" + slots + ")", args.toArray());
    }
}
