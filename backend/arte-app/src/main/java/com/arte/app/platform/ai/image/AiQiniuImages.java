package com.arte.app.platform.ai.image;

import com.qiniu.common.QiniuException;
import com.qiniu.storage.BucketManager;
import com.qiniu.storage.Region;
import com.qiniu.util.Auth;
import com.qiniu.util.StringMap;
import okhttp3.CookieJar;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;

import static com.arte.app.platform.ai.image.AiImageFiles.requireObjectKey;

/**
 * AI 图片使用的七牛对象读写。读取按桶的访问模式选择地址，上传和删除由服务端授权。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:00 ✾
 */
@Component
@ConditionalOnProperty(name = "arte.ai.enabled", havingValue = "true")
final class AiQiniuImages {
    private final String bucket;
    private final URI origin;
    private final Auth auth;
    private final BucketManager buckets;
    private final com.qiniu.storage.Configuration configuration;
    private Boolean privateBucket;
    private final OkHttpClient dataClient = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(Duration.ofSeconds(3)).callTimeout(Duration.ofSeconds(25)).build();

    AiQiniuImages(@Value("${arte.ai.images.storage:local}") String storage, Environment environment) {
        Settings dedicated = Settings.read(environment, "arte.ai.images.qiniu", "origin");
        Settings settings = dedicated.present() ? dedicated
                : Settings.read(environment, "arte.article.attachments.qiniu", "domain");
        boolean configured = settings.complete();
        if ((storage.equals("qiniu") || dedicated.present()) && !configured) {
            throw new IllegalStateException("AI image Qiniu configuration is incomplete");
        }
        this.bucket = settings.bucket();
        this.origin = configured ? URI.create(settings.origin()) : null;
        this.auth = configured ? Auth.create(settings.accessKey(), settings.secretKey()) : null;
        if (configured && (!"https".equals(this.origin.getScheme()) || this.origin.getHost() == null
                || this.origin.getPort() != -1 || this.origin.getRawUserInfo() != null
                || this.origin.getRawQuery() != null || this.origin.getRawFragment() != null
                || !this.origin.getRawPath().isEmpty())) {
            throw new IllegalStateException("AI image Qiniu storage requires a dedicated HTTPS origin");
        }
        configuration = new com.qiniu.storage.Configuration(Region.autoRegion());
        configuration.useHttpsDomains = true;
        configuration.retryMax = 0;
        configuration.connectTimeout = 3;
        configuration.readTimeout = 8;
        configuration.writeTimeout = 12;
        buckets = configured ? new BucketManager(auth, configuration) : null;
    }

    void write(String key, Path source, long size) {
        requireObjectKey(key);
        verifyBucket();
        String token = auth.uploadToken(bucket, key, 60,
                new StringMap().put("insertOnly", 1).put("fsizeLimit", size));
        try {
            // 单次表单请求从磁盘流式发送。无须另存分片上传会话或回收供应商的未合并分片。
            String endpoint = configuration.upHost(token);
            if (!URI.create(endpoint).getScheme().equals("https")) {
                throw AiUploadFailure.storage();
            }
            MultipartBody multipart = new MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("token", token).addFormDataPart("key", key)
                    .addFormDataPart("cacheControl", "no-store")
                    .addFormDataPart("file", "image", RequestBody.create(source.toFile(), MediaType.get("application/octet-stream")))
                    .build();
            try (Response response = dataClient.newCall(new Request.Builder().url(endpoint).post(multipart).build()).execute()) {
                // 同键对象仍须经过读回摘要验证，才能成为可读取的版本。
                if (!response.isSuccessful() && response.code() != 614) {
                    throw AiUploadFailure.storage();
                }
            }
        } catch (IOException ex) {
            throw AiUploadFailure.storage();
        }
    }

    InputStream open(String key, long size) {
        String url = downloadUrl(key);
        try {
            Request request = new Request.Builder().url(url)
                    .header("Accept-Encoding", "identity").build();
            Response response = dataClient.newCall(request).execute();
            ResponseBody body = response.body();
            if (response.code() == 404) {
                response.close();
                throw AiUploadFailure.notFound();
            }
            if (response.code() != 200 || body == null || (body.contentLength() >= 0 && body.contentLength() != size)) {
                response.close();
                throw AiUploadFailure.storage();
            }
            return new FilterInputStream(body.byteStream()) {
                @Override public void close() { response.close(); }
            };
        } catch (IOException ex) {
            throw AiUploadFailure.storage();
        }
    }

    String downloadUrl(String key) {
        requireObjectKey(key);
        boolean useSignature = verifyBucket();
        String url = origin + "/" + key;
        return useSignature ? auth.privateDownloadUrl(url, 30) : url;
    }

    void delete(String key) {
        requireObjectKey(key);
        verifyBucket();
        try {
            buckets.delete(bucket, key);
        } catch (QiniuException ex) {
            if (ex.code() != 612) {
                throw AiUploadFailure.storage();
            }
            return;
        }
        try {
            buckets.stat(bucket, key);
        } catch (QiniuException ex) {
            if (ex.code() == 612) {
                return;
            }
        }
        throw AiUploadFailure.storage();
    }

    private synchronized boolean verifyBucket() {
        if (privateBucket != null) {
            return privateBucket;
        }
        if (buckets == null) {
            throw AiUploadFailure.storage();
        }
        try {
            boolean requiresSignature = buckets.getBucketInfo(bucket).getPrivate() == 1;
            if (Arrays.stream(buckets.domainList(bucket)).noneMatch(origin.getHost()::equalsIgnoreCase)) {
                throw AiUploadFailure.storage();
            }
            privateBucket = requiresSignature;
            return requiresSignature;
        } catch (QiniuException ex) {
            throw AiUploadFailure.storage();
        }
    }

    /**
     * 一组七牛连接参数。覆盖时按整组选择，避免密钥、桶与域名来自不同配置组。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 12:45 ✾
     */
    private record Settings(String accessKey, String secretKey, String bucket, String origin) {
        static Settings read(Environment environment, String prefix, String domainProperty) {
            return new Settings(environment.getProperty(prefix + ".access-key", ""),
                    environment.getProperty(prefix + ".secret-key", ""),
                    environment.getProperty(prefix + ".bucket", ""),
                    environment.getProperty(prefix + "." + domainProperty, ""));
        }

        boolean present() {
            return !accessKey.isBlank() || !secretKey.isBlank() || !bucket.isBlank() || !origin.isBlank();
        }

        boolean complete() {
            return !accessKey.isBlank() && !secretKey.isBlank() && !bucket.isBlank() && !origin.isBlank();
        }

        @Override
        public String toString() {
            return "Qiniu image settings";
        }
    }
}
