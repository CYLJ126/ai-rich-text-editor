package com.arte.ainew.config;

import com.arte.ainew.persistence.mybatis.JdbcChatCommandStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.time.Duration;

/**
 * 会话命令执行
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/14 19:12 ✾
 */
@Slf4j
final class ChatCommandExpiry implements SmartLifecycle {

    private static final Duration POLL = Duration.ofSeconds(5);
    private final JdbcChatCommandStore commands;
    private volatile Disposable loop;

    ChatCommandExpiry(JdbcChatCommandStore commands) {
        this.commands = commands;
    }

    @Override
    public synchronized void start() {
        if (isRunning()) return;
        loop = Mono.defer(() -> commands.expire(64))
                .doOnNext(count -> {
                    if (count == 64) log.warn("Public chat command expiry batch is full");
                })
                .retryWhen(Retry.backoff(Long.MAX_VALUE, POLL).maxBackoff(Duration.ofMinutes(1))
                        .doBeforeRetry(retry -> log.warn("Public chat command expiry check failed, type={}",
                                retry.failure().getClass().getSimpleName())))
                .repeatWhen(completed -> completed.delayElements(POLL))
                .subscribe();
    }

    @Override
    public synchronized void stop() {
        if (loop != null) loop.dispose();
        loop = null;
    }

    @Override
    public boolean isRunning() {
        var current = loop;
        return current != null && !current.isDisposed();
    }
}
