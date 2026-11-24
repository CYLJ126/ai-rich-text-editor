package com.arte.app.config;

import com.arte.core.serialize.SerializerFactory;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.api.RedissonReactiveClient;
import org.redisson.codec.JsonJackson3Codec;
import org.redisson.config.Config;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;

/**
 * Redisson 配置
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:00 ✾
 */
@Configuration(proxyBeanMethods = false)
class ArteRedisConfiguration {

    @Bean(destroyMethod = "shutdown")
    RedissonClient redissonClient() throws IOException {
        Config config;
        try (var input = new ClassPathResource("redisson.yml").getInputStream()) {
            config = Config.fromYAML(input);
        }
        // 让 Redisson 的 DNS 监测及时看到容器地址变化。
        config.setAddressResolverGroupFactory((datagramChannel, socketChannel, nameServers) ->
                new DnsAddressResolverGroup(new DnsNameResolverBuilder()
                        .datagramChannelType(datagramChannel)
                        .socketChannelType(socketChannel, true)
                        .nameServerProvider(nameServers)
                        .ttl(0, 1)
                        .negativeTtl(0)));
        config.setCodec(new JsonJackson3Codec(SerializerFactory.buildJsonMapperWithTypeProperty()));
        return Redisson.create(config);
    }

    @Bean(destroyMethod = "")
    RedissonReactiveClient redissonReactiveClient(RedissonClient client) {
        return client.reactive();
    }
}
