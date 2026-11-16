package com.arte.article.application;

import com.arte.article.contract.ArticleFailure;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ArticleMediaTypeTest {

    @Test
    void selectsLegacyMediaAndChecksItsContainer() {
        Map<String, String> samples = Map.of(
                "recording.MP3", "49443304000000000000",
                "quicktime.mov", "000000146674797071742020",
                "video.m4v", "00000014667479706d703432",
                "video.webm", "1a45dfa38a4282847765626d");
        samples.forEach((name, header) -> {
            String type = ArticleAttachmentService.mediaTypeForName(name);
            assertNotEquals(ArticleAttachmentService.DOWNLOAD_MEDIA_TYPE, type);
            assertDoesNotThrow(() -> ArticleAttachmentService.inspect(type, HexFormat.of().parseHex(header)));
            assertThrows(ArticleFailure.class,
                    () -> ArticleAttachmentService.inspect(type, "text content".getBytes(StandardCharsets.UTF_8)));
        });
        assertEquals(ArticleAttachmentService.DOWNLOAD_MEDIA_TYPE, ArticleAttachmentService.mediaTypeForName("report.pdf"));
    }
}
