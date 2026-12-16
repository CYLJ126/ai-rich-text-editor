package com.arte.app.platform.article;

import com.arte.ai.application.support.AdmissionException;
import com.arte.ai.common.execution.ExecutionContext;
import com.arte.app.platform.persistence.PlatformJson;
import com.arte.core.enums.ResultCodeEnum;
import com.arte.core.pojo.reference.ResourceVersionRef;
import com.arte.core.utils.ContentDigests;
import org.redisson.api.RScript;
import org.redisson.api.RedissonReactiveClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** 保存短期检索结果，并签发可脱离 Redis 复核的固定选材凭证。 */
@Component
@ConditionalOnProperty(name = {"arte.ai.enabled", "arte.article.writing.enabled", "arte.article.search.chat.enabled"}, havingValue = "true")
public final class ArticleChatTrialCache {
    private static final int MAX_CACHE_BYTES = 256 * 1024;
    private static final int MAX_TOKEN_CHARS = 24_576;
    private static final Duration REDIS_TIMEOUT = Duration.ofMillis(350);
    private static final String RATE = """
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('PEXPIRE', KEYS[1], 60000) end
            return n
            """;
    private final RedissonReactiveClient redis;
    private final PlatformJson json;
    private final Duration ttl;
    private final String namespace;
    private final String activeKey;
    private final Map<String, SecretKeySpec> keys;
    private final Map<String, Mono<Cached>> loading = new ConcurrentHashMap<>();

    public ArticleChatTrialCache(RedissonReactiveClient redis, PlatformJson json,
                                 @Value("${arte.platform.redis.key-prefix:arte}") String prefix,
                                 @Value("${arte.article.search.chat.trial-ttl:PT3M}") Duration ttl,
                                 @Value("${arte.article.search.chat.trial-active-key:v1}") String activeKey,
                                 @Value("${arte.article.search.chat.trial-keys:}") String configuredKeys,
                                 @Value("${jwt.base64-secret-key:}") String jwtSecret) {
        if (ttl.compareTo(Duration.ofSeconds(5)) < 0 || ttl.compareTo(Duration.ofMinutes(15)) > 0) {
            throw new IllegalArgumentException("Invalid article trial TTL");
        }
        this.redis = redis;
        this.json = json;
        this.ttl = ttl;
        this.namespace = prefix + ":article:chat:trial:v1:";
        this.activeKey = activeKey;
        this.keys = configuredKeys.isBlank() ? Map.of("v1", defaultSigningKey(jwtSecret)) : keys(configuredKeys);
        if (!keys.containsKey(activeKey)) throw new IllegalArgumentException("Missing active article trial signing key");
    }

    record Audience(String tenant, String workspace, String subject, String conversation, String article, String revision,
                    String draftId, Long draftRevision) {
        static Audience from(ExecutionContext context, String conversation, String article, String revision,
                             String draftId, Long draftRevision) {
            var auth = context.authorization();
            return new Audience(auth.tenantId(), auth.workspaceId(), auth.principal().subjectId(), conversation, article, revision,
                    draftId, draftRevision);
        }
    }

    record Evidence(ResourceVersionRef reference, String markdown) {
    }

    record Cached(Audience audience, List<Evidence> items, Instant expiresAt) {
        Cached {
            items = List.copyOf(items);
        }
    }

    record SignedEvidence(ResourceVersionRef reference, String excerptDigest) {
    }

    record Proof(Audience audience, List<SignedEvidence> items) {
        Proof {
            items = List.copyOf(items);
        }
    }

    String key(Audience audience, String facts, String question) {
        return ContentDigests.key(json.write(audience), facts, ContentDigests.sha256(question));
    }

    Mono<Void> permit(Audience audience) {
        String space = ContentDigests.key(audience.tenant(), audience.workspace());
        return take("space:" + space, 120).then(take("subject:" + ContentDigests.key(space, audience.subject()), 20));
    }

    private Mono<Void> take(String designator, int limit) {
        return redis.getScript(StringCodec.INSTANCE).<Long>eval(RScript.Mode.READ_WRITE, RATE, RScript.ReturnType.LONG,
                        List.of(namespace + "rate:" + designator)).timeout(REDIS_TIMEOUT)
                .onErrorMap(ignored -> new AdmissionException(ResultCodeEnum.AI_ARTICLE_RETRIEVAL_FAILED))
                .flatMap(count -> count <= limit ? Mono.empty() : Mono.error(new AdmissionException(ResultCodeEnum.AI_ARTICLE_TRIAL_RATE_LIMIT)));
    }

