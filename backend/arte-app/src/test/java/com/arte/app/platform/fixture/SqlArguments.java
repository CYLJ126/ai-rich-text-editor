package com.arte.app.platform.fixture;

import java.util.LinkedHashMap;

/**
 * Named test SQL arguments, including nullable fixture values.
 */
public final class SqlArguments extends LinkedHashMap<String, Object> {
    public SqlArguments() {
    }

    public SqlArguments(String name, Object value) {
        put(name, value);
    }

    public SqlArguments addValue(String name, Object value) {
        put(name, value);
        return this;
    }
}
