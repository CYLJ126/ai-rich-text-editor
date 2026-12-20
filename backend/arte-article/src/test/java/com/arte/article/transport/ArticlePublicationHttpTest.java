package com.arte.article.transport;

import com.arte.article.application.ArticleDeliveryService.Issued;
import com.arte.article.application.ArticleDeliveryService.Preview;
import com.arte.article.spi.ArticleRevisionCommands;
import com.arte.article.spi.ArticleWritingQueries;
import com.arte.core.serialize.SerializerFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.util.List;

import static com.arte.article.contract.ArticleCollaboration.DeliveryKind.PUBLICATION;
import static com.arte.article.contract.ArticleCollaboration.DeliveryMode.FIXED;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ArticlePublicationHttpTest {
    @ParameterizedTest
    @CsvSource({"omitted,false", "false,false", "true,true"})
    void previewAndPublishAcceptTheOptionalCopyPermission(String field, boolean allowCopy) {
        var queries = mock(ArticleWritingQueries.class);
        var revisions = mock(ArticleRevisionCommands.class);
        when(queries.deliveryPreview(isNull(), any(), eq(PUBLICATION), eq(FIXED), isNull(), anyList()))
                .thenReturn(Mono.just(new Preview(List.of(), 1, 1)));
        when(revisions.createDelivery(isNull(), any(), any(), eq(PUBLICATION), eq(FIXED), isNull(), eq(""), anyList(), eq(allowCopy)))
                .thenReturn(Mono.just(new Issued(null, null)));
        var controller = new ArticleCollaborationController(null, queries, revisions);
        var http = WebTestClient.bindToController(controller).controllerAdvice(new ArticleWritingErrors())
                .httpMessageCodecs(codecs -> codecs.defaultCodecs()
                        .jacksonJsonDecoder(new JacksonJsonDecoder(SerializerFactory.buildJsonMapperWithoutTypeProperty())))
                .build();
        String body = """
                {"source":{"scope":{"tenantId":"tenant","workspaceId":"space"},
                           "resource":{"tenantId":"tenant","type":"article","resourceId":"article"}},
                 "mode":"FIXED","items":[{"articleId":"article","revisionNo":1}],"label":""%s}
                """.formatted("omitted".equals(field) ? "" : ",\"allowCopy\":" + field);

        http.post().uri("/article/publication/preview").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.success").isEqualTo(true);
        http.post().uri("/article/publication/publish").header("Idempotency-Key", "test-publication")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.success").isEqualTo(true);
        verify(revisions).createDelivery(isNull(), any(), any(), eq(PUBLICATION), eq(FIXED), isNull(), eq(""), anyList(), eq(allowCopy));
    }
}
