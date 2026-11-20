package com.arte.app.platform.identity;

import com.arte.app.config.MybatisPlusConfig;
import com.arte.app.mapper.rbac.UserMapper;
import com.arte.core.enums.StatusEnum;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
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
 * 真实 Mapper、单数据源和事务装配，核验复用不改变旧用户管理，也不削弱身份读取。
 */
class RbacAccountReaderTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MybatisPlusAutoConfiguration.class))
            .withUserConfiguration(Database.class, MybatisPlusConfig.class,
                    RbacAccountMapperConfiguration.class, RbacAccountReader.class)
            .withPropertyValues("mybatis-plus.configuration.local-cache-scope=SESSION",
                    "mybatis-plus.configuration.cache-enabled=true");

    @Test
    void defaultMapperCrudUsesTheSingleDataSourceTransaction() {
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            var app = context.getBean("appDataSource", DataSource.class);
            var users = context.getBean(DefaultUserConsumer.class).users;
            assertSame(context.getBean("userMapper"), users);
            assertNotSame(context.getBean("identityUserMapper"), users);
            assertEquals(1, context.getBeansOfType(SqlSessionFactory.class).size());
            assertEquals(1, context.getBeansOfType(DataSource.class).size());
            assertSame(app, context.getBean(SqlSessionFactory.class).getConfiguration().getEnvironment().getDataSource());
            var tx = new TransactionTemplate(new DataSourceTransactionManager(app));
            tx.executeWithoutResult(status -> {
                assertEquals("alice", users.selectById(1).getUserName());
                assertEquals(1, users.deleteById(1));
                assertNull(users.selectById(1));
                status.setRollbackOnly();
            });
            assertEquals(1, new JdbcTemplate(app).queryForObject("SELECT COUNT(*) FROM arte_rbac_user", Integer.class));
        });
    }

    @Test
    void identityAndDefaultMapperReadTheSamePhysicalAccount() {
        runner.run(context -> {
            var reader = context.getBean(RbacAccountReader.class);
            var users = context.getBean(DefaultUserConsumer.class).users;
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
    void identityQueriesBypassExistingSessionCacheAndDoNotLoadPasswords() {
        runner.run(context -> {
            var source = context.getBean("appDataSource", DataSource.class);
            var users = context.getBean(DefaultUserConsumer.class).users;
            var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            tx.executeWithoutResult(status -> {
                var first = users.selectIdentityById(1).getFirst();
                assertEquals(StatusEnum.DOING, first.getStatus());
                assertNull(first.getPassword());
                // JDBC 更新不经过 MyBatis 的缓存失效逻辑；同一 SqlSession 的第二次读取仍须执行 SQL。
                new JdbcTemplate(source).update("UPDATE arte_rbac_user SET status=3 WHERE id=1");
                assertEquals(StatusEnum.CLOSED, users.selectIdentityById(1).getFirst().getStatus());
                status.setRollbackOnly();
            });
        });
    }

    @Test
    void longAccountIdSupportsMapperCrudAndLockedRead() {
        runner.run(context -> {
            long id = Long.MAX_VALUE;
            var app = context.getBean("appDataSource", DataSource.class);
            var users = context.getBean(DefaultUserConsumer.class).users;
            var reader = context.getBean(RbacAccountReader.class);
            new JdbcTemplate(app).update("INSERT INTO arte_rbac_user(id,user_name,status,create_time,password) "
                    + "VALUES(?,'large-account',1,'2026-10-10 10:00:00','large-hash')", id);
            assertEquals(id, users.selectById(id).getId());
            assertEquals(id, reader.findById(id).orElseThrow().id());
            new TransactionTemplate(new DataSourceTransactionManager(app)).executeWithoutResult(status ->
                    assertEquals(id, reader.findCurrentById(id).orElseThrow().id()));
            var source = context.getBean("appDataSource", DataSource.class);
            new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
                assertEquals(1, users.deleteById(id));
                assertNull(users.selectById(id));
                status.setRollbackOnly();
            });
            assertEquals(id, users.selectById(id).getId());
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

        @Bean
        DefaultUserConsumer consumer(UserMapper users) {
            return new DefaultUserConsumer(users);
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

    private record DefaultUserConsumer(UserMapper users) {
    }
}
