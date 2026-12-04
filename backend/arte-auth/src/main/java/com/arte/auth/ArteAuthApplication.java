package com.arte.auth;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * 独立运行的 ARTE OAuth 授权服务。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/04 ✾
 */
@SpringBootApplication
@EnableConfigurationProperties({AuthorizationSettings.class, CatalogAuthorizationSettings.class})
public class ArteAuthApplication {
    public static void main(String[] args) {
        SpringApplication.run(ArteAuthApplication.class, args);
    }
}
