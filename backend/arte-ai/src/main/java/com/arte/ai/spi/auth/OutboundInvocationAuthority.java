package com.arte.ai.spi.auth;

import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/**
 * 仅在本次调用中传递外发复核操作，由传输适配器在实际发送前执行。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
public final class OutboundInvocationAuthority {
    private OutboundInvocationAuthority() {
    }

    /** 内层适配器的检查先执行，调用方已登记的 fencing 检查仍在发包边界执行。 */
    public static Context bind(Context context, Mono<Void> check) {
        Mono<Void> outer = context.getOrDefault(OutboundInvocationAuthority.class, Mono.empty());
        return context.put(OutboundInvocationAuthority.class, check.then(outer));
    }

    public static Mono<Void> recheck() {
        return Mono.deferContextual(context -> context.getOrDefault(OutboundInvocationAuthority.class, Mono.empty()));
    }
}
