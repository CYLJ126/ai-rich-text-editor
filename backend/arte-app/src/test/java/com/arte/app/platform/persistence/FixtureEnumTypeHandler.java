package com.arte.app.platform.persistence;

import com.arte.core.enums.MyEnum;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** 供数据库对照测试使用，通过领域枚举的值读写数据库。 */
public final class FixtureEnumTypeHandler<E extends Enum<E>> extends BaseTypeHandler<E> {
    private final E[] constants;
    private final Class<?> valueType;

    public FixtureEnumTypeHandler(Class<E> type) {
        this.constants = type.getEnumConstants();
        this.valueType = valueOf(constants[0]).getClass();
    }

    @Override
    public void setNonNullParameter(PreparedStatement statement, int index, E parameter, JdbcType type) throws SQLException {
        if (type == null) {
            statement.setObject(index, valueOf(parameter));
        } else {
            statement.setObject(index, valueOf(parameter), type.TYPE_CODE);
        }
    }

    @Override
    public E getNullableResult(ResultSet result, String column) throws SQLException {
        return decode(result.getObject(column, valueType));
    }

    @Override
    public E getNullableResult(ResultSet result, int index) throws SQLException {
        return decode(result.getObject(index, valueType));
    }

    @Override
    public E getNullableResult(CallableStatement statement, int index) throws SQLException {
        return decode(statement.getObject(index, valueType));
    }

    private E decode(Object value) {
        if (value == null) {
            return null;
        }
        for (E constant : constants) {
            if (valueOf(constant).equals(value)) {
                return constant;
            }
        }
        // Unknown stored codes are unavailable to the identity and permission checks.
        return null;
    }

    private static Object valueOf(Enum<?> constant) {
        return constant instanceof MyEnum<?> value ? value.getValue() : constant.name();
    }
}
