package com.arte.app.platform.persistence;

import io.r2dbc.spi.ConnectionFactory;

import java.util.Objects;
import java.util.UUID;

/**
 * Isolates schema migrations on the configured test MySQL server.
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/30 18:42 ✾
 */
final class R2dbcMySqlTestSchema implements AutoCloseable {

    private final String name;
    private final AiR2dbcTestDatabase admin;
    private final ConnectionFactory connections;
    private final AiR2dbcTestDatabase database;

    R2dbcMySqlTestSchema(String adminUrl) {
        Objects.requireNonNull(adminUrl, "A dedicated test MySQL is required");
        String password = System.getenv().getOrDefault("ARTE_R4_MYSQL_ADMIN_PASSWORD", "platform-test");
        name = "platform_r2dbc_test_" + UUID.randomUUID().toString().replace("-", "");
        String schemaUrl = adminUrl.replaceFirst("/mysql(?=\\?|$)", "/" + name);
        if (schemaUrl.equals(adminUrl))
            throw new IllegalArgumentException("The test MySQL URL must select the mysql admin schema");
        admin = AiR2dbcTestDatabase.connect(AiR2dbcTestDatabase.mysql(adminUrl, "root", password));
        connections = AiR2dbcTestDatabase.mysql(schemaUrl, "root", password);
        database = AiR2dbcTestDatabase.connect(connections);
        admin.execute("CREATE DATABASE " + name + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
    }

    ConnectionFactory connections() {
        return connections;
    }

    AiR2dbcTestDatabase database() {
        return database;
    }

    @Override
    public void close() {
        admin.execute("DROP DATABASE " + name);
    }
}
