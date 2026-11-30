package com.arte.app.platform.identity;

import com.arte.core.pojo.platform.TrustedActor;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.util.function.Function;

/**
 * 兼容同步公共服务的受信调用边界。
 */
public interface PlatformAuthenticatedExecutor {

    <T> Mono<T> call(Authentication authentication, Function<TrustedActor, T> work);

    <T> Mono<T> inTransaction(Authentication authentication, Function<TrustedActor, T> work);
}
