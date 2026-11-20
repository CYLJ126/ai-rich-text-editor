package com.arte.ainew.infrastructure.http;

import com.arte.ainew.common.validation.ContractChecks;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 精确 origin 白名单及 DNS 地址校验
 * <p>
 * 解析结果固定到本次连接，避免校验后重新解析目标。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 14:01 ✾
 */
public final class HttpEgressPolicy {

    private final Supplier<List<URI>> origins;
    private final LongSupplier revision;
    private final Supplier<Mono<Snapshot>> currentSnapshot;

    public HttpEgressPolicy(Supplier<List<URI>> origins) {
        this(origins, () -> 0L);
    }

    public HttpEgressPolicy(Supplier<List<URI>> origins, LongSupplier revision) {
        this(origins, revision, null);
    }

    public HttpEgressPolicy(Supplier<List<URI>> origins, LongSupplier revision, Supplier<Mono<Snapshot>> currentSnapshot) {
        this.origins = Objects.requireNonNull(origins);
        this.revision = Objects.requireNonNull(revision);
        this.currentSnapshot = currentSnapshot;
    }

    public long revision() {
        return revision.getAsLong();
    }

    /**
     * 校验静态工具出口配置，不创建模型配置对象或读取网络。
     */
    public static List<URI> validateOrigins(List<URI> origins) {
        List<URI> values = origins == null ? List.of() : ContractChecks.list(origins, "allowedOrigins", 0, 64);
        ContractChecks.unique(values, "allowedOrigins");
        values.forEach(HttpEgressPolicy::normalizeOrigin);
        return values;
    }

    public void validateOrigin(URI endpoint) {
        if (!allows(allowedOrigins(), endpoint)) {
            throw GenerationException.beforeSend("EGRESS_ORIGIN_DENIED");
        }
    }

    public List<URI> allowedOrigins() {
        return origins.get();
    }

    public static boolean allows(List<URI> origins, URI endpoint) {
        return origins.stream().anyMatch(origin -> sameOrigin(origin, endpoint));
    }

