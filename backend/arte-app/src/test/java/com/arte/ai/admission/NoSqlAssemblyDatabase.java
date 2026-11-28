package com.arte.ai.admission;

import com.arte.app.platform.persistence.AiR2dbcTestDatabase;
import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryMetadata;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import reactor.core.publisher.Mono;

final class NoSqlAssemblyDatabase {

    private NoSqlAssemblyDatabase() {
    }

    static void install(AnnotationConfigApplicationContext context) {
        context.registerBean(AiR2dbcTestDatabase.class, () -> AiR2dbcTestDatabase.connect(new ConnectionFactory() {
            @Override
            public Mono<Connection> create() {
                return Mono.error(new AssertionError("Assembly must not open an R2DBC connection"));
            }

            @Override
            public ConnectionFactoryMetadata getMetadata() {
                return () -> "MySQL";
            }
        }));
    }
}
