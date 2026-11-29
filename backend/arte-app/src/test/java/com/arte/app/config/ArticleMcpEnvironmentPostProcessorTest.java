package com.arte.app.config;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ArticleMcpEnvironmentPostProcessorTest {

    @ParameterizedTest
    @CsvSource({
            "true, true, true, true",
            "false, true, true, false",
            "true, false, true, false",
            "true, true, false, false"
    })
    void serverFollowsAllThreeApplicationSwitches(boolean mcp, boolean writing, boolean ai, boolean enabled) {
        var environment = new MockEnvironment()
                .withProperty("arte.article.mcp.enabled", Boolean.toString(mcp))
                .withProperty("arte.article.writing.enabled", Boolean.toString(writing))
                .withProperty("arte.ai.enabled", Boolean.toString(ai))
                .withProperty("spring.ai.mcp.server.enabled", Boolean.toString(!enabled));

        new ArticleMcpEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertEquals(enabled, environment.getRequiredProperty("spring.ai.mcp.server.enabled", Boolean.class));
    }
}
