package com.arte.app.platform.persistence;

import com.arte.app.platform.persistence.entity.PlatformCommandFixtureRow;
import com.arte.app.platform.persistence.mapper.PlatformOutboxQueries;
import com.arte.app.platform.persistence.mapper.PlatformTenantQueries;
import com.arte.app.platform.persistence.mapper.PlatformWorkspacePolicyQueries;
import com.arte.app.pojo.platform.*;
import com.arte.core.enums.workspace.TenantStateEnum;
import com.arte.core.enums.workspace.TenantTypeEnum;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 JDBC 查询的物理数据源、写入映射和事务连接。
 */
class PlatformFixtureSqlConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Database.class, PlatformFixtureSqlConfiguration.class)
            .withPropertyValues("arte.platform.persistence.enabled=true",
                    "arte.platform.persistence.query-timeout-seconds=7");

    @Test
    void disabledDoesNotRequireDatasourceOrRegisterMappers() {
        new ApplicationContextRunner().withUserConfiguration(PlatformFixtureSqlConfiguration.class)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(0, context.getBeansOfType(PlatformTenantQueries.class).size());
                    assertEquals(0, context.getBeansOfType(PlatformFixtureSql.class).size());
                });
    }

    @Test
    void fixturesUseTheConfiguredPhysicalDatabaseAndTimeout() {
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            var sql = context.getBean(PlatformFixtureSql.class);
            var jdbc = (JdbcTemplate) sql.sql().getJdbcOperations();
            assertSame(context.getBean("appDataSource"), jdbc.getDataSource());
            assertEquals(7, jdbc.getQueryTimeout());
            assertFalse(sql.mysql());
        });
    }

    @Test
    void currentCatalogHeadUsesTheH2CurrentRead() {
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            var source = context.getBean("appDataSource", DataSource.class);
            var sql = new DatabaseAiControlIntegrationTest.SqlRecorder(source);
            var fixture = new PlatformFixtureSql(sql, 7);
            var mapper = new com.arte.app.platform.persistence.mapper.PlatformAiControlQueries(fixture);
            org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class, mapper::headCurrent);
            assertTrue(sql.sql.stream().anyMatch(statement -> statement.contains("FOR UPDATE")));
        });
    }

    @Test
    void mappersUseTheSingleDataSourceWithoutOldCreatorFilters() {
        runner.run(context -> {
            var mapper = context.getBean(PlatformTenantQueries.class);
            var app = new JdbcTemplate(context.getBean("appDataSource", DataSource.class));
            assertEquals(1, context.getBeansOfType(DataSource.class).size());
            assertEquals("app tenant", mapper.selectById("tenant").getName());
            assertEquals(1, mapper.insert(tenant("new", "platform-only")));
            assertEquals(1, app.queryForObject("SELECT COUNT(*) FROM arte_platform_tenant WHERE id='new'", Integer.class));
        });
    }

    @Test
    void jdbcAndMapperSharePhysicalTransactionAndBothRollBack() {
        runner.run(context -> {
            var source = context.getBean("appDataSource", DataSource.class);
            var jdbc = new JdbcTemplate(source);
            var mapper = context.getBean(PlatformTenantQueries.class);
            var tx = new JdbcPublicTransactionRunner(source, new DataSourceTransactionManager(source), 15);
            assertThrows(IllegalStateException.class, () -> tx.required(() -> {
                assertEquals(1, mapper.insert(tenant("rollback", "created")));
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM arte_platform_tenant WHERE id='rollback'", Integer.class));
                jdbc.update("UPDATE arte_platform_tenant SET name='jdbc change' WHERE id='tenant'");
                assertEquals("jdbc change", mapper.selectById("tenant").getName());
                throw new IllegalStateException("abort whole command");
            }));
            assertNull(mapper.selectById("rollback"));
            assertEquals("app tenant", mapper.selectById("tenant").getName());
        });
    }

    @Test
    void repeatedReadsInsideTransactionDoNotUseSessionCache() {
        runner.run(context -> {
            var source = context.getBean("appDataSource", DataSource.class);
            var tx = new JdbcPublicTransactionRunner(source, new DataSourceTransactionManager(source), 15);
            var mapper = context.getBean(PlatformTenantQueries.class);
            tx.required(() -> {
                assertEquals(TenantStateEnum.ACTIVE, mapper.selectById("tenant").getState());
                new JdbcTemplate(source).update("UPDATE arte_platform_tenant SET state=1 WHERE id='tenant'");
                assertEquals(TenantStateEnum.SUSPENDED, mapper.selectById("tenant").getState());
                return null;
            });
        });
    }

    @Test
    void enumMicrosecondAndNullableLeaseMappingsRoundTrip() {
        runner.run(context -> {
            var tenants = context.getBean(PlatformTenantQueries.class);
            var value = tenant("precision", "precision");
            assertEquals(1, tenants.insert(value));
            assertEquals(value, tenants.selectById("precision"));
            var outbox = context.getBean(PlatformOutboxQueries.class);
            var event = new PlatformOutboxDto();
            event.setId("event");
            event.setEventType("workspace.changed.v1");
            event.setEvent("{\"id\":\"event\"}");
            event.setOccurredSec(123L);
            event.setOccurredNano(987654321);
            event.setState(1);
            event.setAttempts(1L);
            event.setAvailableAt(LocalDateTime.of(2026, 10, 10, 1, 2, 3, 123456000));
            event.setLeaseToken("lease");
            assertEquals(1, outbox.insert(event));
            assertEquals(event, outbox.selectById("event"));
            event.setState(2);
            event.setAvailableAt(null);
            event.setLeaseToken(null);
            event.setPublishedAt(LocalDateTime.of(2026, 10, 10, 1, 2, 4));
            assertEquals(1, outbox.updateById(event));
            assertEquals(event, outbox.selectById("event"));
        });
    }

    @Test
    void compositePolicyLookupAlwaysIncludesTenantAndWorkspace() {
        runner.run(context -> {
            var jdbc = new JdbcTemplate(context.getBean("appDataSource", DataSource.class));
            jdbc.update("INSERT INTO arte_platform_workspace VALUES('tenant','space','name','',0,'actor',0,0,'1970-01-01 00:02:03.000001','1970-01-01 00:02:03.000001')");
            jdbc.update("INSERT INTO arte_platform_workspace_policy VALUES('tenant','space','{}',1,1,0)");
            var mapper = context.getBean(PlatformWorkspacePolicyQueries.class);
            var policy = mapper.selectByScope("tenant", "space");
            assertEquals("tenant", policy.getTenantId());
            assertEquals("space", policy.getWorkspaceId());
            assertEquals("{}", policy.getRules());
            assertEquals(0L, policy.getVersion());
            assertNull(mapper.selectByScope("other", "space"));
            assertNull(mapper.selectByScope("tenant", "other"));
            assertNull(mapper.selectByScope("tenant' OR '1'='1", "space"));
        });
    }

    @Test
    void allEntityColumnsMatchDeployedDdl() {
        runner.run(context -> {
            var jdbc = new JdbcTemplate(context.getBean("appDataSource", DataSource.class));
            for (Class<?> entity : List.of(PlatformTenantDto.class, PlatformWorkspaceDto.class,
                    PlatformTenantMemberDto.class, PlatformWorkspaceMemberDto.class,
                    PlatformTenantPolicyDto.class, PlatformWorkspacePolicyDto.class,
                    PlatformWorkspacePreferenceDto.class, PlatformCommandFixtureRow.class,
                    PlatformOutboxDto.class, PlatformAuditSinkDto.class)) {
                var mapped = new HashSet<String>();
                var properties = org.springframework.beans.BeanUtils.getPropertyDescriptors(entity);
                for (var property : properties) {
                    if (property.getWriteMethod() != null) {
                        mapped.add(property.getName().replaceAll("([A-Z])", "_$1").toLowerCase(Locale.ROOT));
                    }
                }
                String table = entity == PlatformAuditSinkDto.class ? "audit"
                        : entity.getSimpleName().replaceFirst("^Platform", "").replaceFirst("(Dto|FixtureRow)$", "")
                                .replaceAll("(?!^)([A-Z])", "_$1").toLowerCase(Locale.ROOT);
                var actual = new HashSet<>(jdbc.queryForList(
                        "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME=?",
                        String.class, ("arte_platform_" + table).toUpperCase(Locale.ROOT)));
                actual = new HashSet<>(actual.stream().map(v -> v.toLowerCase(Locale.ROOT)).toList());
                assertEquals(actual, mapped, entity.getSimpleName());
            }
        });
    }

    private static PlatformTenantDto tenant(String id, String name) {
        var value = new PlatformTenantDto();
        value.setId(id);
        value.setName(name);
        value.setType(TenantTypeEnum.ORGANIZATION);
        value.setState(TenantStateEnum.ACTIVE);
        value.setCreatedBy("actor");
        value.setVersion(0L);
        value.setAuthEpoch(0L);
        value.setCreatedAt(LocalDateTime.of(2026, 10, 14, 1, 2, 3, 123456000));
        value.setUpdatedAt(LocalDateTime.of(2026, 10, 14, 1, 2, 3, 987654000));
        return value;
    }

    @Configuration(proxyBeanMethods = false)
    static class Database {
        @Bean(name = "appDataSource")
        DataSource app() throws Exception {
            return database("app tenant");
        }

        private DataSource database(String name) throws Exception {
            var source = new DriverManagerDataSource("jdbc:h2:mem:platform_mapper_"
                    + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
            for (String file : List.of("arte-platform-identity-ddl-mysql.sql", "arte-platform-workspace-ddl-mysql.sql")) {
                var sql = Files.readString(Path.of("scripts", file))
                        .replaceAll("(?i)CHARACTER SET [a-z0-9_]+ COLLATE [a-z0-9_]+", "")
                        .replaceAll("(?i)ENGINE=InnoDB", "")
                        .replaceAll("(?im)^SET\\s+[^;]*;", "");
                try (var connection = source.getConnection()) {
                    ScriptUtils.executeSqlScript(connection, new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
                }
            }
            new JdbcTemplate(source).update("INSERT INTO arte_platform_tenant VALUES('tenant',?,1,NULL,0,'actor',0,0,'1970-01-01 00:02:03.000001','1970-01-01 00:02:03.000001')", name);
            return source;
        }
    }
}
