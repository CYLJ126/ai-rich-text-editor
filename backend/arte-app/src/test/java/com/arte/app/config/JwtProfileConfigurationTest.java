package com.arte.app.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ByteArrayResource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class JwtProfileConfigurationTest {
    @Test
    void buildDefaultCanBeOverriddenAtRuntime() throws Exception {
        String template = Files.readString(Path.of("src/main/resources/application.yml"));
        String yaml = template.replaceAll("@[^@\\s]+@", "build-value");
        var source = new YamlPropertySourceLoader().load("application", new ByteArrayResource(
                yaml.getBytes(StandardCharsets.UTF_8))).getFirst();
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(source);
        assertEquals("build-value", environment.getProperty("jwt.base64-secret-key"));

        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("test-env",
                Map.of("JWT_BASE64_SECRET_KEY", "environment-value")));
        assertEquals("environment-value", environment.getProperty("jwt.base64-secret-key"));

        environment.getPropertySources().addFirst(new MapPropertySource("command-line",
                Map.of("jwt.base64-secret-key", "argument-value")));
        assertEquals("argument-value", environment.getProperty("jwt.base64-secret-key"));
    }
}
