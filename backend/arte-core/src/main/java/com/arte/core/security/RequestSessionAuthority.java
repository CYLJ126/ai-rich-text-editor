package com.arte.core.security;

import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

import java.util.Optional;

/**
 * 在当前 HTTP 请求中传递会话复核操作，供延迟交付的内容批次使用。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
public final class RequestSessionAuthority {
    private RequestSessionAuthority() {
    }

    public static Context bind(Context context, Mono<Void> recheck) {
        return context.put(RequestSessionAuthority.class, recheck);
    }

    public static Mono<Void> recheck() {
        return Mono.deferContextual(context -> find(context).orElseGet(Mono::empty));
    }

    public static Optional<Mono<Void>> find(ContextView context) {
        return context.getOrEmpty(RequestSessionAuthority.class);
    }
}
