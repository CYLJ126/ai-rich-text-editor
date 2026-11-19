package com.arte.app.platform.persistence;

import com.arte.app.config.DataSourceConfig;
import com.arte.app.config.R2dbcTransactionConfiguration;
import com.arte.app.platform.identity.R2dbcRbacAccountService;
import com.arte.app.pojo.rbac.JwtUserDto;
import com.arte.core.pojo.UserOnlineInfo;
import com.arte.core.spi.platform.PublicTransactionRunner;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcAutoConfiguration;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcTransactionManagerAutoConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 在 R0 隔离 MySQL 上验证 R2DBC 事务与停用账号链路。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:22 ✾
 */
class R2dbcMySqlIT {

    private static final Duration DEADLINE = Duration.ofSeconds(15);
    private static final String RUN = "r2-" + UUID.randomUUID().toString().substring(0, 8);
    private static final String ACTOR = RUN + "-actor";
    private static final String TARGET = RUN + "-target";
    private static AnnotationConfigApplicationContext context;
    private static ConnectionFactory factory;
    private static DatabaseClient db;
    private static PublicTransactionRunner transactions;
    private static R2dbcTransactionManager manager;
    private static R2dbcRbacAccountService accounts;
    private static long actorId;
    private static LocalDateTime actorCreatedAt;

