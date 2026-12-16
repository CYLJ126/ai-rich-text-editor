package com.arte.article.infrastructure;

import com.arte.article.contract.ArticleFailure;
import okhttp3.*;

import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

import static com.arte.article.contract.ArticleErrorCode.*;

/**
 * 远程图片只使用经校验的 HTTPS 主机和固定连接地址。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/12 12:50 ✾
 */
public final class ArticleRemoteImages implements AutoCloseable {

    private static final Set<String> MEDIA = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private final ExecutorService workers = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
            Thread.ofPlatform().daemon().name("article-image-download-", 0).factory());
    private final OkHttpClient client = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY).cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(2, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).callTimeout(4, TimeUnit.SECONDS)
            .connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS)).build();

    /**
     * 从远程地址取得并校验的图片。
     *
     * @param mediaType 附件或导出产物的媒体类型
     * @param payload   本次处理的原始正文或文件数据
     * @param hosts     允许访问的远程主机
     */
    public record Image(String mediaType, byte[] payload, Set<String> hosts) {
    }

    public Image fetch(String input, Set<String> allowed) {
        HttpUrl original = parse(input);
        checkHost(original, allowed);
        Future<Image> result;
        try {
            result = workers.submit(() -> download(original, allowed));
        } catch (RejectedExecutionException failure) {
            throw new ArticleFailure(LIMIT_EXCEEDED);
        }
        try {
            return result.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            result.cancel(true);
            Thread.currentThread().interrupt();
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        } catch (TimeoutException failure) {
            result.cancel(true);
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof ArticleFailure article) {
                throw article;
            }
            throw new ArticleFailure(AUTHORITY_UNAVAILABLE);
        }
    }

    private Image download(HttpUrl original, Set<String> allowed) throws IOException {
        HttpUrl url = original;
        Set<String> hosts = new HashSet<>();
        for (int step = 0; step <= 3; step++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("image fetch cancelled");
            }
            checkHost(url, allowed);
            String host = url.host();
            hosts.add(host);
            List<InetAddress> addresses = checkedAddresses(host);
            OkHttpClient pinned = client.newBuilder().protocols(List.of(Protocol.HTTP_1_1))
                    .connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS)).dns(candidate -> {
                        if (!host.equals(candidate)) {
                            throw new UnknownHostException();
                        }
                        return addresses;
                    }).build();
            Request request = new Request.Builder().url(url).header("Accept", "image/png,image/jpeg,image/gif,image/webp")
                    .header("Accept-Encoding", "identity").build();
            try (Response response = pinned.newCall(request).execute()) {
                if (REDIRECTS.contains(response.code())) {
                    String location = response.header("Location");
                    if (location == null || location.length() > 2048 || step == 3) {
                        throw new ArticleFailure(INVALID_DOCUMENT);
                    }
                    url = parse(url.uri().resolve(location).toString());
                    continue;
                }
                ResponseBody body = response.body();
                String encoding = response.header("Content-Encoding");
                if (response.code() != 200 || body == null || body.contentType() == null
                        || encoding != null && !encoding.equalsIgnoreCase("identity")) {
                    throw new ArticleFailure(INVALID_DOCUMENT);
                }
                String media = body.contentType().type() + "/" + body.contentType().subtype();
                if (!MEDIA.contains(media) || body.contentLength() > MAX_BYTES) {
                    throw new ArticleFailure(INVALID_DOCUMENT);
                }
                byte[] bytes = body.byteStream().readNBytes(MAX_BYTES + 1);
                if (bytes.length == 0 || bytes.length > MAX_BYTES) {
                    throw new ArticleFailure(LIMIT_EXCEEDED);
                }
                return new Image(media, bytes, Set.copyOf(hosts));
            }
        }
        throw new ArticleFailure(INVALID_DOCUMENT);
    }

    private static HttpUrl parse(String input) {
        if (input == null || input.length() > 2048 || input.indexOf('\\') >= 0) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
        try {
            URI uri = URI.create(input);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawFragment() != null || uri.getPort() != -1 && uri.getPort() != 443) {
                throw new ArticleFailure(INVALID_DOCUMENT);
            }
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (!host.matches("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{1,62}")
                    || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
                throw new ArticleFailure(INVALID_DOCUMENT);
            }
            return HttpUrl.get(input);
        } catch (IllegalArgumentException failure) {
            throw new ArticleFailure(INVALID_DOCUMENT);
        }
    }

    private static void checkHost(HttpUrl url, Set<String> allowed) {
        if (!allowed.contains(url.host())) {
            throw new ArticleFailure(REMOTE_IMAGE_HOST_DENIED);
        }
    }

    private static List<InetAddress> checkedAddresses(String host) throws UnknownHostException {
        List<InetAddress> checked = new ArrayList<>();
        for (InetAddress address : InetAddress.getAllByName(host + ".")) {
            if (!(address instanceof Inet4Address)) {
                continue;
            }
            if (!publicAddress(address.getAddress())) {
                throw new ArticleFailure(REMOTE_IMAGE_ADDRESS_DENIED);
            }
            checked.add(address);
        }
        if (checked.isEmpty()) {
            throw new UnknownHostException();
        }
        return List.copyOf(checked);
    }

    private static boolean publicAddress(byte[] address) {
        int first = Byte.toUnsignedInt(address[0]);
        int second = Byte.toUnsignedInt(address[1]);
        int third = Byte.toUnsignedInt(address[2]);
        return first > 0 && first < 224 && first != 10 && first != 127
                && !(first == 100 && second >= 64 && second <= 127)
                && !(first == 168 && second == 63 && third == 129 && Byte.toUnsignedInt(address[3]) == 16)
                && !(first == 169 && second == 254)
                && !(first == 172 && second >= 16 && second <= 31)
                && !(first == 192 && (second == 168 || second == 0 && (third == 0 || third == 2) || second == 88 && third == 99))
                && !(first == 198 && (second == 18 || second == 19 || second == 51 && third == 100))
                && !(first == 203 && second == 0 && third == 113);
    }

    @Override
    public void close() {
        workers.shutdownNow();
        client.connectionPool().evictAll();
    }
}
