package com.arte.app.api.platform;

import com.arte.core.pojo.platform.PublicEvent;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

/**
 * Outbox 租约投递接口。领取、确认与重试各自提交后才发布结果。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/10 16:28 ✾
 */
public interface OutboxDeliveryService {

    record Delivery(PublicEvent event, String leaseToken) {
    }

    Mono<List<Delivery>> claim(int limit, Duration lease);

    Mono<Boolean> acknowledge(Delivery delivery);

    Mono<Boolean> retry(Delivery delivery, Duration delay);
}