    @BeforeAll
    static void start() {
        String url = System.getenv("ARTE_R2_TEST_R2DBC_URL");
        assumeTrue(url != null, "Set ARTE_R2_TEST_R2DBC_URL to the isolated MySQL instance");
        var options = ConnectionFactoryOptions.parse(url);
        String host = options.getRequiredValue(ConnectionFactoryOptions.HOST).toString();
        assertTrue("127.0.0.1".equals(host) || "localhost".equals(host), "Use the isolated loopback instance");
        assertEquals("arte", options.getRequiredValue(ConnectionFactoryOptions.DATABASE));
        context = new AnnotationConfigApplicationContext();
        String jdbcUrl = "jdbc:mysql://" + host + ":" + options.getRequiredValue(ConnectionFactoryOptions.PORT)
                + "/arte?sslMode=REQUIRED&connectionTimeZone=Asia/Shanghai";
        String user = System.getenv("ARTE_R2_TEST_MYSQL_USER");
        String password = System.getenv("ARTE_R2_TEST_MYSQL_PASSWORD");
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("testMySql", Map.of(
                "spring.r2dbc.url", url,
                "spring.r2dbc.username", user,
                "spring.r2dbc.password", password,
                "spring.r2dbc.pool.initial-size", 0,
                "spring.r2dbc.pool.max-size", 4,
                "spring.r2dbc.pool.max-acquire-time", "3s",
                "spring.datasource.druid.app.url", jdbcUrl,
                "spring.datasource.druid.app.username", user,
                "spring.datasource.druid.app.password", password
        )));
        context.register(R2dbcAutoConfiguration.class, R2dbcTransactionManagerAutoConfiguration.class,
                DataSourceConfig.class, R2dbcTransactionConfiguration.class, R2dbcRbacAccountService.class);
        context.refresh();
        factory = context.getBean(ConnectionFactory.class);
        assertInstanceOf(ConnectionPool.class, factory);
        manager = context.getBean(R2dbcTransactionManager.class);
        assertSame(factory, manager.getConnectionFactory());
        assertInstanceOf(JdbcTransactionManager.class, context.getBean(TransactionManager.class));
        db = context.getBean(DatabaseClient.class);
        assertSame(factory, db.getConnectionFactory());
        transactions = context.getBean(PublicTransactionRunner.class);
        accounts = context.getBean(R2dbcRbacAccountService.class);
        insert(ACTOR, "1").then(insert(TARGET, "2")).block(DEADLINE);
        actorId = db.sql("SELECT id FROM arte_rbac_user WHERE user_name = :name").bind("name", ACTOR)
                .mapValue(Long.class).one().block(DEADLINE);
        // The existing servlet login obtains the account birth fingerprint via JDBC/MyBatis.
        var jdbc = new JdbcTemplate(context.getBean(DataSource.class));
        actorCreatedAt = jdbc.queryForObject("SELECT create_time FROM arte_rbac_user WHERE id = ?",
                (row, index) -> row.getObject("create_time", LocalDateTime.class), actorId);
    }

    @AfterAll
    static void stop() {
        if (context == null) return;
        try {
            if (db != null) {
                db.sql("DELETE FROM arte_rbac_user WHERE user_name IN (:actor, :target)")
                        .bind("actor", ACTOR).bind("target", TARGET).then().block(DEADLINE);
            }
        } finally {
            context.close();
        }
    }

    @BeforeEach
    void resetAccounts() {
        db.sql("UPDATE arte_rbac_user SET status = '1', update_by = :audit WHERE user_name IN (:actor, :target)")
                .bind("audit", RUN).bind("actor", ACTOR).bind("target", TARGET).then().block(DEADLINE);
    }

    @Test
    void requiredJoinsThePhysicalConnectionAcrossThreadsAndSharesResourcesUntilCompletion() {
        var peer = new R2dbcPublicTransactionRunner(manager, 10);
        Object key = new Object();
        Object first = new Object();
        var called = new AtomicBoolean();
        Mono<Boolean> invocation = transactions.required(() -> {
            called.set(true);
            return connectionId().flatMap(id -> transactions.resource(key, () -> first)
                    .publishOn(Schedulers.parallel())
                    .flatMap(state -> peer.required(() -> connectionId().flatMap(nestedId -> {
                        assertEquals(id, nestedId);
                        return peer.resource(key, Object::new).map(nestedState -> state == nestedState);
                    }))));
        });
        assertFalse(called.get());
        assertFalse(transactions.isTransactionActive().block(DEADLINE));
        assertTrue(invocation.block(DEADLINE));
        assertNotSame(first, transactions.required(() -> transactions.resource(key, Object::new)).block(DEADLINE));
        assertThrows(IllegalStateException.class, () -> transactions.requireActive().block(DEADLINE));
    }

    @Test
    void readOnlyIsRepeatableAndRejectsNestedWorkWithoutTakingAnotherConnection() {
        transactions.readOnly(() -> {
            ConnectionPool pool = (ConnectionPool) factory;
            var metrics = pool.getMetrics().orElseThrow();
            int allocated = metrics.allocatedSize();
            return transactions.isReadOnly().doOnNext(value -> assertTrue(value))
                    .then(connectionId())
                    .flatMap(id -> transactions.readOnly(() -> Mono.error(new AssertionError("nested work ran")))
                            .onErrorResume(IllegalStateException.class, error -> {
                                assertEquals(allocated, metrics.allocatedSize());
                                return Mono.empty();
                            })
                            .then(transactions.required(() -> Mono.error(new AssertionError("write work ran")))
                                    .onErrorResume(IllegalStateException.class, error -> Mono.empty()))
                            .then(connectionId()).doOnNext(current -> assertEquals(id, current)))
                    .then(status())
                    .flatMap(before -> separately(UPDATE_TARGET).then(status())
                            .doOnNext(after -> assertEquals(before, after)));
        }).block(DEADLINE);
        assertEquals("3", status().block(DEADLINE));
        assertThrows(RuntimeException.class, () -> transactions.readOnly(() -> db.sql(UPDATE_TARGET).then())
                .block(DEADLINE), "MySQL itself should reject the write");
    }

    @Test
    void resourcesFollowSuspendAndResume() {
        var definition = new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var independent = TransactionalOperator.create(manager, definition);
        Object key = new Object();
        transactions.required(() -> transactions.resource(key, Object::new)
                .flatMap(original -> independent.transactional(transactions.resource(key, Object::new))
                        .doOnNext(inner -> assertNotSame(original, inner))
                        .then(transactions.resource(key, Object::new))
                        .doOnNext(resumed -> assertSame(original, resumed))))
                .block(DEADLINE);
    }

    @Test
    void refusesForeignTransactionsEvenAfterSpringSynchronizesANonTransactionalConnection() {
        var options = ConnectionFactoryOptions.parse(System.getenv("ARTE_R2_TEST_R2DBC_URL")).mutate()
                .option(ConnectionFactoryOptions.USER, System.getenv("ARTE_R2_TEST_MYSQL_USER"))
                .option(ConnectionFactoryOptions.PASSWORD, System.getenv("ARTE_R2_TEST_MYSQL_PASSWORD"))
                .build();
        var foreign = TransactionalOperator.create(new R2dbcTransactionManager(ConnectionFactories.get(options)));
        foreign.transactional(connectionId().then(transactions.isTransactionActive())
                .doOnNext(active -> assertFalse(active))
                .then(transactions.required(() -> Mono.error(new AssertionError("joined a foreign transaction")))
                        .onErrorResume(IllegalStateException.class, error -> Mono.empty()))
                .then(transactions.readOnly(() -> Mono.error(new AssertionError("opened a nested read")))
                        .onErrorResume(IllegalStateException.class, error -> Mono.empty()))).block(DEADLINE);
    }

    @Test
    void authorizedWriteRollsBackWithAnOuterErrorOrExplicitRollbackOnly() {
        var operator = authentication(actorCreatedAt, "user:delete");
        assertThrows(IllegalArgumentException.class, () -> transactions.required(() ->
                accounts.deactivate(operator, TARGET).then(Mono.error(new IllegalArgumentException("abort"))))
                .block(DEADLINE));
        assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                accounts.deactivate(operator, TARGET).then(transactions.markRollbackOnly()).thenReturn(true))
                .block(DEADLINE));
        assertThrows(IllegalStateException.class, () -> transactions.required(() ->
                transactions.required(() -> accounts.deactivate(operator, TARGET)
                                .then(Mono.<Boolean>error(new IllegalArgumentException("inner failure"))))
                        .onErrorReturn(IllegalArgumentException.class, true)).block(DEADLINE));
        assertEquals("1", status().block(DEADLINE));
        assertEquals(RUN, auditActor().block(DEADLINE));
    }

    @Test
    void validatesAuthorityAndLifecycleAndCommitsStatusAndAuditBeforeEmittingSuccess() {
        assertThrows(AccessDeniedException.class,
                () -> accounts.deactivate(authentication(actorCreatedAt, "user:list"), TARGET).block(DEADLINE));
        assertThrows(AccessDeniedException.class,
                () -> accounts.deactivate(authentication(actorCreatedAt.minusSeconds(1), "admin"), TARGET).block(DEADLINE));
        assertEquals("1", status().block(DEADLINE));
        assertTrue(accounts.deactivate(authentication(actorCreatedAt, "user:delete"), TARGET)
                .flatMap(updated -> status().doOnNext(status -> assertEquals("3", status))
                        .then(auditActor()).doOnNext(name -> assertEquals(ACTOR, name)).thenReturn(updated))
                .block(DEADLINE));
        assertFalse(accounts.deactivate(authentication(actorCreatedAt, "admin"), RUN + "-missing").block(DEADLINE));
    }

    @Test
    void cancelRollsBackAndReleasesTheRowLockBeforeTheNextWrite() {
        var held = Sinks.<Boolean>one();
        var publisher = transactions.required(() ->
                accounts.deactivate(authentication(actorCreatedAt, "admin"), TARGET)
                        .doOnNext(held::tryEmitValue).then(Mono.never()));
        var waiting = publisher.subscribe();
        try {
            assertTrue(held.asMono().block(DEADLINE));
            assertEquals("1", status().block(DEADLINE));
            assertThrows(RuntimeException.class,
                    () -> transactions.required(() -> db.sql("""
                            SELECT status FROM arte_rbac_user WHERE user_name = :name FOR UPDATE NOWAIT
                            """).bind("name", TARGET).mapValue(String.class).one()).block(DEADLINE));
        } finally {
            waiting.dispose();
        }
        assertEquals("1", transactions.required(() -> db.sql("""
                        SELECT status FROM arte_rbac_user WHERE user_name = :name FOR UPDATE
                        """).bind("name", TARGET).mapValue(String.class).one()).block(DEADLINE));
        assertEquals(RUN, auditActor().block(DEADLINE));
        assertTrue(accounts.deactivate(authentication(actorCreatedAt, "admin"), TARGET).block(DEADLINE));
    }

    @Test
    void killedConnectionPreventsACommitResultFromEscapingTheAuthorizedChain() {
        var emitted = new AtomicBoolean();
        var killing = new AtomicBoolean();
        var result = transactions.required(() -> accounts.deactivate(authentication(actorCreatedAt, "admin"), TARGET)
                        .flatMap(updated -> connectionId()
                                .flatMap(id -> separately("KILL CONNECTION " + id))
                                .doOnSuccess(ignored -> killing.set(true)).thenReturn(updated)))
                .doOnNext(ignored -> emitted.set(true));
        assertThrows(RuntimeException.class, () -> result.block(DEADLINE));
        assertTrue(killing.get(), "the authorized write reached the commit boundary");
        assertFalse(emitted.get());
        assertEquals("1", status().block(DEADLINE));
        assertEquals(RUN, auditActor().block(DEADLINE));
    }

    private static final String UPDATE_TARGET = "UPDATE arte_rbac_user SET status = '3' WHERE user_name = '" + TARGET + "'";

    private static Mono<Void> insert(String name, String suffix) {
        return db.sql("""
                INSERT INTO arte_rbac_user
                  (user_name, status, mobile, email, password, create_by, update_by)
                VALUES (:name, '1', :mobile, :email, 'unused', :audit, :audit)
                """).bind("name", name).bind("mobile", RUN.substring(3) + suffix)
                .bind("email", name + "@test.invalid").bind("audit", RUN).then();
    }

    private static Authentication authentication(LocalDateTime createdAt, String authority) {
        var online = new UserOnlineInfo().setId(actorId).setUserName(ACTOR).setAccountCreatedAt(createdAt);
        return UsernamePasswordAuthenticationToken.authenticated(
                new JwtUserDto(online), null, List.of(new SimpleGrantedAuthority(authority)));
    }

    private static Mono<String> status() {
        return db.sql("SELECT status FROM arte_rbac_user WHERE user_name = :name").bind("name", TARGET)
                .mapValue(String.class).one();
    }

    private static Mono<String> auditActor() {
        return db.sql("SELECT update_by FROM arte_rbac_user WHERE user_name = :name").bind("name", TARGET)
                .mapValue(String.class).one();
    }

    private static Mono<Long> connectionId() {
        return db.sql("SELECT CONNECTION_ID()").mapValue(Long.class).one();
    }

    private static Mono<Void> separately(String sql) {
        return Mono.usingWhen(Mono.from(factory.create()),
                connection -> Mono.from(connection.createStatement(sql).execute())
                        .flatMap(result -> Mono.from(result.getRowsUpdated())).then(), connection -> Mono.from(connection.close()));
    }
}
