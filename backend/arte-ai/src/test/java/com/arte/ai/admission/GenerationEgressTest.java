package com.arte.ai.admission;

import com.arte.ai.infrastructure.http.GenerationException;
import com.arte.ai.infrastructure.http.HttpEgressPolicy;
import io.netty.util.concurrent.DefaultEventExecutor;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 无网络验证出口及已校验地址固定，不依赖实际 DNS 或供应商密钥。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/6 14:01 ✾
 */
public class GenerationEgressTest {

    @Test
    public void originIsExactAndAllDnsAnswersMustBePublic() throws Exception {
        var endpoint = URI.create("https://api.deepseek.com/v1");
        var policy = new HttpEgressPolicy(() -> List.of(URI.create("https://api.deepseek.com")));
        policy.validateOrigin(endpoint);
        assertThrows(GenerationException.class, () -> policy.validateOrigin(URI.create("https://api.deepseek.com.evil.test/v1")));
        assertThrows(GenerationException.class, () -> policy.validateOrigin(URI.create("https://api.deepseek.com:444/v1")));
        for (String address : List.of("127.0.0.1", "10.0.0.1", "169.254.169.254", "100.64.0.1", "::1", "fc00::1")) {
            var ip = InetAddress.getByName(address);
            assertThrows(GenerationException.class, () -> policy.validateAddresses(endpoint, new InetAddress[]{ip}));
        }
        var publicIp = InetAddress.getByAddress(new byte[]{8, 8, 8, 8});
        assertEquals(List.of(publicIp), policy.validateAddresses(endpoint, new InetAddress[]{publicIp}));
        assertThrows(GenerationException.class, () -> policy.validateAddresses(endpoint,
                new InetAddress[]{publicIp, InetAddress.getLoopbackAddress()}));
    }

    @Test
    public void explicitLoopbackTestOriginAndPinnedResolverCannotSwitchTargets() throws Exception {
        var endpoint = URI.create("http://127.0.0.1:8080/v1");
        var policy = new HttpEgressPolicy(() -> List.of(URI.create("http://127.0.0.1:8080")));
        var addresses = policy.validateAddresses(endpoint, new InetAddress[]{InetAddress.getByName("127.0.0.1")});
        var group = HttpEgressPolicy.pinnedResolver(endpoint, addresses);
        var executor = new DefaultEventExecutor();
        try {
            var resolver = group.getResolver(executor);
            assertEquals(addresses.getFirst(), resolver.resolve(InetSocketAddress.createUnresolved("127.0.0.1", 8080)).sync().getNow().getAddress());
            var denied = resolver.resolve(InetSocketAddress.createUnresolved("other.test", 8080)).await();
            assertFalse(denied.isSuccess());
            assertTrue(denied.cause() instanceof GenerationException);
        } finally {
            group.close();
            executor.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).sync();
        }
        assertThrows(IllegalArgumentException.class, () -> HttpEgressPolicy.validateOrigins(List.of(URI.create("http://example.test"))));
    }

    @Test
    public void synchronousEgressQuoteRetainsVersionConflictAndOriginRejection() {
        var endpoint = URI.create("https://example.com/v1");
        var revisions = new AtomicInteger(4);
        var policy = new HttpEgressPolicy(() -> List.of(URI.create("https://example.com")), revisions::getAndIncrement);
        var denied = new IllegalArgumentException("origin denied");
        var changed = new IllegalStateException("revision changed");
        var scheduler = reactor.core.scheduler.Schedulers.immediate();
        assertSame(changed, assertThrows(IllegalStateException.class, () ->
                policy.requireAllowedRevision(endpoint, scheduler, () -> denied, () -> changed).block()));
        assertSame(denied, assertThrows(IllegalArgumentException.class, () ->
                policy.requireAllowedRevision(URI.create("https://other.example/v1"), scheduler, () -> denied, () -> changed).block()));
    }

}
