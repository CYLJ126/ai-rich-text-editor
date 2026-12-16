package com.arte.article.configuration;

import com.arte.article.spi.ArticleImportTempStore;
import com.qiniu.common.QiniuException;
import com.qiniu.http.Client;
import com.qiniu.storage.*;
import com.qiniu.storage.model.FileListing;
import com.qiniu.util.Auth;
import com.qiniu.util.StringMap;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 配置批量 Markdown 导入使用的七牛私有桶及分片上传客户端。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 18:39 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"arte.article.writing.enabled", "arte.article.distributed-import.enabled"}, havingValue = "true")
class ArticleImportQiniuConfiguration {
    private static final String PREFIX = "article-import/v1/";

    @Bean
    ArticleImportTempStore articleImportTempStore(
            @Value("${arte.article.distributed-import.qiniu.access-key:}") String accessKey,
            @Value("${arte.article.distributed-import.qiniu.secret-key:}") String secretKey,
            @Value("${arte.article.distributed-import.qiniu.bucket:}") String bucket,
            @Value("${arte.article.distributed-import.qiniu.domain:}") URI domain,
            @Value("${arte.article.distributed-import.qiniu.upload-origin:}") URI uploadOrigin,
            @Value("${arte.article.attachments.qiniu.bucket:}") String attachmentBucket) throws QiniuException {
        requireOrigin(domain);
        requireOrigin(uploadOrigin);
        if (accessKey.isBlank() || secretKey.isBlank() || bucket.isBlank() || bucket.equals(attachmentBucket)) {
            throw new IllegalStateException("Distributed article import requires a separate private bucket and credentials");
        }
        com.qiniu.storage.Configuration config = new com.qiniu.storage.Configuration(Region.autoRegion());
        config.useHttpsDomains = true;
        config.connectTimeout = 5;
        config.readTimeout = 20;
        config.writeTimeout = 20;
        config.retryMax = 0;
        Auth auth = Auth.create(accessKey, secretKey);
        BucketManager manager = new BucketManager(auth, config);
        ArticleQiniuConfiguration.verifyBoundDomain(manager.domainList(bucket), domain);
        if (manager.getBucketInfo(bucket).getPrivate() != 1) {
            throw new IllegalStateException("Article import bucket must be private");
        }
        return new QiniuTempStore(bucket, domain, uploadOrigin.toString(), auth, manager, new Client(config));
    }

    private static void requireOrigin(URI origin) {
        if (!"https".equals(origin.getScheme()) || origin.getHost() == null || origin.getPort() != -1
                || origin.getRawUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null
                || !origin.getRawPath().isEmpty()) {
            throw new IllegalStateException("Article import storage requires HTTPS origins");
        }
    }

