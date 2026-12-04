package com.arte.app.web.controller.rbac;

import com.arte.app.service.rbac.ReactiveOnlineSessions;
import com.arte.core.annotations.AnonymousAccess;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.time.Duration;

/**
 * 通过容器回环入口检查账号数据库和会话存储是否就绪。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 12:26 ✾
 */
@RestController
public class AccountSessionReadinessController {

    public static final String PATH = "/internal/ready/account-sessions";

    private final DatabaseClient database;
    private final ReactiveOnlineSessions sessions;

    public AccountSessionReadinessController(DatabaseClient database, ReactiveOnlineSessions sessions) {
        this.database = database;
        this.sessions = sessions;
    }

    @GetMapping(PATH)
    @AnonymousAccess
    public Mono<ResponseEntity<Void>> ready(ServerWebExchange exchange) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        if (remote == null || remote.getAddress() == null || !remote.getAddress().isLoopbackAddress()) {
            return Mono.just(ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build());
        }
        return Mono.defer(() -> database.sql("""
                        SELECT NOT (@@global.read_only OR @@global.super_read_only) AS writable,
                               (SELECT COUNT(security_epoch) FROM arte_rbac_user WHERE FALSE) AS account_schema,
                               (SELECT COUNT(details) FROM arte_platform_audit WHERE FALSE) AS audit_schema
                        """).map((row, metadata) -> row.get("writable", Integer.class) == 1).one()
                .filter(Boolean::booleanValue)
                .flatMap(ignored -> sessions.ready()))
                .timeout(Duration.ofSeconds(2))
                .onErrorReturn(false)
                .defaultIfEmpty(false)
                .map(ready -> ResponseEntity.status(ready ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                        .cacheControl(CacheControl.noStore()).build());
    }
}
