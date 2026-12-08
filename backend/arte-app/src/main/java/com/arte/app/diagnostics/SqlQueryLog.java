package com.arte.app.diagnostics;

import com.arte.core.diagnostics.RequestObservation;
import io.r2dbc.proxy.core.*;
import io.r2dbc.proxy.listener.ProxyExecutionListener;
import io.r2dbc.spi.Parameter;
import io.r2dbc.spi.R2dbcException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.util.context.ContextView;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * 监听 R2DBC 查询执行，记录起止时间、耗时、执行结果与脱敏后的绑定参数。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/08 21:28 ✾
 */
final class SqlQueryLog implements ProxyExecutionListener {

    private static final Logger LOG = LoggerFactory.getLogger(SqlQueryLog.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String MASKED = "<masked>";
    private static final int MAX_STATEMENTS = 8;
    private static final int MAX_BIND_SETS = 4;
    private static final int MAX_BINDINGS_PER_SET = 24;
    private final SqlQueryLogConfiguration.Settings settings;
    private final AtomicLong queryIds = new AtomicLong();

    SqlQueryLog(SqlQueryLogConfiguration.Settings settings) {
        this.settings = settings;
    }

    @Override
    public void beforeQuery(QueryExecutionInfo info) {
        if (!LOG.isInfoEnabled()) return;

        var context = info.getValueStore().get(ContextView.class, ContextView.class);
        String traceId = context == null ? null : RequestObservation.traceId(context);
        if (settings.traceId() != null && !settings.traceId().isBlank() && !settings.traceId().equals(traceId)) return;

        info.getValueStore().put(QueryStart.class, new QueryStart(Instant.now(), traceId));
    }

    @Override
    public void afterQuery(QueryExecutionInfo info) {
        var endedAt = Instant.now();
        var start = (QueryStart) info.getValueStore().remove(QueryStart.class);
        if (start == null) return;

        var duration = info.getExecuteDuration();
        if (info.isSuccess() && duration.compareTo(settings.slowThreshold()) < 0) return;

        var cause = info.getThrowable();
        String status = cause != null ? "ERROR" : info.isSuccess() ? "SUCCESS" : "INCOMPLETE";
        var queries = info.getQueries();
        var event = new QueryEvent("SQL_QUERY", queryIds.incrementAndGet(), start.traceId(),
                info.getConnectionInfo().getConnectionId(), start.at().toString(), endedAt.toString(),
                duration.toNanos() / 1_000_000.0, status,
                cause == null ? null : cause.getClass().getSimpleName(),
                cause instanceof R2dbcException error ? error.getSqlState() : null,
                queries.size(), queries.stream().limit(MAX_STATEMENTS).map(this::statement).toList());
        LOG.info("{}", JSON.writeValueAsString(event));
    }

    private Statement statement(QueryInfo query) {
        String sql = query.getQuery();
        boolean allowValues = settings.logBindValues() && sql.equals(settings.bindValueSql());
        var bindSets = query.getBindingsList();
        return new Statement(truncate(sql, 2048), bindSets.size(),
                bindSets.stream().limit(MAX_BIND_SETS).map(set -> bindings(set, allowValues)).toList());
    }

    private BindSet bindings(Bindings bindings, boolean allowValues) {
        var indexed = bindings.getIndexBindings();
        var named = bindings.getNamedBindings();
        return new BindSet(indexed.size() + named.size(), Stream.concat(indexed.stream(), named.stream())
                .limit(MAX_BINDINGS_PER_SET).map(binding -> boundParameter(binding, allowValues)).toList());
    }

    private BoundParameter boundParameter(Binding binding, boolean allowValues) {
        Object key = binding.getKey();
        Object value = allowValues && key instanceof Integer index && settings.bindValueIndexes().contains(index)
                ? safeValue(binding.getBoundValue()) : MASKED;
        return new BoundParameter(key, value);
    }

    private static Object safeValue(BoundValue bound) {
        if (bound.isNull()) return null;

        Object value = bound.getValue();
        if (value instanceof Parameter parameter) value = parameter.getValue();
        return switch (value) {
            case null -> null;
            case String text -> truncate(text, 128);
            case Boolean bool -> bool;
            case Byte number -> number;
            case Short number -> number;
            case Integer number -> number;
            case Long number -> number;
            default -> MASKED;
        };
    }

    private static String truncate(String value, int limit) {
        return value.length() <= limit ? value : value.substring(0, limit) + "…";
    }

    private record QueryStart(Instant at, String traceId) {
    }

    private record QueryEvent(String event, long queryId, String traceId, String proxyConnectionId,
                              String startedAt, String endedAt, double executeMs, String status,
                              String errorType, String sqlState, int statementCount, List<Statement> statements) {
    }

    private record Statement(String sql, int bindSetCount, List<BindSet> bindSets) {
    }

    private record BindSet(int parameterCount, List<BoundParameter> parameters) {
    }

    private record BoundParameter(Object key, Object value) {
    }
}