    public static URI normalizeOrigin(URI origin) {
        String scheme = origin.getScheme();
        String host = origin.getHost();
        int port = origin.getPort();
        if (scheme == null || host == null || port == 0 || port > 65535 || origin.getRawUserInfo() != null
                || origin.getRawQuery() != null || origin.getRawFragment() != null
                || !(origin.getRawPath().isEmpty() || origin.getRawPath().equals("/"))
                || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)
                && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)))) {
            throw new IllegalArgumentException("Invalid HTTP egress origin");
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        String authority = host.toLowerCase(Locale.ROOT);
        if (port != -1 && port != ("https".equals(scheme) ? 443 : 80)) {
            authority += ":" + port;
        }
        return URI.create(scheme + "://" + authority);
    }

    public List<InetAddress> resolveAddresses(URI endpoint) throws UnknownHostException {
        validateOrigin(endpoint);
        return validateResolvedAddresses(endpoint, InetAddress.getAllByName(endpoint.getHost()));
    }

    public Mono<List<InetAddress>> resolveAddresses(URI endpoint, Scheduler dnsScheduler) {
        return requireOrigin(endpoint, dnsScheduler).then(Mono.fromCallable(() ->
                validateResolvedAddresses(endpoint, InetAddress.getAllByName(endpoint.getHost()))).subscribeOn(dnsScheduler));
    }

    public Mono<Void> requireOrigin(URI endpoint, Scheduler blockingScheduler) {
        var allowed = currentSnapshot == null ? Mono.fromCallable(this::allowedOrigins).subscribeOn(blockingScheduler)
                : Mono.defer(currentSnapshot).map(Snapshot::origins);
        return allowed.filter(origins -> allows(origins, endpoint)).switchIfEmpty(Mono.error(() ->
                GenerationException.beforeSend("EGRESS_ORIGIN_DENIED"))).then();
    }

    public Mono<Long> requireAllowedRevision(URI endpoint, Scheduler blockingScheduler,
                                             Supplier<? extends RuntimeException> denied, Supplier<? extends RuntimeException> changed) {
        if (currentSnapshot != null) {
            return Mono.defer(currentSnapshot).filter(snapshot -> allows(snapshot.origins(), endpoint))
                    .map(Snapshot::revision).switchIfEmpty(Mono.error(denied));
        }
        return Mono.fromCallable(() -> {
            long before = revision();
            if (!allows(allowedOrigins(), endpoint)) throw denied.get();
            if (before != revision()) throw changed.get();
            return before;
        }).subscribeOn(blockingScheduler);
    }

    /**
     * 同一次出口策略读取取得的代次和精确来源名单。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/11/21 01:49 ✾
     */
    public record Snapshot(long revision, List<URI> origins) {
        public Snapshot {
            ContractChecks.range(revision, "egress revision", 0, Long.MAX_VALUE);
            origins = List.copyOf(origins);
        }
    }

    public List<InetAddress> validateAddresses(URI endpoint, InetAddress[] addresses) {
        validateOrigin(endpoint);
        return validateResolvedAddresses(endpoint, addresses);
    }

    private List<InetAddress> validateResolvedAddresses(URI endpoint, InetAddress[] addresses) {
        boolean loopback = endpoint.getHost().equals("127.0.0.1") || endpoint.getHost().equalsIgnoreCase("localhost");
        if (addresses.length == 0 || Arrays.stream(addresses).anyMatch(address -> loopback
                ? !address.isLoopbackAddress() : !publicAddress(address))) {
            throw GenerationException.beforeSend("EGRESS_ADDRESS_DENIED");
        }
        return List.copyOf(Arrays.asList(addresses));
    }

    private static boolean publicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        var bytes = address.getAddress();
        if (bytes.length == 16) {
            return (bytes[0] & 0xfe) != 0xfc;
        }
        int first = bytes[0] & 255, second = bytes[1] & 255;
        return first != 0 && first < 224 && !(first == 100 && second >= 64 && second <= 127)
                && !(first == 198 && (second == 18 || second == 19))
                && !(first == 192 && second == 0);
    }

    public static int port(URI uri) {
        return uri.getPort() == -1 ? (uri.getScheme().equalsIgnoreCase("https") ? 443 : 80) : uri.getPort();
    }

    private static boolean sameOrigin(URI left, URI right) {
        return left.getScheme().equalsIgnoreCase(right.getScheme()) && left.getHost().equalsIgnoreCase(right.getHost())
                && port(left) == port(right);
    }

    /**
     * Netty 只使用已校验地址；不在事件线程执行 DNS，也不接受重定向或替换目标。
     */
    public static AddressResolverGroup<InetSocketAddress> pinnedResolver(URI endpoint, List<InetAddress> addresses) {
        return new AddressResolverGroup<>() {
            @Override
            protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
                return new AbstractAddressResolver<>(executor, InetSocketAddress.class) {
                    @Override
                    protected boolean doIsResolved(InetSocketAddress address) {
                        return false;
                    }

                    private List<InetSocketAddress> targets(InetSocketAddress address) {
                        if (!address.getHostString().equalsIgnoreCase(endpoint.getHost()) || address.getPort() != port(endpoint)) {
                            throw GenerationException.beforeSend("EGRESS_ORIGIN_DENIED");
                        }
                        return addresses.stream().map(ip -> new InetSocketAddress(ip, address.getPort())).toList();
                    }

                    @Override
                    protected void doResolve(InetSocketAddress address, Promise<InetSocketAddress> promise) {
                        try {
                            promise.setSuccess(targets(address).getFirst());
                        } catch (RuntimeException error) {
                            promise.setFailure(error);
                        }
                    }

                    @Override
                    protected void doResolveAll(InetSocketAddress address, Promise<List<InetSocketAddress>> promise) {
                        try {
                            promise.setSuccess(targets(address));
                        } catch (RuntimeException error) {
                            promise.setFailure(error);
                        }
                    }
                };
            }
        };
    }
}
