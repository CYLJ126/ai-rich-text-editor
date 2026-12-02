package com.arte.app.platform.persistence;

import com.arte.app.AIRichTextEditorApplication;
import com.arte.app.api.platform.OutboxDeliveryService;
import com.arte.core.utils.ContentDigests;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.Environment;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;

/**
 * 在双实例验收中控制平台 Outbox 的领取和确认时点，保留真实投递组件与事务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/02 16:33 ✾
 */
public final class OutboxHandoffFixture implements ApplicationContextInitializer<GenericApplicationContext> {

    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(AIRichTextEditorApplication.class);
        application.addInitializers(new OutboxHandoffFixture());
        application.run(args);
    }

    @Override
    public void initialize(GenericApplicationContext context) {
        Environment environment = context.getEnvironment();
        Path directory = Path.of(environment.getRequiredProperty("arte.outbox-drill.directory"));
        String role = environment.getRequiredProperty("arte.outbox-drill.role");
        if (!Files.isDirectory(directory) || !List.of("a", "b").contains(role)) {
            throw new IllegalArgumentException("Outbox drill requires an existing directory and role a or b");
        }
        context.registerBean("outboxHandoffFixture", OutboxDeliveryService.class,
                () -> new GatedDelivery(context.getBean(R2dbcPublicOutboxStore.class), directory, role),
                definition -> definition.setPrimary(true));
    }

    /**
     * 在 Redis 写入成功后记录真实租约并控制确认，转发数据库操作到正式 Store。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/02 16:33 ✾
     */
    private record GatedDelivery(OutboxDeliveryService delegate, Path directory, String role)
            implements OutboxDeliveryService {
        @Override
        public Mono<List<Delivery>> claim(int limit, Duration lease) {
            if ("a".equals(role)) {
                return delegate.claim(limit, lease);
            }
            return exists("b.claim").flatMap(enabled -> {
                if (enabled) {
                    return delegate.claim(limit, lease);
                }
                return Mono.just(List.of());
            });
        }

        @Override
        public Mono<Boolean> acknowledge(Delivery delivery) {
            if (!"workspace:renamed".equals(delivery.event().eventType())) {
                return delegate.acknowledge(delivery);
            }
            Mono<Void> pending = observe("pending", delivery, null);
            if ("a".equals(role)) {
                pending = pending.then(Flux.interval(Duration.ZERO, Duration.ofMillis(50))
                        .concatMap(tick -> exists("a.release"))
                        .filter(Boolean::booleanValue).next().timeout(Duration.ofSeconds(45)).then());
            }
            return pending.then(Mono.defer(() -> delegate.acknowledge(delivery)))
                    .flatMap(acknowledged -> observe("ack", delivery, acknowledged).thenReturn(acknowledged));
        }

        @Override
        public Mono<Boolean> retry(Delivery delivery, Duration delay) {
            return delegate.retry(delivery, delay);
        }

        private Mono<Boolean> exists(String signal) {
            return Mono.fromCallable(() -> Files.exists(directory.resolve(signal)))
                    .subscribeOn(Schedulers.boundedElastic());
        }

        private Mono<Void> observe(String phase, Delivery delivery, Boolean acknowledged) {
            return Mono.fromRunnable(() -> {
                Observation observation = new Observation(delivery.event().id(),
                        ContentDigests.sha256(delivery.leaseToken()), acknowledged);
                Path output = directory.resolve(role + "." + phase + ".json");
                try {
                    Path temporary = Files.createTempFile(directory, role + "." + phase, ".tmp");
                    try {
                        Files.writeString(temporary, new PlatformJson().write(observation));
                        Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(temporary);
                    }
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            }).subscribeOn(Schedulers.boundedElastic()).then();
        }
    }

    /**
     * 以令牌摘要关联两个实例的领取记录和 MySQL 确认结果。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/02 16:33 ✾
     */
    private record Observation(String eventId, String leaseTokenSha256, Boolean acknowledged) {
    }
}