    Mono<Cached> get(String key, Audience audience) {
        return Mono.defer(() -> {
            if (key == null || !key.matches("[0-9a-f]{64}")) return Mono.empty();
            return redis.<String>getBucket(namespace + key, StringCodec.INSTANCE).get()
                    .timeout(REDIS_TIMEOUT)
                    .filter(body -> body.length() <= MAX_CACHE_BYTES)
                    .map(body -> json.read(body, Cached.class))
                    .filter(cached -> cached.audience().equals(audience) && Instant.now().isBefore(cached.expiresAt()));
        }).onErrorResume(ignored -> Mono.empty());
    }

    Mono<Cached> prepare(String key, Audience audience, Supplier<Mono<List<Evidence>>> load) {
        return get(key, audience).switchIfEmpty(Mono.defer(() -> loading.computeIfAbsent(key, ignored ->
                Mono.defer(load).map(items -> new Cached(audience, items, Instant.now().plus(ttl)))
                        .flatMap(cached -> save(key, cached).thenReturn(cached))
                        .doFinally(signal -> loading.remove(key)).cache())));
    }

    private Mono<Void> save(String key, Cached cached) {
        return Mono.defer(() -> {
            String body = json.write(cached);
            if (body.getBytes(StandardCharsets.UTF_8).length > MAX_CACHE_BYTES) return Mono.empty();
            Duration remaining = Duration.between(Instant.now(), cached.expiresAt());
            if (remaining.isNegative() || remaining.isZero()) return Mono.empty();
            return redis.<String>getBucket(namespace + key, StringCodec.INSTANCE).set(body, remaining).timeout(REDIS_TIMEOUT);
        }).onErrorResume(ignored -> Mono.empty());
    }

    String sign(Proof proof) {
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.write(proof).getBytes(StandardCharsets.UTF_8));
        String prefix = "p1." + activeKey + "." + payload;
        String token = prefix + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(mac(keys.get(activeKey), prefix));
        if (token.length() > MAX_TOKEN_CHARS) throw invalid();
        return token;
    }

    Proof verify(String token, Audience audience) {
        if (token == null || token.length() > MAX_TOKEN_CHARS) throw invalid();
        try {
            String[] parts = token.split("\\.", -1);
            if (parts.length != 4 || !parts[0].equals("p1") || !keys.containsKey(parts[1])) throw invalid();
            var supplied = Base64.getUrlDecoder().decode(parts[3]);
            if (!MessageDigest.isEqual(supplied, mac(keys.get(parts[1]), String.join(".", parts[0], parts[1], parts[2])))) throw invalid();
            var proof = json.read(new String(Base64.getUrlDecoder().decode(parts[2]), StandardCharsets.UTF_8), Proof.class);
            if (!proof.audience().equals(audience) || proof.items().isEmpty() || proof.items().size() > 32) throw invalid();
            return proof;
        } catch (RuntimeException error) {
            throw invalid();
        }
    }

    private static SecretKeySpec defaultSigningKey(String jwtSecret) {
        byte[] root;
        try {
            root = Base64.getDecoder().decode(jwtSecret.strip());
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid JWT secret for article trial key derivation", error);
        }
        if (root.length < 64)
            throw new IllegalArgumentException("Article trial needs a signing key or a valid JWT secret");
        // 固定用途标签派生专用密钥，同一部署的实例和重启后的签名保持一致。
        var key = mac(new SecretKeySpec(root, "HmacSHA256"), "arte:article:chat:trial:signing-key:v1");
        return new SecretKeySpec(key, "HmacSHA256");
    }

    private static Map<String, SecretKeySpec> keys(String values) {
        Map<String, SecretKeySpec> result = new HashMap<>();
        for (String value : values.split(",")) {
            String[] pair = value.strip().split("=", 2);
            if (pair.length != 2 || !pair[0].matches("[a-zA-Z0-9_-]{1,32}")) {
                throw new IllegalArgumentException("Invalid article trial key configuration");
            }
            byte[] bytes = Base64.getUrlDecoder().decode(pair[1]);
            if (bytes.length < 32 || result.putIfAbsent(pair[0], new SecretKeySpec(bytes, "HmacSHA256")) != null) {
                throw new IllegalArgumentException("Invalid article trial key configuration");
            }
        }
        return Map.copyOf(result);
    }

    private static byte[] mac(SecretKeySpec key, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Cannot verify article selection", error);
        }
    }

    static AdmissionException invalid() {
        return new AdmissionException(ResultCodeEnum.AI_ARTICLE_TRIAL_EXPIRED);
    }
}
