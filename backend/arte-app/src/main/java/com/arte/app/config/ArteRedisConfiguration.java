package com.arte.app.config;

import com.arte.core.serialize.SerializerFactory;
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
        config.setCodec(new JsonJackson3Codec(SerializerFactory.buildJsonMapperWithTypeProperty()));
        return Redisson.create(config);
    }

    @Bean(destroyMethod = "")
    RedissonReactiveClient redissonReactiveClient(RedissonClient client) {
        return client.reactive();
    }
}
