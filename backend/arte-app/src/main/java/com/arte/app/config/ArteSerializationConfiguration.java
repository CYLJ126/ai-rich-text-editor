package com.arte.app.config;

import com.arte.core.serialize.SerializerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Arte 序列化配置
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/19 12:00 ✾
 */
@Configuration(proxyBeanMethods = false)
@ComponentScan("com.arte.core")
class ArteSerializationConfiguration {

    @Bean
    JsonMapper objectMapper() {
        return SerializerFactory.buildJsonMapperWithoutTypeProperty();
    }
}