    /**
     * 使用短期签名连接读写导入临时桶的对象。
     */
    private record QiniuTempStore(String bucket, URI origin, String up, Auth auth, BucketManager buckets,
                                  Client client) implements ArticleImportTempStore {
        private static final int PART_SIZE = 8 * 1024 * 1024;
        private static final OkHttpClient DOWNLOAD = new OkHttpClient.Builder().followRedirects(false)
                .followSslRedirects(false).connectTimeout(5, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(4, TimeUnit.MINUTES).build();

        @Override
        public String begin(String key, Instant deadline) throws IOException {
            String id = new ApiUploadV2InitUpload(client).request(
                    new ApiUploadV2InitUpload.Request(up, token(key, deadline)).setKey(key)).getUploadId();
            if (id == null || id.isBlank()) {
                throw new IOException("Qiniu did not return an upload ID");
            }
            return id;
        }

        @Override
        public void upload(String key, String uploadId, Instant deadline, Path file) throws IOException {
            String token = token(key, deadline);
            ApiUploadV2UploadPart api = new ApiUploadV2UploadPart(client);
            List<Map<String, Object>> parts = new ArrayList<>();
            try (InputStream input = Files.newInputStream(file)) {
                byte[] bytes = new byte[PART_SIZE];
                for (int count; (count = input.readNBytes(bytes, 0, bytes.length)) > 0; ) {
                    if (Thread.currentThread().isInterrupted() || !Instant.now().isBefore(deadline)) {
                        throw new IOException("Temporary object upload expired");
                    }
                    int number = parts.size() + 1;
                    String etag = api.request(new ApiUploadV2UploadPart.Request(up, token, uploadId, number)
                            .setKey(key).setUploadData(bytes, 0, count, null)).getEtag();
                    if (etag == null) {
                        throw new IOException("Qiniu did not return a part ETag");
                    }
                    parts.add(Map.of("etag", etag, "partNumber", number));
                }
            }
            String stored = new ApiUploadV2CompleteUpload(client).request(
                    new ApiUploadV2CompleteUpload.Request(up, token, uploadId, parts).setKey(key)
                            .setFileMimeType("application/octet-stream")).getKey();
            if (!key.equals(stored)) {
                throw new IOException("Qiniu returned a different object key");
            }
        }

        @Override
        public boolean exists(String key) throws IOException {
            requireKey(key);
            try {
                return buckets.stat(bucket, key) != null;
            } catch (QiniuException failure) {
                if (failure.code() == 612) {
                    return false;
                }
                throw failure;
            }
        }

        @Override
        public void download(String key, Path target, long expectedSize) throws IOException {
            requireKey(key);
            Request request = new Request.Builder().url(auth.privateDownloadUrl(origin + "/" + key, 300))
                    .header("Accept-Encoding", "identity").build();
            try (Response response = DOWNLOAD.newCall(request).execute()) {
                ResponseBody body = response.body();
                if (response.code() != 200 || body == null
                        || body.contentLength() >= 0 && body.contentLength() != expectedSize) {
                    throw new IOException("Temporary object unavailable or changed");
                }
                try (OutputStream output = Files.newOutputStream(target)) {
                    InputStream input = body.byteStream();
                    byte[] buffer = new byte[64 * 1024];
                    long remaining = expectedSize;
                    while (remaining > 0) {
                        int count = input.readNBytes(buffer, 0, (int) Math.min(remaining, buffer.length));
                        if (count == 0) {
                            throw new IOException("Temporary object ended early");
                        }
                        output.write(buffer, 0, count);
                        remaining -= count;
                    }
                    if (input.read() != -1) {
                        throw new IOException("Temporary object is larger than declared");
                    }
                }
            }
        }

        @Override
        public void abort(String key, String uploadId) throws IOException {
            try {
                new ApiUploadV2AbortUpload(client).request(new ApiUploadV2AbortUpload.Request(
                        up, token(key, Instant.now().plusSeconds(60)), uploadId).setKey(key)).getResponse().close();
            } catch (QiniuException failure) {
                if (failure.code() != 612 && failure.code() != 404 && failure.code() != 701) {
                    throw failure;
                }
            }
        }

        @Override
        public void delete(String key) throws IOException {
            requireKey(key);
            try {
                com.qiniu.http.Response response = buckets.delete(bucket, key);
                try {
                    if (!response.isOK() && response.statusCode != 612) {
                        throw new IOException("Temporary object delete failed");
                    }
                } finally {
                    response.close();
                }
            } catch (QiniuException failure) {
                if (failure.code() != 612) {
                    throw failure;
                }
            }
        }

        @Override
        public Page list(String marker) throws IOException {
            FileListing files = buckets.listFiles(bucket, PREFIX, marker, 100, null);
            if (files.items == null) {
                return new Page(List.of(), files.marker);
            }
            return new Page(Arrays.stream(files.items).map(item -> new ObjectInfo(item.key,
                    Instant.ofEpochSecond(item.putTime / 10_000_000))).toList(), files.marker);
        }

        private String token(String key, Instant deadline) {
            requireKey(key);
            return auth.uploadTokenWithDeadline(bucket, key, deadline.getEpochSecond(),
                    new StringMap().put("insertOnly", 1), true);
        }

        private static void requireKey(String key) {
            if (!key.matches("article-import/v1/[0-9a-f-]{36}/[0-9a-f-]{36}/(source\\.zip|plan\\.pack|review\\.json\\.gz)")) {
                throw new IllegalArgumentException("Invalid article import object key");
            }
        }
    }
}
