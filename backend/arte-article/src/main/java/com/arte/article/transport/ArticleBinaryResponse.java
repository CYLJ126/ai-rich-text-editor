package com.arte.article.transport;

import com.arte.article.contract.ArticleCollaboration.Binary;
import com.arte.article.contract.ArticleFailure;
import com.arte.article.spi.ArticleWritingQueries.AttachmentDownload;
import com.arte.core.utils.media.pic.StaticSvg;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.*;
import org.springframework.http.server.reactive.ServerHttpRequest;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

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
        fileHeaders(headers, binary.name(), binary.mediaType(), download);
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

    static ResponseEntity<Flux<byte[]>> download(AttachmentDownload file, String range, boolean download) {
        HttpHeaders headers = privateHeaders();
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        long start = 0;
        long length = file.size();
        HttpStatus status = HttpStatus.OK;
        if (range != null) {
            try {
                List<HttpRange> ranges = HttpRange.parseRanges(range);
                if (ranges.size() != 1 || file.size() == 0) throw new IllegalArgumentException("single range required");
                start = ranges.getFirst().getRangeStart(file.size());
                long end = ranges.getFirst().getRangeEnd(file.size());
                if (start < 0 || start > end || end >= file.size())
                    throw new IllegalArgumentException("range outside file");
                length = end - start + 1;
                status = HttpStatus.PARTIAL_CONTENT;
                headers.set(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + file.size());
            } catch (IllegalArgumentException failure) {
                headers.set(HttpHeaders.CONTENT_RANGE, "bytes */" + file.size());
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE).headers(headers).build();
            }
        }
        fileHeaders(headers, file.name(), file.mediaType(), download);
        headers.setContentLength(length);
        long offset = start;
        long count = length;
        return ResponseEntity.status(status).headers(headers).body(Flux.defer(() -> file.bytes().apply(offset, count)));
    }

    private static void fileHeaders(HttpHeaders headers, String name, String mediaType, boolean download) {
        boolean svg = StaticSvg.MEDIA_TYPE.equals(mediaType);
        if (svg) headers.set("Content-Security-Policy", "default-src 'none'; sandbox");
        headers.setContentType(MediaType.parseMediaType(mediaType));
        headers.setContentDisposition((download || svg ? ContentDisposition.attachment() : ContentDisposition.inline())
                .filename(name, StandardCharsets.UTF_8).build());
    }

    static Mono<byte[]> read(ServerHttpRequest request, int limit) {
        if (request.getHeaders().getContentLength() > limit)
            return Mono.error(new ArticleFailure(com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED));
        return DataBufferUtils.join(request.getBody(), limit).map(buffer -> {
            try {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                return bytes;
            } finally {
                DataBufferUtils.release(buffer);
            }
        }).defaultIfEmpty(new byte[0]).onErrorMap(DataBufferLimitException.class,
                failure -> new ArticleFailure(com.arte.article.contract.ArticleErrorCode.LIMIT_EXCEEDED));
    }
}
