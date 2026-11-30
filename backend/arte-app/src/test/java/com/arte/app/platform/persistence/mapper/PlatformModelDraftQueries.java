package com.arte.app.platform.persistence.mapper;

import com.arte.app.platform.fixture.FixtureSql;
import com.arte.app.platform.fixture.SqlArguments;
import com.arte.app.platform.persistence.PlatformFixtureSql;
import org.springframework.dao.support.DataAccessUtils;

/**
 * SQL mappings used by the platform transaction tests.
 */
public class PlatformModelDraftQueries {
    private final PlatformFixtureSql queries;

    public PlatformModelDraftQueries(PlatformFixtureSql queries) {
        this.queries = queries;
    }

    public record Row(long version, String payload) {
    }

    public Row draft(String key) {
        var args = new SqlArguments();
        args.addValue("key", queries.value(key));
        String statement = "SELECT version,payload FROM arte_ai_model_draft WHERE resource_key=:key FOR UPDATE";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, FixtureSql.mapping(new org.springframework.r2dbc.core.DataClassRowMapper<>(Row.class))));
    }

    public int insertDraft(String key, long version, String payload) {
        var args = new SqlArguments();
        args.addValue("key", queries.value(key));
        args.addValue("version", queries.value(version));
        args.addValue("payload", queries.value(payload));
        String statement = "INSERT INTO arte_ai_model_draft(resource_key,version,payload) VALUES(:key,:version,:payload)";
        return queries.sql().update(statement, args);
    }

    public int replaceDraft(String key, long expected, long version, String payload) {
        var args = new SqlArguments();
        args.addValue("version", queries.value(version));
        args.addValue("payload", queries.value(payload));
        args.addValue("key", queries.value(key));
        args.addValue("expected", queries.value(expected));
        String statement = "UPDATE arte_ai_model_draft SET version=:version,payload=:payload WHERE resource_key=:key AND version=:expected";
        return queries.sql().update(statement, args);
    }

    public Row credential(String key) {
        var args = new SqlArguments();
        args.addValue("key", queries.value(key));
        String statement = "SELECT version,payload FROM arte_ai_model_credential WHERE resource_key=:key FOR UPDATE";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, FixtureSql.mapping(new org.springframework.r2dbc.core.DataClassRowMapper<>(Row.class))));
    }

    public int insertCredential(String key, long version, String payload) {
        var args = new SqlArguments();
        args.addValue("key", queries.value(key));
        args.addValue("version", queries.value(version));
        args.addValue("payload", queries.value(payload));
        String statement = "INSERT INTO arte_ai_model_credential(resource_key,version,payload) VALUES(:key,:version,:payload)";
        return queries.sql().update(statement, args);
    }

    public int replaceCredential(String key, long expected, long version, String payload) {
        var args = new SqlArguments();
        args.addValue("version", queries.value(version));
        args.addValue("payload", queries.value(payload));
        args.addValue("key", queries.value(key));
        args.addValue("expected", queries.value(expected));
        String statement = "UPDATE arte_ai_model_credential SET version=:version,payload=:payload WHERE resource_key=:key AND version=:expected";
        return queries.sql().update(statement, args);
    }

    public Row validation(String id) {
        var args = new SqlArguments();
        args.addValue("id", queries.value(id));
        String statement = "SELECT version,payload FROM arte_ai_model_validation WHERE id=:id FOR UPDATE";
        return DataAccessUtils.singleResult(queries.sql().query(statement, args, FixtureSql.mapping(new org.springframework.r2dbc.core.DataClassRowMapper<>(Row.class))));
    }

    public int insertValidation(String id, String key, long version, String payload) {
        var args = new SqlArguments();
        args.addValue("id", queries.value(id));
        args.addValue("key", queries.value(key));
        args.addValue("version", queries.value(version));
        args.addValue("payload", queries.value(payload));
        String statement = "INSERT INTO arte_ai_model_validation(id,resource_key,version,payload) VALUES(:id,:key,:version,:payload)";
        return queries.sql().update(statement, args);
    }

    public int replaceValidation(String id, long expected, long version, String payload) {
        var args = new SqlArguments();
        args.addValue("version", queries.value(version));
        args.addValue("payload", queries.value(payload));
        args.addValue("id", queries.value(id));
        args.addValue("expected", queries.value(expected));
        String statement = "UPDATE arte_ai_model_validation SET version=:version,payload=:payload WHERE id=:id AND version=:expected";
        return queries.sql().update(statement, args);
    }
}
