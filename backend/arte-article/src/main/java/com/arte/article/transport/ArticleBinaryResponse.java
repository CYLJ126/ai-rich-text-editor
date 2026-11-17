package com.arte.article.transport;

import com.arte.article.application.ArticleAttachmentService.Download;
import com.arte.article.contract.ArticleCollaboration.Binary;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * 构造文章文件和附件下载响应。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
final class ArticleBinaryResponse {

    private ArticleBinaryResponse() {
    }

    static HttpHeaders privateHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl("private, no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Robots-Tag", "noindex, nofollow, noarchive");
        return headers;
    }

    static ResponseEntity<byte[]> file(Binary binary, String range, boolean download) {
        HttpHeaders headers = privateHeaders();
        headers.setContentType(MediaType.parseMediaType(binary.mediaType()));
        headers.setContentDisposition((download ? ContentDisposition.attachment() : ContentDisposition.inline())
                .filename(binary.name(), StandardCharsets.UTF_8).build());
        byte[] bytes = binary.bytes();
        headers.set("Accept-Ranges", "bytes");
        if (range != null) {
            try {
                List<HttpRange> ranges = HttpRange.parseRanges(range);
                if (ranges.size() != 1 || bytes.length == 0) {
                    throw new IllegalArgumentException("single range required");
                }
                long start = ranges.getFirst().getRangeStart(bytes.length);
                long end = ranges.getFirst().getRangeEnd(bytes.length);
                if (start < 0 || start > end || start >= bytes.length) {
                    throw new IllegalArgumentException("range outside file");
                }
                headers.set("Content-Range", "bytes " + start + "-" + end + "/" + bytes.length);
                return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT).headers(headers)
                        .body(Arrays.copyOfRange(bytes, (int) start, (int) end + 1));
            } catch (IllegalArgumentException exception) {
                headers.set("Content-Range", "bytes */" + bytes.length);
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE).headers(headers).build();
            }
        }
        return ResponseEntity.ok().headers(headers).body(bytes);
    }

    static void write(Download file, String range, boolean download, HttpServletResponse response) throws IOException {
        privateHeaders().forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
        response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
        long start = 0;
        long length = file.size();
        if (range != null) {
            try {
                List<HttpRange> ranges = HttpRange.parseRanges(range);
                if (ranges.size() != 1 || file.size() == 0) throw new IllegalArgumentException("single range required");
                start = ranges.getFirst().getRangeStart(file.size());
                long end = ranges.getFirst().getRangeEnd(file.size());
                if (start < 0 || start > end || end >= file.size())
                    throw new IllegalArgumentException("range outside file");
                length = end - start + 1;
                response.setStatus(HttpStatus.PARTIAL_CONTENT.value());
                response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + file.size());
            } catch (IllegalArgumentException failure) {
                response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + file.size());
                response.setStatus(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value());
                return;
            }
        }
        response.setContentType(file.mediaType());
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, (download ? ContentDisposition.attachment() : ContentDisposition.inline())
                .filename(file.name(), StandardCharsets.UTF_8).build().toString());
        response.setContentLengthLong(length);
        file.transfer().write(start, length, response.getOutputStream());
    }
}
