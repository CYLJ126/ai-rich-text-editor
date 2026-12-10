package com.arte.article.transport;

import com.arte.article.application.ArticleAttachmentService;
import com.arte.article.spi.ArticleWritingQueries.AttachmentDownload;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Flux;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ArticleBinaryResponseTest {

    @Test
    void streamsOnlyTheRequestedBytesForALargeAttachment() throws Exception {
        long size = ArticleAttachmentService.MAX_BYTES;
        var file = new AttachmentDownload("视频.mp4", "video/mp4", size, (offset, length) -> {
            assertEquals(size - 10, offset);
            assertEquals(10, length);
            byte[] bytes = new byte[10];
            Arrays.fill(bytes, (byte) 12);
            return Flux.just(bytes);
        });
        var response = ArticleBinaryResponse.download(file, "bytes=-10", false);
        assertEquals(206, response.getStatusCode().value());
        assertEquals("bytes 536870902-536870911/536870912", response.getHeaders().getFirst("Content-Range"));
        assertEquals("video/mp4", response.getHeaders().getFirst("Content-Type"));
        assertEquals(10, response.getBody().blockFirst().length);

        var rejected = ArticleBinaryResponse.download(file, "bytes=536870912-", false);
        assertEquals(416, rejected.getStatusCode().value());
        assertEquals("bytes */536870912", rejected.getHeaders().getFirst("Content-Range"));
    }

    @Test
    void servesSvgBytesForImagePreviewsWithoutAnInlineDocumentResponse() {
        byte[] payload = {12};
        var svg = new AttachmentDownload("diagram.svg", "image/svg+xml", payload.length,
                (offset, length) -> Flux.just(payload));
        var response = ArticleBinaryResponse.download(svg, null, false);
        assertEquals("image/svg+xml", response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE));
        assertEquals("attachment", response.getHeaders().getContentDisposition().getType());
        assertEquals("default-src 'none'; sandbox", response.getHeaders().getFirst("Content-Security-Policy"));
        assertArrayEquals(payload, response.getBody().blockFirst());
    }
}
