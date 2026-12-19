package com.arte.app.config;

import com.arte.app.config.bean.WebSecurityProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ByteArrayResource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    void initialPasswordUsesFilteredProfileAndDeploymentEnvironment() throws Exception {
        var profile = new Properties();
        try (var common = Files.newBufferedReader(Path.of("../profile/common.properties"));
             var local = Files.newBufferedReader(Path.of("../profile/app.properties"))) {
            profile.load(common);
            profile.load(local);
        }

        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        // Load the filtered main resource because the test classpath has its own application.yml.
        sources.addFirst(new MapPropertySource("test-config",
                Map.of("spring.config.location", "file:./target/classes/application.yml")));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);

        var binder = Binder.get(environment);
        assertTrue(environment.containsProperty("JWT_DEFAULT_PASSWORD"), "missing filtered password configuration");
        String localPassword = profile.getProperty("jwt.default-password", "");
        assertTrue(localPassword.equals(binder.bindOrCreate("jwt", WebSecurityProperties.class).getDefaultPassword()),
                "initial password must match the Maven profile");

        sources.addFirst(new SystemEnvironmentPropertySource("test-env",
                Map.of("JWT_DEFAULT_PASSWORD", "deployment-password")));
        assertEquals("deployment-password", binder.bindOrCreate("jwt", WebSecurityProperties.class).getDefaultPassword());
    }
}
