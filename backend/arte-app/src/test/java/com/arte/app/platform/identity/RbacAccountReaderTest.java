package com.arte.app.platform.identity;

import com.arte.core.enums.StatusEnum;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证账户查询的物理数据源、事务锁与投影范围。
 */
class RbacAccountReaderTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Database.class, RbacAccountTestConfiguration.class, RbacAccountReader.class);

    @Test
    void accountReadAndDeleteUseTheSingleDataSourceTransaction() {
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            var app = context.getBean("appDataSource", DataSource.class);
            var users = context.getBean(JdbcTestAccounts.class);
            assertEquals(1, context.getBeansOfType(DataSource.class).size());
            var tx = new TransactionTemplate(new DataSourceTransactionManager(app));
            tx.executeWithoutResult(status -> {
                assertEquals("alice", users.find(1).getUserName());
                assertEquals(1, users.delete(1));
                assertNull(users.find(1));
                status.setRollbackOnly();
            });
            assertEquals(1, new JdbcTemplate(app).queryForObject("SELECT COUNT(*) FROM arte_rbac_user", Integer.class));
        });
    }

    @Test
    void identityReadsTheSamePhysicalAccount() {
        runner.run(context -> {
            var reader = context.getBean(RbacAccountReader.class);
            var users = context.getBean(JdbcTestAccounts.class);
            var row = users.selectIdentityById(1).getFirst();
            var account = reader.findById(1L).orElseThrow();
            assertEquals(row.getId().longValue(), account.id());
            assertEquals(row.getStatus(), account.status());
            assertEquals("alice", account.name());
            assertTrue(account.active());
            assertEquals(LocalDateTime.of(2026, 10, 10, 10, 0), account.createdAt());
            assertTrue(reader.findByName("alice' OR '1'='1").isEmpty());
        });
    }

    @Test
    void identityLockedReadParticipatesInTheSingleDataSourceTransaction() {
        runner.run(context -> {
            var app = context.getBean("appDataSource", DataSource.class);
            var reader = context.getBean(RbacAccountReader.class);
            assertThrows(IllegalStateException.class, () -> reader.findCurrentById(1));
            var tx = new TransactionTemplate(new DataSourceTransactionManager(app));
            tx.executeWithoutResult(status -> {
                new JdbcTemplate(app).update("UPDATE arte_rbac_user SET status=3 WHERE id=1");
                assertEquals(StatusEnum.CLOSED, reader.findCurrentById(1).orElseThrow().status());
                status.setRollbackOnly();
            });
            assertTrue(reader.findById(1L).orElseThrow().active());
        });
    }

    @Test
    void identityQueriesReadCurrentValuesWithoutLoadingPasswords() {
        runner.run(context -> {
            var source = context.getBean("appDataSource", DataSource.class);
            var users = context.getBean(JdbcTestAccounts.class);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            tx.executeWithoutResult(status -> {
                var first = users.selectIdentityById(1).getFirst();
                assertEquals(StatusEnum.DOING, first.getStatus());
                assertNull(first.getPassword());
                new JdbcTemplate(source).update("UPDATE arte_rbac_user SET status=3 WHERE id=1");
                assertEquals(StatusEnum.CLOSED, users.selectIdentityById(1).getFirst().getStatus());
                status.setRollbackOnly();
            });
        });
    }

    @Test
    void longAccountIdSupportsCrudAndLockedRead() {
        runner.run(context -> {
            long id = Long.MAX_VALUE;
            var app = context.getBean("appDataSource", DataSource.class);
            var users = context.getBean(JdbcTestAccounts.class);
            var reader = context.getBean(RbacAccountReader.class);
            new JdbcTemplate(app).update("INSERT INTO arte_rbac_user(id,user_name,status,create_time,password) "
                    + "VALUES(?,'large-account',1,'2026-10-10 10:00:00','large-hash')", id);
            assertEquals(id, users.find(id).getId());
            assertEquals(id, reader.findById(id).orElseThrow().id());
            new TransactionTemplate(new DataSourceTransactionManager(app)).executeWithoutResult(status ->
                    assertEquals(id, reader.findCurrentById(id).orElseThrow().id()));
            var source = context.getBean("appDataSource", DataSource.class);
            new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
                assertEquals(1, users.delete(id));
                assertNull(users.find(id));
                status.setRollbackOnly();
            });
            assertEquals(id, users.find(id).getId());
        });
    }

    @Test
    void lockIsHeldUntilPhysicalCallerTransactionEnds() {
        runner.run(context -> {
            var app = context.getBean("appDataSource", DataSource.class);
            var reader = context.getBean(RbacAccountReader.class);
            var jdbc = new JdbcTemplate(app);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(app));
            assertThrows(IllegalStateException.class, () -> reader.findCurrentById(1));
            try (var pool = Executors.newSingleThreadExecutor()) {
                tx.executeWithoutResult(status -> {
                    assertTrue(reader.findCurrentById(1).orElseThrow().active());
                    var contender = pool.submit(() -> assertThrows(DataAccessException.class,
                            () -> jdbc.update("UPDATE arte_rbac_user SET status=3 WHERE id=1")));
                    assertDoesNotThrow(() -> contender.get(5, TimeUnit.SECONDS));
                });
                assertEquals(1, jdbc.update("UPDATE arte_rbac_user SET status=3 WHERE id=1"));
                assertFalse(reader.findById(1L).orElseThrow().active());
            }
        });
    }

    @Test
    void missingAndUnknownStatusesNeverGrantAnActiveAccount() {
        runner.run(context -> {
            var app = context.getBean("appDataSource", DataSource.class);
            var reader = context.getBean(RbacAccountReader.class);
            var jdbc = new JdbcTemplate(app);
            jdbc.update("UPDATE arte_rbac_user SET status=NULL WHERE id=1");
            assertFalse(reader.findById(1L).orElseThrow().active());
            jdbc.update("UPDATE arte_rbac_user SET status=99 WHERE id=1");
            assertFalse(reader.findById(1L).orElseThrow().active());
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class Database {
        @Bean(name = "appDataSource")
        DataSource app() {
            return source(1);
        }

        private DataSource source(int status) {
            var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                    + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=200", "sa", "");
            var jdbc = new JdbcTemplate(source);
            jdbc.execute("CREATE TABLE arte_rbac_user(id BIGINT PRIMARY KEY, user_name VARCHAR(64), status INT, "
                    + "create_time TIMESTAMP, update_time TIMESTAMP, create_by VARCHAR(64), update_by VARCHAR(64), "
                    + "mobile VARCHAR(64), email VARCHAR(64), password VARCHAR(64), description VARCHAR(256), row_version INT)");
            jdbc.update("INSERT INTO arte_rbac_user(id,user_name,status,create_time,password) "
                    + "VALUES(1,'alice',?,'2026-10-10 10:00:00','sensitive-hash')", status);
            return source;
        }
    }

}
