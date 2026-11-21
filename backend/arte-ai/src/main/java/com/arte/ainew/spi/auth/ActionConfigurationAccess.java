package com.arte.ainew.spi.auth;

import com.arte.core.pojo.platform.ExecutionOwner;
import com.arte.core.pojo.platform.Scope;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Mono;

import java.util.function.Function;

/**
 * 宿主捕获会话证据，并在配置事务内复核当前空间资格。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/16 11:14 ✾
 */
public interface ActionConfigurationAccess {

    Session capture(Authentication authentication);

    interface Session {
        default <T> T inCurrentTransaction(Scope scope, Function<ExecutionOwner, T> operation) {
            throw new UnsupportedOperationException("JDBC action configuration authorization is unavailable");
        }

        default Mono<ExecutionOwner> requireInReactiveTransaction(Scope scope) {
            return Mono.error(new org.springframework.security.access.AccessDeniedException("Reactive action configuration authorization is unavailable"));
        }
    }
}
