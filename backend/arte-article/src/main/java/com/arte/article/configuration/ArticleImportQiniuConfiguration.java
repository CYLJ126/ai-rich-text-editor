package com.arte.article.configuration;

import com.arte.article.spi.ArticleImportTempStore;
import com.qiniu.common.QiniuException;
import com.qiniu.http.Client;
import com.qiniu.storage.*;
import com.qiniu.util.Auth;
import com.qiniu.util.StringMap;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 复用文章附件七牛桶，提供加密导入临时对象的分片上传和读取。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 18:39 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "arte.article.writing.enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "arte.article.attachments", name = "storage", havingValue = "qiniu")
class ArticleImportQiniuConfiguration {
    @Bean
    ArticleImportTempStore articleImportTempStore(ArticleQiniuConfiguration.QiniuAccess access) {
        com.qiniu.storage.Configuration transfer = new com.qiniu.storage.Configuration(access.configuration().region);
        transfer.useHttpsDomains = true;
        transfer.connectTimeout = 5;
        transfer.readTimeout = 20;
        transfer.writeTimeout = 20;
        transfer.retryMax = 0;
        return new QiniuTempStore(access.bucket(), access.origin(), access.auth(), access.buckets(), transfer,
                new Client(transfer), access.importCipher());
    }

    /** 在文章附件桶的临时前缀内上传和读取加密对象。 */
    private record QiniuTempStore(String bucket, URI origin, Auth auth, BucketManager buckets,
                                  com.qiniu.storage.Configuration transfer, Client client,
                                  ArticleImportObjectCipher cipher) implements ArticleImportTempStore {
        private static final OkHttpClient DOWNLOAD = new OkHttpClient.Builder().followRedirects(false)
                .followSslRedirects(false).connectTimeout(5, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(4, TimeUnit.MINUTES).build();

        @Override
        public String begin(String key, Instant deadline) throws IOException {
            String uploadToken = token(key, deadline);
            String id = new ApiUploadV2InitUpload(client).request(
                    new ApiUploadV2InitUpload.Request(transfer.upHost(uploadToken), uploadToken).setKey(key)).getUploadId();
            if (id == null || id.isBlank()) {
                throw new IOException("Qiniu did not return an upload ID");
            }
            return id;
        }

        @Override
        public void upload(String key, String uploadId, Instant deadline, Path file) throws IOException {
            String token = token(key, deadline);
            String up = transfer.upHost(token);
            ApiUploadV2UploadPart api = new ApiUploadV2UploadPart(client);
            List<Map<String, Object>> parts = new ArrayList<>();
            ArticleImportObjectCipher.ObjectCipher encryption = cipher.encrypt(key);
            try (InputStream input = Files.newInputStream(file)) {
                byte[] bytes = new byte[ArticleImportObjectCipher.CHUNK_BYTES];
                for (int count; (count = input.readNBytes(bytes, 0, bytes.length)) > 0; ) {
                    if (Thread.currentThread().isInterrupted() || !Instant.now().isBefore(deadline)) {
                        throw new IOException("Temporary object upload expired");
                    }
                    int number = parts.size() + 1;
                    byte[] chunk = encryption.seal(number, bytes, count);
                    String etag = api.request(new ApiUploadV2UploadPart.Request(up, token, uploadId, number)
                            .setKey(key).setUploadData(chunk, 0, chunk.length, null)).getEtag();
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
                long encryptedSize = ArticleImportObjectCipher.encryptedSize(expectedSize);
                if (response.code() != 200 || body == null
                        || body.contentLength() >= 0 && body.contentLength() != encryptedSize) {
                    throw new IOException("Temporary object unavailable or changed");
                }
                try (OutputStream output = Files.newOutputStream(target)) {
                    cipher.decrypt(key, body.byteStream(), output, expectedSize);
                }
            }
        }

        @Override
        public void abort(String key, String uploadId) throws IOException {
            try {
                String uploadToken = token(key, Instant.now().plusSeconds(60));
                new ApiUploadV2AbortUpload(client).request(new ApiUploadV2AbortUpload.Request(
                        transfer.upHost(uploadToken), uploadToken, uploadId).setKey(key)).getResponse().close();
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

        private String token(String key, Instant deadline) {
            requireKey(key);
            return auth.uploadTokenWithDeadline(bucket, key, deadline.getEpochSecond(),
                    new StringMap().put("insertOnly", 1).put("deleteAfterDays", 3), true);
        }

        private static void requireKey(String key) {
            if (!ArticleImportTempStore.isObjectKey(QINIU_PREFIX, key)) {
                throw new IllegalArgumentException("Invalid article import object key");
            }
        }
    }
}
