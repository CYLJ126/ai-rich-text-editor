package com.arte.ai.search;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import reactor.core.publisher.Mono;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;

final class SearchSqlProbe implements ConnectionFactory {
    private final ConnectionFactory delegate;
    final List<String> statements = new CopyOnWriteArrayList<>();
    UnaryOperator<String> prepare = sql -> sql;

    SearchSqlProbe(ConnectionFactory delegate) {
        this.delegate = delegate;
    }

    @Override
    public Mono<Connection> create() {
        return Mono.from(delegate.create()).map(connection -> (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("createStatement")) {
                        var sql = (String) args[0];
                        statements.add(sql.replaceAll("\\s+", " ").trim());
                        return connection.createStatement(prepare.apply(sql));
                    }
                    try {
                        return method.invoke(connection, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                }));
    }

    @Override
    public ConnectionFactoryMetadata getMetadata() {
        return delegate.getMetadata();
    }
}
