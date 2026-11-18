package com.arte.article.configuration;

import com.arte.ainew.application.auth.AdmissionAuthorization;
import com.arte.ainew.application.entry.DefaultPreparedActionService;
import com.arte.ainew.config.NewAiProperties;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;

class ArticleCanvasAiConfigurationTest {
    @Test
    void allFourPublishedSchemasAreAcceptedByThePlatformRegistry() {
        ArticleCanvasAiConfiguration configuration = new ArticleCanvasAiConfiguration(true, true);
        assertDoesNotThrow(() -> new DefaultPreparedActionService(List.of(configuration.articleCanvasDrawioGenerate().action(),
                configuration.articleCanvasMindmapGenerate().action(), configuration.articleCanvasDrawioPatch().action(),
                configuration.articleCanvasMindmapPatch().action()), null, null, mock(AdmissionAuthorization.class), null, null,
                NewAiProperties.defaultLimits(), null, null, null, null, null, null, null, null, null, null, null, null, Clock.systemUTC()));
    }
}
