package com.arte.article.transport;

import com.arte.article.application.ArticleAttachmentService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ArticleBinaryResponseTest {

    @Test
    void streamsOnlyTheRequestedBytesForALargeAttachment() throws Exception {
        long size = ArticleAttachmentService.MAX_BYTES;
        var file = new ArticleAttachmentService.Download("视频.mp4", "video/mp4", size, (offset, length, output) -> {
            assertEquals(size - 10, offset);
            assertEquals(10, length);
            byte[] bytes = new byte[10];
            Arrays.fill(bytes, (byte) 12);
            output.write(bytes);
        });
        var response = new MockHttpServletResponse();
        ArticleBinaryResponse.write(file, "bytes=-10", false, response);
        assertEquals(206, response.getStatus());
        assertEquals("bytes 536870902-536870911/536870912", response.getHeader("Content-Range"));
        assertEquals("video/mp4", response.getContentType());
        assertEquals(10, response.getContentAsByteArray().length);

        var rejected = new MockHttpServletResponse();
        ArticleBinaryResponse.write(file, "bytes=536870912-", false, rejected);
        assertEquals(416, rejected.getStatus());
        assertEquals("bytes */536870912", rejected.getHeader("Content-Range"));
    }
}
