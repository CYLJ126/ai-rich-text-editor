package com.arte.article.configuration;

import com.arte.article.contract.ArticleFailure;
import com.arte.article.spi.ArticlePrivateObjectStore;
import com.qiniu.common.QiniuException;
import com.qiniu.storage.BucketManager;
import com.qiniu.storage.Region;
import com.qiniu.storage.UploadManager;
import com.qiniu.util.Auth;
import com.qiniu.util.StringMap;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.URI;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static com.arte.article.contract.ArticleErrorCode.AUTHORITY_UNAVAILABLE;

/**
 * 七牛去存储配置
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "arte.article.writing", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "arte.article.attachments", name = "storage", havingValue = "qiniu")
public class ArticleQiniuConfiguration {

    @Bean
    QiniuAccess articleQiniuAccess(
            @Value("${arte.article.attachments.qiniu.access-key:}") String accessKey,
            @Value("${arte.article.attachments.qiniu.secret-key:}") String secretKey,
            @Value("${arte.article.attachments.qiniu.bucket:}") String bucket,
            @Value("${arte.article.attachments.qiniu.domain:}") String domain) {
        if (accessKey.isBlank() || secretKey.isBlank() || bucket.isBlank() || domain.isBlank()) {
            throw new IllegalStateException("Article Qiniu storage configuration is incomplete");
        }
        URI origin = URI.create(domain);
        if (!"https".equals(origin.getScheme()) || origin.getHost() == null || origin.getPort() != -1
                || origin.getRawUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null
                || !origin.getRawPath().isEmpty()) {
            throw new IllegalStateException("Article Qiniu storage requires a dedicated HTTPS origin");
        }
        com.qiniu.storage.Configuration config = new com.qiniu.storage.Configuration(Region.autoRegion());
        config.useHttpsDomains = true;
        config.connectTimeout = 2;
        config.readTimeout = 3;
        config.writeTimeout = 4;
        config.retryMax = 0;
        Auth auth = Auth.create(accessKey, secretKey);
        BucketManager buckets = new BucketManager(auth, config);
        try {
            verifyBoundDomain(buckets.domainList(bucket), origin);
        } catch (QiniuException exception) {
            throw new IllegalStateException("Unable to verify Article Qiniu bucket domain", exception);
        }
        return new QiniuAccess(bucket, origin, auth, buckets, config, new ArticleImportObjectCipher(secretKey));
    }

    @Bean
    ArticlePrivateObjectStore articleQiniuStorage(QiniuAccess access) {
        return new QiniuObjects(access.bucket(), access.origin(), access.auth(), access.buckets(), new UploadManager(access.configuration()));
    }

    /** 文章附件和导入临时文件共用的七牛配置及区域发现入口。 */
    record QiniuAccess(String bucket, URI origin, Auth auth, BucketManager buckets,
                       com.qiniu.storage.Configuration configuration, ArticleImportObjectCipher importCipher) {}

    static void verifyBoundDomain(String[] domains, URI origin) {
        if (Arrays.stream(domains).noneMatch(origin.getHost()::equalsIgnoreCase)) {
            throw new IllegalStateException("Article Qiniu requires a domain bound to the configured bucket");
        }
    }

    private record QiniuObjects(String bucket, URI origin, Auth auth, BucketManager buckets,
                                UploadManager uploads) implements ArticlePrivateObjectStore {
        private static final OkHttpClient DOWNLOAD = new OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .cookieJar(CookieJar.NO_COOKIES).connectTimeout(2, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS).build();

        @Override
        public void write(String key, byte[] payload) {
            requireKey(key);
            try {
                uploads.put(payload, key, auth.uploadToken(bucket, key, 60, new StringMap().put("insertOnly", 1)));
            } catch (QiniuException exception) {
                if (exception.code() != 614) {
                    throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
                }
            }
        }

        @Override
        public byte[] read(String key, long expectedSize) {
            return readRequest(key, expectedSize).read();
        }

        @Override
        public Mono<byte[]> readAsync(String key, long expectedSize) {
            return Mono.create(sink -> {
                var request = readRequest(key, expectedSize);
                sink.onCancel(request::cancel);
                request.call().enqueue(new Callback() {
                    @Override
                    public void onFailure(Call call, IOException failure) {
                        sink.error(new ArticleFailure(AUTHORITY_UNAVAILABLE));
                    }

                    @Override
                    public void onResponse(Call call, Response response) {
                        try (response) {
                            sink.success(request.bytes(response));
                        } catch (IOException | ArticleFailure failure) {
                            sink.error(new ArticleFailure(AUTHORITY_UNAVAILABLE));
                        }
                    }
                });
            });
        }

        @Override
        public Optional<ReadRequest> prepareRead(String key, long expectedSize) {
            return Optional.of(readRequest(key, expectedSize));
        }

        private QiniuRead readRequest(String key, long expectedSize) {
            requireKey(key);
            if (expectedSize < 1 || expectedSize > 8 * 1024 * 1024) {
                throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
            }
            String url = auth.privateDownloadUrl(origin + "/" + key, 30);
            Request request = new Request.Builder().url(url).header("Accept-Encoding", "identity").build();
            return new QiniuRead(DOWNLOAD.newCall(request), expectedSize);
        }

        private record QiniuRead(Call call, long expectedSize) implements ReadRequest {
            @Override
            public byte[] read() {
                try (Response response = call.execute()) {
                    return bytes(response);
                } catch (IOException exception) {
                    throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
                }
            }

            private byte[] bytes(Response response) throws IOException {
                ResponseBody body = response.body();
                if (response.code() != 200 || body == null || body.contentLength() >= 0 && body.contentLength() != expectedSize)
                    throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
                byte[] payload = body.byteStream().readNBytes((int) expectedSize + 1);
                if (payload.length != expectedSize) throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
                return payload;
            }

            @Override
            public void cancel() {
                call.cancel();
            }
        }

        @Override
        public void delete(String key) {
            requireKey(key);
            try {
                buckets.delete(bucket, key);
            } catch (QiniuException exception) {
                if (exception.code() != 612) {
                    throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
                }
            }
        }

        private static void requireKey(String key) {
            if (!key.matches("arte-article/v1/[a-f0-9]{64}")) {
                throw new IllegalArgumentException("invalid article object key");
            }
        }
    }
}
